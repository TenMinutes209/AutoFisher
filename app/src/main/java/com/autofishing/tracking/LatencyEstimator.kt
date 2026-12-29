package com.autofishing.tracking

import java.util.ArrayDeque

/**
 * Measures the real latency components of the click path on device:
 *  - request -> submit (scheduler / gesture dispatch)
 *  - submit -> gesture completed callback (AccessibilityService)
 *  - click -> visible game feedback (round manager "feedback" event)
 * The unmeasurable residue is reported as an estimate of game input latency.
 * Note: the AccessibilityService gesture-completed callback is NOT the moment the
 * game processes the tap, so it is only a lower bound for click->feedback.
 */
class LatencyEstimator {
    private val reqToSubmit = ArrayDeque<Double>()
    private val gestureMs = ArrayDeque<Double>()
    private val clickToFeedback = ArrayDeque<Double>()

    @Volatile var lastReqToSubmitMs: Double = 0.0; private set
    @Volatile var lastGestureMs: Double = 0.0; private set
    @Volatile var lastClickToFeedbackMs: Double = -1.0; private set
    @Volatile var estimatedGameInputMs: Double = -1.0; private set

    fun onClickSubmitted(reqToSubmitMs: Double) {
        synchronized(reqToSubmit) {
            this.reqToSubmit.addLast(reqToSubmitMs)
            if (this.reqToSubmit.size > 32) this.reqToSubmit.removeFirst()
        }
        lastReqToSubmitMs = reqToSubmitMs
    }

    fun onGestureCompleted(gestureMs: Double) {
        synchronized(this.gestureMs) {
            this.gestureMs.addLast(gestureMs)
            if (this.gestureMs.size > 32) this.gestureMs.removeFirst()
        }
        lastGestureMs = gestureMs
    }

    fun onFeedback(clickToFeedbackMs: Double) {
        if (clickToFeedbackMs < 0) return
        synchronized(clickToFeedback) {
            clickToFeedback.addLast(clickToFeedbackMs)
            if (clickToFeedback.size > 32) clickToFeedback.removeFirst()
        }
        lastClickToFeedbackMs = clickToFeedbackMs
        // game input latency ~ observed click->feedback minus measured processing + gesture
        val residue = clickToFeedbackMs - lastReqToSubmitMs - lastGestureMs
        if (residue >= 0) estimatedGameInputMs = residue
    }

    fun avgReqToSubmitMs(): Double = avg(reqToSubmit)
    fun avgGestureMs(): Double = avg(gestureMs)
    fun avgClickToFeedbackMs(): Double = avg(clickToFeedback)

    private fun avg(d: ArrayDeque<Double>): Double = synchronized(d) {
        if (d.isEmpty()) 0.0 else d.sum() / d.size
    }

    fun summary(): String {
        val a = avgClickToFeedbackMs()
        return "请求→提交 ${"%.1f".format(avgReqToSubmitMs())}ms, 手势回调 ${"%.1f".format(avgGestureMs())}ms, " +
            "点击→反馈 ${if (a > 0) "%.1f".format(a) + "ms" else "—"}, 游戏输入延迟估计 " +
            (if (estimatedGameInputMs >= 0) "%.1f".format(estimatedGameInputMs) + "ms" else "—")
    }

    fun reset() {
        synchronized(reqToSubmit) { reqToSubmit.clear() }
        synchronized(gestureMs) { gestureMs.clear() }
        synchronized(clickToFeedback) { clickToFeedback.clear() }
        lastReqToSubmitMs = 0.0; lastGestureMs = 0.0; lastClickToFeedbackMs = -1.0; estimatedGameInputMs = -1.0
    }
}
