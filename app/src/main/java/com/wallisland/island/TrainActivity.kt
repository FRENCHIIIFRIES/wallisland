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
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.sin

/**
 * Teaching the island your voice: say the name five times, each on its own, and it learns how *you* say it.
 * Then you can try it out, and other words, to see what it reacts to. Everything stays on the phone.
 */
class TrainActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val samples = ArrayList<Array<FloatArray>>()
    private val peaks = ArrayList<Float>()
    private var model: VoiceMatch.Model? = null

    @Volatile private var running = false
    private var recorder: Thread? = null

    private lateinit var title: TextView
    private lateinit var status: TextView
    private lateinit var progress: Progress
    private lateinit var meter: Meter
    private lateinit var doneButton: TextView

    private val name get() = Prefs(this).wakeName

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Look.BLACK)
            setPadding(dp(24), dp(56), dp(24), dp(32))
        }
        col.addView(TextView(this).apply {
            text = "TRAIN YOUR VOICE"
            typeface = Look.dot(context)
            textSize = 13f
            letterSpacing = 0.1f
            setTextColor(Look.GREY)
        })
        title = TextView(this).apply {
            typeface = Look.monoBold(context)
            textSize = 26f
            setTextColor(Look.WHITE)
            setPadding(0, dp(18), 0, dp(6))
        }
        col.addView(title)
        progress = Progress(this)
        col.addView(progress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(28)).apply { topMargin = dp(8) })
        meter = Meter(this)
        col.addView(meter, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(60)).apply { topMargin = dp(28) })
        status = TextView(this).apply {
            typeface = Look.mono(context)
            textSize = 15f
            setTextColor(Look.GREY)
            setPadding(0, dp(24), 0, dp(24))
        }
        col.addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val buttons = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        buttons.addView(button("Start over", filled = false) { startOver() })
        doneButton = button("Done", filled = true) { finishTraining() }
        buttons.addView(doneButton)
        col.addView(buttons)
        setContentView(col)
        startOver()
    }

    private fun button(label: String, filled: Boolean, onClick: () -> Unit): TextView {
        val d = resources.displayMetrics.density
        return TextView(this).apply {
            text = label.uppercase()
            typeface = Look.monoBold(context)
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(if (filled) Look.BLACK else Look.WHITE)
            setPadding((18 * d).toInt(), 0, (18 * d).toInt(), 0)
            background = GradientDrawable().apply {
                setColor(if (filled) Look.WHITE else Look.RAISED)
                cornerRadius = 22 * d
            }
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (44 * d).toInt()).apply {
                marginEnd = (10 * d).toInt()
            }
        }
    }

    // ---- Steps -------------------------------------------------------------------------------------------

    private fun startOver() {
        samples.clear()
        peaks.clear()
        model = null
        progress.count = 0
        doneButton.visibility = View.GONE
        prompt()
    }

    private fun prompt() {
        if (model == null) {
            title.text = "Say “$name”"
            status.text = "On its own, the way you'd call it. ${samples.size + 1} of $TAKES.\n\n" +
                "Somewhere fairly quiet works best. Wait for the dots to settle between takes."
        }
    }

    /** A bit of speech came in (on the recording thread). */
    private fun heard(pcm: ShortArray) {
        val m = model
        if (m != null) {
            val v = VoiceMatch.judge(m, pcm, Prefs(this).wakeSensitivity)
            val wakes = v.wakes
            val sure = (VoiceMatch.confidence(v) * 100).toInt()
            main.post {
                status.setTextColor(if (wakes) Look.WHITE else Look.GREY)
                status.text = if (wakes) {
                    "✓ That's you saying “$name” ($sure%). The island would wake.\n\nTry other words too: they shouldn't."
                } else {
                    "✗ Not the name: ${v.why} ($sure%). Nothing would happen.\n\nSay “$name” again, or tap Start over to re-record."
                }
                if (wakes) Haptics.tick(this)
            }
            return
        }
        val seconds = pcm.size / VoiceMatch.RATE.toFloat()
        val feats = VoiceMatch.features(pcm)
        val problem = when {
            seconds > 1.5f || feats.size > 130 -> "That was long. Just “$name”, on its own."
            feats.size < 18 -> "That was very short. Say the whole name."
            samples.size >= 2 && unlike(feats) -> "That didn't sound like the others (noise?). Try that one again."
            else -> null
        }
        main.post {
            if (problem != null) {
                status.setTextColor(Look.GREY)
                status.text = problem
                return@post
            }
            samples += feats
            peaks += VoiceMatch.peakDb(pcm)
            progress.count = samples.size
            Haptics.tick(this)
            if (samples.size < TAKES) {
                status.setTextColor(Look.WHITE)
                status.text = "Got it. Again: ${samples.size + 1} of $TAKES."
                return@post
            }
            val trained = VoiceMatch.train(samples.toList(), peaks.toList())
            model = trained
            WakeWord.saveModel(this, trained)
            title.text = "Trained"
            status.setTextColor(Look.WHITE)
            status.text = "Now try it: say “$name” and see if it knows it's you. Try a few other words too.\n\n" +
                "Tap Done to switch the wake word on."
            doneButton.visibility = View.VISIBLE
        }
    }

    /** Far from the takes so far: probably a noise or a different word. */
    private fun unlike(f: Array<FloatArray>): Boolean {
        val toOthers = samples.map { VoiceMatch.dtw(it, f, openEnd = false) }.average()
        var pair = 0.0
        var n = 0
        for (i in samples.indices) for (j in samples.indices) if (i < j) { pair += VoiceMatch.dtw(samples[i], samples[j], openEnd = false); n++ }
        val usual = if (n == 0) toOthers else pair / n
        return toOthers > usual * 2.2
    }

    private fun finishTraining() {
        val p = Prefs(this)
        p.wakeWord = true
        // This screen is up: the moment Android lets the island become a microphone service.
        IslandService.current?.let {
            it.micForeground(true)
            it.wake.reload()
        }
        finish()
    }

    // ---- Recording ---------------------------------------------------------------------------------------

    override fun onResume() {
        super.onResume()
        // The island's own listening steps aside while you train.
        IslandService.current?.wake?.stop()
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        startRecording()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startRecording()
        } else {
            status.text = "The island needs the microphone to learn your voice."
        }
    }

    override fun onPause() {
        stopRecording()
        super.onPause()
        IslandService.current?.wakeSoon()
    }

    @android.annotation.SuppressLint("MissingPermission") // Checked in onResume.
    private fun startRecording() {
        if (running) return
        running = true
        recorder = Thread {
            val min = AudioRecord.getMinBufferSize(VoiceMatch.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            // The same source the wake word listens with, so the recordings sound the same to it.
            val rec = try {
                AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, VoiceMatch.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 6400))
            } catch (_: Exception) {
                null
            }
            if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
                rec?.release()
                main.post { status.text = "Couldn't open the microphone." }
                running = false
                return@Thread
            }
            val seg = Segmenter { heard(it) }
            val buf = ShortArray(1600)
            rec.startRecording()
            try {
                while (running) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n > 0) {
                        seg.feed(buf, n)
                        meter.level = seg.level
                    }
                }
            } finally {
                try {
                    rec.stop()
                } catch (_: Exception) {
                }
                rec.release()
            }
        }.apply { name = "train-voice"; start() }
    }

    private fun stopRecording() {
        running = false
        recorder?.join(500)
        recorder = null
    }

    override fun onDestroy() {
        stopRecording()
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ---- Views -------------------------------------------------------------------------------------------

    /** Five dots, lit as the takes come in. */
    private class Progress(ctx: Context) : View(ctx) {
        var count = 0
            set(v) { field = v; invalidate() }
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: Canvas) {
            val r = height * 0.32f
            for (i in 0 until TAKES) {
                p.color = if (i < count) Look.accent else Look.DOT_OFF
                canvas.drawCircle(r + i * r * 3.2f, height / 2f, r, p)
            }
        }
    }

    /** A dot-matrix level meter that moves with your voice. */
    private class Meter(ctx: Context) : View(ctx) {
        @Volatile var level = 0f
            set(v) { field = field * 0.5f + v * 0.5f; postInvalidateOnAnimation() }
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: Canvas) {
            val cols = 28
            val rows = 7
            val pitch = width / cols.toFloat()
            val rowPitch = height / rows.toFloat()
            val r = minOf(pitch, rowPitch) * 0.3f
            val t = SystemClock.uptimeMillis() / 1000f
            for (c in 0 until cols) {
                val center = abs(c - (cols - 1) / 2f) / (cols / 2f)
                val wobble = (sin(t * 7f + c * 0.9f) + 1f) / 2f
                val h = (0.12f + level * 1.6f * (1.15f - center) * (0.6f + 0.4f * wobble)).coerceIn(0.12f, 1f)
                val lit = (h * rows).toInt().coerceIn(1, rows)
                for (row in 0 until rows) {
                    val on = abs(row - (rows - 1) / 2f) < lit / 2f + 0.01f
                    p.color = if (on) Look.WHITE else Look.DOT_OFF
                    canvas.drawCircle(pitch * (c + 0.5f), rowPitch * (row + 0.5f), r, p)
                }
            }
        }
    }

    companion object {
        const val TAKES = 5
        private const val REQ_MIC = 7

        fun open(ctx: Context) {
            ctx.startActivity(Intent(ctx, TrainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
