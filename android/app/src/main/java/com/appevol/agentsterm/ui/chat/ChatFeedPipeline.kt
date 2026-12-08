package com.appevol.agentsterm.ui.chat

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.AssistantDisplayBlock
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageSegment
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.ModelThroughput
import com.appevol.agentsterm.data.OutgoingTarget
import com.appevol.agentsterm.data.PendingOutgoingMessage
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.TabStore
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.data.agentLabel
import com.appevol.agentsterm.data.buildAssistantDisplayBlocks
import com.appevol.agentsterm.data.isPtyShell
import com.appevol.agentsterm.trace.AppTrace
import com.appevol.agentsterm.trace.appTrace
import com.appevol.agentsterm.ui.markdown.AsyncMarkdownSession
import com.appevol.agentsterm.ui.markdown.DEFAULT_STREAMING_SYNC_PARSE_THRESHOLD_CHARS
import com.appevol.agentsterm.ui.markdown.DEFAULT_SYNC_PARSE_THRESHOLD_CHARS
import com.appevol.agentsterm.ui.markdown.MarkdownRenderCache
import com.appevol.agentsterm.ui.markdown.MdBlock
import com.appevol.agentsterm.ui.markdown.TabMarkdownParseStore
import com.appevol.agentsterm.ui.workspace.formatThroughputLabels
import java.util.LinkedHashMap
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Feed-relevant projection of a [TabRecord] so unrelated tab chrome churn (`title`, `updatedAt`,
 * `queuedMessages`, or ephemeral `statusDetail` when a live status-detail flow is wired) never
 * invalidates or rebuilds the chat feed.
 */
@Immutable
internal data class ChatFeedTabContext(
    val tabId: String,
    val agent: AgentKind,
    val agentLabel: String,
    val status: TabStatus,
    val permissionMode: PermissionMode,
    val fallbackStatusDetail: String?,
) {
    companion object {
        fun from(
            tab: TabRecord,
            agentLabel: String = tab.agentLabel(emptyList()),
            useLiveStatusDetailFlow: Boolean = false,
        ): ChatFeedTabContext =
            ChatFeedTabContext(
                tabId = tab.id,
                agent = tab.agent,
                agentLabel = agentLabel,
                status = tab.status,
                permissionMode = tab.permissionMode,
                fallbackStatusDetail = if (useLiveStatusDetailFlow) null else tab.statusDetail,
            )
    }
}

/** Complete input snapshot for one pass of [ChatTabFeedPipeline.update]. */
@Immutable
internal data class ChatFeedInput(
    val tabContext: ChatFeedTabContext,
    val messages: List<ChatMessage>,
    val pendingOutgoing: List<PendingOutgoingMessage> = emptyList(),
    val tabArtifacts: List<HtmlArtifact> = emptyList(),
    val throughput: Map<String, String> = emptyMap(),
) {
    companion object {
        fun fromTab(
            tab: TabRecord,
            messages: List<ChatMessage>,
            pendingOutgoing: List<PendingOutgoingMessage> = emptyList(),
            tabArtifacts: List<HtmlArtifact> = emptyList(),
            throughput: Map<String, String> = emptyMap(),
            agentLabel: String = tab.agentLabel(emptyList()),
            useLiveStatusDetailFlow: Boolean = false,
        ): ChatFeedInput =
            ChatFeedInput(
                tabContext =
                    ChatFeedTabContext.from(
                        tab = tab,
                        agentLabel = agentLabel,
                        useLiveStatusDetailFlow = useLiveStatusDetailFlow,
                    ),
                messages = messages,
                pendingOutgoing = pendingOutgoing,
                tabArtifacts = tabArtifacts,
                throughput = throughput,
            )
    }
}

/**
 * Immutable output published by [ChatTabFeedPipeline].
 *
 * Bundles built [items] and [commitVersion] together with the exact source [messages],
 * [pendingOutgoing], and [artifacts] slices they were computed from so UI consumers (`LazyColumn`,
 * auto-scroll, prepend anchoring, empty state, and composer queued chips) never observe torn state.
 */
@Immutable
internal data class ChatFeedSnapshot(
    val tabId: String = "",
    val items: List<ChatFeedItem> = emptyList(),
    val commitVersion: Long = 0L,
    val messages: List<ChatMessage> = emptyList(),
    val pendingOutgoing: List<PendingOutgoingMessage> = emptyList(),
    val artifacts: List<HtmlArtifact> = emptyList(),
) {
    companion object {
        val Empty: ChatFeedSnapshot = ChatFeedSnapshot()
    }
}

/**
 * Read-only lookup into a tab's committed parsed Markdown blocks so on-demand UI (such as
 * [ChatMessageSelectionSheet]) reuses cached `MdBlock`s without mutating pipeline state.
 */
@Stable
internal interface ChatSelectionBlocksLookup {
    fun peekDisplayBlocks(message: ChatMessage): List<AssistantDisplayBlock>?

    fun peekCommittedTextBlocks(
        message: ChatMessage,
        blockIndex: Int,
        markdown: String,
    ): List<MdBlock>?
}

/**
 * Atomically pairs the currently active chat tab's [ChatFeedSnapshot] with its per-tab
 * [MarkdownRenderCache] and read-only [ChatSelectionBlocksLookup].
 */
@Immutable
internal data class ActiveChatFeedState(
    val tabId: String? = null,
    val snapshot: ChatFeedSnapshot = ChatFeedSnapshot.Empty,
    val renderCache: MarkdownRenderCache? = null,
    val selectionBlocksLookup: ChatSelectionBlocksLookup? = null,
) {
    companion object {
        val Empty: ActiveChatFeedState = ActiveChatFeedState()
    }
}

/**
 * Per-tab, Compose-free presenter pipeline owning Markdown parsing ([TabMarkdownParseStore]),
 * assistant display block caching, and [ChatFeedItemCache] reuse.
 *
 * Strictly owned by a single thread/dispatcher (`ownerDispatcher`, or `scope`'s dispatcher when
 * `null`), while heavy Markdown parses offload onto [parseDispatcher] and commit back on the owner
 * dispatcher.
 */
internal class ChatTabFeedPipeline(
    val tabId: String,
    scope: CoroutineScope,
    parseDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val syncThresholdChars: Int = DEFAULT_SYNC_PARSE_THRESHOLD_CHARS,
    private val streamingSyncThresholdChars: Int =
        minOf(syncThresholdChars, DEFAULT_STREAMING_SYNC_PARSE_THRESHOLD_CHARS),
    ownerDispatcher: CoroutineDispatcher? = null,
    private val onSnapshotPublished: (ChatFeedSnapshot) -> Unit = {},
) {
    private val parseStore =
        TabMarkdownParseStore(
            scope = scope,
            parseDispatcher = parseDispatcher,
            syncThresholdChars = syncThresholdChars,
            streamingSyncThresholdChars = streamingSyncThresholdChars,
            ownerDispatcher = ownerDispatcher,
            onAsyncCommit = { _, _ -> onAsyncParseCommit() },
        )
    private val displayBlockCache = HashMap<String, CachedDisplayBlocks>()
    private var lastRetainedMessageIds: Set<String>? = null
    private var lastRetainedMessageIdList: List<String>? = null
    private var lastInput: ChatFeedInput? = null
    private var lastPendingFeedMessages: List<PendingOutgoingMessage> = emptyList()
    private var lastBuiltCommitVersion: Long = -1L
    private var isRebuilding: Boolean = false
    private var isPreparingFrame: Boolean = false
    private var pendingAsyncCommitRebuild: Boolean = false
    private var closed: Boolean = false

    private val _snapshot = MutableStateFlow(ChatFeedSnapshot(tabId = tabId))
    val snapshot: StateFlow<ChatFeedSnapshot> = _snapshot.asStateFlow()

    internal val feedItemCache: ChatFeedItemCache =
        ChatFeedItemCache(onNewMessageCached = ::invalidateRetainedMessageIds)

    internal val selectionBlocksLookup: ChatSelectionBlocksLookup =
        object : ChatSelectionBlocksLookup {
            override fun peekDisplayBlocks(message: ChatMessage): List<AssistantDisplayBlock>? =
                this@ChatTabFeedPipeline.peekDisplayBlocks(message)

            override fun peekCommittedTextBlocks(
                message: ChatMessage,
                blockIndex: Int,
                markdown: String,
            ): List<MdBlock>? =
                this@ChatTabFeedPipeline.peekCommittedTextBlocks(message, blockIndex, markdown)
        }

    val commitVersion: Long
        get() = parseStore.commitVersion

    /** Number of committed idle messages fast-skipped by [prepareFrame]; exposed for tests. */
    internal var prepareFrameFastSkipCount: Int = 0
        private set

    /** Number of per-block session requests executed by [prepareFrame]; exposed for tests. */
    internal var prepareFrameSessionChecks: Int = 0
        private set

    /** Number of inactive-message eviction passes performed; exposed for tests. */
    internal var messageEvictionCount: Int = 0
        private set

    /**
     * Number of full feed rebuild passes executed by [update] or async commit; exposed for tests.
     */
    internal var feedBuildCount: Int = 0
        private set

    internal val parseSessionCount: Int
        get() = parseStore.sessionCount

    internal fun isMessagePreparedComplete(message: ChatMessage): Boolean {
        if (message.status == MessageStatus.STREAMING) return false
        val entry = displayBlockCache[message.id] ?: return false
        return entry.isPreparedFor(message)
    }

    /**
     * Reconciles [input] against cached parses and feed items, immediately launching any queued
     * off-UI parses and evicting removed messages without requiring a separate Compose
     * `SideEffect`.
     */
    fun update(input: ChatFeedInput): ChatFeedSnapshot {
        if (closed) return ChatFeedSnapshot.Empty
        val pendingFeedMessages = filterPendingFeedMessages(input.pendingOutgoing)
        val prev = lastInput
        if (
            prev != null &&
                lastBuiltCommitVersion == parseStore.commitVersion &&
                matchesFeedInputs(prev, lastPendingFeedMessages, input, pendingFeedMessages)
        ) {
            lastInput = input
            val current = _snapshot.value
            if (
                current.pendingOutgoing !== input.pendingOutgoing &&
                    current.pendingOutgoing != input.pendingOutgoing
            ) {
                val updated = current.copy(pendingOutgoing = input.pendingOutgoing)
                _snapshot.value = updated
                onSnapshotPublished(updated)
                return updated
            }
            return current
        }
        return rebuildForInput(
            input = input,
            pendingFeedMessages = pendingFeedMessages,
            syncBudgetOverride = null,
        )
    }

    internal fun displayBlocksFor(message: ChatMessage): List<AssistantDisplayBlock> =
        displayBlockEntryFor(message).blocks

    internal fun peekDisplayBlocks(message: ChatMessage): List<AssistantDisplayBlock>? {
        if (closed) return null
        return displayBlockCache[message.id]?.takeIf { it.matchesFast(message) }?.blocks
    }

    internal fun peekCommittedTextBlocks(
        message: ChatMessage,
        blockIndex: Int,
        markdown: String,
    ): List<MdBlock>? {
        if (closed) return null
        val entry = displayBlockCache[message.id]
        if (
            entry != null && blockIndex in entry.textSessions.indices && entry.matchesFast(message)
        ) {
            return entry.textSessions[blockIndex]?.committedBlocksFor(markdown)
        }
        return parseStore.peekCommittedBlocks("${message.id}:text:$blockIndex", markdown)
    }

    /**
     * Pre-warms uncached segments from newest to oldest within a single synchronous character
     * budget ([syncThresholdChars], capped to [streamingSyncThresholdChars] for active streaming
     * tails). Already-committed idle messages are fast-skipped without allocating keys, and older
     * off-screen history overflows immediately onto `parseDispatcher`.
     */
    internal fun prepareFrame(
        messages: List<ChatMessage>,
        syncBudgetOverride: Int? = null,
    ) {
        val wasPreparing = isPreparingFrame
        isPreparingFrame = true
        try {
            appTrace(AppTrace.CHAT_MARKDOWN_PREPARE_FRAME) {
                var remainingBudget = (syncBudgetOverride ?: syncThresholdChars).coerceAtLeast(0)
                val streamingCap =
                    (if (syncBudgetOverride != null) {
                            minOf(syncBudgetOverride, streamingSyncThresholdChars)
                        } else {
                            streamingSyncThresholdChars
                        })
                        .coerceAtLeast(0)
                for (msgIndex in messages.lastIndex downTo 0) {
                    val message = messages[msgIndex]
                    if (message.role == MessageRole.USER) continue
                    val isStreaming = message.status == MessageStatus.STREAMING
                    val existing = displayBlockCache[message.id]
                    if (!isStreaming && existing != null && existing.isPreparedFor(message)) {
                        existing.lastMessageRef = message
                        prepareFrameFastSkipCount++
                        continue
                    }
                    remainingBudget =
                        prepareMessage(
                            message = message,
                            isStreaming = isStreaming,
                            remainingBudget = remainingBudget,
                            streamingCap = streamingCap,
                        )
                }
            }
        } finally {
            isPreparingFrame = wasPreparing
        }
    }

    internal fun textBlocksFor(
        message: ChatMessage,
        blockIndex: Int,
        markdown: String,
        isStreaming: Boolean,
        maxSyncChars: Int = 0,
    ): List<MdBlock> {
        val entry = displayBlockCache[message.id]
        if (
            entry != null && blockIndex in entry.textSessions.indices && entry.matchesFast(message)
        ) {
            val session = sessionForBlock(message.id, entry, blockIndex)
            if (!isStreaming && entry.preparedComplete) {
                return session.blocks
            }
            session.requestBlocks(markdown, isStreaming, maxSyncChars)
            if (session.hasPendingLaunch) {
                session.launchIfNeeded()
            }
            return session.blocks
        }
        return parseStore.requestBlocks(
            key = "${message.id}:text:$blockIndex",
            markdown = markdown,
            isStreaming = isStreaming,
            maxSyncChars = maxSyncChars,
            launchImmediately = true,
        )
    }

    /** Cancels in-flight parses and clears all cached feed items and display blocks. */
    fun clear() {
        parseStore.cancelAll()
        displayBlockCache.clear()
        feedItemCache.clear()
        invalidateRetainedMessageIds()
        lastInput = null
        lastPendingFeedMessages = emptyList()
        lastBuiltCommitVersion = -1L
        _snapshot.value = ChatFeedSnapshot(tabId = tabId)
    }

    /** Permanently closes this pipeline so late callbacks or updates become no-ops. */
    fun close() {
        closed = true
        clear()
    }

    private fun rebuildForInput(
        input: ChatFeedInput,
        pendingFeedMessages: List<PendingOutgoingMessage>,
        syncBudgetOverride: Int?,
    ): ChatFeedSnapshot {
        var currentSyncBudget = syncBudgetOverride
        var published: ChatFeedSnapshot
        while (true) {
            feedBuildCount++
            lastInput = input
            lastPendingFeedMessages = pendingFeedMessages
            pendingAsyncCommitRebuild = false
            isRebuilding = true
            val items =
                try {
                    buildChatFeedItems(
                        tabContext = input.tabContext,
                        messages = input.messages,
                        tabArtifacts = input.tabArtifacts,
                        throughput = input.throughput,
                        pipeline = this,
                        pendingFeedMessages = pendingFeedMessages,
                        syncBudgetOverride = currentSyncBudget,
                    )
                } finally {
                    isRebuilding = false
                }
            evictInactiveMessagesIfNeeded(input.messages)
            lastBuiltCommitVersion = parseStore.commitVersion
            published =
                ChatFeedSnapshot(
                    tabId = tabId,
                    items = items,
                    commitVersion = parseStore.commitVersion,
                    messages = input.messages,
                    pendingOutgoing = input.pendingOutgoing,
                    artifacts = input.tabArtifacts,
                )
            _snapshot.value = published
            onSnapshotPublished(published)
            if (!pendingAsyncCommitRebuild || closed) {
                return published
            }
            currentSyncBudget = 0
        }
    }

    private fun onAsyncParseCommit() {
        if (closed) return
        if (isRebuilding) {
            if (!isPreparingFrame) {
                pendingAsyncCommitRebuild = true
            }
            return
        }
        val input = lastInput ?: return
        rebuildForInput(
            input = input,
            pendingFeedMessages = lastPendingFeedMessages,
            syncBudgetOverride = 0,
        )
    }

    private fun prepareMessage(
        message: ChatMessage,
        isStreaming: Boolean,
        remainingBudget: Int,
        streamingCap: Int,
    ): Int {
        var budget = remainingBudget
        val entry = displayBlockEntryFor(message)
        val displayBlocks = entry.blocks
        var allCommittedAndIdle = !isStreaming
        for (blockIndex in displayBlocks.lastIndex downTo 0) {
            val block = displayBlocks[blockIndex] as? AssistantDisplayBlock.TextBlock ?: continue
            val blockIsStreaming = isStreaming && blockIndex == displayBlocks.lastIndex
            val session = sessionForBlock(message.id, entry, blockIndex)
            prepareFrameSessionChecks++
            val blockBudget =
                if (blockIsStreaming && session.hasCommittedContent) {
                    minOf(budget, streamingCap)
                } else {
                    budget
                }
            session.requestBlocks(
                markdown = block.text,
                isStreaming = blockIsStreaming,
                maxSyncChars = blockBudget,
            )
            budget = (budget - session.lastSyncWorkChars).coerceAtLeast(0)
            if (session.hasPendingLaunch) {
                session.launchIfNeeded()
            }
            if (allCommittedAndIdle && !session.isCommittedAndIdle(block.text, false)) {
                allCommittedAndIdle = false
            }
        }
        entry.preparedComplete = allCommittedAndIdle
        return budget
    }

    private fun displayBlockEntryFor(message: ChatMessage): CachedDisplayBlocks {
        val cached = displayBlockCache[message.id]
        if (cached != null && cached.matchesFast(message)) {
            cached.lastMessageRef = message
            return cached
        }
        val computed = buildAssistantDisplayBlocks(message)
        val entry =
            CachedDisplayBlocks(
                text = message.text,
                segments = message.segments,
                toolCalls = message.toolCalls,
                blocks = computed,
                lastMessageRef = message,
            )
        displayBlockCache[message.id] = entry
        if (cached == null) {
            invalidateRetainedMessageIds()
        }
        return entry
    }

    private fun sessionForBlock(
        messageId: String,
        entry: CachedDisplayBlocks,
        blockIndex: Int,
    ): AsyncMarkdownSession {
        val cached = entry.textSessions[blockIndex]
        if (cached != null) return cached
        val beforeCount = parseStore.sessionCount
        val session = parseStore.sessionFor("$messageId:text:$blockIndex")
        if (parseStore.sessionCount != beforeCount) {
            invalidateRetainedMessageIds()
        }
        entry.textSessions[blockIndex] = session
        return session
    }

    private fun invalidateRetainedMessageIds() {
        lastRetainedMessageIds = null
        lastRetainedMessageIdList = null
    }

    private fun evictInactiveMessagesIfNeeded(messages: List<ChatMessage>) {
        if (matchesRetainedIdList(messages)) return
        val activeIds = HashSet<String>(messages.size)
        val idList = ArrayList<String>(messages.size)
        for (i in messages.indices) {
            val id = messages[i].id
            activeIds.add(id)
            idList.add(id)
        }
        lastRetainedMessageIdList = idList
        if (activeIds == lastRetainedMessageIds) return
        lastRetainedMessageIds = activeIds
        evictInactiveMessages(activeIds)
    }

    private fun matchesRetainedIdList(messages: List<ChatMessage>): Boolean {
        val prev = lastRetainedMessageIdList ?: return false
        if (prev.size != messages.size) return false
        for (i in messages.indices) {
            val id = messages[i].id
            val prevId = prev[i]
            if (id !== prevId && id != prevId) return false
        }
        return true
    }

    private fun evictInactiveMessages(activeMessageIds: Set<String>) {
        messageEvictionCount++
        if (displayBlockCache.isNotEmpty()) {
            displayBlockCache.keys.retainAll(activeMessageIds)
        }
        parseStore.retainKeys { key -> key.substringBefore(':') in activeMessageIds }
        feedItemCache.retainMessages(activeMessageIds)
    }

    private class CachedDisplayBlocks(
        val text: String,
        val segments: List<MessageSegment>,
        val toolCalls: List<ToolCallItem>,
        val blocks: List<AssistantDisplayBlock>,
        var lastMessageRef: ChatMessage? = null,
        var preparedComplete: Boolean = false,
        val textSessions: Array<AsyncMarkdownSession?> = arrayOfNulls(blocks.size),
    ) {
        fun matches(message: ChatMessage): Boolean =
            text == message.text && segments == message.segments && toolCalls == message.toolCalls

        fun matchesFast(message: ChatMessage): Boolean =
            lastMessageRef === message || matches(message)

        fun isPreparedFor(message: ChatMessage): Boolean = preparedComplete && matchesFast(message)
    }
}

private fun filterPendingFeedMessages(
    pendingOutgoing: List<PendingOutgoingMessage>,
): List<PendingOutgoingMessage> {
    if (pendingOutgoing.isEmpty()) return emptyList()
    var filtered: ArrayList<PendingOutgoingMessage>? = null
    for (i in pendingOutgoing.indices) {
        val item = pendingOutgoing[i]
        if (item.target == OutgoingTarget.MESSAGE) {
            val list =
                filtered
                    ?: ArrayList<PendingOutgoingMessage>(pendingOutgoing.size).also {
                        filtered = it
                    }
            list.add(item)
        }
    }
    return filtered ?: emptyList()
}

private fun matchesFeedInputs(
    prev: ChatFeedInput,
    prevPendingFeed: List<PendingOutgoingMessage>,
    next: ChatFeedInput,
    nextPendingFeed: List<PendingOutgoingMessage>,
): Boolean {
    if (prev.tabContext != next.tabContext) return false
    if (prev.messages !== next.messages && prev.messages != next.messages) return false
    if (prevPendingFeed !== nextPendingFeed && prevPendingFeed != nextPendingFeed) return false
    if (prev.tabArtifacts !== next.tabArtifacts && prev.tabArtifacts != next.tabArtifacts) {
        return false
    }
    return prev.throughput === next.throughput || prev.throughput == next.throughput
}

/**
 * Per-tab bundle of its Compose-free [ChatTabFeedPipeline] and UI-derived [MarkdownRenderCache].
 */
@Stable
internal class ChatTabFeedEntry(
    val pipeline: ChatTabFeedPipeline,
    val renderCache: MarkdownRenderCache = MarkdownRenderCache(),
) {
    fun close() {
        pipeline.close()
        renderCache.clear()
    }
}

/**
 * ViewModel-scoped bounded LRU store owning per-tab [ChatTabFeedPipeline] and [MarkdownRenderCache]
 * instances outside the Compose lifecycle.
 *
 * Surviving route changes (Settings, Connect), tab switches, and Chat ↔ PTY transitions preserves
 * parsed Markdown, built feed items, inline spans, code chips, table column widths, and horizontal
 * scroll offsets until a tab is closed, evicted by the 6-tab LRU cap, the host changes, or
 * `MainViewModel.onCleared()` calls [close].
 */
@Stable
class ChatFeedStore
internal constructor(
    private val scope: CoroutineScope,
    private val ownerDispatcher: CoroutineDispatcher? = null,
    private val parseDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val syncThresholdChars: Int = DEFAULT_SYNC_PARSE_THRESHOLD_CHARS,
    private val maxTabs: Int = DEFAULT_MAX_CACHED_TABS,
    private val streamingSyncThresholdChars: Int =
        minOf(syncThresholdChars, DEFAULT_STREAMING_SYNC_PARSE_THRESHOLD_CHARS),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : AutoCloseable {
    init {
        require(maxTabs > 0) { "maxTabs must be positive" }
    }

    private var closed: Boolean = false
    private var observeJob: Job? = null
    private var tabObserverJob: Job? = null
    private var throughputExpiryJob: Job? = null

    private var observedChromeState: StateFlow<WorkspaceChromeState>? = null
    private var observedTabStoreFor: ((String) -> TabStore?)? = null
    private var observedTabId: String? = null
    private var observedTabStore: TabStore? = null

    private var lastEndpoint: Pair<String, Int>? = null
    private var lastTabsRef: List<TabRecord>? = null
    private var lastThroughputRates: List<ModelThroughput>? = null
    private var lastThroughputAgent: AgentKind? = null
    private var lastEffectiveNowMs: Long = 0L
    private var scheduledThroughputExpiryMs: Long? = null
    private var cachedThroughputLabels: Map<String, String> = emptyMap()

    private val _activeFeed = MutableStateFlow(ActiveChatFeedState.Empty)
    internal val activeFeed: StateFlow<ActiveChatFeedState> = _activeFeed.asStateFlow()

    private val entries =
        object : LinkedHashMap<String, ChatTabFeedEntry>(maxTabs + 1, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, ChatTabFeedEntry>?,
            ): Boolean {
                if (size <= maxTabs) return false
                eldest?.value?.close()
                return true
            }
        }

    internal val cachedTabCount: Int
        get() = entries.size

    /**
     * Subscribes to [chromeState] and the active tab's live [TabStore] flows so [activeFeed] stays
     * updated outside Compose composition without running parses inside `WorkspaceStore.stateLock`.
     */
    internal fun observeWorkspace(
        chromeState: StateFlow<WorkspaceChromeState>,
        tabStoreFor: (String) -> TabStore?,
    ) {
        if (closed) return
        observeJob?.cancel()
        detachActiveTabObserver()
        cancelThroughputExpiry()
        observedChromeState = chromeState
        observedTabStoreFor = tabStoreFor
        observeJob =
            scope.launch(ownerDispatcher ?: EmptyCoroutineContext) {
                chromeState.collect { chrome -> applyChromeState(chrome) }
            }
    }

    /**
     * Synchronously reconciles [activeFeed] with the latest observed workspace state on the owner
     * thread (called after `selectTab`, `deleteTab`, `closeFinishedTabs`, and offline benchmark
     * state loads once `WorkspaceStore.stateLock` has been released).
     */
    internal fun syncNow() {
        if (closed) return
        val chrome = observedChromeState?.value ?: return
        applyChromeState(chrome)
    }

    internal fun entryFor(tabId: String): ChatTabFeedEntry {
        entries[tabId]?.let {
            return it
        }
        lateinit var created: ChatTabFeedEntry
        val pipeline =
            ChatTabFeedPipeline(
                tabId = tabId,
                scope = scope,
                parseDispatcher = parseDispatcher,
                syncThresholdChars = syncThresholdChars,
                streamingSyncThresholdChars = streamingSyncThresholdChars,
                ownerDispatcher = ownerDispatcher,
                onSnapshotPublished = { snapshot ->
                    if (!closed && observedTabId == tabId) {
                        _activeFeed.value =
                            ActiveChatFeedState(
                                tabId = tabId,
                                snapshot = snapshot,
                                renderCache = created.renderCache,
                                selectionBlocksLookup = created.pipeline.selectionBlocksLookup,
                            )
                    }
                },
            )
        created = ChatTabFeedEntry(pipeline = pipeline)
        entries[tabId] = created
        return created
    }

    internal fun pipelineFor(tabId: String): ChatTabFeedPipeline = entryFor(tabId).pipeline

    internal fun renderCacheFor(tabId: String): MarkdownRenderCache = entryFor(tabId).renderCache

    internal fun existingEntryOrNull(tabId: String): ChatTabFeedEntry? = entries[tabId]

    /** Direct update helper for tests driving a specific tab without a full workspace observer. */
    internal fun updateTab(input: ChatFeedInput): ActiveChatFeedState {
        if (closed) return ActiveChatFeedState.Empty
        val tabId = input.tabContext.tabId
        observedTabId = tabId
        val entry = entryFor(tabId)
        val snapshot = entry.pipeline.update(input)
        val state =
            ActiveChatFeedState(
                tabId = tabId,
                snapshot = snapshot,
                renderCache = entry.renderCache,
                selectionBlocksLookup = entry.pipeline.selectionBlocksLookup,
            )
        _activeFeed.value = state
        return state
    }

    internal fun removeTab(tabId: String) {
        entries.remove(tabId)?.close()
        if (observedTabId == tabId) {
            detachActiveTabObserver()
            cancelThroughputExpiry()
            _activeFeed.value = ActiveChatFeedState.Empty
        }
    }

    internal fun retainTabs(activeTabIds: Set<String>) {
        retainTabsInternal(activeTabIds, resetActiveFeedIfRemoved = true)
    }

    private fun retainTabsInternal(
        activeTabIds: Set<String>,
        resetActiveFeedIfRemoved: Boolean,
    ) {
        if (entries.isEmpty()) return
        val iter = entries.iterator()
        while (iter.hasNext()) {
            val (tabId, entry) = iter.next()
            if (tabId !in activeTabIds) {
                entry.close()
                iter.remove()
            }
        }
        if (observedTabId != null && observedTabId !in activeTabIds) {
            detachActiveTabObserver()
            cancelThroughputExpiry()
            if (resetActiveFeedIfRemoved) {
                _activeFeed.value = ActiveChatFeedState.Empty
            }
        }
    }

    override fun close() {
        closed = true
        observeJob?.cancel()
        observeJob = null
        detachActiveTabObserver()
        cancelThroughputExpiry()
        observedChromeState = null
        observedTabStoreFor = null
        lastEndpoint = null
        lastTabsRef = null
        lastEffectiveNowMs = 0L
        clearAllEntries()
        _activeFeed.value = ActiveChatFeedState.Empty
    }

    private fun applyChromeState(chrome: WorkspaceChromeState) {
        if (closed) return
        handleHostEndpointChange(chrome.config)
        pruneClosedTabsIfChanged(chrome.tabs)
        val activeTab = chrome.activeTab
        if (activeTab == null || activeTab.isPtyShell) {
            detachActiveTabObserver()
            cancelThroughputExpiry()
            _activeFeed.value = ActiveChatFeedState.Empty
            return
        }
        if (chrome.throughput !== lastThroughputRates || activeTab.agent != lastThroughputAgent) {
            lastThroughputRates = chrome.throughput
            lastThroughputAgent = activeTab.agent
            refreshThroughput(chrome.throughput, activeTab.agent, minNowMs = 0L)
        }
        val currentTabStore = observedTabStoreFor?.invoke(activeTab.id)
        if (observedTabId != activeTab.id || observedTabStore !== currentTabStore) {
            attachTabStoreObserver(activeTab.id, currentTabStore)
        }
        rebuildActiveTabNow(chromeOverride = chrome)
    }

    private fun handleHostEndpointChange(config: ConnectionConfig) {
        val nextEndpoint = endpointOf(config)
        val prevEndpoint = lastEndpoint
        if (prevEndpoint != null && nextEndpoint != null && prevEndpoint != nextEndpoint) {
            lastEndpoint = nextEndpoint
            detachActiveTabObserver()
            cancelThroughputExpiry()
            lastTabsRef = null
            lastEffectiveNowMs = 0L
            clearAllEntries()
        } else if (nextEndpoint != null) {
            lastEndpoint = nextEndpoint
        }
    }

    private fun pruneClosedTabsIfChanged(tabs: List<TabRecord>) {
        if (tabs === lastTabsRef) return
        lastTabsRef = tabs
        if (entries.isEmpty()) return
        val openTabIds = tabs.mapTo(HashSet(tabs.size)) { it.id }
        retainTabsInternal(openTabIds, resetActiveFeedIfRemoved = false)
    }

    private fun attachTabStoreObserver(tabId: String, tabStore: TabStore?) {
        tabObserverJob?.cancel()
        tabObserverJob = null
        observedTabId = tabId
        observedTabStore = tabStore
        if (tabStore == null) return
        tabObserverJob =
            scope.launch(ownerDispatcher ?: EmptyCoroutineContext) {
                launch { tabStore.messages.collect { rebuildActiveTabNow() } }
                launch { tabStore.pendingOutgoing.collect { rebuildActiveTabNow() } }
                launch { tabStore.artifacts.collect { rebuildActiveTabNow() } }
            }
    }

    private fun detachActiveTabObserver() {
        tabObserverJob?.cancel()
        tabObserverJob = null
        observedTabId = null
        observedTabStore = null
    }

    private fun cancelThroughputExpiry() {
        throughputExpiryJob?.cancel()
        throughputExpiryJob = null
        scheduledThroughputExpiryMs = null
        lastThroughputRates = null
        lastThroughputAgent = null
        cachedThroughputLabels = emptyMap()
    }

    private fun refreshThroughput(
        rates: List<ModelThroughput>,
        agent: AgentKind,
        minNowMs: Long,
    ) {
        val effectiveNow = maxOf(clockMs(), lastEffectiveNowMs, minNowMs)
        lastEffectiveNowMs = effectiveNow
        val formatted = formatThroughputLabels(rates, agent, effectiveNow)
        cachedThroughputLabels = formatted.labels
        val nextExpiry = formatted.nextExpiryMs
        if (nextExpiry == null) {
            throughputExpiryJob?.cancel()
            throughputExpiryJob = null
            scheduledThroughputExpiryMs = null
            return
        }
        if (scheduledThroughputExpiryMs == nextExpiry && throughputExpiryJob?.isActive == true) {
            return
        }
        throughputExpiryJob?.cancel()
        scheduledThroughputExpiryMs = nextExpiry
        val delayMs = (nextExpiry - effectiveNow).coerceAtLeast(0L)
        throughputExpiryJob =
            scope.launch(ownerDispatcher ?: EmptyCoroutineContext) {
                delay(delayMs)
                if (throughputExpiryJob === coroutineContext[Job]) {
                    throughputExpiryJob = null
                }
                if (closed) return@launch
                scheduledThroughputExpiryMs = null
                val chrome = observedChromeState?.value ?: return@launch
                val tab = chrome.activeTab
                if (tab == null || tab.isPtyShell) return@launch
                lastThroughputRates = chrome.throughput
                lastThroughputAgent = tab.agent
                refreshThroughput(chrome.throughput, tab.agent, minNowMs = nextExpiry)
                rebuildActiveTabNow(chromeOverride = chrome)
            }
    }

    private fun rebuildActiveTabNow(chromeOverride: WorkspaceChromeState? = null) {
        if (closed) return
        val chrome = chromeOverride ?: observedChromeState?.value ?: return
        val activeTab = chrome.activeTab
        if (activeTab == null || activeTab.isPtyShell) return
        val tabStore = observedTabStoreFor?.invoke(activeTab.id)
        if (observedTabId != activeTab.id || observedTabStore !== tabStore) {
            attachTabStoreObserver(activeTab.id, tabStore)
        }
        val input =
            ChatFeedInput.fromTab(
                tab = activeTab,
                agentLabel = activeTab.agentLabel(chrome.serverInfo),
                messages = tabStore?.messages?.value.orEmpty(),
                pendingOutgoing = tabStore?.pendingOutgoing?.value.orEmpty(),
                tabArtifacts = tabStore?.artifacts?.value.orEmpty(),
                throughput = cachedThroughputLabels,
                useLiveStatusDetailFlow = true,
            )
        val entry = entryFor(activeTab.id)
        val snapshot = entry.pipeline.update(input)
        _activeFeed.value =
            ActiveChatFeedState(
                tabId = activeTab.id,
                snapshot = snapshot,
                renderCache = entry.renderCache,
                selectionBlocksLookup = entry.pipeline.selectionBlocksLookup,
            )
    }

    private fun clearAllEntries() {
        for (entry in entries.values) {
            entry.close()
        }
        entries.clear()
    }

    private fun endpointOf(config: ConnectionConfig): Pair<String, Int>? =
        config.host.trim().takeIf { it.isNotEmpty() }?.let { it to config.port }

    companion object {
        private const val DEFAULT_MAX_CACHED_TABS = 6
    }
}
