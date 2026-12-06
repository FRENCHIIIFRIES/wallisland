package com.wallisland.island

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Gemini on top of notifications: three replies that fit the actual message, a one-line summary of a
 * long message or busy chat, and a translation when it's in another language. One small request per
 * message, made in the background; the island shows the notification at once and fills these in when
 * they arrive.
 */
object Ai {
    /** What Gemini made of one notification. Empty strings / lists mean "nothing to add". */
    data class Result(
        val key: String,
        val replies: List<String>,
        val summary: String,
        val translation: String,
        val language: String,
    )

    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val cache = object : LinkedHashMap<String, Result>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Result>?) = size > 30
    }

    fun enabled(ctx: Context): Boolean {
        val p = Prefs(ctx)
        return Llm.hasKey(ctx) && (p.aiReplies || p.aiSummaries || p.aiTranslate)
    }

    /** Already worked out for this notification and text, if so. */
    fun cached(n: Notice): Result? = synchronized(cache) { cache[cacheKey(n)] }

    /**
     * Worth a request? Messages you could reply to, long texts worth summarising, and anything that looks
     * like another language. Not every "Download complete".
     */
    fun worthAsking(ctx: Context, n: Notice): Boolean {
        if (!enabled(ctx)) return false
        val p = Prefs(ctx)
        val canReply = n.actions.any { it.reply != null }
        val long = n.text.length > 140 || n.conversation.size > 2
        return (p.aiReplies && canReply) || (p.aiSummaries && long) || (p.aiTranslate && maybeForeign(n.title + " " + n.text))
    }

    /** Ask in the background; [done] runs on the main thread with the result (not called on failure). */
    fun analyze(ctx: Context, n: Notice, done: (Result) -> Unit) {
        cached(n)?.let { done(it); return }
        val app = ctx.applicationContext
        worker.execute {
            val r = try {
                request(app, n)
            } catch (_: Exception) {
                null
            } ?: return@execute
            synchronized(cache) { cache[cacheKey(n)] = r }
            main.post { done(r) }
        }
    }

    private fun cacheKey(n: Notice) = n.key + "|" + n.text.hashCode()

    private fun request(ctx: Context, n: Notice): Result? {
        val p = Prefs(ctx)
        val myLang = Locale.getDefault().getDisplayLanguage(Locale.ENGLISH).ifEmpty { "English" }
        val canReply = n.actions.any { it.reply != null }
        val system = buildString {
            append("You help someone handle phone notifications on a small status-bar island. ")
            append("Their language is $myLang. Answer only with the JSON asked for.\n")
            append("- lang: the ISO 639-1 code of the message's language.\n")
            if (p.aiTranslate) {
                append("- translation: if the message is not in $myLang, translate the message text into $myLang ")
                append("(natural, keep emoji); otherwise an empty string.\n")
            } else {
                append("- translation: always an empty string.\n")
            }
            if (p.aiSummaries) {
                append("- summary: if the message or conversation is long (more than two sentences, or several ")
                append("messages), one line in $myLang under 80 characters saying what it's about and what, if ")
                append("anything, they want; otherwise an empty string.\n")
            } else {
                append("- summary: always an empty string.\n")
            }
            if (p.aiReplies && canReply) {
                append("- replies: exactly three short replies the person might send back, in the language the ")
                append("other person wrote in, each under 6 words, casual and natural like a text message, ")
                append("different from each other (e.g. yes / not now / a question). Emoji only if it fits.\n")
            } else {
                append("- replies: an empty array.\n")
            }
            append("Never invent facts that aren't in the message.")
        }
        val user = buildString {
            append("App: ").append(n.appName).append('\n')
            append("From / title: ").append(n.title).append('\n')
            if (p.aiSummaries && n.conversation.size > 1) {
                append("Recent messages, oldest first:\n")
                n.conversation.takeLast(8).forEach { append("  ").append(it).append('\n') }
            } else {
                append("Message: ").append(n.text).append('\n')
            }
        }
        val schema = JSONObject()
            .put("type", "object")
            .put(
                "properties",
                JSONObject()
                    .put("lang", JSONObject().put("type", "string"))
                    .put("translation", JSONObject().put("type", "string"))
                    .put("summary", JSONObject().put("type", "string"))
                    .put("replies", JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")).put("maxItems", 3)),
            )
            .put("required", JSONArray().put("lang").put("translation").put("summary").put("replies"))

        val out = Llm.json(ctx, system, user, schema)
        val replies = out.optJSONArray("replies")?.let { a -> (0 until a.length()).map { a.optString(it).trim() } }
            .orEmpty().filter { it.isNotEmpty() && it.length <= 40 }.distinct().take(3)
        val lang = out.optString("lang").trim().lowercase()
        val mine = Locale.getDefault().language.lowercase()
        // Only keep a translation that really is one (another language, and different text).
        val translation = out.optString("translation").trim()
            .takeIf { it.isNotEmpty() && lang.isNotEmpty() && lang != mine && !it.equals(n.text.trim(), ignoreCase = true) }
            .orEmpty()
        val summary = out.optString("summary").trim().takeIf { p.aiSummaries && it.length in 3..120 }.orEmpty()
        return Result(n.key, if (canReply) replies else emptyList(), summary, translation, lang)
    }

    /**
     * A cheap guess before asking Gemini: a different script than the phone's language, or Latin-script
     * text with few of the phone language's everyday words.
     */
    fun maybeForeign(text: String): Boolean {
        val t = text.trim()
        if (t.length < 4) return false
        val letters = t.filter { it.isLetter() }
        if (letters.isEmpty()) return false
        val latin = letters.count { it.code < 0x250 }
        val phoneLatin = Locale.getDefault().language in LATIN_LANGS
        // Mostly another script (Arabic, Cyrillic, CJK, Devanagari…) when the phone is Latin, or vice versa.
        if (phoneLatin && latin < letters.length * 0.6) return true
        if (!phoneLatin && latin > letters.length * 0.6) return true
        if (Locale.getDefault().language != "en") return false
        val words = t.lowercase().split(Regex("[^\\p{L}']+")).filter { it.length > 1 }
        if (words.size < 3) return false
        val common = words.count { it in ENGLISH_WORDS }
        return common * 5 < words.size
    }

    private val LATIN_LANGS = setOf(
        "en", "es", "fr", "de", "it", "pt", "nl", "sv", "no", "nb", "da", "fi", "pl", "cs", "sk", "ro", "hu", "tr",
        "id", "ms", "vi", "tl", "sw", "hr", "sl", "lt", "lv", "et", "sq", "ga", "cy", "is",
    )

    private val ENGLISH_WORDS = setOf(
        "the", "and", "you", "are", "is", "it", "to", "of", "in", "on", "for", "at", "be", "we", "i'm", "im", "my",
        "me", "with", "this", "that", "have", "do", "not", "can", "what", "when", "how", "will", "your", "so", "u",
        "ok", "yes", "no", "just", "got", "go", "get", "lol", "now", "today", "tonight", "see", "all", "if", "was",
        "out", "up", "too", "here", "there", "i", "a", "an", "but", "or", "from", "they", "he", "she", "him", "her",
        "did", "dont", "don't", "its", "it's", "call", "let", "know", "about", "time", "come", "love", "good",
    )
}
