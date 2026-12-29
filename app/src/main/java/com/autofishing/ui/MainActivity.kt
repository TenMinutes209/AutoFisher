package com.autofishing.ui

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.autofishing.R
import com.autofishing.automation.FishingController
import com.autofishing.automation.GestureService
import com.autofishing.calibration.Calibration
import com.autofishing.capture.ScreenCaptureService
import com.autofishing.core.EngineBus
import com.autofishing.overlay.OverlayService
import com.autofishing.settings.AppSettings
import com.autofishing.settings.PerfMode
import com.autofishing.vision.Params
import kotlinx.coroutines.launch
import java.io.File
import java.io.RandomAccessFile

class MainActivity : AppCompatActivity() {

    private lateinit var settings: AppSettings
    private val handler = Handler(Looper.getMainLooper())
    private var suppress = false
    private val multipliers = intArrayOf(1, 2, 3, 5, 10, 20, 30, 50, 100)

    private lateinit var tvScreenPerm: TextView
    private lateinit var tvAccessPerm: TextView
    private lateinit var tvOverlayPerm: TextView
    private lateinit var tvMult: TextView
    private lateinit var tvLatency: TextView
    private lateinit var tvCalib: TextView
    private lateinit var tvStats: TextView
    private lateinit var tvLatencyInfo: TextView
    private lateinit var tvDiag: TextView
    private lateinit var tvLog: TextView
    private lateinit var sbLatency: SeekBar
    private lateinit var rgPerf: RadioGroup
    private lateinit var swDebug: com.google.android.material.switchmaterial.SwitchMaterial
    private lateinit var swObserve: com.google.android.material.switchmaterial.SwitchMaterial
    private lateinit var swMultCheck: com.google.android.material.switchmaterial.SwitchMaterial
    private lateinit var swCacheLogs: com.google.android.material.switchmaterial.SwitchMaterial
    private lateinit var btnPauseResume: com.google.android.material.button.MaterialButton
    private lateinit var btnOverlayToggle: com.google.android.material.button.MaterialButton
    private lateinit var etGamePkg: EditText

    private val captureLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == RESULT_OK && res.data != null) {
            try {
                ScreenCaptureService.start(this, res.resultCode, res.data!!)
                toast("已开始运行")
            } catch (e: Exception) {
                toast("启动采集失败：" + (e.message ?: e.javaClass.simpleName))
            }
        } else {
            toast("未授权屏幕采集，无法开始运行")
        }
    }

    private val notifyPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val refreshRunnable = object : Runnable {
        override fun run() {
            refreshUi()
            handler.postDelayed(this, 500)
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        settings = AppSettings(applicationContext)

        tvScreenPerm = findViewById(R.id.tv_screen_perm)
        tvAccessPerm = findViewById(R.id.tv_access_perm)
        tvOverlayPerm = findViewById(R.id.tv_overlay_perm)
        tvMult = findViewById(R.id.tv_mult)
        tvLatency = findViewById(R.id.tv_latency)
        tvCalib = findViewById(R.id.tv_calib)
        tvStats = findViewById(R.id.tv_stats)
        tvLatencyInfo = findViewById(R.id.tv_latency_info)
        tvDiag = findViewById(R.id.tv_diag)
        tvLog = findViewById(R.id.tv_log)
        sbLatency = findViewById(R.id.sb_latency)
        rgPerf = findViewById(R.id.rg_perf)
        swDebug = findViewById(R.id.switch_debug)
        swObserve = findViewById(R.id.switch_observe)
        swMultCheck = findViewById(R.id.switch_mult_check)
        swCacheLogs = findViewById(R.id.switch_cache_logs)
        btnPauseResume = findViewById(R.id.btn_pause_resume)
        btnOverlayToggle = findViewById(R.id.btn_overlay_toggle)
        etGamePkg = findViewById(R.id.et_game_pkg)

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notifyPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        setupListeners()
        handler.post(refreshRunnable)

        lifecycleScope.launch {
            settings.syncToBus()
            loadControlsFromBus()
            refreshUi()
        }
    }

    private fun loadControlsFromBus() {
        suppress = true
        val ms = EngineBus.latencyMs.coerceIn(0, 250)
        sbLatency.max = 50
        sbLatency.progress = ms / 5
        tvLatency.text = "延迟补偿：$ms ms（范围 0–250 ms，步进 5 ms）"
        when (EngineBus.perfMode) {
            PerfMode.HIGH_PERFORMANCE -> rgPerf.check(R.id.rb_high)
            PerfMode.POWER_SAVING -> rgPerf.check(R.id.rb_power)
            else -> rgPerf.check(R.id.rb_balanced)
        }
        swDebug.isChecked = EngineBus.debugOverlay
        swObserve.isChecked = EngineBus.observeOnly
        swMultCheck.isChecked = EngineBus.multiplierCheck
        swCacheLogs.isChecked = EngineBus.cacheLogsEnabled
        tvMult.text = "×${EngineBus.targetMultiplier}"
        etGamePkg.setText(EngineBus.gamePackage)
        suppress = false
    }

    private fun setupListeners() {
        findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_overlay_perm).setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                } catch (e: Exception) {
                    toast("无法打开悬浮窗权限设置：" + (e.message ?: ""))
                }
            } else {
                toast("悬浮窗权限已授予")
            }
        }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_access_settings).setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (e: Exception) {
                toast("无法打开无障碍设置：" + (e.message ?: ""))
            }
        }
        btnOverlayToggle.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                toast("请先授予悬浮窗权限")
                return@setOnClickListener
            }
            if (OverlayService.isRunning) {
                OverlayService.stop(this)
                toast("正在关闭悬浮窗")
            } else {
                OverlayService.start(this)
                toast("悬浮窗已显示，可拖动到不遮挡游戏的位置")
            }
        }

        findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_start).setOnClickListener {
            if (ScreenCaptureService.isRunning) {
                EngineBus.paused = false
                toast("已在运行")
                return@setOnClickListener
            }
            if (!GestureService.isConnected && !EngineBus.observeOnly) {
                toast("提示：无障碍服务未开启，运行时将无法自动点击")
            }
            val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            try {
                captureLauncher.launch(pm.createScreenCaptureIntent())
            } catch (e: Exception) {
                toast("无法发起录屏授权：" + (e.message ?: e.javaClass.simpleName))
            }
        }

        btnPauseResume.setOnClickListener {
            if (!ScreenCaptureService.isRunning) {
                toast("尚未开始运行")
                return@setOnClickListener
            }
            EngineBus.paused = !EngineBus.paused
            EngineBus.postMessage(if (EngineBus.paused) "已暂停" else "已继续运行")
            refreshUi()
        }

        findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_stop).setOnClickListener {
            if (ScreenCaptureService.isRunning) {
                ScreenCaptureService.stop(this)
                toast("已停止运行")
            } else {
                toast("尚未开始运行")
            }
        }

        findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_mult_minus).setOnClickListener { changeMultiplier(-1) }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_mult_plus).setOnClickListener { changeMultiplier(1) }
        swMultCheck.setOnCheckedChangeListener { _, checked ->
            if (suppress) return@setOnCheckedChangeListener
            EngineBus.multiplierCheck = checked
            lifecycleScope.launch { settings.setMultiplierCheck(checked) }
            if (checked) toast("已启用倍率检测（实验性，模板准确性未验证）")
        }

        swCacheLogs.setOnCheckedChangeListener { _, checked ->
            if (suppress) return@setOnCheckedChangeListener
            EngineBus.cacheLogsEnabled = checked
            EngineBus.log?.diskEnabled = checked
            lifecycleScope.launch { settings.setCacheLogsEnabled(checked) }
            toast(if (checked) "已开启日志与调试缓存记录" else "已关闭日志与缓存写入（已有文件仍保留，可在“查看日志与缓存”中清除）")
        }

        sbLatency.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val ms = progress * 5
                tvLatency.text = "延迟补偿：$ms ms（范围 0–250 ms，步进 5 ms）"
                if (fromUser && !suppress) {
                    EngineBus.latencyMs = ms
                    lifecycleScope.launch { settings.setLatencyMs(ms.toFloat()) }
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        rgPerf.setOnCheckedChangeListener { _, checkedId ->
            if (suppress) return@setOnCheckedChangeListener
            val mode = when (checkedId) {
                R.id.rb_high -> PerfMode.HIGH_PERFORMANCE
                R.id.rb_power -> PerfMode.POWER_SAVING
                else -> PerfMode.BALANCED
            }
            EngineBus.perfMode = mode
            lifecycleScope.launch { settings.setPerfMode(mode) }
        }

        swDebug.setOnCheckedChangeListener { _, checked ->
            if (suppress) return@setOnCheckedChangeListener
            EngineBus.debugOverlay = checked
            lifecycleScope.launch { settings.setDebugOverlay(checked) }
            if (checked && !Settings.canDrawOverlays(this)) toast("调试浮层需要悬浮窗权限")
        }
        swObserve.setOnCheckedChangeListener { _, checked ->
            if (suppress) return@setOnCheckedChangeListener
            EngineBus.observeOnly = checked
            lifecycleScope.launch { settings.setObserveOnly(checked) }
        }

        findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_auto_calib).setOnClickListener {
            if (ScreenCaptureService.isRunning) {
                EngineBus.autoCalibRequested = true
                toast("已请求自动校准：请在游戏空闲（绿色鱼竿按钮）画面稍候")
            } else {
                toast("请先开始运行，再在游戏空闲画面点击自动校准")
            }
        }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_manual_calib).setOnClickListener { showManualCalibrationDialog() }

        findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_save_pkg).setOnClickListener {
            val pkg = etGamePkg.text.toString().trim()
            EngineBus.gamePackage = pkg
            lifecycleScope.launch { settings.setGamePackage(pkg.ifEmpty { null }) }
            toast(if (pkg.isEmpty()) "已清除包名限制" else "已保存前台包名：$pkg（离开该应用时自动暂停）")
        }

        findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_copy_diag).setOnClickListener {
            val text = buildDiagnostics()
            val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("AutoFishing diagnostics", text))
            toast("诊断信息已复制到剪贴板，可粘贴发送给开发者")
        }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_logs_cache).setOnClickListener {
            showLogsCacheDialog()
        }
    }

    private fun showLogsCacheDialog() {
        val framesDir = File(filesDir, "frames")
        val logsDir = File(filesDir, "logs")
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val info = TextView(this).apply { textSize = 12f; setTextColor(Color.DKGRAY) }
        val logView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 9f
            setTextColor(Color.BLACK)
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(340))
            addView(logView)
        }
        root.addView(info)
        root.addView(scroll)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }
        fun mkBtn(text: String): com.google.android.material.button.MaterialButton =
            com.google.android.material.button.MaterialButton(this).apply {
                this.text = text
                textSize = 10f
                isAllCaps = false
                setPadding(dp(4), 0, dp(4), 0)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { setMargins(dp(2), 0, dp(2), 0) }
            }
        val btnRefresh = mkBtn("刷新")
        val btnClearLog = mkBtn("清空日志")
        val btnClearFrames = mkBtn("清除调试截图")
        row.addView(btnRefresh); row.addView(btnClearLog); row.addView(btnClearFrames)
        root.addView(row)

        fun dirFiles(d: File): List<File> = d.listFiles()?.filter { it.isFile } ?: emptyList()
        fun fmtBytes(b: Long): String = when {
            b >= 1024 * 1024 -> "%.2f MB".format(b / 1024.0 / 1024.0)
            b >= 1024 -> "%.1f KB".format(b / 1024.0)
            else -> "$b B"
        }
        lateinit var refresh: () -> Unit
        refresh = {
            val logFiles = dirFiles(logsDir)
            val logBytes = logFiles.sumOf { it.length() }
            val frames = framesDir.listFiles { _, n -> n.endsWith(".png") } ?: emptyArray()
            val frameBytes = frames.sumOf { it.length() }
            info.text = buildString {
                append("记录开关：").append(if (EngineBus.cacheLogsEnabled) "已开启" else "已关闭（不写入新日志/截图）")
                append("\n日志：").append(fmtBytes(logBytes)).append("（").append(logFiles.size).append(" 个文件，滚动上限约 1.5MB）")
                append("\n调试截图缓存：").append(frames.size).append(" 张，").append(fmtBytes(frameBytes))
                append("（仅“调试模式”+缓存开关开启时生成，最多保留 6 张）")
                append("\n日志目录：").append(logsDir.absolutePath)
            }
            val lines = readLogTail(logsDir, 220)
            logView.text = if (lines.isEmpty()) "暂无日志" else lines.joinToString("\n")
            scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
        }
        btnRefresh.setOnClickListener { refresh() }
        btnClearLog.setOnClickListener {
            EngineBus.log?.clear()
            logsDir.listFiles()?.forEach { it.delete() }
            toast("日志已清空")
            refresh()
        }
        btnClearFrames.setOnClickListener {
            var n = 0
            framesDir.listFiles()?.forEach { if (it.delete()) n++ }
            toast("已清除 $n 张调试截图")
            refresh()
        }
        refresh()
        AlertDialog.Builder(this)
            .setTitle("日志与缓存")
            .setView(root)
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun readLogTail(logsDir: File, maxLines: Int): List<String> {
        val f = File(logsDir, "autofishing.log")
        if (!f.exists() || f.length() == 0L) return emptyList()
        return try {
            val len = f.length()
            val toRead = minOf(len, 128 * 1024L).toInt()
            RandomAccessFile(f, "r").use { raf ->
                raf.seek(len - toRead)
                val bytes = ByteArray(toRead)
                raf.readFully(bytes)
                String(bytes, Charsets.UTF_8).split("\n").filter { it.isNotBlank() }.takeLast(maxLines)
            }
        } catch (e: Exception) {
            listOf("读取日志失败：" + (e.message ?: e.javaClass.simpleName))
        }
    }

    private fun buildDiagnostics(): String {
        val s = EngineBus.stats
        return buildString {
            appendLine("=== AutoFishing 诊断 ===")
            appendLine("time=${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())}")
            appendLine("opencvReady=${EngineBus.opencvReady}")
            appendLine("captureActive=${EngineBus.captureActive} paused=${EngineBus.paused} observeOnly=${EngineBus.observeOnly} debug=${EngineBus.debugOverlay} cacheLogs=${EngineBus.cacheLogsEnabled}")
            appendLine("accessibilityConnected=${GestureService.isConnected} enabled=${GestureService.isServiceEnabled(this@MainActivity)}")
            appendLine("overlayCanDraw=${Settings.canDrawOverlays(this@MainActivity)}")
            appendLine("foregroundPackage=${GestureService.currentPackage}")
            appendLine("state=${EngineBus.stateName} conf=${"%.2f".format(EngineBus.stateConf)}")
            appendLine("message=${EngineBus.message}")
            appendLine("lastError=${EngineBus.lastError}")
            appendLine("diag=${EngineBus.diagText}")
            appendLine("casts=${s.casts} hooks=${s.hooks} item=${s.itemRewards} fish=${s.fishRewards} reelClicks=${s.reelClicks} reelSuccess=${s.reelSuccess} reelUnconfirmed=${s.reelUnconfirmed} recoveries=${s.recoveries} rewardCloses=${s.rewardCloses}")
            appendLine("framesProcessed=${s.framesProcessed} framesDropped=${s.framesDropped} fps=${"%.1f".format(s.currentFps)} procMs=${"%.2f".format(s.avgProcMs())}/${"%.2f".format(s.p95ProcMs())} frameAgeMs=${"%.2f".format(s.avgFrameAgeMs())}/${"%.2f".format(s.p95FrameAgeMs())}")
            appendLine("latency=${EngineBus.latencyText}")
            appendLine("calibration=${EngineBus.calibrationSummary}")
            appendLine("--- log tail ---")
            appendLine(EngineBus.log?.tail(60)?.joinToString("\n").orEmpty())
        }
    }

    private fun changeMultiplier(delta: Int) {
        val cur = EngineBus.targetMultiplier
        var idx = multipliers.indexOf(cur)
        if (idx < 0) idx = multipliers.indexOf(5).coerceAtLeast(0)
        idx = (idx + delta + multipliers.size) % multipliers.size
        val v = multipliers[idx]
        EngineBus.targetMultiplier = v
        tvMult.text = "×$v"
        lifecycleScope.launch { settings.setTargetMultiplier(v) }
    }

    private fun showManualCalibrationDialog() {
        val defaults = try { Params.fromAssets(assets) } catch (e: Exception) { null }
        fun def(path: String, fallback: Double): Double = defaults?.d(path, fallback) ?: fallback
        val cur = Calibration.parse(runCatching { kotlinx.coroutines.runBlocking { settings.calibrationString() } }.getOrNull())
        val fields = ArrayList<Pair<String, EditText>>()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        fun addField(label: String, key: String, value: Double) {
            val tv = TextView(this).apply { text = label; setTextSize(12f); setPadding(0, dp(6), 0, 0) }
            val et = EditText(this).apply {
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                setText("%.2f".format(value * 100))
                setTextSize(14f)
            }
            root.addView(tv); root.addView(et)
            fields.add(Pair(key, et))
        }
        addField("钓鱼按钮中心 X (%)", "buttonCenterX", cur?.buttonX ?: def("layout.buttonCenterX", 0.5009))
        addField("钓鱼按钮中心 Y (%)", "buttonCenterY", cur?.buttonY ?: def("layout.buttonCenterY", 0.8517))
        addField("倍率按钮中心 X (%)", "multiplierCenterX", cur?.multiplierX ?: def("layout.multiplierCenterX", 0.6718))
        addField("倍率按钮中心 Y (%)", "multiplierCenterY", cur?.multiplierY ?: def("layout.multiplierCenterY", 0.8223))
        addField("拉鱼横条左边界 X (%)", "barLeft", cur?.barLeft ?: def("layout.barLeft", 0.2704))
        addField("拉鱼横条右边界 X (%)", "barRight", cur?.barRight ?: def("layout.barRight", 0.7602))
        addField("拉鱼横条上边界 Y (%)", "barTop", cur?.barTop ?: def("layout.barTop", 0.7292))
        addField("拉鱼横条下边界 Y (%)", "barBottom", cur?.barBottom ?: def("layout.barBottom", 0.7475))

        val scroll = android.widget.ScrollView(this).apply { addView(root) }

        AlertDialog.Builder(this)
            .setTitle("手动校准（百分比坐标，参考 1080×2400）")
            .setView(scroll)
            .setPositiveButton("保存") { _, _ ->
                try {
                    val vals = HashMap<String, Double>()
                    for ((k, et) in fields) {
                        val v = et.text.toString().trim().toDouble() / 100.0
                        if (v < 0.0 || v > 1.0) throw IllegalArgumentException("数值需在 0–100 之间")
                        vals[k] = v
                    }
                    val bl = vals["barLeft"]!!; val br = vals["barRight"]!!
                    val bt = vals["barTop"]!!; val bb = vals["barBottom"]!!
                    if (bl >= br || bt >= bb) throw IllegalArgumentException("横条左/上边界必须小于右/下边界")
                    val d = Calibration.Data(
                        buttonX = vals["buttonCenterX"], buttonY = vals["buttonCenterY"],
                        multiplierX = vals["multiplierCenterX"], multiplierY = vals["multiplierCenterY"],
                        barLeft = bl, barRight = br, barTop = bt, barBottom = bb, auto = false
                    )
                    val json = Calibration.toJson(d)
                    EngineBus.calibrationSummary = d.summary()
                    lifecycleScope.launch {
                        settings.setCalibrationJson(json)
                        toast(if (ScreenCaptureService.isRunning) "已保存；停止后重新开始运行生效" else "校准已保存，下次开始运行时生效")
                    }
                } catch (e: Exception) {
                    toast("保存失败：" + (e.message ?: "数值格式错误"))
                }
            }
            .setNeutralButton("恢复默认") { _, _ ->
                EngineBus.calibrationSummary = "未校准（使用默认参考布局）"
                lifecycleScope.launch {
                    settings.setCalibrationJson(null)
                    toast("已恢复默认布局，下次开始运行时生效")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun refreshUi() {
        val active = ScreenCaptureService.isRunning && EngineBus.captureActive
        tvScreenPerm.text = if (active) {
            "录屏权限：运行中" + (if (EngineBus.paused) "（已暂停）" else "")
        } else "录屏权限：未运行（点击“开始运行”时请求授权）"

        val accEnabled = GestureService.isConnected || GestureService.isServiceEnabled(this)
        tvAccessPerm.text = when {
            GestureService.isConnected -> "无障碍服务：已连接（可执行点击手势）"
            accEnabled -> "无障碍服务：已开启（等待系统连接）"
            else -> "无障碍服务：未开启（点击右侧按钮开启 AutoFishing）"
        }
        tvOverlayPerm.text = if (Settings.canDrawOverlays(this)) "悬浮窗权限：已授予" else "悬浮窗权限：未授予"

        btnOverlayToggle.text = if (OverlayService.isRunning) "关闭悬浮窗" else "显示悬浮窗"
        btnPauseResume.text = if (active && EngineBus.paused) "继续运行" else "暂停运行"

        tvCalib.text = "校准状态：" + (EngineBus.calibrationSummary.ifEmpty { "未校准（使用默认参考布局）" })
        tvLatencyInfo.text = "延迟测量：" + (EngineBus.latencyText.ifEmpty { "—" })

        val s = EngineBus.stats
        tvDiag.text = buildString {
            append("OpenCV：").append(if (EngineBus.opencvReady) "已加载" else "未加载（异常）")
            append(" | 采集：").append(if (active) "运行中" else "未运行")
            append(" | 已处理帧：").append(s.framesProcessed).append(" | 丢弃：").append(s.framesDropped)
            append("\n无障碍：").append(if (GestureService.isConnected) "已连接" else "未连接")
            append(" | 最近错误：").append(EngineBus.lastError.ifEmpty { "无" })
            if (EngineBus.message.isNotEmpty()) append("\n最近消息：").append(EngineBus.message)
            append("\n最近画面：").append(EngineBus.diagText.ifEmpty { "（尚未收到画面帧）" })
        }
        val dur = s.runDurationMs(SystemClock.elapsedRealtime()) / 1000.0
        tvStats.text = buildString {
            append("当前状态: ${FishingController.stateLabel(EngineBus.stateName)} (${"%.2f".format(EngineBus.stateConf)})")
            if (EngineBus.observeOnly) append(" [仅观察]")
            append("\n运行时长: ${"%02d:%02d:%02d".format((dur / 3600).toInt(), ((dur % 3600) / 60).toInt(), (dur % 60).toInt())}")
            append("\n总钓鱼次数(抛竿): ${s.casts}   拉钩次数: ${s.hooks}")
            append("\n获得鱼类: ${s.fishRewards}   获得道具: ${s.itemRewards}   关闭结算: ${s.rewardCloses}")
            append("\n拉鱼点击: ${s.reelClicks}   确认成功: ${s.reelSuccess}   未确认/失败: ${s.reelUnconfirmed}")
            append("\n异常恢复: ${s.recoveries}   已处理帧: ${s.framesProcessed}   丢弃帧: ${s.framesDropped}")
            append("\n当前FPS: ${"%.1f".format(s.currentFps)}")
            append("\n单帧耗时 mean ${"%.2f".format(s.avgProcMs())}ms  P95 ${"%.2f".format(s.p95ProcMs())}ms")
            append("\n帧龄(到达→完成) mean ${"%.2f".format(s.avgFrameAgeMs())}ms  P95 ${"%.2f".format(s.p95FrameAgeMs())}ms")
            append("\n点击→反馈 mean ${"%.1f".format(s.avgClickLatencyMs())}ms")
        }
        val logTail = EngineBus.log?.tail(5)?.joinToString("\n").orEmpty()
        tvLog.text = if (logTail.isEmpty()) "" else "最近日志:\n$logTail"
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
    }

    override fun onDestroy() {
        handler.removeCallbacks(refreshRunnable)
        super.onDestroy()
    }
}
