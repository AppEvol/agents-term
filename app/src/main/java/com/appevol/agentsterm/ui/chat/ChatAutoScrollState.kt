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

private data class ChatScrollSnapshot(
    val firstVisibleItemIndex: Int,
    val firstVisibleItemScrollOffset: Int,
    val canScrollForward: Boolean,
    val isScrollInProgress: Boolean,
)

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

    val nestedScrollConnection: NestedScrollConnection = object : NestedScrollConnection {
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

    val scrollState = remember(tabId, listState, scope) {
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
            ChatScrollSnapshot(
                firstVisibleItemIndex = listState.firstVisibleItemIndex,
                firstVisibleItemScrollOffset = listState.firstVisibleItemScrollOffset,
                canScrollForward = listState.canScrollForward,
                isScrollInProgress = listState.isScrollInProgress,
            )
        }.collect { snap ->
            val movedBackward = snap.firstVisibleItemIndex < prevIndex ||
                (snap.firstVisibleItemIndex == prevIndex && snap.firstVisibleItemScrollOffset < prevOffset)
            if (!scrollState.isProgrammaticScroll) {
                if (!snap.canScrollForward && !snap.isScrollInProgress) {
                    scrollState.autoScrollPinned = true
                } else if (snap.canScrollForward && movedBackward) {
                    scrollState.autoScrollPinned = false
                }
            }
            prevIndex = snap.firstVisibleItemIndex
            prevOffset = snap.firstVisibleItemScrollOffset
        }
    }

    // Auto-scroll to the bottom sentinel when pinned and new messages or streaming deltas arrive.
    val lastMessage = messages.lastOrNull()
    val autoScrollSignal = ChatAutoScrollSignal(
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
