package com.appevol.agentsterm.reminders.alarm

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import com.appevol.agentsterm.data.AlertConfig
import com.appevol.agentsterm.data.AlertType
import com.appevol.agentsterm.data.NoteStatus
import com.appevol.agentsterm.data.ReminderAckAction
import com.appevol.agentsterm.data.ReminderNote
import com.appevol.agentsterm.data.ReminderSchedule
import com.appevol.agentsterm.data.ScheduleRule
import com.appevol.agentsterm.reminders.ReminderMirrorStore
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReminderAlarmSchedulerTest {
    private lateinit var app: Application
    private lateinit var alarmManager: AlarmManager
    private lateinit var notificationManager: NotificationManager
    private lateinit var scheduler: ReminderAlarmScheduler
    private lateinit var mirrorStore: ReminderMirrorStore

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        alarmManager = app.getSystemService(AlarmManager::class.java)
        notificationManager = app.getSystemService(NotificationManager::class.java)
        scheduler = ReminderAlarmScheduler(app)
        mirrorStore = ReminderMirrorStore(ReminderMirrorStore.defaultDir(app))
        ReminderMirrorStore.defaultDir(app).deleteRecursively()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
    }

    @After
    fun tearDown() {
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        ReminderMirrorStore.defaultDir(app).deleteRecursively()
    }

    @Test
    fun syncAlarms_schedulesSetAlarmClock_forAlarmType() {
        val nowMs = utcMs(2026, 12, 13, 8, 0)
        val expectedTriggerMs = utcMs(2026, 12, 13, 9, 30)
        val note =
            dailyNote(
                id = "alarm-1",
                title = "Morning Standup",
                time = "09:30",
                alertType = AlertType.ALARM,
            )

        scheduler.syncAlarms(listOf(note), nowMs)

        val shadowAlarm = shadowOf(alarmManager)
        val nextClock = alarmManager.nextAlarmClock
        assertNotNull("Expected AlarmClockInfo to be registered", nextClock)
        assertEquals(expectedTriggerMs, nextClock!!.triggerTime)

        val scheduled = shadowAlarm.scheduledAlarms.single()
        assertEquals(expectedTriggerMs, scheduled.getTriggerAtMs())
        val operationIntent = scheduled.intent()
        assertEquals(ReminderTriggerReceiver.ACTION_FIRE, operationIntent.action)
        assertEquals(
            "alarm-1",
            operationIntent.getStringExtra(ReminderTriggerReceiver.EXTRA_NOTE_ID),
        )
        assertEquals(
            AlertType.ALARM.wireValue,
            operationIntent.getStringExtra(ReminderTriggerReceiver.EXTRA_ALERT_TYPE),
        )
    }

    @Test
    fun syncAlarms_fallsBackToInexact_whenExactAlarmDenied() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        val nowMs = utcMs(2026, 12, 13, 8, 0)
        val expectedTriggerMs = utcMs(2026, 12, 13, 9, 30)
        val alarmNote =
            dailyNote(
                id = "alarm-fallback",
                title = "Wake up",
                time = "09:30",
                alertType = AlertType.ALARM,
            )
        val notifNote =
            dailyNote(
                id = "notif-fallback",
                title = "Check deploy",
                time = "10:00",
                alertType = AlertType.NOTIFICATION,
            )

        scheduler.syncAlarms(listOf(alarmNote, notifNote), nowMs)

        val shadowAlarm = shadowOf(alarmManager)
        assertNull(
            "Should not call setAlarmClock when exact alarms are denied",
            alarmManager.nextAlarmClock,
        )
        assertEquals(2, shadowAlarm.scheduledAlarms.size)
        val alarmEntry =
            shadowAlarm.scheduledAlarms.first {
                it.intent().getStringExtra(ReminderTriggerReceiver.EXTRA_NOTE_ID) ==
                    "alarm-fallback"
            }
        assertEquals(expectedTriggerMs, alarmEntry.getTriggerAtMs())
        assertTrue(alarmEntry.isAllowWhileIdle())
        assertTrue(alarmEntry.getWindowLengthMs() != 0L)
    }

    @Test
    fun syncAlarms_schedulesExactNotificationAndLeadHeadsUp() {
        val nowMs = utcMs(2026, 12, 13, 8, 0)
        val mainTriggerMs = utcMs(2026, 12, 13, 9, 0)
        val lead15Ms = mainTriggerMs - 15 * 60_000L
        val note =
            dailyNote(
                id = "notif-lead",
                title = "Flight check-in",
                time = "09:00",
                alertType = AlertType.NOTIFICATION,
                // 120m lead is in the past (07:00 < 08:00) and should be skipped; 15m lead is in
                // the future.
                leadMinutes = listOf(15, 120),
            )

        scheduler.syncAlarms(listOf(note), nowMs)

        val scheduled = shadowOf(alarmManager).scheduledAlarms
        assertEquals(2, scheduled.size)

        val main = scheduled.single {
            it.intent().getIntExtra(ReminderTriggerReceiver.EXTRA_LEAD_MINUTES, -1) == 0
        }
        assertEquals(mainTriggerMs, main.getTriggerAtMs())
        assertTrue(main.isAllowWhileIdle())
        assertEquals(0L, main.getWindowLengthMs())

        val lead = scheduled.single {
            it.intent().getIntExtra(ReminderTriggerReceiver.EXTRA_LEAD_MINUTES, -1) == 15
        }
        assertEquals(lead15Ms, lead.getTriggerAtMs())
        assertEquals(
            AlertType.NOTIFICATION.wireValue,
            lead.intent().getStringExtra(ReminderTriggerReceiver.EXTRA_ALERT_TYPE),
        )
    }

    @Test
    fun syncAlarms_cancelsStaleAlarms_whenNoteDeletedOrCompleted() {
        val nowMs = utcMs(2026, 12, 13, 8, 0)
        val first =
            dailyNote(
                id = "note-a",
                title = "Note A",
                time = "09:00",
                alertType = AlertType.NOTIFICATION,
                leadMinutes = listOf(10),
            )
        val second =
            dailyNote(
                id = "note-b",
                title = "Note B",
                time = "10:00",
                alertType = AlertType.ALARM,
            )

        scheduler.syncAlarms(listOf(first, second), nowMs)
        assertEquals(3, shadowOf(alarmManager).scheduledAlarms.size)

        // Complete note-b and delete note-a.
        scheduler.syncAlarms(listOf(second.copy(status = NoteStatus.COMPLETED)), nowMs)
        assertTrue(
            "Expected all stale alarms to be cancelled",
            shadowOf(alarmManager).scheduledAlarms.isEmpty(),
        )
    }

    @Test
    fun rescheduleReceiver_rearmsMirrorNotes_onBootAndTimezoneChange() {
        val futureTriggerMs = System.currentTimeMillis() + 60 * 60_000L
        val note =
            ReminderNote(
                id = "boot-note",
                title = "Boot reminder",
                status = NoteStatus.ACTIVE,
                snoozedUntilMs = futureTriggerMs,
                alert = AlertConfig(alertType = AlertType.NOTIFICATION),
            )
        mirrorStore.saveNotes(listOf(note))

        val receiver = ReminderRescheduleReceiver()
        // Unknown action should be ignored.
        receiver.onReceive(app, Intent("com.example.UNRELATED_ACTION"))
        assertTrue(shadowOf(alarmManager).scheduledAlarms.isEmpty())

        // BOOT_COMPLETED arms from mirror store.
        receiver.onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertEquals(1, shadowOf(alarmManager).scheduledAlarms.size)
        assertEquals(
            futureTriggerMs,
            shadowOf(alarmManager).scheduledAlarms.single().getTriggerAtMs(),
        )

        // Clear alarms and verify TIMEZONE_CHANGED also re-arms.
        scheduler.cancelAlarm("boot-note")
        assertTrue(shadowOf(alarmManager).scheduledAlarms.isEmpty())

        receiver.onReceive(app, Intent(Intent.ACTION_TIMEZONE_CHANGED))
        assertEquals(1, shadowOf(alarmManager).scheduledAlarms.size)
        assertEquals(
            futureTriggerMs,
            shadowOf(alarmManager).scheduledAlarms.single().getTriggerAtMs(),
        )
    }

    @Test
    fun triggerReceiver_fireNotification_postsNotificationAndRearmsRecurring() {
        val note =
            dailyNote(
                id = "recur-1",
                title = "Take vitamins",
                body = "# Morning\n- Vitamin D",
                time = "09:00",
                alertType = AlertType.NOTIFICATION,
            )
        mirrorStore.saveNotes(listOf(note))

        val firedAtMs = System.currentTimeMillis()
        val fireIntent =
            Intent(app, ReminderTriggerReceiver::class.java).apply {
                action = ReminderTriggerReceiver.ACTION_FIRE
                putExtra(ReminderTriggerReceiver.EXTRA_NOTE_ID, "recur-1")
                putExtra(ReminderTriggerReceiver.EXTRA_TRIGGER_AT_MS, firedAtMs)
                putExtra(ReminderTriggerReceiver.EXTRA_ALERT_TYPE, AlertType.NOTIFICATION.wireValue)
                putExtra(ReminderTriggerReceiver.EXTRA_LEAD_MINUTES, 0)
            }

        ReminderTriggerReceiver().onReceive(app, fireIntent)

        val notifications = shadowOf(notificationManager).allNotifications
        assertEquals(1, notifications.size)
        val posted = notifications.single()
        assertEquals(ReminderChannels.CHANNEL_STANDARD, posted.channelId)
        assertEquals("Take vitamins", posted.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("Morning Vitamin D", posted.extras.getString(Notification.EXTRA_TEXT))
        assertEquals(2, posted.actions.size)
        assertTrue(posted.actions[0].title.toString().contains("Snooze"))
        assertEquals("Done", posted.actions[1].title.toString())

        // Next recurring trigger should be armed strictly after firedAtMs.
        val scheduled = shadowOf(alarmManager).scheduledAlarms
        assertEquals(1, scheduled.size)
        assertTrue(scheduled.single().getTriggerAtMs() > firedAtMs)
    }

    @Test
    fun triggerReceiver_fireAlarmLeadHeadsUp_postsStandardNotificationWithoutRingingService() {
        val note =
            dailyNote(
                id = "alarm-lead-fire",
                title = "Catch train",
                time = "07:00",
                alertType = AlertType.ALARM,
                leadMinutes = listOf(15),
            )
        mirrorStore.saveNotes(listOf(note))

        val firedAtMs = System.currentTimeMillis()
        val leadIntent =
            Intent(app, ReminderTriggerReceiver::class.java).apply {
                action = ReminderTriggerReceiver.ACTION_FIRE
                putExtra(ReminderTriggerReceiver.EXTRA_NOTE_ID, "alarm-lead-fire")
                putExtra(ReminderTriggerReceiver.EXTRA_TRIGGER_AT_MS, firedAtMs)
                putExtra(ReminderTriggerReceiver.EXTRA_ALERT_TYPE, AlertType.NOTIFICATION.wireValue)
                putExtra(ReminderTriggerReceiver.EXTRA_LEAD_MINUTES, 15)
            }

        ReminderTriggerReceiver().onReceive(app, leadIntent)

        assertNull(
            "Lead heads-up should not start AlarmRingingService",
            shadowOf(app).nextStartedService,
        )
        val posted = shadowOf(notificationManager).allNotifications.single()
        assertEquals(ReminderChannels.CHANNEL_STANDARD, posted.channelId)
        assertEquals("In 15m: Catch train", posted.extras.getString(Notification.EXTRA_TITLE))
    }

    @Test
    fun triggerReceiver_fireAlarm_startsAlarmRingingService() {
        val note =
            dailyNote(
                id = "alarm-fire",
                title = "Catch train",
                time = "07:00",
                alertType = AlertType.ALARM,
            )
        mirrorStore.saveNotes(listOf(note))

        val firedAtMs = System.currentTimeMillis()
        val fireIntent =
            Intent(app, ReminderTriggerReceiver::class.java).apply {
                action = ReminderTriggerReceiver.ACTION_FIRE
                putExtra(ReminderTriggerReceiver.EXTRA_NOTE_ID, "alarm-fire")
                putExtra(ReminderTriggerReceiver.EXTRA_TRIGGER_AT_MS, firedAtMs)
                putExtra(ReminderTriggerReceiver.EXTRA_ALERT_TYPE, AlertType.ALARM.wireValue)
                putExtra(ReminderTriggerReceiver.EXTRA_LEAD_MINUTES, 0)
            }

        ReminderTriggerReceiver().onReceive(app, fireIntent)

        val startedService = shadowOf(app).nextStartedService
        assertNotNull("Expected AlarmRingingService to be started", startedService)
        assertEquals(AlarmRingingService::class.java.name, startedService.component?.className)
        assertEquals(AlarmRingingService.ACTION_START, startedService.action)
        assertEquals("alarm-fire", startedService.getStringExtra(AlarmRingingService.EXTRA_NOTE_ID))
    }

    @Test
    fun triggerReceiver_offlineSnoozeAndDone_updateMirrorAndRearm() {
        val beforeSnoozeMs = System.currentTimeMillis()
        val futureDailyCal =
            Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
                timeInMillis = beforeSnoozeMs + 6 * 60 * 60_000L
            }
        val futureDailyTime =
            "%02d:%02d"
                .format(
                    Locale.US,
                    futureDailyCal.get(Calendar.HOUR_OF_DAY),
                    futureDailyCal.get(Calendar.MINUTE),
                )
        val note =
            dailyNote(
                    id = "ack-note",
                    title = "Stretch break",
                    time = futureDailyTime,
                    alertType = AlertType.NOTIFICATION,
                )
                .copy(lockedByTabId = "tab_agent_1")
        mirrorStore.saveNotes(listOf(note))

        val snoozeIntent =
            Intent(app, ReminderTriggerReceiver::class.java).apply {
                action = ReminderTriggerReceiver.ACTION_SNOOZE
                putExtra(ReminderTriggerReceiver.EXTRA_NOTE_ID, "ack-note")
                putExtra(ReminderTriggerReceiver.EXTRA_TRIGGER_AT_MS, beforeSnoozeMs)
                putExtra(ReminderTriggerReceiver.EXTRA_SNOOZE_MINUTES, 15)
            }
        ReminderTriggerReceiver().onReceive(app, snoozeIntent)

        val snoozedNote = mirrorStore.getNote("ack-note")
        assertNotNull(snoozedNote?.snoozedUntilMs)
        val expectedMinSnooze = beforeSnoozeMs + 14 * 60_000L
        assertTrue((snoozedNote?.snoozedUntilMs ?: 0L) >= expectedMinSnooze)
        assertEquals(1, mirrorStore.loadOutbox().size)
        assertEquals(ReminderAckAction.SNOOZE, mirrorStore.loadOutbox().first().request.action)

        val armedSnooze = shadowOf(alarmManager).scheduledAlarms.single()
        assertEquals(snoozedNote?.snoozedUntilMs, armedSnooze.getTriggerAtMs())

        // Dismiss clears the snooze and keeps the recurring schedule armed.
        val dismissIntent =
            Intent(app, ReminderTriggerReceiver::class.java).apply {
                action = ReminderTriggerReceiver.ACTION_DISMISS
                putExtra(ReminderTriggerReceiver.EXTRA_NOTE_ID, "ack-note")
                putExtra(ReminderTriggerReceiver.EXTRA_TRIGGER_AT_MS, beforeSnoozeMs)
            }
        ReminderTriggerReceiver().onReceive(app, dismissIntent)
        assertNull(mirrorStore.getNote("ack-note")?.snoozedUntilMs)
        assertEquals(2, mirrorStore.loadOutbox().size)
        assertEquals(ReminderAckAction.DISMISS, mirrorStore.loadOutbox().last().request.action)
        assertEquals(1, shadowOf(alarmManager).scheduledAlarms.size)

        // Now complete the reminder offline; alarm should be cancelled and note completed.
        val doneIntent =
            Intent(app, ReminderTriggerReceiver::class.java).apply {
                action = ReminderTriggerReceiver.ACTION_DONE
                putExtra(ReminderTriggerReceiver.EXTRA_NOTE_ID, "ack-note")
                putExtra(ReminderTriggerReceiver.EXTRA_TRIGGER_AT_MS, beforeSnoozeMs)
            }
        ReminderTriggerReceiver().onReceive(app, doneIntent)

        assertEquals(NoteStatus.COMPLETED, mirrorStore.getNote("ack-note")?.status)
        assertEquals(3, mirrorStore.loadOutbox().size)
        assertEquals(ReminderAckAction.COMPLETE, mirrorStore.loadOutbox().last().request.action)
        assertTrue(shadowOf(alarmManager).scheduledAlarms.isEmpty())
    }

    @Test
    fun channelsAndPermissions_configureChannelsAndReportStatus() {
        ReminderChannels.ensureChannels(app)
        val standard = notificationManager.getNotificationChannel(ReminderChannels.CHANNEL_STANDARD)
        val alarm = notificationManager.getNotificationChannel(ReminderChannels.CHANNEL_ALARM)
        assertNotNull(standard)
        assertNotNull(alarm)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, standard.importance)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, alarm.importance)
        assertNull("Alarm channel must be silent so AlarmRingingService owns audio", alarm.sound)

        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        val status = ReminderPermissions.check(app)
        assertFalse(status.exactAlarmsGranted)
        assertNotNull(ReminderPermissions.exactAlarmSettingsIntent(app).action)
        assertNotNull(ReminderPermissions.fullScreenIntentSettingsIntent(app).action)
        assertNotNull(ReminderPermissions.notificationSettingsIntent(app).action)
    }

    private fun dailyNote(
        id: String,
        title: String,
        time: String,
        alertType: AlertType,
        body: String = "",
        leadMinutes: List<Int> = emptyList(),
    ): ReminderNote =
        ReminderNote(
            id = id,
            title = title,
            body = body,
            status = NoteStatus.ACTIVE,
            schedule =
                ReminderSchedule(
                    timezone = "UTC",
                    rules = listOf(ScheduleRule.Daily(times = listOf(time))),
                ),
            alert =
                AlertConfig(
                    alertType = alertType,
                    snoozeMinutes = 10,
                    autoSilenceMinutes = 5,
                    vibrate = true,
                    leadMinutes = leadMinutes,
                ),
        )

    @Suppress("DEPRECATION") // Robolectric 4.16.1 has no non-deprecated PendingIntent getter yet.
    private fun ShadowAlarmManager.ScheduledAlarm.intent(): Intent = shadowOf(operation).savedIntent

    private fun utcMs(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        cal.clear()
        cal.set(year, month - 1, day, hour, minute, 0)
        return cal.timeInMillis
    }
}
