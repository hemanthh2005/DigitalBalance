package com.digitalbalance.app.services.notifications

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.digitalbalance.app.R
import com.digitalbalance.app.domain.model.AlertTypes
import com.digitalbalance.app.ui.MainActivity
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class NotificationHelper @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        const val CHANNEL_WELLBEING_ALERTS = "digitalbalance_wellbeing_alerts"
        const val CHANNEL_CHILD_SAFETY = "digitalbalance_child_safety"
        const val EXTRA_OPEN_NOTIFICATIONS = "OPEN_NOTIFICATIONS"
    }

    fun ensureChannelsCreated() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return

            val wellbeingChannel = NotificationChannel(
                CHANNEL_WELLBEING_ALERTS,
                "Wellbeing & Screen-Time Alerts",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Alerts when daily screen-time, social media usage, or pickup frequency exceeds limits."
            }

            val childSafetyChannel = NotificationChannel(
                CHANNEL_CHILD_SAFETY,
                "Child Safety Protection Events",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Notifications about Child Mode activation and protected-app access restrictions."
            }

            manager.createNotificationChannels(listOf(wellbeingChannel, childSafetyChannel))
        }
    }

    fun hasNotificationPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun postSystemNotification(
        notificationId: Int,
        title: String,
        message: String,
        type: String
    ): Boolean {
        ensureChannelsCreated()
        if (!hasNotificationPermission()) {
            return false
        }

        val channelId = if (type == AlertTypes.CHILD_MODE_EVENT) {
            CHANNEL_CHILD_SAFETY
        } else {
            CHANNEL_WELLBEING_ALERTS
        }

        val tapIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_NOTIFICATIONS, true)
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val priority = if (type == AlertTypes.CHILD_MODE_EVENT) {
            NotificationCompat.PRIORITY_HIGH
        } else {
            NotificationCompat.PRIORITY_DEFAULT
        }

        val notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(priority)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        return try {
            NotificationManagerCompat.from(context).notify(notificationId, notification)
            true
        } catch (_: SecurityException) {
            false
        }
    }
}
