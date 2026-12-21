package com.appevol.agentsterm.ui.chat

import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.platform.LocalDensity
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.ToolCallStatus
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal const val SCROLL_TO_BOTTOM_THRESHOLD_DP = 180f
internal const val BOTTOM_SENTINEL_ESTIMATE_DP = 17f
internal const val OFFSCREEN_ITEM_FALLBACK_DP = 64f

private const val SCROLL_INDEX_MASK = 0x3FFF_FFFFL
private const val SCROLL_OFFSET_MASK = 0x3FFF_FFFFL
private const val SCROLL_OFFSET_SHIFT = 30
private const val SCROLL_CAN_FORWARD_BIT = 1L shl 60
private const val SCROLL_IN_PROGRESS_BIT = 1L shl 61

/**
 * Estimates how many pixels of content remain below the visible bottom edge of a `LazyColumn`,
 * combining the visible tail overflow with previously measured offscreen item heights (or fallback
 * estimates for unseen items).
 */
internal fun estimateDistanceFromBottomPx(
    visibleItems: List<LazyListItemInfo>,
    totalItemsCount: Int,
    viewportEndOffset: Int,
    afterContentPadding: Int,
    measuredItemSizesPx: Map<Int, Int>,
    sentinelEstimatePx: Int,
    fallbackItemPx: Int,
): Int {
    if (totalItemsCount <= 0 || visibleItems.isEmpty()) return 0
    val lastVisible = visibleItems.last()
    val viewportBottom = viewportEndOffset - afterContentPadding
    var distancePx = ((lastVisible.offset + lastVisible.size) - viewportBottom).coerceAtLeast(0)
    val lastIndex = totalItemsCount - 1
    for (idx in (lastVisible.index + 1)..lastIndex) {
        distancePx +=
            measuredItemSizesPx[idx] ?: if (idx == lastIndex) sentinelEstimatePx else fallbackItemPx
    }
    return distancePx
}

/** Packs LazyList scroll metrics into a single unboxed [Long] to avoid per-frame allocations. */
internal fun packScrollSnapshot(
    firstVisibleItemIndex: Int,
    firstVisibleItemScrollOffset: Int,
    canScrollForward: Boolean,
    isScrollInProgress: Boolean,
): Long {
    val idx = firstVisibleItemIndex.toLong().coerceAtLeast(0L) and SCROLL_INDEX_MASK
    val off = firstVisibleItemScrollOffset.toLong().coerceAtLeast(0L) and SCROLL_OFFSET_MASK
    var packed = idx or (off shl SCROLL_OFFSET_SHIFT)
    if (canScrollForward) packed = packed or SCROLL_CAN_FORWARD_BIT
    if (isScrollInProgress) packed = packed or SCROLL_IN_PROGRESS_BIT
    return packed
}

internal fun unpackScrollIndex(packed: Long): Int = (packed and SCROLL_INDEX_MASK).toInt()

internal fun unpackScrollOffset(packed: Long): Int =
    ((packed ushr SCROLL_OFFSET_SHIFT) and SCROLL_OFFSET_MASK).toInt()

internal fun unpackCanScrollForward(packed: Long): Boolean =
    (packed and SCROLL_CAN_FORWARD_BIT) != 0L

internal fun unpackIsScrollInProgress(packed: Long): Boolean =
    (packed and SCROLL_IN_PROGRESS_BIT) != 0L

@Stable
internal class ChatAutoScrollState(
    private val listState: LazyListState,
    private val scope: CoroutineScope,
    initialFeedItemCount: Int,
    initialHasMessages: Boolean,
    initialIsStreaming: Boolean,
    density: Float = 1f,
    private val autoScrollPinnedState: MutableState<Boolean> = mutableStateOf(true),
) {
    private val scrollToBottomThresholdPx = (SCROLL_TO_BOTTOM_THRESHOLD_DP * density).roundToInt()
    private val sentinelEstimatePx = (BOTTOM_SENTINEL_ESTIMATE_DP * density).roundToInt()
    private val fallbackItemPx = (OFFSCREEN_ITEM_FALLBACK_DP * density).roundToInt()
    private val measuredItemSizesPx = HashMap<Int, Int>()
    private var trackedFirstMessageId: String? = null

    var autoScrollPinned by autoScrollPinnedState
    var isProgrammaticScroll: Boolean = false
    var isAnimatingScrollToBottom by mutableStateOf(false)
    var sendGeneration: Int = 0
    private var manualScrollJob: Job? = null
    private var manualScrollGeneration: Int = 0

    internal val autoScrollChannel = Channel<Unit>(Channel.CONFLATED)
    internal var latestFeedItemCount: Int = initialFeedItemCount

    private var hasMessages by mutableStateOf(initialHasMessages)
    private var isStreaming by mutableStateOf(initialIsStreaming)

    private var hasTrackedMetrics = false
    private var trackedMessageCount = 0
    private var trackedFeedItemCount = 0
    private var trackedMarkdownCommitVersion = 0L
    private var trackedLastMessageId: String? = null
    private var trackedLastTextLength = 0
    private var trackedLastThinkingLength = 0
    private var trackedLastToolCount = 0
    private var trackedLastToolStatus: ToolCallStatus? = null
    private var trackedLastSegmentCount = 0
    private var trackedLastSegmentTextLength = 0
    private var trackedLastStatus: MessageStatus? = null
    private var trackedLastExitCode: Int? = null
    private var trackedHasError = false
    private var trackedDeniedActionCount = 0
    private var trackedLastArtifactCount = 0
    private var trackedTabArtifactCount = 0
    private var trackedSendGeneration = 0

    val nestedScrollConnection: NestedScrollConnection =
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                // Dragging downward (available.y > 0) scrolls up toward earlier messages.
                if (available.y > 0f && source == NestedScrollSource.UserInput) {
                    autoScrollPinned = false
                }
                return Offset.Zero
            }
        }

    val showScrollToBottom: Boolean by derivedStateOf {
        val eligible =
            hasMessages && !isAnimatingScrollToBottom && (!autoScrollPinned || !isStreaming)
        if (!eligible || !listState.canScrollForward) {
            false
        } else {
            val layoutInfo = listState.layoutInfo
            estimateDistanceFromBottomPx(
                visibleItems = layoutInfo.visibleItemsInfo,
                totalItemsCount = layoutInfo.totalItemsCount,
                viewportEndOffset = layoutInfo.viewportEndOffset,
                afterContentPadding = layoutInfo.afterContentPadding,
                measuredItemSizesPx = measuredItemSizesPx,
                sentinelEstimatePx = sentinelEstimatePx,
                fallbackItemPx = fallbackItemPx,
            ) >= scrollToBottomThresholdPx
        }
    }

    internal fun recordVisibleItemSizes(layoutInfo: LazyListLayoutInfo) {
        val visible = layoutInfo.visibleItemsInfo
        for (i in visible.indices) {
            val info = visible[i]
            measuredItemSizesPx[info.index] = info.size
        }
        val total = layoutInfo.totalItemsCount
        if (measuredItemSizesPx.size > total) {
            measuredItemSizesPx.keys.removeAll { it >= total }
        }
    }

    fun onContentUpdated(
        messages: List<ChatMessage>,
        artifacts: List<HtmlArtifact>,
        feedItemCount: Int,
        markdownCommitVersion: Long,
    ) {
        val firstMessageId = messages.firstOrNull()?.id
        if (trackedFirstMessageId != firstMessageId) {
            trackedFirstMessageId = firstMessageId
            measuredItemSizesPx.clear()
        }
        val lastMessage = messages.lastOrNull()
        latestFeedItemCount = feedItemCount

        val nextHasMessages = messages.isNotEmpty()
        if (hasMessages != nextHasMessages) {
            hasMessages = nextHasMessages
        }
        val nextIsStreaming = lastMessage?.status == MessageStatus.STREAMING
        if (isStreaming != nextIsStreaming) {
            isStreaming = nextIsStreaming
        }

        val collectionChanged =
            updateCollectionMetrics(
                messageCount = messages.size,
                feedItemCount = feedItemCount,
                markdownCommitVersion = markdownCommitVersion,
                tabArtifactCount = artifacts.size,
            )
        val textChanged = updateLastMessageTextMetrics(lastMessage)
        val statusChanged = updateLastMessageStatusMetrics(lastMessage)
        val isFirstUpdate = !hasTrackedMetrics
        hasTrackedMetrics = true

        val metricsChanged = isFirstUpdate || collectionChanged || textChanged || statusChanged
        if (metricsChanged && feedItemCount > 0 && autoScrollPinned) {
            autoScrollChannel.trySend(Unit)
        }
    }

    private fun updateCollectionMetrics(
        messageCount: Int,
        feedItemCount: Int,
        markdownCommitVersion: Long,
        tabArtifactCount: Int,
    ): Boolean {
        var changed = false
        if (trackedMessageCount != messageCount) {
            trackedMessageCount = messageCount
            changed = true
        }
        if (trackedFeedItemCount != feedItemCount) {
            trackedFeedItemCount = feedItemCount
            changed = true
        }
        if (trackedMarkdownCommitVersion != markdownCommitVersion) {
            trackedMarkdownCommitVersion = markdownCommitVersion
            changed = true
        }
        if (trackedTabArtifactCount != tabArtifactCount) {
            trackedTabArtifactCount = tabArtifactCount
            changed = true
        }
        if (trackedSendGeneration != sendGeneration) {
            trackedSendGeneration = sendGeneration
            changed = true
        }
        return changed
    }

    private fun updateLastMessageTextMetrics(lastMessage: ChatMessage?): Boolean {
        val id = lastMessage?.id
        val textLength = lastMessage?.text?.length ?: 0
        val thinkingLength = lastMessage?.thinking?.length ?: 0
        val segmentCount = lastMessage?.segments?.size ?: 0
        val segmentTextLength = lastMessage?.segments?.lastOrNull()?.text?.length ?: 0
        var changed = false
        if (trackedLastMessageId != id) {
            trackedLastMessageId = id
            changed = true
        }
        if (trackedLastTextLength != textLength) {
            trackedLastTextLength = textLength
            changed = true
        }
        if (trackedLastThinkingLength != thinkingLength) {
            trackedLastThinkingLength = thinkingLength
            changed = true
        }
        if (trackedLastSegmentCount != segmentCount) {
            trackedLastSegmentCount = segmentCount
            changed = true
        }
        if (trackedLastSegmentTextLength != segmentTextLength) {
            trackedLastSegmentTextLength = segmentTextLength
            changed = true
        }
        return changed
    }

    private fun updateLastMessageStatusMetrics(lastMessage: ChatMessage?): Boolean {
        val toolCount = lastMessage?.toolCalls?.size ?: 0
        val toolStatus = lastMessage?.toolCalls?.lastOrNull()?.status
        val status = lastMessage?.status
        val exitCode = lastMessage?.exitCode
        val hasError = !lastMessage?.error.isNullOrBlank()
        val deniedActionCount = lastMessage?.deniedActions?.size ?: 0
        val artifactCount = lastMessage?.artifacts?.size ?: 0
        var changed = false
        if (trackedLastToolCount != toolCount) {
            trackedLastToolCount = toolCount
            changed = true
        }
        if (trackedLastToolStatus != toolStatus) {
            trackedLastToolStatus = toolStatus
            changed = true
        }
        if (trackedLastStatus != status) {
            trackedLastStatus = status
            changed = true
        }
        if (trackedLastExitCode != exitCode) {
            trackedLastExitCode = exitCode
            changed = true
        }
        if (trackedHasError != hasError) {
            trackedHasError = hasError
            changed = true
        }
        if (trackedDeniedActionCount != deniedActionCount) {
            trackedDeniedActionCount = deniedActionCount
            changed = true
        }
        if (trackedLastArtifactCount != artifactCount) {
            trackedLastArtifactCount = artifactCount
            changed = true
        }
        return changed
    }

    fun onUserSentMessage() {
        autoScrollPinned = true
        sendGeneration += 1
        if (latestFeedItemCount > 0) {
            autoScrollChannel.trySend(Unit)
        }
    }

    fun scrollToBottom() {
        val sentinelIndex = latestFeedItemCount
        if (sentinelIndex <= 0) return
        val generation = ++manualScrollGeneration
        manualScrollJob?.cancel()
        manualScrollJob = scope.launch {
            autoScrollPinned = true
            isProgrammaticScroll = true
            isAnimatingScrollToBottom = true
            try {
                listState.animateScrollToItem(sentinelIndex)
                if (autoScrollPinned && listState.canScrollForward) {
                    listState.scrollToItem(latestFeedItemCount)
                }
            } finally {
                if (manualScrollGeneration == generation) {
                    isProgrammaticScroll = false
                    isAnimatingScrollToBottom = false
                }
            }
        }
    }

    fun scrollToTop() {
        if (latestFeedItemCount <= 0) return
        if (!listState.canScrollBackward && !isAnimatingScrollToBottom) return
        val generation = ++manualScrollGeneration
        manualScrollJob?.cancel()
        manualScrollJob = scope.launch {
            autoScrollPinned = false
            isAnimatingScrollToBottom = false
            isProgrammaticScroll = true
            try {
                if (listState.canScrollBackward) {
                    listState.animateScrollToItem(0)
                }
            } finally {
                if (manualScrollGeneration == generation) {
                    isProgrammaticScroll = false
                }
            }
        }
    }
}

private fun tabScopedAutoScrollPinnedSaver(tabId: String) =
    listSaver<MutableState<Boolean>, Any>(
        save = { state -> listOf(tabId, state.value) },
        restore = { saved ->
            val restored =
                if (saved.getOrNull(0) == tabId) {
                    (saved.getOrNull(1) as? Boolean) ?: true
                } else {
                    true
                }
            mutableStateOf(restored)
        },
    )

@Composable
internal fun rememberChatAutoScrollState(
    tabId: String,
    listState: LazyListState,
    messages: List<ChatMessage>,
    artifacts: List<HtmlArtifact>,
    feedItemCount: Int,
    markdownCommitVersion: Long,
): ChatAutoScrollState {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current.density
    val autoScrollPinnedState =
        rememberSaveable(tabId, saver = tabScopedAutoScrollPinnedSaver(tabId)) {
            mutableStateOf(true)
        }

    val scrollState =
        remember(tabId, listState, scope, density, autoScrollPinnedState) {
            ChatAutoScrollState(
                listState = listState,
                scope = scope,
                initialFeedItemCount = feedItemCount,
                initialHasMessages = messages.isNotEmpty(),
                initialIsStreaming = messages.lastOrNull()?.status == MessageStatus.STREAMING,
                density = density,
                autoScrollPinnedState = autoScrollPinnedState,
            )
        }

    // Track manual scrolls (including non-touch scrolls) to pause/resume auto-scroll.
    LaunchedEffect(tabId, listState, scrollState) {
        var prevIndex = listState.firstVisibleItemIndex
        var prevOffset = listState.firstVisibleItemScrollOffset
        snapshotFlow {
            val layoutInfo = listState.layoutInfo
            scrollState.recordVisibleItemSizes(layoutInfo)
            if (layoutInfo.visibleItemsInfo.isEmpty()) {
                -1L
            } else {
                packScrollSnapshot(
                    firstVisibleItemIndex = listState.firstVisibleItemIndex,
                    firstVisibleItemScrollOffset = listState.firstVisibleItemScrollOffset,
                    canScrollForward = listState.canScrollForward,
                    isScrollInProgress = listState.isScrollInProgress,
                )
            }
        }
            .collect { packed ->
                if (packed < 0L) return@collect
                val index = unpackScrollIndex(packed)
                val offset = unpackScrollOffset(packed)
                val canScrollForward = unpackCanScrollForward(packed)
                val isScrollInProgress = unpackIsScrollInProgress(packed)
                val movedBackward = index < prevIndex || (index == prevIndex && offset < prevOffset)
                if (!scrollState.isProgrammaticScroll) {
                    if (!canScrollForward && !isScrollInProgress) {
                        scrollState.autoScrollPinned = true
                    } else if (canScrollForward && movedBackward) {
                        scrollState.autoScrollPinned = false
                    }
                }
                prevIndex = index
                prevOffset = offset
            }
    }

    // Re-pin to the bottom when the viewport shrinks (e.g. soft keyboard opening) while
    // auto-scroll is active; otherwise LazyColumn anchors to the top and pushes the latest
    // streaming item offscreen below the fold.
    LaunchedEffect(tabId, listState, scrollState) {
        var prevViewportHeight = 0
        snapshotFlow {
            val layoutInfo = listState.layoutInfo
            layoutInfo.viewportEndOffset - layoutInfo.viewportStartOffset
        }
            .collect { viewportHeight ->
                val shrank = prevViewportHeight > 0 && viewportHeight in 1 until prevViewportHeight
                val hasBottomBelow =
                    scrollState.latestFeedItemCount > 0 && listState.canScrollForward
                if (shrank && scrollState.autoScrollPinned && hasBottomBelow) {
                    scrollState.autoScrollChannel.trySend(Unit)
                }
                if (viewportHeight > 0) {
                    prevViewportHeight = viewportHeight
                }
            }
    }

    // Auto-scroll to the bottom sentinel when pinned and new messages or streaming deltas arrive.
    SideEffect {
        scrollState.onContentUpdated(
            messages = messages,
            artifacts = artifacts,
            feedItemCount = feedItemCount,
            markdownCommitVersion = markdownCommitVersion,
        )
    }

    LaunchedEffect(tabId, listState, scrollState) {
        while (true) {
            scrollState.autoScrollChannel.receive()
            if (!scrollState.autoScrollPinned) continue
            if (listState.isScrollInProgress) {
                snapshotFlow { listState.isScrollInProgress }.first { !it }
            }
            val sentinelIndex = scrollState.latestFeedItemCount
            if (sentinelIndex > 0 && scrollState.autoScrollPinned) {
                scrollState.isProgrammaticScroll = true
                try {
                    listState.scrollToItem(sentinelIndex)
                } finally {
                    scrollState.isProgrammaticScroll = false
                }
            }
        }
    }

    return scrollState
}
