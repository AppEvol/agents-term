package com.appevol.agentsterm.skills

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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.R
import com.appevol.agentsterm.data.DEFAULT_MAX_ATTACHMENTS_PER_MESSAGE
import com.appevol.agentsterm.data.MessageSkill
import com.appevol.agentsterm.ui.chat.ComposerAttachments
import com.appevol.agentsterm.ui.chat.ComposerNotes
import com.appevol.agentsterm.ui.chat.LocalComposerNotes
import com.appevol.agentsterm.ui.chat.createCameraCaptureUri
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.StripFadeLength
import com.appevol.agentsterm.ui.theme.ThemedMiniPanel
import com.appevol.agentsterm.ui.theme.horizontalFadingEdges
import com.appevol.agentsterm.ui.theme.themedCorner

/**
 * ChatGPT-style `+` button anchored on the left of the composer.
 *
 * Opens a sleek rounded popup menu above `+` with circular-icon rows for Camera, Photos (when image
 * attachments are supported), Skills (on agent tabs, opening [SkillsPickerSheet]), and Notes (on
 * agent tabs, opening `NotePickerSheet`). Hidden completely when none of these are available.
 */
@Composable
internal fun ComposerPlusButton(
    attachments: ComposerAttachments?,
    skills: ComposerSkills?,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    notes: ComposerNotes? = LocalComposerNotes.current,
) {
    if (attachments == null && skills == null && notes == null) return

    val context = LocalContext.current
    val onAttach by rememberUpdatedState(attachments?.onAttach)
    val onAttachFiles by rememberUpdatedState(attachments?.onAttachFiles)
    var menuOpen by remember { mutableStateOf(false) }
    var skillsSheetOpen by remember { mutableStateOf(false) }
    var captureUri by rememberSaveable { mutableStateOf<String?>(null) }

    val maxPickItems =
        (attachments?.limits?.maxPerMessage ?: DEFAULT_MAX_ATTACHMENTS_PER_MESSAGE).coerceAtLeast(2)
    val photoPicker =
        rememberLauncherForActivityResult(
            ActivityResultContracts.PickMultipleVisualMedia(maxItems = maxPickItems),
        ) { uris ->
            if (uris.isNotEmpty()) onAttach?.invoke(uris)
        }
    val filePicker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNotEmpty()) onAttachFiles?.invoke(uris)
        }
    val camera =
        rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { saved ->
            val uri = captureUri?.let(Uri::parse)
            captureUri = null
            if (saved && uri != null) onAttach?.invoke(listOf(uri))
        }

    fun launchOrExplain(missingMessage: Int, launch: () -> Unit) {
        try {
            launch()
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(context, missingMessage, Toast.LENGTH_SHORT).show()
        }
    }

    Box(modifier = modifier) {
        val composer = AppTheme.composer
        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier.size(40.dp)
                    .clip(composer.actionButtonShape)
                    .clickable(enabled = enabled) { menuOpen = true }
                    .testTag("composer_plus_button"),
        ) {
            Surface(
                shape = composer.actionButtonShape,
                color = composer.attachButtonFill.copy(alpha = if (enabled) 0.9f else 0.45f),
                border = composer.actionButtonBorder,
                modifier = Modifier.size(32.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = stringResource(R.string.action_composer_add),
                        tint =
                            MaterialTheme.colorScheme.onSurface.copy(
                                alpha = if (enabled) 0.9f else 0.4f,
                            ),
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }

        DropdownMenu(
            expanded = menuOpen,
            onDismissRequest = { menuOpen = false },
            offset = DpOffset(0.dp, (-8).dp),
            shape = themedCorner(20.dp),
            containerColor = AppTheme.surfaces.popupContainer,
            tonalElevation = 6.dp,
            shadowElevation = 8.dp,
            border = AppTheme.surfaces.popupBorder,
            modifier = Modifier.widthIn(min = 216.dp).testTag("composer_plus_menu"),
        ) {
            if (attachments != null) {
                ComposerPlusMenuRow(
                    icon = AppIcons.PhotoCamera,
                    label = stringResource(R.string.composer_menu_camera),
                    onClick = {
                        menuOpen = false
                        launchOrExplain(R.string.attachment_no_camera) {
                            val uri = createCameraCaptureUri(context)
                            captureUri = uri.toString()
                            camera.launch(uri)
                        }
                    },
                    modifier = Modifier.testTag("attach_camera"),
                )
                ComposerPlusMenuRow(
                    icon = AppIcons.PhotoLibrary,
                    label = stringResource(R.string.composer_menu_photos),
                    onClick = {
                        menuOpen = false
                        launchOrExplain(R.string.attachment_no_picker) {
                            photoPicker.launch(
                                PickVisualMediaRequest(
                                    ActivityResultContracts.PickVisualMedia.ImageAndVideo,
                                ),
                            )
                        }
                    },
                    modifier = Modifier.testTag("attach_photos"),
                )
                ComposerPlusMenuRow(
                    icon = AppIcons.Description,
                    label = stringResource(R.string.composer_menu_files),
                    onClick = {
                        menuOpen = false
                        launchOrExplain(R.string.attachment_no_file_picker) {
                            filePicker.launch(arrayOf("*/*"))
                        }
                    },
                    modifier = Modifier.testTag("attach_files"),
                )
            }
            if (attachments != null && (skills != null || notes != null)) {
                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                )
            }
            if (skills != null) {
                ComposerPlusMenuRow(
                    icon = AppIcons.AutoFixHigh,
                    label = stringResource(R.string.composer_menu_skills),
                    badgeCount = skills.active.size,
                    accented = skills.active.isNotEmpty(),
                    onClick = {
                        menuOpen = false
                        skillsSheetOpen = true
                    },
                    modifier = Modifier.testTag("composer_menu_skills"),
                )
            }
            if (notes != null) {
                ComposerPlusMenuRow(
                    icon = AppIcons.Description,
                    label = stringResource(R.string.composer_menu_notes),
                    badgeCount = notes.attachedCount,
                    accented = notes.attachedCount > 0,
                    onClick = {
                        menuOpen = false
                        notes.onOpenNotesPicker()
                    },
                    modifier = Modifier.testTag("composer_menu_notes"),
                )
            }
        }
    }

    if (skillsSheetOpen && skills != null) {
        SkillsPickerSheet(
            skills = skills,
            onDismiss = { skillsSheetOpen = false },
        )
    }
}

@Composable
private fun ComposerPlusMenuRow(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    badgeCount: Int = 0,
    accented: Boolean = false,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier =
            modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(onClick = onClick)
                .padding(horizontal = 14.dp, vertical = 8.dp),
    ) {
        Surface(
            shape = CircleShape,
            color =
                if (accented) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHighest
                },
            modifier = Modifier.size(36.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint =
                        if (accented) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                    modifier = Modifier.size(19.dp),
                )
            }
        }
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (badgeCount > 0) {
            Spacer(Modifier.weight(1f))
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer,
            ) {
                Text(
                    text = badgeCount.toString(),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                )
            }
        }
    }
}

/** Modal bottom sheet listing built-in skills that can be toggled for the next message. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SkillsPickerSheet(
    skills: ComposerSkills,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        SkillsPickerSheetContent(
            skills = skills,
            onToggleSkill = { skillId ->
                skills.onToggle(skillId)
                onDismiss()
            },
        )
    }
}

@Composable
internal fun SkillsPickerSheetContent(
    skills: ComposerSkills,
    onToggleSkill: (String) -> Unit,
) {
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
                .testTag("skills_picker_sheet"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = stringResource(R.string.skills_sheet_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(R.string.skills_sheet_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (skill in skills.allSkills) {
                val available = skills.isAvailable(skill)
                val isSelected = available && skills.isSelected(skill.id)
                SkillOptionCard(
                    skill = skill,
                    available = available,
                    unavailableHint = skills.unavailableHint(skill),
                    isSelected = isSelected,
                    onClick = { onToggleSkill(skill.id) },
                )
            }
        }
    }
}

@Composable
private fun SkillOptionCard(
    skill: BuiltInSkill,
    available: Boolean,
    unavailableHint: String,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    val containerColor =
        when {
            isSelected -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
            else -> MaterialTheme.colorScheme.surfaceContainer
        }
    val borderColor =
        when {
            isSelected -> MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
            else -> MaterialTheme.colorScheme.outlineVariant
        }
    Surface(
        shape = themedCorner(14.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
        modifier =
            Modifier.fillMaxWidth()
                .alpha(if (available) 1f else 0.58f)
                .clip(themedCorner(14.dp))
                .clickable(enabled = available, onClick = onClick)
                .semantics { selected = isSelected }
                .testTag("skill_option_${skill.id}"),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Surface(
                shape = CircleShape,
                color =
                    if (isSelected) {
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHighest
                    },
                modifier = Modifier.size(40.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = skill.icon,
                        contentDescription = null,
                        tint =
                            if (isSelected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = skill.name,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    color =
                        if (isSelected) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = skill.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!available) {
                    Text(
                        text = unavailableHint,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = AppTheme.colors.warning,
                        modifier = Modifier.testTag("skill_unavailable_${skill.id}"),
                    )
                }
            }

            if (isSelected) {
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

/** Removable pill chips for skills attached to the message being composed (next message only). */
@Composable
internal fun ActiveSkillsRow(
    active: List<BuiltInSkill>,
    onRemove: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scrollState = rememberScrollState()
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier =
            modifier
                .fillMaxWidth()
                .horizontalFadingEdges(scrollState, StripFadeLength)
                .horizontalScroll(scrollState)
                .testTag("active_skills_row"),
    ) {
        for (skill in active) {
            ActiveSkillChip(
                skill = skill,
                onRemove = { onRemove(skill.id) },
            )
        }
    }
}

@Composable
private fun ActiveSkillChip(
    skill: BuiltInSkill,
    onRemove: () -> Unit,
) {
    ThemedMiniPanel(
        shape = themedCorner(16.dp),
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.82f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
        modifier = Modifier.testTag("active_skill_chip_${skill.id}"),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        ) {
            Icon(
                imageVector = skill.icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(15.dp),
            )
            Text(
                text = skill.name,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Box(
                contentAlignment = Alignment.Center,
                modifier =
                    Modifier.size(22.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onRemove)
                        .testTag("remove_skill_${skill.id}"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.skills_remove_chip, skill.name),
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    }
}

/** Subtle skill pills shown on sent user message bubbles when skill metadata is present. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MessageSkillsRow(
    messageId: String,
    skills: List<MessageSkill>,
    modifier: Modifier = Modifier,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = modifier.testTag("message_skills_$messageId"),
    ) {
        for (ref in skills) {
            SkillBadgePill(
                ref = ref,
                modifier = Modifier.testTag("message_skill_${messageId}_${ref.id}"),
            )
        }
    }
}

/** Compact skill pills shown in the queued-messages tray when a queued message carries skills. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun QueuedSkillBadges(
    queuedId: String,
    skills: List<MessageSkill>,
    modifier: Modifier = Modifier,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = modifier.testTag("queued_skills_$queuedId"),
    ) {
        for (ref in skills) {
            SkillBadgePill(
                ref = ref,
                modifier = Modifier.testTag("queued_skill_${queuedId}_${ref.id}"),
            )
        }
    }
}

@Composable
private fun SkillBadgePill(
    ref: MessageSkill,
    modifier: Modifier = Modifier,
) {
    val builtIn = remember(ref.id) { SkillRegistry.byId(ref.id) }
    val label = ref.name.ifBlank { builtIn?.name ?: ref.id }
    val icon = builtIn?.icon ?: AppIcons.AutoFixHigh

    Surface(
        shape = themedCorner(12.dp),
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.85f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)),
        modifier = modifier,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(12.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
