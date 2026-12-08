package com.fco.autoupgrader

import org.junit.Assert.assertEquals
import org.junit.Test

class UpgradeScreenTest {
    @Test fun ownedHeadingMayHaveJoinedOcrWords() {
        assertEquals(UpgradeScreen.OWNED_FODDER, UpgradeScreen.fromText("Chọn cầu thủlàm nguyên liệu nâng cấp OVR Thẻ Giá Khóa Xác nhận"))
    }
    @Test fun resultWithDeltasIsNotUpgradePreview() {
        assertEquals(UpgradeScreen.SUCCESS, UpgradeScreen.fromText("Thành công Cấp thẻ 5 +1 OVR 112 +2 Chạm để thoát"))
        assertEquals(UpgradeScreen.FAILURE, UpgradeScreen.fromText("Thất bại Cấp thẻ 1 Chạm để thoát"))
        assertEquals(UpgradeScreen.FAILURE, UpgradeScreen.fromText("Phần thưởng bảo vệ nâng cấp thẻ J. Stones Cấp thẻ 11 OVR 110 Chạm để thoát"))
        assertEquals(UpgradeScreen.FAILURE, UpgradeScreen.fromText("Nâng cấp thất bại! M. Reus Cấp thẻ 1 OVR 106"))
        assertEquals(UpgradeScreen.SUCCESS, UpgradeScreen.fromText("Nâng cấp thành công! M. Reus Cấp thẻ 4 OVR 110"))
    }
    @Test fun mainScreenWithSuccessProbabilityTextIsNotSuccess() {
        val mainText = "Nâng cấp Bảo vệ cầu thủ Bảo vệ cấp độ nâng cấp Tăng tỉ lệ nâng cấp Cấp thẻ 1 OVR 106 Xác suất thành công sẽ tăng khi sử dụng cầu thủ có chỉ số cao hơn."
        assertEquals(UpgradeScreen.MAIN, UpgradeScreen.fromText(mainText))
    }
    @Test fun dialogsTakePriorityOverBackgroundLabels() {
        assertEquals(UpgradeScreen.BUY_UNAVAILABLE, UpgradeScreen.fromText("Mua thất bại Không có cầu thủ nào đáp ứng điều kiện hiện tại Giá tối đa mỗi mục Số lượng Xác nhận"))
        assertEquals(UpgradeScreen.BUY_CONFIRM, UpgradeScreen.fromText("XÁC NHẬN MUA SỐ LƯỢNG LỚN Giá tối đa mỗi mục Số lượng"))
        assertEquals(UpgradeScreen.BUY_RESULT, UpgradeScreen.fromText("KẾT QUẢ MUA SỐ LƯỢNG LỚN Xác nhận"))
        assertEquals(UpgradeScreen.BUY_RESULT, UpgradeScreen.fromText("SỐ LƯỢNG LỚN Tổng số tiền chiêu mộ 26.22M Đã chiêu mộ thành công tổng cộng 5 cầu thủ. Xác nhận"))
        assertEquals(UpgradeScreen.BUY_RESULT, UpgradeScreen.fromText("Đã chiêu mộ thành công tổng cộng 5 cầu thủ. Xác nhận"))
        assertEquals(UpgradeScreen.UPGRADE_CONFIRM, UpgradeScreen.fromText("Xác nhận nâng cấp Cấp thẻ OVR Tăng tỉ lệ nâng cấp"))
        assertEquals(UpgradeScreen.BP_NOTICE, UpgradeScreen.fromText("Thông báo Giá của cầu thủ đã thay đổi do nâng cấp thành công. Vui lòng kiểm tra lại số BP tiêu hao cần thiết để Bảo vệ nâng cấp bằng BP. Xác nhận"))
    }
    @Test fun interactivePopupsAreNotSafeToBlindTap() {
        assertEquals(true, UpgradeScreen.looksInteractive("Mất kết nối máy chủ Xác nhận"))
        assertEquals(true, UpgradeScreen.looksInteractive("Bạn có muốn tiếp tục? Hủy Đồng ý"))
        assertEquals(false, UpgradeScreen.looksInteractive(""))
        assertEquals(false, UpgradeScreen.looksInteractive("M. Reus +5"))
        assertEquals(true, UpgradeScreen.looksInteractive("Thông báo Tiếp tục"))
        assertEquals(true, UpgradeScreen.looksInteractive("Đóng"))
        assertEquals(true, UpgradeScreen.looksInteractive("Nhận thưởng"))
        assertEquals(true, UpgradeScreen.looksInteractive("OK"))
        // Màn kết quả nâng cấp ("Chạm để thoát") không phải popup có nút
        assertEquals(false, UpgradeScreen.looksInteractive("Thành công Cấp thẻ 5 Chạm để thoát"))
    }
    @Test fun unsupportedScreensStayUnknown() {
        assertEquals(UpgradeScreen.UNKNOWN, UpgradeScreen.fromText("Mất kết nối máy chủ Xác nhận"))
        assertEquals(UpgradeScreen.UNKNOWN, UpgradeScreen.fromText("Lỗi máy chủ Xác nhận Cấp thẻ OVR Tăng tỉ lệ nâng cấp"))
        assertEquals(UpgradeScreen.UNKNOWN, UpgradeScreen.fromText(""))
    }
}
