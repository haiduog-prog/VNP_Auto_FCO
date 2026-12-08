package com.fco.autoupgrader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OcrParserTest {

    @Test
    fun parseBpPriceTokenHandlesSuffixesAndOcrNoise() {
        assertEquals(0L, FodderSafetyScanner.parseBpPriceToken("0"))
        assertEquals(436_000L, FodderSafetyScanner.parseBpPriceToken("436,000"))
        assertEquals(3_540_000L, FodderSafetyScanner.parseBpPriceToken("3.54M"))
        assertEquals(3_610_000L, FodderSafetyScanner.parseBpPriceToken("3.61 M"))
        assertEquals(118_000_000L, FodderSafetyScanner.parseBpPriceToken("118M"))
        assertEquals(1_200_000_000L, FodderSafetyScanner.parseBpPriceToken("1.2B"))
        assertEquals(500_000L, FodderSafetyScanner.parseBpPriceToken("500K"))
        assertEquals(1_000_000L, FodderSafetyScanner.parseBpPriceToken("1.OM BP"))
        assertNull(FodderSafetyScanner.parseBpPriceToken("121"))
        assertEquals(4_350_000L, FodderSafetyScanner.parseBpPriceToken("4,350,000"))
        assertEquals(4_350_000L, FodderSafetyScanner.parseBpPriceToken("4.350.000"))
    }

    @Test
    fun parseBpPriceTokenRejectsBillionSuffixMisreadAsEight() {
        // "1.25B" bị OCR đọc thành "1.258" -> không được thành 1.258 BP
        assertNull(FodderSafetyScanner.parseBpPriceToken("1.258"))
        // "120B" -> "1208"
        assertNull(FodderSafetyScanner.parseBpPriceToken("1208"))
        // "56.1B" -> "56.18"
        assertNull(FodderSafetyScanner.parseBpPriceToken("56.18"))
        assertNull(FodderSafetyScanner.parseBpPriceToken("1,2O8"))
        assertNull(FodderSafetyScanner.parseBpPriceToken("43,60"))
        // "26.22B" -> "26,228" hoặc "26228"; "125.5B" -> "12558": dưới 100K nên phải bị loại
        assertNull(FodderSafetyScanner.parseBpPriceToken("26,228"))
        assertNull(FodderSafetyScanner.parseBpPriceToken("26228"))
        assertNull(FodderSafetyScanner.parseBpPriceToken("12558"))
        // Giá thật từ 100K trở lên vẫn đọc bình thường
        assertEquals(436_000L, FodderSafetyScanner.parseBpPriceToken("436,000"))
    }

    @Test
    fun parseOvrTokenHandlesValidRangeAndOcrNoise() {
        assertEquals(121, FodderSafetyScanner.parseOvrToken("121"))
        assertEquals(108, FodderSafetyScanner.parseOvrToken("1O8"))
        assertEquals(111, FodderSafetyScanner.parseOvrToken("Il1"))
        assertEquals(78, FodderSafetyScanner.parseOvrToken("78"))
        assertNull(FodderSafetyScanner.parseOvrToken("150"))
        assertNull(FodderSafetyScanner.parseOvrToken("12"))
    }

    @Test
    fun parseLevelTextPureHandlesLevels1To13() {
        assertEquals(1, CardLevelDetector.parseLevelTextPure("LV 1"))
        assertEquals(6, CardLevelDetector.parseLevelTextPure("+6"))
        assertEquals(12, CardLevelDetector.parseLevelTextPure("LV\n12"))
        assertEquals(13, CardLevelDetector.parseLevelTextPure("LV 13"))
        assertEquals(5, CardLevelDetector.parseLevelTextPure("LV S"))
        assertEquals(8, CardLevelDetector.parseLevelTextPure("LV B"))
        assertEquals(11, CardLevelDetector.parseLevelTextPure("LV II"))
        assertNull(CardLevelDetector.parseLevelTextPure(""))
        assertNull(CardLevelDetector.parseLevelTextPure("LV 99"))
    }

    @Test
    fun parseLowestMarketPriceFromLineHandlesRealGameStrings() {
        assertEquals(6_090_000L, FodderSafetyScanner.parseLowestMarketPriceFromLine("Giá dự kiến thấp nhất hiện tại theo điều kiện hiện tại:6.09M"))
        assertEquals(11_300_000L, FodderSafetyScanner.parseLowestMarketPriceFromLine("Giá dự kiến thấp nhất hiện tại theo điều kiện hiện tại: 11.3M"))
        assertEquals(18_200_000L, FodderSafetyScanner.parseLowestMarketPriceFromLine("theo điều kiện hiện tại: 18.2M"))
        assertEquals(27_500_000L, FodderSafetyScanner.parseLowestMarketPriceFromLine("tại:27.5M"))
        assertEquals(436_000L, FodderSafetyScanner.parseLowestMarketPriceFromLine("tại: 436,000"))
        assertNull(FodderSafetyScanner.parseLowestMarketPriceFromLine("Không có dữ liệu"))
    }

    @Test
    fun formatBpShortFormatsCleanly() {
        assertEquals("0", FodderSafetyScanner.formatBpShort(0L))
        assertEquals("500K", FodderSafetyScanner.formatBpShort(500_000L))
        assertEquals("2M", FodderSafetyScanner.formatBpShort(2_000_000L))
        assertEquals("10M", FodderSafetyScanner.formatBpShort(10_000_000L))
        assertEquals("15.2M", FodderSafetyScanner.formatBpShort(15_200_000L))
        assertEquals("26.22M", FodderSafetyScanner.formatBpShort(26_220_000L))
        assertEquals("1.5B", FodderSafetyScanner.formatBpShort(1_500_000_000L))
    }

    @Test
    fun parseBulkBuyTotalCostAndCountExtractsExactValues() {
        val sample1 = "SỐ LƯỢNG LỚN Tổng số tiền chiêu mộ 26.22M Đã chiêu mộ thành công tổng cộng 5 cầu thủ. Xác nhận"
        assertEquals(26_220_000L, FodderSafetyScanner.parseBulkBuyTotalCost(sample1))
        assertEquals(5, FodderSafetyScanner.parseBulkBuyCount(sample1))

        val sample2 = "KẾT QUẢ MUA SỐ LƯỢNG LỚN\nTổng số tiền chiêu mộ\n4,350,000\nĐã chiêu mộ thành công tổng cộng 3 cầu thủ."
        assertEquals(4_350_000L, FodderSafetyScanner.parseBulkBuyTotalCost(sample2))
        assertEquals(3, FodderSafetyScanner.parseBulkBuyCount(sample2))
    }

    @Test
    fun parseBpProtectionPopupCostPrefersExact100OrBottomBpRequired() {
        val popup100 = """
            Giá trị cầu thủ
            16,000,000
            BP cần thiết để bảo vệ 100%
            15,200,000
            (95% giá trị của cầu thủ)
            Xác suất bảo vệ
            100%
            Duy trì giá trị tỷ lệ bảo vệ bằng BP
            BP cần thiết
            15.2M
        """.trimIndent()
        assertEquals(15_200_000L, FodderSafetyScanner.parseBpProtectionPopupCost(popup100))

        val popup50 = """
            Giá trị cầu thủ
            16,000,000
            BP cần thiết để bảo vệ 100%
            15,200,000
            Xác suất bảo vệ
            50%
            BP cần thiết
            7.6M
        """.trimIndent()
        assertEquals(7_600_000L, FodderSafetyScanner.parseBpProtectionPopupCost(popup50))
    }

    @Test
    fun findBpAmountNearLabelMatchesTwoColumnOcrLayout() {
        val lines = listOf(
            OcrLineBox("KẾT QUẢ MUA SỐ LƯỢNG LỚN", left = 200, top = 400, right = 1200, bottom = 480),
            OcrLineBox("Tổng số tiền chiêu mộ", left = 120, top = 620, right = 680, bottom = 680),
            OcrLineBox("Đã chiêu mộ thành công tổng cộng 4 cầu thủ.", left = 120, top = 740, right = 1200, bottom = 800),
            // Cột phải tách thành block riêng nằm cuối danh sách
            OcrLineBox("31.4M", left = 1050, top = 618, right = 1320, bottom = 682)
        )
        val cost = FodderSafetyScanner.findBpAmountNearLabel(
            lines = lines,
            screenHeight = 3120,
            labelPredicate = { "tong so tien" in it }
        )
        assertEquals(31_400_000L, cost)
    }
}
