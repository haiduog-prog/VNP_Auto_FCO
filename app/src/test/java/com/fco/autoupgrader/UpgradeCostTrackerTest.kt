package com.fco.autoupgrader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpgradeCostTrackerTest {

    @Test
    fun ownedFodderOnly_costsZeroWhenNoPurchaseAndNoBpProtection() {
        val tracker = UpgradeCostTracker()
        val snap = tracker.recordUpgradeSuccess(bpProtectionCostBp = 0L)

        assertEquals(0L, snap.periodFodderBoughtBp)
        assertEquals(0L, snap.periodBpProtectionBp)
        assertEquals(0L, snap.periodTotalBp)
        assertEquals(0L, snap.sessionTotalBp)
        assertFalse(snap.showSessionTotal)
    }

    @Test
    fun failureReportTriggersEveryTenFailures_andResetsPeriodCounters() {
        val tracker = UpgradeCostTracker()

        for (i in 1..9) {
            tracker.recordFodderPurchase(costBp = 5_000_000L, boughtCount = 2)
            assertNull("Should not report on failure #$i", tracker.recordUpgradeFailure(bpProtectionCostBp = 15_200_000L))
        }

        // Lần thất bại thứ 10
        tracker.recordFodderPurchase(costBp = 5_000_000L, boughtCount = 2)
        val tenth = tracker.recordUpgradeFailure(bpProtectionCostBp = 15_200_000L)
        assertNotNull(tenth)
        assertEquals(10, tenth!!.periodFailures)
        assertEquals(10, tenth.totalFailures)
        assertEquals(50_000_000L, tenth.periodFodderBoughtBp)
        assertEquals(20, tenth.periodFodderBoughtCount)
        assertEquals(152_000_000L, tenth.periodBpProtectionBp)
        assertEquals(10, tenth.periodBpProtectionCount)
        assertEquals(202_000_000L, tenth.periodTotalBp)
        assertEquals(202_000_000L, tenth.sessionTotalBp)
        assertFalse(tenth.showSessionTotal)

        // Sau báo cáo lần 10, 9 lần thất bại tiếp theo chưa báo
        for (i in 11..19) {
            assertNull(tracker.recordUpgradeFailure(bpProtectionCostBp = 10_000_000L))
        }

        // Lần thất bại thứ 20 (không mua phôi thêm, chỉ tốn bảo vệ BP)
        val twentieth = tracker.recordUpgradeFailure(bpProtectionCostBp = 10_000_000L)
        assertNotNull(twentieth)
        assertEquals(10, twentieth!!.periodFailures)
        assertEquals(20, twentieth.totalFailures)
        assertEquals(0L, twentieth.periodFodderBoughtBp)
        assertEquals(100_000_000L, twentieth.periodBpProtectionBp)
        assertEquals(100_000_000L, twentieth.periodTotalBp)
        assertEquals(302_000_000L, twentieth.sessionTotalBp)
        assertTrue(twentieth.showSessionTotal)
    }

    @Test
    fun successReportResetsFailureCounterAndPeriodCosts_whilePreservingSessionTotal() {
        val tracker = UpgradeCostTracker()

        // 4 lần thất bại trước khi thành công
        repeat(4) {
            tracker.recordFodderPurchase(costBp = 10_000_000L, boughtCount = 5)
            assertNull(tracker.recordUpgradeFailure(bpProtectionCostBp = 15_200_000L))
        }

        // Lần thứ 5 thành công (dùng phôi sẵn, chỉ tốn bảo vệ BP)
        val successSnap = tracker.recordUpgradeSuccess(bpProtectionCostBp = 15_200_000L)
        assertEquals(4, successSnap.periodFailures)
        assertEquals(4, successSnap.totalFailures)
        assertEquals(1, successSnap.totalSuccesses)
        assertEquals(40_000_000L, successSnap.periodFodderBoughtBp)
        assertEquals(76_000_000L, successSnap.periodBpProtectionBp)
        assertEquals(116_000_000L, successSnap.periodTotalBp)
        assertFalse(successSnap.showSessionTotal)

        // Sau khi thành công, bộ đếm thất bại về 0 -> 9 lần thất bại tiếp theo không kích hoạt báo cáo
        repeat(9) {
            assertNull(tracker.recordUpgradeFailure(bpProtectionCostBp = 20_000_000L))
        }
        val tenthAfterSuccess = tracker.recordUpgradeFailure(bpProtectionCostBp = 20_000_000L)
        assertNotNull(tenthAfterSuccess)
        assertEquals(10, tenthAfterSuccess!!.periodFailures)
        assertEquals(14, tenthAfterSuccess.totalFailures)
        assertEquals(200_000_000L, tenthAfterSuccess.periodTotalBp)
        assertEquals(316_000_000L, tenthAfterSuccess.sessionTotalBp)
        assertTrue(tenthAfterSuccess.showSessionTotal)
    }

    @Test
    fun statePersistsAcrossProcessRestartAndTracksLevelAttemptsAccurately() {
        val sharedStore = InMemoryCostTrackerStore()
        val trackerBeforeKill = UpgradeCostTracker(store = sharedStore)

        // 2 lần thất bại trước khi tiến trình bị Android kill
        trackerBeforeKill.recordFodderPurchase(costBp = 34_630_000L, boughtCount = 5)
        assertNull(trackerBeforeKill.recordUpgradeFailure(bpProtectionCostBp = 6_360_000L))
        assertNull(trackerBeforeKill.recordUpgradeFailure(bpProtectionCostBp = 6_360_000L))
        assertEquals(3, trackerBeforeKill.nextAttemptNumber())

        // Giả lập tiến trình mới khởi động lại và load từ cùng store
        val trackerAfterRestart = UpgradeCostTracker(store = sharedStore)
        assertEquals(3, trackerAfterRestart.nextAttemptNumber())

        trackerAfterRestart.recordFodderPurchase(costBp = 36_130_000L, boughtCount = 5)
        val successSnap = trackerAfterRestart.recordUpgradeSuccess(bpProtectionCostBp = 6_360_000L)

        // Tổng phải là lần thứ 3 (2 lần trước + 1 lần thành công), giữ đủ chi phí cả trước và sau restart
        assertEquals(3, successSnap.attemptsThisLevel)
        assertEquals(3, successSnap.totalAttempts)
        assertEquals(70_760_000L, successSnap.periodFodderBoughtBp)
        assertEquals(19_080_000L, successSnap.periodBpProtectionBp)
        assertEquals(1, trackerAfterRestart.nextAttemptNumber())
    }

    @Test
    fun unknownOutcomeCountsProtectionCostAndTotalAttemptsOnly() {
        val store = InMemoryCostTrackerStore()
        val tracker = UpgradeCostTracker(store = store)

        tracker.recordUnknownOutcome(bpProtectionCostBp = 6_360_000L)

        val saved = store.load()
        assertEquals(6_360_000L, saved.periodBpProtectionBp)
        assertEquals(1, saved.periodBpProtectionCount)
        assertEquals(6_360_000L, saved.sessionBpProtectionBp)
        assertEquals(1, saved.totalAttempts)
        assertEquals(0, saved.attemptsThisLevel)
        assertEquals(0, saved.totalFailures)
        assertEquals(0, saved.totalSuccesses)
        assertEquals(0, saved.failuresSinceLastReport)
        assertEquals(1, tracker.nextAttemptNumber())

        // Lần thành công sau đó vẫn gộp đủ chi phí bảo vệ của lần không rõ kết quả
        val snap = tracker.recordUpgradeSuccess(bpProtectionCostBp = 1_000_000L)
        assertEquals(7_360_000L, snap.periodBpProtectionBp)
        assertEquals(2, snap.totalAttempts)
        assertEquals(1, snap.attemptsThisLevel)
    }
}
