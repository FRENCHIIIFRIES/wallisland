package com.wallisland.island

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/**
 * The island's voice: answers, confirmations and found songs read aloud. With a Groq key it uses Groq's
 * Orpheus voices, which sound like a real person (about $22 per million characters, so a typical answer
 * costs a fraction of a cent); otherwise, or if that fails, the phone's own text-to-speech in its best
 * installed voice (free, offline). Music ducks while it speaks.
 */
object Speaker {
    private val main = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var initDone = false
    private var ready = false
    private var pending: Pair<String, (() -> Unit)?>? = null
    private val callbacks = HashMap<String, () -> Unit>()
    private var focus: AudioFocusRequest? = null
    private var counter = 0

    /** True from the first word until it finishes or is stopped. */
    @Volatile var speaking = false
        private set

    private val attributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    fun enabled(ctx: Context) = Prefs(ctx).speakAnswers

    /** What the voice did last, for Settings. */
    @Volatile var log = "Not used yet"
        private set

    /** Says [text] (replacing anything still being said); [done] runs on the main thread afterwards. */
    fun speak(ctx: Context, text: String, done: (() -> Unit)? = null) {
        val clean = speakable(text)
        if (!enabled(ctx) || clean.isBlank()) {
            done?.invoke()
            return
        }
        stopNatural()
        if (useNatural(ctx, clean)) {
            speakNatural(ctx.applicationContext, clean, done)
            return
        }
        speakPhone(ctx, clean, done)
    }

    /** After Groq refuses the natural voice (a bad key, terms not accepted…), skip it for a while. */
    @Volatile private var naturalBrokenUntil = 0L

    /** Whether the natural voice would be tried (for Settings). */
    fun naturalAvailable(ctx: Context): Boolean {
        val p = Prefs(ctx)
        return p.naturalVoice && p.groqKey.isNotBlank() && Locale.getDefault().language == "en"
    }

    private fun useNatural(ctx: Context, text: String): Boolean =
        naturalAvailable(ctx) && !Ai.maybeForeign(text) && System.currentTimeMillis() > naturalBrokenUntil

    /** Settings changed the voice: try the natural one again straight away. */
    fun retryNatural() {
        naturalBrokenUntil = 0L
    }

    /** The phone's installed voices for its language, by name; [done] runs on the main thread. */
    fun phoneVoices(ctx: Context, done: (List<String>) -> Unit) {
        withEngine(ctx) { t ->
            val want = Locale.getDefault()
            val list = try {
                t?.voices.orEmpty()
                    .filter { it.locale.language == want.language }
                    .filter { !it.features.orEmpty().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) }
                    .sortedWith(compareByDescending<android.speech.tts.Voice> { it.quality }.thenBy { it.name })
                    .map { it.name }
            } catch (_: Exception) {
                emptyList()
            }
            done(list)
        }
    }

    /** Runs [then] once the phone's speech engine is ready (with null if it isn't available). */
    private fun withEngine(ctx: Context, then: (TextToSpeech?) -> Unit) {
        val app = ctx.applicationContext
        when {
            tts == null -> {
                engineWaiters += then
                tts = TextToSpeech(app) { status ->
                    main.post {
                        initDone = true
                        ready = status == TextToSpeech.SUCCESS && setUp(app)
                        val p = pending
                        pending = null
                        if (p != null) {
                            if (ready) say(app, p.first, p.second) else p.second?.invoke()
                        }
                        val w = engineWaiters.toList()
                        engineWaiters.clear()
                        w.forEach { it(if (ready) tts else null) }
                    }
                }
            }
            !initDone -> engineWaiters += then
            else -> then(if (ready) tts else null)
        }
    }

    private val engineWaiters = ArrayList<(TextToSpeech?) -> Unit>()

    /** Puts the voice chosen in Settings (or the best one) on the engine, if it changed. */
    private fun applyVoice(ctx: Context) {
        val t = tts ?: return
        val want = Prefs(ctx).phoneVoice
        if (want == appliedVoice) return
        appliedVoice = want
        try {
            val v = t.voices.orEmpty().firstOrNull { it.name == want } ?: bestVoice(t)
            if (v != null) t.voice = v
        } catch (_: Exception) {
        }
    }

    private var appliedVoice: String? = null

    private fun speakPhone(ctx: Context, clean: String, done: (() -> Unit)?) {
        val app = ctx.applicationContext
        // Anything still waiting for the engine to start is replaced by this.
        pending?.second?.invoke()
        pending = null
        withEngine(app) { t ->
            if (t == null) {
                log = "The phone has no text-to-speech voice"
                done?.invoke()
                return@withEngine
            }
            applyVoice(app)
            log = "Phone voice (" + (try { t.voice?.name } catch (_: Exception) { null } ?: "default") + ")"
            say(app, clean, done)
        }
    }

    fun stop() {
        stopNatural()
        pending = null
        callbacks.clear()
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
        finished()
    }

    private fun setUp(@Suppress("UNUSED_PARAMETER") ctx: Context): Boolean {
        val t = tts ?: return false
        return try {
            t.setAudioAttributes(attributes)
            val r = t.setLanguage(Locale.getDefault())
            if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) t.setLanguage(Locale.US)
            appliedVoice = null
            t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) = end(utteranceId)
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) = end(utteranceId)
                override fun onError(utteranceId: String?, errorCode: Int) = end(utteranceId)
                override fun onStop(utteranceId: String?, interrupted: Boolean) = end(utteranceId)
            })
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun end(id: String?) {
        main.post {
            val cb = id?.let { callbacks.remove(it) }
            if (callbacks.isEmpty()) finished()
            cb?.invoke()
        }
    }

    private fun say(ctx: Context, text: String, done: (() -> Unit)?) {
        val t = tts ?: return run { done?.invoke() }
        callbacks.clear()
        val id = "island-" + (++counter)
        if (done != null) callbacks[id] = done else callbacks[id] = {}
        duck(ctx)
        speaking = true
        val r = t.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
        if (r != TextToSpeech.SUCCESS) {
            callbacks.remove(id)
            finished()
            done?.invoke()
        }
    }

    /** Music and videos go quieter while it talks, then come back. */
    private fun duck(ctx: Context) {
        val am = ctx.getSystemService(AudioManager::class.java) ?: return
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener { }
            .build()
        focus?.let { am.abandonAudioFocusRequest(it) }
        focus = req
        am.requestAudioFocus(req)
        appContext = ctx.applicationContext
    }

    private var appContext: Context? = null

    private fun finished() {
        speaking = false
        val f = focus ?: return
        focus = null
        appContext?.getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(f)
    }

    /**
     * The nicest installed voice for the phone's language: highest quality first, then the right country,
     * then one that works offline.
     */
    private fun bestVoice(t: TextToSpeech): android.speech.tts.Voice? = try {
        val want = Locale.getDefault()
        t.voices.orEmpty()
            .filter { it.locale.language == want.language }
            .filter { !it.features.orEmpty().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) }
            .maxWithOrNull(
                compareBy<android.speech.tts.Voice>(
                    { it.quality },
                    { if (it.locale.country == want.country) 1 else 0 },
                    { if (it.isNetworkConnectionRequired) 0 else 1 },
                ),
            )
    } catch (_: Exception) {
        null
    }

    // ---- Natural voice (Groq Orpheus) --------------------------------------------------------------------

    /** Bumped to cancel whatever natural speech is being fetched or played. */
    @Volatile private var naturalGen = 0
    private var player: android.media.MediaPlayer? = null
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor()

    private fun stopNatural() {
        naturalGen++
        player?.let {
            try {
                it.stop()
            } catch (_: Exception) {
            }
            it.release()
        }
        player = null
    }

    /**
     * Fetches the speech a sentence or two at a time (Orpheus takes up to 200 characters) and plays the
     * pieces back to back, fetching the next while the current one plays. Falls back to the phone's voice
     * if Groq can't do it.
     */
    private fun speakNatural(ctx: Context, text: String, done: (() -> Unit)?) {
        val gen = naturalGen
        val parts = speechParts(text)
        val voice = Prefs(ctx).naturalVoiceName
        val files = java.util.concurrent.atomic.AtomicReferenceArray<java.io.File?>(parts.size)
        val failed = java.util.concurrent.atomic.AtomicReference<String?>(null)
        speaking = true
        duck(ctx)
        // Two pieces are made at a time, so the next one is usually ready before the current one ends.
        for ((i, part) in parts.withIndex()) {
            fetcher.execute {
                if (gen != naturalGen || failed.get() != null) return@execute
                try {
                    val wav = Groq.speech(ctx, part, voice)
                    val f = java.io.File(ctx.cacheDir, "voice-$gen-$i.wav")
                    f.writeBytes(wav)
                    files.set(i, f)
                } catch (e: Exception) {
                    failed.set(e.message ?: "error")
                }
            }
        }
        fun finish() {
            if (gen != naturalGen) return
            player?.release()
            player = null
            finished()
            for (k in 0 until files.length()) files.get(k)?.delete()
            done?.invoke()
        }
        fun play(i: Int) {
            if (gen != naturalGen) return
            if (i >= parts.size) return finish()
            // Wait (off the main thread) for this piece, then play it.
            Thread {
                val deadline = System.currentTimeMillis() + 12_000
                while (files.get(i) == null && failed.get() == null && gen == naturalGen && System.currentTimeMillis() < deadline) {
                    Thread.sleep(40)
                }
                main.post {
                    if (gen != naturalGen) return@post
                    val f = files.get(i)
                    if (f == null) {
                        log = "Natural voice: " + (failed.get() ?: "too slow") + ". Used the phone's voice."
                        if (failed.get() != null) naturalBrokenUntil = System.currentTimeMillis() + 10 * 60_000L
                        // Nothing said yet: say it all with the phone's voice; otherwise say the rest.
                        val rest = parts.drop(i).joinToString(" ")
                        finished()
                        speakPhone(ctx, rest, done)
                        return@post
                    }
                    try {
                        val mp = android.media.MediaPlayer()
                        mp.setAudioAttributes(attributes)
                        mp.setDataSource(f.absolutePath)
                        mp.setOnCompletionListener { play(i + 1) }
                        mp.setOnErrorListener { _, _, _ -> play(i + 1); true }
                        mp.prepare()
                        player?.release()
                        player = mp
                        mp.start()
                        log = "Natural voice (${voice.replaceFirstChar { it.uppercase() }})"
                    } catch (_: Exception) {
                        play(i + 1)
                    }
                }
            }.start()
        }
        play(0)
    }

    private val fetcher = java.util.concurrent.Executors.newFixedThreadPool(2)

    /**
     * Pieces for the natural voice: the first sentence on its own (short, so speaking starts sooner), then
     * the rest in pieces of up to 190 characters.
     */
    fun speechParts(text: String): List<String> {
        val all = chunks(text, 190)
        if (all.isEmpty()) return all
        val first = all[0]
        val cut = Regex("(?<=[.!?;:])\\s+").find(first)?.range?.first ?: return all
        if (cut < 20 || cut > 120) return all
        return listOf(first.substring(0, cut).trim(), first.substring(cut).trim()).filter { it.isNotEmpty() } + all.drop(1)
    }

    /** Splits text into pieces of at most [max] characters, at sentence ends where possible. */
    fun chunks(text: String, max: Int): List<String> {
        val out = ArrayList<String>()
        val sentences = Regex("(?<=[.!?;:])\\s+").split(text.trim()).filter { it.isNotBlank() }
        var cur = StringBuilder()
        fun flush() {
            if (cur.isNotBlank()) out += cur.toString().trim()
            cur = StringBuilder()
        }
        for (s in sentences) {
            var sentence = s
            while (sentence.length > max) {
                // Too long on its own: break at the last comma or space that fits.
                val cut = sentence.lastIndexOfAny(charArrayOf(',', ' '), max).takeIf { it > max / 3 } ?: max
                flush()
                out += sentence.substring(0, cut + if (cut < sentence.length && sentence[cut] == ',') 1 else 0).trim()
                sentence = sentence.substring(cut + 1).trim()
            }
            if (cur.length + sentence.length + 1 > max) flush()
            if (cur.isNotEmpty()) cur.append(' ')
            cur.append(sentence)
        }
        flush()
        return out
    }

    /** Island shorthand turned into something that reads well aloud ("Timer · 10 min" → "Timer, 10 minutes"). */
    fun speakable(text: String): String {
        var s = text
            .replace("✦", "").replace("♪", "").replace("“", "").replace("”", "").replace("\"", "")
            .replace(" · ", ", ").replace("·", ", ")
        fun unit(rx: String, one: String, many: String) {
            s = Regex(rx).replace(s) { m ->
                val n = m.groupValues[1]
                "$n " + if (n == "1") one else many
            }
        }
        unit("""\b(\d+)\s?h\b""", "hour", "hours")
        unit("""\b(\d+)\s?(?:min|m)\b""", "minute", "minutes")
        unit("""\b(\d+)\s?s\b""", "second", "seconds")
        return s.replace(Regex("\\s+"), " ").trim()
    }
}
