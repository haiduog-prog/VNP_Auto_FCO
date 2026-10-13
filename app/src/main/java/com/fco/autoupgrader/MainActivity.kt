package com.fco.autoupgrader

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private lateinit var config: UpgradeConfig
    private lateinit var tvServiceStatus: TextView
    private lateinit var tvSavedTemplates: TextView
    private var btnOverlayToggleRef: Button? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        config = UpgradeConfig(this)
        setContentView(buildMainUi())
    }

    override fun onResume() {
        super.onResume()
        refreshServiceState()
    }

    @SuppressLint("SetTextI18n")
    private fun refreshServiceState() {
        val active = isAccessibilityServiceEnabled()
        if (active) {
            tvServiceStatus.text = "🟢 TRẠNG THÁI: ĐANG HOẠT ĐỘNG (BẢO VỆ BP & OVR)\nMenu nổi sẵn sàng! Tự động chọn 5 phôi chuẩn 5 vạch (1 con = 1 vạch exp)."
            tvServiceStatus.setTextColor(Color.parseColor("#3FB950"))
        } else {
            tvServiceStatus.text = "🔴 TRẠNG THÁI: CHƯA BẬT QUYỀN TRỢ NĂNG\nBấm nút bên dưới -> Tìm 'FCO Auto Đập Thẻ (Trợ năng)' -> Gạt Bật."
            tvServiceStatus.setTextColor(Color.parseColor("#F85149"))
        }

        btnOverlayToggleRef?.let { btn ->
            val isVis = AutoUpgradeService.instance?.isOverlayVisible() == true
            btn.text = if (isVis) "🔴 TẮT HẲN MENU NỔI (OVERLAY)" else "🟢 BẬT MENU NỔI (OVERLAY)"
            (btn.background as? GradientDrawable)?.setColor(
                Color.parseColor(if (isVis) "#DA3633" else "#1F6FEB")
            )
        }

        val saved = config.getSavedTemplateLevels()
        tvSavedTemplates.text = if (saved.isEmpty()) {
            "Mẫu ảnh đã lưu: Đang dùng OCR tự động đọc số +1..+8."
        } else {
            "Mẫu ảnh đã lưu (${saved.size} cấp): " + saved.joinToString(", ") { "+$it" }
        }
        AutoUpgradeService.instance?.refreshUiFromConfig()
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        if (AutoUpgradeService.instance != null) return true
        val expected = "$packageName/${AutoUpgradeService::class.java.canonicalName}"
        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabledServices.contains(expected)
    }

    @SuppressLint("SetTextI18n")
    private fun buildMainUi(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0D1117"))
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 48, 40, 64)
        }

        val title = TextView(this).apply {
            text = "🛡️ FCO Auto Đập Thẻ (Bảo Vệ BP & OVR)"
            textSize = 21f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#58A6FF"))
        }
        container.addView(title)

        val subtitle = TextView(this).apply {
            text = "Chuẩn 5 con = 5 vạch exp (100% full xanh lá) | Tích chọn nhanh, không cần kéo thanh trượt"
            textSize = 13f
            setTextColor(Color.parseColor("#8B949E"))
            setPadding(0, 6, 0, 24)
        }
        container.addView(subtitle)

        val statusCard = makeCardLayout()
        tvServiceStatus = TextView(this).apply {
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 0, 0, 18)
        }
        statusCard.addView(tvServiceStatus)

        val btnOpenAcc = Button(this).apply {
            text = "⚙️ BẬT / MỞ CÀI ĐẶT TRỢ NĂNG (ACCESSIBILITY)"
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 24, 0, 24)
            background = GradientDrawable().apply {
                cornerRadius = 18f
                setColor(Color.parseColor("#238636"))
            }
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }
        statusCard.addView(btnOpenAcc)

        val btnToggleOverlay = Button(this).apply {
            val isVis = AutoUpgradeService.instance?.isOverlayVisible() == true
            text = if (isVis) "🔴 TẮT HẲN MENU NỔI (OVERLAY)" else "🟢 BẬT MENU NỔI (OVERLAY)"
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 20, 0, 20)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = 20
            }
            background = GradientDrawable().apply {
                cornerRadius = 16f
                setColor(Color.parseColor(if (isVis) "#DA3633" else "#1F6FEB"))
            }
            setOnClickListener {
                val service = AutoUpgradeService.instance
                if (service != null) {
                    if (service.isOverlayVisible()) {
                        service.hideOverlay()
                        text = "🟢 BẬT MENU NỔI (OVERLAY)"
                        (background as? GradientDrawable)?.setColor(Color.parseColor("#1F6FEB"))
                        Toast.makeText(this@MainActivity, "Đã tắt hẳn Menu Nổi", Toast.LENGTH_SHORT).show()
                    } else {
                        service.showOverlay()
                        text = "🔴 TẮT HẲN MENU NỔI (OVERLAY)"
                        (background as? GradientDrawable)?.setColor(Color.parseColor("#DA3633"))
                        Toast.makeText(this@MainActivity, "Đã bật lại Menu Nổi trên màn hình", Toast.LENGTH_SHORT).show()
                    }
                } else {
                    Toast.makeText(this@MainActivity, "Cần bật Quyền Trợ Năng trước để chạy dịch vụ!", Toast.LENGTH_LONG).show()
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
            }
        }
        btnOverlayToggleRef = btnToggleOverlay
        statusCard.addView(btnToggleOverlay)
        container.addView(statusCard)

        // CARD 1: CHIẾN THUẬT PHÔI OVR (Mỗi con 1 vạch exp / 5 con 5 vạch / Dải OVR)
        val strategyCard = makeCardLayout()
        strategyCard.addView(makeSectionTitle("🎯 Chiến Thuật Chọn Phôi (Mỗi con 1 vạch exp)"))
        val tvStrategyDesc = TextView(this).apply {
            text = "Chọn chiến thuật để tool tự động lọc OVR trong kho hoặc mua số lượng lớn:"
            textSize = 13f
            setTextColor(Color.parseColor("#8B949E"))
            setPadding(0, 0, 0, 16)
        }
        strategyCard.addView(tvStrategyDesc)

        strategyCard.addView(
            makeStrategyOptionGroup(
                strategies = UpgradeConfig.FODDER_STRATEGIES,
                selected = config.fodderOvrPresetIndex
            ) { selectedStrategy ->
                config.fodderOvrPresetIndex = selectedStrategy
                AutoUpgradeService.instance?.refreshUiFromConfig()
                Toast.makeText(
                    this,
                    "Đã chọn: ${config.getFodderOvrPresetLabel()}",
                    Toast.LENGTH_SHORT
                ).show()
            }
        )
        container.addView(strategyCard)

        // CARD 2: CÁC BỘ LỌC BẢO VỆ & MỤC TIÊU (Dạng nút bấm / Chip tích chọn)
        val filterCard = makeCardLayout()
        filterCard.addView(makeSectionTitle("🛡️ Cài Đặt Giới Hạn & Đích Dừng (Bấm để tích chọn)"))

        // 1. Giới hạn Giá BP tối đa
        val tvMaxBpLabel = TextView(this).apply {
            text = "💰 Giá BP tối đa mỗi thẻ phôi: <= ${FodderSafetyScanner.formatBpShort(config.maxFodderBp)}"
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#F0883E"))
            setPadding(0, 6, 0, 8)
        }
        filterCard.addView(tvMaxBpLabel)

        val bpOptions = UpgradeConfig.BP_PRESETS.map { bp ->
            bp to FodderSafetyScanner.formatBpShort(bp)
        }
        filterCard.addView(
            makeOptionChipGroup(
                options = bpOptions,
                selected = config.maxFodderBp
            ) { selectedBp ->
                config.maxFodderBp = selectedBp
                tvMaxBpLabel.text = "💰 Giá BP tối đa mỗi thẻ phôi: <= ${FodderSafetyScanner.formatBpShort(selectedBp)}"
                AutoUpgradeService.instance?.refreshUiFromConfig()
            }
        )

        // 2. Cấp thẻ đích dừng (+2..+8)
        val tvTargetLabel = TextView(this).apply {
            text = "🎯 Đích dừng: +${config.targetLevel} (Tự dừng ngay khi nâng thành công)"
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(0, 18, 0, 8)
        }
        filterCard.addView(tvTargetLabel)

        val targetOptions = UpgradeConfig.TARGET_LEVEL_PRESETS.map { lvl ->
            lvl to "+$lvl"
        }
        filterCard.addView(
            makeOptionChipGroup(
                options = targetOptions,
                selected = config.targetLevel
            ) { selectedLevel ->
                config.targetLevel = selectedLevel
                tvTargetLabel.text = "🎯 Đích dừng: +$selectedLevel (Tự dừng ngay khi nâng thành công)"
                AutoUpgradeService.instance?.refreshUiFromConfig()
            }
        )

        // 3. Chế độ Tự Mua Phôi
        val tvBuyLabel = TextView(this).apply {
            text = "🛒 Chế độ Tự Mua Phôi khi thiếu:"
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#58A6FF"))
            setPadding(0, 18, 0, 8)
        }
        filterCard.addView(tvBuyLabel)

        val buyOptions = listOf(
            UpgradeConfig.AUTO_BUY_WHEN_SHORT to "Khi thiếu (Mua bù)",
            UpgradeConfig.AUTO_BUY_ALWAYS to "Luôn mua mới",
            UpgradeConfig.AUTO_BUY_OFF to "Tắt tự mua (Chỉ kho)"
        )
        filterCard.addView(
            makeOptionChipGroup(
                options = buyOptions,
                selected = config.autoBuyMode
            ) { selectedBuyMode ->
                config.autoBuyMode = selectedBuyMode
                AutoUpgradeService.instance?.refreshUiFromConfig()
            }
        )

        // 4. Bắt buộc Full 5 vạch xanh lá
        val cbFullGauge = CheckBox(this).apply {
            text = "🟢 Bắt buộc đạt Full 5 vạch xanh lá (100%) mới bấm Nâng Cấp"
            textSize = 13.5f
            setTextColor(Color.parseColor("#3FB950"))
            isChecked = config.requireFullGauge
            setPadding(8, 20, 8, 8)
            setOnCheckedChangeListener { _, checked ->
                config.requireFullGauge = checked
                AutoUpgradeService.instance?.refreshUiFromConfig()
            }
        }
        filterCard.addView(cbFullGauge)

        val cbSafety = CheckBox(this).apply {
            text = "🛡️ Tự dừng an toàn nếu không thấy ô Cấp thẻ hoặc hết phôi hợp lệ"
            textSize = 13.5f
            setTextColor(Color.WHITE)
            isChecked = config.safetyStopOnUnknown
            setPadding(8, 8, 8, 12)
            setOnCheckedChangeListener { _, checked ->
                config.safetyStopOnUnknown = checked
            }
        }
        filterCard.addView(cbSafety)
        container.addView(filterCard)

        // CARD 3: TEMPLATES & OCR
        val tplCard = makeCardLayout()
        tplCard.addView(makeSectionTitle("📸 Bộ Nhận Diện Cấp Thẻ (OCR + Mẫu Ảnh)"))

        tvSavedTemplates = TextView(this).apply {
            textSize = 13.5f
            setTextColor(Color.parseColor("#C9D1D9"))
            setPadding(0, 8, 0, 16)
        }
        tplCard.addView(tvSavedTemplates)

        val btnClearTpl = Button(this).apply {
            text = "🗑️ Xóa các mẫu ảnh đã lưu"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = 16f
                setColor(Color.parseColor("#6E7681"))
            }
            setOnClickListener {
                config.clearAllTemplates()
                refreshServiceState()
                Toast.makeText(this@MainActivity, "Đã xóa toàn bộ mẫu ảnh!", Toast.LENGTH_SHORT).show()
            }
        }
        tplCard.addView(btnClearTpl)
        container.addView(tplCard)

        scroll.addView(container)
        return scroll
    }

    private fun makeStrategyOptionGroup(
        strategies: List<Pair<Int, String>>,
        selected: Int,
        onSelected: (Int) -> Unit
    ): View {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val rows = mutableListOf<LinearLayout>()

        fun updateSelected(currentIdx: Int) {
            for ((idx, opt) in strategies.withIndex()) {
                val card = rows.getOrNull(idx) ?: continue
                val isSel = opt.first == currentIdx
                val tvText = card.getChildAt(0) as? TextView
                val tvCheck = card.getChildAt(1) as? TextView
                tvText?.setTextColor(if (isSel) Color.WHITE else Color.parseColor("#8B949E"))
                tvText?.setTypeface(tvText.typeface, if (isSel) Typeface.BOLD else Typeface.NORMAL)
                tvCheck?.text = if (isSel) "🟢 Đang chọn" else "⚪ Chọn"
                tvCheck?.setTextColor(if (isSel) Color.parseColor("#3FB950") else Color.parseColor("#6E7681"))
                card.background = GradientDrawable().apply {
                    cornerRadius = 18f
                    setColor(if (isSel) Color.parseColor("#1B293E") else Color.parseColor("#161B22"))
                    setStroke(if (isSel) 3 else 1, if (isSel) Color.parseColor("#388BFD") else Color.parseColor("#30363D"))
                }
            }
        }

        for (opt in strategies) {
            val itemRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(28, 22, 28, 22)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = 10
                }
                val tv = TextView(this@MainActivity).apply {
                    text = opt.second
                    textSize = 13.5f
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val check = TextView(this@MainActivity).apply {
                    textSize = 12f
                    setTypeface(typeface, Typeface.BOLD)
                }
                addView(tv)
                addView(check)
                setOnClickListener {
                    onSelected(opt.first)
                    updateSelected(opt.first)
                }
            }
            rows.add(itemRow)
            container.addView(itemRow)
        }
        updateSelected(selected)
        return container
    }

    private fun <T> makeOptionChipGroup(
        options: List<Pair<T, String>>,
        selected: T,
        onSelected: (T) -> Unit
    ): View {
        val horizontalScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 4, 0, 8)
        }
        val buttons = mutableListOf<Button>()

        fun updateStyles(currentVal: T) {
            for ((idx, opt) in options.withIndex()) {
                val btn = buttons.getOrNull(idx) ?: continue
                val isSel = opt.first == currentVal
                btn.setTextColor(if (isSel) Color.WHITE else Color.parseColor("#8B949E"))
                btn.setTypeface(btn.typeface, if (isSel) Typeface.BOLD else Typeface.NORMAL)
                btn.background = GradientDrawable().apply {
                    cornerRadius = 20f
                    setColor(if (isSel) Color.parseColor("#1F6FEB") else Color.parseColor("#21262D"))
                    setStroke(if (isSel) 3 else 1, if (isSel) Color.parseColor("#58A6FF") else Color.parseColor("#30363D"))
                }
            }
        }

        for (opt in options) {
            val btn = Button(this).apply {
                text = opt.second
                textSize = 12.5f
                isAllCaps = false
                includeFontPadding = false
                minHeight = 0
                minimumHeight = 0
                setPadding(32, 18, 32, 18)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginEnd = 14
                }
                setOnClickListener {
                    onSelected(opt.first)
                    updateStyles(opt.first)
                }
            }
            buttons.add(btn)
            row.addView(btn)
        }
        updateStyles(selected)
        horizontalScroll.addView(row)
        return horizontalScroll
    }

    private fun makeCardLayout(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 28, 32, 28)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = 24
            }
            background = GradientDrawable().apply {
                cornerRadius = 24f
                setColor(Color.parseColor("#161B22"))
                setStroke(2, Color.parseColor("#30363D"))
            }
        }
    }

    private fun makeSectionTitle(title: String): TextView {
        return TextView(this).apply {
            text = title
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#58A6FF"))
            setPadding(0, 0, 0, 10)
            gravity = Gravity.START
        }
    }
}
