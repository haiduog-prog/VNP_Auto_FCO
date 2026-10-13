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
    private var lastDetectedCardOvr: Int = 0
    private var manualJob: Job? = null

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
    private var lastBuyFailure: String? = null

    private val cmdReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.getStringExtra("cmd")) {
                "start" -> startAutoUpgrade()
                "stop" -> stopAutoUpgrade("⏹ Đã dừng theo lệnh")
                "test_read" -> testSingleDetection()
                "test_buy" -> testSingleAutoBuy()
                "test_fill" -> testFillFodder()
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
        fodderScanner = FodderSafetyScanner(this)
        calibrationOverlay = TargetCalibrationOverlay(this, windowManager, config)
        createFloatingControlPanel()
        runCatching {
            val filter = IntentFilter("com.fco.autoupgrader.ACTION_CMD")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(cmdReceiver, filter, "android.permission.DUMP", null, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(cmdReceiver, filter, "android.permission.DUMP", null)
            }
        }
    }

    private fun seedDefaultTemplatesIfNeeded() {
        for (lvl in 1..12) {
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
            val desc = if (config.requireFullGauge) "Bắt buộc Full 5 vạch xanh lá mới đập "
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
        if (fodderScanner.detectScreen(screenBitmap) != UpgradeScreen.MAIN) {
            return DetectionResult(null, 0f, "Không phải màn nâng cấp", null)
        }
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
            return res // Không đọc ô dự kiến cũ như thể đó là cấp hiện tại.
        }
        return detector.detectCardLevel(screenBitmap, roiRect)
    }

    private suspend fun detectResultLevel(bitmap: Bitmap): DetectionResult = detector.detectCardLevel(
        bitmap, android.graphics.Rect(
            (0.787f * bitmap.width).roundToInt(), (0.599f * bitmap.height).roundToInt(),
            (0.858f * bitmap.width).roundToInt(), (0.625f * bitmap.height).roundToInt()))

    private fun isGameForeground(): Boolean = runCatching {
        rootInActiveWindow?.packageName?.toString() == GAME_PACKAGE ||
            windows.any { it.isActive && it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION &&
                it.root?.packageName?.toString() == GAME_PACKAGE }
    }.getOrDefault(false)

    private suspend fun requireScreen(expected: UpgradeScreen): Bitmap? {
        if (!isGameForeground()) {
            android.util.Log.i("FCO_BUY", "Không ở game khi chờ $expected")
            return null
        }
        repeat(3) {
            val shot = takeScreenBitmapSafely() ?: return null
            val actual = fodderScanner.detectScreen(shot)
            if (actual == expected) return shot
            android.util.Log.i("FCO_BUY", "Màn hình $actual, cần $expected")
            if (it < 2) delay(400L)
        }
        return null
    }

    private fun testSingleDetection() {
        if (isRunning || manualJob?.isActive == true) return
        manualJob = serviceScope.launch {
            updateStatus("🔍 Đang chụp màn hình và kiểm tra...")
            val shot = takeScreenBitmapSafely()
            if (shot == null) {
                updateStatus("❌ Không chụp được màn hình (Thử lại sau 1s)")
                return@launch
            }
            val (w, h) = getScreenSize()
            val roiRect = config.getRoiPixelRect(w, h)
            val screen = fodderScanner.detectScreen(shot)
            val res = if (screen == UpgradeScreen.SUCCESS || screen == UpgradeScreen.FAILURE)
                detectResultLevel(shot) else detectCurrentCardLevelSmart(shot, w, h, roiRect)
            res.croppedBitmap?.let { roiPreviewImage?.setImageBitmap(it) }

            val detectedOvr = if (screen == UpgradeScreen.MAIN) fodderScanner.detectCurrentCardOvr(shot) else null
            if (detectedOvr != null) {
                lastDetectedCardOvr = detectedOvr
            }

            val isFullGreen = fodderScanner.isUpgradeGaugeFullGreen(shot)
            val filledBars = fodderScanner.countFilledGaugeBars(shot)
            val gaugeStr = if (isFullGreen) "🟢 FULL 5 VẠCH XANH LÁ" else "📊 Vạch: $filledBars/5"

            if (screen == UpgradeScreen.OWNED_FODDER || screen == UpgradeScreen.BULK_BUY) {
                updateStatus("Bảng phôi: $gaugeStr | ${fodderScanner.countSlottedFodders(shot)}/5 phôi\n" +
                    if (isFullGreen) "Đã đủ thanh, không thêm/mua." else "Chưa đầy: Cần thêm phôi hợp lệ hoặc mua khi thiếu.")
                return@launch
            }

            if (screen == UpgradeScreen.SUCCESS || screen == UpgradeScreen.FAILURE) {
                updateStatus("Kết quả $screen: Cấp đã đạt ${res.level?.let { "+$it" } ?: "chưa rõ"}. Không thao tác.")
                return@launch
            }

            if (res.level != null) {
                val (minO, maxO) = config.getMinMaxOvrForTarget(lastDetectedCardOvr)
                val bpLim = FodderSafetyScanner.formatBpShort(config.maxFodderBp)
                updateStatus(
                    "✅ Thẻ +${res.level} | OVR ${detectedOvr ?: "chưa rõ"} | $gaugeStr\n" +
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
        if (isRunning || manualJob?.isActive == true) return
        manualJob = serviceScope.launch {
            try {
                val (w, h) = getScreenSize()
                val initial = takeScreenBitmapSafely()
                val initialScreen = initial?.let { fodderScanner.detectScreen(it) }
                if (initialScreen == UpgradeScreen.OWNED_FODDER || initialScreen == UpgradeScreen.BULK_BUY) {
                    if (!performHumanTap(PointF(0.934f * w, 0.364f * h))) return@launch
                    delay(1100L)
                }
                val shot = requireScreen(UpgradeScreen.MAIN) ?: run {
                    updateStatus("Không mua: Cần ở màn nâng cấp chính.")
                    return@launch
                }
                if (fodderScanner.isUpgradeGaugeFullGreen(shot) || fodderScanner.countEmptyFodderSlots(shot) == 0) {
                    updateStatus("Không mua thêm: Thanh đã đầy hoặc hết slot.")
                    return@launch
                }
                val level = detectCurrentCardLevelSmart(shot, w, h, config.getRoiPixelRect(w, h))
                val ovr = fodderScanner.detectCurrentCardOvr(shot)
                if (level.level == null || level.confidence < 0.90f || ovr == null || level.level >= config.targetLevel) {
                    updateStatus("Không mua: Cấp/OVR chưa chắc hoặc đã đạt mục tiêu.")
                    return@launch
                }
                lastDetectedCardOvr = ovr
                if (!performHumanTap(config.getOpenFodderSlotPoint(w, h))) return@launch
                delay(1100L)
                val (min, max) = config.getMinMaxOvrForTarget(ovr)
                val available = performBulkBuyFodder(w, h, 1, min, max)
                updateStatus(if (available) "Đã xác minh có phôi hợp lệ trong kho." else "Dừng: Không xác minh được phôi sau mua.")
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                updateStatus("Dừng mua: ${error.javaClass.simpleName}")
            }
        }
    }

    private fun captureAndSaveTemplateForLevel(level: Int) {
        if (isRunning || manualJob?.isActive == true) return
        manualJob = serviceScope.launch {
            val shot = takeScreenBitmapSafely()
            if (shot == null) {
                updateStatus("❌ Lỗi chụp màn hình khi lưu mẫu +$level")
                return@launch
            }
            val (w, h) = getScreenSize()
            val roiRect = config.getRoiPixelRect(w, h)
            if (fodderScanner.detectScreen(shot) != UpgradeScreen.MAIN || fodderScanner.hasPreSlottedFodder(shot)) {
                updateStatus("Không lưu mẫu: Cần màn nâng cấp chưa gắn phôi, tránh học nhầm cấp dự kiến.")
                return@launch
            }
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
        if (isRunning || manualJob?.isActive == true) return
        calibrationOverlay.hide()
        btnToggleMarkers?.text = "📐 Chỉnh Vị Trí Tâm"
        isRunning = true
        lastDetectedCardOvr = 0
        settingsContainer?.visibility = View.GONE
        btnStartStop?.text = "⏹ DỪNG LẠI"
        autoJob = serviceScope.launch {
            try {
                var unknownStreak = 0
                var attempts = 0
                while (isActive && isRunning) {
                    if (!isGameForeground()) {
                        stopAutoUpgrade("Dừng: FC Online Mobile không ở phía trước.")
                        break
                    }
                    val shot = takeScreenBitmapSafely()
                    if (shot == null) {
                        if (++unknownStreak >= 3) stopAutoUpgrade("Dừng: Không chụp được màn hình.")
                        delay(1000L)
                        continue
                    }
                    val (w, h) = getScreenSize()
                    val screen = fodderScanner.detectScreen(shot)
                    when (screen) {
                        UpgradeScreen.SUCCESS, UpgradeScreen.FAILURE -> {
                            val result = detectResultLevel(shot)
                            if (result.level == null || result.confidence < 0.90f) {
                                if (++unknownStreak >= 3) stopAutoUpgrade("Dừng: Chưa đọc chắc cấp thẻ kết quả.")
                                delay(1000L)
                                continue
                            }
                            unknownStreak = 0
                            if (result.level >= config.targetLevel) {
                                notifyGoalOrAlert(true)
                                stopAutoUpgrade("🎉 Đã đạt +${result.level}. Giữ nguyên màn kết quả.")
                                break
                            }
                            if (!performHumanTap(PointF(w * 0.50f, h * 0.964f))) {
                                stopAutoUpgrade("Dừng: Không đóng được kết quả.")
                                break
                            }
                            delay(1200L)
                            continue
                        }
                        UpgradeScreen.OWNED_FODDER, UpgradeScreen.BULK_BUY -> {
                            if (++unknownStreak >= 3) {
                                stopAutoUpgrade("Dừng: Không trở lại được màn nâng cấp.")
                                break
                            }
                            performHumanTap(PointF(w * 0.934f, h * 0.364f))
                            delay(1000L)
                            continue
                        }
                        UpgradeScreen.MAIN -> Unit
                        else -> {
                            updateStatus("Đợi màn nâng cấp/kết quả ($screen, ${++unknownStreak}/3)...")
                            if (unknownStreak >= 3) stopAutoUpgrade("Dừng: Màn hình chưa nhận diện được. Không bấm đoán.")
                            delay(1500L)
                            continue
                        }
                    }
                    val roi = config.getRoiPixelRect(w, h)
                    val level = detectCurrentCardLevelSmart(shot, w, h, roi)
                    val ovr = fodderScanner.detectCurrentCardOvr(shot)
                    level.croppedBitmap?.let { roiPreviewImage?.setImageBitmap(it) }
                    if (level.level == null || level.confidence < 0.90f || ovr == null) {
                        if (++unknownStreak >= 3) stopAutoUpgrade("Dừng: Chưa đọc chắc cấp/OVR hiện tại.")
                        delay(1000L)
                        continue
                    }
                    unknownStreak = 0
                    lastDetectedCardOvr = ovr
                    if (level.level >= config.targetLevel) {
                        notifyGoalOrAlert(true)
                        stopAutoUpgrade("🎉 Đã đạt +${level.level}. Không nâng tiếp.")
                        break
                    }
                    val (minOvr, maxOvr) = config.getMinMaxOvrForTarget(ovr)
                    val ready = fillFodderUntilReady(w, h, minOvr, maxOvr)
                    if (!isRunning) break
                    if (!ready) {
                        stopAutoUpgrade(lastBuyFailure ?: "Dừng: Thiếu phôi hợp lệ hoặc chưa đủ thanh/số phôi. Không nâng cấp.")
                        break
                    }
                    val prepared = takeScreenBitmapSafely()
                    if (prepared != null && fodderScanner.detectScreen(prepared) == UpgradeScreen.OWNED_FODDER) {
                        if (!performHumanTap(config.getBottomActionButtonPoint(w, h))) break
                        delay(1100L)
                    }
                    val finalShot = requireScreen(UpgradeScreen.MAIN)
                    if (finalShot == null) {
                        stopAutoUpgrade("Dừng: Không xác minh được màn trước nâng cấp.")
                        break
                    }
                    val finalLevel = detectCurrentCardLevelSmart(finalShot, w, h, roi)
                    val finalOvr = fodderScanner.detectCurrentCardOvr(finalShot)
                    if (finalLevel.level != level.level || finalLevel.confidence < 0.90f || finalOvr != ovr ||
                        finalLevel.level >= config.targetLevel ||
                        (config.requireFullGauge && !fodderScanner.isUpgradeGaugeFullGreen(finalShot)) ||
                        (!config.requireFullGauge && fodderScanner.countSlottedFodders(finalShot) < config.fodderCountPerUpgrade)) {
                        stopAutoUpgrade("Dừng: Cấp/OVR/phôi thay đổi hoặc chưa rõ trước nâng cấp.")
                        break
                    }
                    updateStatus("🔨 Nâng cấp lần ${++attempts}: thẻ +${level.level}, OVR $ovr")
                    if (!performHumanTap(config.getBottomActionButtonPoint(w, h))) {
                        stopAutoUpgrade("Dừng: Chạm nâng cấp thất bại.")
                        break
                    }
                    delay(1200L)
                    var nextScreen = UpgradeScreen.UNKNOWN
                    for (poll in 1..8) {
                        if (!isGameForeground()) break
                        val next = takeScreenBitmapSafely()
                        nextScreen = next?.let { fodderScanner.detectScreen(it) } ?: UpgradeScreen.UNKNOWN
                        if (nextScreen != UpgradeScreen.UNKNOWN) break
                        delay(1000L) // Chờ hiệu ứng/kết nối, không chạm trên màn không rõ.
                    }
                    if (nextScreen == UpgradeScreen.UPGRADE_CONFIRM) {
                        // Chỉ xác nhận khi OCR nhận đúng tiêu đề popup, không bấm lặp theo thời gian.
                        if (!performHumanTap(config.getPopupConfirmPoint(w, h))) {
                            stopAutoUpgrade("Dừng: Chạm xác nhận thất bại.")
                            break
                        }
                    } else if (nextScreen != UpgradeScreen.SUCCESS && nextScreen != UpgradeScreen.FAILURE) {
                        stopAutoUpgrade("Dừng: Chưa xác minh được popup/hiệu ứng nâng cấp. Cần bổ sung ảnh trạng thái này.")
                        break
                    }
                    delay(config.postUpgradeWaitMs)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                stopAutoUpgrade("Dừng: Lỗi xử lý ${error.javaClass.simpleName}.")
            } finally {
                isRunning = false
                btnStartStop?.text = "▶ CHẠY TỰ ĐỘNG"
            }
        }
    }

    private fun fodderWorkActive() = isRunning || manualJob?.isActive == true

    private fun fodderReady(shot: Bitmap): Boolean =
        if (config.requireFullGauge) fodderScanner.isUpgradeGaugeFullGreen(shot)
        else fodderScanner.countSlottedFodders(shot) >= config.fodderCountPerUpgrade

    private fun neededFodderBatch(shot: Bitmap): Int = FodderBatchPlanner.needed(
        config.requireFullGauge, fodderScanner.countFilledGaugeBars(shot),
        fodderScanner.countSlottedFodders(shot), config.fodderCountPerUpgrade, fodderReady(shot))

    /** Giữ bảng phôi mở, kiểm tra thanh trước và sau từng phôi, kể cả trước khi mua. */
    private suspend fun fillFodderUntilReady(w: Int, h: Int, minOvr: Int, maxOvr: Int): Boolean {
        lastBuyFailure = null
        repeat(6) {
            if (!fodderWorkActive()) return false
            val shot = takeScreenBitmapSafely() ?: return false
            val screen = fodderScanner.detectScreen(shot)
            if (screen !in setOf(UpgradeScreen.MAIN, UpgradeScreen.OWNED_FODDER, UpgradeScreen.BULK_BUY)) return false
            updateStatus("Phôi: ${fodderScanner.countFilledGaugeBars(shot)}/5 vạch, ${fodderScanner.countSlottedFodders(shot)}/5 ô")
            if (fodderReady(shot)) return true
            if (fodderScanner.countEmptyFodderSlots(shot) == 0) return false
            when (screen) {
                UpgradeScreen.MAIN -> {
                    val filled = fodderScanner.countSlottedFodders(shot)
                    val slotXs = floatArrayOf(0.184f, 0.342f, 0.500f, 0.658f, 0.816f)
                    if (!performHumanTap(PointF(slotXs[filled] * w, 0.678f * h))) return false
                    delay(1100L)
                    val opened = takeScreenBitmapSafely() ?: return false
                    if (fodderScanner.detectScreen(opened) == UpgradeScreen.BULK_BUY) {
                        if (!performHumanTap(PointF(0.180f * w, 0.405f * h))) return false
                        delay(1000L)
                    }
                }
                UpgradeScreen.BULK_BUY -> {
                    if (!performHumanTap(PointF(0.180f * w, 0.405f * h))) return false
                    delay(1000L)
                }
                else -> Unit
            }
            val owned = requireScreen(UpgradeScreen.OWNED_FODDER) ?: return false
            if (fodderReady(owned)) return true
            val before = fodderScanner.countSlottedFodders(owned)
            val needed = neededFodderBatch(owned)
            if (needed == 0) return false
            var boughtCount = 0
            if (config.autoBuyMode == UpgradeConfig.AUTO_BUY_ALWAYS) {
                updateStatus("Mua một lượt $needed phôi, tối đa ${FodderSafetyScanner.formatBpShort(config.maxFodderBp)} mỗi phôi...")
                if (!performBulkBuyFodder(w, h, needed, minOvr, maxOvr)) return false
                boughtCount = needed
            }
            var selected = selectSafeFodderInOwnedTab(w, h, needed, minOvr, maxOvr, 5)
            if (config.autoBuyMode == UpgradeConfig.AUTO_BUY_WHEN_SHORT) {
                val beforeBuy = requireScreen(UpgradeScreen.OWNED_FODDER) ?: return false
                if (fodderReady(beforeBuy)) return true
                val buyCount = neededFodderBatch(beforeBuy)
                if (buyCount == 0) return false
                updateStatus("Còn thiếu: Mua một lượt $buyCount phôi, tối đa ${FodderSafetyScanner.formatBpShort(config.maxFodderBp)} mỗi phôi...")
                if (!performBulkBuyFodder(w, h, buyCount, minOvr, maxOvr)) return false
                boughtCount = buyCount
                selected = selectSafeFodderInOwnedTab(w, h, buyCount, minOvr, maxOvr, 5)
            }
            val after = requireScreen(UpgradeScreen.OWNED_FODDER) ?: return false
            if (fodderReady(after)) return true
            if (boughtCount > 0 && selected < boughtCount) {
                lastBuyFailure = "Dừng: Chưa xác minh đủ $boughtCount phôi đã đặt mua; thanh chưa đầy. Không mua lại."
                return false
            }
            if (selected == 0 || fodderScanner.countSlottedFodders(after) <= before) return false
        }
        return false
    }

    /** Test chọn/mua phôi tới khi đủ thanh; không bấm nâng cấp. */
    private fun testFillFodder() {
        if (isRunning || manualJob?.isActive == true) return
        manualJob = serviceScope.launch {
            try {
                val (w, h) = getScreenSize()
                val initial = takeScreenBitmapSafely() ?: return@launch
                val screen = fodderScanner.detectScreen(initial)
                if (screen in setOf(UpgradeScreen.OWNED_FODDER, UpgradeScreen.BULK_BUY)) {
                    if (fodderReady(initial)) {
                        updateStatus("Thanh đã đủ: Không thêm/mua phôi.")
                        return@launch
                    }
                    // Đọc thẻ chính một lần vì bảng phôi che cấp/OVR của cầu thủ nâng cấp.
                    if (!performHumanTap(PointF(0.934f * w, 0.364f * h))) return@launch
                    delay(1100L)
                }
                val main = requireScreen(UpgradeScreen.MAIN) ?: return@launch
                val level = detectCurrentCardLevelSmart(main, w, h, config.getRoiPixelRect(w, h))
                val ovr = fodderScanner.detectCurrentCardOvr(main)
                if (level.level == null || level.confidence < 0.90f || ovr == null || level.level >= config.targetLevel) {
                    updateStatus("Dừng chọn phôi: Cấp/OVR chưa chắc hoặc đã đạt mục tiêu.")
                    return@launch
                }
                lastDetectedCardOvr = ovr
                val (min, max) = config.getMinMaxOvrForTarget(ovr)
                val ready = fillFodderUntilReady(w, h, min, max)
                updateStatus(if (ready) "Đủ thanh/phôi. Test dừng tại bảng chọn, chưa nâng cấp."
                    else lastBuyFailure ?: "Dừng: Chưa đủ thanh/phôi hợp lệ. Chưa nâng cấp.")
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                updateStatus("Dừng chọn phôi: ${error.javaClass.simpleName}")
            }
        }
    }

    /** Quét và tích chọn tối đa [neededFodder] thẻ phôi an toàn trong tab kho. */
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

        while (fodderWorkActive() && selectedCount < neededFodder && scrollAttempt <= maxScrolls) {
            val listShot = requireScreen(UpgradeScreen.OWNED_FODDER) ?: return selectedCount
            if (fodderReady(listShot) || fodderScanner.countEmptyFodderSlots(listShot) == 0) return selectedCount

            val scanReport = fodderScanner.scanVisibleFodderRows(
                fullScreenBitmap = listShot,
                minAllowedOvr = minAllowedOvr,
                maxAllowedOvr = maxAllowedOvr,
                maxBpAllowed = config.maxFodderBp
            )

            if (scanReport.safeRows.isNotEmpty()) {
                for (row in scanReport.safeRows) {
                    if (!fodderWorkActive() || selectedCount >= neededFodder) break
                    updateStatus(
                        "🛡️ Chọn phôi $selectedCount/$neededFodder: OVR ${row.ovr} (${row.priceText})\n" +
                            scanReport.rejectedSummary
                    )
                    val beforeCount = fodderScanner.countSlottedFodders(listShot)
                    if (!performHumanTap(row.checkboxPoint)) return selectedCount
                    delay(randomJitterDelay(360L))
                    val after = requireScreen(UpgradeScreen.OWNED_FODDER) ?: return selectedCount
                    if (!fodderScanner.isRowAlreadyTicked(after, screenW, row.rowCenterY) &&
                        fodderScanner.countSlottedFodders(after) <= beforeCount) return selectedCount
                    selectedCount++
                    if (fodderScanner.isUpgradeGaugeFullGreen(after)) return selectedCount
                    // Danh sách có thể dịch sau khi tích; quét lại thay vì dùng tọa độ cũ.
                    break
                }
            }

            if (selectedCount >= neededFodder) break
            if (scanReport.safeRows.isNotEmpty()) continue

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
        screenW: Int, screenH: Int, buyCount: Int, minOvr: Int, maxOvr: Int
    ): Boolean {
        lastBuyFailure = null
        val desiredBp = config.maxFodderBp
        val count = buyCount.coerceIn(1, 5)
        if (minOvr !in 50..140 || maxOvr !in minOvr..140) return false
        var initialScreen = UpgradeScreen.UNKNOWN
        repeat(3) {
            if (initialScreen == UpgradeScreen.UNKNOWN) {
                val initialShot = takeScreenBitmapSafely() ?: return false
                initialScreen = fodderScanner.detectScreen(initialShot)
                if (initialScreen in setOf(UpgradeScreen.OWNED_FODDER, UpgradeScreen.BULK_BUY) &&
                    (fodderReady(initialShot) || fodderScanner.countEmptyFodderSlots(initialShot) < count)) {
                    updateStatus("Không mua thêm: Đã đủ thanh/phôi hoặc không đủ ô trống.")
                    return false
                }
                if (initialScreen == UpgradeScreen.UNKNOWN) delay(400L)
            }
        }
        android.util.Log.i("FCO_BUY", "Bắt đầu mua: $initialScreen, OVR $minOvr..$maxOvr, BP $desiredBp")
        when (initialScreen) {
            UpgradeScreen.OWNED_FODDER -> {
                if (!performHumanTap(PointF(0.792f * screenW, 0.405f * screenH))) return false
                delay(1100L)
            }
            UpgradeScreen.BULK_BUY -> Unit // Game nhớ tab đã mở ở lần trước.
            else -> return false
        }
        var tab = requireScreen(UpgradeScreen.BULK_BUY) ?: return false
        if (!fodderScanner.isBulkBuyOneToDiamond(tab)) {
            updateStatus("Đặt cấp mua: +1 đến kim cương...")
            for (x in floatArrayOf(0.935f, 0.720f)) {
                if (!performHumanTap(PointF(x * screenW, 0.477f * screenH))) return false
                delay(650L)
                val dropdown = takeScreenBitmapSafely() ?: return false
                val choice = if (x == 0.935f) fodderScanner.findDiamondChoice(dropdown)
                    else fodderScanner.findLevelOneChoice(dropdown)
                if (choice == null || !performHumanTap(choice)) return false
                delay(650L)
                if (requireScreen(UpgradeScreen.BULK_BUY) == null) return false
            }
            tab = requireScreen(UpgradeScreen.BULK_BUY) ?: return false
            if (!fodderScanner.isBulkBuyOneToDiamond(tab)) {
                updateStatus("Không mua: Chưa xác minh được bộ lọc +1 đến kim cương.")
                return false
            }
        }
        suspend fun enter(x: Float, y: Float, value: String): Boolean {
            if (requireScreen(UpgradeScreen.BULK_BUY) == null) return false
            return inputNumberIntoGameField(PointF(x * screenW, y * screenH), value, screenW, screenH)
        }
        val currentRange = fodderScanner.scanBulkBuyCurrentOvrRange(tab)
        android.util.Log.i("FCO_BUY", "Bộ lọc OVR $currentRange")
        if (currentRange != (minOvr to maxOvr)) {
            val lowerFirst = currentRange != null && minOvr < currentRange.first
            val firstOk = if (lowerFirst) enter(0.660f, 0.526f, minOvr.toString())
                else enter(0.875f, 0.526f, maxOvr.toString())
            if (!firstOk) return false
            val secondOk = if (lowerFirst) enter(0.875f, 0.526f, maxOvr.toString())
                else enter(0.660f, 0.526f, minOvr.toString())
            if (!secondOk) return false
        }
        val priceShot = requireScreen(UpgradeScreen.BULK_BUY) ?: return false
        val currentPrice = fodderScanner.scanBulkBuyCurrentPrice(priceShot)
        android.util.Log.i("FCO_BUY", "Giá hiện tại $currentPrice")
        val budget = desiredBp / 10_000L * 10_000L
        if (currentPrice != budget && !enter(0.639f, 0.688f, (budget / 10_000L).toString())) return false
        repeat(4) {
            if (!performHumanTap(PointF(0.562f * screenW, 0.761f * screenH))) return false
            delay(180L)
        }
        repeat(count - 1) {
            if (!performHumanTap(PointF(0.889f * screenW, 0.761f * screenH))) return false
            delay(180L)
        }
        delay(450L)
        suspend fun verifiedForm(): Bitmap? {
            val form = requireScreen(UpgradeScreen.BULK_BUY) ?: return null
            return form.takeIf {
                fodderScanner.scanBulkBuyCurrentPrice(it) == budget &&
                    fodderScanner.scanBulkBuyCurrentOvrRange(it) == (minOvr to maxOvr) &&
                    fodderScanner.scanBulkBuyQuantity(it) == count &&
                    fodderScanner.isBulkBuyOneToDiamond(it) && config.maxFodderBp == desiredBp &&
                    !fodderReady(it) && fodderScanner.countEmptyFodderSlots(it) >= count
            }
        }
        var form = verifiedForm() ?: run {
            updateStatus("Dừng mua: Giá/OVR/số lượng/cấp chưa khớp sau khi nhập.")
            return false
        }
        if (!fodderScanner.isGreenButtonAt(form, 0.680f, 0.968f)) {
            if (!performHumanTap(PointF(0.180f * screenW, 0.968f * screenH))) return false
            delay(1000L)
            form = verifiedForm() ?: return false
        }
        if (!fodderScanner.isGreenButtonAt(form, 0.680f, 0.968f)) return false
        if (!performHumanTap(PointF(0.680f * screenW, 0.968f * screenH))) return false
        delay(1100L)
        val confirm = requireScreen(UpgradeScreen.BUY_CONFIRM) ?: run {
            updateStatus("Dừng mua: Không nhận được popup xác nhận. Không nới dải OVR.")
            return false
        }
        if (config.maxFodderBp != desiredBp || !fodderScanner.isGreenButtonAt(confirm, 0.736f, 0.726f)) return false
        if (!performHumanTap(PointF(0.736f * screenW, 0.726f * screenH))) return false
        for (poll in 1..10) {
            delay(900L)
            if (!isGameForeground()) return false
            val result = takeScreenBitmapSafely() ?: continue
            val resultScreen = fodderScanner.detectScreen(result)
            if (resultScreen == UpgradeScreen.BUY_UNAVAILABLE) {
                lastBuyFailure = "Dừng: Chợ không có phôi OVR $minOvr..$maxOvr giá ≤ ${FodderSafetyScanner.formatBpShort(desiredBp)}. Chưa đủ thanh."
                updateStatus(lastBuyFailure!!)
                return false
            }
            if (resultScreen != UpgradeScreen.BUY_RESULT) continue
            // Chỉ đóng bảng nhận diện được. Kho được quét lại để xác minh phôi thực sự có sẵn.
            if (!fodderScanner.isGreenButtonAt(result, 0.500f, 0.886f)) return false
            if (!performHumanTap(PointF(0.500f * screenW, 0.886f * screenH))) return false
            delay(900L)
            // Game có thể về thẳng tab kho sau khi đóng kết quả mua.
            val afterResult = takeScreenBitmapSafely() ?: return false
            when (fodderScanner.detectScreen(afterResult)) {
                UpgradeScreen.OWNED_FODDER -> Unit
                UpgradeScreen.BULK_BUY -> {
                    if (!performHumanTap(PointF(0.180f * screenW, 0.405f * screenH))) return false
                    delay(1000L)
                }
                else -> return false
            }
            if (requireScreen(UpgradeScreen.OWNED_FODDER) == null) return false
            // Bước chọn phôi của lượt mua gộp sẽ cuộn và xác minh đủ số đã đặt mua.
            // Không yêu cầu tất cả phôi phải xuất hiện cùng lúc trên một khung nhìn.
            if (count > 1) return true
            repeat(3) {
                val refreshed = requireScreen(UpgradeScreen.OWNED_FODDER) ?: return false
                val rows = fodderScanner.scanVisibleFodderRows(refreshed, minOvr, maxOvr, desiredBp)
                android.util.Log.i("FCO_BUY", "Kho sau mua: ${rows.safeRows.size} phôi; ${rows.rejectedSummary}")
                if (rows.safeRows.isNotEmpty()) return true
                delay(900L) // Kho có thể cập nhật chậm sau giao dịch.
            }
            return false
        }
        updateStatus("Dừng mua: Chưa xác minh được kết quả mua. Không thử mua lại.")
        return false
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
        if (!performHumanTap(fieldTapPt)) return false
        delay(800L)

        for (waitAttempt in 1..4) {
            if (!isGameForeground()) return false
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
        manualJob?.cancel()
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
        android.util.Log.i("FCO_STATUS", msg)
        statusText?.post {
            statusText?.text = msg
        }
    }

    private suspend fun takeScreenBitmapSafely(): Bitmap? {
        calibrationOverlay.setTemporarilyHidden(true)
        floatingRoot?.visibility = View.INVISIBLE
        try {
            delay(120L)
            repeat(2) {
                val bitmap = captureOnce()
                if (bitmap != null) return bitmap
                delay(650L)
            }
            return null
        } finally {
            floatingRoot?.visibility = View.VISIBLE
            calibrationOverlay.setTemporarilyHidden(false)
        }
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
        if (!isGameForeground()) {
            cont.resume(false)
            return@suspendCancellableCoroutine
        }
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
            if (!isGameForeground()) {
                cont.resume(false)
                return@suspendCancellableCoroutine
            }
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
            if (!isGameForeground()) {
                cont.resume(false)
                return@suspendCancellableCoroutine
            }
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
        private const val GAME_PACKAGE = "com.garena.game.fo4mvn"
        var instance: AutoUpgradeService? = null
            private set
    }
}
