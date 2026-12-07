package com.wallisland.island

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.File

/**
 * The wake word, in your voice: say the name ("Emma") and the island opens the assistant and listens.
 *
 * It listens with its own small microphone loop and compares every bit of speech against the recordings you
 * made in [TrainActivity] ([VoiceMatch]): no speech service, no network, no clicking, and nothing is kept or
 * sent. It runs while the screen is on and the island is showing, and pauses for calls, the camera or a
 * recorder, and Battery Saver. Android shows its green mic dot while it listens.
 */
class WakeWord(private val svc: IslandService) {
    private val main = Handler(Looper.getMainLooper())
    private val check = Runnable { update() }
    private var model: VoiceMatch.Model? = null

    @Volatile private var running = false
    private var thread: Thread? = null

    /** Listening for the name right now. */
    @Volatile var listening = false
        private set

    /** What it's doing, for Settings. */
    @Volatile var log = "Off"
        private set

    /** How the last sound compared, for Settings ("62% like you"). */
    @Volatile private var last = ""

    /** Starts or stops listening to match the settings and what's going on. Cheap: call it whenever. */
    fun update() {
        main.removeCallbacks(check)
        val prefs = Prefs(svc)
        if (!prefs.wakeWord) {
            stop()
            log = "Off"
            return
        }
        val m = model ?: loadModel(svc).also { model = it }
        if (m == null) {
            stop()
            log = "Not trained yet: tap Train “${prefs.wakeName}” to your voice"
            return
        }
        val why = svc.wakeBlocked()
        if (why == null && !running) start(m, prefs.wakeSensitivity)
        if (why != null && running) stop()
        if (why != null) log = "Paused: $why"
        // Some conditions (finished speaking, a call ended) don't announce themselves: look again soon.
        main.postDelayed(check, CHECK_MS)
    }

    /** The voice was retrained (or forgotten): pick up the new recordings. */
    fun reload() {
        model = null
        stop()
        update()
    }

    fun stop() {
        running = false
        val t = thread
        thread = null
        // Let go of the mic before anyone else (the assistant) asks for it.
        if (t != null && t !== Thread.currentThread()) t.join(400)
        listening = false
    }

    private fun start(m: VoiceMatch.Model, sensitivity: Int) {
        if (svc.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            log = "Needs the microphone permission"
            return
        }
        // The microphone service has to be granted while one of our screens is up; this asks for it.
        if (!svc.ensureMicForWake()) {
            log = "Getting the microphone…"
            return
        }
        running = true
        val prefs = Prefs(svc)
        val name = prefs.wakeName
        verify = prefs.wakeVerify && prefs.groqKey.isNotBlank()
        thread = Thread { loop(m, sensitivity, name) }.apply {
            this.name = "wake-word"
            start()
        }
    }

    @android.annotation.SuppressLint("MissingPermission") // Checked in start().
    private fun loop(m: VoiceMatch.Model, sensitivity: Int, name: String) {
        val min = AudioRecord.getMinBufferSize(VoiceMatch.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, VoiceMatch.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 6400))
        } catch (_: Exception) {
            null
        }
        if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
            rec?.release()
            log = "Couldn't open the microphone"
            running = false
            return
        }
        var woke = false
        val seg = Segmenter { pcm ->
            if (woke || checking) return@Segmenter
            val v = VoiceMatch.judge(m, pcm, sensitivity, lenient = verify)
            val sure = (VoiceMatch.confidence(v) * 100).toInt()
            if (!v.wakes) {
                last = "last sound $sure% like you"
                return@Segmenter
            }
            if (!verify) {
                woke = true
                wokeWith = v.features
                last = "heard you ($sure%)"
                main.post { heard() }
                return@Segmenter
            }
            // Sounds like it: ask Whisper what was actually said before opening anything.
            checking = true
            worker.execute {
                val said = try {
                    Groq.transcribe(svc, SongId.wav(VoiceMatch.bytes(pcm), VoiceMatch.RATE), whisperLanguage())
                } catch (_: Exception) {
                    null
                }
                val yes = when {
                    said != null -> saysName(said, name)
                    // No answer (offline): only the stricter check on the phone counts.
                    else -> VoiceMatch.judge(m, pcm, sensitivity, lenient = false).wakes
                }
                if (yes) {
                    woke = true
                    wokeWith = v.features
                    last = "heard you ($sure%)"
                    main.post { heard() }
                } else {
                    // Whisper heard something else: remember this sound as not-the-name.
                    last = "ignored “${said.orEmpty().take(20)}” (not $name)"
                    synchronized(this) { m.learnFalseAlarm(v.features) }
                    saveModel(svc, m)
                }
                checking = false
            }
        }
        val buf = ShortArray(1600)
        try {
            rec.startRecording()
            listening = true
            log = "Listening for “$name”"
            var silentLogged = false
            while (running && !woke) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) continue
                seg.feed(buf, n)
                if (seg.deadSilence && !silentLogged) {
                    silentLogged = true
                    log = "Hearing only silence: the phone is keeping the mic from the island. Open Wallisland once."
                } else if (!seg.deadSilence) {
                    silentLogged = false
                    val learned = m.negatives.size
                    log = "Listening for “$name”" + (if (verify) ", checked by Groq" else "") +
                        (if (last.isNotEmpty()) " · $last" else "") +
                        if (learned > 0) " · learned $learned false alarm" + (if (learned == 1) "" else "s") else ""
                }
            }
        } catch (_: Exception) {
            log = "The microphone stopped"
        } finally {
            try {
                rec.stop()
            } catch (_: Exception) {
            }
            rec.release()
            listening = false
            running = false
        }
    }

    /** Confirm wakes with Groq's Whisper (needs a Groq key). */
    @Volatile private var verify = false
    @Volatile private var checking = false
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor()

    /** The sound that last woke it, and when, in case it turns out to be a false alarm. */
    @Volatile private var wokeWith: Array<FloatArray>? = null
    private var wokeAt = 0L

    private fun whisperLanguage(): String? = java.util.Locale.getDefault().language.takeIf { it.length == 2 }

    /** Heard the name: open the assistant in the island. */
    private fun heard() {
        stop()
        wokeAt = android.os.SystemClock.elapsedRealtime()
        Haptics.tick(svc)
        svc.wakeHeard()
    }

    /**
     * The assistant opened by the wake word heard nothing at all: it was probably a false alarm. Remember the
     * sound so it doesn't happen again, and get a little stricter.
     */
    fun falseAlarm() {
        val f = wokeWith ?: return
        if (android.os.SystemClock.elapsedRealtime() - wokeAt > 20_000) return
        wokeWith = null
        val m = model ?: return
        m.learnFalseAlarm(f)
        worker.execute { saveModel(svc, m) }
    }

    /** It woke and you did talk to it: a good wake. */
    fun confirmed() {
        if (wokeWith == null) return
        wokeWith = null
        val m = model ?: return
        m.learnGoodWake()
        worker.execute { saveModel(svc, m) }
    }

    companion object {
        private const val CHECK_MS = 3_000L
        private const val FILE = "wake_voice.json"

        fun loadModel(ctx: Context): VoiceMatch.Model? = try {
            val f = File(ctx.filesDir, FILE)
            if (f.exists()) VoiceMatch.Model.fromJson(JSONObject(f.readText())) else null
        } catch (_: Exception) {
            null
        }

        fun saveModel(ctx: Context, m: VoiceMatch.Model) {
            File(ctx.filesDir, FILE).writeText(m.toJson().toString())
        }

        fun forget(ctx: Context) {
            File(ctx.filesDir, FILE).delete()
        }

        fun trained(ctx: Context) = File(ctx.filesDir, FILE).exists()

        /** Whether Whisper's [text] contains the [name] (allowing for a letter or two: "Ema", "Emmah"). */
        fun saysName(text: String, name: String): Boolean {
            val want = name.lowercase().filter { it.isLetter() }
            if (want.isEmpty()) return false
            return text.lowercase().split(Regex("[^\\p{L}]+")).filter { it.isNotEmpty() }.any { w ->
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
