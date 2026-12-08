package com.wallisland.island

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Google's Gemini API, with the user's own key from Google AI Studio (aistudio.google.com/api-keys).
 * Requests go straight from the phone to Google; nothing passes through anyone else.
 *
 * The model isn't hard-coded: the first call asks Google which models the key can use and keeps the
 * newest "flash" one (fast and cheap, with a free tier), refreshed once a day.
 */
object Gemini {
    private const val BASE = "https://generativelanguage.googleapis.com/v1beta"

    /** Used if listing the models fails. */
    private const val FALLBACK_MODEL = "gemini-3.8-flash"
    private const val MODEL_TTL_MS = 24 * 60 * 60_000L

    /** What the last call did, for Settings and Troubleshoot. */
    @Volatile var log = "Not used yet"
        private set

    class GeminiException(message: String) : Exception(message)

    fun hasKey(ctx: Context) = Prefs(ctx).geminiKey.isNotBlank()

    /** The model in use, for Settings ("gemini-3.8-flash"), or empty before the first call. */
    fun currentModel(ctx: Context): String = Prefs(ctx).geminiModel

    /**
     * One request that must come back as JSON matching [schema]. Blocking: call it off the main thread.
     * [audio] (WAV bytes) is sent alongside the text when given.
     */
    fun json(ctx: Context, system: String, user: String, schema: JSONObject, audio: ByteArray? = null): JSONObject {
        val prefs = Prefs(ctx)
        val key = prefs.geminiKey.trim()
        if (key.isEmpty()) throw GeminiException("No Google AI key")
        val model = model(ctx, key)

        val parts = JSONArray().put(JSONObject().put("text", user))
        if (audio != null) {
            parts.put(
                JSONObject().put(
                    "inlineData",
                    JSONObject().put("mimeType", "audio/wav").put("data", Base64.encodeToString(audio, Base64.NO_WRAP)),
                ),
            )
        }
        fun body(thinking: Boolean) = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put(
                "generationConfig",
                JSONObject()
                    .put("responseMimeType", "application/json")
                    .put("responseJsonSchema", schema)
                    .apply {
                        // Island answers should land in a second, so keep thinking to a minimum.
                        if (thinking) put("thinkingConfig", JSONObject().put("thinkingLevel", "MINIMAL"))
                    },
            )

        val url = "$BASE/models/$model:generateContent"
        val response = try {
            post(url, key, body(thinking = true))
        } catch (e: HttpError) {
            // Older models reject thinking levels; try once without.
            if (e.code != 400 || !e.body.contains("thinking", ignoreCase = true)) throw e.toGemini()
            try {
                post(url, key, body(thinking = false))
            } catch (e2: HttpError) {
                throw e2.toGemini()
            }
        }

        val candidate = response.optJSONArray("candidates")?.optJSONObject(0)
        if (candidate == null) {
            val reason = response.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
            throw GeminiException(if (reason.isNotEmpty()) "Blocked by Google ($reason)" else "No answer")
        }
        val text = buildString {
            val ps = candidate.optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
            for (i in 0 until ps.length()) {
                val p = ps.optJSONObject(i) ?: continue
                if (p.optBoolean("thought")) continue
                append(p.optString("text"))
            }
        }
        if (text.isBlank()) throw GeminiException("Empty answer (${candidate.optString("finishReason")})")
        log = "OK with $model"
        return JSONObject(text)
    }

    /** A web-searched answer with Google Search grounding: the text and the pages it used. Blocking. */
    fun search(ctx: Context, system: String, user: String): Pair<String, List<String>> {
        val key = Prefs(ctx).geminiKey.trim()
        if (key.isEmpty()) throw GeminiException("No Google AI key")
        val model = model(ctx, key)
        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", user)))))
            .put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
        val response = try {
            post("$BASE/models/$model:generateContent", key, body)
        } catch (e: HttpError) {
            throw e.toGemini()
        }
        val candidate = response.optJSONArray("candidates")?.optJSONObject(0) ?: throw GeminiException("No answer")
        val text = buildString {
            val ps = candidate.optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
            for (i in 0 until ps.length()) {
                val p = ps.optJSONObject(i) ?: continue
                if (!p.optBoolean("thought")) append(p.optString("text"))
            }
        }
        if (text.isBlank()) throw GeminiException("Empty answer")
        log = "Searched with $model"
        return text to Web.urls(candidate.optJSONObject("groundingMetadata"), "")
    }

    /** Checks a pasted key by listing the models it can use. Blocking. Returns the model it picked. */
    fun test(ctx: Context): String {
        val key = Prefs(ctx).geminiKey.trim()
        if (key.isEmpty()) throw GeminiException("No Google AI key")
        Prefs(ctx).geminiModelAt = 0L
        return model(ctx, key)
    }

    // ---- Picking a model ---------------------------------------------------------------------------------

    private fun model(ctx: Context, key: String): String {
        val prefs = Prefs(ctx)
        val now = System.currentTimeMillis()
        if (prefs.geminiModel.isNotEmpty() && now - prefs.geminiModelAt < MODEL_TTL_MS) return prefs.geminiModel
        val picked = try {
            pickModel(get("$BASE/models?pageSize=200", key), prefs.aiSmart)
        } catch (e: HttpError) {
            throw e.toGemini()
        } catch (_: Exception) {
            null
        } ?: prefs.geminiModel.ifEmpty { FALLBACK_MODEL }
        prefs.geminiModel = picked
        prefs.geminiModelAt = now
        return picked
    }

    /**
     * The newest general-purpose Flash model that can generate content: "gemini-3.8-flash" beats
     * "gemini-3.6-flash"; image, audio, live, TTS and embedding variants are skipped, and a stable name is
     * preferred over a preview of the same version. By default the cheaper Flash-Lite is used when the key
     * has one; [smart] picks full Flash.
     */
    fun pickModel(list: JSONObject, smart: Boolean = false): String? {
        if (!smart) pick(list, lite = true)?.let { return it }
        return pick(list, lite = false)
    }

    private fun pick(list: JSONObject, lite: Boolean): String? {
        val models = list.optJSONArray("models") ?: return null
        data class Candidate(val id: String, val version: List<Int>, val preview: Boolean)
        val skip = Regex("image|audio|live|tts|embed|vision|thinking|exp|learnlm|robotics|computer|native")
        val out = ArrayList<Candidate>()
        for (i in 0 until models.length()) {
            val m = models.optJSONObject(i) ?: continue
            val id = m.optString("name").removePrefix("models/")
            val methods = m.optJSONArray("supportedGenerationMethods")
            val canGenerate = methods == null || (0 until methods.length()).any { methods.optString(it) == "generateContent" }
            if (!canGenerate || !id.startsWith("gemini-") || !id.contains("flash") || skip.containsMatchIn(id)) continue
            if (id.contains("lite") != lite) continue
            val v = Regex("""gemini-(\d+(?:\.\d+)*)""").find(id)?.groupValues?.get(1) ?: continue
            out += Candidate(id, v.split('.').map { it.toIntOrNull() ?: 0 }, id.contains("preview"))
        }
        val cmp = Comparator<Candidate> { a, b ->
            for (k in 0 until maxOf(a.version.size, b.version.size)) {
                val d = a.version.getOrElse(k) { 0 } - b.version.getOrElse(k) { 0 }
                if (d != 0) return@Comparator d
            }
            // Same version: stable before preview, then the shorter (plainer) name.
            if (a.preview != b.preview) return@Comparator if (a.preview) -1 else 1
            b.id.length - a.id.length
        }
        return out.maxWithOrNull(cmp)?.id
    }

    // ---- HTTP --------------------------------------------------------------------------------------------

    private class HttpError(val code: Int, val body: String) : Exception("HTTP $code") {
        /** Google's own message ("API key not valid…"), shortened for the island and Settings. */
        fun toGemini(): GeminiException {
            val msg = try {
                JSONObject(body).optJSONObject("error")?.optString("message").orEmpty()
            } catch (_: Exception) {
                ""
            }
            val friendly = when {
                code == 400 && msg.contains("API key", ignoreCase = true) -> "That Google AI key isn't valid"
                code == 403 -> "This key can't use Gemini (${msg.take(80)})"
                code == 429 -> "Gemini's free limit is used up for now"
                msg.isNotEmpty() -> msg.take(120)
                else -> "Google said $code"
            }
            log = friendly
            return GeminiException(friendly)
        }
    }

    private fun get(url: String, key: String): JSONObject = request(url, key, null)

    private fun post(url: String, key: String, body: JSONObject): JSONObject = request(url, key, body)

    /** The key goes in a header rather than the URL, so it never ends up in logs or error messages. */
    /** One request, tried twice if the connection drops (kept connections can be closed by Google). */
    private fun request(url: String, key: String, body: JSONObject?): JSONObject {
        repeat(2) {
            try {
                return requestOnce(url, key, body)
            } catch (_: java.io.IOException) {
            }
        }
        log = "No connection to Google"
        throw GeminiException("No connection to Google")
    }

    private fun requestOnce(url: String, key: String, body: JSONObject?): JSONObject {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 25_000
        conn.setRequestProperty("x-goog-api-key", key)
        try {
            if (body != null) {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw HttpError(code, text)
            return JSONObject(text)
        } catch (e: HttpError) {
            throw e
        }
    }
}
