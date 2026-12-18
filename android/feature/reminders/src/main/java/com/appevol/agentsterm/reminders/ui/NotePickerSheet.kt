package com.appevol.agentsterm.reminders.ui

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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.core.ui.R as CoreUiR
import com.appevol.agentsterm.data.AlertType
import com.appevol.agentsterm.data.NoteStatus
import com.appevol.agentsterm.data.ReminderNote
import com.appevol.agentsterm.feature.reminders.R
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.StripFadeLength
import com.appevol.agentsterm.ui.theme.ThemedButton
import com.appevol.agentsterm.ui.theme.ThemedOutlinedButton
import com.appevol.agentsterm.ui.theme.ThemedTextButton
import com.appevol.agentsterm.ui.theme.ThemedTextField
import com.appevol.agentsterm.ui.theme.horizontalFadingEdges
import com.appevol.agentsterm.ui.theme.themedCorner
import com.appevol.agentsterm.ui.theme.verticalFadingEdges

/**
 * Shared modal bottom sheet for attaching/detaching notes as tab context.
 *
 * Used both when creating a new agent tab (`currentTabId == null`) and from an existing open agent
 * tab's composer `+ -> Notes` menu (`currentTabId != null`). Notes locked by another open tab are
 * disabled with an inline indicator showing which tab holds the lock.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NotePickerSheet(
    notes: List<ReminderNote>,
    initialSelectedIds: Set<String>,
    currentTabId: String?,
    tabTitlesById: Map<String, String>,
    onConfirm: (List<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        NotePickerSheetContent(
            notes = notes,
            initialSelectedIds = initialSelectedIds,
            currentTabId = currentTabId,
            tabTitlesById = tabTitlesById,
            onConfirm = onConfirm,
            onDismiss = onDismiss,
        )
    }
}

@Composable
fun NotePickerSheetContent(
    notes: List<ReminderNote>,
    initialSelectedIds: Set<String>,
    currentTabId: String?,
    tabTitlesById: Map<String, String>,
    onConfirm: (List<String>) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var query by remember { mutableStateOf("") }
    var selectedIds by remember(initialSelectedIds) { mutableStateOf(initialSelectedIds) }
    val trimmed = query.trim()

    val candidateNotes =
        remember(notes, currentTabId, initialSelectedIds, trimmed) {
            notes
                .filter { note ->
                    val relevant =
                        note.status == NoteStatus.ACTIVE ||
                            note.id in initialSelectedIds ||
                            (currentTabId != null && note.lockedByTabId == currentTabId)
                    if (!relevant) return@filter false
                    if (trimmed.isEmpty()) return@filter true
                    note.title.contains(trimmed, ignoreCase = true) ||
                        note.body.contains(trimmed, ignoreCase = true) ||
                        note.tags.any { it.contains(trimmed, ignoreCase = true) }
                }
                .sortedWith(
                    compareByDescending<ReminderNote> { it.id in initialSelectedIds }
                        .thenBy { note ->
                            val lockedByOther =
                                note.lockedByTabId != null && note.lockedByTabId != currentTabId
                            if (lockedByOther) 1 else 0
                        }
                        .thenByDescending { it.pinned }
                        .thenByDescending { it.updatedAt },
                )
        }

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 20.dp)
                .testTag("note_picker_sheet"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = stringResource(R.string.notes_picker_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(R.string.notes_picker_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        ThemedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text(stringResource(R.string.notes_search_placeholder)) },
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
                            onClick = { query = "" },
                            modifier = Modifier.testTag("note_picker_search_clear"),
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
            modifier = Modifier.fillMaxWidth().testTag("note_picker_search"),
        )

        if (candidateNotes.isEmpty()) {
            Text(
                text = stringResource(R.string.notes_picker_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 20.dp).testTag("note_picker_empty"),
            )
        } else {
            val listState = rememberLazyListState()
            LazyColumn(
                state = listState,
                modifier =
                    Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalFadingEdges(listState),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(candidateNotes, key = { it.id }) { note ->
                    val lockTabId = note.lockedByTabId
                    val lockedByOther = lockTabId != null && lockTabId != currentTabId
                    val attachedToCurrent = lockTabId != null && lockTabId == currentTabId
                    val isChecked = !lockedByOther && note.id in selectedIds
                    val lockOwnerTitle = lockTabId?.let { tabTitlesById[it] ?: it }

                    NotePickerRow(
                        note = note,
                        isChecked = isChecked,
                        lockedByOtherTitle = if (lockedByOther) lockOwnerTitle else null,
                        attachedToCurrent = attachedToCurrent,
                        onToggle = {
                            if (!lockedByOther) {
                                selectedIds =
                                    if (note.id in selectedIds) {
                                        selectedIds - note.id
                                    } else {
                                        selectedIds + note.id
                                    }
                            }
                        },
                    )
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ThemedTextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("note_picker_cancel"),
            ) {
                Text(stringResource(CoreUiR.string.action_cancel))
            }
            ThemedButton(
                onClick = { onConfirm(selectedIds.toList()) },
                modifier = Modifier.testTag("note_picker_confirm"),
            ) {
                Text(
                    text =
                        if (selectedIds.isEmpty()) {
                            stringResource(R.string.notes_picker_done)
                        } else {
                            stringResource(R.string.notes_picker_apply, selectedIds.size)
                        },
                )
            }
        }
    }
}

@Composable
private fun NotePickerRow(
    note: ReminderNote,
    isChecked: Boolean,
    lockedByOtherTitle: String?,
    attachedToCurrent: Boolean,
    onToggle: () -> Unit,
) {
    val enabled = lockedByOtherTitle == null
    val shape = themedCorner(12.dp)
    val containerColor =
        when {
            isChecked -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
            else -> MaterialTheme.colorScheme.surfaceContainer
        }
    val borderColor =
        when {
            isChecked -> MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
            else -> MaterialTheme.colorScheme.outlineVariant
        }

    Surface(
        shape = shape,
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
        modifier =
            Modifier.fillMaxWidth()
                .alpha(if (enabled) 1f else 0.55f)
                .clip(shape)
                .clickable(enabled = enabled, onClick = onToggle)
                .semantics { selected = isChecked }
                .testTag("note_picker_item_${note.id}"),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector =
                    when {
                        !enabled -> Icons.Rounded.Lock
                        isChecked -> AppIcons.CheckBox
                        else -> AppIcons.CheckBoxOutlineBlank
                    },
                contentDescription = null,
                tint =
                    when {
                        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant
                        isChecked -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                modifier = Modifier.size(20.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = note.title.ifBlank { stringResource(R.string.notes_untitled) },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (lockedByOtherTitle != null) {
                    Text(
                        text = stringResource(R.string.notes_locked_by_tab, lockedByOtherTitle),
                        style = MaterialTheme.typography.labelSmall,
                        color = AppTheme.colors.warning,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("note_picker_locked_${note.id}"),
                    )
                } else if (attachedToCurrent) {
                    Text(
                        text = stringResource(R.string.notes_attached_to_current_tab),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else if (!note.scheduleSummary.isNullOrBlank()) {
                    Text(
                        text = note.scheduleSummary.orEmpty(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (note.schedule != null) {
                Icon(
                    imageVector =
                        if (note.alert.alertType == AlertType.ALARM) {
                            AppIcons.Schedule
                        } else {
                            Icons.Rounded.Notifications
                        },
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

/** Optional "Attach Notes" section rendered inside `NewTabSheet` for coding-agent tabs. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun NewTabAttachedNotesSection(
    selectedNotes: List<ReminderNote>,
    onOpenPicker: () -> Unit,
    onRemoveNote: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth().testTag("new_tab_attached_notes_section"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stringResource(R.string.notes_new_tab_section_label),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ThemedOutlinedButton(
                onClick = onOpenPicker,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                modifier = Modifier.testTag("new_tab_add_notes_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Add,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text =
                        if (selectedNotes.isEmpty()) {
                            stringResource(R.string.notes_new_tab_add_button)
                        } else {
                            stringResource(R.string.notes_new_tab_edit_button, selectedNotes.size)
                        },
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }

        if (selectedNotes.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (note in selectedNotes) {
                    AttachedNoteChip(
                        note = note,
                        onOpen = onOpenPicker,
                        onDetach = { onRemoveNote(note.id) },
                        chipTag = "new_tab_note_chip_${note.id}",
                        detachTag = "new_tab_note_chip_remove_${note.id}",
                    )
                }
            }
        }
    }
}

/**
 * Compact horizontal chip strip rendered right below the top bar inside an open agent tab when it
 * has one or more attached notes. Tapping a chip jumps straight to that note in the Notes tab;
 * tapping `x` detaches it.
 */
@Composable
fun AttachedNoteChipsBar(
    attachedNotes: List<ReminderNote>,
    onOpenNote: (String) -> Unit,
    onDetachNote: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (attachedNotes.isEmpty()) return
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier.fillMaxWidth().testTag("attached_notes_bar"),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            val chipsScrollState = rememberScrollState()
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .horizontalFadingEdges(chipsScrollState, StripFadeLength)
                        .horizontalScroll(chipsScrollState)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (note in attachedNotes) {
                    AttachedNoteChip(
                        note = note,
                        onOpen = { onOpenNote(note.id) },
                        onDetach = { onDetachNote(note.id) },
                        chipTag = "attached_note_chip_${note.id}",
                        detachTag = "attached_note_detach_${note.id}",
                    )
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

@Composable
private fun AttachedNoteChip(
    note: ReminderNote,
    onOpen: () -> Unit,
    onDetach: () -> Unit,
    chipTag: String,
    detachTag: String,
) {
    val label = note.title.ifBlank { stringResource(R.string.notes_untitled) }
    val shape = themedCorner(14.dp)
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.88f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
        modifier = Modifier.clip(shape).clickable(onClick = onOpen).testTag(chipTag),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        ) {
            Icon(
                imageVector = AppIcons.Description,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 160.dp),
            )
            Box(
                contentAlignment = Alignment.Center,
                modifier =
                    Modifier.size(22.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onDetach)
                        .testTag(detachTag),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription =
                        stringResource(R.string.notes_chip_detach_description, label),
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.size(13.dp),
                )
            }
        }
    }
}
