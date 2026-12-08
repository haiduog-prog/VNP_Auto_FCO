package com.fco.autoupgrader

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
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
import kotlinx.coroutines.asExecutor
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
    private var sessionMaxFodderOvr: Int = 0
    private var sessionEffectiveMaxBp: Long = 0L
    private val sessionLastMatchedBpByOvr = mutableMapOf<Int, Long>()
    private val sessionKnownEmptyInventoryOvrs = mutableSetOf<Int>()
    private var lastBuyFailure: String? = null
    private lateinit var costTracker: UpgradeCostTracker
    private var cachedBpProtectionCostBp: Long? = null
    private var cachedBpProtectionLevel: Int? = null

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
                "test_bulk_filter" -> serviceScope.launch {
                    val shot = takeScreenBitmapSafely()
                    if (shot == null) { android.util.Log.w("FCO_BUY", "test_bulk_filter: không chụp được màn hình"); return@launch }
                    val lvl = config.maxFodderCardLevel
                    val raw = fodderScanner.readBulkBuyMaxLevelRaw(shot)
                    val ok = fodderScanner.isBulkBuyLevelRange(shot, lvl)
                    android.util.Log.i("FCO_BUY", "test_bulk_filter: maxCfg=$lvl rawMax='${raw.trim()}' ok=$ok")
                }
                "set_fodder_level" -> {
                    config.maxFodderCardLevel = (intent.getStringExtra("val") ?: "").toIntOrNull()?.coerceIn(1, 13) ?: config.maxFodderCardLevel
                    refreshUiFromConfig()
                }
                "test_bp" -> serviceScope.launch {
                    val (w, h) = getScreenSize()
                    ensureBpProtectionEnabled(w, h)
                }
                "hide", "close" -> hideOverlay()
                "show" -> showOverlay()
                "set_ceiling" -> {
                    val input = intent.getStringExtra("val") ?: ""
                    sessionMaxFodderOvr = 0
                    config.setCeilingFromInput(input, lastDetectedCardOvr)
                    refreshUiFromConfig()
                }
                "reset_stats" -> resetCostTracker()
            }
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        config = UpgradeConfig(this)
        config.seedDefaultTemplatesIfMissing()
        costTracker = UpgradeCostTracker(store = SharedPrefsCostTrackerStore(this))
        detector = CardLevelDetector(config)
        fodderScanner = FodderSafetyScanner(this)
        calibrationOverlay = TargetCalibrationOverlay(this, windowManager, config)
        controlOverlay = FloatingControlOverlay(
            context = this,
            windowManager = windowManager,
            config = config,
            getScreenSize = ::getScreenSize,
            getLastDetectedOvr = { lastDetectedCardOvr },
            getSessionMaxOvr = { sessionMaxFodderOvr },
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

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // Game xoay ngang/dọc: tính lại rộng + vị trí popup nổi để không tràn khỏi màn hình.
        if (::controlOverlay.isInitialized) controlOverlay.onScreenChanged()
    }

    override fun onInterrupt() {
        stopAutoUpgrade("Đã tạm dừng dịch vụ")
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(cmdReceiver) }
        stopAutoUpgrade("Dịch vụ đóng")
        if (::detector.isInitialized) detector.close()
        if (::fodderScanner.isInitialized) fodderScanner.close()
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

    override fun onUserUpdatedCeiling() {
        sessionMaxFodderOvr = 0
    }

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
    }.getOrDefault(false) // Không kiểm tra được thì coi như không ở game: không bấm mù vào app khác.

    private suspend fun requireScreen(expected: UpgradeScreen): Bitmap? {
        if (!isGameForeground()) {
            android.util.Log.i("FCO_BUY", "Không ở game khi chờ $expected")
            return null
        }
        val (w, h) = getScreenSize()
        repeat(3) {
            var shot = takeScreenBitmapSafely() ?: return null
            if (checkAndUnlockGameBoosterIfNeeded(w, h, shot)) {
                shot = takeScreenBitmapSafely() ?: return null
            }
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
                val bp100Str = if (config.isBpProtectionRequiredFor(res.level)) {
                    if (fodderScanner.isBpProtection100PercentActive(shot)) " | 🛡️ BP 100%" else " | ⚠️ BP chưa 100%"
                } else ""
                updateStatus(
                    "✅ Thẻ +${res.level} | OVR ${detectedOvr ?: "chưa rõ"}$bp100Str | $gaugeStr\n" +
                            "🛡️ Phôi OVR $minO..$maxO${if (config.isFodderLevelLimited()) " & Thẻ <= +${config.maxFodderCardLevel}" else ""} & Giá <= $bpLim"
                )
            } else {
                val (minO, maxO) = config.getMinMaxOvrForTarget(lastDetectedCardOvr)
                val report = fodderScanner.scanVisibleFodderRows(
                    fullScreenBitmap = shot,
                    minAllowedOvr = minO,
                    maxAllowedOvr = maxO,
                    maxBpAllowed = config.maxFodderBp,
                    maxCardLevel = config.maxFodderCardLevel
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
                    if (!performHumanTap(config.getCloseSheetPoint(w, h))) return@launch
                    delay(1100L)
                }
                val shot = requireScreen(UpgradeScreen.MAIN) ?: run {
                    updateStatus("Không mua: Cần ở màn nâng cấp chính.")
                    return@launch
                }
                if (fodderReady(shot) || fodderScanner.countEmptyFodderSlots(shot) == 0) {
                    updateStatus("Không mua thêm: Thanh đã đạt 5 vạch hoặc hết slot.")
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
    private suspend fun ensureBpProtectionEnabled(w: Int, h: Int, cardLevel: Int? = null): Boolean {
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
            android.util.Log.i("FCO_BP", "Thử mở popup BP bằng nút dưới trái (${openBtn.x.roundToInt()}, ${openBtn.y.roundToInt()})...")
            performHumanTap(openBtn)
            delay(700L)
            currentShot = takeScreenBitmapSafely() ?: return false
            if (!fodderScanner.isBpPopupOpen(currentShot)) {
                // Fallback: chạm vào dòng text bảo vệ BP ở giữa (0.650, 0.522)
                val rowBtn = PointF(0.650f * w, 0.522f * h)
                android.util.Log.i("FCO_BP", "Popup chưa mở -> thử fallback dòng text (${rowBtn.x.roundToInt()}, ${rowBtn.y.roundToInt()})...")
                performHumanTap(rowBtn)
                delay(700L)
                currentShot = takeScreenBitmapSafely() ?: return false
            }
        }

        if (!fodderScanner.isBpPopupOpen(currentShot)) {
            val screenDump = fodderScanner.readScreenText(currentShot).replace("\n", " | ")
            android.util.Log.w("FCO_BP", "Không thể mở popup cài đặt bảo vệ BP! Text màn hình hiện tại: $screenDump")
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

        if (popupShot != null) {
            val detectedBpCost = fodderScanner.scanBpProtectionPopupCost(popupShot)
            if (detectedBpCost != null && detectedBpCost > 0L) {
                cachedBpProtectionCostBp = detectedBpCost
                cachedBpProtectionLevel = cardLevel
                android.util.Log.i("FCO_COST", "Lưu chi phí bảo vệ BP cho cấp +$cardLevel: $detectedBpCost BP")
            }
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

    /**
     * Đọc nhanh chi phí BP bảo vệ cho cấp thẻ hiện tại nếu chưa có trong cache
     * (chỉ mở popup 1 lần duy nhất cho mỗi cấp thẻ rồi đóng ra ngoài, không làm thay đổi cài đặt).
     */
    private suspend fun peekBpProtectionCostIfNeeded(w: Int, h: Int, cardLevel: Int): Long {
        val cached = cachedBpProtectionCostBp
        if (cached != null && cachedBpProtectionLevel == cardLevel) {
            return cached
        }

        val openBtn = PointF(0.274f * w, 0.824f * h)
        if (!performHumanTap(openBtn)) return 0L
        delay(650L)
        var popupShot = takeScreenBitmapSafely()
        if (popupShot == null || !fodderScanner.isBpPopupOpen(popupShot)) {
            val rowBtn = PointF(0.650f * w, 0.522f * h)
            performHumanTap(rowBtn)
            delay(650L)
            popupShot = takeScreenBitmapSafely()
        }

        var cost = 0L
        if (popupShot != null && fodderScanner.isBpPopupOpen(popupShot)) {
            val scanned = fodderScanner.scanBpProtectionPopupCost(popupShot)
            if (scanned != null && scanned > 0L) {
                cost = scanned
                cachedBpProtectionCostBp = scanned
                cachedBpProtectionLevel = cardLevel
                android.util.Log.i("FCO_COST", "Đọc nhanh chi phí bảo vệ BP cấp +$cardLevel: $scanned BP")
            }
            // Đóng popup an toàn bằng cách chạm ra ngoài, không bấm Áp dụng
            performHumanTap(PointF(0.500f * w, 0.300f * h))
            delay(500L)
        }
        return cost
    }

    // --- Luồng Auto Nâng Cấp Chính ---

    private fun startAutoUpgrade() {
        if (isRunning || manualJob?.isActive == true) return
        calibrationOverlay.hide()
        isRunning = true
        lastDetectedCardOvr = 0
        sessionMaxFodderOvr = 0
        sessionEffectiveMaxBp = 0L
        sessionLastMatchedBpByOvr.clear()
        sessionKnownEmptyInventoryOvrs.clear()
        cachedBpProtectionCostBp = null
        cachedBpProtectionLevel = null
        android.util.Log.i("FCO_COST", "Bắt đầu/tiếp tục phiên auto | ${costTracker.getStatusLog()}")
        controlOverlay.setRunningState(true)

        autoJob = serviceScope.launch {
            try {
                var unknownStreak = 0
                var attempts = 0
                var lastNotifiedSuccessAttempt = -1
                var lastRecordedOutcomeAttempt = -1
                var lastAttemptBpProtectionCost = 0L
                var lastAttemptCardLevel: Int? = null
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
                    if (checkAndUnlockGameBoosterIfNeeded(w, h, shot)) {
                        unknownStreak = 0
                        continue
                    }
                    val screen = fodderScanner.detectScreen(shot)
                    when (screen) {
                        UpgradeScreen.FAILURE -> {
                            unknownStreak = 0
                            if (attempts > 0 && lastRecordedOutcomeAttempt != attempts) {
                                lastRecordedOutcomeAttempt = attempts
                                val failureReport = costTracker.recordUpgradeFailure(lastAttemptBpProtectionCost)
                                if (failureReport != null) {
                                    notifyTelegramFailureCostReport(
                                        currentLevel = lastAttemptCardLevel,
                                        ovr = lastDetectedCardOvr.takeIf { it >= 50 },
                                        costReport = failureReport
                                    )
                                }
                            }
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
                            val reachedTarget = result.level != null && result.level >= config.targetLevel
                            val costReport = if (attempts > 0 && lastRecordedOutcomeAttempt != attempts) {
                                lastRecordedOutcomeAttempt = attempts
                                cachedBpProtectionCostBp = null
                                cachedBpProtectionLevel = null
                                costTracker.recordUpgradeSuccess(lastAttemptBpProtectionCost)
                            } else null
                            if (lastNotifiedSuccessAttempt != attempts) {
                                lastNotifiedSuccessAttempt = attempts
                                notifyTelegramUpgradeSuccess(
                                    fromLevel = result.level?.let { (it - 1).coerceAtLeast(1) },
                                    toLevel = result.level,
                                    ovr = lastDetectedCardOvr.takeIf { it >= 50 },
                                    attempts = attempts,
                                    reachedTarget = reachedTarget,
                                    costReport = costReport
                                )
                            }
                            if (reachedTarget) {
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
                            unknownStreak = 0
                            updateStatus("Đóng thông báo chiêu mộ thành công...")
                            performHumanTap(PointF(w * 0.500f, h * 0.886f))
                            delay(1200L)
                            continue
                        }
                        UpgradeScreen.BUY_CONFIRM -> {
                            unknownStreak = 0
                            updateStatus("Xác nhận mua số lượng lớn...")
                            performHumanTap(PointF(w * 0.736f, h * 0.726f))
                            delay(1000L)
                            continue
                        }
                        UpgradeScreen.BUY_UNAVAILABLE -> {
                            unknownStreak = 0
                            performHumanTap(PointF(w * 0.500f, h * 0.625f))
                            delay(800L)
                            continue
                        }
                        UpgradeScreen.BP_NOTICE -> {
                            unknownStreak = 0
                            cachedBpProtectionCostBp = null
                            cachedBpProtectionLevel = null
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
                            performHumanTap(config.getCloseSheetPoint(w, h))
                            delay(1000L)
                            continue
                        }
                        UpgradeScreen.MAIN -> Unit
                        else -> {
                            if (unknownStreak == 0) {
                                checkAndUnlockGameBoosterIfNeeded(w, h)
                            }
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
                    if (lastDetectedCardOvr != ovr) {
                        sessionMaxFodderOvr = 0
                        sessionEffectiveMaxBp = 0L
                    }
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
                    repeat(3) {
                        val prepared = takeScreenBitmapSafely() ?: return@repeat
                        when (fodderScanner.detectScreen(prepared)) {
                            UpgradeScreen.OWNED_FODDER -> {
                                if (!performHumanTap(config.getBottomActionButtonPoint(w, h))) return@repeat
                                delay(1100L)
                            }
                            UpgradeScreen.BULK_BUY -> {
                                if (!performHumanTap(config.getCloseSheetPoint(w, h))) return@repeat
                                delay(1000L)
                            }
                            UpgradeScreen.MAIN -> return@repeat
                            else -> delay(500L)
                        }
                    }
                    val finalShot = requireScreen(UpgradeScreen.MAIN)
                    if (finalShot == null) {
                        stopAutoUpgrade("Dừng: Không xác minh được màn trước nâng cấp.")
                        break
                    }
                    val finalLevel = detectCurrentCardLevelSmart(finalShot, w, h, roi)
                    val finalOvr = fodderScanner.detectCurrentCardOvr(finalShot)
                    android.util.Log.i("FCO_STATUS", "Xác minh trước nâng: finalLevel=${finalLevel.level}(conf=${finalLevel.confidence}, m=${finalLevel.method}), finalOvr=$finalOvr (gốc: lvl=${level.level}, ovr=$ovr)")
                    val gaugeOk = fodderReady(finalShot)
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

                    // Kiểm tra an toàn bảo vệ cấp độ bằng BP cho thẻ >= mốc bảo vệ đã chọn (mặc định +5)
                    val currentCardLevel = finalLevel.level
                    val bpProtectionRequired = config.isBpProtectionRequiredFor(currentCardLevel)
                    if (bpProtectionRequired) {
                        val isProtected = fodderScanner.isBpProtection100PercentActive(finalShot) ||
                            ensureBpProtectionEnabled(w, h, currentCardLevel)
                        if (!isProtected) {
                            stopAutoUpgrade("Dừng: Bảo vệ BP chưa đạt 100% cho thẻ +$currentCardLevel. Dừng lại để bảo vệ thẻ an toàn!")
                            break
                        }
                    }

                    val bpProtectionActiveForAttempt = bpProtectionRequired ||
                        fodderScanner.isBpProtectionShieldVisible(finalShot)
                    lastAttemptBpProtectionCost = if (bpProtectionActiveForAttempt) {
                        peekBpProtectionCostIfNeeded(w, h, currentCardLevel)
                    } else {
                        0L
                    }
                    lastAttemptCardLevel = currentCardLevel

                    val attemptDisplayNum = costTracker.nextAttemptNumber()
                    ++attempts
                    updateStatus("🔨 Nâng cấp lần $attemptDisplayNum: thẻ +${level.level}, OVR $ovr")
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
                    var hitBpNotice = false
                    for (poll in 1..15) {
                        if (!isGameForeground() || !isRunning) break
                        val next = takeScreenBitmapSafely()
                        val sc = next?.let { fodderScanner.detectScreen(it) } ?: UpgradeScreen.UNKNOWN
                        if (sc == UpgradeScreen.SUCCESS || sc == UpgradeScreen.FAILURE) {
                            outcomeScreen = sc
                            break
                        }
                        if (sc == UpgradeScreen.UPGRADE_CONFIRM) {
                            android.util.Log.i("FCO_STATUS", "Thấy popup UPGRADE_CONFIRM trong lúc chờ kết quả -> bấm xác nhận...")
                            performHumanTap(config.getPopupConfirmPoint(w, h))
                            delay(1000L)
                            continue
                        }
                        if (sc == UpgradeScreen.BP_NOTICE) {
                            hitBpNotice = true
                            cachedBpProtectionCostBp = null
                            cachedBpProtectionLevel = null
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
                        // Sau 2-3s nếu vẫn trong hiệu ứng, chạm nhẹ giữa màn hình để skip animation.
                        // Chỉ chạm khi màn hình không có nút/hộp thoại nào (UNKNOWN còn gồm popup lạ có "Xác nhận").
                        if (poll in 3..6 && sc == UpgradeScreen.UNKNOWN && next != null &&
                            !fodderScanner.isInteractiveScreen(next)
                        ) {
                            performHumanTap(PointF(w * 0.50f, h * 0.50f))
                        }
                        updateStatus("⏳ Chờ kết quả nâng cấp (${poll}s)...")
                        delay(800L)
                    }

                    when (outcomeScreen) {
                        UpgradeScreen.FAILURE -> {
                            if (lastRecordedOutcomeAttempt != attempts) {
                                lastRecordedOutcomeAttempt = attempts
                                val failureReport = costTracker.recordUpgradeFailure(lastAttemptBpProtectionCost)
                                android.util.Log.i("FCO_COST", "Ghi nhận thất bại (+${level.level}) | ${costTracker.getStatusLog()}")
                                if (failureReport != null) {
                                    notifyTelegramFailureCostReport(
                                        currentLevel = level.level,
                                        ovr = ovr,
                                        costReport = failureReport
                                    )
                                }
                            }
                            updateStatus("💥 Nâng cấp thất bại! Đang chạm để tiếp tục...")
                            performHumanTap(PointF(w * 0.50f, h * 0.90f))
                            delay(1200L)
                        }
                        UpgradeScreen.SUCCESS -> {
                            val nextShot = takeScreenBitmapSafely()
                            val resLvl = nextShot?.let { detectResultLevel(it).level } ?: (level.level + 1)
                            val reachedTarget = resLvl >= config.targetLevel
                            val costReport = if (lastRecordedOutcomeAttempt != attempts) {
                                lastRecordedOutcomeAttempt = attempts
                                cachedBpProtectionCostBp = null
                                cachedBpProtectionLevel = null
                                costTracker.recordUpgradeSuccess(lastAttemptBpProtectionCost)
                            } else null
                            if (lastNotifiedSuccessAttempt != attempts) {
                                lastNotifiedSuccessAttempt = attempts
                                notifyTelegramUpgradeSuccess(
                                    fromLevel = level.level,
                                    toLevel = resLvl,
                                    ovr = ovr,
                                    attempts = attempts,
                                    reachedTarget = reachedTarget,
                                    costReport = costReport
                                )
                            }
                            if (reachedTarget) {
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
                            val curDetection = currentShot?.let { detectCurrentCardLevelSmart(it, w, h, roi) }
                            val curLvl = curDetection?.level?.takeIf { curDetection.confidence >= 0.90f }
                            if (curLvl == null) {
                                // Không đọc chắc cấp sau khi đập: không đoán thành công/thất bại để khỏi ghi sai
                                // chi phí và báo Telegram sai. Vòng lặp chính sẽ đọc lại cấp thẻ.
                                android.util.Log.w("FCO_COST", "Không đọc chắc cấp sau lần nâng $attempts -> bỏ qua ghi nhận kết quả")
                                if (lastRecordedOutcomeAttempt != attempts) {
                                    // Vẫn ghi chi phí bảo vệ BP đã trả cho lần đập này (chỉ cộng tổng số lần đập).
                                    costTracker.recordUnknownOutcome(lastAttemptBpProtectionCost)
                                }
                                lastRecordedOutcomeAttempt = attempts
                                updateStatus("Chưa đọc chắc cấp thẻ sau khi nâng. Đọc lại...")
                                delay(config.postUpgradeWaitMs)
                                continue
                            }
                            val reachedTarget = curLvl >= config.targetLevel
                            if (curLvl > level.level) {
                                val costReport = if (lastRecordedOutcomeAttempt != attempts) {
                                    lastRecordedOutcomeAttempt = attempts
                                    cachedBpProtectionCostBp = null
                                    cachedBpProtectionLevel = null
                                    costTracker.recordUpgradeSuccess(lastAttemptBpProtectionCost)
                                } else null
                                if (lastNotifiedSuccessAttempt != attempts) {
                                    lastNotifiedSuccessAttempt = attempts
                                    notifyTelegramUpgradeSuccess(
                                        fromLevel = level.level,
                                        toLevel = curLvl,
                                        ovr = ovr,
                                        attempts = attempts,
                                        reachedTarget = reachedTarget,
                                        costReport = costReport
                                    )
                                }
                            } else if (!hitBpNotice && lastRecordedOutcomeAttempt != attempts) {
                                lastRecordedOutcomeAttempt = attempts
                                val failureReport = costTracker.recordUpgradeFailure(lastAttemptBpProtectionCost)
                                if (failureReport != null) {
                                    notifyTelegramFailureCostReport(
                                        currentLevel = curLvl,
                                        ovr = ovr,
                                        costReport = failureReport
                                    )
                                }
                            }
                            if (reachedTarget) {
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
                            // Thử chạm thoát xem có đang ở màn kết quả mà OCR bỏ sót không.
                            // Không chạm nếu đang có hộp thoại/nút lạ trên màn hình.
                            val unknownShot = takeScreenBitmapSafely()
                            if (unknownShot == null || fodderScanner.isInteractiveScreen(unknownShot)) {
                                stopAutoUpgrade("Dừng: Màn hình sau nâng cấp có hộp thoại lạ. Không bấm đoán.")
                                break
                            }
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
        if (config.requireFullGauge) {
            fodderScanner.isUpgradeGaugeFullGreen(shot) || fodderScanner.countFilledGaugeBars(shot) >= 5
        } else {
            fodderScanner.countSlottedFodders(shot) >= config.fodderCountPerUpgrade
        }

    private fun neededFodderBatch(shot: Bitmap): Int = FodderBatchPlanner.needed(
        config.requireFullGauge,
        fodderScanner.countFilledGaugeBars(shot),
        fodderScanner.countSlottedFodders(shot),
        config.fodderCountPerUpgrade,
        fodderReady(shot)
    )

    private fun effectiveMaxFodderOvr(minOvr: Int, initialMaxOvr: Int): Int {
        return maxOf(config.getMaxFodderOvr(minOvr), initialMaxOvr, sessionMaxFodderOvr)
    }

    /** Trần tự mua trên chợ (không dùng cho chọn phôi trong kho): max(2x giá cài đặt, 20M), chặn cứng max(giá cài đặt, 50M). */
    private fun computeHardMaxBp(desiredBp: Long): Long = UpgradeConfig.computeHardMaxBp(desiredBp)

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

            val currentMaxOvr = effectiveMaxFodderOvr(minOvr, initialMaxOvr)
            var totalSelected = 0
            if (config.autoBuyMode == UpgradeConfig.AUTO_BUY_ALWAYS) {
                updateStatus("Mua luôn $needed phôi (OVR $minOvr..$currentMaxOvr, <= ${FodderSafetyScanner.formatBpShort(config.maxFodderBp)})...")
                if (!performBulkBuyFodder(w, h, needed, minOvr, currentMaxOvr)) return false
                if (requireScreen(UpgradeScreen.OWNED_FODDER) == null) return false
                val updatedMaxOvr = effectiveMaxFodderOvr(minOvr, currentMaxOvr)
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
                    val maxBeforeBuy = effectiveMaxFodderOvr(minOvr, currentMaxOvr)
                    updateStatus("Còn thiếu: Tự mua $stillNeeded phôi (OVR $minOvr..$maxBeforeBuy, <= ${FodderSafetyScanner.formatBpShort(config.maxFodderBp)})...")
                    if (!performBulkBuyFodder(w, h, stillNeeded, minOvr, maxBeforeBuy)) return false
                    delay(600L)
                    if (requireScreen(UpgradeScreen.OWNED_FODDER) == null) return false
                    val maxAfterBuy = effectiveMaxFodderOvr(minOvr, maxBeforeBuy)
                    val fromBuy = selectSafeFodderInOwnedTab(w, h, stillNeeded, minOvr, maxAfterBuy, 8)
                    totalSelected += fromBuy
                }
            }

            val afterShot = takeScreenBitmapSafely() ?: run {
                android.util.Log.w("FCO_FODDER", "fillFodderUntilReady dừng: không chụp được afterShot")
                return false
            }
            val afterScreen = fodderScanner.detectScreen(afterShot)
            val afterReady = fodderReady(afterShot)
            android.util.Log.i(
                "FCO_FODDER",
                "Sau lượt lắp/mua: screen=$afterScreen, ready=$afterReady, totalSelected=$totalSelected, before=$before, slotted=${fodderScanner.countSlottedFodders(afterShot)}, bars=${fodderScanner.countFilledGaugeBars(afterShot)}"
            )
            if (afterReady) return true
            val afterOwned = if (afterScreen == UpgradeScreen.OWNED_FODDER) afterShot else requireScreen(UpgradeScreen.OWNED_FODDER)
            if (afterOwned != null) {
                if (fodderReady(afterOwned)) return true
                val afterSlotted = fodderScanner.countSlottedFodders(afterOwned)
                if (totalSelected == 0 && afterSlotted <= before) {
                    android.util.Log.w("FCO_FODDER", "fillFodderUntilReady dừng: không thêm được phôi mới (totalSelected=$totalSelected, before=$before, afterSlotted=$afterSlotted)")
                    return false
                }
            } else {
                if (afterScreen == UpgradeScreen.MAIN && fodderReady(afterShot)) return true
                android.util.Log.w("FCO_FODDER", "fillFodderUntilReady dừng: không về được OWNED_FODDER (afterScreen=$afterScreen)")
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
                    if (!performHumanTap(config.getCloseSheetPoint(w, h))) return@launch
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
        var tapMissCount = 0
        var sortSwitchAttempts = 0
        val maxNavScrolls = 25
        var prevMinVis: Int? = null
        var prevMaxVis: Int? = null
        var consecutiveNoChangeCount = 0
        var usedFastScrollDown = false
        var verifiedTopBoundary = false
        var verifiedAscendingSort = false
        var justFastSkipped = false
        var prevFastSkipFingerprint: Long? = null
        var fastSkipNoChangeCount = 0
        var unstableListRetries = 0

        while (fodderWorkActive() && selectedCount < neededFodder && searchScrollAttempt <= maxSearchScrolls && navScrollAttempt <= maxNavScrolls) {
            // Tối ưu tốc độ: kiểm tra pixel nút xanh "Xác nhận" + bảng kho (< 0.5ms, không chạy OCR header)
            // Chỉ fallback sang requireScreen(OWNED_FODDER) khi không thấy bảng kho.
            var listShot = takeScreenBitmapSafely()?.takeIf { fodderScanner.isOwnedFodderSheetFast(it) }
                ?: (requireScreen(UpgradeScreen.OWNED_FODDER) ?: return selectedCount)
            if (fodderReady(listShot) || fodderScanner.countEmptyFodderSlots(listShot) == 0) return selectedCount

            // Tối ưu tốc độ: khi đã xác nhận danh sách đang xếp tăng dần OVR ▲ và toàn trang chỉ toàn vạch xám
            // (0 vạch xanh lá mini -> 100% thẻ trên trang đều < minAllowedOvr), lướt thẳng xuống KHÔNG cần chạy OCR!
            if (verifiedAscendingSort && !fodderScanner.hasAnyGreenFodderBarInList(listShot)) {
                val fp = fodderScanner.computeListStripFingerprint(listShot)
                if (fp == prevFastSkipFingerprint) {
                    fastSkipNoChangeCount++
                } else {
                    fastSkipNoChangeCount = 0
                }
                prevFastSkipFingerprint = fp
                if (fastSkipNoChangeCount < 2 && navScrollAttempt < maxNavScrolls) {
                    navScrollAttempt++
                    usedFastScrollDown = true
                    justFastSkipped = true
                    updateStatus("⚡ Lướt nhanh bỏ qua trang OVR thấp ($navScrollAttempt/$maxNavScrolls)...")
                    performFodderListFastScrollDown(screenW, screenH)
                    delay(randomJitterDelay(280L))
                    continue
                }
            }
            prevFastSkipFingerprint = null
            fastSkipNoChangeCount = 0

            // Nếu vừa dừng lướt nhanh fast-skip (vừa thấy vạch xanh xuất hiện), chờ thêm 260ms rồi chụp lại 1 frame
            // đứng yên tuyệt đối để tọa độ Y không bị xê dịch 80-90px khi bấm chọn thẻ đầu tiên.
            if (justFastSkipped) {
                justFastSkipped = false
                delay(260L)
                listShot = takeScreenBitmapSafely()?.takeIf { fodderScanner.isOwnedFodderSheetFast(it) }
                    ?: (requireScreen(UpgradeScreen.OWNED_FODDER) ?: return selectedCount)
                if (fodderReady(listShot) || fodderScanner.countEmptyFodderSlots(listShot) == 0) return selectedCount
            }

            // Kho: chỉ dùng giá cài đặt, hoặc mức giá phiên này đã thực sự phải mua trên chợ
            // (để lắp được phôi vừa mua). Không mở rộng tới trần tự mua.
            val inventoryMaxBp = maxOf(config.maxFodderBp, sessionEffectiveMaxBp)
            val scanReport = fodderScanner.scanVisibleFodderRows(
                fullScreenBitmap = listShot,
                minAllowedOvr = minAllowedOvr,
                maxAllowedOvr = maxAllowedOvr,
                maxBpAllowed = inventoryMaxBp,
                maxCardLevel = config.maxFodderCardLevel
            )
            if (scanReport.overPriceRejectedCount > 0) {
                // Chỉ ghi log để chẩn đoán việc mua lại lặp: có phôi trong kho nhưng giá vượt trần nên bị né.
                android.util.Log.w(
                    "FCO_FODDER",
                    "Kho: ${scanReport.overPriceRejectedCount} dòng bị loại vì giá > trần ${FodderSafetyScanner.formatBpShort(inventoryMaxBp)} (${scanReport.rejectedSummary})"
                )
            }
            if (!scanReport.isDescendingOrder) {
                verifiedAscendingSort = true
                // Ghi nhớ các OVR cao hơn đã nhìn thấy trọn vẹn trong kho nhưng không có thẻ hợp lệ (vd toàn 0 BP hoặc > trần),
                // giúp lúc mở rộng OVRMax không tốn 6 giây quay lại Tab 1 quét vô ích.
                val maxVisSeen = scanReport.maxVisibleOvr
                if (maxVisSeen != null) {
                    for (seenOvr in scanReport.seenOvrs) {
                        if (seenOvr > maxAllowedOvr && seenOvr < maxVisSeen) {
                            if (seenOvr in scanReport.validHigherOvrsSeen) {
                                sessionKnownEmptyInventoryOvrs.remove(seenOvr)
                            } else {
                                sessionKnownEmptyInventoryOvrs.add(seenOvr)
                            }
                        }
                    }
                }
            }

            // 1. Nếu có hàng phôi hợp lệ an toàn trên màn hình -> chọn hàng loạt (batch-select) trong 1 lượt quét
            if (scanReport.safeRows.isNotEmpty()) {
                // Tránh chạm nhầm hàng bị cắt sát mép trên (y < 0.502*h): cuộn nhẹ lên để căn rõ trước khi bấm
                val safeInBounds = scanReport.safeRows.filter { it.rowCenterY >= (0.502f * screenH).roundToInt() }
                if (safeInBounds.isEmpty()) {
                    updateStatus("🔼 Hàng phôi nằm sát mép trên -> Cuộn nhẹ lên để chọn chính xác...")
                    performFodderListScrollUp(screenW, screenH)
                    delay(randomJitterDelay(550L))
                    continue
                }
                val sortedRows = safeInBounds.sortedWith(compareBy({ it.ovr }, { it.priceBp }))
                val emptySlotsNow = fodderScanner.countEmptyFodderSlots(listShot)
                val maxBatchSize = minOf(neededFodder - selectedCount, emptySlotsNow).coerceAtLeast(1)
                val remainingBars = if (config.requireFullGauge) {
                    (5.0 - fodderScanner.measureFilledGaugeBars(listShot)).coerceAtLeast(0.1)
                } else {
                    maxBatchSize.toDouble()
                }

                // Chọn danh sách tối đa các hàng cần thiết trên màn hình hiện tại mà không lắp dư quá 5 vạch
                val batchToTap = mutableListOf<SafeFodderRow>()
                var estAddedBars = 0.0
                for (row in sortedRows) {
                    if (batchToTap.size >= maxBatchSize) break
                    if (batchToTap.isNotEmpty() && config.requireFullGauge && estAddedBars >= remainingBars - 0.08) break
                    batchToTap.add(row)
                    estAddedBars += FodderBatchPlanner.barsPerCardForDelta(row.ovr - minAllowedOvr)
                }

                if (batchToTap.isNotEmpty()) {
                    // Chống chạm lệch hàng: danh sách còn trượt theo quán tính sau khi cuộn thì toạ độ vừa quét đã cũ.
                    // Chụp lại sau khi quét OCR xong; nếu dải danh sách khác lúc quét thì chờ đứng yên rồi quét lại.
                    delay(randomJitterDelay(140L))
                    val stableShot = takeScreenBitmapSafely()?.takeIf { fodderScanner.isOwnedFodderSheetFast(it) }
                    val listIsStatic = stableShot != null &&
                        fodderScanner.computeListStripFingerprint(stableShot) == fodderScanner.computeListStripFingerprint(listShot)
                    if (!listIsStatic && unstableListRetries < 5) {
                        unstableListRetries++
                        android.util.Log.w("FCO_FODDER", "Danh sách còn trượt trước khi chạm ($unstableListRetries/5) -> chờ đứng yên và quét lại")
                        delay(randomJitterDelay(380L))
                        continue
                    }
                    unstableListRetries = 0
                    val beforeCount = fodderScanner.countSlottedFodders(listShot)
                    val previewSummary = batchToTap.joinToString(", ") { "OVR ${it.ovr} (${it.priceText})" }
                    updateStatus(
                        "🛡️ Chọn ${batchToTap.size} phôi ($selectedCount/$neededFodder): $previewSummary\n" +
                                scanReport.rejectedSummary
                    )
                    for ((idx, row) in batchToTap.withIndex()) {
                        if (!fodderWorkActive()) return selectedCount
                        if (!performHumanTap(row.checkboxPoint)) return selectedCount
                        delay(randomJitterDelay(if (idx < batchToTap.lastIndex) 280L else 420L))
                    }
                    val after = requireScreen(UpgradeScreen.OWNED_FODDER) ?: return selectedCount
                    val afterCount = fodderScanner.countSlottedFodders(after)
                    val addedSlots = (afterCount - beforeCount).coerceAtLeast(0)
                    val anyTicked = batchToTap.any { fodderScanner.isRowAlreadyTicked(after, screenW, it.rowCenterY) }
                    if (addedSlots == 0 && !anyTicked) {
                        tapMissCount++
                        android.util.Log.w(
                            "FCO_FODDER",
                            "Chạm batch ${batchToTap.size} phôi không tăng slot (before=$beforeCount, after=$afterCount, miss=$tapMissCount/3) -> đợi danh sách đứng yên và quét lại..."
                        )
                        if (tapMissCount >= 3) return selectedCount
                        delay(600L)
                        continue
                    }
                    if (addedSlots > 0 && !anyTicked) {
                        // Slot tăng nhưng không có dòng dự định nào được tick => đã chạm nhầm dòng khác (có thể sai cấp/OVR/giá).
                        val wanted = batchToTap.joinToString(", ") { "OVR ${it.ovr} (${it.priceText})" }
                        android.util.Log.e("FCO_FODDER", "Chọn lệch hàng: dự định [$wanted] nhưng không dòng nào được tick")
                        stopAutoUpgrade("Dừng: Chọn lệch hàng phôi (dự định $wanted). Kiểm tra lại phôi đã chọn trước khi chạy tiếp.")
                        return selectedCount
                    }
                    tapMissCount = 0
                    selectedCount += maxOf(addedSlots, 1)
                    if (fodderReady(after)) return selectedCount
                    continue
                }
            }

            if (selectedCount >= neededFodder) break

            // 2. Chuyển sang sắp xếp tăng dần OVR ▲ nếu đang là OVR ▼ (cho phép thử lại tới 3 lần nếu miss tap)
            if (scanReport.isDescendingOrder && sortSwitchAttempts < 3) {
                sortSwitchAttempts++
                updateStatus("🔄 Đang chuyển sắp xếp sang OVR ▲ để hiện phôi ($sortSwitchAttempts/3)...")
                val ovrSortPt = PointF(0.320f * screenW, 0.453f * screenH)
                performHumanTap(ovrSortPt)
                delay(520L)
                if (sortSwitchAttempts == 1) {
                    performHumanTap(ovrSortPt)
                    delay(850L)
                } else {
                    delay(750L)
                }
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

            // 3. Nếu danh sách đang ở OVR quá cao (> maxAllowedOvr) HOẶC mới mở kho mà đầu trang đã > minAllowedOvr
            // (vd vừa mua thẻ OVR 123/124 nhưng kho đang đứng ở 125..130 -> phải cuộn LÊN tìm từ minAllowedOvr trước!)
            if (minVis != null && (minVis > maxAllowedOvr || (searchScrollAttempt == 0 && minVis > minAllowedOvr))) {
                // Nếu đang cuộn xuống tìm kiếm trong vùng hợp lệ mà vừa vượt sang OVR > trần -> đã hết sạch phôi, thoát ngay tránh ping-pong lên-xuống
                if (searchScrollAttempt > 0) {
                    updateStatus("📦 Đã vượt qua dải OVR $minAllowedOvr..$maxAllowedOvr (hiện tại $minVis) -> Kho hết phôi.")
                    break
                }
                navScrollAttempt++
                if (navScrollAttempt <= maxNavScrolls) {
                    updateStatus("🔼 Danh sách đang ở OVR $minVis (cần từ $minAllowedOvr) -> Cuộn lên tìm phôi ($navScrollAttempt/$maxNavScrolls)...")
                    if (minVis - minAllowedOvr <= 2) {
                        performFodderListScrollUp(screenW, screenH)
                        delay(randomJitterDelay(320L))
                    } else {
                        performFodderListFastScrollUp(screenW, screenH)
                        delay(randomJitterDelay(350L))
                    }
                } else {
                    updateStatus("⚠️ Đã cuộn lên $maxNavScrolls lần mà chưa về OVR <= $minAllowedOvr.")
                    break
                }
                continue
            }

            // 4. Nếu danh sách đang ở OVR quá thấp (< minAllowedOvr) -> CUỘN NHANH XUỐNG DƯỚI (Fast-Forward)
            if (maxVis != null && maxVis < minAllowedOvr) {
                navScrollAttempt++
                if (navScrollAttempt <= maxNavScrolls) {
                    val gap = minAllowedOvr - maxVis
                    updateStatus("🔽 Đang ở OVR $maxVis (cần $minAllowedOvr..$maxAllowedOvr) -> Lướt nhanh xuống dưới ($navScrollAttempt/$maxNavScrolls)...")
                    when {
                        gap >= 8 -> {
                            // Cách xa (vd 72..115 -> 123): lướt 2 nhịp liên tiếp (dừng quán tính ở nhịp cuối)
                            usedFastScrollDown = true
                            performFodderListFastScrollDown(screenW, screenH)
                            delay(120L)
                            performFodderListFastScrollDown(screenW, screenH)
                            delay(randomJitterDelay(320L))
                        }
                        gap >= 4 -> {
                            usedFastScrollDown = true
                            performFodderListFastScrollDown(screenW, screenH)
                            delay(randomJitterDelay(320L))
                        }
                        else -> {
                            performFodderListScrollDown(screenW, screenH)
                            delay(randomJitterDelay(320L))
                        }
                    }
                } else {
                    updateStatus("⚠️ Đã lướt qua $maxNavScrolls trang mà chưa tới OVR $minAllowedOvr.")
                    break
                }
                continue
            }

            // 5. Nếu danh sách đã vượt hẳn qua dải OVR hợp lệ (đã thấy thẻ > maxAllowedOvr) mà không có thẻ nào
            if (!scanReport.isDescendingOrder && minVis != null && maxVis != null &&
                minVis <= minAllowedOvr && maxVis > maxAllowedOvr && scanReport.safeRows.isEmpty()
            ) {
                // Nếu vừa lướt nhanh xuống mà thấy ngay minVis == minAllowedOvr (chưa thấy thẻ < minAllowedOvr),
                // lùi nhẹ lên 1 nhịp để đảm bảo không bỏ sót thẻ minAllowedOvr bị khuất ngay trên mép trên!
                if (usedFastScrollDown && !verifiedTopBoundary && minVis == minAllowedOvr) {
                    verifiedTopBoundary = true
                    updateStatus("🔼 Kiểm tra lại mép trên dải OVR $minAllowedOvr để tránh bỏ sót phôi...")
                    performFodderListScrollUp(screenW, screenH)
                    delay(randomJitterDelay(600L))
                    continue
                }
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
        var actualEmptySlots = fodderScanner.countEmptyFodderSlots(firstShot).coerceIn(1, 5)
        var missingBarsForBuy: Double = if (config.requireFullGauge) {
            (5.0 - fodderScanner.measureFilledGaugeBars(firstShot)).coerceIn(0.1, 5.0)
        } else {
            buyCount.coerceIn(1, actualEmptySlots).toDouble()
        }
        // OVR tối đa khi mua (nếu có) là trần cứng cho mọi lần mua, kể cả khi tự nâng trần vì chợ hết hàng.
        val buyOvrCap = config.maxBuyOvr
        val uncappedMaxOvr = effectiveMaxFodderOvr(minOvr, initialMaxOvr)
        var currentMaxOvr = UpgradeConfig.applyBuyOvrCap(uncappedMaxOvr, buyOvrCap)
        val maxAllowedCeiling = UpgradeConfig.applyBuyOvrCap(
            minOf(130, maxOf(uncappedMaxOvr + 6, minOvr + 10)), buyOvrCap
        )
        if (config.isBuyOvrLimited() && buyOvrCap < minOvr) {
            val msg = "Không mua: OVR tối đa khi mua ($buyOvrCap) thấp hơn OVR thẻ đang đập ($minOvr)."
            lastBuyFailure = msg
            updateStatus(msg)
            return false
        }
        android.util.Log.i("FCO_BUY", "Bắt đầu mua: $initialScreen, dải OVR cho phép $minOvr..$currentMaxOvr (trần tối đa: $maxAllowedCeiling, OVR mua tối đa: ${if (config.isBuyOvrLimited()) buyOvrCap.toString() else "không"}), BP $desiredBp, missingBars=$missingBarsForBuy")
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
        // Cấp thẻ tối đa của phôi: bộ lọc chợ phải là "+1 ~ +N" (N = 13 nghĩa là đến kim cương) để không mua thẻ quá cấp.
        val buyMaxLevel = config.maxFodderCardLevel.coerceIn(1, UpgradeConfig.NO_FODDER_LEVEL_LIMIT)
        val levelLabel = if (buyMaxLevel >= UpgradeConfig.NO_FODDER_LEVEL_LIMIT) "kim cương" else "+$buyMaxLevel"
        var tab = requireScreen(UpgradeScreen.BULK_BUY) ?: return false
        var levelRangeOk = fodderScanner.isBulkBuyLevelRange(tab, buyMaxLevel)
        if (!levelRangeOk) {
            delay(500L)
            val recheck = takeScreenBitmapSafely()
            if (recheck != null && fodderScanner.isBulkBuyLevelRange(recheck, buyMaxLevel)) {
                tab = recheck
                levelRangeOk = true
            }
        }
        if (!levelRangeOk) {
            updateStatus("Đặt cấp mua: +1 đến $levelLabel...")
            for (x in floatArrayOf(0.935f, 0.720f)) {
                if (!performHumanTap(PointF(x * screenW, 0.477f * screenH))) return false
                delay(650L)
                val dropdown = takeScreenBitmapSafely() ?: return false
                val choice = if (x == 0.935f) fodderScanner.findMaxLevelChoice(dropdown, buyMaxLevel)
                else fodderScanner.findLevelOneChoice(dropdown)
                if (choice == null || !performHumanTap(choice)) return false
                delay(650L)
                if (requireScreen(UpgradeScreen.BULK_BUY) == null) return false
            }
            tab = requireScreen(UpgradeScreen.BULK_BUY) ?: return false
            if (!fodderScanner.isBulkBuyLevelRange(tab, buyMaxLevel)) {
                updateStatus("Không mua: Chưa xác minh được bộ lọc +1 đến $levelLabel.")
                return false
            }
        }
        suspend fun enter(x: Float, y: Float, value: String): Boolean {
            repeat(2) { tryIdx ->
                if (requireScreen(UpgradeScreen.BULK_BUY) == null) return false
                if (inputNumberIntoGameField(PointF(x * screenW, y * screenH), value, screenW, screenH)) {
                    return true
                }
                android.util.Log.w("FCO_BUY", "Nhập giá trị '$value' tại ($x, $y) thất bại lần ${tryIdx + 1}/2")
                delay(450L)
            }
            return false
        }
        val baseBudget = (desiredBp / 10_000L) * 10_000L
        val hardMaxBp = computeHardMaxBp(desiredBp)
        fun computeAutoBudgetFromFloor(floorBp: Long?, currentBudget: Long): Long? {
            if (floorBp == null || floorBp <= currentBudget) return currentBudget
            if (floorBp > hardMaxBp) return null
            val boosted = (((floorBp * 1.15).toLong() + 99_999L) / 100_000L) * 100_000L
            return boosted.coerceIn(currentBudget, hardMaxBp)
        }
        val decPoint = PointF(0.585f * screenW, 0.759f * screenH)
        val incPoint = PointF(0.913f * screenW, 0.759f * screenH)
        suspend fun setBulkBuyQuantity(targetQty: Int): Boolean {
            val qtyShot = requireScreen(UpgradeScreen.BULK_BUY) ?: return false
            val currentQty = fodderScanner.scanBulkBuyQuantity(qtyShot)
            if (currentQty == targetQty) return true
            if (currentQty != null && currentQty in 1..5) {
                val diff = targetQty - currentQty
                val pt = if (diff > 0) incPoint else decPoint
                repeat(kotlin.math.abs(diff)) {
                    if (!performHumanTap(pt)) return false
                    delay(240L)
                }
            } else {
                repeat(4) {
                    if (!performHumanTap(decPoint)) return false
                    delay(240L)
                }
                repeat(targetQty - 1) {
                    if (!performHumanTap(incPoint)) return false
                    delay(240L)
                }
            }
            delay(350L)
            return true
        }

        // Có đặt "OVR mua tối đa": tìm thẳng dải minOvr..trần (không thử từng mức 99 -> 100 -> ...),
        // số lượng vẫn tính theo thẻ OVR cao nhất của dải nên không mua dư. Không đặt: đi từ hẹp ra rộng như cũ.
        var targetMaxOvr = if (config.isBuyOvrLimited()) currentMaxOvr.coerceAtLeast(minOvr) else minOvr
        var carriedBudget = sessionLastMatchedBpByOvr[minOvr]?.coerceIn(baseBudget, hardMaxBp) ?: baseBudget
        while (targetMaxOvr <= currentMaxOvr) {
            if (!fodderWorkActive() || !isGameForeground()) return false

            var currentTab = requireScreen(UpgradeScreen.BULK_BUY) ?: return false
            if (fodderReady(currentTab) || fodderScanner.countEmptyFodderSlots(currentTab) < 1) {
                updateStatus("✅ Thanh đã đạt 5 vạch hoặc hết ô trống, không cần mua thêm.")
                return true
            }
            // Đồng bộ lại số ô trống & số vạch thiếu chính xác (thập phân) trực tiếp từ màn hình hiện tại để tránh mua dư
            actualEmptySlots = fodderScanner.countEmptyFodderSlots(currentTab).coerceIn(1, 5)
            missingBarsForBuy = if (config.requireFullGauge) {
                (5.0 - fodderScanner.measureFilledGaugeBars(currentTab)).coerceIn(0.1, 5.0)
            } else {
                neededFodderBatch(currentTab).coerceIn(1, actualEmptySlots).toDouble()
            }

            // Luôn giữ OVRMin = minOvr, chỉ mở rộng OVRMax (vd 123..123 -> 123..124 -> 123..125)
            // để game vẫn vợt được thẻ minOvr giá rẻ nếu có hàng, đồng thời tính qty theo targetMaxOvr để tránh mua dư.
            val ovrRangeLabel = if (minOvr == targetMaxOvr) "$minOvr" else "$minOvr..$targetMaxOvr"
            val neededCount = FodderBatchPlanner.calculateNeededCountForOvr(
                missingBars = missingBarsForBuy,
                emptySlots = actualEmptySlots,
                baseOvr = minOvr,
                fodderOvr = targetMaxOvr
            )
            var activeQty = neededCount

            val missingLabel = if (missingBarsForBuy % 1.0 == 0.0) "${missingBarsForBuy.toInt()}" else String.format(java.util.Locale.US, "%.1f", missingBarsForBuy)
            updateStatus("🔍 Tìm mua phôi OVR $ovrRangeLabel ($activeQty con, thiếu $missingLabel vạch, trần an toàn <= ${FodderSafetyScanner.formatBpShort(hardMaxBp)})...")

            val currentRange = fodderScanner.scanBulkBuyCurrentOvrRange(currentTab)
            android.util.Log.i("FCO_BUY", "OVR hiện tại trên màn hình: $currentRange, mục tiêu OVR: ($minOvr, $targetMaxOvr), missingBars=$missingBarsForBuy, emptySlots=$actualEmptySlots -> qty=$activeQty")

            if (currentRange != (minOvr to targetMaxOvr)) {
                val needSetMin = currentRange?.first != minOvr
                val needSetMax = currentRange?.second != targetMaxOvr
                val lowerFirst = currentRange != null && targetMaxOvr < currentRange.first
                if (lowerFirst) {
                    if (needSetMin && !enter(0.660f, 0.526f, minOvr.toString())) return false
                    if (needSetMax && !enter(0.875f, 0.526f, targetMaxOvr.toString())) return false
                } else {
                    if (needSetMax && !enter(0.875f, 0.526f, targetMaxOvr.toString())) return false
                    if (needSetMin && !enter(0.660f, 0.526f, minOvr.toString())) return false
                }
                delay(500L) // Chờ game cập nhật dòng "Giá dự kiến thấp nhất hiện tại" cho dải OVR mới
            }

            // Đọc giá sàn dự kiến; nếu vừa nháy vượt trần an toàn (vd 6.52M -> 20.3M trong 1 giây),
            // bấm 'Tìm kiếm lại' kiểm tra tối đa 2 nhịp trước khi dừng hẳn để tránh dừng oan.
            suspend fun scanFloorWithSpikeRetry(initialShotForFloor: Bitmap): Long? {
                var floor = fodderScanner.scanBulkBuyLowestMarketPrice(initialShotForFloor)
                var spikeRetry = 0
                while (floor != null && floor > hardMaxBp && spikeRetry < 2 && fodderWorkActive() && isGameForeground()) {
                    spikeRetry++
                    updateStatus("⏳ Giá sàn OVR $ovrRangeLabel tạm nháy ${FodderSafetyScanner.formatBpShort(floor)} > ${FodderSafetyScanner.formatBpShort(hardMaxBp)} -> Kiểm tra lại ($spikeRetry/2)...")
                    android.util.Log.i("FCO_BUY", "Giá sàn tạm vượt trần (${FodderSafetyScanner.formatBpShort(floor)} > ${FodderSafetyScanner.formatBpShort(hardMaxBp)}), bấm Tìm kiếm lại ($spikeRetry/2)...")
                    if (!performHumanTap(PointF(0.180f * screenW, 0.968f * screenH))) break
                    delay(1500L)
                    val retryShot = requireScreen(UpgradeScreen.BULK_BUY) ?: break
                    floor = fodderScanner.scanBulkBuyLowestMarketPrice(retryShot)
                }
                return floor
            }

            val priceShot = requireScreen(UpgradeScreen.BULK_BUY) ?: return false
            val lowestMarketBp = scanFloorWithSpikeRetry(priceShot)
            val rememberedBudget = maxOf(carriedBudget, sessionLastMatchedBpByOvr[minOvr] ?: baseBudget).coerceIn(baseBudget, hardMaxBp)
            var activeBudget: Long = computeAutoBudgetFromFloor(lowestMarketBp, rememberedBudget) ?: run {
                lastBuyFailure = "Dừng: Giá sàn OVR $ovrRangeLabel (${FodderSafetyScanner.formatBpShort(lowestMarketBp!!)}) vượt trần an toàn ${FodderSafetyScanner.formatBpShort(hardMaxBp)}. Hãy nâng mức Giá phôi."
                updateStatus(lastBuyFailure!!)
                android.util.Log.w("FCO_BUY", lastBuyFailure!!)
                return false
            }
            carriedBudget = maxOf(carriedBudget, activeBudget)
            if (activeBudget > baseBudget) {
                sessionEffectiveMaxBp = maxOf(sessionEffectiveMaxBp, activeBudget)
                val reasonTag = if (lowestMarketBp != null && lowestMarketBp > baseBudget) {
                    "Giá sàn OVR $ovrRangeLabel là ${FodderSafetyScanner.formatBpShort(lowestMarketBp)}"
                } else {
                    "Nhớ giá khớp phiên trước OVR $ovrRangeLabel"
                }
                val msg = "💡 $reasonTag -> Đặt giá mua ${FodderSafetyScanner.formatBpShort(activeBudget)}..."
                updateStatus(msg)
                android.util.Log.i("FCO_BUY", msg)
            }

            val currentPrice = fodderScanner.scanBulkBuyCurrentPrice(priceShot)
            if (currentPrice != activeBudget && !enter(0.639f, 0.688f, (activeBudget / 10_000L).toString())) return false

            if (!setBulkBuyQuantity(activeQty)) return false

            suspend fun verifiedForm(): Bitmap? {
                for (retry in 1..3) {
                    val form = requireScreen(UpgradeScreen.BULK_BUY)
                    if (form != null) {
                        val detectedPrice = fodderScanner.scanBulkBuyCurrentPrice(form)
                        val detectedOvr = fodderScanner.scanBulkBuyCurrentOvrRange(form)
                        val priceOk = detectedPrice == activeBudget
                        val ovrOk = detectedOvr == (minOvr to targetMaxOvr)
                        val gradeOk = fodderScanner.isBulkBuyLevelRange(form, buyMaxLevel)
                        val detectedQty = fodderScanner.scanBulkBuyQuantity(form)
                        val qtyOk = (detectedQty == null || detectedQty == activeQty)
                        val readyNow = fodderReady(form)
                        if (priceOk && ovrOk && gradeOk && qtyOk && config.maxFodderBp == desiredBp && !readyNow) {
                            return form
                        }
                        android.util.Log.w(
                            "FCO_BUY",
                            "verifiedForm retry $retry/3 fail: price=$detectedPrice(exp=$activeBudget,ok=$priceOk), ovr=$detectedOvr(exp=($minOvr,$targetMaxOvr),ok=$ovrOk), gradeOk=$gradeOk, qty=$detectedQty(exp=$activeQty,ok=$qtyOk), ready=$readyNow"
                        )
                    } else {
                        android.util.Log.w("FCO_BUY", "verifiedForm retry $retry/3 fail: không ở màn BULK_BUY")
                    }
                    if (retry < 3) delay(600L)
                }
                return null
            }

            val maxAttemptsThisOvr = 4
            var boughtThisOvr = false

            // Helper xử lý chung khi chợ hết phôi ở dải OVR hiện tại (dù do popup BUY_UNAVAILABLE hay do nút Mua bị mờ)
            // Trả về true nếu đã chọn đủ phôi từ kho sau khi nâng trần (thoát luôn performBulkBuyFodder = true)
            suspend fun handleUnavailableAtAttempt(attempt: Int): Boolean {
                val exhaustedAtMaxCap = (attempt >= 3 && activeBudget >= hardMaxBp && activeQty <= 1)
                if (attempt < maxAttemptsThisOvr && !exhaustedAtMaxCap) {
                    updateStatus("🔄 Chưa có phôi OVR $ovrRangeLabel ($attempt/$maxAttemptsThisOvr). Bấm 'Tìm kiếm lại' & điều chỉnh...")
                    performHumanTap(PointF(0.180f * screenW, 0.968f * screenH))
                    delay(1200L)
                    return false
                }
                if (targetMaxOvr < currentMaxOvr) {
                    updateStatus("⚠️ Chợ hết phôi OVR $ovrRangeLabel sau $attempt lần. Mở rộng OVRMax lên $minOvr..${targetMaxOvr + 1} (trần: $currentMaxOvr)...")
                    delay(400L)
                    return false
                }
                if (currentMaxOvr < maxAllowedCeiling) {
                    val newCeiling = (currentMaxOvr + 1).coerceAtMost(maxAllowedCeiling)
                    sessionMaxFodderOvr = newCeiling
                    currentMaxOvr = newCeiling
                    refreshUiFromConfig()
                    if (newCeiling in sessionKnownEmptyInventoryOvrs) {
                        val msg = "⚡ Chợ hết OVR $ovrRangeLabel. Đã biết kho không có OVR $newCeiling hợp lệ -> Mở rộng mua thẳng $minOvr..$newCeiling!"
                        updateStatus(msg)
                        android.util.Log.i("FCO_BUY", msg)
                    } else {
                        updateStatus("⚠️ Chợ hết phôi OVR $ovrRangeLabel sau $attempt lần. Tạm mở rộng trần phiên này lên $minOvr..$newCeiling (cho cả kho & chợ)...")
                        if (performHumanTap(PointF(0.180f * screenW, 0.405f * screenH))) {
                            delay(1000L)
                            val ownedShot = requireScreen(UpgradeScreen.OWNED_FODDER)
                            if (ownedShot != null) {
                                val stillNeeded = neededFodderBatch(ownedShot)
                                if (stillNeeded > 0) {
                                    selectSafeFodderInOwnedTab(screenW, screenH, stillNeeded, minOvr, currentMaxOvr, 8)
                                    val afterCheck = requireScreen(UpgradeScreen.OWNED_FODDER)
                                    if (afterCheck != null) {
                                        if (fodderReady(afterCheck) || fodderScanner.countEmptyFodderSlots(afterCheck) == 0) {
                                            updateStatus("✅ Đã chọn đủ phôi từ kho sau khi nâng trần OVR lên $currentMaxOvr!")
                                            return true
                                        }
                                        // Cập nhật lại số ô trống & số vạch còn thiếu thực tế sau khi lấy thêm từ kho
                                        actualEmptySlots = fodderScanner.countEmptyFodderSlots(afterCheck).coerceIn(1, 5)
                                        missingBarsForBuy = if (config.requireFullGauge) {
                                            (5.0 - fodderScanner.measureFilledGaugeBars(afterCheck)).coerceIn(0.1, 5.0)
                                        } else {
                                            neededFodderBatch(afterCheck).coerceIn(1, actualEmptySlots).toDouble()
                                        }
                                        android.util.Log.i("FCO_BUY", "Cập nhật sau khi lấy thêm từ kho: emptySlots=$actualEmptySlots, missingBars=$missingBarsForBuy")
                                    }
                                }
                            }
                            performHumanTap(PointF(0.792f * screenW, 0.405f * screenH))
                            delay(1100L)
                        }
                    }
                } else {
                    lastBuyFailure = "Dừng: Đã thử tìm mua phôi dải OVR $minOvr..$currentMaxOvr nhưng chợ đều hết hàng giá ≤ ${FodderSafetyScanner.formatBpShort(hardMaxBp)}."
                    updateStatus(lastBuyFailure!!)
                }
                return false
            }

            for (attempt in 1..maxAttemptsThisOvr) {
                if (!fodderWorkActive() || !isGameForeground()) {
                    android.util.Log.w("FCO_BUY", "Dừng mua ở attempt $attempt: workActive=${fodderWorkActive()}, gameFg=${isGameForeground()}")
                    return false
                }
                var form = verifiedForm() ?: run {
                    updateStatus("Dừng mua: Giá/OVR/cấp chưa khớp sau khi nhập.")
                    return false
                }
                // Sau khi gặp BUY_UNAVAILABLE và bấm 'Tìm kiếm lại', tự động leo thang giá (+20%) và/hoặc hạ qty xuống 1 để vợt phôi ngay trên dải OVR hiện tại
                if (attempt > 1) {
                    var refreshedFloor = scanFloorWithSpikeRetry(form)
                    // Nếu đang đặt mua cụm nhiều con (qty > 1) mà giá sàn vượt trần an toàn -> hạ xuống qty = 1 trước rồi kiểm tra lại giá sàn
                    // (tránh dừng oan khi chợ chỉ có 1-2 con giá rẻ dưới trần thay vì đủ cả cụm 5 con).
                    if (refreshedFloor != null && refreshedFloor > hardMaxBp && activeQty > 1) {
                        val dropMsg = "💡 Giá sàn cụm x$activeQty (${FodderSafetyScanner.formatBpShort(refreshedFloor)}) > ${FodderSafetyScanner.formatBpShort(hardMaxBp)} -> Hạ xuống x1 kiểm tra thẻ lẻ..."
                        updateStatus(dropMsg)
                        android.util.Log.i("FCO_BUY", dropMsg)
                        activeQty = 1
                        if (!setBulkBuyQuantity(1)) return false
                        if (!performHumanTap(PointF(0.180f * screenW, 0.968f * screenH))) return false
                        delay(1300L)
                        form = verifiedForm() ?: return false
                        refreshedFloor = scanFloorWithSpikeRetry(form)
                    }
                    val adjustment = FodderBatchPlanner.planNextBulkBuyAttempt(
                        failedAttempt = attempt - 1,
                        currentBudgetBp = activeBudget,
                        currentQuantity = activeQty,
                        refreshedFloorBp = refreshedFloor,
                        hardMaxBp = hardMaxBp
                    )
                    if (adjustment == null) {
                        lastBuyFailure = "Dừng: Giá sàn mới của OVR $ovrRangeLabel (${FodderSafetyScanner.formatBpShort(refreshedFloor!!)}) vượt trần an toàn ${FodderSafetyScanner.formatBpShort(hardMaxBp)}."
                        updateStatus(lastBuyFailure!!)
                        android.util.Log.w("FCO_BUY", lastBuyFailure!!)
                        return false
                    }
                    val budgetChanged = adjustment.nextBudgetBp > activeBudget
                    val qtyChanged = adjustment.nextQuantity != activeQty
                    if (budgetChanged || qtyChanged) {
                        activeBudget = adjustment.nextBudgetBp
                        carriedBudget = maxOf(carriedBudget, activeBudget)
                        activeQty = adjustment.nextQuantity
                        sessionEffectiveMaxBp = maxOf(sessionEffectiveMaxBp, activeBudget)
                        val msg = "💡 Thử lại OVR $ovrRangeLabel ($attempt/$maxAttemptsThisOvr): ${adjustment.reason} -> ${FodderSafetyScanner.formatBpShort(activeBudget)} x$activeQty"
                        updateStatus(msg)
                        android.util.Log.i("FCO_BUY", "$msg (floor=${refreshedFloor?.let { FodderSafetyScanner.formatBpShort(it) } ?: "N/A"})")
                        if (budgetChanged && !enter(0.639f, 0.688f, (activeBudget / 10_000L).toString())) return false
                        if (qtyChanged && !setBulkBuyQuantity(activeQty)) return false
                        form = verifiedForm() ?: return false
                    }
                }
                if (!fodderScanner.isGreenButtonAt(form, 0.680f, 0.968f)) {
                    android.util.Log.i("FCO_BUY", "Nút Mua chưa xanh -> bấm 'Tìm kiếm lại'...")
                    if (!performHumanTap(PointF(0.180f * screenW, 0.968f * screenH))) return false
                    delay(1200L)
                    form = verifiedForm() ?: run {
                        android.util.Log.w("FCO_BUY", "Dừng mua: verifiedForm fail sau khi bấm Tìm kiếm lại")
                        return false
                    }
                }
                if (!fodderScanner.isGreenButtonAt(form, 0.680f, 0.968f)) {
                    android.util.Log.w("FCO_BUY", "Nút Mua số lượng lớn vẫn mờ (hết hàng OVR $ovrRangeLabel, attempt $attempt/$maxAttemptsThisOvr)")
                    val exhaustedAtMaxCap = (attempt >= 3 && activeBudget >= hardMaxBp && activeQty <= 1)
                    if (handleUnavailableAtAttempt(attempt)) return true
                    if (attempt >= maxAttemptsThisOvr || exhaustedAtMaxCap) break
                    continue
                }
                android.util.Log.i("FCO_BUY", "Bấm nút Mua số lượng lớn (attempt $attempt/$maxAttemptsThisOvr, OVR=$ovrRangeLabel, qty=$activeQty, maxBp=$activeBudget)...")
                if (!performHumanTap(PointF(0.680f * screenW, 0.968f * screenH))) return false
                delay(1100L)
                val confirm = requireScreen(UpgradeScreen.BUY_CONFIRM) ?: run {
                    updateStatus("Dừng mua: Không nhận được popup xác nhận.")
                    return false
                }
                val confirmGreen = fodderScanner.isGreenButtonAt(confirm, 0.736f, 0.726f)
                if (config.maxFodderBp != desiredBp || !confirmGreen) {
                    android.util.Log.w("FCO_BUY", "Dừng mua tại BUY_CONFIRM: bpChanged=${config.maxFodderBp != desiredBp}, confirmGreen=$confirmGreen")
                    return false
                }
                android.util.Log.i("FCO_BUY", "Bấm Xác nhận trong popup BUY_CONFIRM...")
                if (!performHumanTap(PointF(0.736f * screenW, 0.726f * screenH))) return false

                var purchaseFailed = false
                for (poll in 1..15) {
                    delay(900L)
                    if (!isGameForeground()) {
                        android.util.Log.w("FCO_BUY", "Dừng chờ kết quả mua (poll=$poll): game không ở foreground")
                        return false
                    }
                    val result = takeScreenBitmapSafely() ?: continue
                    val resultScreen = fodderScanner.detectScreen(result)
                    android.util.Log.d("FCO_BUY", "Chờ kết quả mua poll=$poll/15: screen=$resultScreen")
                    if (resultScreen == UpgradeScreen.BUY_UNAVAILABLE) {
                        purchaseFailed = true
                        performHumanTap(PointF(0.500f * screenW, 0.625f * screenH))
                        delay(700L)
                        if (handleUnavailableAtAttempt(attempt)) return true
                        break
                    }
                    if (resultScreen != UpgradeScreen.BUY_RESULT) continue
                    val okBtnGreen = fodderScanner.isGreenButtonAt(result, 0.500f, 0.886f)
                    if (!okBtnGreen) {
                        android.util.Log.i("FCO_BUY", "Thấy BUY_RESULT (poll=$poll) nhưng nút Xác nhận chưa xanh (đang chạy hiệu ứng) -> chờ thêm...")
                        continue
                    }
                    if (isRunning) {
                        val (boughtCostBp, boughtCount) = fodderScanner.scanBulkBuyResultCost(result)
                        if (boughtCostBp != null && boughtCostBp > 0L) {
                            costTracker.recordFodderPurchase(boughtCostBp, boughtCount ?: activeQty)
                            val perCard = boughtCostBp / (boughtCount ?: activeQty).coerceAtLeast(1)
                            val remembered = ((((perCard * 1.12).toLong() + 99_999L) / 100_000L) * 100_000L).coerceIn(baseBudget, hardMaxBp)
                            sessionLastMatchedBpByOvr[minOvr] = remembered
                        } else {
                            // OCR không đọc được tổng tiền: ghi theo mức trần đã đặt (ước tính trên) để thống kê
                            // không bị thiếu một lượt mua.
                            val estimatedCount = boughtCount ?: activeQty
                            val estimatedCost = activeBudget * estimatedCount.coerceAtLeast(1)
                            android.util.Log.w("FCO_COST", "Không đọc được tổng tiền chiêu mộ -> ghi ước tính ${FodderSafetyScanner.formatBpShort(estimatedCost)} ($estimatedCount phôi x trần ${FodderSafetyScanner.formatBpShort(activeBudget)})")
                            costTracker.recordFodderPurchase(estimatedCost, estimatedCount)
                            sessionLastMatchedBpByOvr[minOvr] = activeBudget
                        }
                    }
                    sessionKnownEmptyInventoryOvrs.clear()
                    android.util.Log.i("FCO_BUY", "BUY_RESULT sẵn sàng (poll=$poll) -> bấm Xác nhận (0.500, 0.886)...")
                    if (!performHumanTap(PointF(0.500f * screenW, 0.886f * screenH))) {
                        android.util.Log.w("FCO_BUY", "Bấm Xác nhận BUY_RESULT thất bại")
                        return false
                    }
                    delay(1200L)

                    var settledScreen: UpgradeScreen = UpgradeScreen.UNKNOWN
                    for (closeWait in 1..5) {
                        val after = takeScreenBitmapSafely() ?: continue
                        settledScreen = fodderScanner.detectScreen(after)
                        android.util.Log.d("FCO_BUY", "Đóng BUY_RESULT closeWait=$closeWait/5: screen=$settledScreen")
                        if (settledScreen == UpgradeScreen.OWNED_FODDER || settledScreen == UpgradeScreen.BULK_BUY) {
                            break
                        }
                        if (settledScreen == UpgradeScreen.BUY_RESULT) {
                            val tapPt = if (closeWait <= 3) PointF(0.500f * screenW, 0.886f * screenH)
                            else PointF(0.895f * screenW, 0.145f * screenH)
                            android.util.Log.i("FCO_BUY", "BUY_RESULT vẫn mở -> bấm lại (${tapPt.x.roundToInt()}, ${tapPt.y.roundToInt()})...")
                            performHumanTap(tapPt)
                        }
                        delay(800L)
                    }

                    if (settledScreen == UpgradeScreen.BULK_BUY) {
                        updateStatus("↩️ Trở lại Tab 1: Cầu thủ sở hữu...")
                        if (!performHumanTap(PointF(0.180f * screenW, 0.405f * screenH))) return false
                        delay(1200L)
                    }
                    if (requireScreen(UpgradeScreen.OWNED_FODDER) == null) {
                        android.util.Log.w("FCO_BUY", "Dừng sau khi mua: không trở lại được OWNED_FODDER (settledScreen=$settledScreen)")
                        return false
                    }
                    android.util.Log.i("FCO_BUY", "Mua thành công OVR $ovrRangeLabel (x$activeQty) và đã về lại kho OWNED_FODDER.")
                    boughtThisOvr = true
                    break
                }
                if (boughtThisOvr) return true
                if (!purchaseFailed) {
                    android.util.Log.w("FCO_BUY", "Hết 15 nhịp poll chờ kết quả mua mà chưa nhận được BUY_RESULT/BUY_UNAVAILABLE (attempt=$attempt)")
                }
                val exhaustedAtMaxCap = (attempt >= 3 && activeBudget >= hardMaxBp && activeQty <= 1)
                if (purchaseFailed && (attempt >= maxAttemptsThisOvr || exhaustedAtMaxCap)) {
                    break
                }
            }
            if (lastBuyFailure != null) {
                return false
            }
            targetMaxOvr++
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
        val executor: Executor = Dispatchers.Default.asExecutor()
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
                    // Cắt phần dư ở đầu màn hình (máy cao hơn tỉ lệ chuẩn) để tọa độ chuẩn hóa khớp vùng game.
                    val result = softCopy?.let { full ->
                        val off = GameViewport.topOffset(full.width, full.height)
                        if (off > 0 && full.height - off > 100) {
                            val cropped = Bitmap.createBitmap(full, 0, off, full.width, full.height - off)
                            if (cropped !== full) full.recycle()
                            cropped
                        } else {
                            full
                        }
                    }
                    if (cont.isActive) cont.resume(result)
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
        // pt tính theo vùng game; cộng bù phần dư ở đầu để ra tọa độ màn hình thật.
        val (screenW, screenH) = getRealScreenSize()
        val topOffset = GameViewport.topOffset(screenW, screenH)
        val jitterX = Random.nextInt(-4, 5)
        val jitterY = Random.nextInt(-4, 5)
        val finalX = (pt.x + jitterX).coerceIn(5f, (screenW - 5).toFloat())
        val finalY = (pt.y + topOffset + jitterY).coerceIn(5f, (screenH - 5).toFloat())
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

    private suspend fun checkAndUnlockGameBoosterIfNeeded(
        screenW: Int,
        screenH: Int,
        existingShot: Bitmap? = null
    ): Boolean {
        val shot = existingShot ?: takeScreenBitmapSafely() ?: return false
        val isDimmed = fodderScanner.isGameBoosterDimmed(shot)
        val hasLockText = if (!isDimmed) {
            // Chỉ kiểm tra text khi chưa xác định bị tối (tránh gọi OCR thừa ở vòng lặp chính)
            existingShot == null && run {
                val text = UpgradeScreen.normalize(fodderScanner.readScreenText(shot))
                "keo bieu tuong" in text || "de mo khoa" in text || "khoa de mo" in text
            }
        } else {
            false
        }

        if (!isDimmed && !hasLockText) return false

        updateStatus("🔓 Phát hiện Game Booster khóa màn hình -> Đang tự mở khóa...")
        android.util.Log.i("FCO_STATUS", "Game Booster touch protection detected (dimmed=$isDimmed, lockText=$hasLockText) -> Unlocking...")

        repeat(2) { attempt ->
            // Bước 1: Chạm nhẹ giữa màn hình để đánh thức biểu tượng ổ khóa nếu đang tối đen
            if (isDimmed && attempt == 0) {
                dispatchSimpleGesture(
                    Path().apply { moveTo(0.50f * screenW, 0.50f * screenH) },
                    durationMs = 70L
                )
                delay(450L)
            }

            // Bước 2: Kéo biểu tượng ổ khóa từ tâm (0.50, 0.50) ra mép phải (0.90, 0.50)
            val dragPath = Path().apply {
                moveTo(0.50f * screenW, 0.50f * screenH)
                lineTo(0.90f * screenW, 0.50f * screenH)
            }
            dispatchSimpleGesture(dragPath, durationMs = 450L)
            delay(650L)

            val verifyShot = takeScreenBitmapSafely()
            if (verifyShot != null && !fodderScanner.isGameBoosterDimmed(verifyShot)) {
                val verifyText = UpgradeScreen.normalize(fodderScanner.readScreenText(verifyShot))
                if ("keo bieu tuong" !in verifyText && "de mo khoa" !in verifyText) {
                    updateStatus("🔓 Đã mở khóa Game Booster thành công!")
                    return true
                }
            }
            // Nếu lần 1 chưa mở được, thử chạm đánh thức lại rồi kéo hướng xuống
            dispatchSimpleGesture(
                Path().apply { moveTo(0.50f * screenW, 0.50f * screenH) },
                durationMs = 70L
            )
            delay(450L)
        }
        return true
    }

    private suspend fun dispatchSimpleGesture(path: Path, durationMs: Long): Boolean =
        suspendCancellableCoroutine { cont ->
            // path tính theo vùng game; dịch xuống để ra tọa độ màn hình thật.
            path.offset(0f, gameTopOffsetPx().toFloat())
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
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

    private suspend fun performFodderListScrollDown(screenW: Int, screenH: Int): Boolean =
        performFodderListSwipe(screenW, screenH, startYRatio = 0.78f, endYRatio = 0.55f, durationMs = 340L, holdEndMs = 140L)

    private suspend fun performFodderListFastScrollDown(screenW: Int, screenH: Int): Boolean =
        performFodderListSwipe(screenW, screenH, startYRatio = 0.85f, endYRatio = 0.48f, durationMs = 260L, holdEndMs = 160L)

    private suspend fun performFodderListScrollUp(screenW: Int, screenH: Int): Boolean =
        performFodderListSwipe(screenW, screenH, startYRatio = 0.55f, endYRatio = 0.78f, durationMs = 340L, holdEndMs = 140L)

    private suspend fun performFodderListFastScrollUp(screenW: Int, screenH: Int): Boolean =
        performFodderListSwipe(screenW, screenH, startYRatio = 0.48f, endYRatio = 0.85f, durationMs = 260L, holdEndMs = 160L)

    /**
     * Kéo danh sách kho theo kiểu drag-and-hold (giữ tay đứng yên ở điểm cuối 140-160ms trước khi nhấc lên)
     * để triệt tiêu hoàn toàn quán tính fling, giúp danh sách dừng đứng im ngay lập tức và không bao giờ
     * trôi dòng gây chọn nhầm phôi đắt tiền kế tiếp.
     */
    private suspend fun performFodderListSwipe(
        screenW: Int,
        screenH: Int,
        startYRatio: Float,
        endYRatio: Float,
        durationMs: Long,
        holdEndMs: Long = 140L
    ): Boolean = suspendCancellableCoroutine { cont ->
        if (!isGameForeground()) {
            cont.resume(false)
            return@suspendCancellableCoroutine
        }
        val x = 0.50f * screenW
        val topOffset = gameTopOffsetPx().toFloat()
        val startY = topOffset + startYRatio * screenH
        val endY = topOffset + endYRatio * screenH
        val movePath = Path().apply {
            moveTo(x, startY)
            lineTo(x, endY)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && holdEndMs > 0L) {
            val moveStroke = GestureDescription.StrokeDescription(movePath, 0L, durationMs, true)
            val holdPath = Path().apply {
                moveTo(x, endY)
                lineTo(x, endY + 0.5f)
            }
            val moveGesture = GestureDescription.Builder().addStroke(moveStroke).build()
            val dispatched = dispatchGesture(
                moveGesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        val holdStroke = moveStroke.continueStroke(holdPath, 0L, holdEndMs, false)
                        val holdGesture = GestureDescription.Builder().addStroke(holdStroke).build()
                        val holdOk = dispatchGesture(
                            holdGesture,
                            object : GestureResultCallback() {
                                override fun onCompleted(gd: GestureDescription?) {
                                    if (cont.isActive) cont.resume(true)
                                }

                                override fun onCancelled(gd: GestureDescription?) {
                                    if (cont.isActive) cont.resume(false)
                                }
                            },
                            null
                        )
                        if (!holdOk && cont.isActive) cont.resume(true)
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
        } else {
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(movePath, 0L, durationMs))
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
    }

    private fun randomJitterDelay(baseMs: Long): Long {
        val delta = Random.nextLong(-80L, 120L)
        return (baseMs + delta).coerceAtLeast(180L)
    }

    private fun notifyTelegramUpgradeSuccess(
        fromLevel: Int?,
        toLevel: Int?,
        ovr: Int?,
        attempts: Int,
        reachedTarget: Boolean,
        costReport: CostReportSnapshot? = null
    ) {
        if (!config.isTelegramReady()) return
        val token = config.telegramBotToken
        val chatId = config.telegramChatId
        val threadId = config.telegramThreadId
        val targetLevel = config.targetLevel
        val message = TelegramNotifier.formatUpgradeSuccessMessage(
            fromLevel = fromLevel,
            toLevel = toLevel,
            targetLevel = targetLevel,
            ovr = ovr,
            attempts = attempts,
            reachedTarget = reachedTarget,
            costReport = costReport
        )
        serviceScope.launch(Dispatchers.IO) {
            val result = TelegramNotifier.sendMessage(token, chatId, message, threadId)
            if (!result.success) {
                android.util.Log.w("FCO_TELEGRAM", "Không gửi được báo Telegram: ${result.message}")
            }
        }
    }

    private fun notifyTelegramFailureCostReport(
        currentLevel: Int?,
        ovr: Int?,
        costReport: CostReportSnapshot
    ) {
        if (!config.isTelegramReady()) {
            android.util.Log.w("FCO_TELEGRAM", "Bỏ qua báo chi phí thất bại: Telegram chưa bật hoặc thiếu Token/Chat ID")
            return
        }
        val token = config.telegramBotToken
        val chatId = config.telegramChatId
        val threadId = config.telegramThreadId
        val targetLevel = config.targetLevel
        val message = TelegramNotifier.formatFailureCostReportMessage(
            currentLevel = currentLevel,
            targetLevel = targetLevel,
            ovr = ovr,
            costReport = costReport
        )
        android.util.Log.i("FCO_TELEGRAM", "Đang gửi báo cáo chi phí ${costReport.periodFailures} lần thất bại về Telegram...")
        serviceScope.launch(Dispatchers.IO) {
            val result = TelegramNotifier.sendMessage(token, chatId, message, threadId)
            if (result.success) {
                android.util.Log.i("FCO_TELEGRAM", "Đã gửi báo cáo chi phí thất bại Telegram thành công!")
            } else {
                android.util.Log.w("FCO_TELEGRAM", "Không gửi được báo chi phí thất bại Telegram: ${result.message}")
            }
        }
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

    /** Kích thước màn hình thật (px), dùng để chặn tọa độ gửi ra hệ thống. */
    private fun getRealScreenSize(): Pair<Int, Int> {
        val bounds = windowManager.currentWindowMetrics.bounds
        return Pair(bounds.width().coerceAtLeast(100), bounds.height().coerceAtLeast(100))
    }

    /** Số px dư ở đầu màn hình thật, nằm ngoài vùng game (xem [GameViewport]). */
    private fun gameTopOffsetPx(): Int {
        val (w, h) = getRealScreenSize()
        return GameViewport.topOffset(w, h)
    }

    /**
     * Kích thước VÙNG GAME (đã bỏ phần dư ở đầu): khớp với ảnh chụp đã cắt trong [captureOnce].
     * Mọi tọa độ chuẩn hóa nhân với kích thước này, rồi [performHumanTap] / swipe cộng bù [gameTopOffsetPx].
     */
    private fun getScreenSize(): Pair<Int, Int> {
        val (w, h) = getRealScreenSize()
        return Pair(w, (h - GameViewport.topOffset(w, h)).coerceAtLeast(100))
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

    fun resetCostTracker() {
        if (::costTracker.isInitialized) {
            costTracker.reset()
        }
        cachedBpProtectionCostBp = null
        cachedBpProtectionLevel = null
        android.util.Log.i("FCO_COST", "Đã reset bộ đếm chi phí & số lần nâng cấp về 0.")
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