package com.appevol.agentsterm.ui.workspace

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.R
import com.appevol.agentsterm.data.AvailableAgentInfo
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.HostHealth
import com.appevol.agentsterm.data.MAX_OPEN_TABS
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.data.agentLabel
import com.appevol.agentsterm.data.formatModelChipLabel
import com.appevol.agentsterm.data.formatRelativeClosedTime
import com.appevol.agentsterm.data.isShell
import com.appevol.agentsterm.data.matchesSearchQuery
import com.appevol.agentsterm.data.resolveAgentModelCatalog
import com.appevol.agentsterm.feature.reminders.R as RemindersR
import com.appevol.agentsterm.ui.TabStatusDot
import com.appevol.agentsterm.ui.UnreadDot
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.DrawerActionRole
import com.appevol.agentsterm.ui.theme.DrawerBackdropMascot
import com.appevol.agentsterm.ui.theme.DrawerWhitespaceArtwork
import com.appevol.agentsterm.ui.theme.MonoFontFamily
import com.appevol.agentsterm.ui.theme.PrimaryActionButton
import com.appevol.agentsterm.ui.theme.SectionCaptionRole
import com.appevol.agentsterm.ui.theme.StatusBadgeChrome
import com.appevol.agentsterm.ui.theme.ThemedCompactActionChip
import com.appevol.agentsterm.ui.theme.ThemedDrawerActionCard
import com.appevol.agentsterm.ui.theme.ThemedDrawerTabCard
import com.appevol.agentsterm.ui.theme.ThemedPanelHeaderCard
import com.appevol.agentsterm.ui.theme.ThemedTextField
import com.appevol.agentsterm.ui.theme.sectionCaptionStyle
import com.appevol.agentsterm.ui.theme.sidebarBackdrop
import com.appevol.agentsterm.ui.theme.statusLabel
import com.appevol.agentsterm.ui.theme.themedCorner
import com.appevol.agentsterm.ui.theme.verticalFadingEdges
import kotlinx.coroutines.flow.StateFlow

@Composable
fun TabDrawerContent(
    state: WorkspaceChromeState,
    debugSharingEnabled: Boolean = false,
    revivingClosedTabId: String? = null,
    resetSearchKey: Int = 0,
    nowMs: Long = System.currentTimeMillis(),
    onSelectTab: (String) -> Unit,
    onNewTab: () -> Unit,
    onDeleteTab: (String) -> Unit,
    onTogglePinTab: (TabRecord, Boolean) -> Unit = { _, _ -> },
    onOpenTabOptions: ((String) -> Unit)? = null,
    onCloseFinishedTabs: () -> Unit = {},
    onOpenRecentlyClosed: () -> Unit = {},
    onReviveClosedTab: (String) -> Unit = {},
    onOpenSettings: () -> Unit,
    onOpenAppSettings: () -> Unit = {},
    onReconnect: () -> Unit,
    isNotesSelected: Boolean = false,
    notesBadgeCount: Int = 0,
    onSelectNotes: () -> Unit = {},
    savedVmCount: Int = 0,
    onOpenVmSwitcher: (() -> Unit)? = null,
    hostHealth: HostHealth? = null,
    hostHealthFlow: StateFlow<HostHealth?>? = null,
    onOpenHostHealthDetails: (() -> Unit)? = null,
) {
    ModalDrawerSheet(
        drawerContainerColor = AppTheme.surfaces.sidebarContainer,
        modifier = Modifier.width(320.dp),
    ) {
        TabSidebarBody(
            state = state,
            debugSharingEnabled = debugSharingEnabled,
            revivingClosedTabId = revivingClosedTabId,
            resetSearchKey = resetSearchKey,
            nowMs = nowMs,
            onSelectTab = onSelectTab,
            onNewTab = onNewTab,
            onDeleteTab = onDeleteTab,
            onTogglePinTab = onTogglePinTab,
            onOpenTabOptions = onOpenTabOptions,
            onCloseFinishedTabs = onCloseFinishedTabs,
            onOpenRecentlyClosed = onOpenRecentlyClosed,
            onReviveClosedTab = onReviveClosedTab,
            onOpenSettings = onOpenSettings,
            onOpenAppSettings = onOpenAppSettings,
            onReconnect = onReconnect,
            isNotesSelected = isNotesSelected,
            notesBadgeCount = notesBadgeCount,
            onSelectNotes = onSelectNotes,
            savedVmCount = savedVmCount,
            onOpenVmSwitcher = onOpenVmSwitcher,
            hostHealth = hostHealth,
            hostHealthFlow = hostHealthFlow,
            onOpenHostHealthDetails = onOpenHostHealthDetails,
        )
    }
}

/** How tall the drawer backdrop mascot stands in the empty space under the tab list. */
private val DrawerRobotHeight = 104.dp
private val DrawerRobotGap = 6.dp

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
    revivingClosedTabId: String? = null,
    resetSearchKey: Int = 0,
    nowMs: Long = System.currentTimeMillis(),
    onTogglePinTab: (TabRecord, Boolean) -> Unit = { _, _ -> },
    onOpenTabOptions: ((String) -> Unit)? = null,
    onCloseFinishedTabs: () -> Unit = {},
    onOpenRecentlyClosed: () -> Unit = {},
    onReviveClosedTab: (String) -> Unit = {},
    onOpenAppSettings: () -> Unit = {},
    isNotesSelected: Boolean = false,
    notesBadgeCount: Int = 0,
    onSelectNotes: () -> Unit = {},
    savedVmCount: Int = 0,
    onOpenVmSwitcher: (() -> Unit)? = null,
    hostHealth: HostHealth? = null,
    hostHealthFlow: StateFlow<HostHealth?>? = null,
    onOpenHostHealthDetails: (() -> Unit)? = null,
) {
    var searchQuery by remember { mutableStateOf("") }
    var searchExpanded by remember { mutableStateOf(false) }
    val searchFocusRequester = remember { FocusRequester() }
    LaunchedEffect(resetSearchKey) {
        if (resetSearchKey > 0) {
            searchQuery = ""
            searchExpanded = false
        }
    }
    val trimmedQuery = searchQuery.trim()
    val isSearching = trimmedQuery.isNotEmpty()
    val availableAgents = state.serverInfo?.agents.orEmpty()
    val matchingOpenTabs =
        remember(state.orderedTabs, trimmedQuery, availableAgents) {
            if (!isSearching) {
                state.orderedTabs
            } else {
                state.orderedTabs.filter { tab ->
                    tab.matchesSearchQuery(trimmedQuery, availableAgents) ||
                        formatDrawerTabModelLabel(tab, availableAgents)
                            ?.contains(trimmedQuery, ignoreCase = true) == true
                }
            }
        }
    val matchingClosedTabs =
        remember(state.closedTabs, trimmedQuery, availableAgents) {
            if (!isSearching) {
                emptyList()
            } else {
                state.closedTabs.filter { it.matchesSearchQuery(trimmedQuery, availableAgents) }
            }
        }
    Column(
        modifier =
            modifier
                .fillMaxHeight()
                .sidebarBackdrop()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 14.dp, vertical = 12.dp)
                .testTag("workspace_drawer"),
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
            footer = { header ->
                DrawerHostHealthFooter(
                    connected = state.connectionState == ConnectionState.CONNECTED,
                    hostHealthFlow = hostHealthFlow,
                    staticHostHealth = hostHealth,
                    tokens = header,
                    nowMs = nowMs,
                    onOpenDetails = onOpenHostHealthDetails,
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
            val switchVmLabel = stringResource(R.string.action_switch_vm)
            val vmInfoModifier =
                if (onOpenVmSwitcher != null) {
                    Modifier.weight(1f)
                        .heightIn(min = 48.dp)
                        .clip(themedCorner(10.dp))
                        .clickable(
                            role = Role.Button,
                            onClickLabel = switchVmLabel,
                            onClick = onOpenVmSwitcher,
                        )
                        .testTag("drawer_vm_switcher_button")
                } else {
                    Modifier.weight(1f).heightIn(min = 48.dp)
                }
            Row(
                modifier = vmInfoModifier,
                verticalAlignment = Alignment.CenterVertically,
            ) {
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
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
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
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (onOpenVmSwitcher != null && savedVmCount > 1) {
                            Icon(
                                imageVector = Icons.Rounded.KeyboardArrowDown,
                                contentDescription = null,
                                tint = header.mutedContent,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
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

        Spacer(Modifier.height(8.dp))

        val showOpenTabsHeader = !isSearching || matchingOpenTabs.isNotEmpty()
        if (showOpenTabsHeader) {
            val finishedTabIds = state.finishedTabIds
            val closableFinishedTabIds = state.closableFinishedTabIds
            val showFinishedRow = !isSearching && finishedTabIds.isNotEmpty()
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (showFinishedRow && closableFinishedTabIds.isEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text =
                                stringResource(
                                    R.string.drawer_persistent_tabs,
                                    matchingOpenTabs.size,
                                ),
                            style = sectionCaptionStyle(SectionCaptionRole.LIST_SECTION),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).testTag("drawer_open_tabs_header"),
                        )
                        DrawerFinishedCountBadge(
                            count = finishedTabIds.size,
                            badge = drawer.finishedCountBadge,
                        )
                    }
                } else {
                    Text(
                        text =
                            stringResource(R.string.drawer_persistent_tabs, matchingOpenTabs.size),
                        style = sectionCaptionStyle(SectionCaptionRole.LIST_SECTION),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth().testTag("drawer_open_tabs_header"),
                    )
                    if (showFinishedRow) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            DrawerFinishedCountBadge(
                                count = finishedTabIds.size,
                                badge = drawer.finishedCountBadge,
                            )
                            Spacer(Modifier.weight(1f))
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
            Spacer(Modifier.height(6.dp))
        }

        when {
            !isSearching && state.tabs.isEmpty() -> {
                var emptyTextBottomPx by remember { mutableFloatStateOf(0f) }
                Box(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    DrawerWhitespaceArtwork(
                        modifier = Modifier.fillMaxSize().testTag("drawer_whitespace_artwork"),
                        availableTopOffsetPx = { emptyTextBottomPx },
                    )
                    Text(
                        text = stringResource(R.string.drawer_empty_tabs),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier =
                            Modifier.padding(16.dp).onPlaced {
                                emptyTextBottomPx = it.boundsInParent().bottom
                            },
                    )
                }
            }

            isSearching && matchingOpenTabs.isEmpty() && matchingClosedTabs.isEmpty() -> {
                var emptyTextBottomPx by remember { mutableFloatStateOf(0f) }
                Box(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    DrawerWhitespaceArtwork(
                        modifier = Modifier.fillMaxSize().testTag("drawer_whitespace_artwork"),
                        availableTopOffsetPx = { emptyTextBottomPx },
                    )
                    Text(
                        text = stringResource(R.string.drawer_search_no_matches, trimmedQuery),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier =
                            Modifier.padding(16.dp)
                                .onPlaced { emptyTextBottomPx = it.boundsInParent().bottom }
                                .testTag("drawer_search_no_matches"),
                    )
                }
            }

            else -> {
                val pinnedTabs = matchingOpenTabs.filter { it.pinned }
                val unpinnedTabs = matchingOpenTabs.filterNot { it.pinned }
                val listState = rememberLazyListState()
                LaunchedEffect(trimmedQuery) { listState.scrollToItem(0) }
                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    DrawerWhitespaceArtwork(
                        modifier = Modifier.fillMaxSize().testTag("drawer_whitespace_artwork"),
                        availableTopOffsetPx = {
                            val layout = listState.layoutInfo
                            val lastTabItem = layout.visibleItemsInfo.lastOrNull()
                            when {
                                listState.canScrollForward -> layout.viewportEndOffset.toFloat()
                                lastTabItem == null -> 0f
                                else ->
                                    (lastTabItem.offset + lastTabItem.size)
                                        .toFloat()
                                        .coerceAtLeast(0f)
                            }
                        },
                    )
                    // The mascot stands in the bottom right corner of the space the tabs leave
                    // free, behind the list. Whether it fits is decided while drawing, so
                    // scrolling the list never recomposes it.
                    DrawerBackdropMascot(
                        modifier =
                            Modifier.align(Alignment.BottomEnd)
                                .padding(end = 10.dp, bottom = DrawerRobotGap)
                                .height(DrawerRobotHeight)
                                .drawWithContent {
                                    val layout = listState.layoutInfo
                                    val lastTabItem = layout.visibleItemsInfo.lastOrNull()
                                    val tabsEnd = lastTabItem?.let { it.offset + it.size } ?: 0
                                    val free = layout.viewportEndOffset - tabsEnd
                                    val needed = size.height + 2 * DrawerRobotGap.toPx()
                                    if (!listState.canScrollForward && free >= needed) {
                                        drawContent()
                                    }
                                }
                                .testTag("drawer_backdrop_mascot"),
                    )
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize().verticalFadingEdges(listState),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(pinnedTabs, key = { it.id }) { tab ->
                            DrawerTabRow(
                                tab = tab,
                                selected = !isNotesSelected && tab.id == state.activeTab?.id,
                                finished = state.isTabFinished(tab),
                                onClick = { onSelectTab(tab.id) },
                                onLongClick =
                                    onOpenTabOptions?.let { handler -> { handler(tab.id) } },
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
                                selected = !isNotesSelected && tab.id == state.activeTab?.id,
                                finished = state.isTabFinished(tab),
                                onClick = { onSelectTab(tab.id) },
                                onLongClick =
                                    onOpenTabOptions?.let { handler -> { handler(tab.id) } },
                                onTogglePin = { onTogglePinTab(tab, true) },
                                onDelete = { onDeleteTab(tab.id) },
                            )
                        }
                        if (matchingClosedTabs.isNotEmpty()) {
                            item(key = "drawer_search_closed_header") {
                                DrawerSearchClosedSectionHeader(
                                    closedMatchCount = matchingClosedTabs.size,
                                    showTopDivider = matchingOpenTabs.isNotEmpty(),
                                    canReviveTab = state.canCreateTab,
                                )
                            }
                            items(matchingClosedTabs, key = { "closed_${it.id}" }) { tab ->
                                val isReviving = revivingClosedTabId == tab.id
                                val actionEnabled =
                                    state.canCreateTab && revivingClosedTabId == null
                                ClosedTabCard(
                                    tab = tab,
                                    agentLabel = tab.agentLabel(availableAgents),
                                    closedAgoLabel =
                                        stringResource(
                                            R.string.recently_closed_time_ago,
                                            formatRelativeClosedTime(tab.closedAt, nowMs),
                                        ),
                                    isReviving = isReviving,
                                    enabled = actionEnabled,
                                    onRevive = { onReviveClosedTab(tab.id) },
                                    cardTestTag = "drawer_closed_tab_${tab.id}",
                                    reviveButtonTestTag = "drawer_revive_tab_${tab.id}",
                                    availableAgents = availableAgents,
                                )
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Spacer(Modifier.height(8.dp))

        val showSearchBar = searchExpanded || isSearching
        if (!showSearchBar) {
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
                        imageVector =
                            if (debugSharingEnabled) AppIcons.BugReport else AppIcons.Tune,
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

            Spacer(Modifier.height(8.dp))
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DrawerNotesTabRow(
                selected = isNotesSelected,
                badgeCount = notesBadgeCount,
                onClick = onSelectNotes,
                modifier = Modifier.weight(1f),
            )
            DrawerSearchToggleButton(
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
        }

        AnimatedVisibility(visible = showSearchBar) {
            LaunchedEffect(searchExpanded) {
                if (searchExpanded) {
                    try {
                        searchFocusRequester.requestFocus()
                    } catch (_: IllegalStateException) {
                        // Focus target may not be attached yet during enter animation or in tests.
                    }
                }
            }
            Column {
                Spacer(Modifier.height(8.dp))
                DrawerTabSearchField(
                    query = searchQuery,
                    onQueryChange = { searchQuery = it },
                    modifier = Modifier.focusRequester(searchFocusRequester),
                )
            }
        }

        if (!showSearchBar) {
            Spacer(Modifier.height(8.dp))

            PrimaryActionButton(
                onClick = onNewTab,
                enabled = state.canCreateTab,
                modifier = Modifier.fillMaxWidth().height(44.dp).testTag("drawer_new_tab_button"),
            ) {
                Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    text = newTabButtonLabel(state.canCreateTab),
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@Composable
private fun DrawerNotesTabRow(
    selected: Boolean,
    badgeCount: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ThemedDrawerTabCard(
        selected = selected,
        finished = false,
        onClick = onClick,
        modifier =
            modifier
                .semantics {
                    this.selected = selected
                    role = Role.Tab
                }
                .testTag("drawer_tab_notes"),
    ) { row ->
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = AppIcons.Description,
                contentDescription = null,
                tint = if (selected) MaterialTheme.colorScheme.primary else row.mutedColor,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = stringResource(RemindersR.string.notes_tab_label),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.SemiBold else row.unselectedTitleWeight,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (badgeCount > 0) {
                Surface(
                    shape = themedCorner(8.dp),
                    color = AppTheme.colors.warning,
                    modifier = Modifier.testTag("drawer_tab_notes_badge"),
                ) {
                    Text(
                        text = badgeCount.toString(),
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = MonoFontFamily,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
        }
    }
}

/**
 * Formats a tab's configured model using the agent's catalog display name, matching the chat model
 * picker chip and New Tab sheet. Returns null for shell tabs or tabs using the default model.
 */
internal fun formatDrawerTabModelLabel(
    tab: TabRecord,
    availableAgents: List<AvailableAgentInfo>,
): String? {
    if (tab.agent.isShell) return null
    val tabModel = tab.model?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val (models, defaultModel) = resolveAgentModelCatalog(tab.agent, availableAgents)
    return formatModelChipLabel(tabModel, models, defaultModel)
}

@Composable
private fun DrawerFinishedCountBadge(
    count: Int,
    badge: StatusBadgeChrome,
) {
    Surface(
        shape = themedCorner(8.dp),
        color = badge.containerColor,
        border = badge.border,
        modifier =
            Modifier.semantics(mergeDescendants = true) {}.testTag("drawer_finished_count_badge"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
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
                text = pluralStringResource(R.plurals.drawer_finished_count, count, count),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = badge.contentColor,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun DrawerTabRow(
    tab: TabRecord,
    selected: Boolean,
    finished: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    onTogglePin: () -> Unit,
    onDelete: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val tabOptionsLabel = stringResource(R.string.action_tab_options)
    ThemedDrawerTabCard(
        selected = selected,
        finished = finished,
        onClick = onClick,
        onLongClick =
            onLongClick?.let { handler ->
                {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    handler()
                }
            },
        onLongClickLabel = if (onLongClick != null) tabOptionsLabel else null,
        modifier =
            Modifier.semantics {
                    this.selected = selected
                    role = Role.Tab
                }
                .testTag("drawer_tab_${tab.id}"),
    ) { row ->
        Row(
            modifier = Modifier.padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier.size(18.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (finished) {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = statusLabel(TabStatus.DONE),
                        tint = row.semantic.success,
                        modifier = Modifier.size(18.dp).testTag("drawer_tab_done_icon_${tab.id}"),
                    )
                } else {
                    val displayStatus =
                        if (tab.status == TabStatus.DONE) TabStatus.IDLE else tab.status
                    val statusDescription = statusLabel(displayStatus)
                    TabStatusDot(
                        status = displayStatus,
                        dotSize = 9.dp,
                        colors = row.semantic,
                        modifier =
                            Modifier.semantics { contentDescription = statusDescription }
                                .testTag("drawer_tab_status_${tab.id}"),
                    )
                }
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
                            if (selected || tab.unread || finished) FontWeight.SemiBold
                            else row.unselectedTitleWeight,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (tab.unread && !selected) {
                        UnreadDot(modifier = Modifier.testTag("drawer_tab_unread_${tab.id}"))
                    }
                }
                val summaryText =
                    tab.taskSummary?.trim()?.takeIf { it.isNotEmpty() }
                        ?: tab.lastMessagePreview?.trim()?.takeIf { it.isNotEmpty() }
                if (summaryText != null) {
                    Spacer(Modifier.height(2.dp))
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
            Spacer(Modifier.width(4.dp))
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                DrawerTabActionButton(
                    onClick = onTogglePin,
                    testTag = "pin_tab_${tab.id}",
                ) {
                    Icon(
                        imageVector =
                            if (tab.pinned) AppIcons.PushPin else AppIcons.PushPinOutlined,
                        contentDescription =
                            stringResource(
                                if (tab.pinned) R.string.action_unpin_tab
                                else R.string.action_pin_tab,
                            ),
                        modifier = Modifier.size(16.dp),
                        tint =
                            if (tab.pinned) row.pinnedIconTint
                            else row.mutedColor.copy(alpha = 0.65f),
                    )
                }
                DrawerTabActionButton(
                    onClick = onDelete,
                    testTag = "delete_tab_${tab.id}",
                ) {
                    Icon(
                        imageVector = if (finished) Icons.Rounded.Close else AppIcons.DeleteOutline,
                        contentDescription =
                            stringResource(
                                if (finished) R.string.action_close_finished_tab
                                else R.string.action_close_tab,
                            ),
                        modifier = Modifier.size(17.dp),
                        tint = if (finished) row.semantic.success else row.mutedColor,
                    )
                }
            }
        }
    }
}

@Composable
private fun DrawerTabActionButton(
    onClick: () -> Unit,
    testTag: String,
    content: @Composable () -> Unit,
) {
    Box(
        modifier =
            Modifier.size(32.dp)
                .clip(CircleShape)
                .clickable(role = Role.Button, onClick = onClick)
                .testTag(testTag),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

@Composable
private fun DrawerSearchToggleButton(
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
            Modifier.size(38.dp)
                .clip(shape)
                .clickable(onClick = onClick)
                .testTag("drawer_tab_search_toggle"),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = if (expanded) Icons.Rounded.Close else Icons.Rounded.Search,
                contentDescription =
                    stringResource(
                        if (expanded) R.string.drawer_close_search else R.string.drawer_open_search,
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
private fun DrawerTabSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    ThemedTextField(
        value = query,
        onValueChange = onQueryChange,
        placeholder = {
            Text(
                text = stringResource(R.string.drawer_search_tabs_placeholder),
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
                        modifier = Modifier.testTag("drawer_tab_search_clear"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = stringResource(R.string.action_clear_search),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            } else {
                null
            },
        singleLine = true,
        shape = themedCorner(12.dp),
        modifier = modifier.fillMaxWidth().testTag("drawer_tab_search_input"),
    )
}

@Composable
private fun DrawerSearchClosedSectionHeader(
    closedMatchCount: Int,
    showTopDivider: Boolean,
    canReviveTab: Boolean,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (showTopDivider) {
            Spacer(Modifier.height(4.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
        Text(
            text = stringResource(R.string.drawer_search_closed_tabs, closedMatchCount),
            style = sectionCaptionStyle(SectionCaptionRole.LIST_SECTION),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier =
                Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    .testTag("drawer_search_closed_header"),
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        if (!canReviveTab) {
            Surface(
                shape = themedCorner(12.dp),
                color = AppTheme.colors.warning.copy(alpha = 0.16f),
                border = BorderStroke(1.dp, AppTheme.colors.warning.copy(alpha = 0.5f)),
                modifier = Modifier.fillMaxWidth().testTag("drawer_search_closed_limit_banner"),
            ) {
                Text(
                    text = stringResource(R.string.recently_closed_limit_reached, MAX_OPEN_TABS),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                )
            }
        }
    }
}
