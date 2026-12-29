package com.autofishing.automation

import com.autofishing.tracking.MotionPredictor
import com.autofishing.vision.Params

/** Reeling frame input to the round manager (mirrors afcore.ReelFrame). */
data class ReelFrame(
    val t: Double,
    val bar: Boolean,
    val barLeft: Int = 0,
    val barRight: Int = 0,
    val floatFound: Boolean = false,
    val floatX: Double = 0.0,
    val floatConf: Double = 0.0,
    val yellowOk: Boolean = false,
    val yl: Int = 0,
    val yr: Int = 0,
    val yconf: Double = 0.0,
    val flash: Double = 0.0,
    val effectText: Boolean = false
)

/** Click decision produced by the round manager (mirrors afcore action dict). */
data class ReelAction(
    val t: Double, val round: Int, val xCapture: Double, val v: Double, val predX: Double,
    val zoneL: Int, val zoneR: Int, val tau: Double, val marg: Double
)

data class RoundState(
    var roundId: Int = 1,
    var lastClickTs: Double = -1e9,
    var lastYellowRange: IntArray? = null,
    var lastFloatPosition: Double? = null,
    var clickPending: Boolean = false,
    var roundArmed: Boolean = true,
    var successCount: Int = 0,
    var lastFeedbackTs: Double = -1e9,
    var clickXPred: Double = 0.0,
    var clickZone: IntArray? = null,
    var unconfirmedCount: Int = 0,
    val lastClickMeta: MutableMap<String, Any> = HashMap()
)

data class ReelEvent(val t: Double, val kind: String, val fields: Map<String, Any> = emptyMap())

/** Decision trace of one frame (debug overlay). */
data class ReelDecision(
    val t: Double, val x: Double, val v: Double, val pred: Double, val marg: Double, val hit: Boolean,
    val lo: Double, val hi: Double, val conf: Double, val reliable: Boolean, val stationary: Boolean
)

/**
 * Mirrors afcore.ReelRoundManager: one click per reeling round, re-arm only on real
 * feedback cues + fresh float motion, unlimited consecutive rounds, same-zone consecutive
 * rounds supported (re-arm never depends on the yellow zone changing).
 */
class ReelRoundManager(private val p: Params, private val W: Int, private val H: Int) {
    val sx: Double = W / 1080.0
    val sy: Double = H / 2400.0
    private val latencyDefault = p.d("click.defaultLatencyMs", 60.0) / 1000.0
    private val flashMinFrac = p.d("detectors.flashMinFrac", 0.25)
    private val zoneTol = p.d("click.zoneChangeTolerancePx", 12.0) * sx
    private val zoneConfirmFrames = p.i("detectors.zoneConfirmFrames", 2)
    private val minYellowW = Math.round(p.f("detectors.yellowMinWidthPx") * sx)
    private val floatResetJump = p.d("click.floatResetJumpPx", 120.0) * sx
    private val rearmNoFeedbackMs = p.d("click.rearmNoFeedbackMs", 700.0) / 1000.0
    private val minPredictConf = p.d("click.minPredictConf", 0.35)
    private val jitterMs = p.d("click.jitterMs", 12.0)
    private val horizon = p.d("tracking.predictionHorizonSec", 0.28)

    val predictor = MotionPredictor(p)
    val round = RoundState()
    var zone: IntArray? = null
    private var zoneCandidate: IntArray? = null
    private var zoneCandidateCount = 0
    var feedbackSeen = false; private set
    var feedbackKind = ""; private set
    var stationarySince: Double? = null
    private var barSeenOnce = false
    private var barMissingSince: Double? = null
    private var lastFloatX: Double? = null
    val events = ArrayList<ReelEvent>()
    var latencyTotalS: Double = latencyDefault
    var latencyJitterFn: (() -> Double)? = null
    var lastDecision: ReelDecision? = null
    var lastBarSeenT: Double = -1e9
    var retryOnNewPass = true
    var virtualClicks = false
    private var leftZoneSince: Double? = null
    private var fitSerialAtFeedback = -1
    private var motionSince: Double? = null

    private fun emit(kind: String, t: Double, vararg fields: Pair<String, Any>) {
        events.add(ReelEvent(t, kind, mapOf("t" to round3(t), "kind" to kind) + fields))
    }

    private fun round3(v: Double): Double = Math.round(v * 1000.0) / 1000.0

    private fun bounds(): Pair<Double, Double> =
        Pair(p.d("layout.barLeft", 0.2704) * W, p.d("layout.barRight", 0.7602) * W)

    private fun confirmZone(f: ReelFrame): IntArray {
        val z = zone
        if (z == null) {
            val c = zoneCandidate
            if (c == null || Math.abs(f.yl - c[0]) > 14 || Math.abs(f.yr - c[1]) > 14) {
                zoneCandidate = intArrayOf(f.yl, f.yr); zoneCandidateCount = 1
            } else zoneCandidateCount++
            if (zoneCandidateCount >= zoneConfirmFrames) {
                zone = zoneCandidate!!.copyOf()
                emit("zone_confirmed", f.t, "yl" to zone!![0], "yr" to zone!![1])
            }
            return zoneCandidate!!
        }
        if (Math.abs(f.yl - z[0]) > 14 || Math.abs(f.yr - z[1]) > 14) {
            val c = zoneCandidate
            if (c == null || Math.abs(f.yl - c[0]) > 14 || Math.abs(f.yr - c[1]) > 14) {
                zoneCandidate = intArrayOf(f.yl, f.yr); zoneCandidateCount = 1
            } else zoneCandidateCount++
            if (zoneCandidateCount >= zoneConfirmFrames) {
                zone = zoneCandidate!!.copyOf()
                emit("zone_changed", f.t, "yl" to zone!![0], "yr" to zone!![1])
            }
        } else {
            zoneCandidate = null; zoneCandidateCount = 0
            if (f.floatFound && Math.abs(f.floatX - z[0]) > 40 && Math.abs(f.floatX - z[1]) > 40 && f.yconf >= 0.8) {
                val nl = Math.round(0.7 * z[0] + 0.3 * f.yl).toInt()
                val nr = Math.round(0.7 * z[1] + 0.3 * f.yr).toInt()
                zone = intArrayOf(nl, nr)
            }
        }
        return zone!!
    }

    fun onFrame(f: ReelFrame): List<ReelAction> {
        val actions = ArrayList<ReelAction>(1)
        val t = f.t
        val bounds = bounds()
        // ---- bar presence ----
        if (!f.bar) {
            if (barSeenOnce && barMissingSince == null) {
                barMissingSince = t
                if (round.clickPending && !feedbackSeen) markFeedback(t, "bar_disappeared")
            }
            val bms = barMissingSince
            if (bms != null && t - bms > 0.06) {
                emit("bar_gone", t, "pending" to round.clickPending)
                barSeenOnce = false
                predictor.reset(keepBounds = true)
                lastFloatX = null
                stationarySince = null
                if (!round.clickPending) round.roundArmed = true
            }
            return actions
        }
        barMissingSince = null
        lastBarSeenT = t
        if (!barSeenOnce) {
            barSeenOnce = true
            emit("bar_start", t)
            predictor.reset(keepBounds = true)
            stationarySince = null
        }
        // ---- yellow zone ----
        var zoneNow: IntArray? = zone
        if (f.yellowOk && (f.yconf >= 0.6 || zone == null)) {
            val confirmed = confirmZone(f)
            zoneNow = zone ?: confirmed
        }
        // ---- float ----
        var trackOk = false
        if (f.floatFound && f.floatConf >= 0.5) {
            val lf = lastFloatX
            if (lf != null && Math.abs(f.floatX - lf) < 3.0) {
                if (stationarySince == null) stationarySince = t
            } else stationarySince = null
            lastFloatX = f.floatX
            val plx = predictor.lastX
            if (round.clickPending && !feedbackSeen && plx != null && Math.abs(f.floatX - plx) > floatResetJump * 0.7) {
                markFeedback(t, "float_reset")
            }
            predictor.update(t, f.floatX, f.floatConf, bounds)
            trackOk = true
        }
        // ---- feedback cues ----
        if (round.clickPending && !feedbackSeen) {
            val ss = stationarySince
            if (f.flash >= flashMinFrac) markFeedback(t, "flash")
            else if (f.effectText) markFeedback(t, "effect_text")
            else if (!f.floatFound && predictor.age(t) >= 0.06) markFeedback(t, "float_lost")
            else if (ss != null && t - ss >= 0.10) markFeedback(t, "float_stationary")
        }
        // ---- re-arm a pending round ----
        if (round.clickPending) {
            val age = t - round.lastClickTs
            var armed = false
            if (feedbackSeen) {
                // fresh motion required: a fit computed after the feedback event, non-stationary float
                val freshFit = predictor.fitSerial > fitSerialAtFeedback
                val moving = trackOk && freshFit && stationarySince == null && predictor.vConf > 0.30 && Math.abs(predictor.v) > 80 * sx
                if (moving && zone != null) {
                    if (motionSince == null) motionSince = t
                    if (t - motionSince!! >= 0.03) armed = true
                } else motionSince = null
            } else if (retryOnNewPass && !virtualClicks) {
                val cz = round.clickZone
                if (age >= rearmNoFeedbackMs && cz != null && trackOk && stationarySince == null) {
                    val x = predictor.lastX ?: 0.0
                    val outside = x < cz[0] - 6 * sx || x > cz[1] + 6 * sx
                    if (outside) { if (leftZoneSince == null) leftZoneSince = t } else leftZoneSince = null
                    val lz = leftZoneSince
                    if (lz != null && t - lz >= 0.04 && Math.abs(predictor.v) > 80 * sx &&
                        predictor.vConf > 0.30 && predictor.fitSerial > fitSerialAtFeedback) {
                        armed = true
                        emit("no_feedback_retry", t, "age" to round3(age))
                        leftZoneSince = null
                    }
                }
            }
            if (armed) {
                round.clickPending = false
                round.roundArmed = true
                round.roundId += 1
                feedbackSeen = false
                feedbackKind = ""
                motionSince = null
                emit("rearmed", t, "round" to round.roundId)
                resetPredictorAfterFeedback(t)
            }
        }
        // ---- click decision ----
        val z = zoneNow
        val px = predictor.lastX
        if (!round.clickPending && round.roundArmed && z != null && px != null) {
            val lt = predictor.lastT
            if (lt != null && predictor.age(t) <= 0.085) {
                val L = z[0]; val R = z[1]
                val zw = (R - L).toDouble()
                if (zw >= minYellowW) {
                    var tau = latencyTotalS
                    latencyJitterFn?.let { tau = Math.max(0.0, tau + it()) }
                    val (predX, pconf) = predictor.predict(t + tau, bounds, horizon)
                    val marg = dynamicMargin(zw, predictor.v, jitterMs, sx)
                    var loHit = L + marg; var hiHit = R - marg
                    if (loHit > hiHit) { val mid = (L + R) / 2.0; loHit = mid - 1.0; hiHit = mid + 1.0 }
                    var hit = predX >= loHit && predX <= hiHit
                    val ss = stationarySince
                    val stationaryHold = ss != null && t - ss >= 0.04 && Math.abs(predictor.v) < 60 * sx && trackOk
                    val movingReliable = pconf >= minPredictConf && Math.abs(predictor.v) > 60 * sx && (trackOk || predictor.age(t) <= 0.05)
                    val reliable = stationaryHold || movingReliable
                    hit = hit && reliable
                    lastDecision = ReelDecision(t, px, predictor.v, predX, marg, hit, loHit, hiHit, pconf, reliable, stationaryHold)
                    if (hit) {
                        round.clickPending = true
                        round.roundArmed = false
                        round.lastClickTs = t
                        round.lastYellowRange = z.copyOf()
                        round.lastFloatPosition = px
                        round.clickXPred = predX
                        round.clickZone = z.copyOf()
                        round.lastClickMeta.clear()
                        round.lastClickMeta.putAll(mapOf(
                            "round" to round.roundId, "x_capture" to px, "v" to predictor.v, "pred" to predX,
                            "tau" to tau, "marg" to marg, "zone" to z.copyOf(), "pred_conf" to pconf,
                            "float_conf" to f.floatConf, "occluded" to !trackOk
                        ))
                        emit("click", t, "round_id" to round.roundId, "x_capture" to r1(px), "v" to r1(predictor.v),
                            "pred" to r1(predX), "zone" to z.copyOf(), "marg" to r1(marg), "tau_ms" to Math.round(tau * 1000).toInt())
                        actions.add(ReelAction(t, round.roundId, px, predictor.v, predX, L, R, tau, marg))
                    }
                }
            }
        }
        return actions
    }

    private fun r1(v: Double) = Math.round(v * 10.0) / 10.0

    private fun resetPredictorAfterFeedback(t: Double) {
        predictor.retainSamplesSince(t - 0.05)
        predictor.zeroVelocity()
        stationarySince = null
        lastFloatX = null
    }

    private fun markFeedback(t: Double, kind: String) {
        val overridden = feedbackSeen && t - round.lastFeedbackTs > 0.08 && kind != "bar_disappeared"
        feedbackSeen = true
        feedbackKind = kind
        round.lastFeedbackTs = t
        fitSerialAtFeedback = predictor.fitSerial
        motionSince = null
        if (overridden) { emit("feedback_more", t, "fb_kind" to kind, "round_id" to round.roundId); return }
        round.successCount++
        emit("feedback", t, "fb_kind" to kind, "round_id" to round.roundId)
    }

    // ---- game lifecycle (called by the FSM) ----
    fun beginGame() { endGame(); round.roundId = 1; barSeenOnce = false; barMissingSince = null }

    fun endGame() {
        if (round.clickPending && !feedbackSeen) {
            round.unconfirmedCount++
            emit("round_unconfirmed", round.lastClickTs, "round_id" to round.roundId)
        }
        round.clickPending = false
        round.roundArmed = true
        round.lastYellowRange = null
        round.lastFloatPosition = null
        round.clickXPred = 0.0
        round.clickZone = null
        feedbackSeen = false
        feedbackKind = ""
        zone = null; zoneCandidate = null; zoneCandidateCount = 0
        barSeenOnce = false; barMissingSince = null
        stationarySince = null; lastFloatX = null
        predictor.reset(keepBounds = false)
        fitSerialAtFeedback = -1; motionSince = null; leftZoneSince = null
    }

    fun resetRoundForNewGame() = endGame()

    companion object {
        /** Mirrors afcore.dynamic_margin (latency affects the prediction tau; jitter adds margin). */
        fun dynamicMargin(zoneW: Double, speed: Double, jitterMs: Double, sx: Double, p: Params): Double =
            dynamicMargin(zoneW, speed, jitterMs, sx,
                p.d("click.safeMarginBasePx", 14.0), p.d("click.safeMarginSpeedK", 0.022), p.d("click.safeMarginMaxFrac", 0.30))

        fun dynamicMargin(zoneW: Double, speed: Double, jitterMs: Double, sx: Double,
                          basePx: Double, speedK: Double, maxFrac: Double): Double {
            var m = basePx * sx + speedK * Math.abs(speed) * sx
            m += Math.abs(speed) * sx * (jitterMs / 1000.0) * 0.5
            val maxM = Math.max(0.0, zoneW * 0.5 * maxFrac - 1.0)
            if (m > maxM) m = maxM
            return m
        }
    }

    private fun dynamicMargin(zoneW: Double, speed: Double, jitterMs: Double, sx: Double): Double =
        dynamicMargin(zoneW, speed, jitterMs, sx, p)
}
