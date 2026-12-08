package com.fco.autoupgrader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class FodderBatchPlannerTest {
    @Test fun twoBarsBuysThreeInOneBatch() {
        assertEquals(3, FodderBatchPlanner.needed(true, 2, 2, 5, false))
    }
    @Test fun batchDoesNotExceedRemainingSlots() {
        assertEquals(1, FodderBatchPlanner.needed(true, 2, 4, 5, false))
        assertEquals(0, FodderBatchPlanner.needed(true, 2, 5, 5, false))
    }
    @Test fun fullGaugeDoesNotBuyAndPartialLastBarStillNeedsFodder() {
        assertEquals(0, FodderBatchPlanner.needed(true, 5, 3, 5, true))
        assertEquals(1, FodderBatchPlanner.needed(true, 5, 3, 5, false))
    }
    @Test fun configuredCountUsesSlotsInsteadOfGauge() {
        assertEquals(2, FodderBatchPlanner.needed(false, 1, 2, 4, false))
    }
    @Test fun calculateNeededCountForHigherOvr() {
        // Base 108: 5 bars missing
        assertEquals(5, FodderBatchPlanner.calculateNeededCountForOvr(5, 5, 108, 108))
        assertEquals(4, FodderBatchPlanner.calculateNeededCountForOvr(5, 5, 108, 109))
        assertEquals(3, FodderBatchPlanner.calculateNeededCountForOvr(5, 5, 108, 110))
        assertEquals(2, FodderBatchPlanner.calculateNeededCountForOvr(5, 5, 108, 111))
        assertEquals(2, FodderBatchPlanner.calculateNeededCountForOvr(5, 5, 108, 112))
        assertEquals(1, FodderBatchPlanner.calculateNeededCountForOvr(5, 5, 108, 113))
        // 3 bars missing
        assertEquals(3, FodderBatchPlanner.calculateNeededCountForOvr(3, 3, 108, 108))
        assertEquals(3, FodderBatchPlanner.calculateNeededCountForOvr(3, 3, 108, 109))
        assertEquals(2, FodderBatchPlanner.calculateNeededCountForOvr(3, 3, 108, 110))
        assertEquals(2, FodderBatchPlanner.calculateNeededCountForOvr(3, 3, 108, 111))
        assertEquals(1, FodderBatchPlanner.calculateNeededCountForOvr(3, 3, 108, 112))
        // 2 bars missing with +2 OVR (e.g. base 123, fodder 125) only needs 1 card instead of overbuying 2
        assertEquals(1, FodderBatchPlanner.calculateNeededCountForOvr(2, 2, 123, 125))
        // Fractional missing bars: 2.55 bars missing with +1 OVR (1.42/card) needs 2 cards
        assertEquals(2, FodderBatchPlanner.calculateNeededCountForOvr(2.55, 3, 123, 124))
        // Respects remaining empty slots
        assertEquals(2, FodderBatchPlanner.calculateNeededCountForOvr(4, 2, 108, 109))
        assertEquals(1, FodderBatchPlanner.calculateNeededCountForOvr(1, 2, 108, 109))
    }

    @Test fun planNextBulkBuyAttemptEscalatesBudgetAndDropsQty() {
        // Attempt 1 failed at 10M x2 even though floor is 6.3M -> bump +20% to 12M, keep qty 2
        val step1 = FodderBatchPlanner.planNextBulkBuyAttempt(
            failedAttempt = 1,
            currentBudgetBp = 10_000_000L,
            currentQuantity = 2,
            refreshedFloorBp = 6_300_000L,
            hardMaxBp = 20_000_000L
        )
        assertNotNull(step1)
        assertEquals(12_000_000L, step1!!.nextBudgetBp)
        assertEquals(2, step1.nextQuantity)

        // Attempt 2 failed at 12M x2 -> bump +20% to 14.4M AND drop qty to 1
        val step2 = FodderBatchPlanner.planNextBulkBuyAttempt(
            failedAttempt = 2,
            currentBudgetBp = 12_000_000L,
            currentQuantity = 2,
            refreshedFloorBp = 7_060_000L,
            hardMaxBp = 20_000_000L
        )
        assertNotNull(step2)
        assertEquals(14_400_000L, step2!!.nextBudgetBp)
        assertEquals(1, step2.nextQuantity)

        // Refreshed floor exceeds hard cap -> returns null to stop safely
        val blocked = FodderBatchPlanner.planNextBulkBuyAttempt(
            failedAttempt = 1,
            currentBudgetBp = 20_000_000L,
            currentQuantity = 2,
            refreshedFloorBp = 21_500_000L,
            hardMaxBp = 20_000_000L
        )
        assertNull(blocked)
    }
}
