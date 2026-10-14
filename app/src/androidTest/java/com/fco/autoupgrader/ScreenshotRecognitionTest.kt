package com.fco.autoupgrader

import android.graphics.BitmapFactory
import android.graphics.Rect
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ScreenshotRecognitionTest {
    private val context = InstrumentationRegistry.getInstrumentation().context
    private val scanner = FodderSafetyScanner(InstrumentationRegistry.getInstrumentation().targetContext)
    private fun image(name: String) = context.assets.open(name).use { BitmapFactory.decodeStream(it)!! }

    @Test fun liveScreenReadOnly() = runBlocking<Unit> {
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        assertNotNull(bitmap)
        val screen = scanner.detectScreen(bitmap!!)
        assertTrue("Live screen: $screen", screen in setOf(UpgradeScreen.MAIN, UpgradeScreen.SUCCESS, UpgradeScreen.FAILURE,
            UpgradeScreen.OWNED_FODDER, UpgradeScreen.BULK_BUY))
        android.util.Log.i("FCO_READ_ONLY_TEST", "Live screen=$screen; gauge=${scanner.isUpgradeGaugeFullGreen(bitmap)}")
    }

    @Test fun capturedScreens() = runBlocking {
        val empty = image("upgrade-current.png")
        val full = image("upgrade-full-gauge.png")
        val result = image("upgrade-success.png")
        assertEquals(UpgradeScreen.MAIN, scanner.detectScreen(empty))
        assertEquals(UpgradeScreen.MAIN, scanner.detectScreen(full))
        assertEquals(UpgradeScreen.SUCCESS, scanner.detectScreen(result))
        assertEquals(110, scanner.detectCurrentCardOvr(empty))
        assertEquals(110, scanner.detectCurrentCardOvr(full))
        assertFalse(scanner.isUpgradeGaugeFullGreen(empty))
        assertTrue(scanner.isUpgradeGaugeFullGreen(full))
        assertEquals(0, scanner.countFilledGaugeBars(empty))
        assertEquals(5, scanner.countFilledGaugeBars(full))
        assertEquals(0, scanner.countSlottedFodders(empty))
        assertEquals(1, scanner.countSlottedFodders(full))
        val config = UpgradeConfig(context)
        val detector = CardLevelDetector(config)
        for (level in 1..12) {
            InstrumentationRegistry.getInstrumentation().targetContext.assets.open("default_level_$level.png").use {
                config.saveTemplateBitmap(level, BitmapFactory.decodeStream(it))
            }
        }
        val emptyLevel = detector.detectCardLevel(empty, config.getRoiPixelRect(empty.width, empty.height))
        assertEquals(4, emptyLevel.level)
        assertTrue(emptyLevel.confidence >= 0.90f)
        val shifted = config.getRoiPixelRect(full.width, full.height).apply { offset(-68, 0) }
        val previewLevel = detector.detectCardLevel(full, shifted)
        assertEquals(5, previewLevel.level)
        assertEquals(4, previewLevel.level!! - 1)
        assertTrue(scanner.hasPreSlottedFodder(full))
        val resultLevel = detector.detectCardLevel(result, Rect(1133, 1869, 1236, 1950))
        assertEquals(5, resultLevel.level)
        val bulk = image("fodder-bulk-buy.png")
        assertEquals(UpgradeScreen.BULK_BUY, scanner.detectScreen(bulk))
        assertEquals(110 to 111, scanner.scanBulkBuyCurrentOvrRange(bulk))
        assertEquals(10_000L, scanner.scanBulkBuyCurrentPrice(bulk))
        assertEquals(1, scanner.scanBulkBuyQuantity(bulk))
        assertNull(scanner.scanBulkBuyLevels(bulk)) // Cấp tối đa là mọi cấp: không được mua.
        assertNotNull(scanner.findLevelOneChoice(image("fodder-level-dropdown.png")))
        val verified = image("fodder-verified-filter.png")
        assertEquals(1 to 1, scanner.scanBulkBuyLevels(verified))
        assertFalse(scanner.isBulkBuyOneToDiamond(verified))
        assertTrue(scanner.isBulkBuyOneToDiamond(image("fodder-diamond-filter.png")))
        assertNotNull(scanner.findDiamondChoice(image("fodder-level-dropdown.png")))
        assertEquals(112 to 112, scanner.scanBulkBuyCurrentOvrRange(verified))
        assertEquals(2_000_000L, scanner.scanBulkBuyCurrentPrice(verified))
        assertEquals(1, scanner.scanBulkBuyQuantity(verified))
        assertEquals(UpgradeScreen.OWNED_FODDER, scanner.detectScreen(image("fodder-owned.png")))
        val afterBuy = image("fodder-after-buy.png")
        assertEquals(UpgradeScreen.OWNED_FODDER, scanner.detectScreen(afterBuy))
        val inventory = scanner.scanVisibleFodderRows(afterBuy, 112, 112, 2_000_000L)
        assertTrue("Purchased B. Dia +1 must be selectable", inventory.safeRows.any {
            it.ovr == 112 && it.priceBp == 1_320_000L
        })
        val twoSelected = image("fodder-two-selected.png")
        assertEquals(UpgradeScreen.OWNED_FODDER, scanner.detectScreen(twoSelected))
        assertTrue(scanner.isFodderSheetOpen(twoSelected))
        assertEquals(2, scanner.countFilledGaugeBars(twoSelected))
        assertEquals(2, scanner.countSlottedFodders(twoSelected))
        assertFalse(scanner.isUpgradeGaugeFullGreen(twoSelected))
        assertEquals(5, FodderBatchPlanner.needed(true, scanner.countFilledGaugeBars(empty), scanner.countSlottedFodders(empty), 5, false))
        assertEquals(3, FodderBatchPlanner.needed(true, scanner.countFilledGaugeBars(twoSelected), scanner.countSlottedFodders(twoSelected), 5, false))
        assertEquals(0, FodderBatchPlanner.needed(true, scanner.countFilledGaugeBars(full), scanner.countSlottedFodders(full), 5, true))
        assertEquals(UpgradeScreen.BUY_UNAVAILABLE, scanner.detectScreen(image("fodder-buy-unavailable.png")))
        val allBadges = image("all-upgrade-badges.png")
        for (level in 1..12) {
            val col = (level - 1) % 3
            val row = (level - 1) / 3
            val cx = (floatArrayOf(.288f, .539f, .789f)[col] * allBadges.width).toInt()
            val cy = (floatArrayOf(.532f, .579f, .626f, .674f)[row] * allBadges.height).toInt()
            val badge = detector.detectCardLevel(allBadges, Rect(cx - 74, cy - 50, cx + 74, cy + 50))
            assertEquals("Dropdown badge +$level: ${badge.method}", level, badge.level)
        }
    }

    @Test fun debugSdcardImage() = runBlocking {
        val file = java.io.File("/sdcard/test_debug.png")
        if (!file.exists()) return@runBlocking
        val bmp = BitmapFactory.decodeFile(file.absolutePath)
        val text = scanner.readScreenText(bmp)
        val screen = scanner.detectScreen(bmp)
        android.util.Log.e("FCO_OCR_DEBUG", "Text:\n$text\n--> Screen: $screen")
    }
}
