package com.wallisland.island

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Recognising the wake word in *your* voice, entirely on the phone.
 *
 * You say the name a few times when training; each recording becomes a template: a short sequence of MFCC
 * frames (the shape of the sound's spectrum every 10 ms, the classic speech fingerprint). Later, every bit of
 * speech the island hears is turned into the same kind of sequence and lined up against the templates with
 * dynamic time warping, which forgives saying it a little faster or slower. Close enough to your own
 * recordings and it wakes. Nothing leaves the phone, and nothing runs while it's quiet.
 */
object VoiceMatch {
    const val RATE = 16_000
    private const val FRAME = 400 // 25 ms
    const val HOP = 160 // 10 ms

    /** How much further than the recordings are from each other a new sound may be and still count. */
    private const val BAR = 1.3f
    private const val NFFT = 512
    private const val MELS = 26
    private const val CEPS = 12

    /** A trained voice: the recordings' fingerprints and how close a new sound must be to count. */
    class Model(val templates: List<Array<FloatArray>>, val threshold: Float) {
        val meanFrames = templates.map { it.size }.average().toFloat()

        fun toJson(): JSONObject = JSONObject()
            .put("threshold", threshold.toDouble())
            .put(
                "templates",
                JSONArray(templates.map { t -> JSONArray(t.map { f -> JSONArray(f.map { it.toDouble() }) }) }),
            )

        companion object {
            fun fromJson(o: JSONObject): Model? = try {
                val ts = o.getJSONArray("templates")
                val list = (0 until ts.length()).map { i ->
                    val t = ts.getJSONArray(i)
                    Array(t.length()) { j ->
                        val f = t.getJSONArray(j)
                        FloatArray(f.length()) { k -> f.getDouble(k).toFloat() }
                    }
                }
                if (list.isEmpty()) null else Model(list, o.getDouble("threshold").toFloat())
            } catch (_: Exception) {
                null
            }
        }
    }

    // ---- Features ----------------------------------------------------------------------------------------

    private val window = FloatArray(FRAME) { (0.54 - 0.46 * cos(2 * PI * it / (FRAME - 1))).toFloat() }

    /** Triangular mel filters over the FFT bins, 20 Hz to 7.6 kHz. */
    private val filters: Array<FloatArray> by lazy {
        fun mel(hz: Double) = 2595.0 * log10(1 + hz / 700.0)
        fun hz(m: Double) = 700.0 * (Math.pow(10.0, m / 2595.0) - 1)
        val lo = mel(20.0)
        val hi = mel(7600.0)
        val points = DoubleArray(MELS + 2) { hz(lo + (hi - lo) * it / (MELS + 1)) }
        val bins = points.map { (it / RATE * NFFT).toInt().coerceIn(0, NFFT / 2) }
        Array(MELS) { m ->
            FloatArray(NFFT / 2 + 1).also { f ->
                val a = bins[m]
                val b = max(bins[m + 1], a + 1)
                val c = max(bins[m + 2], b + 1)
                for (k in a until b) if (k <= NFFT / 2) f[k] = (k - a).toFloat() / (b - a)
                for (k in b until c) if (k <= NFFT / 2) f[k] = (c - k).toFloat() / (c - b)
            }
        }
    }

    private val dct: Array<FloatArray> by lazy {
        Array(CEPS) { i ->
            val n = i + 1 // c0 (loudness) is left out
            FloatArray(MELS) { m -> cos(PI * n * (m + 0.5) / MELS).toFloat() }
        }
    }

    /**
     * MFCC frames for [pcm] (16 kHz mono), with each coefficient's mean taken out so the microphone and the
     * room matter less than the word.
     */
    fun features(pcm: ShortArray): Array<FloatArray> {
        if (pcm.size < FRAME) return emptyArray()
        val count = 1 + (pcm.size - FRAME) / HOP
        val re = FloatArray(NFFT)
        val im = FloatArray(NFFT)
        val power = FloatArray(NFFT / 2 + 1)
        val mel = Array(count) { FloatArray(MELS) }
        val energy = FloatArray(count)
        for (f in 0 until count) {
            val start = f * HOP
            var prev = if (start > 0) pcm[start - 1].toFloat() else 0f
            for (i in 0 until NFFT) {
                if (i < FRAME) {
                    val x = pcm[start + i].toFloat()
                    re[i] = (x - 0.97f * prev) * window[i] // pre-emphasis
                    prev = x
                } else {
                    re[i] = 0f
                }
                im[i] = 0f
            }
            fft(re, im)
            for (k in 0..NFFT / 2) power[k] = re[k] * re[k] + im[k] * im[k]
            var total = 0f
            for (m in 0 until MELS) {
                var e = 0f
                val w = filters[m]
                for (k in w.indices) if (w[k] != 0f) e += w[k] * power[k]
                mel[f][m] = e
                total += e
            }
            energy[f] = ln(total + 1f)
        }
        // The room's hum, per band: the quietest tenth of the frames. Taken off every frame (keeping a
        // little), so the word looks the same in a quiet room and a noisy one.
        val noise = FloatArray(MELS) { m ->
            val v = FloatArray(count) { mel[it][m] }
            v.sort()
            v[(count / 10).coerceAtMost(count - 1)]
        }
        // Just the word: drop quiet frames at either end.
        val sortedE = energy.copyOf().also { it.sort() }
        val quiet = sortedE[(count / 10).coerceAtMost(count - 1)]
        val loud = sortedE[count - 1]
        val gate = quiet + (loud - quiet) * 0.2f
        var first = energy.indexOfFirst { it > gate }.coerceAtLeast(0)
        var last = energy.indexOfLast { it > gate }.coerceAtLeast(first)
        first = (first - 2).coerceAtLeast(0)
        last = (last + 2).coerceAtMost(count - 1)
        val kept = last - first + 1
        val out = Array(kept) { FloatArray(CEPS) }
        val logMel = FloatArray(MELS)
        for (f in 0 until kept) {
            val e = mel[first + f]
            for (m in 0 until MELS) logMel[m] = ln(max(e[m] - noise[m], 0.05f * e[m]) + 1f)
            val c = out[f]
            for (i in 0 until CEPS) {
                var s = 0f
                val d = dct[i]
                for (m in 0 until MELS) s += d[m] * logMel[m]
                c[i] = s
            }
        }
        // Cepstral mean normalisation.
        for (i in 0 until CEPS) {
            var mean = 0f
            for (f in out) mean += f[i]
            mean /= kept
            for (f in out) f[i] -= mean
        }
        return out
    }

    /** In-place radix-2 FFT. */
    private fun fft(re: FloatArray, im: FloatArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                var t = re[i]; re[i] = re[j]; re[j] = t
                t = im[i]; im[i] = im[j]; im[j] = t
            }
        }
        var len = 2
        while (len <= n) {
            val ang = -2 * PI / len
            val wr = cos(ang).toFloat()
            val wi = kotlin.math.sin(ang).toFloat()
            var i = 0
            while (i < n) {
                var cr = 1f
                var ci = 0f
                for (k in 0 until len / 2) {
                    val ar = re[i + k + len / 2] * cr - im[i + k + len / 2] * ci
                    val ai = re[i + k + len / 2] * ci + im[i + k + len / 2] * cr
                    re[i + k + len / 2] = re[i + k] - ar
                    im[i + k + len / 2] = im[i + k] - ai
                    re[i + k] += ar
                    im[i + k] += ai
                    val nr = cr * wr - ci * wi
                    ci = cr * wi + ci * wr
                    cr = nr
                }
                i += len
            }
            len = len shl 1
        }
    }

    // ---- Matching ----------------------------------------------------------------------------------------

    private fun dist(a: FloatArray, b: FloatArray): Float {
        var s = 0f
        for (i in a.indices) {
            val d = a[i] - b[i]
            s += d * d
        }
        return sqrt(s)
    }

    /**
     * Dynamic time warping between [t] and the start of [s] (symmetric steps, normalised by path length).
     * [openEnd]: [s] may run on past the word ("Emma, set a timer"), so the best place to stop is chosen.
     */
    fun dtw(t: Array<FloatArray>, s: Array<FloatArray>, openEnd: Boolean): Float {
        if (t.isEmpty() || s.isEmpty()) return Float.MAX_VALUE
        val n = t.size
        val m = if (openEnd) min(s.size, (n * 1.8f).toInt() + 1) else s.size
        // Keep the path near the diagonal: the word can't be more than twice as fast or slow.
        val band = max(n, m) / 2 + 4
        val inf = Float.MAX_VALUE / 4
        var prev = FloatArray(m) { inf }
        var cur = FloatArray(m)
        for (i in 0 until n) {
            java.util.Arrays.fill(cur, inf)
            val center = i.toFloat() * m / n
            val lo = max(0, (center - band).toInt())
            val hi = min(m - 1, (center + band).toInt())
            for (j in lo..hi) {
                val d = dist(t[i], s[j])
                cur[j] = when {
                    i == 0 && j == 0 -> 2 * d
                    else -> {
                        val up = if (i > 0) prev[j] + d else inf
                        val left = if (j > 0) cur[j - 1] + d else inf
                        val diag = if (i > 0 && j > 0) prev[j - 1] + 2 * d else inf
                        min(diag, min(up, left))
                    }
                }
            }
            val tmp = prev; prev = cur; cur = tmp
        }
        if (!openEnd) return prev[m - 1] / (n + m)
        var best = inf
        val from = max(0, (n * 0.6f).toInt() - 1)
        for (j in from until m) best = min(best, prev[j] / (n + j + 1))
        return best
    }

    /**
     * How far a stretch of audio is from the trained voice. Speech that runs on past the name ("Emma, set a
     * timer") is also tried cut down to about the name's length, so only the name is compared.
     */
    fun score(model: Model, pcm: ShortArray): Float {
        var best = score(model, features(pcm))
        // Noise makes everything look a bit less alike, the right word included: allow for it.
        val allowance = 1f + ((30f - snrDb(pcm)) / 50f).coerceIn(0f, 0.3f)
        // Frames of audio for the name, plus the bit of quiet the segmenter keeps in front.
        val nameSamples = ((model.meanFrames + 14) * HOP).toInt()
        for (k in floatArrayOf(1.0f, 1.25f, 1.6f)) {
            val len = (nameSamples * k).toInt()
            if (len < pcm.size - HOP * 10) best = min(best, score(model, features(pcm.copyOf(len))))
        }
        return best / allowance
    }

    /** Roughly how far the speech stands above the background, in dB. */
    fun snrDb(pcm: ShortArray): Float {
        val n = pcm.size / HOP
        if (n < 4) return 40f
        val e = FloatArray(n) { f ->
            var s = 0.0
            for (i in 0 until HOP) { val x = pcm[f * HOP + i].toDouble(); s += x * x }
            (10 * log10(s / HOP + 1.0)).toFloat()
        }
        e.sort()
        return e[n - 1] - e[n / 10]
    }

    /** Whether [pcm] is the name, at a [sensitivity] of 0 (strict), 1 (normal) or 2 (relaxed). */
    fun wakes(model: Model, pcm: ShortArray, sensitivity: Int = 1): Boolean =
        score(model, pcm) < model.threshold * when (sensitivity) {
            0 -> 0.88f
            2 -> 1.14f
            else -> 1f
        }

    /** How far a sound is from the trained voice (lower is closer): the mean of its two best matches. */
    fun score(model: Model, seq: Array<FloatArray>): Float {
        val d = model.templates.map { dtw(it, seq, openEnd = true) }.sorted()
        return if (d.size >= 2) (d[0] + d[1]) / 2 else d.firstOrNull() ?: Float.MAX_VALUE
    }

    /**
     * A model from a few recordings of the name. The bar is set from how much the recordings differ from
     * each other: a new sound has to be about as close to them as they are to one another.
     */
    fun train(samples: List<Array<FloatArray>>): Model {
        val pair = ArrayList<Float>()
        for (i in samples.indices) for (j in samples.indices) if (i != j) pair += dtw(samples[i], samples[j], openEnd = false)
        val mean = if (pair.isEmpty()) 10f else pair.average().toFloat()
        return Model(samples, mean * BAR)
    }

    /** 0..1: how sure, for the test screen (1 = spot on, 0.5 = right at the bar). */
    fun confidence(model: Model, score: Float): Float = (1f / (1f + exp((score / model.threshold - 1f) * 8f)))
}

/**
 * Finds bits of speech in a stream of audio: the noise floor is tracked as it changes, and anything a good
 * deal louder for long enough becomes a segment (with a little audio either side). Long speech is cut off
 * after [maxMs] (the name comes first, so that's all that's needed).
 */
class Segmenter(private val maxMs: Int = 1_600, private val onSegment: (ShortArray) -> Unit) {
    private val hop = VoiceMatch.HOP
    private val pre = 12 // frames kept from before speech starts
    private val history = ArrayDeque<ShortArray>()
    private val current = ArrayList<ShortArray>()
    private var floor = Float.NaN
    private var voiced = 0
    private var quiet = 0
    private var inSpeech = false
    private var skipping = false
    private val carry = ShortArray(hop)
    private var carried = 0

    /** Loudness of the last frame above the noise floor, 0..1, for meters. */
    @Volatile var level = 0f
        private set

    /** Nothing but digital zeros for a while: the phone is giving us a muted mic. */
    @Volatile var deadSilence = false
        private set
    private var zeroFrames = 0

    fun reset() {
        history.clear(); current.clear()
        voiced = 0; quiet = 0; inSpeech = false; skipping = false; carried = 0
    }

    fun feed(buf: ShortArray, n: Int) {
        var i = 0
        while (i < n) {
            val take = min(hop - carried, n - i)
            System.arraycopy(buf, i, carry, carried, take)
            carried += take
            i += take
            if (carried == hop) {
                frame(carry.copyOf())
                carried = 0
            }
        }
    }

    private fun frame(f: ShortArray) {
        var sum = 0.0
        var zero = true
        for (x in f) {
            if (x.toInt() != 0) zero = false
            sum += x * x.toDouble()
        }
        zeroFrames = if (zero) zeroFrames + 1 else 0
        deadSilence = zeroFrames > 200
        val e = (10 * log10(sum / f.size + 1.0)).toFloat()
        if (floor.isNaN()) floor = e
        // Down quickly, up slowly (about 2 dB a second), so speech doesn't become the new floor.
        floor = if (e < floor) floor * 0.85f + e * 0.15f else floor + 0.02f
        val loud = e > floor + 10f && e > 30f
        level = ((e - floor) / 30f).coerceIn(0f, 1f)

        if (!inSpeech) {
            history.addLast(f)
            while (history.size > pre) history.removeFirst()
            voiced = if (loud) voiced + 1 else 0
            if (voiced >= 3) {
                inSpeech = true
                skipping = false
                quiet = 0
                current.clear()
                current.addAll(history)
                history.clear()
            }
            return
        }
        if (!skipping) current.add(f)
        quiet = if (loud) 0 else quiet + 1
        val frames = current.size
        when {
            // Speech over (a fifth of a second of quiet).
            quiet >= 20 -> {
                if (!skipping) emit(current.size - quiet + 5)
                inSpeech = false
                voiced = 0
                current.clear()
            }
            // Long enough to hold the name: check it now, ignore the rest of this stretch.
            !skipping && frames * hop >= maxMs * VoiceMatch.RATE / 1000 -> {
                emit(frames)
                skipping = true
                current.clear()
            }
        }
    }

    private fun emit(frames: Int) {
        val keep = frames.coerceIn(0, current.size)
        if (keep * hop < VoiceMatch.RATE / 5) return // under 0.2 s: a click or a cough
        val out = ShortArray(keep * hop)
        for (k in 0 until keep) System.arraycopy(current[k], 0, out, k * hop, hop)
        onSegment(out)
    }
}
