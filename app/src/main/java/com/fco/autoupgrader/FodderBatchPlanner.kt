package com.fco.autoupgrader

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

/** Kết quả bước điều chỉnh giá / số lượng khi Mua số lượng lớn gặp hết hàng (BUY_UNAVAILABLE). */
data class BulkBuyAdjustment(
    val nextBudgetBp: Long,
    val nextQuantity: Int,
    val reason: String
)

/** Số phôi dự kiến cho một lượt mua/chọn; thanh thực tế vẫn phải được kiểm tra sau khi chọn. */
object FodderBatchPlanner {
    fun needed(fullGaugeMode: Boolean, filledBars: Int, slotted: Int, targetCount: Int, ready: Boolean): Int {
        val occupied = slotted.coerceIn(0, 5)
        val emptySlots = 5 - occupied
        if (ready || emptySlots == 0) return 0

        val target = if (fullGaugeMode) 5 else targetCount.coerceIn(1, 5)
        val missingFromSlots = target - occupied
        val missingFromBars = if (fullGaugeMode) 5 - filledBars.coerceIn(0, 5) else missingFromSlots

        // Trong chế độ 5 vạch, mỗi phôi ngang OVR = 1 vạch exp.
        // Số phôi cần là số vạch còn thiếu (tối thiểu 1), không vượt quá số ô trống.
        val neededCount = if (fullGaugeMode) {
            max(missingFromBars, 1).coerceAtMost(emptySlots)
        } else {
            max(missingFromSlots, 1).coerceAtMost(emptySlots)
        }

        return neededCount.coerceIn(0, emptySlots)
    }

    /**
     * Số vạch exp ước tính 1 phôi mang lại dựa trên độ chênh OVR so với thẻ chính (FC Online Mobile).
     * Thực nghiệm in-game:
     * - OVR = baseOvr (+0): 1.00 vạch/thẻ
     * - OVR = baseOvr + 1:  ~1.42 vạch/thẻ (124 + 123 = ~2.45 vạch)
     * - OVR = baseOvr + 2:  ~2.00 vạch/thẻ (1 thẻ đủ lấp 2 vạch còn thiếu)
     * - OVR = baseOvr + 3:  ~2.80 vạch/thẻ
     * - OVR = baseOvr + 4:  ~3.80 vạch/thẻ
     * - OVR >= baseOvr + 5: ~5.00 vạch/thẻ
     */
    fun barsPerCardForDelta(deltaOvr: Int): Double = when {
        deltaOvr <= 0 -> 1.0
        deltaOvr == 1 -> 1.42
        deltaOvr == 2 -> 2.0
        deltaOvr == 3 -> 2.8
        deltaOvr == 4 -> 3.8
        else -> 5.0
    }

    /** Tính số lượng phôi cần mua khi biết số vạch thiếu dạng số nguyên (1..5). */
    fun calculateNeededCountForOvr(
        missingBars: Int,
        emptySlots: Int,
        baseOvr: Int,
        fodderOvr: Int
    ): Int = calculateNeededCountForOvr(
        missingBars = missingBars.toDouble(),
        emptySlots = emptySlots,
        baseOvr = baseOvr,
        fodderOvr = fodderOvr
    )

    /**
     * Tính số lượng phôi cần mua khi biết số vạch thiếu chính xác dạng thập phân (0.1..5.0).
     * Dùng ngưỡng làm tròn nhỏ (0.08 vạch) để tránh mua dư 1 con khi thanh chỉ thiếu lắt nhắt
     * (ví dụ thiếu 2.05 vạch với phôi +2 OVR = 2.0 vạch -> mua 1 con trước thay vì 2 con).
     */
    fun calculateNeededCountForOvr(
        missingBars: Double,
        emptySlots: Int,
        baseOvr: Int,
        fodderOvr: Int
    ): Int {
        val slots = emptySlots.coerceIn(1, 5)
        val bars = missingBars.coerceIn(0.1, 5.0)
        val barsPerCard = barsPerCardForDelta(fodderOvr - baseOvr)
        val effectiveBars = (bars - 0.08).coerceAtLeast(0.1)
        val needed = ceil(effectiveBars / barsPerCard).roundToInt().coerceAtLeast(1)
        return needed.coerceIn(1, slots)
    }

    /**
     * Chiến lược điều chỉnh thông minh khi Mua số lượng lớn gặp BUY_UNAVAILABLE trên cùng 1 OVR:
     * - Khi giá sàn hiển thị vẫn <= activeBudget (nhưng chợ không đủ `qty` con ở mức giá đó),
     *   tự nâng giá thêm +20% (tối thiểu +1.5M, làm tròn 100K, không vượt hardMaxBp).
     * - Từ lần thử lại thứ 2 trở đi (hoặc khi giá đã chạm trần hardMaxBp), hạ số lượng xuống 1
     *   để vợt được thẻ lẻ đang có sẵn thay vì fail toàn bộ batch rồi nhảy sang OVR đắt hơn.
     * - Trả về null nếu giá sàn mới vượt trần an toàn hardMaxBp.
     */
    fun planNextBulkBuyAttempt(
        failedAttempt: Int,
        currentBudgetBp: Long,
        currentQuantity: Int,
        refreshedFloorBp: Long?,
        hardMaxBp: Long
    ): BulkBuyAdjustment? {
        if (refreshedFloorBp != null && refreshedFloorBp > hardMaxBp) {
            return null
        }

        val floorBoosted = if (refreshedFloorBp != null && refreshedFloorBp > 0L) {
            roundUp100k((refreshedFloorBp * 1.15).toLong()).coerceAtMost(hardMaxBp)
        } else {
            currentBudgetBp
        }

        val stepIncrease = max((currentBudgetBp * 0.20).toLong(), 1_500_000L)
        val escalatedBudget = roundUp100k(currentBudgetBp + stepIncrease).coerceAtMost(hardMaxBp)
        val nextBudget = max(floorBoosted, escalatedBudget).coerceIn(currentBudgetBp, hardMaxBp)

        val shouldDropQty = currentQuantity > 1 && (failedAttempt >= 2 || nextBudget >= hardMaxBp)
        val nextQty = if (shouldDropQty) 1 else currentQuantity

        val reason = when {
            nextBudget > currentBudgetBp && nextQty < currentQuantity ->
                "nâng giá + hạ số lượng xuống $nextQty"
            nextBudget > currentBudgetBp ->
                "nâng giá mua để khớp chợ"
            nextQty < currentQuantity ->
                "hạ số lượng xuống $nextQty để vợt thẻ lẻ"
            else ->
                "thử tìm kiếm lại"
        }
        return BulkBuyAdjustment(
            nextBudgetBp = nextBudget,
            nextQuantity = nextQty,
            reason = reason
        )
    }

    private fun roundUp100k(value: Long): Long =
        ((value + 99_999L) / 100_000L) * 100_000L
}
