package com.autofishing.core

import android.graphics.Rect
import com.autofishing.automation.ClickAction
import com.autofishing.settings.PerfMode
import com.autofishing.statistics.BoundedLog
import com.autofishing.statistics.RunStatistics

/** Debug snapshot for the debug overlay (one per processed frame). */
class DebugInfo(
    val t: Double = 0.0,
    val state: String = "",
    val stateConf: Float = 0f,
    val btnState: String = "unknown",
    val btnConf: Float = 0f,
    val prompt: Boolean = false,
    val promptConf: Float = 0f,
    val bar: Boolean = false,
    val barRect: Rect? = null,
    val yellowRect: Rect? = null,
    val floatX: Float = 0f,
    val floatFound: Boolean = false,
    val predX: Double = 0.0,
    val v: Double = 0.0,
    val hit: Boolean = false,
    val reliable: Boolean = false,
    val conf: Double = 0.0,
    val marg: Double = 0.0,
    val tauMs: Int = 0,
    val flash: Float = 0f,
    val itemReward: Boolean = false,
    val fishReward: Boolean = false,
    val observeOnly: Boolean = false,
    val plannedClick: ClickAction? = null,
    val buttonRect: Rect? = null,
    val promptRect: Rect? = null,
    val fps: Float = 0f
)

/**
 * Process-wide shared state between the capture service (writer), overlay service and
 * MainActivity (readers). All fields are volatile primitives / immutable snapshots.
 */
object EngineBus {
    val stats = RunStatistics()

    @Volatile var captureActive: Boolean = false
    @Volatile var paused: Boolean = false
    @Volatile var observeOnly: Boolean = false
    @Volatile var debugOverlay: Boolean = false
    @Volatile var multiplierCheck: Boolean = false
    @Volatile var targetMultiplier: Int = 5
    @Volatile var latencyMs: Int = 60
    @Volatile var clickDurationMs: Int = 40
    @Volatile var perfMode: PerfMode = PerfMode.BALANCED
    @Volatile var targetFps: Int = 0
    @Volatile var gamePackage: String = ""

    @Volatile var stateName: String = "未运行"
    @Volatile var stateConf: Float = 0f
    @Volatile var frameW: Int = 1080
    @Volatile var frameH: Int = 2400

    @Volatile var message: String = ""
    @Volatile var messageAtMs: Long = 0L
    @Volatile var latencyText: String = ""
    @Volatile var calibrationSummary: String = ""
    @Volatile var lastDebug: DebugInfo? = null
    @Volatile var autoCalibRequested: Boolean = false
    @Volatile var cacheLogsEnabled: Boolean = true
    @Volatile var log: BoundedLog? = null

    // diagnostics (shown on the main screen so failures are visible without adb)
    @Volatile var opencvReady: Boolean = false
    @Volatile var diagText: String = ""
    @Volatile var lastError: String = ""

    fun postMessage(msg: String) {
        message = msg
        messageAtMs = System.currentTimeMillis()
        try { log?.add("MSG", msg) } catch (_: Exception) {}
    }
}
