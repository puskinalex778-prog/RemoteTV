package com.tvlink.tv

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast

/**
 * Displays a sleek cinema-style overlay notification banner on top of any Android TV app
 * without interrupting video playback (falls back to Toast if overlay unavailable).
 */
object TvBannerOverlay {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var currentBanner: TextView? = null
    private var activeWm: WindowManager? = null
    private val dismissRunnable = Runnable { removeBanner() }

    fun show(context: Context, text: String) {
        val msg = text.trim()
        if (msg.isEmpty()) return

        mainHandler.post {
            removeBanner()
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
                Toast.makeText(context.applicationContext, "💬 $msg", Toast.LENGTH_LONG).show()
                return@post
            }

            try {
                val wm = hostContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val tv = TextView(hostContext).apply {
                    this.text = "💬  $msg"
                    textSize = 22f
                    setTextColor(Color.WHITE)
                    setPadding(44, 24, 44, 24)
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#E60F172A"))
                        setStroke(4, Color.parseColor("#38BDF8"))
                        cornerRadius = 28f
                    }
                    elevation = 12f
                }

                val lp = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    windowType,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    y = 48
                }

                wm.addView(tv, lp)
                currentBanner = tv
                activeWm = wm
                mainHandler.postDelayed(dismissRunnable, 8000L)
            } catch (_: Exception) {
                Toast.makeText(context.applicationContext, "💬 $msg", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun removeBanner() {
        mainHandler.removeCallbacks(dismissRunnable)
        val view = currentBanner
        val wm = activeWm
        currentBanner = null
        activeWm = null
        if (view != null && wm != null) {
            try {
                wm.removeView(view)
            } catch (_: Exception) {
            }
        }
    }
}
