package com.appevol.agentsterm.ui.workspace

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.appevol.agentsterm.R
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.NoteStatus
import com.appevol.agentsterm.data.ReminderNote
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.data.isPtyShell
import com.appevol.agentsterm.data.isShell
import com.appevol.agentsterm.feature.reminders.R as RemindersR
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.MonoFontFamily
import com.appevol.agentsterm.ui.theme.ThemedDropdownMenu
import com.appevol.agentsterm.ui.theme.TitleBarBackground
import com.appevol.agentsterm.ui.theme.TitleBarIconButton
import com.appevol.agentsterm.ui.theme.themedCorner
import com.appevol.agentsterm.ui.theme.titleBarColors
import com.appevol.agentsterm.ui.theme.titleBarHasFramedPanel
import com.appevol.agentsterm.ui.theme.titleBarTitleStyle

/**
 * ~30% shorter than Material 3's default 64.dp top bar so chat messages get more vertical space.
 */
private val WorkspaceTopBarHeight = 46.dp

/**
 * The bar's height in themes that draw a framed panel behind its contents: the frame's inset and
 * outline would otherwise leave the two-line title touching the panel's edge.
 */
private val FramedWorkspaceTopBarHeight = 50.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WorkspaceTopBar(
    state: WorkspaceChromeState,
    activeTab: TabRecord?,
    activeModelInfo: String?,
    isExpanded: Boolean,
    uiState: WorkspaceChromeUiState,
    actions: WorkspaceActions,
) {
    val titleBar = AppTheme.titleBar
    val barHeight =
        if (titleBarHasFramedPanel) FramedWorkspaceTopBarHeight else WorkspaceTopBarHeight
    TitleBarBackground(barHeight = barHeight) {
        TopAppBar(
            modifier = Modifier.testTag("workspace_top_bar"),
            expandedHeight = barHeight,
            colors = titleBarColors(),
            navigationIcon = {
                if (!isExpanded) {
                    TitleBarIconButton(
                        onClick = actions.onOpenDrawer,
                        modifier = Modifier.testTag("open_drawer_button"),
                    ) {
                        BadgedBox(
                            badge = {
                                if (state.attentionCount > 0) {
                                    Badge { Text(state.attentionCount.toString()) }
                                }
                            },
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Menu,
                                contentDescription = stringResource(R.string.action_tabs),
                            )
                        }
                    }
                }
            },
            title = {
                WorkspaceTopBarTitle(
                    state = state,
                    activeTab = if (uiState.isNotesSelected) null else activeTab,
                    activeModelInfo = activeModelInfo,
                    isNotesSelected = uiState.isNotesSelected,
                    notes = uiState.notes,
                    onOpenModelPicker = actions.onChangeModel,
                    onToggleTaskSummary = actions.onToggleTaskSummary,
                )
            },
            actions = {
                if (uiState.debugSharingEnabled) {
                    TitleBarIconButton(
                        onClick = actions.onQuickDebugDump,
                        modifier = Modifier.testTag("top_debug_dump_button"),
                    ) {
                        Icon(
                            imageVector = AppIcons.BugReport,
                            contentDescription = stringResource(R.string.action_quick_debug_dump),
                            tint = titleBar.semantic.success,
                        )
                    }
                }
                WorkspaceOverflowMenuButton(
                    uiState = uiState,
                    actions = actions,
                )
            },
        )
    }
}

internal fun resolveTopBarHarnessLabel(
    tab: TabRecord,
    serverInfo: ServerInfo?,
): String {
    if (tab.isPtyShell) return "PTY Shell"
    val info = serverInfo?.agents?.firstOrNull { it.type == tab.agent }
    val fromServer =
        info?.name?.trim()?.takeIf { it.isNotEmpty() }
            ?: info?.label?.trim()?.takeIf { it.isNotEmpty() }
    if (fromServer != null) return fromServer
    return when (tab.agent) {
        AgentKind.Agy -> "Antigravity"
        AgentKind.Claude -> "Claude Code"
        AgentKind.Codex -> "Codex"
        AgentKind.Shell -> "Shell"
        is AgentKind.Other -> tab.agent.wireValue
    }
}

@Composable
private fun WorkspaceTopBarTitle(
    state: WorkspaceChromeState,
    activeTab: TabRecord?,
    activeModelInfo: String?,
    isNotesSelected: Boolean,
    notes: List<ReminderNote>,
    onOpenModelPicker: () -> Unit,
    onToggleTaskSummary: () -> Unit,
) {
    val titleBar = AppTheme.titleBar
    val isAgentTab = !isNotesSelected && activeTab != null && !activeTab.agent.isShell
    val harnessLabel =
        if (!isNotesSelected && activeTab != null) {
            resolveTopBarHarnessLabel(activeTab, state.serverInfo)
        } else {
            null
        }
    Column {
        if (isAgentTab) {
            val modelLabel = activeModelInfo?.trim()?.takeIf { it.isNotEmpty() } ?: "Default model"
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                modifier =
                    Modifier.clip(themedCorner(6.dp))
                        .clickable(
                            role = Role.Button,
                            onClickLabel = stringResource(R.string.action_change_model),
                            onClick = onOpenModelPicker,
                        )
                        .testTag("model_picker_chip"),
            ) {
                Text(
                    text = modelLabel,
                    style =
                        titleBarTitleStyle(MaterialTheme.typography.titleMedium)
                            .copy(lineHeight = 20.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Icon(
                    imageVector = AppIcons.ExpandMore,
                    contentDescription = null,
                    tint = titleBar.content.copy(alpha = 0.8f),
                    modifier = Modifier.size(20.dp),
                )
            }
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text =
                        when {
                            isNotesSelected -> stringResource(RemindersR.string.notes_tab_label)
                            activeTab != null -> activeTab.title
                            else -> stringResource(R.string.app_name)
                        },
                    style =
                        titleBarTitleStyle(MaterialTheme.typography.titleMedium)
                            .copy(lineHeight = 20.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier =
                        Modifier.weight(1f)
                            .clip(themedCorner(6.dp))
                            .clickable(
                                enabled = activeTab != null && !isNotesSelected,
                                onClickLabel = stringResource(R.string.action_toggle_task_summary),
                                onClick = onToggleTaskSummary,
                            )
                            .testTag("top_bar_tab_title"),
                )
            }
        }
        if (isNotesSelected) {
            val subtitle =
                if (state.connectionState != ConnectionState.CONNECTED) {
                    stringResource(R.string.drawer_not_connected)
                } else {
                    val activeCount = notes.count { it.status == NoteStatus.ACTIVE }
                    val upcomingCount = notes.count {
                        it.status == NoteStatus.ACTIVE &&
                            (it.schedule != null || it.snoozedUntilMs != null)
                    }
                    when {
                        activeCount == 0 -> stringResource(R.string.notes_topbar_empty)
                        upcomingCount > 0 ->
                            stringResource(
                                R.string.notes_topbar_active_upcoming,
                                activeCount,
                                upcomingCount,
                            )
                        else -> stringResource(R.string.notes_topbar_active_only, activeCount)
                    }
                }
            if (subtitle.isNotBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall.copy(lineHeight = 14.sp),
                    color = titleBar.mutedContent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else if (activeTab != null && !harnessLabel.isNullOrBlank()) {
            val showSubtitle =
                isAgentTab || !activeTab.title.trim().equals(harnessLabel, ignoreCase = true)
            if (showSubtitle) {
                Text(
                    text = harnessLabel,
                    style = MaterialTheme.typography.labelSmall.copy(lineHeight = 14.sp),
                    fontFamily = MonoFontFamily,
                    color = titleBar.mutedContent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier =
                        Modifier.clip(themedCorner(4.dp))
                            .clickable(
                                onClickLabel = stringResource(R.string.action_toggle_task_summary),
                                onClick = onToggleTaskSummary,
                            )
                            .testTag("top_bar_tab_subtitle"),
                )
            }
        }
    }
}

@Composable
private fun WorkspaceOverflowMenuButton(
    uiState: WorkspaceChromeUiState,
    actions: WorkspaceActions,
) {
    val titleBar = AppTheme.titleBar
    Box {
        TitleBarIconButton(
            onClick = { actions.onToggleOverflow(true) },
            modifier = Modifier.testTag("overflow_menu_button"),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Rounded.MoreVert,
                    contentDescription = stringResource(R.string.action_more),
                )
                if (uiState.appUpdateState.showOverflowBadge) {
                    Box(
                        modifier =
                            Modifier.align(Alignment.TopEnd)
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(titleBar.semantic.warning)
                                .testTag("overflow_update_badge"),
                    )
                }
            }
        }
        ThemedDropdownMenu(
            expanded = uiState.showOverflowMenu,
            onDismissRequest = { actions.onToggleOverflow(false) },
            modifier = Modifier.testTag("workspace_overflow_menu"),
        ) {
            val availableRelease = uiState.appUpdateState.latestRelease
            if (
                !uiState.appUpdateState.isPlayStoreManaged &&
                    uiState.appUpdateState.updateAvailable &&
                    availableRelease != null
            ) {
                DropdownMenuItem(
                    leadingIcon = {
                        Icon(
                            imageVector = AppIcons.SystemUpdate,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                    text = {
                        Column {
                            Text(
                                text = stringResource(R.string.menu_app_update_title),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text =
                                    stringResource(
                                        R.string.menu_app_update_subtitle,
                                        availableRelease.version.shortLabel,
                                    ),
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = MonoFontFamily,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    onClick = {
                        actions.onToggleOverflow(false)
                        actions.onOpenAppUpdate()
                    },
                    modifier = Modifier.testTag("menu_app_update"),
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.action_desktop)) },
                onClick = {
                    actions.onToggleOverflow(false)
                    actions.onOpenDesktop()
                },
                modifier = Modifier.testTag("menu_desktop"),
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.action_app_settings)) },
                onClick = {
                    actions.onToggleOverflow(false)
                    actions.onOpenAppSettings()
                },
                modifier = Modifier.testTag("menu_app_settings"),
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.action_vm_settings)) },
                onClick = {
                    actions.onToggleOverflow(false)
                    actions.onOpenSettings()
                },
                modifier = Modifier.testTag("menu_vm_settings"),
            )
        }
    }
}
