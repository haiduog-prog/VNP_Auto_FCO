package com.fco.autoupgrader

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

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

    /**
     * Tính toán số lượng phôi cần mua khi dùng phôi có OVR cao hơn thẻ chính:
     * - Thẻ có OVR = baseOvr: 1 thẻ = 1 vạch exp (20%).
     * - Thẻ có OVR = baseOvr + 1: 1 thẻ = ~1.4 - 1.5 vạch exp.
     * - Thẻ có OVR >= baseOvr + 2: 1 thẻ = ~1.8 - 2.0 vạch exp trở lên.
     */
    fun calculateNeededCountForOvr(
        missingBars: Int,
        emptySlots: Int,
        baseOvr: Int,
        fodderOvr: Int
    ): Int {
        val delta = fodderOvr - baseOvr
        val needed = when {
            delta <= 0 -> missingBars
            delta == 1 -> ceil(missingBars / 1.4).roundToInt().coerceAtLeast(1)
            else -> ceil(missingBars / 1.8).roundToInt().coerceAtLeast(1)
        }
        return needed.coerceIn(1, emptySlots.coerceAtLeast(1))
    }
}
