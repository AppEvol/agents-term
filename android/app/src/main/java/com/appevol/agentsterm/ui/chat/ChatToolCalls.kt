package com.appevol.agentsterm.ui.chat

import android.content.ClipData
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.appevol.agentsterm.R
import com.appevol.agentsterm.core.ui.R as CoreUiR
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.DeniedAction
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.ToolCallStatus
import com.appevol.agentsterm.data.effectiveToolCallStatus
import com.appevol.agentsterm.data.formatToolCallSummary
import com.appevol.agentsterm.data.formatToolRunSummary
import com.appevol.agentsterm.sync.ToolCallDetailKey
import com.appevol.agentsterm.sync.ToolCallDetailState
import com.appevol.agentsterm.ui.SandclockIndicator
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.markdown.LocalMarkdownIconPainters
import com.appevol.agentsterm.ui.markdown.LocalMarkdownSearchHighlight
import com.appevol.agentsterm.ui.markdown.applyPlainTextSearchHighlight
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.MonoFontFamily
import com.appevol.agentsterm.ui.theme.ThemedButton
import com.appevol.agentsterm.ui.theme.themedCorner
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

internal val LocalToolCallDetailsFlow =
    staticCompositionLocalOf<StateFlow<Map<ToolCallDetailKey, ToolCallDetailState>>?> { null }

@Composable
internal fun ThinkingAccordionCard(
    thinking: String,
    isStreaming: Boolean,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val searchHighlight = LocalMarkdownSearchHighlight.current
    val isActiveSearchTarget = searchHighlight?.activeLeafKey == ""
    LaunchedEffect(isActiveSearchTarget) {
        if (isActiveSearchTarget && !expanded) {
            expanded = true
        }
    }
    Surface(
        shape = themedCorner(14.dp),
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.42f),
        border = BorderStroke(1.dp, AppTheme.colors.accent.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .clickable { expanded = !expanded }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val iconPainters = LocalChatIconPainters.current
                Icon(
                    painter =
                        iconPainters?.psychology ?: rememberVectorPainter(AppIcons.Psychology),
                    contentDescription = null,
                    tint = AppTheme.colors.accent,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text =
                        if (isStreaming) {
                            stringResource(R.string.thinking_streaming_label)
                        } else {
                            stringResource(R.string.thinking_label)
                        },
                    style = MaterialTheme.typography.labelLarge,
                    color = AppTheme.colors.accent,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    painter =
                        if (expanded) {
                            iconPainters?.expandLess18 ?: rememberVectorPainter(AppIcons.ExpandLess)
                        } else {
                            iconPainters?.expandMore18 ?: rememberVectorPainter(AppIcons.ExpandMore)
                        },
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
            AnimatedVisibility(visible = expanded) {
                if (searchHighlight != null) {
                    val activeSearchIdx = searchHighlight.activeMatchIndexFor("")
                    val highlighted =
                        remember(
                            thinking,
                            searchHighlight.matcher,
                            activeSearchIdx,
                            searchHighlight.matchBackground,
                            searchHighlight.activeMatchBackground,
                            searchHighlight.activeMatchContentColor,
                        ) {
                            applyPlainTextSearchHighlight(
                                text = thinking,
                                highlight = searchHighlight,
                                leafKey = "",
                            )
                        }
                    Text(
                        text = highlighted,
                        style = MaterialTheme.typography.bodySmall.copy(lineHeight = 19.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                    )
                } else {
                    Text(
                        text = thinking,
                        style = MaterialTheme.typography.bodySmall.copy(lineHeight = 19.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                    )
                }
            }
        }
    }
}

/**
 * A run of consecutive tool calls. A single call is just its row; two or more collapse to a single
 * summary header row that expands to the full list on tap.
 *
 * Container chrome (background, border, and collapsed single-row height) stays constant across
 * running, inter-call gaps, and completion so finishing a run only updates the header icon and text
 * instead of visually restyling or collapsing the region.
 */
@Composable
internal fun ToolCallRunCard(
    tabId: String,
    messageId: String,
    toolCalls: List<ToolCallItem>,
    isLive: Boolean,
    modifier: Modifier = Modifier,
    onLoadToolDetails:
        ((
            messageId: String,
            toolCallId: String,
            expectedStatus: ToolCallStatus?,
            force: Boolean,
        ) -> Unit)? =
        null,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val isGroup = toolCalls.size > 1
    val searchHighlight = LocalMarkdownSearchHighlight.current
    val hasActiveSearchInGroup = isGroup && searchHighlight?.activeLeafKey != null
    LaunchedEffect(hasActiveSearchInGroup) {
        if (hasActiveSearchInGroup && !expanded) {
            expanded = true
        }
    }
    val effectiveStatuses = remember(toolCalls) { toolCalls.map { effectiveToolCallStatus(it) } }
    val hasRunning = remember(effectiveStatuses) { ToolCallStatus.RUNNING in effectiveStatuses }
    // Keep the header icon steady across brief inter-call gaps while this live run is still open.
    val isActive = hasRunning || isLive
    val hasError = remember(effectiveStatuses) { ToolCallStatus.ERROR in effectiveStatuses }
    val hasDenied = remember(effectiveStatuses) { ToolCallStatus.DENIED in effectiveStatuses }
    val hasStopped = remember(effectiveStatuses) { ToolCallStatus.STOPPED in effectiveStatuses }
    val summaryText = remember(toolCalls) { formatToolRunSummary(toolCalls) }
    val totalDurationMs =
        remember(toolCalls) {
            toolCalls.mapNotNull { it.durationMs }.filter { it > 0L }.sum().takeIf { it > 0L }
        }

    val containerColor =
        when {
            hasError -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.25f)
            else -> MaterialTheme.colorScheme.surfaceContainerLow
        }
    val borderColor =
        when {
            hasError -> AppTheme.colors.danger.copy(alpha = 0.4f)
            hasDenied -> AppTheme.colors.warning.copy(alpha = 0.45f)
            else -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
        }

    Surface(
        shape = themedCorner(12.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
        modifier = if (isGroup) modifier.testTag("tool_run_group") else modifier,
    ) {
        // Avoid Modifier.animateContentSize() here: SizeAnimationModifierNode returns the prior
        // frame's height while launching its animation coroutine (even with animations disabled),
        // which clips new rows for a frame and fights LazyColumn auto-scroll and inner
        // AnimatedVisibility transitions.
        Column {
            if (isGroup) {
                ToolCallRunHeader(
                    summaryText = summaryText,
                    totalDurationMs = totalDurationMs,
                    isActive = isActive,
                    hasError = hasError,
                    hasDenied = hasDenied,
                    hasStopped = hasStopped,
                    expanded = expanded,
                    onToggle = { expanded = !expanded },
                )
            }
            val visibleCalls = if (!isGroup || expanded) toolCalls else emptyList()
            for (tc in visibleCalls) {
                // Keyed by call so a row keeps its own expanded state as the list around it
                // changes.
                key(tc.id) {
                    if (isGroup) {
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                        )
                    }
                    val tcStatus = effectiveToolCallStatus(tc)
                    ToolCallRow(
                        tabId = tabId,
                        messageId = messageId,
                        toolCall = tc,
                        effectiveStatus = tcStatus,
                        emphasized =
                            tcStatus == ToolCallStatus.RUNNING ||
                                tcStatus == ToolCallStatus.ERROR ||
                                tcStatus == ToolCallStatus.DENIED,
                        onLoadToolDetails = onLoadToolDetails,
                    )
                }
            }
        }
    }
}

@Composable
private fun ToolCallRunHeader(
    summaryText: String,
    totalDurationMs: Long?,
    isActive: Boolean,
    hasError: Boolean,
    hasDenied: Boolean,
    hasStopped: Boolean,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .clickable(onClick = onToggle)
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .testTag("tool_run_header"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val iconPainters = LocalChatIconPainters.current
        // Same box for the spinner and the icons, so the label does not shift when they swap.
        Box(contentAlignment = Alignment.Center, modifier = Modifier.size(15.dp)) {
            when {
                isActive ->
                    SandclockIndicator(
                        color = AppTheme.colors.info,
                        modifier = Modifier.size(15.dp),
                    )

                hasError ->
                    Icon(
                        painter =
                            iconPainters?.toolStatus?.errorOutline
                                ?: rememberVectorPainter(AppIcons.ErrorOutline),
                        contentDescription = null,
                        tint = AppTheme.colors.danger,
                        modifier = Modifier.testTag("tool_run_status_error"),
                    )

                hasDenied ->
                    Icon(
                        painter =
                            iconPainters?.toolStatus?.shield
                                ?: rememberVectorPainter(AppIcons.Shield),
                        contentDescription = null,
                        tint = AppTheme.colors.warning,
                    )

                hasStopped ->
                    Icon(
                        painter =
                            iconPainters?.toolStatus?.stop ?: rememberVectorPainter(AppIcons.Stop),
                        contentDescription = stringResource(R.string.tool_status_stopped),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("tool_run_status_stopped"),
                    )

                else ->
                    Icon(
                        painter =
                            iconPainters?.toolStatus?.checkCircle
                                ?: rememberVectorPainter(Icons.Rounded.CheckCircle),
                        contentDescription = null,
                        tint = AppTheme.colors.success.copy(alpha = 0.78f),
                    )
            }
        }

        Text(
            text = summaryText,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            color =
                if (isActive) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )

        if (!isActive && totalDurationMs != null) {
            Text(
                text = formatDuration(totalDurationMs),
                style = MaterialTheme.typography.labelSmall,
                fontFamily = MonoFontFamily,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
            )
        }

        Icon(
            painter =
                if (expanded) {
                    iconPainters?.expandLess18 ?: rememberVectorPainter(AppIcons.ExpandLess)
                } else {
                    iconPainters?.expandMore18 ?: rememberVectorPainter(AppIcons.ExpandMore)
                },
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
private fun ToolCallStatusIcon(
    toolCallId: String,
    status: ToolCallStatus,
    emphasized: Boolean,
) {
    val iconPainters = LocalChatIconPainters.current
    Box(contentAlignment = Alignment.Center, modifier = Modifier.size(15.dp)) {
        when (status) {
            ToolCallStatus.RUNNING ->
                Icon(
                    painter =
                        iconPainters?.toolStatus?.build
                            ?: rememberVectorPainter(Icons.Rounded.Build),
                    contentDescription = null,
                    tint = AppTheme.colors.info,
                )

            ToolCallStatus.DONE ->
                Icon(
                    painter =
                        iconPainters?.toolStatus?.checkCircle
                            ?: rememberVectorPainter(Icons.Rounded.CheckCircle),
                    contentDescription = null,
                    tint = AppTheme.colors.success.copy(alpha = if (emphasized) 1f else 0.72f),
                )

            ToolCallStatus.DENIED ->
                Icon(
                    painter =
                        iconPainters?.toolStatus?.shield ?: rememberVectorPainter(AppIcons.Shield),
                    contentDescription = null,
                    tint = AppTheme.colors.warning,
                )

            ToolCallStatus.ERROR ->
                Icon(
                    painter =
                        iconPainters?.toolStatus?.errorOutline
                            ?: rememberVectorPainter(AppIcons.ErrorOutline),
                    contentDescription = null,
                    tint = AppTheme.colors.danger,
                    modifier = Modifier.testTag("tool_status_error_$toolCallId"),
                )

            ToolCallStatus.STOPPED ->
                Icon(
                    painter =
                        iconPainters?.toolStatus?.stop ?: rememberVectorPainter(AppIcons.Stop),
                    contentDescription = stringResource(R.string.tool_status_stopped),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("tool_status_stopped_$toolCallId"),
                )
        }
    }
}

@Composable
private fun ToolCallRow(
    tabId: String,
    messageId: String,
    toolCall: ToolCallItem,
    effectiveStatus: ToolCallStatus,
    emphasized: Boolean,
    onLoadToolDetails:
        ((
            messageId: String,
            toolCallId: String,
            expectedStatus: ToolCallStatus?,
            force: Boolean,
        ) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    var expanded by rememberSaveable(toolCall.id) { mutableStateOf(false) }
    val searchHighlight = LocalMarkdownSearchHighlight.current
    val nameLeafKey = remember(toolCall.id) { toolCallNameLeafKey(toolCall.id) }
    val summaryLeafKey = remember(toolCall.id) { toolCallSummaryLeafKey(toolCall.id) }
    val inputLeafKey = remember(toolCall.id) { toolCallInputLeafKey(toolCall.id) }
    val outputLeafKey = remember(toolCall.id) { toolCallOutputLeafKey(toolCall.id) }
    val activeLeaf = searchHighlight?.activeLeafKey
    val isActiveInDetails = activeLeaf == inputLeafKey || activeLeaf == outputLeafKey
    LaunchedEffect(isActiveInDetails) {
        if (isActiveInDetails && !expanded) {
            expanded = true
        }
    }
    val displaySummary =
        remember(toolCall.inputSummary, toolCall.inputJson) {
            formatToolCallSummary(toolCall)
        }
    val hasInlineDetails = !toolCall.inputJson.isNullOrBlank() || !toolCall.output.isNullOrBlank()
    val needsLazyDetails = !hasInlineDetails && toolCall.hasDetails
    val detailsFlow = LocalToolCallDetailsFlow.current
    val detailKey =
        remember(tabId, messageId, toolCall.id) {
            ToolCallDetailKey(tabId = tabId, messageId = messageId, toolCallId = toolCall.id)
        }
    val detailState =
        if (expanded && needsLazyDetails && detailsFlow != null) {
            remember(detailsFlow, detailKey) {
                    detailsFlow.map { it[detailKey] }.distinctUntilChanged()
                }
                .collectAsStateWithLifecycle(initialValue = null)
                .value
        } else {
            null
        }
    LaunchedEffect(
        expanded,
        needsLazyDetails,
        messageId,
        toolCall.id,
        toolCall.status,
        detailState,
    ) {
        if (!expanded || !needsLazyDetails || onLoadToolDetails == null) return@LaunchedEffect
        when (detailState) {
            null -> onLoadToolDetails(messageId, toolCall.id, toolCall.status, false)
            is ToolCallDetailState.Loaded -> {
                if (detailState.status != toolCall.status) {
                    onLoadToolDetails(messageId, toolCall.id, toolCall.status, true)
                }
            }
            ToolCallDetailState.Loading,
            is ToolCallDetailState.Error -> Unit
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .testTag("tool_call_card_${toolCall.id}"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val iconPainters = LocalChatIconPainters.current
            ToolCallStatusIcon(
                toolCallId = toolCall.id,
                status = effectiveStatus,
                emphasized = emphasized,
            )

            Column(modifier = Modifier.weight(1f)) {
                val nameStyle = MaterialTheme.typography.labelMedium
                val nameColor =
                    if (emphasized) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                if (searchHighlight != null) {
                    val activeNameIdx = searchHighlight.activeMatchIndexFor(nameLeafKey)
                    val highlightedName =
                        remember(
                            toolCall.name,
                            searchHighlight.matcher,
                            activeNameIdx,
                            searchHighlight.matchBackground,
                            searchHighlight.activeMatchBackground,
                            searchHighlight.activeMatchContentColor,
                            nameLeafKey,
                        ) {
                            applyPlainTextSearchHighlight(
                                text = toolCall.name,
                                highlight = searchHighlight,
                                leafKey = nameLeafKey,
                            )
                        }
                    Text(
                        text = highlightedName,
                        style = nameStyle,
                        fontFamily = MonoFontFamily,
                        fontWeight = if (emphasized) FontWeight.SemiBold else FontWeight.Medium,
                        color = nameColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    Text(
                        text = toolCall.name,
                        style = nameStyle,
                        fontFamily = MonoFontFamily,
                        fontWeight = if (emphasized) FontWeight.SemiBold else FontWeight.Medium,
                        color = nameColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (displaySummary.isNotBlank()) {
                    val summaryColor =
                        if (emphasized) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f)
                        }
                    if (searchHighlight != null) {
                        val activeSummaryIdx = searchHighlight.activeMatchIndexFor(summaryLeafKey)
                        val highlightedSummary =
                            remember(
                                displaySummary,
                                searchHighlight.matcher,
                                activeSummaryIdx,
                                searchHighlight.matchBackground,
                                searchHighlight.activeMatchBackground,
                                searchHighlight.activeMatchContentColor,
                                summaryLeafKey,
                            ) {
                                applyPlainTextSearchHighlight(
                                    text = displaySummary,
                                    highlight = searchHighlight,
                                    leafKey = summaryLeafKey,
                                )
                            }
                        Text(
                            text = highlightedSummary,
                            style = MaterialTheme.typography.labelSmall,
                            color = summaryColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    } else {
                        Text(
                            text = displaySummary,
                            style = MaterialTheme.typography.labelSmall,
                            color = summaryColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            if (effectiveStatus == ToolCallStatus.STOPPED) {
                Text(
                    text = stringResource(R.string.tool_status_stopped),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                )
            }

            val durationMs = toolCall.durationMs
            if (durationMs != null && durationMs > 0) {
                Text(
                    text = formatDuration(durationMs),
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = MonoFontFamily,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                )
            }

            Icon(
                painter =
                    if (expanded) {
                        iconPainters?.expandLess16 ?: rememberVectorPainter(AppIcons.ExpandLess)
                    } else {
                        iconPainters?.expandMore16 ?: rememberVectorPainter(AppIcons.ExpandMore)
                    },
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                modifier = Modifier.size(16.dp),
            )
        }

        AnimatedVisibility(visible = expanded) {
            Column(
                modifier =
                    Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val resolvedInputJson =
                    toolCall.inputJson ?: (detailState as? ToolCallDetailState.Loaded)?.inputJson
                val resolvedOutput =
                    toolCall.output ?: (detailState as? ToolCallDetailState.Loaded)?.output
                val isLoadingLazyDetails =
                    needsLazyDetails &&
                        onLoadToolDetails != null &&
                        (detailState == null || detailState is ToolCallDetailState.Loading)
                if (needsLazyDetails && detailState is ToolCallDetailState.Error) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text =
                                detailState.message.ifBlank {
                                    stringResource(R.string.tool_details_error)
                                },
                            style = MaterialTheme.typography.bodySmall,
                            color = AppTheme.colors.danger,
                            modifier = Modifier.weight(1f),
                        )
                        if (onLoadToolDetails != null) {
                            TextButton(
                                onClick = {
                                    onLoadToolDetails(messageId, toolCall.id, toolCall.status, true)
                                },
                                modifier = Modifier.testTag("tool_details_retry_${toolCall.id}"),
                            ) {
                                Text(text = stringResource(CoreUiR.string.action_retry))
                            }
                        }
                    }
                } else if (isLoadingLazyDetails) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.testTag("tool_details_loading_${toolCall.id}"),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                        )
                        Text(
                            text = stringResource(R.string.tool_details_loading),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    if (!resolvedInputJson.isNullOrBlank()) {
                        ToolCallDetailBlock(
                            toolCallId = toolCall.id,
                            kind = "input",
                            label = stringResource(R.string.tool_input_label),
                            copyContentDescription = stringResource(R.string.tool_copy_input),
                            content = resolvedInputJson,
                            textColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            leafKey = inputLeafKey,
                        )
                    }
                    if (!resolvedOutput.isNullOrBlank()) {
                        ToolCallDetailBlock(
                            toolCallId = toolCall.id,
                            kind = "output",
                            label = stringResource(R.string.tool_output_label),
                            copyContentDescription = stringResource(R.string.tool_copy_output),
                            content = resolvedOutput,
                            textColor = MaterialTheme.colorScheme.onSurface,
                            leafKey = outputLeafKey,
                        )
                    }
                }
            }
        }
    }
}

private const val COPY_FEEDBACK_DURATION_MS = 1800L

@Composable
private fun ToolCallDetailBlock(
    toolCallId: String,
    kind: String,
    label: String,
    copyContentDescription: String,
    content: String,
    textColor: Color,
    leafKey: String = "",
) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember(toolCallId, kind) { mutableStateOf(false) }
    var wrapLines by rememberSaveable(toolCallId, kind) { mutableStateOf(false) }
    val scrollState = rememberScrollState()
    val surfaceColor = MaterialTheme.colorScheme.surfaceContainerLowest

    if (copied) {
        LaunchedEffect(toolCallId, kind, content) {
            delay(COPY_FEEDBACK_DURATION_MS)
            copied = false
        }
    }

    Surface(
        shape = themedCorner(10.dp),
        color = surfaceColor,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)),
        modifier = Modifier.fillMaxWidth().testTag("tool_detail_${kind}_$toolCallId"),
    ) {
        Column {
            ToolCallDetailHeader(
                toolCallId = toolCallId,
                kind = kind,
                label = label,
                copyContentDescription = copyContentDescription,
                wrapLines = wrapLines,
                copied = copied,
                onToggleWrap = { wrapLines = !wrapLines },
                onCopy = {
                    scope.launch {
                        clipboard.setClipEntry(
                            ClipEntry(ClipData.newPlainText(label, content)),
                        )
                    }
                    copied = true
                },
            )
            Box(modifier = Modifier.fillMaxWidth()) {
                SelectionContainer {
                    val textModifier =
                        if (wrapLines) {
                            Modifier.fillMaxWidth()
                        } else {
                            Modifier.fillMaxWidth().horizontalScroll(scrollState)
                        }
                    val detailStyle =
                        MaterialTheme.typography.bodySmall.copy(
                            fontFamily = MonoFontFamily,
                            fontSize = 11.5.sp,
                            lineHeight = 17.sp,
                        )
                    val detailModifier =
                        textModifier
                            .padding(horizontal = 8.dp, vertical = 5.dp)
                            .testTag("tool_detail_text_${kind}_$toolCallId")
                    val searchHighlight = LocalMarkdownSearchHighlight.current
                    if (searchHighlight != null) {
                        val activeIdx = searchHighlight.activeMatchIndexFor(leafKey)
                        val highlighted =
                            remember(
                                content,
                                searchHighlight.matcher,
                                activeIdx,
                                searchHighlight.matchBackground,
                                searchHighlight.activeMatchBackground,
                                searchHighlight.activeMatchContentColor,
                                leafKey,
                            ) {
                                applyPlainTextSearchHighlight(
                                    text = content,
                                    highlight = searchHighlight,
                                    leafKey = leafKey,
                                )
                            }
                        Text(
                            text = highlighted,
                            style = detailStyle,
                            color = textColor,
                            softWrap = wrapLines,
                            modifier = detailModifier,
                        )
                    } else {
                        Text(
                            text = content,
                            style = detailStyle,
                            color = textColor,
                            softWrap = wrapLines,
                            modifier = detailModifier,
                        )
                    }
                }
                if (!wrapLines && (scrollState.canScrollBackward || scrollState.canScrollForward)) {
                    Box(modifier = Modifier.matchParentSize()) {
                        if (scrollState.canScrollBackward) {
                            Box(
                                modifier =
                                    Modifier.align(Alignment.CenterStart)
                                        .fillMaxHeight()
                                        .width(20.dp)
                                        .background(
                                            Brush.horizontalGradient(
                                                colors = listOf(surfaceColor, Color.Transparent),
                                            ),
                                        ),
                            )
                        }
                        if (scrollState.canScrollForward) {
                            Box(
                                modifier =
                                    Modifier.align(Alignment.CenterEnd)
                                        .fillMaxHeight()
                                        .width(24.dp)
                                        .background(
                                            Brush.horizontalGradient(
                                                colors = listOf(Color.Transparent, surfaceColor),
                                            ),
                                        )
                                        .testTag("tool_detail_overflow_${kind}_$toolCallId"),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolCallDetailHeader(
    toolCallId: String,
    kind: String,
    label: String,
    copyContentDescription: String,
    wrapLines: Boolean,
    copied: Boolean,
    onToggleWrap: () -> Unit,
    onCopy: () -> Unit,
) {
    val wrapActionDescription =
        stringResource(
            if (wrapLines) {
                R.string.tool_unwrap_lines_description
            } else {
                R.string.tool_wrap_lines_description
            },
        )
    val copiedLabel = stringResource(R.string.tool_copied)
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .background(AppTheme.surfaces.floatingContainer.copy(alpha = 0.65f))
                .padding(start = 8.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.primary,
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val pillShape = themedCorner(6.dp)
            Surface(
                shape = pillShape,
                color =
                    if (wrapLines) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.8f)
                    } else {
                        Color.Transparent
                    },
                modifier =
                    Modifier.clip(pillShape)
                        .semantics {
                            role = Role.Switch
                            selected = wrapLines
                            contentDescription = wrapActionDescription
                        }
                        .clickable(onClick = onToggleWrap)
                        .testTag("tool_detail_wrap_${kind}_$toolCallId"),
            ) {
                Text(
                    text = stringResource(R.string.tool_wrap_lines),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = if (wrapLines) FontWeight.SemiBold else FontWeight.Normal,
                    color =
                        if (wrapLines) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                )
            }
            val iconPainters = LocalMarkdownIconPainters.current
            val copyPainter =
                if (copied) {
                    iconPainters?.check ?: rememberVectorPainter(Icons.Rounded.Check)
                } else {
                    iconPainters?.contentCopy ?: rememberVectorPainter(AppIcons.ContentCopy)
                }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier =
                    Modifier.clip(pillShape)
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            contentDescription = if (copied) copiedLabel else copyContentDescription
                        }
                        .clickable(onClick = onCopy)
                        .padding(horizontal = 6.dp, vertical = 1.dp)
                        .testTag("tool_detail_copy_${kind}_$toolCallId"),
            ) {
                Icon(
                    painter = copyPainter,
                    contentDescription = null,
                    tint =
                        if (copied) {
                            AppTheme.colors.success
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    modifier = Modifier.size(14.dp),
                )
                if (copied) {
                    Text(
                        text = copiedLabel,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = AppTheme.colors.success,
                    )
                }
            }
        }
    }
}

internal fun formatDeniedActionsSummary(deniedActions: List<DeniedAction>): String =
    deniedActions
        .mapNotNull { action ->
            val name = action.displayName.trim().ifEmpty { action.action.trim() }
            if (name.isEmpty()) return@mapNotNull null
            val detail =
                action.detail?.trim()?.takeIf {
                    it.isNotEmpty() && !it.equals(name, ignoreCase = true)
                }
            if (detail != null) "$name ($detail)" else name
        }
        .distinct()
        .joinToString(", ")

@Composable
internal fun BlockedPermissionCard(
    agent: AgentKind,
    deniedActions: List<DeniedAction>,
    deniedUnderFullAccess: Boolean,
    canRetryWithFullAccess: Boolean,
    onRetryFullAccess: () -> Unit,
) {
    Surface(
        shape = themedCorner(14.dp),
        color = AppTheme.colors.warning.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, AppTheme.colors.warning.copy(alpha = 0.55f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val iconPainters = LocalChatIconPainters.current
                Icon(
                    painter =
                        iconPainters?.permissionShield ?: rememberVectorPainter(AppIcons.Shield),
                    contentDescription = null,
                    tint = AppTheme.colors.warning,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text =
                        stringResource(
                            if (deniedUnderFullAccess) {
                                R.string.permission_denied_full_access_title
                            } else {
                                R.string.permission_required_title
                            },
                        ),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = AppTheme.colors.warning,
                )
            }
            val names = formatDeniedActionsSummary(deniedActions)
            val bodyResId =
                when {
                    !deniedUnderFullAccess -> R.string.permission_required_body
                    agent == AgentKind.Claude -> R.string.permission_denied_full_access_claude_body
                    else -> R.string.permission_denied_full_access_body
                }
            Text(
                text = stringResource(bodyResId, names),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (canRetryWithFullAccess) {
                ThemedButton(
                    onClick = onRetryFullAccess,
                    shape = themedCorner(10.dp),
                    colors =
                        ButtonDefaults.buttonColors(
                            containerColor = AppTheme.colors.warning,
                            contentColor = AppTheme.colors.onWarning,
                        ),
                    modifier = Modifier.height(48.dp).testTag("allow_full_access_button"),
                ) {
                    Text(
                        text = stringResource(R.string.action_allow_full_access),
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

internal fun formatDuration(ms: Long): String =
    if (ms < 1000L) {
        "${ms}ms"
    } else {
        String.format(Locale.US, "%.1fs", ms / 1000.0)
    }
