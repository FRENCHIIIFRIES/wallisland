package com.wallisland.island

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Searching the web for an answer: Groq's built-in browser search (with the GPT-OSS models) or Google
 * Search grounding with Gemini, whichever AI is set up. Comes back as a couple of sentences to say out
 * loud, plus the pages it used.
 */
object Web {
    class Answer(val text: String, val sources: List<String>)

    /** Blocking: call off the main thread. [earlier]: the conversation so far, for follow-ups. */
    fun answer(ctx: Context, question: String, earlier: String = ""): Answer {
        val today = java.text.DateFormat.getDateInstance(java.text.DateFormat.FULL).format(java.util.Date())
        val name = Prefs(ctx).wakeName
        val system = "You are $name, a voice assistant on someone's phone. Search the web for what they ask, then " +
            "answer in at most three short sentences of plain spoken English (or the language they used): no lists, " +
            "no links, no markdown, no citation marks. Give the actual answer (numbers, names, times), not advice " +
            "to look it up. Today is $today. Write the final answer after the word ANSWER: on its own line."
        val user = if (earlier.isBlank()) question else "Earlier in this conversation:\n$earlier\n\nNow: $question"
        return when (Llm.provider(ctx)) {
            Llm.Provider.GROQ -> Groq.search(ctx, system, user)
            Llm.Provider.GEMINI -> Gemini.search(ctx, system, user)
            null -> throw Gemini.GeminiException("Searching needs a Groq or Google key")
        }.let { Answer(clean(it.first), it.second.distinct().take(3)) }
    }

    /** The spoken part: after "ANSWER:", without citation marks or markdown. */
    fun clean(raw: String): String {
        var t = raw
        val i = t.lastIndexOf("ANSWER:")
        if (i >= 0) t = t.substring(i + 7)
        else t.split(Regex("\\n\\s*\\n")).lastOrNull { it.isNotBlank() }?.let { t = it }
        return t
            .replace(Regex("【[^】]*】"), "")
            .replace(Regex("\\[\\d+(†[^\\]]*)?]"), "")
            .replace(Regex("https?://\\S+"), "")
            .replace(Regex("[*_`#>]+"), "")
            .replace(Regex("\\s+"), " ")
            .replace(" .", ".").replace(" ,", ",")
            .trim()
    }

    /** Every "url" anywhere in a JSON tree, plus any links written in [text]. */
    fun urls(json: Any?, text: String = ""): List<String> {
        val out = ArrayList<String>()
        fun walk(v: Any?) {
            when (v) {
                is JSONObject -> v.keys().forEach { k ->
                    val x = v.opt(k)
                    if ((k == "url" || k == "uri") && x is String && x.startsWith("http")) out += x else walk(x)
                }
                is JSONArray -> for (i in 0 until v.length()) walk(v.opt(i))
            }
        }
        walk(json)
        Regex("https?://[^\\s)\\]】>\"']+").findAll(text).forEach { out += it.value.trimEnd('.', ',') }
        return out.distinct()
    }
}
