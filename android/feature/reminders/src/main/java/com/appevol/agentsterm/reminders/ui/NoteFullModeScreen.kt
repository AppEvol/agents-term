package com.appevol.agentsterm.reminders.ui

import android.content.ActivityNotFoundException
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DateRange
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.appevol.agentsterm.core.ui.R as CoreUiR
import com.appevol.agentsterm.data.AlertConfig
import com.appevol.agentsterm.data.AlertType
import com.appevol.agentsterm.data.NoteMediaItem
import com.appevol.agentsterm.data.NoteMediaKind
import com.appevol.agentsterm.data.NoteStatus
import com.appevol.agentsterm.data.ReminderNote
import com.appevol.agentsterm.data.ReminderSchedule
import com.appevol.agentsterm.data.ScheduleRule
import com.appevol.agentsterm.data.Weekday
import com.appevol.agentsterm.feature.reminders.R
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.markdown.MarkdownText
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.StripFadeLength
import com.appevol.agentsterm.ui.theme.ThemedAlertDialog
import com.appevol.agentsterm.ui.theme.ThemedButton
import com.appevol.agentsterm.ui.theme.ThemedFilterChip
import com.appevol.agentsterm.ui.theme.ThemedOutlinedButton
import com.appevol.agentsterm.ui.theme.ThemedTextButton
import com.appevol.agentsterm.ui.theme.ThemedTextField
import com.appevol.agentsterm.ui.theme.horizontalFadingEdges
import com.appevol.agentsterm.ui.theme.themedCorner
import com.appevol.agentsterm.ui.theme.verticalFadingEdges
import java.io.File
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.delay

private val DATE_REGEX = Regex("""^\d{4}-\d{2}-\d{2}$""")
private val TIME_REGEX = Regex("""^([01]\d|2[0-3]):[0-5]\d$""")

enum class SimpleScheduleKind {
    NONE,
    ONCE,
    DAILY,
    WEEKLY,
}

@Immutable
data class NoteDraftEdit(
    val title: String,
    val body: String,
    val schedule: ReminderSchedule?,
    val alert: AlertConfig,
)

@Immutable
data class NoteFullModeState(
    val note: ReminderNote?,
    val isNewNote: Boolean = false,
    val lockedByTabTitle: String? = null,
    val isConnected: Boolean = true,
    val errorMessage: String? = null,
    val nowMs: Long = System.currentTimeMillis(),
)

@Immutable
data class NoteFullModeCallbacks(
    val onBack: () -> Unit = {},
    val onSave: (NoteDraftEdit) -> Unit = {},
    val onDelete: () -> Unit = {},
    val onComplete: () -> Unit = {},
    val onArchive: () -> Unit = {},
    val onReopen: () -> Unit = {},
    val onForkAgent: () -> Unit = {},
    val onJumpToLockedTab: (String) -> Unit = {},
    val onDetachFromTab: (String) -> Unit = {},
    val onAttachPhoto: (Uri) -> Unit = {},
    val onDeleteMedia: (String) -> Unit = {},
    val onOpenHtmlMedia: (NoteMediaItem) -> Unit = {},
    val onLoadMediaBytes: (suspend (noteId: String, mediaId: String) -> ByteArray?)? = null,
    val onResolveMediaFile: (String) -> File? = { null },
)

internal data class SimpleScheduleEditorState(
    val kind: SimpleScheduleKind,
    val date: String,
    val time: String,
    val days: Set<Weekday>,
    val alertType: AlertType,
    val timezone: String,
)

internal fun isSimpleSchedule(schedule: ReminderSchedule?): Boolean {
    if (schedule == null) return true
    val hasDateBounds = schedule.startDate != null || schedule.endDate != null
    val hasLimits = schedule.maxOccurrences != null || schedule.excludeDates.isNotEmpty()
    if (hasDateBounds || hasLimits) return false
    if (schedule.rules.size != 1) return false
    return when (val rule = schedule.rules.first()) {
        is ScheduleRule.Once -> true
        is ScheduleRule.Daily -> rule.interval == 1 && rule.times.size == 1
        is ScheduleRule.Weekly ->
            rule.interval == 1 && rule.times.size == 1 && rule.days.isNotEmpty()
        else -> false
    }
}

internal fun extractSimpleScheduleState(
    schedule: ReminderSchedule?,
    alert: AlertConfig,
    nowMs: Long,
): SimpleScheduleEditorState {
    val defaultDate =
        SimpleDateFormat("yyyy-MM-dd", Locale.US)
            .apply { timeZone = TimeZone.getDefault() }
            .format(Date(nowMs))
    val defaultTz = schedule?.timezone?.takeIf { it.isNotBlank() } ?: TimeZone.getDefault().id
    val base =
        SimpleScheduleEditorState(
            kind = SimpleScheduleKind.NONE,
            date = defaultDate,
            time = "09:00",
            days = setOf(Weekday.MON, Weekday.WED, Weekday.FRI),
            alertType = alert.alertType,
            timezone = defaultTz,
        )
    if (schedule == null || !isSimpleSchedule(schedule)) return base
    return when (val rule = schedule.rules.first()) {
        is ScheduleRule.Once ->
            base.copy(kind = SimpleScheduleKind.ONCE, date = rule.date, time = rule.time)
        is ScheduleRule.Daily ->
            base.copy(kind = SimpleScheduleKind.DAILY, time = rule.times.first())
        is ScheduleRule.Weekly ->
            base.copy(
                kind = SimpleScheduleKind.WEEKLY,
                days = rule.days.toSet(),
                time = rule.times.first(),
            )
        else -> base
    }
}

internal fun buildSimpleScheduleOrNull(editor: SimpleScheduleEditorState): ReminderSchedule? {
    val trimmedTime = editor.time.trim()
    val trimmedDate = editor.date.trim()
    return when (editor.kind) {
        SimpleScheduleKind.NONE -> null
        SimpleScheduleKind.ONCE -> {
            if (!DATE_REGEX.matches(trimmedDate) || !TIME_REGEX.matches(trimmedTime)) return null
            ReminderSchedule(
                timezone = editor.timezone,
                rules = listOf(ScheduleRule.Once(date = trimmedDate, time = trimmedTime)),
            )
        }
        SimpleScheduleKind.DAILY -> {
            if (!TIME_REGEX.matches(trimmedTime)) return null
            ReminderSchedule(
                timezone = editor.timezone,
                rules = listOf(ScheduleRule.Daily(times = listOf(trimmedTime), interval = 1)),
            )
        }
        SimpleScheduleKind.WEEKLY -> {
            if (!TIME_REGEX.matches(trimmedTime) || editor.days.isEmpty()) return null
            val orderedDays = Weekday.entries.filter { it in editor.days }
            ReminderSchedule(
                timezone = editor.timezone,
                rules =
                    listOf(
                        ScheduleRule.Weekly(
                            days = orderedDays,
                            times = listOf(trimmedTime),
                            interval = 1,
                        ),
                    ),
            )
        }
    }
}

internal fun isSimpleScheduleValid(editor: SimpleScheduleEditorState): Boolean =
    editor.kind == SimpleScheduleKind.NONE || buildSimpleScheduleOrNull(editor) != null

internal fun deriveEffectiveNoteTitle(title: String, body: String): String {
    val trimmedTitle = title.trim()
    if (trimmedTitle.isNotEmpty()) return trimmedTitle
    val cleanedFirstLine =
        body
            .lineSequence()
            .map { it.trim().trimStart('#', '-', '*', ' ').trim() }
            .firstOrNull { it.isNotEmpty() }
            ?: body.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
    return cleanedFirstLine.take(MAX_FALLBACK_TITLE_CHARS)
}

private const val MAX_FALLBACK_TITLE_CHARS = 120
private const val AUTOSAVE_DEBOUNCE_MS = 350L

private val SimpleScheduleEditorStateSaver =
    listSaver<SimpleScheduleEditorState, String>(
        save = { state ->
            listOf(
                state.kind.name,
                state.date,
                state.time,
                state.days.joinToString(",") { it.name },
                state.alertType.name,
                state.timezone,
            )
        },
        restore = { raw ->
            val days =
                raw[3]
                    .split(',')
                    .mapNotNull { token ->
                        token
                            .takeIf { it.isNotEmpty() }
                            ?.let { runCatching { Weekday.valueOf(it) }.getOrNull() }
                    }
                    .toSet()
            SimpleScheduleEditorState(
                kind = SimpleScheduleKind.valueOf(raw[0]),
                date = raw[1],
                time = raw[2],
                days = days,
                alertType = AlertType.valueOf(raw[4]),
                timezone = raw[5],
            )
        },
    )

/**
 * Full-screen reading & autosaving human editing view for a single note/reminder.
 *
 * All edits to unlocked notes autosave directly to the phone's permanent store (debounced while
 * typing, immediate on schedule/alert changes, and flushed on exit or before actions). When
 * `note.lockedByTabId != null`, displays a prominent tappable banner (*"Working in: <Tab>"*) plus a
 * Detach button and renders live-updating read-only Markdown.
 */
@Composable
fun NoteFullModeScreen(
    state: NoteFullModeState,
    callbacks: NoteFullModeCallbacks,
    modifier: Modifier = Modifier,
) {
    val note = state.note
    val lockTabId = note?.lockedByTabId
    val isLocked = lockTabId != null
    val canEdit = !isLocked

    var sessionNoteId by rememberSaveable { mutableStateOf(note?.id) }
    var wasLocked by remember { mutableStateOf(isLocked) }
    var title by rememberSaveable { mutableStateOf(note?.title.orEmpty()) }
    var body by rememberSaveable { mutableStateOf(note?.body.orEmpty()) }
    var keepComplexSchedule by rememberSaveable {
        mutableStateOf(note?.schedule != null && !isSimpleSchedule(note.schedule))
    }
    var simpleSchedule by
        rememberSaveable(stateSaver = SimpleScheduleEditorStateSaver) {
            mutableStateOf(
                extractSimpleScheduleState(
                    schedule = note?.schedule,
                    alert = note?.alert ?: AlertConfig(),
                    nowMs = state.nowMs,
                ),
            )
        }
    var hasAutosaved by remember { mutableStateOf(false) }
    var skipDisposeFlush by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }

    fun baselineDraftFor(source: ReminderNote?): NoteDraftEdit? {
        if (source == null) return null
        val effTitle = deriveEffectiveNoteTitle(source.title, source.body)
        if (effTitle.isEmpty()) return null
        return NoteDraftEdit(
            title = effTitle,
            body = source.body,
            schedule = source.schedule,
            alert = source.alert,
        )
    }

    var lastSavedDraft by remember { mutableStateOf(baselineDraftFor(note)) }

    // Preserve local text & focus when a newly created note transitions from null -> noteId, but
    // reload fields when switching to a different note or unlocking after an agent finishes.
    if (sessionNoteId == null && note != null) {
        sessionNoteId = note.id
    } else if (note != null && sessionNoteId != null && note.id != sessionNoteId) {
        sessionNoteId = note.id
        title = note.title
        body = note.body
        keepComplexSchedule = note.schedule != null && !isSimpleSchedule(note.schedule)
        simpleSchedule =
            extractSimpleScheduleState(
                schedule = note.schedule,
                alert = note.alert,
                nowMs = state.nowMs,
            )
        lastSavedDraft = baselineDraftFor(note)
        hasAutosaved = false
        skipDisposeFlush = false
    } else if (wasLocked && !isLocked && note != null) {
        title = note.title
        body = note.body
        keepComplexSchedule = note.schedule != null && !isSimpleSchedule(note.schedule)
        simpleSchedule =
            extractSimpleScheduleState(
                schedule = note.schedule,
                alert = note.alert,
                nowMs = state.nowMs,
            )
        lastSavedDraft = baselineDraftFor(note)
        hasAutosaved = false
    }
    wasLocked = isLocked

    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val noPickerMsg = stringResource(R.string.notes_full_no_photo_picker)
    val photoPicker =
        rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) callbacks.onAttachPhoto(uri)
        }

    fun buildDraft(
        draftTitle: String = title,
        draftBody: String = body,
        draftKeepComplex: Boolean = keepComplexSchedule,
        draftSimple: SimpleScheduleEditorState = simpleSchedule,
    ): NoteDraftEdit? {
        val effectiveTitle = deriveEffectiveNoteTitle(draftTitle, draftBody)
        if (effectiveTitle.isEmpty()) return null
        if (!draftKeepComplex && !isSimpleScheduleValid(draftSimple)) return null
        val resolvedSchedule =
            if (draftKeepComplex) note?.schedule else buildSimpleScheduleOrNull(draftSimple)
        val baseAlert = note?.alert ?: AlertConfig()
        val resolvedAlert =
            if (draftKeepComplex) baseAlert else baseAlert.copy(alertType = draftSimple.alertType)
        return NoteDraftEdit(
            title = effectiveTitle,
            body = draftBody,
            schedule = resolvedSchedule,
            alert = resolvedAlert,
        )
    }

    fun flushAutosave(
        draftTitle: String = title,
        draftBody: String = body,
        draftKeepComplex: Boolean = keepComplexSchedule,
        draftSimple: SimpleScheduleEditorState = simpleSchedule,
    ) {
        if (!canEdit || skipDisposeFlush) return
        val draft = buildDraft(draftTitle, draftBody, draftKeepComplex, draftSimple) ?: return
        if (draft == lastSavedDraft) return
        lastSavedDraft = draft
        hasAutosaved = true
        callbacks.onSave(draft)
    }

    val latestFlush by rememberUpdatedState { flushAutosave() }

    // Debounced autosave while typing title or body.
    LaunchedEffect(title, body, canEdit) {
        if (!canEdit) return@LaunchedEffect
        val draft = buildDraft() ?: return@LaunchedEffect
        if (draft == lastSavedDraft) return@LaunchedEffect
        delay(AUTOSAVE_DEBOUNCE_MS)
        latestFlush()
    }

    // Flush any pending keystrokes on backgrounding or leaving the editor.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                latestFlush()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            latestFlush()
        }
    }

    Column(
        modifier = modifier.fillMaxSize().imePadding().testTag("note_full_mode_screen"),
    ) {
        NoteFullModeTopBar(
            isNewNote = state.isNewNote && note == null,
            isLocked = isLocked,
            showSavedStatus = !isLocked && hasAutosaved,
            onBack = {
                flushAutosave()
                callbacks.onBack()
            },
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        if (lockTabId != null) {
            LockedNoteBanner(
                tabTitle = state.lockedByTabTitle ?: lockTabId,
                onJumpToTab = { callbacks.onJumpToLockedTab(lockTabId) },
                onDetach = { callbacks.onDetachFromTab(lockTabId) },
            )
        }

        val bodyScrollState = rememberScrollState()
        Column(
            modifier =
                Modifier.weight(1f)
                    .fillMaxWidth()
                    .verticalFadingEdges(bodyScrollState)
                    .verticalScroll(bodyScrollState)
                    .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (!state.errorMessage.isNullOrBlank()) {
                Surface(
                    shape = themedCorner(10.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth().testTag("note_full_error"),
                ) {
                    Text(
                        text = state.errorMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }

            if (isLocked) {
                NoteReadOnlyContent(
                    title = note.title,
                    body = note.body,
                )
            } else {
                ThemedTextField(
                    value = title,
                    onValueChange = { title = it },
                    enabled = canEdit,
                    singleLine = true,
                    label = { Text(stringResource(R.string.notes_full_title_label)) },
                    placeholder = { Text(stringResource(R.string.notes_full_title_placeholder)) },
                    shape = themedCorner(12.dp),
                    modifier = Modifier.fillMaxWidth().testTag("note_full_title_input"),
                )
                ThemedTextField(
                    value = body,
                    onValueChange = { body = it },
                    enabled = canEdit,
                    minLines = 5,
                    maxLines = 16,
                    label = { Text(stringResource(R.string.notes_full_body_label)) },
                    placeholder = { Text(stringResource(R.string.notes_full_body_placeholder)) },
                    shape = themedCorner(12.dp),
                    modifier = Modifier.fillMaxWidth().testTag("note_full_body_input"),
                )
            }

            if (note != null || canEdit) {
                NoteAttachmentsSection(
                    note = note,
                    canEdit = canEdit,
                    onAttachPhoto = {
                        flushAutosave()
                        try {
                            photoPicker.launch(
                                PickVisualMediaRequest(
                                    ActivityResultContracts.PickVisualMedia.ImageOnly,
                                ),
                            )
                        } catch (_: ActivityNotFoundException) {
                            Toast.makeText(context, noPickerMsg, Toast.LENGTH_SHORT).show()
                        }
                    },
                    onDeleteMedia = callbacks.onDeleteMedia,
                    onOpenHtmlMedia = callbacks.onOpenHtmlMedia,
                    onResolveMediaFile = callbacks.onResolveMediaFile,
                    onLoadMediaBytes = callbacks.onLoadMediaBytes,
                )
            }

            NoteScheduleSection(
                note = note,
                isLocked = isLocked,
                isConnected = state.isConnected,
                keepComplexSchedule = keepComplexSchedule,
                simpleSchedule = simpleSchedule,
                nowMs = state.nowMs,
                onSimpleScheduleChange = { next ->
                    simpleSchedule = next
                    flushAutosave(draftSimple = next)
                },
                onClearComplexSchedule = {
                    keepComplexSchedule = false
                    flushAutosave(draftKeepComplex = false)
                },
                onEditViaAgent = {
                    flushAutosave()
                    callbacks.onForkAgent()
                },
            )

            if (note != null && !isLocked) {
                NoteFullModeBottomActions(
                    note = note,
                    isConnected = state.isConnected,
                    onForkAgent = {
                        flushAutosave()
                        callbacks.onForkAgent()
                    },
                    onComplete = {
                        flushAutosave()
                        callbacks.onComplete()
                    },
                    onArchive = {
                        flushAutosave()
                        callbacks.onArchive()
                    },
                    onReopen = {
                        flushAutosave()
                        callbacks.onReopen()
                    },
                    onRequestDelete = { showDeleteConfirm = true },
                )
            }

            Spacer(Modifier.navigationBarsPadding().height(12.dp))
        }
    }

    if (showDeleteConfirm) {
        ThemedAlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            modifier = Modifier.testTag("note_delete_confirm_dialog"),
            title = { Text(stringResource(R.string.notes_delete_dialog_title)) },
            text = { Text(stringResource(R.string.notes_delete_dialog_body)) },
            confirmButton = {
                ThemedTextButton(
                    onClick = {
                        showDeleteConfirm = false
                        skipDisposeFlush = true
                        callbacks.onDelete()
                    },
                    modifier = Modifier.testTag("note_delete_confirm_button"),
                ) {
                    Text(
                        text = stringResource(R.string.notes_action_delete),
                        color = AppTheme.colors.danger,
                    )
                }
            },
            dismissButton = {
                ThemedTextButton(onClick = { showDeleteConfirm = false }) {
                    Text(stringResource(CoreUiR.string.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun NoteFullModeTopBar(
    isNewNote: Boolean,
    isLocked: Boolean,
    showSavedStatus: Boolean,
    onBack: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            IconButton(
                onClick = onBack,
                modifier = Modifier.testTag("note_full_back_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.notes_full_back),
                )
            }
            Text(
                text =
                    stringResource(
                        if (isNewNote) R.string.notes_full_new_title
                        else R.string.notes_full_edit_title,
                    ),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            if (!isLocked && showSavedStatus) {
                Text(
                    text = stringResource(R.string.notes_full_saved),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(end = 8.dp).testTag("note_full_autosaved_label"),
                )
            }
        }
    }
}

@Composable
private fun LockedNoteBanner(
    tabTitle: String,
    onJumpToTab: () -> Unit,
    onDetach: () -> Unit,
) {
    Surface(
        color = AppTheme.colors.warning.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, AppTheme.colors.warning.copy(alpha = 0.45f)),
        modifier =
            Modifier.fillMaxWidth().clickable(onClick = onJumpToTab).testTag("note_locked_banner"),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Lock,
                contentDescription = null,
                tint = AppTheme.colors.warning,
                modifier = Modifier.size(18.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.notes_locked_working_in, tabTitle),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(R.string.notes_locked_tap_to_jump),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            ThemedOutlinedButton(
                onClick = onDetach,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.testTag("note_locked_detach_button"),
            ) {
                Text(
                    text = stringResource(R.string.notes_action_detach),
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
    }
}

@Composable
private fun NoteReadOnlyContent(
    title: String,
    body: String,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            text = title.ifBlank { stringResource(R.string.notes_untitled) },
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.testTag("note_full_readonly_title"),
        )
        if (body.isNotBlank()) {
            MarkdownText(
                markdown = body,
                modifier = Modifier.fillMaxWidth().testTag("note_full_readonly_body"),
            )
        } else {
            Text(
                text = stringResource(R.string.notes_full_empty_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NoteAttachmentsSection(
    note: ReminderNote?,
    canEdit: Boolean,
    onAttachPhoto: () -> Unit,
    onDeleteMedia: (String) -> Unit,
    onOpenHtmlMedia: (NoteMediaItem) -> Unit,
    onResolveMediaFile: (String) -> File?,
    onLoadMediaBytes: (suspend (String, String) -> ByteArray?)?,
) {
    val mediaList = note?.media.orEmpty()
    val images = remember(mediaList) { mediaList.filter { it.kind == NoteMediaKind.IMAGE } }
    val htmls = remember(mediaList) { mediaList.filter { it.kind == NoteMediaKind.HTML_ARTIFACT } }
    if (!canEdit && images.isEmpty() && htmls.isEmpty()) return

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stringResource(R.string.notes_full_attachments_label),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (canEdit) {
                ThemedOutlinedButton(
                    onClick = onAttachPhoto,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                    modifier = Modifier.testTag("note_full_attach_photo_button"),
                ) {
                    Icon(
                        imageVector = AppIcons.PhotoLibrary,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = stringResource(R.string.notes_full_attach_photo),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }

        if (images.isNotEmpty()) {
            val imagesScrollState = rememberScrollState()
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .horizontalFadingEdges(imagesScrollState, StripFadeLength)
                        .horizontalScroll(imagesScrollState),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                for (media in images) {
                    Box {
                        NoteImageThumbnail(
                            noteId = note?.id.orEmpty(),
                            media = media,
                            resolveFile = onResolveMediaFile,
                            loadBytes = onLoadMediaBytes,
                        )
                        if (canEdit) {
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                                modifier =
                                    Modifier.align(Alignment.TopEnd)
                                        .padding(3.dp)
                                        .size(22.dp)
                                        .clip(CircleShape)
                                        .clickable { onDeleteMedia(media.id) }
                                        .testTag("note_remove_media_${media.id}"),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription =
                                            stringResource(R.string.notes_full_remove_media),
                                        modifier = Modifier.size(14.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        if (htmls.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (media in htmls) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        NoteHtmlArtifactChip(
                            media = media,
                            onOpen = { onOpenHtmlMedia(media) },
                        )
                        if (canEdit) {
                            IconButton(
                                onClick = { onDeleteMedia(media.id) },
                                modifier =
                                    Modifier.size(28.dp).testTag("note_remove_media_${media.id}"),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription =
                                        stringResource(R.string.notes_full_remove_media),
                                    modifier = Modifier.size(15.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NoteScheduleSection(
    note: ReminderNote?,
    isLocked: Boolean,
    isConnected: Boolean,
    keepComplexSchedule: Boolean,
    simpleSchedule: SimpleScheduleEditorState,
    nowMs: Long,
    onSimpleScheduleChange: (SimpleScheduleEditorState) -> Unit,
    onClearComplexSchedule: () -> Unit,
    onEditViaAgent: () -> Unit,
) {
    val canEdit = !isLocked
    Surface(
        shape = themedCorner(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().testTag("note_schedule_section"),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.notes_full_schedule_label),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )

            if (isLocked || keepComplexSchedule) {
                ComplexOrReadOnlyScheduleCard(
                    note = note,
                    isLocked = isLocked,
                    isConnected = isConnected,
                    isComplex = keepComplexSchedule,
                    nowMs = nowMs,
                    onEditViaAgent = onEditViaAgent,
                    onClearSchedule = onClearComplexSchedule,
                )
            } else {
                SimpleScheduleEditor(
                    state = simpleSchedule,
                    enabled = canEdit,
                    nowMs = nowMs,
                    onChange = onSimpleScheduleChange,
                )
            }
        }
    }
}

@Composable
private fun ComplexOrReadOnlyScheduleCard(
    note: ReminderNote?,
    isLocked: Boolean,
    isConnected: Boolean,
    isComplex: Boolean,
    nowMs: Long,
    onEditViaAgent: () -> Unit,
    onClearSchedule: () -> Unit,
) {
    val summary = note?.let { resolveScheduleSummary(it) }
    val nextTrigger = note?.let { effectiveNextTriggerMs(it, nowMs) }?.let(::formatTriggerTimestamp)
    if (summary == null) {
        Text(
            text = stringResource(R.string.notes_schedule_none),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    if (isComplex) {
        Text(
            text = stringResource(R.string.notes_schedule_complex_hint),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
        )
    }
    Text(
        text = summary,
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = FontWeight.Medium,
        modifier = Modifier.testTag("note_complex_schedule_summary"),
    )
    if (nextTrigger != null) {
        Text(
            text = stringResource(R.string.notes_schedule_next_trigger, nextTrigger),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (isComplex && !isLocked) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ThemedButton(
                onClick = onEditViaAgent,
                enabled = isConnected,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                modifier = Modifier.testTag("note_edit_via_agent_button"),
            ) {
                Icon(
                    imageVector = AppIcons.AutoAwesome,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.notes_schedule_edit_via_agent))
            }
            ThemedTextButton(
                onClick = onClearSchedule,
                modifier = Modifier.testTag("note_schedule_clear_button"),
            ) {
                Text(stringResource(R.string.notes_schedule_clear))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun SimpleScheduleEditor(
    state: SimpleScheduleEditorState,
    enabled: Boolean,
    nowMs: Long,
    onChange: (SimpleScheduleEditorState) -> Unit,
) {
    var showDatePicker by remember { mutableStateOf(false) }
    var showTimePicker by remember { mutableStateOf(false) }

    if (enabled) {
        val laterToday = remember(nowMs) { computeLaterTodayPreset(nowMs) }
        val tomorrowMorning = remember(nowMs) { computeTomorrowMorningPreset(nowMs) }
        val nextMonday = remember(nowMs) { computeNextMondayPreset(nowMs) }
        val presets =
            listOf(
                Triple("later_today", R.string.notes_schedule_preset_later_today, laterToday),
                Triple(
                    "tomorrow_morning",
                    R.string.notes_schedule_preset_tomorrow_morning,
                    tomorrowMorning,
                ),
                Triple("next_monday", R.string.notes_schedule_preset_next_monday, nextMonday),
            )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            for ((tagSuffix, labelRes, dateAndTime) in presets) {
                val (presetDate, presetTime) = dateAndTime
                val isSelected =
                    state.kind == SimpleScheduleKind.ONCE &&
                        state.date == presetDate &&
                        state.time == presetTime
                ThemedFilterChip(
                    selected = isSelected,
                    onClick = {
                        onChange(
                            state.copy(
                                kind = SimpleScheduleKind.ONCE,
                                date = presetDate,
                                time = presetTime,
                            ),
                        )
                    },
                    label = { Text(stringResource(labelRes)) },
                    modifier = Modifier.testTag("schedule_preset_$tagSuffix"),
                )
            }
        }
    }

    val kindOptions =
        listOf(
            SimpleScheduleKind.NONE to R.string.notes_schedule_none,
            SimpleScheduleKind.ONCE to R.string.notes_schedule_once,
            SimpleScheduleKind.DAILY to R.string.notes_schedule_daily,
            SimpleScheduleKind.WEEKLY to R.string.notes_schedule_weekly,
        )
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        for ((kind, labelRes) in kindOptions) {
            ThemedFilterChip(
                selected = state.kind == kind,
                onClick = { if (enabled) onChange(state.copy(kind = kind)) },
                label = { Text(stringResource(labelRes)) },
                modifier = Modifier.testTag("schedule_kind_${kind.name.lowercase()}"),
            )
        }
    }

    if (state.kind != SimpleScheduleKind.NONE) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (state.kind == SimpleScheduleKind.ONCE) {
                ThemedOutlinedButton(
                    onClick = { showDatePicker = true },
                    enabled = enabled,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    modifier = Modifier.weight(1f).testTag("schedule_date_input"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DateRange,
                        contentDescription = stringResource(R.string.notes_schedule_pick_date),
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = formatDisplayDate(state.date),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            ThemedOutlinedButton(
                onClick = { showTimePicker = true },
                enabled = enabled,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                modifier = Modifier.weight(1f).testTag("schedule_time_input"),
            ) {
                Icon(
                    imageVector = AppIcons.Schedule,
                    contentDescription = stringResource(R.string.notes_schedule_pick_time),
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = formatDisplayTime(state.time),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (state.kind == SimpleScheduleKind.WEEKLY) {
            Text(
                text = stringResource(R.string.notes_schedule_days_label),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val dayLabels =
                listOf(
                    Weekday.MON to R.string.notes_day_mon,
                    Weekday.TUE to R.string.notes_day_tue,
                    Weekday.WED to R.string.notes_day_wed,
                    Weekday.THU to R.string.notes_day_thu,
                    Weekday.FRI to R.string.notes_day_fri,
                    Weekday.SAT to R.string.notes_day_sat,
                    Weekday.SUN to R.string.notes_day_sun,
                )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                for ((day, labelRes) in dayLabels) {
                    val chosen = day in state.days
                    ThemedFilterChip(
                        selected = chosen,
                        onClick = {
                            if (enabled) {
                                val next = if (chosen) state.days - day else state.days + day
                                if (next.isNotEmpty()) onChange(state.copy(days = next))
                            }
                        },
                        label = { Text(stringResource(labelRes)) },
                        modifier = Modifier.testTag("schedule_day_${day.wireValue}"),
                    )
                }
            }
        }

        Text(
            text = stringResource(R.string.notes_schedule_alert_type),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ThemedFilterChip(
                selected = state.alertType == AlertType.NOTIFICATION,
                onClick = {
                    if (enabled) onChange(state.copy(alertType = AlertType.NOTIFICATION))
                },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Rounded.Notifications,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                },
                label = { Text(stringResource(R.string.notes_alert_notification)) },
                modifier = Modifier.testTag("alert_type_notification"),
            )
            ThemedFilterChip(
                selected = state.alertType == AlertType.ALARM,
                onClick = { if (enabled) onChange(state.copy(alertType = AlertType.ALARM)) },
                leadingIcon = {
                    Icon(
                        imageVector = AppIcons.Schedule,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                },
                label = { Text(stringResource(R.string.notes_alert_alarm)) },
                modifier = Modifier.testTag("alert_type_alarm"),
            )
        }
    }

    if (showDatePicker) {
        val initialMillis = remember(state.date) { parseYmdUtcMillis(state.date) }
        val datePickerState = rememberDatePickerState(initialSelectedDateMillis = initialMillis)
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                ThemedTextButton(
                    onClick = {
                        datePickerState.selectedDateMillis?.let { millis ->
                            onChange(state.copy(date = formatUtcMillisToYmd(millis)))
                        }
                        showDatePicker = false
                    },
                    modifier = Modifier.testTag("schedule_date_picker_confirm"),
                ) {
                    Text(stringResource(R.string.notes_picker_ok))
                }
            },
            dismissButton = {
                ThemedTextButton(onClick = { showDatePicker = false }) {
                    Text(stringResource(CoreUiR.string.action_cancel))
                }
            },
        ) {
            DatePicker(state = datePickerState)
        }
    }

    if (showTimePicker) {
        val (initHour, initMinute) = remember(state.time) { parseTimeHourMinute(state.time) }
        val timePickerState =
            rememberTimePickerState(
                initialHour = initHour,
                initialMinute = initMinute,
            )
        ThemedAlertDialog(
            onDismissRequest = { showTimePicker = false },
            title = { Text(stringResource(R.string.notes_schedule_pick_time)) },
            text = { TimePicker(state = timePickerState) },
            confirmButton = {
                ThemedTextButton(
                    onClick = {
                        val formatted =
                            String.format(
                                Locale.US,
                                "%02d:%02d",
                                timePickerState.hour,
                                timePickerState.minute,
                            )
                        onChange(state.copy(time = formatted))
                        showTimePicker = false
                    },
                    modifier = Modifier.testTag("schedule_time_picker_confirm"),
                ) {
                    Text(stringResource(R.string.notes_picker_ok))
                }
            },
            dismissButton = {
                ThemedTextButton(onClick = { showTimePicker = false }) {
                    Text(stringResource(CoreUiR.string.action_cancel))
                }
            },
        )
    }
}

private fun parseYmdUtcMillis(dateStr: String): Long? = runCatching {
    SimpleDateFormat("yyyy-MM-dd", Locale.US)
        .apply {
            timeZone = TimeZone.getTimeZone("UTC")
            isLenient = false
        }
        .parse(dateStr.trim())
        ?.time
}
    .getOrNull()

private fun formatUtcMillisToYmd(utcMillis: Long): String =
    SimpleDateFormat("yyyy-MM-dd", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }
        .format(Date(utcMillis))

private fun formatDisplayDate(dateStr: String): String {
    val millis = parseYmdUtcMillis(dateStr) ?: return dateStr
    return SimpleDateFormat("MMM d, yyyy", Locale.getDefault())
        .apply { timeZone = TimeZone.getTimeZone("UTC") }
        .format(Date(millis))
}

private fun parseTimeHourMinute(timeStr: String): Pair<Int, Int> {
    val parts = timeStr.trim().split(":")
    val hour = parts.getOrNull(0)?.toIntOrNull()?.coerceIn(0, 23) ?: 9
    val minute = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 59) ?: 0
    return hour to minute
}

private fun formatDisplayTime(timeStr: String): String {
    val (hour, minute) = parseTimeHourMinute(timeStr)
    val cal =
        Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
        }
    return DateFormat.getTimeInstance(DateFormat.SHORT).format(cal.time)
}

private fun formatCalYmd(cal: Calendar): String =
    SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = cal.timeZone }.format(cal.time)

private fun formatCalHm(cal: Calendar): String =
    String.format(
        Locale.US,
        "%02d:%02d",
        cal.get(Calendar.HOUR_OF_DAY),
        cal.get(Calendar.MINUTE),
    )

private fun computeLaterTodayPreset(nowMs: Long): Pair<String, String> {
    val nowCal = Calendar.getInstance().apply { timeInMillis = nowMs }
    val later = (nowCal.clone() as Calendar).apply { add(Calendar.HOUR_OF_DAY, 2) }
    val rem = later.get(Calendar.MINUTE) % 15
    if (rem != 0) later.add(Calendar.MINUTE, 15 - rem)
    later.set(Calendar.SECOND, 0)
    later.set(Calendar.MILLISECOND, 0)
    val crossedDay =
        later.get(Calendar.YEAR) != nowCal.get(Calendar.YEAR) ||
            later.get(Calendar.DAY_OF_YEAR) != nowCal.get(Calendar.DAY_OF_YEAR)
    return if (crossedDay || later.get(Calendar.HOUR_OF_DAY) >= 23) {
        computeTomorrowMorningPreset(nowMs)
    } else {
        formatCalYmd(later) to formatCalHm(later)
    }
}

private fun computeTomorrowMorningPreset(nowMs: Long): Pair<String, String> {
    val cal =
        Calendar.getInstance().apply {
            timeInMillis = nowMs
            add(Calendar.DAY_OF_YEAR, 1)
        }
    return formatCalYmd(cal) to "09:00"
}

private fun computeNextMondayPreset(nowMs: Long): Pair<String, String> {
    val cal =
        Calendar.getInstance().apply {
            timeInMillis = nowMs
            add(Calendar.DAY_OF_YEAR, 1)
            while (get(Calendar.DAY_OF_WEEK) != Calendar.MONDAY) {
                add(Calendar.DAY_OF_YEAR, 1)
            }
        }
    return formatCalYmd(cal) to "09:00"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NoteFullModeBottomActions(
    note: ReminderNote,
    isConnected: Boolean,
    onForkAgent: () -> Unit,
    onComplete: () -> Unit,
    onArchive: () -> Unit,
    onReopen: () -> Unit,
    onRequestDelete: () -> Unit,
) {
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        ThemedButton(
            onClick = onForkAgent,
            enabled = isConnected,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            modifier = Modifier.testTag("note_full_fork_button"),
        ) {
            Icon(
                imageVector = AppIcons.AutoAwesome,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.notes_action_fork_agent))
        }
        if (note.status == NoteStatus.ACTIVE) {
            ThemedOutlinedButton(
                onClick = onComplete,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                modifier = Modifier.testTag("note_full_done_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.notes_action_done))
            }
            ThemedOutlinedButton(
                onClick = onArchive,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                modifier = Modifier.testTag("note_full_archive_button"),
            ) {
                Text(stringResource(R.string.notes_action_archive))
            }
        } else {
            ThemedOutlinedButton(
                onClick = onReopen,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                modifier = Modifier.testTag("note_full_reopen_button"),
            ) {
                Text(stringResource(R.string.notes_action_reopen))
            }
        }
        ThemedTextButton(
            onClick = onRequestDelete,
            modifier = Modifier.testTag("note_full_delete_button"),
        ) {
            Icon(
                imageVector = AppIcons.DeleteOutline,
                contentDescription = null,
                tint = AppTheme.colors.danger,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(4.dp))
            Text(
                text = stringResource(R.string.notes_action_delete),
                color = AppTheme.colors.danger,
            )
        }
    }
}
