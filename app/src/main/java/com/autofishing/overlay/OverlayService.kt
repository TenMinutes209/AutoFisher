package com.autofishing.overlay

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.autofishing.ui.MainActivity
import com.autofishing.R
import com.autofishing.automation.FishingController
import com.autofishing.capture.ProjectionRequestActivity
import com.autofishing.capture.ScreenCaptureService
import com.autofishing.core.EngineBus

/**
 * Draggable floating control panel + optional debug overlay window.
 * Runs as a foreground service (type specialUse) so it survives while the game is in
 * the foreground. Both windows use FLAG_SECURE so they are excluded from the screen
 * capture (no visual feedback loop). Default position is the top-left corner, clear of
 * the fishing button, reeling bar, bite prompt, reward text and safe-tap area.
 */
class OverlayService : Service() {

    companion object {
        private const val CHANNEL_ID = "autofishing_overlay"
        private const val NOTIF_ID = 1002
        const val ACTION_SHOW = "com.autofishing.action.SHOW_OVERLAY"
        const val ACTION_HIDE = "com.autofishing.action.HIDE_OVERLAY"

        @Volatile var isRunning: Boolean = false
            private set

        fun start(ctx: android.content.Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, OverlayService::class.java).setAction(ACTION_SHOW))
        }

        fun stop(ctx: android.content.Context) {
            ctx.stopService(Intent(ctx, OverlayService::class.java))
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private var panel: LinearLayout? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var debugView: DebugOverlayView? = null
    private var debugParams: WindowManager.LayoutParams? = null
    private var stateTv: TextView? = null
    private var infoTv: TextView? = null
    private var msgTv: TextView? = null
    private var toggleBtn: TextView? = null

    private fun dp(v: Float): Int = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()

    private val refreshRunnable = object : Runnable {
        override fun run() {
            refreshUi()
            refreshDebugWindow()
            debugView?.invalidate()
            handler.postDelayed(this, 100)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_HIDE) {
            stopSelf()
            return START_NOT_STICKY
        }
        createChannel()
        startForegroundCompat()
        if (!isRunning) {
            isRunning = true
            showPanel()
            handler.post(refreshRunnable)
        }
        return START_NOT_STICKY
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(CHANNEL_ID, "AutoFishing 悬浮窗", NotificationManager.IMPORTANCE_MIN)
            ch.setShowBadge(false)
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_fish)
            .setContentTitle("AutoFishing 悬浮窗")
            .setContentText("悬浮控制面板已启用")
            .setContentIntent(pi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun startForegroundCompat() {
        val n = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun roundedBg(color: Int, radius: Float, strokeColor: Int = 0x66FFFFFF, strokePx: Int = 1): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(color)
            setStroke(strokePx, strokeColor)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showPanel() {
        if (panel != null || !Settings.canDrawOverlays(this)) return
        val pad = dp(10f)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            background = roundedBg(0xE6101720.toInt(), dp(12f).toFloat())
        }
        val title = TextView(this).apply {
            text = "AutoFishing"
            setTextColor(Color.WHITE)
            textSize = 13f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        stateTv = TextView(this).apply {
            setTextColor(0xFFFFE082.toInt())
            textSize = 12f
            text = "未运行"
        }
        infoTv = TextView(this).apply {
            setTextColor(0xFFB0BEC5.toInt())
            textSize = 11f
            text = "倍率 ×5 | 完成 0 | FPS 0.0"
        }
        msgTv = TextView(this).apply {
            setTextColor(0xFF80DEEA.toInt())
            textSize = 10f
            maxWidth = dp(190f)
            text = ""
        }
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        val btnLp = LinearLayout.LayoutParams(0, dp(32f), 1f).apply { setMargins(0, dp(6f), dp(4f), 0) }
        toggleBtn = TextView(this).apply {
            text = "开始"
            setTextColor(Color.WHITE)
            textSize = 12f
            gravity = Gravity.CENTER
            background = roundedBg(0xFF1B5E20.toInt(), dp(8f).toFloat(), 0x00FFFFFF, 0)
            layoutParams = btnLp
            setOnClickListener { onToggleClicked() }
        }
        val stopBtn = TextView(this).apply {
            text = "停止"
            setTextColor(Color.WHITE)
            textSize = 12f
            gravity = Gravity.CENTER
            background = roundedBg(0xFF5D1A1A.toInt(), dp(8f).toFloat(), 0x00FFFFFF, 0)
            layoutParams = LinearLayout.LayoutParams(0, dp(32f), 1f).apply { setMargins(dp(4f), dp(6f), 0, 0) }
            setOnClickListener {
                if (ScreenCaptureService.isRunning) {
                    ScreenCaptureService.stop(this@OverlayService)
                    EngineBus.postMessage("已请求停止")
                }
            }
        }
        btnRow.addView(toggleBtn)
        btnRow.addView(stopBtn)
        root.addView(title)
        root.addView(stateTv)
        root.addView(infoTv)
        root.addView(msgTv)
        root.addView(btnRow)

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_SECURE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(6f)
            // sits in the status-bar/top-left safe area, above the reward text ROI (y>=18.5%H)
            y = dp(36f)
        }
        panelParams = lp
        // make the panel draggable (buttons still receive their own clicks)
        val dragListener = object : View.OnTouchListener {
            private var startX = 0; private var startY = 0; private var touchX = 0f; private var touchY = 0f
            private var moved = false
            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = lp.x; startY = lp.y; touchX = e.rawX; touchY = e.rawY; moved = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = e.rawX - touchX; val dy = e.rawY - touchY
                        if (Math.abs(dx) > dp(4f) || Math.abs(dy) > dp(4f)) moved = true
                        lp.x = startX + dx.toInt(); lp.y = startY + dy.toInt()
                        try { wm.updateViewLayout(root, lp) } catch (_: Exception) {}
                    }
                }
                return moved
            }
        }
        root.setOnTouchListener(dragListener)
        title.setOnTouchListener(dragListener)
        stateTv?.setOnTouchListener(dragListener)
        infoTv?.setOnTouchListener(dragListener)
        msgTv?.setOnTouchListener(dragListener)
        try {
            wm.addView(root, lp)
            panel = root
        } catch (_: Exception) {
            panel = null
        }
    }

    private fun onToggleClicked() {
        if (!ScreenCaptureService.isRunning) {
            if (!Settings.canDrawOverlays(this)) {
                EngineBus.postMessage("请先授予悬浮窗权限")
                return
            }
            // Ask for MediaProjection consent through the invisible helper activity
            try {
                startActivity(Intent(this, ProjectionRequestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: Exception) {
                EngineBus.postMessage("无法发起录屏授权：" + (e.message ?: ""))
            }
        } else {
            if (EngineBus.paused) {
                EngineBus.paused = false
                EngineBus.postMessage("已继续运行")
            } else {
                EngineBus.paused = true
                EngineBus.postMessage("已暂停")
            }
        }
    }

    private fun refreshUi() {
        val active = ScreenCaptureService.isRunning && EngineBus.captureActive
        val st = if (active) {
            "状态: " + FishingController.stateLabel(EngineBus.stateName) +
                if (EngineBus.paused) " (已暂停)" else "" +
                if (EngineBus.observeOnly) " [仅观察]" else ""
        } else "未运行"
        stateTv?.text = st
        val s = EngineBus.stats
        infoTv?.text = "倍率 ×${EngineBus.targetMultiplier} | 完成 ${s.fishRewards + s.itemRewards} | FPS ${"%.1f".format(s.currentFps)}"
        val now = System.currentTimeMillis()
        msgTv?.text = if (EngineBus.message.isNotEmpty() && now - EngineBus.messageAtMs < 5000) EngineBus.message else ""
        toggleBtn?.text = when {
            !active -> "开始"
            EngineBus.paused -> "继续"
            else -> "暂停"
        }
        toggleBtn?.background = roundedBg(
            if (!active) 0xFF1B5E20.toInt() else if (EngineBus.paused) 0xFFE65100.toInt() else 0xFF0D47A1.toInt(),
            dp(8f).toFloat(), 0x00FFFFFF, 0
        )
    }

    private fun refreshDebugWindow() {
        val want = EngineBus.debugOverlay && Settings.canDrawOverlays(this)
        if (want && debugView == null) {
            val view = DebugOverlayView(this)
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_SECURE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
            }
            try {
                wm.addView(view, lp)
                debugView = view
                debugParams = lp
            } catch (_: Exception) {}
        } else if (!want && debugView != null) {
            try { wm.removeView(debugView) } catch (_: Exception) {}
            debugView = null
            debugParams = null
        }
    }

    override fun onDestroy() {
        isRunning = false
        handler.removeCallbacks(refreshRunnable)
        try { debugView?.let { wm.removeView(it) } } catch (_: Exception) {}
        debugView = null
        try { panel?.let { wm.removeView(it) } } catch (_: Exception) {}
        panel = null
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        super.onDestroy()
    }
}
