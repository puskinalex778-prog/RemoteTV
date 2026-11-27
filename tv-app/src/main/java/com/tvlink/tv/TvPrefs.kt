package com.tvlink.tv

import android.content.Context
import android.os.Build
import kotlin.random.Random

object TvPrefs {
    const val UDP_DISCOVERY_PORT = 45890
    const val TCP_CONTROL_PORT = 45891
    const val HTTP_FILE_PORT = 45892

    private const val PREFS_NAME = "tvlink_tv_prefs"
    private const val KEY_PIN = "pin"
    private const val KEY_PIN_ENABLED = "pin_enabled"
    private const val KEY_AUTOSTART = "autostart"
    private const val KEY_TV_NAME = "tv_name"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getPin(context: Context): String {
        val p = prefs(context)
        var pin = p.getString(KEY_PIN, null)
        if (pin.isNullOrBlank() || pin.length != 4) {
            pin = generatePin()
            p.edit().putString(KEY_PIN, pin).apply()
        }
        return pin
    }

    fun regeneratePin(context: Context): String {
        val pin = generatePin()
        prefs(context).edit().putString(KEY_PIN, pin).apply()
        return pin
    }

    private fun generatePin(): String = Random.nextInt(1000, 10000).toString()

    fun isPinEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PIN_ENABLED, true)

    fun setPinEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_PIN_ENABLED, enabled).apply()
    }

    fun isAutoStartEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTOSTART, true)

    fun setAutoStartEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTOSTART, enabled).apply()
    }

    fun getTvName(context: Context): String {
        val saved = prefs(context).getString(KEY_TV_NAME, null)
        if (!saved.isNullOrBlank()) return saved
        val model = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android TV"
        val manufacturer = Build.MANUFACTURER?.takeIf { it.isNotBlank() } ?: ""
        return if (model.startsWith(manufacturer, ignoreCase = true)) {
            model
        } else {
            "$manufacturer $model".trim()
        }
    }
}
