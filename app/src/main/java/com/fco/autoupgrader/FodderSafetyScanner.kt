package com.fco.autoupgrader

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Color
import android.graphics.PointF
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.text.Normalizer
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToInt

data class SafeFodderRow(
    val ovr: Int,
    val priceBp: Long,
    val priceText: String,
    val checkboxPoint: PointF,
    val rowCenterY: Int
)

data class FodderScanReport(
    val safeRows: List<SafeFodderRow>,
    val rejectedSummary: String,
    val minVisibleOvr: Int? = null,
    val maxVisibleOvr: Int? = null,
    val isDescendingOrder: Boolean = false,
    val alreadyTickedCount: Int = 0,
    val validHigherOvrsSeen: Set<Int> = emptySet(),
    val seenOvrs: Set<Int> = emptySet(),
    /** Số dòng bị loại vì giá vượt trần BP (dùng để chẩn đoán việc mua lại lặp). */
    val overPriceRejectedCount: Int = 0
)

data class OcrLineBox(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
}

class FodderSafetyScanner(context: Context) {
    private val diamondTemplate = context.assets.open("bulk_diamond.png").use { BitmapFactory.decodeStream(it)!! }

    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    fun close() {
        runCatching { recognizer.close() }
    }

    // Cache OCR toàn màn hình theo đúng đối tượng ảnh: cùng một ảnh chụp thường bị phân loại 2-3 lần.
    private val screenTextLock = Any()
    private var lastScreenBitmap: java.lang.ref.WeakReference<Bitmap>? = null
    private var lastScreenText: String = ""

    /** OCR toàn màn hình (thu nhỏ về rộng tối đa [FULL_SCREEN_OCR_MAX_WIDTH] để nhanh hơn), có cache theo ảnh. */
    private suspend fun fullScreenText(bitmap: Bitmap): String {
        synchronized(screenTextLock) {
            if (lastScreenBitmap?.get() === bitmap) return lastScreenText
        }
        val text = withContext(Dispatchers.Default) {
            val soft = ensureSoftware(bitmap)
            val scaled = if (soft.width > FULL_SCREEN_OCR_MAX_WIDTH) {
                val ratio = FULL_SCREEN_OCR_MAX_WIDTH.toFloat() / soft.width
                Bitmap.createScaledBitmap(soft, FULL_SCREEN_OCR_MAX_WIDTH, (soft.height * ratio).roundToInt(), true)
            } else soft
            // Ảnh tạm chỉ được giải phóng sau khi ML Kit xử lý xong (kể cả khi coroutine bị hủy giữa chừng).
            val toRecycle = buildList {
                if (scaled !== soft) add(scaled)
                if (soft !== bitmap) add(soft)
            }
            runOcrThenRecycle(scaled, toRecycle)?.text.orEmpty()
        }
        synchronized(screenTextLock) {
            lastScreenBitmap = java.lang.ref.WeakReference(bitmap)
            lastScreenText = text
        }
        return text
    }

    suspend fun detectScreen(bitmap: Bitmap): UpgradeScreen {
        val text = fullScreenText(bitmap)
        val screen = UpgradeScreen.fromText(text)
        if (screen == UpgradeScreen.UNKNOWN) android.util.Log.i("FCO_SCREEN", text)
        return screen
    }

    /** Màn hình đang có nút/hộp thoại có thể bị bấm nhầm (dùng trước mọi cú chạm "bỏ qua hiệu ứng"). */
    suspend fun isInteractiveScreen(bitmap: Bitmap): Boolean =
        UpgradeScreen.looksInteractive(fullScreenText(bitmap))

    private suspend fun readRegion(bitmap: Bitmap, left: Float, top: Float, right: Float, bottom: Float): String =
        withContext(Dispatchers.Default) {
            val soft = ensureSoftware(bitmap)
            val x = (left * soft.width).roundToInt()
            val y = (top * soft.height).roundToInt()
            val crop = Bitmap.createBitmap(soft, x, y,
                ((right - left) * soft.width).roundToInt(), ((bottom - top) * soft.height).roundToInt())
            // ML Kit dễ bỏ qua một chữ số đơn lẻ (đặc biệt số lượng 1).
            val enlarged = Bitmap.createScaledBitmap(crop, crop.width * 3, crop.height * 3, true)
            val padded = Bitmap.createBitmap(enlarged.width + 200, enlarged.height + 60, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(padded)
            canvas.drawColor(Color.WHITE)
            canvas.drawText("LV", 15f, padded.height * 0.65f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = 72f
            })
            canvas.drawBitmap(enlarged, 160f, 30f, null)
            // Ảnh tạm (phóng to x3) khá lớn và được tạo mỗi lần đọc vùng: giải phóng ngay khi ML Kit xử lý xong
            // (không recycle trong finally vì khi bị hủy ML Kit có thể còn đang đọc ảnh ở luồng nền).
            val toRecycle = buildList {
                add(padded)
                if (enlarged !== crop) add(enlarged)
                if (crop !== soft) add(crop)
                if (soft !== bitmap) add(soft)
            }
            runOcrThenRecycle(padded, toRecycle)?.text.orEmpty().replace("LV", "").replace("I", "1").replace("l", "1")
        }

    // Trên thẻ bên trái luôn là OVR hiện tại của thẻ đang đập.
    // Nếu OCR trên thẻ không bắt được, fallback sang đọc dòng OVR ở bảng thông số bên phải (bảng bên phải hiển thị target OVR kèm +1, nên cần trừ 1 để ra OVR hiện tại).
    suspend fun detectCurrentCardOvr(bitmap: Bitmap): Int? {
        val left = Regex("""\b([5-9]\d|1\d\d)\b""").find(
            readRegion(bitmap, 0.080f, 0.215f, 0.185f, 0.258f)
        )?.value?.toIntOrNull()
        if (left != null) return left
        val targetOvr = detectTargetCardOvr(bitmap) ?: return null
        return (targetOvr - 1).coerceAtLeast(50)
    }

    suspend fun scanBulkBuyQuantity(bitmap: Bitmap): Int? {
        val raw = readRegion(bitmap, 0.680f, 0.741f, 0.830f, 0.782f)
        return Regex("""\b([1-5])\b""").find(raw)?.value?.toIntOrNull()
            ?: Regex("""([1-5])""").find(raw)?.value?.toIntOrNull()
    }

    suspend fun scanBulkBuyLevels(bitmap: Bitmap): Pair<Int, Int>? {
        val min = Regex("""\b(10|[1-9])\b""").find(readRegion(bitmap, 0.57f, 0.45f, 0.67f, 0.49f))?.value?.toIntOrNull()
        val max = Regex("""\b(10|[1-9])\b""").find(readRegion(bitmap, 0.80f, 0.45f, 0.90f, 0.49f))?.value?.toIntOrNull()
        return if (min != null && max != null) min to max else null
    }

    private fun isDiamondAt(bitmap: Bitmap, centerX: Float, centerY: Float): Boolean {
        val soft = ensureSoftware(bitmap)
        val crop = Bitmap.createBitmap(soft, ((centerX - .035f) * soft.width).roundToInt(),
            ((centerY - .011f) * soft.height).roundToInt(), (.070f * soft.width).roundToInt(), (.022f * soft.height).roundToInt())
        val sample = Bitmap.createScaledBitmap(crop, 32, 20, true)
        val template = Bitmap.createScaledBitmap(diamondTemplate, 32, 20, true)
        var error = 0L
        for (y in 0 until 20) for (x in 0 until 32) {
            val a = sample.getPixel(x, y)
            val b = template.getPixel(x, y)
            error += abs(Color.red(a) - Color.red(b)) + abs(Color.green(a) - Color.green(b)) + abs(Color.blue(a) - Color.blue(b))
        }
        return error.toFloat() / (32 * 20 * 3 * 255) < .22f
    }

    suspend fun isBulkBuyOneToDiamond(bitmap: Bitmap): Boolean =
        Regex("""\b1\b""").containsMatchIn(readRegion(bitmap, .57f, .45f, .67f, .49f)) &&
            isDiamondAt(bitmap, .840f, .476f)

    fun findDiamondChoice(bitmap: Bitmap): PointF? =
        if (isDiamondAt(bitmap, .288f, .720f)) PointF(bitmap.width * .288f, bitmap.height * .720f) else null

    /** Ô cấp tối đa [maxLevel] trong dropdown: 13 = kim cương (xác minh bằng mẫu), 1..12 = ô số theo lưới cố định. */
    fun findMaxLevelChoice(bitmap: Bitmap, maxLevel: Int): PointF? {
        if (maxLevel >= UpgradeConfig.NO_FODDER_LEVEL_LIMIT) return findDiamondChoice(bitmap)
        val (x, y) = bulkBuyLevelCell(maxLevel.coerceIn(1, 12))
        return PointF(bitmap.width * x, bitmap.height * y)
    }

    /** Chữ OCR thô của ô cấp tối đa (để log/chẩn đoán). */
    suspend fun readBulkBuyMaxLevelRaw(bitmap: Bitmap): String = readRegion(bitmap, .80f, .45f, .90f, .49f)

    /** Bộ lọc chợ đang là "1 ~ maxLevel" (13 = kim cương). */
    suspend fun isBulkBuyLevelRange(bitmap: Bitmap, maxLevel: Int): Boolean {
        if (maxLevel >= UpgradeConfig.NO_FODDER_LEVEL_LIMIT) {
            // Mẫu kim cương có thể khớp nhầm huy hiệu xám/đồng: nếu ô max đọc ra số cấp rõ ràng thì không phải kim cương.
            return isBulkBuyOneToDiamond(bitmap) && parseBulkBuyMaxLevel(readBulkBuyMaxLevelRaw(bitmap)) == null
        }
        val minOk = Regex("""\b1\b""").containsMatchIn(readRegion(bitmap, .57f, .45f, .67f, .49f))
        return minOk && parseBulkBuyMaxLevel(readBulkBuyMaxLevelRaw(bitmap)) == maxLevel
    }

    suspend fun findLevelOneChoice(bitmap: Bitmap): PointF? {
        // Chữ số đơn lẻ trong lưới thường bị OCR toàn màn bỏ qua.
        // Xác minh cả hai ô đầu để không nhầm với bộ lọc OVR bên dưới.
        val first = readRegion(bitmap, 0.245f, 0.515f, 0.335f, 0.551f).trim()
        val second = readRegion(bitmap, 0.498f, 0.515f, 0.578f, 0.551f).trim()
        if (first == "1" && second == "2") return PointF(bitmap.width * 0.29f, bitmap.height * 0.532f)
        val text = runOcr(ensureSoftware(bitmap)) ?: return null
        for (block in text.textBlocks) for (line in block.lines) for (element in line.elements) {
            val box = element.boundingBox ?: continue
            val x = box.centerX().toFloat() / bitmap.width
            val y = box.centerY().toFloat() / bitmap.height
            if (element.text.trim() == "1" && x in 0.16f..0.36f && y in 0.50f..0.57f) {
                return PointF(box.centerX().toFloat(), box.centerY().toFloat())
            }
        }
        return null
    }

    suspend fun readScreenText(bitmap: Bitmap): String = fullScreenText(bitmap)

    /**
     * Đọc chỉ số OVR của cầu thủ đang được nâng cấp trên màn hình chính (nằm ngay dưới dòng Cấp thẻ).
     * Trên màn hình 1440x3120 của FC Online M: x = 0.795..0.915, y = 0.245..0.276
     */
    suspend fun detectTargetCardOvr(fullScreenBitmap: Bitmap): Int? {
        val soft = ensureSoftware(fullScreenBitmap)
        val w = soft.width
        val h = soft.height
        val left = (0.790f * w).roundToInt().coerceIn(0, w - 10)
        val top = (0.244f * h).roundToInt().coerceIn(0, h - 10)
        val right = (0.918f * w).roundToInt().coerceIn(left + 10, w)
        val bottom = (0.278f * h).roundToInt().coerceIn(top + 10, h)

        val crop = Bitmap.createBitmap(soft, left, top, right - left, bottom - top)
        val visionText = runOcr(crop) ?: return null
        val cleaned = visionText.text.replace(" ", "").replace("\n", "")
        val match = Regex("""\b([5-9]\d|1\d\d)\b""").find(cleaned)
            ?: Regex("""([5-9]\d|1\d\d)""").find(cleaned)
        return match?.groupValues?.get(1)?.toIntOrNull()
    }

    /**
     * Quét toàn bộ bảng "Chọn cầu thủ làm nguyên liệu nâng cấp" đang hiển thị trên màn hình,
     * đọc OVR + Giá BP + Kiểm tra thẻ +1 + Kiểm tra chưa khóa của từng dòng.
     */
    suspend fun scanVisibleFodderRows(
        fullScreenBitmap: Bitmap,
        minAllowedOvr: Int,
        maxAllowedOvr: Int,
        maxBpAllowed: Long,
        // Cấp thẻ (+N) tối đa của phôi; 13 = không giới hạn. Phôi phải thỏa cả trần OVR lẫn mức này.
        maxCardLevel: Int = UpgradeConfig.NO_FODDER_LEVEL_LIMIT
    ): FodderScanReport = withContext(Dispatchers.Default) {
        val soft = ensureSoftware(fullScreenBitmap)
        val screenW = soft.width
        val screenH = soft.height

        // Vùng bảng danh sách cầu thủ phôi: từ y = 46.8% đến 93.8% chiều cao màn hình
        // Cắt từ x = 45% đến 93% để lấy cột OVR, cột Thẻ (+1..+8), và cột Giá BP
        val cropLeft = (0.45f * screenW).roundToInt()
        val cropTop = (0.468f * screenH).roundToInt()
        val cropRight = (0.925f * screenW).roundToInt()
        val cropBottom = (0.938f * screenH).roundToInt()

        if (cropRight <= cropLeft + 20 || cropBottom <= cropTop + 20) {
            return@withContext FodderScanReport(emptyList(), "Vùng bảng phôi không hợp lệ")
        }

        val rawTableCrop = Bitmap.createBitmap(
            soft,
            cropLeft,
            cropTop,
            cropRight - cropLeft,
            cropBottom - cropTop
        )
        // Thu nhỏ ảnh xuống 50% trước khi đưa vào ML Kit OCR giúp tăng tốc nhận diện 2.5-3x
        // trong khi chữ số OVR/Giá trên màn 1440x3120 vẫn sắc nét (~22px).
        val downscale = if (rawTableCrop.width >= 500) 0.5f else 1.0f
        val tableCrop = if (downscale < 1.0f) {
            Bitmap.createScaledBitmap(
                rawTableCrop,
                (rawTableCrop.width * downscale).roundToInt().coerceAtLeast(1),
                (rawTableCrop.height * downscale).roundToInt().coerceAtLeast(1),
                true
            )
        } else {
            rawTableCrop
        }
        val invScale = 1.0f / downscale

        val visionText = runOcr(tableCrop)
            ?: return@withContext FodderScanReport(emptyList(), "Lỗi OCR bảng phôi")

        // Gom các đoạn text (Line/Element) theo từng dòng ngang dựa vào tọa độ Y (trên màn hình gốc)
        data class TokenItem(val text: String, val centerXScreen: Int, val centerYScreen: Int)

        val tokens = mutableListOf<TokenItem>()
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                // Thêm từng element (từ/số đơn lẻ) để lấy đúng tọa độ tâm của OVR và Giá BP
                for (elem in line.elements) {
                    val elemBox = elem.boundingBox ?: continue
                    val cx = cropLeft + (elemBox.centerX() * invScale).roundToInt()
                    val cy = cropTop + (elemBox.centerY() * invScale).roundToInt()
                    tokens.add(TokenItem(elem.text.trim(), cx, cy))
                }
                // Đồng thời thêm cả dòng đầy đủ
                val lineBox = line.boundingBox ?: continue
                tokens.add(
                    TokenItem(
                        line.text.trim(),
                        cropLeft + (lineBox.centerX() * invScale).roundToInt(),
                        cropTop + (lineBox.centerY() * invScale).roundToInt()
                    )
                )
            }
        }

        // Phân cụm các token theo từng hàng cầu thủ dựa vào Y (khoảng 0.018f * screenH ~ 56px trên S25 Ultra)
        val clusterThreshold = (0.018f * screenH).roundToInt().coerceIn(35, 65)
        val sortedByY = tokens.sortedBy { it.centerYScreen }
        val rowClusters = mutableListOf<MutableList<TokenItem>>()
        for (tk in sortedByY) {
            val existing = rowClusters.lastOrNull()
            if (existing != null && abs(existing.map { it.centerYScreen }.average() - tk.centerYScreen) <= clusterThreshold) {
                existing.add(tk)
            } else {
                rowClusters.add(mutableListOf(tk))
            }
        }

        val minOvr = minAllowedOvr.coerceAtLeast(40)
        val maxOvr = maxAllowedOvr.coerceAtLeast(minOvr)

        val safeList = mutableListOf<SafeFodderRow>()
        val rejectedReasons = mutableListOf<String>()
        val seenOvrs = mutableListOf<Int>()
        val validHigherOvrsSeen = mutableSetOf<Int>()
        var alreadyTickedCount = 0
        var overPriceRejectedCount = 0

        for (cluster in rowClusters) {
            val rowY = cluster.map { it.centerYScreen }.average().roundToInt()
            if (rowY < (0.470f * screenH).roundToInt() || rowY > (0.938f * screenH).roundToInt()) {
                continue
            }

            var rowOvr: Int? = null
            var rowPriceBp: Long? = null
            var rowPriceRaw = ""
            var rowCardLevel: Int? = null

            for (item in cluster) {
                val normX = item.centerXScreen.toFloat() / screenW
                // Cột Thẻ (huy hiệu +N) nằm ở khoảng 0.615 .. 0.69 chiều ngang màn hình
                if (normX in 0.615f..0.69f && rowCardLevel == null) {
                    rowCardLevel = parseCardLevelToken(item.text)
                }
                // Cột OVR nằm ở khoảng 0.46 .. 0.61 chiều ngang màn hình
                if (normX in 0.46f..0.61f && rowOvr == null) {
                    val parsedOvr = parseOvrToken(item.text)
                    if (parsedOvr != null) {
                        rowOvr = parsedOvr
                    }
                }
                // Cột Giá BP nằm ở khoảng 0.69 .. 0.925 chiều ngang màn hình
                if (normX in 0.69f..0.925f && rowPriceBp == null) {
                    val parsedBp = parseBpPriceToken(item.text)
                    if (parsedBp != null) {
                        rowPriceBp = parsedBp
                        rowPriceRaw = item.text
                    }
                }
            }

            val ovrVal = rowOvr ?: continue
            seenOvrs.add(ovrVal)
            val bpVal = rowPriceBp ?: continue
            android.util.Log.d("FCO_FODDER", "ovr=$ovrVal bp=$bpVal y=$rowY grey=${isRowBadgeLevel1Grey(soft, screenW, rowY)} unlocked=${isRowUnlockedAndUnticked(soft, screenW, rowY)}")

            // Kiểm tra 1: Loại bỏ thẻ Giá = 0 (thẻ giới hạn/sự kiện không giao dịch được)
            if (bpVal <= 0L) {
                rejectedReasons.add("OVR $ovrVal(Giá=0)")
                continue
            }

            // Kiểm tra 2: Giới hạn Giá BP tối đa (so sánh trực tiếp với trần an toàn được truyền vào)
            if (bpVal > maxBpAllowed) {
                overPriceRejectedCount++
                rejectedReasons.add("OVR $ovrVal($rowPriceRaw>${formatBpShort(maxBpAllowed)})")
                continue
            }

            // Kiểm tra 3: Giới hạn OVR tương đương thẻ đang đập
            if (ovrVal !in minOvr..maxOvr) {
                if (ovrVal > maxOvr && isRowUnlockedAndUnticked(soft, screenW, rowY)) {
                    validHigherOvrsSeen.add(ovrVal)
                }
                rejectedReasons.add("OVR $ovrVal(ngoài $minOvr..$maxOvr)")
                continue
            }

            // Kiểm tra nếu dòng đã được tích trước đó (màu xanh dương có dấu check)
            if (isRowAlreadyTicked(soft, screenW, rowY)) {
                alreadyTickedCount++
                continue
            }

            // Kiểm tra ô chưa bị khóa và chưa tích
            if (!isRowUnlockedAndUnticked(soft, screenW, rowY)) {
                continue
            }

            // Kiểm tra cấp thẻ phôi (chỉ khi có giới hạn): token OCR của cột Thẻ, không có thì đọc riêng ô huy hiệu.
            if (maxCardLevel < UpgradeConfig.NO_FODDER_LEVEL_LIMIT) {
                if (rowCardLevel == null) {
                    rowCardLevel = readRowCardLevel(soft, rowY)
                }
                if (!isCardLevelAllowed(rowCardLevel, maxCardLevel)) {
                    rejectedReasons.add(
                        if (rowCardLevel == null) "OVR $ovrVal(không rõ cấp thẻ)"
                        else "OVR $ovrVal(+$rowCardLevel>+$maxCardLevel)"
                    )
                    android.util.Log.d("FCO_FODDER", "Loại phôi ovr=$ovrVal y=$rowY: cấp thẻ=${rowCardLevel ?: "?"} > tối đa +$maxCardLevel")
                    continue
                }
            }

            val checkX = 0.943f * screenW
            safeList.add(
                SafeFodderRow(
                    ovr = ovrVal,
                    priceBp = bpVal,
                    priceText = rowPriceRaw,
                    checkboxPoint = PointF(checkX, rowY.toFloat()),
                    rowCenterY = rowY
                )
            )
        }

        val summary = if (rejectedReasons.isEmpty()) {
            "Không có dòng bị loại"
        } else {
            "Đã né: " + rejectedReasons.take(3).joinToString(", ")
        }
        FodderScanReport(
            safeRows = safeList,
            rejectedSummary = summary,
            minVisibleOvr = seenOvrs.minOrNull(),
            maxVisibleOvr = seenOvrs.maxOrNull(),
            isDescendingOrder = seenOvrs.size >= 2 && seenOvrs.first() > seenOvrs.last(),
            alreadyTickedCount = alreadyTickedCount,
            validHigherOvrsSeen = validHigherOvrsSeen,
            seenOvrs = seenOvrs.toSet(),
            overPriceRejectedCount = overPriceRejectedCount
        )
    }

    /** OCR riêng ô huy hiệu cấp thẻ (cột "Thẻ", x ≈ 0.62..0.685) của dòng có tâm y = [rowCenterY] (px). */
    private suspend fun readRowCardLevel(bitmap: Bitmap, rowCenterY: Int): Int? {
        val h = bitmap.height.toFloat()
        val raw = readRegion(
            bitmap,
            0.620f,
            ((rowCenterY - 0.013f * h) / h).coerceIn(0f, 0.97f),
            0.685f,
            ((rowCenterY + 0.013f * h) / h).coerceIn(0.02f, 1f)
        )
        return parseCardLevelToken(raw)
    }

    /**
     * Kiểm tra màu nền huy hiệu cấp thẻ ở cột "Thẻ" (x ≈ 0.640 * screenW):
     * Thẻ +1 có nền màu xám slate (R, G, B nằm trong khoảng 50..125 và độ lệch màu |R-B| <= 24).
     * Thẻ +2..+4 có màu đồng (R-B > 50), thẻ +5..+7 màu bạc sáng, thẻ +8 màu vàng.
     */
    fun isRowBadgeLevel1Grey(bitmap: Bitmap, screenW: Int, rowCenterY: Int): Boolean {
        val baseSampleX = (0.640f * screenW).roundToInt().coerceIn(0, bitmap.width - 1)
        val sampleRadius = ((0.008f * bitmap.height).roundToInt()).coerceIn(12, 28)
        val dxOffsets = intArrayOf(-12, 0, 12)
        for (dx in dxOffsets) {
            val sampleX = (baseSampleX + dx).coerceIn(0, bitmap.width - 1)
            for (dy in -sampleRadius..sampleRadius step 4) {
                val y = (rowCenterY + dy).coerceIn(0, bitmap.height - 1)
                val c = bitmap.getPixel(sampleX, y)
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                // Bỏ qua pixel nền trắng của dòng
                if (r > 210 && g > 210 && b > 210) continue
                // Kiểm tra màu xám đặc trưng của huy hiệu [+1]
                if (r in 50..125 && g in 55..125 && b in 60..130 && abs(r - b) <= 24 && abs(r - g) <= 20) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * Kiểm tra xem ô checkbox tại hàng này đã có dấu tích xanh [☑] hay chưa.
     */
    fun isRowAlreadyTicked(bitmap: Bitmap, screenW: Int, rowCenterY: Int): Boolean {
        val checkCenterX = (0.943f * screenW).roundToInt().coerceIn(0, bitmap.width - 1)
        for (dx in -18..18 step 4) {
            for (dy in -18..18 step 4) {
                val cx = (checkCenterX + dx).coerceIn(0, bitmap.width - 1)
                val cy = (rowCenterY + dy).coerceIn(0, bitmap.height - 1)
                val p = bitmap.getPixel(cx, cy)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                if (b > 175 && r < 85 && g in 100..220) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * Kiểm tra cột Checkbox/Khóa (x ≈ 0.943 * screenW):
     * - Nếu dòng đang mở khóa và chưa tích `[ ]`, tâm ô vuông có màu trắng sáng (R,G,B > 190) và không chứa pixel xanh dương.
     * - Nếu dòng bị Khóa `🔒` hoặc đã tích `[✓]`, trả về false.
     */
    private fun isRowUnlockedAndUnticked(bitmap: Bitmap, screenW: Int, rowCenterY: Int): Boolean {
        if (isRowAlreadyTicked(bitmap, screenW, rowCenterY)) return false
        val checkCenterX = (0.943f * screenW).roundToInt().coerceIn(0, bitmap.width - 1)
        var whiteCount = 0
        var darkCount = 0
        for (dx in -16..16 step 4) {
            for (dy in -16..16 step 4) {
                val cx = (checkCenterX + dx).coerceIn(0, bitmap.width - 1)
                val cy = (rowCenterY + dy).coerceIn(0, bitmap.height - 1)
                val c = bitmap.getPixel(cx, cy)
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                if (r > 190 && g > 190 && b > 190) {
                    whiteCount++
                } else if (r < 75 && g < 75 && b < 75) {
                    darkCount++
                }
            }
        }
        return whiteCount >= 8 && darkCount <= 8
    }

    /**
     * Đọc ô "Giá tối đa mỗi mục" trong tab Mua số lượng lớn (x = 0.45..0.95, y = 0.665..0.715).
     */
    suspend fun scanBulkBuyCurrentPrice(fullScreenBitmap: Bitmap): Long? {
        val soft = ensureSoftware(fullScreenBitmap)
        val w = soft.width
        val h = soft.height
        val left = (0.45f * w).roundToInt().coerceIn(0, w - 10)
        val top = (0.665f * h).roundToInt().coerceIn(0, h - 10)
        val right = (0.95f * w).roundToInt().coerceIn(left + 10, w)
        val bottom = (0.715f * h).roundToInt().coerceIn(top + 10, h)

        val crop = Bitmap.createBitmap(soft, left, top, right - left, bottom - top)
        val visionText = runOcr(crop) ?: return null
        val cleaned = visionText.text.replace("\n", " ").trim()
        for (token in cleaned.split(" ")) {
            val bp = parseBpPriceToken(token)
            if (bp != null && bp >= 10_000L) {
                return bp
            }
        }
        return parseBpPriceToken(cleaned)
    }

    /**
     * Đọc dòng "Giá dự kiến thấp nhất hiện tại theo điều kiện hiện tại: 11.3M"
     * nằm ngay phía trên 2 nút đáy trong tab Mua số lượng lớn (x = 0.05..0.98, y = 0.908..0.946).
     */
    suspend fun scanBulkBuyLowestMarketPrice(fullScreenBitmap: Bitmap): Long? =
        withContext(Dispatchers.Default) {
            val soft = ensureSoftware(fullScreenBitmap)
            val w = soft.width
            val h = soft.height
            val left = (0.05f * w).roundToInt().coerceIn(0, w - 10)
            val top = (0.908f * h).roundToInt().coerceIn(0, h - 10)
            val right = (0.98f * w).roundToInt().coerceIn(left + 10, w)
            val bottom = (0.946f * h).roundToInt().coerceIn(top + 10, h)

            val crop = Bitmap.createBitmap(soft, left, top, right - left, bottom - top)
            val visionText = runOcr(crop) ?: return@withContext null
            val raw = visionText.text.replace("\n", " ").trim()
            val parsed = parseLowestMarketPriceFromLine(raw)
            android.util.Log.d("FCO_BUY", "Giá sàn dự kiến OCR='$raw' -> $parsed BP")
            parsed
        }

    /**
     * Đọc dải OVR hiện tại trong tab Mua số lượng lớn (ô Min OVR và Max OVR tại x = 0.55..0.97, y = 0.505..0.550).
     */
    suspend fun scanBulkBuyCurrentOvrRange(fullScreenBitmap: Bitmap): Pair<Int, Int>? {
        val soft = ensureSoftware(fullScreenBitmap)
        val w = soft.width
        val h = soft.height
        val left = (0.55f * w).roundToInt().coerceIn(0, w - 10)
        val top = (0.505f * h).roundToInt().coerceIn(0, h - 10)
        val right = (0.97f * w).roundToInt().coerceIn(left + 10, w)
        val bottom = (0.550f * h).roundToInt().coerceIn(top + 10, h)

        val crop = Bitmap.createBitmap(soft, left, top, right - left, bottom - top)
        val visionText = runOcr(crop) ?: return null
        val digits = Regex("""\b([5-9]\d|1[0-4]\d)\b""").findAll(visionText.text)
            .mapNotNull { it.value.toIntOrNull() }
            .toList()
        return if (digits.size >= 2) {
            Pair(digits[0], digits[1])
        } else null
    }

    /**
     * Kiểm tra thanh đã đầy 5 vạch xanh. Không phải xác suất nâng cấp thành công 100%.
     * Cả 5 vạch (đặc biệt vạch thứ 5 tại x = 0.85..0.88, y = 0.585) đều biến thành màu xanh lá neon sáng.
     */
    fun isUpgradeGaugeFullGreen(fullScreenBitmap: Bitmap): Boolean {
        val soft = ensureSoftware(fullScreenBitmap)
        val w = soft.width
        val h = soft.height
        val yCandidates = intArrayOf(
            ((if (isFodderSheetOpen(soft)) 0.203f else 0.585f) * h).roundToInt().coerceIn(0, h - 1)
        )
        val samplePoints = floatArrayOf(0.18f, 0.34f, 0.50f, 0.66f, 0.85f, 0.88f)

        for (y in yCandidates) {
            var greenCount = 0
            for (sx in samplePoints) {
                val x = (sx * w).roundToInt().coerceIn(0, w - 1)
                val p = soft.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                if (r < 60 && g > 175 && b in 40..155) {
                    greenCount++
                }
            }
            if (greenCount >= 5) return true
        }
        return false
    }

    /**
     * Đếm số vạch tỉ lệ nâng cấp đang được lấp đầy (0..5 vạch).
     * Vạch màu xanh lá (Full) hoặc xanh dương (1..4 vạch) đều được tính.
     */
    fun countFilledGaugeBars(fullScreenBitmap: Bitmap): Int {
        val soft = ensureSoftware(fullScreenBitmap)
        val w = soft.width
        val h = soft.height
        val yCandidates = intArrayOf(
            ((if (isFodderSheetOpen(soft)) 0.203f else 0.585f) * h).roundToInt().coerceIn(0, h - 1)
        )
        val barCenters = floatArrayOf(0.18f, 0.34f, 0.50f, 0.66f, 0.80f)
        var maxCount = 0

        for (y in yCandidates) {
            var count = 0
            for (sx in barCenters) {
                val x = (sx * w).roundToInt().coerceIn(0, w - 1)
                val p = soft.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                val isGreen = r < 60 && g > 175 && b in 40..155
                val isBlue = r < 60 && g in 80..160 && b > 160
                if (isGreen || isBlue) {
                    count++
                }
            }
            if (count > maxCount) maxCount = count
        }
        return maxCount
    }

    /**
     * Đo chính xác độ lấp đầy của thanh tỉ lệ nâng cấp theo số thực 0.0..5.0 (độ phân giải 0.1 vạch).
     * Thanh luôn lấp từ trái sang phải (x = 0.095..0.905), nên tìm mép phải nhất có màu xanh dương/xanh lá
     * giúp tránh sai số từ các chữ số 1..5 và vạch chia, khắc phục việc làm tròn thiếu gần 1 vạch.
     */
    fun measureFilledGaugeBars(fullScreenBitmap: Bitmap): Double {
        if (isUpgradeGaugeFullGreen(fullScreenBitmap)) return 5.0
        val soft = ensureSoftware(fullScreenBitmap)
        val w = soft.width
        val h = soft.height
        val y = ((if (isFodderSheetOpen(soft)) 0.203f else 0.585f) * h).roundToInt().coerceIn(0, h - 1)
        val startX = 0.095f
        val endX = 0.905f
        val steps = 50
        var lastFilledStep = -1
        var consecutiveFilled = 0

        for (i in 0..steps) {
            val sx = startX + (endX - startX) * (i.toFloat() / steps.toFloat())
            val x = (sx * w).roundToInt().coerceIn(0, w - 1)
            val p = soft.getPixel(x, y)
            val r = Color.red(p)
            val g = Color.green(p)
            val b = Color.blue(p)
            val isGreen = r < 60 && g > 175 && b in 40..155
            val isBlue = r < 60 && g in 80..160 && b > 160
            if (isGreen || isBlue) {
                consecutiveFilled++
                if (consecutiveFilled >= 2) {
                    lastFilledStep = i
                }
            } else {
                consecutiveFilled = 0
            }
        }
        if (lastFilledStep < 0) return countFilledGaugeBars(soft).toDouble()
        val exact = ((lastFilledStep.toDouble() / steps.toDouble()) * 5.0).coerceIn(0.0, 5.0)
        // Làm tròn 1 chữ số thập phân và không nhỏ hơn số vạch nguyên đã đếm được
        val rounded = (exact * 10.0).roundToInt() / 10.0
        return maxOf(rounded, countFilledGaugeBars(soft).toDouble()).coerceAtMost(5.0)
    }

    /**
     * Kiểm tra siêu nhanh (< 0.5ms, KHÔNG chạy OCR) xem màn hình hiện tại có đang ở Tab 1 (Cầu thủ đang sở hữu)
     * hay không: bảng dưới đang mở + nút xanh lá "Xác nhận" trải dài toàn bộ đáy màn hình (cả bên trái x=0.18 lẫn giữa x=0.50).
     * Khác với Tab 3 (Mua số lượng lớn) có nút xám "Tìm kiếm lại" ở bên trái (x=0.18).
     */
    fun isOwnedFodderSheetFast(fullScreenBitmap: Bitmap): Boolean {
        val soft = ensureSoftware(fullScreenBitmap)
        return isFodderSheetOpen(soft) &&
            isGreenButtonAt(soft, 0.180f, 0.968f) &&
            isGreenButtonAt(soft, 0.500f, 0.968f)
    }

    /**
     * Kiểm tra siêu nhanh (< 1ms, KHÔNG cần OCR) xem trên trang danh sách kho hiện tại có bất kỳ
     * thẻ nào đủ OVR (có ít nhất 1 vạch xanh lá mini ở cột x = 0.043..0.098) hay không.
     * Nếu trả về false (toàn bộ là vạch xám [□□□□□]) khi đang sắp xếp OVR ▲ -> toàn trang đều < minOvr,
     * có thể lướt qua ngay lập tức mà không tốn thời gian chạy ML Kit OCR.
     */
    fun hasAnyGreenFodderBarInList(fullScreenBitmap: Bitmap): Boolean {
        val soft = ensureSoftware(fullScreenBitmap)
        val w = soft.width
        val h = soft.height
        val startX = (0.043f * w).roundToInt().coerceIn(0, w - 1)
        val endX = (0.098f * w).roundToInt().coerceIn(startX, w - 1)
        val startY = (0.480f * h).roundToInt().coerceIn(0, h - 1)
        val endY = (0.930f * h).roundToInt().coerceIn(startY, h - 1)

        var greenCount = 0
        for (y in startY..endY step 3) {
            for (x in startX..endX step 3) {
                val p = soft.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                if (r < 95 && g > 165 && b < 115 && (g - r) > 85) {
                    greenCount++
                    if (greenCount >= 18) return true
                }
            }
        }
        return false
    }

    /** Dấu vân tay pixel nhanh (< 0.5ms) của vùng bảng kho để phát hiện chạm đáy danh sách khi lướt bỏ qua OCR. */
    fun computeListStripFingerprint(fullScreenBitmap: Bitmap): Long {
        val soft = ensureSoftware(fullScreenBitmap)
        val w = soft.width
        val h = soft.height
        val sampleXs = floatArrayOf(0.22f, 0.54f, 0.82f)
        var hash = 1125899906842597L
        for (i in 0..19) {
            val y = ((0.50f + i * 0.021f) * h).roundToInt().coerceIn(0, h - 1)
            for (sx in sampleXs) {
                val x = (sx * w).roundToInt().coerceIn(0, w - 1)
                val p = soft.getPixel(x, y)
                val quantized = ((Color.red(p) shr 4) shl 8) or ((Color.green(p) shr 4) shl 4) or (Color.blue(p) shr 4)
                hash = hash * 31L + quantized.toLong()
            }
        }
        return hash
    }

    /**
     * Kiểm tra xem trên màn hình Nâng cấp đã có phôi nằm sẵn trong slot hay chưa
     * (thể hiện bằng dòng chữ "+1" màu xanh lá sáng ở bên phải ô Cấp thẻ: x = 0.855..0.905, y = 0.220..0.250).
     */
    fun hasPreSlottedFodder(fullScreenBitmap: Bitmap): Boolean {
        val soft = ensureSoftware(fullScreenBitmap)
        val w = soft.width
        val h = soft.height
        val startX = (0.855f * w).roundToInt().coerceIn(0, w - 1)
        val endX = (0.905f * w).roundToInt().coerceIn(startX, w - 1)
        val startY = (0.220f * h).roundToInt().coerceIn(0, h - 1)
        val endY = (0.250f * h).roundToInt().coerceIn(startY, h - 1)

        var greenPixelCount = 0
        for (x in startX..endX step 2) {
            for (y in startY..endY step 2) {
                val p = soft.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                if (r < 65 && g > 180 && b < 140) {
                    greenPixelCount++
                }
            }
        }
        return greenPixelCount >= 25
    }

    /**
     * Kiểm tra nhanh xem trên màn hình Nâng cấp có đang hiển thị khiên xanh bảo vệ BP hay không
     * (bất kể tỷ lệ %, không cần chạy OCR).
     * Vùng kiểm tra: x = 0.40..0.95, y = 0.505..0.540.
     */
    fun isBpProtectionShieldVisible(fullScreenBitmap: Bitmap): Boolean {
        val soft = ensureSoftware(fullScreenBitmap)
        val w = soft.width
        val h = soft.height
        val startX = (0.40f * w).roundToInt().coerceIn(0, w - 1)
        val endX = (0.95f * w).roundToInt().coerceIn(startX, w - 1)
        val startY = (0.505f * h).roundToInt().coerceIn(0, h - 1)
        val endY = (0.540f * h).roundToInt().coerceIn(startY, h - 1)

        var greenCount = 0
        for (x in startX..endX step 2) {
            for (y in startY..endY step 2) {
                val p = soft.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                if (r < 70 && g > 160 && b in 35..165) {
                    greenCount++
                }
            }
        }
        return greenCount >= 30
    }

    /**
     * Kiểm tra xem trên màn hình Nâng cấp có đang hiển thị khiên xanh và CHÍNH XÁC mức "(100%)" hay không.
     * Vùng kiểm tra: x = 0.40..0.95, y = 0.505..0.540.
     */
    suspend fun isBpProtection100PercentActive(fullScreenBitmap: Bitmap): Boolean =
        withContext(Dispatchers.Default) {
            if (!isBpProtectionShieldVisible(fullScreenBitmap)) {
                android.util.Log.d("FCO_BP", "isBpProtection100PercentActive=false (shield not visible)")
                return@withContext false
            }

            // Kiểm tra xem chữ có chứa "100" hay không (tránh các mức 20%, 30%, 40%...)
            val text = readRegion(fullScreenBitmap, 0.70f, 0.505f, 0.95f, 0.540f).replace(" ", "")
            val ok = text.contains("100")
            android.util.Log.d("FCO_BP", "isBpProtection100PercentActive=$ok (ocr='$text')")
            ok
        }

    /**
     * Đọc tổng số tiền chiêu mộ và số lượng cầu thủ đã mua trên màn hình kết quả mua số lượng lớn (BUY_RESULT).
     * Hỗ trợ cả trường hợp nhãn và số tiền nằm cùng 1 block lẫn tách thành 2 cột trái/phải khác block OCR.
     */
    suspend fun scanBulkBuyResultCost(bitmap: Bitmap): Pair<Long?, Int?> =
        withContext(Dispatchers.Default) {
            val soft = ensureSoftware(bitmap)
            val visionText = runOcr(soft)
            val fullText = visionText?.text.orEmpty()
            val lines = visionText?.let { extractOcrLines(it) }.orEmpty()

            val cost = findBpAmountNearLabel(
                lines = lines,
                screenHeight = soft.height,
                labelPredicate = { norm ->
                    "tong so tien" in norm || "tien chieu mo" in norm || "tongsotien" in norm.replace(" ", "")
                }
            ) ?: parseBulkBuyTotalCost(fullText)

            val count = parseBulkBuyCount(fullText)
            if (cost == null) {
                android.util.Log.w("FCO_COST", "BUY_RESULT cost=null, count=$count | raw='${fullText.replace("\n", " | ")}'")
            } else {
                android.util.Log.i("FCO_COST", "BUY_RESULT cost=$cost, count=$count")
            }
            cost to count
        }

    private fun extractOcrLines(visionText: Text): List<OcrLineBox> {
        val result = mutableListOf<OcrLineBox>()
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val box = line.boundingBox ?: continue
                result.add(
                    OcrLineBox(
                        text = line.text.trim(),
                        left = box.left,
                        top = box.top,
                        right = box.right,
                        bottom = box.bottom
                    )
                )
            }
        }
        return result
    }

    /**
     * Đọc số BP cần thiết để bảo vệ cấp độ nâng cấp từ popup cài đặt bảo vệ BP.
     * Ưu tiên đọc từ vùng nội dung popup (y: 0.60..0.94), fallback sang ô "BP cần thiết" góc dưới phải (x: 0.55..0.98, y: 0.855..0.925).
     */
    suspend fun scanBpProtectionPopupCost(popupBitmap: Bitmap): Long? =
        withContext(Dispatchers.Default) {
            val soft = ensureSoftware(popupBitmap)
            val w = soft.width
            val h = soft.height
            val cropTop = (0.60f * h).roundToInt().coerceIn(0, h - 10)
            val cropBottom = (0.94f * h).roundToInt().coerceIn(cropTop + 10, h)
            val popupCrop = Bitmap.createBitmap(soft, 0, cropTop, w, cropBottom - cropTop)
            val popupText = runOcr(popupCrop)?.text.orEmpty()
            val parsed = parseBpProtectionPopupCost(popupText)
            if (parsed != null) {
                android.util.Log.i("FCO_COST", "BP popup cost (full)=$parsed")
                return@withContext parsed
            }

            // Fallback: đọc trực tiếp vùng số "BP cần thiết" to đậm ở góc dưới phải popup
            val bottomLeft = (0.55f * w).roundToInt().coerceIn(0, w - 10)
            val bottomTop = (0.855f * h).roundToInt().coerceIn(0, h - 10)
            val bottomRight = (0.98f * w).roundToInt().coerceIn(bottomLeft + 10, w)
            val bottomBottom = (0.925f * h).roundToInt().coerceIn(bottomTop + 10, h)
            val bottomCrop = Bitmap.createBitmap(
                soft,
                bottomLeft,
                bottomTop,
                bottomRight - bottomLeft,
                bottomBottom - bottomTop
            )
            val bottomText = runOcr(bottomCrop)?.text.orEmpty()
            val fallbackCost = extractFirstBpAmount(bottomText)
            android.util.Log.i("FCO_COST", "BP popup cost (fallback)=$fallbackCost (raw='$bottomText')")
            fallbackCost
        }

    /**
     * Kiểm tra xem ô checkbox "Duy trì giá trị tỷ lệ bảo vệ bằng BP" trong popup đã được tích chọn chưa.
     * Khi đã tích chọn, ô vuông sẽ có dấu check màu xanh dương rực rỡ (Blue > 190, Red < 90).
     */
    fun isBpPersistenceCheckboxChecked(bitmap: Bitmap): Boolean {
        val soft = ensureSoftware(bitmap)
        val w = soft.width
        val h = soft.height
        val x1 = (0.90f * w).roundToInt().coerceIn(0, w - 1)
        val x2 = (0.96f * w).roundToInt().coerceIn(x1, w - 1)
        val y1 = (0.80f * h).roundToInt().coerceIn(0, h - 1)
        val y2 = (0.84f * h).roundToInt().coerceIn(y1, h - 1)
        var blueCount = 0
        for (y in y1..y2 step 2) {
            for (x in x1..x2 step 2) {
                val p = soft.getPixel(x, y)
                val r = Color.red(p)
                val b = Color.blue(p)
                if (b > 190 && r < 90) blueCount++
            }
        }
        val checked = blueCount >= 30
        android.util.Log.d("FCO_BP", "isBpPersistenceCheckboxChecked=$checked (blueCount=$blueCount)")
        return checked
    }

    /**
     * Kiểm tra xem popup/bottom sheet cài đặt bảo vệ BP có đang mở hay không.
     * Dựa trên nền sáng (trắng/xám nhạt) đặc trưng của popup sheet (y: 0.72..0.75, x: 0.30..0.70).
     */
    fun isBpPopupOpen(bitmap: Bitmap): Boolean {
        val soft = ensureSoftware(bitmap)
        val w = soft.width
        val h = soft.height
        val y1 = (0.72f * h).roundToInt().coerceIn(0, h - 1)
        val y2 = (0.75f * h).roundToInt().coerceIn(y1, h - 1)
        val x1 = (0.30f * w).roundToInt().coerceIn(0, w - 1)
        val x2 = (0.70f * w).roundToInt().coerceIn(x1, w - 1)
        var lightPixelCount = 0
        var totalSampled = 0
        for (y in y1..y2 step 4) {
            for (x in x1..x2 step 4) {
                totalSampled++
                val p = soft.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                if (r > 200 && g > 200 && b > 200) {
                    lightPixelCount++
                }
            }
        }
        val ratio = if (totalSampled > 0) lightPixelCount.toFloat() / totalSampled else 0f
        val open = ratio > 0.70f
        android.util.Log.d("FCO_BP", "isBpPopupOpen=$open (lightRatio=${"%.2f".format(ratio)}, sampled=$totalSampled)")
        return open
    }

    /**
     * Kiểm tra xem trong popup cài đặt bảo vệ BP tỷ lệ đã đạt 100% hay chưa.
     * Sử dụng 2 lớp xác thực:
     * 1. Đọc OCR vùng hiển thị số phần trăm (x: 0.65..0.88, y: 0.755..0.800) phải chứa "100".
     * 2. Quét biểu tượng nút mũi tên phải ► (x: 0.89..0.93, y: 0.765..0.792): khi đạt 100%, nút bị disable và chuyển sang màu xám nhạt (không còn pixel tối màu r,g,b < 140).
     */
    suspend fun isBpPopupAt100Percent(popupBitmap: Bitmap): Boolean =
        withContext(Dispatchers.Default) {
            val text = readRegion(popupBitmap, 0.65f, 0.755f, 0.88f, 0.800f).replace(" ", "")
            if (text.contains("100")) {
                android.util.Log.d("FCO_BP", "isBpPopupAt100Percent=true (ocr='$text')")
                return@withContext true
            }

            val soft = ensureSoftware(popupBitmap)
            val w = soft.width
            val h = soft.height
            val x1 = (0.89f * w).roundToInt().coerceIn(0, w - 1)
            val x2 = (0.93f * w).roundToInt().coerceIn(x1, w - 1)
            val y1 = (0.765f * h).roundToInt().coerceIn(0, h - 1)
            val y2 = (0.792f * h).roundToInt().coerceIn(y1, h - 1)
            var darkPixelCount = 0
            for (y in y1..y2 step 2) {
                for (x in x1..x2 step 2) {
                    val p = soft.getPixel(x, y)
                    val r = Color.red(p)
                    val g = Color.green(p)
                    val b = Color.blue(p)
                    if (r < 140 && g < 140 && b < 140) {
                        darkPixelCount++
                    }
                }
            }
            val ok = darkPixelCount < 50
            android.util.Log.d("FCO_BP", "isBpPopupAt100Percent=$ok (ocr='$text', darkArrowPixels=$darkPixelCount)")
            ok
        }

    /**
     * Đếm số lượng ô phôi còn trống (từ 0 đến 5 ô) trên màn hình nâng cấp hoặc trong bảng chọn phôi.
     * Tọa độ 5 ô chuẩn hóa theo chiều ngang: X = [0.184, 0.342, 0.500, 0.658, 0.816]
     * Nếu bảng chọn phôi (Tab 1/3) đang mở: Y = 0.290 * screenH
     * Nếu ở màn hình nâng cấp chính (bảng đóng): Y = 0.678 * screenH
     */
    fun countEmptyFodderSlots(fullScreenBitmap: Bitmap): Int {
        val soft = ensureSoftware(fullScreenBitmap)
        val w = soft.width
        val h = soft.height

        val sheetOpen = isFodderSheetOpen(soft)
        val targetY = if (sheetOpen) (0.290f * h).roundToInt() else (0.678f * h).roundToInt()
        val slotXs = floatArrayOf(0.184f, 0.342f, 0.500f, 0.658f, 0.816f)

        var emptyCount = 0
        val dxOffsets = floatArrayOf(-0.03f, -0.015f, 0f, 0.015f, 0.03f)
        val dyOffsets = floatArrayOf(-0.02f, -0.01f, 0f, 0.01f, 0.02f)

        for (sx in slotXs) {
            val cx = (sx * w).roundToInt()
            var emptyPoints = 0

            for (dxF in dxOffsets) {
                for (dyF in dyOffsets) {
                    val px = (cx + dxF * w).roundToInt().coerceIn(0, w - 1)
                    val py = (targetY + dyF * h).roundToInt().coerceIn(0, h - 1)
                    val c = soft.getPixel(px, py)
                    val r = Color.red(c)
                    val g = Color.green(c)
                    val b = Color.blue(c)
                    // Điểm trống: nền tối (R,G,B < 65) hoặc dấu cộng xám (R,G,B trong 125..175 với độ lệch màu thấp)
                    val isDark = r < 65 && g < 65 && b < 65
                    val isPlusGrey = r in 125..175 && g in 125..175 && b in 125..175 && abs(r - b) <= 20
                    if (isDark || isPlusGrey) {
                        emptyPoints++
                    }
                }
            }

            // Ô trống có >= 15/25 điểm trống (trên thực tế đạt 22..25/25), ô đã chứa phôi chỉ có 3..5/25
            if (emptyPoints >= 15) {
                emptyCount++
            }
        }
        return emptyCount
    }

    /**
     * Đếm số lượng ô phôi đã được ghép (từ 0 đến 5 thẻ phôi).
     */
    fun countSlottedFodders(fullScreenBitmap: Bitmap): Int {
        return (5 - countEmptyFodderSlots(fullScreenBitmap)).coerceIn(0, 5)
    }

    /**
     * Kiểm tra xem bảng chọn phôi (Bottom Sheet) có đang mở hay không
     * Bằng cách kiểm tra thanh tiêu đề xám sáng tại (0.500 * w, 0.385 * h).
     */
    fun isFodderSheetOpen(bitmap: Bitmap): Boolean {
        val cx = (0.500f * bitmap.width).roundToInt().coerceIn(0, bitmap.width - 1)
        val cy = (0.385f * bitmap.height).roundToInt().coerceIn(0, bitmap.height - 1)
        val c = bitmap.getPixel(cx, cy)
        return Color.red(c) > 180 && Color.green(c) > 180 && Color.blue(c) > 180
    }

    /**
     * Phát hiện chế độ khóa cảm ứng giảm sáng của Samsung Game Booster (Touch Protection).
     * Khi bật, toàn bộ vùng game phía dưới bị phủ lớp tối bán trong suốt (p95 độ sáng ~26),
     * trong khi màn hình game bình thường (kể cả nền tối) luôn có p95 >= 150.
     */
    fun isGameBoosterDimmed(bitmap: Bitmap): Boolean {
        val soft = ensureSoftware(bitmap)
        val w = soft.width
        val h = soft.height
        val startX = (0.10f * w).roundToInt().coerceIn(0, w - 1)
        val endX = (0.90f * w).roundToInt().coerceIn(startX, w - 1)
        val startY = (0.35f * h).roundToInt().coerceIn(0, h - 1)
        val endY = (0.95f * h).roundToInt().coerceIn(startY, h - 1)
        val step = (w / 60).coerceAtLeast(16)

        val lums = ArrayList<Int>(1500)
        var y = startY
        while (y <= endY) {
            var x = startX
            while (x <= endX) {
                val p = soft.getPixel(x, y)
                val lum = (0.299f * Color.red(p) + 0.587f * Color.green(p) + 0.114f * Color.blue(p)).roundToInt()
                lums.add(lum)
                x += step
            }
            y += step
        }
        if (lums.isEmpty()) return false
        lums.sort()
        val p95 = lums[(lums.size * 0.95f).toInt().coerceIn(0, lums.lastIndex)]
        val dimmed = p95 < 75
        if (dimmed) {
            android.util.Log.i("FCO_SCREEN", "Phát hiện màn hình giảm sáng Game Booster (p95=$p95, max=${lums.last()})")
        }
        return dimmed
    }

    /**
     * Kiểm tra xem nút hành động tại tọa độ chuẩn hóa (normX, normY) có đang bật màu xanh lá sáng
     * đặc trưng của FC Online M hay không (ví dụ: nút "Mua số lượng lớn", nút "Xác nhận" mua).
     */
    fun isGreenButtonAt(fullScreenBitmap: Bitmap, normX: Float, normY: Float): Boolean {
        val soft = ensureSoftware(fullScreenBitmap)
        val cx = (normX * soft.width).roundToInt()
        val cy = (normY * soft.height).roundToInt().coerceIn(0, soft.height - 1)
        for (dx in -48..48 step 16) {
            val x = (cx + dx).coerceIn(0, soft.width - 1)
            val c = soft.getPixel(x, cy)
            val r = Color.red(c)
            val g = Color.green(c)
            val b = Color.blue(c)
            if (r < 65 && g > 170 && b in 40..155) {
                return true
            }
        }
        return false
    }

    private fun ensureSoftware(src: Bitmap): Bitmap {
        return if (src.config == Bitmap.Config.HARDWARE) {
            src.copy(Bitmap.Config.ARGB_8888, false)
        } else {
            src
        }
    }

    private suspend fun runOcr(bitmap: Bitmap): Text? =
        suspendCancellableCoroutine { cont ->
            val img = InputImage.fromBitmap(bitmap, 0)
            recognizer.process(img)
                .addOnSuccessListener { res ->
                    if (cont.isActive) cont.resume(res)
                }
                .addOnFailureListener {
                    if (cont.isActive) cont.resume(null)
                }
        }

    /**
     * Như [runOcr] nhưng giải phóng các ảnh tạm trong [toRecycle] chỉ khi ML Kit đã xử lý xong
     * (thành công hoặc thất bại). Nếu coroutine bị hủy, ảnh vẫn còn nguyên cho tới lúc task kết thúc.
     */
    private suspend fun runOcrThenRecycle(bitmap: Bitmap, toRecycle: List<Bitmap>): Text? =
        suspendCancellableCoroutine { cont ->
            try {
                val img = InputImage.fromBitmap(bitmap, 0)
                recognizer.process(img)
                    .addOnSuccessListener { res ->
                        if (cont.isActive) cont.resume(res)
                    }
                    .addOnFailureListener {
                        if (cont.isActive) cont.resume(null)
                    }
                    .addOnCompleteListener {
                        toRecycle.forEach { if (!it.isRecycled) it.recycle() }
                    }
            } catch (e: Exception) {
                // process() ném ngay: ML Kit chưa đọc ảnh nên giải phóng được luôn.
                toRecycle.forEach { if (!it.isRecycled) it.recycle() }
                if (cont.isActive) cont.resume(null)
            }
        }

    companion object {
        /** OCR toàn màn hình: thu nhỏ về rộng 1080px (đủ nét cho chữ tiêu đề/nội dung popup, nhanh hơn ~45% trên máy 1440px). */
        private const val FULL_SCREEN_OCR_MAX_WIDTH = 1080

        /**
         * Đọc cấp thẻ (+1..+13) từ chữ trong ô huy hiệu cột "Thẻ" của một dòng phôi ("5", "+8", "LV 12").
         * Trả về null nếu không có số hợp lệ.
         */
        internal fun parseCardLevelToken(raw: String): Int? {
            val cleaned = raw.trim().replace("O", "0").replace("I", "1").replace("l", "1").replace("|", "1")
            val m = Regex("""(?<![\d.,])\+?\s?(1[0-3]|[1-9])(?![\d.,])""").find(cleaned)
            return m?.groupValues?.get(1)?.toIntOrNull()
        }

        /**
         * Phôi có hợp lệ về cấp thẻ không. Khi có giới hạn (maxLevel < 13) mà không đọc được cấp thì
         * từ chối (an toàn), không đoán.
         */
        internal fun isCardLevelAllowed(level: Int?, maxLevel: Int): Boolean {
            if (maxLevel >= UpgradeConfig.NO_FODDER_LEVEL_LIMIT) return true
            return level != null && level <= maxLevel
        }

        /**
         * Tọa độ chuẩn hóa (x, y) của ô cấp [level] (1..12) trong lưới dropdown "Nâng cấp" của chợ mua số lượng lớn.
         * Lưới 3 cột x 5 hàng: 1..12 xếp theo hàng, ô thứ 13 (kim cương) nằm đầu hàng cuối.
         */
        internal fun bulkBuyLevelCell(level: Int): Pair<Float, Float> {
            require(level in 1..12) { "level phải trong 1..12" }
            val col = (level - 1) % 3
            val row = (level - 1) / 3
            return (0.288f + 0.250f * col) to (0.532f + 0.047f * row)
        }

        /** Đọc cấp (1..12) từ chữ OCR của ô "cấp tối đa" trên form chợ. */
        internal fun parseBulkBuyMaxLevel(raw: String): Int? {
            val cleaned = raw.trim().replace("O", "0").replace("I", "1").replace("l", "1").replace("|", "1")
            return Regex("""(?<![\d.,])(1[0-2]|[1-9])(?![\d.,])""").find(cleaned)?.groupValues?.get(1)?.toIntOrNull()
        }

        internal fun parseOvrToken(raw: String): Int? {
            val cleaned = raw.trim().replace("O", "0").replace("I", "1").replace("l", "1")
            val m = Regex("""^([5-9]\d|1[0-4]\d)$""").find(cleaned)
                ?: Regex("""\b([5-9]\d|1[0-4]\d)\b""").find(cleaned)
            return m?.groupValues?.get(1)?.toIntOrNull()
        }

        /**
         * Chuyển chuỗi giá trong FC Online M ("0", "436,000", "1.35M", "56.1M", "1.2B") sang số nguyên BP.
         */
        internal fun parseBpPriceToken(raw: String): Long? {
            val s = raw.uppercase().replace(" ", "").replace("BP", "").replace("O", "0")
            if (s == "0") return 0L

            // Trường hợp có hậu tố B (Tỷ), M (Triệu), K (Nghìn)
            val suffixMatch = Regex("""(\d+(?:[.,]\d+)?)([BMK])""").find(s)
            if (suffixMatch != null) {
                val numStr = suffixMatch.groupValues[1].replace(",", ".")
                val num = numStr.toDoubleOrNull() ?: return null
                val mult = when (suffixMatch.groupValues[2]) {
                    "B" -> 1_000_000_000.0
                    "M" -> 1_000_000.0
                    "K" -> 1_000.0
                    else -> 1.0
                }
                return (num * mult).toLong()
            }

            // Không có hậu tố: chỉ chấp nhận số ngăn hàng nghìn đúng chuẩn ("436,000", "4,350,000")
            // hoặc dãy số liền. OCR hay đọc "B" thành "8": "1.25B" -> "1.258", "120B" -> "1208".
            // Một nhóm chấm duy nhất ("1.258") là mơ hồ nên loại; giá dưới 100K không có thật nên loại (xem MIN_PLAIN_BP).
            val plain = when {
                s.matches(Regex("""\d{1,3}(?:,\d{3})+""")) -> s.replace(",", "")
                s.matches(Regex("""\d{1,3}(?:\.\d{3}){2,}""")) -> s.replace(".", "")
                s.matches(Regex("""\d{4,11}""")) -> s
                else -> return null
            }
            return plain.toLongOrNull()?.takeIf { it >= MIN_PLAIN_BP }
        }

        /**
         * Giá BP không có hậu tố thấp hơn mức này coi là OCR đọc sai. Không có thẻ nguyên liệu thật nào
         * rẻ hơn 100K. OCR hay đọc "B" thành "8" kèm sai dấu chấm/phẩy ("26.22B" -> "26,228" hoặc "26228",
         * "125.5B" -> "12558"): nếu chấp nhận thì ra giá nhỏ và lọt qua trần giá.
         */
        private const val MIN_PLAIN_BP = 100_000L

        private fun normalizeVietnamese(raw: String): String {
            return Normalizer.normalize(raw.lowercase(Locale.ROOT), Normalizer.Form.NFD)
                .replace(Regex("\\p{M}+"), "")
                .replace('đ', 'd')
        }

        internal fun extractFirstBpAmount(raw: String): Long? {
            val tokenRegex = Regex("""\d+(?:[.,]\d+)*\s*[BMKbmk]\b|\d{1,3}(?:[.,]\d{3})+|\d{4,12}""")
            for (match in tokenRegex.findAll(raw)) {
                val parsed = parseBpPriceToken(match.value)
                if (parsed != null && parsed > 0L) return parsed
            }
            return null
        }

        /**
         * Tìm giá trị BP nằm cùng hàng ngang (hoặc ngay dưới) một dòng nhãn OCR dựa trên tọa độ bounding box.
         * Khắc phục triệt để lỗi ML Kit tách cột nhãn bên trái và cột số tiền bên phải thành 2 TextBlock riêng biệt.
         */
        internal fun findBpAmountNearLabel(
            lines: List<OcrLineBox>,
            screenHeight: Int,
            labelPredicate: (String) -> Boolean
        ): Long? {
            val labelLines = lines.filter { labelPredicate(normalizeVietnamese(it.text)) }
            if (labelLines.isEmpty()) return null

            val sameRowTolY = (0.032f * screenHeight).roundToInt().coerceIn(30, 120)
            val belowRowTolY = (0.065f * screenHeight).roundToInt().coerceIn(60, 220)

            for (label in labelLines) {
                // 1. Số tiền nằm ngay trên cùng dòng text với nhãn
                extractFirstBpAmount(label.text)?.let { return it }

                // 2. Số tiền nằm ở cột bên phải cùng hàng ngang (cùng Y với nhãn)
                val sameRowCandidate = lines
                    .filter { it !== label && abs(it.centerY - label.centerY) <= sameRowTolY }
                    .sortedBy { abs(it.centerY - label.centerY) }
                    .firstNotNullOfOrNull { extractFirstBpAmount(it.text) }
                if (sameRowCandidate != null) return sameRowCandidate

                // 3. Số tiền nằm ngay bên dưới nhãn (trường hợp xuống dòng)
                val belowCandidate = lines
                    .filter { it !== label && it.top >= label.top && (it.centerY - label.centerY) in 1..belowRowTolY }
                    .sortedBy { it.centerY - label.centerY }
                    .firstNotNullOfOrNull { extractFirstBpAmount(it.text) }
                if (belowCandidate != null) return belowCandidate
            }
            return null
        }

        /**
         * Phân tích "Tổng số tiền chiêu mộ" từ OCR màn hình BUY_RESULT.
         * Ví dụ: "SỐ LƯỢNG LỚN Tổng số tiền chiêu mộ 26.22M Đã chiêu mộ thành công tổng cộng 5 cầu thủ."
         */
        internal fun parseBulkBuyTotalCost(ocrText: String): Long? {
            val norm = normalizeVietnamese(ocrText)
            val labelRegex = Regex("""(?:tong\s*so\s*tien\s*chieu\s*mo|tien\s*chieu\s*mo|tong\s*so\s*tien)\s*[:\-]?\s*([^\n]{0,40}(?:\n[^\n]{0,30})?)""")
            val match = labelRegex.find(norm)
            if (match != null) {
                extractFirstBpAmount(match.groupValues[1])?.let { return it }
            }
            return null
        }

        /**
         * Phân tích số lượng cầu thủ đã mua trên màn hình BUY_RESULT.
         * Ví dụ: "Đã chiêu mộ thành công tổng cộng 5 cầu thủ." -> 5
         */
        internal fun parseBulkBuyCount(ocrText: String): Int? {
            val norm = normalizeVietnamese(ocrText)
            val m = Regex("""(?:tong\s*cong|chieu\s*mo(?:\s+thanh\s+cong)?(?:\s+tong\s+cong)?)\s*(\d{1,2})\s*cau\s*thu""").find(norm)
                ?: Regex("""(\d{1,2})\s*cau\s*thu""").find(norm)
            return m?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 1..20 }
        }

        /**
         * Phân tích số BP cần thiết để bảo vệ cấp độ từ OCR popup Bảo vệ cấp độ nâng cấp.
         * - Nếu popup đang ở 100%: ưu tiên số chính xác ở dòng "BP cần thiết để bảo vệ 100%" (ví dụ 15,200,000),
         *   fallback sang dòng "BP cần thiết" cuối popup (ví dụ 15.2M).
         * - Nếu popup ở mức khác 100% (ví dụ 50%, 80%): ưu tiên dòng "BP cần thiết" cuối popup.
         */
        internal fun parseBpProtectionPopupCost(ocrText: String): Long? {
            val norm = normalizeVietnamese(ocrText)
            val isAt100 = Regex("""xac\s*suat\s*bao\s*ve[\s\S]{0,25}100\s*%""").containsMatchIn(norm) ||
                Regex("""\b100\s*%""").containsMatchIn(
                    norm.substringAfter("xac suat bao ve", "")
                )

            val exact100Regex = Regex("""bp\s*can\s*thiet\s*de\s*bao\s*ve\s*100\s*%?\s*[:\-]?\s*([^\n]{0,30}(?:\n[^\n]{0,30})?)""")
            val exact100Val = exact100Regex.find(norm)?.let { extractFirstBpAmount(it.groupValues[1]) }

            // Dòng "BP cần thiết" ở đáy popup (không đi kèm "de bao ve")
            val bottomLabelRegex = Regex("""bp\s*can\s*thiet(?!\s*de\s*bao\s*ve)\s*[:\-]?\s*([^\n]{0,30}(?:\n[^\n]{0,30})?)""")
            val bottomVal = bottomLabelRegex.findAll(norm).lastOrNull()?.let { extractFirstBpAmount(it.groupValues[1]) }

            return if (isAt100) {
                exact100Val ?: bottomVal
            } else {
                bottomVal ?: exact100Val
            }
        }

        internal fun parseLowestMarketPriceFromLine(raw: String): Long? {
            if (raw.isBlank()) return null
            // Ưu tiên lấy phần sau dấu ":" (ví dụ "theo điều kiện hiện tại:11.3M")
            val afterColon = raw.substringAfterLast(':', raw).trim()
            parseBpPriceToken(afterColon)?.takeIf { it >= 10_000L }?.let { return it }
            for (token in afterColon.split(Regex("""[\s:]+""")).asReversed()) {
                val bp = parseBpPriceToken(token)
                if (bp != null && bp >= 10_000L) return bp
            }
            for (token in raw.split(Regex("""[\s:]+""")).asReversed()) {
                val bp = parseBpPriceToken(token)
                if (bp != null && bp >= 10_000L) return bp
            }
            return null
        }

        fun formatBpShort(bp: Long): String {
            if (bp <= 0L) return "0"
            return when {
                bp >= 1_000_000_000L -> "${formatTrimmedDecimal(bp / 1_000_000_000.0)}B"
                bp >= 1_000_000L -> "${formatTrimmedDecimal(bp / 1_000_000.0)}M"
                bp >= 1_000L -> "${formatTrimmedDecimal(bp / 1_000.0)}K"
                else -> bp.toString()
            }
        }

        private fun formatTrimmedDecimal(value: Double): String {
            val formatted = String.format(Locale.US, "%.2f", value)
            return formatted.trimEnd('0').trimEnd('.')
        }
    }
}
