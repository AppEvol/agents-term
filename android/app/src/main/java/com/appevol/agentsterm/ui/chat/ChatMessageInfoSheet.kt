package com.appevol.agentsterm.ui.chat

import android.content.ClipData
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.R
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.formatAttachmentCount
import com.appevol.agentsterm.data.formatToolRunSummary
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.MonoFontFamily
import com.appevol.agentsterm.ui.theme.ThemedTextButton
import com.appevol.agentsterm.ui.theme.verticalFadingEdges
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val WORD_SPLIT_RE = Regex("\\S+")

internal data class MessageContentStats(
    val chars: Int,
    val words: Int,
    val lines: Int,
)

internal fun computeMessageContentStats(text: String): MessageContentStats {
    if (text.isEmpty()) return MessageContentStats(chars = 0, words = 0, lines = 0)
    val words = WORD_SPLIT_RE.findAll(text).count()
    val lines = text.count { it == '\n' } + 1
    return MessageContentStats(chars = text.length, words = words, lines = lines)
}

internal fun formatMessageTimestamp(
    epochMs: Long,
    locale: Locale = Locale.getDefault(),
    timeZone: TimeZone = TimeZone.getDefault(),
): String {
    val formatter = SimpleDateFormat("MMM d, yyyy · h:mm:ss a", locale)
    formatter.timeZone = timeZone
    return formatter.format(Date(epochMs)).replace('\u202F', ' ').replace('\u00A0', ' ')
}

internal fun formatIntegerCount(value: Long, locale: Locale = Locale.getDefault()): String =
    NumberFormat.getIntegerInstance(locale).format(value)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatMessageInfoSheet(
    message: ChatMessage,
    agentLabel: String,
    onDismiss: () -> Unit,
    onShowMessage: (String) -> Unit = {},
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val parentClipboard = LocalClipboard.current
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        CompositionLocalProvider(LocalClipboard provides parentClipboard) {
            ChatMessageInfoSheetContent(
                message = message,
                agentLabel = agentLabel,
                onDismiss = onDismiss,
                onShowMessage = onShowMessage,
            )
        }
    }
}

@Composable
internal fun ChatMessageInfoSheetContent(
    message: ChatMessage,
    agentLabel: String,
    onDismiss: () -> Unit,
    onShowMessage: (String) -> Unit = {},
    locale: Locale = Locale.getDefault(),
    timeZone: TimeZone = TimeZone.getDefault(),
) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val copiedMsg = stringResource(R.string.snackbar_message_id_copied)
    val idLabel = stringResource(R.string.message_info_message_id)
    var copiedId by remember(message.id) { mutableStateOf(false) }

    if (copiedId) {
        LaunchedEffect(copiedId) {
            delay(1800)
            copiedId = false
        }
    }

    val senderLabel =
        if (message.role == MessageRole.USER) stringResource(R.string.reply_sender_you)
        else agentLabel
    val statusLabel =
        when (message.status) {
            MessageStatus.STREAMING -> stringResource(R.string.message_status_streaming)
            MessageStatus.COMPLETE -> stringResource(R.string.message_status_complete)
            MessageStatus.ERROR -> stringResource(R.string.message_status_error)
            MessageStatus.INTERRUPTED -> stringResource(R.string.message_status_interrupted)
        }
    val stats = remember(message.text) { computeMessageContentStats(message.text) }

    Column(
        modifier =
            Modifier.fillMaxWidth().navigationBarsPadding().testTag("chat_message_info_sheet"),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.message_info_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            ThemedTextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("message_info_done_button"),
            ) {
                Text(
                    text = stringResource(R.string.action_done),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }

        HorizontalDivider(
            color = MaterialTheme.colorScheme.outlineVariant,
            modifier = Modifier.padding(top = 8.dp),
        )

        val bodyScrollState = rememberScrollState()
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalFadingEdges(bodyScrollState)
                    .verticalScroll(bodyScrollState)
                    .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            MessageInfoRow(
                label = stringResource(R.string.message_info_sender),
                value = senderLabel,
            )
            MessageInfoRow(
                label = stringResource(R.string.message_info_status),
                value = statusLabel,
            )
            if (message.createdAt > 0L) {
                MessageInfoRow(
                    label = stringResource(R.string.message_info_created),
                    value = formatMessageTimestamp(message.createdAt, locale, timeZone),
                )
            }
            if (message.updatedAt > 0L && message.updatedAt != message.createdAt) {
                MessageInfoRow(
                    label = stringResource(R.string.message_info_updated),
                    value = formatMessageTimestamp(message.updatedAt, locale, timeZone),
                )
            }
            if (message.pinned) {
                val pinnedValue =
                    message.pinnedAt
                        ?.takeIf { it > 0L }
                        ?.let {
                            formatMessageTimestamp(it, locale, timeZone)
                        } ?: stringResource(R.string.pinned_indicator)
                MessageInfoRow(
                    label = stringResource(R.string.message_info_pinned_at),
                    value = pinnedValue,
                )
            }
            MessageInfoCopyableIdRow(
                label = idLabel,
                messageId = message.id,
                copied = copiedId,
                onCopy = {
                    scope.launch {
                        clipboard.setClipEntry(
                            ClipEntry(ClipData.newPlainText(idLabel, message.id)),
                        )
                    }
                    copiedId = true
                    onShowMessage(copiedMsg)
                },
            )
            MessageInfoExecutionRows(message = message, locale = locale)
            MessageInfoContentRows(message = message, stats = stats, agentLabel = agentLabel)
        }
    }
}

@Composable
private fun MessageInfoExecutionRows(
    message: ChatMessage,
    locale: Locale,
) {
    message.model
        ?.takeIf { it.isNotBlank() }
        ?.let { model ->
            MessageInfoRow(
                label = stringResource(R.string.message_info_model),
                value = model,
                monospace = true,
            )
        }
    message.permissionMode?.let { mode ->
        MessageInfoRow(
            label = stringResource(R.string.message_info_permission_mode),
            value = permissionModeDisplayLabel(mode),
        )
    }
    message.exitCode?.let { code ->
        MessageInfoRow(
            label = stringResource(R.string.message_info_exit_code),
            value = code.toString(),
            monospace = true,
        )
    }
    val usage = message.usage ?: return
    usage.durationMs
        ?.takeIf { it > 0L }
        ?.let { durationMs ->
            MessageInfoRow(
                label = stringResource(R.string.message_info_duration),
                value = formatDuration(durationMs),
                monospace = true,
            )
        }
    val cachedTok = usage.cachedInputTokens?.takeIf { it > 0L }
    if (usage.inputTokens != null || cachedTok != null || usage.outputTokens != null) {
        val inStr = formatIntegerCount(usage.inputTokens ?: 0L, locale)
        val outStr = formatIntegerCount(usage.outputTokens ?: 0L, locale)
        val tokensValue =
            if (cachedTok != null) {
                stringResource(
                    R.string.message_info_tokens_cached_value,
                    inStr,
                    formatIntegerCount(cachedTok, locale),
                    outStr,
                )
            } else {
                stringResource(R.string.message_info_tokens_value, inStr, outStr)
            }
        MessageInfoRow(
            label = stringResource(R.string.message_info_tokens),
            value = tokensValue,
            monospace = true,
        )
    }
    usage.thinkingTokens
        ?.takeIf { it > 0L }
        ?.let { thinking ->
            MessageInfoRow(
                label = stringResource(R.string.message_info_thinking_tokens),
                value = formatIntegerCount(thinking, locale),
                monospace = true,
            )
        }
    usage.costUsd
        ?.takeIf { it > 0.0 }
        ?.let { cost ->
            MessageInfoRow(
                label = stringResource(R.string.message_info_turn_cost),
                value = String.format(Locale.US, "$%.4f", cost),
                monospace = true,
            )
        }
    usage.sessionCostUsd
        ?.takeIf { it > 0.0 }
        ?.let { sessionCost ->
            MessageInfoRow(
                label = stringResource(R.string.message_info_session_cost),
                value = String.format(Locale.US, "$%.4f", sessionCost),
                monospace = true,
            )
        }
}

@Composable
private fun MessageInfoContentRows(
    message: ChatMessage,
    stats: MessageContentStats,
    agentLabel: String,
) {
    if (stats.chars > 0) {
        val charsPart = pluralStringResource(R.plurals.message_info_chars, stats.chars, stats.chars)
        val wordsPart = pluralStringResource(R.plurals.message_info_words, stats.words, stats.words)
        val linesPart = pluralStringResource(R.plurals.message_info_lines, stats.lines, stats.lines)
        MessageInfoRow(
            label = stringResource(R.string.message_info_content_stats),
            value = "$charsPart · $wordsPart · $linesPart",
        )
    }
    if (message.attachments.isNotEmpty()) {
        MessageInfoRow(
            label = stringResource(R.string.message_info_attachments),
            value = formatAttachmentCount(message.attachments),
        )
    }
    if (message.toolCalls.isNotEmpty()) {
        MessageInfoRow(
            label = stringResource(R.string.message_info_tools),
            value = formatToolRunSummary(message.toolCalls),
        )
    }
    if (message.skills.isNotEmpty()) {
        MessageInfoRow(
            label = stringResource(R.string.message_info_skills),
            value = message.skills.joinToString(", ") { it.name.ifBlank { it.id } },
        )
    }
    if (message.artifacts.isNotEmpty()) {
        val titles = message.artifacts.joinToString(", ") { it.title.ifBlank { it.id } }
        MessageInfoRow(
            label = stringResource(R.string.message_info_artifacts),
            value = titles,
        )
    }
    message.replyTo?.let { reply ->
        val replySender =
            if (reply.role == MessageRole.USER) stringResource(R.string.reply_sender_you)
            else agentLabel
        val replyText =
            if (reply.preview.isNotBlank()) "$replySender: ${reply.preview}" else replySender
        MessageInfoRow(
            label = stringResource(R.string.message_info_reply_to),
            value = replyText,
        )
    }
    message.error
        ?.takeIf { it.isNotBlank() }
        ?.let { error ->
            MessageInfoRow(
                label = stringResource(R.string.message_info_error),
                value = error,
                isError = true,
            )
        }
}

@Composable
private fun MessageInfoCopyableIdRow(
    label: String,
    messageId: String,
    copied: Boolean,
    onCopy: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = messageId,
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = MonoFontFamily,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        IconButton(
            onClick = onCopy,
            modifier = Modifier.testTag("message_info_copy_id_button"),
        ) {
            Icon(
                imageVector = if (copied) Icons.Rounded.Check else AppIcons.ContentCopy,
                contentDescription = stringResource(R.string.message_info_copy_id),
                tint =
                    if (copied) AppTheme.colors.success
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun MessageInfoRow(
    label: String,
    value: String,
    monospace: Boolean = false,
    isError: Boolean = false,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontFamily =
                if (monospace) MonoFontFamily else MaterialTheme.typography.bodyMedium.fontFamily,
            color = if (isError) AppTheme.colors.danger else MaterialTheme.colorScheme.onSurface,
        )
    }
}

private fun permissionModeDisplayLabel(mode: PermissionMode): String =
    when (mode) {
        PermissionMode.FULL_ACCESS -> "Full access"
        PermissionMode.ACCEPT_EDITS -> "Accept edits"
        PermissionMode.PLAN -> "Plan"
        PermissionMode.DEFAULT -> "Default"
    }
