package com.appevol.agentsterm.reminders.alarm

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.appevol.agentsterm.data.ReminderNote
import com.appevol.agentsterm.reminders.ReminderMirrorStore
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Foreground service that rings an alarm using looping `USAGE_ALARM` audio, continuous vibration, a
 * bounded partial wake lock, a full-screen intent to [AlarmRingingActivity], and a safety
 * auto-silence timer that posts a "Missed alarm" notification.
 */
class AlarmRingingService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var mediaPlayer: MediaPlayer? = null
    private var vibrator: Vibrator? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var autoSilenceJob: Job? = null
    private var activeNoteId: String? = null
    private var activeTriggerAtMs: Long = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startRinging(intent)
            ACTION_STOP -> stopRingingAndShutdown()
            else -> if (activeNoteId == null) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startRinging(intent: Intent) {
        val noteId = intent.getStringExtra(EXTRA_NOTE_ID)?.takeIf { it.isNotBlank() }
        if (noteId == null) {
            stopSelf()
            return
        }
        val triggerAtMs = intent.getLongExtra(EXTRA_TRIGGER_AT_MS, System.currentTimeMillis())
        val store = ReminderMirrorStore(ReminderMirrorStore.defaultDir(this))
        val note = store.getNote(noteId)

        ReminderChannels.ensureChannels(this)
        val notification = buildRingingNotification(noteId, triggerAtMs, note)
        val fgsType =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            } else {
                0
            }
        ServiceCompat.startForeground(this, FOREGROUND_NOTIFICATION_ID, notification, fgsType)

        releaseAlertResources()
        activeNoteId = noteId
        activeTriggerAtMs = triggerAtMs
        instance = this
        currentNoteId = noteId

        val autoSilenceMinutes =
            (note?.alert?.autoSilenceMinutes ?: DEFAULT_AUTO_SILENCE_MINUTES).coerceIn(
                MIN_AUTO_SILENCE_MINUTES,
                MAX_AUTO_SILENCE_MINUTES,
            )
        acquireWakeLock((autoSilenceMinutes + 1) * MILLIS_PER_MINUTE)
        startAlarmAudio()
        if (note?.alert?.vibrate != false) {
            startVibration()
        }
        scheduleAutoSilence(noteId, triggerAtMs, note, autoSilenceMinutes)
    }

    private fun buildRingingNotification(
        noteId: String,
        triggerAtMs: Long,
        note: ReminderNote?,
    ): Notification {
        val title = note?.title?.ifBlank { DEFAULT_ALARM_TITLE } ?: DEFAULT_ALARM_TITLE
        val snippet =
            ReminderTriggerReceiver.formatBodySnippet(note?.body.orEmpty()).ifBlank {
                "Alarm ringing"
            }
        val snoozeMinutes = (note?.alert?.snoozeMinutes ?: DEFAULT_SNOOZE_MINUTES).coerceAtLeast(1)
        val fullScreenIntent = buildAlarmActivityPendingIntent(noteId, triggerAtMs)

        return NotificationCompat.Builder(this, ReminderChannels.CHANNEL_ALARM)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle(title)
            .setContentText(snippet)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(fullScreenIntent)
            .setFullScreenIntent(fullScreenIntent, true)
            .addAction(
                0,
                "Dismiss",
                ReminderTriggerReceiver.ackPendingIntent(
                    this,
                    noteId,
                    triggerAtMs,
                    ReminderTriggerReceiver.ACTION_DISMISS,
                ),
            )
            .addAction(
                0,
                "Snooze ${snoozeMinutes}m",
                ReminderTriggerReceiver.ackPendingIntent(
                    this,
                    noteId,
                    triggerAtMs,
                    ReminderTriggerReceiver.ACTION_SNOOZE,
                    snoozeMinutes,
                ),
            )
            .build()
    }

    private fun buildAlarmActivityPendingIntent(noteId: String, triggerAtMs: Long): PendingIntent {
        val activityIntent = AlarmRingingActivity.createIntent(this, noteId, triggerAtMs)
        return PendingIntent.getActivity(
            this,
            FOREGROUND_NOTIFICATION_ID,
            activityIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun acquireWakeLock(timeoutMs: Long) {
        val powerManager = getSystemService(PowerManager::class.java) ?: return
        val lock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
        lock.setReferenceCounted(false)
        lock.acquire(timeoutMs)
        wakeLock = lock
    }

    private fun startAlarmAudio() {
        val uri =
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                ?: return
        val player = MediaPlayer()
        try {
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            player.setDataSource(this, uri)
            player.isLooping = true
            player.prepare()
            player.start()
            mediaPlayer = player
        } catch (_: IOException) {
            player.release()
        } catch (_: IllegalStateException) {
            player.release()
        } catch (_: SecurityException) {
            player.release()
        } catch (_: IllegalArgumentException) {
            player.release()
        }
    }

    private fun startVibration() {
        val resolvedVibrator = resolveVibrator() ?: return
        if (!resolvedVibrator.hasVibrator()) return
        vibrator = resolvedVibrator
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val effect = VibrationEffect.createWaveform(VIBRATION_PATTERN_MS, 0)
            val attrs = VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM)
            resolvedVibrator.vibrate(effect, attrs)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val effect = VibrationEffect.createWaveform(VIBRATION_PATTERN_MS, 0)
            val attrs =
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            @Suppress("DEPRECATION") // AudioAttributes overload is required on API 26-32.
            resolvedVibrator.vibrate(effect, attrs)
        } else {
            @Suppress("DEPRECATION") // Legacy waveform vibrate is required on API 24-25.
            resolvedVibrator.vibrate(VIBRATION_PATTERN_MS, 0)
        }
    }

    private fun resolveVibrator(): Vibrator? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION") // Direct Vibrator service is required below API 31.
            getSystemService(Vibrator::class.java)
        }

    private fun scheduleAutoSilence(
        noteId: String,
        triggerAtMs: Long,
        note: ReminderNote?,
        autoSilenceMinutes: Int,
    ) {
        autoSilenceJob?.cancel()
        autoSilenceJob = serviceScope.launch {
            delay(autoSilenceMinutes * MILLIS_PER_MINUTE)
            postMissedAlarmNotification(noteId, triggerAtMs, note)
            stopRingingAndShutdown()
        }
    }

    private fun postMissedAlarmNotification(
        noteId: String,
        triggerAtMs: Long,
        note: ReminderNote?,
    ) {
        ReminderChannels.ensureChannels(this)
        if (!ReminderTriggerReceiver.canPostNotifications(this)) return

        val title = note?.title?.ifBlank { DEFAULT_ALARM_TITLE } ?: DEFAULT_ALARM_TITLE
        val snoozeMinutes = (note?.alert?.snoozeMinutes ?: DEFAULT_SNOOZE_MINUTES).coerceAtLeast(1)
        val builder =
            NotificationCompat.Builder(this, ReminderChannels.CHANNEL_STANDARD)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("Missed alarm: $title")
                .setContentText("Auto-silenced after ringing")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setAutoCancel(true)
                .setWhen(triggerAtMs)
                .addAction(
                    0,
                    "Snooze ${snoozeMinutes}m",
                    ReminderTriggerReceiver.ackPendingIntent(
                        this,
                        noteId,
                        triggerAtMs,
                        ReminderTriggerReceiver.ACTION_SNOOZE,
                        snoozeMinutes,
                    ),
                )
                .addAction(
                    0,
                    "Done",
                    ReminderTriggerReceiver.ackPendingIntent(
                        this,
                        noteId,
                        triggerAtMs,
                        ReminderTriggerReceiver.ACTION_DONE,
                    ),
                )
        ReminderTriggerReceiver.openNotePendingIntent(this, noteId)?.let {
            builder.setContentIntent(it)
        }
        ReminderTriggerReceiver.notifyIfPermitted(
            this,
            ReminderTriggerReceiver.missedNotificationId(noteId),
            builder.build(),
        )
    }

    private fun releaseAlertResources() {
        autoSilenceJob?.cancel()
        autoSilenceJob = null
        mediaPlayer?.let { player ->
            runCatching { if (player.isPlaying) player.stop() }
            runCatching { player.release() }
        }
        mediaPlayer = null
        vibrator?.let { v -> runCatching { v.cancel() } }
        vibrator = null
        wakeLock?.let { lock ->
            if (lock.isHeld) {
                runCatching { lock.release() }
            }
        }
        wakeLock = null
    }

    private fun stopRingingAndShutdown() {
        releaseAlertResources()
        activeNoteId = null
        if (instance === this) {
            instance = null
            currentNoteId = null
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        serviceScope.cancel()
        releaseAlertResources()
        if (instance === this) {
            instance = null
            currentNoteId = null
        }
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.appevol.agentsterm.reminders.ALARM_START"
        const val ACTION_STOP = "com.appevol.agentsterm.reminders.ALARM_STOP"
        const val EXTRA_NOTE_ID = "note_id"
        const val EXTRA_TRIGGER_AT_MS = "trigger_at_ms"

        private const val FOREGROUND_NOTIFICATION_ID = 7601
        private const val DEFAULT_ALARM_TITLE = "Alarm"
        private const val DEFAULT_SNOOZE_MINUTES = 10
        private const val DEFAULT_AUTO_SILENCE_MINUTES = 10
        private const val MIN_AUTO_SILENCE_MINUTES = 1
        private const val MAX_AUTO_SILENCE_MINUTES = 30
        private const val MILLIS_PER_MINUTE = 60_000L
        private const val WAKE_LOCK_TAG = "agentsterm:alarm_ringing"
        private val VIBRATION_PATTERN_MS = longArrayOf(0L, 600L, 400L)

        @Volatile private var instance: AlarmRingingService? = null
        @Volatile
        var currentNoteId: String? = null
            private set

        fun startIntent(context: Context, noteId: String, triggerAtMs: Long): Intent =
            Intent(context, AlarmRingingService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_NOTE_ID, noteId)
                putExtra(EXTRA_TRIGGER_AT_MS, triggerAtMs)
            }

        /** Stops the active ringing alarm service if it matches [noteId] (or any alarm if null). */
        fun stop(context: Context, noteId: String? = null) {
            val appContext = context.applicationContext ?: context
            if (Looper.myLooper() == Looper.getMainLooper()) {
                stopOnMainThread(appContext, noteId)
            } else {
                Handler(Looper.getMainLooper()).post { stopOnMainThread(appContext, noteId) }
            }
        }

        private fun stopOnMainThread(context: Context, noteId: String?) {
            val running = instance
            if (running != null) {
                if (noteId == null || running.activeNoteId == noteId) {
                    running.stopRingingAndShutdown()
                }
                return
            }
            if (noteId == null || currentNoteId == noteId) {
                context.stopService(Intent(context, AlarmRingingService::class.java))
            }
        }
    }
}
