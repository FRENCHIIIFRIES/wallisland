package com.wallisland.island

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager

/**
 * An invisible, one-pixel screen that lets the island use the microphone. Android only gives the mic to
 * the app on screen (or to a microphone service started while it was on screen), so while the island
 * listens this sits on top, untouchable and unseen; taps go straight through to whatever is underneath.
 * It also gives the island's service its microphone status for the wake word, then closes at once.
 */
class MicActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        )
        window.setDimAmount(0f)
        window.setLayout(1, 1)
        window.setGravity(Gravity.TOP or Gravity.START)
        instance = this
    }

    override fun onResume() {
        super.onResume()
        val mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_GRANT
        val svc = IslandService.current
        if (svc == null) {
            finish()
            return
        }
        // On screen now: this is the moment Android allows the microphone service.
        svc.micActivityReady(mode)
        if (mode == MODE_GRANT) main.postDelayed({ finish() }, 300)
        // Never linger: the island finishes it when listening ends, and this is the backstop.
        main.postDelayed({ finish() }, MAX_MS)
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    companion object {
        const val MODE_GRANT = "grant"
        const val MODE_TALK = "talk"
        const val MODE_SONG = "song"
        private const val EXTRA_MODE = "mode"
        private const val MAX_MS = 20_000L

        @Volatile private var instance: MicActivity? = null

        fun start(ctx: Context, mode: String): Boolean = try {
            ctx.startActivity(
                Intent(ctx, MicActivity::class.java)
                    .putExtra(EXTRA_MODE, mode)
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or
                            Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or Intent.FLAG_ACTIVITY_NO_HISTORY,
                    ),
            )
            true
        } catch (_: Exception) {
            false
        }

        /** Listening is over: step aside. */
        fun done() {
            instance?.finish()
        }
    }
}
