package com.fco.autoupgrader

import java.text.Normalizer

enum class UpgradeScreen {
    MAIN, OWNED_FODDER, BULK_BUY, SUCCESS, FAILURE,
    UPGRADE_CONFIRM, BUY_CONFIRM, BUY_RESULT, BUY_UNAVAILABLE, UNKNOWN;

    companion object {
        fun fromText(raw: String): UpgradeScreen {
            val text = Normalizer.normalize(raw.lowercase(), Normalizer.Form.NFD)
                .replace(Regex("\\p{M}+"), "").replace('đ', 'd')
                .replace(Regex("\\s+"), " ")
            val compact = text.replace(" ", "") // OCR có thể ghép "thủlàm" hoặc tách từ.
            return when {
                ("muathatbai" in compact || "thatbai" in compact) && ("khongcocauthu" in compact || "dieukienhientai" in compact) -> BUY_UNAVAILABLE
                "ket qua mua so luong lon" in text -> BUY_RESULT
                "xac nhan mua so luong lon" in text -> BUY_CONFIRM
                "cham de thoat" in text && "thanh cong" in text -> SUCCESS
                "cham de thoat" in text && "that bai" in text -> FAILURE
                "xac nhan nang cap" in text -> UPGRADE_CONFIRM
                "gia toi da moi muc" in text && "so luong" in text -> BULK_BUY
                "choncauthulamnguyenlieu" in compact && "khoa" in text -> OWNED_FODDER
                "xac nhan" in text -> UNKNOWN // Popup chưa có mẫu không được lẫn với nền phía sau.
                "cap the" in text && "ovr" in text && "tang ti le nang cap" in text -> MAIN
                else -> UNKNOWN
            }
        }
    }
}
