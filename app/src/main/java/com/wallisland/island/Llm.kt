package com.wallisland.island

import android.content.Context
import org.json.JSONObject

/** Whichever AI the user gave a key for: Groq or Google Gemini. */
object Llm {
    enum class Provider(val label: String) { GROQ("Groq"), GEMINI("Gemini") }

    fun provider(ctx: Context): Provider? {
        val p = Prefs(ctx)
        val groq = p.groqKey.isNotBlank()
        val gemini = p.geminiKey.isNotBlank()
        return when {
            p.aiProvider == "gemini" && gemini -> Provider.GEMINI
            p.aiProvider == "groq" && groq -> Provider.GROQ
            groq -> Provider.GROQ
            gemini -> Provider.GEMINI
            else -> null
        }
    }

    fun hasKey(ctx: Context) = provider(ctx) != null

    /** "Groq", "Gemini", or "AI" with no key. */
    fun name(ctx: Context) = provider(ctx)?.label ?: "AI"

    /** One structured answer from the chosen AI. Blocking: call off the main thread. */
    fun json(ctx: Context, system: String, user: String, schema: JSONObject): JSONObject = when (provider(ctx)) {
        Provider.GROQ -> Groq.json(ctx, system, user, schema)
        Provider.GEMINI -> Gemini.json(ctx, system, user, schema)
        null -> throw Gemini.GeminiException("No AI key")
    }
}
