package com.appevol.agentsterm.reminders.alarm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build

/** Notification channels used by scheduled reminder notifications and full-screen alarms. */
object ReminderChannels {
    const val CHANNEL_STANDARD = "reminders_standard"
    const val CHANNEL_ALARM = "reminders_alarm"

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return

        val standard =
            NotificationChannel(
                    CHANNEL_STANDARD,
                    "Reminders",
                    NotificationManager.IMPORTANCE_HIGH,
                )
                .apply {
                    description = "Scheduled reminder notifications"
                    enableVibration(true)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }

        val alarm =
            NotificationChannel(
                    CHANNEL_ALARM,
                    "Alarms",
                    NotificationManager.IMPORTANCE_HIGH,
                )
                .apply {
                    description = "Full-screen reminder alarms"
                    // AlarmRingingService plays looping USAGE_ALARM audio and drives vibration.
                    setSound(null, null)
                    enableVibration(false)
                    setBypassDnd(true)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }

        manager.createNotificationChannel(standard)
        manager.createNotificationChannel(alarm)
    }
}
