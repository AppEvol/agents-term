package com.appevol.agentsterm.ui.chat

import android.content.ClipData
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.appevol.agentsterm.R
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.MessageReplyRef
import com.appevol.agentsterm.data.OutgoingTarget
import com.appevol.agentsterm.data.PendingOutgoingMessage
import com.appevol.agentsterm.data.PinnedMessageSummary
import com.appevol.agentsterm.data.QueuedMessage
import com.appevol.agentsterm.data.TabHistoryUiState
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.ToolCallStatus
import com.appevol.agentsterm.data.agentLabel
import com.appevol.agentsterm.data.derivePinnedMessages
import com.appevol.agentsterm.data.folderName
import com.appevol.agentsterm.data.formatMessagesForForward
import com.appevol.agentsterm.data.hasServerHistory
import com.appevol.agentsterm.data.isPtyShell
import com.appevol.agentsterm.data.isShell
import com.appevol.agentsterm.skills.ComposerSkills
import com.appevol.agentsterm.sync.ToolCallDetailKey
import com.appevol.agentsterm.sync.ToolCallDetailState
import com.appevol.agentsterm.ui.agentIcon
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.markdown.AttachMarkdownLinkHandler
import com.appevol.agentsterm.ui.markdown.CompiledTextSearch
import com.appevol.agentsterm.ui.markdown.LocalMarkdownIconPainters
import com.appevol.agentsterm.ui.markdown.LocalMarkdownInlineImageLoader
import com.appevol.agentsterm.ui.markdown.LocalMarkdownParseDispatcher
import com.appevol.agentsterm.ui.markdown.LocalMarkdownRenderCache
import com.appevol.agentsterm.ui.markdown.LocalMarkdownSearchHighlight
import com.appevol.agentsterm.ui.markdown.LocalMarkdownSyncParseThreshold
import com.appevol.agentsterm.ui.markdown.LocalMarkdownTextMeasurer
import com.appevol.agentsterm.ui.markdown.MarkdownRenderCache
import com.appevol.agentsterm.ui.markdown.MarkdownSearchHighlight
import com.appevol.agentsterm.ui.markdown.rememberMarkdownIconPainters
import com.appevol.agentsterm.ui.markdown.rememberMarkdownStyle
import com.appevol.agentsterm.ui.reconnect.LocalMediaReconnectNonce
import com.appevol.agentsterm.ui.reconnect.rememberMediaReconnectNonce
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.verticalFadingEdges
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

private const val CHAT_BOTTOM_SENTINEL_KEY = "__chat_bottom_sentinel__"

/** Shared 15.dp vector [Painter]s for tool call status icons in chat cards. */
@Immutable
internal class ToolStatusIconPainters(
    val checkCircle: Painter,
    val errorOutline: Painter,
    val shield: Painter,
    val build: Painter,
    val stop: Painter,
)

/**
 * Shared pre-remembered vector [Painter]s for chat `LazyColumn` chrome so scroll recycling reuses
 * one offscreen vector bitmap per icon size instead of calling `rememberVectorPainter` per item.
 */
@Immutable
internal class ChatIconPainters(
    val agent: Painter,
    val psychology: Painter,
    val expandMore18: Painter,
    val expandLess18: Painter,
    val expandMore16: Painter,
    val expandLess16: Painter,
    val toolStatus: ToolStatusIconPainters,
    val errorBannerOutline: Painter,
    val permissionShield: Painter,
    val selectAll: Painter? = null,
)

/**
 * Workspace-scoped [ChatIconPainters] provided by [ChatWorkspace]. Callers fall back to
 * `rememberVectorPainter` when `null` so standalone previews and tests render identically.
 *
 * Uses [compositionLocalOf] so switching between tabs of different agents only invalidates nodes
 * that actually read `LocalChatIconPainters.current` rather than the entire chat feed subtree.
 */
internal val LocalChatIconPainters = compositionLocalOf<ChatIconPainters?> { null }

private enum class AgentIconSlot {
    AGY,
    CLAUDE,
    CODEX,
    SHELL,
    OTHER,
}

private fun agentIconSlot(agent: AgentKind): AgentIconSlot =
    when (agent) {
        AgentKind.Agy -> AgentIconSlot.AGY
        AgentKind.Claude -> AgentIconSlot.CLAUDE
        AgentKind.Codex -> AgentIconSlot.CODEX
        AgentKind.Shell -> AgentIconSlot.SHELL
        is AgentKind.Other -> AgentIconSlot.OTHER
    }

private const val AGENT_ICON_CACHE_CAPACITY = 6

@Composable
internal fun rememberChatIconPainters(agent: AgentKind): ChatIconPainters {
    val activeSlot = agentIconSlot(agent)
    val seenSlots = remember { mutableListOf<Pair<AgentIconSlot, AgentKind>>() }
    if (seenSlots.none { it.first == activeSlot }) {
        seenSlots.add(activeSlot to agent)
    }
    var agentPainter: Painter? = null
    for (i in seenSlots.indices) {
        val (slot, slotAgent) = seenSlots[i]
        val painter = key(slot) { rememberVectorPainter(agentIcon(slotAgent)) }
        if (slot == activeSlot) {
            agentPainter = painter
        }
    }
    val resolvedAgentPainter = requireNotNull(agentPainter)
    val psychology = rememberVectorPainter(AppIcons.Psychology)
    val expandMore18 = rememberVectorPainter(AppIcons.ExpandMore)
    val expandLess18 = rememberVectorPainter(AppIcons.ExpandLess)
    val expandMore16 = rememberVectorPainter(AppIcons.ExpandMore)
    val expandLess16 = rememberVectorPainter(AppIcons.ExpandLess)
    val checkCircle = rememberVectorPainter(Icons.Rounded.CheckCircle)
    val statusErrorOutline = rememberVectorPainter(AppIcons.ErrorOutline)
    val statusShield = rememberVectorPainter(AppIcons.Shield)
    val statusBuild = rememberVectorPainter(Icons.Rounded.Build)
    val statusStop = rememberVectorPainter(AppIcons.Stop)
    val errorBannerOutline = rememberVectorPainter(AppIcons.ErrorOutline)
    val permissionShield = rememberVectorPainter(AppIcons.Shield)
    val selectAll = rememberVectorPainter(AppIcons.SelectAll)
    val toolStatus =
        remember(checkCircle, statusErrorOutline, statusShield, statusBuild, statusStop) {
            ToolStatusIconPainters(
                checkCircle = checkCircle,
                errorOutline = statusErrorOutline,
                shield = statusShield,
                build = statusBuild,
                stop = statusStop,
            )
        }
    val paintersByAgent =
        remember(
            psychology,
            expandMore18,
            expandLess18,
            expandMore16,
            expandLess16,
            toolStatus,
            errorBannerOutline,
            permissionShield,
            selectAll,
        ) {
            HashMap<Painter, ChatIconPainters>(AGENT_ICON_CACHE_CAPACITY)
        }
    return paintersByAgent.getOrPut(resolvedAgentPainter) {
        ChatIconPainters(
            agent = resolvedAgentPainter,
            psychology = psychology,
            expandMore18 = expandMore18,
            expandLess18 = expandLess18,
            expandMore16 = expandMore16,
            expandLess16 = expandLess16,
            toolStatus = toolStatus,
            errorBannerOutline = errorBannerOutline,
            permissionShield = permissionShield,
            selectAll = selectAll,
        )
    }
}

private class SelectionSheetStateHolder {
    var targetState: MutableState<ChatMessageSelectionTarget?>? = null
}

@Immutable
data class ChatSearchControl(
    val isOpen: Boolean = false,
    val focusNonce: Int = 0,
    val onDismiss: () -> Unit = {},
)

@Immutable
data class ChatWorkspaceActions(
    val onSendMessage: (String) -> Unit = {},
    val onSendStdin: ((data: String?, eof: Boolean) -> Unit)? = null,
    val onInterrupt: () -> Unit = {},
    val onForceInterrupt: ((String?) -> Unit)? = null,
    val onRemoveQueuedMessage: (String) -> Unit = {},
    val onRetryPendingOutgoing: (String) -> Unit = {},
    val onDismissPendingOutgoing: (String) -> Unit = {},
    val onRetryFullAccess: () -> Unit = {},
    val onSignIn: () -> Unit = {},
    val onRetryLastPrompt: () -> Unit = {},
    val onOpenArtifact: (HtmlArtifact) -> Unit = {},
    val onShareArtifact: (HtmlArtifact) -> Unit = {},
    val onRetryHistory: () -> Unit = {},
    val onLoadOlderMessages: () -> Unit = {},
    val onSetReplyTarget: ((MessageReplyRef) -> Unit)? = null,
    val onClearReplyTarget: (() -> Unit)? = null,
    val onTogglePinMessage: ((ChatMessage, Boolean) -> Unit)? = null,
    val onPrepareEditMessage: ((ChatMessage) -> Unit)? = null,
    val onPrepareEditQueuedMessage: ((QueuedMessage) -> Unit)? = null,
    val onCancelEditMessage: (() -> Unit)? = null,
    val onEditMessage:
        (suspend (message: ChatMessage, editedText: String, replyToMessageId: String?) -> Result<
                Unit,
            >)? =
        null,
    val onEditQueuedMessage:
        (suspend (
            queuedMessage: QueuedMessage,
            editedText: String,
            replyToMessageId: String?,
        ) -> Result<Unit>)? =
        null,
    val editAttachments: ComposerAttachments? = null,
    val onForwardToTab: ((tabId: String, text: String) -> Unit)? = null,
    val onShareText: ((String) -> Unit)? = null,
    val onShowMessage: (String) -> Unit = {},
    val onLoadToolDetails:
        ((
            messageId: String,
            toolCallId: String,
            expectedStatus: ToolCallStatus?,
            force: Boolean,
        ) -> Unit)? =
        null,
    val onChangeFolder: (() -> Unit)? = null,
)

/**
 * Standalone entry point for previews, Robolectric UI tests, and callers without a ViewModel-backed
 * [ChatFeedStore]. Creates a local [ChatTabFeedPipeline] and [MarkdownRenderCache] scoped to this
 * composable and drives updates outside composition via [LaunchedEffect].
 */
@Composable
fun ChatWorkspace(
    tab: TabRecord,
    messages: List<ChatMessage>,
    isLoading: Boolean,
    isConnected: Boolean,
    modifier: Modifier = Modifier,
    agentLabel: String = tab.agentLabel(emptyList()),
    actions: ChatWorkspaceActions = ChatWorkspaceActions(),
    pendingOutgoing: List<PendingOutgoingMessage> = emptyList(),
    artifacts: List<HtmlArtifact> = emptyList(),
    activeStatusDetailFlow: StateFlow<String?>? = null,
    historyState: TabHistoryUiState = TabHistoryUiState(isLoading = isLoading),
    toolCallDetailsFlow: StateFlow<Map<ToolCallDetailKey, ToolCallDetailState>>? = null,
    attachments: ComposerAttachments? = null,
    skills: ComposerSkills? = null,
    draft: TextFieldState =
        rememberSaveable(tab.id, saver = tabScopedTextFieldStateSaver(tab.id)) {
            TextFieldState()
        },
    throughput: Map<String, String> = emptyMap(),
    keyboard: ComposerKeyboard = ComposerKeyboard.forAgent(tab.agent),
    pinnedMessages: List<PinnedMessageSummary> =
        remember(messages) { derivePinnedMessages(messages) },
    replyTarget: MessageReplyRef? = null,
    forwardableTabs: List<TabRecord> =
        remember(tab) { if (tab.isPtyShell) emptyList() else listOf(tab) },
    searchControl: ChatSearchControl = ChatSearchControl(),
    scrollToTopNonce: Int = 0,
) {
    val standaloneFeed =
        rememberStandaloneChatFeed(
            tab = tab,
            messages = messages,
            pendingOutgoing = pendingOutgoing,
            artifacts = artifacts,
            throughput = throughput,
            agentLabel = agentLabel,
            useLiveStatusDetailFlow = activeStatusDetailFlow != null,
        )
    ChatWorkspaceContent(
        tab = tab,
        feedSnapshot = standaloneFeed.snapshot,
        renderCache = requireNotNull(standaloneFeed.renderCache),
        isLoading = isLoading,
        isConnected = isConnected,
        modifier = modifier,
        agentLabel = agentLabel,
        actions = actions,
        activeStatusDetailFlow = activeStatusDetailFlow,
        historyState = historyState,
        toolCallDetailsFlow = toolCallDetailsFlow,
        attachments = attachments,
        skills = skills,
        draft = draft,
        keyboard = keyboard,
        selectionBlocksLookup = standaloneFeed.selectionBlocksLookup,
        pinnedMessages = pinnedMessages,
        replyTarget = replyTarget,
        forwardableTabs = forwardableTabs,
        searchControl = searchControl,
        scrollToTopNonce = scrollToTopNonce,
    )
}

private fun tabScopedLazyListStateSaver(tabId: String) =
    listSaver<LazyListState, Any>(
        save = { state ->
            listOf(tabId, state.firstVisibleItemIndex, state.firstVisibleItemScrollOffset)
        },
        restore = { saved ->
            if (saved.getOrNull(0) == tabId) {
                val index = ((saved.getOrNull(1) as? Int) ?: 0).coerceAtLeast(0)
                val offset = ((saved.getOrNull(2) as? Int) ?: 0).coerceAtLeast(0)
                LazyListState(firstVisibleItemIndex = index, firstVisibleItemScrollOffset = offset)
            } else {
                LazyListState()
            }
        },
    )

private fun tabScopedTextFieldStateSaver(tabId: String) =
    listSaver<TextFieldState, Any>(
        save = { state ->
            listOf(tabId, state.text.toString(), state.selection.start, state.selection.end)
        },
        restore = { saved ->
            if (saved.getOrNull(0) == tabId) {
                val text = (saved.getOrNull(1) as? String).orEmpty()
                val start = ((saved.getOrNull(2) as? Int) ?: 0).coerceIn(0, text.length)
                val end = ((saved.getOrNull(3) as? Int) ?: 0).coerceIn(0, text.length)
                TextFieldState(initialText = text, initialSelection = TextRange(start, end))
            } else {
                TextFieldState()
            }
        },
    )

@Composable
private fun rememberStandaloneChatFeed(
    tab: TabRecord,
    messages: List<ChatMessage>,
    pendingOutgoing: List<PendingOutgoingMessage>,
    artifacts: List<HtmlArtifact>,
    throughput: Map<String, String>,
    agentLabel: String,
    useLiveStatusDetailFlow: Boolean,
): ActiveChatFeedState {
    val scope = rememberCoroutineScope()
    val parseDispatcher = LocalMarkdownParseDispatcher.current
    val syncParseThreshold = LocalMarkdownSyncParseThreshold.current
    val input =
        ChatFeedInput.fromTab(
            tab = tab,
            messages = messages,
            pendingOutgoing = pendingOutgoing,
            tabArtifacts = artifacts,
            throughput = throughput,
            agentLabel = agentLabel,
            useLiveStatusDetailFlow = useLiveStatusDetailFlow,
        )
    if (LocalInspectionMode.current) {
        val previewCache = remember(tab.id) { MarkdownRenderCache() }
        val previewSnapshot =
            remember(tab.id, input) {
                val previewPipeline =
                    ChatTabFeedPipeline(
                        tabId = tab.id,
                        scope = scope,
                        parseDispatcher = parseDispatcher,
                        syncThresholdChars = Int.MAX_VALUE,
                    )
                previewPipeline.update(input).also { previewPipeline.close() }
            }
        return ActiveChatFeedState(
            tabId = tab.id,
            snapshot = previewSnapshot,
            renderCache = previewCache,
        )
    }
    val entry =
        remember(tab.id, scope, parseDispatcher, syncParseThreshold) {
            ChatTabFeedEntry(
                pipeline =
                    ChatTabFeedPipeline(
                        tabId = tab.id,
                        scope = scope,
                        parseDispatcher = parseDispatcher,
                        syncThresholdChars = syncParseThreshold,
                    ),
            )
        }
    DisposableEffect(entry) { onDispose { entry.close() } }
    LaunchedEffect(entry, input) { entry.pipeline.update(input) }
    val snapshot by entry.pipeline.snapshot.collectAsStateWithLifecycle()
    return ActiveChatFeedState(
        tabId = tab.id,
        snapshot = snapshot,
        renderCache = entry.renderCache,
        selectionBlocksLookup = entry.pipeline.selectionBlocksLookup,
    )
}

@Composable
internal fun ChatWorkspaceContent(
    tab: TabRecord,
    feedSnapshot: ChatFeedSnapshot,
    renderCache: MarkdownRenderCache,
    isLoading: Boolean,
    isConnected: Boolean,
    modifier: Modifier = Modifier,
    agentLabel: String = tab.agentLabel(emptyList()),
    actions: ChatWorkspaceActions = ChatWorkspaceActions(),
    activeStatusDetailFlow: StateFlow<String?>? = null,
    historyState: TabHistoryUiState = TabHistoryUiState(isLoading = isLoading),
    toolCallDetailsFlow: StateFlow<Map<ToolCallDetailKey, ToolCallDetailState>>? = null,
    attachments: ComposerAttachments? = null,
    skills: ComposerSkills? = null,
    draft: TextFieldState =
        rememberSaveable(tab.id, saver = tabScopedTextFieldStateSaver(tab.id)) {
            TextFieldState()
        },
    keyboard: ComposerKeyboard = ComposerKeyboard.forAgent(tab.agent),
    selectionBlocksLookup: ChatSelectionBlocksLookup? = null,
    pinnedMessages: List<PinnedMessageSummary> = emptyList(),
    replyTarget: MessageReplyRef? = null,
    forwardableTabs: List<TabRecord> =
        remember(tab) { if (tab.isPtyShell) emptyList() else listOf(tab) },
    searchControl: ChatSearchControl = ChatSearchControl(),
    scrollToTopNonce: Int = 0,
) {
    val effectiveReconnectNonce =
        LocalMediaReconnectNonce.current ?: rememberMediaReconnectNonce(isConnected = isConnected)
    val listState =
        rememberSaveable(tab.id, saver = tabScopedLazyListStateSaver(tab.id)) {
            LazyListState()
        }
    var openInlineImage by remember(tab.id) { mutableStateOf<OpenInlineImageState?>(null) }
    val onOpenInlineImage: (String, String?) -> Unit =
        remember(tab.id) {
            { path, caption -> openInlineImage = OpenInlineImageState(path, caption) }
        }
    val inlineImageLoader =
        LocalMarkdownInlineImageLoader.current
            ?: rememberTabInlineImageLoader(tabId = tab.id, onOpenImage = onOpenInlineImage)
    CompositionLocalProvider(LocalMarkdownInlineImageLoader provides inlineImageLoader) {
        AttachMarkdownLinkHandler(renderCache.linkRouter)
    }
    val textMeasurer = LocalMarkdownTextMeasurer.current ?: rememberTextMeasurer()
    val markdownIconPainters = LocalMarkdownIconPainters.current ?: rememberMarkdownIconPainters()
    val chatIconPainters = LocalChatIconPainters.current ?: rememberChatIconPainters(tab.agent)
    val messageTimeFormatter = LocalMessageTimeFormatter.current ?: rememberMessageTimeFormatter()
    val markdownStyle =
        rememberMarkdownStyle(
            textColor = MaterialTheme.colorScheme.onSurface,
            measurer = textMeasurer,
        )
    val messages = feedSnapshot.messages
    val pendingOutgoing = feedSnapshot.pendingOutgoing
    val artifacts = feedSnapshot.artifacts
    val feedItems = feedSnapshot.items
    val pendingFeedMessages =
        remember(pendingOutgoing) {
            if (pendingOutgoing.isEmpty()) emptyList()
            else pendingOutgoing.filter { it.target == OutgoingTarget.MESSAGE }
        }
    val pendingQueuedMessages =
        remember(pendingOutgoing, tab.queuedMessages) {
            if (pendingOutgoing.isEmpty()) {
                emptyList()
            } else {
                val confirmedQueuedMutIds =
                    tab.queuedMessages.mapNotNullTo(HashSet()) { it.clientMutationId }
                pendingOutgoing.filter {
                    it.target == OutgoingTarget.QUEUE &&
                        it.clientMutationId !in confirmedQueuedMutIds
                }
            }
        }
    val isWorking = tab.status == TabStatus.WORKING
    val showShellStdinControls = tab.agent.isShell && isWorking && actions.onSendStdin != null
    var shellComposerMode by remember(tab.id) { mutableStateOf(ShellComposerMode.QUEUE) }
    if (tab.agent.isShell) {
        LaunchedEffect(tab.id, isWorking) {
            if (!isWorking) {
                shellComposerMode = ShellComposerMode.QUEUE
            }
        }
    }
    val isShellStdinActive = showShellStdinControls && shellComposerMode == ShellComposerMode.STDIN
    val forceInterruptAction =
        remember(actions) { actions.onForceInterrupt ?: { actions.onInterrupt() } }

    val showHistoryBanner =
        messages.isNotEmpty() && (!historyState.isSynced || historyState.historyError != null)
    val showLoadEarlierHeader = historyState.isSynced && historyState.hasMoreBefore
    val headerItemCount = (if (showHistoryBanner) 1 else 0) + (if (showLoadEarlierHeader) 1 else 0)
    val effectiveIsLoading = isLoading || historyState.isLoading
    val hasEmptyFeedContent =
        messages.isEmpty() && pendingFeedMessages.isEmpty() && artifacts.isEmpty()
    val showHistoryUnavailable =
        hasEmptyFeedContent &&
            !effectiveIsLoading &&
            (historyState.historyError != null || (!historyState.isSynced && tab.hasServerHistory))

    val autoScroll =
        rememberChatAutoScrollState(
            tabId = tab.id,
            listState = listState,
            messages = messages,
            artifacts = artifacts,
            feedItemCount = headerItemCount + feedItems.size,
            markdownCommitVersion = feedSnapshot.commitVersion,
        )
    var handledScrollToTopNonce by remember(tab.id) { mutableIntStateOf(scrollToTopNonce) }
    LaunchedEffect(tab.id, scrollToTopNonce) {
        if (scrollToTopNonce != handledScrollToTopNonce) {
            handledScrollToTopNonce = scrollToTopNonce
            autoScroll.scrollToTop()
        }
    }

    val messageUi = rememberChatMessageUiState(tab.id)
    val searchUi = remember(tab.id) { ChatSearchUiState() }
    val searchOpen = searchControl.isOpen
    LaunchedEffect(tab.id, searchOpen) {
        if (!searchOpen) {
            searchUi.reset()
        } else if (messageUi.isMultiSelectActive) {
            messageUi.selectedMessageIds = emptySet()
        }
    }
    LaunchedEffect(messageUi.isMultiSelectActive) {
        if (messageUi.isMultiSelectActive && searchOpen) {
            searchControl.onDismiss()
        }
    }
    val searchToolDetails =
        if (searchOpen && searchUi.query.isNotEmpty() && toolCallDetailsFlow != null) {
            toolCallDetailsFlow.collectAsStateWithLifecycle().value
        } else {
            emptyMap()
        }
    val searchResults =
        remember(searchOpen, feedItems, searchUi.query, searchUi.options, searchToolDetails) {
            if (!searchOpen || searchUi.query.isEmpty()) {
                ChatSearchResults.Empty
            } else {
                searchChatFeedItems(
                    feedItems = feedItems,
                    query = searchUi.query,
                    options = searchUi.options,
                    toolCallDetails = searchToolDetails,
                )
            }
        }
    ChatSearchEffects(
        tabId = tab.id,
        isOpen = searchOpen,
        searchUi = searchUi,
        searchResults = searchResults,
        headerItemCount = headerItemCount,
        listState = listState,
        autoScroll = autoScroll,
    )
    val warningColor = AppTheme.colors.warning
    val onWarningColor = AppTheme.colors.onWarning
    val compiledSearch = searchResults.compiled as? CompiledTextSearch.Valid
    val passiveSearchHighlight =
        remember(searchOpen, compiledSearch, warningColor, onWarningColor) {
            if (!searchOpen || compiledSearch == null) {
                null
            } else {
                MarkdownSearchHighlight(
                    matcher = compiledSearch,
                    activeLeafKey = null,
                    activeMatchIndexInLeaf = -1,
                    matchBackground = warningColor.copy(alpha = 0.28f),
                    activeMatchBackground = warningColor,
                    activeMatchContentColor = onWarningColor,
                )
            }
        }
    val activeSearchMatch =
        if (searchOpen) searchResults.matches.getOrNull(searchUi.activeMatchIndex) else null
    val activeItemSearchHighlight =
        remember(
            passiveSearchHighlight,
            activeSearchMatch?.leafKey,
            activeSearchMatch?.matchIndexInLeaf,
        ) {
            if (passiveSearchHighlight == null || activeSearchMatch == null) {
                null
            } else {
                passiveSearchHighlight.copy(
                    activeLeafKey = activeSearchMatch.leafKey,
                    activeMatchIndexInLeaf = activeSearchMatch.matchIndexInLeaf,
                )
            }
        }
    val effectiveReplyTarget =
        if (tab.agent.isShell) null
        else if (actions.onSetReplyTarget != null) replyTarget else messageUi.localReplyTarget
    val clipboard = LocalClipboard.current
    val resources = LocalResources.current
    val coroutineScope = rememberCoroutineScope()

    LaunchedEffect(pinnedMessages.size) {
        if (pinnedMessages.isEmpty()) {
            messageUi.activePinnedBannerIndex = 0
            messageUi.showPinnedSheet = false
        } else if (messageUi.activePinnedBannerIndex >= pinnedMessages.size) {
            messageUi.activePinnedBannerIndex = 0
        }
    }

    BackHandler(enabled = messageUi.isMultiSelectActive) {
        messageUi.selectedMessageIds = emptySet()
    }
    BackHandler(enabled = searchOpen && !messageUi.isMultiSelectActive) {
        searchControl.onDismiss()
    }

    ChatMessageJumpEffects(
        tabId = tab.id,
        uiState = messageUi,
        feedItems = feedItems,
        headerItemCount = headerItemCount,
        historyState = historyState,
        listState = listState,
        autoScroll = autoScroll,
        onLoadOlderMessages = actions.onLoadOlderMessages,
        onShowMessage = actions.onShowMessage,
    )

    // Keep the viewport anchored to the previous top message when older pages are prepended.
    val firstMessageId = messages.firstOrNull()?.id
    var previousFirstMessageId by remember(tab.id) { mutableStateOf(firstMessageId) }
    if (previousFirstMessageId != firstMessageId) {
        LaunchedEffect(tab.id, firstMessageId) {
            val prevId = previousFirstMessageId
            val curFirstId = firstMessageId
            val hasPrependedPage = prevId != null && curFirstId != null && curFirstId != prevId
            if (messageUi.pendingJumpMessageId == null && hasPrependedPage) {
                val anchorIdx = feedItems.indexOfFirst { item ->
                    if (item is ChatFeedItem.UserMessage) item.messageId == prevId
                    else item.key.startsWith("$prevId:")
                }
                if (anchorIdx > 0) {
                    val targetIndex = headerItemCount + anchorIdx
                    val offset = listState.firstVisibleItemScrollOffset
                    autoScroll.autoScrollPinned = false
                    autoScroll.isProgrammaticScroll = true
                    try {
                        listState.scrollToItem(targetIndex, offset)
                    } finally {
                        autoScroll.isProgrammaticScroll = false
                    }
                }
            }
            previousFirstMessageId = curFirstId
        }
    }

    val hapticState = rememberUpdatedState(LocalHapticFeedback.current)
    val latestFeedSnapshotState = rememberUpdatedState(feedSnapshot)
    val latestHeaderItemCountState = rememberUpdatedState(headerItemCount)
    val latestSelectionBlocksLookupState = rememberUpdatedState(selectionBlocksLookup)
    val latestMessageUiState = rememberUpdatedState(messageUi)
    val selectionSheetStateHolder = remember { SelectionSheetStateHolder() }
    val selectionSheetTargetState =
        remember(tab.id) { mutableStateOf<ChatMessageSelectionTarget?>(null) }
    selectionSheetStateHolder.targetState = selectionSheetTargetState

    val openSelectionForMessage: (ChatMessage) -> Unit = remember {
        { message ->
            if (hasSelectableText(message)) {
                selectionSheetStateHolder.targetState?.value =
                    buildSelectionSheetTarget(
                        message = message,
                        blocksLookup = latestSelectionBlocksLookupState.value,
                    )
            }
        }
    }
    val openSelectionByMessageId: (String) -> Unit = remember {
        { messageId ->
            latestFeedSnapshotState.value.messages
                .lastOrNull { it.id == messageId }
                ?.let(openSelectionForMessage)
        }
    }
    val onLongPressMessage: (ChatMessage) -> Unit = remember {
        { message ->
            hapticState.value.performHapticFeedback(HapticFeedbackType.LongPress)
            latestMessageUiState.value.actionOverlayMessage = message
        }
    }
    val headerItemCountProvider: () -> Int = remember { { latestHeaderItemCountState.value } }
    val feedSnapshotProvider: () -> ChatFeedSnapshot = remember {
        { latestFeedSnapshotState.value }
    }
    val longPressEnabledProvider: () -> Boolean = remember {
        { !latestMessageUiState.value.isMultiSelectActive }
    }
    val jumpToMessage: (String) -> Unit =
        remember(messageUi) { { id -> messageUi.requestJump(id) } }
    val feedBottomPadding = if (messages.isEmpty() && artifacts.isEmpty()) 14.dp else 0.dp
    val feedContentPadding =
        remember(feedBottomPadding) {
            PaddingValues(start = 16.dp, top = 14.dp, end = 16.dp, bottom = feedBottomPadding)
        }
    val isMultiSelectActive = messageUi.isMultiSelectActive
    val selectedMessageIds = messageUi.selectedMessageIds
    val highlightedMessageId = messageUi.highlightedMessageId

    Column(
        modifier = modifier.fillMaxSize().imePadding(),
    ) {
        if (isMultiSelectActive) {
            val selectableMessages =
                remember(messages, pendingFeedMessages) {
                    collectSelectableMessages(messages, pendingFeedMessages)
                }
            val selectableIds =
                remember(selectableMessages) {
                    selectableMessages.mapTo(LinkedHashSet(selectableMessages.size)) { it.id }
                }
            val allSelected =
                selectableIds.isNotEmpty() && selectableIds.all { it in selectedMessageIds }
            ChatMultiSelectTopBar(
                selectedCount = selectedMessageIds.size,
                allSelected = allSelected,
                onExit = { messageUi.selectedMessageIds = emptySet() },
                onToggleSelectAll = {
                    messageUi.selectedMessageIds = if (allSelected) emptySet() else selectableIds
                },
            )
        } else if (searchOpen) {
            ChatSearchBar(
                uiState =
                    ChatSearchBarUiState(
                        query = searchUi.query,
                        options = searchUi.options,
                        activeMatchIndex = searchUi.activeMatchIndex,
                        matchCount = searchResults.matches.size,
                        truncated = searchResults.truncated,
                        invalidRegexMessage =
                            (searchResults.compiled as? CompiledTextSearch.InvalidRegex)?.message,
                        hasMoreBefore = showLoadEarlierHeader,
                        isLoadingOlder = historyState.isLoadingOlder,
                        focusNonce = searchControl.focusNonce,
                    ),
                actions =
                    ChatSearchBarActions(
                        onQueryChange = searchUi::updateQuery,
                        onClearQuery = { searchUi.updateQuery("") },
                        onPreviousMatch = {
                            searchUi.stepMatch(
                                matchCount = searchResults.matches.size,
                                delta = -1,
                                matches = searchResults.matches,
                            )
                        },
                        onNextMatch = {
                            searchUi.stepMatch(
                                matchCount = searchResults.matches.size,
                                delta = 1,
                                matches = searchResults.matches,
                            )
                        },
                        onToggleCaseSensitive = searchUi::toggleCaseSensitive,
                        onToggleWholeWord = searchUi::toggleWholeWord,
                        onToggleRegex = searchUi::toggleRegex,
                        onLoadOlderMessages = actions.onLoadOlderMessages,
                        onClose = searchControl.onDismiss,
                    ),
            )
        } else if (pinnedMessages.isNotEmpty()) {
            ChatPinnedBanner(
                pinnedMessages = pinnedMessages,
                activeIndex = messageUi.activePinnedBannerIndex,
                agentLabel = agentLabel,
                isJumping = messageUi.pendingJumpMessageId != null,
                onTapBanner = {
                    val idx =
                        messageUi.activePinnedBannerIndex.coerceIn(0, pinnedMessages.lastIndex)
                    val target = pinnedMessages[idx]
                    messageUi.requestJump(target.id)
                    if (pinnedMessages.size > 1) {
                        messageUi.activePinnedBannerIndex = (idx + 1) % pinnedMessages.size
                    }
                },
                onOpenAllPinned = { messageUi.showPinnedSheet = true },
                onUnpinSingle = { summary ->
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
                },
            )
        }

        Box(
            modifier = Modifier.weight(1f).fillMaxWidth().testTag("chat_feed"),
        ) {
            CompositionLocalProvider(
                LocalMarkdownRenderCache provides renderCache,
                LocalMarkdownTextMeasurer provides textMeasurer,
                LocalMarkdownIconPainters provides markdownIconPainters,
                LocalMarkdownInlineImageLoader provides inlineImageLoader,
                LocalMediaReconnectNonce provides effectiveReconnectNonce,
                LocalChatIconPainters provides chatIconPainters,
                LocalMessageTimeFormatter provides messageTimeFormatter,
                LocalToolCallDetailsFlow provides toolCallDetailsFlow,
            ) {
                LazyColumn(
                    state = listState,
                    modifier =
                        Modifier.fillMaxSize()
                            .verticalFadingEdges(listState)
                            .nestedScroll(autoScroll.nestedScrollConnection)
                            .chatFeedLongPressToSelect(
                                listState = listState,
                                headerItemCountProvider = headerItemCountProvider,
                                feedSnapshotProvider = feedSnapshotProvider,
                                onLongPressMessage = onLongPressMessage,
                                isEnabledProvider = longPressEnabledProvider,
                            )
                            .testTag("chat_message_list"),
                    contentPadding = feedContentPadding,
                    verticalArrangement = Arrangement.Top,
                ) {
                    if (showHistoryBanner) {
                        item(
                            key = "history_sync_error_banner",
                            contentType = "history_banner",
                        ) {
                            HistorySyncErrorBanner(
                                isMissingEarlierHistory = !historyState.isSynced,
                                errorDetail = historyState.historyError,
                                onRetry = actions.onRetryHistory,
                            )
                        }
                    }
                    if (showLoadEarlierHeader) {
                        item(key = "load_earlier_messages", contentType = "load_earlier") {
                            LoadEarlierMessagesHeader(
                                isLoadingOlder = historyState.isLoadingOlder,
                                errorDetail = historyState.olderPageError,
                                onLoadOlder = actions.onLoadOlderMessages,
                            )
                        }
                    }
                    itemsIndexed(
                        items = feedItems,
                        key = { _, item -> item.key },
                        contentType = { _, item -> item.contentType },
                    ) { index, item ->
                        val topSpacing =
                            when {
                                index == 0 -> 0.dp
                                item.addMessageGap -> 16.dp
                                item is ChatFeedItem.MarkdownListItem &&
                                    item.tight &&
                                    !item.isFirstInList -> 4.dp
                                item is ChatFeedItem.MarkdownTableRow && !item.spec.isFirstRow ->
                                    0.dp
                                item is ChatFeedItem.CodeBlockChunk -> 0.dp
                                else -> 10.dp
                            }
                        val actionMsgId = item.actionMessageId
                        val isHighlighted =
                            highlightedMessageId != null && actionMsgId == highlightedMessageId
                        Box(
                            modifier =
                                Modifier.fillMaxWidth()
                                    .then(
                                        if (topSpacing > 0.dp) Modifier.padding(top = topSpacing)
                                        else Modifier,
                                    ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier.fillMaxWidth().widthIn(max = 760.dp),
                            ) {
                                val renderFeedItem: @Composable () -> Unit = {
                                    if (isMultiSelectActive || isHighlighted) {
                                        ChatFeedDecoratedItem(
                                            item = item,
                                            isMultiSelectActive = isMultiSelectActive,
                                            isSelected =
                                                isMultiSelectActive &&
                                                    actionMsgId != null &&
                                                    actionMsgId in selectedMessageIds,
                                            isHighlighted = isHighlighted,
                                            onToggleSelection = messageUi::toggleSelection,
                                        ) {
                                            ChatFeedItemContent(
                                                item = item,
                                                markdownStyle = markdownStyle,
                                                actions = actions,
                                                agentLabel = agentLabel,
                                                activeStatusDetailFlow = activeStatusDetailFlow,
                                                onSelectMessage = openSelectionForMessage,
                                                onSelectMessageById = openSelectionByMessageId,
                                                onJumpToMessage =
                                                    if (isMultiSelectActive) null
                                                    else jumpToMessage,
                                            )
                                        }
                                    } else {
                                        ChatFeedItemContent(
                                            item = item,
                                            markdownStyle = markdownStyle,
                                            actions = actions,
                                            agentLabel = agentLabel,
                                            activeStatusDetailFlow = activeStatusDetailFlow,
                                            onSelectMessage = openSelectionForMessage,
                                            onSelectMessageById = openSelectionByMessageId,
                                            onJumpToMessage = jumpToMessage,
                                        )
                                    }
                                }
                                if (passiveSearchHighlight != null) {
                                    val itemSearchHighlight =
                                        if (
                                            activeSearchMatch != null &&
                                                activeSearchMatch.feedItemKey == item.key
                                        ) {
                                            activeItemSearchHighlight
                                        } else {
                                            passiveSearchHighlight
                                        }
                                    CompositionLocalProvider(
                                        LocalMarkdownSearchHighlight provides itemSearchHighlight,
                                    ) {
                                        renderFeedItem()
                                    }
                                } else {
                                    renderFeedItem()
                                }
                            }
                        }
                    }
                    if (feedItems.isNotEmpty()) {
                        item(key = CHAT_BOTTOM_SENTINEL_KEY, contentType = "bottom_sentinel") {
                            Spacer(Modifier.height(17.dp))
                        }
                    }
                }

                selectionSheetTargetState.value?.let { target ->
                    ChatMessageSelectionSheet(
                        target = target,
                        markdownStyle = markdownStyle,
                        onDismiss = { selectionSheetTargetState.value = null },
                    )
                }

                ChatMessageModalsHost(
                    contextData =
                        ChatModalsContext(
                            tab = tab,
                            agentLabel = agentLabel,
                            isConnected = isConnected,
                            messages = messages,
                            pinnedMessages = pinnedMessages,
                            forwardableTabs = forwardableTabs,
                        ),
                    draft = draft,
                    uiState = messageUi,
                    actions = actions,
                    onOpenSelectionForMessage = openSelectionForMessage,
                )
            }

            if (historyState.isSyncingLatest && !hasEmptyFeedContent) {
                SyncingLatestMessagesPill(
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 8.dp),
                )
            }

            if (effectiveIsLoading && hasEmptyFeedContent) {
                CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.Center).testTag("chat_loading_indicator"),
                )
            } else if (showHistoryUnavailable) {
                HistoryUnavailableState(
                    errorDetail = historyState.historyError,
                    onRetry = actions.onRetryHistory,
                )
            } else if (hasEmptyFeedContent) {
                EmptyChatState(
                    tab = tab,
                    agentLabel = agentLabel,
                    onPickPrompt = { prompt ->
                        if (isConnected && !isWorking) {
                            actions.onSendMessage(prompt)
                        } else {
                            draft.setTextAndPlaceCursorAtEnd(prompt)
                        }
                    },
                    onChangeFolder = actions.onChangeFolder,
                )
            }

            ScrollToBottomFab(
                autoScroll = autoScroll,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp),
            )
        }

        val placeholder =
            when {
                isShellStdinActive -> stringResource(R.string.shell_stdin_placeholder)

                isWorking && tab.agent.isShell ->
                    stringResource(R.string.composer_queue_shell_placeholder)

                isWorking -> stringResource(R.string.composer_queue_agent_placeholder)

                tab.agent.isShell ->
                    stringResource(R.string.composer_shell_placeholder, tab.folderName)

                else -> stringResource(R.string.composer_agent_placeholder, agentLabel)
            }
        val baseComposerState =
            ChatComposerState(
                tabId = tab.id,
                placeholder = placeholder,
                isWorking = isWorking,
                isConnected = isConnected,
                statusDetail =
                    if (isWorking && activeStatusDetailFlow == null) tab.statusDetail else null,
                queuedMessages = tab.queuedMessages,
                pendingQueuedMessages = pendingQueuedMessages,
                showShellStdinControls = showShellStdinControls,
                shellComposerMode = shellComposerMode,
                replyTarget = effectiveReplyTarget,
                replyAgentLabel = agentLabel,
            )
        val composerActions =
            remember(
                actions,
                autoScroll,
                isShellStdinActive,
                draft,
                attachments,
                forceInterruptAction,
                messageUi,
            ) {
                ChatComposerActions(
                    onSelectShellMode = { shellComposerMode = it },
                    onSendEof = { actions.onSendStdin?.invoke(null, true) },
                    onSend = {
                        if (isShellStdinActive) {
                            val rawText = draft.text.toString()
                            draft.setTextAndPlaceCursorAtEnd("")
                            autoScroll.onUserSentMessage()
                            actions.onSendStdin("$rawText\n", false)
                        } else {
                            val text = draft.text.toString().trim()
                            if (text.isNotEmpty() || attachments?.hasReady == true) {
                                draft.setTextAndPlaceCursorAtEnd("")
                                if (actions.onClearReplyTarget == null) {
                                    messageUi.localReplyTarget = null
                                }
                                autoScroll.onUserSentMessage()
                                actions.onSendMessage(text)
                            }
                        }
                    },
                    onForceInterrupt = { draftText ->
                        if (!draftText.isNullOrBlank()) {
                            draft.setTextAndPlaceCursorAtEnd("")
                            if (actions.onClearReplyTarget == null) {
                                messageUi.localReplyTarget = null
                            }
                        }
                        forceInterruptAction(draftText)
                    },
                    onRemoveQueuedMessage = actions.onRemoveQueuedMessage,
                    onEditQueuedMessage =
                        actions.onEditQueuedMessage?.let {
                            { queued ->
                                actions.onPrepareEditQueuedMessage?.invoke(queued)
                                messageUi.editingQueuedMessage = queued
                            }
                        },
                    onRetryPendingOutgoing = actions.onRetryPendingOutgoing,
                    onDismissPendingOutgoing = actions.onDismissPendingOutgoing,
                    onClearReplyTarget = {
                        if (actions.onClearReplyTarget != null) {
                            actions.onClearReplyTarget.invoke()
                        } else {
                            messageUi.localReplyTarget = null
                        }
                    },
                )
            }

        if (isMultiSelectActive) {
            val selectedMessages =
                remember(messages, pendingFeedMessages, selectedMessageIds) {
                    collectSelectableMessages(messages, pendingFeedMessages).filter {
                        it.id in selectedMessageIds
                    }
                }
            val formattedSelectedText =
                remember(selectedMessages, agentLabel) {
                    formatMessagesForForward(selectedMessages, agentLabel)
                }
            ChatMultiSelectBottomBar(
                hasCopyableSelection = formattedSelectedText.isNotBlank(),
                onCopy = {
                    val label = resources.getString(R.string.message_action_copy)
                    val count = selectedMessages.size
                    coroutineScope.launch {
                        clipboard.setClipEntry(
                            ClipEntry(ClipData.newPlainText(label, formattedSelectedText)),
                        )
                    }
                    actions.onShowMessage(
                        resources.getQuantityString(
                            R.plurals.snackbar_messages_copied,
                            count,
                            count,
                        ),
                    )
                    messageUi.selectedMessageIds = emptySet()
                },
                onForward = {
                    messageUi.forwardTarget =
                        ChatForwardTarget(
                            text = formattedSelectedText,
                            messageCount = selectedMessages.size,
                        )
                },
            )
        } else {
            val hasInlineStreamingActivity =
                remember(feedItems) { feedItems.any { it is ChatFeedItem.StreamingActivity } }
            ActiveChatComposer(
                baseState = baseComposerState,
                activeStatusDetailFlow = activeStatusDetailFlow,
                hasInlineStreamingActivity = hasInlineStreamingActivity,
                autoScroll = autoScroll,
                draft = draft,
                keyboard = keyboard,
                actions = composerActions,
                attachments = attachments,
                skills = skills,
            )
        }
    }

    openInlineImage?.let { target ->
        CompositionLocalProvider(LocalMediaReconnectNonce provides effectiveReconnectNonce) {
            VmInlineImageViewerDialog(
                tabId = tab.id,
                target = target,
                onDismiss = { openInlineImage = null },
            )
        }
    }
}

@Composable
private fun ActiveChatComposer(
    baseState: ChatComposerState,
    activeStatusDetailFlow: StateFlow<String?>?,
    hasInlineStreamingActivity: Boolean,
    autoScroll: ChatAutoScrollState,
    draft: TextFieldState,
    keyboard: ComposerKeyboard,
    actions: ChatComposerActions,
    attachments: ComposerAttachments?,
    skills: ComposerSkills?,
) {
    // Avoid duplicating the live working status line when an empty streaming assistant reply is
    // already displaying it inline at the bottom of the feed.
    val suppressStatusDetail = hasInlineStreamingActivity && !autoScroll.showScrollToBottom
    val liveStatusDetail =
        when {
            suppressStatusDetail -> null
            baseState.isWorking && activeStatusDetailFlow != null ->
                activeStatusDetailFlow.collectAsStateWithLifecycle().value
            else -> baseState.statusDetail
        }
    val composerState =
        if (liveStatusDetail == baseState.statusDetail) {
            baseState
        } else {
            baseState.copy(statusDetail = liveStatusDetail)
        }
    ChatComposer(
        state = composerState,
        draft = draft,
        keyboard = keyboard,
        actions = actions,
        attachments = attachments,
        skills = skills,
    )
}

@Composable
private fun ChatSearchEffects(
    tabId: String,
    isOpen: Boolean,
    searchUi: ChatSearchUiState,
    searchResults: ChatSearchResults,
    headerItemCount: Int,
    listState: LazyListState,
    autoScroll: ChatAutoScrollState,
) {
    LaunchedEffect(tabId, isOpen, searchResults.matches) {
        if (!isOpen) return@LaunchedEffect
        val previousAnchor = searchUi.activeMatchAnchor
        val firstVisibleFeedIndex =
            (listState.firstVisibleItemIndex - headerItemCount).coerceAtLeast(0)
        val nextIndex =
            resolveActiveSearchMatchIndex(
                matches = searchResults.matches,
                previousMatch = previousAnchor,
                firstVisibleFeedIndex = firstVisibleFeedIndex,
            )
        val nextMatch = searchResults.matches.getOrNull(nextIndex)
        searchUi.activeMatchIndex = nextIndex
        searchUi.activeMatchAnchor = nextMatch
        if (
            nextMatch != null &&
                (previousAnchor == null || !nextMatch.sameLocationAs(previousAnchor))
        ) {
            searchUi.scrollRequestNonce++
        }
    }

    if (isOpen && searchUi.scrollRequestNonce > 0) {
        LaunchedEffect(tabId, searchUi.scrollRequestNonce) {
            val targetMatch =
                searchResults.matches.getOrNull(searchUi.activeMatchIndex) ?: return@LaunchedEffect
            val scrollTargetIndex = headerItemCount + targetMatch.feedItemIndex
            autoScroll.autoScrollPinned = false
            autoScroll.isProgrammaticScroll = true
            try {
                listState.animateScrollToItem(scrollTargetIndex)
            } finally {
                autoScroll.isProgrammaticScroll = false
            }
        }
    }
}

@Composable
private fun SyncingLatestMessagesPill(modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 2.dp,
        shadowElevation = 2.dp,
        modifier = modifier.testTag("chat_syncing_latest_banner"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(14.dp),
                strokeWidth = 2.dp,
            )
            Text(
                text = stringResource(R.string.chat_history_syncing_latest),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
