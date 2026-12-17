package com.appevol.agentsterm.ui.workspace

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.appevol.agentsterm.R
import com.appevol.agentsterm.data.HostHealth
import com.appevol.agentsterm.data.HostHealthLevel
import com.appevol.agentsterm.data.HostHealthSample
import com.appevol.agentsterm.ui.theme.MonoFontFamily
import com.appevol.agentsterm.ui.theme.PanelHeaderTokens
import com.appevol.agentsterm.ui.theme.SemanticColors
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.StateFlow

private const val DEFAULT_HISTORY_INTERVAL_SECS = 180
private const val DEFAULT_HISTORY_WINDOW_SECS = 6 * 3600
private const val MIN_GRAPH_SLOTS = 12
private const val MAX_GRAPH_SLOTS = 120
private const val BYTES_PER_MIB = 1024L * 1024L
private const val BYTES_PER_GIB = 1024L * 1024L * 1024L
private const val MS_PER_MINUTE = 60_000L
private const val MS_PER_HOUR = 3_600_000L
private const val MS_PER_DAY = 86_400_000L

@Composable
internal fun DrawerHostHealthFooter(
    connected: Boolean,
    hostHealthFlow: StateFlow<HostHealth?>?,
    staticHostHealth: HostHealth?,
    tokens: PanelHeaderTokens,
    nowMs: Long,
    onOpenDetails: (() -> Unit)? = null,
) {
    if (!connected) return
    val liveHealth: HostHealth? =
        if (hostHealthFlow != null) {
            val collected by hostHealthFlow.collectAsStateWithLifecycle()
            collected ?: staticHostHealth
        } else {
            staticHostHealth
        }
    val health = liveHealth ?: return
    HostHealthSection(
        health = health,
        tokens = tokens,
        nowMs = nowMs,
        onClick = onOpenDetails,
    )
}

@Composable
internal fun HostHealthSection(
    health: HostHealth,
    tokens: PanelHeaderTokens,
    nowMs: Long,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    val effectiveNowMs = maxOf(nowMs, health.sampledAt)
    val cpuPct = health.cpuPercent.roundToInt().coerceIn(0, 100)
    val ramPct = health.memoryPercent.roundToInt().coerceIn(0, 100)
    val ramCompact = formatMemoryUsageCompact(health.memoryUsedBytes, health.memoryTotalBytes)
    val cpuDuration = formatHealthDuration(effectiveNowMs - health.cpuLevelSince)
    val ramDuration = formatHealthDuration(effectiveNowMs - health.memoryLevelSince)
    val cpuStateLabel = healthLevelShortLabel(health.cpuLevel)
    val ramStateLabel = healthLevelShortLabel(health.memoryLevel)
    val windowLabel = formatHealthWindowLabel(health.historyWindowSecs)

    val cpuSlots =
        remember(
            health.history,
            health.cpuLevel,
            health.sampledAt,
            health.historyIntervalSecs,
            health.historyWindowSecs,
            effectiveNowMs,
        ) {
            buildHealthTimelineSlots(
                history = health.history.orEmpty(),
                currentLevel = health.cpuLevel,
                sampledAtMs = health.sampledAt,
                nowMs = effectiveNowMs,
                intervalSecs = health.historyIntervalSecs,
                windowSecs = health.historyWindowSecs,
                selector = { it.cpuLevel },
            )
        }
    val ramSlots =
        remember(
            health.history,
            health.memoryLevel,
            health.sampledAt,
            health.historyIntervalSecs,
            health.historyWindowSecs,
            effectiveNowMs,
        ) {
            buildHealthTimelineSlots(
                history = health.history.orEmpty(),
                currentLevel = health.memoryLevel,
                sampledAtMs = health.sampledAt,
                nowMs = effectiveNowMs,
                intervalSecs = health.historyIntervalSecs,
                windowSecs = health.historyWindowSecs,
                selector = { it.memoryLevel },
            )
        }

    val summaryDescription =
        stringResource(
            R.string.drawer_health_cd_summary,
            cpuPct,
            cpuStateLabel,
            cpuDuration,
            ramPct,
            ramCompact,
            ramStateLabel,
            ramDuration,
        )

    val openDetailsLabel = stringResource(R.string.drawer_health_open_details)
    val clickableModifier =
        if (onClick != null) {
            Modifier.clickable(
                role = Role.Button,
                onClickLabel = openDetailsLabel,
                onClick = onClick,
            )
        } else {
            Modifier
        }

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .then(clickableModifier)
                .testTag("drawer_host_health_section")
                .semantics(mergeDescendants = true) { contentDescription = summaryDescription },
    ) {
        HorizontalDivider(
            modifier = Modifier.padding(horizontal = 12.dp),
            thickness = 1.dp,
            color = tokens.mutedContent.copy(alpha = 0.22f),
        )
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .padding(start = 12.dp, end = 12.dp, top = 7.dp, bottom = 8.dp),
        ) {
            HostHealthMetricRow(
                label = stringResource(R.string.drawer_health_cpu_label),
                percentText = "$cpuPct%",
                detailText = null,
                stateAndDuration = "$cpuStateLabel $cpuDuration",
                level = health.cpuLevel,
                slots = cpuSlots,
                tokens = tokens,
                rowTag = "drawer_host_health_cpu_row",
                graphTag = "drawer_host_health_cpu_graph",
            )
            Spacer(Modifier.height(6.dp))
            HostHealthMetricRow(
                label = stringResource(R.string.drawer_health_ram_label),
                percentText = "$ramPct%",
                detailText = ramCompact,
                stateAndDuration = "$ramStateLabel $ramDuration",
                level = health.memoryLevel,
                slots = ramSlots,
                tokens = tokens,
                rowTag = "drawer_host_health_ram_row",
                graphTag = "drawer_host_health_ram_graph",
            )
            Spacer(Modifier.height(3.dp))
            Row(
                modifier = Modifier.fillMaxWidth().clearAndSetSemantics {},
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = windowLabel,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = MonoFontFamily,
                    color = tokens.mutedContent,
                    maxLines = 1,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = stringResource(R.string.drawer_health_axis_now),
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = MonoFontFamily,
                        color = tokens.mutedContent,
                        maxLines = 1,
                    )
                    if (onClick != null) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                            contentDescription = null,
                            tint = tokens.mutedContent,
                            modifier = Modifier.size(13.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HostHealthMetricRow(
    label: String,
    percentText: String,
    detailText: String?,
    stateAndDuration: String,
    level: HostHealthLevel,
    slots: List<HostHealthLevel?>,
    tokens: PanelHeaderTokens,
    rowTag: String,
    graphTag: String,
) {
    val levelTint = healthLevelColor(level, tokens.semantic)
    val durationColor = if (level == HostHealthLevel.NORMAL) tokens.mutedContent else levelTint

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth().testTag(rowTag),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = tokens.content,
                    maxLines = 1,
                    softWrap = false,
                )
                Text(
                    text = percentText,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = MonoFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    color = levelTint,
                    maxLines = 1,
                    softWrap = false,
                )
                if (!detailText.isNullOrBlank()) {
                    Text(
                        text = detailText,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = MonoFontFamily,
                        color = tokens.mutedContent,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
            }
            Text(
                text = stateAndDuration,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = MonoFontFamily,
                fontWeight =
                    if (level == HostHealthLevel.NORMAL) FontWeight.Normal else FontWeight.SemiBold,
                color = durationColor,
                maxLines = 1,
                softWrap = false,
            )
        }
        Spacer(Modifier.height(3.dp))
        HostHealthTimelineGraph(
            slots = slots,
            semantic = tokens.semantic,
            trackColor = tokens.mutedContent.copy(alpha = 0.22f),
            modifier = Modifier.fillMaxWidth().height(10.dp).testTag(graphTag),
        )
    }
}

@Composable
internal fun HostHealthTimelineGraph(
    slots: List<HostHealthLevel?>,
    semantic: SemanticColors,
    trackColor: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        if (slots.isEmpty() || size.width <= 0f || size.height <= 0f) return@Canvas
        val count = slots.size
        val trackHeight = 2.dp.toPx().coerceAtMost(size.height)
        drawRoundRect(
            color = trackColor,
            topLeft = Offset(0f, size.height - trackHeight),
            size = Size(size.width, trackHeight),
            cornerRadius = CornerRadius(trackHeight / 2f, trackHeight / 2f),
        )

        val rawSlotWidth = size.width / count.toFloat()
        val gap = if (rawSlotWidth >= 3f) 0.6.dp.toPx().coerceAtMost(rawSlotWidth * 0.25f) else 0f
        val barWidth = (rawSlotWidth - gap).coerceAtLeast(1f)
        val radius = (barWidth / 2f).coerceAtMost(1.5.dp.toPx())

        for (index in 0 until count) {
            val level = slots[index] ?: continue
            val fraction =
                when (level) {
                    HostHealthLevel.NORMAL -> 0.36f
                    HostHealthLevel.ELEVATED -> 0.68f
                    HostHealthLevel.CRITICAL -> 1.0f
                }
            val barHeight = (size.height * fraction).coerceAtLeast(trackHeight)
            val x = index * rawSlotWidth + gap / 2f
            drawRoundRect(
                color = healthLevelColor(level, semantic),
                topLeft = Offset(x, size.height - barHeight),
                size = Size(barWidth, barHeight),
                cornerRadius = CornerRadius(radius, radius),
            )
        }
    }
}

@Composable
private fun healthLevelShortLabel(level: HostHealthLevel): String =
    when (level) {
        HostHealthLevel.NORMAL -> stringResource(R.string.drawer_health_state_normal)
        HostHealthLevel.ELEVATED -> stringResource(R.string.drawer_health_state_elevated)
        HostHealthLevel.CRITICAL -> stringResource(R.string.drawer_health_state_critical)
    }

internal fun healthLevelColor(level: HostHealthLevel, semantic: SemanticColors): Color =
    when (level) {
        HostHealthLevel.NORMAL -> semantic.success
        HostHealthLevel.ELEVATED -> semantic.warning
        HostHealthLevel.CRITICAL -> semantic.danger
    }

internal fun formatHealthDuration(durationMs: Long): String {
    val clamped = durationMs.coerceAtLeast(0L)
    if (clamped < MS_PER_MINUTE) return "<1m"
    if (clamped < MS_PER_HOUR) return "${clamped / MS_PER_MINUTE}m"
    if (clamped < MS_PER_DAY) {
        val hours = clamped / MS_PER_HOUR
        val mins = (clamped % MS_PER_HOUR) / MS_PER_MINUTE
        return if (mins == 0L) "${hours}h" else "${hours}h${mins}m"
    }
    val days = clamped / MS_PER_DAY
    val hours = (clamped % MS_PER_DAY) / MS_PER_HOUR
    return if (hours == 0L) "${days}d" else "${days}d${hours}h"
}

internal fun formatMemoryUsageCompact(usedBytes: Long, totalBytes: Long): String {
    if (totalBytes <= 0L) return "0M"
    val safeUsed = usedBytes.coerceIn(0L, totalBytes)
    if (totalBytes < BYTES_PER_GIB) {
        val usedM = (safeUsed.toDouble() / BYTES_PER_MIB).roundToInt()
        val totalM = (totalBytes.toDouble() / BYTES_PER_MIB).roundToInt().coerceAtLeast(1)
        return "${usedM}/${totalM}M"
    }
    val usedG = safeUsed.toDouble() / BYTES_PER_GIB
    val totalG = totalBytes.toDouble() / BYTES_PER_GIB
    val usedStr =
        if (usedG >= 10.0) {
            String.format(Locale.US, "%.0f", usedG)
        } else {
            String.format(Locale.US, "%.1f", usedG)
        }
    val totalStr =
        if (totalG >= 10.0 || kotlin.math.abs(totalG - totalG.roundToInt()) < 0.05) {
            String.format(Locale.US, "%.0f", totalG)
        } else {
            String.format(Locale.US, "%.1f", totalG)
        }
    return "${usedStr}/${totalStr}G"
}

internal fun formatHealthWindowLabel(windowSecs: Int): String {
    val secs = if (windowSecs > 0) windowSecs else DEFAULT_HISTORY_WINDOW_SECS
    return if (secs >= 3600) {
        "-${secs / 3600}h"
    } else {
        "-${(secs / 60).coerceAtLeast(1)}m"
    }
}

private fun severityRank(level: HostHealthLevel): Int =
    when (level) {
        HostHealthLevel.NORMAL -> 0
        HostHealthLevel.ELEVATED -> 1
        HostHealthLevel.CRITICAL -> 2
    }

/**
 * Projects timestamped 3-minute history samples onto a fixed-width right-aligned rolling window
 * ending at `nowMs`. When multiple samples fall into the same bucket, the highest severity wins so
 * brief spikes are never hidden.
 */
internal fun buildHealthTimelineSlots(
    history: List<HostHealthSample>,
    currentLevel: HostHealthLevel,
    sampledAtMs: Long,
    nowMs: Long,
    intervalSecs: Int,
    windowSecs: Int,
    selector: (HostHealthSample) -> HostHealthLevel,
): List<HostHealthLevel?> {
    val effectiveInterval = if (intervalSecs > 0) intervalSecs else DEFAULT_HISTORY_INTERVAL_SECS
    val effectiveWindow = if (windowSecs > 0) windowSecs else DEFAULT_HISTORY_WINDOW_SECS
    val slotCount = (effectiveWindow / effectiveInterval).coerceIn(MIN_GRAPH_SLOTS, MAX_GRAPH_SLOTS)
    val intervalMs = effectiveInterval * 1000L
    val windowEnd = maxOf(nowMs, sampledAtMs)
    val windowStart = windowEnd - slotCount * intervalMs

    val slots = arrayOfNulls<HostHealthLevel>(slotCount)
    for (sample in history) {
        val offsetMs = sample.ts - windowStart
        if (offsetMs < 0L) continue
        val idx = (offsetMs / intervalMs).toInt().coerceIn(0, slotCount - 1)
        val level = selector(sample)
        val existing = slots[idx]
        if (existing == null || severityRank(level) > severityRank(existing)) {
            slots[idx] = level
        }
    }

    // Ensure the rightmost slot reflects the latest live state.
    val lastIdx = slotCount - 1
    val existingLast = slots[lastIdx]
    if (existingLast == null || severityRank(currentLevel) > severityRank(existingLast)) {
        slots[lastIdx] = currentLevel
    }
    return slots.asList()
}
