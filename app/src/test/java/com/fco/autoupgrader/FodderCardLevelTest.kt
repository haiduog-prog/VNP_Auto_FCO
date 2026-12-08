package com.fco.autoupgrader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FodderCardLevelTest {

    @Test
    fun parsesPlainAndPrefixedLevels() {
        assertEquals(5, FodderSafetyScanner.parseCardLevelToken("5"))
        assertEquals(8, FodderSafetyScanner.parseCardLevelToken("+8"))
        assertEquals(12, FodderSafetyScanner.parseCardLevelToken("LV 12"))
        assertEquals(10, FodderSafetyScanner.parseCardLevelToken(" 10 "))
        assertEquals(1, FodderSafetyScanner.parseCardLevelToken("l"))
    }

    @Test
    fun rejectsNumbersThatAreNotCardLevels() {
        // OVR, giá, số ngoài 1..13 không được hiểu thành cấp thẻ
        assertNull(FodderSafetyScanner.parseCardLevelToken("132"))
        assertNull(FodderSafetyScanner.parseCardLevelToken("14"))
        assertNull(FodderSafetyScanner.parseCardLevelToken("4.46B"))
        assertNull(FodderSafetyScanner.parseCardLevelToken("12,000"))
        assertNull(FodderSafetyScanner.parseCardLevelToken(""))
        assertNull(FodderSafetyScanner.parseCardLevelToken("Mua"))
    }

    @Test
    fun noLimitAcceptsAnythingEvenUnknownLevel() {
        assertTrue(FodderSafetyScanner.isCardLevelAllowed(null, UpgradeConfig.NO_FODDER_LEVEL_LIMIT))
        assertTrue(FodderSafetyScanner.isCardLevelAllowed(12, UpgradeConfig.NO_FODDER_LEVEL_LIMIT))
    }

    @Test
    fun limitAllowsLevelsUpToMaxInclusive() {
        assertTrue(FodderSafetyScanner.isCardLevelAllowed(1, 5))
        assertTrue(FodderSafetyScanner.isCardLevelAllowed(5, 5))
        assertFalse(FodderSafetyScanner.isCardLevelAllowed(6, 5))
        assertFalse(FodderSafetyScanner.isCardLevelAllowed(10, 5))
    }

    @Test
    fun limitRejectsUnknownLevelForSafety() {
        assertFalse(FodderSafetyScanner.isCardLevelAllowed(null, 5))
    }

    @Test
    fun bulkBuyLevelCellsFollowThreeColumnGrid() {
        val (x1, y1) = FodderSafetyScanner.bulkBuyLevelCell(1)
        assertEquals(0.288f, x1, 0.001f); assertEquals(0.532f, y1, 0.001f)
        val (x5, y5) = FodderSafetyScanner.bulkBuyLevelCell(5)
        assertEquals(0.538f, x5, 0.001f); assertEquals(0.579f, y5, 0.001f)
        val (x12, y12) = FodderSafetyScanner.bulkBuyLevelCell(12)
        assertEquals(0.788f, x12, 0.001f); assertEquals(0.673f, y12, 0.001f)
    }

    @Test
    fun bulkBuyLevelCellRejectsOutOfRange() {
        assertTrue(runCatching { FodderSafetyScanner.bulkBuyLevelCell(13) }.isFailure)
        assertTrue(runCatching { FodderSafetyScanner.bulkBuyLevelCell(0) }.isFailure)
    }

    @Test
    fun parseBulkBuyMaxLevelReadsOneToTwelve() {
        assertEquals(5, FodderSafetyScanner.parseBulkBuyMaxLevel("5"))
        assertEquals(10, FodderSafetyScanner.parseBulkBuyMaxLevel(" 10 "))
        assertEquals(12, FodderSafetyScanner.parseBulkBuyMaxLevel("12"))
        assertEquals(1, FodderSafetyScanner.parseBulkBuyMaxLevel("l"))
        assertNull(FodderSafetyScanner.parseBulkBuyMaxLevel(""))
        assertNull(FodderSafetyScanner.parseBulkBuyMaxLevel("100"))
    }

    @Test
    fun buyOvrCapOnlyLowersWhenSet() {
        assertEquals(110, UpgradeConfig.applyBuyOvrCap(117, 110))
        assertEquals(105, UpgradeConfig.applyBuyOvrCap(105, 110))
        assertEquals(117, UpgradeConfig.applyBuyOvrCap(117, 0))
        assertEquals(117, UpgradeConfig.applyBuyOvrCap(117, 30))
    }
}
