package com.appevol.agentsterm.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp")
class ChatAutoScrollStateTest {

    @get:Rule val composeRule = createComposeRule()

    private fun assertRoundTrip(
        index: Int,
        offset: Int,
        canForward: Boolean,
        inProgress: Boolean,
    ) {
        val packed =
            packScrollSnapshot(
                firstVisibleItemIndex = index,
                firstVisibleItemScrollOffset = offset,
                canScrollForward = canForward,
                isScrollInProgress = inProgress,
            )
        assertEquals("index mismatch for ($index, $offset)", index, unpackScrollIndex(packed))
        assertEquals("offset mismatch for ($index, $offset)", offset, unpackScrollOffset(packed))
        assertEquals("canForward mismatch", canForward, unpackCanScrollForward(packed))
        assertEquals("inProgress mismatch", inProgress, unpackIsScrollInProgress(packed))
    }

    @Test
    fun packedScrollSnapshotRoundTripsAllFieldsAndFlags() {
        val indices = listOf(0, 1, 42, 10_000, 0x3FFF_FFFF)
        val offsets = listOf(0, 7, 1280, 65_535, 0x3FFF_FFFF)
        val flagPairs =
            listOf(
                false to false,
                true to false,
                false to true,
                true to true,
            )

        for (index in indices) {
            for (offset in offsets) {
                for ((canForward, inProgress) in flagPairs) {
                    assertRoundTrip(index, offset, canForward, inProgress)
                }
            }
        }
    }

    @Test
    fun packedScrollSnapshotClampsNegativeInputsToZero() {
        val packed =
            packScrollSnapshot(
                firstVisibleItemIndex = -5,
                firstVisibleItemScrollOffset = -12,
                canScrollForward = true,
                isScrollInProgress = false,
            )
        assertEquals(0, unpackScrollIndex(packed))
        assertEquals(0, unpackScrollOffset(packed))
        assertEquals(true, unpackCanScrollForward(packed))
        assertEquals(false, unpackIsScrollInProgress(packed))
    }

    @Test
    fun streamingDeltasOnPinnedListDoNotRecomposeShowScrollToBottomConsumer() {
        val seeded =
            (1..20).map { i ->
                ChatMessage(
                    id = "m-$i",
                    tabId = "tab-1",
                    role = if (i % 2 == 0) MessageRole.ASSISTANT else MessageRole.USER,
                    text = "Seeded message $i",
                    status = MessageStatus.COMPLETE,
                )
            }
        var messages by
            mutableStateOf(
                seeded +
                    ChatMessage(
                        id = "stream-1",
                        tabId = "tab-1",
                        role = MessageRole.ASSISTANT,
                        text = "Delta 0",
                        status = MessageStatus.STREAMING,
                    ),
            )
        var markdownCommitVersion by mutableLongStateOf(0L)
        var consumerCompositions = 0
        lateinit var autoScroll: ChatAutoScrollState

        composeRule.setContent {
            AgentsTermTheme {
                val listState = rememberLazyListState()
                autoScroll =
                    rememberChatAutoScrollState(
                        tabId = "tab-1",
                        listState = listState,
                        messages = messages,
                        artifacts = emptyList(),
                        feedItemCount = messages.size,
                        markdownCommitVersion = markdownCommitVersion,
                    )
                Box(modifier = Modifier.fillMaxSize()) {
                    LazyColumn(
                        state = listState,
                        modifier =
                            Modifier.fillMaxSize()
                                .nestedScroll(autoScroll.nestedScrollConnection)
                                .testTag("auto_scroll_list"),
                    ) {
                        items(items = messages, key = { it.id }) { msg ->
                            Text(
                                text = msg.text,
                                modifier = Modifier.fillMaxWidth().height(80.dp),
                            )
                        }
                        item(key = "bottom_sentinel") { Spacer(Modifier.height(1.dp)) }
                    }
                    val onConsumerCompose = remember { { consumerCompositions += 1 } }
                    ShowScrollToBottomConsumer(
                        autoScroll = autoScroll,
                        onCompose = onConsumerCompose,
                    )
                }
            }
        }

        composeRule.waitForIdle()
        assertTrue("expected list to stay pinned initially", autoScroll.autoScrollPinned)
        assertFalse("expected FAB hidden while pinned streaming", autoScroll.showScrollToBottom)
        assertEquals("expected single initial consumer composition", 1, consumerCompositions)

        val builder = StringBuilder("Delta 0")
        for (delta in 1..20) {
            builder.append("\nStreaming chunk ").append(delta)
            messages =
                seeded +
                    ChatMessage(
                        id = "stream-1",
                        tabId = "tab-1",
                        role = MessageRole.ASSISTANT,
                        text = builder.toString(),
                        status = MessageStatus.STREAMING,
                    )
            markdownCommitVersion = delta.toLong()
            composeRule.waitForIdle()
        }

        assertTrue("expected list to remain pinned after 20 deltas", autoScroll.autoScrollPinned)
        assertFalse(
            "expected showScrollToBottom to remain false while pinned",
            autoScroll.showScrollToBottom,
        )
        assertFalse("isProgrammaticScroll must be cleared", autoScroll.isProgrammaticScroll)
        assertEquals(
            "showScrollToBottom consumer must not recompose during pinned streaming deltas",
            1,
            consumerCompositions,
        )
    }

    @Test
    fun manualUpwardScrollUnpinsAndScrollToBottomAndSendRepin() {
        val messages =
            (1..30).map { i ->
                ChatMessage(
                    id = "m-$i",
                    tabId = "tab-2",
                    role = if (i % 2 == 0) MessageRole.ASSISTANT else MessageRole.USER,
                    text = "Message $i",
                    status = MessageStatus.COMPLETE,
                )
            }
        lateinit var listState: LazyListState
        lateinit var autoScroll: ChatAutoScrollState

        composeRule.setContent {
            AgentsTermTheme {
                listState = rememberLazyListState()
                autoScroll =
                    rememberChatAutoScrollState(
                        tabId = "tab-2",
                        listState = listState,
                        messages = messages,
                        artifacts = emptyList(),
                        feedItemCount = messages.size,
                        markdownCommitVersion = 0L,
                    )
                Box(modifier = Modifier.fillMaxSize()) {
                    LazyColumn(
                        state = listState,
                        modifier =
                            Modifier.fillMaxSize()
                                .nestedScroll(autoScroll.nestedScrollConnection)
                                .testTag("auto_scroll_list"),
                    ) {
                        items(items = messages, key = { it.id }) { msg ->
                            Text(
                                text = msg.text,
                                modifier = Modifier.fillMaxWidth().height(80.dp),
                            )
                        }
                        item(key = "bottom_sentinel") { Spacer(Modifier.height(1.dp)) }
                    }
                    ShowScrollToBottomConsumer(autoScroll = autoScroll, onCompose = {})
                }
            }
        }

        composeRule.waitForIdle()
        assertTrue("expected initial auto-scroll to pin at bottom", autoScroll.autoScrollPinned)
        assertFalse("expected FAB hidden at bottom", autoScroll.showScrollToBottom)

        // Manual upward scroll (swipe finger downward) should unpin and show FAB.
        repeat(2) {
            composeRule.onNodeWithTag("auto_scroll_list").performTouchInput {
                swipeDown(startY = height * 0.25f, endY = height * 0.85f, durationMillis = 120)
            }
            composeRule.waitForIdle()
        }

        assertFalse("expected manual upward scroll to unpin", autoScroll.autoScrollPinned)
        assertTrue(
            "expected showScrollToBottom true after scrolling up",
            autoScroll.showScrollToBottom,
        )

        // Tapping scrollToBottom() should animate back to bottom and re-pin cleanly.
        composeRule.runOnIdle { autoScroll.scrollToBottom() }
        composeRule.waitForIdle()

        assertTrue("expected scrollToBottom() to re-pin", autoScroll.autoScrollPinned)
        assertFalse("expected FAB hidden after scrollToBottom()", autoScroll.showScrollToBottom)
        assertFalse(
            "expected isAnimatingScrollToBottom cleared",
            autoScroll.isAnimatingScrollToBottom,
        )
        assertFalse("expected isProgrammaticScroll cleared", autoScroll.isProgrammaticScroll)
        assertFalse("expected list at bottom after scrollToBottom()", listState.canScrollForward)

        // Scroll up again and verify onUserSentMessage() re-pins and jumps back to bottom.
        repeat(2) {
            composeRule.onNodeWithTag("auto_scroll_list").performTouchInput {
                swipeDown(startY = height * 0.25f, endY = height * 0.85f, durationMillis = 120)
            }
            composeRule.waitForIdle()
        }

        assertFalse("expected second manual upward scroll to unpin", autoScroll.autoScrollPinned)
        assertTrue(
            "expected showScrollToBottom true before sending",
            autoScroll.showScrollToBottom,
        )

        composeRule.runOnIdle { autoScroll.onUserSentMessage() }
        composeRule.waitForIdle()

        assertTrue("expected onUserSentMessage() to re-pin", autoScroll.autoScrollPinned)
        assertFalse("expected FAB hidden after onUserSentMessage()", autoScroll.showScrollToBottom)
        assertFalse("expected list at bottom after onUserSentMessage()", listState.canScrollForward)
    }

    @Test
    fun scrollToTopUnpinsStreamingFeedAndNoOpsWhenAlreadyAtTop() {
        val seeded =
            (1..24).map { i ->
                ChatMessage(
                    id = "m-$i",
                    tabId = "tab-top",
                    role = if (i % 2 == 0) MessageRole.ASSISTANT else MessageRole.USER,
                    text = "Message $i",
                    status = MessageStatus.COMPLETE,
                )
            }
        var messages by
            mutableStateOf(
                seeded +
                    ChatMessage(
                        id = "stream-top",
                        tabId = "tab-top",
                        role = MessageRole.ASSISTANT,
                        text = "Initial streaming line",
                        status = MessageStatus.STREAMING,
                    ),
            )
        var markdownCommitVersion by mutableLongStateOf(0L)
        lateinit var listState: LazyListState
        lateinit var autoScroll: ChatAutoScrollState

        composeRule.setContent {
            AgentsTermTheme {
                listState = rememberLazyListState()
                autoScroll =
                    rememberChatAutoScrollState(
                        tabId = "tab-top",
                        listState = listState,
                        messages = messages,
                        artifacts = emptyList(),
                        feedItemCount = messages.size,
                        markdownCommitVersion = markdownCommitVersion,
                    )
                LazyColumn(
                    state = listState,
                    modifier =
                        Modifier.fillMaxSize()
                            .nestedScroll(autoScroll.nestedScrollConnection)
                            .testTag("auto_scroll_list"),
                ) {
                    items(items = messages, key = { it.id }) { msg ->
                        Text(
                            text = msg.text,
                            modifier = Modifier.fillMaxWidth().height(80.dp),
                        )
                    }
                    item(key = "bottom_sentinel") { Spacer(Modifier.height(1.dp)) }
                }
            }
        }

        composeRule.waitForIdle()
        assertTrue("expected initial list pinned at bottom", autoScroll.autoScrollPinned)
        assertTrue("expected list scrolled past top", listState.canScrollBackward)

        // scrollToTop() unpins auto-scroll and scrolls to the top item.
        composeRule.runOnIdle { autoScroll.scrollToTop() }
        composeRule.waitForIdle()

        assertFalse("expected scrollToTop() to unpin auto-scroll", autoScroll.autoScrollPinned)
        assertFalse("expected isProgrammaticScroll cleared", autoScroll.isProgrammaticScroll)
        assertEquals(0, listState.firstVisibleItemIndex)
        assertEquals(0, listState.firstVisibleItemScrollOffset)
        assertTrue("expected FAB visible after scrolling to top", autoScroll.showScrollToBottom)

        // Subsequent streaming deltas must not yank the viewport back down to the bottom.
        messages =
            seeded +
                ChatMessage(
                    id = "stream-top",
                    tabId = "tab-top",
                    role = MessageRole.ASSISTANT,
                    text = "Initial streaming line\nMore tokens arrived",
                    status = MessageStatus.STREAMING,
                )
        markdownCommitVersion = 1L
        composeRule.waitForIdle()
        assertFalse(
            "streaming delta must not re-pin after scrollToTop()",
            autoScroll.autoScrollPinned,
        )
        assertEquals(0, listState.firstVisibleItemIndex)

        // On a short feed that fits on screen (already at top), scrollToTop() keeps
        // autoScrollPinned.
        messages =
            listOf(
                ChatMessage(
                    id = "short-1",
                    tabId = "tab-top",
                    role = MessageRole.USER,
                    text = "Short single message",
                    status = MessageStatus.COMPLETE,
                ),
            )
        markdownCommitVersion = 2L
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            autoScroll.autoScrollPinned = true
            autoScroll.scrollToTop()
        }
        composeRule.waitForIdle()
        assertFalse("short list cannot scroll backward", listState.canScrollBackward)
        assertTrue(
            "scrollToTop() when already at top must preserve autoScrollPinned",
            autoScroll.autoScrollPinned,
        )
    }
}

@Composable
private fun ShowScrollToBottomConsumer(
    autoScroll: ChatAutoScrollState,
    onCompose: () -> Unit,
) {
    SideEffect { onCompose() }
    if (autoScroll.showScrollToBottom) {
        Text(text = "scroll_fab_visible", modifier = Modifier.testTag("scroll_fab_visible"))
    }
}
