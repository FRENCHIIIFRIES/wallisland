package com.wallisland.island

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.ContactsContract

/**
 * Teaching the speech recogniser your words. Whisper takes a "prompt" of words to expect, so each time the
 * island listens it's told the assistant's name, your apps, your contacts' names, and things you've said to
 * it before. That's how it gets your accent right more often over time: the more you use it, the more of
 * your own phrases it's primed with.
 */
object Vocab {
    private const val MAX_PHRASES = 20
    private var apps: List<String>? = null
    private var appsAt = 0L

    /** Something you said that it understood and acted on: remember it for next time. */
    fun learn(ctx: Context, phrase: String) {
        val p = phrase.trim().trimEnd('.', '?', '!')
        if (p.length < 3) return
        val prefs = Prefs(ctx)
        val list = prefs.heardPhrases.split('\n').filter { it.isNotBlank() && !it.equals(p, ignoreCase = true) }.toMutableList()
        list.add(0, p)
        prefs.heardPhrases = list.take(MAX_PHRASES).joinToString("\n")
    }

    /** Forget everything it learned. */
    fun forget(ctx: Context) {
        Prefs(ctx).heardPhrases = ""
    }

    fun learnedCount(ctx: Context) = Prefs(ctx).heardPhrases.split('\n').count { it.isNotBlank() }

    /** The words to prime Whisper with (it reads up to about 200 words of this). */
    fun prompt(ctx: Context): String {
        val prefs = Prefs(ctx)
        val parts = ArrayList<String>()
        parts += prefs.wakeName
        parts += appNames(ctx).take(40)
        parts += contactNames(ctx).take(30)
        val phrases = prefs.heardPhrases.split('\n').filter { it.isNotBlank() }
        val head = parts.distinct().joinToString(", ")
        val said = phrases.joinToString(". ")
        return (head + ". " + said).take(900)
    }

    private fun appNames(ctx: Context): List<String> {
        val now = System.currentTimeMillis()
        apps?.takeIf { now - appsAt < 10 * 60_000L }?.let { return it }
        val pm = ctx.packageManager
        val list = try {
            pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                .map { it.loadLabel(pm).toString() }
                .filter { it.length in 2..24 }
                .distinct()
                .sorted()
        } catch (_: Exception) {
            emptyList()
        }
        apps = list
        appsAt = now
        return list
    }

    private fun contactNames(ctx: Context): List<String> {
        if (ctx.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return emptyList()
        return try {
            ctx.contentResolver.query(
                ContactsContract.Contacts.CONTENT_URI,
                arrayOf(ContactsContract.Contacts.DISPLAY_NAME),
                null, null,
                "${ContactsContract.Contacts.TIMES_CONTACTED} DESC",
            )?.use { c ->
                val out = ArrayList<String>()
                while (c.moveToNext() && out.size < 30) c.getString(0)?.takeIf { it.isNotBlank() }?.let { out += it }
                out
            }.orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
    }
}
