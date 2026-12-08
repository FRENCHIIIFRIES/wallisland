package com.wallisland.island

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Groq's API (OpenAI-compatible), with the user's own key from console.groq.com/keys. Very fast, with a
 * free tier. Requests go straight from the phone to Groq.
 *
 * Like Gemini, the model isn't hard-coded: the key's model list is checked once a day. By default the
 * cheapest good one is used (GPT-OSS 20B); "Smarter model" picks GPT-OSS 120B.
 */
object Groq {
    private const val BASE = "https://api.groq.com/openai/v1"
    private const val FALLBACK_MODEL = "openai/gpt-oss-20b"
    private const val MODEL_TTL_MS = 24 * 60 * 60_000L

    /** Cheapest good one first (about half the price of 120B, and faster). All support strict JSON schemas. */
    private val CHEAP = listOf("openai/gpt-oss-20b", "openai/gpt-oss-120b", "qwen/qwen3.8-27b", "meta-models/muse-spark-open")

    /** With "Smarter model" on. */
    private val SMART = listOf("openai/gpt-oss-120b", "openai/gpt-oss-20b", "qwen/qwen3.8-27b", "meta-models/muse-spark-open")

    @Volatile var log = "Not used yet"
        private set

    fun hasKey(ctx: Context) = Prefs(ctx).groqKey.isNotBlank()

    fun currentModel(ctx: Context): String = Prefs(ctx).groqModel

    /** One request that must come back as a JSON object matching [schema]. Blocking. */
    fun json(ctx: Context, system: String, user: String, schema: JSONObject): JSONObject {
        val key = Prefs(ctx).groqKey.trim()
        if (key.isEmpty()) throw Gemini.GeminiException("No Groq key")
        val model = model(ctx, key)
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", system))
            .put(JSONObject().put("role", "user").put("content", user))
        val strict = JSONObject()
            .put("model", model)
            .put("messages", messages)
            .put("temperature", 0.4)
            .put("max_completion_tokens", 1024)
            .put(
                "response_format",
                JSONObject().put("type", "json_schema").put(
                    "json_schema",
                    JSONObject().put("name", "answer").put("strict", true).put("schema", strictSchema(schema)),
                ),
            )
            .apply {
                // Keep the thinking short: island answers should land in a second.
                if (model.startsWith("openai/gpt-oss")) put("reasoning_effort", "low")
                if (model.startsWith("openai/gpt-oss") || model.startsWith("qwen/")) put("include_reasoning", false)
            }
        val response = try {
            post("$BASE/chat/completions", key, strict)
        } catch (e: HttpError) {
            if (e.code != 400) throw e.friendly()
            // A model without strict schemas (or a parameter it doesn't know): plain JSON mode, schema in words.
            val loose = JSONObject()
                .put("model", model)
                .put(
                    "messages",
                    JSONArray()
                        .put(
                            JSONObject().put("role", "system").put(
                                "content",
                                system + "\n\nReply with only a JSON object that matches this JSON schema:\n" + schema.toString(),
                            ),
                        )
                        .put(JSONObject().put("role", "user").put("content", user)),
                )
                .put("temperature", 0.4)
                .put("max_completion_tokens", 1024)
                .put("response_format", JSONObject().put("type", "json_object"))
            try {
                post("$BASE/chat/completions", key, loose)
            } catch (e2: HttpError) {
                throw e2.friendly()
            }
        }
        val content = response.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content").orEmpty()
            .trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        if (content.isEmpty()) throw Gemini.GeminiException("Empty answer from Groq")
        log = "OK with $model"
        return JSONObject(content)
    }

    /** Voices for [speech]: Groq's Orpheus English personas. */
    val VOICES = listOf("hannah", "diana", "autumn", "austin", "daniel", "troy")

    /**
     * Speech for [text] (at most 200 characters) in one of [VOICES], as WAV bytes. Blocking. No vocal
     * directions, which keeps it natural and conversational.
     */
    fun speech(ctx: Context, text: String, voice: String): ByteArray {
        repeat(1) {
            try {
                return speechOnce(ctx, text, voice)
            } catch (e: Gemini.GeminiException) {
                if (e.message != "No connection to Groq") throw e
            }
        }
        return speechOnce(ctx, text, voice)
    }

    private fun speechOnce(ctx: Context, text: String, voice: String): ByteArray {
        val key = Prefs(ctx).groqKey.trim()
        if (key.isEmpty()) throw Gemini.GeminiException("No Groq key")
        val body = JSONObject()
            .put("model", "canopylabs/orpheus-v1-english")
            .put("input", text.take(200))
            .put("voice", voice)
            .put("response_format", "wav")
        val conn = URL("$BASE/audio/speech").openConnection() as HttpURLConnection
        conn.connectTimeout = 8_000
        conn.readTimeout = 15_000
        conn.setRequestProperty("Authorization", "Bearer $key")
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                throw HttpError(code, err).friendly()
            }
            return conn.inputStream.use { it.readBytes() }
        } catch (e: Gemini.GeminiException) {
            throw e
        } catch (_: java.io.IOException) {
            throw Gemini.GeminiException("No connection to Groq")
        }
    }

    /**
     * What's said in a short [wav] clip, by Whisper (Groq's speech-to-text: about $0.04 an hour of audio,
     * billed at 10 seconds minimum, so about a hundredth of a cent per clip). Blocking.
     */
    fun transcribe(ctx: Context, wav: ByteArray, language: String?, prompt: String? = null): String {
        repeat(1) {
            try {
                return transcribeOnce(ctx, wav, language, prompt)
            } catch (e: Gemini.GeminiException) {
                if (e.message != "No connection to Groq") throw e
            }
        }
        return transcribeOnce(ctx, wav, language, prompt)
    }

    private fun transcribeOnce(ctx: Context, wav: ByteArray, language: String?, prompt: String? = null): String {
        val key = Prefs(ctx).groqKey.trim()
        if (key.isEmpty()) throw Gemini.GeminiException("No Groq key")
        val boundary = "----island" + System.nanoTime()
        val body = java.io.ByteArrayOutputStream()
        fun field(name: String, value: String) {
            body.write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray())
        }
        field("model", "whisper-large-v3-turbo")
        field("response_format", "json")
        field("temperature", "0")
        if (!language.isNullOrBlank()) field("language", language)
        // Words to expect (names, apps, things said before): Whisper spells them right more often.
        if (!prompt.isNullOrBlank()) field("prompt", prompt)
        body.write("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"clip.wav\"\r\nContent-Type: audio/wav\r\n\r\n".toByteArray())
        body.write(wav)
        body.write("\r\n--$boundary--\r\n".toByteArray())
        val conn = URL("$BASE/audio/transcriptions").openConnection() as HttpURLConnection
        conn.connectTimeout = 5_000
        conn.readTimeout = 8_000
        conn.setRequestProperty("Authorization", "Bearer $key")
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            conn.outputStream.use { it.write(body.toByteArray()) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw HttpError(code, text).friendly()
            return JSONObject(text).optString("text").trim()
        } catch (e: Gemini.GeminiException) {
            throw e
        } catch (_: java.io.IOException) {
            throw Gemini.GeminiException("No connection to Groq")
        }
    }

    /**
     * A web-searched answer: GPT-OSS with Groq's built-in browser search. Returns the model's text and the
     * pages it looked at. Blocking.
     */
    fun search(ctx: Context, system: String, user: String): Pair<String, List<String>> {
        val key = Prefs(ctx).groqKey.trim()
        if (key.isEmpty()) throw Gemini.GeminiException("No Groq key")
        // Browser search only works with the GPT-OSS models.
        val model = if (Prefs(ctx).aiSmart) "openai/gpt-oss-120b" else "openai/gpt-oss-20b"
        val body = JSONObject()
            .put("model", model)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", system))
                    .put(JSONObject().put("role", "user").put("content", user)),
            )
            .put("temperature", 0.6)
            .put("max_completion_tokens", 2048)
            .put("reasoning_effort", "low")
            .put("tool_choice", "required")
            .put("tools", JSONArray().put(JSONObject().put("type", "browser_search")))
        val response = try {
            post("$BASE/chat/completions", key, body)
        } catch (e: HttpError) {
            throw e.friendly()
        }
        val message = response.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
            ?: throw Gemini.GeminiException("No answer from Groq")
        val text = message.optString("content")
        if (text.isBlank()) throw Gemini.GeminiException("Empty answer from Groq")
        log = "Searched with $model"
        return text to Web.urls(message.opt("executed_tools"), text)
    }

    /**
     * Opens the connection to Groq ahead of time (while you're still talking), so the real request doesn't
     * wait for the handshake. Connections are kept and reused between requests. Blocking; errors ignored.
     */
    fun warm(ctx: Context) {
        val key = Prefs(ctx).groqKey.trim()
        if (key.isEmpty()) return
        try {
            request("$BASE/models", key, null)
        } catch (_: Exception) {
        }
    }

    /** Checks a pasted key by listing its models. Blocking. Returns the model it picked. */
    fun test(ctx: Context): String {
        val key = Prefs(ctx).groqKey.trim()
        if (key.isEmpty()) throw Gemini.GeminiException("No Groq key")
        Prefs(ctx).groqModelAt = 0L
        return model(ctx, key)
    }

    private fun model(ctx: Context, key: String): String {
        val prefs = Prefs(ctx)
        val now = System.currentTimeMillis()
        if (prefs.groqModel.isNotEmpty() && now - prefs.groqModelAt < MODEL_TTL_MS) return prefs.groqModel
        val picked = try {
            pickModel(request("$BASE/models", key, null), prefs.aiSmart)
        } catch (e: HttpError) {
            throw e.friendly()
        } catch (_: Exception) {
            null
        } ?: prefs.groqModel.ifEmpty { FALLBACK_MODEL }
        prefs.groqModel = picked
        prefs.groqModelAt = now
        return picked
    }

    /** The chat model to use from the key's list: a preferred one if present, else any that isn't speech or a guard. */
    fun pickModel(list: JSONObject, smart: Boolean = false): String? {
        val data = list.optJSONArray("data") ?: return null
        val ids = (0 until data.length()).mapNotNull { i ->
            data.optJSONObject(i)?.takeIf { it.optBoolean("active", true) }?.optString("id")?.takeIf { it.isNotEmpty() }
        }
        (if (smart) SMART else CHEAP).firstOrNull { it in ids }?.let { return it }
        val skip = Regex("whisper|guard|tts|orpheus|playai|distil|compound|vision|embed", RegexOption.IGNORE_CASE)
        return ids.firstOrNull { !skip.containsMatchIn(it) }
    }

    /**
     * Strict mode wants every property required and no extras allowed; length limits aren't part of the
     * supported subset, so they're dropped (the app trims lists itself).
     */
    fun strictSchema(schema: JSONObject): JSONObject {
        val out = JSONObject(schema.toString())
        fun fix(o: JSONObject) {
            o.remove("maxItems")
            o.remove("minItems")
            if (o.optString("type") == "object") {
                val props = o.optJSONObject("properties") ?: JSONObject()
                o.put("additionalProperties", false)
                o.put("required", JSONArray(props.keys().asSequence().toList()))
                props.keys().forEach { k -> props.optJSONObject(k)?.let { fix(it) } }
            }
            o.optJSONObject("items")?.let { fix(it) }
        }
        fix(out)
        return out
    }

    // ---- HTTP --------------------------------------------------------------------------------------------

    private class HttpError(val code: Int, val body: String) : Exception("HTTP $code") {
        fun friendly(): Gemini.GeminiException {
            val msg = try {
                JSONObject(body).optJSONObject("error")?.optString("message").orEmpty()
            } catch (_: Exception) {
                ""
            }
            val text = when {
                code == 401 -> "That Groq key isn't valid"
                code == 429 -> "Groq's free limit is used up for now"
                code == 403 -> "Groq refused this key (${msg.take(80)})"
                msg.isNotEmpty() -> msg.take(120)
                else -> "Groq said $code"
            }
            log = text
            return Gemini.GeminiException(text)
        }
    }

    private fun post(url: String, key: String, body: JSONObject): JSONObject = request(url, key, body)

    /**
     * One request, tried twice if the connection drops: connections are kept open between requests, and
     * Groq may have closed an idle one in the meantime.
     */
    private fun request(url: String, key: String, body: JSONObject?): JSONObject {
        repeat(2) {
            try {
                return requestOnce(url, key, body)
            } catch (_: java.io.IOException) {
            }
        }
        log = "No connection to Groq"
        throw Gemini.GeminiException("No connection to Groq")
    }

    private fun requestOnce(url: String, key: String, body: JSONObject?): JSONObject {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 25_000
        conn.setRequestProperty("Authorization", "Bearer $key")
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
