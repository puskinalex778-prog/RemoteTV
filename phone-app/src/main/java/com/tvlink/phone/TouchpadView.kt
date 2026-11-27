package com.tvlink.phone

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot

class TouchpadView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var sensitivity: Float = 2.0f
    var onMove: ((dx: Float, dy: Float) -> Unit)? = null
    var onClick: ((longClick: Boolean) -> Unit)? = null
    var onScroll: ((dy: Float) -> Unit)? = null

    private var lastX = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var movedTooFar = false
    private var twoFingerMode = false
    private var longPressFired = false

    private val handler = Handler(Looper.getMainLooper())
    private val longPressRunnable = Runnable {
        if (!movedTooFar && !twoFingerMode) {
            longPressFired = true
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            onClick?.invoke(true)
        }
    }

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1A38BDF8")
        strokeWidth = 1.5f
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6694A3B8")
        textSize = 34f
        textAlign = Paint.Align.CENTER
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val step = 72f
        var x = step
        while (x < width) {
            canvas.drawLine(x, 0f, x, height.toFloat(), gridPaint)
            x += step
        }
        var y = step
        while (y < height) {
            canvas.drawLine(0f, y, width.toFloat(), y, gridPaint)
            y += step
        }
        canvas.drawText("ТАЧПАД", width / 2f, height / 2f - 10f, labelPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                lastX = event.x
                lastY = event.y
                downTime = System.currentTimeMillis()
                movedTooFar = false
                twoFingerMode = false
                longPressFired = false
                handler.postDelayed(longPressRunnable, 550L)
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                twoFingerMode = true
                handler.removeCallbacks(longPressRunnable)
                lastY = averageY(event)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (twoFingerMode || event.pointerCount >= 2) {
                    twoFingerMode = true
                    val avgY = averageY(event)
                    val dy = (avgY - lastY) * 2.2f
                    if (abs(dy) > 12f) {
                        onScroll?.invoke(dy)
                        lastY = avgY
                    }
                    return true
                }
                val dx = event.x - lastX
                val dy = event.y - lastY
                val distFromDown = hypot(event.x - downX, event.y - downY)
                if (distFromDown > 18f) {
                    movedTooFar = true
                    handler.removeCallbacks(longPressRunnable)
                }
                if (abs(dx) >= 1f || abs(dy) >= 1f) {
                    onMove?.invoke(dx * sensitivity, dy * sensitivity)
                    lastX = event.x
                    lastY = event.y
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(longPressRunnable)
                val dt = System.currentTimeMillis() - downTime
                if (!movedTooFar && !twoFingerMode && !longPressFired && dt < 350L) {
                    performClick()
                    onClick?.invoke(false)
                }
                twoFingerMode = false
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPressRunnable)
                twoFingerMode = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun averageY(event: MotionEvent): Float {
        var sum = 0f
        for (i in 0 until event.pointerCount) {
            sum += event.getY(i)
        }
        return if (event.pointerCount > 0) sum / event.pointerCount else 0f
    }
}
