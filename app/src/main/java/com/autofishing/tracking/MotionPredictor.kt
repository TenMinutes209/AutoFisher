package com.autofishing.tracking

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sign

/** One float sample: capture timestamp (seconds, monotonic), x (px), confidence. */
data class FloatSample(val t: Double, val x: Double, val conf: Double)

/**
 * Mirrors afcore.MotionPredictor: time-weighted linear regression over the last few
 * samples + reflection at the bar edges (pong motion). Velocity is in px/s at the actual
 * frame resolution; anomaly tags: position_reset, reversal, frame_gap, non_monotonic, vel_outlier.
 */
class MotionPredictor(
    windowSize: Int, minSamples: Int, maxSampleAge: Double, velOutlier: Double, tauW: Double,
    private val resetJump: Double
) {
    constructor(p: com.autofishing.vision.Params) : this(
        p.i("tracking.windowSize", 5), p.i("tracking.minSamplesForVelocity", 2),
        p.d("tracking.maxSampleAgeSec", 0.22), p.d("tracking.velocityOutlierPxPerSec", 4500.0),
        p.d("tracking.regressionTauSec", 0.08), p.d("click.floatResetJumpPx", 120.0)
    )

    private val window = windowSize
    private val minSamples = minSamples
    private val maxAge = maxSampleAge
    private val velOutlier = velOutlier
    private val tauW = tauW
    private val samples = ArrayList<FloatSample>(window + 4)

    var v: Double = 0.0; private set
    var vConf: Double = 0.0; private set
    var lastX: Double? = null; private set
    var lastT: Double? = null; private set
    var lo: Double? = null; private set
    var hi: Double? = null; private set
    var reversals: Int = 0; private set
    var fitSerial: Int = 0; private set
    var lastFrameDt: Double = 0.0; private set
    val anomalies = ArrayList<String>()

    fun reset(keepBounds: Boolean = true) {
        samples.clear()
        v = 0.0; vConf = 0.0; lastX = null; lastT = null
        if (!keepBounds) { lo = null; hi = null }
    }

    /** Keep only samples with t >= minT (used after a feedback resets the motion model). */
    fun retainSamplesSince(minT: Double) {
        val keep = samples.filter { it.t >= minT }.toList()
        samples.clear(); samples.addAll(keep)
    }

    /** Zero velocity without dropping the sample window. */
    fun zeroVelocity() { v = 0.0; vConf = 0.0 }

    fun setBounds(loV: Double, hiV: Double) { lo = loV; hi = hiV }

    /** Add an observed sample; returns an anomaly tag ("" when normal). */
    fun update(t: Double, x: Double, conf: Double, bounds: Pair<Double, Double>): String {
        if (lo == null) lo = bounds.first
        if (hi == null) hi = bounds.second
        var tag = ""
        val lt = lastT
        if (lt != null) {
            val dt = t - lt
            lastFrameDt = dt
            if (dt <= 0) return "non_monotonic"
            if (dt > 0.25) tag = "frame_gap"
        }
        val lx = lastX
        if (lx != null && lt != null) {
            val dt = Math.max(1e-3, t - lt)
            val plausible = abs(v) * dt + 70.0 * (dt / 0.041)
            if (abs(x - lx) > Math.max(resetJump, plausible)) {
                samples.clear(); v = 0.0; vConf = 0.0
                tag = "position_reset"
            } else if (abs(v) > 250.0) {
                val pred = lx + v * dt
                if ((x - pred) * v < 0 && abs(x - pred) > 22.0) {
                    // direction flipped at a bar edge: discard old-direction samples
                    val keep = if (samples.isNotEmpty()) samples.subList(samples.size - 1, samples.size).toList() else emptyList()
                    samples.clear()
                    for (s in keep) if (t - s.t <= 0.06) samples.add(s)
                    v = 0.0; vConf = 0.0; reversals++
                    tag = "reversal"
                }
            }
        }
        samples.add(FloatSample(t, x, conf))
        samples.removeAll { t - it.t > maxAge }
        while (samples.size > window) samples.removeAt(0)
        fit(t)
        lastX = x; lastT = t
        return tag
    }

    private fun fit(tNow: Double) {
        val n = samples.size
        if (n < minSamples) return
        val span = samples[n - 1].t - samples[0].t
        if (span < 0.012) return
        var sw = 0.0; var swt = 0.0; var swtt = 0.0; var swx = 0.0; var swtx = 0.0
        for (s in samples) {
            val w = exp(-(tNow - s.t) / tauW) * Math.max(0.05, s.conf)
            val dt = s.t - tNow
            sw += w; swt += w * dt; swtt += w * dt * dt
            swx += w * s.x; swtx += w * dt * s.x
        }
        val den = sw * swtt - swt * swt
        if (abs(den) < 1e-12) return
        var vv = (sw * swtx - swt * swx) / den
        if (abs(vv) > velOutlier) {
            anomalies.add("vel_outlier")
            vv = sign(vv) * velOutlier
        }
        v = vv
        val newest = samples[n - 1].t
        vConf = minOf(1.0, (0.4 + 0.15 * n) * exp(-Math.max(0.0, tNow - newest) / 0.12))
        fitSerial++
    }

    /** Position after dt seconds inside [lo, hi] with perfect reflection. */
    fun reflectPosition(x: Double, vv: Double, dt: Double, loB: Double, hiB: Double): Double {
        if (dt == 0.0 || vv == 0.0 || hiB <= loB) return x
        val span = hiB - loB
        var m = ((x - loB) + vv * dt) % (2.0 * span)
        if (m < 0) m += 2.0 * span
        if (m > span) m = 2.0 * span - m
        return loB + m
    }

    /** Returns (predicted x, confidence) at tFuture, using reflection inside bounds. */
    fun predict(tFuture: Double, bounds: Pair<Double, Double>, horizonSec: Double = 0.28): Pair<Double, Double> {
        val lx = lastX ?: return Pair(0.0, 0.0)
        val lt = lastT ?: return Pair(0.0, 0.0)
        val dt = Math.max(0.0, Math.min(horizonSec, tFuture - lt))
        val x = reflectPosition(lx, if (vConf > 0) v else 0.0, dt, bounds.first, bounds.second)
        if (dt == 0.0) return Pair(lx, 1.0)
        return Pair(x, vConf)
    }

    fun age(tNow: Double): Double = if (lastT != null) tNow - lastT!! else 1e9

    /** Test/diagnostic helper: number of retained samples. */
    fun samplesSizeForTest(maxAge: Double = Double.MAX_VALUE): Int = samples.count { lastT == null || lastT!! - it.t <= maxAge }
}
