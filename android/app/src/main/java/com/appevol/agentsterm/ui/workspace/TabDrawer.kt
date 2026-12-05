package com.appevol.agentsterm.ui.workspace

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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.R
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.TabActivity
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.data.stripWorkDoneToken
import com.appevol.agentsterm.ui.TabStatusDot
import com.appevol.agentsterm.ui.UnreadDot
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.MascotRobot
import com.appevol.agentsterm.ui.theme.MonoFontFamily
import com.appevol.agentsterm.ui.theme.PrimaryActionButton
import com.appevol.agentsterm.ui.theme.RetroBeige
import com.appevol.agentsterm.ui.theme.RetroBeigeShadow
import com.appevol.agentsterm.ui.theme.RetroButtonBorder
import com.appevol.agentsterm.ui.theme.RetroButtonFaceBands
import com.appevol.agentsterm.ui.theme.RetroCardBorder
import com.appevol.agentsterm.ui.theme.RetroCardFinished
import com.appevol.agentsterm.ui.theme.RetroCardFinishedBorder
import com.appevol.agentsterm.ui.theme.RetroInk
import com.appevol.agentsterm.ui.theme.RetroSelection
import com.appevol.agentsterm.ui.theme.RetroWindowFrameEdge
import com.appevol.agentsterm.ui.theme.RetroWorkingChip
import com.appevol.agentsterm.ui.theme.background
import com.appevol.agentsterm.ui.theme.barBackground
import com.appevol.agentsterm.ui.theme.inkBorder
import com.appevol.agentsterm.ui.theme.inkPanel
import com.appevol.agentsterm.ui.theme.isGlassPanels
import com.appevol.agentsterm.ui.theme.isInkedControls
import com.appevol.agentsterm.ui.theme.isRetroControls
import com.appevol.agentsterm.ui.theme.panelEdges
import com.appevol.agentsterm.ui.theme.screenBackdrop
import com.appevol.agentsterm.ui.theme.statusColor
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
        drawerContainerColor = sidebarColor,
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

/**
 * The background of the tab list. In the retro look it is the beige of a window, under white cards;
 * in the comic look, the paper of the page, under inked panels.
 */
internal val sidebarColor: Color
    @Composable
    @ReadOnlyComposable
    get() =
        when {
            isRetroControls -> RetroBeige
            isInkedControls -> AppTheme.inks.page
            else -> MaterialTheme.colorScheme.surfaceContainerLow
        }

/** How tall the comic robot stands in the empty space under the tab list. */
private val DrawerRobotHeight = 104.dp

// Retro cards and buttons are rounder than the theme's 4dp cap on everything else.
private val RetroHeaderShape = RoundedCornerShape(8.dp)
private val RetroCardShape = RoundedCornerShape(6.dp)
private val RetroChipShape = RoundedCornerShape(3.dp)

/**
 * The bevelled, button-faced look of the drawer's bottom rows in the retro theme, or an inked panel
 * in the comic one.
 */
@Composable
private fun Modifier.drawerButtonFace(shape: Shape, comicDots: Color): Modifier =
    when {
        isRetroControls -> shadow(1.dp, shape).clip(shape).background(RetroButtonFaceBands)
        isInkedControls -> inkPanel(shape, AppTheme.inks.panel).clip(shape).panelEdges(comicDots)
        else -> clip(shape)
    }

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
                .then(
                    if (isInkedControls || isGlassPanels) Modifier.screenBackdrop() else Modifier,
                )
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        // VM connection status card
        val header = AppTheme.chrome.panelHeader
        val retro = isRetroControls
        val comic = isInkedControls
        val headerShape = if (retro) RetroHeaderShape else themedCorner(16.dp)
        Surface(
            shape = headerShape,
            color = Color.Transparent,
            contentColor = header.content,
            border =
                if (comic) {
                    null
                } else {
                    BorderStroke(
                        1.dp,
                        if (retro) RetroWindowFrameEdge
                        else MaterialTheme.colorScheme.outlineVariant,
                    )
                },
            modifier =
                Modifier.fillMaxWidth()
                    .then(
                        when {
                            retro -> Modifier.shadow(3.dp, headerShape)
                            comic -> Modifier.inkPanel(headerShape, Color.Transparent)
                            else -> Modifier
                        },
                    )
                    .clip(headerShape)
                    .barBackground(header),
        ) {
            Row(
                modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val connColor =
                    when (state.connectionState) {
                        ConnectionState.CONNECTED -> header.semantic.success
                        ConnectionState.CONNECTING -> header.semantic.info
                        ConnectionState.ERROR,
                        ConnectionState.AUTH_ERROR -> header.semantic.danger
                        ConnectionState.DISCONNECTED -> header.semantic.idle
                    }
                if (comic) {
                    // The comic look draws the VM as a little terminal.
                    Icon(
                        imageVector = Icons.Rounded.Terminal,
                        contentDescription = null,
                        modifier = Modifier.size(26.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                }
                Box(
                    modifier =
                        Modifier.size(10.dp)
                            .clip(CircleShape)
                            .background(connColor)
                            .then(
                                if (comic) Modifier.border(1.dp, AppTheme.inks.ink, CircleShape)
                                else Modifier,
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
                // The comic look letters it like a caption: bold, slanted, in ink.
                style =
                    if (comic) MaterialTheme.typography.labelMedium
                    else MaterialTheme.typography.labelSmall,
                fontFamily = if (retro || comic) null else MonoFontFamily,
                fontWeight = if (comic) FontWeight.Bold else null,
                fontStyle = if (comic) FontStyle.Italic else null,
                color =
                    if (comic) AppTheme.inks.ink else MaterialTheme.colorScheme.onSurfaceVariant,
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
                    // The comic look letters it in a blue caption box.
                    val badgeInk = if (comic) AppTheme.inks.panel else AppTheme.colors.success
                    Surface(
                        shape = themedCorner(8.dp),
                        color =
                            if (comic) AppTheme.colors.success
                            else AppTheme.colors.success.copy(alpha = 0.16f),
                        border =
                            when {
                                retro -> BorderStroke(1.dp, RetroCardFinishedBorder)
                                comic -> inkBorder(1.5.dp)
                                else -> null
                            },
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
                                tint = badgeInk,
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
                                color = badgeInk,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                    if (closableFinishedTabIds.isNotEmpty()) {
                        // In the retro look it is a push button; in the comic look, a red panel.
                        Surface(
                            shape = themedCorner(8.dp),
                            color =
                                when {
                                    retro -> Color.Transparent
                                    comic -> AppTheme.inks.danger
                                    else -> MaterialTheme.colorScheme.surfaceContainerHigh
                                },
                            border =
                                BorderStroke(
                                    if (comic) 1.5.dp else 1.dp,
                                    when {
                                        retro -> RetroButtonBorder
                                        comic -> AppTheme.inks.ink
                                        else -> AppTheme.colors.success.copy(alpha = 0.4f)
                                    },
                                ),
                            modifier =
                                Modifier.clip(themedCorner(8.dp))
                                    .then(
                                        if (retro) Modifier.background(RetroButtonFaceBands)
                                        else Modifier,
                                    )
                                    .clickable(onClick = onCloseFinishedTabs)
                                    .testTag("drawer_close_finished_button"),
                        ) {
                            Text(
                                text = stringResource(R.string.drawer_close_finished),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = if (comic) FontWeight.Bold else FontWeight.Medium,
                                color =
                                    when {
                                        retro -> RetroInk
                                        comic -> AppTheme.inks.panel
                                        else -> AppTheme.colors.success
                                    },
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                            )
                        }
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
                if (comic) {
                    // The robot stands in whatever room the list leaves, behind the cards.
                    MascotRobot(
                        modifier =
                            Modifier.align(Alignment.BottomEnd)
                                .padding(end = 10.dp)
                                .height(DrawerRobotHeight),
                    )
                }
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

        val bottomShape = if (retro) RetroCardShape else themedCorner(14.dp)
        val bottomColor =
            if (retro || comic) Color.Transparent else MaterialTheme.colorScheme.surfaceContainer
        // The comic panel draws its own ink outline.
        val bottomBorder =
            if (comic) {
                null
            } else {
                BorderStroke(
                    1.dp,
                    if (retro) RetroBeigeShadow else MaterialTheme.colorScheme.outlineVariant,
                )
            }

        Surface(
            shape = bottomShape,
            color = bottomColor,
            border = bottomBorder,
            modifier =
                Modifier.fillMaxWidth()
                    .drawerButtonFace(bottomShape, AppTheme.inks.closedShade)
                    .clickable(onClick = onOpenRecentlyClosed)
                    .testTag("drawer_recently_closed_button"),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.History,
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
                    Surface(
                        shape = themedCorner(8.dp),
                        color =
                            if (retro) RetroSelection
                            else MaterialTheme.colorScheme.primaryContainer,
                        border = if (comic) inkBorder(1.5.dp) else null,
                    ) {
                        Text(
                            text = state.closedTabs.size.toString(),
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = MonoFontFamily,
                            fontWeight = FontWeight.SemiBold,
                            color =
                                if (retro) Color.White
                                else MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier =
                                Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                    .testTag("drawer_recently_closed_count"),
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        Surface(
            shape = bottomShape,
            color = bottomColor,
            border = bottomBorder,
            modifier =
                Modifier.fillMaxWidth()
                    .drawerButtonFace(bottomShape, AppTheme.inks.settingsShade)
                    .clickable(onClick = onOpenAppSettings)
                    .testTag("drawer_app_settings_button"),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector =
                        if (debugSharingEnabled) Icons.Rounded.BugReport else Icons.Rounded.Tune,
                    contentDescription = null,
                    tint =
                        when {
                            comic -> AppTheme.colors.accent
                            debugSharingEnabled -> AppTheme.colors.success
                            else -> MaterialTheme.colorScheme.primary
                        },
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
    selected: Boolean,
    activity: TabActivity,
    onClick: () -> Unit,
    onTogglePin: () -> Unit,
    onDelete: () -> Unit,
) {
    val isFinished = activity == TabActivity.FINISHED
    // A theme with a selection bar draws the selected row on it, in the colors that read there.
    val selection = AppTheme.chrome.selectedRow.takeIf { selected }
    val semantic = selection?.semantic ?: AppTheme.colors
    val muted = selection?.mutedContent ?: MaterialTheme.colorScheme.onSurfaceVariant
    val accent = selection?.content ?: MaterialTheme.colorScheme.primary
    // The retro look puts every tab on a card, so the rows read as separate items on the beige
    // pane. Only
    // colors, borders and shadows differ: the rows keep the same size in every theme.
    val retro = isRetroControls
    // The comic look prints every tab on an inked panel with halftone edges.
    val comic = isInkedControls
    val bg =
        when {
            selection != null -> Color.Transparent
            comic -> Color.Transparent
            selected -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f)
            retro && isFinished -> RetroCardFinished
            isFinished -> semantic.success.copy(alpha = 0.08f)
            retro -> Color.White
            else -> Color.Transparent
        }
    val border =
        when {
            retro && selection != null -> BorderStroke(1.dp, RetroWindowFrameEdge)
            comic -> null
            selection != null -> null
            selected -> BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f))
            retro && isFinished -> BorderStroke(1.dp, RetroCardFinishedBorder)
            isFinished -> BorderStroke(1.dp, semantic.success.copy(alpha = 0.35f))
            retro -> BorderStroke(1.dp, RetroCardBorder)
            else -> null
        }
    val shape = if (retro) RetroCardShape else themedCorner(14.dp)
    Surface(
        shape = shape,
        color = bg,
        contentColor = selection?.content ?: MaterialTheme.colorScheme.onSurface,
        border = border,
        modifier =
            Modifier.fillMaxWidth()
                .then(
                    when {
                        retro -> Modifier.shadow(1.dp, shape)
                        comic -> Modifier.inkPanel(shape, AppTheme.inks.panel)
                        else -> Modifier
                    },
                )
                .clip(shape)
                .then(if (selection != null) Modifier.barBackground(selection) else Modifier)
                .then(
                    when {
                        !comic -> Modifier
                        selection != null -> Modifier.panelEdges(AppTheme.inks.selectedCardShade)
                        else -> Modifier.panelEdges(AppTheme.inks.cardShade)
                    },
                )
                .clickable(onClick = onClick)
                .testTag("drawer_tab_${tab.id}"),
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isFinished) {
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = statusLabel("done"),
                    tint = semantic.success,
                    modifier = Modifier.size(18.dp).testTag("drawer_tab_done_icon_${tab.id}"),
                )
            } else {
                TabStatusDot(
                    status = tab.status,
                    dotSize = 9.dp,
                    colors = semantic,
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
                        // Comic titles are all lettered bold.
                        fontWeight =
                            when {
                                comic -> FontWeight.SemiBold
                                selected || tab.unread || isFinished -> FontWeight.SemiBold
                                else -> FontWeight.Medium
                            },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (tab.unread && !selected) {
                        UnreadDot(modifier = Modifier.testTag("drawer_tab_unread_${tab.id}"))
                    }
                    if (isFinished) {
                        val badgeInk = if (comic) AppTheme.inks.panel else semantic.success
                        Surface(
                            shape = themedCorner(6.dp),
                            color =
                                if (comic) AppTheme.inks.finished
                                else semantic.success.copy(alpha = 0.18f),
                            border =
                                when {
                                    retro && selection == null ->
                                        BorderStroke(1.dp, RetroCardFinishedBorder)
                                    comic -> inkBorder(1.5.dp)
                                    else -> null
                                },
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
                                    tint = badgeInk,
                                    modifier = Modifier.size(11.dp),
                                )
                                Text(
                                    text = statusLabel("done"),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = badgeInk,
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    text = "${tab.agentLabel} · ${tab.folderName}",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = MonoFontFamily,
                    color = muted,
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
                        fontStyle = if (comic) FontStyle.Italic else null,
                        color =
                            when {
                                !comic -> statusColor(tab.status, semantic)
                                working -> AppTheme.inks.accent
                                else -> AppTheme.inks.inkMuted
                            },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        // The retro look marks a working tab with a pale-blue chip. Horizontal
                        // padding only,
                        // so the row keeps its height.
                        modifier =
                            Modifier.then(
                                    if (comic) {
                                        // The comic look letters both states in a small caption
                                        // box.
                                        val chip =
                                            if (working) AppTheme.inks.accentPale
                                            else AppTheme.inks.panelDeep
                                        Modifier.background(chip, RetroChipShape)
                                            .border(
                                                1.dp,
                                                AppTheme.inks.ink.copy(alpha = 0.5f),
                                                RetroChipShape,
                                            )
                                            .padding(horizontal = 5.dp)
                                    } else if (retro && working) {
                                        Modifier.background(
                                                if (selection != null) {
                                                    Color.White.copy(alpha = 0.2f)
                                                } else {
                                                    RetroWorkingChip
                                                },
                                                RetroChipShape,
                                            )
                                            .padding(horizontal = 4.dp)
                                    } else {
                                        Modifier
                                    },
                                )
                                .testTag("drawer_tab_activity_${tab.id}"),
                    )
                }
                if (isFinished) {
                    Text(
                        text = stringResource(R.string.drawer_task_finished_hint),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = semantic.success,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("drawer_tab_done_hint_${tab.id}"),
                    )
                }
                val tabModel = tab.model
                if (tab.agent != "shell" && !tabModel.isNullOrBlank()) {
                    Text(
                        text = tabModel,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = MonoFontFamily,
                        color = accent,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val summaryText =
                    tab.taskSummary?.trim()?.takeIf { it.isNotEmpty() }
                        ?: tab.lastMessagePreview?.let(::stripWorkDoneToken)?.trim()?.takeIf {
                            it.isNotEmpty()
                        }
                if (summaryText != null) {
                    Text(
                        text = summaryText,
                        style = MaterialTheme.typography.bodySmall,
                        fontStyle = if (comic) FontStyle.Italic else null,
                        color = muted.copy(alpha = 0.85f),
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
                    imageVector = if (tab.pinned) Icons.Rounded.PushPin else Icons.Outlined.PushPin,
                    contentDescription =
                        stringResource(
                            if (tab.pinned) R.string.action_unpin_tab else R.string.action_pin_tab,
                        ),
                    modifier = Modifier.size(17.dp),
                    tint =
                        when {
                            tab.pinned && comic && selection == null -> AppTheme.inks.accent
                            tab.pinned -> accent
                            else -> muted.copy(alpha = 0.65f)
                        },
                )
            }
            IconButton(
                onClick = onDelete,
                modifier = Modifier.size(36.dp).testTag("delete_tab_${tab.id}"),
            ) {
                Icon(
                    imageVector =
                        if (isFinished) Icons.Rounded.Close else Icons.Rounded.DeleteOutline,
                    contentDescription =
                        stringResource(
                            if (isFinished) R.string.action_close_finished_tab
                            else R.string.action_close_tab,
                        ),
                    modifier = Modifier.size(18.dp),
                    tint = if (isFinished) semantic.success else muted,
                )
            }
        }
    }
}
