package com.appevol.agentsterm.ui.workspace

import android.content.ClipData
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.R
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.canChangeFolder
import com.appevol.agentsterm.data.folderName
import com.appevol.agentsterm.data.isPtyShell
import com.appevol.agentsterm.data.isShell
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.MonoFontFamily
import com.appevol.agentsterm.ui.theme.statusColor
import com.appevol.agentsterm.ui.theme.statusLabel
import com.appevol.agentsterm.ui.theme.themedCorner
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val COPY_FOLDER_FEEDBACK_MS = 1_800L

@Immutable
internal data class TabOptionsUiState(
    val tab: TabRecord,
    val agentLabel: String,
    val isFinished: Boolean,
)

@Immutable
internal data class TabOptionsActions(
    val onRename: () -> Unit = {},
    val onChangeFolder: () -> Unit = {},
    val onTogglePin: () -> Unit = {},
    val onToggleTaskDone: () -> Unit = {},
    val onClose: () -> Unit = {},
    val onChangePermission: () -> Unit = {},
    val onFindInTab: () -> Unit = {},
    val onShowMessage: (String) -> Unit = {},
    val onDismiss: () -> Unit = {},
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TabOptionsSheet(
    uiState: TabOptionsUiState,
    actions: TabOptionsActions,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val parentClipboard = LocalClipboard.current
    ModalBottomSheet(
        onDismissRequest = actions.onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        CompositionLocalProvider(LocalClipboard provides parentClipboard) {
            TabOptionsContent(uiState = uiState, actions = actions)
        }
    }
}

@Composable
internal fun TabOptionsContent(
    uiState: TabOptionsUiState,
    actions: TabOptionsActions,
) {
    val tab = uiState.tab
    val showTaskDoneToggle = !tab.agent.isShell && tab.status != TabStatus.WORKING
    val showFolderLocation = tab.cwd.isNotBlank() && !tab.isPtyShell
    val showFindInTab = !tab.isPtyShell
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val folderLabel = stringResource(R.string.tab_option_folder_label)
    val copiedFolderMsg = stringResource(R.string.snackbar_folder_copied)
    var copiedFolder by remember(tab.id, tab.cwd) { mutableStateOf(false) }

    if (copiedFolder) {
        LaunchedEffect(copiedFolder) {
            delay(COPY_FOLDER_FEEDBACK_MS)
            copiedFolder = false
        }
    }

    Column(
        modifier =
            Modifier.fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
                .testTag("tab_options_sheet"),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        TabOptionsHeader(
            tab = tab,
            agentLabel = uiState.agentLabel,
            isFinished = uiState.isFinished,
            showFolderNameInSubtitle = !showFolderLocation && !tab.isPtyShell,
        )

        if (showFolderLocation) {
            val copyFolder = {
                scope.launch {
                    clipboard.setClipEntry(
                        ClipEntry(ClipData.newPlainText(folderLabel, tab.cwd)),
                    )
                }
                copiedFolder = true
                actions.onShowMessage(copiedFolderMsg)
            }
            TabFolderLocationRow(
                cwd = tab.cwd,
                canChangeFolder = tab.canChangeFolder,
                copied = copiedFolder,
                onChangeFolder = actions.onChangeFolder,
                onCopyFolder = copyFolder,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth().testTag("tab_options_quick_actions"),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TabQuickActionTile(
                icon = Icons.Rounded.Edit,
                label = stringResource(R.string.tab_option_rename_short),
                actionDescription = stringResource(R.string.action_rename_tab),
                tone = TabQuickActionTone.DEFAULT,
                onClick = actions.onRename,
                modifier = Modifier.weight(1f).testTag("tab_option_rename"),
            )
            TabQuickActionTile(
                icon = if (tab.pinned) AppIcons.PushPin else AppIcons.PushPinOutlined,
                label =
                    stringResource(
                        if (tab.pinned) R.string.tab_option_unpin_short
                        else R.string.tab_option_pin_short,
                    ),
                actionDescription =
                    stringResource(
                        if (tab.pinned) R.string.action_unpin_tab else R.string.action_pin_tab,
                    ),
                tone = if (tab.pinned) TabQuickActionTone.ACTIVE else TabQuickActionTone.DEFAULT,
                onClick = actions.onTogglePin,
                modifier = Modifier.weight(1f).testTag("tab_option_toggle_pin"),
            )
            if (showTaskDoneToggle) {
                TabQuickActionTile(
                    icon =
                        if (uiState.isFinished) AppIcons.RestartAlt
                        else AppIcons.CheckCircleOutline,
                    label =
                        stringResource(
                            if (uiState.isFinished) R.string.tab_option_active_short
                            else R.string.tab_option_done_short,
                        ),
                    actionDescription =
                        stringResource(
                            if (uiState.isFinished) R.string.action_mark_tab_active
                            else R.string.action_mark_task_done,
                        ),
                    tone =
                        if (uiState.isFinished) TabQuickActionTone.SUCCESS
                        else TabQuickActionTone.DEFAULT,
                    onClick = actions.onToggleTaskDone,
                    modifier = Modifier.weight(1f).testTag("tab_option_toggle_task_done"),
                )
            }
            TabQuickActionTile(
                icon = AppIcons.DeleteOutline,
                label = stringResource(R.string.tab_option_close_short),
                actionDescription = stringResource(R.string.action_close_tab),
                tone = TabQuickActionTone.DANGER,
                onClick = actions.onClose,
                modifier = Modifier.weight(1f).testTag("tab_option_close"),
            )
        }

        if (showFindInTab) {
            TabConfigOptionRow(
                icon = Icons.Rounded.Search,
                title = stringResource(R.string.tab_option_find_title),
                value = stringResource(R.string.tab_option_find_subtitle),
                monospaceValue = false,
                onClick = actions.onFindInTab,
                modifier = Modifier.testTag("tab_option_find"),
            )
        }

        if (!tab.agent.isShell) {
            TabConfigOptionRow(
                icon = AppIcons.Shield,
                title = stringResource(R.string.tab_option_permission_label),
                value = tab.permissionMode.displayLabel(),
                onClick = actions.onChangePermission,
                modifier = Modifier.testTag("tab_option_permission"),
            )
        }
    }
}

@Composable
private fun TabOptionsHeader(
    tab: TabRecord,
    agentLabel: String,
    isFinished: Boolean,
    showFolderNameInSubtitle: Boolean,
) {
    Row(
        modifier = Modifier.fillMaxWidth().testTag("tab_options_header"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (isFinished) {
            Icon(
                imageVector = Icons.Rounded.CheckCircle,
                contentDescription = statusLabel(TabStatus.DONE),
                tint = AppTheme.colors.success,
                modifier = Modifier.size(18.dp),
            )
        } else {
            val displayStatus = if (tab.status == TabStatus.DONE) TabStatus.IDLE else tab.status
            Box(
                modifier =
                    Modifier.size(10.dp)
                        .clip(CircleShape)
                        .background(statusColor(displayStatus, AppTheme.colors)),
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (tab.pinned) {
                    Icon(
                        imageVector = AppIcons.PushPin,
                        contentDescription = stringResource(R.string.tab_pinned_indicator),
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(14.dp),
                    )
                }
                Text(
                    text = tab.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val subtitle =
                if (showFolderNameInSubtitle) {
                    listOf(agentLabel, tab.folderName)
                        .filter { it.isNotBlank() }
                        .joinToString(" · ")
                } else {
                    agentLabel.trim()
                }
            if (subtitle.isNotEmpty()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = MonoFontFamily,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun TabFolderLocationRow(
    cwd: String,
    canChangeFolder: Boolean,
    copied: Boolean,
    onChangeFolder: () -> Unit,
    onCopyFolder: () -> Unit,
) {
    val shape = themedCorner(12.dp)
    val copyLabel = stringResource(R.string.tab_option_copy_folder)
    val changeLabel = stringResource(R.string.action_change_folder)
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Surface(
            shape = shape,
            color = MaterialTheme.colorScheme.surfaceContainer,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier =
                Modifier.weight(1f)
                    .heightIn(min = 48.dp)
                    .clip(shape)
                    .clickable(
                        role = Role.Button,
                        onClickLabel = if (canChangeFolder) changeLabel else copyLabel,
                        onClick = if (canChangeFolder) onChangeFolder else onCopyFolder,
                    )
                    .testTag("tab_option_folder"),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    imageVector = AppIcons.Folder,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(19.dp),
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = stringResource(R.string.tab_option_folder_label),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = cwd,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = MonoFontFamily,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Icon(
                    imageVector =
                        if (canChangeFolder) {
                            Icons.Rounded.Edit
                        } else if (copied) {
                            Icons.Rounded.Check
                        } else {
                            AppIcons.ContentCopy
                        },
                    contentDescription = null,
                    tint =
                        if (!canChangeFolder && copied) AppTheme.colors.success
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        if (canChangeFolder) {
            Surface(
                shape = shape,
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier =
                    Modifier.size(48.dp)
                        .clip(shape)
                        .semantics {
                            role = Role.Button
                            contentDescription = copyLabel
                        }
                        .clickable(onClick = onCopyFolder)
                        .testTag("tab_option_copy_folder"),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (copied) Icons.Rounded.Check else AppIcons.ContentCopy,
                        contentDescription = null,
                        tint =
                            if (copied) AppTheme.colors.success
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

private enum class TabQuickActionTone {
    DEFAULT,
    ACTIVE,
    SUCCESS,
    DANGER,
}

@Composable
private fun TabQuickActionTile(
    icon: ImageVector,
    label: String,
    actionDescription: String,
    tone: TabQuickActionTone,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = themedCorner(12.dp)
    val containerColor =
        when (tone) {
            TabQuickActionTone.DEFAULT -> MaterialTheme.colorScheme.surfaceContainer
            TabQuickActionTone.ACTIVE -> MaterialTheme.colorScheme.primaryContainer
            TabQuickActionTone.SUCCESS -> AppTheme.colors.success.copy(alpha = 0.14f)
            TabQuickActionTone.DANGER -> AppTheme.colors.danger.copy(alpha = 0.12f)
        }
    val borderStroke =
        when (tone) {
            TabQuickActionTone.DEFAULT ->
                BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            TabQuickActionTone.ACTIVE -> BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
            TabQuickActionTone.SUCCESS ->
                BorderStroke(1.dp, AppTheme.colors.success.copy(alpha = 0.5f))
            TabQuickActionTone.DANGER ->
                BorderStroke(1.dp, AppTheme.colors.danger.copy(alpha = 0.45f))
        }
    val iconTint =
        when (tone) {
            TabQuickActionTone.DEFAULT -> MaterialTheme.colorScheme.onSurface
            TabQuickActionTone.ACTIVE -> MaterialTheme.colorScheme.primary
            TabQuickActionTone.SUCCESS -> AppTheme.colors.success
            TabQuickActionTone.DANGER -> AppTheme.colors.danger
        }
    val labelColor =
        when (tone) {
            TabQuickActionTone.DEFAULT -> MaterialTheme.colorScheme.onSurface
            TabQuickActionTone.ACTIVE -> MaterialTheme.colorScheme.onPrimaryContainer
            TabQuickActionTone.SUCCESS -> AppTheme.colors.success
            TabQuickActionTone.DANGER -> AppTheme.colors.danger
        }

    Surface(
        shape = shape,
        color = containerColor,
        border = borderStroke,
        modifier =
            modifier
                .heightIn(min = 64.dp)
                .clip(shape)
                .semantics {
                    role = Role.Button
                    contentDescription = actionDescription
                }
                .clickable(onClick = onClick),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterVertically),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Medium,
                color = labelColor,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun TabConfigOptionRow(
    icon: ImageVector,
    title: String,
    value: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    monospaceValue: Boolean = true,
) {
    val shape = themedCorner(12.dp)
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier =
            modifier
                .fillMaxWidth()
                .heightIn(min = 54.dp)
                .clip(shape)
                .clickable(role = Role.Button, onClick = onClick),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = value,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily =
                        if (monospaceValue) MonoFontFamily
                        else MaterialTheme.typography.labelSmall.fontFamily,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}
