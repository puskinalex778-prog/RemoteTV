package com.tvlink.tv

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * Interactive 1-minute countdown warning overlay on Android TV before Sleep / Power Off.
 * Buttons:
 *  - "Ок" -> simply hides this notification (timer keeps counting down)
 *  - "Отменить" -> cancels the timer completely and notifies the phone
 */
object TvTimerWarningOverlay {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var rootView: LinearLayout? = null
    private var activeWm: WindowManager? = null
    private var titleView: TextView? = null
    private var secondsLeft: Int = 0
    private var isPowerOff: Boolean = false

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (rootView == null) return
            secondsLeft--
            if (secondsLeft <= 0) {
                hide()
                return
            }
            updateTitleText()
            mainHandler.postDelayed(this, 1000L)
        }
    }

    fun show(context: Context, mode: String, seconds: Int, onCancelTimer: () -> Unit) {
        mainHandler.post {
            hide()
            secondsLeft = seconds.coerceAtLeast(1)
            isPowerOff = mode.equals("POWER_OFF", ignoreCase = true)

            val acc = TvRemoteAccessibilityService.instance
            val canOverlay = Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)

            val hostContext: Context? = when {
                acc != null -> acc
                canOverlay -> context.applicationContext
                else -> null
            }
            val windowType = when {
                acc != null -> WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O -> WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else -> @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
            }

            if (hostContext == null) {
                val label = if (isPowerOff) "будет выключен" else "перейдёт в режим сна"
                Toast.makeText(
                    context.applicationContext,
                    "⏰ Телевизор $label через $secondsLeft сек!",
                    Toast.LENGTH_LONG
                ).show()
                return@post
            }

            try {
                val wm = hostContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val card = LinearLayout(hostContext).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(44, 30, 44, 30)
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#F20F172A"))
                        setStroke(4, Color.parseColor(if (isPowerOff) "#EF4444" else "#38BDF8"))
                        cornerRadius = 28f
                    }
                    elevation = 16f
                }

                val tvTitle = TextView(hostContext).apply {
                    textSize = 22f
                    setTextColor(Color.WHITE)
                    gravity = Gravity.CENTER
                }
                titleView = tvTitle
                updateTitleText()
                card.addView(tvTitle)

                val tvSub = TextView(hostContext).apply {
                    text = "Нажмите «Ок», чтобы скрыть уведомление, или «Отменить», чтобы остановить таймер."
                    textSize = 14f
                    setTextColor(Color.parseColor("#94A3B8"))
                    gravity = Gravity.CENTER
                    setPadding(0, 10, 0, 22)
                }
                card.addView(tvSub)

                val btnRow = LinearLayout(hostContext).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                }

                fun makeTvButton(label: String, accentHex: String): Button {
                    val normal = GradientDrawable().apply {
                        setColor(Color.parseColor("#1E293B"))
                        setStroke(2, Color.parseColor("#475569"))
                        cornerRadius = 18f
                    }
                    val focused = GradientDrawable().apply {
                        setColor(Color.parseColor(accentHex))
                        setStroke(4, Color.WHITE)
                        cornerRadius = 18f
                    }
                    val selector = StateListDrawable().apply {
                        addState(intArrayOf(android.R.attr.state_focused), focused)
                        addState(intArrayOf(android.R.attr.state_pressed), focused)
                        addState(intArrayOf(), normal)
                    }
                    return Button(hostContext).apply {
                        text = label
                        isAllCaps = false
                        textSize = 16f
                        setTextColor(Color.WHITE)
                        background = selector
                        isFocusable = true
                        setPadding(36, 14, 36, 14)
                    }
                }

                val btnOk = makeTvButton("Ок", "#2563EB").apply {
                    setOnClickListener {
                        // Simply hide notification; timer continues
                        hide()
                    }
                }
                val btnCancel = makeTvButton("Отменить", "#DC2626").apply {
                    setOnClickListener {
                        hide()
                        onCancelTimer()
                    }
                }

                val lpOk = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = 24 }
                val lpCancel = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )

                btnRow.addView(btnOk, lpOk)
                btnRow.addView(btnCancel, lpCancel)
                card.addView(btnRow)

                val lp = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    windowType,
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    y = 56
                }

                wm.addView(card, lp)
                rootView = card
                activeWm = wm
                btnCancel.requestFocus()
                mainHandler.postDelayed(tickRunnable, 1000L)
            } catch (_: Exception) {
                val label = if (isPowerOff) "будет выключен" else "перейдёт в режим сна"
                Toast.makeText(
                    context.applicationContext,
                    "⏰ Телевизор $label через $secondsLeft сек!",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun updateTitleText() {
        val m = secondsLeft / 60
        val s = secondsLeft % 60
        val timeStr = String.format("%02d:%02d", m, s)
        titleView?.text = if (isPowerOff) {
            "⏻  Телевизор будет выключен через $timeStr"
        } else {
            "🌙  Телевизор перейдёт в режим сна через $timeStr"
        }
    }

    fun hide() {
        mainHandler.post {
            mainHandler.removeCallbacks(tickRunnable)
            val v = rootView
            val wm = activeWm
            rootView = null
            activeWm = null
            titleView = null
            if (v != null && wm != null) {
                try {
                    wm.removeView(v)
                } catch (_: Exception) {
                }
            }
        }
    }
}
