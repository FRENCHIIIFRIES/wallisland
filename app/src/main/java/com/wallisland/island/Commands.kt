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
            ALARM, NAVIGATE, PLAY_SEARCH, TEXT, READ_MESSAGES, REPLY, TIME, DATE, BATTERY, WIFI, BLUETOOTH, NEXT_EVENT,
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

        /** Look it up on the web and answer (done by the assistant, which shows the search). */
        data class Web(val query: String) : Outcome()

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
        if (Regex("^(what('s| is) the time|what time is it|tell me the time|the time)\\??$").matches(t) || has("what time is it")) {
            return Action(Action.Kind.TIME)
        }
        if (has("what's the date", "what is the date", "what day is it", "today's date", "what's today")) return Action(Action.Kind.DATE)
        if (has("battery") && !has("saver", "saving")) return Action(Action.Kind.BATTERY)
        if (has("wifi", "wi-fi", "wi fi")) return Action(Action.Kind.WIFI)
        if (has("bluetooth")) return Action(Action.Kind.BLUETOOTH)
        alarm(t)?.let { return it }
        Regex("^(?:navigate|directions|take me|drive me|get me|how do i get|show me the way)(?: to)? (.+)$").find(t)?.let {
            return Action(Action.Kind.NAVIGATE, text = original(raw, it.groupValues[1]))
        }
        if (has("my next event", "next meeting", "my calendar", "my schedule", "on my calendar", "what's on today")) {
            return Action(Action.Kind.NEXT_EVENT)
        }
        Regex("^what did (.+?) (?:say|send|text|write)").find(t)?.let {
            return Action(Action.Kind.READ_MESSAGES, text = original(raw, it.groupValues[1]))
        }
        if (has("read my messages", "read my notifications", "read messages", "any messages", "any new messages", "new messages")) {
            return Action(Action.Kind.READ_MESSAGES)
        }
        Regex("^reply(?: to (.+?))? (?:saying|with|that) (.+)$").find(t)?.let {
            return Action(Action.Kind.REPLY, text = original(raw, it.groupValues[1]) + "|" + original(raw, it.groupValues[2]))
        }
        Regex("^(?:send (?:a )?(?:text|message|text message) to|text|message) (.+?) (?:saying|that) (.+)$").find(t)?.let {
            return Action(Action.Kind.TEXT, text = original(raw, it.groupValues[1]) + "|" + original(raw, it.groupValues[2]))
        }
        Regex("^(?:text|message) (\\S+) (.+)$").find(t)?.let {
            return Action(Action.Kind.TEXT, text = original(raw, it.groupValues[1]) + "|" + original(raw, it.groupValues[2]))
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
        if (Regex("^(play|resume|continue)( the)?( music| song| something)?$").matches(t)) return Action(Action.Kind.PLAY)
        Regex("^(?:play|put on) (.+)$").find(t)?.let { return Action(Action.Kind.PLAY_SEARCH, text = original(raw, it.groupValues[1])) }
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

    /** "Wake me up at 7", "set an alarm for 6:30 am", "alarm at 7 pm": minutes after midnight. */
    private fun alarm(t: String): Action? {
        if (!Regex("\\b(alarm|wake me)\\b").containsMatchIn(t)) return null
        val m = Regex("(\\d{1,2})(?:[:. ](\\d{2}))?\\s*(a\\.?m\\.?|p\\.?m\\.?)?").find(t) ?: return null
        var h = m.groupValues[1].toIntOrNull() ?: return null
        val min = m.groupValues[2].toIntOrNull() ?: 0
        val ampm = m.groupValues[3].replace(".", "")
        if (ampm == "pm" && h < 12) h += 12
        if (ampm == "am" && h == 12) h = 0
        if (h > 23 || min > 59) return null
        return Action(Action.Kind.ALARM, h * 60 + min)
    }

    private fun percent(t: String): Int? =
        Regex("(\\d{1,3})\\s*(%|percent)?").find(t)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(0, 100)

    /**
     * Ask the AI to map a request to an action, or answer it. Blocking. [earlier]: the conversation so far
     * ("You: …" / "Assistant: …" lines), so follow-ups like "and tomorrow?" make sense.
     */
    fun askAi(ctx: Context, said: String, earlier: String = ""): Action? {
        val kinds = Action.Kind.values().joinToString(", ") { it.name }
        val name = Prefs(ctx).wakeName
        val system = """
            You are $name, a voice assistant living in a phone's status-bar island. Turn what the person says into
            one action, as JSON. Actions: $kinds.
            - number: seconds for TIMER; 0-100 for VOLUME or BRIGHTNESS; minutes after midnight for ALARM (7:30 am
              is 450, 7 pm is 1140); otherwise 0.
            - text: the note for NOTE; the app for OPEN_APP; the contact for CALL; the search for SEARCH; the place
              for NAVIGATE; the song, artist or playlist for PLAY_SEARCH; "name|message" for TEXT and REPLY (name
              may be empty for REPLY, meaning the latest message); a name or empty for READ_MESSAGES; the label for
              ALARM; and for ANSWER the answer itself.
            Prefer ANSWER whenever you can: general knowledge, history, science, maths, conversions, definitions,
            how-to, advice, recommendations and chat. Reply in the language they used, in at most three short
            spoken sentences, plain text, friendly. Searching is slow, so use SEARCH only for things that change
            or are recent: news, live scores and results, weather somewhere other than here, prices, opening
            hours, schedules, or events after your knowledge.
            Today is ${java.text.DateFormat.getDateInstance(java.text.DateFormat.FULL).format(java.util.Date())}.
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
        val user = if (earlier.isBlank()) said else "Earlier in this conversation:\n$earlier\n\nNow they say: $said"
        val out = Llm.json(ctx, system, user, schema)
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
            Action.Kind.SEARCH -> if (Llm.hasKey(ctx) && a.text.isNotBlank()) {
                Outcome.Web(a.text)
            } else {
                start(ctx, Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, a.text))
                Outcome.Done("Searching “${a.text}”")
            }
            Action.Kind.TIME -> Outcome.Answer("It's " + java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date()) + ".")
            Action.Kind.DATE -> Outcome.Answer("It's " + java.text.SimpleDateFormat("EEEE d MMMM", Locale.getDefault()).format(java.util.Date()) + ".")
            Action.Kind.BATTERY -> {
                val level = svc?.batteryLevel() ?: -1
                if (level < 0) Outcome.Unknown
                else Outcome.Answer("$level%" + if (svc?.isCharging() == true) ", charging." else ".")
            }
            Action.Kind.WIFI -> {
                start(ctx, Intent(if (android.os.Build.VERSION.SDK_INT >= 29) android.provider.Settings.Panel.ACTION_WIFI else android.provider.Settings.ACTION_WIFI_SETTINGS))
                Outcome.Done("Wi-Fi")
            }
            Action.Kind.BLUETOOTH -> {
                start(ctx, Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS))
                Outcome.Done("Bluetooth")
            }
            Action.Kind.ALARM -> {
                val h = (a.number / 60).coerceIn(0, 23)
                val m = (a.number % 60).coerceIn(0, 59)
                start(
                    ctx,
                    Intent(android.provider.AlarmClock.ACTION_SET_ALARM)
                        .putExtra(android.provider.AlarmClock.EXTRA_HOUR, h)
                        .putExtra(android.provider.AlarmClock.EXTRA_MINUTES, m)
                        .putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true)
                        .apply { if (a.text.isNotBlank()) putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, a.text) },
                )
                val cal = java.util.Calendar.getInstance().apply { set(java.util.Calendar.HOUR_OF_DAY, h); set(java.util.Calendar.MINUTE, m) }
                Outcome.Done("Alarm · " + java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(cal.time))
            }
            Action.Kind.NAVIGATE -> {
                if (a.text.isBlank()) return Outcome.Unknown
                val q = android.net.Uri.encode(a.text)
                if (!start(ctx, Intent(Intent.ACTION_VIEW, android.net.Uri.parse("google.navigation:q=$q")))) {
                    start(ctx, Intent(Intent.ACTION_VIEW, android.net.Uri.parse("geo:0,0?q=$q")))
                }
                Outcome.Done("Directions to ${a.text}")
            }
            Action.Kind.PLAY_SEARCH -> playSearch(ctx, a.text)
            Action.Kind.TEXT -> text(ctx, a.text)
            Action.Kind.READ_MESSAGES -> readMessages(a.text)
            Action.Kind.REPLY -> reply(ctx, a.text)
            Action.Kind.NEXT_EVENT -> nextEvent(ctx)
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
            .map { it to it.loadLabel(pm).toString() }
        val best = bestApp(want, apps.map { it.second })?.let { label -> apps.first { it.second == label } }
            ?: return Outcome.Done("No app called “$name”")
        val launch = pm.getLaunchIntentForPackage(best.first.activityInfo.packageName) ?: return Outcome.Unknown
        start(ctx, launch)
        return Outcome.Done("Opening ${best.second}")
    }

    /**
     * The app label that best matches what was heard. Spelling first ("spotify" in "Spotify"), then sound,
     * because speech recognition writes "open cloud" for "open Claude" and "what's up" for "WhatsApp".
     */
    fun bestApp(heard: String, labels: List<String>): String? {
        val want = heard.lowercase(Locale.ROOT).trim()
        if (want.isEmpty()) return null
        labels.filter { val l = it.lowercase(Locale.ROOT); l == want }.firstOrNull()?.let { return it }
        labels.filter { val l = it.lowercase(Locale.ROOT); l.contains(want) || want.contains(l) }
            .minByOrNull { kotlin.math.abs(it.length - want.length) }?.let { return it }
        val squash = want.filter { it.isLetterOrDigit() }
        val sound = soundex(squash)
        data class Score(val label: String, val cost: Int)
        val scored = labels.mapNotNull { label ->
            val l = label.lowercase(Locale.ROOT)
            val lSquash = l.filter { it.isLetterOrDigit() }
            val firstWord = l.split(' ').first().filter { it.isLetterOrDigit() }
            val edit = minOf(distance(squash, lSquash), distance(squash, firstWord))
            val allowed = maxOf(1, squash.length / 3)
            when {
                edit <= allowed -> Score(label, edit)
                squash.length >= 4 && (soundex(lSquash) == sound || soundex(firstWord) == sound) -> Score(label, allowed + 1)
                else -> null
            }
        }
        return scored.minByOrNull { it.cost }?.label
    }

    /** Soundex: words that sound alike get the same code ("cloud" and "Claude" are both C430). */
    private fun soundex(word: String): String {
        val t = word.lowercase(Locale.ROOT).filter { it in 'a'..'z' }
        if (t.isEmpty()) return ""
        fun code(c: Char) = when (c) {
            'b', 'f', 'p', 'v' -> '1'
            'c', 'g', 'j', 'k', 'q', 's', 'x', 'z' -> '2'
            'd', 't' -> '3'
            'l' -> '4'
            'm', 'n' -> '5'
            'r' -> '6'
            else -> '0'
        }
        val out = StringBuilder().append(t[0].uppercaseChar())
        var last = code(t[0])
        for (c in t.drop(1)) {
            val k = code(c)
            if (k != '0' && k != last) out.append(k)
            if (c != 'h' && c != 'w') last = k
            if (out.length == 4) break
        }
        while (out.length < 4) out.append('0')
        return out.toString()
    }

    private fun distance(a: String, b: String): Int {
        val d = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) d[i][0] = i
        for (j in 0..b.length) d[0][j] = j
        for (i in 1..a.length) for (j in 1..b.length) {
            d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
        }
        return d[a.length][b.length]
    }

    /** Looks the name up in contacts and opens the dialler with their number, one tap from calling. */
    private fun call(ctx: Context, name: String): Outcome {
        if (ctx.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return Outcome.NeedContacts(name)
        }
        val hit = lookup(ctx, name) ?: return Outcome.Done("No contact called “$name”")
        start(ctx, Intent(Intent.ACTION_DIAL, android.net.Uri.parse("tel:" + android.net.Uri.encode(hit.second))))
        return Outcome.Done("Calling ${hit.first}")
    }

    /** A contact's name and number, best match first ("mum", "my brother", "Lucía"). */
    private fun lookup(ctx: Context, name: String): Pair<String, String>? {
        val who = name.trim().removePrefix("my ")
        val cols = arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER)
        return try {
            ctx.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI, cols,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?", arrayOf("%$who%"),
                "${ContactsContract.CommonDataKinds.Phone.TIMES_CONTACTED} DESC",
            )?.use { c -> if (c.moveToFirst()) c.getString(0) to c.getString(1) else null }
        } catch (_: Exception) {
            null
        }
    }

    private fun start(ctx: Context, i: Intent): Boolean = try {
        ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: Exception) {
        false
    }

    /** "Play Blinding Lights": in Spotify, else YouTube Music, else whatever music app answers. */
    private fun playSearch(ctx: Context, what: String): Outcome {
        if (what.isBlank()) return Outcome.Unknown
        val q = what.replace(Regex("\\s+on (spotify|youtube music|youtube)$", RegexOption.IGNORE_CASE), "").trim()
        val pm = ctx.packageManager
        val apps = listOf("com.spotify.music", "com.google.android.apps.youtube.music")
        val app = apps.firstOrNull { pm.getLaunchIntentForPackage(it) != null }
        val i = Intent(android.provider.MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
            .putExtra(SearchManager.QUERY, q)
            .putExtra(android.provider.MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
        if (app != null) i.setPackage(app)
        if (!start(ctx, i)) {
            start(ctx, Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://music.youtube.com/search?q=" + android.net.Uri.encode(q))))
        }
        return Outcome.Done("Playing $q")
    }

    /** "Text mum I'm late": the message app opens with it written, one tap from sending. */
    private fun text(ctx: Context, spec: String): Outcome {
        val who = spec.substringBefore('|').trim()
        val msg = spec.substringAfter('|', "").trim()
        if (who.isEmpty()) return Outcome.Unknown
        if (ctx.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return Outcome.NeedContacts(who)
        }
        val hit = lookup(ctx, who) ?: return Outcome.Done("No contact called “$who”")
        start(ctx, Intent(Intent.ACTION_SENDTO, android.net.Uri.parse("smsto:" + android.net.Uri.encode(hit.second))).putExtra("sms_body", msg))
        return Outcome.Done("Message to ${hit.first} ready: tap send")
    }

    /** The newest notifications (or one person's), read out. */
    private fun readMessages(who: String): Outcome {
        val all = IslandHub.history.toList()
        val pick = if (who.isBlank()) all else all.filter { it.title.contains(who, ignoreCase = true) }
        if (pick.isEmpty()) return Outcome.Answer(if (who.isBlank()) "No new messages." else "Nothing from $who just now.")
        val lines = pick.take(3).joinToString(" ") { n ->
            val from = n.title.ifBlank { n.appName }
            "$from on ${n.appName}: ${n.text.take(140)}."
        }
        return Outcome.Answer(lines)
    }

    /** "Reply to Lucía saying on my way": through the message's own reply button. */
    private fun reply(ctx: Context, spec: String): Outcome {
        val who = spec.substringBefore('|').trim()
        val msg = spec.substringAfter('|', "").trim()
        if (msg.isEmpty()) return Outcome.Unknown
        val n = IslandHub.history.firstOrNull { n ->
            n.actions.any { it.reply != null } && (who.isBlank() || n.title.contains(who, ignoreCase = true))
        } ?: return Outcome.Done(if (who.isBlank()) "No message to reply to" else "No message from $who to reply to")
        val a = n.actions.first { it.reply != null }
        val input = a.reply ?: return Outcome.Unknown
        return try {
            val fill = Intent()
            val results = android.os.Bundle().apply { putCharSequence(input.resultKey, msg) }
            android.app.RemoteInput.addResultsToIntent(arrayOf(input), fill, results)
            a.intent.send(ctx, 0, fill)
            Outcome.Done("Sent to ${n.title.ifBlank { n.appName }}: $msg")
        } catch (_: Exception) {
            Outcome.Done("Couldn't send that reply")
        }
    }

    /** What's next on the calendar in the coming two days. */
    @android.annotation.SuppressLint("MissingPermission") // Checked first.
    private fun nextEvent(ctx: Context): Outcome {
        if (ctx.checkSelfPermission(android.Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) {
            return Outcome.Answer("I can't see your calendar yet. Turn on Calendar events in Wallisland's settings.")
        }
        val now = System.currentTimeMillis()
        val uri = android.provider.CalendarContract.Instances.CONTENT_URI.buildUpon().also {
            android.content.ContentUris.appendId(it, now)
            android.content.ContentUris.appendId(it, now + 2 * 24 * 3600_000L)
        }.build()
        val found = try {
            ctx.contentResolver.query(
                uri,
                arrayOf(android.provider.CalendarContract.Instances.TITLE, android.provider.CalendarContract.Instances.BEGIN, android.provider.CalendarContract.Instances.ALL_DAY),
                "${android.provider.CalendarContract.Instances.VISIBLE} = 1", null,
                "${android.provider.CalendarContract.Instances.BEGIN} ASC",
            )?.use { c -> if (c.moveToFirst()) Triple(c.getString(0) ?: "An event", c.getLong(1), c.getInt(2) == 1) else null }
        } catch (_: Exception) {
            null
        } ?: return Outcome.Answer("Nothing on your calendar in the next two days.")
        val day = if (android.text.format.DateUtils.isToday(found.second)) "today" else "tomorrow"
        val time = if (found.third) "all day" else "at " + java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(found.second))
        return Outcome.Answer("${found.first}, $day $time.")
    }
}
