package com.wallisland.island

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/**
 * The wake word: say the assistant's name ("Emma") and the island wakes up and listens. "Emma, set a timer
 * for 10 minutes" works in one go; "Emma" on its own opens the island to listen.
 *
 * Android gives always-on hotword listening only to the phone's own assistant, so this runs the phone's
 * speech recognition in a loop (on-device when the phone has it, so nothing leaves the phone until it hears
 * its name), and only while the screen is on and the island is showing. It costs some battery, and Android
 * shows its green mic dot while it listens.
 */
class WakeWord(private val svc: IslandService) {
    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var onDevice = Build.VERSION.SDK_INT >= 33
    private var woke = false
    private var errors = 0
    private val check = Runnable { update() }

    /** Listening for the name right now. */
    var listening = false
        private set

    /** What happened last, for Settings. */
    @Volatile var log = "Off"
        private set

    /** Starts or stops listening to match the settings and what's going on. Cheap: call it whenever. */
    fun update() {
        main.removeCallbacks(check)
        val prefs = Prefs(svc)
        if (!prefs.wakeWord) {
            stop()
            log = "Off"
            return
        }
        val why = svc.wakeBlocked()
        if (why == null && recognizer == null) start()
        if (why != null && !woke) {
            stop()
            log = "Paused: $why"
        }
        // Some conditions (finished speaking, a call ended) don't announce themselves: look again soon.
        main.postDelayed(check, CHECK_MS)
    }

    fun stop() {
        main.removeCallbacks(restart)
        recognizer?.let {
            try {
                it.cancel()
                it.destroy()
            } catch (_: Exception) {
            }
        }
        recognizer = null
        listening = false
        woke = false
    }

    private val restart = Runnable { listen() }

    private fun start() {
        if (svc.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            log = "Needs the microphone permission"
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(svc)) {
            log = "No speech recognition on this phone"
            return
        }
        // The microphone service has to be granted while one of our screens is up; this asks for it.
        if (!svc.ensureMicForWake()) {
            log = "Getting the microphone…"
            return
        }
        val r = try {
            if (onDevice && Build.VERSION.SDK_INT >= 33 && SpeechRecognizer.isOnDeviceRecognitionAvailable(svc)) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(svc)
            } else {
                onDevice = false
                SpeechRecognizer.createSpeechRecognizer(svc)
            }
        } catch (_: Exception) {
            log = "Couldn't start speech recognition"
            return
        }
        recognizer = r
        r.setRecognitionListener(listener)
        listen()
    }

    /** Loudest sound in this session, to tell "nobody spoke" from "the phone gives us silence". */
    private var loudest = -100f
    private var silentSessions = 0
    private var lastHeard = ""

    private fun listen() {
        val r = recognizer ?: return
        woke = false
        loudest = -100f
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, svc.packageName)
        if (onDevice && Build.VERSION.SDK_INT >= 33) {
            // One long session that reports each phrase, instead of restarting (and clicking) every few
            // seconds of silence.
            intent.putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS)
            intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, SESSION_MS)
        }
        try {
            r.startListening(intent)
            listening = true
            status()
        } catch (_: Exception) {
            again(2_000)
        }
    }

    private fun status() {
        val name = Prefs(svc).wakeName
        log = when {
            silentSessions >= 3 -> "Hearing only silence: the phone may be keeping the mic from the island"
            lastHeard.isNotEmpty() -> "Listening for “$name” · last heard “$lastHeard”"
            else -> "Listening for “$name”" + if (onDevice) " (on the phone)" else ""
        }
    }

    /** A phrase came in without the name: note it for Settings and keep listening. */
    private fun heardOther(texts: List<String>) {
        texts.firstOrNull()?.takeIf { it.isNotBlank() }?.let { lastHeard = it.take(40) }
        if (loudest > 1f) silentSessions = 0
        status()
    }

    /** End of a session that didn't wake it: was there any sound at all? */
    private fun sessionOver() {
        if (loudest < -1f) silentSessions++ else silentSessions = 0
        status()
    }

    private fun again(ms: Long) {
        listening = false
        main.removeCallbacks(restart)
        if (svc.wakeBlocked() == null && Prefs(svc).wakeWord) main.postDelayed(restart, ms) else stop()
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) { errors = 0 }
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {
            if (rmsdB > loudest) loudest = rmsdB
            if (woke) svc.voiceLevel(((rmsdB + 2f) / 12f).coerceIn(0f, 1f))
        }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partial: Bundle?) {
            val texts = partial?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val rest = texts.firstNotNullOfOrNull { after(it, Prefs(svc).wakeName) } ?: return
            if (!woke) {
                woke = true
                svc.wakeHeard()
            }
            svc.wakePartial(rest)
        }

        override fun onResults(results: Bundle?) {
            val texts = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val rest = texts.firstNotNullOfOrNull { after(it, Prefs(svc).wakeName) }
            if (rest == null && !woke) {
                heardOther(texts)
                sessionOver()
                again(RESTART_MS)
                return
            }
            // Heard the name: hand over to the assistant (which listens again if nothing followed it).
            stop()
            svc.wakeCommand(rest.orEmpty())
        }

        /** Segmented sessions (Android 13+): each phrase as it ends. */
        override fun onSegmentResults(segmentResults: Bundle) {
            val texts = segmentResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val rest = texts.firstNotNullOfOrNull { after(it, Prefs(svc).wakeName) }
            if (rest == null && !woke) {
                heardOther(texts)
                return
            }
            stop()
            svc.wakeCommand(rest.orEmpty())
        }

        override fun onEndOfSegmentedSession() {
            if (woke) {
                stop()
                svc.wakeCommand("")
                return
            }
            sessionOver()
            again(RESTART_MS)
        }

        override fun onError(error: Int) {
            if (woke) {
                stop()
                svc.wakeCommand("")
                return
            }
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    sessionOver()
                    again(RESTART_MS)
                }
                // The on-device recogniser doesn't have this language: use the regular one.
                12, 13 -> {
                    onDevice = false
                    stop()
                    main.postDelayed({ update() }, 500)
                }
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> again(2_000)
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS, SpeechRecognizer.ERROR_AUDIO -> {
                    log = "The phone won't give the microphone to the island right now"
                    stop()
                    main.postDelayed(check, 30_000)
                }
                else -> {
                    errors++
                    // No internet (for the online recogniser), or something odd: back off.
                    again((1_000L * errors * errors).coerceAtMost(30_000))
                }
            }
        }
    }

    companion object {
        private const val CHECK_MS = 3_000L
        private const val RESTART_MS = 150L
        private const val SESSION_MS = 60_000L

        /**
         * If [text] contains the wake [name] (or something that sounds close: "Emma", "Ema", "Emmah"), the
         * words after it ("" when it's at the end); null when it doesn't.
         */
        fun after(text: String, name: String): String? {
            val want = name.lowercase().filter { it.isLetter() }
            if (want.length < 2) return null
            val words = text.split(Regex("\\s+")).filter { it.isNotBlank() }
            for ((i, w) in words.withIndex()) {
                val bare = w.lowercase().filter { it.isLetter() }
                if (bare.isEmpty()) continue
                val close = bare == want || (want.length >= 4 && bare.length >= 3 && distance(bare, want) <= 1)
                if (close) return words.drop(i + 1).joinToString(" ").trim().trimStart(',', '.', '!', '?').trim()
            }
            return null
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
