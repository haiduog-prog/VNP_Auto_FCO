package com.fco.autoupgrader

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.roundToInt

class FloatingControlOverlay(
    private val context: Context,
    private val windowManager: WindowManager,
    private val config: UpgradeConfig,
    private val getScreenSize: () -> Pair<Int, Int>,
    private val getLastDetectedOvr: () -> Int,
    private val getSessionMaxOvr: () -> Int = { 0 },
    private val listener: Listener
) {

    interface Listener {
        fun onToggleStartStop()
        fun onTestSingleDetection()
        fun onTestSingleAutoBuy()
        fun onToggleCalibration(): Boolean
        fun onCaptureTemplate(level: Int)
        fun onUserRequestHideOverlay()
        fun onUserUpdatedCeiling() {}
    }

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
    private var btnFodderLevelCap: Button? = null
    private var btnBuyOvrCap: Button? = null
    private var btnAutoBuy: Button? = null
    private var btnBpProtection: Button? = null
    private var btnToggleMarkers: Button? = null

    private var isCollapsed = false
    private var isHiddenByUser = false

    private var rootParams: WindowManager.LayoutParams? = null

    /** Rộng popup theo màn hình HIỆN TẠI (70%, tối đa 380dp) để không tràn khi game xoay ngang/dọc. */
    private fun computePanelWidth(): Int {
        val (screenW, _) = getScreenSize()
        return (screenW * 0.70f).roundToInt().coerceAtMost(dp(380)).coerceAtLeast(dp(220))
    }

    /** Gọi khi màn hình xoay: tính lại rộng/vị trí để popup luôn nằm trọn trong màn hình. */
    fun onScreenChanged() {
        val root = floatingRoot ?: return
        val params = rootParams ?: return
        val (screenW, screenH) = getScreenSize()
        if (isCollapsed) {
            params.x = params.x.coerceIn(0, (screenW - params.width).coerceAtLeast(0))
        } else {
            params.width = computePanelWidth()
            params.x = ((screenW - params.width) / 2).coerceAtLeast(0)
        }
        params.y = params.y.coerceIn(0, (screenH - dp(80)).coerceAtLeast(0))
        runCatching { windowManager.updateViewLayout(root, params) }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).roundToInt()
    }

    @SuppressLint("ClickableViewAccessibility", "SetTextI18n")
    fun createIfNeeded() {
        if (floatingRoot != null) return

        val (screenW, _) = getScreenSize()
        val panelWidth = computePanelWidth()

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
        rootParams = params

        val rootWrapper = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        // 1. Nút tròn nổi khi thu gọn hoàn toàn (Collapsed Bubble)
        val bubble = TextView(context).apply {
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
        val panel = LinearLayout(context).apply {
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
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(4))
        }

        val dragTitle = TextView(context).apply {
            text = "⚡ FCO Auto Đập Thẻ"
            textSize = 11.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#58A6FF"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val btnCollapse = Button(context).apply {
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
                setPanelCollapsed(true, params, rootWrapper, computePanelWidth())
            }
        }

        val btnExit = Button(context).apply {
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
                listener.onUserRequestHideOverlay()
                Toast.makeText(
                    context,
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
            onTap = { setPanelCollapsed(false, params, rootWrapper, computePanelWidth()) }
        )
        bubble.setOnLongClickListener {
            listener.onUserRequestHideOverlay()
            Toast.makeText(
                context,
                "Đã tắt Menu Nổi. Mở app FCO để bật lại!",
                Toast.LENGTH_SHORT
            ).show()
            true
        }

        // Khung hiển thị trạng thái & ảnh cắt cấp thẻ
        val statusCard = LinearLayout(context).apply {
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

        val previewImg = ImageView(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(24)).apply {
                marginEnd = dp(6)
            }
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.parseColor("#0D1117"))
            config.loadTemplateBitmap(1)?.let { setImageBitmap(it) }
        }
        roiPreviewImage = previewImg

        val tvStatus = TextView(context).apply {
            text = "Sẵn sàng! ${config.getGaugeModeLabel()} | ${config.getFodderCeilingLabel(getLastDetectedOvr())}"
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
        val primaryRow = LinearLayout(context).apply {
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
            listener.onToggleStartStop()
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
            setSettingsExpanded(willShow)
        }
        btnToggleSettings = toggleBtn

        primaryRow.addView(startBtn)
        primaryRow.addView(toggleBtn)
        panel.addView(primaryRow)

        // Khối cài đặt chi tiết (MẶC ĐỊNH ẨN GỌN GÀNG)
        val cfgBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        settingsContainer = cfgBox

        // Hàng 0: Nút TEST ĐỌC / QUÉT MÀN HÌNH
        val testRow = LinearLayout(context).apply {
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
            listener.onTestSingleDetection()
        }
        testRow.addView(testBtn)
        cfgBox.addView(testRow)

        // Hàng 1: Mục tiêu dừng + Chế độ vạch
        val gridRow1 = LinearLayout(context).apply {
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
            val next = if (config.targetLevel >= 13) 2 else config.targetLevel + 1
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
            val desc = if (config.requireFullGauge) "Bắt buộc Full 5 vạch xanh lá mới đập"
            else "Đập tự do (Không bắt buộc Full 5 vạch)"
            updateStatus("Vạch đập: ${config.getGaugeModeLabel()}\n$desc")
        }
        btnFodderCount = fodderCountBtn

        gridRow1.addView(targetBtn)
        gridRow1.addView(fodderCountBtn)
        cfgBox.addView(gridRow1)

        // Hàng 2: Giới hạn Giá BP + Giới hạn OVR
        val gridRow2 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(5)
            }
        }

        val maxBpBtn = makeLargeGridButton(
            textStr = "💰 Giá: ${FodderSafetyScanner.formatBpShort(config.maxFodderBp)} (<= ${FodderSafetyScanner.formatBpShort(UpgradeConfig.computeHardMaxBp(config.maxFodderBp))})",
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
            val capLabel = FodderSafetyScanner.formatBpShort(UpgradeConfig.computeHardMaxBp(nextBp))
            (it as Button).text = "💰 Giá: $label (<= $capLabel)"
            updateStatus("Bảo vệ BP: Giá phôi $label (Trần tự mua an toàn <= $capLabel)")
        }
        btnMaxBp = maxBpBtn

        val ovrDeltaBtn = makeLargeGridButton(
            textStr = "🛡️ ${config.getFodderCeilingLabel(getLastDetectedOvr())}",
            bgHex = "#2EA043",
            heightDp = 33,
            textSizeSp = 11.5f,
            marginEndDp = 0
        ) {
            showCeilingInputDialog()
        }
        btnOvrDelta = ovrDeltaBtn

        gridRow2.addView(maxBpBtn)
        gridRow2.addView(ovrDeltaBtn)
        cfgBox.addView(gridRow2)

        // Hàng cấp thẻ phôi: kết hợp với trần OVR (phôi phải thỏa cả hai điều kiện)
        val levelCapRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(5)
            }
        }
        val levelCapBtn = makeLargeGridButton(
            textStr = config.getFodderLevelCapLabel(),
            bgHex = if (config.isFodderLevelLimited()) "#8957E5" else "#6E7681",
            heightDp = 33,
            textSizeSp = 11.5f,
            marginEndDp = 0
        ) {
            config.cycleFodderCardLevel()
            val limited = config.isFodderLevelLimited()
            (it as Button).text = config.getFodderLevelCapLabel()
            it.background = createRoundedBg(if (limited) "#8957E5" else "#6E7681", 10)
            updateStatus(
                if (limited) "Phôi chỉ được chọn khi OVR không vượt trần VÀ cấp thẻ <= +${config.maxFodderCardLevel}"
                else "Không giới hạn cấp thẻ phôi (chỉ xét trần OVR)"
            )
        }
        btnFodderLevelCap = levelCapBtn
        levelCapRow.addView(levelCapBtn)
        cfgBox.addView(levelCapRow)

        // Hàng OVR tối đa khi mua ở chợ (trần cứng riêng cho việc mua)
        val buyOvrRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(5)
            }
        }
        val buyOvrBtn = makeLargeGridButton(
            textStr = config.getBuyOvrCapLabel(),
            bgHex = if (config.isBuyOvrLimited()) "#BF8700" else "#6E7681",
            heightDp = 33,
            textSizeSp = 11.5f,
            marginEndDp = 0
        ) {
            showCeilingInputDialog(forBuy = true)
        }
        btnBuyOvrCap = buyOvrBtn
        buyOvrRow.addView(buyOvrBtn)
        cfgBox.addView(buyOvrRow)

        // Hàng 3: Chế độ Tự Mua Phôi + Nút Mua Phôi Ngay
        val buyRow = LinearLayout(context).apply {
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
            btn.background = createRoundedBg(getAutoBuyButtonColor(nextMode), 10)
            val desc = when (nextMode) {
                UpgradeConfig.AUTO_BUY_WHEN_SHORT -> "Ưu tiên lấy phôi trong kho, thiếu mới tự Mua số lượng lớn"
                UpgradeConfig.AUTO_BUY_ALWAYS -> "Mỗi lần đập sẽ vào Mua số lượng lớn mua phôi mới luôn"
                else -> "Tắt tự mua (Chỉ dùng phôi đang có sẵn trong kho)"
            }
            updateStatus("🛒 Chế độ tự mua phôi: ${config.getAutoBuyShortLabel()}\n$desc")
        }
        btnAutoBuy = autoBuyBtn

        val testBuyNowBtn = makeLargeGridButton(
            textStr = "⚡ MUA BÙ PHÔI",
            bgHex = "#D29922",
            heightDp = 33,
            textSizeSp = 11.5f,
            marginEndDp = 0
        ) {
            listener.onTestSingleAutoBuy()
        }

        buyRow.addView(autoBuyBtn)
        buyRow.addView(testBuyNowBtn)
        cfgBox.addView(buyRow)

        // Hàng 4: Bảo vệ cấp độ bằng BP (TẮT / >= +5 / >= +8)
        val bpProtRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(5)
            }
        }
        val bpProtBtn = makeLargeGridButton(
            textStr = config.getBpProtectionButtonLabel(),
            bgHex = if (config.enableBpProtectionForHighLevel) "#238636" else "#6E7681",
            heightDp = 33,
            textSizeSp = 11.5f,
            marginEndDp = 0
        ) {
            config.cycleBpProtectionOption()
            val isOn = config.enableBpProtectionForHighLevel
            (it as Button).text = config.getBpProtectionButtonLabel()
            it.background = createRoundedBg(if (isOn) "#238636" else "#6E7681", 10)
            updateStatus(
                if (isOn) "Bảo vệ BP (thẻ >= +${config.bpProtectionMinLevel}): BẬT (Bắt buộc bật 100% trước khi đập)"
                else "Bảo vệ BP: TẮT"
            )
        }
        btnBpProtection = bpProtBtn
        bpProtRow.addView(bpProtBtn)
        cfgBox.addView(bpProtRow)

        // Hàng công cụ phụ: Chỉnh Vị Trí Tâm & Học Mẫu Số (+1..+13)
        val toolRow = LinearLayout(context).apply {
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
            val showing = listener.onToggleCalibration()
            (it as Button).text = if (showing) "✅ Lưu Vị Trí" else "📐 Chỉnh Vị Trí Tâm"
            updateStatus(
                if (showing) "Kéo khung ROI hoặc các tâm tròn nếu muốn tinh chỉnh"
                else "Đã khóa và lưu vị trí tâm ngắm!"
            )
        }
        btnToggleMarkers = posBtn

        val learnBtn = makeLargeGridButton(
            textStr = "📸 Học Mẫu +1..+13",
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

        // Dải nút chọn cấp thẻ (+1 .. +13)
        val scrollPicker = HorizontalScrollView(context).apply {
            visibility = View.GONE
            setPadding(0, dp(8), 0, 0)
        }
        val pickerLinear = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        for (lvl in 1..13) {
            val lvlBtn = Button(context).apply {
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
                    listener.onCaptureTemplate(lvl)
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
            isHiddenByUser = false
        }
    }

    private fun createRoundedBg(hexColor: String, radiusDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(hexColor))
        }
    }

    private fun getAutoBuyButtonColor(mode: Int): String {
        return when (mode) {
            UpgradeConfig.AUTO_BUY_WHEN_SHORT -> "#1F6FEB"
            UpgradeConfig.AUTO_BUY_ALWAYS -> "#8957E5"
            else -> "#484F58"
        }
    }

    private fun setSettingsExpanded(expanded: Boolean) {
        settingsContainer?.visibility = if (expanded) View.VISIBLE else View.GONE
        btnToggleSettings?.text = if (expanded) "⚙️ Thu gọn ▴" else "⚙️ Cài đặt ▾"
        btnToggleSettings?.background = createRoundedBg(if (expanded) "#1F6FEB" else "#30363D", 10)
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
        return Button(context).apply {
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
            background = createRoundedBg(bgHex, 10)
            setOnClickListener(onClick)
        }
    }

    // --- Các hàm điều khiển giao diện từ Service ---

    fun updateStatus(msg: String) {
        statusText?.post {
            statusText?.text = msg
        }
    }

    fun setPreviewBitmap(bitmap: Bitmap) {
        roiPreviewImage?.post {
            roiPreviewImage?.setImageBitmap(bitmap)
        }
    }

    fun setRunningState(running: Boolean) {
        floatingRoot?.post {
            if (running) {
                btnToggleMarkers?.text = "📐 Chỉnh Vị Trí Tâm"
                setSettingsExpanded(false)
                btnStartStop?.text = "⏹ DỪNG LẠI"
                btnStartStop?.background = createRoundedBg("#DA3633", 10)
            } else {
                btnStartStop?.text = "▶ CHẠY TỰ ĐỘNG"
                btnStartStop?.background = createRoundedBg("#238636", 10)
            }
        }
    }

    @SuppressLint("SetTextI18n")
    fun refreshFromConfig() {
        floatingRoot?.post {
            btnTargetLevel?.text = "🎯 Đích dừng: +${config.targetLevel}"
            btnFodderCount?.text = config.getGaugeModeLabel()
            btnMaxBp?.text = "💰 Giá: ${FodderSafetyScanner.formatBpShort(config.maxFodderBp)} (<= ${FodderSafetyScanner.formatBpShort(UpgradeConfig.computeHardMaxBp(config.maxFodderBp))})"
            btnOvrDelta?.text = "🛡️ ${config.getFodderCeilingLabel(getLastDetectedOvr(), getSessionMaxOvr())}"
            btnFodderLevelCap?.text = config.getFodderLevelCapLabel()
            btnFodderLevelCap?.background = createRoundedBg(if (config.isFodderLevelLimited()) "#8957E5" else "#6E7681", 10)
            btnBuyOvrCap?.text = config.getBuyOvrCapLabel()
            btnBuyOvrCap?.background = createRoundedBg(if (config.isBuyOvrLimited()) "#BF8700" else "#6E7681", 10)
            btnAutoBuy?.text = "🛒 Tự mua: ${config.getAutoBuyShortLabel()}"
            btnAutoBuy?.background = createRoundedBg(getAutoBuyButtonColor(config.autoBuyMode), 10)
            val bpOn = config.enableBpProtectionForHighLevel
            btnBpProtection?.text = config.getBpProtectionButtonLabel()
            btnBpProtection?.background = createRoundedBg(if (bpOn) "#238636" else "#6E7681", 10)
            val cardOvr = getLastDetectedOvr()
            val effectiveMax = maxOf(config.getMaxFodderOvr(cardOvr), getSessionMaxOvr())
            val phoiLabel = if (cardOvr >= 50) "$cardOvr..$effectiveMax" else config.getFodderCeilingLabel(0, getSessionMaxOvr())
            updateStatus(
                "Đích: +${config.targetLevel} | ${config.getGaugeModeLabel()} | Phôi: $phoiLabel (<= ${FodderSafetyScanner.formatBpShort(config.maxFodderBp)})"
            )
        }
    }

    private var inputDialogView: View? = null

    @SuppressLint("SetTextI18n")
    fun showCeilingInputDialog(forBuy: Boolean = false) {
        if (inputDialogView != null) return

        val (screenW, _) = getScreenSize()
        val dialogWidth = (screenW * 0.82f).roundToInt().coerceAtMost(dp(360))

        val params = WindowManager.LayoutParams(
            dialogWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_DIM_BEHIND,
            PixelFormat.TRANSLUCENT
        ).apply {
            dimAmount = 0.55f
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(75)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
        }

        val currentCardOvr = getLastDetectedOvr()

        val dialogContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(Color.parseColor("#F5161B22"))
                setStroke(dp(2), Color.parseColor("#388BFD"))
            }
        }

        val title = TextView(context).apply {
            text = if (forBuy) "🛒 OVR Tối Đa Khi Mua Phôi" else "🛡️ Nhập Mức Trần OVR Phôi"
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(6))
        }

        val cardDesc = if (currentCardOvr >= 50) "Thẻ đang đập OVR: $currentCardOvr\n" else ""
        val helper = TextView(context).apply {
            text = if (forBuy) {
                "${cardDesc}Chợ tìm thẳng dải OVR từ thẻ đang đập đến mức này (không thử từng mức) và không bao giờ mua vượt. Vẫn bị chặn bởi Trần phôi. Nhập 0 để tắt (tìm từ hẹp ra rộng theo trần)."
            } else {
                "${cardDesc}Nhập chỉ số OVR tối đa cho phép dùng (ví dụ: 110, 112, 115) hoặc số chênh lệch +N (ví dụ: 2)."
            }
            textSize = 11.5f
            setTextColor(Color.parseColor("#8B949E"))
            gravity = Gravity.CENTER
            setLineSpacing(dp(1).toFloat(), 1.05f)
            setPadding(0, 0, 0, dp(12))
        }

        val inputField = EditText(context).apply {
            val curCeiling = if (forBuy) config.maxBuyOvr else config.getMaxFodderOvr(currentCardOvr)
            setText(if (curCeiling > 0) curCeiling.toString() else if (forBuy) "0" else "110")
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#58A6FF"))
            gravity = Gravity.CENTER
            inputType = InputType.TYPE_CLASS_NUMBER
            imeOptions = EditorInfo.IME_ACTION_DONE
            setSelectAllOnFocus(true)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#0D1117"))
                setStroke(dp(1.5f.roundToInt()), Color.parseColor("#58A6FF"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(48)
            ).apply {
                bottomMargin = dp(10)
            }
        }

        // Dải nút chọn nhanh (Quick chips)
        val chipScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(14)
            }
        }
        val chipRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val baseOvr = if (currentCardOvr >= 50) currentCardOvr else 108
        val quickList = if (forBuy) {
            listOf(0, baseOvr, baseOvr + 2, baseOvr + 5, baseOvr + 10, baseOvr + 15, baseOvr + 18, baseOvr + 20)
                .filter { it == 0 || it <= UpgradeConfig.MAX_BUY_OVR }.distinct()
        } else {
            listOf(baseOvr, baseOvr + 1, baseOvr + 2, baseOvr + 3, baseOvr + 4, 110, 112, 115).distinct()
        }
        for (v in quickList) {
            val chip = TextView(context).apply {
                isClickable = true
                isFocusable = false
                text = if (v == 0) "Tắt" else if (v == baseOvr) "$v (+0)" else if (v <= baseOvr + 5 || forBuy) "$v (+${v - baseOvr})" else "$v"
                textSize = 11f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(Color.parseColor("#58A6FF"))
                setPadding(dp(8), dp(4), dp(8), dp(4))
                background = GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(Color.parseColor("#21262D"))
                    setStroke(dp(1), Color.parseColor("#30363D"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = dp(6)
                }
                setOnClickListener {
                    inputField.setText(v.toString())
                    inputField.setSelection(inputField.text.length)
                }
            }
            chipRow.addView(chip)
        }
        chipScroll.addView(chipRow)

        // Hàng nút [Hủy] và [Lưu & Áp Dụng]
        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(38)
            )
        }

        val btnCancel = Button(context).apply {
            text = "Hủy"
            textSize = 12.5f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            isAllCaps = false
            background = createRoundedBg("#30363D", 10)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                dismissCeilingInputDialog()
            }
        }

        val btnConfirm = Button(context).apply {
            text = "Lưu & Áp Dụng"
            textSize = 12.5f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            isAllCaps = false
            background = createRoundedBg("#238636", 10)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.4f)
            setOnClickListener {
                val textVal = inputField.text.toString()
                val (ok, msg) = if (forBuy) config.setBuyOvrCapFromInput(textVal)
                else config.setCeilingFromInput(textVal, getLastDetectedOvr())
                if (ok) {
                    if (!forBuy) listener.onUserUpdatedCeiling()
                    val cardOvr = getLastDetectedOvr()
                    btnOvrDelta?.text = "🛡️ ${config.getFodderCeilingLabel(cardOvr, getSessionMaxOvr())}"
                    updateStatus(msg)
                    dismissCeilingInputDialog()
                    refreshFromConfig()
                } else {
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }

        inputField.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_GO) {
                btnConfirm.performClick()
                true
            } else false
        }

        btnRow.addView(btnCancel)
        btnRow.addView(btnConfirm)

        dialogContainer.addView(title)
        dialogContainer.addView(helper)
        dialogContainer.addView(inputField)
        dialogContainer.addView(chipScroll)
        dialogContainer.addView(btnRow)

        runCatching {
            windowManager.addView(dialogContainer, params)
            inputDialogView = dialogContainer
            inputField.requestFocus()
            inputField.postDelayed({
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(inputField, InputMethodManager.SHOW_IMPLICIT)
            }, 120L)
        }
    }

    fun dismissCeilingInputDialog() {
        inputDialogView?.let { view ->
            runCatching {
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(view.windowToken, 0)
                windowManager.removeView(view)
            }
        }
        inputDialogView = null
    }

    /** Ẩn tạm thời khi chụp màn hình nhưng không bật lại nếu người dùng đã chủ động đóng menu. */
    fun setTemporarilyHidden(hidden: Boolean) {
        if (isHiddenByUser) return
        floatingRoot?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
        inputDialogView?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
    }

    fun hideByUser() {
        isHiddenByUser = true
        dismissCeilingInputDialog()
        floatingRoot?.visibility = View.GONE
    }

    fun showByUser() {
        isHiddenByUser = false
        if (floatingRoot == null) {
            createIfNeeded()
        } else {
            floatingRoot?.visibility = View.VISIBLE
        }
    }

    fun isVisible(): Boolean {
        return !isHiddenByUser && floatingRoot != null && floatingRoot?.visibility == View.VISIBLE
    }

    fun destroy() {
        dismissCeilingInputDialog()
        floatingRoot?.let {
            runCatching { windowManager.removeView(it) }
        }
        floatingRoot = null
    }
}