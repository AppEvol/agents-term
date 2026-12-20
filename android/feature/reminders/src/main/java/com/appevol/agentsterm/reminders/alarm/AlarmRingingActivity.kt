package com.appevol.agentsterm.reminders.alarm

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.data.ReminderAckAction
import com.appevol.agentsterm.data.ReminderNote
import com.appevol.agentsterm.reminders.ReminderMirrorStore
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import com.appevol.agentsterm.ui.theme.themedCorner
import com.appevol.agentsterm.ui.theme.verticalFadingEdges
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Full-screen lock-screen alarm screen launched via [AlarmRingingService]'s full-screen intent.
 * Displays a live clock, note title/snippet/thumbnail, and Clock-style Dismiss, Snooze, Done, and
 * Open Note controls.
 */
class AlarmRingingActivity : ComponentActivity() {
    private var activeNoteId by mutableStateOf("")
    private var activeTriggerAtMs by mutableLongStateOf(0L)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureLockScreenWindow()
        enableEdgeToEdge()
        readIntent(intent)

        setContent {
            AgentsTermTheme {
                AlarmRingingHost(
                    noteId = activeNoteId,
                    onDismiss = ::handleDismiss,
                    onSnooze = ::handleSnooze,
                    onDone = ::handleDone,
                    onOpenNote = ::handleOpenNote,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        readIntent(intent)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            handleDismiss()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun configureLockScreenWindow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION") // Window flags are required on API 24-26 for lock-screen wake.
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun readIntent(intent: Intent?) {
        activeNoteId = intent?.getStringExtra(EXTRA_NOTE_ID).orEmpty()
        activeTriggerAtMs =
            intent?.getLongExtra(EXTRA_TRIGGER_AT_MS, System.currentTimeMillis())
                ?: System.currentTimeMillis()
    }

    private fun handleDismiss() {
        val noteId = activeNoteId
        if (noteId.isNotBlank()) {
            ReminderTriggerReceiver.performLocalAck(
                context = this,
                noteId = noteId,
                triggerAtMs = activeTriggerAtMs,
                ackAction = ReminderAckAction.DISMISS,
            )
        } else {
            AlarmRingingService.stop(this)
        }
        finish()
    }

    private fun handleSnooze(minutes: Int) {
        val noteId = activeNoteId
        if (noteId.isNotBlank()) {
            ReminderTriggerReceiver.performLocalAck(
                context = this,
                noteId = noteId,
                triggerAtMs = activeTriggerAtMs,
                ackAction = ReminderAckAction.SNOOZE,
                snoozeMinutes = minutes,
            )
        } else {
            AlarmRingingService.stop(this)
        }
        finish()
    }

    private fun handleDone() {
        val noteId = activeNoteId
        if (noteId.isNotBlank()) {
            ReminderTriggerReceiver.performLocalAck(
                context = this,
                noteId = noteId,
                triggerAtMs = activeTriggerAtMs,
                ackAction = ReminderAckAction.COMPLETE,
            )
        } else {
            AlarmRingingService.stop(this)
        }
        finish()
    }

    private fun handleOpenNote() {
        val noteId = activeNoteId
        if (noteId.isNotBlank()) {
            ReminderTriggerReceiver.performLocalAck(
                context = this,
                noteId = noteId,
                triggerAtMs = activeTriggerAtMs,
                ackAction = ReminderAckAction.DISMISS,
            )
            ReminderAlarmScheduler.buildOpenNoteIntent(this, noteId)?.let { openIntent ->
                startActivity(openIntent)
            }
        } else {
            AlarmRingingService.stop(this)
        }
        finish()
    }

    @Composable
    private fun AlarmRingingHost(
        noteId: String,
        onDismiss: () -> Unit,
        onSnooze: (Int) -> Unit,
        onDone: () -> Unit,
        onOpenNote: () -> Unit,
    ) {
        var note by remember(noteId) { mutableStateOf<ReminderNote?>(null) }
        var thumbnail by remember(noteId) { mutableStateOf<Bitmap?>(null) }
        var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

        LaunchedEffect(noteId) {
            if (noteId.isBlank()) return@LaunchedEffect
            val loaded =
                withContext(Dispatchers.IO) {
                    val store =
                        ReminderMirrorStore(ReminderMirrorStore.defaultDir(applicationContext))
                    val found = store.getNote(noteId)
                    val bitmap = found?.let {
                        ReminderTriggerReceiver.decodeCachedImageThumbnail(store, it)
                    }
                    found to bitmap
                }
            note = loaded.first
            thumbnail = loaded.second
        }

        LaunchedEffect(Unit) {
            while (true) {
                nowMs = System.currentTimeMillis()
                delay(CLOCK_TICK_MS)
            }
        }

        AlarmRingingContent(
            nowMs = nowMs,
            note = note,
            thumbnail = thumbnail,
            onDismiss = onDismiss,
            onSnooze = onSnooze,
            onDone = onDone,
            onOpenNote = onOpenNote,
        )
    }

    companion object {
        const val EXTRA_NOTE_ID = "note_id"
        const val EXTRA_TRIGGER_AT_MS = "trigger_at_ms"

        private const val CLOCK_TICK_MS = 1_000L

        fun createIntent(context: Context, noteId: String, triggerAtMs: Long): Intent =
            Intent(context, AlarmRingingActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION)
                putExtra(EXTRA_NOTE_ID, noteId)
                putExtra(EXTRA_TRIGGER_AT_MS, triggerAtMs)
            }
    }
}

private const val DEFAULT_SNOOZE_MINUTES = 10
private const val SNOOZE_LONG_MINUTES = 30
private const val MAX_SNOOZE_MINUTES = 24 * 60
private const val MAX_ALARM_SNIPPET_CHARS = 240

internal fun resolveSnoozeOptionsMinutes(configuredSnoozeMinutes: Int?): Pair<Int, Int?> {
    val primary =
        (configuredSnoozeMinutes ?: DEFAULT_SNOOZE_MINUTES).coerceIn(1, MAX_SNOOZE_MINUTES)
    val secondary =
        when {
            primary < SNOOZE_LONG_MINUTES -> SNOOZE_LONG_MINUTES
            primary < MAX_SNOOZE_MINUTES -> (primary * 2).coerceAtMost(MAX_SNOOZE_MINUTES)
            else -> null
        }
    return primary to secondary
}

@Composable
internal fun AlarmRingingContent(
    nowMs: Long,
    note: ReminderNote?,
    thumbnail: Bitmap?,
    onDismiss: () -> Unit,
    onSnooze: (Int) -> Unit,
    onDone: () -> Unit,
    onOpenNote: () -> Unit,
) {
    val timeText =
        remember(nowMs / 1_000L) {
            SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(nowMs))
        }
    val dateText =
        remember(nowMs / 60_000L) {
            SimpleDateFormat("EEE, MMM d", Locale.getDefault()).format(Date(nowMs))
        }
    val title = note?.title?.ifBlank { "Alarm" } ?: "Alarm"
    val snippet =
        remember(note?.body) {
            ReminderTriggerReceiver.formatBodySnippet(
                note?.body.orEmpty(),
                maxChars = MAX_ALARM_SNIPPET_CHARS,
            )
        }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
        contentColor = MaterialTheme.colorScheme.onBackground,
    ) {
        Column(
            modifier = Modifier.fillMaxSize().systemBarsPadding().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            val contentScrollState = rememberScrollState()
            Column(
                modifier =
                    Modifier.weight(1f)
                        .verticalFadingEdges(contentScrollState)
                        .verticalScroll(contentScrollState),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Notifications,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(24.dp),
                    )
                    Text(
                        text = "ALARM",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Spacer(Modifier.height(12.dp))
                Text(
                    text = timeText,
                    style = MaterialTheme.typography.displayLarge,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = dateText,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(28.dp))
                Text(
                    text = title,
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                if (snippet.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = snippet,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        maxLines = 5,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (thumbnail != null) {
                    Spacer(Modifier.height(16.dp))
                    Image(
                        bitmap = thumbnail.asImageBitmap(),
                        contentDescription = title,
                        contentScale = ContentScale.Crop,
                        modifier =
                            Modifier.fillMaxWidth()
                                .heightIn(max = 180.dp)
                                .clip(themedCorner(16.dp)),
                    )
                }
            }

            AlarmActionButtons(
                snoozeMinutes = note?.alert?.snoozeMinutes,
                onDismiss = onDismiss,
                onSnooze = onSnooze,
                onDone = onDone,
                onOpenNote = onOpenNote,
            )
        }
    }
}

@Composable
private fun AlarmActionButtons(
    snoozeMinutes: Int?,
    onDismiss: () -> Unit,
    onSnooze: (Int) -> Unit,
    onDone: () -> Unit,
    onOpenNote: () -> Unit,
) {
    val (primarySnooze, secondarySnooze) = resolveSnoozeOptionsMinutes(snoozeMinutes)
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Button(
            onClick = onDismiss,
            modifier = Modifier.fillMaxWidth().height(56.dp),
            colors =
                ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
        ) {
            Icon(imageVector = Icons.Rounded.Close, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(text = "Dismiss", style = MaterialTheme.typography.titleMedium)
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            FilledTonalButton(
                onClick = { onSnooze(primarySnooze) },
                modifier = Modifier.weight(1f).height(50.dp),
            ) {
                Icon(
                    imageVector = AppIcons.Schedule,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(text = "Snooze +${primarySnooze}m")
            }
            if (secondarySnooze != null) {
                FilledTonalButton(
                    onClick = { onSnooze(secondarySnooze) },
                    modifier = Modifier.weight(1f).height(50.dp),
                ) {
                    Icon(
                        imageVector = AppIcons.Schedule,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(text = "Snooze +${secondarySnooze}m")
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedButton(
                onClick = onDone,
                modifier = Modifier.weight(1f).height(48.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(text = "Done")
            }
            OutlinedButton(
                onClick = onOpenNote,
                modifier = Modifier.weight(1f).height(48.dp),
            ) {
                Icon(
                    imageVector = AppIcons.OpenInNew,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(text = "Open Note")
            }
        }
    }
}
