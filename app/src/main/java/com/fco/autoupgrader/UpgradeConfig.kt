package com.fco.autoupgrader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

class UpgradeConfig(private val context: Context) {

    private val prefs = context.getSharedPreferences("fco_upgrader_v3_prefs", Context.MODE_PRIVATE)
    private val templateDir = File(context.filesDir, "card_templates").apply { mkdirs() }
    private val templateCache = ConcurrentHashMap<Int, Bitmap>()

    var targetLevel: Int
        get() = prefs.getInt("target_level", 5).coerceIn(2, 13)
        set(value) = prefs.edit().putInt("target_level", value.coerceIn(2, 13)).apply()

    // Bật bảo vệ cấp độ nâng bằng BP khi thẻ đang đập >= bpProtectionMinLevel (Mặc định: true)
    var enableBpProtectionForHighLevel: Boolean
        get() = prefs.getBoolean("enable_bp_protection_high_level", true)
        set(value) = prefs.edit().putBoolean("enable_bp_protection_high_level", value).apply()

    // Mốc cấp thẻ bắt đầu bắt buộc bật bảo vệ BP 100% (Mặc định: +5, hỗ trợ +5..+12)
    var bpProtectionMinLevel: Int
        get() = prefs.getInt("bp_protection_min_level", 5).coerceIn(5, 12)
        set(value) = prefs.edit().putInt("bp_protection_min_level", value.coerceIn(5, 12)).apply()

    fun isBpProtectionRequiredFor(cardLevel: Int): Boolean {
        return enableBpProtectionForHighLevel && cardLevel >= bpProtectionMinLevel
    }

    fun getBpProtectionButtonLabel(): String {
        return if (enableBpProtectionForHighLevel) {
            "🛡️ Bảo vệ BP (>=+$bpProtectionMinLevel): BẬT"
        } else {
            "🛡️ Bảo vệ BP: TẮT"
        }
    }

    fun cycleBpProtectionOption() {
        when {
            !enableBpProtectionForHighLevel -> {
                enableBpProtectionForHighLevel = true
                bpProtectionMinLevel = 5
            }
            bpProtectionMinLevel <= 5 -> {
                bpProtectionMinLevel = 8
            }
            else -> {
                enableBpProtectionForHighLevel = false
            }
        }
    }

    var fodderCountPerUpgrade: Int
        get() = prefs.getInt("fodder_count", 5).coerceIn(1, 5)
        set(value) = prefs.edit().putInt("fodder_count", value.coerceIn(1, 5)).apply()

    // Giới hạn Giá BP tối đa cho mỗi thẻ phôi (mặc định 2,000,000 BP = 2M)
    var maxFodderBp: Long
        get() = prefs.getLong("max_fodder_bp", 2_000_000L).coerceIn(100_000L, 500_000_000L)
        set(value) = prefs.edit().putLong("max_fodder_bp", value.coerceIn(100_000L, 500_000_000L)).apply()

    // Chế độ tự mua phôi: 0 = TẮT, 1 = KHI THIẾU (Mặc định), 2 = MUA LUÔN
    var autoBuyMode: Int
        get() = prefs.getInt("auto_buy_mode", AUTO_BUY_WHEN_SHORT).coerceIn(0, 2)
        set(value) = prefs.edit().putInt("auto_buy_mode", value.coerceIn(0, 2)).apply()

    fun getAutoBuyShortLabel(): String {
        return when (autoBuyMode) {
            AUTO_BUY_WHEN_SHORT -> "Khi thiếu"
            AUTO_BUY_ALWAYS -> "Mua luôn"
            else -> "TẮT"
        }
    }

    // Bắt buộc thanh tỉ lệ phải đạt FULL 5 VẠCH XANH LÁ (Mặc định: true)
    var requireFullGauge: Boolean
        get() = prefs.getBoolean("require_full_gauge", true)
        set(value) = prefs.edit().putBoolean("require_full_gauge", value).apply()

    // Trần OVR phôi: Chênh lệch OVR tối đa so với thẻ đang đập (Mặc định +2: ví dụ thẻ 108 -> phôi tối đa 110)
    var maxFodderOvrDelta: Int
        get() = prefs.getInt("max_fodder_ovr_delta", 2).coerceIn(0, 20)
        set(value) = prefs.edit().putInt("max_fodder_ovr_delta", value.coerceIn(0, 20)).apply()

    // OVR phôi tối đa cố định (nếu muốn đặt cứng ví dụ 110, 0 = dùng theo delta)
    var customMaxFodderOvr: Int
        get() = prefs.getInt("custom_max_fodder_ovr", 0).coerceIn(0, 140)
        set(value) = prefs.edit().putInt("custom_max_fodder_ovr", value.coerceIn(0, 140)).apply()

    // Cấp thẻ (+N) tối đa của thẻ được chọn làm phôi. Kết hợp với trần OVR: phôi phải thỏa CẢ HAI điều kiện
    // (OVR không vượt trần OVR và cấp thẻ không vượt mức này). 13 = không giới hạn cấp thẻ (Mặc định).
    var maxFodderCardLevel: Int
        get() = prefs.getInt("max_fodder_card_level", NO_FODDER_LEVEL_LIMIT).coerceIn(1, NO_FODDER_LEVEL_LIMIT)
        set(value) = prefs.edit().putInt("max_fodder_card_level", value.coerceIn(1, NO_FODDER_LEVEL_LIMIT)).apply()

    fun isFodderLevelLimited(): Boolean = maxFodderCardLevel < NO_FODDER_LEVEL_LIMIT

    fun getFodderLevelCapLabel(): String {
        return if (isFodderLevelLimited()) "🃏 Thẻ phôi: tối đa +$maxFodderCardLevel" else "🃏 Thẻ phôi: mọi cấp"
    }

    /** Vòng lặp 1..13 (13 = mọi cấp) mỗi lần bấm nút. */
    fun cycleFodderCardLevel() {
        maxFodderCardLevel = if (maxFodderCardLevel >= NO_FODDER_LEVEL_LIMIT) 1 else maxFodderCardLevel + 1
    }

    // OVR tối đa khi MUA phôi ở chợ. 0 = không đặt riêng (mua theo trần phôi, có thể tự nâng trần khi chợ hết hàng).
    // Khi đặt (50..140) thì cả bước tự nâng trần cũng không được vượt mức này.
    var maxBuyOvr: Int
        get() = prefs.getInt("max_buy_ovr", 0).let { if (it in MIN_BUY_OVR..MAX_BUY_OVR) it else 0 }
        set(value) = prefs.edit().putInt("max_buy_ovr", if (value in MIN_BUY_OVR..MAX_BUY_OVR) value else 0).apply()

    fun isBuyOvrLimited(): Boolean = maxBuyOvr in MIN_BUY_OVR..MAX_BUY_OVR

    fun getBuyOvrCapLabel(): String =
        if (isBuyOvrLimited()) "🛒 OVR mua: tối đa $maxBuyOvr" else "🛒 OVR mua: theo trần"

    fun setBuyOvrCapFromInput(input: String): Pair<Boolean, String> {
        val num = input.trim().toIntOrNull() ?: return Pair(false, "Vui lòng nhập số hợp lệ")
        return when {
            num == 0 -> {
                maxBuyOvr = 0
                Pair(true, "Đã bỏ giới hạn OVR riêng khi mua (mua theo trần phôi)")
            }
            num in MIN_BUY_OVR..MAX_BUY_OVR -> {
                maxBuyOvr = num
                Pair(true, "Đã đặt OVR tối đa khi mua: $num")
            }
            else -> Pair(false, "OVR mua phải từ $MIN_BUY_OVR đến $MAX_BUY_OVR (hoặc 0 để tắt)")
        }
    }

    fun getMaxFodderOvr(targetCardOvr: Int): Int {
        if (customMaxFodderOvr in 50..140) {
            return if (targetCardOvr >= 50) maxOf(targetCardOvr, customMaxFodderOvr) else customMaxFodderOvr
        }
        return if (targetCardOvr >= 50) (targetCardOvr + maxFodderOvrDelta).coerceAtMost(140) else 0
    }

    fun getFodderCeilingLabel(targetCardOvr: Int, sessionOverrideMaxOvr: Int = 0): String {
        if (sessionOverrideMaxOvr in 50..140) {
            val baseMax = getMaxFodderOvr(targetCardOvr)
            if (sessionOverrideMaxOvr > baseMax) {
                return "Trần: $sessionOverrideMaxOvr (tạm nâng)"
            }
        }
        return if (customMaxFodderOvr in 50..140) {
            "Trần: $customMaxFodderOvr"
        } else if (targetCardOvr >= 50) {
            val maxOvr = (targetCardOvr + maxFodderOvrDelta).coerceAtMost(140)
            "Trần: $maxOvr (+${maxFodderOvrDelta})"
        } else {
            "Trần: Thẻ +$maxFodderOvrDelta"
        }
    }

    fun setCeilingFromInput(input: String, currentCardOvr: Int): Pair<Boolean, String> {
        val trimmed = input.trim()
        val num = trimmed.toIntOrNull() ?: return Pair(false, "Vui lòng nhập số hợp lệ")
        return when {
            num in 0..20 -> {
                maxFodderOvrDelta = num
                customMaxFodderOvr = 0
                val target = if (currentCardOvr >= 50) (currentCardOvr + num).coerceAtMost(140) else 0
                val desc = if (target > 0) "Thẻ +$num (OVR tối đa $target)" else "Thẻ +$num"
                Pair(true, "Đã đặt mức trần phôi: $desc")
            }
            num in 50..140 -> {
                customMaxFodderOvr = num
                Pair(true, "Đã đặt mức trần phôi: OVR $num")
            }
            else -> Pair(false, "OVR trần phải từ 50 đến 140 (hoặc 0..20 cho Thẻ +N)")
        }
    }

    fun getMinMaxOvrForTarget(targetCardOvr: Int): Pair<Int, Int> {
        if (targetCardOvr < 50) return 0 to 0 // Chưa đọc OVR: không tự gán giá trị để chọn/mua phôi.
        val baseOvr = targetCardOvr
        val maxOvr = getMaxFodderOvr(baseOvr)
        return Pair(baseOvr, maxOvr)
    }

    fun getGaugeModeLabel(): String {
        return if (requireFullGauge) "🟢 Full 5 vạch" else "⚡ ${fodderCountPerUpgrade} phôi"
    }

    var stepDelayMs: Long
        get() = prefs.getLong("step_delay_ms", 850L).coerceIn(300L, 5000L)
        set(value) = prefs.edit().putLong("step_delay_ms", value.coerceIn(300L, 5000L)).apply()

    var postUpgradeWaitMs: Long
        get() = prefs.getLong("post_upgrade_wait_ms", 2800L).coerceIn(1000L, 8000L)
        set(value) = prefs.edit().putLong("post_upgrade_wait_ms", value.coerceIn(1000L, 8000L)).apply()

    var safetyStopOnUnknown: Boolean
        get() = prefs.getBoolean("safety_stop_unknown", true)
        set(value) = prefs.edit().putBoolean("safety_stop_unknown", value).apply()

    private val hasDefaultTelegramConfig: Boolean
        get() = BuildConfig.DEFAULT_TELEGRAM_BOT_TOKEN.isNotBlank() &&
            BuildConfig.DEFAULT_TELEGRAM_CHAT_ID.isNotBlank()

    var telegramEnabled: Boolean
        get() = prefs.getBoolean("telegram_enabled", hasDefaultTelegramConfig)
        set(value) = prefs.edit().putBoolean("telegram_enabled", value).apply()

    var telegramBotToken: String
        get() = prefs.getString("telegram_bot_token", BuildConfig.DEFAULT_TELEGRAM_BOT_TOKEN)?.trim().orEmpty()
        set(value) = prefs.edit().putString("telegram_bot_token", value.trim()).apply()

    var telegramChatId: String
        get() = prefs.getString("telegram_chat_id", BuildConfig.DEFAULT_TELEGRAM_CHAT_ID)?.trim().orEmpty()
        set(value) = prefs.edit().putString("telegram_chat_id", value.trim()).apply()

    var telegramThreadId: String
        get() = prefs.getString("telegram_thread_id", BuildConfig.DEFAULT_TELEGRAM_THREAD_ID)?.trim().orEmpty()
        set(value) = prefs.edit().putString("telegram_thread_id", value.trim()).apply()

    fun isTelegramReady(): Boolean {
        return telegramEnabled && telegramBotToken.isNotBlank() && telegramChatId.isNotBlank()
    }

    fun getRoiNormalized(): RectF {
        val left = prefs.getFloat("roi_left", 0.818f)
        val top = prefs.getFloat("roi_top", 0.217f)
        val width = prefs.getFloat("roi_width", 0.092f)
        val height = prefs.getFloat("roi_height", 0.030f)
        return RectF(left, top, (left + width).coerceAtMost(0.99f), (top + height).coerceAtMost(0.99f))
    }

    fun setRoiNormalized(left: Float, top: Float, width: Float, height: Float) {
        prefs.edit()
            .putFloat("roi_left", left.coerceIn(0.01f, 0.96f))
            .putFloat("roi_top", top.coerceIn(0.01f, 0.96f))
            .putFloat("roi_width", width.coerceIn(0.02f, 0.35f))
            .putFloat("roi_height", height.coerceIn(0.015f, 0.30f))
            .apply()
    }

    fun resetPositionsToFcoPortraitDefault() {
        prefs.edit()
            .putFloat("roi_left", 0.818f)
            .putFloat("roi_top", 0.217f)
            .putFloat("roi_width", 0.092f)
            .putFloat("roi_height", 0.030f)
            .putFloat("pt_${KEY_OPEN_FODDER_SLOT}_x", 0.184f)
            .putFloat("pt_${KEY_OPEN_FODDER_SLOT}_y", 0.678f)
            .putFloat("pt_${KEY_FIRST_FODDER_CHECK}_x", 0.943f)
            .putFloat("pt_${KEY_FIRST_FODDER_CHECK}_y", 0.588f)
            .putFloat("pt_${KEY_BOTTOM_ACTION_BTN}_x", 0.500f)
            .putFloat("pt_${KEY_BOTTOM_ACTION_BTN}_y", 0.968f)
            .putFloat("pt_${KEY_POPUP_CONFIRM}_x", 0.640f)
            .putFloat("pt_${KEY_POPUP_CONFIRM}_y", 0.575f)
            .apply()
    }

    fun getRoiPixelRect(screenWidth: Int, screenHeight: Int): Rect {
        val norm = getRoiNormalized()
        val l = (norm.left * screenWidth).roundToInt().coerceIn(0, screenWidth - 10)
        val t = (norm.top * screenHeight).roundToInt().coerceIn(0, screenHeight - 10)
        val r = (norm.right * screenWidth).roundToInt().coerceIn(l + 10, screenWidth)
        val b = (norm.bottom * screenHeight).roundToInt().coerceIn(t + 10, screenHeight)
        return Rect(l, t, r, b)
    }

    fun getPointNormalized(key: String, defaultX: Float, defaultY: Float): PointF {
        val x = prefs.getFloat("pt_${key}_x", defaultX).coerceIn(0.02f, 0.98f)
        val y = prefs.getFloat("pt_${key}_y", defaultY).coerceIn(0.02f, 0.98f)
        return PointF(x, y)
    }

    fun setPointNormalized(key: String, x: Float, y: Float) {
        prefs.edit()
            .putFloat("pt_${key}_x", x.coerceIn(0.02f, 0.98f))
            .putFloat("pt_${key}_y", y.coerceIn(0.02f, 0.98f))
            .apply()
    }

    fun getOpenFodderSlotPoint(w: Int, h: Int): PointF {
        val p = getPointNormalized(KEY_OPEN_FODDER_SLOT, 0.184f, 0.678f)
        return PointF(p.x * w, p.y * h)
    }

    fun getFirstFodderCheckboxPoint(w: Int, h: Int): PointF {
        val p = getPointNormalized(KEY_FIRST_FODDER_CHECK, 0.943f, 0.588f)
        return PointF(p.x * w, p.y * h)
    }

    fun getBottomActionButtonPoint(w: Int, h: Int): PointF {
        val p = getPointNormalized(KEY_BOTTOM_ACTION_BTN, 0.500f, 0.968f)
        return PointF(p.x * w, p.y * h)
    }

    fun getPopupConfirmPoint(w: Int, h: Int): PointF {
        val p = getPointNormalized(KEY_POPUP_CONFIRM, 0.640f, 0.575f)
        return PointF(p.x * w, p.y * h)
    }

    fun getCloseSheetPoint(w: Int, h: Int): PointF = PointF(0.933f * w, 0.361f * h)

    fun saveTemplateBitmap(level: Int, bitmap: Bitmap): Boolean {
        return try {
            val file = File(templateDir, "level_$level.png")
            FileOutputStream(file).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            templateCache[level] = bitmap.copy(Bitmap.Config.ARGB_8888, false)
            true
        } catch (e: Exception) {
            false
        }
    }

    fun loadTemplateBitmap(level: Int): Bitmap? {
        templateCache[level]?.let { cached ->
            if (!cached.isRecycled) return cached
        }
        val file = File(templateDir, "level_$level.png")
        if (!file.exists()) return null
        val decoded = BitmapFactory.decodeFile(file.absolutePath) ?: return null
        templateCache[level] = decoded
        return decoded
    }

    fun getSavedTemplateLevels(): List<Int> {
        return (1..13).filter { File(templateDir, "level_$it.png").exists() }
    }

    fun seedDefaultTemplatesIfMissing() {
        for (lvl in 1..13) {
            if (!File(templateDir, "level_$lvl.png").exists()) {
                runCatching {
                    context.assets.open("default_level_$lvl.png").use { stream ->
                        val bmp = BitmapFactory.decodeStream(stream)
                        if (bmp != null) {
                            saveTemplateBitmap(lvl, bmp)
                        }
                    }
                }
            }
        }
    }

    fun resetTemplatesToDefaults() {
        templateCache.clear()
        templateDir.listFiles()?.forEach { it.delete() }
        seedDefaultTemplatesIfMissing()
    }

    companion object {
        const val KEY_OPEN_FODDER_SLOT = "open_fodder_slot"
        const val KEY_FIRST_FODDER_CHECK = "first_fodder_check"
        const val KEY_BOTTOM_ACTION_BTN = "bottom_action_btn"
        const val KEY_POPUP_CONFIRM = "popup_confirm"

        /** Mức cấp thẻ phôi tối đa được coi là "không giới hạn" (cấp cao nhất của game). */
        const val NO_FODDER_LEVEL_LIMIT = 13

        const val MIN_BUY_OVR = 50
        const val MAX_BUY_OVR = 140

        /** Giới hạn [ovr] theo OVR tối đa khi mua [cap] (cap ngoài 50..140 = không giới hạn). */
        fun applyBuyOvrCap(ovr: Int, cap: Int): Int =
            if (cap in MIN_BUY_OVR..MAX_BUY_OVR) minOf(ovr, cap) else ovr

        const val AUTO_BUY_OFF = 0
        const val AUTO_BUY_WHEN_SHORT = 1
        const val AUTO_BUY_ALWAYS = 2

        val BP_PRESETS = longArrayOf(
            500_000L,
            1_000_000L,
            2_000_000L,
            3_000_000L,
            5_000_000L,
            10_000_000L,
            15_000_000L,
            20_000_000L,
            25_000_000L,
            30_000_000L,
            50_000_000L
        )

        /** Trần tự mua trên chợ (không dùng cho chọn phôi trong kho): max(2x giá cài đặt, 20M), chặn cứng max(giá cài đặt, 50M). */
        fun computeHardMaxBp(desiredBp: Long): Long =
            (minOf(maxOf(desiredBp * 2L, 20_000_000L), maxOf(desiredBp, 50_000_000L)) / 10_000L) * 10_000L

        val TARGET_LEVEL_PRESETS = intArrayOf(2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13)
        val FODDER_DELTA_PRESETS = intArrayOf(0, 1, 2, 3, 4, 5, 8, 10)
    }
}
