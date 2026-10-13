package com.fco.autoupgrader

import org.junit.Assert.assertEquals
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
}
