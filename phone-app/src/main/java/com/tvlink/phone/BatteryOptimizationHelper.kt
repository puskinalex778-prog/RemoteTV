package com.tvlink.phone

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import java.util.Locale

object BatteryOptimizationHelper {

    data class BrandHint(
        val brandTitle: String,
        val instruction: String
    )

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.isIgnoringBatteryOptimizations(context.packageName)
        } else {
            true
        }
    }

    fun getBrandHint(): BrandHint {
        val m = Build.MANUFACTURER.lowercase(Locale.ROOT)
        return when {
            m.contains("huawei") || m.contains("honor") -> BrandHint(
                brandTitle = "Huawei / Honor (EMUI / HarmonyOS)",
                instruction = "Чтобы трансляция экрана и веб-камера не обрывались в фоне: Настройки → Батарея → Запуск приложений → отключите автоуправление для RemoteTV и включите «Работа в фоне»."
            )
            m.contains("samsung") -> BrandHint(
                brandTitle = "Samsung (One UI)",
                instruction = "Чтобы трансляция не останавливалась при выключенном экране: Приложения → RemoteTV → Батарея → выберите «Не ограничено»."
            )
            m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") -> BrandHint(
                brandTitle = "Xiaomi / Redmi / POCO (MIUI / HyperOS)",
                instruction = "Включите «Автозапуск» для RemoteTV и в разделе «Контроль активности» выберите «Нет ограничений», чтобы игры не закрывали трансляцию."
            )
            m.contains("oppo") || m.contains("realme") || m.contains("oneplus") -> BrandHint(
                brandTitle = "Oppo / Realme / OnePlus",
                instruction = "Разрешите фоновую активность и автозапуск для RemoteTV в разделе «Батарея → Управление расходом заряда»."
            )
            m.contains("vivo") -> BrandHint(
                brandTitle = "Vivo",
                instruction = "Откройте «Батарея → Фоновое энергопотребление» и разрешите RemoteTV работать в фоне без ограничений."
            )
            else -> BrandHint(
                brandTitle = "Android — энергосбережение",
                instruction = "Выберите «Не ограничено» для RemoteTV в настройках батареи, чтобы трансляция экрана и веб-камера не отключались в играх."
            )
        }
    }

    fun openBestBatterySettings(context: Context) {
        val m = Build.MANUFACTURER.lowercase(Locale.ROOT)
        val candidates = mutableListOf<Intent>()

        if (m.contains("huawei") || m.contains("honor")) {
            candidates.add(Intent().apply {
                component = ComponentName(
                    "com.huawei.systemmanager",
                    "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
                )
            })
            candidates.add(Intent().apply {
                component = ComponentName(
                    "com.huawei.systemmanager",
                    "com.huawei.systemmanager.optimize.process.ProtectActivity"
                )
            })
        } else if (m.contains("xiaomi") || m.contains("redmi") || m.contains("poco")) {
            candidates.add(Intent().apply {
                component = ComponentName(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.autostart.AutoStartManagementActivity"
                )
            })
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            candidates.add(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:${context.packageName}")
            })
            candidates.add(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
        candidates.add(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
        })

        for (intent in candidates) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                return
            } catch (_: Exception) {
            }
        }
    }
}
