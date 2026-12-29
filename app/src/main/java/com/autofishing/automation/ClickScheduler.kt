package com.autofishing.automation

import com.autofishing.tracking.LatencyEstimator

/**
 * Executes FSM ClickActions through the AccessibilityService gesture dispatcher with
 * strict single-flight semantics: no concurrent gestures, no backlog of stale clicks.
 * A click is dropped if the device is already dispatching one, if the precondition
 * (FSM state still valid) fails, or if the accessibility service is disconnected.
 */
class ClickScheduler(private val latency: LatencyEstimator) {

    @Volatile var inFlight: Boolean = false; private set
    @Volatile var lastDropReason: String = ""; private set
    @Volatile var droppedCount: Int = 0; private set
    @Volatile var executedCount: Int = 0; private set

    fun gestureAvailable(): Boolean = GestureService.isConnected

    /**
     * @param validCheck evaluated right before dispatch; returns false to cancel.
     * @return true if the gesture was accepted for dispatch.
     */
    fun submit(
        action: ClickAction,
        durationMs: Int,
        validCheck: () -> Boolean,
        onDone: (ok: Boolean) -> Unit = {}
    ): Boolean {
        if (!GestureService.isConnected) {
            lastDropReason = "accessibility_disconnected"
            droppedCount++
            return false
        }
        if (inFlight) {
            lastDropReason = "busy"
            droppedCount++
            return false
        }
        if (!validCheck()) {
            lastDropReason = "state_changed"
            droppedCount++
            return false
        }
        val service = GestureService.instance
        if (service == null) {
            lastDropReason = "no_service"
            droppedCount++
            return false
        }
        inFlight = true
        val reqNs = System.nanoTime()
        val accepted = service.performClick(action.x.toFloat(), action.y.toFloat(), durationMs.toLong(),
            object : GestureService.Callback {
                override fun onComplete(ok: Boolean) {
                    val doneNs = System.nanoTime()
                    val submitMs = (doneNs - reqNs) / 1e6
                    latency.onGestureCompleted(submitMs)
                    inFlight = false
                    if (ok) executedCount++ else { lastDropReason = "gesture_cancelled"; droppedCount++ }
                    onDone(ok)
                }
            })
        if (!accepted) {
            inFlight = false
            lastDropReason = "rejected"
            droppedCount++
            return false
        }
        latency.onClickSubmitted(0.0)
        return true
    }
}
