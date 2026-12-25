package com.appevol.agentsterm.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.appevol.agentsterm.R
import com.appevol.agentsterm.artifacts.HtmlArtifactCard
import com.appevol.agentsterm.core.ui.R as CoreUiR
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageReplyRef
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.OutgoingDeliveryState
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.canChangeFolder
import com.appevol.agentsterm.data.isShell
import com.appevol.agentsterm.skills.MessageSkillsRow
import com.appevol.agentsterm.ui.ThinkingRobotIndicator
import com.appevol.agentsterm.ui.WorkingPulseDots
import com.appevol.agentsterm.ui.agentIcon
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.markdown.LocalMarkdownIconPainters
import com.appevol.agentsterm.ui.markdown.LocalMarkdownSearchHighlight
import com.appevol.agentsterm.ui.markdown.MarkdownStyle
import com.appevol.agentsterm.ui.markdown.VirtualizedCodeBlockChunk
import com.appevol.agentsterm.ui.markdown.VirtualizedCodeBlockHeader
import com.appevol.agentsterm.ui.markdown.VirtualizedMarkdownBlock
import com.appevol.agentsterm.ui.markdown.VirtualizedMarkdownListItem
import com.appevol.agentsterm.ui.markdown.VirtualizedMarkdownTableRow
import com.appevol.agentsterm.ui.markdown.applyPlainTextSearchHighlight
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.MonoFontFamily
import com.appevol.agentsterm.ui.theme.themedCorner
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow

@Composable
internal fun ScrollToBottomFab(
    autoScroll: ChatAutoScrollState,
    modifier: Modifier = Modifier,
) {
    if (autoScroll.showScrollToBottom) {
        Surface(
            onClick = autoScroll::scrollToBottom,
            shape = CircleShape,
            color = AppTheme.surfaces.floatingContainer.copy(alpha = 0.88f),
            contentColor = MaterialTheme.colorScheme.onSurface,
            border =
                BorderStroke(
                    width = 1.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f),
                ),
            shadowElevation = 2.dp,
            modifier = modifier.size(38.dp).testTag("scroll_to_bottom_fab"),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = AppIcons.ArrowDownward,
                    contentDescription = stringResource(CoreUiR.string.scroll_to_bottom),
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EmptyChatState(
    tab: TabRecord,
    agentLabel: String,
    onPickPrompt: (String) -> Unit,
    onChangeFolder: (() -> Unit)? = null,
) {
    val suggestions =
        remember(tab.agent) {
            if (tab.agent.isShell) {
                listOf("git status", "ls -la", "git log -n 5 --oneline")
            } else {
                listOf(
                    "Summarize git status and recent commits",
                    "Explain the architecture of this repo",
                    "Run the test suite and report any issues",
                )
            }
        }

    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.75f),
            modifier = Modifier.size(60.dp),
        ) {
            Icon(
                imageVector = agentIcon(tab.agent),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(16.dp).testTag("empty_chat_agent_icon"),
            )
        }
        Spacer(Modifier.height(14.dp))
        Text(
            text = agentLabel,
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(8.dp))
        if (tab.canChangeFolder && onChangeFolder != null) {
            val changeFolderLabel = stringResource(R.string.action_change_folder)
            Surface(
                onClick = onChangeFolder,
                shape = themedCorner(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier =
                    Modifier.heightIn(min = 48.dp)
                        .semantics { contentDescription = "$changeFolderLabel: ${tab.cwd}" }
                        .testTag("empty_chat_change_folder"),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = AppIcons.Folder,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = tab.cwd,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = MonoFontFamily,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Icon(
                        imageVector = Icons.Rounded.Edit,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(15.dp),
                    )
                }
            }
        } else {
            Text(
                text = tab.cwd,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = MonoFontFamily,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(22.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (prompt in suggestions) {
                AssistChip(
                    onClick = { onPickPrompt(prompt) },
                    label = {
                        Text(
                            text = prompt,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily =
                                if (tab.agent.isShell) MonoFontFamily
                                else MaterialTheme.typography.bodySmall.fontFamily,
                        )
                    },
                )
            }
        }
    }
}

@Composable
private fun UserMessageBubble(
    item: ChatFeedItem.UserMessage,
    agentLabel: String,
    onRetryPending: (String) -> Unit,
    onDismissPending: (String) -> Unit,
    onSelectMessage: ((ChatMessage) -> Unit)? = null,
    onJumpToMessage: ((String) -> Unit)? = null,
) {
    val message = item.message
    val isSending = item.deliveryState == OutgoingDeliveryState.SENDING
    val isFailed = item.deliveryState == OutgoingDeliveryState.FAILED
    val bubbleAlpha = if (isSending) 0.78f else 1f
    val bubbleBorder =
        if (isFailed) {
            BorderStroke(1.dp, AppTheme.colors.danger.copy(alpha = 0.7f))
        } else {
            AppTheme.chat.userBubbleBorder
        }
    val hasTextBubble =
        message.text.isNotBlank() || message.attachments.isEmpty() || message.replyTo != null
    val timestampMs = resolveUserMessageTimestampMs(message)
    val timeFormatter = LocalMessageTimeFormatter.current ?: rememberMessageTimeFormatter()
    val formattedTime = remember(timestampMs, timeFormatter) { timeFormatter.format(timestampMs) }
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (message.skills.isNotEmpty()) {
            MessageSkillsRow(
                messageId = message.id,
                skills = message.skills,
                modifier = Modifier.widthIn(max = 320.dp),
            )
        }
        if (message.attachments.isNotEmpty()) {
            MessageAttachmentsRow(
                tabId = message.tabId,
                attachments = message.attachments,
                modifier = Modifier.widthIn(max = 320.dp),
            )
        }
        // A message can be images only, in which case there is no text bubble to draw unless it
        // carries a reply quote.
        if (hasTextBubble) {
            Surface(
                shape = themedCorner(20.dp, 20.dp, 6.dp, 20.dp),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = bubbleAlpha),
                border = bubbleBorder,
                modifier = Modifier.widthIn(max = 320.dp),
            ) {
                val reply = message.replyTo
                Column(
                    modifier =
                        Modifier.padding(
                            start = 15.dp,
                            end = 15.dp,
                            top = 10.dp,
                            bottom = if (formattedTime != null) 7.dp else 10.dp,
                        ),
                    verticalArrangement = Arrangement.spacedBy(if (reply != null) 6.dp else 3.dp),
                ) {
                    if (reply != null) {
                        UserMessageReplyQuote(
                            messageId = item.messageId,
                            replyTo = reply,
                            agentLabel = agentLabel,
                            bubbleAlpha = bubbleAlpha,
                            onJumpToMessage = onJumpToMessage,
                        )
                    }
                    if (message.text.isNotBlank() || reply == null) {
                        val searchHighlight = LocalMarkdownSearchHighlight.current
                        val textStyle = MaterialTheme.typography.bodyLarge.copy(lineHeight = 22.sp)
                        val textColor =
                            MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = bubbleAlpha)
                        if (searchHighlight != null) {
                            val activeSearchIdx = searchHighlight.activeMatchIndexFor("")
                            val highlighted =
                                remember(
                                    message.text,
                                    searchHighlight.matcher,
                                    activeSearchIdx,
                                    searchHighlight.matchBackground,
                                    searchHighlight.activeMatchBackground,
                                    searchHighlight.activeMatchContentColor,
                                ) {
                                    applyPlainTextSearchHighlight(
                                        text = message.text,
                                        highlight = searchHighlight,
                                        leafKey = "",
                                    )
                                }
                            Text(text = highlighted, style = textStyle, color = textColor)
                        } else {
                            Text(text = message.text, style = textStyle, color = textColor)
                        }
                    }
                    if (formattedTime != null) {
                        MessageTimestampText(
                            text = formattedTime,
                            messageId = item.messageId,
                            color =
                                MaterialTheme.colorScheme.onPrimaryContainer.copy(
                                    alpha = 0.72f * bubbleAlpha,
                                ),
                            modifier = Modifier.align(Alignment.End),
                        )
                    }
                }
            }
        }
        UserMessageFooterRow(
            item = item,
            isSending = isSending,
            isFailed = isFailed,
            timestampText = if (hasTextBubble) null else formattedTime,
            onRetryPending = onRetryPending,
            onDismissPending = onDismissPending,
            onSelectMessage = onSelectMessage,
        )
    }
}

@Composable
private fun UserMessageReplyQuote(
    messageId: String,
    replyTo: MessageReplyRef,
    agentLabel: String,
    bubbleAlpha: Float,
    onJumpToMessage: ((String) -> Unit)?,
) {
    val senderLabel =
        if (replyTo.role == MessageRole.USER) stringResource(R.string.reply_sender_you)
        else agentLabel
    val contentColor = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = bubbleAlpha)
    val quoteShape = themedCorner(12.dp)
    val jumpLabel = stringResource(R.string.reply_quote_jump_description)
    val clickMod =
        if (onJumpToMessage != null) {
            Modifier.clip(quoteShape).clickable(onClickLabel = jumpLabel) {
                onJumpToMessage(replyTo.messageId)
            }
        } else {
            Modifier
        }
    Surface(
        shape = quoteShape,
        color = contentColor.copy(alpha = 0.09f),
        modifier = clickMod.testTag("message_reply_quote_$messageId"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier =
                    Modifier.width(3.dp)
                        .height(28.dp)
                        .clip(themedCorner(2.dp))
                        .background(MaterialTheme.colorScheme.primary),
            )
            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = senderLabel,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (replyTo.preview.isNotBlank()) {
                    Text(
                        text = replyTo.preview,
                        style = MaterialTheme.typography.bodySmall,
                        color = contentColor.copy(alpha = 0.82f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun UserMessageFooterRow(
    item: ChatFeedItem.UserMessage,
    isSending: Boolean,
    isFailed: Boolean,
    timestampText: String?,
    onRetryPending: (String) -> Unit,
    onDismissPending: (String) -> Unit,
    onSelectMessage: ((ChatMessage) -> Unit)? = null,
) {
    val mutId = item.clientMutationId
    val hasCopy = item.message.text.isNotBlank()
    val hasStatus = isSending || isFailed
    val isPinned = item.message.pinned
    val hasExtra = isPinned || timestampText != null
    if (!hasCopy && !hasStatus && !hasExtra) return
    Row(
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (isPinned) {
            Icon(
                imageVector = AppIcons.PushPin,
                contentDescription = stringResource(R.string.pinned_indicator),
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(13.dp).testTag("message_pinned_badge_${item.messageId}"),
            )
        }
        if (isSending && mutId != null) {
            Text(
                text = stringResource(R.string.outgoing_sending),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("pending_message_sending_$mutId"),
            )
        } else if (isFailed && mutId != null) {
            Text(
                text =
                    item.errorMessage?.takeIf { it.isNotBlank() }
                        ?: stringResource(R.string.outgoing_failed),
                style = MaterialTheme.typography.labelSmall,
                color = AppTheme.colors.danger,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 200.dp).testTag("pending_message_failed_$mutId"),
            )
            if (item.isRetryable) {
                Text(
                    text = stringResource(CoreUiR.string.action_retry),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier =
                        Modifier.clickable { onRetryPending(mutId) }
                            .padding(horizontal = 4.dp, vertical = 2.dp)
                            .testTag("retry_pending_$mutId"),
                )
            }
            Text(
                text = stringResource(R.string.action_dismiss),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier =
                    Modifier.clickable { onDismissPending(mutId) }
                        .padding(horizontal = 4.dp, vertical = 2.dp)
                        .testTag("dismiss_pending_$mutId"),
            )
        }
        if (hasCopy) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (onSelectMessage != null) {
                    MessageSelectTextButton(
                        messageId = item.messageId,
                        contentDescription = stringResource(R.string.action_select_text),
                        onClick = { onSelectMessage(item.message) },
                    )
                }
                MessageCopyButton(item.message.text, stringResource(R.string.action_copy_command))
            }
        }
        if (timestampText != null) {
            MessageTimestampText(
                text = timestampText,
                messageId = item.messageId,
            )
        }
    }
}

@Composable
internal fun ChatFeedItemContent(
    item: ChatFeedItem,
    markdownStyle: MarkdownStyle,
    actions: ChatWorkspaceActions,
    agentLabel: String = "Assistant",
    activeStatusDetailFlow: StateFlow<String?>? = null,
    onSelectMessage: ((ChatMessage) -> Unit)? = null,
    onSelectMessageById: ((String) -> Unit)? = null,
    onJumpToMessage: ((String) -> Unit)? = null,
) {
    when (item) {
        is ChatFeedItem.MarkdownBlock ->
            VirtualizedMarkdownBlock(
                block = item.block,
                isFirst = item.isFirstInSegment,
                style = markdownStyle,
                modifier = Modifier.fillMaxWidth(),
            )

        is ChatFeedItem.MarkdownListItem ->
            VirtualizedMarkdownListItem(
                item = item.item,
                ordered = item.ordered,
                number = item.number,
                maxNumber = item.maxNumber,
                tight = item.tight,
                style = markdownStyle,
                modifier = Modifier.fillMaxWidth(),
            )

        is ChatFeedItem.MarkdownTableRow ->
            VirtualizedMarkdownTableRow(
                spec = item.spec,
                style = markdownStyle,
            )

        is ChatFeedItem.CodeBlockHeader ->
            VirtualizedCodeBlockHeader(
                language = item.language,
                fullCode = item.fullCode,
            )

        is ChatFeedItem.CodeBlockChunk ->
            VirtualizedCodeBlockChunk(
                spec = item.spec,
            )

        is ChatFeedItem.UserMessage ->
            UserMessageBubble(
                item = item,
                agentLabel = agentLabel,
                onRetryPending = actions.onRetryPendingOutgoing,
                onDismissPending = actions.onDismissPendingOutgoing,
                onSelectMessage = onSelectMessage,
                onJumpToMessage = onJumpToMessage,
            )

        is ChatFeedItem.AssistantHeader ->
            AssistantMessageHeader(
                agent = item.agent,
                agentLabel = item.agentLabel,
                rate = item.rate,
                isStreaming = item.isStreaming,
                messageId = item.messageId,
                pinned = item.pinned,
            )

        is ChatFeedItem.AssistantThinking ->
            ThinkingAccordionCard(
                thinking = item.thinking,
                isStreaming = item.isStreaming,
            )

        is ChatFeedItem.ToolRun ->
            ToolCallRunCard(
                tabId = item.tabId,
                messageId = item.messageId,
                toolCalls = item.toolCalls,
                isLive = item.isLive,
                onLoadToolDetails = actions.onLoadToolDetails,
                modifier = Modifier.fillMaxWidth(),
            )

        is ChatFeedItem.StreamingActivity ->
            AssistantStreamingActivity(
                fallbackStatusDetail = item.statusDetail,
                activeStatusDetailFlow = activeStatusDetailFlow,
            )

        is ChatFeedItem.EmptyAssistantResponse ->
            Text(
                text = stringResource(R.string.assistant_empty_response),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

        is ChatFeedItem.BlockedPermissions ->
            BlockedPermissionCard(
                agent = item.agent,
                deniedActions = item.deniedActions,
                deniedUnderFullAccess = item.deniedUnderFullAccess,
                canRetryWithFullAccess = item.canRetryWithFullAccess,
                onRetryFullAccess = actions.onRetryFullAccess,
            )

        is ChatFeedItem.SignInRequired ->
            SignInRequiredCard(
                agentName = item.agentLabel,
                command = item.command,
                canAct = item.canAct,
                onSignIn = actions.onSignIn,
                onRetry = actions.onRetryLastPrompt,
            )

        is ChatFeedItem.AssistantError -> AssistantErrorBanner(error = item.error)

        is ChatFeedItem.AssistantInterrupted ->
            Text(
                text = stringResource(R.string.status_interrupted),
                style = MaterialTheme.typography.labelSmall,
                color = AppTheme.colors.warning,
            )

        is ChatFeedItem.AssistantFooter ->
            AssistantMessageFooter(
                messageId = item.messageId,
                text = item.text,
                usageSummary = item.usageSummary,
                exitCode = item.exitCode,
                timestampMs = item.timestampMs,
                onSelectMessageById = onSelectMessageById,
            )

        is ChatFeedItem.ArtifactCard ->
            HtmlArtifactCard(
                artifact = item.artifact,
                onOpen = { actions.onOpenArtifact(item.artifact) },
                onShare = { actions.onShareArtifact(item.artifact) },
            )
    }
}

@Composable
private fun AssistantMessageHeader(
    agent: AgentKind,
    agentLabel: String,
    rate: String?,
    isStreaming: Boolean,
    messageId: String = "",
    pinned: Boolean = false,
) {
    val agentPainter =
        LocalChatIconPainters.current?.agent ?: rememberVectorPainter(agentIcon(agent))
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
            modifier = Modifier.size(26.dp),
        ) {
            Icon(
                painter = agentPainter,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(5.dp).testTag("assistant_header_agent_icon"),
            )
        }
        Text(
            text = agentLabel,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (pinned) {
            Icon(
                imageVector = AppIcons.PushPin,
                contentDescription = stringResource(R.string.pinned_indicator),
                tint = MaterialTheme.colorScheme.primary,
                modifier =
                    Modifier.size(13.dp)
                        .then(
                            if (messageId.isNotBlank()) {
                                Modifier.testTag("message_pinned_badge_$messageId")
                            } else {
                                Modifier
                            },
                        ),
            )
        }
        if (isStreaming) {
            Surface(
                shape = themedCorner(10.dp),
                color = AppTheme.colors.info.copy(alpha = 0.14f),
                modifier = Modifier.testTag("streaming_working_badge"),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    WorkingPulseDots(
                        color = AppTheme.colors.info,
                        dotSize = 4.dp,
                    )
                    Text(
                        text = stringResource(R.string.status_working_badge),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = AppTheme.colors.info,
                    )
                }
            }
            if (rate != null) {
                Text(
                    text = rate,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun AssistantStreamingActivity(
    fallbackStatusDetail: String?,
    activeStatusDetailFlow: StateFlow<String?>? = null,
) {
    val statusDetail =
        if (activeStatusDetailFlow != null) {
            activeStatusDetailFlow.collectAsStateWithLifecycle().value
        } else {
            fallbackStatusDetail
        }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.padding(vertical = 2.dp).testTag("streaming_activity_indicator"),
    ) {
        ThinkingRobotIndicator(
            color = AppTheme.colors.info,
            modifier = Modifier.size(width = 34.dp, height = 20.dp),
        )
        Text(
            text =
                statusDetail?.takeIf { it.isNotBlank() }
                    ?: stringResource(R.string.status_working_fallback),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun AssistantErrorBanner(error: String) {
    Surface(
        shape = themedCorner(12.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                painter =
                    LocalChatIconPainters.current?.errorBannerOutline
                        ?: rememberVectorPainter(AppIcons.ErrorOutline),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.size(18.dp),
            )
            val searchHighlight = LocalMarkdownSearchHighlight.current
            if (searchHighlight != null) {
                val activeSearchIdx = searchHighlight.activeMatchIndexFor("")
                val highlighted =
                    remember(
                        error,
                        searchHighlight.matcher,
                        activeSearchIdx,
                        searchHighlight.matchBackground,
                        searchHighlight.activeMatchBackground,
                        searchHighlight.activeMatchContentColor,
                    ) {
                        applyPlainTextSearchHighlight(
                            text = error,
                            highlight = searchHighlight,
                            leafKey = "",
                        )
                    }
                Text(
                    text = highlighted,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            } else {
                Text(
                    text = error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }
    }
}

@Composable
private fun AssistantMessageFooter(
    messageId: String,
    text: String,
    usageSummary: String?,
    exitCode: Int? = null,
    timestampMs: Long = 0L,
    onSelectMessageById: ((String) -> Unit)? = null,
) {
    val timeFormatter = LocalMessageTimeFormatter.current ?: rememberMessageTimeFormatter()
    val formattedTime = remember(timestampMs, timeFormatter) { timeFormatter.format(timestampMs) }
    val hasActions = text.isNotBlank()
    val hasLeftMeta = exitCode != null || usageSummary != null
    if (!hasLeftMeta && !hasActions && formattedTime == null) return
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement =
            if (hasLeftMeta || hasActions) Arrangement.SpaceBetween else Arrangement.End,
    ) {
        if (hasLeftMeta) {
            Row(
                modifier = Modifier.weight(1f).padding(end = if (hasActions) 4.dp else 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (exitCode != null) {
                    ShellExitCodeBadge(
                        messageId = messageId,
                        exitCode = exitCode,
                    )
                }
                if (usageSummary != null) {
                    Text(
                        text = usageSummary,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = MonoFontFamily,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        } else if (hasActions) {
            Spacer(modifier = Modifier.weight(1f))
        }
        if (hasActions || formattedTime != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (hasActions) {
                    if (onSelectMessageById != null) {
                        MessageSelectTextButton(
                            messageId = messageId,
                            contentDescription = stringResource(R.string.action_select_text),
                            onClick = { onSelectMessageById(messageId) },
                        )
                    }
                    MessageCopyButton(text, stringResource(R.string.action_copy_message))
                }
                if (formattedTime != null) {
                    MessageTimestampText(
                        text = formattedTime,
                        messageId = messageId,
                        modifier = if (!hasActions) Modifier.padding(vertical = 2.dp) else Modifier,
                    )
                }
            }
        }
    }
}

@Composable
private fun MessageTimestampText(
    text: String,
    messageId: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Normal),
        color = color,
        maxLines = 1,
        softWrap = false,
        modifier = modifier.testTag("message_timestamp_$messageId"),
    )
}

@Composable
private fun MessageSelectTextButton(
    messageId: String,
    contentDescription: String,
    onClick: () -> Unit,
) {
    IconButton(
        onClick = onClick,
        modifier = Modifier.testTag("select_text_button_$messageId"),
    ) {
        val painter =
            LocalChatIconPainters.current?.selectAll ?: rememberVectorPainter(AppIcons.SelectAll)
        Icon(
            painter = painter,
            contentDescription = contentDescription,
            modifier = Modifier.size(16.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun MessageCopyButton(
    text: String,
    contentDescription: String,
) {
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }

    if (copied) {
        LaunchedEffect(Unit) {
            delay(1800)
            copied = false
        }
    }

    IconButton(
        onClick = {
            clipboard.setText(AnnotatedString(text))
            copied = true
        },
    ) {
        val iconPainters = LocalMarkdownIconPainters.current
        val painter =
            if (copied) {
                iconPainters?.check ?: rememberVectorPainter(Icons.Rounded.Check)
            } else {
                iconPainters?.contentCopy ?: rememberVectorPainter(AppIcons.ContentCopy)
            }
        Icon(
            painter = painter,
            contentDescription = contentDescription,
            modifier = Modifier.size(16.dp),
            tint =
                if (copied) AppTheme.colors.success else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ShellExitCodeBadge(
    messageId: String,
    exitCode: Int,
) {
    val isSuccess = exitCode == 0
    val tint = if (isSuccess) AppTheme.colors.success else MaterialTheme.colorScheme.error
    val containerColor =
        if (isSuccess) {
            AppTheme.colors.success.copy(alpha = 0.14f)
        } else {
            MaterialTheme.colorScheme.errorContainer
        }
    Surface(
        shape = themedCorner(8.dp),
        color = containerColor,
        border = BorderStroke(1.dp, tint.copy(alpha = 0.45f)),
        modifier =
            Modifier.semantics(mergeDescendants = true) {}.testTag("shell_exit_code_$messageId"),
    ) {
        Text(
            text = stringResource(R.string.shell_exit_code, exitCode),
            style = MaterialTheme.typography.labelSmall,
            fontFamily = MonoFontFamily,
            fontWeight = FontWeight.SemiBold,
            color = tint,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}
