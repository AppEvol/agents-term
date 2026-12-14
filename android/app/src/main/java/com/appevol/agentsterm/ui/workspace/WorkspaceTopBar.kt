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
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.R
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.NoteStatus
import com.appevol.agentsterm.data.ReminderNote
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.data.agentLabel
import com.appevol.agentsterm.data.folderName
import com.appevol.agentsterm.data.isShell
import com.appevol.agentsterm.feature.reminders.R as RemindersR
import com.appevol.agentsterm.ui.TabStatusDot
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.MonoFontFamily
import com.appevol.agentsterm.ui.theme.ThemedDropdownMenu
import com.appevol.agentsterm.ui.theme.TitleBarBackground
import com.appevol.agentsterm.ui.theme.TitleBarIconButton
import com.appevol.agentsterm.ui.theme.statusLabel
import com.appevol.agentsterm.ui.theme.themedCorner
import com.appevol.agentsterm.ui.theme.titleBarColors
import com.appevol.agentsterm.ui.theme.titleBarTitleStyle

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WorkspaceTopBar(
    state: WorkspaceChromeState,
    activeTab: TabRecord?,
    activeTabFinished: Boolean,
    activeModelInfo: String?,
    isExpanded: Boolean,
    uiState: WorkspaceChromeUiState,
    actions: WorkspaceActions,
) {
    val titleBar = AppTheme.titleBar
    TitleBarBackground {
        TopAppBar(
            modifier = Modifier.testTag("workspace_top_bar"),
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
                    isNotesSelected = uiState.isNotesSelected,
                    notes = uiState.notes,
                    activeTabFinished = activeTabFinished,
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
                TitleBarIconButton(
                    onClick = actions.onNewTab,
                    enabled = state.canCreateTab,
                    modifier = Modifier.testTag("top_new_tab_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = newTabButtonLabel(state.canCreateTab),
                    )
                }
                WorkspaceOverflowMenuButton(
                    state = state,
                    activeTab = activeTab,
                    activeTabFinished = activeTabFinished,
                    activeModelInfo = activeModelInfo,
                    uiState = uiState,
                    actions = actions,
                )
            },
        )
    }
}

private fun defaultAgentTitlePrefixes(
    tab: TabRecord,
    serverInfo: ServerInfo?,
): Set<String> = buildSet {
    add(tab.agentLabel(serverInfo))
    add(tab.agent.wireValue)
    if (tab.agent == AgentKind.Agy) add("Antigravity")
    if (tab.agent == AgentKind.Claude) add("Claude")
    if (tab.agent == AgentKind.Codex) add("Codex")
    if (tab.agent.isShell) {
        add("Shell")
        add("Terminal")
    }
}

internal fun isTopBarTitleDuplicateOfSubtitle(
    tab: TabRecord,
    serverInfo: ServerInfo?,
): Boolean {
    val normalizedTitle = tab.title.trim()
    val folder = tab.folderName.trim()
    if (normalizedTitle.isEmpty() || folder.isEmpty()) return false
    return defaultAgentTitlePrefixes(tab, serverInfo).any { prefix ->
        normalizedTitle.equals("$prefix · $folder", ignoreCase = true)
    }
}

internal fun resolveTopBarSubtitle(
    tab: TabRecord,
    serverInfo: ServerInfo?,
    activeTabFinished: Boolean,
): String? {
    if (isTopBarTitleDuplicateOfSubtitle(tab, serverInfo)) {
        return if (!activeTabFinished && tab.status != TabStatus.IDLE) {
            statusLabel(tab.status)
        } else {
            null
        }
    }
    val context =
        listOf(tab.agentLabel(serverInfo), tab.folderName)
            .filter { it.isNotBlank() }
            .joinToString(" · ")
    return context.takeIf { it.isNotEmpty() }
}

@Composable
private fun WorkspaceTopBarTitle(
    state: WorkspaceChromeState,
    activeTab: TabRecord?,
    isNotesSelected: Boolean,
    notes: List<ReminderNote>,
    activeTabFinished: Boolean,
    onToggleTaskSummary: () -> Unit,
) {
    val titleBar = AppTheme.titleBar
    val tabSubtitle =
        if (!isNotesSelected && activeTab != null) {
            resolveTopBarSubtitle(
                tab = activeTab,
                serverInfo = state.serverInfo,
                activeTabFinished = activeTabFinished,
            )
        } else {
            null
        }
    Column {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (!isNotesSelected && activeTab != null && tabSubtitle == null) {
                TopBarTabIndicators(
                    activeTab = activeTab,
                    activeTabFinished = activeTabFinished,
                )
            }
            Text(
                text =
                    when {
                        isNotesSelected -> stringResource(RemindersR.string.notes_tab_label)
                        activeTab != null -> activeTab.title
                        else -> stringResource(R.string.app_name)
                    },
                style = titleBarTitleStyle(MaterialTheme.typography.titleMedium),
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
                    style = MaterialTheme.typography.labelSmall,
                    color = titleBar.mutedContent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else if (activeTab != null && tabSubtitle != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                TopBarTabIndicators(
                    activeTab = activeTab,
                    activeTabFinished = activeTabFinished,
                )
                Text(
                    text = tabSubtitle,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = MonoFontFamily,
                    color = titleBar.mutedContent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier =
                        Modifier.weight(1f, fill = false)
                            .clickable(onClick = onToggleTaskSummary)
                            .testTag("top_bar_tab_subtitle"),
                )
            }
        }
    }
}

@Composable
private fun TopBarTabIndicators(
    activeTab: TabRecord,
    activeTabFinished: Boolean,
) {
    val titleBar = AppTheme.titleBar
    if (activeTab.pinned) {
        Icon(
            imageVector = AppIcons.PushPin,
            contentDescription = stringResource(R.string.tab_pinned_indicator),
            tint = titleBar.content.copy(alpha = 0.85f),
            modifier = Modifier.size(12.dp).testTag("topbar_pinned_icon"),
        )
    }
    if (activeTabFinished) {
        Icon(
            imageVector = Icons.Rounded.CheckCircle,
            contentDescription = statusLabel(TabStatus.DONE),
            tint = titleBar.semantic.success,
            modifier = Modifier.size(13.dp).testTag("topbar_done_icon"),
        )
    } else {
        TabStatusDot(
            status = activeTab.status,
            dotSize = 7.dp,
            colors = titleBar.semantic,
            modifier = Modifier.testTag("top_bar_status_dot"),
        )
    }
}

@Composable
private fun WorkspaceOverflowMenuButton(
    state: WorkspaceChromeState,
    activeTab: TabRecord?,
    activeTabFinished: Boolean,
    activeModelInfo: String?,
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
            if (uiState.appUpdateState.updateAvailable && availableRelease != null) {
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
            if (!uiState.isNotesSelected && activeTab != null) {
                ActiveTabOverflowMenuItems(
                    activeTab = activeTab,
                    activeTabFinished = activeTabFinished,
                    activeModelInfo = activeModelInfo,
                    defaultSystemPrompt = uiState.defaultSystemPrompt,
                    actions = actions,
                )
            }
            DropdownMenuItem(
                text = {
                    Text(
                        if (state.closedTabs.isNotEmpty()) {
                            stringResource(
                                R.string.action_recently_closed_tabs_count,
                                state.closedTabs.size,
                            )
                        } else {
                            stringResource(R.string.action_recently_closed_tabs)
                        },
                    )
                },
                onClick = {
                    actions.onToggleOverflow(false)
                    actions.onOpenRecentlyClosed()
                },
                modifier = Modifier.testTag("menu_recently_closed_tabs"),
            )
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

@Composable
private fun ActiveTabOverflowMenuItems(
    activeTab: TabRecord,
    activeTabFinished: Boolean,
    activeModelInfo: String?,
    defaultSystemPrompt: String,
    actions: WorkspaceActions,
) {
    DropdownMenuItem(
        text = { Text(stringResource(R.string.action_rename_tab)) },
        onClick = {
            actions.onToggleOverflow(false)
            actions.onRenameTab()
        },
        modifier = Modifier.testTag("menu_rename_tab"),
    )
    DropdownMenuItem(
        text = {
            Text(
                stringResource(
                    if (activeTab.pinned) R.string.action_unpin_tab else R.string.action_pin_tab,
                ),
            )
        },
        onClick = {
            actions.onToggleOverflow(false)
            actions.onTogglePinTab(activeTab, !activeTab.pinned)
        },
        modifier = Modifier.testTag("menu_toggle_pin_tab"),
    )
    if (!activeTab.agent.isShell) {
        DropdownMenuItem(
            text = { Text("Model (${activeModelInfo ?: "Default"})") },
            onClick = {
                actions.onToggleOverflow(false)
                actions.onChangeModel()
            },
            modifier = Modifier.testTag("menu_change_model"),
        )
        DropdownMenuItem(
            text = { Text(formatPermissionModeMenuLabel(activeTab.permissionMode)) },
            onClick = {
                actions.onToggleOverflow(false)
                actions.onChangePermission()
            },
            modifier = Modifier.testTag("menu_permission_mode"),
        )
        val activeSystemPrompt = activeTab.systemPrompt
        val systemPromptStatus =
            when {
                activeSystemPrompt.isNullOrBlank() -> "Empty"
                activeSystemPrompt.trim() == defaultSystemPrompt.trim() -> "Default"
                else -> "Custom"
            }
        DropdownMenuItem(
            text = { Text("System prompt ($systemPromptStatus)") },
            onClick = {
                actions.onToggleOverflow(false)
                actions.onChangeSystemPrompt()
            },
            modifier = Modifier.testTag("menu_system_prompt"),
        )
        if (activeTab.status != TabStatus.WORKING) {
            DropdownMenuItem(
                text = {
                    Text(
                        stringResource(
                            if (activeTabFinished) R.string.action_mark_tab_active
                            else R.string.action_mark_task_done,
                        ),
                    )
                },
                onClick = {
                    actions.onToggleOverflow(false)
                    actions.onToggleTaskDone(activeTab, !activeTabFinished)
                },
                modifier = Modifier.testTag("menu_toggle_task_done"),
            )
        }
    }
    DropdownMenuItem(
        text = {
            Text(
                text = stringResource(R.string.action_close_tab),
                color = AppTheme.colors.danger,
            )
        },
        onClick = {
            actions.onToggleOverflow(false)
            actions.onDeleteTab(activeTab.id)
        },
        modifier = Modifier.testTag("menu_close_tab"),
    )
}
