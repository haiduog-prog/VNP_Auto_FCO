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
import kotlinx.coroutines.suspendCancellableCoroutine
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

    suspend fun detectCardLevel(fullScreenBitmap: Bitmap, roiRect: Rect): DetectionResult {
        val softBitmap = ensureSoftwareBitmap(fullScreenBitmap)
        val safeRect = Rect(
            roiRect.left.coerceIn(0, softBitmap.width - 1),
            roiRect.top.coerceIn(0, softBitmap.height - 1),
            roiRect.right.coerceIn(1, softBitmap.width),
            roiRect.bottom.coerceIn(1, softBitmap.height)
        )
        if (safeRect.width() < 8 || safeRect.height() < 8) {
            return DetectionResult(null, 0f, "ROI quá nhỏ", null)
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
            return DetectionResult(
                level = 1,
                confidence = 0.98f,
                method = "Màu huy hiệu (+1)",
                croppedBitmap = roiBitmap
            )
        }

        // 1. Ưu tiên 1: So khớp ảnh mẫu phần chữ số bên trong (Inner-Digit ZNCC), chỉ xét các mẫu cùng bậc màu huy hiệu
        val savedLevels = config.getSavedTemplateLevels().filter { tierRange == null || it in tierRange }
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
                return DetectionResult(
                    level = bestLevel,
                    confidence = bestScore.coerceIn(0f, 1f),
                    method = "Mẫu ảnh (${(bestScore * 100).roundToInt()}%)",
                    croppedBitmap = roiBitmap
                )
            }
        }

        // 2. Ưu tiên 2: Nhận diện chữ số tự động bằng Google ML Kit OCR (nhị phân hóa nền trắng chữ đen)
        val ocrLevel = recognizeLevelWithOcr(roiBitmap, tierRange)
        if (ocrLevel != null && (tierRange == null || ocrLevel in tierRange)) {
            return DetectionResult(
                level = ocrLevel,
                confidence = 0.94f,
                method = "OCR Tự động",
                croppedBitmap = roiBitmap
            )
        }

        // 3. Nếu huy hiệu đã sang bậc Bạc (+5..+7) hoặc Vàng (+8..+10) mà chưa có mẫu riêng và OCR bị nhiễu
        if (tierRange == 5..7) {
            return DetectionResult(
                level = 5,
                confidence = 0.86f,
                method = "Huy hiệu Bạc (+5↑)",
                croppedBitmap = roiBitmap
            )
        }
        if (tierRange == 8..10) {
            return DetectionResult(
                level = 8,
                confidence = 0.86f,
                method = "Huy hiệu Vàng (+8↑)",
                croppedBitmap = roiBitmap
            )
        }

        return DetectionResult(
            level = null,
            confidence = 0f,
            method = "Chưa rõ (Bấm 📸 Học mẫu)",
            croppedBitmap = roiBitmap
        )
    }

    private fun detectBadgeTierRange(roiBitmap: Bitmap): IntRange? {
        val soft = ensureSoftwareBitmap(roiBitmap)
        val w = soft.width
        val h = soft.height
        if (w < 16 || h < 12) return null

        val xStart = (w * 0.20f).roundToInt().coerceIn(0, w - 2)
        val xEnd = (w * 0.32f).roundToInt().coerceIn(xStart + 1, w - 1)
        val yStart = (h * 0.35f).roundToInt().coerceIn(0, h - 2)
        val yEnd = (h * 0.65f).roundToInt().coerceIn(yStart + 1, h - 1)

        var rSum = 0L
        var gSum = 0L
        var bSum = 0L
        var count = 0

        for (y in yStart..yEnd) {
            for (x in xStart..xEnd) {
                val c = soft.getPixel(x, y)
                rSum += Color.red(c)
                gSum += Color.green(c)
                bSum += Color.blue(c)
                count++
            }
        }
        if (count == 0) return null
        val r = (rSum / count).toInt()
        val g = (gSum / count).toInt()
        val b = (bSum / count).toInt()

        // +1: Xám đậm RGB ~(77, 80, 86)
        if (r in 50..115 && g in 50..115 && b in 55..125 && abs(r - b) <= 22 && abs(r - g) <= 18) {
            return 1..1
        }
        // +2..+4: Đồng (Bronze) RGB ~(216, 142, 103)
        if (r in 160..242 && g in 100..172 && b in 60..132 && (r - b) >= 55 && r > g && g > b) {
            return 2..4
        }
        // +5..+7: Bạc (Silver) RGB ~(195..230, 200..235, 205..245)
        val avg = (r + g + b) / 3
        if (avg >= 155 && abs(r - g) <= 24 && abs(g - b) <= 24 && abs(r - b) <= 32) {
            return 5..7
        }
        // +8..+10: Vàng (Gold) RGB ~(235..255, 185..235, 45..135)
        if (r >= 200 && g >= 155 && b <= 145 && (r - b) >= 80 && (g - b) >= 40) {
            return 8..10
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
        val w = soft.width
        val h = soft.height
        val l = (w * 0.39f).roundToInt().coerceIn(0, w - 4)
        val t = (h * 0.28f).roundToInt().coerceIn(0, h - 4)
        val r = (w * 0.61f).roundToInt().coerceIn(l + 4, w)
        val b = (h * 0.76f).roundToInt().coerceIn(t + 4, h)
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
        val l = (rw * 0.25f).roundToInt().coerceIn(0, rw - 4)
        val t = (rh * 0.22f).roundToInt().coerceIn(0, rh - 4)
        val r = (rw * 0.75f).roundToInt().coerceIn(l + 4, rw)
        val b = (rh * 0.80f).roundToInt().coerceIn(t + 4, rh)
        val inner = Bitmap.createBitmap(soft, l, t, r - l, b - t)

        // Chuyển phần chữ số bên trong thành chữ ĐEN trên nền TRẮNG để ML Kit đọc cực chuẩn
        val bin = Bitmap.createBitmap(inner.width, inner.height, Bitmap.Config.ARGB_8888)
        val lightOnDark = (tierRange == 1..1)
        for (y in 0 until inner.height) {
            for (x in 0 until inner.width) {
                val c = inner.getPixel(x, y)
                val lum = (0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)).roundToInt()
                val isInk = if (lightOnDark) lum > 135 else lum < 115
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

        val rawText = runMlKitOcr(canvasBitmap)
        return parseLevelFromText(rawText)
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
        // Bỏ tiền tố LV nếu có và chuẩn hóa các ký tự hay nhầm với số 1, 5, 8
        val stripped = text.uppercase()
            .replace("LV", "")
            .replace(" ", "")
            .replace("\n", "")
            .replace("I", "1")
            .replace("L", "1")
            .replace("|", "1")
            .replace("S", "5")
        val regex = Regex("""\+?([1-9]|10)""")
        val match = regex.find(stripped) ?: return null
        return match.groupValues[1].toIntOrNull()?.coerceIn(1, 10)
    }
}
