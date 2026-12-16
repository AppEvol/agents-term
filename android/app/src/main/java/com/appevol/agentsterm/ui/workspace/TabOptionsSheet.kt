package com.appevol.agentsterm.ui.workspace

import androidx.annotation.StringRes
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
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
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
import com.appevol.agentsterm.data.folderName
import com.appevol.agentsterm.data.isShell
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.MonoFontFamily
import com.appevol.agentsterm.ui.theme.statusColor
import com.appevol.agentsterm.ui.theme.statusLabel
import com.appevol.agentsterm.ui.theme.themedCorner

@Immutable
internal data class TabOptionsUiState(
    val tab: TabRecord,
    val agentLabel: String,
    val isFinished: Boolean,
    val modelLabel: String?,
    val systemPromptStatus: SystemPromptStatus,
)

@Immutable
internal data class TabOptionsActions(
    val onRename: () -> Unit = {},
    val onTogglePin: () -> Unit = {},
    val onToggleTaskDone: () -> Unit = {},
    val onClose: () -> Unit = {},
    val onChangeModel: () -> Unit = {},
    val onChangePermission: () -> Unit = {},
    val onChangeSystemPrompt: () -> Unit = {},
    val onDismiss: () -> Unit = {},
)

internal enum class SystemPromptStatus(@param:StringRes val labelRes: Int) {
    EMPTY(R.string.tab_option_value_empty),
    DEFAULT(R.string.tab_option_value_default),
    CUSTOM(R.string.tab_option_value_custom),
}

internal fun resolveSystemPromptStatus(
    systemPrompt: String?,
    defaultSystemPrompt: String,
): SystemPromptStatus =
    when {
        systemPrompt.isNullOrBlank() -> SystemPromptStatus.EMPTY
        systemPrompt.trim() == defaultSystemPrompt.trim() -> SystemPromptStatus.DEFAULT
        else -> SystemPromptStatus.CUSTOM
    }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TabOptionsSheet(
    uiState: TabOptionsUiState,
    actions: TabOptionsActions,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = actions.onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        TabOptionsContent(uiState = uiState, actions = actions)
    }
}

@Composable
internal fun TabOptionsContent(
    uiState: TabOptionsUiState,
    actions: TabOptionsActions,
) {
    val tab = uiState.tab
    val showTaskDoneToggle = !tab.agent.isShell && tab.status != TabStatus.WORKING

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
        )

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

        if (!tab.agent.isShell) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TabConfigOptionRow(
                    icon = AppIcons.AutoAwesome,
                    title = stringResource(R.string.tab_option_model_label),
                    value = uiState.modelLabel ?: stringResource(R.string.tab_option_value_default),
                    onClick = actions.onChangeModel,
                    modifier = Modifier.testTag("tab_option_model"),
                )
                TabConfigOptionRow(
                    icon = AppIcons.Shield,
                    title = stringResource(R.string.tab_option_permission_label),
                    value = tab.permissionMode.displayLabel(),
                    onClick = actions.onChangePermission,
                    modifier = Modifier.testTag("tab_option_permission"),
                )
                TabConfigOptionRow(
                    icon = AppIcons.Tune,
                    title = stringResource(R.string.tab_option_system_prompt_label),
                    value = stringResource(uiState.systemPromptStatus.labelRes),
                    onClick = actions.onChangeSystemPrompt,
                    modifier = Modifier.testTag("tab_option_system_prompt"),
                )
            }
        }
    }
}

@Composable
private fun TabOptionsHeader(
    tab: TabRecord,
    agentLabel: String,
    isFinished: Boolean,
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
            Box(
                modifier =
                    Modifier.size(10.dp)
                        .clip(CircleShape)
                        .background(statusColor(tab.status, AppTheme.colors)),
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
                listOf(agentLabel, tab.folderName).filter { it.isNotBlank() }.joinToString(" · ")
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
                    fontFamily = MonoFontFamily,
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
