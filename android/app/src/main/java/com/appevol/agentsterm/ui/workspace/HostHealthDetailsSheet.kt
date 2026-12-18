package com.appevol.agentsterm.ui.workspace

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.R
import com.appevol.agentsterm.data.HostHealth
import com.appevol.agentsterm.data.HostHealthDetailsResponse
import com.appevol.agentsterm.data.HostHealthLevel
import com.appevol.agentsterm.data.HostProcessInfo
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.MonoFontFamily
import com.appevol.agentsterm.ui.theme.SectionCaptionRole
import com.appevol.agentsterm.ui.theme.ThemedOutlinedButton
import com.appevol.agentsterm.ui.theme.sectionCaptionStyle
import com.appevol.agentsterm.ui.theme.themedCorner
import com.appevol.agentsterm.ui.theme.verticalFadingEdges
import java.util.Locale
import kotlin.math.roundToInt

private const val BYTES_PER_MIB = 1024L * 1024L
private const val BYTES_PER_GIB = 1024L * 1024L * 1024L
private const val BYTES_PER_TIB = 1024L * 1024L * 1024L * 1024L
private const val SKELETON_PROCESS_ROWS = 5
private val STAT_TILE_MIN_HEIGHT = 48.dp
private val PROCESS_ROW_MIN_HEIGHT = 44.dp

@Immutable
internal data class HostHealthDetailsUiState(
    val hostname: String,
    val fallbackHealth: HostHealth? = null,
    val details: HostHealthDetailsResponse? = null,
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HostHealthDetailsSheet(
    uiState: HostHealthDetailsUiState,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
    nowMs: Long? = null,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        modifier = Modifier.semantics { testTagsAsResourceId = true },
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        HostHealthDetailsContent(
            uiState = uiState,
            onRefresh = onRefresh,
            nowMs = nowMs,
        )
    }
}

@Composable
internal fun HostHealthDetailsContent(
    uiState: HostHealthDetailsUiState,
    onRefresh: () -> Unit,
    nowMs: Long? = null,
) {
    val health = uiState.details?.health ?: uiState.fallbackHealth
    val details = uiState.details

    Column(
        modifier =
            Modifier.fillMaxWidth().navigationBarsPadding().testTag("host_health_details_sheet"),
    ) {
        HostHealthDetailsHeader(
            hostname = uiState.hostname,
            cpuCores = health?.cpuCores ?: 0,
            uptimeSecs = details?.uptimeSecs ?: 0L,
            isLoading = uiState.isLoading,
            onRefresh = onRefresh,
        )

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))

        val bodyScrollState = rememberScrollState()
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalFadingEdges(bodyScrollState)
                    .verticalScroll(bodyScrollState)
                    .padding(horizontal = 20.dp)
                    .padding(top = 10.dp, bottom = 16.dp)
                    .testTag("host_health_details_body"),
        ) {
            if (health != null) {
                HostHealthSummaryCard(health = health, nowMs = nowMs)
            }

            when {
                uiState.isLoading && details == null -> {
                    Spacer(Modifier.height(10.dp))
                    HostHealthLoadingSkeleton()
                }

                uiState.errorMessage != null && details == null -> {
                    Spacer(Modifier.height(12.dp))
                    HostHealthDetailsErrorBanner(
                        errorMessage = uiState.errorMessage,
                        onRetry = onRefresh,
                    )
                }

                details != null -> {
                    Spacer(Modifier.height(10.dp))
                    HostHealthSystemMetricsRow(details = details)
                    if (uiState.errorMessage != null) {
                        Spacer(Modifier.height(10.dp))
                        HostHealthDetailsErrorBanner(
                            errorMessage = uiState.errorMessage,
                            onRetry = onRefresh,
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    HostProcessSection(
                        title = stringResource(R.string.host_health_details_top_cpu),
                        processes = details.topCpuProcesses,
                        mode = ProcessMetricMode.CPU,
                        sectionTag = "host_health_top_cpu_section",
                    )
                    Spacer(Modifier.height(10.dp))
                    HostProcessSection(
                        title = stringResource(R.string.host_health_details_top_ram),
                        processes = details.topMemoryProcesses,
                        mode = ProcessMetricMode.MEMORY,
                        sectionTag = "host_health_top_ram_section",
                    )
                }
            }
        }
    }
}

@Composable
private fun HostHealthDetailsHeader(
    hostname: String,
    cpuCores: Int,
    uptimeSecs: Long,
    isLoading: Boolean,
    onRefresh: () -> Unit,
) {
    val refreshLabel = stringResource(R.string.host_health_details_refresh)
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 8.dp)
                .testTag("host_health_details_header"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
            Text(
                text = stringResource(R.string.host_health_details_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            HostHealthHeaderSubtitle(
                hostname = hostname,
                cpuCores = cpuCores,
                uptimeSecs = uptimeSecs,
            )
        }
        IconButton(
            onClick = onRefresh,
            enabled = !isLoading,
            modifier =
                Modifier.testTag("host_health_details_refresh_button").semantics {
                    contentDescription = refreshLabel
                },
        ) {
            if (isLoading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp).testTag("host_health_details_refresh_spinner"),
                    strokeWidth = 2.dp,
                )
            } else {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = null,
                )
            }
        }
    }
}

@Composable
private fun HostHealthHeaderSubtitle(
    hostname: String,
    cpuCores: Int,
    uptimeSecs: Long,
) {
    val trimmedHost = hostname.trim()
    val metaText = buildString {
        if (cpuCores > 0) {
            append(
                pluralStringResource(
                    R.plurals.host_health_details_cores,
                    cpuCores,
                    cpuCores,
                ),
            )
        }
        if (uptimeSecs > 0L) {
            if (isNotEmpty()) append(" · ")
            append(
                stringResource(
                    R.string.host_health_details_uptime_short,
                    formatHealthDuration(uptimeSecs * 1000L),
                ),
            )
        }
    }
    if (trimmedHost.isEmpty() && metaText.isEmpty()) return
    Row(
        modifier = Modifier.fillMaxWidth().testTag("host_health_details_subtitle"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (trimmedHost.isNotEmpty()) {
            Text(
                text = trimmedHost,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = MonoFontFamily,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
        if (metaText.isNotEmpty()) {
            Text(
                text = if (trimmedHost.isNotEmpty()) " · $metaText" else metaText,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = MonoFontFamily,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.testTag("host_health_details_subtitle_meta"),
            )
        }
    }
}

@Composable
private fun HostHealthDetailsErrorBanner(
    errorMessage: String,
    onRetry: () -> Unit,
) {
    val semantic = AppTheme.colors
    Surface(
        shape = themedCorner(12.dp),
        color = semantic.danger.copy(alpha = 0.10f),
        border = BorderStroke(1.dp, semantic.danger.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth().testTag("host_health_details_error"),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text =
                    errorMessage.ifBlank {
                        stringResource(R.string.host_health_details_error)
                    },
                style = MaterialTheme.typography.bodySmall,
                color = semantic.danger,
                modifier = Modifier.weight(1f).padding(end = 10.dp),
            )
            ThemedOutlinedButton(onClick = onRetry) {
                Text(stringResource(R.string.host_health_details_retry))
            }
        }
    }
}

@Composable
private fun HostHealthLoadingSkeleton() {
    val loadingLabel = stringResource(R.string.host_health_details_loading)
    val barColor = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.65f)
    Column(
        modifier =
            Modifier.fillMaxWidth().testTag("host_health_details_loading").semantics {
                contentDescription = loadingLabel
            },
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            repeat(3) {
                Surface(
                    shape = themedCorner(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.weight(1f).heightIn(min = STAT_TILE_MIN_HEIGHT),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Box(
                            modifier =
                                Modifier.width(54.dp)
                                    .height(10.dp)
                                    .clip(themedCorner(4.dp))
                                    .background(barColor),
                        )
                        Spacer(Modifier.height(6.dp))
                        Box(
                            modifier =
                                Modifier.width(68.dp)
                                    .height(13.dp)
                                    .clip(themedCorner(4.dp))
                                    .background(barColor),
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        HostProcessSectionSkeleton(
            title = stringResource(R.string.host_health_details_top_cpu),
            barColor = barColor,
        )
        Spacer(Modifier.height(10.dp))
        HostProcessSectionSkeleton(
            title = stringResource(R.string.host_health_details_top_ram),
            barColor = barColor,
        )
    }
}

@Composable
private fun HostProcessSectionSkeleton(
    title: String,
    barColor: Color,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = title,
            style = sectionCaptionStyle(SectionCaptionRole.LIST_SECTION),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 6.dp),
        )
        Surface(
            shape = themedCorner(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                repeat(SKELETON_PROCESS_ROWS) { index ->
                    if (index > 0) {
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                        )
                    }
                    Row(
                        modifier =
                            Modifier.fillMaxWidth()
                                .heightIn(min = PROCESS_ROW_MIN_HEIGHT)
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Box(
                                modifier =
                                    Modifier.width(104.dp)
                                        .height(11.dp)
                                        .clip(themedCorner(4.dp))
                                        .background(barColor),
                            )
                            Box(
                                modifier =
                                    Modifier.width(176.dp)
                                        .height(9.dp)
                                        .clip(themedCorner(4.dp))
                                        .background(barColor.copy(alpha = 0.7f)),
                            )
                        }
                        Box(
                            modifier =
                                Modifier.width(44.dp)
                                    .height(12.dp)
                                    .clip(themedCorner(4.dp))
                                    .background(barColor),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HostHealthSummaryCard(
    health: HostHealth,
    nowMs: Long?,
) {
    val semantic = AppTheme.colors
    val effectiveNowMs = if (nowMs != null) maxOf(nowMs, health.sampledAt) else health.sampledAt
    val cpuPct = health.cpuPercent.roundToInt().coerceIn(0, 100)
    val ramPct = health.memoryPercent.roundToInt().coerceIn(0, 100)
    val ramCompact = formatMemoryUsageCompact(health.memoryUsedBytes, health.memoryTotalBytes)
    val cpuDuration = formatHealthDuration(effectiveNowMs - health.cpuLevelSince)
    val ramDuration = formatHealthDuration(effectiveNowMs - health.memoryLevelSince)
    val cpuState = healthLevelLongLabel(health.cpuLevel)
    val ramState = healthLevelLongLabel(health.memoryLevel)

    val cpuSlots =
        remember(health, effectiveNowMs) {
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
        remember(health, effectiveNowMs) {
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

    Surface(
        shape = themedCorner(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().testTag("host_health_details_summary_card"),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
            DetailMetricBlock(
                label = stringResource(R.string.drawer_health_cpu_label),
                primaryValue = "$cpuPct%",
                secondaryValue = null,
                stateForText =
                    stringResource(R.string.host_health_details_state_for, cpuState, cpuDuration),
                level = health.cpuLevel,
                slots = cpuSlots,
            )
            Spacer(Modifier.height(10.dp))
            DetailMetricBlock(
                label = stringResource(R.string.drawer_health_ram_label),
                primaryValue = "$ramPct%",
                secondaryValue = ramCompact,
                stateForText =
                    stringResource(R.string.host_health_details_state_for, ramState, ramDuration),
                level = health.memoryLevel,
                slots = ramSlots,
            )
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = formatHealthWindowLabel(health.historyWindowSecs),
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = MonoFontFamily,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    HealthLegendDot(
                        color = semantic.success,
                        label = stringResource(R.string.host_health_details_legend_ok),
                    )
                    HealthLegendDot(
                        color = semantic.warning,
                        label = stringResource(R.string.host_health_details_legend_high),
                    )
                    HealthLegendDot(
                        color = semantic.danger,
                        label = stringResource(R.string.host_health_details_legend_crit),
                    )
                }
                Text(
                    text = stringResource(R.string.drawer_health_axis_now),
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = MonoFontFamily,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun DetailMetricBlock(
    label: String,
    primaryValue: String,
    secondaryValue: String?,
    stateForText: String,
    level: HostHealthLevel,
    slots: List<HostHealthLevel?>,
) {
    val semantic = AppTheme.colors
    val tint = healthLevelColor(level, semantic)
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = primaryValue,
                    style = MaterialTheme.typography.labelMedium,
                    fontFamily = MonoFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    color = tint,
                )
                if (!secondaryValue.isNullOrBlank()) {
                    Text(
                        text = secondaryValue,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = MonoFontFamily,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Text(
                text = stateForText,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = MonoFontFamily,
                color =
                    if (level == HostHealthLevel.NORMAL) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        tint
                    },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(5.dp))
        HostHealthTimelineGraph(
            slots = slots,
            semantic = semantic,
            trackColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.20f),
            modifier = Modifier.fillMaxWidth().height(16.dp),
        )
    }
}

@Composable
private fun HealthLegendDot(color: Color, label: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(color))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

@Composable
private fun HostHealthSystemMetricsRow(details: HostHealthDetailsResponse) {
    val semantic = AppTheme.colors
    val defaultValueColor = MaterialTheme.colorScheme.onSurface
    val cores = details.health.cpuCores.coerceAtLeast(1)
    val load1m = details.health.loadAvg1m.coerceAtLeast(0.0)
    val queueText = formatCpuQueue(load1m, cores)
    val queueRatio = load1m / cores.toDouble()
    val queueColor =
        when {
            queueRatio >= 1.5 -> semantic.danger
            queueRatio >= 1.0 -> semantic.warning
            else -> defaultValueColor
        }

    val swapText =
        if (details.swapTotalBytes > 0L) {
            formatMemoryUsageCompact(details.swapUsedBytes, details.swapTotalBytes)
        } else {
            stringResource(R.string.host_health_details_swap_off)
        }
    val swapPct =
        if (details.swapTotalBytes > 0L) {
            (details.swapUsedBytes.toDouble() / details.swapTotalBytes.toDouble()) * 100.0
        } else {
            0.0
        }
    val swapColor =
        when {
            swapPct >= 80.0 -> semantic.danger
            swapPct >= 50.0 -> semantic.warning
            else -> defaultValueColor
        }

    val hasDisk = details.diskTotalBytes > 0L
    val diskUsedPct = computeDiskUsedPercent(details.diskUsedBytes, details.diskAvailableBytes)
    val diskLabel =
        if (hasDisk) {
            stringResource(R.string.host_health_details_disk_used, diskUsedPct)
        } else {
            stringResource(R.string.host_health_details_disk)
        }
    val diskValue =
        if (hasDisk) {
            stringResource(
                R.string.host_health_details_disk_free,
                formatBytesCompact(details.diskAvailableBytes),
            )
        } else {
            stringResource(R.string.host_health_details_disk_na)
        }
    val diskColor =
        when {
            !hasDisk -> defaultValueColor
            diskUsedPct >= 95 -> semantic.danger
            diskUsedPct >= 85 -> semantic.warning
            else -> defaultValueColor
        }

    Row(
        modifier = Modifier.fillMaxWidth().testTag("host_health_system_metrics_row"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SystemStatTile(
            label = stringResource(R.string.host_health_details_cpu_queue),
            value = queueText,
            valueColor = queueColor,
            modifier = Modifier.weight(1f).testTag("host_health_tile_cpu_queue"),
        )
        SystemStatTile(
            label = stringResource(R.string.host_health_details_swap),
            value = swapText,
            valueColor = swapColor,
            modifier = Modifier.weight(1f).testTag("host_health_tile_swap"),
        )
        SystemStatTile(
            label = diskLabel,
            value = diskValue,
            valueColor = diskColor,
            modifier = Modifier.weight(1f).testTag("host_health_tile_disk"),
        )
    }
}

@Composable
private fun SystemStatTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueColor: Color = MaterialTheme.colorScheme.onSurface,
) {
    Surface(
        shape = themedCorner(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier =
            modifier.heightIn(min = STAT_TILE_MIN_HEIGHT).semantics(mergeDescendants = true) {},
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = value,
                style = MaterialTheme.typography.labelMedium,
                fontFamily = MonoFontFamily,
                fontWeight = FontWeight.SemiBold,
                color = valueColor,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private enum class ProcessMetricMode {
    CPU,
    MEMORY,
}

@Composable
private fun HostProcessSection(
    title: String,
    processes: List<HostProcessInfo>,
    mode: ProcessMetricMode,
    sectionTag: String,
) {
    Column(modifier = Modifier.fillMaxWidth().testTag(sectionTag)) {
        Text(
            text = title,
            style = sectionCaptionStyle(SectionCaptionRole.LIST_SECTION),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 6.dp),
        )
        Surface(
            shape = themedCorner(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (processes.isEmpty()) {
                Text(
                    text = stringResource(R.string.host_health_details_empty_processes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(12.dp),
                )
            } else {
                Column(modifier = Modifier.fillMaxWidth()) {
                    processes.forEachIndexed { index, proc ->
                        if (index > 0) {
                            HorizontalDivider(
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                            )
                        }
                        HostProcessRow(proc = proc, mode = mode)
                    }
                }
            }
        }
    }
}

@Composable
private fun HostProcessRow(
    proc: HostProcessInfo,
    mode: ProcessMetricMode,
) {
    val semantic = AppTheme.colors
    val metricColor =
        when (mode) {
            ProcessMetricMode.CPU ->
                when {
                    proc.cpuPercent >= 90.0 -> semantic.danger
                    proc.cpuPercent >= 50.0 -> semantic.warning
                    else -> MaterialTheme.colorScheme.onSurface
                }
            ProcessMetricMode.MEMORY ->
                when {
                    proc.memoryPercent >= 35.0 -> semantic.danger
                    proc.memoryPercent >= 15.0 -> semantic.warning
                    else -> MaterialTheme.colorScheme.onSurface
                }
        }
    val metricText =
        when (mode) {
            ProcessMetricMode.CPU -> formatProcessCpu(proc.cpuPercent)
            ProcessMetricMode.MEMORY ->
                "${formatBytesCompact(proc.memoryBytes)} (${proc.memoryPercent.roundToInt()}%)"
        }

    Row(
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = PROCESS_ROW_MIN_HEIGHT)
                .padding(horizontal = 12.dp, vertical = 6.dp)
                .semantics(
                    mergeDescendants = true,
                ) {},
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = proc.name.ifBlank { "pid ${proc.pid}" },
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Text(
                    text = "#${proc.pid}",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = MonoFontFamily,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            val cmd = proc.command.trim()
            if (cmd.isNotEmpty() && cmd != proc.name) {
                Text(
                    text = cmd,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = MonoFontFamily,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Text(
            text = metricText,
            style = MaterialTheme.typography.labelMedium,
            fontFamily = MonoFontFamily,
            fontWeight = FontWeight.SemiBold,
            color = metricColor,
            maxLines = 1,
        )
    }
}

@Composable
private fun healthLevelLongLabel(level: HostHealthLevel): String =
    when (level) {
        HostHealthLevel.NORMAL -> stringResource(R.string.host_health_details_legend_ok)
        HostHealthLevel.ELEVATED -> stringResource(R.string.host_health_details_legend_high)
        HostHealthLevel.CRITICAL -> stringResource(R.string.host_health_details_legend_crit)
    }

internal fun formatProcessCpu(cpuPercent: Double): String =
    if (cpuPercent >= 10.0) {
        "${cpuPercent.roundToInt()}%"
    } else {
        String.format(Locale.US, "%.1f%%", cpuPercent.coerceAtLeast(0.0))
    }

internal fun formatCpuQueue(loadAvg1m: Double, cpuCores: Int): String {
    val safeLoad = loadAvg1m.coerceAtLeast(0.0)
    val safeCores = cpuCores.coerceAtLeast(1)
    val loadStr =
        if (safeLoad >= 100.0) {
            safeLoad.roundToInt().toString()
        } else {
            String.format(Locale.US, "%.1f", safeLoad)
        }
    return "$loadStr/${safeCores}c"
}

internal fun computeDiskUsedPercent(usedBytes: Long, availableBytes: Long): Int {
    val used = usedBytes.coerceAtLeast(0L)
    val avail = availableBytes.coerceAtLeast(0L)
    val usable = used + avail
    if (usable <= 0L) return 0
    return ((used.toDouble() / usable.toDouble()) * 100.0).roundToInt().coerceIn(0, 100)
}

internal fun formatBytesCompact(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    if (safe == 0L) return "0M"
    if (safe < BYTES_PER_GIB) {
        val mb = (safe.toDouble() / BYTES_PER_MIB).roundToInt().coerceAtLeast(1)
        return "${mb}M"
    }
    if (safe >= BYTES_PER_TIB) {
        val tb = safe.toDouble() / BYTES_PER_TIB
        return if (tb >= 10.0) {
            String.format(Locale.US, "%.0fT", tb)
        } else {
            String.format(Locale.US, "%.1fT", tb)
        }
    }
    val gb = safe.toDouble() / BYTES_PER_GIB
    return if (gb >= 10.0) {
        String.format(Locale.US, "%.0fG", gb)
    } else {
        String.format(Locale.US, "%.1fG", gb)
    }
}
