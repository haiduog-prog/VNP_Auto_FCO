package com.fco.autoupgrader

import kotlin.math.roundToInt

/**
 * Mọi tọa độ chuẩn hóa trong app được tinh chỉnh trên Galaxy S25+ (1440x3120, tỉ lệ 3120/1440).
 * Trên máy cao hơn (vd Pixel 1080x2410) game vẫn vẽ vùng chơi theo tỉ lệ đó và canh sát ĐÁY màn hình,
 * phần dư nằm ở phía trên. Đo thực tế trên Pixel: vùng game cao 1080*3120/1440 = 2340 px,
 * dư 70 px ở đầu; mọi điểm bấm / vùng đọc chuẩn hóa khớp khi tính theo vùng game này.
 *
 * Cách dùng: cắt [topOffset] px đầu của ảnh chụp trước khi phân tích, và cộng [topOffset] vào
 * tung độ mọi lần bấm / vuốt gửi ra màn hình thật.
 */
object GameViewport {
    const val REFERENCE_ASPECT = 3120f / 1440f

    /** Số px dư ở đầu màn hình thật (0 nếu màn hình không cao hơn tỉ lệ chuẩn). */
    fun topOffset(screenWidth: Int, screenHeight: Int): Int {
        if (screenWidth <= 0 || screenHeight <= 0) return 0
        val gameHeight = (screenWidth * REFERENCE_ASPECT).roundToInt()
        return (screenHeight - gameHeight).coerceAtLeast(0)
    }

    /** Chiều cao vùng game (phần màn hình còn lại sau khi bỏ [topOffset]). */
    fun gameHeight(screenWidth: Int, screenHeight: Int): Int =
        screenHeight - topOffset(screenWidth, screenHeight)
}
