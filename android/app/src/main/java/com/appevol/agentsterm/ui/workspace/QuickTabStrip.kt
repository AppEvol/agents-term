package com.appevol.agentsterm.ui.workspace

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.R
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.ui.TabStatusDot
import com.appevol.agentsterm.ui.UnreadDot
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.RetroTabBorder
import com.appevol.agentsterm.ui.theme.RetroTabPageBorder
import com.appevol.agentsterm.ui.theme.isGlassPanels
import com.appevol.agentsterm.ui.theme.isInkedControls
import com.appevol.agentsterm.ui.theme.isRetroControls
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
    onSelect: (String) -> Unit,
) {
    val retro = isRetroControls
    val scrollState = rememberScrollState()
    val tabBounds = remember { mutableStateMapOf<String, Pair<Int, Int>>() }
    var hasAutoScrolled by remember { mutableStateOf(false) }
    val tabIds = remember(tabs) { tabs.map { it.id } }
    val density = LocalDensity.current
    val horizontalPaddingPx = remember(density) { with(density) { 12.dp.roundToPx() } }

    LaunchedEffect(tabIds) {
        tabBounds.keys.retainAll(tabIds.toSet())
    }

    LaunchedEffect(activeTabId, tabIds, scrollState.viewportSize) {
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

    // The comic and glass looks leave the page showing behind the strip.
    val stripBackground =
        when {
            retro -> MaterialTheme.colorScheme.surfaceContainerHigh
            isInkedControls || isGlassPanels -> Color.Transparent
            else -> MaterialTheme.colorScheme.surface
        }
    val baselineColor =
        if (retro) {
            RetroTabPageBorder
        } else {
            MaterialTheme.colorScheme.outlineVariant
        }

    Surface(
        color = stripBackground,
        modifier = Modifier.fillMaxWidth().testTag("quick_tab_strip"),
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            HorizontalDivider(
                thickness = 1.dp,
                color = baselineColor,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .horizontalScroll(scrollState)
                        .padding(start = 12.dp, end = 12.dp, top = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                val firstUnpinnedIndex = tabs.indexOfFirst { !it.pinned }
                val showPinnedDivider = firstUnpinnedIndex > 0
                for ((index, tab) in tabs.withIndex()) {
                    if (showPinnedDivider && index == firstUnpinnedIndex) {
                        Box(
                            modifier =
                                Modifier.padding(bottom = 11.dp)
                                    .width(1.dp)
                                    .height(18.dp)
                                    .background(baselineColor)
                                    .testTag("quick_tab_pinned_divider"),
                        )
                    }
                    val selected = tab.id == activeTabId
                    val finished = tab.id in finishedTabIds
                    QuickTabItem(
                        tab = tab,
                        selected = selected,
                        finished = finished,
                        retro = retro,
                        onSelect = { onSelect(tab.id) },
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
        }
    }
}

@Composable
private fun QuickTabItem(
    tab: TabRecord,
    selected: Boolean,
    finished: Boolean,
    retro: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tabShape = themedCorner(10.dp)
    val indicatorShape =
        if (retro) {
            RoundedCornerShape(topStart = 1.dp, topEnd = 1.dp)
        } else {
            RoundedCornerShape(topStart = 2.dp, topEnd = 2.dp)
        }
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
            retro -> BorderStroke(1.dp, RetroTabBorder)
            else -> BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f))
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
                .semantics { this.selected = selected }
                .clickable(onClick = onSelect)
                .testTag("quick_tab_${tab.id}"),
    ) {
        Surface(
            shape = tabShape,
            color = containerColor,
            border = borderStroke,
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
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
        Spacer(Modifier.height(4.dp))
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
    }
}
