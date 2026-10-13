package com.fco.autoupgrader

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random

class AutoUpgradeService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var autoJob: Job? = null
    private var isRunning = false
    private var lastDetectedCardOvr: Int = 107

    private lateinit var windowManager: WindowManager
    private lateinit var config: UpgradeConfig
    private lateinit var detector: CardLevelDetector
    private lateinit var fodderScanner: FodderSafetyScanner
    private lateinit var calibrationOverlay: TargetCalibrationOverlay

    private var floatingRoot: View? = null
    private var expandedPanel: LinearLayout? = null
    private var settingsContainer: LinearLayout? = null
    private var collapsedBubble: TextView? = null
    private var templatePickerRow: HorizontalScrollView? = null
    private var statusText: TextView? = null
    private var roiPreviewImage: ImageView? = null
    private var btnStartStop: Button? = null
    private var btnToggleSettings: Button? = null
    private var btnTargetLevel: Button? = null
    private var btnFodderCount: Button? = null
    private var btnMaxBp: Button? = null
    private var btnOvrDelta: Button? = null
    private var btnAutoBuy: Button? = null
    private var btnToggleMarkers: Button? = null
    private var isCollapsed = false

    private val cmdReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.getStringExtra("cmd")) {
                "start" -> startAutoUpgrade()
                "stop" -> stopAutoUpgrade("⏹ Đã dừng theo lệnh")
                "test_read" -> testSingleDetection()
                "test_buy" -> testSingleAutoBuy()
                "hide", "close" -> hideOverlay()
                "show" -> showOverlay()
            }
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        config = UpgradeConfig(this)
        seedDefaultTemplatesIfNeeded()
        detector = CardLevelDetector(config)
        fodderScanner = FodderSafetyScanner()
        calibrationOverlay = TargetCalibrationOverlay(this, windowManager, config)
        createFloatingControlPanel()
        runCatching {
            val filter = IntentFilter("com.fco.autoupgrader.ACTION_CMD")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(cmdReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(cmdReceiver, filter)
            }
        }
    }

    private fun seedDefaultTemplatesIfNeeded() {
        for (lvl in 1..10) {
            if (config.loadTemplateBitmap(lvl) == null) {
                runCatching {
                    assets.open("default_level_$lvl.png").use { stream ->
                        val bmp = BitmapFactory.decodeStream(stream)
                        if (bmp != null) {
                            config.saveTemplateBitmap(lvl, bmp)
                        }
                    }
                }
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {
        stopAutoUpgrade("Đã tạm dừng dịch vụ")
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(cmdReceiver) }
        stopAutoUpgrade("Dịch vụ đóng")
        calibrationOverlay.hide()
        floatingRoot?.let {
            runCatching { windowManager.removeView(it) }
        }
        floatingRoot = null
        instance = null
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).roundToInt()
    }

    @SuppressLint("ClickableViewAccessibility", "SetTextI18n")
    private fun createFloatingControlPanel() {
        if (floatingRoot != null) return

        val (screenW, _) = getScreenSize()
        val panelWidth = (screenW * 0.70f).roundToInt()

        val params = WindowManager.LayoutParams(
            panelWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = ((screenW - panelWidth) / 2).coerceAtLeast(0)
            y = dp(24)
        }

        val rootWrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // 1. Nút tròn nổi khi thu gọn hoàn toàn (Collapsed Bubble)
        val bubble = TextView(this).apply {
            text = "⚽ Auto\nĐập Thẻ"
            textSize = 11.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#EE1F6FEB"))
                setStroke(dp(2), Color.WHITE)
            }
        }
        collapsedBubble = bubble

        // 2. Bảng điều khiển (Mặc định siêu gọn - Mini Bar)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(Color.parseColor("#F2131820"))
                setStroke(dp(1.5f.roundToInt()), Color.parseColor("#388BFD"))
            }
        }
        expandedPanel = panel

        // Thanh tiêu đề (Kéo di chuyển + Nút Ẩn)
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(4))
        }

        val dragTitle = TextView(this).apply {
            text = "⚡ FCO Auto Đập Thẻ"
            textSize = 11.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#58A6FF"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val btnCollapse = Button(this).apply {
            text = "Ẩn ➖"
            textSize = 10.5f
            isAllCaps = false
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            includeFontPadding = false
            setPadding(dp(6), dp(1), dp(6), dp(1))
            minHeight = 0
            minimumHeight = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(24)
            )
            background = GradientDrawable().apply {
                cornerRadius = dp(6).toFloat()
                setColor(Color.parseColor("#30363D"))
            }
            setOnClickListener {
                setPanelCollapsed(true, params, rootWrapper, panelWidth)
            }
        }

        val btnExit = Button(this).apply {
            text = "✕"
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#F85149"))
            includeFontPadding = false
            setPadding(dp(7), dp(1), dp(7), dp(1))
            minHeight = 0
            minimumHeight = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(24)
            ).apply {
                marginStart = dp(5)
            }
            background = GradientDrawable().apply {
                cornerRadius = dp(6).toFloat()
                setColor(Color.parseColor("#21262D"))
                setStroke(dp(1), Color.parseColor("#DA3633"))
            }
            setOnClickListener {
                hideOverlay()
                Toast.makeText(
                    this@AutoUpgradeService,
                    "Đã tắt Menu Nổi. Mở ứng dụng FCO Auto Đập Thẻ để bật lại!",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        headerRow.addView(dragTitle)
        headerRow.addView(btnCollapse)
        headerRow.addView(btnExit)
        panel.addView(headerRow)

        attachDragListener(headerRow, params, rootWrapper, onTap = null)
        attachDragListener(
            bubble,
            params,
            rootWrapper,
            onTap = { setPanelCollapsed(false, params, rootWrapper, panelWidth) }
        )
        bubble.setOnLongClickListener {
            hideOverlay()
            Toast.makeText(
                this@AutoUpgradeService,
                "Đã tắt Menu Nổi. Mở app FCO để bật lại!",
                Toast.LENGTH_SHORT
            ).show()
            true
        }

        // Khung hiển thị trạng thái & ảnh cắt cấp thẻ
        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(4), dp(6), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(4)
            }
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(Color.parseColor("#1D2430"))
                setStroke(dp(1), Color.parseColor("#30363D"))
            }
        }

        val previewImg = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(24)).apply {
                marginEnd = dp(6)
            }
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.parseColor("#0D1117"))
            config.loadTemplateBitmap(1)?.let { setImageBitmap(it) }
        }
        roiPreviewImage = previewImg

        val bpShort = FodderSafetyScanner.formatBpShort(config.maxFodderBp)
        val tvStatus = TextView(this).apply {
            text = "Sẵn sàng! ${config.getGaugeModeLabel()} | ${config.getFodderOvrPresetLabel()}"
            textSize = 10.5f
            setTextColor(Color.WHITE)
            maxLines = 2
            setLineSpacing(dp(1).toFloat(), 1.05f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        statusText = tvStatus

        statusCard.addView(previewImg)
        statusCard.addView(tvStatus)
        panel.addView(statusCard)

        // Hàng nút chính (Chỉ gồm: [▶ CHẠY TỰ ĐỘNG] & [⚙️ Cài đặt ▾])
        val primaryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(3)
            }
        }

        val startBtn = makeLargeGridButton(
            textStr = "▶ CHẠY TỰ ĐỘNG",
            bgHex = "#238636",
            heightDp = 34,
            textSizeSp = 12.5f,
            marginEndDp = 6
        ) {
            if (isRunning) {
                stopAutoUpgrade("⏹ Đã dừng theo yêu cầu")
            } else {
                startAutoUpgrade()
            }
        }
        btnStartStop = startBtn

        val toggleBtn = makeLargeGridButton(
            textStr = "⚙️ Cài đặt ▾",
            bgHex = "#30363D",
            heightDp = 34,
            textSizeSp = 11.5f,
            marginEndDp = 0
        ) {
            val willShow = settingsContainer?.visibility != View.VISIBLE
            settingsContainer?.visibility = if (willShow) View.VISIBLE else View.GONE
            (it as Button).text = if (willShow) "⚙️ Thu gọn ▴" else "⚙️ Cài đặt ▾"
            (it as Button).background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(if (willShow) Color.parseColor("#1F6FEB") else Color.parseColor("#30363D"))
            }
        }
        btnToggleSettings = toggleBtn

        primaryRow.addView(startBtn)
        primaryRow.addView(toggleBtn)
        panel.addView(primaryRow)

        // Khối cài đặt chi tiết (MẶC ĐỊNH ẨN GỌN GÀNG! Chỉ mở ra khi bấm [⚙️ Cài đặt ▾])
        val cfgBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        settingsContainer = cfgBox

        // Hàng 0 trong khối cài đặt: Nút TEST ĐỌC / QUÉT MÀN HÌNH
        val testRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(3)
                bottomMargin = dp(5)
            }
        }
        val testBtn = makeLargeGridButton(
            textStr = "👁 TEST ĐỌC / QUÉT THỬ THẺ & PHÔI",
            bgHex = "#8957E5",
            heightDp = 33,
            textSizeSp = 11.5f,
            marginEndDp = 0
        ) {
            testSingleDetection()
        }
        testRow.addView(testBtn)
        cfgBox.addView(testRow)

        // Lưới cài đặt Hàng 1 (Mục tiêu dừng + Số lượng phôi)
        val gridRow1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(5)
            }
        }

        val targetBtn = makeLargeGridButton(
            textStr = "🎯 Đích dừng: +${config.targetLevel}",
            bgHex = "#1F6FEB",
            heightDp = 33,
            textSizeSp = 11.5f,
            marginEndDp = 6
        ) {
            val next = if (config.targetLevel >= 8) 2 else config.targetLevel + 1
            config.targetLevel = next
            (it as Button).text = "🎯 Đích dừng: +$next"
            updateStatus("Đã chọn dừng ngay khi thẻ lên: +$next")
        }
        btnTargetLevel = targetBtn

        val fodderCountBtn = makeLargeGridButton(
            textStr = config.getGaugeModeLabel(),
            bgHex = "#0969DA",
            heightDp = 33,
            textSizeSp = 11.5f,
            marginEndDp = 0
        ) {
            config.requireFullGauge = !config.requireFullGauge
            (it as Button).text = config.getGaugeModeLabel()
            val desc = if (config.requireFullGauge) "Bắt buộc Full 5 vạch xanh lá mới đập (An toàn tuyệt đối)"
            else "Đập tự do (Không bắt buộc Full 5 vạch)"
            updateStatus("Vạch đập: ${config.getGaugeModeLabel()}\n$desc")
        }
        btnFodderCount = fodderCountBtn

        gridRow1.addView(targetBtn)
        gridRow1.addView(fodderCountBtn)
        cfgBox.addView(gridRow1)

        // Lưới cài đặt Hàng 2 (Giới hạn Giá BP + Giới hạn OVR)
        val gridRow2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(5)
            }
        }

        val maxBpBtn = makeLargeGridButton(
            textStr = "💰 Giá phôi <= ${FodderSafetyScanner.formatBpShort(config.maxFodderBp)}",
            bgHex = "#9E6A03",
            heightDp = 33,
            textSizeSp = 11.5f,
            marginEndDp = 6
        ) {
            val presets = UpgradeConfig.BP_PRESETS
            val curIdx = presets.indexOfFirst { it == config.maxFodderBp }
            val nextBp = presets[(curIdx + 1) % presets.size]
            config.maxFodderBp = nextBp
            val label = FodderSafetyScanner.formatBpShort(nextBp)
            (it as Button).text = "💰 Giá phôi <= $label"
            updateStatus("Bảo vệ BP: Chỉ mua & lấy phôi có Giá <= $label BP")
        }
        btnMaxBp = maxBpBtn

        val ovrDeltaBtn = makeLargeGridButton(
            textStr = "🛡️ Phôi: ${config.getFodderOvrPresetLabel()}",
            bgHex = "#2EA043",
            heightDp = 33,
            textSizeSp = 11.5f,
            marginEndDp = 0
        ) {
            config.fodderOvrPresetIndex = (config.fodderOvrPresetIndex + 1) % UpgradeConfig.FODDER_STRATEGIES.size
            (it as Button).text = "🛡️ Phôi: ${config.getFodderOvrPresetLabel()}"
            val (minO, maxO) = config.getMinMaxOvrForTarget(lastDetectedCardOvr)
            updateStatus("Lọc OVR phôi: ${config.getFodderOvrPresetLabel()} ($minO..$maxO OVR)")
        }
        btnOvrDelta = ovrDeltaBtn

        gridRow2.addView(maxBpBtn)
        gridRow2.addView(ovrDeltaBtn)
        cfgBox.addView(gridRow2)

        // Hàng 3: Chế độ Tự Mua Phôi + Nút Mua Phôi Ngay (Test luồng mua)
        val buyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(5)
            }
        }

        val autoBuyBtn = makeLargeGridButton(
            textStr = "🛒 Tự mua: ${config.getAutoBuyShortLabel()}",
            bgHex = getAutoBuyButtonColor(config.autoBuyMode),
            heightDp = 33,
            textSizeSp = 11.5f,
            marginEndDp = 6
        ) {
            val nextMode = (config.autoBuyMode + 1) % 3
            config.autoBuyMode = nextMode
            val btn = it as Button
            btn.text = "🛒 Tự mua: ${config.getAutoBuyShortLabel()}"
            btn.background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor(getAutoBuyButtonColor(nextMode)))
            }
            val desc = when (nextMode) {
                UpgradeConfig.AUTO_BUY_WHEN_SHORT -> "Ưu tiên lấy phôi trong kho, thiếu mới tự Mua số lượng lớn"
                UpgradeConfig.AUTO_BUY_ALWAYS -> "Mỗi lần đập sẽ vào Mua số lượng lớn mua phôi mới luôn"
                else -> "Tắt tự mua (Chỉ dùng phôi đang có sẵn trong kho)"
            }
            updateStatus("🛒 Chế độ tự mua phôi: ${config.getAutoBuyShortLabel()}\n$desc")
        }
        btnAutoBuy = autoBuyBtn

        val testBuyNowBtn = makeLargeGridButton(
            textStr = "⚡ MUA BÙ PHÔI THIẾU",
            bgHex = "#D29922",
            heightDp = 33,
            textSizeSp = 11.5f,
            marginEndDp = 0
        ) {
            testSingleAutoBuy()
        }

        buyRow.addView(autoBuyBtn)
        buyRow.addView(testBuyNowBtn)
        cfgBox.addView(buyRow)

        // Hàng công cụ phụ: Chỉnh Vị Trí Tâm & Học Mẫu Số (+1..+8)
        val toolRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val posBtn = makeLargeGridButton(
            textStr = "📐 Chỉnh Vị Trí Tâm",
            bgHex = "#484F58",
            heightDp = 30,
            textSizeSp = 11f,
            marginEndDp = 6
        ) {
            val showing = calibrationOverlay.toggle()
            (it as Button).text = if (showing) "✅ Lưu Vị Trí" else "📐 Chỉnh Vị Trí Tâm"
            updateStatus(
                if (showing) "Kéo khung ROI hoặc các tâm tròn nếu muốn tinh chỉnh"
                else "Đã khóa và lưu vị trí tâm ngắm!"
            )
        }
        btnToggleMarkers = posBtn

        val learnBtn = makeLargeGridButton(
            textStr = "📸 Học Mẫu +1..+8",
            bgHex = "#B08800",
            heightDp = 30,
            textSizeSp = 11f,
            marginEndDp = 0
        ) {
            val picker = templatePickerRow ?: return@makeLargeGridButton
            picker.visibility = if (picker.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            if (picker.visibility == View.VISIBLE) {
                updateStatus("Bấm chọn đúng cấp thẻ đang hiện trên màn hình để lưu mẫu:")
            }
        }

        toolRow.addView(posBtn)
        toolRow.addView(learnBtn)
        cfgBox.addView(toolRow)

        // Dải nút chọn cấp thẻ (+1 .. +8)
        val scrollPicker = HorizontalScrollView(this).apply {
            visibility = View.GONE
            setPadding(0, dp(8), 0, 0)
        }
        val pickerLinear = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        for (lvl in 1..8) {
            val lvlBtn = Button(this).apply {
                text = "+$lvl"
                textSize = 13.5f
                isAllCaps = false
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(Color.WHITE)
                minWidth = dp(50)
                minimumWidth = dp(50)
                minHeight = dp(42)
                minimumHeight = dp(42)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    dp(42)
                ).apply {
                    marginEnd = dp(8)
                }
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(Color.parseColor("#30363D"))
                    setStroke(dp(1), Color.parseColor("#58A6FF"))
                }
                setOnClickListener {
                    captureAndSaveTemplateForLevel(lvl)
                    scrollPicker.visibility = View.GONE
                }
            }
            pickerLinear.addView(lvlBtn)
        }
        scrollPicker.addView(pickerLinear)
        templatePickerRow = scrollPicker
        cfgBox.addView(scrollPicker)

        panel.addView(cfgBox)

        rootWrapper.addView(panel)
        rootWrapper.addView(bubble)

        runCatching {
            windowManager.addView(rootWrapper, params)
            floatingRoot = rootWrapper
        }
    }

    private fun getAutoBuyButtonColor(mode: Int): String {
        return when (mode) {
            UpgradeConfig.AUTO_BUY_WHEN_SHORT -> "#1F6FEB"
            UpgradeConfig.AUTO_BUY_ALWAYS -> "#8957E5"
            else -> "#484F58"
        }
    }

    private fun setPanelCollapsed(
        collapse: Boolean,
        params: WindowManager.LayoutParams,
        rootWrapper: View,
        expandedWidth: Int
    ) {
        isCollapsed = collapse
        if (collapse) {
            expandedPanel?.visibility = View.GONE
            collapsedBubble?.visibility = View.VISIBLE
            params.width = dp(62)
            params.height = dp(62)
            params.x = 0
        } else {
            collapsedBubble?.visibility = View.GONE
            expandedPanel?.visibility = View.VISIBLE
            val (screenW, _) = getScreenSize()
            params.width = expandedWidth
            params.height = WindowManager.LayoutParams.WRAP_CONTENT
            params.x = ((screenW - expandedWidth) / 2).coerceAtLeast(0)
        }
        runCatching { windowManager.updateViewLayout(rootWrapper, params) }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragListener(
        handleView: View,
        params: WindowManager.LayoutParams,
        rootWrapper: View,
        onTap: (() -> Unit)?
    ) {
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false

        handleView.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - downRawX).roundToInt()
                    val dy = (ev.rawY - downRawY).roundToInt()
                    if (abs(dx) > dp(6) || abs(dy) > dp(6)) {
                        moved = true
                    }
                    params.x = (startX + dx).coerceAtLeast(0)
                    params.y = (startY + dy).coerceAtLeast(0)
                    runCatching { windowManager.updateViewLayout(rootWrapper, params) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved && onTap != null) {
                        onTap()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun makeLargeGridButton(
        textStr: String,
        bgHex: String,
        heightDp: Int,
        textSizeSp: Float,
        marginEndDp: Int,
        onClick: (View) -> Unit
    ): Button {
        return Button(this).apply {
            text = textStr
            textSize = textSizeSp
            isAllCaps = false
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            minHeight = 0
            minimumHeight = 0
            includeFontPadding = false
            setPadding(dp(4), dp(2), dp(4), dp(2))
            layoutParams = LinearLayout.LayoutParams(
                0,
                dp(heightDp),
                1f
            ).apply {
                if (marginEndDp > 0) {
                    marginEnd = dp(marginEndDp)
                }
            }
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor(bgHex))
            }
            setOnClickListener(onClick)
        }
    }

    private suspend fun detectCurrentCardLevelSmart(
        screenBitmap: Bitmap,
        screenW: Int,
        screenH: Int,
        roiRect: android.graphics.Rect
    ): DetectionResult {
        val hasPreSlotted = fodderScanner.hasPreSlottedFodder(screenBitmap)
        if (hasPreSlotted) {
            val shiftPx = (0.0472f * screenW).roundToInt()
            val shiftedRect = android.graphics.Rect(
                (roiRect.left - shiftPx).coerceAtLeast(0),
                roiRect.top,
                (roiRect.right - shiftPx).coerceAtLeast(10),
                roiRect.bottom
            )
            val res = detector.detectCardLevel(screenBitmap, shiftedRect)
            if (res.level != null) {
                val actualLevel = (res.level - 1).coerceAtLeast(1)
                return DetectionResult(
                    level = actualLevel,
                    confidence = res.confidence,
                    method = "Slotted(+${res.level}-1=>+$actualLevel)",
                    croppedBitmap = res.croppedBitmap
                )
            }
        }
        return detector.detectCardLevel(screenBitmap, roiRect)
    }

    private fun testSingleDetection() {
        serviceScope.launch {
            updateStatus("🔍 Đang chụp màn hình và kiểm tra...")
            val shot = takeScreenBitmapSafely()
            if (shot == null) {
                updateStatus("❌ Không chụp được màn hình (Thử lại sau 1s)")
                return@launch
            }
            val (w, h) = getScreenSize()
            val roiRect = config.getRoiPixelRect(w, h)
            val res = detectCurrentCardLevelSmart(shot, w, h, roiRect)
            res.croppedBitmap?.let { roiPreviewImage?.setImageBitmap(it) }

            val detectedOvr = fodderScanner.detectTargetCardOvr(shot)
            if (detectedOvr != null) {
                lastDetectedCardOvr = detectedOvr
            }

            val isFullGreen = fodderScanner.isUpgradeGaugeFullGreen(shot)
            val filledBars = fodderScanner.countFilledGaugeBars(shot)
            val gaugeStr = if (isFullGreen) "🟢 FULL 5 VẠCH XANH LÁ" else "📊 Vạch: $filledBars/5"

            if (res.level != null) {
                val (minO, maxO) = config.getMinMaxOvrForTarget(lastDetectedCardOvr)
                val bpLim = FodderSafetyScanner.formatBpShort(config.maxFodderBp)
                updateStatus(
                    "✅ Thẻ +${res.level} | OVR $lastDetectedCardOvr | $gaugeStr\n" +
                        "🛡️ Phôi [+1] OVR $minO..$maxO & Giá <= $bpLim"
                )
            } else {
                val (minO, maxO) = config.getMinMaxOvrForTarget(lastDetectedCardOvr)
                val report = fodderScanner.scanVisibleFodderRows(
                    fullScreenBitmap = shot,
                    minAllowedOvr = minO,
                    maxAllowedOvr = maxO,
                    maxBpAllowed = config.maxFodderBp
                )
                if (report.safeRows.isNotEmpty() || report.rejectedSummary.startsWith("Đã né")) {
                    val foundStr = report.safeRows.joinToString(", ") { "${it.ovr}(${it.priceText})" }
                    updateStatus(
                        "✅ Có ${report.safeRows.size} phôi hợp lệ: $foundStr\n" +
                            "🛡️ ${report.rejectedSummary}"
                    )
                } else {
                    updateStatus("⚠️ Chưa rõ số cấp thẻ. $gaugeStr")
                }
            }
        }
    }

    /**
     * Nút test nhanh luồng tự mua số phôi còn thiếu (Mua số lượng lớn) ngay trên màn hình hiện tại.
     */
    private fun testSingleAutoBuy() {
        if (isRunning) return
        serviceScope.launch {
            val (w, h) = getScreenSize()
            val shot = takeScreenBitmapSafely()
            if (shot != null) {
                val roiRect = config.getRoiPixelRect(w, h)
                val lvlRes = detectCurrentCardLevelSmart(shot, w, h, roiRect)
                fodderScanner.detectTargetCardOvr(shot)?.let { lastDetectedCardOvr = it }
                if (lvlRes.level != null && !fodderScanner.isFodderSheetOpen(shot)) {
                    performHumanTap(config.getOpenFodderSlotPoint(w, h))
                    delay(1100L)
                }
            }

            // Tính số ô phôi còn trống (từ 1 đến 5 ô)
            val currentShot = takeScreenBitmapSafely() ?: shot
            val emptySlots = if (currentShot != null) fodderScanner.countEmptyFodderSlots(currentShot) else 1
            val buyCount = emptySlots.coerceIn(1, 5)

            val (newMinO, newMaxO) = config.getMinMaxOvrForTarget(lastDetectedCardOvr)
            updateStatus("🛒 Đang test tự mua $buyCount phôi (thiếu $emptySlots ô) OVR $newMinO..$newMaxO (Giá <= ${FodderSafetyScanner.formatBpShort(config.maxFodderBp)})...")

            val bought = performBulkBuyFodder(
                screenW = w,
                screenH = h,
                buyCount = buyCount,
                minOvr = newMinO,
                maxOvr = newMaxO
            )
            if (bought) {
                updateStatus("✅ Đã tự mua $buyCount phôi OVR $newMinO..$newMaxO thành công và quay lại Tab 1!")
            }
        }
    }

    private fun captureAndSaveTemplateForLevel(level: Int) {
        serviceScope.launch {
            val shot = takeScreenBitmapSafely()
            if (shot == null) {
                updateStatus("❌ Lỗi chụp màn hình khi lưu mẫu +$level")
                return@launch
            }
            val (w, h) = getScreenSize()
            val roiRect = config.getRoiPixelRect(w, h)
            val cropped = detector.cropRoiOnly(shot, roiRect)
            if (cropped == null) {
                updateStatus("❌ Khung ROI không hợp lệ")
                return@launch
            }
            roiPreviewImage?.setImageBitmap(cropped)
            val ok = config.saveTemplateBitmap(level, cropped)
            val savedList = config.getSavedTemplateLevels().joinToString(", ") { "+$it" }
            if (ok) {
                updateStatus("💾 Đã lưu mẫu +$level! (Đã có: $savedList)")
            } else {
                updateStatus("❌ Không thể lưu mẫu +$level")
            }
        }
    }

    private fun startAutoUpgrade() {
        if (isRunning) return
        if (calibrationOverlay.isVisible()) {
            calibrationOverlay.hide()
            btnToggleMarkers?.text = "📐 Chỉnh Vị Trí Tâm"
        }

        isRunning = true
        settingsContainer?.visibility = View.GONE
        btnToggleSettings?.text = "⚙️ Cài đặt ▾"
        btnToggleSettings?.background = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(Color.parseColor("#30363D"))
        }
        btnStartStop?.text = "⏹ DỪNG LẠI"
        btnStartStop?.background = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(Color.parseColor("#DA3633"))
        }

        autoJob = serviceScope.launch {
            var unknownStreak = 0
            var upgradeAttempts = 0

            while (isActive && isRunning) {
                val target = config.targetLevel
                updateStatus("🔍 Đang đọc Cấp thẻ & OVR... (Đích: +$target)")

                val screenBitmap = takeScreenBitmapSafely()
                if (screenBitmap == null) {
                    delay(700L)
                    continue
                }

                val (screenW, screenH) = getScreenSize()
                val roiRect = config.getRoiPixelRect(screenW, screenH)
                val detection = detectCurrentCardLevelSmart(screenBitmap, screenW, screenH, roiRect)
                detection.croppedBitmap?.let { roiPreviewImage?.setImageBitmap(it) }

                fodderScanner.detectTargetCardOvr(screenBitmap)?.let {
                    lastDetectedCardOvr = it
                }

                val currentLevel = detection.level
                if (currentLevel == null) {
                    unknownStreak++
                    if (upgradeAttempts == 0 && fodderScanner.isGreenButtonAt(screenBitmap, 0.639f, 0.971f)) {
                        updateStatus("🔽 Đang đóng bảng phôi để đọc Cấp thẻ mục tiêu...")
                        performHumanTap(PointF(0.934f * screenW, 0.364f * screenH))
                        delay(1000L)
                        continue
                    }
                    if (upgradeAttempts > 0) {
                        updateStatus("⏳ Đang bỏ qua màn hình kết quả đập thẻ ($unknownStreak/4)...")
                        performHumanTap(config.getBottomActionButtonPoint(screenW, screenH))
                        delay(1100L)
                        if (config.safetyStopOnUnknown && unknownStreak >= 4) {
                            notifyGoalOrAlert(isGoal = false)
                            stopAutoUpgrade("⚠️ Dừng an toàn: Không thấy ô Cấp thẻ sau 4 lần kiểm tra!")
                            break
                        }
                        continue
                    }
                    updateStatus("⏳ Đang đợi màn hình Cấp thẻ ($unknownStreak/3)...")
                    if (config.safetyStopOnUnknown && unknownStreak >= 3) {
                        notifyGoalOrAlert(isGoal = false)
                        stopAutoUpgrade("⚠️ Dừng an toàn: Không thấy ô Cấp thẻ sau 3 lần kiểm tra!")
                        break
                    }
                    delay(1000L)
                    continue
                }

                unknownStreak = 0

                if (currentLevel >= target) {
                    notifyGoalOrAlert(isGoal = true)
                    stopAutoUpgrade("🎉 ĐÃ ĐẠT +$currentLevel (Mục tiêu +$target)! Đã dừng an toàn.")
                    break
                }

                upgradeAttempts++
                val bpLimitStr = FodderSafetyScanner.formatBpShort(config.maxFodderBp)
                val buyMode = config.autoBuyMode
                val (minFodderOvr, maxFodderOvr) = config.getMinMaxOvrForTarget(lastDetectedCardOvr)

                // Kiểm tra xem trên màn hình chính đã có sẵn phôi đạt FULL 5 VẠCH XANH LÁ chưa (như T. Howard 114 trong ảnh)
                val isAlreadyFullGreen = fodderScanner.isUpgradeGaugeFullGreen(screenBitmap)
                if (isAlreadyFullGreen) {
                    updateStatus("🟢 Đã có phôi FULL 5 VẠCH XANH LÁ (Thẻ +$currentLevel) -> Bấm Nâng Cấp ngay!")
                } else {
                    var isGaugeReady = false
                    val maxPasses = if (config.requireFullGauge) 3 else 1

                    for (pass in 1..maxPasses) {
                        if (!isRunning) break
                        val passShot = if (pass == 1) screenBitmap else (takeScreenBitmapSafely() ?: screenBitmap)

                        // Đếm số lượng ô phôi còn trống (từ 0..5)
                        val emptySlots = fodderScanner.countEmptyFodderSlots(passShot)
                        val filledSlots = (5 - emptySlots).coerceIn(0, 5)
                        val targetCards = if (config.requireFullGauge) 5 else config.fodderCountPerUpgrade
                        val neededCards = (targetCards - filledSlots).coerceIn(0, 5)

                        // Nếu chưa mở bảng chọn phôi (Bottom sheet đóng), mở bảng bằng cách chạm vào ô phôi còn trống
                        if (!fodderScanner.isFodderSheetOpen(passShot)) {
                            val slotXs = floatArrayOf(0.184f, 0.342f, 0.500f, 0.658f, 0.816f)
                            val emptySlotIdx = filledSlots.coerceIn(0, 4)
                            val openSlotPt = PointF(slotXs[emptySlotIdx] * screenW, 0.678f * screenH)

                            updateStatus("⚡ Thẻ +$currentLevel (OVR $lastDetectedCardOvr) -> Mở bảng phôi (Thiếu $emptySlots ô, Lượt $pass/$maxPasses)")
                            performHumanTap(openSlotPt)
                            delay(randomJitterDelay(1150L))
                            if (!isRunning) break
                        }

                        if (neededCards > 0) {
                            if (buyMode == UpgradeConfig.AUTO_BUY_ALWAYS) {
                                val boughtOk = performBulkBuyFodder(
                                    screenW = screenW,
                                    screenH = screenH,
                                    buyCount = neededCards,
                                    minOvr = minFodderOvr,
                                    maxOvr = maxFodderOvr
                                )
                                if (!isRunning) break
                                if (!boughtOk) {
                                    notifyGoalOrAlert(isGoal = false)
                                    stopAutoUpgrade("🛑 Dừng an toàn: Không mua được phôi OVR $minFodderOvr..$maxFodderOvr với Giá <= $bpLimitStr!")
                                    break
                                }
                            }

                            val initialMaxScrolls = if (buyMode == UpgradeConfig.AUTO_BUY_WHEN_SHORT) 2 else 5
                            var selectedCount = selectSafeFodderInOwnedTab(
                                screenW = screenW,
                                screenH = screenH,
                                neededFodder = neededCards,
                                minAllowedOvr = minFodderOvr,
                                maxAllowedOvr = maxFodderOvr,
                                maxScrolls = initialMaxScrolls
                            )
                            if (!isRunning) break

                            if (selectedCount < neededCards && buyMode == UpgradeConfig.AUTO_BUY_WHEN_SHORT) {
                                val missingCount = (neededCards - selectedCount).coerceIn(1, 5)
                                updateStatus("🛒 Kho thiếu $missingCount phôi OVR $minFodderOvr..$maxFodderOvr -> Mua số lượng lớn...")
                                val boughtOk = performBulkBuyFodder(
                                    screenW = screenW,
                                    screenH = screenH,
                                    buyCount = missingCount,
                                    minOvr = minFodderOvr,
                                    maxOvr = maxFodderOvr
                                )
                                if (!isRunning) break
                                if (boughtOk) {
                                    // Khi mua xong, hàm performBulkBuyFodder đã tự bấm quay về Tab 1
                                    val newlySelected = selectSafeFodderInOwnedTab(
                                        screenW = screenW,
                                        screenH = screenH,
                                        neededFodder = missingCount,
                                        minAllowedOvr = minFodderOvr,
                                        maxAllowedOvr = maxFodderOvr,
                                        maxScrolls = 4
                                    )
                                    selectedCount += newlySelected
                                }
                            }

                            if (!isRunning) break

                            if (selectedCount == 0 && filledSlots == 0) {
                                notifyGoalOrAlert(isGoal = false)
                                stopAutoUpgrade(
                                    "🛑 DỪNG AN TOÀN: Không có phôi [+1] OVR $minFodderOvr..$maxFodderOvr & Giá <= $bpLimitStr!"
                                )
                                break
                            }
                        }

                        val bottomBtnPt = config.getBottomActionButtonPoint(screenW, screenH)
                        updateStatus("✅ Đã chọn phôi an toàn -> Bấm Xác nhận")
                        delay(randomJitterDelay(450L))
                        performHumanTap(bottomBtnPt)
                        delay(randomJitterDelay(config.stepDelayMs + 250L))
                        if (!isRunning) break

                        val checkGaugeShot = takeScreenBitmapSafely()
                        if (checkGaugeShot != null) {
                            val fullGreen = fodderScanner.isUpgradeGaugeFullGreen(checkGaugeShot)
                            val filledBars = fodderScanner.countFilledGaugeBars(checkGaugeShot)
                            if (fullGreen) {
                                updateStatus("🟢 ĐÃ ĐẠT FULL 5 VẠCH XANH LÁ (100%)!")
                                isGaugeReady = true
                                break
                            } else {
                                updateStatus("📊 Hiện tại: $filledBars/5 vạch (Chưa Full xanh lá)...")
                                if (!config.requireFullGauge) {
                                    isGaugeReady = true
                                    break
                                }
                            }
                        }
                    }

                    if (!isRunning) break

                    if (config.requireFullGauge && !isGaugeReady) {
                        notifyGoalOrAlert(isGoal = false)
                        stopAutoUpgrade("🛑 Dừng an toàn: Chưa đạt Full 5 vạch xanh lá! Không mạo hiểm đập thẻ.")
                        break
                    }
                }

                val bottomBtnPt = config.getBottomActionButtonPoint(screenW, screenH)
                updateStatus("🔨 Lần đập #$upgradeAttempts: Bấm Nâng Cấp (Thẻ +$currentLevel - Full vạch)")
                performHumanTap(bottomBtnPt)
                delay(randomJitterDelay(config.stepDelayMs))
                if (!isRunning) break

                val popupConfirmPt = config.getPopupConfirmPoint(screenW, screenH)
                updateStatus("⏩ Đồng ý & Bỏ qua hiệu ứng...")
                performHumanTap(popupConfirmPt)
                delay(randomJitterDelay(1300L))
                if (!isRunning) break

                performHumanTap(popupConfirmPt)
                delay(randomJitterDelay(1200L))
                if (!isRunning) break

                performHumanTap(bottomBtnPt)
                delay(randomJitterDelay(config.postUpgradeWaitMs))
            }
        }
    }

    /**
     * Quét và tích chọn tối đa [neededFodder] thẻ phôi an toàn trong tab "Cầu thủ đang sở hữu".
     */
    private suspend fun selectSafeFodderInOwnedTab(
        screenW: Int,
        screenH: Int,
        neededFodder: Int,
        minAllowedOvr: Int,
        maxAllowedOvr: Int,
        maxScrolls: Int
    ): Int {
        var selectedCount = 0
        var scrollAttempt = 0
        var switchedToOvrAsc = false

        while (isRunning && selectedCount < neededFodder && scrollAttempt <= maxScrolls) {
            val listShot = takeScreenBitmapSafely()
            if (listShot == null) {
                delay(600L)
                continue
            }

            val scanReport = fodderScanner.scanVisibleFodderRows(
                fullScreenBitmap = listShot,
                minAllowedOvr = minAllowedOvr,
                maxAllowedOvr = maxAllowedOvr,
                maxBpAllowed = config.maxFodderBp
            )

            if (scanReport.safeRows.isNotEmpty()) {
                for (row in scanReport.safeRows) {
                    if (!isRunning || selectedCount >= neededFodder) break
                    selectedCount++
                    updateStatus(
                        "🛡️ Chọn phôi $selectedCount/$neededFodder: OVR ${row.ovr} (${row.priceText})\n" +
                            scanReport.rejectedSummary
                    )
                    performHumanTap(row.checkboxPoint)
                    delay(randomJitterDelay(360L))
                }
            }

            if (selectedCount >= neededFodder) break

            if (scanReport.isDescendingOrder && !switchedToOvrAsc) {
                switchedToOvrAsc = true
                updateStatus("🔄 Đang chuyển sắp xếp sang OVR ▲ để hiện phôi...")
                val ovrSortPt = PointF(0.320f * screenW, 0.453f * screenH)
                performHumanTap(ovrSortPt)
                delay(480L)
                performHumanTap(ovrSortPt)
                delay(850L)
                continue
            }

            val minVis = scanReport.minVisibleOvr
            val maxVis = scanReport.maxVisibleOvr
            if (minVis != null && minVis > maxAllowedOvr) {
                scrollAttempt++
                if (scrollAttempt <= maxScrolls) {
                    updateStatus("🔼 Danh sách đang ở OVR $minVis -> Cuộn lên tìm phôi...")
                    performFodderListScrollUp(screenW, screenH)
                    delay(randomJitterDelay(880L))
                }
                continue
            }

            if (maxVis != null && maxVis > maxAllowedOvr) {
                break
            }

            scrollAttempt++
            if (scrollAttempt <= maxScrolls) {
                updateStatus("🔎 Đã chọn $selectedCount/$neededFodder phôi. Cuộn tìm phôi ($scrollAttempt/$maxScrolls)...")
                performFodderListScrollDown(screenW, screenH)
                delay(randomJitterDelay(920L))
            }
        }
        return selectedCount
    }

    /**
     * Thực hiện luồng tự động mua phôi tại tab "Mua số lượng lớn":
     * 1. Bấm sang tab "Mua số lượng lớn" (0.792, 0.405)
     * 2. Chỉnh OVR mục tiêu (ví dụ 113 ~ 115) nếu chưa khớp
     * 3. Kiểm tra ô "Giá tối đa mỗi mục" (0.639, 0.688)
     * 4. Chỉnh "Số lượng" (1..5)
     * 5. Bấm "Mua số lượng lớn" -> Xác nhận mua -> Đóng bảng kết quả
     */
    private suspend fun performBulkBuyFodder(
        screenW: Int,
        screenH: Int,
        buyCount: Int,
        minOvr: Int,
        maxOvr: Int
    ): Boolean {
        val desiredBp = config.maxFodderBp
        val bpStr = FodderSafetyScanner.formatBpShort(desiredBp)
        val clampedCount = buyCount.coerceIn(1, 5)
        val targetMin = minOvr.coerceIn(50, 135)
        val targetMax = maxOvr.coerceIn(targetMin, 140)

        // 1. Chuyển sang Tab 3: Mua số lượng lớn
        updateStatus("🛒 Mở tab Mua số lượng lớn ($clampedCount phôi OVR $targetMin..$targetMax <= $bpStr)...")
        performHumanTap(PointF(0.792f * screenW, 0.405f * screenH))
        delay(randomJitterDelay(1150L))

        // 2. Đặt OVR mục tiêu (ví dụ 113 ~ 115)
        val tabShot = takeScreenBitmapSafely()
        val curOvr = tabShot?.let { fodderScanner.scanBulkBuyCurrentOvrRange(it) }

        if (curOvr == null || curOvr.first != targetMin || curOvr.second != targetMax) {
            updateStatus("⌨️ Đặt OVR mua: $targetMin ~ $targetMax...")
            if (curOvr != null && targetMin < curOvr.first) {
                inputNumberIntoGameField(
                    fieldTapPt = PointF(0.660f * screenW, 0.526f * screenH),
                    textToEnter = targetMin.toString(),
                    screenW = screenW,
                    screenH = screenH
                )
                inputNumberIntoGameField(
                    fieldTapPt = PointF(0.875f * screenW, 0.526f * screenH),
                    textToEnter = targetMax.toString(),
                    screenW = screenW,
                    screenH = screenH
                )
            } else {
                // Nhập Max OVR trước để không bị game chặn giới hạn trên khi tăng OVR từ 106 lên 114
                inputNumberIntoGameField(
                    fieldTapPt = PointF(0.875f * screenW, 0.526f * screenH),
                    textToEnter = targetMax.toString(),
                    screenW = screenW,
                    screenH = screenH
                )
                inputNumberIntoGameField(
                    fieldTapPt = PointF(0.660f * screenW, 0.526f * screenH),
                    textToEnter = targetMin.toString(),
                    screenW = screenW,
                    screenH = screenH
                )
            }
        }

        // 3. Kiểm tra và nhập Giá tối đa mỗi mục
        val priceShot = takeScreenBitmapSafely()
        val currentPrice = priceShot?.let { fodderScanner.scanBulkBuyCurrentPrice(it) }

        if (currentPrice == null || abs(currentPrice - desiredBp) >= 10_000L) {
            updateStatus("⌨️ Nhập Giá tối đa mỗi phôi: $bpStr BP...")
            val unit10kStr = (desiredBp / 10_000L).coerceAtLeast(1L).toString()
            inputNumberIntoGameField(
                fieldTapPt = PointF(0.639f * screenW, 0.688f * screenH),
                textToEnter = unit10kStr,
                screenW = screenW,
                screenH = screenH
            )
        }

        // 4. Đặt Số lượng cần mua (1..5)
        val decPt = PointF(0.562f * screenW, 0.761f * screenH)
        val incPt = PointF(0.889f * screenW, 0.761f * screenH)
        // Luôn reset về 1 bằng cách bấm nút Giảm 4 lần
        repeat(4) {
            performHumanTap(decPt)
            delay(130L)
        }
        // Tăng lên số lượng cần mua
        if (clampedCount > 1) {
            repeat(clampedCount - 1) {
                performHumanTap(incPt)
                delay(160L)
            }
        }
        delay(400L)

        // 5. Kiểm tra nút xanh "Mua số lượng lớn" (0.680, 0.968)
        // Nếu nút chưa sáng xanh (thị trường yêu cầu làm mới), bấm [🔄 Tìm kiếm lại] tại (0.180, 0.968)
        var buyCheckShot = takeScreenBitmapSafely()
        if (buyCheckShot != null && !fodderScanner.isGreenButtonAt(buyCheckShot, 0.680f, 0.968f)) {
            updateStatus("🔄 Bấm Tìm kiếm lại để cập nhật giá TTCN...")
            performHumanTap(PointF(0.180f * screenW, 0.968f * screenH))
            delay(950L)
        }

        updateStatus("🛒 Bấm Mua số lượng lớn ($clampedCount phôi OVR $targetMin..$targetMax <= $bpStr)...")
        performHumanTap(PointF(0.680f * screenW, 0.968f * screenH))
        delay(randomJitterDelay(1100L))

        var popupShot = takeScreenBitmapSafely()
        var isConfirmPopup = popupShot != null && fodderScanner.isGreenButtonAt(popupShot, 0.736f, 0.726f)
        val isFailedPopup = popupShot != null && !isConfirmPopup && fodderScanner.isGreenButtonAt(popupShot, 0.500f, 0.625f)

        if (isFailedPopup) {
            performHumanTap(PointF(0.500f * screenW, 0.625f * screenH))
            delay(850L)

            val fallbackMin = (targetMin - 2).coerceAtLeast(90)
            if (fallbackMin < targetMin) {
                updateStatus("🔎 Mở rộng OVR mua từ $fallbackMin ~ $targetMax...")
                inputNumberIntoGameField(
                    fieldTapPt = PointF(0.660f * screenW, 0.526f * screenH),
                    textToEnter = fallbackMin.toString(),
                    screenW = screenW,
                    screenH = screenH
                )
                val fbCheckShot = takeScreenBitmapSafely()
                if (fbCheckShot != null && !fodderScanner.isGreenButtonAt(fbCheckShot, 0.680f, 0.968f)) {
                    performHumanTap(PointF(0.180f * screenW, 0.968f * screenH))
                    delay(950L)
                }
                performHumanTap(PointF(0.680f * screenW, 0.968f * screenH))
                delay(randomJitterDelay(1100L))
                popupShot = takeScreenBitmapSafely()
                isConfirmPopup = popupShot != null && fodderScanner.isGreenButtonAt(popupShot, 0.736f, 0.726f)
                if (!isConfirmPopup && popupShot != null && fodderScanner.isGreenButtonAt(popupShot, 0.500f, 0.625f)) {
                    performHumanTap(PointF(0.500f * screenW, 0.625f * screenH))
                    delay(750L)
                    updateStatus("⚠️ Không có cầu thủ phôi OVR $fallbackMin..$targetMax nào với giá <= $bpStr!")
                    performHumanTap(PointF(0.180f * screenW, 0.405f * screenH))
                    delay(900L)
                    return false
                }
            } else {
                updateStatus("⚠️ Không có cầu thủ phôi nào trên TTCN với giá <= $bpStr!")
                performHumanTap(PointF(0.180f * screenW, 0.405f * screenH))
                delay(900L)
                return false
            }
        }

        // 6. Bấm nút xanh "Xác nhận" trên bảng XÁC NHẬN MUA SỐ LƯỢNG LỚN (0.736, 0.726)
        updateStatus("✅ Xác nhận mua số lượng lớn...")
        performHumanTap(PointF(0.736f * screenW, 0.726f * screenH))

        // 7. Chờ máy chủ xử lý và hiện bảng KẾT QUẢ MUA SỐ LƯỢNG LỚN -> Bấm nút xanh "Xác nhận" (0.500, 0.886)
        updateStatus("⏳ Đang đợi kết quả mua phôi từ máy chủ...")
        var dismissedResult = false
        for (poll in 1..7) {
            delay(700L)
            val resShot = takeScreenBitmapSafely()
            if (resShot != null && fodderScanner.isGreenButtonAt(resShot, 0.500f, 0.886f)) {
                updateStatus("🎉 Mua phôi thành công! Đang đóng bảng kết quả...")
                performHumanTap(PointF(0.500f * screenW, 0.886f * screenH))
                dismissedResult = true
                delay(1000L)
                break
            }
        }

        if (!dismissedResult) {
            performHumanTap(PointF(0.500f * screenW, 0.886f * screenH))
            delay(950L)
        }

        // 8. Chuyển quay lại Tab 1: Cầu thủ đang sở hữu (0.180, 0.405)
        updateStatus("↩️ Trở lại Tab 1: Cầu thủ đang sở hữu...")
        performHumanTap(PointF(0.180f * screenW, 0.405f * screenH))
        delay(1000L)

        return true
    }

    /**
     * Chạm mở ô nhập số của FC Online M và truyền thẳng chuỗi số vào android.widget.EditText
     * qua AccessibilityNodeInfo.ACTION_SET_TEXT (không phụ thuộc bàn phím Samsung/Gboard trên Android 15),
     * sau đó bấm nút OK.
     */
    private suspend fun inputNumberIntoGameField(
        fieldTapPt: PointF,
        textToEnter: String,
        screenW: Int,
        screenH: Int
    ): Boolean {
        performHumanTap(fieldTapPt)
        delay(800L)

        for (waitAttempt in 1..4) {
            val roots = mutableListOf<AccessibilityNodeInfo>()
            runCatching {
                rootInActiveWindow?.let { roots.add(it) }
                windows?.forEach { win ->
                    win.root?.let { r -> if (!roots.contains(r)) roots.add(r) }
                }
            }

            var editNode: AccessibilityNodeInfo? = null
            var okBtnNode: AccessibilityNodeInfo? = null
            for (root in roots) {
                if (editNode == null) editNode = findNodeByClass(root, "android.widget.EditText")
                if (okBtnNode == null) okBtnNode = findButtonWithText(root, "OK")
            }

            if (editNode != null) {
                val args = Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        textToEnter
                    )
                }
                val setOk = editNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                delay(280L)

                val clickedOk = okBtnNode?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                if (!clickedOk) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    delay(350L)
                    performHumanTap(PointF(0.872f * screenW, 0.551f * screenH))
                } else {
                    delay(250L)
                    val stillOpen = runCatching {
                        rootInActiveWindow?.let { findNodeByClass(it, "android.widget.EditText") != null } ?: false
                    }.getOrDefault(false)
                    if (stillOpen) {
                        performGlobalAction(GLOBAL_ACTION_BACK)
                        delay(250L)
                        performHumanTap(PointF(0.872f * screenW, 0.551f * screenH))
                    }
                }
                delay(800L)
                return setOk
            }
            delay(300L)
        }

        performHumanTap(PointF(0.872f * screenW, 0.551f * screenH))
        delay(800L)
        return false
    }

    private fun findNodeByClass(node: AccessibilityNodeInfo?, targetClass: String): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.className?.toString() == targetClass) return node
        for (i in 0 until node.childCount) {
            val found = findNodeByClass(node.getChild(i), targetClass)
            if (found != null) return found
        }
        return null
    }

    private fun findButtonWithText(node: AccessibilityNodeInfo?, targetText: String): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.className?.toString() == "android.widget.Button" &&
            node.text?.toString()?.equals(targetText, ignoreCase = true) == true
        ) {
            return node
        }
        for (i in 0 until node.childCount) {
            val found = findButtonWithText(node.getChild(i), targetText)
            if (found != null) return found
        }
        return null
    }

    fun stopAutoUpgrade(reason: String) {
        isRunning = false
        autoJob?.cancel()
        autoJob = null
        btnStartStop?.text = "▶ CHẠY TỰ ĐỘNG"
        btnStartStop?.background = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(Color.parseColor("#238636"))
        }
        updateStatus(reason)
    }

    @SuppressLint("SetTextI18n")
    fun refreshUiFromConfig() {
        btnTargetLevel?.text = "🎯 Đích dừng: +${config.targetLevel}"
        btnFodderCount?.text = config.getGaugeModeLabel()
        btnMaxBp?.text = "💰 Giá phôi <= ${FodderSafetyScanner.formatBpShort(config.maxFodderBp)}"
        btnOvrDelta?.text = "🛡️ Phôi: ${config.getFodderOvrPresetLabel()}"
        btnAutoBuy?.text = "🛒 Tự mua: ${config.getAutoBuyShortLabel()}"
        btnAutoBuy?.background = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(Color.parseColor(getAutoBuyButtonColor(config.autoBuyMode)))
        }
        updateStatus(
            "Đích: +${config.targetLevel} | ${config.getGaugeModeLabel()} | Phôi: ${config.getFodderOvrPresetLabel()} (<= ${FodderSafetyScanner.formatBpShort(config.maxFodderBp)})"
        )
    }

    private fun updateStatus(msg: String) {
        statusText?.post {
            statusText?.text = msg
        }
    }

    private suspend fun takeScreenBitmapSafely(): Bitmap? {
        calibrationOverlay.setTemporarilyHidden(true)
        expandedPanel?.alpha = 0f
        collapsedBubble?.alpha = 0f
        floatingRoot?.visibility = View.INVISIBLE
        delay(120L)
        var bitmap: Bitmap? = null
        for (attempt in 1..2) {
            bitmap = captureOnce()
            if (bitmap != null) break
            delay(650L)
        }
        floatingRoot?.visibility = View.VISIBLE
        expandedPanel?.alpha = 1f
        collapsedBubble?.alpha = 1f
        calibrationOverlay.setTemporarilyHidden(false)
        return bitmap
    }

    private suspend fun captureOnce(): Bitmap? = suspendCancellableCoroutine { cont ->
        val executor: Executor = Executor { command -> command.run() }
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            executor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshotResult: ScreenshotResult) {
                    val hwBuffer = screenshotResult.hardwareBuffer
                    val colorSpace = screenshotResult.colorSpace
                    val hwBitmap = Bitmap.wrapHardwareBuffer(hwBuffer, colorSpace)
                    val softCopy = hwBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                    hwBuffer.close()
                    if (cont.isActive) cont.resume(softCopy)
                }

                override fun onFailure(errorCode: Int) {
                    if (cont.isActive) cont.resume(null)
                }
            }
        )
    }

    private suspend fun performHumanTap(pt: PointF): Boolean = suspendCancellableCoroutine { cont ->
        val (screenW, screenH) = getScreenSize()
        val jitterX = Random.nextInt(-4, 5)
        val jitterY = Random.nextInt(-4, 5)
        val finalX = (pt.x + jitterX).coerceIn(5f, (screenW - 5).toFloat())
        val finalY = (pt.y + jitterY).coerceIn(5f, (screenH - 5).toFloat())
        val duration = Random.nextLong(50L, 90L)

        val path = Path().apply { moveTo(finalX, finalY) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, duration))
            .build()

        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(false)
                }
            },
            null
        )
        if (!dispatched && cont.isActive) {
            cont.resume(false)
        }
    }

    private suspend fun performFodderListScrollDown(screenW: Int, screenH: Int): Boolean =
        suspendCancellableCoroutine { cont ->
            val x = 0.50f * screenW
            val startY = 0.84f * screenH
            val endY = 0.56f * screenH
            val path = Path().apply {
                moveTo(x, startY)
                lineTo(x, endY)
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, 320L))
                .build()

            val dispatched = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                null
            )
            if (!dispatched && cont.isActive) {
                cont.resume(false)
            }
        }

    private suspend fun performFodderListScrollUp(screenW: Int, screenH: Int): Boolean =
        suspendCancellableCoroutine { cont ->
            val x = 0.50f * screenW
            val startY = 0.56f * screenH
            val endY = 0.84f * screenH
            val path = Path().apply {
                moveTo(x, startY)
                lineTo(x, endY)
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, 320L))
                .build()

            val dispatched = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                null
            )
            if (!dispatched && cont.isActive) {
                cont.resume(false)
            }
        }

    private fun randomJitterDelay(baseMs: Long): Long {
        val delta = Random.nextLong(-80L, 120L)
        return (baseMs + delta).coerceAtLeast(180L)
    }

    private fun notifyGoalOrAlert(isGoal: Boolean) {
        runCatching {
            val toneGen = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 100)
            val tone = if (isGoal) ToneGenerator.TONE_PROP_PROMPT else ToneGenerator.TONE_SUP_ERROR
            toneGen.startTone(tone, 600)
        }
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            vibrator.vibrate(VibrationEffect.createOneShot(500L, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    private fun getScreenSize(): Pair<Int, Int> {
        val bounds = windowManager.currentWindowMetrics.bounds
        return Pair(bounds.width().coerceAtLeast(100), bounds.height().coerceAtLeast(100))
    }

    fun hideOverlay() {
        stopAutoUpgrade("Đã tắt menu nổi")
        floatingRoot?.visibility = View.GONE
    }

    fun showOverlay() {
        if (floatingRoot == null) {
            createFloatingControlPanel()
        } else {
            floatingRoot?.visibility = View.VISIBLE
        }
    }

    fun isOverlayVisible(): Boolean {
        return floatingRoot != null && floatingRoot?.visibility == View.VISIBLE
    }

    companion object {
        var instance: AutoUpgradeService? = null
            private set
    }
}
