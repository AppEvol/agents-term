package com.appevol.agentsterm.reminders.ui

import android.graphics.BitmapFactory
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.data.AlertType
import com.appevol.agentsterm.data.NoteMediaItem
import com.appevol.agentsterm.data.NoteMediaKind
import com.appevol.agentsterm.data.NoteStatus
import com.appevol.agentsterm.data.ReminderNote
import com.appevol.agentsterm.feature.reminders.R
import com.appevol.agentsterm.reminders.ReminderScheduleEngine
import com.appevol.agentsterm.reminders.alarm.ReminderPermissionStatus
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.markdown.MarkdownText
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.StripFadeLength
import com.appevol.agentsterm.ui.theme.ThemedButton
import com.appevol.agentsterm.ui.theme.ThemedCompactActionChip
import com.appevol.agentsterm.ui.theme.ThemedDropdownMenu
import com.appevol.agentsterm.ui.theme.ThemedFilterChip
import com.appevol.agentsterm.ui.theme.ThemedOutlinedButton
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val DUE_SOON_WINDOW_MS = 24L * 60L * 60L * 1_000L
private const val THUMB_MAX_DIM_PX = 512

enum class NotesFilter {
    ALL,
    UPCOMING,
    ALARMS,
    NOTES,
    DONE,
}

@Immutable
data class NotesTabState(
    val notes: List<ReminderNote>,
    val tabTitlesById: Map<String, String> = emptyMap(),
    val isConnected: Boolean = true,
    val permissionStatus: ReminderPermissionStatus =
        ReminderPermissionStatus(
            notificationsGranted = true,
            exactAlarmsGranted = true,
            fullScreenIntentGranted = true,
        ),
    val nowMs: Long = System.currentTimeMillis(),
)

@Immutable
data class NotesTabCallbacks(
    val onOpenFullMode: (String) -> Unit = {},
    val onCreateNote: () -> Unit = {},
    val onForkAgent: (List<String>) -> Unit = {},
    val onJumpToTab: (String) -> Unit = {},
    val onCompleteNote: (ReminderNote) -> Unit = {},
    val onArchiveNote: (ReminderNote) -> Unit = {},
    val onReopenNote: (ReminderNote) -> Unit = {},
    val onTogglePinNote: (ReminderNote, Boolean) -> Unit = { _, _ -> },
    val onCopyNote: (ReminderNote) -> Unit = {},
    val onOpenHtmlMedia: (ReminderNote, NoteMediaItem) -> Unit = { _, _ -> },
    val onLoadMediaBytes: (suspend (noteId: String, mediaId: String) -> ByteArray?)? = null,
    val onResolveMediaFile: (String) -> File? = { null },
    val onOpenPermissionSettings: () -> Unit = {},
)

/** Counts active notes that are snoozed or due within the next 24 hours (for the Notes badge). */
fun countDueOrSnoozedNotes(notes: List<ReminderNote>, nowMs: Long): Int = notes.count {
    isNoteDueOrSnoozed(it, nowMs)
}

internal fun isNoteDueOrSnoozed(note: ReminderNote, nowMs: Long): Boolean {
    if (note.status != NoteStatus.ACTIVE) return false
    val snoozed = note.snoozedUntilMs
    if (snoozed != null && snoozed > nowMs - DUE_SOON_WINDOW_MS) return true
    val nextMs = effectiveNextTriggerMs(note, nowMs) ?: return false
    return nextMs <= nowMs + DUE_SOON_WINDOW_MS
}

internal fun effectiveNextTriggerMs(note: ReminderNote, nowMs: Long): Long? =
    ReminderScheduleEngine.nextEffectiveTriggerMs(note, nowMs) ?: note.nextTriggerAtMs

internal fun resolveScheduleSummary(note: ReminderNote): String? {
    val explicit = note.scheduleSummary?.trim()?.takeIf { it.isNotEmpty() }
    if (explicit != null) return explicit
    val schedule = note.schedule ?: return null
    return ReminderScheduleEngine.formatSummary(schedule, note.alert.alertType)
}

internal fun filterAndSortNotes(
    notes: List<ReminderNote>,
    filter: NotesFilter,
    query: String,
    nowMs: Long,
): List<ReminderNote> {
    val trimmed = query.trim()
    val filtered = notes.filter { note ->
        matchesFilter(note, filter) && matchesQuery(note, trimmed)
    }
    return when (filter) {
        NotesFilter.UPCOMING,
        NotesFilter.ALARMS ->
            filtered.sortedWith(
                compareBy<ReminderNote> { effectiveNextTriggerMs(it, nowMs) ?: Long.MAX_VALUE }
                    .thenByDescending { it.pinned }
                    .thenByDescending { it.updatedAt },
            )

        else ->
            filtered.sortedWith(
                compareByDescending<ReminderNote> { it.pinned }.thenByDescending { it.updatedAt },
            )
    }
}

private fun matchesFilter(note: ReminderNote, filter: NotesFilter): Boolean =
    when (filter) {
        NotesFilter.ALL -> note.status == NoteStatus.ACTIVE
        NotesFilter.UPCOMING ->
            note.status == NoteStatus.ACTIVE &&
                (note.schedule != null || note.snoozedUntilMs != null)
        NotesFilter.ALARMS ->
            note.status == NoteStatus.ACTIVE &&
                note.schedule != null &&
                note.alert.alertType == AlertType.ALARM
        NotesFilter.NOTES -> note.status == NoteStatus.ACTIVE && note.schedule == null
        NotesFilter.DONE ->
            note.status == NoteStatus.COMPLETED || note.status == NoteStatus.ARCHIVED
    }

private fun matchesQuery(note: ReminderNote, query: String): Boolean {
    if (query.isEmpty()) return true
    return note.title.contains(query, ignoreCase = true) ||
        note.body.contains(query, ignoreCase = true) ||
        note.tags.any { it.contains(query, ignoreCase = true) } ||
        note.location?.contains(query, ignoreCase = true) == true ||
        note.scheduleSummary?.contains(query, ignoreCase = true) == true
}

/**
 * Persistent Notes tab content — single-column list only.
 *
 * Rows start collapsed showing title + minimal trailing cues (alarm/bell, lock, due/snooze dot).
 * Tapping a row expands it inline; tapping Full view opens [NoteFullModeScreen]; long-pressing any
 * unlocked row enters multi-select mode to fork an agent tab with multiple attached notes.
 */
@Composable
fun NotesTabScreen(
    state: NotesTabState,
    callbacks: NotesTabCallbacks,
    modifier: Modifier = Modifier,
) {
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var searchExpanded by rememberSaveable { mutableStateOf(false) }
    var activeFilter by rememberSaveable { mutableStateOf(NotesFilter.ALL) }
    var expandedNoteId by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var permissionBannerDismissed by rememberSaveable { mutableStateOf(false) }
    val searchFocusRequester = remember { FocusRequester() }

    LaunchedEffect(searchExpanded) {
        if (searchExpanded) searchFocusRequester.requestFocus()
    }

    val unlockedNoteIds =
        remember(state.notes) {
            state.notes.filter { it.lockedByTabId == null }.mapTo(HashSet()) { it.id }
        }
    val effectiveSelectedIds =
        remember(selectedIds, unlockedNoteIds) { selectedIds.intersect(unlockedNoteIds) }
    val isMultiSelect = effectiveSelectedIds.isNotEmpty()

    val filterCounts =
        remember(state.notes) {
            NotesFilter.entries.associateWith { filter ->
                state.notes.count { matchesFilter(it, filter) }
            }
        }

    val visibleNotes =
        remember(state.notes, activeFilter, searchQuery, state.nowMs) {
            filterAndSortNotes(state.notes, activeFilter, searchQuery, state.nowMs)
        }

    Column(
        modifier = modifier.fillMaxSize().testTag("notes_tab_screen"),
    ) {
        if (isMultiSelect) {
            NotesMultiSelectBar(
                selectedCount = effectiveSelectedIds.size,
                isConnected = state.isConnected,
                onCancel = { selectedIds = emptySet() },
                onForkAgent = {
                    val ids = effectiveSelectedIds.toList()
                    selectedIds = emptySet()
                    callbacks.onForkAgent(ids)
                },
            )
        }

        if (!state.isConnected) {
            NotesOfflineBanner()
        }

        if (!state.permissionStatus.allGranted && !permissionBannerDismissed) {
            NotesPermissionBanner(
                status = state.permissionStatus,
                onFix = callbacks.onOpenPermissionSettings,
                onDismiss = { permissionBannerDismissed = true },
            )
        }

        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val showSearchBar = searchExpanded || searchQuery.isNotEmpty()
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                NotesSearchToggleButton(
                    expanded = showSearchBar,
                    onClick = {
                        if (showSearchBar) {
                            searchExpanded = false
                            searchQuery = ""
                        } else {
                            searchExpanded = true
                        }
                    },
                )
                NotesFilterRow(
                    activeFilter = activeFilter,
                    counts = filterCounts,
                    onSelectFilter = { activeFilter = it },
                    modifier = Modifier.weight(1f),
                )
            }
            AnimatedVisibility(visible = showSearchBar) {
                NotesSearchBar(
                    query = searchQuery,
                    onQueryChange = { searchQuery = it },
                    modifier = Modifier.focusRequester(searchFocusRequester),
                )
            }
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (visibleNotes.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text =
                            if (searchQuery.isBlank() && activeFilter == NotesFilter.ALL) {
                                stringResource(R.string.notes_empty_all)
                            } else {
                                stringResource(R.string.notes_empty_filtered)
                            },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("notes_empty_state"),
                    )
                }
            } else {
                val navBottom =
                    WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                val listState = rememberLazyListState()
                LazyColumn(
                    state = listState,
                    modifier =
                        Modifier.fillMaxSize().verticalFadingEdges(listState).testTag("notes_list"),
                    contentPadding =
                        PaddingValues(start = 14.dp, end = 14.dp, bottom = navBottom + 84.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(visibleNotes, key = { it.id }) { note ->
                        val isLocked = note.lockedByTabId != null
                        val isExpanded = !isMultiSelect && expandedNoteId == note.id
                        val isChecked = note.id in effectiveSelectedIds
                        val lockTabTitle =
                            note.lockedByTabId?.let { tabId -> state.tabTitlesById[tabId] ?: tabId }

                        NoteListRowCard(
                            note = note,
                            rowState =
                                NoteRowDisplayState(
                                    isExpanded = isExpanded,
                                    isMultiSelect = isMultiSelect,
                                    isChecked = isChecked,
                                    isDueOrSnoozed = isNoteDueOrSnoozed(note, state.nowMs),
                                    isConnected = state.isConnected,
                                    lockedByTabTitle = lockTabTitle,
                                    nowMs = state.nowMs,
                                ),
                            onTap = {
                                if (isMultiSelect) {
                                    if (!isLocked) {
                                        selectedIds =
                                            if (isChecked) {
                                                effectiveSelectedIds - note.id
                                            } else {
                                                effectiveSelectedIds + note.id
                                            }
                                    }
                                } else {
                                    expandedNoteId =
                                        if (expandedNoteId == note.id) null else note.id
                                }
                            },
                            onLongPress = {
                                if (!isLocked) {
                                    expandedNoteId = null
                                    selectedIds = effectiveSelectedIds + note.id
                                }
                            },
                            callbacks = callbacks,
                        )
                    }
                }
            }

            if (!isMultiSelect) {
                NotesNewNoteFab(
                    onCreateNote = callbacks.onCreateNote,
                    modifier = Modifier.align(Alignment.BottomEnd),
                )
            }
        }
    }
}

@Composable
private fun NotesMultiSelectBar(
    selectedCount: Int,
    isConnected: Boolean,
    onCancel: () -> Unit,
    onForkAgent: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        modifier = Modifier.fillMaxWidth().testTag("notes_multi_select_bar"),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            IconButton(
                onClick = onCancel,
                modifier = Modifier.testTag("notes_multi_select_cancel"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.notes_multi_select_cancel),
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
            Text(
                text =
                    pluralStringResource(
                        R.plurals.notes_multi_select_count,
                        selectedCount,
                        selectedCount,
                    ),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.weight(1f),
            )
            ThemedButton(
                onClick = onForkAgent,
                enabled = isConnected,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                modifier = Modifier.testTag("notes_multi_select_fork_button"),
            ) {
                Icon(
                    imageVector = AppIcons.AutoAwesome,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.notes_multi_select_fork, selectedCount))
            }
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
private fun NotesOfflineBanner() {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().testTag("notes_offline_banner"),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = AppIcons.WifiOff,
                contentDescription = null,
                tint = AppTheme.colors.warning,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = stringResource(R.string.notes_offline_banner),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun NotesPermissionBanner(
    status: ReminderPermissionStatus,
    onFix: () -> Unit,
    onDismiss: () -> Unit,
) {
    val missingLabels = buildList {
        if (!status.notificationsGranted) {
            add(stringResource(R.string.notes_perm_notifications))
        }
        if (!status.exactAlarmsGranted) {
            add(stringResource(R.string.notes_perm_exact_alarms))
        }
        if (!status.fullScreenIntentGranted) {
            add(stringResource(R.string.notes_perm_full_screen))
        }
    }
        .joinToString(", ")

    Surface(
        color = AppTheme.colors.warning.copy(alpha = 0.12f),
        border = BorderStroke(1.dp, AppTheme.colors.warning.copy(alpha = 0.35f)),
        shape = themedCorner(12.dp),
        modifier =
            Modifier.fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 6.dp)
                .testTag("notes_permission_banner"),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Warning,
                contentDescription = null,
                tint = AppTheme.colors.warning,
                modifier = Modifier.size(18.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.notes_permissions_banner_title),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(R.string.notes_permissions_banner_missing, missingLabels),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            ThemedCompactActionChip(
                label = stringResource(R.string.notes_permissions_fix),
                onClick = onFix,
                modifier = Modifier.testTag("notes_permission_fix_button"),
            )
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.size(28.dp).testTag("notes_permission_dismiss"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(15.dp),
                )
            }
        }
    }
}

@Composable
private fun NotesSearchToggleButton(
    expanded: Boolean,
    onClick: () -> Unit,
) {
    val shape = themedCorner(10.dp)
    Surface(
        shape = shape,
        color =
            if (expanded) MaterialTheme.colorScheme.primaryContainer
            else MaterialTheme.colorScheme.surfaceContainer,
        border =
            BorderStroke(
                1.dp,
                if (expanded) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.outlineVariant,
            ),
        modifier =
            Modifier.size(34.dp)
                .clip(shape)
                .clickable(onClick = onClick)
                .testTag("notes_search_toggle"),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = if (expanded) Icons.Rounded.Close else Icons.Rounded.Search,
                contentDescription =
                    stringResource(
                        if (expanded) R.string.notes_close_search else R.string.notes_open_search,
                    ),
                tint =
                    if (expanded) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun NotesSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    ThemedTextField(
        value = query,
        onValueChange = onQueryChange,
        placeholder = {
            Text(
                text = stringResource(R.string.notes_search_placeholder),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        leadingIcon = {
            Icon(
                imageVector = Icons.Rounded.Search,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
        },
        trailingIcon =
            if (query.isNotEmpty()) {
                {
                    IconButton(
                        onClick = { onQueryChange("") },
                        modifier = Modifier.testTag("notes_search_clear"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = stringResource(R.string.notes_clear_search),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            } else {
                null
            },
        singleLine = true,
        shape = themedCorner(12.dp),
        modifier = modifier.fillMaxWidth().testTag("notes_search_input"),
    )
}

@Composable
private fun NotesFilterRow(
    activeFilter: NotesFilter,
    counts: Map<NotesFilter, Int>,
    onSelectFilter: (NotesFilter) -> Unit,
    modifier: Modifier = Modifier,
) {
    val filters =
        listOf(
            NotesFilter.ALL to R.string.notes_filter_all,
            NotesFilter.UPCOMING to R.string.notes_filter_upcoming,
            NotesFilter.ALARMS to R.string.notes_filter_alarms,
            NotesFilter.NOTES to R.string.notes_filter_notes,
            NotesFilter.DONE to R.string.notes_filter_done,
        )
    val filterScrollState = rememberScrollState()
    Row(
        modifier =
            modifier
                .horizontalFadingEdges(filterScrollState, StripFadeLength)
                .horizontalScroll(filterScrollState),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for ((filter, labelRes) in filters) {
            val baseLabel = stringResource(labelRes)
            val count = counts[filter] ?: 0
            val chipLabel = if (count > 0) "$baseLabel · $count" else baseLabel
            ThemedFilterChip(
                selected = activeFilter == filter,
                onClick = { onSelectFilter(filter) },
                label = { Text(chipLabel) },
                modifier = Modifier.testTag("notes_filter_${filter.name.lowercase()}"),
            )
        }
    }
}

@Immutable
private data class NoteRowDisplayState(
    val isExpanded: Boolean,
    val isMultiSelect: Boolean,
    val isChecked: Boolean,
    val isDueOrSnoozed: Boolean,
    val isConnected: Boolean,
    val lockedByTabTitle: String?,
    val nowMs: Long,
)

@Composable
private fun NoteListRowCard(
    note: ReminderNote,
    rowState: NoteRowDisplayState,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
    callbacks: NotesTabCallbacks,
) {
    val shape = themedCorner(12.dp)
    val isLocked = note.lockedByTabId != null
    val containerColor =
        when {
            rowState.isChecked -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
            rowState.isExpanded -> MaterialTheme.colorScheme.surfaceContainerHigh
            else -> MaterialTheme.colorScheme.surfaceContainer
        }
    val borderColor =
        when {
            rowState.isChecked -> MaterialTheme.colorScheme.primary
            rowState.isExpanded -> MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
            else -> MaterialTheme.colorScheme.outlineVariant
        }

    Surface(
        shape = shape,
        color = containerColor,
        border = BorderStroke(if (rowState.isChecked) 1.5.dp else 1.dp, borderColor),
        modifier = Modifier.fillMaxWidth().clip(shape),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            NoteCollapsedHeaderRow(
                note = note,
                rowState = rowState,
                onOpenFullMode = { callbacks.onOpenFullMode(note.id) },
                modifier =
                    Modifier.fillMaxWidth()
                        .combinedClickable(
                            onClick = onTap,
                            onLongClick = onLongPress,
                        )
                        .semantics { selected = rowState.isChecked }
                        .testTag("note_row_${note.id}"),
            )

            AnimatedVisibility(visible = rowState.isExpanded) {
                NoteInlineExpandedBody(
                    note = note,
                    isConnected = rowState.isConnected,
                    lockedByTabTitle = rowState.lockedByTabTitle,
                    nowMs = rowState.nowMs,
                    callbacks = callbacks,
                )
            }
        }
    }
}

/**
 * Default collapsed row: displays title + compact due/attachment cues plus trailing indicators, and
 * promotes title wrapping and the Full View button when expanded.
 */
@Composable
private fun NoteCollapsedHeaderRow(
    note: ReminderNote,
    rowState: NoteRowDisplayState,
    onOpenFullMode: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isLocked = note.lockedByTabId != null
    val nextTriggerMs =
        remember(note, rowState.nowMs) { effectiveNextTriggerMs(note, rowState.nowMs) }
    val compactDue = nextTriggerMs?.let { formatCompactDueLabel(it, rowState.nowMs) }
    val attachmentCount = note.media.size
    val showCollapsedMeta = !rowState.isExpanded && (compactDue != null || attachmentCount > 0)

    Row(
        modifier = modifier.padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (rowState.isMultiSelect) {
            Icon(
                imageVector =
                    when {
                        isLocked -> Icons.Rounded.Lock
                        rowState.isChecked -> AppIcons.CheckBox
                        else -> AppIcons.CheckBoxOutlineBlank
                    },
                contentDescription = null,
                tint =
                    when {
                        isLocked -> MaterialTheme.colorScheme.onSurfaceVariant
                        rowState.isChecked -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                modifier = Modifier.size(19.dp),
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                if (note.pinned) {
                    Icon(
                        imageVector = AppIcons.PushPin,
                        contentDescription = stringResource(R.string.notes_indicator_pinned),
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(14.dp).testTag("note_pin_icon_${note.id}"),
                    )
                }
                Text(
                    text = note.title.ifBlank { stringResource(R.string.notes_untitled) },
                    style =
                        if (rowState.isExpanded) MaterialTheme.typography.titleMedium
                        else MaterialTheme.typography.bodyLarge,
                    fontWeight =
                        if (rowState.isExpanded) FontWeight.SemiBold else FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = if (rowState.isExpanded) 3 else 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).testTag("note_row_title_${note.id}"),
                )
            }
            if (showCollapsedMeta) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (compactDue != null) {
                        Text(
                            text = compactDue,
                            style = MaterialTheme.typography.labelSmall,
                            color =
                                if (rowState.isDueOrSnoozed) AppTheme.colors.warning
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("note_row_due_${note.id}"),
                        )
                    }
                    if (attachmentCount > 0) {
                        val hasImage = note.media.any { it.kind == NoteMediaKind.IMAGE }
                        Icon(
                            imageVector = if (hasImage) AppIcons.Image else AppIcons.Code,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(12.dp),
                        )
                        Text(
                            text =
                                pluralStringResource(
                                    R.plurals.notes_attachment_count,
                                    attachmentCount,
                                    attachmentCount,
                                ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            modifier = Modifier.testTag("note_row_attachments_${note.id}"),
                        )
                    }
                }
            }
        }
        if (rowState.isDueOrSnoozed) {
            val dueDesc = stringResource(R.string.notes_indicator_snoozed)
            Box(
                modifier =
                    Modifier.size(8.dp)
                        .clip(CircleShape)
                        .background(AppTheme.colors.warning)
                        .semantics { contentDescription = dueDesc }
                        .testTag("note_due_dot_${note.id}"),
            )
        }
        if (note.schedule != null) {
            val isAlarm = note.alert.alertType == AlertType.ALARM
            Icon(
                imageVector = if (isAlarm) AppIcons.Schedule else Icons.Rounded.Notifications,
                contentDescription =
                    stringResource(
                        if (isAlarm) R.string.notes_indicator_alarm
                        else R.string.notes_indicator_reminder,
                    ),
                tint =
                    if (isAlarm) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp).testTag("note_schedule_icon_${note.id}"),
            )
        }
        if (isLocked) {
            Icon(
                imageVector = Icons.Rounded.Lock,
                contentDescription = stringResource(R.string.notes_indicator_locked),
                tint = AppTheme.colors.warning,
                modifier = Modifier.size(15.dp).testTag("note_lock_icon_${note.id}"),
            )
        }
        if (rowState.isExpanded && !rowState.isMultiSelect) {
            IconButton(
                onClick = onOpenFullMode,
                modifier = Modifier.size(32.dp).testTag("note_action_full_view_${note.id}"),
            ) {
                Icon(
                    imageVector = AppIcons.OpenInFull,
                    contentDescription = stringResource(R.string.notes_action_full_view),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(17.dp),
                )
            }
        }
        if (!rowState.isMultiSelect) {
            Icon(
                imageVector = if (rowState.isExpanded) AppIcons.ExpandLess else AppIcons.ExpandMore,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NoteInlineExpandedBody(
    note: ReminderNote,
    isConnected: Boolean,
    lockedByTabTitle: String?,
    nowMs: Long,
    callbacks: NotesTabCallbacks,
) {
    val scheduleSummary = remember(note) { resolveScheduleSummary(note) }
    val nextTriggerMs = remember(note, nowMs) { effectiveNextTriggerMs(note, nowMs) }
    val isOneShot =
        remember(note.schedule) {
            note.schedule?.let { ReminderScheduleEngine.isOneShot(it) } == true
        }
    val nextTriggerText = nextTriggerMs?.let { formatTriggerTimestamp(it) }
    val countdownText = nextTriggerMs?.let { formatRelativeCountdown(it, nowMs) }
    val imageMedia = remember(note.media) { note.media.filter { it.kind == NoteMediaKind.IMAGE } }
    val htmlMedia =
        remember(note.media) { note.media.filter { it.kind == NoteMediaKind.HTML_ARTIFACT } }
    val lockTabId = note.lockedByTabId

    Column(
        modifier =
            Modifier.fillMaxWidth()
                .padding(start = 14.dp, end = 14.dp, bottom = 12.dp)
                .testTag("note_expanded_${note.id}"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        if (lockTabId != null) {
            val ownerLabel = lockedByTabTitle ?: lockTabId
            Surface(
                shape = themedCorner(10.dp),
                color = AppTheme.colors.warning.copy(alpha = 0.12f),
                border = BorderStroke(1.dp, AppTheme.colors.warning.copy(alpha = 0.35f)),
                modifier =
                    Modifier.fillMaxWidth()
                        .clip(themedCorner(10.dp))
                        .clickable { callbacks.onJumpToTab(lockTabId) }
                        .testTag("note_inline_locked_banner_${note.id}"),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Lock,
                        contentDescription = null,
                        tint = AppTheme.colors.warning,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        text = stringResource(R.string.notes_locked_working_in, ownerLabel),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = AppIcons.OpenInNew,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(15.dp),
                    )
                }
            }
        }

        if (note.body.isNotBlank()) {
            MarkdownText(
                markdown = note.body,
                modifier = Modifier.fillMaxWidth().testTag("note_expanded_body_${note.id}"),
            )
        }

        if (imageMedia.isNotEmpty()) {
            val mediaScrollState = rememberScrollState()
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .horizontalFadingEdges(mediaScrollState, StripFadeLength)
                        .horizontalScroll(mediaScrollState),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (media in imageMedia) {
                    NoteImageThumbnail(
                        noteId = note.id,
                        media = media,
                        resolveFile = callbacks.onResolveMediaFile,
                        loadBytes = callbacks.onLoadMediaBytes,
                    )
                }
            }
        }

        if (htmlMedia.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (media in htmlMedia) {
                    NoteHtmlArtifactChip(
                        media = media,
                        onOpen = { callbacks.onOpenHtmlMedia(note, media) },
                    )
                }
            }
        }

        if (!scheduleSummary.isNullOrBlank()) {
            Surface(
                shape = themedCorner(8.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.7f),
                modifier = Modifier.fillMaxWidth().testTag("note_schedule_summary_${note.id}"),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector =
                            if (note.alert.alertType == AlertType.ALARM) {
                                AppIcons.Schedule
                            } else {
                                Icons.Rounded.Notifications
                            },
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(15.dp),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = scheduleSummary,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        val secondaryLine =
                            when {
                                isOneShot -> countdownText
                                nextTriggerText != null ->
                                    stringResource(
                                        R.string.notes_schedule_next_trigger,
                                        nextTriggerText,
                                    )
                                else -> null
                            }
                        if (secondaryLine != null) {
                            Text(
                                text = secondaryLine,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag("note_schedule_secondary_${note.id}"),
                            )
                        }
                    }
                }
            }
        }

        NoteInlineActionRow(
            note = note,
            isConnected = isConnected,
            lockedByTabTitle = lockedByTabTitle,
            callbacks = callbacks,
        )
    }
}

@Composable
private fun NoteInlineActionRow(
    note: ReminderNote,
    isConnected: Boolean,
    lockedByTabTitle: String?,
    callbacks: NotesTabCallbacks,
) {
    val lockTabId = note.lockedByTabId
    var menuExpanded by remember { mutableStateOf(false) }

    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth(),
    ) {
        if (lockTabId != null) {
            val tabLabel = lockedByTabTitle ?: lockTabId
            ThemedButton(
                onClick = { callbacks.onJumpToTab(lockTabId) },
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                modifier = Modifier.testTag("note_action_goto_tab_${note.id}"),
            ) {
                Icon(
                    imageVector = AppIcons.OpenInNew,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                )
                Spacer(Modifier.width(5.dp))
                Text(
                    text = stringResource(R.string.notes_action_go_to_tab, tabLabel),
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 180.dp),
                )
            }
        } else {
            ThemedButton(
                onClick = { callbacks.onForkAgent(listOf(note.id)) },
                enabled = isConnected,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                modifier = Modifier.testTag("note_action_fork_${note.id}"),
            ) {
                Icon(
                    imageVector = AppIcons.AutoAwesome,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                )
                Spacer(Modifier.width(5.dp))
                Text(
                    text = stringResource(R.string.notes_action_fork_agent),
                    style = MaterialTheme.typography.labelMedium,
                )
            }

            if (note.status == NoteStatus.ACTIVE) {
                ThemedOutlinedButton(
                    onClick = { callbacks.onCompleteNote(note) },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("note_action_done_${note.id}"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.notes_action_done),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            } else {
                ThemedOutlinedButton(
                    onClick = { callbacks.onReopenNote(note) },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("note_action_reopen_${note.id}"),
                ) {
                    Text(
                        text = stringResource(R.string.notes_action_reopen),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }

            Spacer(Modifier.weight(1f))

            Box {
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.size(36.dp).testTag("note_action_more_${note.id}"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.MoreVert,
                        contentDescription = stringResource(R.string.notes_action_more),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
                ThemedDropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                ) {
                    DropdownMenuItem(
                        text = {
                            Text(
                                stringResource(
                                    if (note.pinned) R.string.notes_action_unpin
                                    else R.string.notes_action_pin,
                                ),
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector =
                                    if (note.pinned) AppIcons.PushPinOutlined else AppIcons.PushPin,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                        },
                        onClick = {
                            menuExpanded = false
                            callbacks.onTogglePinNote(note, !note.pinned)
                        },
                        modifier = Modifier.testTag("note_action_pin_${note.id}"),
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.notes_action_copy)) },
                        leadingIcon = {
                            Icon(
                                imageVector = AppIcons.ContentCopy,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                        },
                        onClick = {
                            menuExpanded = false
                            callbacks.onCopyNote(note)
                        },
                        modifier = Modifier.testTag("note_action_copy_${note.id}"),
                    )
                    if (note.status == NoteStatus.ACTIVE) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.notes_action_archive)) },
                            onClick = {
                                menuExpanded = false
                                callbacks.onArchiveNote(note)
                            },
                            modifier = Modifier.testTag("note_action_archive_${note.id}"),
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun NoteImageThumbnail(
    noteId: String,
    media: NoteMediaItem,
    resolveFile: (String) -> File?,
    loadBytes: (suspend (String, String) -> ByteArray?)?,
    modifier: Modifier = Modifier,
) {
    val bitmap by
        produceState<ImageBitmap?>(initialValue = null, key1 = noteId, key2 = media.id) {
            value =
                withContext(Dispatchers.IO) {
                    val bytes =
                        resolveFile(media.id)?.takeIf { it.isFile }?.readBytes()
                            ?: loadBytes?.invoke(noteId, media.id)
                    bytes?.let { decodeThumbnailBitmap(it) }
                }
        }
    val shape = themedCorner(10.dp)
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.size(72.dp).clip(shape).testTag("note_media_image_${media.id}"),
    ) {
        val loaded = bitmap
        if (loaded != null) {
            Image(
                bitmap = loaded,
                contentDescription = media.title ?: media.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                Icon(
                    imageVector = AppIcons.Image,
                    contentDescription = media.title ?: media.name,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
    }
}

@Composable
internal fun NoteHtmlArtifactChip(
    media: NoteMediaItem,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = themedCorner(10.dp)
    val label = media.title?.takeIf { it.isNotBlank() } ?: media.name.ifBlank { "HTML" }
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.85f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
        modifier =
            modifier.clip(shape).clickable(onClick = onOpen).testTag("note_media_html_${media.id}"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = AppIcons.Code,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 180.dp),
            )
            Text(
                text = stringResource(R.string.notes_action_open_html),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun NotesNewNoteFab(
    onCreateNote: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ThemedButton(
        onClick = onCreateNote,
        shape = themedCorner(16.dp),
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 12.dp),
        modifier =
            modifier
                .navigationBarsPadding()
                .padding(end = 16.dp, bottom = 14.dp)
                .height(48.dp)
                .testTag("notes_new_note_button"),
    ) {
        Icon(
            imageVector = Icons.Rounded.Add,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = stringResource(R.string.notes_new_note),
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun formatCompactDueLabel(epochMs: Long, nowMs: Long): String {
    if (epochMs < nowMs) return stringResource(R.string.notes_due_overdue)
    val timeText =
        remember(epochMs) { DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(epochMs)) }
    val dayOffset = remember(epochMs, nowMs) { localDayOffset(epochMs, nowMs) }
    return when (dayOffset) {
        0 -> stringResource(R.string.notes_due_today_time, timeText)
        1 -> stringResource(R.string.notes_due_tomorrow_time, timeText)
        else -> {
            val dateText =
                remember(epochMs) {
                    SimpleDateFormat("MMM d", Locale.getDefault()).format(Date(epochMs))
                }
            stringResource(R.string.notes_due_date_time, dateText, timeText)
        }
    }
}

@Composable
private fun formatRelativeCountdown(epochMs: Long, nowMs: Long): String {
    val diffMs = epochMs - nowMs
    if (diffMs <= 0L) return stringResource(R.string.notes_due_overdue)
    val mins = diffMs / 60_000L
    if (mins < 1L) return stringResource(R.string.notes_countdown_soon)
    if (mins < 60L) return stringResource(R.string.notes_countdown_minutes, mins.toInt())
    if (mins < 24L * 60L) {
        val hours = ((mins + 30L) / 60L).toInt().coerceAtLeast(1)
        return stringResource(R.string.notes_countdown_hours, hours)
    }
    val dayOffset = remember(epochMs, nowMs) { localDayOffset(epochMs, nowMs) }
    return if (dayOffset <= 1) {
        stringResource(R.string.notes_countdown_tomorrow)
    } else {
        pluralStringResource(R.plurals.notes_countdown_days, dayOffset, dayOffset)
    }
}

private fun localDayOffset(targetMs: Long, nowMs: Long): Int {
    val targetCal = Calendar.getInstance().apply { timeInMillis = targetMs }
    val nowCal = Calendar.getInstance().apply { timeInMillis = nowMs }
    if (targetCal.get(Calendar.YEAR) == nowCal.get(Calendar.YEAR)) {
        return targetCal.get(Calendar.DAY_OF_YEAR) - nowCal.get(Calendar.DAY_OF_YEAR)
    }
    val nowMidnight =
        (nowCal.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
    val targetMidnight =
        (targetCal.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
    return kotlin.math
        .round((targetMidnight.timeInMillis - nowMidnight.timeInMillis) / 86_400_000.0)
        .toInt()
}

internal fun formatTriggerTimestamp(epochMs: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(epochMs))

private fun decodeThumbnailBitmap(bytes: ByteArray): ImageBitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    var sampleSize = 1
    while (
        bounds.outWidth / sampleSize > THUMB_MAX_DIM_PX ||
            bounds.outHeight / sampleSize > THUMB_MAX_DIM_PX
    ) {
        sampleSize *= 2
    }
    val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
}
    .getOrNull()
