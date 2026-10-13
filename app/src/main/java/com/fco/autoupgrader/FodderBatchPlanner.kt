package com.fco.autoupgrader

/** Số phôi dự kiến cho một lượt mua; thanh thực tế vẫn phải được kiểm tra sau khi chọn. */
object FodderBatchPlanner {
    fun needed(fullGaugeMode: Boolean, filledBars: Int, slotted: Int, targetCount: Int, ready: Boolean): Int {
        val occupied = slotted.coerceIn(0, 5)
        if (ready || occupied == 5) return 0
        val missing = if (fullGaugeMode) 5 - filledBars.coerceIn(0, 5)
            else targetCount.coerceIn(1, 5) - occupied
        // Vạch cuối có thể mới đầy một phần: vẫn cần ít nhất một phôi nếu chưa ready.
        return missing.coerceAtLeast(1).coerceAtMost(5 - occupied)
    }
}
