package com.appevol.agentsterm.ui.chat

import android.content.ClipData
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.R
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageReplyRef
import com.appevol.agentsterm.data.PendingOutgoingMessage
import com.appevol.agentsterm.data.PinnedMessageSummary
import com.appevol.agentsterm.data.QueuedMessage
import com.appevol.agentsterm.data.TabHistoryUiState
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.appendDraftText
import com.appevol.agentsterm.data.copyableText
import com.appevol.agentsterm.data.isCommitted
import com.appevol.agentsterm.data.isShell
import com.appevol.agentsterm.data.toReplyRef
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.themedCorner
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val MAX_JUMP_OLDER_PAGES = 10
private const val JUMP_HIGHLIGHT_DURATION_MS = 1_400L

@Immutable
internal data class ChatForwardTarget(
    val text: String,
    val messageCount: Int,
)

@Immutable
internal data class MessageActionOverlayCallbacks(
    val onReply: (ChatMessage) -> Unit = {},
    val onEdit: ((ChatMessage) -> Unit)? = null,
    val onForward: (ChatMessage) -> Unit = {},
    val onCopy: (ChatMessage) -> Unit = {},
    val onSelectText: (ChatMessage) -> Unit = {},
    val onEnterMultiSelect: (ChatMessage) -> Unit = {},
    val onInfo: (ChatMessage) -> Unit = {},
    val onTogglePin: (ChatMessage) -> Unit = {},
    val onDismiss: () -> Unit = {},
)

@Stable
internal class ChatMessageUiState {
    var actionOverlayMessage by mutableStateOf<ChatMessage?>(null)
    var editingMessage by mutableStateOf<ChatMessage?>(null)
    var editingQueuedMessage by mutableStateOf<QueuedMessage?>(null)
    var infoSheetMessage by mutableStateOf<ChatMessage?>(null)
    var forwardTarget by mutableStateOf<ChatForwardTarget?>(null)
    var showPinnedSheet by mutableStateOf(false)
    var selectedMessageIds by mutableStateOf<Set<String>>(emptySet())
    var activePinnedBannerIndex by mutableIntStateOf(0)
    var pendingJumpMessageId by mutableStateOf<String?>(null)
    var jumpPagesRequested by mutableIntStateOf(0)
    var highlightedMessageId by mutableStateOf<String?>(null)
    var highlightNonce by mutableIntStateOf(0)
    var localReplyTarget by mutableStateOf<MessageReplyRef?>(null)

    val isMultiSelectActive: Boolean
        get() = selectedMessageIds.isNotEmpty()

    fun toggleSelection(messageId: String) {
        selectedMessageIds =
            if (messageId in selectedMessageIds) selectedMessageIds - messageId
            else selectedMessageIds + messageId
    }

    fun requestJump(messageId: String) {
        if (messageId.isBlank()) return
        pendingJumpMessageId = messageId
        jumpPagesRequested = 0
    }
}

@Composable
internal fun rememberChatMessageUiState(tabId: String): ChatMessageUiState =
    remember(tabId) { ChatMessageUiState() }

internal fun resolveLiveChatMessage(
    seed: ChatMessage,
    messages: List<ChatMessage>,
): ChatMessage {
    messages
        .lastOrNull { it.id == seed.id }
        ?.let {
            return it
        }
    val mutId = seed.clientMutationId?.takeIf { it.isNotBlank() }
    if (mutId != null) {
        messages
            .lastOrNull { it.clientMutationId == mutId || mutId in it.mergedClientMutationIds }
            ?.let {
                return it
            }
    }
    return seed
}

private fun ChatMessage.isSelectableMessage(): Boolean = isCommitted || copyableText().isNotBlank()

private fun MutableSet<String>.recordMutationIds(msg: ChatMessage) {
    msg.clientMutationId?.takeIf { it.isNotBlank() }?.let(::add)
    for (merged in msg.mergedClientMutationIds) {
        if (merged.isNotBlank()) add(merged)
    }
}

internal fun collectSelectableMessages(
    messages: List<ChatMessage>,
    pendingFeedMessages: List<PendingOutgoingMessage>,
): List<ChatMessage> {
    if (pendingFeedMessages.isEmpty()) {
        return messages.filter { it.isSelectableMessage() }
    }
    val seenIds = HashSet<String>(messages.size)
    val seenMutIds = HashSet<String>()
    val out = ArrayList<ChatMessage>(messages.size + pendingFeedMessages.size)
    for (msg in messages) {
        seenIds.add(msg.id)
        seenMutIds.recordMutationIds(msg)
        if (msg.isSelectableMessage()) {
            out.add(msg)
        }
    }
    for (pending in pendingFeedMessages) {
        val alreadySeen =
            pending.clientMutationId in seenMutIds ||
                (pending.serverMessageId != null && pending.serverMessageId in seenIds)
        if (alreadySeen) continue
        val optimistic = pending.toOptimisticChatMessage()
        if (optimistic.copyableText().isNotBlank()) {
            out.add(optimistic)
        }
    }
    return out
}

internal fun findFeedJumpIndex(feedItems: List<ChatFeedItem>, messageId: String): Int =
    feedItems.indexOfFirst {
        it.actionMessageId == messageId
    }

@Composable
internal fun ChatMessageJumpEffects(
    tabId: String,
    uiState: ChatMessageUiState,
    feedItems: List<ChatFeedItem>,
    headerItemCount: Int,
    historyState: TabHistoryUiState,
    listState: LazyListState,
    autoScroll: ChatAutoScrollState,
    onLoadOlderMessages: () -> Unit,
    onShowMessage: (String) -> Unit,
) {
    val notFoundMessage = stringResource(R.string.snackbar_message_not_loaded)
    val jumpScrollScope = rememberCoroutineScope()
    var activeJumpScrollJob by remember(tabId) { mutableStateOf<Job?>(null) }

    val activeJumpTarget = uiState.pendingJumpMessageId
    if (activeJumpTarget != null) {
        LaunchedEffect(
            tabId,
            activeJumpTarget,
            feedItems,
            historyState.hasMoreBefore,
            historyState.isLoadingOlder,
            historyState.olderPageError,
        ) {
            val feedIdx = findFeedJumpIndex(feedItems, activeJumpTarget)
            if (feedIdx >= 0) {
                uiState.pendingJumpMessageId = null
                uiState.jumpPagesRequested = 0
                uiState.highlightedMessageId = activeJumpTarget
                uiState.highlightNonce++
                val scrollTargetIndex = headerItemCount + feedIdx
                activeJumpScrollJob?.cancel()
                activeJumpScrollJob = jumpScrollScope.launch {
                    autoScroll.autoScrollPinned = false
                    autoScroll.isProgrammaticScroll = true
                    try {
                        listState.animateScrollToItem(scrollTargetIndex)
                    } finally {
                        autoScroll.isProgrammaticScroll = false
                    }
                }
            } else if (historyState.olderPageError != null) {
                uiState.pendingJumpMessageId = null
                uiState.jumpPagesRequested = 0
                onShowMessage(notFoundMessage)
            } else if (
                historyState.hasMoreBefore && uiState.jumpPagesRequested < MAX_JUMP_OLDER_PAGES
            ) {
                if (!historyState.isLoadingOlder) {
                    uiState.jumpPagesRequested++
                    onLoadOlderMessages()
                }
            } else {
                if (uiState.jumpPagesRequested > 0) {
                    // Wait briefly in case the final page finished updating historyState a frame
                    // before ChatFeedStore emits the matching feedItems snapshot.
                    delay(250L)
                }
                uiState.pendingJumpMessageId = null
                uiState.jumpPagesRequested = 0
                onShowMessage(notFoundMessage)
            }
        }
    }

    val activeHighlight = uiState.highlightedMessageId
    if (activeHighlight != null) {
        LaunchedEffect(activeHighlight, uiState.highlightNonce) {
            delay(JUMP_HIGHLIGHT_DURATION_MS)
            uiState.highlightedMessageId = null
        }
    }
}

@Composable
internal fun ChatFeedDecoratedItem(
    item: ChatFeedItem,
    isMultiSelectActive: Boolean,
    isSelected: Boolean,
    isHighlighted: Boolean,
    onToggleSelection: (String) -> Unit,
    content: @Composable () -> Unit,
) {
    val actionId = item.actionMessageId
    val showCheckbox =
        isMultiSelectActive &&
            actionId != null &&
            (item is ChatFeedItem.UserMessage || item is ChatFeedItem.AssistantHeader)
    val rowShape = themedCorner(12.dp)
    val bgModifier =
        when {
            isSelected ->
                Modifier.clip(rowShape)
                    .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.28f))
            isHighlighted ->
                Modifier.clip(rowShape)
                    .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.24f))
                    .then(
                        if (actionId != null) Modifier.testTag("message_jump_highlight_$actionId")
                        else Modifier,
                    )
            else -> Modifier
        }
    val clickModifier =
        if (isMultiSelectActive && actionId != null) {
            Modifier.clickable { onToggleSelection(actionId) }
        } else {
            Modifier
        }

    Row(
        modifier =
            Modifier.fillMaxWidth()
                .then(bgModifier)
                .then(clickModifier)
                .then(
                    if (isSelected || isHighlighted)
                        Modifier.padding(horizontal = 6.dp, vertical = 4.dp)
                    else Modifier,
                ),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (showCheckbox) {
            Icon(
                imageVector =
                    if (isSelected) Icons.Rounded.CheckCircle else AppIcons.CheckCircleOutline,
                contentDescription =
                    stringResource(
                        if (isSelected) R.string.multi_select_item_selected
                        else R.string.multi_select_item_unselected,
                    ),
                tint =
                    if (isSelected) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier =
                    Modifier.padding(top = 4.dp)
                        .size(20.dp)
                        .testTag("message_select_checkbox_$actionId"),
            )
        }
        Box(modifier = Modifier.weight(1f)) { content() }
    }
}

@Immutable
internal data class ChatModalsContext(
    val tab: TabRecord,
    val agentLabel: String,
    val isConnected: Boolean,
    val messages: List<ChatMessage>,
    val pinnedMessages: List<PinnedMessageSummary>,
    val forwardableTabs: List<TabRecord>,
)

@Composable
internal fun ChatMessageModalsHost(
    contextData: ChatModalsContext,
    draft: TextFieldState,
    uiState: ChatMessageUiState,
    actions: ChatWorkspaceActions,
    onOpenSelectionForMessage: (ChatMessage) -> Unit,
) {
    val tab = contextData.tab
    val agentLabel = contextData.agentLabel
    val isConnected = contextData.isConnected
    val messages = contextData.messages
    val pinnedMessages = contextData.pinnedMessages
    val forwardableTabs = contextData.forwardableTabs
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()

    val copySingleMessage: (ChatMessage) -> Unit = { message ->
        val body = message.copyableText()
        if (body.isNotBlank()) {
            val label = resources.getString(R.string.message_action_copy)
            scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(label, body))) }
            actions.onShowMessage(resources.getString(R.string.snackbar_message_copied))
        }
    }

    val unpinBySummary: (PinnedMessageSummary) -> Unit = { summary ->
        val targetMsg =
            messages.lastOrNull { it.id == summary.id }
                ?: ChatMessage(
                    id = summary.id,
                    tabId = tab.id,
                    role = summary.role,
                    pinned = true,
                    pinnedAt = summary.pinnedAt,
                )
        actions.onTogglePinMessage?.invoke(targetMsg, false)
    }

    uiState.actionOverlayMessage?.let { seed ->
        val liveMessage = resolveLiveChatMessage(seed, messages)
        ChatMessageActionOverlay(
            message = liveMessage,
            agent = tab.agent,
            agentLabel = agentLabel,
            isShellTab = tab.agent.isShell,
            callbacks =
                MessageActionOverlayCallbacks(
                    onReply = { msg ->
                        uiState.actionOverlayMessage = null
                        val replyRef = msg.toReplyRef()
                        if (actions.onSetReplyTarget != null) {
                            actions.onSetReplyTarget.invoke(replyRef)
                        } else {
                            uiState.localReplyTarget = replyRef
                        }
                    },
                    onEdit =
                        actions.onEditMessage?.let {
                            { msg ->
                                uiState.actionOverlayMessage = null
                                actions.onPrepareEditMessage?.invoke(msg)
                                uiState.editingMessage = msg
                            }
                        },
                    onForward = { msg ->
                        uiState.actionOverlayMessage = null
                        val text = msg.copyableText()
                        if (text.isNotBlank()) {
                            uiState.forwardTarget = ChatForwardTarget(text = text, messageCount = 1)
                        }
                    },
                    onCopy = { msg ->
                        uiState.actionOverlayMessage = null
                        copySingleMessage(msg)
                    },
                    onSelectText = { msg ->
                        uiState.actionOverlayMessage = null
                        onOpenSelectionForMessage(msg)
                    },
                    onEnterMultiSelect = { msg ->
                        uiState.actionOverlayMessage = null
                        uiState.selectedMessageIds = setOf(msg.id)
                    },
                    onInfo = { msg ->
                        uiState.actionOverlayMessage = null
                        uiState.infoSheetMessage = msg
                    },
                    onTogglePin = { msg ->
                        uiState.actionOverlayMessage = null
                        actions.onTogglePinMessage?.invoke(msg, !msg.pinned)
                    },
                    onDismiss = { uiState.actionOverlayMessage = null },
                ),
        )
    }

    uiState.editingMessage?.let { target ->
        val onEditSubmit = actions.onEditMessage
        if (onEditSubmit != null) {
            EditMessageOverlay(
                message = target,
                agentLabel = agentLabel,
                isConnected = isConnected,
                attachments = actions.editAttachments,
                onSubmit = { editedText, replyToMessageId ->
                    onEditSubmit(target, editedText, replyToMessageId)
                },
                onDismiss = {
                    actions.onCancelEditMessage?.invoke()
                    uiState.editingMessage = null
                },
            )
        }
    }

    uiState.editingQueuedMessage?.let { target ->
        val onEditQueuedSubmit = actions.onEditQueuedMessage
        if (onEditQueuedSubmit != null) {
            val isStillQueued = tab.queuedMessages.any { it.id == target.id }
            EditQueuedMessageOverlay(
                queuedMessage = target,
                isStillQueued = isStillQueued,
                agent = tab.agent,
                agentLabel = agentLabel,
                isConnected = isConnected,
                attachments = actions.editAttachments,
                onSubmit = { editedText, replyToMessageId ->
                    onEditQueuedSubmit(target, editedText, replyToMessageId)
                },
                onDismiss = {
                    actions.onCancelEditMessage?.invoke()
                    uiState.editingQueuedMessage = null
                },
            )
        }
    }

    uiState.infoSheetMessage?.let { seed ->
        val liveMessage = resolveLiveChatMessage(seed, messages)
        ChatMessageInfoSheet(
            message = liveMessage,
            agentLabel = agentLabel,
            onDismiss = { uiState.infoSheetMessage = null },
            onShowMessage = actions.onShowMessage,
        )
    }

    uiState.forwardTarget?.let { target ->
        ChatForwardSheet(
            target = target,
            currentTabId = tab.id,
            tabs = forwardableTabs,
            onForwardToTab = { destination ->
                uiState.forwardTarget = null
                uiState.selectedMessageIds = emptySet()
                if (actions.onForwardToTab != null) {
                    actions.onForwardToTab.invoke(destination.id, target.text)
                } else if (destination.id == tab.id) {
                    draft.setTextAndPlaceCursorAtEnd(
                        appendDraftText(draft.text.toString(), target.text),
                    )
                }
            },
            onShareViaAndroid = {
                uiState.forwardTarget = null
                uiState.selectedMessageIds = emptySet()
                if (actions.onShareText != null) {
                    actions.onShareText.invoke(target.text)
                } else {
                    val chooserTitle = resources.getString(R.string.forward_share_chooser_title)
                    if (!sharePlainTextViaAndroid(context, target.text, chooserTitle)) {
                        actions.onShowMessage(
                            resources.getString(R.string.snackbar_share_unavailable),
                        )
                    }
                }
            },
            onDismiss = { uiState.forwardTarget = null },
        )
    }

    if (uiState.showPinnedSheet && pinnedMessages.isNotEmpty()) {
        ChatPinnedMessagesSheet(
            pinnedMessages = pinnedMessages,
            agentLabel = agentLabel,
            onJumpToMessage = { summary ->
                uiState.showPinnedSheet = false
                uiState.requestJump(summary.id)
            },
            onUnpin = { summary ->
                unpinBySummary(summary)
                if (pinnedMessages.size <= 1) {
                    uiState.showPinnedSheet = false
                }
            },
            onDismiss = { uiState.showPinnedSheet = false },
        )
    }
}
