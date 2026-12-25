package com.tvlink.phone

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class SavedTvEntry(
    val name: String,
    val ip: String,
    val pin: String
)

object PhonePrefs {
    private const val PREFS_NAME = "tvlink_phone_prefs"
    private const val KEY_LAST_IP = "last_ip"
    private const val KEY_LAST_PIN = "last_pin"
    private const val KEY_PIN_PREFIX = "pin_for_"
    private const val KEY_SENSITIVITY = "mouse_sensitivity"
    private const val KEY_HISTORY = "text_history"
    private const val KEY_PAIRED_PREFIX = "atv_paired_"
    private const val KEY_PROTO_PREFIX = "atv_proto_"

    fun getAtvProtocolForIp(context: Context, ip: String): Int =
        prefs(context).getInt(KEY_PROTO_PREFIX + ip.trim(), 0) // 0=auto, 1=v1, 2=v2

    fun setAtvProtocolForIp(context: Context, ip: String, proto: Int) {
        prefs(context).edit().putInt(KEY_PROTO_PREFIX + ip.trim(), proto).apply()
    }
    private const val KEY_MIRROR_QUALITY = "mirror_quality" // 0=Fast(480p), 1=Balanced(720p), 2=HD(1080p)
    private const val KEY_MIRROR_AUDIO = "mirror_audio"
    private const val KEY_MIRROR_H264 = "mirror_h264"
    private const val KEY_FAVORITE_APPS = "favorite_tv_apps"
    private const val KEY_SAVED_TVS = "saved_tvs"
    private const val KEY_BATTERY_HINT_DISMISSED = "battery_hint_dismissed"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isMirrorAudioEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_MIRROR_AUDIO, true)

    fun setMirrorAudioEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_MIRROR_AUDIO, enabled).apply()
    }

    fun isMirrorH264Enabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_MIRROR_H264, true)

    fun setMirrorH264Enabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_MIRROR_H264, enabled).apply()
    }

    fun isBatteryHintDismissed(context: Context): Boolean =
        prefs(context).getBoolean(KEY_BATTERY_HINT_DISMISSED, false)

    fun setBatteryHintDismissed(context: Context, dismissed: Boolean) {
        prefs(context).edit().putBoolean(KEY_BATTERY_HINT_DISMISSED, dismissed).apply()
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

    // ---- Saved TVs (Multi-TV quick switching) ----

    fun getSavedTvs(context: Context): List<SavedTvEntry> {
        val raw = prefs(context).getString(KEY_SAVED_TVS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val ip = o.optString("ip", "")
                    if (ip.isBlank()) continue
                    add(
                        SavedTvEntry(
                            name = o.optString("name", ip).ifBlank { ip },
                            ip = ip,
                            pin = o.optString("pin", "")
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveTvEntry(context: Context, name: String, ip: String, pin: String) {
        val cleanIp = ip.trim()
        if (cleanIp.isBlank()) return
        val list = getSavedTvs(context).toMutableList()
        list.removeAll { it.ip == cleanIp }
        list.add(0, SavedTvEntry(name.ifBlank { cleanIp }, cleanIp, pin.trim()))
        while (list.size > 8) list.removeAt(list.lastIndex)
        val arr = JSONArray()
        for (tv in list) {
            arr.put(JSONObject().apply {
                put("name", tv.name)
                put("ip", tv.ip)
                put("pin", tv.pin)
            })
        }
        prefs(context).edit().putString(KEY_SAVED_TVS, arr.toString()).apply()
    }

    // ---- Favorite Apps on Remote screen ----

    fun getFavoriteApps(context: Context): List<TvAppItem> {
        val raw = prefs(context).getString(KEY_FAVORITE_APPS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val pkg = o.optString("pkg", "")
                    if (pkg.isBlank()) continue
                    add(TvAppItem(name = o.optString("name", pkg), pkg = pkg))
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun isFavoriteApp(context: Context, pkg: String): Boolean =
        getFavoriteApps(context).any { it.pkg == pkg }

    fun toggleFavoriteApp(context: Context, app: TvAppItem): Boolean {
        val list = getFavoriteApps(context).toMutableList()
        val existed = list.removeAll { it.pkg == app.pkg }
        val added = !existed
        if (added) {
            list.add(0, app)
            while (list.size > 6) list.removeAt(list.lastIndex)
        }
        val arr = JSONArray()
        for (item in list) {
            arr.put(JSONObject().apply {
                put("name", item.name)
                put("pkg", item.pkg)
            })
        }
        prefs(context).edit().putString(KEY_FAVORITE_APPS, arr.toString()).apply()
        return added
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
