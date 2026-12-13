package com.appevol.agentsterm.reminders.alarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.appevol.agentsterm.reminders.ReminderMirrorStore

/**
 * Re-arms all active reminder alarms from the local [ReminderMirrorStore] after device reboot,
 * clock/timezone changes, app updates, or exact-alarm permission changes.
 */
class ReminderRescheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in SUPPORTED_ACTIONS) return

        ReminderChannels.ensureChannels(context)
        val notes = ReminderMirrorStore(ReminderMirrorStore.defaultDir(context)).loadNotes()
        ReminderAlarmScheduler(context).syncAlarms(notes)
    }

    companion object {
        const val ACTION_EXACT_ALARM_PERMISSION_CHANGED =
            "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED"

        internal val SUPPORTED_ACTIONS: Set<String> =
            setOf(
                Intent.ACTION_BOOT_COMPLETED,
                Intent.ACTION_TIME_CHANGED,
                Intent.ACTION_TIMEZONE_CHANGED,
                Intent.ACTION_MY_PACKAGE_REPLACED,
                ACTION_EXACT_ALARM_PERMISSION_CHANGED,
            )
    }
}
