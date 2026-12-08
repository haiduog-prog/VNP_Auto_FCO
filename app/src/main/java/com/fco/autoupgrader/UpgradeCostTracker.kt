package com.fco.autoupgrader

import android.content.Context

data class CostTrackerState(
    val periodFodderBoughtBp: Long = 0L,
    val periodFodderBoughtCount: Int = 0,
    val periodBpProtectionBp: Long = 0L,
    val periodBpProtectionCount: Int = 0,
    val failuresSinceLastReport: Int = 0,
    val attemptsThisLevel: Int = 0,
    val sessionFodderBoughtBp: Long = 0L,
    val sessionFodderBoughtCount: Int = 0,
    val sessionBpProtectionBp: Long = 0L,
    val sessionBpProtectionCount: Int = 0,
    val totalFailures: Int = 0,
    val totalSuccesses: Int = 0,
    val totalAttempts: Int = 0,
    val hasReportedBefore: Boolean = false
)

interface CostTrackerStore {
    fun load(): CostTrackerState
    fun save(state: CostTrackerState)
    fun clear()
}

class InMemoryCostTrackerStore(
    private var state: CostTrackerState = CostTrackerState()
) : CostTrackerStore {
    override fun load(): CostTrackerState = state
    override fun save(state: CostTrackerState) {
        this.state = state
    }

    override fun clear() {
        state = CostTrackerState()
    }
}

class SharedPrefsCostTrackerStore(context: Context) : CostTrackerStore {
    private val prefs = context.getSharedPreferences("fco_cost_tracker_v1", Context.MODE_PRIVATE)

    override fun load(): CostTrackerState {
        return CostTrackerState(
            periodFodderBoughtBp = prefs.getLong("period_fodder_bp", 0L),
            periodFodderBoughtCount = prefs.getInt("period_fodder_count", 0),
            periodBpProtectionBp = prefs.getLong("period_bp_prot_bp", 0L),
            periodBpProtectionCount = prefs.getInt("period_bp_prot_count", 0),
            failuresSinceLastReport = prefs.getInt("failures_since_report", 0),
            attemptsThisLevel = prefs.getInt("attempts_this_level", 0),
            sessionFodderBoughtBp = prefs.getLong("session_fodder_bp", 0L),
            sessionFodderBoughtCount = prefs.getInt("session_fodder_count", 0),
            sessionBpProtectionBp = prefs.getLong("session_bp_prot_bp", 0L),
            sessionBpProtectionCount = prefs.getInt("session_bp_prot_count", 0),
            totalFailures = prefs.getInt("total_failures", 0),
            totalSuccesses = prefs.getInt("total_successes", 0),
            totalAttempts = prefs.getInt("total_attempts", 0),
            hasReportedBefore = prefs.getBoolean("has_reported_before", false)
        )
    }

    override fun save(state: CostTrackerState) {
        prefs.edit()
            .putLong("period_fodder_bp", state.periodFodderBoughtBp)
            .putInt("period_fodder_count", state.periodFodderBoughtCount)
            .putLong("period_bp_prot_bp", state.periodBpProtectionBp)
            .putInt("period_bp_prot_count", state.periodBpProtectionCount)
            .putInt("failures_since_report", state.failuresSinceLastReport)
            .putInt("attempts_this_level", state.attemptsThisLevel)
            .putLong("session_fodder_bp", state.sessionFodderBoughtBp)
            .putInt("session_fodder_count", state.sessionFodderBoughtCount)
            .putLong("session_bp_prot_bp", state.sessionBpProtectionBp)
            .putInt("session_bp_prot_count", state.sessionBpProtectionCount)
            .putInt("total_failures", state.totalFailures)
            .putInt("total_successes", state.totalSuccesses)
            .putInt("total_attempts", state.totalAttempts)
            .putBoolean("has_reported_before", state.hasReportedBefore)
            .apply()
    }

    override fun clear() {
        prefs.edit().clear().apply()
    }
}

data class CostReportSnapshot(
    val periodFodderBoughtBp: Long,
    val periodFodderBoughtCount: Int,
    val periodBpProtectionBp: Long,
    val periodBpProtectionCount: Int,
    val sessionFodderBoughtBp: Long,
    val sessionFodderBoughtCount: Int,
    val sessionBpProtectionBp: Long,
    val sessionBpProtectionCount: Int,
    val periodFailures: Int,
    val totalFailures: Int,
    val totalSuccesses: Int,
    val showSessionTotal: Boolean,
    val attemptsThisLevel: Int = 0,
    val totalAttempts: Int = 0
) {
    val periodTotalBp: Long
        get() = periodFodderBoughtBp + periodBpProtectionBp

    val sessionTotalBp: Long
        get() = sessionFodderBoughtBp + sessionBpProtectionBp
}

/**
 * Theo dõi chi phí tiêu hao và số lần đập trong phiên (lưu bền vững qua SharedPreferences):
 * - Chỉ tính chi phí mua phôi trên chợ (phôi có sẵn trong kho không tính vào).
 * - Tính chi phí bảo vệ cấp độ bằng BP cho mỗi lần đập có bật bảo vệ.
 * - Xuất báo cáo kèm mỗi lần nâng cấp thành công, hoặc báo cáo riêng sau mỗi 10 lần thất bại.
 * - Giữ nguyên bộ đếm khi tạm dừng auto hoặc khi Android khởi động lại tiến trình.
 */
class UpgradeCostTracker(
    private val failureReportInterval: Int = DEFAULT_FAILURE_REPORT_INTERVAL,
    private val store: CostTrackerStore = InMemoryCostTrackerStore()
) {
    private var state: CostTrackerState = store.load()

    fun reload() {
        state = store.load()
    }

    fun reset() {
        state = CostTrackerState()
        store.clear()
    }

    fun nextAttemptNumber(): Int = state.attemptsThisLevel + 1

    /**
     * Ghi nhận chi phí mua phôi từ tab Mua số lượng lớn.
     * Phôi có sẵn trong kho không gọi hàm này nên luôn tính 0 BP.
     */
    fun recordFodderPurchase(costBp: Long, boughtCount: Int = 0) {
        if (costBp <= 0L) return
        val safeCount = boughtCount.coerceAtLeast(0)
        state = state.copy(
            periodFodderBoughtBp = state.periodFodderBoughtBp + costBp,
            periodFodderBoughtCount = state.periodFodderBoughtCount + safeCount,
            sessionFodderBoughtBp = state.sessionFodderBoughtBp + costBp,
            sessionFodderBoughtCount = state.sessionFodderBoughtCount + safeCount
        )
        store.save(state)
    }

    /**
     * Ghi nhận 1 lần nâng cấp thất bại.
     * Trả về [CostReportSnapshot] khi đủ [failureReportInterval] lần thất bại để gửi báo cáo riêng;
     * ngược lại trả về null.
     */
    fun recordUpgradeFailure(bpProtectionCostBp: Long = 0L): CostReportSnapshot? {
        addBpProtectionCost(bpProtectionCostBp)
        state = state.copy(
            failuresSinceLastReport = state.failuresSinceLastReport + 1,
            attemptsThisLevel = state.attemptsThisLevel + 1,
            totalFailures = state.totalFailures + 1,
            totalAttempts = state.totalAttempts + 1
        )
        if (state.failuresSinceLastReport >= failureReportInterval) {
            return flushReportSnapshot(resetLevelAttempts = false)
        }
        store.save(state)
        return null
    }

    /**
     * Ghi nhận 1 lần nâng cấp thành công và trả về [CostReportSnapshot] để gửi kèm báo thành công.
     */
    fun recordUpgradeSuccess(bpProtectionCostBp: Long = 0L): CostReportSnapshot {
        addBpProtectionCost(bpProtectionCostBp)
        state = state.copy(
            attemptsThisLevel = state.attemptsThisLevel + 1,
            totalSuccesses = state.totalSuccesses + 1,
            totalAttempts = state.totalAttempts + 1
        )
        return flushReportSnapshot(resetLevelAttempts = true)
    }

    /**
     * Ghi nhận 1 lần đập không đọc chắc được kết quả (không biết thành công hay thất bại):
     * vẫn cộng chi phí bảo vệ BP đã trả và tổng số lần đập, nhưng không đụng tới số lần ở cấp hiện tại,
     * số thất bại hay thành công để khỏi ghi sai.
     */
    fun recordUnknownOutcome(bpProtectionCostBp: Long = 0L) {
        addBpProtectionCost(bpProtectionCostBp)
        state = state.copy(totalAttempts = state.totalAttempts + 1)
        store.save(state)
    }

    fun getStatusLog(): String {
        return "attemptLvl=${state.attemptsThisLevel} (total=${state.totalAttempts}), " +
            "fail=${state.failuresSinceLastReport}/$failureReportInterval (totalFail=${state.totalFailures}), " +
            "periodFodder=${FodderSafetyScanner.formatBpShort(state.periodFodderBoughtBp)}, " +
            "periodBpProt=${FodderSafetyScanner.formatBpShort(state.periodBpProtectionBp)}"
    }

    private fun addBpProtectionCost(bpProtectionCostBp: Long) {
        if (bpProtectionCostBp <= 0L) return
        state = state.copy(
            periodBpProtectionBp = state.periodBpProtectionBp + bpProtectionCostBp,
            periodBpProtectionCount = state.periodBpProtectionCount + 1,
            sessionBpProtectionBp = state.sessionBpProtectionBp + bpProtectionCostBp,
            sessionBpProtectionCount = state.sessionBpProtectionCount + 1
        )
    }

    private fun flushReportSnapshot(resetLevelAttempts: Boolean): CostReportSnapshot {
        val snapshot = CostReportSnapshot(
            periodFodderBoughtBp = state.periodFodderBoughtBp,
            periodFodderBoughtCount = state.periodFodderBoughtCount,
            periodBpProtectionBp = state.periodBpProtectionBp,
            periodBpProtectionCount = state.periodBpProtectionCount,
            sessionFodderBoughtBp = state.sessionFodderBoughtBp,
            sessionFodderBoughtCount = state.sessionFodderBoughtCount,
            sessionBpProtectionBp = state.sessionBpProtectionBp,
            sessionBpProtectionCount = state.sessionBpProtectionCount,
            periodFailures = state.failuresSinceLastReport,
            totalFailures = state.totalFailures,
            totalSuccesses = state.totalSuccesses,
            showSessionTotal = state.hasReportedBefore,
            attemptsThisLevel = state.attemptsThisLevel,
            totalAttempts = state.totalAttempts
        )

        state = state.copy(
            periodFodderBoughtBp = 0L,
            periodFodderBoughtCount = 0,
            periodBpProtectionBp = 0L,
            periodBpProtectionCount = 0,
            failuresSinceLastReport = 0,
            attemptsThisLevel = if (resetLevelAttempts) 0 else state.attemptsThisLevel,
            hasReportedBefore = true
        )
        store.save(state)
        return snapshot
    }

    companion object {
        const val DEFAULT_FAILURE_REPORT_INTERVAL = 10
    }
}
