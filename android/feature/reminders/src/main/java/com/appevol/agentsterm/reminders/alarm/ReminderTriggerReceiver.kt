package com.appevol.agentsterm.reminders.alarm

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import com.appevol.agentsterm.data.AckReminderRequest
import com.appevol.agentsterm.data.AlertType
import com.appevol.agentsterm.data.NoteMediaKind
import com.appevol.agentsterm.data.NoteStatus
import com.appevol.agentsterm.data.ReminderAckAction
import com.appevol.agentsterm.data.ReminderNote
import com.appevol.agentsterm.reminders.ReminderMirrorStore
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Objects

/**
 * Handles scheduled reminder trigger broadcasts and offline notification actions (Dismiss, Snooze,
 * Done). Reads directly from [ReminderMirrorStore] so notifications, alarms, and recurrence
 * re-arming keep working even when the phone is disconnected from the VM.
 */
class ReminderTriggerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val noteId = intent.getStringExtra(EXTRA_NOTE_ID)?.takeIf { it.isNotBlank() } ?: return

        when (action) {
            ACTION_FIRE -> handleFire(context, intent, noteId)
            ACTION_DISMISS -> handleAck(context, intent, noteId, ReminderAckAction.DISMISS)
            ACTION_SNOOZE -> handleAck(context, intent, noteId, ReminderAckAction.SNOOZE)
            ACTION_DONE -> handleAck(context, intent, noteId, ReminderAckAction.COMPLETE)
        }
    }

    private fun handleFire(context: Context, intent: Intent, noteId: String) {
        val store = ReminderMirrorStore(ReminderMirrorStore.defaultDir(context))
        val scheduler = ReminderAlarmScheduler(context)
        val note = store.getNote(noteId)
        val nowMs = System.currentTimeMillis()
        if (note == null || note.status != NoteStatus.ACTIVE) {
            scheduler.syncAlarms(store.loadNotes(), nowMs)
            return
        }

        val leadMinutes = intent.getIntExtra(EXTRA_LEAD_MINUTES, 0).coerceAtLeast(0)
        val triggerAtMs = intent.getLongExtra(EXTRA_TRIGGER_AT_MS, nowMs)
        val requestedType =
            intent.getStringExtra(EXTRA_ALERT_TYPE)?.let(AlertType::fromWireValue)
                ?: note.alert.alertType
        val isAlarm = requestedType == AlertType.ALARM && leadMinutes == 0

        if (isAlarm) {
            val serviceIntent = AlarmRingingService.startIntent(context, noteId, triggerAtMs)
            ContextCompat.startForegroundService(context, serviceIntent)
        } else {
            postStandardNotification(context, store, note, triggerAtMs, leadMinutes)
        }

        // Advance past the fired trigger so recurring series immediately re-arm the next instant.
        val rearmNowMs = maxOf(nowMs, triggerAtMs + REARM_ADVANCE_MS)
        scheduler.syncAlarms(store.loadNotes(), rearmNowMs)
    }

    private fun handleAck(
        context: Context,
        intent: Intent,
        noteId: String,
        ackAction: ReminderAckAction,
    ) {
        val triggerAtMs = intent.getLongExtra(EXTRA_TRIGGER_AT_MS, 0L).takeIf { it > 0L }
        val snoozeMinutes =
            if (ackAction == ReminderAckAction.SNOOZE) {
                intent.getIntExtra(EXTRA_SNOOZE_MINUTES, DEFAULT_SNOOZE_MINUTES).coerceAtLeast(1)
            } else {
                null
            }
        performLocalAck(
            context = context,
            noteId = noteId,
            triggerAtMs = triggerAtMs,
            ackAction = ackAction,
            snoozeMinutes = snoozeMinutes,
        )
    }

    private fun postStandardNotification(
        context: Context,
        store: ReminderMirrorStore,
        note: ReminderNote,
        triggerAtMs: Long,
        leadMinutes: Int,
    ) {
        ReminderChannels.ensureChannels(context)
        if (!canPostNotifications(context)) return

        val baseTitle = note.title.ifBlank { DEFAULT_TITLE }
        val title = if (leadMinutes > 0) "In ${leadMinutes}m: $baseTitle" else baseTitle
        val snippet = formatBodySnippet(note.body)
        val thumbnail = decodeCachedImageThumbnail(store, note)
        val snoozeMinutes = note.alert.snoozeMinutes.coerceAtLeast(1)

        val builder =
            NotificationCompat.Builder(context, ReminderChannels.CHANNEL_STANDARD)
                .setSmallIcon(android.R.drawable.ic_popup_reminder)
                .setContentTitle(title)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setAutoCancel(true)
                .setWhen(triggerAtMs)
                .addAction(
                    0,
                    "Snooze ${snoozeMinutes}m",
                    ackPendingIntent(context, note.id, triggerAtMs, ACTION_SNOOZE, snoozeMinutes),
                )
                .addAction(
                    0,
                    "Done",
                    ackPendingIntent(context, note.id, triggerAtMs, ACTION_DONE),
                )

        if (snippet.isNotEmpty()) {
            builder.setContentText(snippet)
        }
        if (thumbnail != null) {
            builder
                .setLargeIcon(thumbnail)
                .setStyle(
                    NotificationCompat.BigPictureStyle()
                        .bigPicture(thumbnail)
                        .bigLargeIcon(null as Bitmap?),
                )
        } else if (snippet.isNotEmpty()) {
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(snippet))
        }

        openNotePendingIntent(context, note.id)?.let { builder.setContentIntent(it) }
        notifyIfPermitted(context, notificationId(note.id), builder.build())
    }

    companion object {
        const val ACTION_FIRE = "com.appevol.agentsterm.reminders.ACTION_FIRE"
        const val ACTION_DISMISS = "com.appevol.agentsterm.reminders.ACTION_DISMISS"
        const val ACTION_SNOOZE = "com.appevol.agentsterm.reminders.ACTION_SNOOZE"
        const val ACTION_DONE = "com.appevol.agentsterm.reminders.ACTION_DONE"

        const val EXTRA_NOTE_ID = "note_id"
        const val EXTRA_TRIGGER_AT_MS = "trigger_at_ms"
        const val EXTRA_ALERT_TYPE = "alert_type"
        const val EXTRA_LEAD_MINUTES = "lead_minutes"
        const val EXTRA_SNOOZE_MINUTES = "snooze_minutes"

        private const val DEFAULT_TITLE = "Reminder"
        private const val DEFAULT_SNOOZE_MINUTES = 10
        private const val MILLIS_PER_MINUTE = 60_000L
        private const val REARM_ADVANCE_MS = 1_000L
        private const val MAX_SNIPPET_CHARS = 160
        private const val MAX_THUMBNAIL_DIM_PX = 512
        private const val POSITIVE_INT_MASK = 0x7FFF_FFFF
        private const val NOTIFICATION_ID_OFFSET = 10_000

        /**
         * Applies a local dismiss/snooze/complete acknowledgement offline, stops any active alarm
         * service, clears posted notifications, and immediately re-arms remaining alarms.
         */
        internal fun performLocalAck(
            context: Context,
            noteId: String,
            triggerAtMs: Long?,
            ackAction: ReminderAckAction,
            snoozeMinutes: Int? = null,
        ) {
            AlarmRingingService.stop(context, noteId)
            val notifications = NotificationManagerCompat.from(context)
            notifications.cancel(notificationId(noteId))
            notifications.cancel(missedNotificationId(noteId))

            val nowMs = System.currentTimeMillis()
            val resolvedSnoozeMin =
                if (ackAction == ReminderAckAction.SNOOZE) {
                    (snoozeMinutes ?: DEFAULT_SNOOZE_MINUTES).coerceAtLeast(1)
                } else {
                    null
                }
            val snoozedUntilMs = resolvedSnoozeMin?.let { nowMs + it * MILLIS_PER_MINUTE }
            val request =
                AckReminderRequest(
                    action = ackAction,
                    triggeredAtMs = triggerAtMs,
                    snoozeMinutes = resolvedSnoozeMin,
                    snoozedUntilMs = snoozedUntilMs,
                )

            val store = ReminderMirrorStore(ReminderMirrorStore.defaultDir(context))
            store.applyLocalAck(noteId, request, nowMs)
            ReminderAlarmScheduler(context).syncAlarms(store.loadNotes(), nowMs)
        }

        internal fun ackPendingIntent(
            context: Context,
            noteId: String,
            triggerAtMs: Long,
            action: String,
            snoozeMinutes: Int? = null,
        ): PendingIntent {
            val intent =
                Intent(context, ReminderTriggerReceiver::class.java).apply {
                    this.action = action
                    data =
                        Uri.Builder()
                            .scheme("agentsterm")
                            .authority("reminder-ack")
                            .appendPath(noteId)
                            .appendPath(action)
                            .build()
                    putExtra(EXTRA_NOTE_ID, noteId)
                    putExtra(EXTRA_TRIGGER_AT_MS, triggerAtMs)
                    if (snoozeMinutes != null) {
                        putExtra(EXTRA_SNOOZE_MINUTES, snoozeMinutes)
                    }
                }
            val requestCode =
                Objects.hash("ack", noteId, action, snoozeMinutes ?: 0) and POSITIVE_INT_MASK
            return PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        internal fun openNotePendingIntent(context: Context, noteId: String): PendingIntent? {
            val openIntent =
                ReminderAlarmScheduler.buildOpenNoteIntent(context, noteId) ?: return null
            val requestCode = Objects.hash("open", noteId) and POSITIVE_INT_MASK
            return PendingIntent.getActivity(
                context,
                requestCode,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        internal fun notificationId(noteId: String): Int =
            NOTIFICATION_ID_OFFSET + ((noteId.hashCode() and POSITIVE_INT_MASK) % 100_000)

        internal fun missedNotificationId(noteId: String): Int =
            NOTIFICATION_ID_OFFSET + 100_000 + ((noteId.hashCode() and POSITIVE_INT_MASK) % 100_000)

        internal fun canPostNotifications(context: Context): Boolean {
            if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        }

        internal fun notifyIfPermitted(
            context: Context,
            id: Int,
            notification: android.app.Notification,
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted =
                    ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.POST_NOTIFICATIONS,
                    ) == PackageManager.PERMISSION_GRANTED
                if (!granted) return
            }
            NotificationManagerCompat.from(context).notify(id, notification)
        }

        internal fun formatBodySnippet(body: String, maxChars: Int = MAX_SNIPPET_CHARS): String {
            val collapsed =
                body
                    .lineSequence()
                    .map { line ->
                        line.trim().trimStart('#', '-', '*', '>').trim()
                    }
                    .filter { it.isNotEmpty() }
                    .joinToString(" ")
                    .replace(Regex("\\s+"), " ")
                    .trim()
            if (collapsed.length <= maxChars) return collapsed
            return collapsed.take(maxChars - 1).trimEnd() + "\u2026"
        }

        internal fun decodeCachedImageThumbnail(
            store: ReminderMirrorStore,
            note: ReminderNote,
        ): Bitmap? {
            val imageItem = note.media.firstOrNull { it.kind == NoteMediaKind.IMAGE } ?: return null
            val file = store.mediaFile(imageItem.id) ?: return null
            return decodeScaledBitmap(file, MAX_THUMBNAIL_DIM_PX)
        }

        internal fun decodeScaledBitmap(file: File, maxDimensionPx: Int): Bitmap? {
            if (!file.isFile || file.length() <= 0L) return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            val sampleSize =
                computeSampleSize(bounds.outWidth, bounds.outHeight, maxDimensionPx) ?: return null
            val decodeOptions = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val decoded = BitmapFactory.decodeFile(file.absolutePath, decodeOptions) ?: return null
            val rotation = runCatching {
                exifRotationDegrees(ExifInterface(file.absolutePath))
            }
                .getOrDefault(0)
            return rotateBitmap(decoded, rotation)
        }

        internal fun decodeScaledBitmap(bytes: ByteArray, maxDimensionPx: Int): Bitmap? {
            if (bytes.isEmpty()) return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val sampleSize =
                computeSampleSize(bounds.outWidth, bounds.outHeight, maxDimensionPx) ?: return null
            val decodeOptions = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val decoded =
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions) ?: return null
            val rotation = runCatching {
                exifRotationDegrees(ExifInterface(ByteArrayInputStream(bytes)))
            }
                .getOrDefault(0)
            return rotateBitmap(decoded, rotation)
        }

        private fun computeSampleSize(
            rawWidth: Int,
            rawHeight: Int,
            maxDimensionPx: Int,
        ): Int? {
            if (rawWidth <= 0 || rawHeight <= 0) return null
            var sampleSize = 1
            while (
                rawWidth / sampleSize > maxDimensionPx || rawHeight / sampleSize > maxDimensionPx
            ) {
                sampleSize *= 2
            }
            return sampleSize
        }

        private fun exifRotationDegrees(exif: ExifInterface): Int =
            when (
                exif.getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            ) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }

        private fun rotateBitmap(bitmap: Bitmap, degrees: Int): Bitmap {
            if (degrees == 0) return bitmap
            val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
            return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }
    }
}
