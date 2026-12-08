package com.wallisland.island

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Trying the wake word out: say the name (and other things) and see, live, what the listener made of each,
 * whether it would wake, and what it's doing (downloading its model, listening, paused and why).
 */
class WakeTestActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var events: TextView
    private val lines = ArrayDeque<String>()

    private val tick = object : Runnable {
        override fun run() {
            status.text = IslandService.current?.wake?.log ?: "The island isn't running"
            main.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val name = Prefs(this).wakeName
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Look.BLACK)
            setPadding(dp(24), dp(56), dp(24), dp(32))
        }
        col.addView(TextView(this).apply {
            text = "TEST THE WAKE WORD"
            typeface = Look.dot(context)
            textSize = 13f
            letterSpacing = 0.1f
            setTextColor(Look.GREY)
        })
        col.addView(TextView(this).apply {
            text = "Say “$name”"
            typeface = Look.monoBold(context)
            textSize = 26f
            setTextColor(Look.WHITE)
            setPadding(0, dp(18), 0, dp(8))
        })
        col.addView(TextView(this).apply {
            text = "Then try other words, music or the TV: it should only wake for the name at the start of what you say."
            typeface = Look.mono(context)
            textSize = 13f
            setTextColor(Look.GREY)
        })
        status = TextView(this).apply {
            typeface = Look.mono(context)
            textSize = 13f
            setTextColor(Look.accent)
            setPadding(0, dp(24), 0, dp(16))
        }
        col.addView(status)
        events = TextView(this).apply {
            typeface = Look.mono(context)
            textSize = 15f
            setTextColor(Look.WHITE)
            setLineSpacing(dp(6).toFloat(), 1f)
        }
        col.addView(events, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(col)
    }

    override fun onResume() {
        super.onResume()
        val svc = IslandService.current
        if (svc != null) {
            // This screen is up: the moment Android lets the island hold the microphone.
            svc.micForeground(true)
            svc.wake.onHeard = { line -> main.post { add(line) } }
            svc.wake.update()
        }
        main.post(tick)
    }

    override fun onPause() {
        IslandService.current?.wake?.onHeard = null
        main.removeCallbacks(tick)
        super.onPause()
    }

    private fun add(line: String) {
        val time = java.text.DateFormat.getTimeInstance(java.text.DateFormat.MEDIUM).format(java.util.Date())
        lines.addFirst("$time  $line")
        while (lines.size > 10) lines.removeLast()
        events.text = lines.joinToString("\n")
    }

    companion object {
        fun open(ctx: Context) {
            ctx.startActivity(Intent(ctx, WakeTestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
