package com.appevol.agentsterm.ui.workspace

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.R
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.feature.reminders.R as RemindersR
import com.appevol.agentsterm.ui.TabStatusDot
import com.appevol.agentsterm.ui.UnreadDot
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.QuickTabStripChrome
import com.appevol.agentsterm.ui.theme.statusLabel
import com.appevol.agentsterm.ui.theme.themedCorner
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.first

internal fun computeQuickTabScrollTarget(
    tabLeft: Int,
    tabRight: Int,
    viewportWidth: Int,
    currentScroll: Int,
    maxScroll: Int,
    edgeMarginPx: Int = 0,
): Int? {
    if (viewportWidth <= 0 || maxScroll <= 0) return null
    val visibleStart = currentScroll
    val visibleEnd = currentScroll + viewportWidth
    val effectiveStart = if (currentScroll > 0) visibleStart + edgeMarginPx else visibleStart
    val effectiveEnd = if (currentScroll < maxScroll) visibleEnd - edgeMarginPx else visibleEnd
    if (tabLeft >= effectiveStart && tabRight <= effectiveEnd) {
        return null
    }
    return ((tabLeft + tabRight) / 2 - viewportWidth / 2).coerceIn(0, maxScroll)
}

@Composable
internal fun QuickTabStrip(
    tabs: List<TabRecord>,
    activeTabId: String?,
    finishedTabIds: Set<String> = emptySet(),
    isNotesSelected: Boolean = false,
    notesBadgeCount: Int = 0,
    canCreateTab: Boolean = true,
    onSelectNotes: () -> Unit = {},
    onSelect: (String) -> Unit,
    onLongPressTab: ((String) -> Unit)? = null,
    onNewTab: () -> Unit = {},
) {
    val strip = AppTheme.tabStrip
    val scrollState = rememberScrollState()
    val tabBounds = remember { mutableStateMapOf<String, Pair<Int, Int>>() }
    var hasAutoScrolled by remember { mutableStateOf(false) }
    val tabIds = remember(tabs) { tabs.map { it.id } }
    val density = LocalDensity.current
    val horizontalPaddingPx = remember(density) { with(density) { 2.dp.roundToPx() } }

    LaunchedEffect(tabIds) {
        tabBounds.keys.retainAll(tabIds.toSet())
    }

    LaunchedEffect(activeTabId, isNotesSelected, tabIds, scrollState.viewportSize) {
        if (isNotesSelected) return@LaunchedEffect
        val targetId = activeTabId ?: return@LaunchedEffect
        val (bounds, viewport, maxScroll) =
            snapshotFlow {
                Triple(tabBounds[targetId], scrollState.viewportSize, scrollState.maxValue)
            }
                .first { (bounds, viewport, maxScroll) ->
                    bounds != null && viewport > 0 && bounds.second <= viewport + maxScroll
                }
        val (tabLeft, tabRight) = bounds ?: return@LaunchedEffect
        val targetScroll =
            computeQuickTabScrollTarget(
                tabLeft = tabLeft,
                tabRight = tabRight,
                viewportWidth = viewport,
                currentScroll = scrollState.value,
                maxScroll = maxScroll,
                edgeMarginPx = horizontalPaddingPx,
            )
        if (targetScroll != null) {
            if (!hasAutoScrolled) {
                scrollState.scrollTo(targetScroll)
            } else {
                scrollState.animateScrollTo(targetScroll)
            }
        }
        hasAutoScrolled = true
    }

    Surface(
        color = strip.background,
        modifier = Modifier.fillMaxWidth().testTag("quick_tab_strip"),
    ) {
        Box(modifier = Modifier.fillMaxWidth().navigationBarsPadding()) {
            HorizontalDivider(
                thickness = 1.dp,
                color = strip.baselineColor,
                modifier = Modifier.align(Alignment.TopCenter),
            )
            Row(
                modifier = Modifier.fillMaxWidth().selectableGroup().padding(bottom = 8.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Row(
                    verticalAlignment = Alignment.Top,
                    modifier =
                        Modifier.scrollable(
                                state = scrollState,
                                orientation = Orientation.Horizontal,
                                reverseDirection = true,
                            )
                            .padding(start = 12.dp),
                ) {
                    QuickNotesTabItem(
                        selected = isNotesSelected,
                        badgeCount = notesBadgeCount,
                        strip = strip,
                        onSelect = onSelectNotes,
                    )
                    if (tabs.isNotEmpty()) {
                        Spacer(Modifier.width(8.dp))
                        Box(
                            modifier =
                                Modifier.padding(top = 18.dp)
                                    .width(1.dp)
                                    .height(22.dp)
                                    .background(strip.baselineColor)
                                    .testTag("quick_tab_notes_divider"),
                        )
                        Spacer(Modifier.width(6.dp))
                    }
                }
                if (tabs.isNotEmpty()) {
                    Row(
                        modifier =
                            Modifier.weight(1f)
                                .horizontalEdgeFade(scrollState)
                                .horizontalScroll(scrollState)
                                .padding(horizontal = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        val firstUnpinnedIndex = tabs.indexOfFirst { !it.pinned }
                        val showPinnedDivider = firstUnpinnedIndex > 0
                        for ((index, tab) in tabs.withIndex()) {
                            if (showPinnedDivider && index == firstUnpinnedIndex) {
                                Box(
                                    modifier =
                                        Modifier.padding(top = 18.dp)
                                            .width(1.dp)
                                            .height(22.dp)
                                            .background(strip.baselineColor)
                                            .testTag("quick_tab_pinned_divider"),
                                )
                            }
                            val selected = !isNotesSelected && tab.id == activeTabId
                            val finished = tab.id in finishedTabIds
                            QuickTabItem(
                                tab = tab,
                                selected = selected,
                                finished = finished,
                                strip = strip,
                                onSelect = { onSelect(tab.id) },
                                onLongPress =
                                    onLongPressTab?.let { handler -> { handler(tab.id) } },
                                modifier =
                                    Modifier.onPlaced { coordinates ->
                                        val left =
                                            horizontalPaddingPx +
                                                coordinates.positionInParent().x.roundToInt()
                                        val right = left + coordinates.size.width
                                        val nextBounds = left to right
                                        if (tabBounds[tab.id] != nextBounds) {
                                            tabBounds[tab.id] = nextBounds
                                        }
                                    },
                            )
                        }
                    }
                } else {
                    Spacer(Modifier.weight(1f))
                }
                Row(
                    verticalAlignment = Alignment.Top,
                    modifier =
                        Modifier.scrollable(
                                state = scrollState,
                                orientation = Orientation.Horizontal,
                                reverseDirection = true,
                            )
                            .padding(end = 12.dp),
                ) {
                    if (tabs.isNotEmpty()) {
                        Spacer(Modifier.width(6.dp))
                        Box(
                            modifier =
                                Modifier.padding(top = 18.dp)
                                    .width(1.dp)
                                    .height(22.dp)
                                    .background(strip.baselineColor)
                                    .testTag("quick_tab_new_divider"),
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    QuickNewTabButton(
                        enabled = canCreateTab,
                        strip = strip,
                        onClick = onNewTab,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun QuickTabItem(
    tab: TabRecord,
    selected: Boolean,
    finished: Boolean,
    strip: QuickTabStripChrome,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
    onLongPress: (() -> Unit)? = null,
) {
    val haptic = LocalHapticFeedback.current
    val tabOptionsLabel = stringResource(R.string.action_tab_options)
    val tabShape = themedCorner(11.dp)
    val indicatorShape = strip.indicatorShape
    val containerColor =
        when {
            selected -> MaterialTheme.colorScheme.primaryContainer
            finished -> AppTheme.colors.success.copy(alpha = 0.10f)
            else -> MaterialTheme.colorScheme.surfaceContainer
        }
    val borderStroke =
        when {
            selected -> BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
            finished -> BorderStroke(1.dp, AppTheme.colors.success.copy(alpha = 0.45f))
            else -> strip.unselectedTabBorder
        }
    val textColor =
        when {
            selected -> MaterialTheme.colorScheme.onPrimaryContainer
            tab.unread || finished -> MaterialTheme.colorScheme.onSurface
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier =
            modifier
                .width(IntrinsicSize.Max)
                .semantics {
                    this.selected = selected
                    role = Role.Tab
                }
                .then(
                    if (onLongPress != null) {
                        Modifier.combinedClickable(
                            onClick = onSelect,
                            onLongClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                onLongPress()
                            },
                            onLongClickLabel = tabOptionsLabel,
                        )
                    } else {
                        Modifier.clickable(onClick = onSelect)
                    },
                )
                .testTag("quick_tab_${tab.id}"),
    ) {
        Box(
            modifier =
                Modifier.fillMaxWidth()
                    .padding(horizontal = 2.dp)
                    .height(3.5.dp)
                    .clip(indicatorShape)
                    .background(
                        if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
                    )
                    .then(
                        if (selected) Modifier.testTag("quick_tab_indicator_${tab.id}")
                        else Modifier,
                    ),
        )
        Spacer(Modifier.height(5.5.dp))
        Surface(
            shape = tabShape,
            color = containerColor,
            border = borderStroke,
        ) {
            Row(
                modifier =
                    Modifier.heightIn(min = 40.dp).padding(horizontal = 11.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (tab.pinned) {
                    Icon(
                        imageVector = AppIcons.PushPin,
                        contentDescription = stringResource(R.string.tab_pinned_indicator),
                        tint =
                            if (selected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.85f)
                            },
                        modifier = Modifier.size(12.dp).testTag("quick_tab_pinned_icon_${tab.id}"),
                    )
                }
                if (finished) {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = statusLabel(TabStatus.DONE),
                        tint = AppTheme.colors.success,
                        modifier = Modifier.size(14.dp).testTag("quick_tab_done_icon_${tab.id}"),
                    )
                } else {
                    TabStatusDot(
                        status = tab.status,
                        dotSize = 8.dp,
                    )
                }
                Text(
                    text = tab.title,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight =
                        when {
                            selected -> FontWeight.Bold
                            tab.unread || finished -> FontWeight.SemiBold
                            else -> FontWeight.Normal
                        },
                    color = textColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(min = 52.dp, max = 128.dp),
                )
                if (tab.unread && !selected) {
                    UnreadDot(modifier = Modifier.testTag("quick_tab_unread_${tab.id}"))
                }
            }
        }
    }
}

@Composable
private fun QuickNotesTabItem(
    selected: Boolean,
    badgeCount: Int,
    strip: QuickTabStripChrome,
    onSelect: () -> Unit,
) {
    val tabShape = themedCorner(11.dp)
    val containerColor =
        if (selected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        }
    val borderStroke =
        if (selected) {
            BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
        } else {
            strip.unselectedTabBorder
        }
    val textColor =
        if (selected) {
            MaterialTheme.colorScheme.onPrimaryContainer
        } else {
            MaterialTheme.colorScheme.onSurface
        }

    val notesLabel = stringResource(RemindersR.string.notes_tab_label)
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier =
            Modifier.width(IntrinsicSize.Max)
                .semantics {
                    this.selected = selected
                    role = Role.Tab
                    contentDescription = notesLabel
                }
                .clickable(onClick = onSelect)
                .testTag("quick_tab_notes"),
    ) {
        Box(
            modifier =
                Modifier.fillMaxWidth()
                    .padding(horizontal = 2.dp)
                    .height(3.5.dp)
                    .clip(strip.indicatorShape)
                    .background(
                        if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
                    )
                    .then(
                        if (selected) Modifier.testTag("quick_tab_indicator_notes") else Modifier,
                    ),
        )
        Spacer(Modifier.height(5.5.dp))
        Surface(
            shape = tabShape,
            color = containerColor,
            border = borderStroke,
        ) {
            Row(
                modifier =
                    Modifier.heightIn(min = 40.dp).padding(horizontal = 11.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Icon(
                    imageVector = AppIcons.Description,
                    contentDescription = null,
                    tint =
                        if (selected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    modifier = Modifier.size(18.dp),
                )
                if (selected) {
                    Text(
                        text = notesLabel,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = textColor,
                        maxLines = 1,
                    )
                }
                if (badgeCount > 0) {
                    Surface(
                        shape = themedCorner(8.dp),
                        color = AppTheme.colors.warning,
                        modifier = Modifier.testTag("quick_tab_notes_badge"),
                    ) {
                        Text(
                            text = badgeCount.toString(),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickNewTabButton(
    enabled: Boolean,
    strip: QuickTabStripChrome,
    onClick: () -> Unit,
) {
    val label = newTabButtonLabel(enabled)
    val tabShape = themedCorner(11.dp)
    val containerColor =
        if (enabled) {
            MaterialTheme.colorScheme.surfaceContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.5f)
        }
    val iconTint =
        if (enabled) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
        }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier =
            Modifier.width(IntrinsicSize.Max)
                .semantics {
                    role = Role.Button
                    contentDescription = label
                }
                .clickable(enabled = enabled, onClick = onClick)
                .testTag("quick_tab_new_button"),
    ) {
        Spacer(Modifier.height(9.dp))
        Surface(
            shape = tabShape,
            color = containerColor,
            border = strip.unselectedTabBorder,
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier =
                    Modifier.defaultMinSize(minWidth = 40.dp, minHeight = 40.dp)
                        .padding(horizontal = 10.dp, vertical = 10.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Add,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

private fun Modifier.horizontalEdgeFade(
    scrollState: ScrollState,
    fadeWidth: Dp = 20.dp,
): Modifier =
    graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen).drawWithContent {
        drawContent()
        val fadePx = fadeWidth.toPx()
        if (fadePx <= 0f) return@drawWithContent
        if (scrollState.value > 0) {
            drawRect(
                brush =
                    Brush.horizontalGradient(
                        colors = listOf(Color.Transparent, Color.Black),
                        startX = 0f,
                        endX = fadePx,
                    ),
                topLeft = Offset.Zero,
                size = Size(fadePx, size.height),
                blendMode = BlendMode.DstIn,
            )
        }
        if (scrollState.value < scrollState.maxValue) {
            val startX = (size.width - fadePx).coerceAtLeast(0f)
            drawRect(
                brush =
                    Brush.horizontalGradient(
                        colors = listOf(Color.Black, Color.Transparent),
                        startX = startX,
                        endX = size.width,
                    ),
                topLeft = Offset(startX, 0f),
                size = Size(size.width - startX, size.height),
                blendMode = BlendMode.DstIn,
            )
        }
    }
