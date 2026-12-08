package com.fco.autoupgrader

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class DetectionResult(
    val level: Int?,
    val confidence: Float,
    val method: String,
    val croppedBitmap: Bitmap?
)

class CardLevelDetector(private val config: UpgradeConfig) {

    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    fun close() {
        runCatching { recognizer.close() }
    }

    suspend fun detectCardLevel(fullScreenBitmap: Bitmap, roiRect: Rect): DetectionResult =
        withContext(Dispatchers.Default) {
            val softBitmap = ensureSoftwareBitmap(fullScreenBitmap)
            val safeRect = Rect(
                roiRect.left.coerceIn(0, softBitmap.width - 1),
                roiRect.top.coerceIn(0, softBitmap.height - 1),
                roiRect.right.coerceIn(1, softBitmap.width),
                roiRect.bottom.coerceIn(1, softBitmap.height)
            )
            if (safeRect.width() < 8 || safeRect.height() < 8) {
                return@withContext DetectionResult(null, 0f, "ROI quá nhỏ", null)
            }

            val roiBitmap = Bitmap.createBitmap(
                softBitmap,
                safeRect.left,
                safeRect.top,
                safeRect.width(),
                safeRect.height()
            )

            val tierRange = detectBadgeTierRange(roiBitmap)
            // Nếu huy hiệu màu Xám Đậm đặc trưng của +1 thì chắc chắn là +1
            if (tierRange == 1..1) {
                return@withContext DetectionResult(
                    level = 1,
                    confidence = 0.98f,
                    method = "Màu huy hiệu (+1)",
                    croppedBitmap = roiBitmap
                )
            }

            // 1. Ưu tiên 1: So khớp ảnh mẫu phần chữ số bên trong (Inner-Digit ZNCC), chỉ xét các mẫu cùng bậc màu huy hiệu
            val savedLevels = config.getSavedTemplateLevels().filter { isTierCompatible(it, tierRange) }
            if (savedLevels.isNotEmpty()) {
                var bestLevel: Int? = null
                var bestScore = -1f
                for (lvl in savedLevels) {
                    val tpl = config.loadTemplateBitmap(lvl) ?: continue
                    val score = computeTemplateSimilarity(roiBitmap, tpl)
                    if (score > bestScore) {
                        bestScore = score
                        bestLevel = lvl
                    }
                }
                if (bestLevel != null && bestScore >= 0.85f) {
                    return@withContext DetectionResult(
                        level = bestLevel,
                        confidence = bestScore.coerceIn(0f, 1f),
                        method = "Mẫu ảnh (${(bestScore * 100).roundToInt()}%)",
                        croppedBitmap = roiBitmap
                    )
                }
            }

            // 2. Ưu tiên 2: Nhận diện chữ số tự động bằng Google ML Kit OCR (nhị phân hóa nền trắng chữ đen)
            val ocrLevel = recognizeLevelWithOcr(roiBitmap, tierRange)
            if (ocrLevel != null && isTierCompatible(ocrLevel, tierRange)) {
                return@withContext DetectionResult(
                    level = ocrLevel,
                    confidence = 0.94f,
                    method = "OCR Tự động",
                    croppedBitmap = roiBitmap
                )
            }

            // 3. Nếu huy hiệu đã sang bậc Bạc (+5..+7), Vàng (+8..+10) hoặc Kim Cương (+11..+13) mà chưa có mẫu riêng và OCR bị nhiễu
            // Không được tự đoán cấp để đảm bảo an toàn tuyệt đối.

            DetectionResult(
                level = null,
                confidence = 0f,
                method = "Chưa rõ (Bấm 📸 Học mẫu)",
                croppedBitmap = roiBitmap
            )
        }

    private fun findBadgeBounds(soft: Bitmap): Rect {
        val w = soft.width
        val h = soft.height
        var minX = w
        var minY = h
        var maxX = 0
        var maxY = 0
        var matchCount = 0

        for (y in 0 until h) {
            for (x in 0 until w) {
                val c = soft.getPixel(x, y)
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                val lum = (0.299f * r + 0.587f * g + 0.114f * b).roundToInt()

                if (lum < 45) continue

                val isBadgePixel = (lum in 50..120 && abs(r - g) <= 20 && abs(g - b) <= 20 && abs(r - b) <= 20) || (lum >= 100)
                if (isBadgePixel) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                    matchCount++
                }
            }
        }

        return if (matchCount >= 40 && maxX > minX + 16 && maxY > minY + 10) {
            Rect(minX, minY, maxX + 1, maxY + 1)
        } else {
            Rect(0, 0, w, h)
        }
    }

    private fun isTierCompatible(level: Int, tierRange: IntRange?): Boolean {
        if (tierRange == null) return level in 1..13
        if (level in tierRange) return true
        // Cả Bạc (+5..+7) và Kim Cương / Cầu Vồng (+11..+13) đều là nhóm huy hiệu nền sáng, chữ số đen
        // Cho phép linh hoạt tương thích để OCR không bao giờ bị loại nhầm do ánh sáng/hiệu ứng lấp lánh
        if (tierRange == 5..7 && level in 11..13) return true
        if (tierRange == 11..13 && level in 5..7) return true
        return false
    }

    private fun detectBadgeTierRange(roiBitmap: Bitmap): IntRange? {
        val soft = ensureSoftwareBitmap(roiBitmap)
        val w = soft.width
        val h = soft.height
        if (w < 16 || h < 12) return null

        val badge = findBadgeBounds(soft)
        val bw = badge.width()
        val bh = badge.height()
        val xStart = (badge.left + bw * 0.18f).roundToInt().coerceIn(0, w - 2)
        val xEnd = (badge.left + bw * 0.32f).roundToInt().coerceIn(xStart + 1, w - 1)
        val yStart = (badge.top + bh * 0.35f).roundToInt().coerceIn(0, h - 2)
        val yEnd = (badge.top + bh * 0.65f).roundToInt().coerceIn(yStart + 1, h - 1)

        var rSum = 0L
        var gSum = 0L
        var bSum = 0L
        var count = 0
        val samples = ArrayList<Int>((xEnd - xStart + 1) * (yEnd - yStart + 1))

        for (y in yStart..yEnd) {
            for (x in xStart..xEnd) {
                val c = soft.getPixel(x, y)
                rSum += Color.red(c)
                gSum += Color.green(c)
                bSum += Color.blue(c)
                count++
                samples.add(c)
            }
        }
        if (count == 0) return null
        val r = (rSum / count).toInt()
        val g = (gSum / count).toInt()
        val b = (bSum / count).toInt()

        // Trên máy nhỏ hơn (vd Pixel 1080x2410) vùng lấy mẫu dính nét mực tối của chữ số trên huy hiệu Vàng,
        // kéo màu trung bình xuống thành (170,145,62) và bị nhầm với Đồng (+2..+4). Xét riêng nửa sáng hơn
        // (bỏ nét mực): Vàng ≈ (242,204,54), còn Đồng ≈ (216,142,103) nên tách rất rõ.
        if (samples.size >= 8) {
            val brighter = samples.sortedBy { 0.299f * Color.red(it) + 0.587f * Color.green(it) + 0.114f * Color.blue(it) }
                .drop(samples.size / 2)
            val br = brighter.sumOf { Color.red(it) } / brighter.size
            val bg = brighter.sumOf { Color.green(it) } / brighter.size
            val bb = brighter.sumOf { Color.blue(it) } / brighter.size
            if (br >= 215 && bg >= 180 && bb <= 110 && (bg - bb) >= 80) {
                return 8..10
            }
        }

        // +1: Xám đậm RGB ~(77, 80, 86)
        if (r in 50..115 && g in 50..115 && b in 55..125 && abs(r - b) <= 22 && abs(r - g) <= 18) {
            return 1..1
        }
        // +2..+4: Đồng (Bronze) RGB ~(216, 142, 103)
        if (r in 160..242 && g in 100..172 && b in 60..132 && (r - b) >= 55 && r > g && g > b) {
            return 2..4
        }
        // +8..+10: Vàng (Gold) RGB ~(235..255, 185..235, 45..135)
        if (r >= 200 && g >= 155 && b <= 145 && (r - b) >= 80 && (g - b) >= 40) {
            return 8..10
        }
        // Nhóm huy hiệu nền sáng: Bạc (+5..+7) & Kim Cương / Cầu Vồng (+11..+13)
        val avg = (r + g + b) / 3
        if (avg >= 135) {
            // Kiểm tra ánh cầu vồng cyan/vàng/tím của Kim cương (+11..+13)
            var iridescentCount = 0
            for (by in badge.top until badge.bottom.coerceAtMost(h)) {
                for (bx in badge.left until badge.right.coerceAtMost(w)) {
                    val px = soft.getPixel(bx, by)
                    val pr = Color.red(px)
                    val pg = Color.green(px)
                    val pb = Color.blue(px)
                    if (pb > 175 && pg > 155 && pr < 145) iridescentCount++
                    if (pr > 190 && pb > 175 && pg < 160) iridescentCount++
                }
            }
            if (iridescentCount >= 20) {
                return 11..13
            }
            if (abs(r - g) <= 28 && abs(g - b) <= 28 && abs(r - b) <= 35) {
                return 5..7
            }
        }
        return null
    }

    fun cropRoiOnly(fullScreenBitmap: Bitmap, roiRect: Rect): Bitmap? {
        val softBitmap = ensureSoftwareBitmap(fullScreenBitmap)
        val safeRect = Rect(
            roiRect.left.coerceIn(0, softBitmap.width - 1),
            roiRect.top.coerceIn(0, softBitmap.height - 1),
            roiRect.right.coerceIn(1, softBitmap.width),
            roiRect.bottom.coerceIn(1, softBitmap.height)
        )
        if (safeRect.width() < 8 || safeRect.height() < 8) return null
        return Bitmap.createBitmap(
            softBitmap,
            safeRect.left,
            safeRect.top,
            safeRect.width(),
            safeRect.height()
        )
    }

    private fun ensureSoftwareBitmap(src: Bitmap): Bitmap {
        return if (src.config == Bitmap.Config.HARDWARE) {
            src.copy(Bitmap.Config.ARGB_8888, false)
        } else {
            src
        }
    }

    private fun cropInnerDigit(src: Bitmap): Bitmap {
        val soft = ensureSoftwareBitmap(src)
        val badge = findBadgeBounds(soft)
        val bw = badge.width()
        val bh = badge.height()
        val l = (badge.left + bw * 0.25f).roundToInt().coerceIn(0, soft.width - 4)
        val t = (badge.top + bh * 0.15f).roundToInt().coerceIn(0, soft.height - 4)
        val r = (badge.left + bw * 0.75f).roundToInt().coerceIn(l + 4, soft.width)
        val b = (badge.top + bh * 0.85f).roundToInt().coerceIn(t + 4, soft.height)
        return Bitmap.createBitmap(soft, l, t, r - l, b - t)
    }

    private fun computeTemplateSimilarity(a: Bitmap, b: Bitmap): Float {
        val size = 24
        val scaledA = Bitmap.createScaledBitmap(cropInnerDigit(a), size, size, true)
        val scaledB = Bitmap.createScaledBitmap(cropInnerDigit(b), size, size, true)

        val n = size * size
        val pixelsA = IntArray(n)
        val pixelsB = IntArray(n)
        scaledA.getPixels(pixelsA, 0, size, 0, 0, size, size)
        scaledB.getPixels(pixelsB, 0, size, 0, 0, size, size)

        val lumA = FloatArray(n)
        val lumB = FloatArray(n)
        var sumA = 0f
        var sumB = 0f

        for (i in 0 until n) {
            val cA = pixelsA[i]
            val cB = pixelsB[i]

            val lA = 0.299f * Color.red(cA) + 0.587f * Color.green(cA) + 0.114f * Color.blue(cA)
            val lB = 0.299f * Color.red(cB) + 0.587f * Color.green(cB) + 0.114f * Color.blue(cB)
            lumA[i] = lA
            lumB[i] = lB
            sumA += lA
            sumB += lB
        }

        val meanA = sumA / n
        val meanB = sumB / n

        var num = 0f
        var denA = 0f
        var denB = 0f
        for (i in 0 until n) {
            val dA = lumA[i] - meanA
            val dB = lumB[i] - meanB
            num += dA * dB
            denA += dA * dA
            denB += dB * dB
        }

        val denom = sqrt(denA * denB)
        return if (denom > 1e-5f) (num / denom).coerceIn(0f, 1f) else 0f
    }

    private suspend fun recognizeLevelWithOcr(roiBitmap: Bitmap, tierRange: IntRange?): Int? {
        val soft = ensureSoftwareBitmap(roiBitmap)
        val rw = soft.width
        val rh = soft.height
        val badge = findBadgeBounds(soft)
        val bw = badge.width()
        val bh = badge.height()

        // Inset nhỏ để loại bỏ đường viền 3D / đổ bóng của cạnh huy hiệu
        val insetX = (bw * 0.04f).roundToInt().coerceIn(1, 3)
        val insetY = (bh * 0.05f).roundToInt().coerceIn(1, 3)
        val inner = if (bw >= 20 && bh >= 14) {
            Bitmap.createBitmap(
                soft,
                (badge.left + insetX).coerceIn(0, rw - 4),
                (badge.top + insetY).coerceIn(0, rh - 4),
                (bw - insetX * 2).coerceIn(4, rw),
                (bh - insetY * 2).coerceIn(4, rh)
            )
        } else {
            val l = (rw * 0.25f).roundToInt().coerceIn(0, rw - 4)
            val t = (rh * 0.22f).roundToInt().coerceIn(0, rh - 4)
            val r = (rw * 0.75f).roundToInt().coerceIn(l + 4, rw)
            val b = (rh * 0.80f).roundToInt().coerceIn(t + 4, rh)
            Bitmap.createBitmap(soft, l, t, r - l, b - t)
        }

        // Chuyển phần chữ số bên trong thành chữ ĐEN trên nền TRẮNG để ML Kit đọc cực chuẩn
        val bin = Bitmap.createBitmap(inner.width, inner.height, Bitmap.Config.ARGB_8888)
        val lightOnDark = (tierRange == 1..1)
        for (y in 0 until inner.height) {
            for (x in 0 until inner.width) {
                val c = inner.getPixel(x, y)
                val lum = (0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)).roundToInt()
                val isInk = if (lightOnDark) lum > 135 else lum < 120
                bin.setPixel(x, y, if (isInk) Color.BLACK else Color.WHITE)
            }
        }

        val scale = 3
        val prefixWidth = 150
        val pad = 28
        val w = prefixWidth + bin.width * scale + pad * 2
        val h = (bin.height * scale + pad * 2).coerceAtLeast(150)

        val canvasBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(canvasBitmap)
        canvas.drawColor(Color.WHITE)

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 72f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        canvas.drawText("LV", 24f, h * 0.65f, textPaint)

        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val topOffset = (h - bin.height * scale) / 2
        val destRect = Rect(
            prefixWidth,
            topOffset,
            prefixWidth + bin.width * scale,
            topOffset + bin.height * scale
        )
        canvas.drawBitmap(bin, null, destRect, paint)

        var rawText = runMlKitOcr(canvasBitmap)
        var parsed = parseLevelFromText(rawText)
        if (parsed == null) {
            // Thử chạy trực tiếp không có tiền tố LV với đệm trắng
            val padW = bin.width * scale + pad * 2
            val padH = (bin.height * scale + pad * 2).coerceAtLeast(100)
            val directCanvasBitmap = Bitmap.createBitmap(padW, padH, Bitmap.Config.ARGB_8888)
            val dCanvas = Canvas(directCanvasBitmap)
            dCanvas.drawColor(Color.WHITE)
            val dTop = (padH - bin.height * scale) / 2
            dCanvas.drawBitmap(bin, null, Rect(pad, dTop, pad + bin.width * scale, dTop + bin.height * scale), paint)
            rawText = runMlKitOcr(directCanvasBitmap)
            parsed = parseLevelFromText(rawText)
        }
        return parsed
    }

    private suspend fun runMlKitOcr(bitmap: Bitmap): String =
        suspendCancellableCoroutine { cont ->
            val image = InputImage.fromBitmap(bitmap, 0)
            recognizer.process(image)
                .addOnSuccessListener { visionText ->
                    if (cont.isActive) cont.resume(visionText.text)
                }
                .addOnFailureListener {
                    if (cont.isActive) cont.resume("")
                }
        }

    private fun parseLevelFromText(text: String): Int? {
        if (text.isBlank()) return null
        android.util.Log.d("FCO_OCR", "Raw OCR text: '$text'")
        return parseLevelTextPure(text)
    }

    companion object {
        internal fun parseLevelTextPure(text: String): Int? {
            if (text.isBlank()) return null
            // 1. Tiền tố LV hoặc +: ví dụ "LV 6", "LV6", "+6", "+ 6"
            val prefixMatch = Regex("""(?i)(?:LV|\+)\s*(\d{1,2})""").find(text)
            if (prefixMatch != null) {
                val num = prefixMatch.groupValues[1].toIntOrNull()
                if (num != null && num in 1..13) return num
            }
            // 2. Số độc lập từ 1..13
            val wordMatch = Regex("""\b(1[0-3]|[1-9])\b""").find(text)
            if (wordMatch != null) {
                val num = wordMatch.groupValues[1].toIntOrNull()
                if (num != null && num in 1..13) return num
            }
            // 3. Chuẩn hóa thay thế các ký tự hay bị nhận nhầm
            val stripped = text.uppercase()
                .replace(Regex("""(?i)LV[\s.:-]*"""), "")
                .replace(" ", "")
                .replace("\n", "")
                .replace("\r", "")
                .replace("I", "1")
                .replace("L", "1")
                .replace("|", "1")
                .replace("S", "5")
                .replace("B", "8")
            val fallbackMatch = Regex("""(?<!\d)\+?(1[0-3]|[1-9])(?!\d)""").find(stripped)
            return fallbackMatch?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(1, 13)
        }
    }
}
