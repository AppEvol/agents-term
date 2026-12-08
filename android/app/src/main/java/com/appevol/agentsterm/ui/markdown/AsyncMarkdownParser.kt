package com.appevol.agentsterm.ui.markdown

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import com.appevol.agentsterm.data.AssistantDisplayBlock
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageSegment
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.buildAssistantDisplayBlocks
import com.appevol.agentsterm.trace.AppTrace
import com.appevol.agentsterm.trace.appTrace
import com.appevol.agentsterm.ui.chat.ChatFeedItemCache
import java.util.LinkedHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Maximum estimated parse work (in characters) handled synchronously on the UI thread for exact
 * first-frame height and zero frame lag. Larger static documents and large growing streaming tails
 * are dispatched off the UI thread with latest-wins coalescing and monotonic revisions.
 */
internal const val DEFAULT_SYNC_PARSE_THRESHOLD_CHARS = 4_096

/**
 * Tighter synchronous character budget applied while a message is actively streaming.
 *
 * O(1) open-fence appends estimate only the newly appended delta line (typically < 100 chars), so
 * they stay synchronous with zero latency, while large non-fence streaming tails (e.g., growing
 * tables or long lists) dispatch off the UI thread onto [LocalMarkdownParseDispatcher].
 */
internal const val DEFAULT_STREAMING_SYNC_PARSE_THRESHOLD_CHARS = 768

/**
 * Dispatcher used for off-UI-thread Markdown parsing. Defaults to [Dispatchers.Default]; tests can
 * override it to drive background parses deterministically.
 */
internal val LocalMarkdownParseDispatcher =
    staticCompositionLocalOf<CoroutineDispatcher> {
        Dispatchers.Default
    }

/**
 * Threshold (in estimated parse chars) below which Markdown parses synchronously; tests can set
 * this to `0` to force all non-empty parses onto [LocalMarkdownParseDispatcher].
 */
internal val LocalMarkdownSyncParseThreshold = staticCompositionLocalOf {
    DEFAULT_SYNC_PARSE_THRESHOLD_CHARS
}

internal data class MarkdownParseRequest(
    val revision: Long,
    val markdown: String,
    val isStreaming: Boolean,
)

/**
 * Coordinates synchronous small/O(1) parses with off-UI-thread parsing on [parseDispatcher] for
 * large static documents and large growing streaming blocks.
 *
 * Ownership of the underlying [StreamingMarkdownState] is strictly single-owner without blocking
 * locks on the UI thread:
 * - While [workerActive] is `false`, only the UI thread reads or mutates [state].
 * - While [workerActive] is `true`, only the single background drain coroutine mutates [state], and
 *   incoming updates coalesce into [pendingRequest] (latest-wins) with monotonic revisions.
 *
 * Composition calls [requestBlocks] (side-effect free); callers invoke [launchIfNeeded] from a
 * [SideEffect] so coroutine launches never happen during an uncommitted composition.
 */
internal class AsyncMarkdownSession(
    private val scope: CoroutineScope,
    private val parseDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val syncThresholdChars: Int = DEFAULT_SYNC_PARSE_THRESHOLD_CHARS,
    private val onAsyncCommit: (List<MdBlock>) -> Unit = {},
    private val streamingSyncThresholdChars: Int =
        minOf(syncThresholdChars, DEFAULT_STREAMING_SYNC_PARSE_THRESHOLD_CHARS),
) {
    private val state = StreamingMarkdownState()
    private val latestRevision = AtomicLong(0L)
    private val pendingRequest = AtomicReference<MarkdownParseRequest?>(null)

    private var workerActive: Boolean = false
    private var needsWorkerLaunch: Boolean = false
    private var workerJob: Job? = null

    private var requestedRevision: Long = -1L
    private var requestedMarkdown: String = ""
    private var requestedStreaming: Boolean = false

    private var committedRevision: Long = 0L
    private var committedMarkdown: String = ""
    private var committedStreaming: Boolean = false
    private var committedBlocks: List<MdBlock> = emptyList()

    /** Number of background parse dispatches triggered by this session; exposed for tests. */
    internal var asyncDispatchCount: Int = 0
        private set

    /** Estimated chars parsed synchronously by the most recent [requestBlocks] call. */
    internal var lastSyncWorkChars: Int = 0
        private set

    /** Whether a background drain worker needs to be launched on the next [launchIfNeeded] call. */
    internal val hasPendingLaunch: Boolean
        get() = needsWorkerLaunch && !workerActive

    /** Whether this session already has committed content from an earlier parse. */
    internal val hasCommittedContent: Boolean
        get() = committedMarkdown.isNotEmpty()

    val blocks: List<MdBlock>
        get() = committedBlocks

    /**
     * Returns blocks for `(markdown, isStreaming)`.
     *
     * Initial renders (up to [syncThresholdChars]), small streaming tails, and O(1) open-fence
     * appends run synchronously when no worker is active and fit within [maxSyncChars]. Larger
     * streaming non-fence re-parses (beyond [streamingSyncThresholdChars]) and large initial docs
     * queue a latest-wins async request and return the most recently committed blocks until the
     * background parse completes.
     */
    fun requestBlocks(
        markdown: String,
        isStreaming: Boolean,
        maxSyncChars: Int =
            if (isStreaming && hasCommittedContent) {
                streamingSyncThresholdChars
            } else {
                syncThresholdChars
            },
    ): List<MdBlock> {
        lastSyncWorkChars = 0
        if (isCommittedAndIdle(markdown, isStreaming)) {
            return committedBlocks
        }
        if (!workerActive) {
            val estimatedChars =
                if (markdown.isEmpty()) 0 else state.estimatedWorkChars(markdown, isStreaming)
            if (markdown.isEmpty() || estimatedChars <= maxSyncChars) {
                val rev = latestRevision.incrementAndGet()
                val result = state.update(markdown, isStreaming)
                pendingRequest.set(null)
                needsWorkerLaunch = false
                requestedRevision = rev
                requestedMarkdown = markdown
                requestedStreaming = isStreaming
                committedRevision = rev
                committedMarkdown = markdown
                committedStreaming = isStreaming
                committedBlocks = result
                lastSyncWorkChars = estimatedChars
                return result
            }
        }
        if (hasMatchingInFlightRequest(markdown, isStreaming)) {
            if (!workerActive) {
                needsWorkerLaunch = true
            }
            return committedBlocks
        }
        val rev = latestRevision.incrementAndGet()
        requestedRevision = rev
        requestedMarkdown = markdown
        requestedStreaming = isStreaming
        pendingRequest.set(
            MarkdownParseRequest(
                revision = rev,
                markdown = markdown,
                isStreaming = isStreaming,
            ),
        )
        if (!workerActive) {
            needsWorkerLaunch = true
        }
        return committedBlocks
    }

    internal fun isCommittedAndIdle(markdown: String, isStreaming: Boolean): Boolean {
        if (workerActive || pendingRequest.get() != null) return false
        return isStreaming == committedStreaming &&
            (markdown === committedMarkdown || markdown == committedMarkdown)
    }

    private fun hasMatchingInFlightRequest(markdown: String, isStreaming: Boolean): Boolean {
        if (!workerActive && pendingRequest.get() == null) return false
        if (requestedRevision != latestRevision.get()) return false
        return requestedStreaming == isStreaming &&
            (requestedMarkdown === markdown || requestedMarkdown == markdown)
    }

    /**
     * Launches the single drain worker if [requestBlocks] queued async work. Call from
     * [SideEffect].
     */
    fun launchIfNeeded() {
        if (!needsWorkerLaunch || workerActive) return
        needsWorkerLaunch = false
        workerActive = true
        asyncDispatchCount++
        workerJob = scope.launch {
            try {
                drainPendingRequests()
            } finally {
                workerActive = false
                if (pendingRequest.get() != null) {
                    needsWorkerLaunch = true
                }
            }
        }
    }

    private suspend fun drainPendingRequests() {
        while (true) {
            val request = pendingRequest.getAndSet(null) ?: break
            if (request.revision < latestRevision.get()) continue
            val parsed =
                withContext(parseDispatcher) {
                    if (request.revision < latestRevision.get()) {
                        null
                    } else {
                        appTrace(AppTrace.ASYNC_MARKDOWN_BG_PARSE) {
                            state.update(request.markdown, request.isStreaming)
                        }
                    }
                } ?: continue
            if (request.revision >= committedRevision) {
                committedRevision = request.revision
                committedMarkdown = request.markdown
                committedStreaming = request.isStreaming
                committedBlocks = parsed
                onAsyncCommit(parsed)
            }
        }
    }

    fun cancel() {
        pendingRequest.set(null)
        needsWorkerLaunch = false
        requestedRevision = -1L
        requestedMarkdown = ""
        requestedStreaming = false
        workerJob?.cancel()
        workerJob = null
    }
}

/**
 * Parses [markdown] using [AsyncMarkdownSession] so small renders complete synchronously on frame 1
 * while large documents and large streaming blocks parse on [LocalMarkdownParseDispatcher].
 */
@Composable
internal fun rememberParsedMarkdownBlocks(
    markdown: String,
    isStreaming: Boolean,
): List<MdBlock> {
    val scope = rememberCoroutineScope()
    val dispatcher = LocalMarkdownParseDispatcher.current
    val syncThreshold = LocalMarkdownSyncParseThreshold.current
    var asyncCommitVersion by remember { mutableLongStateOf(0L) }
    val session =
        remember(scope, dispatcher, syncThreshold) {
            AsyncMarkdownSession(
                scope = scope,
                parseDispatcher = dispatcher,
                syncThresholdChars = syncThreshold,
                onAsyncCommit = { asyncCommitVersion++ },
            )
        }
    DisposableEffect(session) {
        onDispose { session.cancel() }
    }
    // Reading asyncCommitVersion subscribes this composition to background parse completions.
    val blocks =
        remember(session, markdown, isStreaming, asyncCommitVersion) {
            session.requestBlocks(markdown, isStreaming)
        }
    SideEffect {
        session.launchIfNeeded()
    }
    return blocks
}

/**
 * Per-tab cache of parsed Markdown blocks, assistant display blocks, and built inline
 * `AnnotatedString`s used by `ChatScreen` to virtualize top-level [MdBlock]s directly in the chat
 * `LazyColumn`.
 */
internal class ChatMarkdownCache(
    private val scope: CoroutineScope,
    private val parseDispatcher: CoroutineDispatcher,
    private val syncThresholdChars: Int = DEFAULT_SYNC_PARSE_THRESHOLD_CHARS,
    private val streamingSyncThresholdChars: Int =
        minOf(syncThresholdChars, DEFAULT_STREAMING_SYNC_PARSE_THRESHOLD_CHARS),
) {
    private val sessions = HashMap<String, AsyncMarkdownSession>()
    private val displayBlockCache = HashMap<String, CachedDisplayBlocks>()
    private val pendingLaunches = LinkedHashSet<AsyncMarkdownSession>()
    private var lastRetainedMessageIds: Set<String>? = null
    private var lastRetainedMessageIdList: List<String>? = null

    /**
     * Per-tab holder for UI-derived render caches (link routing, built inline `AnnotatedString`s,
     * code chips, table column widths, and shared horizontal scroll offsets).
     */
    val renderCache: MarkdownRenderCache = MarkdownRenderCache()

    /**
     * Per-tab LRU cache of built inline `AnnotatedString`s reused across scroll recycling and tab
     * switches.
     */
    val inlineTextCache: InlineTextCache
        get() = renderCache.inlineTextCache

    /**
     * Per-tab cache of built `ChatFeedItem` lists (per settled message and per frozen `MdBlock` in
     * streaming messages) so streaming deltas reuse immutable feed items without re-allocating.
     */
    internal val feedItemCache: ChatFeedItemCache =
        ChatFeedItemCache(onNewMessageCached = ::invalidateRetainedMessageIds)

    /** Monotonic Compose state bumped whenever an off-UI parse finishes and commits. */
    var commitVersion by mutableLongStateOf(0L)
        private set

    /** Number of committed idle messages fast-skipped by [prepareFrame]; exposed for tests. */
    internal var prepareFrameFastSkipCount: Int = 0
        private set

    /** Number of per-block session requests executed by [prepareFrame]; exposed for tests. */
    internal var prepareFrameSessionChecks: Int = 0
        private set

    /** Number of eviction passes performed by [flushPending]; exposed for tests. */
    internal var flushPendingEvictionCount: Int = 0
        private set

    internal fun isMessagePreparedComplete(message: ChatMessage): Boolean {
        if (message.status == MessageStatus.STREAMING) return false
        val entry = displayBlockCache[message.id] ?: return false
        return entry.isPreparedFor(message)
    }

    private fun invalidateRetainedMessageIds() {
        lastRetainedMessageIds = null
        lastRetainedMessageIdList = null
    }

    fun displayBlocksFor(message: ChatMessage): List<AssistantDisplayBlock> =
        displayBlockEntryFor(message).blocks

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
        val session = sessionFor("$messageId:text:$blockIndex")
        entry.textSessions[blockIndex] = session
        return session
    }

    /**
     * Pre-warms uncached segments from newest to oldest within a single per-frame synchronous
     * character budget ([syncThresholdChars], capped to [streamingSyncThresholdChars] for active
     * streaming tails). Already-committed idle messages are fast-skipped without allocating keys or
     * re-checking their sessions, and older off-screen history overflows onto [parseDispatcher]
     * instead of stalling a tab switch on the UI thread.
     */
    fun prepareFrame(messages: List<ChatMessage>) {
        appTrace(AppTrace.CHAT_MARKDOWN_PREPARE_FRAME) {
            var remainingBudget = syncThresholdChars.coerceAtLeast(0)
            val streamingCap = streamingSyncThresholdChars.coerceAtLeast(0)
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
                pendingLaunches.add(session)
            }
            if (allCommittedAndIdle && !session.isCommittedAndIdle(block.text, false)) {
                allCommittedAndIdle = false
            }
        }
        entry.preparedComplete = allCommittedAndIdle
        return budget
    }

    fun textBlocksFor(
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
            val blocks = session.requestBlocks(markdown, isStreaming, maxSyncChars)
            if (session.hasPendingLaunch) {
                pendingLaunches.add(session)
            }
            return blocks
        }
        return blocksFor("${message.id}:text:$blockIndex", markdown, isStreaming, maxSyncChars)
    }

    fun blocksFor(
        key: String,
        markdown: String,
        isStreaming: Boolean,
        maxSyncChars: Int? = null,
    ): List<MdBlock> {
        val session = sessionFor(key)
        val blocks =
            if (maxSyncChars != null) {
                session.requestBlocks(markdown, isStreaming, maxSyncChars)
            } else {
                session.requestBlocks(markdown, isStreaming)
            }
        if (session.hasPendingLaunch) {
            pendingLaunches.add(session)
        }
        return blocks
    }

    private fun sessionFor(key: String): AsyncMarkdownSession =
        sessions.getOrPut(key) {
            invalidateRetainedMessageIds()
            AsyncMarkdownSession(
                scope = scope,
                parseDispatcher = parseDispatcher,
                syncThresholdChars = syncThresholdChars,
                onAsyncCommit = { commitVersion++ },
                streamingSyncThresholdChars = streamingSyncThresholdChars,
            )
        }

    /**
     * Launches queued background parses and evicts caches for removed messages without allocating a
     * [HashSet] when the message ID sequence is unchanged across streaming deltas. Call from
     * [SideEffect].
     */
    fun flushPending(messages: List<ChatMessage>) {
        launchPendingSessions()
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

    /**
     * Launches queued background parses and evicts sessions for removed messages. Call from
     * [SideEffect].
     */
    fun flushPending(activeMessageIds: Set<String>) {
        launchPendingSessions()
        if (activeMessageIds == lastRetainedMessageIds) return
        lastRetainedMessageIds = activeMessageIds.toSet()
        lastRetainedMessageIdList = null
        evictInactiveMessages(activeMessageIds)
    }

    private fun launchPendingSessions() {
        if (pendingLaunches.isNotEmpty()) {
            for (session in pendingLaunches) {
                session.launchIfNeeded()
            }
            pendingLaunches.clear()
        }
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
        flushPendingEvictionCount++
        if (displayBlockCache.isNotEmpty()) {
            displayBlockCache.keys.retainAll(activeMessageIds)
        }
        if (sessions.isNotEmpty()) {
            val iter = sessions.iterator()
            while (iter.hasNext()) {
                val (key, session) = iter.next()
                val msgId = key.substringBefore(':')
                if (msgId !in activeMessageIds) {
                    session.cancel()
                    iter.remove()
                }
            }
        }
        feedItemCache.retainMessages(activeMessageIds)
    }

    /** Cancels in-flight background parses and clears per-tab feed and UI-derived render caches. */
    fun cancelAll() {
        pendingLaunches.clear()
        invalidateRetainedMessageIds()
        for (entry in displayBlockCache.values) {
            entry.preparedComplete = false
        }
        for (session in sessions.values) {
            session.cancel()
        }
        feedItemCache.clear()
        renderCache.clear()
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

/**
 * Bounded LRU store retaining [ChatMarkdownCache] across tab switches so returning to a recently
 * viewed tab reuses parsed Markdown blocks and built inline `AnnotatedString`s without re-parsing.
 */
internal class ChatMarkdownCacheStore(
    private val scope: CoroutineScope,
    private val parseDispatcher: CoroutineDispatcher,
    private val syncThresholdChars: Int = DEFAULT_SYNC_PARSE_THRESHOLD_CHARS,
    private val maxTabs: Int = DEFAULT_MAX_CACHED_TABS,
    private val streamingSyncThresholdChars: Int =
        minOf(syncThresholdChars, DEFAULT_STREAMING_SYNC_PARSE_THRESHOLD_CHARS),
) {
    private val caches =
        object : LinkedHashMap<String, ChatMarkdownCache>(maxTabs + 1, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, ChatMarkdownCache>?,
            ): Boolean {
                if (size <= maxTabs) return false
                eldest?.value?.cancelAll()
                return true
            }
        }

    fun cacheFor(tabId: String): ChatMarkdownCache =
        caches.getOrPut(tabId) {
            ChatMarkdownCache(
                scope = scope,
                parseDispatcher = parseDispatcher,
                syncThresholdChars = syncThresholdChars,
                streamingSyncThresholdChars = streamingSyncThresholdChars,
            )
        }

    fun retainTabs(activeTabIds: Set<String>) {
        val iter = caches.iterator()
        while (iter.hasNext()) {
            val (tabId, cache) = iter.next()
            if (tabId !in activeTabIds) {
                cache.cancelAll()
                iter.remove()
            }
        }
    }

    fun cancelAll() {
        for (cache in caches.values) {
            cache.cancelAll()
        }
        caches.clear()
    }

    internal val cachedTabCount: Int
        get() = caches.size

    companion object {
        private const val DEFAULT_MAX_CACHED_TABS = 6
    }
}

/** Workspace-scoped [ChatMarkdownCacheStore] so switching tabs preserves parsed Markdown caches. */
internal val LocalChatMarkdownCacheStore =
    staticCompositionLocalOf<ChatMarkdownCacheStore?> { null }
