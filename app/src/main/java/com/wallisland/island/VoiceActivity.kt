package com.wallisland.island

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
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
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Talking to the island. Android only lets the app on screen use the microphone, so this is a small
 * see-through screen with an island-style card at the top: a dot-matrix voice wave while you speak, what
 * it heard, then what it did. The same card listens for a song ("What song is this?").
 */
class VoiceActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var header: TextView

    /** Red while the mic is open, grey otherwise. */
    private val liveDot = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Look.accent) }

    private fun live(on: Boolean) = liveDot.setColor(if (on) Look.accent else Look.GREY)

    private fun problem(title: String, why: String) {
        live(false)
        header.text = title
        status.text = why
        status.setTextColor(Look.GREY)
    }
    private lateinit var heard: TextView
    private lateinit var status: TextView
    private lateinit var wave: DotWave
    private lateinit var buttons: LinearLayout
    private var recognizer: SpeechRecognizer? = null
    private var songMode = false
    private var pendingCall: String? = null
    private var recording = false
    private val closeLater = Runnable { finish() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        songMode = intent.getBooleanExtra(EXTRA_SONG, false)
        buildCard()
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            status.text = "Allow the microphone to talk to the island"
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), REQ_MIC)
        } else {
            begin()
        }
        Haptics.tick(this)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val ok = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        when (requestCode) {
            REQ_MIC -> if (ok) begin() else status.text = "The microphone isn't allowed, so the island can't listen"
            REQ_CONTACTS -> {
                val name = pendingCall ?: return
                pendingCall = null
                if (ok) show(Commands.run(this, Commands.Action(Commands.Action.Kind.CALL, text = name)))
                else status.text = "Calling by name needs contacts access"
            }
        }
    }

    private fun begin() = if (songMode) listenForSong() else listenForSpeech()

    // ---- The card ------------------------------------------------------------------------------------------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun buildCard() {
        val root = FrameLayout(this).apply {
            setBackgroundColor(0x66000000)
            setOnClickListener { finish() }
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(18))
            background = GradientDrawable().apply {
                setColor(Look.BLACK)
                cornerRadius = dp(30).toFloat()
                setStroke(dp(1), 0x22FFFFFF)
            }
            elevation = dp(8).toFloat()
            // Tap the card itself to listen again after a miss.
            setOnClickListener { if (!recording && recognizer == null) begin() }
        }
        val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        top.addView(View(this).apply { background = liveDot }, LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(9) })
        header = TextView(this).apply {
            typeface = Look.dot(context)
            textSize = 12f
            letterSpacing = 0.08f
            setTextColor(Look.GREY)
        }
        top.addView(header)
        card.addView(top)

        wave = DotWave(this)
        card.addView(wave, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply { topMargin = dp(10) })

        heard = TextView(this).apply {
            typeface = Look.monoBold(context)
            textSize = 17f
            setTextColor(Look.WHITE)
            setPadding(0, dp(8), 0, 0)
        }
        card.addView(heard)
        status = TextView(this).apply {
            typeface = Look.mono(context)
            textSize = 13f
            setTextColor(Look.GREY)
            setPadding(0, dp(4), 0, 0)
        }
        card.addView(status)
        buttons = LinearLayout(this).apply { setPadding(0, dp(12), 0, 0); visibility = View.GONE }
        card.addView(buttons)

        val statusBar = resources.getIdentifier("status_bar_height", "dimen", "android")
            .let { if (it > 0) resources.getDimensionPixelSize(it) else dp(32) }
        root.addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP).apply {
            setMargins(dp(10), statusBar + dp(6), dp(10), 0)
        })
        setContentView(root)
    }

    private fun button(label: String, filled: Boolean = false, onClick: () -> Unit) {
        buttons.visibility = View.VISIBLE
        buttons.addView(TextView(this).apply {
            text = label.uppercase()
            typeface = Look.monoBold(context)
            textSize = 12f
            letterSpacing = 0.06f
            setTextColor(if (filled) Look.BLACK else Look.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(16), 0, dp(16), 0)
            background = GradientDrawable().apply {
                setColor(if (filled) Look.WHITE else Look.RAISED)
                cornerRadius = dp(20).toFloat()
            }
            setOnClickListener { onClick() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)).apply { marginEnd = dp(8) })
    }

    // ---- Speech ------------------------------------------------------------------------------------------

    private fun listenForSpeech() {
        header.text = "LISTENING"
        live(true)
        heard.text = ""
        status.text = "Try “timer 10 minutes”, “torch on”, “what's the weather”…"
        buttons.removeAllViews(); buttons.visibility = View.GONE
        main.removeCallbacks(closeLater)
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            problem("CAN'T LISTEN", "This phone has no speech recognition (install or update the Google app)")
            return
        }
        recognizer?.destroy()
        val r = SpeechRecognizer.createSpeechRecognizer(this)
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { wave.listening = true }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) { wave.level = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f) }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() { wave.listening = false; live(false) }
            override fun onEvent(eventType: Int, params: Bundle?) {}
            override fun onPartialResults(partial: Bundle?) {
                partial?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { heard.text = it }
            }
            override fun onResults(results: Bundle?) {
                wave.listening = false
                live(false)
                releaseRecognizer()
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                if (text.isBlank()) missed() else understand(text)
            }
            override fun onError(error: Int) {
                wave.listening = false
                releaseRecognizer()
                if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) problem("CAN'T LISTEN", "The microphone isn't allowed")
                else missed()
            }
        })
        r.startListening(
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1),
        )
    }

    private fun releaseRecognizer() {
        recognizer?.destroy()
        recognizer = null
    }

    private fun missed() {
        problem("DIDN'T CATCH THAT", "Tap the card to try again")
    }

    /** Rules first (instant, offline), then Gemini with a key, else a web search. */
    private fun understand(text: String) {
        heard.text = text.replaceFirstChar { it.uppercase() }
        val local = Commands.parse(text)
        if (local != null) {
            show(Commands.run(this, local))
            return
        }
        if (!Llm.hasKey(this)) {
            show(Commands.run(this, Commands.Action(Commands.Action.Kind.SEARCH, text = text)))
            return
        }
        header.text = "THINKING"
        status.text = "✦ Asking ${Llm.name(this)}…"
        wave.thinking = true
        Thread {
            val a = try {
                Commands.askAi(this, text)
            } catch (e: Exception) {
                runOnUiThread { wave.thinking = false; problem(Llm.name(this).uppercase(), e.message ?: "No answer") }
                return@Thread
            }
            runOnUiThread {
                wave.thinking = false
                if (a == null) show(Commands.Outcome.Unknown) else show(Commands.run(this, a))
            }
        }.start()
    }

    private fun show(o: Commands.Outcome) {
        when (o) {
            is Commands.Outcome.Done -> {
                header.text = "DONE"
                status.text = o.say
                status.setTextColor(Look.WHITE)
                Haptics.tick(this)
                // Close once it has said it (the voice carries on for the last word or two).
                if (Speaker.enabled(this)) Speaker.speak(this, o.say) { main.postDelayed(closeLater, 400) }
                main.postDelayed(closeLater, if (Speaker.enabled(this)) 8_000 else 1_400)
            }
            is Commands.Outcome.Answer -> {
                header.text = Llm.name(this).uppercase()
                status.text = o.text
                status.setTextColor(Look.WHITE)
                status.textSize = 15f
                Speaker.speak(this, o.text)
                main.postDelayed(closeLater, 20_000)
            }
            Commands.Outcome.Song -> {
                songMode = true
                listenForSong()
            }
            is Commands.Outcome.Web -> {
                // The card just opens the search; the island answers it out loud.
                try {
                    startActivity(Intent(Intent.ACTION_WEB_SEARCH).putExtra(android.app.SearchManager.QUERY, o.query))
                } catch (_: Exception) {
                }
                finish()
            }
            is Commands.Outcome.NeedContacts -> {
                pendingCall = o.name
                status.text = "Allow contacts to call people by name"
                requestPermissions(arrayOf(android.Manifest.permission.READ_CONTACTS), REQ_CONTACTS)
            }
            Commands.Outcome.Unknown -> {
                header.text = "NOT SURE"
                status.text = "I didn't know what to do with that"
                Speaker.speak(this, "Sorry, I'm not sure how to do that.")
                val said = heard.text.toString()
                button("Search it", filled = true) {
                    Commands.run(this, Commands.Action(Commands.Action.Kind.SEARCH, text = said))
                    finish()
                }
            }
        }
    }

    // ---- Songs -------------------------------------------------------------------------------------------

    private fun listenForSong() {
        header.text = "LISTENING FOR MUSIC"
        live(true)
        heard.text = ""
        status.text = "Hold the phone near the music"
        status.setTextColor(Look.GREY)
        buttons.removeAllViews(); buttons.visibility = View.GONE
        main.removeCallbacks(closeLater)
        recording = true
        wave.listening = true
        Thread {
            val pcm = try {
                record(SONG_SECONDS)
            } catch (_: Exception) {
                null
            }
            runOnUiThread {
                recording = false
                wave.listening = false
                live(false)
                if (pcm == null) { problem("CAN'T LISTEN", "Couldn't use the microphone"); return@runOnUiThread }
                header.text = "FINDING IT"
                status.text = "✦ Matching…"
                wave.thinking = true
            }
            if (pcm == null) return@Thread
            val song = SongId.identify(this, SongId.wav(pcm, RATE))
            runOnUiThread {
                wave.thinking = false
                if (song == null) {
                    problem(
                        "NO MATCH",
                        if (SongId.log.contains("didn't")) "Couldn't recognise it. Try closer to the speaker."
                        else "Couldn't recognise it (${SongId.log})",
                    )
                    button("Try again", filled = true) { listenForSong() }
                } else {
                    found(song)
                }
            }
        }.start()
    }

    /** Short recording from the mic, as 16-bit mono PCM, driving the wave as it goes. */
    @android.annotation.SuppressLint("MissingPermission") // Checked in onCreate before we get here.
    private fun record(seconds: Int): ByteArray {
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(MediaRecorder.AudioSource.MIC, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, RATE))
        val out = ByteArrayOutputStream(RATE * 2 * seconds)
        val buf = ShortArray(RATE / 10)
        val bytes = ByteArray(buf.size * 2)
        rec.startRecording()
        try {
            val end = SystemClock.elapsedRealtime() + seconds * 1000L
            while (SystemClock.elapsedRealtime() < end && !isFinishing) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) continue
                var sum = 0.0
                for (i in 0 until n) {
                    val s = buf[i].toInt()
                    sum += s * s
                    bytes[i * 2] = (s and 0xFF).toByte()
                    bytes[i * 2 + 1] = (s shr 8 and 0xFF).toByte()
                }
                out.write(bytes, 0, n * 2)
                val level = (sqrt(sum / n) / 6000.0).toFloat().coerceIn(0f, 1f)
                runOnUiThread { wave.level = level }
            }
        } finally {
            rec.stop()
            rec.release()
        }
        return out.toByteArray()
    }

    private fun found(song: SongId.Song) {
        header.text = "♪ " + song.via.uppercase()
        heard.text = song.title
        status.text = song.artist
        status.setTextColor(Look.WHITE)
        Haptics.notice(this)
        Speaker.speak(this, if (song.artist.isNotBlank()) "That's ${song.title}, by ${song.artist}." else "That's ${song.title}.")
        button("Spotify", filled = true) { SongId.open(this, song, spotify = true); finish() }
        button("YouTube") { SongId.open(this, song, spotify = false); finish() }
        SongId.remember(this, song)
        main.postDelayed(closeLater, 20_000)
    }

    override fun onStart() {
        super.onStart()
        showing = true
    }

    override fun onStop() {
        showing = false
        super.onStop()
        IslandService.current?.wakeSoon()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        releaseRecognizer()
        super.onDestroy()
    }

    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, android.R.anim.fade_out)
    }

    /** A row of dots that dance with your voice (or the music), and ripple slowly while thinking. */
    private class DotWave(ctx: Context) : View(ctx) {
        var level = 0f
            set(v) { field = field * 0.4f + v * 0.6f; invalidate() }
        var listening = false
            set(v) { field = v; invalidate() }
        var thinking = false
            set(v) { field = v; invalidate() }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: Canvas) {
            val cols = 24
            val rows = 5
            val pitch = width / cols.toFloat()
            val r = minOf(pitch * 0.22f, height / (rows * 2.6f))
            val t = SystemClock.uptimeMillis() / 1000f
            val rowPitch = height / rows.toFloat()
            for (c in 0 until cols) {
                val center = abs(c - (cols - 1) / 2f) / (cols / 2f)
                val wobble = (sin(t * 7f + c * 0.9f) + 1f) / 2f
                val h = when {
                    thinking -> 0.25f + 0.5f * ((sin(t * 3f - c * 0.45f) + 1f) / 2f)
                    listening -> (0.15f + level * (1.2f - center) * (0.55f + 0.45f * wobble)).coerceIn(0.15f, 1f)
                    else -> 0.15f
                }
                val lit = (h * rows).toInt().coerceIn(1, rows)
                for (row in 0 until rows) {
                    val fromMid = abs(row - (rows - 1) / 2f)
                    val on = fromMid < lit / 2f + 0.01f
                    paint.color = when {
                        !on -> Look.DOT_OFF
                        thinking -> Look.accent
                        c == cols / 2 && listening -> Look.accent
                        else -> Look.WHITE
                    }
                    canvas.drawCircle(pitch * (c + 0.5f), rowPitch * (row + 0.5f), r, paint)
                }
            }
            if (listening || thinking) postInvalidateOnAnimation()
        }
    }

    companion object {
        /** On screen now (so the wake word leaves the mic alone). */
        @Volatile var showing = false
            private set

        private const val EXTRA_SONG = "song"
        private const val REQ_MIC = 1
        private const val REQ_CONTACTS = 2
        private const val RATE = 16_000
        private const val SONG_SECONDS = 8

        /** Opens the voice card; [song] to go straight to "What song is this?". */
        fun open(ctx: Context, song: Boolean = false) {
            ctx.startActivity(
                Intent(ctx, VoiceActivity::class.java)
                    .putExtra(EXTRA_SONG, song)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS),
            )
        }
    }
}
