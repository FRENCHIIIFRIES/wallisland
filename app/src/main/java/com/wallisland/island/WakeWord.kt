package com.wallisland.island

import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import org.vosk.Recognizer
import java.util.Locale

/**
 * The wake word: say the name ("Emma") and the island opens the assistant. Say more in the same breath
 * ("Emma, what's the weather in Paris") and it goes straight to answering.
 *
 * Listening is done on the phone by Vosk, a real speech recogniser, told to listen for nothing but the name
 * (everything else comes out as "unknown"), so a fan, music or a TV doesn't fool it the way simple sound
 * matching did. With a Groq key, each time it thinks it heard the name, Whisper double-checks that moment
 * (and writes down the rest of the sentence). It runs while the screen is on and the island is showing, and
 * pauses for calls, the camera or a recorder, and Battery Saver. Android shows its mic dot while it listens.
 */
class WakeWord(private val svc: IslandService) {
    private val main = Handler(Looper.getMainLooper())
    private val check = Runnable { update() }
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor()

    @Volatile private var running = false
    private var thread: Thread? = null

    /** Listening for the name right now. */
    @Volatile var listening = false
        private set

    /** What it's doing, for Settings. */
    @Volatile var log = "Off"
        private set

    /** What it last heard, for Settings and the test screen. */
    @Volatile var last = ""
        private set

    /** The test screen watches what it hears. */
    @Volatile var onHeard: ((String) -> Unit)? = null

    /** When the wake word last opened the assistant, so a false alarm can be noted. */
    private var wokeAt = 0L
    @Volatile private var falseAlarms = 0

    /** Starts or stops listening to match the settings and what's going on. Cheap: call it whenever. */
    fun update() {
        main.removeCallbacks(check)
        val prefs = Prefs(svc)
        if (!prefs.wakeWord) {
            stop()
            log = "Off"
            return
        }
        if (!VoskModel.ready(svc)) {
            stop()
            if (!VoskModel.downloading()) VoskModel.download(svc) { main.post { update() } }
            log = if (VoskModel.error.isNotEmpty() && !VoskModel.downloading()) VoskModel.error
            else "Downloading the speech model (40 MB)… ${VoskModel.progress.coerceAtLeast(0)}%"
            main.postDelayed(check, 1_000)
            return
        }
        val why = svc.wakeBlocked()
        if (why == null && !running) start()
        if (why != null && running) stop()
        if (why != null) log = "Paused: $why"
        // Some conditions (finished speaking, a call ended) don't announce themselves: look again soon.
        main.postDelayed(check, CHECK_MS)
    }

    /** Settings changed (name, sensitivity): start over with them. */
    fun reload() {
        stop()
        update()
    }

    fun stop() {
        running = false
        val t = thread
        thread = null
        // Let go of the mic before anyone else (the assistant) asks for it.
        if (t != null && t !== Thread.currentThread()) t.join(600)
        listening = false
    }

    private fun start() {
        if (svc.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            log = "Needs the microphone permission"
            return
        }
        val prefs = Prefs(svc)
        val name = prefs.wakeName.lowercase(Locale.ROOT).trim()
        if (!VoskModel.knows(svc, name)) {
            log = "“${prefs.wakeName}” isn't a word the listener knows: pick another name"
            return
        }
        // The microphone service has to be granted while one of our screens is up; this asks for it.
        if (!svc.ensureMicForWake()) {
            log = "Getting the microphone…"
            return
        }
        running = true
        val verify = prefs.wakeVerify && prefs.groqKey.isNotBlank()
        val minConf = when (prefs.wakeSensitivity) {
            0 -> 0.95
            2 -> 0.7
            else -> 0.85
        }
        thread = Thread { loop(name, prefs.wakeName, verify, minConf) }.apply {
            this.name = "wake-word"
            start()
        }
    }

    @android.annotation.SuppressLint("MissingPermission") // Checked in start().
    private fun loop(name: String, shown: String, verify: Boolean, minConf: Double) {
        val rec = try {
            Recognizer(VoskModel.load(svc), RATE.toFloat(), JSONObject.quote(name).let { "[$it, \"[unk]\"]" }).apply { setWords(true) }
        } catch (e: Exception) {
            log = "Couldn't start the listener (${e.message})"
            running = false
            return
        }
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val mic = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 6400))
        } catch (_: Exception) {
            null
        }
        if (mic == null || mic.state != AudioRecord.STATE_INITIALIZED) {
            mic?.release()
            rec.close()
            log = "Couldn't open the microphone"
            running = false
            return
        }
        // The last few seconds of sound, to send the moment (and the rest of the sentence) to Whisper.
        val ring = ShortArray(RATE * RING_SECONDS)
        var fed = 0L
        val buf = ShortArray(1600)
        var zeros = 0
        try {
            mic.startRecording()
            listening = true
            log = "Listening for “$shown”" + if (verify) ", checked by Groq" else ""
            while (running) {
                val n = mic.read(buf, 0, buf.size)
                if (n <= 0) continue
                var allZero = true
                for (i in 0 until n) {
                    if (buf[i].toInt() != 0) allZero = false
                    ring[((fed + i) % ring.size).toInt()] = buf[i]
                }
                fed += n
                zeros = if (allZero) zeros + n else 0
                if (zeros > RATE * 3) log = "Hearing only silence: the phone is keeping the mic from the island. Open Wallisland once."
                if (!rec.acceptWaveForm(buf, n)) continue
                val hit = parse(rec.result, name, minConf) ?: continue
                if (hit.atStart) {
                    // The name: check it (and write down anything said after it) before waking.
                    var from = (hit.start * RATE).toLong() - RATE / 5
                    var to = maxOf((hit.end * RATE).toLong(), (hit.uttEnd * RATE).toLong()) + RATE / 4
                    // If the timings don't line up with what's in the buffer, take the last few seconds.
                    if (to <= from || to > fed + RATE || from < fed - ring.size) {
                        to = fed
                        from = fed - RATE * 3
                    }
                    val clip = slice(ring, fed, from, to.coerceAtMost(fed))
                    if (!verify) {
                        woke("")
                        break
                    }
                    val said = try {
                        Groq.transcribe(svc, SongId.wav(bytes(clip), RATE), whisperLanguage())
                    } catch (_: Exception) {
                        null
                    }
                    when {
                        // No connection: trust the recogniser.
                        said == null -> { woke(""); break }
                        saysName(said, name) -> { woke(afterName(said, name)); break }
                        else -> {
                            last = "ignored “${said.take(30)}”"
                            onHeard?.invoke("Heard “$shown”? Groq says it was “$said”, so it stayed asleep.")
                        }
                    }
                }
            }
        } catch (_: Exception) {
            log = "The microphone stopped"
        } finally {
            try {
                mic.stop()
            } catch (_: Exception) {
            }
            mic.release()
            rec.close()
            listening = false
            running = false
        }
    }

    private class Hit(val start: Double, val end: Double, val uttEnd: Double, val atStart: Boolean)

    /** The name in a recogniser result (sure enough), or null; notes what was heard either way. */
    private fun parse(json: String, name: String, minConf: Double): Hit? {
        val o = try {
            JSONObject(json)
        } catch (_: Exception) {
            return null
        }
        val words = o.optJSONArray("result") ?: return null
        if (words.length() == 0) return null
        var hit: Hit? = null
        val heard = StringBuilder()
        val uttEnd = words.optJSONObject(words.length() - 1)?.optDouble("end") ?: 0.0
        for (i in 0 until words.length()) {
            val w = words.optJSONObject(i) ?: continue
            val word = w.optString("word")
            heard.append(if (word == "[unk]") "…" else word).append(' ')
            if (hit == null && word == name && w.optDouble("conf") >= minConf) {
                // The name should open the sentence ("Emma, …"), not turn up in the middle of one.
                hit = Hit(w.optDouble("start"), w.optDouble("end"), uttEnd, atStart = i <= 1)
            }
        }
        val text = heard.toString().trim().replace(Regex("(… ?)+"), "… ")
        last = if (hit != null) "heard “${text.trim()}”" else "last heard something else"
        onHeard?.invoke(
            when {
                hit?.atStart == true -> "✓ Heard the name."
                hit != null -> "Heard the name mid-sentence, so it stayed asleep."
                else -> "Something else (no name)."
            },
        )
        return hit
    }

    private fun woke(command: String) {
        last = "woke" + if (command.isNotBlank()) " for “${command.take(30)}”" else ""
        onHeard?.invoke("✓ Woke" + if (command.isNotBlank()) ": “$command”" else ".")
        main.post {
            stop()
            wokeAt = android.os.SystemClock.elapsedRealtime()
            Haptics.tick(svc)
            svc.wakeHeard(command)
        }
    }

    /** The assistant opened by the wake word heard nothing: probably a false alarm. */
    fun falseAlarm() {
        if (android.os.SystemClock.elapsedRealtime() - wokeAt > 20_000) return
        wokeAt = 0L
        falseAlarms++
    }

    /** It woke and you did talk to it. */
    fun confirmed() {
        wokeAt = 0L
    }

    private fun whisperLanguage(): String? = Locale.getDefault().language.takeIf { it.length == 2 }

    companion object {
        private const val RATE = 16_000
        private const val RING_SECONDS = 12
        private const val CHECK_MS = 3_000L

        /** Samples [from, to) of the stream (counted from the start), out of the ring buffer. */
        private fun slice(ring: ShortArray, fed: Long, from: Long, to: Long): ShortArray {
            val start = maxOf(from, fed - ring.size, 0L)
            val end = maxOf(start, minOf(to, fed))
            return ShortArray((end - start).toInt()) { ring[((start + it) % ring.size).toInt()] }
        }

        private fun bytes(pcm: ShortArray): ByteArray {
            val out = ByteArray(pcm.size * 2)
            for (i in pcm.indices) {
                val v = pcm[i].toInt()
                out[i * 2] = (v and 0xFF).toByte()
                out[i * 2 + 1] = (v shr 8 and 0xFF).toByte()
            }
            return out
        }

        /** Whether Whisper's [text] contains the [name] (allowing for a letter or two: "Ema", "Emmah"). */
        fun saysName(text: String, name: String): Boolean = nameIndex(text, name) >= 0

        /** What was said after the name ("Emma, what's the weather" → "what's the weather"). */
        fun afterName(text: String, name: String): String {
            val words = text.split(Regex("\\s+")).filter { it.isNotBlank() }
            val i = nameIndex(text, name)
            if (i < 0) return ""
            return words.drop(i + 1).joinToString(" ").trim().trimStart(',', '.', '!', '?', ' ').trim()
        }

        private fun nameIndex(text: String, name: String): Int {
            val want = name.lowercase().filter { it.isLetter() }
            if (want.isEmpty()) return -1
            val words = text.split(Regex("\\s+")).filter { it.isNotBlank() }
            return words.indexOfFirst { raw ->
                val w = raw.lowercase().filter { it.isLetter() }
                w == want || (want.length >= 4 && w.length >= 3 && distance(w, want) <= 2)
            }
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
    }
}
