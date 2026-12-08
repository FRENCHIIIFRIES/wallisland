package com.wallisland.island

import android.os.SystemClock

/**
 * The room's background level (a fan, traffic, a hum), in dB: the quietest moment of the last couple of
 * seconds. Speech is whatever stands well above it, and a pause is when the sound drops back to it.
 *
 * The digital silence a microphone gives while it starts up is ignored; counting it once made the fan look
 * like speech, so recordings never ended.
 */
class NoiseFloor(private val windowFrames: Int) {
    private val values = FloatArray(windowFrames)
    private var count = 0
    private var pos = 0

    /** The background level, or NaN until there's been some real sound. */
    var level = Float.NaN
        private set

    fun add(db: Float) {
        if (db < SILENCE_DB) return
        values[pos] = db
        pos = (pos + 1) % windowFrames
        if (count < windowFrames) count++
        var m = Float.MAX_VALUE
        for (i in 0 until count) if (values[i] < m) m = values[i]
        level = m
    }

    fun ready() = count >= 3

    companion object {
        /** Below this, a frame is digital silence (the mic starting up, or muted), not a quiet room. */
        const val SILENCE_DB = 8f
    }
}

/** What happened the last time the assistant ran, step by step with timings, for Settings. */
object Trace {
    private val steps = ArrayList<String>()
    private var t0 = 0L

    @Synchronized
    fun start(what: String) {
        steps.clear()
        t0 = SystemClock.elapsedRealtime()
        steps += what
    }

    @Synchronized
    fun step(what: String) {
        if (steps.isEmpty()) start("…")
        val s = (SystemClock.elapsedRealtime() - t0) / 100 / 10.0
        steps += "${s}s $what"
        while (steps.size > 12) steps.removeAt(1)
    }

    @Synchronized
    fun text(): String = if (steps.isEmpty()) "Nothing yet" else steps.joinToString(" → ")
}
