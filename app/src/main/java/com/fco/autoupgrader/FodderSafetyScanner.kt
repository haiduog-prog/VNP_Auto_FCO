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
import kotlinx.coroutines.suspendCancellableCoroutine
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
    val alreadyTickedCount: Int = 0
)

class FodderSafetyScanner(context: Context) {
    private val diamondTemplate = context.assets.open("bulk_diamond.png").use { BitmapFactory.decodeStream(it)!! }

    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    suspend fun detectScreen(bitmap: Bitmap): UpgradeScreen {
        val text = runOcr(ensureSoftware(bitmap))?.text.orEmpty()
        val screen = UpgradeScreen.fromText(text)
        if (screen == UpgradeScreen.UNKNOWN) android.util.Log.i("FCO_SCREEN", text)
        return screen
    }

    private suspend fun readRegion(bitmap: Bitmap, left: Float, top: Float, right: Float, bottom: Float): String {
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
        return runOcr(padded)?.text.orEmpty().replace("LV", "").replace("I", "1").replace("l", "1")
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

    suspend fun readScreenText(bitmap: Bitmap): String = runOcr(ensureSoftware(bitmap))?.text.orEmpty()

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
        maxBpAllowed: Long
    ): FodderScanReport {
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
            return FodderScanReport(emptyList(), "Vùng bảng phôi không hợp lệ")
        }

        val tableCrop = Bitmap.createBitmap(
            soft,
            cropLeft,
            cropTop,
            cropRight - cropLeft,
            cropBottom - cropTop
        )

        val visionText = runOcr(tableCrop)
            ?: return FodderScanReport(emptyList(), "Lỗi OCR bảng phôi")

        // Gom các đoạn text (Line/Element) theo từng dòng ngang dựa vào tọa độ Y (trên màn hình gốc)
        data class TokenItem(val text: String, val centerXScreen: Int, val centerYScreen: Int)

        val tokens = mutableListOf<TokenItem>()
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                // Thêm từng element (từ/số đơn lẻ) để lấy đúng tọa độ tâm của OVR và Giá BP
                for (elem in line.elements) {
                    val elemBox = elem.boundingBox ?: continue
                    val cx = cropLeft + elemBox.centerX()
                    val cy = cropTop + elemBox.centerY()
                    tokens.add(TokenItem(elem.text.trim(), cx, cy))
                }
                // Đồng thời thêm cả dòng đầy đủ
                val lineBox = line.boundingBox ?: continue
                tokens.add(TokenItem(line.text.trim(), cropLeft + lineBox.centerX(), cropTop + lineBox.centerY()))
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
        var alreadyTickedCount = 0

        for (cluster in rowClusters) {
            val rowY = cluster.map { it.centerYScreen }.average().roundToInt()
            if (rowY < (0.470f * screenH).roundToInt() || rowY > (0.938f * screenH).roundToInt()) {
                continue
            }

            var rowOvr: Int? = null
            var rowPriceBp: Long? = null
            var rowPriceRaw = ""

            for (item in cluster) {
                val normX = item.centerXScreen.toFloat() / screenW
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

            // Kiểm tra 2: Giới hạn Giá BP tối đa (cho phép dung sai 10% hoặc tối thiểu 200.000 BP cho biến động giá tham chiếu trong kho so với giá mua sàn)
            val maxBpWithTolerance = maxOf((maxBpAllowed * 1.10).toLong(), maxBpAllowed + 200_000L)
            if (bpVal > maxBpWithTolerance) {
                rejectedReasons.add("OVR $ovrVal($rowPriceRaw>${formatBpShort(maxBpWithTolerance)})")
                continue
            }

            // Kiểm tra 3: Giới hạn OVR tương đương thẻ đang đập
            if (ovrVal !in minOvr..maxOvr) {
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
        return FodderScanReport(
            safeRows = safeList,
            rejectedSummary = summary,
            minVisibleOvr = seenOvrs.minOrNull(),
            maxVisibleOvr = seenOvrs.maxOrNull(),
            isDescendingOrder = seenOvrs.size >= 2 && seenOvrs.first() > seenOvrs.last(),
            alreadyTickedCount = alreadyTickedCount
        )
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
        val barCenters = floatArrayOf(0.18f, 0.34f, 0.50f, 0.66f, 0.85f)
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
     * Kiểm tra xem trên màn hình Nâng cấp có đang hiển thị khiên xanh và CHÍNH XÁC mức "(100%)" hay không.
     * Vùng kiểm tra: x = 0.40..0.95, y = 0.505..0.540.
     */
    suspend fun isBpProtection100PercentActive(fullScreenBitmap: Bitmap): Boolean {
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
        // Nếu không có khiên xanh / chữ xanh -> chắc chắn chưa bật
        if (greenCount < 30) return false

        // Kiểm tra xem chữ có chứa "100" hay không (tránh các mức 20%, 30%, 40%...)
        val text = readRegion(fullScreenBitmap, 0.70f, 0.505f, 0.95f, 0.540f).replace(" ", "")
        return text.contains("100")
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
        return blueCount >= 30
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
        return totalSampled > 0 && (lightPixelCount.toFloat() / totalSampled) > 0.70f
    }

    /**
     * Kiểm tra xem trong popup cài đặt bảo vệ BP tỷ lệ đã đạt 100% hay chưa.
     * Sử dụng 2 lớp xác thực:
     * 1. Đọc OCR vùng hiển thị số phần trăm (x: 0.65..0.88, y: 0.755..0.800) phải chứa "100".
     * 2. Quét biểu tượng nút mũi tên phải ► (x: 0.89..0.93, y: 0.765..0.792): khi đạt 100%, nút bị disable và chuyển sang màu xám nhạt (không còn pixel tối màu r,g,b < 140).
     */
    suspend fun isBpPopupAt100Percent(popupBitmap: Bitmap): Boolean {
        val text = readRegion(popupBitmap, 0.65f, 0.755f, 0.88f, 0.800f).replace(" ", "")
        if (text.contains("100")) return true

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
        return darkPixelCount < 50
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

    private fun parseOvrToken(raw: String): Int? {
        val cleaned = raw.trim().replace("O", "0").replace("I", "1").replace("l", "1")
        val m = Regex("""^([5-9]\d|1[0-4]\d)$""").find(cleaned)
            ?: Regex("""\b([5-9]\d|1[0-4]\d)\b""").find(cleaned)
        return m?.groupValues?.get(1)?.toIntOrNull()
    }

    /**
     * Chuyển chuỗi giá trong FC Online M ("0", "436,000", "1.35M", "56.1M", "1.2B") sang số nguyên BP.
     */
    private fun parseBpPriceToken(raw: String): Long? {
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

        // Trường hợp số có dấu phẩy hoặc chấm ngăn cách hàng nghìn: ví dụ "436,000" hoặc "37,000"
        val digitsOnly = s.replace(",", "").replace(".", "")
        if (digitsOnly.matches(Regex("""\d{4,11}"""))) {
            return digitsOnly.toLongOrNull()
        }
        return null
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

    companion object {
        fun formatBpShort(bp: Long): String {
            return when {
                bp >= 1_000_000_000L -> "${bp / 1_000_000_000.0}B"
                bp >= 1_000_000L -> {
                    val m = bp / 1_000_000.0
                    if (m == m.toLong().toDouble()) "${m.toLong()}M" else "${m}M"
                }
                bp >= 1_000L -> "${bp / 1_000L}K"
                else -> bp.toString()
            }
        }
    }
}
