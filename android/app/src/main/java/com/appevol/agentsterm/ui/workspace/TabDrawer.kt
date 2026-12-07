package com.appevol.agentsterm.ui.workspace

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.R
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.TabActivity
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.data.agentLabel
import com.appevol.agentsterm.data.folderName
import com.appevol.agentsterm.data.isShell
import com.appevol.agentsterm.ui.TabStatusDot
import com.appevol.agentsterm.ui.UnreadDot
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.DrawerActionRole
import com.appevol.agentsterm.ui.theme.DrawerBackdropMascot
import com.appevol.agentsterm.ui.theme.MonoFontFamily
import com.appevol.agentsterm.ui.theme.PrimaryActionButton
import com.appevol.agentsterm.ui.theme.SectionCaptionRole
import com.appevol.agentsterm.ui.theme.ThemedCompactActionChip
import com.appevol.agentsterm.ui.theme.ThemedDrawerActionCard
import com.appevol.agentsterm.ui.theme.ThemedDrawerTabCard
import com.appevol.agentsterm.ui.theme.ThemedPanelHeaderCard
import com.appevol.agentsterm.ui.theme.activityChip
import com.appevol.agentsterm.ui.theme.sectionCaptionStyle
import com.appevol.agentsterm.ui.theme.sidebarBackdrop
import com.appevol.agentsterm.ui.theme.statusLabel
import com.appevol.agentsterm.ui.theme.themedCorner

@Composable
fun TabDrawerContent(
    state: WorkspaceChromeState,
    debugSharingEnabled: Boolean = false,
    onSelectTab: (String) -> Unit,
    onNewTab: () -> Unit,
    onDeleteTab: (String) -> Unit,
    onTogglePinTab: (TabRecord, Boolean) -> Unit = { _, _ -> },
    onCloseFinishedTabs: () -> Unit = {},
    onOpenRecentlyClosed: () -> Unit = {},
    onOpenSettings: () -> Unit,
    onOpenAppSettings: () -> Unit = {},
    onReconnect: () -> Unit,
) {
    ModalDrawerSheet(
        drawerContainerColor = AppTheme.surfaces.sidebarContainer,
        modifier = Modifier.width(320.dp),
    ) {
        TabSidebarBody(
            state = state,
            debugSharingEnabled = debugSharingEnabled,
            onSelectTab = onSelectTab,
            onNewTab = onNewTab,
            onDeleteTab = onDeleteTab,
            onTogglePinTab = onTogglePinTab,
            onCloseFinishedTabs = onCloseFinishedTabs,
            onOpenRecentlyClosed = onOpenRecentlyClosed,
            onOpenSettings = onOpenSettings,
            onOpenAppSettings = onOpenAppSettings,
            onReconnect = onReconnect,
        )
    }
}

/** How tall the drawer backdrop mascot stands in the empty space under the tab list. */
private val DrawerRobotHeight = 104.dp

@Composable
fun TabSidebarBody(
    state: WorkspaceChromeState,
    onSelectTab: (String) -> Unit,
    onNewTab: () -> Unit,
    onDeleteTab: (String) -> Unit,
    onOpenSettings: () -> Unit,
    onReconnect: () -> Unit,
    modifier: Modifier = Modifier,
    debugSharingEnabled: Boolean = false,
    onTogglePinTab: (TabRecord, Boolean) -> Unit = { _, _ -> },
    onCloseFinishedTabs: () -> Unit = {},
    onOpenRecentlyClosed: () -> Unit = {},
    onOpenAppSettings: () -> Unit = {},
) {
    Column(
        modifier =
            modifier
                .fillMaxHeight()
                .sidebarBackdrop()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        // VM connection status card
        val drawer = AppTheme.drawer
        ThemedPanelHeaderCard(
            modifier = Modifier.fillMaxWidth(),
            emblem = {
                Icon(
                    imageVector = AppIcons.Terminal,
                    contentDescription = null,
                    modifier = Modifier.size(26.dp),
                )
            },
        ) { header ->
            val connColor =
                when (state.connectionState) {
                    ConnectionState.CONNECTED -> header.semantic.success
                    ConnectionState.CONNECTING -> header.semantic.info
                    ConnectionState.ERROR,
                    ConnectionState.AUTH_ERROR -> header.semantic.danger
                    ConnectionState.DISCONNECTED -> header.semantic.idle
                }
            Box(
                modifier =
                    Modifier.size(10.dp)
                        .clip(CircleShape)
                        .background(connColor)
                        .then(
                            header.statusDotBorder?.let { Modifier.border(it, CircleShape) }
                                ?: Modifier,
                        ),
            )
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text =
                        state.serverInfo?.hostname?.ifBlank { state.config.host }
                            ?: state.config.host.ifBlank {
                                stringResource(R.string.drawer_not_connected)
                            },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text =
                        if (state.config.host.isNotBlank()) {
                            "${state.config.host}:${state.config.port}"
                        } else {
                            "—"
                        },
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = MonoFontFamily,
                    color = header.mutedContent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(
                onClick = onReconnect,
                modifier = Modifier.testTag("drawer_reconnect_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = stringResource(R.string.action_reconnect),
                    modifier = Modifier.size(19.dp),
                )
            }
            IconButton(
                onClick = onOpenSettings,
                modifier = Modifier.testTag("drawer_settings_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Settings,
                    contentDescription = stringResource(R.string.action_vm_settings),
                    modifier = Modifier.size(19.dp),
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        PrimaryActionButton(
            onClick = onNewTab,
            enabled = state.canCreateTab,
            modifier = Modifier.fillMaxWidth().height(48.dp).testTag("drawer_new_tab_button"),
        ) {
            Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                text = newTabButtonLabel(state.canCreateTab),
                fontWeight = FontWeight.SemiBold,
            )
        }

        Spacer(Modifier.height(16.dp))

        val finishedTabIds = state.finishedTabIds
        val closableFinishedTabIds = state.closableFinishedTabIds
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = stringResource(R.string.drawer_persistent_tabs, state.tabs.size),
                style = sectionCaptionStyle(SectionCaptionRole.LIST_SECTION),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                // The title gives way first: wide (monospace) themes leave too little room, and
                // the count badge and the button must stay on one line.
                modifier = Modifier.weight(1f),
            )
            if (finishedTabIds.isNotEmpty()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val finishedBadge = drawer.finishedCountBadge
                    Surface(
                        shape = themedCorner(8.dp),
                        color = finishedBadge.containerColor,
                        border = finishedBadge.border,
                        modifier =
                            Modifier.semantics(mergeDescendants = true) {}
                                .testTag("drawer_finished_count_badge"),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = null,
                                tint = finishedBadge.contentColor,
                                modifier = Modifier.size(11.dp),
                            )
                            Text(
                                text =
                                    pluralStringResource(
                                        R.plurals.drawer_finished_count,
                                        finishedTabIds.size,
                                        finishedTabIds.size,
                                    ),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = finishedBadge.contentColor,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                    if (closableFinishedTabIds.isNotEmpty()) {
                        ThemedCompactActionChip(
                            label = stringResource(R.string.drawer_close_finished),
                            onClick = onCloseFinishedTabs,
                            modifier = Modifier.testTag("drawer_close_finished_button"),
                        )
                    }
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Spacer(Modifier.height(8.dp))

        if (state.tabs.isEmpty()) {
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(R.string.drawer_empty_tabs),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
            }
        } else {
            Box(modifier = Modifier.weight(1f)) {
                DrawerBackdropMascot(
                    modifier =
                        Modifier.align(Alignment.BottomEnd)
                            .padding(end = 10.dp)
                            .height(DrawerRobotHeight),
                )
                val orderedTabs = state.orderedTabs
                val pinnedTabs = orderedTabs.filter { it.pinned }
                val unpinnedTabs = orderedTabs.filterNot { it.pinned }
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(pinnedTabs, key = { it.id }) { tab ->
                        DrawerTabRow(
                            tab = tab,
                            agentLabel = tab.agentLabel(state.serverInfo),
                            selected = tab.id == state.activeTab?.id,
                            activity = state.activityOf(tab),
                            onClick = { onSelectTab(tab.id) },
                            onTogglePin = { onTogglePinTab(tab, false) },
                            onDelete = { onDeleteTab(tab.id) },
                        )
                    }
                    if (pinnedTabs.isNotEmpty() && unpinnedTabs.isNotEmpty()) {
                        item(key = "drawer_pinned_divider") {
                            HorizontalDivider(
                                color = MaterialTheme.colorScheme.outlineVariant,
                                modifier =
                                    Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        .testTag("drawer_pinned_divider"),
                            )
                        }
                    }
                    items(unpinnedTabs, key = { it.id }) { tab ->
                        DrawerTabRow(
                            tab = tab,
                            agentLabel = tab.agentLabel(state.serverInfo),
                            selected = tab.id == state.activeTab?.id,
                            activity = state.activityOf(tab),
                            onClick = { onSelectTab(tab.id) },
                            onTogglePin = { onTogglePinTab(tab, true) },
                            onDelete = { onDeleteTab(tab.id) },
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Spacer(Modifier.height(8.dp))

        ThemedDrawerActionCard(
            role = DrawerActionRole.HISTORY,
            onClick = onOpenRecentlyClosed,
            modifier = Modifier.fillMaxWidth().testTag("drawer_recently_closed_button"),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = AppIcons.History,
                    contentDescription = null,
                    tint =
                        if (state.closedTabs.isNotEmpty()) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    modifier = Modifier.size(19.dp),
                )
                Text(
                    text = stringResource(R.string.action_recently_closed_tabs),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                )
                if (state.closedTabs.isNotEmpty()) {
                    val closedBadge = drawer.closedCountBadge
                    Surface(
                        shape = themedCorner(8.dp),
                        color = closedBadge.containerColor,
                        border = closedBadge.border,
                    ) {
                        Text(
                            text = state.closedTabs.size.toString(),
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = MonoFontFamily,
                            fontWeight = FontWeight.SemiBold,
                            color = closedBadge.contentColor,
                            modifier =
                                Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                    .testTag("drawer_recently_closed_count"),
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        ThemedDrawerActionCard(
            role = DrawerActionRole.SETTINGS,
            onClick = onOpenAppSettings,
            modifier = Modifier.fillMaxWidth().testTag("drawer_app_settings_button"),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = if (debugSharingEnabled) AppIcons.BugReport else AppIcons.Tune,
                    contentDescription = null,
                    tint =
                        drawer.settingsIconTint(
                            debugSharingEnabled = debugSharingEnabled,
                            debugTint = AppTheme.colors.success,
                            defaultTint = MaterialTheme.colorScheme.primary,
                        ),
                    modifier = Modifier.size(19.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.action_app_settings),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    if (debugSharingEnabled) {
                        Text(
                            text = "VM debug sharing enabled",
                            style = MaterialTheme.typography.labelSmall,
                            color = AppTheme.colors.success,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DrawerTabRow(
    tab: TabRecord,
    agentLabel: String,
    selected: Boolean,
    activity: TabActivity,
    onClick: () -> Unit,
    onTogglePin: () -> Unit,
    onDelete: () -> Unit,
) {
    val isFinished = activity == TabActivity.FINISHED
    ThemedDrawerTabCard(
        selected = selected,
        finished = isFinished,
        onClick = onClick,
        modifier = Modifier.testTag("drawer_tab_${tab.id}"),
    ) { row ->
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isFinished) {
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = statusLabel(TabStatus.DONE),
                    tint = row.semantic.success,
                    modifier = Modifier.size(18.dp).testTag("drawer_tab_done_icon_${tab.id}"),
                )
            } else {
                TabStatusDot(
                    status = tab.status,
                    dotSize = 9.dp,
                    colors = row.semantic,
                )
            }
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = tab.title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight =
                            if (selected || tab.unread || isFinished) FontWeight.SemiBold
                            else row.unselectedTitleWeight,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (tab.unread && !selected) {
                        UnreadDot(modifier = Modifier.testTag("drawer_tab_unread_${tab.id}"))
                    }
                    if (isFinished) {
                        val badge = row.finishedBadge
                        Surface(
                            shape = themedCorner(6.dp),
                            color = badge.containerColor,
                            border = badge.border,
                            modifier = Modifier.testTag("drawer_tab_done_badge_${tab.id}"),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Check,
                                    contentDescription = null,
                                    tint = badge.contentColor,
                                    modifier = Modifier.size(11.dp),
                                )
                                Text(
                                    text = statusLabel(TabStatus.DONE),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = badge.contentColor,
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    text = "$agentLabel · ${tab.folderName}",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = MonoFontFamily,
                    color = row.mutedColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!isFinished) {
                    // Finished tabs say so in the hint below; every other tab is one of these two.
                    val working = activity == TabActivity.WORKING
                    Text(
                        text =
                            stringResource(
                                if (working) R.string.tab_activity_working
                                else R.string.tab_activity_waiting,
                            ),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (working) FontWeight.SemiBold else FontWeight.Normal,
                        fontStyle = row.activity.fontStyle,
                        color = row.activity.textColor(tab.status, working, row.semantic),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier =
                            Modifier.activityChip(row.activity.chip(working))
                                .testTag("drawer_tab_activity_${tab.id}"),
                    )
                }
                if (isFinished) {
                    Text(
                        text = stringResource(R.string.drawer_task_finished_hint),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = row.semantic.success,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("drawer_tab_done_hint_${tab.id}"),
                    )
                }
                val tabModel = tab.model
                if (!tab.agent.isShell && !tabModel.isNullOrBlank()) {
                    Text(
                        text = tabModel,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = MonoFontFamily,
                        color = row.accentColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val summaryText =
                    tab.taskSummary?.trim()?.takeIf { it.isNotEmpty() }
                        ?: tab.lastMessagePreview?.trim()?.takeIf { it.isNotEmpty() }
                if (summaryText != null) {
                    Text(
                        text = summaryText,
                        style = MaterialTheme.typography.bodySmall,
                        fontStyle = row.summaryFontStyle,
                        color = row.mutedColor.copy(alpha = 0.85f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("drawer_tab_summary_${tab.id}"),
                    )
                }
            }
            IconButton(
                onClick = onTogglePin,
                modifier = Modifier.size(36.dp).testTag("pin_tab_${tab.id}"),
            ) {
                Icon(
                    imageVector = if (tab.pinned) AppIcons.PushPin else AppIcons.PushPinOutlined,
                    contentDescription =
                        stringResource(
                            if (tab.pinned) R.string.action_unpin_tab else R.string.action_pin_tab,
                        ),
                    modifier = Modifier.size(17.dp),
                    tint =
                        if (tab.pinned) row.pinnedIconTint else row.mutedColor.copy(alpha = 0.65f),
                )
            }
            IconButton(
                onClick = onDelete,
                modifier = Modifier.size(36.dp).testTag("delete_tab_${tab.id}"),
            ) {
                Icon(
                    imageVector = if (isFinished) Icons.Rounded.Close else AppIcons.DeleteOutline,
                    contentDescription =
                        stringResource(
                            if (isFinished) R.string.action_close_finished_tab
                            else R.string.action_close_tab,
                        ),
                    modifier = Modifier.size(18.dp),
                    tint = if (isFinished) row.semantic.success else row.mutedColor,
                )
            }
        }
    }
}
