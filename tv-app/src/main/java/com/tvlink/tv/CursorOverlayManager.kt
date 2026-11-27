package com.tvlink.tv

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.view.WindowManager

class CursorOverlayManager(
    private val context: Context,
    private val useAccessibilityOverlay: Boolean
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var cursorView: PointerView? = null
    private var params: WindowManager.LayoutParams? = null
    private var isAdded = false

    @Volatile
    var cursorX: Float = 0f
        private set

    @Volatile
    var cursorY: Float = 0f
        private set

    @Volatile
    var isVisible: Boolean = false
        private set

    private var screenWidth = 1920
    private var screenHeight = 1080

    private val autoHideRunnable = Runnable { hide() }

    init {
        refreshScreenSize()
        cursorX = screenWidth / 2f
        cursorY = screenHeight / 2f
    }

    private fun refreshScreenSize() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = windowManager.currentWindowMetrics.bounds
                screenWidth = bounds.width().coerceAtLeast(320)
                screenHeight = bounds.height().coerceAtLeast(240)
            } else {
                @Suppress("DEPRECATION")
                val dm = DisplayMetrics()
                @Suppress("DEPRECATION")
                windowManager.defaultDisplay?.getRealMetrics(dm)
                if (dm.widthPixels > 0) screenWidth = dm.widthPixels
                if (dm.heightPixels > 0) screenHeight = dm.heightPixels
            }
        } catch (_: Exception) {
        }
    }

    fun moveBy(dx: Float, dy: Float) {
        mainHandler.post {
            refreshScreenSize()
            if (!isAdded) {
                ensureAdded()
            }
            cursorX = (cursorX + dx).coerceIn(0f, (screenWidth - 4).toFloat())
            cursorY = (cursorY + dy).coerceIn(0f, (screenHeight - 4).toFloat())
            isVisible = true
            updatePosition()
            scheduleAutoHide()
        }
    }

    fun showClickFeedback() {
        mainHandler.post {
            cursorView?.triggerClickPulse()
            scheduleAutoHide()
        }
    }

    fun hide() {
        mainHandler.post {
            mainHandler.removeCallbacks(autoHideRunnable)
            isVisible = false
            cursorView?.visibility = View.GONE
        }
    }

    fun destroy() {
        mainHandler.post {
            mainHandler.removeCallbacks(autoHideRunnable)
            isVisible = false
            if (isAdded && cursorView != null) {
                try {
                    windowManager.removeView(cursorView)
                } catch (_: Exception) {
                }
                isAdded = false
            }
            cursorView = null
            params = null
        }
    }

    private fun scheduleAutoHide() {
        mainHandler.removeCallbacks(autoHideRunnable)
        mainHandler.postDelayed(autoHideRunnable, 10_000L)
    }

    private fun ensureAdded() {
        if (isAdded) return
        val windowType = when {
            useAccessibilityOverlay -> WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O -> {
                if (!Settings.canDrawOverlays(context)) return
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            }
            else -> {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
        }

        val sizePx = (36 * context.resources.displayMetrics.density).toInt().coerceAtLeast(36)
        val lp = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = cursorX.toInt()
            y = cursorY.toInt()
        }

        val view = PointerView(context)
        try {
            windowManager.addView(view, lp)
            cursorView = view
            params = lp
            isAdded = true
        } catch (_: Exception) {
        }
    }

    private fun updatePosition() {
        val v = cursorView ?: return
        val lp = params ?: return
        if (v.visibility != View.VISIBLE) {
            v.visibility = View.VISIBLE
        }
        lp.x = cursorX.toInt()
        lp.y = cursorY.toInt()
        try {
            windowManager.updateViewLayout(v, lp)
        } catch (_: Exception) {
        }
    }

    private class PointerView(context: Context) : View(context) {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0284C7")
            style = Paint.Style.STROKE
            strokeWidth = 4f
            strokeJoin = Paint.Join.ROUND
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#8038BDF8")
            style = Paint.Style.STROKE
            strokeWidth = 5f
        }
        private val arrowPath = Path()
        private var showPulse = false

        fun triggerClickPulse() {
            showPulse = true
            invalidate()
            postDelayed({
                showPulse = false
                invalidate()
            }, 180L)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (showPulse) {
                canvas.drawCircle(w * 0.14f, h * 0.14f, w * 0.22f, ringPaint)
            }
            arrowPath.reset()
            arrowPath.moveTo(w * 0.08f, h * 0.08f)
            arrowPath.lineTo(w * 0.08f, h * 0.78f)
            arrowPath.lineTo(w * 0.28f, h * 0.58f)
            arrowPath.lineTo(w * 0.44f, h * 0.88f)
            arrowPath.lineTo(w * 0.56f, h * 0.82f)
            arrowPath.lineTo(w * 0.40f, h * 0.52f)
            arrowPath.lineTo(w * 0.68f, h * 0.52f)
            arrowPath.close()

            canvas.drawPath(arrowPath, fillPaint)
            canvas.drawPath(arrowPath, strokePaint)
        }
    }
}
