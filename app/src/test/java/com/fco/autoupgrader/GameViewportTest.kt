package com.fco.autoupgrader

import org.junit.Assert.assertEquals
import org.junit.Test

class GameViewportTest {

    @Test
    fun referenceDeviceHasNoOffset() {
        // Galaxy S25+ 1440x3120: đúng tỉ lệ chuẩn nên không đổi gì.
        assertEquals(0, GameViewport.topOffset(1440, 3120))
        assertEquals(3120, GameViewport.gameHeight(1440, 3120))
    }

    @Test
    fun tallerPhoneGetsTopOffset() {
        // Pixel 1080x2410: vùng game 2340 px canh đáy, dư 70 px ở đầu.
        assertEquals(70, GameViewport.topOffset(1080, 2410))
        assertEquals(2340, GameViewport.gameHeight(1080, 2410))
    }

    @Test
    fun shorterScreenNeverGoesNegative() {
        assertEquals(0, GameViewport.topOffset(1080, 2000))
        assertEquals(2000, GameViewport.gameHeight(1080, 2000))
    }

    @Test
    fun invalidSizeIsSafe() {
        assertEquals(0, GameViewport.topOffset(0, 0))
        assertEquals(0, GameViewport.topOffset(-5, 2000))
    }

    @Test
    fun measuredPixelPointsMapToReferenceCoordinates() {
        // Điểm đo trực tiếp trên Pixel (px thật) -> toạ độ chuẩn hóa mà code đang dùng.
        val off = GameViewport.topOffset(1080, 2410)
        val h = GameViewport.gameHeight(1080, 2410).toFloat()
        assertEquals(0.678f, (1657 - off) / h, 0.005f) // ô phôi đầu
        assertEquals(0.824f, (1998 - off) / h, 0.005f) // nút bảo vệ cấp độ
        assertEquals(0.361f, (920 - off) / h, 0.005f)  // mũi tên ▼ đóng bảng kho
        assertEquals(0.405f, (1027 - off) / h, 0.006f) // hàng tab kho
    }
}
