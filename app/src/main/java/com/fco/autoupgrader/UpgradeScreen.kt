package com.fco.autoupgrader

import java.text.Normalizer

enum class UpgradeScreen {
    MAIN, OWNED_FODDER, BULK_BUY, SUCCESS, FAILURE,
    UPGRADE_CONFIRM, BUY_CONFIRM, BUY_RESULT, BUY_UNAVAILABLE,
    BP_NOTICE, UNKNOWN;

    companion object {
        internal fun normalize(raw: String): String =
            Normalizer.normalize(raw.lowercase(), Normalizer.Form.NFD)
                .replace(Regex("\\p{M}+"), "").replace('đ', 'd')
                .replace(Regex("\\s+"), " ")

        /**
         * Màn hình có nút/hộp thoại có thể bị bấm nhầm (Xác nhận, Hủy, Mua, Đồng ý...).
         * Khi true, tuyệt đối không chạm mù để "bỏ qua hiệu ứng".
         */
        fun looksInteractive(raw: String): Boolean {
            val spaced = normalize(raw)
            val compact = spaced.replace(" ", "")
            // Không dùng từ chung chung ("nhan", "thoat"...): màn kết quả có "Chạm để thoát" và phải coi là không tương tác.
            val keywords = listOf(
                "xacnhan", "huy", "dongy", "mua", "thulai", "ketnoi", "maychu",
                "tieptuc", "nhanthuong", "nhanqua", "napthem", "naptien", "sudung", "dongcuaso"
            )
            if (keywords.any { it in compact }) return true
            // "OK" và "Đóng" chỉ tính khi đứng riêng thành một từ (tránh khớp "hoạt động"...).
            return Regex("""\bok\b""").containsMatchIn(spaced) || Regex("""\bdong\b""").containsMatchIn(spaced)
        }

        fun fromText(raw: String): UpgradeScreen {
            val text = normalize(raw)
            val compact = text.replace(" ", "") // OCR có thể ghép "thủlàm" hoặc tách từ.
            return when {
                ("muathatbai" in compact || "thatbai" in compact) && ("khongcocauthu" in compact || "dieukienhientai" in compact) -> BUY_UNAVAILABLE
                "ket qua mua so luong lon" in text || "chieu mo thanh cong" in text || "tong so tien chieu mo" in text || "chieumo" in compact -> BUY_RESULT
                "xac nhan mua so luong lon" in text -> BUY_CONFIRM
                "gia cua cau thu da thay doi" in text || "bao ve nang cap bang bp" in text || ("kiem tra lai so bp" in text && "xac nhan" in text) -> BP_NOTICE
                "nangcapthatbai" in compact || ("thatbai" in compact && "mua" !in compact && "khongcocauthu" !in compact && "chieumo" !in compact) -> FAILURE
                ("cham de thoat" in text && ("that bai" in text || "bao ve" in text)) || "phanthuongbaove" in compact -> FAILURE
                "nangcapthanhcong" in compact || ("thanhcong" in compact && "mua" !in compact && "chieumo" !in compact && "chieu mo" !in text && "xacsuat" !in compact && "baove" !in compact && "tangti" !in compact && "tangty" !in compact) -> SUCCESS
                "cham de thoat" in text && "thanh cong" in text && "chieumo" !in compact -> SUCCESS
                "xac nhan nang cap" in text -> UPGRADE_CONFIRM
                "gia toi da moi muc" in text && "so luong" in text -> BULK_BUY
                ("choncauthulamnguyenlieu" in compact || "lamnguyenlieu" in compact) -> OWNED_FODDER
                "xac nhan" in text -> UNKNOWN // Popup chưa có mẫu không được lẫn với nền phía sau.
                ("cap the" in text || "chisoan" in compact || "daotaocauthu" in compact || "thulai" in compact) && "ovr" in text && ("tang ti le" in text || "tang ty le" in text || "tangtile" in compact || "tangtyle" in compact || "xac suat" in text || "xacsuat" in compact || "bao ve" in text || "baove" in compact) -> MAIN
                else -> UNKNOWN
            }
        }
    }
}
