package com.appevol.agentsterm.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Shield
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.appevol.agentsterm.R
import com.appevol.agentsterm.data.DeniedAction
import com.appevol.agentsterm.data.ToolCallDetailKey
import com.appevol.agentsterm.data.ToolCallDetailState
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.formatToolCallSummary
import com.appevol.agentsterm.data.formatToolRunSummary
import com.appevol.agentsterm.ui.SandclockIndicator
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.MonoFontFamily
import com.appevol.agentsterm.ui.theme.ThemedButton
import com.appevol.agentsterm.ui.theme.themedCorner
import java.util.Locale
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal val LocalToolCallDetailsFlow =
    staticCompositionLocalOf<StateFlow<Map<ToolCallDetailKey, ToolCallDetailState>>?> { null }

@Composable
internal fun ThinkingAccordionCard(
    thinking: String,
    isStreaming: Boolean,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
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
                        iconPainters?.psychology ?: rememberVectorPainter(Icons.Rounded.Psychology),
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
                            iconPainters?.expandLess18
                                ?: rememberVectorPainter(Icons.Rounded.ExpandLess)
                        } else {
                            iconPainters?.expandMore18
                                ?: rememberVectorPainter(Icons.Rounded.ExpandMore)
                        },
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
            AnimatedVisibility(visible = expanded) {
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
            expectedStatus: String?,
            force: Boolean,
        ) -> Unit)? =
        null,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val isGroup = toolCalls.size > 1
    val hasRunning = remember(toolCalls) { toolCalls.any { it.status == "running" } }
    // Keep the header icon steady across brief inter-call gaps while this live run is still open.
    val isActive = hasRunning || isLive
    val hasError = remember(toolCalls) { toolCalls.any { it.status == "error" } }
    val hasDenied = remember(toolCalls) { toolCalls.any { it.status == "denied" } }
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
                    ToolCallRow(
                        tabId = tabId,
                        messageId = messageId,
                        toolCall = tc,
                        emphasized =
                            tc.status == "running" || tc.status == "error" || tc.status == "denied",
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
                                ?: rememberVectorPainter(Icons.Rounded.ErrorOutline),
                        contentDescription = null,
                        tint = AppTheme.colors.danger,
                    )

                hasDenied ->
                    Icon(
                        painter =
                            iconPainters?.toolStatus?.shield
                                ?: rememberVectorPainter(Icons.Rounded.Shield),
                        contentDescription = null,
                        tint = AppTheme.colors.warning,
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
                    iconPainters?.expandLess18 ?: rememberVectorPainter(Icons.Rounded.ExpandLess)
                } else {
                    iconPainters?.expandMore18 ?: rememberVectorPainter(Icons.Rounded.ExpandMore)
                },
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
private fun ToolCallRow(
    tabId: String,
    messageId: String,
    toolCall: ToolCallItem,
    emphasized: Boolean,
    onLoadToolDetails:
        ((messageId: String, toolCallId: String, expectedStatus: String?, force: Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    var expanded by rememberSaveable(toolCall.id) { mutableStateOf(false) }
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
            Box(contentAlignment = Alignment.Center, modifier = Modifier.size(15.dp)) {
                when (toolCall.status) {
                    "running" ->
                        Icon(
                            painter =
                                iconPainters?.toolStatus?.build
                                    ?: rememberVectorPainter(Icons.Rounded.Build),
                            contentDescription = null,
                            tint = AppTheme.colors.info,
                        )

                    "done" ->
                        Icon(
                            painter =
                                iconPainters?.toolStatus?.checkCircle
                                    ?: rememberVectorPainter(Icons.Rounded.CheckCircle),
                            contentDescription = null,
                            tint =
                                AppTheme.colors.success.copy(alpha = if (emphasized) 1f else 0.72f),
                        )

                    "denied" ->
                        Icon(
                            painter =
                                iconPainters?.toolStatus?.shield
                                    ?: rememberVectorPainter(Icons.Rounded.Shield),
                            contentDescription = null,
                            tint = AppTheme.colors.warning,
                        )

                    "error" ->
                        Icon(
                            painter =
                                iconPainters?.toolStatus?.errorOutline
                                    ?: rememberVectorPainter(Icons.Rounded.ErrorOutline),
                            contentDescription = null,
                            tint = AppTheme.colors.danger,
                        )

                    else ->
                        Icon(
                            painter =
                                iconPainters?.toolStatus?.build
                                    ?: rememberVectorPainter(Icons.Rounded.Build),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                }
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = toolCall.name,
                    style = MaterialTheme.typography.labelMedium,
                    fontFamily = MonoFontFamily,
                    fontWeight = if (emphasized) FontWeight.SemiBold else FontWeight.Medium,
                    color =
                        if (emphasized) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (displaySummary.isNotBlank()) {
                    Text(
                        text = displaySummary,
                        style = MaterialTheme.typography.labelSmall,
                        color =
                            if (emphasized) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f)
                            },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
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
                        iconPainters?.expandLess16
                            ?: rememberVectorPainter(Icons.Rounded.ExpandLess)
                    } else {
                        iconPainters?.expandMore16
                            ?: rememberVectorPainter(Icons.Rounded.ExpandMore)
                    },
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                modifier = Modifier.size(16.dp),
            )
        }

        AnimatedVisibility(visible = expanded) {
            Column(
                modifier =
                    Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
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
                                Text(text = stringResource(R.string.action_retry))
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
                        Text(
                            text = stringResource(R.string.tool_input_label),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = resolvedInputJson,
                            style =
                                MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = MonoFontFamily,
                                    fontSize = 11.5.sp,
                                ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                        )
                    }
                    if (!resolvedOutput.isNullOrBlank()) {
                        Text(
                            text = stringResource(R.string.tool_output_label),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = resolvedOutput,
                            style =
                                MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = MonoFontFamily,
                                    fontSize = 11.5.sp,
                                ),
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                        )
                    }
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
    agent: String,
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
                        iconPainters?.permissionShield
                            ?: rememberVectorPainter(Icons.Rounded.Shield),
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
                    agent == "claude" -> R.string.permission_denied_full_access_claude_body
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
