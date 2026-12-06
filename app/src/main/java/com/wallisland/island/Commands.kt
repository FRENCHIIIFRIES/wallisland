package com.wallisland.island

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.SystemClock
import android.provider.ContactsContract
import android.view.KeyEvent
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * What you can say to the island. Everyday commands are matched on the phone, instantly and offline;
 * anything else goes to Gemini (with a key), which either maps it to one of the same actions or answers
 * the question in a line or two.
 */
object Commands {
    /** One thing to do, from a rule or from Gemini. */
    data class Action(val kind: Kind, val number: Int = 0, val text: String = "") {
        enum class Kind {
            TIMER, STOPWATCH, STOP_TIMER, TORCH_ON, TORCH_OFF, PLAY, PAUSE, NEXT, PREVIOUS, VOLUME, VOLUME_UP,
            VOLUME_DOWN, MUTE, BRIGHTNESS, SILENT, VIBRATE, RING, NOTE, OPEN_APP, CALL, WEATHER, SONG, SEARCH, ANSWER,
        }
    }

    /** How it went, for the voice card. */
    sealed class Outcome {
        /** Done; show this line and close. */
        data class Done(val say: String) : Outcome()

        /** A spoken answer to keep on screen. */
        data class Answer(val text: String) : Outcome()

        /** Switch to listening for a song. */
        object Song : Outcome()

        /** Calling someone needs the contacts permission first. */
        data class NeedContacts(val name: String) : Outcome()

        object Unknown : Outcome()
    }

    // ---- Understanding -----------------------------------------------------------------------------------

    /** The phone's own rules. Null when nothing matched. */
    private val STOP_WORDS = arrayOf(
        "stop", "cancel", "end", "clear", "off", "kill", "delete", "remove", "dismiss", "reset", "abort", "quit", "finish",
    )

    fun parse(raw: String): Action? {
        val t = raw.lowercase(Locale.ROOT).trim().removeSuffix(".").replace(Regex("\\s+"), " ")
        fun has(vararg w: String) = w.any { Regex("\\b$it\\b").containsMatchIn(t) }

        if (has("what song", "which song", "what's this song", "what is this song", "identify", "shazam", "name this song", "what's playing", "what is playing")) {
            return Action(Action.Kind.SONG)
        }
        // "Turn off the 10 minute timer", "cancel the timer", "timer off": stop it. A stop word before the timer
        // counts; one after it only if nothing says to set one ("set a timer to turn off the oven" sets one).
        fun stopping(noun: String): Boolean {
            val i = t.indexOf(noun)
            val before = if (i > 0) t.substring(0, i) else ""
            if (STOP_WORDS.any { Regex("\\b$it\\b").containsMatchIn(before) }) return true
            return has(*STOP_WORDS) && !has("set", "start", "make", "create", "add", "begin", "new", "another")
        }
        // Timers: "timer for 10 minutes", "set a 5 minute timer", "half an hour timer".
        if (has("timer", "timers")) {
            if (stopping("timer")) return Action(Action.Kind.STOP_TIMER)
            seconds(t)?.let { return Action(Action.Kind.TIMER, it) }
        }
        if (has("stopwatch")) {
            return Action(if (stopping("stopwatch")) Action.Kind.STOP_TIMER else Action.Kind.STOPWATCH)
        }
        if (has("torch", "flashlight", "flash light", "light")) {
            return Action(if (has("off", "disable", "stop")) Action.Kind.TORCH_OFF else Action.Kind.TORCH_ON)
        }
        if (has("brightness", "brighter", "dimmer", "screen dim", "darker")) {
            percent(t)?.let { return Action(Action.Kind.BRIGHTNESS, it) }
            return Action(Action.Kind.BRIGHTNESS, if (has("up", "brighter", "increase", "max")) 90 else 25)
        }
        if (has("volume", "louder", "quieter", "softer", "mute", "unmute")) {
            if (has("unmute")) return Action(Action.Kind.VOLUME, 50)
            if (has("mute")) return Action(Action.Kind.MUTE)
            percent(t)?.let { return Action(Action.Kind.VOLUME, it) }
            if (has("max", "full")) return Action(Action.Kind.VOLUME, 100)
            return Action(if (has("down", "quieter", "softer", "lower", "decrease")) Action.Kind.VOLUME_DOWN else Action.Kind.VOLUME_UP)
        }
        if (has("silent", "silence", "do not disturb")) return Action(Action.Kind.SILENT)
        if (has("vibrate")) return Action(Action.Kind.VIBRATE)
        if (has("ring mode", "sound on", "ringer on", "turn on sound")) return Action(Action.Kind.RING)
        if (Regex("^(next|skip)( song| track)?$").matches(t) || has("next song", "skip song", "skip this")) return Action(Action.Kind.NEXT)
        if (Regex("^(previous|back|go back)( song| track)?$").matches(t) || has("previous song", "last song")) return Action(Action.Kind.PREVIOUS)
        if (Regex("^(pause|stop)( the)?( music| song| playing)?$").matches(t) || has("pause music", "stop music")) return Action(Action.Kind.PAUSE)
        if (Regex("^(play|resume|continue)( the)?( music| song)?$").matches(t)) return Action(Action.Kind.PLAY)
        Regex("^(?:note|pin|remember|remind me(?: to)?|add a note)[: ]+(.+)$").find(t)?.let {
            return Action(Action.Kind.NOTE, text = original(raw, it.groupValues[1]))
        }
        Regex("^(?:open|launch|start) (.+)$").find(t)?.let { return Action(Action.Kind.OPEN_APP, text = it.groupValues[1]) }
        Regex("^(?:call|ring|phone|dial) (.+)$").find(t)?.let { return Action(Action.Kind.CALL, text = it.groupValues[1]) }
        if (has("weather", "temperature", "how hot", "how cold")) return Action(Action.Kind.WEATHER)
        Regex("^(?:search(?: for)?|google|look up) (.+)$").find(t)?.let { return Action(Action.Kind.SEARCH, text = it.groupValues[1]) }
        return null
    }

    /** The note as it was said (keeping capitals), from the lower-cased match. */
    private fun original(raw: String, lower: String): String {
        val i = raw.lowercase(Locale.ROOT).indexOf(lower)
        return (if (i >= 0) raw.substring(i, i + lower.length) else lower).trim().replaceFirstChar { it.uppercase() }
    }

    private val NUMBERS = mapOf(
        "a" to 1, "an" to 1, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6, "seven" to 7,
        "eight" to 8, "nine" to 9, "ten" to 10, "eleven" to 11, "twelve" to 12, "fifteen" to 15, "twenty" to 20,
        "thirty" to 30, "forty" to 40, "forty five" to 45, "fifty" to 50, "sixty" to 60, "ninety" to 90,
    )

    /** "10 minutes" → 600, "half an hour" → 1800, "1 hour 30 minutes" → 5400. */
    fun seconds(t: String): Int? {
        if (Regex("\\bhalf (an|a) hour\\b").containsMatchIn(t)) return 1800
        var total = 0
        val unit = Regex("(\\d+|${NUMBERS.keys.sortedByDescending { it.length }.joinToString("|")})\\s*-?\\s*(hours?|hrs?|minutes?|mins?|seconds?|secs?)\\b")
        for (m in unit.findAll(t)) {
            val n = m.groupValues[1].toIntOrNull() ?: NUMBERS[m.groupValues[1]] ?: continue
            total += n * when {
                m.groupValues[2].startsWith("h") -> 3600
                m.groupValues[2].startsWith("m") -> 60
                else -> 1
            }
        }
        return total.takeIf { it > 0 }
    }

    private fun percent(t: String): Int? =
        Regex("(\\d{1,3})\\s*(%|percent)?").find(t)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(0, 100)

    /** Ask Gemini to map a request to an action, or answer it. Blocking. */
    fun askAi(ctx: Context, said: String): Action? {
        val kinds = Action.Kind.values().joinToString(", ") { it.name }
        val system = """
            You turn a spoken request to a phone's status-bar island into one action, as JSON.
            Actions: $kinds.
            - number: seconds for TIMER; 0-100 for VOLUME or BRIGHTNESS; otherwise 0.
            - text: the note for NOTE, the app name for OPEN_APP, the contact name for CALL, the query for SEARCH,
              and for ANSWER the answer itself.
            Use ANSWER for questions you can answer directly (facts, maths, conversions, short advice): reply in the
            language of the request, in at most two short sentences, plain text. Use SEARCH for things that need
            live information you don't have (news, scores, opening hours). Today is ${java.text.DateFormat.getDateInstance(java.text.DateFormat.FULL).format(java.util.Date())}.
        """.trimIndent()
        val schema = JSONObject()
            .put("type", "object")
            .put(
                "properties",
                JSONObject()
                    .put("action", JSONObject().put("type", "string").put("enum", JSONArray(Action.Kind.values().map { it.name })))
                    .put("number", JSONObject().put("type", "integer"))
                    .put("text", JSONObject().put("type", "string")),
            )
            .put("required", JSONArray().put("action").put("number").put("text"))
        val out = Llm.json(ctx, system, said, schema)
        val kind = Action.Kind.values().firstOrNull { it.name == out.optString("action") } ?: return null
        return Action(kind, out.optInt("number"), out.optString("text").trim())
    }

    // ---- Doing ---------------------------------------------------------------------------------------------

    fun run(ctx: Context, a: Action): Outcome {
        val svc = IslandService.current
        return when (a.kind) {
            Action.Kind.TIMER -> {
                val s = a.number.coerceIn(1, 24 * 3600)
                svc?.startTimer(s * 1000L) ?: return notRunning()
                Outcome.Done("Timer · ${durationText(s)}")
            }
            Action.Kind.STOPWATCH -> { svc?.startStopwatch() ?: return notRunning(); Outcome.Done("Stopwatch started") }
            Action.Kind.STOP_TIMER -> {
                val s = svc ?: return notRunning()
                val q = s.quickState()
                if (!q.focusOn && !q.stopwatchOn) return Outcome.Done("No timer is running")
                s.stopTimers()
                Outcome.Done(if (q.focusOn) "Timer off" else "Stopwatch stopped")
            }
            Action.Kind.TORCH_ON, Action.Kind.TORCH_OFF -> {
                val s = svc ?: return notRunning()
                val want = a.kind == Action.Kind.TORCH_ON
                if (s.quickState().torch != want) s.quickAction(IslandView.Quick.TORCH)
                Outcome.Done(if (want) "Torch on" else "Torch off")
            }
            Action.Kind.PLAY -> media(ctx, KeyEvent.KEYCODE_MEDIA_PLAY, "Playing")
            Action.Kind.PAUSE -> media(ctx, KeyEvent.KEYCODE_MEDIA_PAUSE, "Paused")
            Action.Kind.NEXT -> media(ctx, KeyEvent.KEYCODE_MEDIA_NEXT, "Next song")
            Action.Kind.PREVIOUS -> media(ctx, KeyEvent.KEYCODE_MEDIA_PREVIOUS, "Previous song")
            Action.Kind.VOLUME, Action.Kind.MUTE, Action.Kind.VOLUME_UP, Action.Kind.VOLUME_DOWN -> {
                val am = ctx.getSystemService(AudioManager::class.java) ?: return Outcome.Unknown
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val now = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                val level = when (a.kind) {
                    Action.Kind.MUTE -> 0
                    Action.Kind.VOLUME_UP -> (now + (max + 4) / 5).coerceAtMost(max)
                    Action.Kind.VOLUME_DOWN -> (now - (max + 4) / 5).coerceAtLeast(0)
                    else -> (a.number.coerceIn(0, 100) * max + 50) / 100
                }
                svc?.setVolume(AudioManager.STREAM_MUSIC, level) ?: am.setStreamVolume(AudioManager.STREAM_MUSIC, level, 0)
                Outcome.Done("Volume ${level * 100 / max.coerceAtLeast(1)}%")
            }
            Action.Kind.BRIGHTNESS -> {
                val got = svc?.setBrightness(a.number.coerceIn(0, 100)) ?: return notRunning()
                if (got < 0) Outcome.Done("Allow \"change system settings\" first") else Outcome.Done("Brightness $got%")
            }
            Action.Kind.SILENT, Action.Kind.VIBRATE, Action.Kind.RING -> {
                val mode = when (a.kind) {
                    Action.Kind.SILENT -> AudioManager.RINGER_MODE_SILENT
                    Action.Kind.VIBRATE -> AudioManager.RINGER_MODE_VIBRATE
                    else -> AudioManager.RINGER_MODE_NORMAL
                }
                try {
                    ctx.getSystemService(AudioManager::class.java)?.ringerMode = mode
                } catch (_: SecurityException) {
                    return Outcome.Done("Silent needs Do Not Disturb access")
                }
                Outcome.Done(a.kind.name.lowercase().replaceFirstChar { it.uppercase() })
            }
            Action.Kind.NOTE -> {
                if (a.text.isBlank()) return Outcome.Unknown
                val p = Prefs(ctx)
                val had = p.pinnedNote.isNotBlank()
                p.pinnedNote = a.text.take(80)
                svc?.showNoteChange(pinned = true, had = had)
                Outcome.Done("Pinned: ${a.text}")
            }
            Action.Kind.OPEN_APP -> openApp(ctx, a.text)
            Action.Kind.CALL -> call(ctx, a.text)
            Action.Kind.WEATHER -> {
                svc?.peek()
                val w = Weather.now
                Outcome.Done(if (w != null) Weather.text(w) else "Checking the weather…")
            }
            Action.Kind.SONG -> Outcome.Song
            Action.Kind.SEARCH -> {
                start(ctx, Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, a.text))
                Outcome.Done("Searching “${a.text}”")
            }
            Action.Kind.ANSWER -> if (a.text.isBlank()) Outcome.Unknown else Outcome.Answer(a.text)
        }
    }

    private fun notRunning() = Outcome.Done("Turn the island on first")

    private fun durationText(s: Int) = when {
        s >= 3600 -> "${s / 3600}h ${(s % 3600) / 60}m".removeSuffix(" 0m")
        s >= 60 -> "${s / 60} min" + if (s % 60 != 0) " ${s % 60}s" else ""
        else -> "$s s"
    }

    private fun media(ctx: Context, code: Int, say: String): Outcome {
        val am = ctx.getSystemService(AudioManager::class.java) ?: return Outcome.Unknown
        val t = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
        am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0))
        return Outcome.Done(say)
    }

    /** The launcher app whose name best matches what was said. */
    private fun openApp(ctx: Context, name: String): Outcome {
        val want = name.lowercase(Locale.ROOT).removePrefix("the ").removeSuffix(" app").trim()
        if (want.isEmpty()) return Outcome.Unknown
        val pm = ctx.packageManager
        val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        val best = apps.map { it to it.loadLabel(pm).toString() }
            .filter { (_, label) -> label.lowercase(Locale.ROOT).contains(want) || want.contains(label.lowercase(Locale.ROOT)) }
            .minByOrNull { (_, label) -> kotlin.math.abs(label.length - want.length) }
            ?: return Outcome.Done("No app called “$name”")
        val launch = pm.getLaunchIntentForPackage(best.first.activityInfo.packageName) ?: return Outcome.Unknown
        start(ctx, launch)
        return Outcome.Done("Opening ${best.second}")
    }

    /** Looks the name up in contacts and opens the dialler with their number, one tap from calling. */
    private fun call(ctx: Context, name: String): Outcome {
        if (ctx.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return Outcome.NeedContacts(name)
        }
        val who = name.trim().removePrefix("my ")
        val cols = arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER)
        val hit = try {
            ctx.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI, cols,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?", arrayOf("%$who%"),
                "${ContactsContract.CommonDataKinds.Phone.TIMES_CONTACTED} DESC",
            )?.use { c -> if (c.moveToFirst()) c.getString(0) to c.getString(1) else null }
        } catch (_: Exception) {
            null
        } ?: return Outcome.Done("No contact called “$name”")
        start(ctx, Intent(Intent.ACTION_DIAL, android.net.Uri.parse("tel:" + android.net.Uri.encode(hit.second))))
        return Outcome.Done("Calling ${hit.first}")
    }

    private fun start(ctx: Context, i: Intent) {
        try {
            ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
        }
    }
}
