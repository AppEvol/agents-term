package com.appevol.agentsterm.ui.chat

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.HtmlArtifact
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private const val SCROLL_INDEX_MASK = 0x3FFF_FFFFL
private const val SCROLL_OFFSET_MASK = 0x3FFF_FFFFL
private const val SCROLL_OFFSET_SHIFT = 30
private const val SCROLL_CAN_FORWARD_BIT = 1L shl 60
private const val SCROLL_IN_PROGRESS_BIT = 1L shl 61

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

private data class ChatAutoScrollSignal(
    val messageCount: Int,
    val feedItemCount: Int,
    val markdownCommitVersion: Long,
    val lastMessageId: String?,
    val lastTextLength: Int,
    val lastThinkingLength: Int,
    val lastToolCount: Int,
    val lastToolStatus: String?,
    val lastSegmentCount: Int,
    val lastSegmentTextLength: Int,
    val lastStatus: String?,
    val lastExitCode: Int?,
    val hasError: Boolean,
    val deniedActionCount: Int,
    val lastArtifactCount: Int,
    val tabArtifactCount: Int,
    val sendGeneration: Int,
)

@Stable
internal class ChatAutoScrollState(
    private val listState: LazyListState,
    private val scope: CoroutineScope,
    private val latestFeedItemCount: () -> Int,
    private val latestMessages: () -> List<ChatMessage>,
) {
    var autoScrollPinned by mutableStateOf(true)
    var isProgrammaticScroll by mutableStateOf(false)
    var sendGeneration by mutableIntStateOf(0)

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
        val messages = latestMessages()
        val isStreaming = messages.lastOrNull()?.status == "streaming"
        messages.isNotEmpty() &&
            listState.canScrollForward &&
            !isProgrammaticScroll &&
            (!autoScrollPinned || !isStreaming)
    }

    fun onUserSentMessage() {
        autoScrollPinned = true
        sendGeneration += 1
    }

    fun scrollToBottom() {
        scope.launch {
            val sentinelIndex = latestFeedItemCount()
            if (sentinelIndex > 0) {
                autoScrollPinned = true
                isProgrammaticScroll = true
                try {
                    listState.animateScrollToItem(sentinelIndex)
                    if (autoScrollPinned && listState.canScrollForward) {
                        listState.scrollToItem(latestFeedItemCount())
                    }
                } finally {
                    isProgrammaticScroll = false
                }
            }
        }
    }
}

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
    val latestMessages by rememberUpdatedState(messages)
    val latestFeedItemCount by rememberUpdatedState(feedItemCount)

    val scrollState =
        remember(tabId, listState, scope) {
            ChatAutoScrollState(
                listState = listState,
                scope = scope,
                latestFeedItemCount = { latestFeedItemCount },
                latestMessages = { latestMessages },
            )
        }

    // Track manual scrolls (including non-touch scrolls) to pause/resume auto-scroll.
    LaunchedEffect(tabId, listState, scrollState) {
        var prevIndex = listState.firstVisibleItemIndex
        var prevOffset = listState.firstVisibleItemScrollOffset
        snapshotFlow {
            packScrollSnapshot(
                firstVisibleItemIndex = listState.firstVisibleItemIndex,
                firstVisibleItemScrollOffset = listState.firstVisibleItemScrollOffset,
                canScrollForward = listState.canScrollForward,
                isScrollInProgress = listState.isScrollInProgress,
            )
        }
            .collect { packed ->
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

    // Auto-scroll to the bottom sentinel when pinned and new messages or streaming deltas arrive.
    val lastMessage = messages.lastOrNull()
    val autoScrollSignal =
        ChatAutoScrollSignal(
            messageCount = messages.size,
            feedItemCount = feedItemCount,
            markdownCommitVersion = markdownCommitVersion,
            lastMessageId = lastMessage?.id,
            lastTextLength = lastMessage?.text?.length ?: 0,
            lastThinkingLength = lastMessage?.thinking?.length ?: 0,
            lastToolCount = lastMessage?.toolCalls?.size ?: 0,
            lastToolStatus = lastMessage?.toolCalls?.lastOrNull()?.status,
            lastSegmentCount = lastMessage?.segments?.size ?: 0,
            lastSegmentTextLength = lastMessage?.segments?.lastOrNull()?.text?.length ?: 0,
            lastStatus = lastMessage?.status,
            lastExitCode = lastMessage?.exitCode,
            hasError = !lastMessage?.error.isNullOrBlank(),
            deniedActionCount = lastMessage?.deniedActions?.size ?: 0,
            lastArtifactCount = lastMessage?.artifacts?.size ?: 0,
            tabArtifactCount = artifacts.size,
            sendGeneration = scrollState.sendGeneration,
        )
    LaunchedEffect(tabId, autoScrollSignal) {
        if (feedItemCount == 0 || !scrollState.autoScrollPinned) return@LaunchedEffect
        if (listState.isScrollInProgress) {
            snapshotFlow { listState.isScrollInProgress }.first { !it }
        }
        val sentinelIndex = latestFeedItemCount
        if (sentinelIndex > 0 && scrollState.autoScrollPinned) {
            scrollState.isProgrammaticScroll = true
            try {
                listState.scrollToItem(sentinelIndex)
            } finally {
                scrollState.isProgrammaticScroll = false
            }
        }
    }

    return scrollState
}
