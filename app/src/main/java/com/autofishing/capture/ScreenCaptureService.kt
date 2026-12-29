package com.autofishing.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.autofishing.ui.MainActivity
import com.autofishing.R
import com.autofishing.automation.FishingController
import com.autofishing.automation.GestureService
import com.autofishing.calibration.Calibration
import com.autofishing.core.EngineBus
import com.autofishing.settings.AppSettings
import com.autofishing.vision.Params
import kotlinx.coroutines.runBlocking
import org.opencv.core.CvType
import org.opencv.core.Mat
import java.nio.ByteBuffer

/**
 * Owns MediaProjection + VirtualDisplay + ImageReader and the capture thread.
 * Every image is processed with acquireLatestImage() (old frames are discarded, never
 * queued), closed in finally, converted to an RGBA Mat without copying when the plane
 * is tightly packed (rowStride == width*4, pixelStride == 4), or copied row-by-row into
 * a reusable Mat otherwise. All expensive work happens on the capture HandlerThread.
 */
class ScreenCaptureService : Service() {

    companion object {
        private const val TAG = "AutoFishing"
        private const val CHANNEL_ID = "autofishing_capture"
        private const val NOTIF_ID = 1001
        const val ACTION_START = "com.autofishing.action.START_CAPTURE"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        @Volatile var isRunning: Boolean = false
            private set

        fun start(ctx: Context, resultCode: Int, data: Intent) {
            val i = Intent(ctx, ScreenCaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
            ContextCompat.startForegroundService(ctx, i)
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, ScreenCaptureService::class.java))
        }
    }

    private val mainHandler = Handler(android.os.Looper.getMainLooper())
    private var projectionManager: MediaProjectionManager? = null
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var controller: FishingController? = null
    private val settings by lazy { AppSettings(applicationContext) }

    @Volatile private var screenW = 0
    @Volatile private var screenH = 0
    private var densityDpi = 0

    @Volatile private var captureStartElapsedMs = 0L
    private var noFrameWarned = false
    private var frameErrorCount = 0
    private var frameErrorReported = false
    private var firstFrameLogged = false
    private var firstFrameDetailLogged = 0

    // reusable copy buffer for the non-tight-stride fallback
    private var copyMat: Mat? = null
    private var rowBuf: ByteArray? = null
    private val stats get() = EngineBus.stats

    private val watchdogRunnable = object : Runnable {
        override fun run() {
            val c = controller
            if (c != null && isRunning) {
                val now = SystemClock.elapsedRealtime()
                // Never received a single frame: capture likely did not start/produce images
                if (stats.framesProcessed == 0L) {
                    if (!noFrameWarned && now - captureStartElapsedMs > 3500) {
                        noFrameWarned = true
                        EngineBus.lastError = "no_frames_received"
                        if (!EngineBus.paused) {
                            EngineBus.paused = true
                            EngineBus.postMessage("未收到任何画面帧：请检查录屏授权/系统是否停止投屏，然后重新开始")
                        }
                    }
                } else if (!EngineBus.paused && c.watchdog.isStalled(now)) {
                    EngineBus.lastError = "capture_stalled"
                    c.onCaptureStalled()
                }
                val stuck = c.watchdog.stuckState(now)
                if (stuck != null && !EngineBus.paused) {
                    EngineBus.lastError = "stuck_$stuck"
                    EngineBus.paused = true
                    EngineBus.postMessage("长时间停留在 ${FishingController.stateLabel(stuck)}，已自动暂停")
                }
            }
            mainHandler.postDelayed(this, 1000)
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection stopped by system/user")
            mainHandler.post {
                if (isRunning) {
                    EngineBus.postMessage("屏幕采集已被系统停止")
                    stopSelf()
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        if (EngineBus.log == null) {
            com.autofishing.core.EngineBus.log = com.autofishing.statistics.BoundedLog(java.io.File(filesDir, "logs"))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                // MUST call startForeground() within 5s of startForegroundService(), including on
                // error paths, otherwise the system kills the process with
                // ForegroundServiceDidNotStartInTimeException. Do it before any validation.
                try {
                    startForegroundCompat()
                } catch (t: Throwable) {
                    Log.e(TAG, "startForeground failed", t)
                    EngineBus.lastError = "startForeground: ${t.javaClass.simpleName}: ${t.message}"
                    stopSelf()
                    return START_NOT_STICKY
                }
                // NOTE: Activity.RESULT_OK == -1, so never use -1 as a "missing" sentinel here.
                val hasCode = intent.hasExtra(EXTRA_RESULT_CODE)
                val rc = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (!hasCode || rc != android.app.Activity.RESULT_OK || data == null) {
                    Log.w(TAG, "invalid projection consent: hasCode=$hasCode rc=$rc data=${data != null}")
                    EngineBus.postMessage("未获得有效的录屏授权，请重新点击“开始运行”并允许录屏")
                    stopSelf()
                    return START_NOT_STICKY
                }
                try {
                    startCapture(rc, data)
                } catch (t: Throwable) {
                    Log.e(TAG, "startCapture failed", t)
                    EngineBus.lastError = "startCapture: ${t.javaClass.simpleName}: ${t.message}"
                    EngineBus.log?.add("ERROR", "startCapture: ${t.javaClass.simpleName}: ${t.message}\n" + Log.getStackTraceString(t).take(1200))
                    EngineBus.postMessage("启动屏幕采集失败：" + (t.message ?: t.javaClass.simpleName))
                    stopSelf()
                }
            }
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(CHANNEL_ID, "AutoFishing 运行状态", NotificationManager.IMPORTANCE_LOW)
            ch.description = "屏幕采集与自动钓鱼运行通知"
            ch.setShowBadge(false)
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_fish)
            .setContentTitle("AutoFishing 运行中")
            .setContentText("实时识别画面中，点击悬浮窗可暂停/停止")
            .setContentIntent(pi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun startForegroundCompat() {
        val n = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun startCapture(resultCode: Int, data: Intent) {
        val pm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionManager = pm
        val mp = pm.getMediaProjection(resultCode, data)
            ?: throw IllegalStateException("getMediaProjection returned null")
        projection = mp
        // Android 14 requires the callback to be registered before createVirtualDisplay
        mp.registerCallback(projectionCallback, mainHandler)

        readDisplayMetrics()
        // Load settings + calibration into the bus/params before building the pipeline
        runBlocking { settings.syncToBus() }
        val params = Params.fromAssets(assets)
        val calib = Calibration.parse(runBlocking { settings.calibrationString() })
        Calibration.applyTo(params, calib)
        EngineBus.calibrationSummary = calib?.summary() ?: "未校准（使用默认参考布局）"

        stats.reset()
        stats.start(SystemClock.elapsedRealtime())
        EngineBus.paused = false
        EngineBus.autoCalibRequested = false
        EngineBus.stateName = "INITIALIZING"
        EngineBus.frameW = screenW
        EngineBus.frameH = screenH
        EngineBus.lastDebug = null
        EngineBus.latencyText = ""

        captureThread = HandlerThread("AutoFishing-capture").also { it.start() }
        captureHandler = Handler(captureThread!!.looper)

        controller = FishingController(applicationContext, screenW, screenH, params, settings)
        val reader = ImageReader.newInstance(screenW, screenH, PixelFormat.RGBA_8888, 3)
        imageReader = reader
        reader.setOnImageAvailableListener({ r -> onImageAvailable(r) }, captureHandler)
        virtualDisplay = mp.createVirtualDisplay(
            "AutoFishing", screenW, screenH, densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, captureHandler
        )
        isRunning = true
        EngineBus.captureActive = true
        captureStartElapsedMs = SystemClock.elapsedRealtime()
        noFrameWarned = false
        frameErrorCount = 0
        frameErrorReported = false
        firstFrameLogged = false
        EngineBus.lastError = ""
        EngineBus.diagText = ""
        EngineBus.log?.add("CAPTURE", "started ${screenW}x${screenH} dpi=$densityDpi opencv=${EngineBus.opencvReady} accessibility=${GestureService.isConnected}")
        if (!EngineBus.observeOnly && !GestureService.isConnected) {
            EngineBus.postMessage("无障碍服务未连接：程序将继续识别画面，但不会自动点击")
        }
        mainHandler.postDelayed(watchdogRunnable, 1000)
        Log.i(TAG, "capture started ${screenW}x$screenH dpi=$densityDpi")
    }

    private fun readDisplayMetrics() {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
        screenW = dm.widthPixels
        screenH = dm.heightPixels
        densityDpi = dm.densityDpi
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!isRunning) return
        val oldW = screenW; val oldH = screenH
        readDisplayMetrics()
        if (screenW != oldW || screenH != oldH) {
            Log.i(TAG, "display size changed ${oldW}x$oldH -> ${screenW}x$screenH, rebuilding pipeline")
            mainHandler.post {
                try {
                    rebuildPipeline()
                } catch (e: Exception) {
                    Log.e(TAG, "rebuildPipeline failed", e)
                    EngineBus.postMessage("屏幕方向/分辨率变化后重建失败：" + (e.message ?: ""))
                    stopSelf()
                }
            }
        }
    }

    private fun rebuildPipeline() {
        // release current pipeline but keep the MediaProjection
        releasePipeline()
        val mp = projection ?: return
        val params = Params.fromAssets(assets)
        val calib = Calibration.parse(runBlocking { settings.calibrationString() })
        Calibration.applyTo(params, calib)
        captureThread = HandlerThread("AutoFishing-capture").also { it.start() }
        captureHandler = Handler(captureThread!!.looper)
        controller = FishingController(applicationContext, screenW, screenH, params, settings)
        val reader = ImageReader.newInstance(screenW, screenH, PixelFormat.RGBA_8888, 3)
        imageReader = reader
        reader.setOnImageAvailableListener({ r -> onImageAvailable(r) }, captureHandler)
        virtualDisplay = mp.createVirtualDisplay(
            "AutoFishing", screenW, screenH, densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, captureHandler
        )
        EngineBus.frameW = screenW; EngineBus.frameH = screenH
        EngineBus.postMessage("已适配新分辨率 ${screenW}x$screenH")
    }

    private fun onImageAvailable(reader: ImageReader) {
        if (stats.framesProcessed == 0L && !firstFrameLogged) {
            firstFrameLogged = true
            EngineBus.log?.add("CAPTURE", "first ImageReader callback fired")
        }
        var image: Image? = null
        try {
            image = reader.acquireLatestImage() ?: return
            val c = controller ?: return
            val nowElapsedNs = SystemClock.elapsedRealtimeNanos()
            if (!c.shouldProcess(nowElapsedNs)) {
                stats.addDropped()
                return
            }
            val plane = image.planes[0]
            val buffer = plane.buffer
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val w = image.width
            val h = image.height
            val tSec = frameTimeSec(image.timestamp, System.nanoTime(), nowElapsedNs)
            if (firstFrameDetailLogged < 3) {
                firstFrameDetailLogged++
                EngineBus.log?.add("CAPTURE", "image w=$w h=$h rowStride=$rowStride pixelStride=$pixelStride cap=${buffer.capacity()} pos=${buffer.position()}")
            }
            val rgba = obtainFrameMat(h, w, rowStride, pixelStride, buffer)
            c.onFrame(rgba, tSec, nowElapsedNs)
            frameErrorCount = 0
            frameErrorReported = false
        } catch (t: Throwable) {
            // Catch Error too (e.g. UnsatisfiedLinkError from OpenCV): never die silently
            frameErrorCount++
            val msg = "${t.javaClass.simpleName}: ${t.message ?: ""}"
            EngineBus.lastError = msg
            Log.e(TAG, "frame processing error ($frameErrorCount)", t)
            if (!frameErrorReported) {
                frameErrorReported = true
                EngineBus.log?.add("ERROR", "frame: $msg\n" + Log.getStackTraceString(t).take(1200))
                EngineBus.postMessage("画面处理异常：$msg")
            }
            if (frameErrorCount > 10 && !EngineBus.paused) {
                EngineBus.paused = true
                EngineBus.postMessage("连续画面处理异常，已暂停：$msg")
            }
        } finally {
            try { image?.close() } catch (_: Exception) {}
        }
    }

    /**
     * Image.timestamp is a CLOCK_MONOTONIC nanosecond timestamp from SurfaceFlinger.
     * If it is on the same time base as System.nanoTime() (normal case) use it directly
     * for accurate capture timing; otherwise fall back to the frame arrival time.
     */
    private fun frameTimeSec(rawTsNs: Long, nowMonoNs: Long, nowElapsedNs: Long): Double {
        if (rawTsNs > 0 && Math.abs(rawTsNs - nowMonoNs) < 2_000_000_000L) {
            return rawTsNs / 1e9
        }
        return nowElapsedNs / 1e9
    }

    /**
     * Zero-copy when the RGBA_8888 plane is tightly packed; otherwise copies rows into
     * a reused Mat. The returned Mat is only valid during this frame callback.
     */
    private fun obtainFrameMat(h: Int, w: Int, rowStride: Int, pixelStride: Int, buffer: ByteBuffer): Mat {
        if (pixelStride == 4 && rowStride >= w * 4 && rowStride % 4 == 0) {
            val cols = rowStride / 4
            val base = Mat(h, cols, CvType.CV_8UC4, buffer)
            // signature is submat(rowStart, rowEnd, colStart, colEnd)
            return if (cols == w) base else base.submat(0, h, 0, w)
        }
        val m = copyMat?.takeIf { it.rows() == h && it.cols() == w }
            ?: Mat(h, w, CvType.CV_8UC4).also { copyMat = it }
        val stride = if (rowStride >= w * pixelStride) rowStride else w * pixelStride
        val rowBytes = w * pixelStride
        val buf = rowBuf?.takeIf { it.size >= rowBytes } ?: ByteArray(rowBytes).also { rowBuf = it }
        buffer.position(0)
        for (r in 0 until h) {
            buffer.position(r * stride)
            buffer.get(buf, 0, rowBytes)
            if (pixelStride == 4) {
                m.put(r, 0, buf)
            } else {
                // expand RGBA from 1-3 byte pixel stride into 4-byte RGBA rows
                val out = ByteArray(w * 4)
                for (c in 0 until w) {
                    val src = c * pixelStride
                    val dst = c * 4
                    out[dst] = buf[src]
                    out[dst + 1] = buf[src + if (pixelStride > 1) 1 else 0]
                    out[dst + 2] = buf[src + if (pixelStride > 2) 2 else 0]
                    out[dst + 3] = 255.toByte()
                }
                m.put(r, 0, out)
            }
        }
        return m
    }

    private fun releasePipeline() {
        mainHandler.removeCallbacks(watchdogRunnable)
        try { imageReader?.setOnImageAvailableListener(null, null) } catch (_: Exception) {}
        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null
        try { controller?.release() } catch (_: Exception) {}
        controller = null
        try { captureThread?.quitSafely() } catch (_: Exception) {}
        captureThread = null
        captureHandler = null
        try { copyMat?.release() } catch (_: Exception) {}
        copyMat = null
        rowBuf = null
    }

    override fun onDestroy() {
        val wasRunning = isRunning
        isRunning = false
        releasePipeline()
        val mp = projection
        projection = null
        if (mp != null) {
            try { mp.unregisterCallback(projectionCallback) } catch (_: Exception) {}
            try { mp.stop() } catch (_: Exception) {}
        }
        EngineBus.captureActive = false
        EngineBus.lastDebug = null
        EngineBus.stateName = "未运行"
        EngineBus.stats.stop(SystemClock.elapsedRealtime())
        if (wasRunning) EngineBus.postMessage("已停止运行")
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        super.onDestroy()
    }
}
