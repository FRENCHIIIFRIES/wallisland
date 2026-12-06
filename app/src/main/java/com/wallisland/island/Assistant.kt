package com.wallisland.island

import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.io.ByteArrayOutputStream
import kotlin.math.sqrt

/** What the island shows while you talk to it, or while it listens for a song. */
data class VoiceUi(
    val header: String,
    /** The mic is open: red dot. */
    val live: Boolean,
    /** What it heard (or the song's title), in bold. */
    val heard: String = "",
    /** A hint, what it's doing, the answer (or the artist). */
    val text: String = "",
    /** Answers and results are white; hints and problems grey. */
    val bright: Boolean = false,
    val wave: Wave = Wave.OFF,
    val buttons: List<Button> = emptyList(),
    /** Small label on the right of the header ("GROQ"). */
    val right: String? = null,
    /** Tapping the card (not a button): listen again, finish early, or close. Null closes. */
    val onTap: (() -> Unit)? = null,
) {
    enum class Wave { LISTEN, THINK, SPEAK, OFF }

    class Button(val label: String, val primary: Boolean, val onTap: () -> Unit)
}

/**
 * Talk to the island and "What song is this?", inside the island itself: the island grows into a small
 * card with a dot wave, what it heard and what it did, and nothing covers the screen.
 *
 * Speech goes through the phone's speech recognition (the Google app); song clips through [SongId].
 * Commands are understood by [Commands] (rules first, then Groq or Gemini). If the microphone can't be used
 * from the island (some phones only allow it to the app on screen), it falls back to [VoiceActivity].
 */
class Assistant(private val svc: IslandService) {
    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null

    /** Bumped on every start and close, so callbacks from an old session are ignored. */
    private var session = 0
    private var ui: VoiceUi? = null

    val active get() = ui != null

    private val closer = Runnable { close() }

    private fun show(v: VoiceUi?) {
        ui = v
        svc.showVoice(v)
    }

    private fun closeIn(ms: Long) {
        main.removeCallbacks(closer)
        main.postDelayed(closer, ms)
    }

    private fun micAllowed() = svc.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun close() = reset(finished = true)

    /**
     * Stops whatever is going on. [finished]: the island is done listening, so the invisible mic screen and
     * the microphone service can go; false when a new session is about to start on the same mic.
     */
    private fun reset(finished: Boolean) {
        session++
        main.removeCallbacksAndMessages(null)
        Speaker.stop()
        releaseRecognizer()
        if (finished) {
            svc.micForeground(false)
            svc.micDone()
        }
        svc.voiceLevel(0f)
        if (ui != null && finished) show(null)
        if (finished) svc.wakeSoon()
    }

    /** The mic is blocked from the island on this phone: do it in the card on screen instead. */
    private fun useCard(song: Boolean) {
        close()
        VoiceActivity.open(svc, song)
    }

    // ---- Talking -----------------------------------------------------------------------------------------

    /** The wake word was heard: show the island listening while the rest of the sentence comes in. */
    fun wakeStart() {
        reset(finished = false)
        svc.micForeground(true)
        Haptics.tick(svc)
        show(VoiceUi("LISTENING", live = true, text = "Yes?", wave = VoiceUi.Wave.LISTEN, onTap = { close() }))
    }

    fun wakePartial(text: String) {
        val v = ui ?: return
        if (text.isNotBlank()) show(v.copy(heard = text.replaceFirstChar { it.uppercase() }, text = ""))
    }

    /** What followed the wake word: do it, or with nothing, listen for it. */
    fun wakeCommand(text: String) {
        svc.voiceLevel(0f)
        if (text.isBlank()) svc.talk(song = false) else understand(text, session)
    }

    private var busyRetries = 0

    fun talk() {
        // The permission prompt needs a screen, so the very first time goes through the card.
        if (!micAllowed()) return useCard(song = false)
        if (!SpeechRecognizer.isRecognitionAvailable(svc)) {
            return problem("CAN'T LISTEN", "This phone has no speech recognition. Install or update the Google app.")
        }
        reset(finished = false)
        val id = ++session
        svc.micForeground(true)
        show(VoiceUi("LISTENING", live = true, text = HINT, wave = VoiceUi.Wave.LISTEN, onTap = { recognizer?.stopListening() }))
        val r = try {
            SpeechRecognizer.createSpeechRecognizer(svc)
        } catch (_: Exception) {
            return useCard(song = false)
        }
        recognizer = r
        var loud = false
        var heard = ""
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() { loud = true }
            override fun onRmsChanged(rmsdB: Float) {
                if (id != session) return
                if (rmsdB > 2f) loud = true
                svc.voiceLevel(((rmsdB + 2f) / 12f).coerceIn(0f, 1f))
            }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                if (id != session) return
                svc.voiceLevel(0f)
                ui?.let { show(it.copy(live = false, wave = VoiceUi.Wave.THINK)) }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onPartialResults(partial: Bundle?) {
                if (id != session) return
                val text = partial?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                if (text.isNotBlank()) {
                    heard = text
                    ui?.let { show(it.copy(heard = text.replaceFirstChar { c -> c.uppercase() }, text = "")) }
                }
            }
            override fun onResults(results: Bundle?) {
                if (id != session) return
                busyRetries = 0
                releaseRecognizer()
                svc.micForeground(false)
                svc.micDone()
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().ifBlank { heard }
                if (text.isBlank()) missed(loud) else understand(text, id)
            }
            override fun onError(error: Int) {
                if (id != session) return
                releaseRecognizer()
                svc.micForeground(false)
                svc.micDone()
                if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY && busyRetries < 2) {
                    // The wake word's recogniser hasn't quite let go yet.
                    busyRetries++
                    main.postDelayed({ talk() }, 400)
                    return
                }
                busyRetries = 0
                when (error) {
                    // The island isn't allowed the mic on this phone.
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS, SpeechRecognizer.ERROR_AUDIO -> useCard(song = false)
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                        if (heard.isNotBlank()) understand(heard, id) else missed(loud)
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                        problem("NO CONNECTION", "Speech recognition needs the internet. Tap to try again.", retry = true)
                    else -> problem("CAN'T LISTEN", "Speech recognition stopped (error $error). Tap to try again.", retry = true)
                }
            }
        })
        try {
            r.startListening(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                    .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, svc.packageName),
            )
        } catch (_: Exception) {
            return useCard(song = false)
        }
        // Never leave the mic open for long.
        main.postDelayed({ if (id == session) recognizer?.stopListening() }, MAX_LISTEN_MS)
    }

    private fun releaseRecognizer() {
        recognizer?.let {
            try {
                it.cancel()
                it.destroy()
            } catch (_: Exception) {
            }
        }
        recognizer = null
    }

    private fun missed(loud: Boolean) {
        if (loud) {
            problem("DIDN'T CATCH THAT", "Tap to try again", retry = true)
        } else {
            // Dead silence can mean the phone keeps the mic from the island: offer the card.
            problem(
                "DIDN'T HEAR YOU",
                "Tap to try again",
                retry = true,
                buttons = listOf(VoiceUi.Button("Use card", false) { useCard(song = false) }),
            )
        }
    }

    private fun problem(title: String, why: String, retry: Boolean = false, heard: String = "", buttons: List<VoiceUi.Button> = emptyList()) {
        main.removeCallbacks(closer)
        show(VoiceUi(title, live = false, heard = heard, text = why, buttons = buttons, onTap = if (retry) ({ svc.talk(song = false) }) else null))
        closeIn(8_000)
    }

    /** Rules first (instant, offline), then the AI with a key, else a web search. */
    private fun understand(raw: String, id: Int) {
        val said = raw.replaceFirstChar { it.uppercase() }
        Commands.parse(raw)?.let { return outcome(Commands.run(svc, it), said) }
        if (!Llm.hasKey(svc)) return outcome(Commands.run(svc, Commands.Action(Commands.Action.Kind.SEARCH, text = raw)), said)
        val name = Llm.name(svc)
        show(VoiceUi("THINKING", live = false, heard = said, text = "✦ Asking $name…", wave = VoiceUi.Wave.THINK, right = name.uppercase()))
        Thread {
            val a = try {
                Commands.askAi(svc, raw)
            } catch (e: Exception) {
                main.post { if (id == session) problem(name.uppercase(), e.message ?: "No answer", heard = said) }
                return@Thread
            }
            main.post {
                if (id != session) return@post
                outcome(if (a == null) Commands.Outcome.Unknown else Commands.run(svc, a), said)
            }
        }.start()
    }

    /**
     * Shows [ui] and reads [say] aloud (with a speaking wave while it does), then keeps the card up for
     * [after] ms. Without speech, the card simply stays for [silentMs].
     */
    private fun showAndSay(ui: VoiceUi, say: String, after: Long, silentMs: Long) {
        main.removeCallbacks(closer)
        if (!Speaker.enabled(svc) || say.isBlank()) {
            show(ui)
            closeIn(silentMs)
            return
        }
        val id = session
        show(ui.copy(wave = VoiceUi.Wave.SPEAK))
        // Never stay up forever if the speech engine goes quiet without saying so.
        closeIn(SPEAK_MAX_MS)
        Speaker.speak(svc, say) {
            if (id != session) return@speak
            this.ui?.let { show(it.copy(wave = VoiceUi.Wave.OFF)) }
            closeIn(after)
        }
    }

    private fun outcome(o: Commands.Outcome, said: String) {
        main.removeCallbacks(closer)
        when (o) {
            is Commands.Outcome.Done -> {
                Haptics.tick(svc)
                showAndSay(VoiceUi("DONE", live = false, heard = said, text = o.say, bright = true), o.say, after = 700, silentMs = 1_800)
            }
            is Commands.Outcome.Answer -> {
                val name = Llm.name(svc).uppercase()
                showAndSay(VoiceUi(name, live = false, heard = said, text = o.text, bright = true), o.text, after = 6_000, silentMs = ANSWER_MS)
            }
            Commands.Outcome.Song -> svc.talk(song = true)
            is Commands.Outcome.NeedContacts -> problem(
                "CONTACTS",
                "Allow Wallisland to read contacts to call people by name",
                heard = said,
                buttons = listOf(VoiceUi.Button("Allow", true) {
                    close()
                    svc.openAppSettings()
                }),
            )
            Commands.Outcome.Unknown -> {
                problem(
                    "NOT SURE",
                    "I didn't know what to do with that",
                    heard = said,
                    buttons = listOf(VoiceUi.Button("Search it", true) {
                        close()
                        Commands.run(svc, Commands.Action(Commands.Action.Kind.SEARCH, text = said))
                    }),
                )
                Speaker.speak(svc, "Sorry, I'm not sure how to do that.")
            }
        }
    }

    // ---- Songs -------------------------------------------------------------------------------------------

    fun song() {
        if (!micAllowed()) return useCard(song = true)
        reset(finished = false)
        val id = ++session
        svc.micForeground(true)
        show(VoiceUi("LISTENING FOR MUSIC", live = true, text = "Hold the phone near the music", wave = VoiceUi.Wave.LISTEN))
        Thread {
            val pcm = try {
                record(id)
            } catch (_: Exception) {
                null
            }
            main.post {
                if (id != session) return@post
                svc.micForeground(false)
                svc.micDone()
                svc.voiceLevel(0f)
                when {
                    pcm == null -> problem("CAN'T LISTEN", "Couldn't use the microphone")
                    // Nothing but digital silence: the island doesn't get the mic here.
                    pcm.isEmpty() -> useCard(song = true)
                    else -> identify(pcm, id)
                }
            }
        }.start()
    }

    private fun identify(pcm: ByteArray, id: Int) {
        show(VoiceUi("FINDING IT", live = false, text = "✦ Matching…", wave = VoiceUi.Wave.THINK))
        Thread {
            val song = SongId.identify(svc, SongId.wav(pcm, RATE))
            main.post {
                if (id != session) return@post
                if (song == null) {
                    show(VoiceUi(
                        "NO MATCH", live = false,
                        text = if (SongId.log.contains("didn't")) "Couldn't recognise it. Try closer to the speaker."
                        else "Couldn't recognise it (${SongId.log})",
                        buttons = listOf(VoiceUi.Button("Try again", true) { svc.talk(song = true) }),
                    ))
                    closeIn(10_000)
                } else {
                    found(song)
                }
            }
        }.start()
    }

    private fun found(song: SongId.Song) {
        SongId.remember(svc, song)
        Haptics.notice(svc)
        val ui = VoiceUi(
            "♪ " + song.via.uppercase(), live = false, heard = song.title, text = song.artist, bright = true,
            buttons = listOf(
                VoiceUi.Button("Spotify", true) { close(); SongId.open(svc, song, spotify = true) },
                VoiceUi.Button("YouTube", false) { close(); SongId.open(svc, song, spotify = false) },
            ),
        )
        val say = if (song.artist.isNotBlank()) "That's ${song.title}, by ${song.artist}." else "That's ${song.title}."
        showAndSay(ui, say, after = SONG_MS, silentMs = SONG_MS)
    }

    /**
     * A short clip from the mic as 16-bit mono PCM, driving the wave as it goes. Empty when the first moment
     * is pure digital silence, which is what Android hands an app that isn't allowed the mic right now.
     */
    @android.annotation.SuppressLint("MissingPermission") // Checked in song() before we get here.
    private fun record(id: Int): ByteArray {
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        // VOICE_RECOGNITION: raw-ish audio (fine for music), and not mistaken for a recorder app, which would
        // hide the island.
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, RATE))
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return ByteArray(0)
        }
        val out = ByteArrayOutputStream(RATE * 2 * SONG_SECONDS)
        val buf = ShortArray(RATE / 10)
        val bytes = ByteArray(buf.size * 2)
        var anySound = false
        rec.startRecording()
        try {
            val start = SystemClock.elapsedRealtime()
            val end = start + SONG_SECONDS * 1000L
            while (SystemClock.elapsedRealtime() < end && id == session) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) continue
                var sum = 0.0
                for (i in 0 until n) {
                    val s = buf[i].toInt()
                    if (s != 0) anySound = true
                    sum += s * s
                    bytes[i * 2] = (s and 0xFF).toByte()
                    bytes[i * 2 + 1] = (s shr 8 and 0xFF).toByte()
                }
                out.write(bytes, 0, n * 2)
                if (!anySound && SystemClock.elapsedRealtime() - start > SILENCE_CHECK_MS) return ByteArray(0)
                val level = (sqrt(sum / n) / 6000.0).toFloat().coerceIn(0f, 1f)
                main.post { if (id == session) svc.voiceLevel(level) }
            }
        } finally {
            try {
                rec.stop()
            } catch (_: Exception) {
            }
            rec.release()
        }
        return out.toByteArray()
    }

    companion object {
        private const val HINT = "Try “timer 10 minutes”, “torch on”, “what's the weather”…"
        private const val RATE = 16_000
        private const val SONG_SECONDS = 8
        private const val SILENCE_CHECK_MS = 1_200L
        private const val MAX_LISTEN_MS = 15_000L
        private const val ANSWER_MS = 20_000L
        private const val SONG_MS = 25_000L
        private const val SPEAK_MAX_MS = 40_000L
    }
}
