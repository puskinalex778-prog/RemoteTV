package com.tvlink.phone

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class RemoteNotificationReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_REMOTE_KEY = "com.tvlink.phone.ACTION_REMOTE_KEY"
        const val EXTRA_KEY = "key"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == ACTION_REMOTE_KEY) {
            val key = intent.getStringExtra(EXTRA_KEY) ?: return
            if (TvClient.isAnyRemoteConnected()) {
                TvClient.sendKey(key)
            }
        }
    }
}
