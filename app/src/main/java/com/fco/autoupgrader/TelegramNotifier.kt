package com.fco.autoupgrader

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class TelegramResult(
    val success: Boolean,
    val message: String
)

data class TelegramChatInfo(
    val chatId: String,
    val displayName: String
)

object TelegramNotifier {

    private const val TAG = "FCO_TELEGRAM"
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 10_000

    fun formatCurrentTime(): String {
        return SimpleDateFormat("HH:mm:ss dd/MM/yyyy", Locale.getDefault()).format(Date())
    }

    private fun appendCostReportLines(lines: MutableList<String>, costReport: CostReportSnapshot) {
        val fodderLine = if (costReport.periodFodderBoughtBp > 0L) {
            val countSuffix = if (costReport.periodFodderBoughtCount > 0) " (${costReport.periodFodderBoughtCount} phôi)" else ""
            "  • Mua phôi: ${FodderSafetyScanner.formatBpShort(costReport.periodFodderBoughtBp)} BP$countSuffix"
        } else {
            "  • Mua phôi: 0 BP (dùng phôi sẵn)"
        }
        val bpProtLine = if (costReport.periodBpProtectionBp > 0L) {
            val countSuffix = if (costReport.periodBpProtectionCount > 0) " (${costReport.periodBpProtectionCount} lần)" else ""
            "  • Bảo vệ BP: ${FodderSafetyScanner.formatBpShort(costReport.periodBpProtectionBp)} BP$countSuffix"
        } else {
            "  • Bảo vệ BP: 0 BP"
        }
        lines.add("💰 Chi phí tiêu hao:")
        lines.add(fodderLine)
        lines.add(bpProtLine)
        lines.add("  • Tổng đợt này: ${FodderSafetyScanner.formatBpShort(costReport.periodTotalBp)} BP")
        if (costReport.showSessionTotal) {
            lines.add("  • Tổng cả phiên: ${FodderSafetyScanner.formatBpShort(costReport.sessionTotalBp)} BP")
        }
    }

    fun formatUpgradeSuccessMessage(
        fromLevel: Int?,
        toLevel: Int?,
        targetLevel: Int,
        ovr: Int?,
        attempts: Int,
        reachedTarget: Boolean,
        costReport: CostReportSnapshot? = null,
        timeText: String = formatCurrentTime()
    ): String {
        val header = if (reachedTarget) {
            "🎉 ĐẠT CẤP MỤC TIÊU (+$targetLevel)!"
        } else {
            "✨ NÂNG CẤP THÀNH CÔNG!"
        }
        val levelLine = when {
            fromLevel != null && toLevel != null -> "📈 Cấp thẻ: +$fromLevel ➜ +$toLevel (Đích: +$targetLevel)"
            toLevel != null -> "📈 Cấp thẻ: +$toLevel (Đích: +$targetLevel)"
            else -> "📈 Cấp thẻ: Thành công (Đích: +$targetLevel)"
        }
        val lines = mutableListOf(header, levelLine)
        if (ovr != null && ovr >= 50) {
            lines.add("⚽ OVR thẻ: $ovr")
        }
        val effectiveAttempts = costReport?.attemptsThisLevel?.takeIf { it > 0 } ?: attempts
        if (effectiveAttempts > 0) {
            val totalAttempts = costReport?.totalAttempts ?: 0
            if (totalAttempts > effectiveAttempts) {
                lines.add("🔨 Lần nâng bậc này: $effectiveAttempts (Tổng phiên: $totalAttempts)")
            } else {
                lines.add("🔨 Lần nâng thứ: $effectiveAttempts")
            }
        }
        if (costReport != null) {
            appendCostReportLines(lines, costReport)
        }
        lines.add("🕒 Thời gian: $timeText")
        return lines.joinToString("\n")
    }

    fun formatFailureCostReportMessage(
        currentLevel: Int?,
        targetLevel: Int,
        ovr: Int?,
        costReport: CostReportSnapshot,
        timeText: String = formatCurrentTime()
    ): String {
        val header = "⚠️ BÁO CÁO CHI PHÍ (${costReport.periodFailures} LẦN THẤT BẠI)"
        val levelLine = if (currentLevel != null) {
            "📉 Thẻ hiện tại: +$currentLevel (Đích: +$targetLevel)"
        } else {
            "📉 Thẻ mục tiêu: +$targetLevel"
        }
        val lines = mutableListOf(header, levelLine)
        if (ovr != null && ovr >= 50) {
            lines.add("⚽ OVR thẻ: $ovr")
        }
        lines.add("💥 Thất bại: ${costReport.periodFailures} lần (Tổng thất bại: ${costReport.totalFailures})")
        appendCostReportLines(lines, costReport)
        lines.add("🕒 Thời gian: $timeText")
        return lines.joinToString("\n")
    }

    internal fun escapeJson(value: String): String {
        val sb = StringBuilder(value.length + 16)
        for (ch in value) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        sb.append(String.format("\\u%04x", ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        return sb.toString()
    }

    internal fun buildSendMessagePayload(chatId: String, text: String): String {
        return """{"chat_id":"${escapeJson(chatId.trim())}","text":"${escapeJson(text)}"}"""
    }

    internal fun parseLatestChatFromUpdatesJson(json: String): TelegramChatInfo? {
        val chatBlockRegex = Regex(""""chat"\s*:\s*\{([^{}]*)\}""")
        val matches = chatBlockRegex.findAll(json).toList()
        if (matches.isEmpty()) return null

        val idRegex = Regex(""""id"\s*:\s*(-?\d+)""")
        val usernameRegex = Regex(""""username"\s*:\s*"([^"]+)"""")
        val titleRegex = Regex(""""title"\s*:\s*"([^"]+)"""")
        val firstNameRegex = Regex(""""first_name"\s*:\s*"([^"]+)"""")

        for (match in matches.asReversed()) {
            val body = match.groupValues[1]
            val chatId = idRegex.find(body)?.groupValues?.get(1) ?: continue
            val username = usernameRegex.find(body)?.groupValues?.get(1)?.let { "@$it" }
            val title = titleRegex.find(body)?.groupValues?.get(1)
            val firstName = firstNameRegex.find(body)?.groupValues?.get(1)
            val displayName = title ?: username ?: firstName ?: chatId
            return TelegramChatInfo(chatId = chatId, displayName = displayName)
        }
        return null
    }

    private fun extractErrorDescription(body: String): String? {
        val regex = Regex(""""description"\s*:\s*"([^"]+)"""")
        return regex.find(body)?.groupValues?.get(1)
    }

    suspend fun sendMessage(botToken: String, chatId: String, text: String): TelegramResult {
        val token = botToken.trim()
        val targetChatId = chatId.trim()
        if (token.isEmpty()) {
            return TelegramResult(false, "Chưa nhập Bot Token.")
        }
        if (targetChatId.isEmpty()) {
            return TelegramResult(false, "Chưa nhập Chat ID.")
        }

        return withContext(Dispatchers.IO) {
            var conn: HttpURLConnection? = null
            try {
                val url = URL("https://api.telegram.org/bot$token/sendMessage")
                conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                }

                val payload = buildSendMessagePayload(targetChatId, text)
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                    writer.write(payload)
                    writer.flush()
                }

                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val responseBody = stream?.use { input ->
                    BufferedReader(InputStreamReader(input, Charsets.UTF_8)).readText()
                }.orEmpty()

                if (code in 200..299 && responseBody.contains("\"ok\":true")) {
                    TelegramResult(true, "Đã gửi thông báo Telegram thành công!")
                } else {
                    val desc = extractErrorDescription(responseBody) ?: "HTTP $code"
                    Log.w(TAG, "sendMessage failed: $desc")
                    TelegramResult(false, "Gửi thất bại: $desc")
                }
            } catch (e: Exception) {
                Log.w(TAG, "sendMessage exception", e)
                TelegramResult(false, "Lỗi mạng: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                conn?.disconnect()
            }
        }
    }

    suspend fun fetchLatestChatId(botToken: String): Pair<TelegramChatInfo?, String> {
        val token = botToken.trim()
        if (token.isEmpty()) {
            return null to "Vui lòng nhập Bot Token trước."
        }

        return withContext(Dispatchers.IO) {
            var conn: HttpURLConnection? = null
            try {
                val url = URL("https://api.telegram.org/bot$token/getUpdates?limit=20")
                conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                }

                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val responseBody = stream?.use { input ->
                    BufferedReader(InputStreamReader(input, Charsets.UTF_8)).readText()
                }.orEmpty()

                if (code !in 200..299 || !responseBody.contains("\"ok\":true")) {
                    val desc = extractErrorDescription(responseBody) ?: "HTTP $code"
                    return@withContext null to "Không lấy được Chat ID: $desc"
                }

                val info = parseLatestChatFromUpdatesJson(responseBody)
                if (info == null) {
                    null to "Chưa thấy tin nhắn nào tới bot. Hãy mở Telegram, nhắn /start cho bot rồi bấm lại!"
                } else {
                    info to "Đã lấy Chat ID: ${info.chatId} (${info.displayName})"
                }
            } catch (e: Exception) {
                Log.w(TAG, "fetchLatestChatId exception", e)
                null to "Lỗi mạng: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                conn?.disconnect()
            }
        }
    }
}
