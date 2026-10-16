package com.fco.autoupgrader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import java.io.File
import java.io.FileOutputStream
import kotlin.math.roundToInt

class UpgradeConfig(private val context: Context) {

    private val prefs = context.getSharedPreferences("fco_upgrader_v3_prefs", Context.MODE_PRIVATE)
    private val templateDir = File(context.filesDir, "card_templates").apply { mkdirs() }

    var targetLevel: Int
        get() = prefs.getInt("target_level", 5).coerceIn(2, 13)
        set(value) = prefs.edit().putInt("target_level", value.coerceIn(2, 13)).apply()

    // Bật bảo vệ cấp độ nâng bằng BP khi thẻ đang đập >= +8 (Mặc định: true)
    var enableBpProtectionForHighLevel: Boolean
        get() = prefs.getBoolean("enable_bp_protection_high_level", true)
        set(value) = prefs.edit().putBoolean("enable_bp_protection_high_level", value).apply()

    var fodderCountPerUpgrade: Int
        get() = prefs.getInt("fodder_count", 5).coerceIn(1, 5)
        set(value) = prefs.edit().putInt("fodder_count", value.coerceIn(1, 5)).apply()

    // Giới hạn Giá BP tối đa cho mỗi thẻ phôi (mặc định 2,000,000 BP = 2M)
    var maxFodderBp: Long
        get() = prefs.getLong("max_fodder_bp", 2_000_000L).coerceIn(100_000L, 500_000_000L)
        set(value) = prefs.edit().putLong("max_fodder_bp", value.coerceIn(100_000L, 500_000_000L)).apply()

    // Giới hạn chênh lệch OVR tối đa so với thẻ đang đập (ví dụ ±10 OVR)
    var maxOvrDelta: Int
        get() = prefs.getInt("max_ovr_delta", 10).coerceIn(0, 20)
        set(value) = prefs.edit().putInt("max_ovr_delta", value.coerceIn(0, 20)).apply()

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

    fun getMaxFodderOvr(targetCardOvr: Int): Int {
        if (customMaxFodderOvr in 50..140) {
            return if (targetCardOvr >= 50) maxOf(targetCardOvr, customMaxFodderOvr) else customMaxFodderOvr
        }
        return if (targetCardOvr >= 50) targetCardOvr + maxFodderOvrDelta else 0
    }

    fun incrementCeilingByOne(currentCardOvr: Int): Int {
        if (customMaxFodderOvr in 50..140) {
            val currentMax = getMaxFodderOvr(currentCardOvr)
            customMaxFodderOvr = (currentMax + 1).coerceAtMost(140)
        } else {
            maxFodderOvrDelta = (maxFodderOvrDelta + 1).coerceAtMost(20)
        }
        return getMaxFodderOvr(currentCardOvr)
    }

    fun getFodderCeilingLabel(targetCardOvr: Int): String {
        return if (customMaxFodderOvr in 50..140) {
            "Trần: $customMaxFodderOvr"
        } else if (targetCardOvr >= 50) {
            val maxOvr = targetCardOvr + maxFodderOvrDelta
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
                val target = if (currentCardOvr >= 50) currentCardOvr + num else 0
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

    // Chế độ OVR phôi mục tiêu
    var fodderOvrPresetIndex: Int
        get() = prefs.getInt("fodder_ovr_preset_idx", STRATEGY_5_BARS_EXACT).coerceIn(0, 8)
        set(value) = prefs.edit().putInt("fodder_ovr_preset_idx", value.coerceIn(0, 8)).apply()

    fun getFodderOvrPresetLabel(): String {
        return getFodderCeilingLabel(0)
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

    fun saveTemplateBitmap(level: Int, bitmap: Bitmap): Boolean {
        return try {
            val file = File(templateDir, "level_$level.png")
            FileOutputStream(file).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    fun loadTemplateBitmap(level: Int): Bitmap? {
        val file = File(templateDir, "level_$level.png")
        if (!file.exists()) return null
        return BitmapFactory.decodeFile(file.absolutePath)
    }

    fun getSavedTemplateLevels(): List<Int> {
        return (1..12).filter { File(templateDir, "level_$it.png").exists() }
    }

    fun clearAllTemplates() {
        templateDir.listFiles()?.forEach { it.delete() }
    }

    companion object {
        const val KEY_OPEN_FODDER_SLOT = "open_fodder_slot"
        const val KEY_FIRST_FODDER_CHECK = "first_fodder_check"
        const val KEY_BOTTOM_ACTION_BTN = "bottom_action_btn"
        const val KEY_POPUP_CONFIRM = "popup_confirm"

        const val AUTO_BUY_OFF = 0
        const val AUTO_BUY_WHEN_SHORT = 1
        const val AUTO_BUY_ALWAYS = 2

        const val STRATEGY_5_BARS_EXACT = 0    // "🎯 Lọc theo OVR (OVR = Thẻ chính)"
        const val STRATEGY_5_BARS_BALANCED = 1 // "⚖️ Lọc theo OVR (OVR ±1)"
        const val STRATEGY_HIGH_3_BARS = 2    // "🔥 OVR cao (OVR +2..+4)"
        const val STRATEGY_FIXED_113_115 = 3  // "🛡️ OVR 113~115"
        const val STRATEGY_FIXED_110_112 = 4  // "🛡️ OVR 110~112"
        const val STRATEGY_FIXED_106_108 = 5  // "🛡️ OVR 106~108"
        const val STRATEGY_SUPER_PLUS_8 = 6   // "💎 OVR cao (+8)"
        const val STRATEGY_DELTA_PM2 = 7      // "🛡️ OVR ±2"
        const val STRATEGY_DELTA_PM5 = 8      // "🛡️ OVR ±5"

        val FODDER_STRATEGIES = listOf(
            STRATEGY_5_BARS_EXACT to "🎯 Lọc theo OVR (OVR = Thẻ)",
            STRATEGY_5_BARS_BALANCED to "⚖️ Lọc theo OVR (OVR ±1)",
            STRATEGY_HIGH_3_BARS to "🔥 OVR cao (OVR +2..+4)",
            STRATEGY_FIXED_113_115 to "🛡️ Cố định OVR 113~115",
            STRATEGY_FIXED_110_112 to "🛡️ Cố định OVR 110~112",
            STRATEGY_FIXED_106_108 to "🛡️ Cố định OVR 106~108",
            STRATEGY_SUPER_PLUS_8 to "💎 OVR cao (+8)",
            STRATEGY_DELTA_PM2 to "🛡️ OVR ±2",
            STRATEGY_DELTA_PM5 to "🛡️ OVR ±5"
        )

        val BP_PRESETS = longArrayOf(
            500_000L,
            1_000_000L,
            2_000_000L,
            3_000_000L,
            5_000_000L,
            10_000_000L,
            20_000_000L,
            50_000_000L
        )

        val TARGET_LEVEL_PRESETS = intArrayOf(2, 3, 4, 5, 6, 7, 8)
        val OVR_DELTA_PRESETS = intArrayOf(0, 2, 5, 8, 10, 12, 15)
        val FODDER_DELTA_PRESETS = intArrayOf(0, 1, 2, 3, 4, 5)
    }
}
