package com.fco.autoupgrader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramNotifierTest {

    @Test
    fun formatUpgradeSuccessMessage_includesLevelOvrAttemptAndGoalHeader() {
        val msg = TelegramNotifier.formatUpgradeSuccessMessage(
            fromLevel = 7,
            toLevel = 8,
            targetLevel = 8,
            ovr = 112,
            attempts = 4,
            reachedTarget = true,
            timeText = "10:00:00 02/12/2026"
        )
        assertTrue(msg.contains("ĐẠT CẤP MỤC TIÊU (+8)"))
        assertTrue(msg.contains("+7 ➜ +8 (Đích: +8)"))
        assertTrue(msg.contains("OVR thẻ: 112"))
        assertTrue(msg.contains("Lần nâng thứ: 4"))
        assertTrue(msg.contains("10:00:00 02/12/2026"))
    }

    @Test
    fun formatUpgradeSuccessMessage_normalStepUsesSuccessHeader() {
        val msg = TelegramNotifier.formatUpgradeSuccessMessage(
            fromLevel = 4,
            toLevel = 5,
            targetLevel = 8,
            ovr = null,
            attempts = 1,
            reachedTarget = false,
            timeText = "10:05:00 02/12/2026"
        )
        assertTrue(msg.contains("NÂNG CẤP THÀNH CÔNG"))
        assertTrue(msg.contains("+4 ➜ +5 (Đích: +8)"))
    }

    @Test
    fun formatUpgradeSuccessMessage_includesCostReportWhenProvided() {
        val cost = CostReportSnapshot(
            periodFodderBoughtBp = 26_220_000L,
            periodFodderBoughtCount = 5,
            periodBpProtectionBp = 15_200_000L,
            periodBpProtectionCount = 1,
            sessionFodderBoughtBp = 50_000_000L,
            sessionFodderBoughtCount = 10,
            sessionBpProtectionBp = 30_400_000L,
            sessionBpProtectionCount = 2,
            periodFailures = 0,
            totalFailures = 10,
            totalSuccesses = 1,
            showSessionTotal = true
        )
        val msg = TelegramNotifier.formatUpgradeSuccessMessage(
            fromLevel = 11,
            toLevel = 12,
            targetLevel = 13,
            ovr = 110,
            attempts = 11,
            reachedTarget = false,
            costReport = cost,
            timeText = "10:15:00 02/12/2026"
        )
        assertTrue(msg.contains("Mua phôi: 26.22M BP (5 phôi)"))
        assertTrue(msg.contains("Bảo vệ BP: 15.2M BP (1 lần)"))
        assertTrue(msg.contains("Tổng đợt này: 41.42M BP"))
        assertTrue(msg.contains("Tổng cả phiên: 80.4M BP"))
    }

    @Test
    fun formatFailureCostReportMessage_formatsSeparateFailureSummary() {
        val cost = CostReportSnapshot(
            periodFodderBoughtBp = 0L,
            periodFodderBoughtCount = 0,
            periodBpProtectionBp = 152_000_000L,
            periodBpProtectionCount = 10,
            sessionFodderBoughtBp = 0L,
            sessionFodderBoughtCount = 0,
            sessionBpProtectionBp = 152_000_000L,
            sessionBpProtectionCount = 10,
            periodFailures = 10,
            totalFailures = 10,
            totalSuccesses = 0,
            showSessionTotal = false
        )
        val msg = TelegramNotifier.formatFailureCostReportMessage(
            currentLevel = 11,
            targetLevel = 13,
            ovr = 110,
            costReport = cost,
            timeText = "10:20:00 02/12/2026"
        )
        assertTrue(msg.contains("BÁO CÁO CHI PHÍ (10 LẦN THẤT BẠI)"))
        assertTrue(msg.contains("Thẻ hiện tại: +11 (Đích: +13)"))
        assertTrue(msg.contains("Mua phôi: 0 BP (dùng phôi sẵn)"))
        assertTrue(msg.contains("Bảo vệ BP: 152M BP (10 lần)"))
        assertTrue(msg.contains("Tổng đợt này: 152M BP"))
    }

    @Test
    fun buildSendMessagePayload_escapesQuotesAndNewlines() {
        val payload = TelegramNotifier.buildSendMessagePayload(
            chatId = "123456",
            text = "Line 1\n\"Quoted\" \\path"
        )
        assertEquals(
            """{"chat_id":"123456","text":"Line 1\n\"Quoted\" \\path"}""",
            payload
        )
    }

    @Test
    fun parseLatestChatFromUpdatesJson_returnsMostRecentChatIncludingGroups() {
        val json = """
            {"ok":true,"result":[
              {"update_id":1,"message":{"chat":{"id":111222,"first_name":"Alice","username":"alice_dev","type":"private"}}},
              {"update_id":2,"message":{"chat":{"id":-100987654321,"title":"FCO Group","type":"supergroup"}}}
            ]}
        """.trimIndent()

        val info = TelegramNotifier.parseLatestChatFromUpdatesJson(json)
        assertEquals("-100987654321", info?.chatId)
        assertEquals("FCO Group", info?.displayName)
    }

    @Test
    fun parseLatestChatFromUpdatesJson_returnsNullWhenEmpty() {
        val json = """{"ok":true,"result":[]}"""
        assertNull(TelegramNotifier.parseLatestChatFromUpdatesJson(json))
    }
}
