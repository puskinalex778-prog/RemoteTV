package com.tvlink.phone

import android.content.Context
import org.json.JSONArray

object PhonePrefs {
    private const val PREFS_NAME = "tvlink_phone_prefs"
    private const val KEY_LAST_IP = "last_ip"
    private const val KEY_LAST_PIN = "last_pin"
    private const val KEY_PIN_PREFIX = "pin_for_"
    private const val KEY_SENSITIVITY = "mouse_sensitivity"
    private const val KEY_HISTORY = "text_history"
    private const val KEY_PAIRED_PREFIX = "atv_paired_"
    private const val KEY_MIRROR_QUALITY = "mirror_quality" // 0=Fast(480p), 1=Balanced(720p), 2=HD(1080p)
    private const val KEY_MIRROR_AUDIO = "mirror_audio"

    fun isMirrorAudioEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_MIRROR_AUDIO, true)

    fun setMirrorAudioEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_MIRROR_AUDIO, enabled).apply()
    }

    fun isPairedForIp(context: Context, ip: String): Boolean =
        prefs(context).getBoolean(KEY_PAIRED_PREFIX + ip.trim(), false)

    fun setPairedForIp(context: Context, ip: String, paired: Boolean) {
        prefs(context).edit().putBoolean(KEY_PAIRED_PREFIX + ip.trim(), paired).apply()
    }

    fun getMirrorQuality(context: Context): Int =
        prefs(context).getInt(KEY_MIRROR_QUALITY, 1).coerceIn(0, 2)

    fun setMirrorQuality(context: Context, quality: Int) {
        prefs(context).edit().putInt(KEY_MIRROR_QUALITY, quality.coerceIn(0, 2)).apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getLastIp(context: Context): String =
        prefs(context).getString(KEY_LAST_IP, "") ?: ""

    fun getLastPin(context: Context): String =
        prefs(context).getString(KEY_LAST_PIN, "") ?: ""

    fun getPinForIp(context: Context, ip: String): String =
        prefs(context).getString(KEY_PIN_PREFIX + ip, null) ?: getLastPin(context)

    fun saveConnection(context: Context, ip: String, pin: String) {
        prefs(context).edit()
            .putString(KEY_LAST_IP, ip)
            .putString(KEY_LAST_PIN, pin)
            .putString(KEY_PIN_PREFIX + ip, pin)
            .apply()
    }

    fun getSensitivity(context: Context): Float =
        prefs(context).getFloat(KEY_SENSITIVITY, 2.0f).coerceIn(0.5f, 4.5f)

    fun setSensitivity(context: Context, value: Float) {
        prefs(context).edit().putFloat(KEY_SENSITIVITY, value.coerceIn(0.5f, 4.5f)).apply()
    }

    fun getHistory(context: Context): List<String> {
        val raw = prefs(context).getString(KEY_HISTORY, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val s = arr.optString(i, "")
                    if (s.isNotBlank()) add(s)
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun addHistory(context: Context, text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        val list = getHistory(context).toMutableList()
        list.remove(trimmed)
        list.add(0, trimmed)
        while (list.size > 15) {
            list.removeAt(list.lastIndex)
        }
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        prefs(context).edit().putString(KEY_HISTORY, arr.toString()).apply()
    }
}
