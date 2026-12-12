package com.digitalbalance.app.services.boot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.digitalbalance.app.services.notifications.AlertScheduler

class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val action = intent?.action ?: return
        if (context == null) return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_TIMEZONE_CHANGED ||
            action == Intent.ACTION_TIME_CHANGED
        ) {
            AlertScheduler.scheduleAllWindows(context)
        }
    }
}
