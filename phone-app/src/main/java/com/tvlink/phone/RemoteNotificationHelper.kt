package com.tvlink.phone

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

object RemoteNotificationHelper {

    private const val CHANNEL_ID = "remotetv_quick_remote"
    private const val NOTIF_ID = 2001

    fun showConnectedNotification(context: Context, tvTitle: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
        }
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Быстрый пульт Android TV",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Управление ТВ прямо из шторки уведомлений"
            }
            nm.createNotificationChannel(channel)
        }

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val contentPi = PendingIntent.getActivity(
            context,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        fun keyPi(reqCode: Int, key: String): PendingIntent {
            val i = Intent(context, RemoteNotificationReceiver::class.java).apply {
                action = RemoteNotificationReceiver.ACTION_REMOTE_KEY
                putExtra(RemoteNotificationReceiver.EXTRA_KEY, key)
            }
            return PendingIntent.getBroadcast(
                context,
                reqCode,
                i,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }

        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_app_icon)
            .setContentTitle("Пульт: $tvTitle")
            .setContentText("Быстрое управление Android TV")
            .setContentIntent(contentPi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, "↩ Назад", keyPi(101, "BACK"))
            .addAction(0, "⏯ Пауза", keyPi(102, "PLAY_PAUSE"))
            .addAction(0, "⌂ Домой", keyPi(103, "HOME"))
            .build()

        nm.notify(NOTIF_ID, notif)
    }

    fun cancel(context: Context) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTIF_ID)
        } catch (_: Exception) {
        }
    }
}
