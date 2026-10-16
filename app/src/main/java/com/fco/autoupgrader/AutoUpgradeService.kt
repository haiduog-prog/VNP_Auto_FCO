package com.fco.autoupgrader

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlin.random.Random

class AutoUpgradeService : AccessibilityService(), FloatingControlOverlay.Listener {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var autoJob: Job? = null
    private var manualJob: Job? = null
    private var isRunning = false
    private var lastDetectedCardOvr: Int = 0
    private var lastBuyFailure: String? = null

    private lateinit var windowManager: WindowManager
    private lateinit var config: UpgradeConfig
    private lateinit var detector: CardLevelDetector
    private lateinit var fodderScanner: FodderSafetyScanner
    private lateinit var calibrationOverlay: TargetCalibrationOverlay
    private lateinit var controlOverlay: FloatingControlOverlay

    private val cmdReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.getStringExtra("cmd")) {
                "start" -> startAutoUpgrade()
                "stop" -> stopAutoUpgrade("⏹ Đã dừng theo lệnh")
                "test_read" -> testSingleDetection()
                "test_buy" -> testSingleAutoBuy()
                "test_fill" -> testFillFodder()
                "test_bp" -> serviceScope.launch {
                    val (w, h) = getScreenSize()
                    ensureBpProtectionEnabled(w, h)
                }
                "hide", "close" -> hideOverlay()
                "show" -> showOverlay()
                "set_ceiling" -> {
                    val input = intent.getStringExtra("val") ?: ""
                    config.setCeilingFromInput(input, lastDetectedCardOvr)
                    refreshUiFromConfig()
                }
            }
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        config = UpgradeConfig(this)
        seedDefaultTemplatesIfNeeded()
        detector = CardLevelDetector(config)
        fodderScanner = FodderSafetyScanner(this)
        calibrationOverlay = TargetCalibrationOverlay(this, windowManager, config)
        controlOverlay = FloatingControlOverlay(
            context = this,
            windowManager = windowManager,
            config = config,
            getScreenSize = ::getScreenSize,
            getLastDetectedOvr = { lastDetectedCardOvr },
            listener = this
        )
        controlOverlay.createIfNeeded()

        runCatching {
            val filter = IntentFilter("com.fco.autoupgrader.ACTION_CMD")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(cmdReceiver, filter, "android.permission.DUMP", null, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(cmdReceiver, filter, "android.permission.DUMP", null)
            }
        }
    }

    private fun seedDefaultTemplatesIfNeeded() {
        for (lvl in 1..13) {
            if (config.loadTemplateBitmap(lvl) == null) {
                runCatching {
                    assets.open("default_level_$lvl.png").use { stream ->
                        val bmp = BitmapFactory.decodeStream(stream)
                        if (bmp != null) {
                            config.saveTemplateBitmap(lvl, bmp)
                        }
                    }
                }
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {
        stopAutoUpgrade("Đã tạm dừng dịch vụ")
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(cmdReceiver) }
        stopAutoUpgrade("Dịch vụ đóng")
        if (::calibrationOverlay.isInitialized) calibrationOverlay.hide()
        if (::controlOverlay.isInitialized) controlOverlay.destroy()
        instance = null
        serviceScope.cancel()
        super.onDestroy()
    }

    // --- Triển khai FloatingControlOverlay.Listener ---

    override fun onToggleStartStop() {
        if (isRunning) {
            stopAutoUpgrade("⏹ Đã dừng theo yêu cầu")
        } else {
            startAutoUpgrade()
        }
    }

    override fun onTestSingleDetection() = testSingleDetection()

    override fun onTestSingleAutoBuy() = testSingleAutoBuy()

    override fun onToggleCalibration(): Boolean = calibrationOverlay.toggle()

    override fun onCaptureTemplate(level: Int) = captureAndSaveTemplateForLevel(level)

    override fun onUserRequestHideOverlay() = hideOverlay()

    // --- Nhận diện màn hình & cấp thẻ ---

    private suspend fun detectCurrentCardLevelSmart(
        screenBitmap: Bitmap,
        screenW: Int,
        screenH: Int,
        roiRect: Rect
    ): DetectionResult {
        if (fodderScanner.detectScreen(screenBitmap) != UpgradeScreen.MAIN) {
            return DetectionResult(null, 0f, "Không phải màn nâng cấp", null)
        }
        val hasPreSlotted = fodderScanner.hasPreSlottedFodder(screenBitmap)
        if (hasPreSlotted) {
            val shiftPx = (0.0472f * screenW).roundToInt()
            val shiftedRect = Rect(
                (roiRect.left - shiftPx).coerceAtLeast(0),
                roiRect.top,
                (roiRect.right - shiftPx).coerceAtLeast(10),
                roiRect.bottom
            )
            val res = detector.detectCardLevel(screenBitmap, shiftedRect)
            if (res.level != null) {
                val actualLevel = (res.level - 1).coerceAtLeast(1)
                return DetectionResult(
                    level = actualLevel,
                    confidence = res.confidence,
                    method = "Slotted(+${res.level}-1=>+$actualLevel)",
                    croppedBitmap = res.croppedBitmap
                )
            }
            // Fallback khi có phôi: Đọc trực tiếp huy hiệu trên thẻ cầu thủ bên trái (+5)
            val leftCardRect = Rect(
                (0.088f * screenW).roundToInt(),
                (0.285f * screenH).roundToInt(),
                (0.165f * screenW).roundToInt(),
                (0.318f * screenH).roundToInt()
            )
            val leftCardRes = detector.detectCardLevel(screenBitmap, leftCardRect)
            if (leftCardRes.level != null) {
                return DetectionResult(
                    level = leftCardRes.level,
                    confidence = leftCardRes.confidence,
                    method = "Thẻ trái(+${leftCardRes.level})",
                    croppedBitmap = leftCardRes.croppedBitmap
                )
            }
            return res
        }
        val res = detector.detectCardLevel(screenBitmap, roiRect)
        if (res.level != null) return res

        // Fallback khi chưa có phôi: Đọc trực tiếp huy hiệu trên thẻ cầu thủ bên trái
        val leftCardRect = Rect(
            (0.088f * screenW).roundToInt(),
            (0.285f * screenH).roundToInt(),
            (0.165f * screenW).roundToInt(),
            (0.318f * screenH).roundToInt()
        )
        val leftCardRes = detector.detectCardLevel(screenBitmap, leftCardRect)
        if (leftCardRes.level != null) {
            return DetectionResult(
                level = leftCardRes.level,
                confidence = leftCardRes.confidence,
                method = "Thẻ trái(+${leftCardRes.level})",
                croppedBitmap = leftCardRes.croppedBitmap
            )
        }
        return res
    }

    private suspend fun detectResultLevel(bitmap: Bitmap): DetectionResult = detector.detectCardLevel(
        bitmap,
        Rect(
            (0.760f * bitmap.width).roundToInt(),
            (0.595f * bitmap.height).roundToInt(),
            (0.920f * bitmap.width).roundToInt(),
            (0.630f * bitmap.height).roundToInt()
        )
    )

    private fun isGameForeground(): Boolean = runCatching {
        val rootPkg = rootInActiveWindow?.packageName?.toString()
        if (rootPkg == GAME_PACKAGE) return true
        windows.any { it.root?.packageName?.toString() == GAME_PACKAGE }
    }.getOrDefault(true)

    private suspend fun requireScreen(expected: UpgradeScreen): Bitmap? {
        if (!isGameForeground()) {
            android.util.Log.i("FCO_BUY", "Không ở game khi chờ $expected")
            return null
        }
        repeat(3) {
            val shot = takeScreenBitmapSafely() ?: return null
            val actual = fodderScanner.detectScreen(shot)
            if (actual == expected) return shot
            android.util.Log.i("FCO_BUY", "Màn hình $actual, cần $expected")
            if (it < 2) delay(400L)
        }
        return null
    }

    // --- Các tác vụ kiểm tra / Test đơn lẻ ---

    private fun testSingleDetection() {
        if (isRunning || manualJob?.isActive == true) return
        manualJob = serviceScope.launch {
            updateStatus("🔍 Đang chụp màn hình và kiểm tra...")
            val shot = takeScreenBitmapSafely()
            if (shot == null) {
                updateStatus("❌ Không chụp được màn hình (Thử lại sau 1s)")
                return@launch
            }
            val (w, h) = getScreenSize()
            val roiRect = config.getRoiPixelRect(w, h)
            val screen = fodderScanner.detectScreen(shot)
            val res = if (screen == UpgradeScreen.SUCCESS || screen == UpgradeScreen.FAILURE) {
                detectResultLevel(shot)
            } else {
                detectCurrentCardLevelSmart(shot, w, h, roiRect)
            }
            res.croppedBitmap?.let { controlOverlay.setPreviewBitmap(it) }

            val detectedOvr = if (screen == UpgradeScreen.MAIN) fodderScanner.detectCurrentCardOvr(shot) else null
            if (detectedOvr != null) {
                lastDetectedCardOvr = detectedOvr
            }

            val isFullGreen = fodderScanner.isUpgradeGaugeFullGreen(shot)
            val filledBars = fodderScanner.countFilledGaugeBars(shot)
            val gaugeStr = if (isFullGreen) "🟢 FULL 5 VẠCH XANH LÁ" else "📊 Vạch: $filledBars/5"

            if (screen == UpgradeScreen.OWNED_FODDER || screen == UpgradeScreen.BULK_BUY) {
                updateStatus(
                    "Bảng phôi: $gaugeStr | ${fodderScanner.countSlottedFodders(shot)}/5 phôi\n" +
                            if (isFullGreen) "Đã đủ thanh, không thêm/mua." else "Chưa đầy: Cần thêm phôi hợp lệ hoặc mua khi thiếu."
                )
                return@launch
            }

            if (screen == UpgradeScreen.SUCCESS || screen == UpgradeScreen.FAILURE) {
                updateStatus("Kết quả $screen: Cấp đã đạt ${res.level?.let { "+$it" } ?: "chưa rõ"}. Không thao tác.")
                return@launch
            }

            if (res.level != null) {
                val (minO, maxO) = config.getMinMaxOvrForTarget(lastDetectedCardOvr)
                val bpLim = FodderSafetyScanner.formatBpShort(config.maxFodderBp)
                val bp100Str = if (res.level >= 8) {
                    if (fodderScanner.isBpProtection100PercentActive(shot)) " | 🛡️ BP 100%" else " | ⚠️ BP chưa 100%"
                } else ""
                updateStatus(
                    "✅ Thẻ +${res.level} | OVR ${detectedOvr ?: "chưa rõ"}$bp100Str | $gaugeStr\n" +
                            "🛡️ Phôi [+1] OVR $minO..$maxO & Giá <= $bpLim"
                )
            } else {
                val (minO, maxO) = config.getMinMaxOvrForTarget(lastDetectedCardOvr)
                val report = fodderScanner.scanVisibleFodderRows(
                    fullScreenBitmap = shot,
                    minAllowedOvr = minO,
                    maxAllowedOvr = maxO,
                    maxBpAllowed = config.maxFodderBp
                )
                if (report.safeRows.isNotEmpty() || report.rejectedSummary.startsWith("Đã né")) {
                    val foundStr = report.safeRows.joinToString(", ") { "${it.ovr}(${it.priceText})" }
                    updateStatus(
                        "✅ Có ${report.safeRows.size} phôi hợp lệ: $foundStr\n" +
                                "🛡️ ${report.rejectedSummary}"
                    )
                } else {
                    updateStatus("⚠️ Chưa rõ số cấp thẻ. $gaugeStr")
                }
            }
        }
    }

    private fun testSingleAutoBuy() {
        if (isRunning || manualJob?.isActive == true) return
        manualJob = serviceScope.launch {
            try {
                val (w, h) = getScreenSize()
                checkAndUnlockGameBoosterIfNeeded(w, h)
                var screen = UpgradeScreen.UNKNOWN
                var initial: Bitmap? = null
                repeat(4) {
                    if (screen == UpgradeScreen.UNKNOWN) {
                        initial = takeScreenBitmapSafely()
                        screen = initial?.let { fodderScanner.detectScreen(it) } ?: UpgradeScreen.UNKNOWN
                        if (screen == UpgradeScreen.UNKNOWN) delay(350L)
                    }
                }
                android.util.Log.i("FCO_BUY", "testSingleAutoBuy detected initial: $screen")
                if (screen == UpgradeScreen.BUY_UNAVAILABLE) {
                    updateStatus("Đóng thông báo 'Mua thất bại'...")
                    performHumanTap(PointF(0.500f * w, 0.625f * h))
                    delay(800L)
                    updateStatus("Bấm 'Tìm kiếm lại'...")
                    performHumanTap(PointF(0.180f * w, 0.968f * h))
                    delay(1100L)
                    repeat(3) {
                        initial = takeScreenBitmapSafely()
                        screen = initial?.let { fodderScanner.detectScreen(it) } ?: UpgradeScreen.UNKNOWN
                        if (screen != UpgradeScreen.UNKNOWN) return@repeat
                        delay(350L)
                    }
                }
                if (screen == UpgradeScreen.BULK_BUY || screen == UpgradeScreen.BUY_UNAVAILABLE) {
                    val ovr = lastDetectedCardOvr.takeIf { it > 0 } ?: 108
                    val (min, max) = config.getMinMaxOvrForTarget(ovr)
                    val needed = 5
                    updateStatus("⚡ Mua bù $needed phôi (OVR $min..$max)...")
                    val available = performBulkBuyFodder(w, h, needed, min, max)
                    updateStatus(
                        if (available) "Đã mua $needed phôi thành công."
                        else lastBuyFailure ?: "Dừng: Mua phôi không thành công."
                    )
                    return@launch
                }
                if (screen == UpgradeScreen.OWNED_FODDER) {
                    if (!performHumanTap(PointF(0.934f * w, 0.364f * h))) return@launch
                    delay(1100L)
                }
                val shot = requireScreen(UpgradeScreen.MAIN) ?: run {
                    updateStatus("Không mua: Cần ở màn nâng cấp chính.")
                    return@launch
                }
                if (fodderScanner.isUpgradeGaugeFullGreen(shot) || fodderScanner.countEmptyFodderSlots(shot) == 0) {
                    updateStatus("Không mua thêm: Thanh đã đầy hoặc hết slot.")
                    return@launch
                }
                val level = detectCurrentCardLevelSmart(shot, w, h, config.getRoiPixelRect(w, h))
                val ovr = fodderScanner.detectCurrentCardOvr(shot)
                if (level.level == null || level.confidence < 0.90f || ovr == null || level.level >= config.targetLevel) {
                    updateStatus("Không mua: Cấp/OVR chưa chắc hoặc đã đạt mục tiêu.")
                    return@launch
                }
                lastDetectedCardOvr = ovr
                val needed = neededFodderBatch(shot)
                if (needed <= 0) {
                    updateStatus("Không mua thêm: Đã đủ phôi/thanh.")
                    return@launch
                }
                if (!performHumanTap(config.getOpenFodderSlotPoint(w, h))) return@launch
                delay(1100L)
                val (min, max) = config.getMinMaxOvrForTarget(ovr)
                updateStatus("⚡ Mua bù $needed phôi (OVR $min..$max)...")
                val available = performBulkBuyFodder(w, h, needed, min, max)
                updateStatus(
                    if (available) "Đã mua $needed phôi thành công và về kho."
                    else lastBuyFailure ?: "Dừng: Mua phôi không thành công."
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                updateStatus("Dừng mua: ${error.javaClass.simpleName}")
            }
        }
    }

    private fun captureAndSaveTemplateForLevel(level: Int) {
        if (isRunning || manualJob?.isActive == true) return
        manualJob = serviceScope.launch {
            val shot = takeScreenBitmapSafely()
            if (shot == null) {
                updateStatus("❌ Lỗi chụp màn hình khi lưu mẫu +$level")
                return@launch
            }
            val (w, h) = getScreenSize()
            val roiRect = config.getRoiPixelRect(w, h)
            if (fodderScanner.detectScreen(shot) != UpgradeScreen.MAIN || fodderScanner.hasPreSlottedFodder(shot)) {
                updateStatus("Không lưu mẫu: Cần màn nâng cấp chưa gắn phôi, tránh học nhầm cấp dự kiến.")
                return@launch
            }
            val cropped = detector.cropRoiOnly(shot, roiRect)
            if (cropped == null) {
                updateStatus("❌ Khung ROI không hợp lệ")
                return@launch
            }
            controlOverlay.setPreviewBitmap(cropped)
            val ok = config.saveTemplateBitmap(level, cropped)
            val savedList = config.getSavedTemplateLevels().joinToString(", ") { "+$it" }
            if (ok) {
                updateStatus("💾 Đã lưu mẫu +$level! (Đã có: $savedList)")
            } else {
                updateStatus("❌ Không thể lưu mẫu +$level")
            }
        }
    }

    /**
     * Kích hoạt và duy trì bảo vệ cấp độ nâng bằng BP ở mức tuyệt đối 100% (áp dụng cho thẻ >= +8):
     * 1. Kiểm tra xem trên màn hình MAIN đã hiển thị khiên xanh và CHÍNH XÁC "(100%)" chưa.
     * 2. Nếu chưa hoặc tỉ lệ thấp hơn (90%, 80%, không sử dụng...), mở popup nếu chưa mở.
     * 3. Chạm nút mũi tên phải ► liên tục 14 lần để đẩy kịch trần từ 0% lên 100% (chỉ cần 10 bước, 14 bước để bù lag).
     * 4. Kiểm tra ô checkbox "Duy trì giá trị tỷ lệ bảo vệ bằng BP" và chỉ chạm nếu chưa được tích chọn.
     * 5. Kiểm tra 2 lớp xác minh trong popup đã đạt 100% chưa; nếu chưa, bấm thêm 6 lần. Nếu vẫn không đạt, đóng an toàn, không bấm Áp dụng.
     * 6. Chạm nút "Áp dụng" tại (0.500, 0.974).
     * 7. Chờ popup đóng và xác minh lại trên màn hình chính: Bắt buộc phải đạt "(100%)".
     */
    private suspend fun ensureBpProtectionEnabled(w: Int, h: Int): Boolean {
        val shot = takeScreenBitmapSafely() ?: return false
        if (fodderScanner.isBpProtection100PercentActive(shot)) {
            android.util.Log.i("FCO_BP", "Bảo vệ BP đã được kích hoạt sẵn ở mức 100%.")
            return true
        }

        updateStatus("🛡️ Đang thiết lập bảo vệ cấp độ nâng bằng BP 100%...")

        // 1. Mở popup nếu chưa mở
        var currentShot = shot
        if (!fodderScanner.isBpPopupOpen(currentShot)) {
            val openBtn = PointF(0.274f * w, 0.824f * h)
            performHumanTap(openBtn)
            delay(700L)
            currentShot = takeScreenBitmapSafely() ?: return false
            if (!fodderScanner.isBpPopupOpen(currentShot)) {
                // Fallback: chạm vào dòng text bảo vệ BP ở giữa (0.650, 0.522)
                val rowBtn = PointF(0.650f * w, 0.522f * h)
                performHumanTap(rowBtn)
                delay(700L)
                currentShot = takeScreenBitmapSafely() ?: return false
            }
        }

        if (!fodderScanner.isBpPopupOpen(currentShot)) {
            android.util.Log.w("FCO_BP", "Không thể mở popup cài đặt bảo vệ BP!")
            return false
        }

        // 2. Chạm nút mũi tên phải ► liên tục 14 lần để đảm bảo đạt 100% (từ 0% chỉ cần 10 lần)
        val rightArrow = PointF(0.909f * w, 0.778f * h)
        repeat(14) {
            performHumanTap(rightArrow)
            delay(130L)
        }
        delay(350L)

        // 3. Kiểm tra ô checkbox duy trì tỷ lệ: Chỉ chạm khi CHƯA được tích (tránh uncheck)
        var popupShot = takeScreenBitmapSafely()
        if (popupShot != null && !fodderScanner.isBpPersistenceCheckboxChecked(popupShot)) {
            val checkbox = PointF(0.932f * w, 0.819f * h)
            performHumanTap(checkbox)
            delay(350L)
            popupShot = takeScreenBitmapSafely()
        }

        // 4. Xác thực bên trong popup đã đạt 100% chưa trước khi bấm Áp dụng
        if (popupShot != null && !fodderScanner.isBpPopupAt100Percent(popupShot)) {
            android.util.Log.w("FCO_BP", "Popup chưa đạt 100% sau 14 lần chạm, thử chạm thêm...")
            repeat(6) {
                performHumanTap(rightArrow)
                delay(150L)
            }
            delay(350L)
            popupShot = takeScreenBitmapSafely()
        }

        if (popupShot != null && !fodderScanner.isBpPopupAt100Percent(popupShot)) {
            android.util.Log.e("FCO_BP", "Cảnh báo an toàn: Popup BP vẫn chưa đạt 100%! Hủy thao tác để tránh lưu sai tỉ lệ.")
            // Chạm ra ngoài để đóng popup an toàn mà không bấm Áp dụng
            performHumanTap(PointF(0.500f * w, 0.300f * h))
            delay(500L)
            return false
        }

        // 5. Chạm nút "Áp dụng" màu xanh lá (y=0.974)
        val applyBtn = PointF(0.500f * w, 0.974f * h)
        if (!performHumanTap(applyBtn)) return false
        delay(800L)

        // Nếu popup vẫn chưa đóng, chạm Áp dụng thêm một lần nữa
        val checkClosedShot = takeScreenBitmapSafely()
        if (checkClosedShot != null && fodderScanner.isBpPopupOpen(checkClosedShot)) {
            performHumanTap(applyBtn)
            delay(800L)
        }

        // 6. Xác minh lại trên màn hình chính: Bắt buộc phải là 100% (kiểm tra lặp lại tới 3 lần để đợi animation đóng popup)
        var active100 = false
        for (poll in 1..3) {
            val verifyShot = takeScreenBitmapSafely()
            if (verifyShot != null && fodderScanner.isBpProtection100PercentActive(verifyShot)) {
                active100 = true
                break
            }
            delay(400L)
        }

        if (active100) {
            updateStatus("🛡️ Đã kích hoạt bảo vệ cấp độ nâng BP (100%) thành công!")
            return true
        } else {
            android.util.Log.w("FCO_BP", "Bảo vệ BP chưa đạt 100% sau khi áp dụng!")
            return false
        }
    }

    // --- Luồng Auto Nâng Cấp Chính ---

    private fun startAutoUpgrade() {
        if (isRunning || manualJob?.isActive == true) return
        calibrationOverlay.hide()
        isRunning = true
        lastDetectedCardOvr = 0
        controlOverlay.setRunningState(true)

        autoJob = serviceScope.launch {
            try {
                var unknownStreak = 0
                var attempts = 0
                while (isActive && isRunning) {
                    if (!isGameForeground()) {
                        stopAutoUpgrade("Dừng: FC Online Mobile không ở phía trước.")
                        break
                    }
                    val shot = takeScreenBitmapSafely()
                    if (shot == null) {
                        if (++unknownStreak >= 3) stopAutoUpgrade("Dừng: Không chụp được màn hình.")
                        delay(1000L)
                        continue
                    }
                    val (w, h) = getScreenSize()
                    val screen = fodderScanner.detectScreen(shot)
                    when (screen) {
                        UpgradeScreen.FAILURE -> {
                            unknownStreak = 0
                            updateStatus("💥 Nâng cấp thất bại! Đang chạm để tiếp tục nâng lại...")
                            if (!performHumanTap(PointF(w * 0.50f, h * 0.90f))) {
                                stopAutoUpgrade("Dừng: Không đóng được kết quả.")
                                break
                            }
                            delay(1200L)
                            continue
                        }
                        UpgradeScreen.SUCCESS -> {
                            unknownStreak = 0
                            val result = detectResultLevel(shot)
                            if (result.level != null && result.level >= config.targetLevel) {
                                notifyGoalOrAlert(true)
                                stopAutoUpgrade("🎉 Đã đạt +${result.level}. Giữ nguyên màn kết quả.")
                                break
                            }
                            updateStatus("✨ Nâng cấp thành công! Đang chạm để tiếp tục...")
                            if (!performHumanTap(PointF(w * 0.50f, h * 0.90f))) {
                                stopAutoUpgrade("Dừng: Không đóng được kết quả.")
                                break
                            }
                            delay(1200L)
                            continue
                        }
                        UpgradeScreen.BUY_RESULT -> {
                            updateStatus("Đóng thông báo chiêu mộ thành công...")
                            performHumanTap(PointF(w * 0.500f, h * 0.886f))
                            delay(1200L)
                            continue
                        }
                        UpgradeScreen.BUY_CONFIRM -> {
                            updateStatus("Xác nhận mua số lượng lớn...")
                            performHumanTap(PointF(w * 0.736f, h * 0.726f))
                            delay(1000L)
                            continue
                        }
                        UpgradeScreen.BUY_UNAVAILABLE -> {
                            performHumanTap(PointF(w * 0.500f, h * 0.625f))
                            delay(800L)
                            continue
                        }
                        UpgradeScreen.BP_NOTICE -> {
                            unknownStreak = 0
                            updateStatus("Đóng thông báo thay đổi giá/bảo vệ BP...")
                            performHumanTap(PointF(w * 0.500f, h * 0.662f))
                            delay(1000L)
                            continue
                        }
                        UpgradeScreen.OWNED_FODDER, UpgradeScreen.BULK_BUY -> {
                            if (++unknownStreak >= 3) {
                                stopAutoUpgrade("Dừng: Không trở lại được màn nâng cấp.")
                                break
                            }
                            performHumanTap(PointF(w * 0.915f, h * 0.350f))
                            delay(1000L)
                            continue
                        }
                        UpgradeScreen.MAIN -> Unit
                        else -> {
                            updateStatus("Đợi màn nâng cấp/kết quả ($screen, ${++unknownStreak}/3)...")
                            if (unknownStreak >= 3) stopAutoUpgrade("Dừng: Màn hình chưa nhận diện được. Không bấm đoán.")
                            delay(1500L)
                            continue
                        }
                    }
                    val roi = config.getRoiPixelRect(w, h)
                    val level = detectCurrentCardLevelSmart(shot, w, h, roi)
                    val ovr = fodderScanner.detectCurrentCardOvr(shot)
                    android.util.Log.i("FCO_STATUS", "Đọc thẻ chính: level=${level.level} (conf=${level.confidence}), ovr=$ovr, method=${level.method}")
                    if (level.level == null || level.confidence < 0.90f || ovr == null) {
                        if (++unknownStreak >= 3) stopAutoUpgrade("Dừng: Chưa đọc chắc cấp/OVR (cấp=${level.level ?: "?"}, OVR=${ovr ?: "?"}).")
                        delay(1000L)
                        continue
                    }
                    unknownStreak = 0
                    lastDetectedCardOvr = ovr
                    if (level.level >= config.targetLevel) {
                        notifyGoalOrAlert(true)
                        stopAutoUpgrade("🎉 Đã đạt +${level.level}. Không nâng tiếp.")
                        break
                    }
                    val (minOvr, maxOvr) = config.getMinMaxOvrForTarget(ovr)
                    val ready = fillFodderUntilReady(w, h, minOvr, maxOvr)
                    if (!isRunning) break
                    if (!ready) {
                        stopAutoUpgrade(lastBuyFailure ?: "Dừng: Thiếu phôi hợp lệ hoặc chưa đủ thanh/số phôi. Không nâng cấp.")
                        break
                    }
                    val prepared = takeScreenBitmapSafely()
                    if (prepared != null && fodderScanner.detectScreen(prepared) == UpgradeScreen.OWNED_FODDER) {
                        if (!performHumanTap(config.getBottomActionButtonPoint(w, h))) break
                        delay(1100L)
                    }
                    val finalShot = requireScreen(UpgradeScreen.MAIN)
                    if (finalShot == null) {
                        stopAutoUpgrade("Dừng: Không xác minh được màn trước nâng cấp.")
                        break
                    }
                    val finalLevel = detectCurrentCardLevelSmart(finalShot, w, h, roi)
                    val finalOvr = fodderScanner.detectCurrentCardOvr(finalShot)
                    android.util.Log.i("FCO_STATUS", "Xác minh trước nâng: finalLevel=${finalLevel.level}(conf=${finalLevel.confidence}, m=${finalLevel.method}), finalOvr=$finalOvr (gốc: lvl=${level.level}, ovr=$ovr)")
                    val gaugeOk = if (config.requireFullGauge) fodderScanner.isUpgradeGaugeFullGreen(finalShot)
                                  else fodderScanner.countSlottedFodders(finalShot) >= config.fodderCountPerUpgrade
                    if (finalLevel.level != level.level || finalLevel.confidence < 0.90f || finalOvr != ovr ||
                        finalLevel.level >= config.targetLevel || !gaugeOk
                    ) {
                        val reason = when {
                            finalLevel.level == null -> "Chưa rõ cấp thẻ trước khi nâng (conf=${finalLevel.confidence})"
                            finalLevel.level != level.level -> "Cấp thẻ đổi: ${level.level} -> ${finalLevel.level}"
                            finalOvr != ovr -> "OVR đổi: $ovr -> $finalOvr"
                            finalLevel.level >= config.targetLevel -> "Đã đạt cấp đích ${config.targetLevel}"
                            !gaugeOk -> "Thanh nâng cấp chưa đủ"
                            else -> "Điều kiện nâng cấp không thỏa"
                        }
                        stopAutoUpgrade("Dừng: $reason.")
                        break
                    }

                    // Kiểm tra an toàn bảo vệ cấp độ bằng BP cho thẻ >= +8
                    val currentCardLevel = finalLevel.level
                    if (config.enableBpProtectionForHighLevel && currentCardLevel >= 8) {
                        val isProtected = fodderScanner.isBpProtection100PercentActive(finalShot) || ensureBpProtectionEnabled(w, h)
                        if (!isProtected) {
                            stopAutoUpgrade("Dừng: Bảo vệ BP chưa đạt 100% cho thẻ +$currentCardLevel. Dừng lại để bảo vệ thẻ an toàn!")
                            break
                        }
                    }

                    updateStatus("🔨 Nâng cấp lần ${++attempts}: thẻ +${level.level}, OVR $ovr")
                    if (!performHumanTap(config.getBottomActionButtonPoint(w, h))) {
                        stopAutoUpgrade("Dừng: Chạm nâng cấp thất bại.")
                        break
                    }
                    delay(1000L)

                    // Kiểm tra xem có popup "Xác nhận nâng cấp" không
                    val confirmShot = takeScreenBitmapSafely()
                    if (confirmShot != null && fodderScanner.detectScreen(confirmShot) == UpgradeScreen.UPGRADE_CONFIRM) {
                        if (!performHumanTap(config.getPopupConfirmPoint(w, h))) {
                            stopAutoUpgrade("Dừng: Chạm xác nhận thất bại.")
                            break
                        }
                        delay(1000L)
                    }

                    // Chờ hiệu ứng đập thẻ hoàn tất và hiện màn hình kết quả (SUCCESS hoặc FAILURE)
                    var outcomeScreen = UpgradeScreen.UNKNOWN
                    for (poll in 1..15) {
                        if (!isGameForeground() || !isRunning) break
                        val next = takeScreenBitmapSafely()
                        val sc = next?.let { fodderScanner.detectScreen(it) } ?: UpgradeScreen.UNKNOWN
                        if (sc == UpgradeScreen.SUCCESS || sc == UpgradeScreen.FAILURE) {
                            outcomeScreen = sc
                            break
                        }
                        if (sc == UpgradeScreen.BP_NOTICE) {
                            updateStatus("Đóng thông báo thay đổi giá/bảo vệ BP...")
                            performHumanTap(PointF(w * 0.500f, h * 0.662f))
                            delay(1000L)
                            outcomeScreen = UpgradeScreen.MAIN
                            break
                        }
                        if (sc == UpgradeScreen.MAIN && poll >= 3) {
                            outcomeScreen = UpgradeScreen.MAIN
                            break
                        }
                        // Sau 2-3s nếu vẫn trong hiệu ứng, chạm nhẹ giữa màn hình để skip animation
                        if (poll in 3..6 && sc == UpgradeScreen.UNKNOWN) {
                            performHumanTap(PointF(w * 0.50f, h * 0.50f))
                        }
                        updateStatus("⏳ Chờ kết quả nâng cấp (${poll}s)...")
                        delay(800L)
                    }

                    when (outcomeScreen) {
                        UpgradeScreen.FAILURE -> {
                            updateStatus("💥 Nâng cấp thất bại! Đang chạm để tiếp tục...")
                            performHumanTap(PointF(w * 0.50f, h * 0.90f))
                            delay(1200L)
                        }
                        UpgradeScreen.SUCCESS -> {
                            val nextShot = takeScreenBitmapSafely()
                            val resLvl = nextShot?.let { detectResultLevel(it).level } ?: (level.level + 1)
                            if (resLvl >= config.targetLevel) {
                                notifyGoalOrAlert(true)
                                stopAutoUpgrade("🎉 Đã đạt +$resLvl! Giữ nguyên màn kết quả.")
                                break
                            }
                            updateStatus("✨ Nâng cấp thành công lên +$resLvl! Đang tiếp tục...")
                            performHumanTap(PointF(w * 0.50f, h * 0.90f))
                            delay(1200L)
                        }
                        UpgradeScreen.MAIN -> {
                            // Đã về lại màn hình chính (kết quả đã đóng, đập xịt giữ cấp bởi khiên BP, hoặc vừa đóng thông báo BP)
                            val currentShot = takeScreenBitmapSafely()
                            val curLvl = currentShot?.let { detectCurrentCardLevelSmart(it, w, h, roi).level } ?: level.level
                            if (curLvl >= config.targetLevel) {
                                notifyGoalOrAlert(true)
                                stopAutoUpgrade("🎉 Đã đạt +$curLvl!")
                                break
                            }
                            if (curLvl > level.level) {
                                updateStatus("✨ Nâng cấp thành công lên +$curLvl!")
                            } else {
                                updateStatus("🛡️ Thẻ đã được bảo vệ bởi BP (vẫn giữ cấp +$curLvl). Tiếp tục nâng lại...")
                            }
                        }
                        else -> {
                            // Thử chạm thoát xem có đang ở màn kết quả mà OCR bỏ sót không
                            performHumanTap(PointF(w * 0.50f, h * 0.90f))
                            delay(1000L)
                            val fallbackShot = takeScreenBitmapSafely()
                            val fallbackScreen = fallbackShot?.let { fodderScanner.detectScreen(it) } ?: UpgradeScreen.UNKNOWN
                            if (fallbackScreen != UpgradeScreen.MAIN) {
                                stopAutoUpgrade("Dừng: Chưa xác minh được màn hình sau nâng cấp.")
                                break
                            }
                        }
                    }
                    delay(config.postUpgradeWaitMs)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                stopAutoUpgrade("Dừng: Lỗi xử lý ${error.javaClass.simpleName}.")
            } finally {
                isRunning = false
                controlOverlay.setRunningState(false)
            }
        }
    }

    private fun fodderWorkActive() = isRunning || manualJob?.isActive == true

    private fun fodderReady(shot: Bitmap): Boolean =
        if (config.requireFullGauge) fodderScanner.isUpgradeGaugeFullGreen(shot)
        else fodderScanner.countSlottedFodders(shot) >= config.fodderCountPerUpgrade

    private fun neededFodderBatch(shot: Bitmap): Int = FodderBatchPlanner.needed(
        config.requireFullGauge,
        fodderScanner.countFilledGaugeBars(shot),
        fodderScanner.countSlottedFodders(shot),
        config.fodderCountPerUpgrade,
        fodderReady(shot)
    )

    private suspend fun fillFodderUntilReady(w: Int, h: Int, minOvr: Int, initialMaxOvr: Int): Boolean {
        lastBuyFailure = null
        repeat(6) {
            if (!fodderWorkActive()) return false
            val shot = takeScreenBitmapSafely() ?: return false
            var screen = fodderScanner.detectScreen(shot)
            if (screen == UpgradeScreen.BUY_UNAVAILABLE) {
                performHumanTap(PointF(0.500f * w, 0.625f * h))
                delay(800L)
                val afterDismiss = takeScreenBitmapSafely() ?: return false
                screen = fodderScanner.detectScreen(afterDismiss)
            }
            if (screen !in setOf(UpgradeScreen.MAIN, UpgradeScreen.OWNED_FODDER, UpgradeScreen.BULK_BUY)) return false
            updateStatus("Phôi: ${fodderScanner.countFilledGaugeBars(shot)}/5 vạch, ${fodderScanner.countSlottedFodders(shot)}/5 ô")
            if (fodderReady(shot)) return true
            if (fodderScanner.countEmptyFodderSlots(shot) == 0) return false
            when (screen) {
                UpgradeScreen.MAIN -> {
                    val slotXs = floatArrayOf(0.184f, 0.342f, 0.500f, 0.658f, 0.816f)
                    val filled = fodderScanner.countSlottedFodders(shot).coerceIn(0, slotXs.lastIndex)
                    if (!performHumanTap(PointF(slotXs[filled] * w, 0.678f * h))) return false
                    delay(1100L)
                    val opened = takeScreenBitmapSafely() ?: return false
                    if (fodderScanner.detectScreen(opened) == UpgradeScreen.BULK_BUY) {
                        if (!performHumanTap(PointF(0.180f * w, 0.405f * h))) return false
                        delay(1000L)
                    }
                }
                UpgradeScreen.BULK_BUY -> {
                    if (!performHumanTap(PointF(0.180f * w, 0.405f * h))) return false
                    delay(1000L)
                }
                else -> Unit
            }
            val owned = requireScreen(UpgradeScreen.OWNED_FODDER) ?: return false
            if (fodderReady(owned)) return true
            val before = fodderScanner.countSlottedFodders(owned)
            val needed = neededFodderBatch(owned)
            if (needed == 0) return false

            val currentMaxOvr = config.getMaxFodderOvr(minOvr).coerceAtLeast(initialMaxOvr)
            var totalSelected = 0
            if (config.autoBuyMode == UpgradeConfig.AUTO_BUY_ALWAYS) {
                updateStatus("Mua luôn $needed phôi (OVR $minOvr..$currentMaxOvr, <= ${FodderSafetyScanner.formatBpShort(config.maxFodderBp)})...")
                if (!performBulkBuyFodder(w, h, needed, minOvr, currentMaxOvr)) return false
                if (requireScreen(UpgradeScreen.OWNED_FODDER) == null) return false
                val updatedMaxOvr = config.getMaxFodderOvr(minOvr).coerceAtLeast(currentMaxOvr)
                totalSelected += selectSafeFodderInOwnedTab(w, h, needed, minOvr, updatedMaxOvr, 8)
            } else {
                val fromStock = selectSafeFodderInOwnedTab(w, h, needed, minOvr, currentMaxOvr, 8)
                totalSelected += fromStock

                var currentShot = takeScreenBitmapSafely() ?: return false
                var currentScreen = fodderScanner.detectScreen(currentShot)
                if (currentScreen == UpgradeScreen.MAIN) {
                    if (fodderReady(currentShot)) return true
                    val emptySlots = fodderScanner.countEmptyFodderSlots(currentShot)
                    val filled = 5 - emptySlots
                    val slotXs = floatArrayOf(0.184f, 0.342f, 0.500f, 0.658f, 0.816f)
                    if (filled in 0..4) {
                        performHumanTap(PointF(slotXs[filled] * w, 0.678f * h))
                        delay(900L)
                    }
                    currentShot = takeScreenBitmapSafely() ?: return false
                    currentScreen = fodderScanner.detectScreen(currentShot)
                }

                val currentOwned = if (currentScreen == UpgradeScreen.OWNED_FODDER) currentShot else (requireScreen(UpgradeScreen.OWNED_FODDER) ?: return false)
                if (fodderReady(currentOwned)) return true

                val stillNeeded = neededFodderBatch(currentOwned)
                if (stillNeeded > 0 && config.autoBuyMode == UpgradeConfig.AUTO_BUY_WHEN_SHORT) {
                    val maxBeforeBuy = config.getMaxFodderOvr(minOvr).coerceAtLeast(currentMaxOvr)
                    updateStatus("Còn thiếu: Tự mua $stillNeeded phôi (OVR $minOvr..$maxBeforeBuy, <= ${FodderSafetyScanner.formatBpShort(config.maxFodderBp)})...")
                    if (!performBulkBuyFodder(w, h, stillNeeded, minOvr, maxBeforeBuy)) return false
                    delay(600L)
                    if (requireScreen(UpgradeScreen.OWNED_FODDER) == null) return false
                    val maxAfterBuy = config.getMaxFodderOvr(minOvr).coerceAtLeast(maxBeforeBuy)
                    val fromBuy = selectSafeFodderInOwnedTab(w, h, stillNeeded, minOvr, maxAfterBuy, 8)
                    totalSelected += fromBuy
                }
            }

            val afterShot = takeScreenBitmapSafely() ?: return false
            val afterScreen = fodderScanner.detectScreen(afterShot)
            if (fodderReady(afterShot)) return true
            val afterOwned = if (afterScreen == UpgradeScreen.OWNED_FODDER) afterShot else requireScreen(UpgradeScreen.OWNED_FODDER)
            if (afterOwned != null) {
                if (fodderReady(afterOwned)) return true
                if (totalSelected == 0 || fodderScanner.countSlottedFodders(afterOwned) <= before) return false
            } else {
                if (afterScreen == UpgradeScreen.MAIN && fodderReady(afterShot)) return true
                return false
            }
        }
        return false
    }

    private fun testFillFodder() {
        if (isRunning || manualJob?.isActive == true) return
        manualJob = serviceScope.launch {
            try {
                val (w, h) = getScreenSize()
                val initial = takeScreenBitmapSafely() ?: return@launch
                var screen = fodderScanner.detectScreen(initial)
                if (screen == UpgradeScreen.BUY_UNAVAILABLE) {
                    performHumanTap(PointF(0.500f * w, 0.625f * h))
                    delay(800L)
                    val afterDismiss = takeScreenBitmapSafely() ?: return@launch
                    screen = fodderScanner.detectScreen(afterDismiss)
                }
                if (screen in setOf(UpgradeScreen.OWNED_FODDER, UpgradeScreen.BULK_BUY)) {
                    if (fodderReady(initial)) {
                        updateStatus("Thanh đã đủ: Không thêm/mua phôi.")
                        return@launch
                    }
                    if (!performHumanTap(PointF(0.934f * w, 0.364f * h))) return@launch
                    delay(1100L)
                }
                val main = requireScreen(UpgradeScreen.MAIN) ?: return@launch
                val level = detectCurrentCardLevelSmart(main, w, h, config.getRoiPixelRect(w, h))
                val ovr = fodderScanner.detectCurrentCardOvr(main)
                if (level.level == null || level.confidence < 0.90f || ovr == null || level.level >= config.targetLevel) {
                    updateStatus("Dừng chọn phôi: Cấp/OVR chưa chắc hoặc đã đạt mục tiêu.")
                    return@launch
                }
                lastDetectedCardOvr = ovr
                val (min, max) = config.getMinMaxOvrForTarget(ovr)
                val ready = fillFodderUntilReady(w, h, min, max)
                updateStatus(
                    if (ready) "Đủ thanh/phôi. Test dừng tại bảng chọn, chưa nâng cấp."
                    else lastBuyFailure ?: "Dừng: Chưa đủ thanh/phôi hợp lệ. Chưa nâng cấp."
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                updateStatus("Dừng chọn phôi: ${error.javaClass.simpleName}")
            }
        }
    }

    private suspend fun selectSafeFodderInOwnedTab(
        screenW: Int,
        screenH: Int,
        neededFodder: Int,
        minAllowedOvr: Int,
        maxAllowedOvr: Int,
        maxSearchScrolls: Int = 8
    ): Int {
        var selectedCount = 0
        var searchScrollAttempt = 0
        var navScrollAttempt = 0
        val maxNavScrolls = 25
        var switchedToOvrAsc = false
        var prevMinVis: Int? = null
        var prevMaxVis: Int? = null
        var consecutiveNoChangeCount = 0

        while (fodderWorkActive() && selectedCount < neededFodder && searchScrollAttempt <= maxSearchScrolls && navScrollAttempt <= maxNavScrolls) {
            val listShot = requireScreen(UpgradeScreen.OWNED_FODDER) ?: return selectedCount
            if (fodderReady(listShot) || fodderScanner.countEmptyFodderSlots(listShot) == 0) return selectedCount

            val scanReport = fodderScanner.scanVisibleFodderRows(
                fullScreenBitmap = listShot,
                minAllowedOvr = minAllowedOvr,
                maxAllowedOvr = maxAllowedOvr,
                maxBpAllowed = config.maxFodderBp
            )

            // 1. Nếu có hàng phôi hợp lệ an toàn trên màn hình -> chọn ngay
            if (scanReport.safeRows.isNotEmpty()) {
                val sortedRows = scanReport.safeRows.sortedWith(compareBy({ it.ovr }, { it.priceBp }))
                for (row in sortedRows) {
                    if (!fodderWorkActive() || selectedCount >= neededFodder) break
                    updateStatus(
                        "🛡️ Chọn phôi $selectedCount/$neededFodder: OVR ${row.ovr} (${row.priceText})\n" +
                                scanReport.rejectedSummary
                    )
                    val beforeCount = fodderScanner.countSlottedFodders(listShot)
                    if (!performHumanTap(row.checkboxPoint)) return selectedCount
                    delay(randomJitterDelay(360L))
                    val after = requireScreen(UpgradeScreen.OWNED_FODDER) ?: return selectedCount
                    if (!fodderScanner.isRowAlreadyTicked(after, screenW, row.rowCenterY) &&
                        fodderScanner.countSlottedFodders(after) <= beforeCount
                    ) return selectedCount
                    selectedCount++
                    if (fodderScanner.isUpgradeGaugeFullGreen(after)) return selectedCount
                    break
                }
            }

            if (selectedCount >= neededFodder) break
            if (scanReport.safeRows.isNotEmpty()) continue

            // 2. Chuyển sang sắp xếp tăng dần OVR ▲ nếu đang là OVR ▼
            if (scanReport.isDescendingOrder && !switchedToOvrAsc) {
                switchedToOvrAsc = true
                updateStatus("🔄 Đang chuyển sắp xếp sang OVR ▲ để hiện phôi...")
                val ovrSortPt = PointF(0.320f * screenW, 0.453f * screenH)
                performHumanTap(ovrSortPt)
                delay(480L)
                performHumanTap(ovrSortPt)
                delay(850L)
                continue
            }

            val minVis = scanReport.minVisibleOvr
            val maxVis = scanReport.maxVisibleOvr

            // Kiểm tra xem danh sách có còn cuộn được không (phát hiện chạm đáy hoặc chạm đỉnh)
            if (minVis != null && maxVis != null && minVis == prevMinVis && maxVis == prevMaxVis) {
                consecutiveNoChangeCount++
                if (consecutiveNoChangeCount >= 2) {
                    updateStatus("📦 Đã cuộn hết danh sách kho sở hữu (OVR $minVis..$maxVis).")
                    break
                }
            } else {
                consecutiveNoChangeCount = 0
            }
            prevMinVis = minVis
            prevMaxVis = maxVis

            // 3. Nếu danh sách đang ở OVR quá cao (> maxAllowedOvr) -> Cuộn lên nhanh
            if (minVis != null && minVis > maxAllowedOvr) {
                navScrollAttempt++
                if (navScrollAttempt <= maxNavScrolls) {
                    updateStatus("🔼 Danh sách đang ở OVR $minVis > $maxAllowedOvr -> Cuộn lên về OVR nhỏ hơn ($navScrollAttempt/$maxNavScrolls)...")
                    performFodderListFastScrollUp(screenW, screenH)
                    delay(randomJitterDelay(700L))
                } else {
                    updateStatus("⚠️ Đã cuộn lên $maxNavScrolls lần mà chưa về OVR <= $maxAllowedOvr.")
                    break
                }
                continue
            }

            // 4. Nếu danh sách đang ở OVR quá thấp (< minAllowedOvr) -> CUỘN NHANH XUỐNG DƯỚI (Fast-Forward)
            if (maxVis != null && maxVis < minAllowedOvr) {
                navScrollAttempt++
                if (navScrollAttempt <= maxNavScrolls) {
                    updateStatus("🔽 Đang ở OVR $maxVis (cần $minAllowedOvr..$maxAllowedOvr) -> Lướt nhanh xuống dưới ($navScrollAttempt/$maxNavScrolls)...")
                    performFodderListFastScrollDown(screenW, screenH)
                    delay(randomJitterDelay(650L))
                } else {
                    updateStatus("⚠️ Đã lướt qua $maxNavScrolls trang mà chưa tới OVR $minAllowedOvr.")
                    break
                }
                continue
            }

            // 5. Nếu danh sách đã bao quát qua dải OVR hợp lệ mà không có thẻ nào
            if (!scanReport.isDescendingOrder && minVis != null && maxVis != null &&
                minVis <= minAllowedOvr && maxVis >= maxAllowedOvr && scanReport.safeRows.isEmpty()
            ) {
                updateStatus("📦 Kho đã hết phôi trong dải OVR $minAllowedOvr..$maxAllowedOvr.")
                break
            }

            // 6. Đang trong vùng OVR hợp lệ nhưng màn hình hiện tại hết thẻ safe -> Cuộn tìm tiếp cẩn thận
            searchScrollAttempt++
            if (searchScrollAttempt <= maxSearchScrolls) {
                updateStatus("🔎 Đã chọn $selectedCount/$neededFodder phôi. Cuộn tìm tiếp ($searchScrollAttempt/$maxSearchScrolls)...")
                performFodderListScrollDown(screenW, screenH)
                delay(randomJitterDelay(900L))
            }
        }
        return selectedCount
    }

    private suspend fun performBulkBuyFodder(
        screenW: Int,
        screenH: Int,
        buyCount: Int,
        minOvr: Int,
        initialMaxOvr: Int
    ): Boolean {
        lastBuyFailure = null
        val desiredBp = config.maxFodderBp
        if (minOvr !in 50..140 || initialMaxOvr !in minOvr..140) return false
        var initialScreen = UpgradeScreen.UNKNOWN
        var initialShot: Bitmap? = null
        repeat(3) {
            if (initialScreen == UpgradeScreen.UNKNOWN) {
                val shot = takeScreenBitmapSafely() ?: return false
                initialShot = shot
                initialScreen = fodderScanner.detectScreen(shot)
                if (initialScreen in setOf(UpgradeScreen.MAIN, UpgradeScreen.OWNED_FODDER, UpgradeScreen.BULK_BUY) &&
                    (fodderReady(shot) || fodderScanner.countEmptyFodderSlots(shot) < 1)
                ) {
                    updateStatus("Không mua thêm: Đã đủ thanh/phôi hoặc không đủ ô trống.")
                    return false
                }
                if (initialScreen == UpgradeScreen.UNKNOWN) delay(400L)
            }
        }
        val firstShot = initialShot ?: return false
        var currentMaxOvr = config.getMaxFodderOvr(minOvr).coerceAtLeast(initialMaxOvr)
        val maxAllowedCeiling = minOf(130, maxOf(currentMaxOvr + 6, minOvr + 10))
        android.util.Log.i("FCO_BUY", "Bắt đầu mua: $initialScreen, dải OVR cho phép $minOvr..$currentMaxOvr (trần tối đa: $maxAllowedCeiling), BP $desiredBp")
        when (initialScreen) {
            UpgradeScreen.MAIN -> {
                val emptySlots = fodderScanner.countEmptyFodderSlots(firstShot)
                val filled = 5 - emptySlots
                val slotXs = floatArrayOf(0.184f, 0.342f, 0.500f, 0.658f, 0.816f)
                if (filled in 0..4) {
                    if (!performHumanTap(PointF(slotXs[filled] * screenW, 0.678f * screenH))) return false
                    delay(900L)
                }
                if (!performHumanTap(PointF(0.792f * screenW, 0.405f * screenH))) return false
                delay(1100L)
            }
            UpgradeScreen.BUY_UNAVAILABLE -> {
                performHumanTap(PointF(0.500f * screenW, 0.625f * screenH))
                delay(800L)
                performHumanTap(PointF(0.180f * screenW, 0.968f * screenH))
                delay(1000L)
            }
            UpgradeScreen.OWNED_FODDER -> {
                if (!performHumanTap(PointF(0.792f * screenW, 0.405f * screenH))) return false
                delay(1100L)
            }
            UpgradeScreen.BULK_BUY -> Unit
            else -> return false
        }
        var tab = requireScreen(UpgradeScreen.BULK_BUY) ?: return false
        var isOneToDiamond = fodderScanner.isBulkBuyOneToDiamond(tab)
        if (!isOneToDiamond) {
            delay(500L)
            val recheck = takeScreenBitmapSafely()
            if (recheck != null && fodderScanner.isBulkBuyOneToDiamond(recheck)) {
                tab = recheck
                isOneToDiamond = true
            }
        }
        if (!isOneToDiamond) {
            updateStatus("Đặt cấp mua: +1 đến kim cương...")
            for (x in floatArrayOf(0.935f, 0.720f)) {
                if (!performHumanTap(PointF(x * screenW, 0.477f * screenH))) return false
                delay(650L)
                val dropdown = takeScreenBitmapSafely() ?: return false
                val choice = if (x == 0.935f) fodderScanner.findDiamondChoice(dropdown)
                else fodderScanner.findLevelOneChoice(dropdown)
                if (choice == null || !performHumanTap(choice)) return false
                delay(650L)
                if (requireScreen(UpgradeScreen.BULK_BUY) == null) return false
            }
            tab = requireScreen(UpgradeScreen.BULK_BUY) ?: return false
            if (!fodderScanner.isBulkBuyOneToDiamond(tab)) {
                updateStatus("Không mua: Chưa xác minh được bộ lọc +1 đến kim cương.")
                return false
            }
        }
        suspend fun enter(x: Float, y: Float, value: String): Boolean {
            if (requireScreen(UpgradeScreen.BULK_BUY) == null) return false
            return inputNumberIntoGameField(PointF(x * screenW, y * screenH), value, screenW, screenH)
        }
        val budget = (desiredBp / 10_000L) * 10_000L
        val decPoint = PointF(0.585f * screenW, 0.759f * screenH)
        val incPoint = PointF(0.913f * screenW, 0.759f * screenH)

        var targetOvr = minOvr
        while (targetOvr <= currentMaxOvr) {
            if (!fodderWorkActive() || !isGameForeground()) return false

            val neededCount = FodderBatchPlanner.calculateNeededCountForOvr(
                missingBars = buyCount,
                emptySlots = 5,
                baseOvr = minOvr,
                fodderOvr = targetOvr
            )

            updateStatus("🔍 Tìm mua phôi OVR $targetOvr ($neededCount con, <= ${FodderSafetyScanner.formatBpShort(desiredBp)})...")

            var currentTab = requireScreen(UpgradeScreen.BULK_BUY) ?: return false
            val currentRange = fodderScanner.scanBulkBuyCurrentOvrRange(currentTab)
            android.util.Log.i("FCO_BUY", "OVR hiện tại trên màn hình: $currentRange, mục tiêu OVR: ($targetOvr, $targetOvr)")

            if (currentRange != (targetOvr to targetOvr)) {
                val lowerFirst = currentRange != null && targetOvr < currentRange.first
                val firstOk = if (lowerFirst) enter(0.660f, 0.526f, targetOvr.toString())
                else enter(0.875f, 0.526f, targetOvr.toString())
                if (!firstOk) return false
                val secondOk = if (lowerFirst) enter(0.875f, 0.526f, targetOvr.toString())
                else enter(0.660f, 0.526f, targetOvr.toString())
                if (!secondOk) return false
            }

            val priceShot = requireScreen(UpgradeScreen.BULK_BUY) ?: return false
            val currentPrice = fodderScanner.scanBulkBuyCurrentPrice(priceShot)
            if (currentPrice != budget && !enter(0.639f, 0.688f, (budget / 10_000L).toString())) return false

            repeat(4) {
                if (!performHumanTap(decPoint)) return false
                delay(260L)
            }
            repeat(neededCount - 1) {
                if (!performHumanTap(incPoint)) return false
                delay(260L)
            }
            delay(400L)

            suspend fun verifiedForm(): Bitmap? {
                for (retry in 1..3) {
                    val form = requireScreen(UpgradeScreen.BULK_BUY)
                    if (form != null) {
                        val priceOk = fodderScanner.scanBulkBuyCurrentPrice(form) == budget
                        val ovrOk = fodderScanner.scanBulkBuyCurrentOvrRange(form) == (targetOvr to targetOvr)
                        val gradeOk = fodderScanner.isBulkBuyOneToDiamond(form)
                        val detectedQty = fodderScanner.scanBulkBuyQuantity(form)
                        val qtyOk = (detectedQty == null || detectedQty == neededCount)
                        if (priceOk && ovrOk && gradeOk && qtyOk && config.maxFodderBp == desiredBp && !fodderReady(form)) {
                            return form
                        }
                    }
                    if (retry < 3) delay(600L)
                }
                return null
            }

            val maxAttemptsThisOvr = 3
            var boughtThisOvr = false

            for (attempt in 1..maxAttemptsThisOvr) {
                if (!fodderWorkActive() || !isGameForeground()) return false
                var form = verifiedForm() ?: run {
                    updateStatus("Dừng mua: Giá/OVR/cấp chưa khớp sau khi nhập.")
                    return false
                }
                if (!fodderScanner.isGreenButtonAt(form, 0.680f, 0.968f)) {
                    if (!performHumanTap(PointF(0.180f * screenW, 0.968f * screenH))) return false
                    delay(1200L)
                    form = verifiedForm() ?: return false
                }
                if (!fodderScanner.isGreenButtonAt(form, 0.680f, 0.968f)) return false
                if (!performHumanTap(PointF(0.680f * screenW, 0.968f * screenH))) return false
                delay(1100L)
                val confirm = requireScreen(UpgradeScreen.BUY_CONFIRM) ?: run {
                    updateStatus("Dừng mua: Không nhận được popup xác nhận.")
                    return false
                }
                if (config.maxFodderBp != desiredBp || !fodderScanner.isGreenButtonAt(confirm, 0.736f, 0.726f)) return false
                if (!performHumanTap(PointF(0.736f * screenW, 0.726f * screenH))) return false

                var purchaseFailed = false
                for (poll in 1..10) {
                    delay(900L)
                    if (!isGameForeground()) return false
                    val result = takeScreenBitmapSafely() ?: continue
                    val resultScreen = fodderScanner.detectScreen(result)
                    if (resultScreen == UpgradeScreen.BUY_UNAVAILABLE) {
                        purchaseFailed = true
                        performHumanTap(PointF(0.500f * screenW, 0.625f * screenH))
                        delay(700L)
                        if (attempt < maxAttemptsThisOvr) {
                            updateStatus("🔄 Chưa có phôi OVR $targetOvr ($attempt/$maxAttemptsThisOvr). Bấm 'Tìm kiếm lại' & thử tiếp...")
                            performHumanTap(PointF(0.180f * screenW, 0.968f * screenH))
                            delay(1500L)
                        } else {
                            // Đã hết 3 lần thử ở OVR này
                            if (targetOvr < currentMaxOvr) {
                                updateStatus("⚠️ Chợ hết phôi OVR $targetOvr sau $maxAttemptsThisOvr lần. Tự động nâng lên tìm OVR ${targetOvr + 1} (trần: $currentMaxOvr)...")
                                delay(400L)
                            } else {
                                // Đã thử 3 lần ở mức trần hiện tại -> tự động nâng trần OVR lên 1!
                                if (currentMaxOvr < maxAllowedCeiling) {
                                    val newCeiling = config.incrementCeilingByOne(minOvr)
                                    currentMaxOvr = newCeiling
                                    refreshUiFromConfig()
                                    updateStatus("⚠️ Chợ hết phôi OVR $targetOvr sau $maxAttemptsThisOvr lần. Tự động nâng trần OVR phôi lên $newCeiling (cho cả kho & chợ)...")

                                    // Kiểm tra kho phôi với mức trần mới trước khi mua trên chợ
                                    if (performHumanTap(PointF(0.180f * screenW, 0.405f * screenH))) {
                                        delay(1000L)
                                        val ownedShot = requireScreen(UpgradeScreen.OWNED_FODDER)
                                        if (ownedShot != null) {
                                            val stillNeeded = neededFodderBatch(ownedShot)
                                            if (stillNeeded > 0) {
                                                selectSafeFodderInOwnedTab(screenW, screenH, stillNeeded, minOvr, currentMaxOvr, 8)
                                                val afterCheck = requireScreen(UpgradeScreen.OWNED_FODDER)
                                                if (afterCheck != null && (fodderReady(afterCheck) || fodderScanner.countEmptyFodderSlots(afterCheck) == 0)) {
                                                    updateStatus("✅ Đã chọn đủ phôi từ kho sau khi nâng trần OVR lên $currentMaxOvr!")
                                                    return true
                                                }
                                            }
                                        }
                                        // Nếu kho vẫn chưa đủ phôi -> chuyển lại tab Mua số lượng lớn để tiếp tục mua OVR mới
                                        performHumanTap(PointF(0.792f * screenW, 0.405f * screenH))
                                        delay(1100L)
                                    }
                                } else {
                                    lastBuyFailure = "Dừng: Đã thử tìm mua phôi từ OVR $minOvr đến trần tối đa $currentMaxOvr nhưng chợ đều hết hàng giá ≤ ${FodderSafetyScanner.formatBpShort(desiredBp)}."
                                    updateStatus(lastBuyFailure!!)
                                }
                            }
                        }
                        break
                    }
                    if (resultScreen != UpgradeScreen.BUY_RESULT) continue
                    if (!fodderScanner.isGreenButtonAt(result, 0.500f, 0.886f)) return false
                    if (!performHumanTap(PointF(0.500f * screenW, 0.886f * screenH))) return false
                    delay(1200L)

                    var settledScreen: UpgradeScreen = UpgradeScreen.UNKNOWN
                    for (closeWait in 1..4) {
                        val after = takeScreenBitmapSafely() ?: continue
                        settledScreen = fodderScanner.detectScreen(after)
                        if (settledScreen == UpgradeScreen.OWNED_FODDER || settledScreen == UpgradeScreen.BULK_BUY) {
                            break
                        }
                        if (settledScreen == UpgradeScreen.BUY_RESULT) {
                            performHumanTap(PointF(0.500f * screenW, 0.886f * screenH))
                        }
                        delay(800L)
                    }

                    if (settledScreen == UpgradeScreen.BULK_BUY) {
                        updateStatus("↩️ Trở lại Tab 1: Cầu thủ sở hữu...")
                        if (!performHumanTap(PointF(0.180f * screenW, 0.405f * screenH))) return false
                        delay(1200L)
                    }
                    if (requireScreen(UpgradeScreen.OWNED_FODDER) == null) return false
                    boughtThisOvr = true
                    break
                }
                if (boughtThisOvr) return true
                if (purchaseFailed && attempt >= maxAttemptsThisOvr) {
                    break
                }
            }
            if (lastBuyFailure != null) {
                return false
            }
            targetOvr++
        }
        return false
    }

    private suspend fun inputNumberIntoGameField(
        fieldTapPt: PointF,
        textToEnter: String,
        screenW: Int,
        screenH: Int
    ): Boolean {
        if (!performHumanTap(fieldTapPt)) return false
        delay(800L)

        for (waitAttempt in 1..4) {
            if (!isGameForeground()) return false
            val roots = mutableListOf<AccessibilityNodeInfo>()
            runCatching {
                rootInActiveWindow?.let { roots.add(it) }
                windows?.forEach { win ->
                    win.root?.let { r -> if (!roots.contains(r)) roots.add(r) }
                }
            }

            var editNode: AccessibilityNodeInfo? = null
            var okBtnNode: AccessibilityNodeInfo? = null
            for (root in roots) {
                if (editNode == null) editNode = findNodeByClass(root, "android.widget.EditText")
                if (okBtnNode == null) okBtnNode = findButtonWithText(root, "OK")
            }

            if (editNode != null) {
                val args = Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        textToEnter
                    )
                }
                val setOk = editNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                delay(280L)

                val clickedOk = okBtnNode?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                if (!clickedOk) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    delay(350L)
                    performHumanTap(PointF(0.872f * screenW, 0.551f * screenH))
                } else {
                    delay(250L)
                    val stillOpen = runCatching {
                        rootInActiveWindow?.let { findNodeByClass(it, "android.widget.EditText") != null } ?: false
                    }.getOrDefault(false)
                    if (stillOpen) {
                        performGlobalAction(GLOBAL_ACTION_BACK)
                        delay(250L)
                        performHumanTap(PointF(0.872f * screenW, 0.551f * screenH))
                    }
                }
                delay(800L)
                return setOk
            }
            delay(300L)
        }

        performHumanTap(PointF(0.872f * screenW, 0.551f * screenH))
        delay(800L)
        return false
    }

    private fun findNodeByClass(node: AccessibilityNodeInfo?, targetClass: String): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.className?.toString() == targetClass) return node
        for (i in 0 until node.childCount) {
            val found = findNodeByClass(node.getChild(i), targetClass)
            if (found != null) return found
        }
        return null
    }

    private fun findButtonWithText(node: AccessibilityNodeInfo?, targetText: String): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.className?.toString() == "android.widget.Button" &&
            node.text?.toString()?.equals(targetText, ignoreCase = true) == true
        ) {
            return node
        }
        for (i in 0 until node.childCount) {
            val found = findButtonWithText(node.getChild(i), targetText)
            if (found != null) return found
        }
        return null
    }

    // --- Điều khiển trạng thái & Thao tác hệ thống ---

    fun stopAutoUpgrade(reason: String) {
        manualJob?.cancel()
        isRunning = false
        autoJob?.cancel()
        autoJob = null
        if (::controlOverlay.isInitialized) {
            controlOverlay.setRunningState(false)
        }
        updateStatus(reason)
    }

    fun refreshUiFromConfig() {
        if (::controlOverlay.isInitialized) {
            controlOverlay.refreshFromConfig()
        }
    }

    private fun updateStatus(msg: String) {
        android.util.Log.i("FCO_STATUS", msg)
        if (::controlOverlay.isInitialized) {
            controlOverlay.updateStatus(msg)
        }
    }

    private suspend fun takeScreenBitmapSafely(): Bitmap? {
        calibrationOverlay.setTemporarilyHidden(true)
        controlOverlay.setTemporarilyHidden(true)
        try {
            delay(160L)
            repeat(2) {
                val bitmap = captureOnce()
                if (bitmap != null) return bitmap
                delay(650L)
            }
            return null
        } finally {
            controlOverlay.setTemporarilyHidden(false)
            calibrationOverlay.setTemporarilyHidden(false)
        }
    }

    private suspend fun captureOnce(): Bitmap? = suspendCancellableCoroutine { cont ->
        val executor: Executor = Executor { command -> command.run() }
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            executor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshotResult: ScreenshotResult) {
                    val hwBuffer = screenshotResult.hardwareBuffer
                    val colorSpace = screenshotResult.colorSpace
                    val hwBitmap = Bitmap.wrapHardwareBuffer(hwBuffer, colorSpace)
                    val softCopy = hwBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                    hwBitmap?.recycle()
                    hwBuffer.close()
                    if (cont.isActive) cont.resume(softCopy)
                }

                override fun onFailure(errorCode: Int) {
                    if (cont.isActive) cont.resume(null)
                }
            }
        )
    }

    private suspend fun performHumanTap(pt: PointF): Boolean = suspendCancellableCoroutine { cont ->
        if (!isGameForeground()) {
            cont.resume(false)
            return@suspendCancellableCoroutine
        }
        val (screenW, screenH) = getScreenSize()
        val jitterX = Random.nextInt(-4, 5)
        val jitterY = Random.nextInt(-4, 5)
        val finalX = (pt.x + jitterX).coerceIn(5f, (screenW - 5).toFloat())
        val finalY = (pt.y + jitterY).coerceIn(5f, (screenH - 5).toFloat())
        val duration = Random.nextLong(50L, 90L)

        val path = Path().apply { moveTo(finalX, finalY) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, duration))
            .build()

        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (cont.isActive) cont.resume(false)
                }
            },
            null
        )
        if (!dispatched && cont.isActive) {
            cont.resume(false)
        }
    }

    private suspend fun checkAndUnlockGameBoosterIfNeeded(screenW: Int, screenH: Int) {
        val shot = takeScreenBitmapSafely() ?: return
        val text = fodderScanner.readScreenText(shot).lowercase()
        if ("keo bieu tuong" in text || "mo khoa" in text || "khoa de mo" in text) {
            android.util.Log.i("FCO_BUY", "Game Booster touch protection detected -> Swiping to unlock...")
            val path = Path().apply {
                moveTo(0.50f * screenW, 0.50f * screenH)
                lineTo(0.85f * screenW, 0.50f * screenH)
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, 250L))
                .build()
            suspendCancellableCoroutine<Unit> { cont ->
                dispatchGesture(gesture, object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) { cont.resume(Unit) }
                    override fun onCancelled(gestureDescription: GestureDescription?) { cont.resume(Unit) }
                }, null)
            }
            delay(500L)
        }
    }

    private suspend fun performFodderListScrollDown(screenW: Int, screenH: Int): Boolean =
        suspendCancellableCoroutine { cont ->
            if (!isGameForeground()) {
                cont.resume(false)
                return@suspendCancellableCoroutine
            }
            val x = 0.50f * screenW
            val startY = 0.78f * screenH
            val endY = 0.55f * screenH
            val path = Path().apply {
                moveTo(x, startY)
                lineTo(x, endY)
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, 380L))
                .build()

            val dispatched = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                null
            )
            if (!dispatched && cont.isActive) {
                cont.resume(false)
            }
        }

    private suspend fun performFodderListFastScrollDown(screenW: Int, screenH: Int): Boolean =
        suspendCancellableCoroutine { cont ->
            if (!isGameForeground()) {
                cont.resume(false)
                return@suspendCancellableCoroutine
            }
            val x = 0.50f * screenW
            val startY = 0.85f * screenH
            val endY = 0.48f * screenH
            val path = Path().apply {
                moveTo(x, startY)
                lineTo(x, endY)
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, 260L))
                .build()

            val dispatched = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                null
            )
            if (!dispatched && cont.isActive) {
                cont.resume(false)
            }
        }

    private suspend fun performFodderListScrollUp(screenW: Int, screenH: Int): Boolean =
        suspendCancellableCoroutine { cont ->
            if (!isGameForeground()) {
                cont.resume(false)
                return@suspendCancellableCoroutine
            }
            val x = 0.50f * screenW
            val startY = 0.55f * screenH
            val endY = 0.78f * screenH
            val path = Path().apply {
                moveTo(x, startY)
                lineTo(x, endY)
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, 380L))
                .build()

            val dispatched = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                null
            )
            if (!dispatched && cont.isActive) {
                cont.resume(false)
            }
        }

    private suspend fun performFodderListFastScrollUp(screenW: Int, screenH: Int): Boolean =
        suspendCancellableCoroutine { cont ->
            if (!isGameForeground()) {
                cont.resume(false)
                return@suspendCancellableCoroutine
            }
            val x = 0.50f * screenW
            val startY = 0.48f * screenH
            val endY = 0.85f * screenH
            val path = Path().apply {
                moveTo(x, startY)
                lineTo(x, endY)
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, 260L))
                .build()

            val dispatched = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                null
            )
            if (!dispatched && cont.isActive) {
                cont.resume(false)
            }
        }

    private fun randomJitterDelay(baseMs: Long): Long {
        val delta = Random.nextLong(-80L, 120L)
        return (baseMs + delta).coerceAtLeast(180L)
    }

    private fun notifyGoalOrAlert(isGoal: Boolean) {
        serviceScope.launch(Dispatchers.Default) {
            runCatching {
                val toneGen = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 100)
                val tone = if (isGoal) ToneGenerator.TONE_PROP_PROMPT else ToneGenerator.TONE_SUP_ERROR
                toneGen.startTone(tone, 600)
                delay(650L)
                toneGen.release()
            }
        }
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            vibrator.vibrate(VibrationEffect.createOneShot(500L, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    private fun getScreenSize(): Pair<Int, Int> {
        val bounds = windowManager.currentWindowMetrics.bounds
        return Pair(bounds.width().coerceAtLeast(100), bounds.height().coerceAtLeast(100))
    }

    fun hideOverlay() {
        stopAutoUpgrade("Đã tắt menu nổi")
        if (::controlOverlay.isInitialized) {
            controlOverlay.hideByUser()
        }
    }

    fun showOverlay() {
        if (::controlOverlay.isInitialized) {
            controlOverlay.showByUser()
        }
    }

    fun isOverlayVisible(): Boolean {
        return ::controlOverlay.isInitialized && controlOverlay.isVisible()
    }

    companion object {
        private const val GAME_PACKAGE = "com.garena.game.fo4mvn"
        var instance: AutoUpgradeService? = null
            private set
    }
}