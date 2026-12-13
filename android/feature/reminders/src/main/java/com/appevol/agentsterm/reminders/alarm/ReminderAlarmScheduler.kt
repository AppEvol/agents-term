package com.appevol.agentsterm.reminders.alarm

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.edit
import com.appevol.agentsterm.data.AlertType
import com.appevol.agentsterm.data.NoteStatus
import com.appevol.agentsterm.data.ReminderNote
import com.appevol.agentsterm.reminders.ReminderAlarmScheduling
import com.appevol.agentsterm.reminders.ReminderScheduleEngine
import java.util.Objects

/**
 * Schedules and reconciles Android [AlarmManager] triggers for persisted reminders and alarms.
 *
 * Stores currently armed `(noteId, leadMinutes)` keys in SharedPreferences so deleted, completed,
 * or unscheduled notes have their [PendingIntent]s cancelled cleanly on every sync.
 */
class ReminderAlarmScheduler(
    private val context: Context,
) : ReminderAlarmScheduling {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun syncAlarms(notes: List<ReminderNote>, nowMs: Long) {
        val alarmManager = appContext.getSystemService(AlarmManager::class.java) ?: return
        val activeKeys = linkedSetOf<String>()

        for (note in notes) {
            if (note.status != NoteStatus.ACTIVE) continue
            val nextMs = ReminderScheduleEngine.nextEffectiveTriggerMs(note, nowMs) ?: continue

            activeKeys += entryKey(note.id, MAIN_LEAD_MINUTES)
            scheduleTrigger(
                alarmManager = alarmManager,
                noteId = note.id,
                triggerMs = nextMs,
                leadMinutes = MAIN_LEAD_MINUTES,
                alertType = note.alert.alertType,
            )

            val leads = note.alert.leadMinutes.asSequence().filter { it > 0 }.distinct()
            for (leadMin in leads) {
                val leadTriggerMs = nextMs - leadMin * MILLIS_PER_MINUTE
                if (leadTriggerMs <= nowMs) continue
                activeKeys += entryKey(note.id, leadMin)
                scheduleTrigger(
                    alarmManager = alarmManager,
                    noteId = note.id,
                    triggerMs = leadTriggerMs,
                    leadMinutes = leadMin,
                    alertType = AlertType.NOTIFICATION,
                )
            }
        }

        val previousKeys = prefs.getStringSet(KEY_SCHEDULED_ENTRIES, emptySet()).orEmpty()
        for (staleKey in previousKeys) {
            if (staleKey !in activeKeys) {
                cancelEntryKey(alarmManager, staleKey)
            }
        }

        prefs.edit { putStringSet(KEY_SCHEDULED_ENTRIES, HashSet(activeKeys)) }
    }

    override fun cancelAlarm(noteId: String) {
        val alarmManager = appContext.getSystemService(AlarmManager::class.java) ?: return
        val previousKeys = prefs.getStringSet(KEY_SCHEDULED_ENTRIES, emptySet()).orEmpty()
        val remaining = HashSet<String>(previousKeys.size)
        val prefix = "$noteId$KEY_SEPARATOR"
        var cancelledMain = false

        for (key in previousKeys) {
            if (key.startsWith(prefix)) {
                cancelEntryKey(alarmManager, key)
                if (key == entryKey(noteId, MAIN_LEAD_MINUTES)) {
                    cancelledMain = true
                }
            } else {
                remaining += key
            }
        }

        if (!cancelledMain) {
            cancelPendingTrigger(alarmManager, noteId, MAIN_LEAD_MINUTES)
        }
        prefs.edit { putStringSet(KEY_SCHEDULED_ENTRIES, remaining) }
    }

    private fun scheduleTrigger(
        alarmManager: AlarmManager,
        noteId: String,
        triggerMs: Long,
        leadMinutes: Int,
        alertType: AlertType,
    ) {
        val pendingIntent = buildTriggerPendingIntent(noteId, triggerMs, leadMinutes, alertType)
        val canExact =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()

        if (alertType == AlertType.ALARM) {
            if (canExact) {
                try {
                    val showIntent = buildShowAlarmPendingIntent(noteId)
                    val clockInfo = AlarmManager.AlarmClockInfo(triggerMs, showIntent)
                    alarmManager.setAlarmClock(clockInfo, pendingIntent)
                    return
                } catch (_: SecurityException) {
                    // Exact alarm permission revoked between check and call; fall back gracefully.
                }
            }
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pendingIntent)
            return
        }

        if (canExact) {
            try {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerMs,
                    pendingIntent,
                )
                return
            } catch (_: SecurityException) {
                // Exact alarm permission revoked between check and call; fall back gracefully.
            }
        }
        alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pendingIntent)
    }

    private fun buildTriggerPendingIntent(
        noteId: String,
        triggerMs: Long,
        leadMinutes: Int,
        alertType: AlertType,
    ): PendingIntent {
        val intent =
            Intent(appContext, ReminderTriggerReceiver::class.java).apply {
                action = ReminderTriggerReceiver.ACTION_FIRE
                data = triggerUri(noteId, leadMinutes)
                putExtra(ReminderTriggerReceiver.EXTRA_NOTE_ID, noteId)
                putExtra(ReminderTriggerReceiver.EXTRA_TRIGGER_AT_MS, triggerMs)
                putExtra(ReminderTriggerReceiver.EXTRA_ALERT_TYPE, alertType.wireValue)
                putExtra(ReminderTriggerReceiver.EXTRA_LEAD_MINUTES, leadMinutes)
            }
        return PendingIntent.getBroadcast(
            appContext,
            triggerRequestCode(noteId, leadMinutes),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun buildShowAlarmPendingIntent(noteId: String): PendingIntent? {
        val openIntent = buildOpenNoteIntent(appContext, noteId) ?: return null
        return PendingIntent.getActivity(
            appContext,
            showRequestCode(noteId),
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun cancelEntryKey(alarmManager: AlarmManager, key: String) {
        val sepIndex = key.lastIndexOf(KEY_SEPARATOR)
        if (sepIndex <= 0) return
        val noteId = key.substring(0, sepIndex)
        val leadMinutes = key.substring(sepIndex + 1).toIntOrNull() ?: MAIN_LEAD_MINUTES
        cancelPendingTrigger(alarmManager, noteId, leadMinutes)
    }

    private fun cancelPendingTrigger(
        alarmManager: AlarmManager,
        noteId: String,
        leadMinutes: Int,
    ) {
        val intent =
            Intent(appContext, ReminderTriggerReceiver::class.java).apply {
                action = ReminderTriggerReceiver.ACTION_FIRE
                data = triggerUri(noteId, leadMinutes)
            }
        val existing =
            PendingIntent.getBroadcast(
                appContext,
                triggerRequestCode(noteId, leadMinutes),
                intent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
            )
        if (existing != null) {
            alarmManager.cancel(existing)
            existing.cancel()
        }
    }

    companion object {
        const val EXTRA_OPEN_NOTE_ID = "com.appevol.agentsterm.OPEN_NOTE_ID"

        private const val PREFS_NAME = "reminder_alarm_scheduler"
        private const val KEY_SCHEDULED_ENTRIES = "scheduled_entries"
        private const val KEY_SEPARATOR = ':'
        private const val MAIN_LEAD_MINUTES = 0
        private const val MILLIS_PER_MINUTE = 60_000L
        private const val POSITIVE_INT_MASK = 0x7FFF_FFFF

        /**
         * Builds a launch [Intent] for the host app carrying [EXTRA_OPEN_NOTE_ID], avoiding a
         * direct compile-time dependency from `:feature-reminders` onto `:app`'s `MainActivity`.
         */
        fun buildOpenNoteIntent(context: Context, noteId: String): Intent? {
            val launch =
                context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return null
            return launch.apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP,
                )
                putExtra(EXTRA_OPEN_NOTE_ID, noteId)
            }
        }

        internal fun triggerRequestCode(noteId: String, leadMinutes: Int = 0): Int =
            Objects.hash("trigger", noteId, leadMinutes) and POSITIVE_INT_MASK

        internal fun showRequestCode(noteId: String): Int =
            Objects.hash("show", noteId) and POSITIVE_INT_MASK

        internal fun triggerUri(noteId: String, leadMinutes: Int = 0): Uri =
            Uri.Builder()
                .scheme("agentsterm")
                .authority("reminder")
                .appendPath(noteId)
                .appendQueryParameter("lead", leadMinutes.toString())
                .build()

        private fun entryKey(noteId: String, leadMinutes: Int): String =
            "$noteId$KEY_SEPARATOR$leadMinutes"
    }
}
