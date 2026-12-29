package com.autofishing.statistics

import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * Run statistics + bounded logs. Everything is in-memory and bounded (ring buffers,
 * rolling log files with a max size) so a multi-hour run cannot exhaust storage.
 */
class RunStatistics {
    @Volatile var running: Boolean = false
    @Volatile var startElapsedMs: Long = 0
    @Volatile var endElapsedMs: Long = 0

    // counters mirrored from the FSM
    @Volatile var casts: Int = 0
    @Volatile var hooks: Int = 0
    @Volatile var itemRewards: Int = 0
    @Volatile var fishRewards: Int = 0
    @Volatile var reelClicks: Int = 0
    @Volatile var reelSuccess: Int = 0
    @Volatile var reelUnconfirmed: Int = 0
    @Volatile var recoveries: Int = 0
    @Volatile var rewardCloses: Int = 0

    // per-frame timings (ms): processing time and frame age (capture -> decision)
    private val procTimes = ArrayDeque<Float>(256)
    private val frameAges = ArrayDeque<Float>(256)
    private val clickLatencies = ArrayDeque<Float>(64)   // click request -> feedback
    @Volatile var framesProcessed: Long = 0
    @Volatile var framesDropped: Long = 0
    @Volatile var currentFps: Float = 0f
    private var fpsWindowStart = 0L
    private var fpsWindowFrames = 0
    @Volatile var lastState: String = "INITIALIZING"
    @Volatile var lastConf: Float = 0f
    @Volatile var lastObserve: String = ""

    fun start(nowMs: Long) {
        running = true
        startElapsedMs = nowMs
        endElapsedMs = 0
        fpsWindowStart = nowMs; fpsWindowFrames = 0
    }

    fun stop(nowMs: Long) {
        running = false
        endElapsedMs = nowMs
    }

    fun reset() {
        casts = 0; hooks = 0; itemRewards = 0; fishRewards = 0; reelClicks = 0; reelSuccess = 0
        reelUnconfirmed = 0; recoveries = 0; rewardCloses = 0
        procTimes.clear(); frameAges.clear(); clickLatencies.clear()
        framesProcessed = 0; framesDropped = 0; currentFps = 0f
    }

    fun addFrame(procMs: Float, frameAgeMs: Float, nowMs: Long) {
        framesProcessed++
        synchronized(procTimes) {
            procTimes.addLast(procMs); if (procTimes.size > 240) procTimes.removeFirst()
            frameAges.addLast(frameAgeMs); if (frameAges.size > 240) frameAges.removeFirst()
        }
        fpsWindowFrames++
        val dt = nowMs - fpsWindowStart
        if (dt >= 1000) {
            currentFps = fpsWindowFrames * 1000f / dt
            fpsWindowFrames = 0; fpsWindowStart = nowMs
        }
    }

    fun addDropped() { framesDropped++ }

    fun addClickLatency(ms: Float) {
        synchronized(clickLatencies) { clickLatencies.addLast(ms); if (clickLatencies.size > 32) clickLatencies.removeFirst() }
    }

    private fun pct(d: ArrayDeque<Float>, q: Float): Float {
        synchronized(d) {
            if (d.isEmpty()) return 0f
            val a = d.toFloatArray(); a.sort()
            return a[((a.size - 1) * q).toInt().coerceIn(0, a.size - 1)]
        }
    }

    fun avgProcMs() = synchronized(procTimes) { if (procTimes.isEmpty()) 0f else procTimes.sum() / procTimes.size }
    fun p95ProcMs() = pct(procTimes, 0.95f)
    fun avgFrameAgeMs() = synchronized(frameAges) { if (frameAges.isEmpty()) 0f else frameAges.sum() / frameAges.size }
    fun p95FrameAgeMs() = pct(frameAges, 0.95f)
    fun avgClickLatencyMs() = synchronized(clickLatencies) { if (clickLatencies.isEmpty()) 0f else clickLatencies.sum() / clickLatencies.size }

    fun runDurationMs(nowMs: Long): Long = if (running) nowMs - startElapsedMs else (endElapsedMs - startElapsedMs).coerceAtLeast(0)

    fun summary(nowMs: Long): Map<String, Any> = linkedMapOf(
        "casts" to casts, "hooks" to hooks, "itemRewards" to itemRewards, "fishRewards" to fishRewards,
        "reelClicks" to reelClicks, "reelSuccess" to reelSuccess, "reelUnconfirmed" to reelUnconfirmed,
        "rewardCloses" to rewardCloses, "recoveries" to recoveries,
        "runDurationMs" to runDurationMs(nowMs), "avgFps" to currentFps,
        "avgProcMs" to avgProcMs(), "p95ProcMs" to p95ProcMs(),
        "avgFrameAgeMs" to avgFrameAgeMs(), "p95FrameAgeMs" to p95FrameAgeMs(),
        "avgClickLatencyMs" to avgClickLatencyMs(),
        "framesProcessed" to framesProcessed, "framesDropped" to framesDropped
    )
}

/** Bounded log: ring buffer in memory + rolling file with max size. */
class BoundedLog(private val dir: File, private val maxFileBytes: Long = 512 * 1024, private val maxFiles: Int = 3) {
    private val ring = ArrayDeque<String>(300)
    private val pending = ArrayDeque<String>(300)
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    @Volatile private var lastFlush = 0L

    /** When false, new entries are kept in the small in-memory ring only (no disk writes). */
    @Volatile var diskEnabled: Boolean = true

    @Synchronized fun add(tag: String, msg: String) {
        val line = "${fmt.format(Date())} [$tag] $msg"
        ring.addLast(line); if (ring.size > 300) ring.removeFirst()
        if (!diskEnabled) return
        pending.addLast(line); if (pending.size > 200) pending.removeFirst()
        val now = System.currentTimeMillis()
        if (now - lastFlush > 1000) { lastFlush = now; flush() }
    }

    @Synchronized fun tail(n: Int = 120): List<String> = ring.toList().takeLast(n)

    /** Delete all rolling log files and clear the in-memory ring. */
    @Synchronized fun clear() {
        ring.clear()
        pending.clear()
        lastFlush = 0L
        try {
            val names = listOf("autofishing.log") + (1 until maxFiles).map { "autofishing.$it.log" }
            for (n in names) File(dir, n).delete()
        } catch (e: Exception) {
            Log.w("AutoFishing", "log clear failed", e)
        }
    }

    @Synchronized fun flush() {
        try {
            if (pending.isEmpty() || !diskEnabled) return
            if (!dir.exists()) dir.mkdirs()
            val f = File(dir, "autofishing.log")
            if (f.exists() && f.length() > maxFileBytes) {
                for (i in maxFiles - 1 downTo 1) {
                    val src = File(dir, if (i == 1) "autofishing.log" else "autofishing.${i - 1}.log")
                    val dst = File(dir, "autofishing.$i.log")
                    if (src.exists()) { if (dst.exists()) dst.delete(); src.renameTo(dst) }
                }
            }
            f.appendText(pending.joinToString("\n", postfix = "\n"))
            pending.clear()
        } catch (e: Exception) {
            Log.w("AutoFishing", "log flush failed", e)
        }
    }
}
