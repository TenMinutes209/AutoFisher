package com.autofishing.automation

/**
 * Watchdog for the capture/processing loop. The FSM handles per-state timeouts from
 * frame timestamps; the Watchdog catches the case where no frames arrive at all
 * (MediaProjection stopped delivering images, display frozen) and states that stay
 * unchanged abnormally long.
 */
class Watchdog(
    private val stallTimeoutMs: Long = 2500,
    private val stuckStateTimeoutMs: Long = 120000
) {
    @Volatile private var lastFrameElapsedMs: Long = 0L
    private var lastState: String = ""
    private var lastStateChangeElapsedMs: Long = 0L
    @Volatile var stallReported: Boolean = false; private set
    @Volatile var stuckReported: Boolean = false; private set

    fun reset(nowElapsedMs: Long = android.os.SystemClock.elapsedRealtime()) {
        lastFrameElapsedMs = nowElapsedMs
        lastState = ""
        lastStateChangeElapsedMs = nowElapsedMs
        stallReported = false
        stuckReported = false
    }

    fun onFrame(nowElapsedMs: Long, state: String) {
        lastFrameElapsedMs = nowElapsedMs
        stallReported = false
        if (state != lastState) {
            lastState = state
            lastStateChangeElapsedMs = nowElapsedMs
            stuckReported = false
        }
    }

    fun isStalled(nowElapsedMs: Long): Boolean {
        if (lastFrameElapsedMs == 0L) return false
        val stalled = nowElapsedMs - lastFrameElapsedMs > stallTimeoutMs
        if (stalled) stallReported = true
        return stalled
    }

    /** Returns the state name if it has been stuck beyond the limit (excluding PAUSED). */
    fun stuckState(nowElapsedMs: Long): String? {
        if (lastState.isEmpty() || lastState == States.PAUSED || lastState == States.ERROR) return null
        if (nowElapsedMs - lastStateChangeElapsedMs > stuckStateTimeoutMs) {
            stuckReported = true
            return lastState
        }
        return null
    }
}
