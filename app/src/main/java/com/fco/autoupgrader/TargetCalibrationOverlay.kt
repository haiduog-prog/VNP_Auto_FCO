package com.fco.autoupgrader

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.math.max
import kotlin.math.roundToInt

class TargetCalibrationOverlay(
    private val context: Context,
    private val windowManager: WindowManager,
    private val config: UpgradeConfig
) {
    private var isShowing = false
    private var roiView: View? = null
    private val markerViews = mutableListOf<View>()

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).roundToInt()
    }

    fun toggle(): Boolean {
        if (isShowing) {
            hide()
        } else {
            show()
        }
        return isShowing
    }

    fun isVisible(): Boolean = isShowing

    fun setTemporarilyHidden(hidden: Boolean) {
        if (!isShowing) return
        val vis = if (hidden) View.INVISIBLE else View.VISIBLE
        roiView?.visibility = vis
        markerViews.forEach { it.visibility = vis }
    }

    fun show() {
        if (isShowing) return
        val (screenW, screenH) = getScreenSize()
        addRoiBoxView(screenW, screenH)
        addPointMarker(
            key = UpgradeConfig.KEY_OPEN_FODDER_SLOT,
            label = "1.Mở Phôi\n(+)",
            color = Color.parseColor("#2ECC71"),
            defaultPt = config.getOpenFodderSlotPoint(screenW, screenH),
            screenW = screenW,
            screenH = screenH
        )
        addPointMarker(
            key = UpgradeConfig.KEY_BOTTOM_ACTION_BTN,
            label = "2.Nút Đáy\n(Đập/XácNhận)",
            color = Color.parseColor("#E74C3C"),
            defaultPt = config.getBottomActionButtonPoint(screenW, screenH),
            screenW = screenW,
            screenH = screenH
        )
        addPointMarker(
            key = UpgradeConfig.KEY_POPUP_CONFIRM,
            label = "3.Đồng Ý\n/ Bỏ Qua",
            color = Color.parseColor("#3498DB"),
            defaultPt = config.getPopupConfirmPoint(screenW, screenH),
            screenW = screenW,
            screenH = screenH
        )
        isShowing = true
    }

    fun hide() {
        if (!isShowing) return
        roiView?.let {
            runCatching { windowManager.removeView(it) }
        }
        roiView = null
        markerViews.forEach { view ->
            runCatching { windowManager.removeView(view) }
        }
        markerViews.clear()
        isShowing = false
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addRoiBoxView(screenW: Int, screenH: Int) {
        val rect: Rect = config.getRoiPixelRect(screenW, screenH)
        val params = WindowManager.LayoutParams(
            rect.width().coerceAtLeast(dp(42)),
            rect.height().coerceAtLeast(dp(32)),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = rect.left
            y = rect.top
        }

        val container = object : FrameLayout(context) {
            private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = dp(3).toFloat()
                color = Color.parseColor("#00E5FF")
            }
            private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.parseColor("#00E5FF")
            }

            override fun dispatchDraw(canvas: Canvas) {
                super.dispatchDraw(canvas)
                canvas.drawRect(4f, 4f, width - 4f, height - 4f, borderPaint)
                val hs = dp(12).toFloat()
                canvas.drawRect(
                    width - hs,
                    height - hs,
                    width.toFloat(),
                    height.toFloat(),
                    handlePaint
                )
            }
        }

        val title = TextView(context).apply {
            text = "ROI Cấp Thẻ"
            textSize = 10f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.BLACK)
            setBackgroundColor(Color.parseColor("#E600E5FF"))
            setPadding(dp(4), dp(1), dp(4), dp(1))
        }
        container.addView(
            title,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            )
        )

        var startRawX = 0f
        var startRawY = 0f
        var startX = 0
        var startY = 0
        var startW = 0
        var startH = 0
        var resizing = false

        container.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawX = event.rawX
                    startRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    startW = params.width
                    startH = params.height
                    resizing = event.x >= container.width - dp(20) && event.y >= container.height - dp(20)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - startRawX).roundToInt()
                    val dy = (event.rawY - startRawY).roundToInt()
                    val (curW, curH) = getScreenSize()
                    if (resizing) {
                        params.width = max(dp(36), startW + dx).coerceAtMost(curW / 2)
                        params.height = max(dp(28), startH + dy).coerceAtMost(curH / 3)
                    } else {
                        params.x = (startX + dx).coerceIn(0, curW - params.width)
                        params.y = (startY + dy).coerceIn(0, curH - params.height)
                    }
                    runCatching { windowManager.updateViewLayout(container, params) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val (curW, curH) = getScreenSize()
                    config.setRoiNormalized(
                        left = params.x.toFloat() / curW,
                        top = params.y.toFloat() / curH,
                        width = params.width.toFloat() / curW,
                        height = params.height.toFloat() / curH
                    )
                    true
                }
                else -> false
            }
        }

        runCatching {
            windowManager.addView(container, params)
            roiView = container
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addPointMarker(
        key: String,
        label: String,
        color: Int,
        defaultPt: PointF,
        screenW: Int,
        screenH: Int
    ) {
        val sizePx = dp(64)
        val half = sizePx / 2
        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (defaultPt.x.roundToInt() - half).coerceIn(0, screenW - sizePx)
            y = (defaultPt.y.roundToInt() - half).coerceIn(0, screenH - sizePx)
        }

        val marker = TextView(context).apply {
            text = "⊕\n$label"
            textSize = 10.5f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(215, Color.red(color), Color.green(color), Color.blue(color)))
                setStroke(dp(2), Color.WHITE)
            }
        }

        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0

        marker.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).roundToInt()
                    val dy = (event.rawY - downRawY).roundToInt()
                    val (curW, curH) = getScreenSize()
                    params.x = (startX + dx).coerceIn(0, curW - sizePx)
                    params.y = (startY + dy).coerceIn(0, curH - sizePx)
                    runCatching { windowManager.updateViewLayout(marker, params) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val (curW, curH) = getScreenSize()
                    val centerX = (params.x + half).toFloat() / curW
                    val centerY = (params.y + half).toFloat() / curH
                    config.setPointNormalized(key, centerX, centerY)
                    true
                }
                else -> false
            }
        }

        runCatching {
            windowManager.addView(marker, params)
            markerViews.add(marker)
        }
    }

    private fun getScreenSize(): Pair<Int, Int> {
        val metrics = windowManager.currentWindowMetrics.bounds
        return Pair(metrics.width().coerceAtLeast(100), metrics.height().coerceAtLeast(100))
    }
}
