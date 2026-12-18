package com.appevol.agentsterm.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.R
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.PinnedMessageSummary
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.ThemedTextButton
import com.appevol.agentsterm.ui.theme.themedCorner
import com.appevol.agentsterm.ui.theme.verticalFadingEdges

/**
 * Compact pinned-message bar displayed above the chat feed whenever a tab has one or more pinned
 * messages. Tapping the bar jumps to the currently focused pinned message (and cycles through
 * multiple pinned messages on repeat taps).
 */
@Composable
internal fun ChatPinnedBanner(
    pinnedMessages: List<PinnedMessageSummary>,
    activeIndex: Int,
    agentLabel: String,
    isJumping: Boolean,
    onTapBanner: () -> Unit,
    onOpenAllPinned: () -> Unit,
    onUnpinSingle: (PinnedMessageSummary) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (pinnedMessages.isEmpty()) return
    val safeIndex = activeIndex.coerceIn(0, pinnedMessages.lastIndex)
    val current = pinnedMessages[safeIndex]
    val sender =
        if (current.role == MessageRole.USER) stringResource(R.string.reply_sender_you)
        else agentLabel
    val headerLabel =
        when {
            isJumping -> stringResource(R.string.pinned_jumping_earlier)
            pinnedMessages.size > 1 ->
                stringResource(R.string.pinned_banner_index, safeIndex + 1, pinnedMessages.size)
            else -> stringResource(R.string.pinned_banner_label)
        }
    val previewLine = if (current.preview.isNotBlank()) "$sender: ${current.preview}" else sender

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier.fillMaxWidth().testTag("chat_pinned_banner"),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .clickable(onClick = onTapBanner)
                        .padding(start = 14.dp, top = 7.dp, end = 6.dp, bottom = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier =
                        Modifier.width(3.dp)
                            .height(30.dp)
                            .clip(themedCorner(2.dp))
                            .background(MaterialTheme.colorScheme.primary),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(
                            imageVector = AppIcons.PushPin,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(13.dp),
                        )
                        Text(
                            text = headerLabel,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = previewLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (pinnedMessages.size > 1) {
                    IconButton(
                        onClick = onOpenAllPinned,
                        modifier = Modifier.size(36.dp).testTag("pinned_banner_list_button"),
                    ) {
                        Icon(
                            imageVector = AppIcons.ExpandMore,
                            contentDescription = stringResource(R.string.pinned_banner_show_all),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                } else {
                    IconButton(
                        onClick = { onUnpinSingle(current) },
                        modifier = Modifier.size(36.dp).testTag("pinned_banner_unpin_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = stringResource(R.string.message_action_unpin),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatPinnedMessagesSheet(
    pinnedMessages: List<PinnedMessageSummary>,
    agentLabel: String,
    onJumpToMessage: (PinnedMessageSummary) -> Unit,
    onUnpin: (PinnedMessageSummary) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        ChatPinnedMessagesSheetContent(
            pinnedMessages = pinnedMessages,
            agentLabel = agentLabel,
            onJumpToMessage = onJumpToMessage,
            onUnpin = onUnpin,
            onDismiss = onDismiss,
        )
    }
}

@Composable
internal fun ChatPinnedMessagesSheetContent(
    pinnedMessages: List<PinnedMessageSummary>,
    agentLabel: String,
    onJumpToMessage: (PinnedMessageSummary) -> Unit,
    onUnpin: (PinnedMessageSummary) -> Unit,
    onDismiss: () -> Unit,
) {
    Column(
        modifier =
            Modifier.fillMaxWidth().navigationBarsPadding().testTag("chat_pinned_messages_sheet"),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.pinned_sheet_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            ThemedTextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("pinned_sheet_done_button"),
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

        val listState = rememberLazyListState()
        LazyColumn(
            state = listState,
            modifier =
                Modifier.fillMaxWidth().weight(1f, fill = false).verticalFadingEdges(listState),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(items = pinnedMessages, key = { it.id }) { summary ->
                PinnedMessageSheetRow(
                    summary = summary,
                    agentLabel = agentLabel,
                    onJump = { onJumpToMessage(summary) },
                    onUnpin = { onUnpin(summary) },
                )
            }
        }
    }
}

@Composable
private fun PinnedMessageSheetRow(
    summary: PinnedMessageSummary,
    agentLabel: String,
    onJump: () -> Unit,
    onUnpin: () -> Unit,
) {
    val sender =
        if (summary.role == MessageRole.USER) stringResource(R.string.reply_sender_you)
        else agentLabel
    Surface(
        shape = themedCorner(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier =
            Modifier.fillMaxWidth()
                .clip(themedCorner(14.dp))
                .clickable(onClick = onJump)
                .testTag("pinned_sheet_item_${summary.id}"),
    ) {
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .padding(start = 14.dp, top = 10.dp, end = 6.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(
                        imageVector = AppIcons.PushPin,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(13.dp),
                    )
                    Text(
                        text = sender,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Text(
                    text = summary.preview.ifBlank { summary.id },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(
                onClick = onUnpin,
                modifier = Modifier.size(36.dp).testTag("pinned_sheet_unpin_${summary.id}"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.message_action_unpin),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}
