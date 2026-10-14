package com.fco.autoupgrader

import kotlin.math.max

/** Số phôi dự kiến cho một lượt mua/chọn; thanh thực tế vẫn phải được kiểm tra sau khi chọn. */
object FodderBatchPlanner {
    fun needed(fullGaugeMode: Boolean, filledBars: Int, slotted: Int, targetCount: Int, ready: Boolean): Int {
        val occupied = slotted.coerceIn(0, 5)
        val emptySlots = 5 - occupied
        if (ready || emptySlots == 0) return 0

        val target = if (fullGaugeMode) 5 else targetCount.coerceIn(1, 5)
        val missingFromSlots = target - occupied
        val missingFromBars = if (fullGaugeMode) 5 - filledBars.coerceIn(0, 5) else missingFromSlots

        // Trong chế độ full vạch, mỗi phôi chuẩn = 1 vạch exp.
        // Số phôi cần là số vạch còn thiếu hoặc số ô trống còn lại (không vượt quá số ô trống).
        val neededCount = if (fullGaugeMode) {
            max(missingFromBars, 1).coerceAtMost(emptySlots)
        } else {
            max(missingFromSlots, 1).coerceAtMost(emptySlots)
        }

        return neededCount.coerceIn(0, emptySlots)
    }
}
