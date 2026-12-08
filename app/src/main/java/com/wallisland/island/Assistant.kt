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
import kotlin.math.log10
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

    fun close() {
        // Swiped away while it was still waiting for words: a wake word false alarm, probably.
        val v = ui
        if (v != null && v.live && v.heard.isBlank()) svc.wake.falseAlarm()
        svc.wake.abortCapture()
        wakeSession = -1
        reset(finished = true)
    }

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

    private var busyRetries = 0

    // ---- Conversation ------------------------------------------------------------------------------------

    /** The last few exchanges, so "and tomorrow?" makes sense. Forgotten after a few quiet minutes. */
    private val turns = ArrayList<Pair<String, String>>()
    private var lastTurnAt = 0L

    /** Listening again right after an answer: no hint, and silence just closes it. */
    private var followUp = false

    private fun remember(said: String, answer: String) {
        // Understood and acted on: one more of your phrases for Whisper to expect.
        Vocab.learn(svc, said)
        if (System.currentTimeMillis() - lastTurnAt > MEMORY_MS) turns.clear()
        turns += said to answer
        while (turns.size > 4) turns.removeAt(0)
        lastTurnAt = System.currentTimeMillis()
    }

    private fun earlier(): String {
        if (System.currentTimeMillis() - lastTurnAt > MEMORY_MS) turns.clear()
        return turns.joinToString("\n") { "You: ${it.first}\nAssistant: ${it.second}" }
    }

    /** Which session the wake word's capture belongs to (a closed card ignores late results). */
    private var wakeSession = -1

    /** The wake word heard the name and is recording what follows: show it listening. */
    fun wakeListening(stop: () -> Unit) {
        reset(finished = false)
        wakeSession = ++session
        followUp = false
        show(VoiceUi("LISTENING", live = true, text = "Listening…", wave = VoiceUi.Wave.LISTEN, onTap = stop))
    }

    fun wakeUnderstanding() {
        if (session != wakeSession) return
        svc.voiceLevel(0f)
        show(VoiceUi("LISTENING", live = false, text = "✦ Understanding…", wave = VoiceUi.Wave.THINK, right = "WHISPER"))
    }

    /** What came after the name: null = it wasn't the name (close quietly), "" = just the name (listen). */
    fun wakeResult(command: String?) {
        if (session != wakeSession) return
        wakeSession = -1
        when {
            // Not the name after all: close without counting it as a false alarm.
            command == null -> reset(finished = true)
            command.isBlank() -> {
                followUp = true
                svc.talk(song = false)
            }
            else -> {
                svc.wake.confirmed()
                command(command)
            }
        }
    }

    /** Something said in the same breath as the wake word: do it, no listening needed. */
    fun command(text: String) {
        reset(finished = false)
        val id = ++session
        followUp = false
        understand(text, id)
    }

    /** After an answer, listen for a follow-up without the wake word (if that's switched on). */
    private fun listenForFollowUp(id: Int) {
        if (id != session || !Prefs(svc).followUp) return
        followUp = true
        svc.talk(song = false)
    }

    fun talk() {
        // The permission prompt needs a screen, so the very first time goes through the card.
        if (!micAllowed()) return useCard(song = false)
        if (!SpeechRecognizer.isRecognitionAvailable(svc)) {
            return problem("CAN'T LISTEN", "This phone has no speech recognition. Install or update the Google app.")
        }
        val isFollowUp = followUp
        followUp = false
        if (!isFollowUp) Trace.start("Listening") else Trace.step("listening for a follow-up")
        reset(finished = false)
        val id = ++session
        svc.micForeground(true)
        show(VoiceUi(
            "LISTENING", live = true, text = if (isFollowUp) "Anything else?" else HINT, wave = VoiceUi.Wave.LISTEN,
            onTap = { stopEarly = true; recognizer?.stopListening() },
        ))
        quietFollowUp = isFollowUp
        // With a Groq key, record it here and let Whisper write it down: much better with accents, and primed
        // with your own words (see Vocab).
        val prefs = Prefs(svc)
        if (prefs.whisperListen && prefs.groqKey.isNotBlank()) {
            listenWhisper(id)
            return
        }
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
                if (text.isBlank()) {
                    missed(loud)
                } else {
                    svc.wake.confirmed()
                    understand(text, id)
                }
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

    /** This listen was a follow-up: if nothing is said, just close. */
    private var quietFollowUp = false

    // ---- Listening with Whisper ---------------------------------------------------------------------------

    /** Tapped while listening: stop and use what's been said so far. */
    @Volatile private var stopEarly = false

    private fun listenWhisper(id: Int) {
        stopEarly = false
        val followUp = quietFollowUp
        // Open the connection to Groq while you talk, so the transcription doesn't wait for it.
        Thread { Groq.warm(svc) }.start()
        Thread {
            val pcm = try {
                recordUtterance(id, if (followUp) 5_000 else 7_000)
            } catch (_: Exception) {
                null
            }
            main.post {
                if (id != session) return@post
                svc.micForeground(false)
                svc.micDone()
                svc.voiceLevel(0f)
                when {
                    pcm == null -> problem(
                        "CAN'T LISTEN", "The phone wouldn't give the island the microphone", retry = true,
                        buttons = listOf(VoiceUi.Button("Use card", false) { useCard(song = false) }),
                    )
                    pcm.isEmpty() -> missed(loud = false)
                    else -> transcribe(pcm, id)
                }
            }
        }.apply { name = "listen"; start() }
    }

    /**
     * Records until you stop talking: waits for speech (giving up after [waitMs]), then ends after a short
     * pause. Returns the speech (with a moment either side), empty if nobody spoke, null if the mic is muted.
     */
    @android.annotation.SuppressLint("MissingPermission") // Checked in talk().
    private fun recordUtterance(id: Int, waitMs: Int): ShortArray? {
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, RATE))
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return null
        }
        val frame = ShortArray(FRAME)
        val all = ArrayList<ShortArray>()
        val nf = NoiseFloor(100) // 2 s of 20 ms frames
        var loudRun = 0
        var quietRun = 0
        var startedAt = -1
        var endAt = -1
        var firstSound = -1
        rec.startRecording()
        try {
            while (id == session) {
                var got = 0
                while (got < FRAME) {
                    val n = rec.read(frame, got, FRAME - got)
                    if (n <= 0) break
                    got += n
                }
                if (got < FRAME) continue
                all += frame.copyOf()
                var sum = 0.0
                for (x in frame) sum += x * x.toDouble()
                val e = (10 * log10(sum / FRAME + 1.0)).toFloat()
                val i = all.size - 1
                if (e >= NoiseFloor.SILENCE_DB && firstSound < 0) firstSound = i
                nf.add(e)
                val floor = nf.level
                if (i % 3 == 0) {
                    val level = if (floor.isNaN()) 0f else ((e - floor) / 30f).coerceIn(0f, 1f)
                    main.post { if (id == session) svc.voiceLevel(level) }
                }
                // Nothing but digital silence for a second and a half: the mic is being kept from us.
                if (firstSound < 0 && i * FRAME > RATE * 3 / 2) return null
                if (startedAt < 0) {
                    loudRun = if (!floor.isNaN() && e > floor + 12f) loudRun + 1 else 0
                    if (loudRun >= 4) startedAt = i - 3
                    if (stopEarly || i * FRAME > RATE.toLong() * waitMs / 1000) return ShortArray(0)
                } else {
                    quietRun = if (e < floor + 7f) quietRun + 1 else 0
                    if (quietRun >= END_QUIET_FRAMES || stopEarly || i * FRAME > RATE * MAX_TALK_S) {
                        endAt = i
                        break
                    }
                }
            }
        } finally {
            try {
                rec.stop()
            } catch (_: Exception) {
            }
            rec.release()
        }
        if (startedAt < 0 || endAt < 0) return ShortArray(0)
        // Everything from the first real sound (so the start of what you said is never cut off) to just
        // after you stopped.
        val from = firstSound.coerceAtLeast(0)
        val to = (endAt - END_QUIET_FRAMES + 12).coerceIn(from + 1, all.size)
        val out = ShortArray((to - from) * FRAME)
        for (k in from until to) System.arraycopy(all[k], 0, out, (k - from) * FRAME, FRAME)
        Trace.step("you stopped talking (${out.size / RATE.toFloat()}s of audio)")
        return out
    }

    private fun transcribe(pcm: ShortArray, id: Int) {
        show(VoiceUi("LISTENING", live = false, text = "✦ Understanding…", wave = VoiceUi.Wave.THINK, right = "WHISPER"))
        Thread {
            var error: String? = null
            val text = try {
                Groq.transcribe(
                    svc, SongId.wav(bytes(pcm), RATE),
                    java.util.Locale.getDefault().language.takeIf { it.length == 2 },
                    Vocab.prompt(svc),
                )
            } catch (e: Exception) {
                error = e.message
                null
            }
            Trace.step(if (text != null) "Whisper: “${text.take(60)}”" else "Whisper failed: $error")
            main.post {
                if (id != session) return@post
                when {
                    text == null -> problem("CAN'T UNDERSTAND", error ?: "Couldn't reach Groq", retry = true)
                    text.isBlank() || hallucination(text) -> missed(loud = true)
                    else -> {
                        svc.wake.confirmed()
                        understand(text.trim(), id)
                    }
                }
            }
        }.start()
    }

    /** What Whisper writes for noise or nothing at all. */
    private fun hallucination(t: String): Boolean {
        val s = t.lowercase().trim().trim('.', '!', ' ')
        return s in setOf("thank you", "thanks", "thanks for watching", "thank you for watching", "you", "bye", "okay", "uh", "um", "hmm")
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

    private fun missed(loud: Boolean) {
        if (quietFollowUp) {
            quietFollowUp = false
            close()
            return
        }
        // Opened by the wake word and then nobody spoke: most likely it woke by mistake.
        if (!loud) svc.wake.falseAlarm()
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
        Trace.step("$title: $why")
        show(VoiceUi(title, live = false, heard = heard, text = why, buttons = buttons, onTap = if (retry) ({ svc.talk(song = false) }) else null))
        closeIn(8_000)
    }

    /** Rules first (instant, offline), then the AI with a key, else a web search. */
    private fun understand(raw: String, id: Int) {
        val said = raw.replaceFirstChar { it.uppercase() }
        Trace.step("understanding “${raw.take(50)}”")
        Commands.parse(raw)?.let { return outcome(Commands.run(svc, it), said) }
        if (!Llm.hasKey(svc)) return outcome(Commands.run(svc, Commands.Action(Commands.Action.Kind.SEARCH, text = raw)), said)
        val name = Llm.name(svc)
        show(VoiceUi("THINKING", live = false, heard = said, text = "✦ Asking $name…", wave = VoiceUi.Wave.THINK, right = name.uppercase()))
        val context = earlier()
        Thread {
            val a = try {
                Commands.askAi(svc, raw, context).also { Trace.step("AI chose ${it?.kind ?: "nothing"}") }
            } catch (e: Exception) {
                Trace.step("AI failed: ${e.message}")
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
    private fun showAndSay(ui: VoiceUi, say: String, after: Long, silentMs: Long, thenListen: Boolean = false) {
        main.removeCallbacks(closer)
        val id = session
        if (!Speaker.enabled(svc) || say.isBlank()) {
            show(ui)
            closeIn(silentMs)
            // Without speech there's nothing to wait for: give a moment to read, then listen.
            if (thenListen) main.postDelayed({ listenForFollowUp(id) }, 2_500)
            return
        }
        show(ui.copy(wave = VoiceUi.Wave.SPEAK))
        // Never stay up forever if the speech engine goes quiet without saying so.
        closeIn(SPEAK_MAX_MS)
        Speaker.speak(svc, say) {
            if (id != session) return@speak
            this.ui?.let { show(it.copy(wave = VoiceUi.Wave.OFF)) }
            closeIn(after)
            if (thenListen) main.postDelayed({ listenForFollowUp(id) }, 300)
        }
    }

    /** Looks it up on the web, then shows and says the answer, with the page it came from. */
    private fun webSearch(query: String, said: String) {
        val id = session
        val name = Llm.name(svc)
        show(VoiceUi("SEARCHING", live = false, heard = said, text = "✦ Searching the web…", wave = VoiceUi.Wave.THINK, right = name.uppercase()))
        val context = earlier()
        Thread {
            val answer = try {
                Web.answer(svc, query, context).also { Trace.step("web answer") }
            } catch (e: Exception) {
                Trace.step("search failed: ${e.message}")
                main.post {
                    if (id != session) return@post
                    problem(
                        "SEARCH", e.message ?: "Couldn't search right now", heard = said,
                        buttons = listOf(VoiceUi.Button("Open in browser", true) { close(); openBrowser(query) }),
                    )
                }
                return@Thread
            }
            main.post {
                if (id != session) return@post
                remember(said, answer.text)
                val buttons = ArrayList<VoiceUi.Button>()
                answer.sources.firstOrNull()?.let { url ->
                    buttons += VoiceUi.Button("Source", true) { close(); open(url) }
                }
                buttons += VoiceUi.Button("More", false) { close(); openBrowser(query) }
                showAndSay(
                    VoiceUi(name.uppercase(), live = false, heard = said, text = answer.text, bright = true, buttons = buttons, right = "WEB"),
                    answer.text, after = 6_000, silentMs = ANSWER_MS, thenListen = true,
                )
            }
        }.start()
    }

    private fun open(url: String) {
        try {
            svc.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
        }
    }

    private fun openBrowser(query: String) {
        try {
            svc.startActivity(
                Intent(Intent.ACTION_WEB_SEARCH).putExtra(android.app.SearchManager.QUERY, query).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (_: Exception) {
            open("https://www.google.com/search?q=" + android.net.Uri.encode(query))
        }
    }

    private fun outcome(o: Commands.Outcome, said: String) {
        main.removeCallbacks(closer)
        Trace.step(
            when (o) {
                is Commands.Outcome.Done -> "done: ${o.say}"
                is Commands.Outcome.Answer -> "answer"
                is Commands.Outcome.Web -> "searching the web"
                else -> o.javaClass.simpleName.lowercase()
            },
        )
        when (o) {
            is Commands.Outcome.Done -> {
                Haptics.tick(svc)
                remember(said, o.say)
                showAndSay(VoiceUi("DONE", live = false, heard = said, text = o.say, bright = true), o.say, after = 700, silentMs = 1_800)
            }
            is Commands.Outcome.Answer -> {
                val name = if (Llm.hasKey(svc)) Llm.name(svc).uppercase() else Prefs(svc).wakeName.uppercase()
                remember(said, o.text)
                showAndSay(VoiceUi(name, live = false, heard = said, text = o.text, bright = true), o.text, after = 6_000, silentMs = ANSWER_MS, thenListen = true)
            }
            is Commands.Outcome.Web -> webSearch(o.query, said)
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
                        if (Llm.hasKey(svc)) webSearch(said, said) else { close(); openBrowser(said) }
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
        private const val MEMORY_MS = 3 * 60_000L
        private const val FRAME = 320 // 20 ms
        private const val END_QUIET_FRAMES = 35 // 0.7 s of quiet ends it
        private const val MAX_TALK_S = 15
    }
}
