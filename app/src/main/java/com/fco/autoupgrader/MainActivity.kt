package com.fco.autoupgrader

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var config: UpgradeConfig
    private lateinit var tvServiceStatus: TextView
    private lateinit var tvSavedTemplates: TextView
    private var btnOverlayToggleRef: Button? = null
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        config = UpgradeConfig(this)
        setContentView(buildMainUi())
    }

    override fun onDestroy() {
        super.onDestroy()
        uiScope.cancel()
    }

    override fun onResume() {
        super.onResume()
        refreshServiceState()
    }

    @SuppressLint("SetTextI18n")
    private fun refreshServiceState() {
        val active = isAccessibilityServiceEnabled()
        if (active) {
            tvServiceStatus.text = "🟢 TRẠNG THÁI: ĐANG HOẠT ĐỘNG (BẢO VỆ BP & OVR)\nMenu nổi sẵn sàng! Thêm từng phôi và kiểm tra thanh sau mỗi lần."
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
            text = "Thêm phôi đến khi đủ thanh | Thanh đầy không bảo đảm nâng cấp thành công"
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

        // CARD 1: TRẦN OVR PHÔI (Đồng bộ trực tiếp với Menu Nổi)
        val ceilingCard = makeCardLayout()
        ceilingCard.addView(makeSectionTitle("🛡️ Trần OVR Phôi Cho Phép"))
        val tvCeilingDesc = TextView(this).apply {
            text = "Hiện tại: ${config.getFodderCeilingLabel(0)} (Chọn chênh lệch so với OVR thẻ đang đập, hoặc nhập OVR cố định trên Menu Nổi):"
            textSize = 13f
            setTextColor(Color.parseColor("#8B949E"))
            setPadding(0, 0, 0, 14)
        }
        ceilingCard.addView(tvCeilingDesc)

        val deltaOptions = UpgradeConfig.FODDER_DELTA_PRESETS.map { d ->
            d to if (d == 0) "Bằng thẻ (+0)" else "Thẻ +$d"
        }
        val selectedDelta = if (config.customMaxFodderOvr in 50..140) -1 else config.maxFodderOvrDelta
        ceilingCard.addView(
            makeOptionChipGroup(
                options = deltaOptions,
                selected = selectedDelta
            ) { delta ->
                config.maxFodderOvrDelta = delta
                config.customMaxFodderOvr = 0
                tvCeilingDesc.text = "Hiện tại: ${config.getFodderCeilingLabel(0)} (Chọn chênh lệch so với OVR thẻ đang đập, hoặc nhập OVR cố định trên Menu Nổi):"
                AutoUpgradeService.instance?.refreshUiFromConfig()
                Toast.makeText(
                    this,
                    "Đã đặt ${config.getFodderCeilingLabel(0)}",
                    Toast.LENGTH_SHORT
                ).show()
            }
        )
        container.addView(ceilingCard)

        // CARD 2: CÁC BỘ LỌC BẢO VỆ & MỤC TIÊU (Dạng nút bấm / Chip tích chọn)
        val filterCard = makeCardLayout()
        filterCard.addView(makeSectionTitle("🛡️ Cài Đặt Giới Hạn & Đích Dừng (Bấm để tích chọn)"))

        // 1. Giới hạn Giá BP tối đa
        fun formatMaxBpLabel(bp: Long): String {
            val hardCap = UpgradeConfig.computeHardMaxBp(bp)
            return "💰 Giá phôi: <= ${FodderSafetyScanner.formatBpShort(bp)} (Trần tự mua: <= ${FodderSafetyScanner.formatBpShort(hardCap)})"
        }
        val tvMaxBpLabel = TextView(this).apply {
            text = formatMaxBpLabel(config.maxFodderBp)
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
                tvMaxBpLabel.text = formatMaxBpLabel(selectedBp)
                AutoUpgradeService.instance?.refreshUiFromConfig()
            }
        )

        // 2. Cấp thẻ đích dừng (+2..+13)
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
            text = "🟢 Bắt buộc đạt Full 5 vạch xanh lá  mới bấm Nâng Cấp"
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

        val tvBpProtLabel = TextView(this).apply {
            val statusStr = if (config.enableBpProtectionForHighLevel) "Từ +${config.bpProtectionMinLevel}" else "TẮT"
            text = "🛡️ Bảo vệ cấp độ bằng BP (100%): $statusStr"
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#3FB950"))
            setPadding(0, 14, 0, 8)
        }
        filterCard.addView(tvBpProtLabel)

        val bpProtOptions = listOf(
            5 to "Từ +5",
            6 to "Từ +6",
            7 to "Từ +7",
            8 to "Từ +8",
            0 to "Tắt"
        )
        val selectedBpProt = if (config.enableBpProtectionForHighLevel) config.bpProtectionMinLevel else 0
        filterCard.addView(
            makeOptionChipGroup(
                options = bpProtOptions,
                selected = selectedBpProt
            ) { minLvl ->
                if (minLvl == 0) {
                    config.enableBpProtectionForHighLevel = false
                    tvBpProtLabel.text = "🛡️ Bảo vệ cấp độ bằng BP (100%): TẮT"
                } else {
                    config.enableBpProtectionForHighLevel = true
                    config.bpProtectionMinLevel = minLvl
                    tvBpProtLabel.text = "🛡️ Bảo vệ cấp độ bằng BP (100%): Từ +$minLvl"
                }
                AutoUpgradeService.instance?.refreshUiFromConfig()
            }
        )
        container.addView(filterCard)

        // CARD 3: THÔNG BÁO TELEGRAM
        val telegramCard = makeCardLayout()
        telegramCard.addView(makeSectionTitle("✈️ Thông Báo Telegram"))

        val cbTelegram = CheckBox(this).apply {
            text = "Báo Telegram khi nâng cấp thành công & chi phí mỗi 10 lần thất bại"
            textSize = 13.5f
            setTextColor(Color.parseColor("#58A6FF"))
            isChecked = config.telegramEnabled
            setPadding(8, 6, 8, 12)
            setOnCheckedChangeListener { _, checked ->
                config.telegramEnabled = checked
            }
        }
        telegramCard.addView(cbTelegram)

        val tvTokenLabel = TextView(this).apply {
            text = "Bot Token (từ @BotFather):"
            textSize = 13f
            setTextColor(Color.parseColor("#C9D1D9"))
            setPadding(0, 4, 0, 6)
        }
        telegramCard.addView(tvTokenLabel)

        val etBotToken = makeStyledInput(
            hintText = "123456789:ABCdefGHIjklMNOpqrs...",
            initialText = config.telegramBotToken
        )
        telegramCard.addView(etBotToken)

        val tvChatIdLabel = TextView(this).apply {
            text = "Chat ID (tài khoản hoặc nhóm nhận tin):"
            textSize = 13f
            setTextColor(Color.parseColor("#C9D1D9"))
            setPadding(0, 14, 0, 6)
        }
        telegramCard.addView(tvChatIdLabel)

        val etChatId = makeStyledInput(
            hintText = "VD: 123456789 hoặc bấm Tự lấy Chat ID",
            initialText = config.telegramChatId
        )
        telegramCard.addView(etChatId)

        val tvThreadIdLabel = TextView(this).apply {
            text = "Topic / Thread ID (tuỳ chọn, cho nhóm có Topic):"
            textSize = 13f
            setTextColor(Color.parseColor("#C9D1D9"))
            setPadding(0, 14, 0, 6)
        }
        telegramCard.addView(tvThreadIdLabel)

        val etThreadId = makeStyledInput(
            hintText = "Để trống nếu chat cá nhân / nhóm thường (VD: 42)",
            initialText = config.telegramThreadId
        )
        telegramCard.addView(etThreadId)

        val tvTelegramStatus = TextView(this).apply {
            val topicSuffix = if (config.telegramThreadId.isNotEmpty()) " (Topic: ${config.telegramThreadId})" else ""
            text = if (config.isTelegramReady()) {
                "✅ Đã cấu hình sẵn sàng gửi về Chat ID: ${config.telegramChatId}$topicSuffix"
            } else {
                "Mẹo: Dán Bot Token, mở Telegram nhắn /start cho bot rồi bấm \"Tự lấy Chat ID\"."
            }
            textSize = 12.5f
            setTextColor(
                Color.parseColor(if (config.isTelegramReady()) "#3FB950" else "#8B949E")
            )
            setPadding(0, 12, 0, 14)
        }
        telegramCard.addView(tvTelegramStatus)

        val telegramBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val btnAutoChatId = Button(this).apply {
            text = "🔍 Tự lấy Chat ID"
            isAllCaps = false
            textSize = 13f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(16, 18, 16, 18)
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            ).apply {
                marginEnd = 12
            }
            background = GradientDrawable().apply {
                cornerRadius = 16f
                setColor(Color.parseColor("#1F6FEB"))
            }
            setOnClickListener {
                val token = etBotToken.text.toString().trim()
                config.telegramBotToken = token
                tvTelegramStatus.text = "⏳ Đang dò Chat ID từ bot..."
                tvTelegramStatus.setTextColor(Color.parseColor("#D29922"))
                isEnabled = false
                uiScope.launch {
                    val (info, msg) = TelegramNotifier.fetchLatestChatId(token)
                    isEnabled = true
                    if (info != null) {
                        etChatId.setText(info.chatId)
                        config.telegramChatId = info.chatId
                        etThreadId.setText(info.threadId)
                        config.telegramThreadId = info.threadId
                        config.telegramEnabled = true
                        cbTelegram.isChecked = true
                        tvTelegramStatus.text = "✅ $msg"
                        tvTelegramStatus.setTextColor(Color.parseColor("#3FB950"))
                    } else {
                        tvTelegramStatus.text = "⚠️ $msg"
                        tvTelegramStatus.setTextColor(Color.parseColor("#F85149"))
                    }
                }
            }
        }
        telegramBtnRow.addView(btnAutoChatId)

        val btnSaveAndTest = Button(this).apply {
            text = "💾 Lưu & Gửi thử"
            isAllCaps = false
            textSize = 13f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(16, 18, 16, 18)
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            )
            background = GradientDrawable().apply {
                cornerRadius = 16f
                setColor(Color.parseColor("#238636"))
            }
            setOnClickListener {
                val token = etBotToken.text.toString().trim()
                val chatId = etChatId.text.toString().trim()
                val threadId = etThreadId.text.toString().trim()
                config.telegramBotToken = token
                config.telegramChatId = chatId
                config.telegramThreadId = threadId
                if (token.isNotEmpty() && chatId.isNotEmpty()) {
                    config.telegramEnabled = true
                    cbTelegram.isChecked = true
                }
                tvTelegramStatus.text = "⏳ Đang gửi tin nhắn thử tới Telegram..."
                tvTelegramStatus.setTextColor(Color.parseColor("#D29922"))
                isEnabled = false
                uiScope.launch {
                    val testText = "✅ Kết nối FCO Auto Đập Thẻ thành công!\n" +
                        "Bot sẽ tự động báo về đây mỗi khi nâng cấp thẻ thành công.\n" +
                        "🕒 ${TelegramNotifier.formatCurrentTime()}"
                    val res = TelegramNotifier.sendMessage(token, chatId, testText, threadId)
                    isEnabled = true
                    if (res.success) {
                        tvTelegramStatus.text = "✅ ${res.message}"
                        tvTelegramStatus.setTextColor(Color.parseColor("#3FB950"))
                        Toast.makeText(this@MainActivity, "Đã lưu & gửi thử Telegram thành công!", Toast.LENGTH_SHORT).show()
                    } else {
                        tvTelegramStatus.text = "❌ ${res.message}"
                        tvTelegramStatus.setTextColor(Color.parseColor("#F85149"))
                    }
                }
            }
        }
        telegramBtnRow.addView(btnSaveAndTest)
        telegramCard.addView(telegramBtnRow)

        val btnResetCostStats = Button(this).apply {
            text = "🔄 Reset bộ đếm chi phí & lần đập"
            isAllCaps = false
            textSize = 13f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(16, 18, 16, 18)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = 14
            }
            background = GradientDrawable().apply {
                cornerRadius = 16f
                setColor(Color.parseColor("#30363D"))
            }
            setOnClickListener {
                SharedPrefsCostTrackerStore(this@MainActivity).clear()
                AutoUpgradeService.instance?.resetCostTracker()
                Toast.makeText(
                    this@MainActivity,
                    "Đã reset bộ đếm chi phí & số lần nâng cấp về 0.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        telegramCard.addView(btnResetCostStats)
        container.addView(telegramCard)

        // CARD 4: TEMPLATES & OCR
        val tplCard = makeCardLayout()
        tplCard.addView(makeSectionTitle("📸 Bộ Nhận Diện Cấp Thẻ (OCR + Mẫu Ảnh)"))

        tvSavedTemplates = TextView(this).apply {
            textSize = 13.5f
            setTextColor(Color.parseColor("#C9D1D9"))
            setPadding(0, 8, 0, 16)
        }
        tplCard.addView(tvSavedTemplates)

        val btnResetTpl = Button(this).apply {
            text = "♻️ Khôi phục mẫu ảnh mặc định (+1..+13)"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                cornerRadius = 16f
                setColor(Color.parseColor("#6E7681"))
            }
            setOnClickListener {
                config.resetTemplatesToDefaults()
                refreshServiceState()
                Toast.makeText(this@MainActivity, "Đã khôi phục bộ mẫu ảnh chuẩn +1..+13!", Toast.LENGTH_SHORT).show()
            }
        }
        tplCard.addView(btnResetTpl)
        container.addView(tplCard)

        scroll.addView(container)
        return scroll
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

    private fun makeStyledInput(hintText: String, initialText: String): EditText {
        return EditText(this).apply {
            setText(initialText)
            hint = hintText
            textSize = 13.5f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#6E7681"))
            setPadding(24, 20, 24, 20)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            background = GradientDrawable().apply {
                cornerRadius = 14f
                setColor(Color.parseColor("#0D1117"))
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
