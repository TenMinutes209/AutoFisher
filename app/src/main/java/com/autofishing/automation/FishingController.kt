package com.autofishing.automation

import android.content.Context
import android.graphics.Rect
import android.os.SystemClock
import com.autofishing.calibration.Calibration
import com.autofishing.core.DebugInfo
import com.autofishing.core.EngineBus
import com.autofishing.settings.AppSettings
import com.autofishing.settings.PerfMode
import com.autofishing.tracking.LatencyEstimator
import com.autofishing.vision.FrameObservation
import com.autofishing.vision.Params
import com.autofishing.vision.VisionEngine
import kotlinx.coroutines.runBlocking
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc

/**
 * Runtime driver: one call per captured frame from the capture thread.
 * VisionEngine -> ReelRoundManager/FishingStateMachine -> ClickScheduler (AccessibilityService).
 * Also handles dynamic frame-rate gating, live settings from EngineBus, auto calibration,
 * latency measurement, statistics and debug snapshots for the overlay.
 */
class FishingController(
    private val context: Context,
    val W: Int,
    val H: Int,
    val params: Params,
    private val settings: AppSettings
) {
    private var engine = VisionEngine(params, W, H)
    val fsm = FishingStateMachine(params, W, H)
    private val stats = EngineBus.stats
    val watchdog = Watchdog()
    val latency = LatencyEstimator()
    val scheduler = ClickScheduler(latency)

    private var lastProcessElapsedNs = 0L
    private var lastFrameT = 0.0
    private var reelEvCursor = 0
    private var pendingReelClickT = -1.0
    private var lastProcessedDiagAtMs = 0L
    private var prevBarObs = false
    private var lastLatencyTextFrame = 0
    private var dumpCount = 0
    private var lastDumpMs = 0L
    private var prevFsmState = ""
    private var lastPauseReason = "user"

    init {
        fsm.virtualClicks = false
        fsm.observeOnly = EngineBus.observeOnly
        fsm.targetMultiplier = EngineBus.targetMultiplier
        fsm.multiplierCheckEnabled = EngineBus.multiplierCheck
        fsm.reel.latencyTotalS = EngineBus.latencyMs / 1000.0
        watchdog.reset()
    }

    private fun targetFpsFor(state: String): Int {
        val mode = EngineBus.perfMode
        val base = when (state) {
            States.REELING, States.WAITING_FOR_REEL_FEEDBACK -> when (mode) {
                PerfMode.HIGH_PERFORMANCE -> 60
                PerfMode.BALANCED -> 45
                PerfMode.POWER_SAVING -> 30
            }
            States.BITE_DETECTED, States.HOOKING -> 0 // immediate, every frame
            States.CASTING, States.WAITING_FOR_BITE -> when (mode) {
                PerfMode.HIGH_PERFORMANCE -> 15
                PerfMode.BALANCED -> 12
                PerfMode.POWER_SAVING -> 8
            }
            States.PAUSED -> 2
            else -> when (mode) {
                PerfMode.HIGH_PERFORMANCE -> 10
                PerfMode.BALANCED -> 8
                PerfMode.POWER_SAVING -> 5
            }
        }
        val cap = EngineBus.targetFps
        if (cap in 1..60 && base > 0) return minOf(base, cap)
        return base
    }

    /** Dynamic FPS gate: drops frames that are not due yet (cheap, before any Mat work). */
    fun shouldProcess(arrivalElapsedNs: Long): Boolean {
        val last = lastProcessElapsedNs
        val fps = targetFpsFor(fsm.state)
        if (fps <= 0) return true
        if (last == 0L) return true
        return arrivalElapsedNs - last >= 1_000_000_000L / fps
    }

    fun lastFrameTimeSec(): Double = lastFrameT

    /** Called by the service watchdog when the display stops delivering frames. */
    fun onCaptureStalled() {
        if (!EngineBus.paused) {
            EngineBus.paused = true
            lastPauseReason = "capture_stall"
            EngineBus.postMessage("画面采集超时，已自动暂停，请检查录屏权限/屏幕状态后点击继续")
        }
    }

    fun onFsmError(reason: String) {
        if (!EngineBus.paused) {
            EngineBus.paused = true
            lastPauseReason = reason
        }
        EngineBus.postMessage("状态机异常（$reason），已暂停。请确认游戏画面后点击继续")
    }

    fun onFrame(rgba: Mat, tSec: Double, arrivalElapsedNs: Long) {
        lastProcessElapsedNs = arrivalElapsedNs
        lastFrameT = tSec
        val procStartNs = System.nanoTime()
        val nowElapsedMs = SystemClock.elapsedRealtime()
        watchdog.onFrame(nowElapsedMs, fsm.state)

        // ---- live settings ----
        fsm.targetMultiplier = EngineBus.targetMultiplier
        fsm.multiplierCheckEnabled = EngineBus.multiplierCheck
        fsm.observeOnly = EngineBus.observeOnly
        fsm.reel.latencyTotalS = EngineBus.latencyMs / 1000.0

        // ---- foreground gate (game left foreground -> auto pause) ----
        val gp = EngineBus.gamePackage
        if (gp.isNotEmpty()) {
            val fg = GestureService.currentPackage
            if (fg.isNotEmpty() && fg != context.packageName && fg != gp) {
                if (!EngineBus.paused) {
                    EngineBus.paused = true
                    lastPauseReason = "game_not_foreground"
                    EngineBus.postMessage("游戏不在前台（当前 $fg），已自动暂停")
                }
            }
        }

        // ---- requested auto calibration ----
        if (EngineBus.autoCalibRequested) {
            EngineBus.autoCalibRequested = false
            tryAutoCalibrate(rgba)
        }

        // ---- pause / resume sync with FSM ----
        if (EngineBus.paused) {
            if (!fsm.paused && fsm.state != States.ERROR) fsm.pause(tSec, lastPauseReason)
        } else if (fsm.paused || fsm.state == States.ERROR) {
            if (fsm.state == States.ERROR) fsm.recoverFromError(tSec) else fsm.resume(tSec)
            lastPauseReason = "user"
        }
        // ---- vision + FSM ----
        val obs = engine.observeRgba(rgba, tSec)
        val actions = fsm.onFrame(obs)

        // FSM may have paused itself (multiplier cycle / recover failed) or entered ERROR
        if (fsm.state == States.ERROR && fsm.errorReason.isNotEmpty() && !EngineBus.paused) {
            EngineBus.paused = true
            lastPauseReason = fsm.errorReason
            EngineBus.postMessage("状态机异常（${fsm.errorReason}），已暂停。请确认游戏画面后点击继续")
        } else if (fsm.paused && !EngineBus.paused) {
            EngineBus.paused = true
            lastPauseReason = "fsm_paused"
            EngineBus.postMessage("状态机已暂停（倍率/恢复失败），请检查后继续")
        }

        // ---- reel latency feedback accounting + event log ----
        val evs = fsm.reel.events
        while (reelEvCursor < evs.size) {
            val e = evs[reelEvCursor]; reelEvCursor++
            val detail = e.fields.entries.joinToString(" ") { "${it.key}=${fmtField(it.value)}" }
            EngineBus.log?.add("REEL", "${e.kind} $detail")
            when (e.kind) {
                "click" -> pendingReelClickT = e.t
                "feedback" -> {
                    if (pendingReelClickT >= 0) {
                        latency.onFeedback((e.t - pendingReelClickT) * 1000.0)
                        pendingReelClickT = -1.0
                    }
                }
            }
        }

        // ---- execute clicks ----
        var planned: ClickAction? = null
        for (a in actions) {
            planned = a
            if (fsm.observeOnly) {
                EngineBus.log?.add("CLICK", "${a.kind} (${a.x},${a.y}) ${a.reason} [observe-only]")
                continue
            }
            if (!scheduler.gestureAvailable()) {
                if (!EngineBus.paused) {
                    EngineBus.paused = true
                    lastPauseReason = "accessibility_disconnected"
                    EngineBus.postMessage("无障碍服务未连接，已暂停点击。请开启无障碍后点击继续。")
                }
                break
            }
            val accepted = scheduler.submit(a, EngineBus.clickDurationMs, validCheck = {
                val st = fsm.state
                when (a.kind) {
                    "reel" -> st == States.WAITING_FOR_REEL_FEEDBACK || st == States.REELING
                    "rod" -> st == States.CASTING
                    "hook" -> st == States.HOOKING
                    "reward_close" -> st == States.SETTLING
                    "multiplier" -> st == States.SETTING_MULTIPLIER
                    else -> true
                }
            }, onDone = { ok ->
                EngineBus.log?.add("GESTURE", (if (ok) "completed" else "cancelled/failed") +
                    " ${a.kind} (${a.x},${a.y}) round=${a.roundId}")
            })
            if (accepted) {
                EngineBus.log?.add("CLICK", "${a.kind} (${a.x},${a.y}) ${a.reason} state=${a.state} round=${a.roundId}")
            } else {
                EngineBus.log?.add("CLICKDROP", "${a.kind} (${a.x},${a.y}) reason=${scheduler.lastDropReason}")
            }
        }

        // ---- statistics ----
        stats.casts = fsm.stats.casts
        stats.hooks = fsm.stats.hooks
        stats.itemRewards = fsm.stats.itemRewards
        stats.fishRewards = fsm.stats.fishRewards
        stats.reelClicks = fsm.stats.reelClicks
        stats.reelSuccess = fsm.stats.reelSuccess
        stats.reelUnconfirmed = fsm.stats.reelUnconfirmed
        stats.recoveries = fsm.stats.recoveries
        stats.rewardCloses = fsm.stats.rewardCloses
        stats.lastState = fsm.state
        stats.lastConf = fsm.conf
        val procMs = (System.nanoTime() - procStartNs) / 1e6
        val frameAgeMs = ((SystemClock.elapsedRealtimeNanos() - arrivalElapsedNs) / 1e6).coerceAtLeast(0.0).toFloat()
        stats.addFrame(procMs.toFloat(), frameAgeMs, nowElapsedMs)

        EngineBus.stateName = fsm.state
        EngineBus.stateConf = fsm.conf
        EngineBus.frameW = W
        EngineBus.frameH = H
        // Live diagnostics (main screen / clipboard) + 1 Hz log line so real-device issues
        // can be diagnosed from the log without adb/overlay.
        val barFlip = obs.bar != prevBarObs
        if (stats.framesProcessed <= 3 || stats.framesProcessed % 10 == 0L || barFlip) {
            val diag = "画面 ${W}x${H} 帧#${stats.framesProcessed} 亮度=${"%.0f".format(obs.medV)} " +
                "按钮=${obs.btnState}(${"%.2f".format(obs.btnConf)}) g=${"%.2f".format(engine.lastBtnGreen)}/grey=${"%.2f".format(engine.lastBtnGrey)}/p=${"%.2f".format(engine.lastBtnPurple)} " +
                "提示=${obs.prompt}(${"%.2f".format(obs.promptConf)}) " +
                "横条=${obs.bar} 黄区=${obs.yl}-${obs.yr}(${"%.2f".format(obs.yconf)}) " +
                "浮漂=${if (obs.floatFound) "%.1f".format(obs.floatX) else "无"} 道具=${obs.itemReward} 鱼类=${obs.fishReward} " +
                "FSM=${fsm.state} 暂停=${EngineBus.paused}"
            EngineBus.diagText = diag
            val nowMs = SystemClock.elapsedRealtime()
            if (stats.framesProcessed <= 3 || barFlip || nowMs - lastProcessedDiagAtMs >= 1000) {
                lastProcessedDiagAtMs = nowMs
                EngineBus.log?.add("FRAME", diag)
            }
        }
        prevBarObs = obs.bar
        if (++lastLatencyTextFrame % 30 == 0) {
            EngineBus.latencyText = latency.summary()
        }
        if (fsm.state != prevFsmState) {
            prevFsmState = fsm.state
            EngineBus.log?.add("STATE", fsm.state + " conf=${"%.2f".format(fsm.conf)}")
            EngineBus.postMessage("状态: ${stateLabel(fsm.state)}" + if (fsm.observeOnly) "（仅观察）" else "")
        }

        // ---- debug frame dump (only when the debug overlay is enabled) ----
        if (EngineBus.cacheLogsEnabled && EngineBus.debugOverlay && dumpCount < 4 &&
            fsm.state in setOf(States.HOOKING, States.RECOVERING, States.REELING, States.WAITING_FOR_REEL_FEEDBACK) &&
            nowElapsedMs - lastDumpMs >= 1500) {
            lastDumpMs = nowElapsedMs
            dumpCount++
            try {
                val bgr = Mat()
                Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)
                val f = java.io.File(context.filesDir, "frames/f${dumpCount}_${fsm.state}.png")
                f.parentFile?.mkdirs()
                org.opencv.imgcodecs.Imgcodecs.imwrite(f.absolutePath, bgr)
                bgr.release()
                // bounded cache: keep the newest 6 debug frames only
                try {
                    val pngs = f.parentFile?.listFiles { _, n -> n.endsWith(".png") }
                        ?.sortedByDescending { it.lastModified() } ?: emptyList()
                    for (old in pngs.drop(6)) old.delete()
                } catch (_: Exception) {}
                EngineBus.log?.add("DUMP", "saved ${f.name}")
            } catch (t: Throwable) {
                EngineBus.log?.add("DUMP", "failed ${t.javaClass.simpleName}: ${t.message}")
            }
        }

        // ---- debug snapshot ----
        if (obs.bar && (fsm.state == States.REELING || fsm.state == States.WAITING_FOR_REEL_FEEDBACK) &&
            stats.framesProcessed % 10 == 0L) {
            val dec = fsm.reel.lastDecision
            EngineBus.log?.add("REELDIAG",
                "x=${"%.1f".format(obs.floatX)}(${if (obs.floatFound) "ok" else "lost"}) v=${"%.0f".format(dec?.v ?: 0.0)} " +
                "pred=${"%.1f".format(dec?.pred ?: 0.0)} zone=${obs.yl}-${obs.yr} conf=${"%.2f".format(dec?.conf ?: 0.0)} " +
                "hit=${dec?.hit} reliable=${dec?.reliable} pending=${fsm.reel.round.clickPending} fb=${fsm.reel.feedbackSeen} " +
                "round=${fsm.reel.round.roundId} state=${fsm.state}")
        }
        if (EngineBus.debugOverlay) {
            val dec = fsm.reel.lastDecision
            val lay = engine.lay
            val barR = if (obs.bar) {
                val r = lay.barRoi()
                Rect(r.x, r.y, r.x + r.width, r.y + r.height)
            } else null
            val yR = if (obs.yellowOk && obs.bar) {
                val bi = lay.barInner()
                Rect(obs.yl, bi.y, obs.yr, bi.y + bi.height)
            } else null
            val br = lay.buttonRectPx()
            val pr2 = lay.promptRoi()
            val buttonRect = Rect(br.x, br.y, br.x + br.width, br.y + br.height)
            val promptRect = if (obs.prompt) Rect(pr2.x, pr2.y, pr2.x + pr2.width, pr2.y + pr2.height) else null
            EngineBus.lastDebug = DebugInfo(
                t = tSec, state = fsm.state, stateConf = fsm.conf,
                btnState = obs.btnState, btnConf = obs.btnConf,
                prompt = obs.prompt, promptConf = obs.promptConf,
                bar = obs.bar, barRect = barR, yellowRect = yR,
                floatX = obs.floatX, floatFound = obs.floatFound,
                predX = dec?.pred ?: 0.0, v = dec?.v ?: 0.0, hit = dec?.hit ?: false,
                reliable = dec?.reliable ?: false, conf = dec?.conf ?: 0.0, marg = dec?.marg ?: 0.0,
                tauMs = EngineBus.latencyMs, flash = obs.flash,
                itemReward = obs.itemReward, fishReward = obs.fishReward,
                observeOnly = fsm.observeOnly, plannedClick = planned,
                buttonRect = buttonRect, promptRect = promptRect, fps = stats.currentFps
            )
        }
    }

    private fun tryAutoCalibrate(rgba: Mat) {        var rgb: Mat? = null
        var hsv: Mat? = null
        try {
            rgb = Mat()
            hsv = Mat()
            Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
            Imgproc.cvtColor(rgb, hsv, Imgproc.COLOR_RGB2HSV)
            val d = Calibration.autoAnchorHsv(hsv, W, H, params)
            if (d == null) {
                EngineBus.postMessage("自动校准失败：未在底部找到绿色/紫色钓鱼按钮，请在空闲画面重试或使用手动校准")
                return
            }
            // keep existing multiplier/bar calibration fields; only refresh the button anchor
            val prev = Calibration.parse(runBlocking { settings.calibrationString() })
            val merged = (prev ?: Calibration.Data()).copy(
                buttonX = d.buttonX, buttonY = d.buttonY, auto = true
            )
            Calibration.applyTo(params, merged)
            val json = Calibration.toJson(merged)
            runBlocking { settings.setCalibrationJson(json) }
            // rebuild detectors so their ROIs use the calibrated anchor
            engine.release()
            engine = VisionEngine(params, W, H)
            EngineBus.calibrationSummary = merged.summary()
            EngineBus.postMessage("自动校准完成：" + merged.summary())
        } catch (e: Exception) {
            EngineBus.postMessage("自动校准异常：" + (e.message ?: e.javaClass.simpleName))
        } finally {
            rgb?.release(); hsv?.release()
        }
    }

    fun release() {
        try { engine.release() } catch (_: Exception) {}
        EngineBus.lastDebug = null
    }

    companion object {
        private fun fmtField(v: Any?): String = when (v) {
            is IntArray -> v.joinToString(",") { it.toString() }.let { "($it)" }
            is Double -> "%.1f".format(v)
            is Float -> "%.2f".format(v)
            else -> v?.toString() ?: "null"
        }

        fun stateLabel(s: String): String = when (s) {
            States.INITIALIZING -> "初始化"
            States.CALIBRATING -> "校准中"
            States.IDLE -> "空闲"
            States.SETTING_MULTIPLIER -> "设置倍率"
            States.CASTING -> "抛竿中"
            States.WAITING_FOR_BITE -> "等待咬钩"
            States.BITE_DETECTED -> "检测到咬钩"
            States.HOOKING -> "拉钩"
            States.REELING -> "拉鱼中"
            States.WAITING_FOR_REEL_FEEDBACK -> "等待拉鱼反馈"
            States.ITEM_REWARD -> "道具奖励"
            States.FISH_REWARD -> "鱼类结算"
            States.SETTLING -> "结算恢复"
            States.RECOVERING -> "恢复识别"
            States.PAUSED -> "已暂停"
            States.ERROR -> "错误"
            else -> s
        }
    }
}
