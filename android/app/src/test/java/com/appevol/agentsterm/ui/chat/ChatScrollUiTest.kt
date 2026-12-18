package com.appevol.agentsterm.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.ui.markdown.LocalMarkdownParseDispatcher
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import kotlin.math.abs
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp")
class ChatScrollUiTest {

    @get:Rule val composeRule = createComposeRule()

    private val testTab =
        TabRecord(
            id = "tab_scroll",
            title = "Antigravity · agents-term",
            agent = AgentKind.Agy,
            cwd = "/home/ned/projects/agents-term",
            status = TabStatus.IDLE,
        )

    /**
     * Runs async Markdown parses eagerly on [UnconfinedTestDispatcher] so streaming updates that
     * exceed the sync parse threshold still exercise the real `commitVersion++` -> auto-scroll path
     * deterministically within `composeRule.waitForIdle()`, without racing `Dispatchers.Default`.
     */
    @Composable
    private fun TestChatWorkspace(
        messages: List<ChatMessage>,
        tab: TabRecord = testTab,
        actions: ChatWorkspaceActions = ChatWorkspaceActions(),
    ) {
        val parseDispatcher = remember { UnconfinedTestDispatcher() }
        CompositionLocalProvider(LocalMarkdownParseDispatcher provides parseDispatcher) {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = tab,
                    messages = messages,
                    isLoading = false,
                    isConnected = true,
                    actions = actions,
                )
            }
        }
    }

    private fun longParagraphs(prefix: String, count: Int): String =
        (1..count).joinToString("\n\n") { idx ->
            "$prefix paragraph $idx: Lorem ipsum dolor sit amet, consectetur adipiscing elit, sed do eiusmod tempor incididunt."
        }

    private fun scrollUp(times: Int, startFraction: Float = 0.25f, endFraction: Float = 0.85f) {
        repeat(times) {
            composeRule.onNodeWithTag("chat_message_list").performTouchInput {
                swipeDown(
                    startY = height * startFraction,
                    endY = height * endFraction,
                    durationMillis = 120,
                )
            }
            composeRule.waitForIdle()
        }
    }

    private fun streamingTurn(user: ChatMessage, text: String): List<ChatMessage> =
        listOf(
            user,
            ChatMessage(
                id = "a1",
                tabId = testTab.id,
                role = MessageRole.ASSISTANT,
                text = text,
                status = MessageStatus.STREAMING,
            ),
        )

    private fun multiTurnConversation(): List<ChatMessage> =
        listOf(
            ChatMessage(
                id = "u1",
                tabId = testTab.id,
                role = MessageRole.USER,
                text = "FIRST_USER_TURN_MARKER",
            ),
            ChatMessage(
                id = "a1",
                tabId = testTab.id,
                role = MessageRole.ASSISTANT,
                text = longParagraphs("Turn 1", 12),
                status = MessageStatus.COMPLETE,
            ),
            ChatMessage(
                id = "u2",
                tabId = testTab.id,
                role = MessageRole.USER,
                text = "Second question",
            ),
            ChatMessage(
                id = "a2",
                tabId = testTab.id,
                role = MessageRole.ASSISTANT,
                text = longParagraphs("Turn 2", 12),
                status = MessageStatus.COMPLETE,
            ),
            ChatMessage(
                id = "u3",
                tabId = testTab.id,
                role = MessageRole.USER,
                text = "Third question",
            ),
            ChatMessage(
                id = "a3",
                tabId = testTab.id,
                role = MessageRole.ASSISTANT,
                text = "${longParagraphs("Turn 3", 12)}\n\nFINAL_BOTTOM_MARKER",
                status = MessageStatus.COMPLETE,
            ),
        )

    @Test
    fun scrollToBottomFabAppearsWhenScrollingUpAfterStartingEmpty() {
        var messages by mutableStateOf<List<ChatMessage>>(emptyList())

        composeRule.setContent { TestChatWorkspace(messages = messages) }

        // Start from an empty tab (repro for stale remember capture of initial empty messages).
        composeRule.onNodeWithTag("scroll_to_bottom_fab").assertDoesNotExist()

        messages = multiTurnConversation()
        composeRule.waitForIdle()

        // Should land at the bottom of the last message with FAB hidden.
        composeRule.onNodeWithText("FINAL_BOTTOM_MARKER", substring = true).assertIsDisplayed()
        composeRule.onNodeWithTag("scroll_to_bottom_fab").assertDoesNotExist()

        // Scroll up multiple screens; FAB must appear.
        scrollUp(times = 3)

        composeRule.onNodeWithTag("scroll_to_bottom_fab").assertIsDisplayed()

        // Tapping FAB returns to the bottom of the last message and hides the FAB.
        composeRule.onNodeWithTag("scroll_to_bottom_fab").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("FINAL_BOTTOM_MARKER", substring = true).assertIsDisplayed()
        composeRule.onNodeWithTag("scroll_to_bottom_fab").assertDoesNotExist()
    }

    @Test
    fun tallStreamingMessageStaysPinnedToBottomAndStopsYankingWhenUserScrollsUp() {
        var messages by mutableStateOf<List<ChatMessage>>(emptyList())
        val baseUser =
            ChatMessage(
                id = "u1",
                tabId = testTab.id,
                role = MessageRole.USER,
                text = "FIRST_PROMPT_AT_TOP",
            )

        composeRule.setContent {
            TestChatWorkspace(tab = testTab.copy(status = TabStatus.WORKING), messages = messages)
        }

        val chunk1 =
            "TOP_OF_STREAM_MARKER\n\n${longParagraphs("Stream A", 18)}\n\nLIVE_TAIL_CHUNK_1"
        messages = streamingTurn(baseUser, chunk1)
        composeRule.waitForIdle()
        // Tall streaming reply must stay pinned to its bottom, not yanked to its top.
        composeRule.onNodeWithText("LIVE_TAIL_CHUNK_1", substring = true).assertIsDisplayed()
        composeRule.onNodeWithTag("scroll_to_bottom_fab").assertDoesNotExist()

        val chunk2 = "$chunk1\n\n${longParagraphs("Stream B", 6)}\n\nLIVE_TAIL_CHUNK_2"
        messages = streamingTurn(baseUser, chunk2)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("LIVE_TAIL_CHUNK_2", substring = true).assertIsDisplayed()
        composeRule.onNodeWithTag("scroll_to_bottom_fab").assertDoesNotExist()

        // User scrolls up to read the top of the conversation while streaming continues.
        scrollUp(times = 8, startFraction = 0.2f, endFraction = 0.9f)
        composeRule.onNodeWithText("FIRST_PROMPT_AT_TOP").assertIsDisplayed()
        composeRule.onNodeWithTag("scroll_to_bottom_fab").assertIsDisplayed()

        // Further streaming deltas (>40 chars) must NOT yank the viewport back down.
        val chunk3 = "$chunk2\n\n${longParagraphs("Stream C", 4)}\n\nLIVE_TAIL_CHUNK_3"
        messages = streamingTurn(baseUser, chunk3)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("FIRST_PROMPT_AT_TOP").assertIsDisplayed()
        composeRule.onNodeWithTag("scroll_to_bottom_fab").assertIsDisplayed()

        // Tapping FAB scrolls to the bottom of the streaming reply and resumes auto-scroll.
        composeRule.onNodeWithTag("scroll_to_bottom_fab").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("LIVE_TAIL_CHUNK_3", substring = true).assertIsDisplayed()
        composeRule.onNodeWithTag("scroll_to_bottom_fab").assertDoesNotExist()

        val chunk4 = "$chunk3\n\n${longParagraphs("Stream D", 3)}\n\nLIVE_TAIL_CHUNK_4"
        messages = streamingTurn(baseUser, chunk4)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("LIVE_TAIL_CHUNK_4", substring = true).assertIsDisplayed()
        composeRule.onNodeWithTag("scroll_to_bottom_fab").assertDoesNotExist()
    }

    @Test
    fun scrollingUpWithinSingleTallLastMessageShowsFabAndFabJumpsToBottom() {
        val messages =
            listOf(
                ChatMessage(
                    id = "u1",
                    tabId = testTab.id,
                    role = MessageRole.USER,
                    text = "Explain everything",
                ),
                ChatMessage(
                    id = "a1",
                    tabId = testTab.id,
                    role = MessageRole.ASSISTANT,
                    text =
                        "START_OF_TALL_MESSAGE\n\n${longParagraphs("Detail", 22)}\n\nEND_OF_TALL_MESSAGE",
                    status = MessageStatus.COMPLETE,
                ),
            )

        composeRule.setContent { TestChatWorkspace(messages = messages) }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("END_OF_TALL_MESSAGE", substring = true).assertIsDisplayed()
        composeRule.onNodeWithTag("scroll_to_bottom_fab").assertDoesNotExist()

        // Scroll up modestly while still inside the same last message item.
        composeRule.onNodeWithTag("chat_message_list").performTouchInput {
            swipeDown(startY = height * 0.35f, endY = height * 0.75f, durationMillis = 150)
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("scroll_to_bottom_fab").assertIsDisplayed()

        // Tapping FAB returns to the bottom of that tall message (not its top).
        composeRule.onNodeWithTag("scroll_to_bottom_fab").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("END_OF_TALL_MESSAGE", substring = true).assertIsDisplayed()
        composeRule.onNodeWithTag("scroll_to_bottom_fab").assertDoesNotExist()
    }

    @Test
    fun manuallyScrollingBackToBottomHidesFabAndResumesAutoScroll() {
        val baseUser =
            ChatMessage(id = "u1", tabId = testTab.id, role = MessageRole.USER, text = "Keep going")
        var streamText = longParagraphs("Initial", 20) + "\n\nSTREAM_BEFORE_SCROLL"
        var messages by
            mutableStateOf(
                listOf(
                    baseUser,
                    ChatMessage(
                        id = "a1",
                        tabId = testTab.id,
                        role = MessageRole.ASSISTANT,
                        text = streamText,
                        status = MessageStatus.STREAMING,
                    ),
                ),
            )

        composeRule.setContent {
            TestChatWorkspace(tab = testTab.copy(status = TabStatus.WORKING), messages = messages)
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("scroll_to_bottom_fab").assertDoesNotExist()

        // Scroll up to pause auto-scroll.
        repeat(2) {
            composeRule.onNodeWithTag("chat_message_list").performTouchInput {
                swipeDown(startY = height * 0.25f, endY = height * 0.85f, durationMillis = 150)
            }
            composeRule.waitForIdle()
        }
        composeRule.onNodeWithTag("scroll_to_bottom_fab").assertIsDisplayed()

        // Manually scroll all the way back down to the bottom.
        repeat(6) {
            composeRule.onNodeWithTag("chat_message_list").performTouchInput {
                swipeUp(startY = height * 0.85f, endY = height * 0.15f, durationMillis = 120)
            }
            composeRule.waitForIdle()
        }
        composeRule.onNodeWithTag("scroll_to_bottom_fab").assertDoesNotExist()

        // New streaming content should auto-scroll again.
        streamText = "$streamText\n\n${longParagraphs("More", 4)}\n\nRESUMED_STREAM_END"
        messages =
            listOf(
                baseUser,
                ChatMessage(
                    id = "a1",
                    tabId = testTab.id,
                    role = MessageRole.ASSISTANT,
                    text = streamText,
                    status = MessageStatus.STREAMING,
                ),
            )
        composeRule.waitForIdle()

        composeRule.onNodeWithText("RESUMED_STREAM_END", substring = true).assertIsDisplayed()
        composeRule.onNodeWithTag("scroll_to_bottom_fab").assertDoesNotExist()
    }

    @Test
    fun sendingMessageWhileScrolledUpRepinsToBottom() {
        var messages by mutableStateOf(multiTurnConversation())

        composeRule.setContent {
            TestChatWorkspace(
                messages = messages,
                actions =
                    ChatWorkspaceActions(
                        onSendMessage = { text ->
                            messages =
                                messages +
                                    ChatMessage(
                                        id = "u_new",
                                        tabId = testTab.id,
                                        role = MessageRole.USER,
                                        text = text,
                                    )
                        },
                    ),
            )
        }

        composeRule.waitForIdle()

        // Scroll up away from the bottom.
        repeat(4) {
            composeRule.onNodeWithTag("chat_message_list").performTouchInput {
                swipeDown(startY = height * 0.2f, endY = height * 0.85f, durationMillis = 150)
            }
            composeRule.waitForIdle()
        }
        composeRule.onNodeWithTag("scroll_to_bottom_fab").assertIsDisplayed()

        // Send a new message; viewport must scroll to show it and hide the FAB.
        composeRule.onNodeWithTag("composer_input").performTextInput("NEW_SENT_PROMPT_MARKER")
        composeRule.onNodeWithTag("send_button").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("NEW_SENT_PROMPT_MARKER").assertIsDisplayed()
        assertTrue(
            composeRule
                .onAllNodesWithText("NEW_SENT_PROMPT_MARKER")
                .fetchSemanticsNodes()
                .isNotEmpty(),
        )
        composeRule.onNodeWithTag("scroll_to_bottom_fab").assertDoesNotExist()
    }

    @Test
    fun smallScrollUpNearBottomKeepsFabHiddenAndLargerScrollShowsCenteredFab() {
        val messages = multiTurnConversation()
        composeRule.setContent { TestChatWorkspace(messages = messages) }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("FINAL_BOTTOM_MARKER", substring = true).assertIsDisplayed()
        composeRule.onNodeWithTag("scroll_to_bottom_fab").assertDoesNotExist()

        // Scroll up only ~60dp (1-2 lines above bottom): FAB must stay hidden so it doesn't cover
        // readable words at the bottom of the latest response.
        composeRule.onNodeWithTag("chat_message_list").performTouchInput {
            val deltaPx = 60.dp.toPx()
            val startY = centerY
            swipeDown(startY = startY, endY = startY + deltaPx, durationMillis = 300)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("scroll_to_bottom_fab").assertDoesNotExist()

        // Scroll up meaningfully (> 180dp): FAB appears and is horizontally centered in the feed.
        scrollUp(times = 2)
        val feedBounds = composeRule.onNodeWithTag("chat_feed").getUnclippedBoundsInRoot()
        val fabBounds =
            composeRule
                .onNodeWithTag("scroll_to_bottom_fab")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        val feedCenterX = (feedBounds.left + feedBounds.right) / 2f
        val fabCenterX = (fabBounds.left + fabBounds.right) / 2f
        assertTrue(
            "Expected scroll-to-bottom pill centered horizontally (feedCenter=$feedCenterX, fabCenter=$fabCenterX)",
            abs(feedCenterX.value - fabCenterX.value) <= 4f,
        )

        // Tapping FAB returns to bottom and hides it.
        composeRule.onNodeWithTag("scroll_to_bottom_fab").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("scroll_to_bottom_fab").assertDoesNotExist()
    }

    @Test
    fun shrinkingViewportWhilePinnedKeepsStreamingStatusVisibleAndDoesNotYankWhenScrolledUp() {
        var viewportHeight by mutableStateOf(915.dp)
        val streamingMessages =
            multiTurnConversation() +
                listOf(
                    ChatMessage(
                        id = "u_stream",
                        tabId = testTab.id,
                        role = MessageRole.USER,
                        text = "hold_working stop only",
                    ),
                    ChatMessage(
                        id = "a_stream",
                        tabId = testTab.id,
                        role = MessageRole.ASSISTANT,
                        text = "",
                        status = MessageStatus.STREAMING,
                    ),
                )
        val workingTab =
            testTab.copy(
                status = TabStatus.WORKING,
                statusDetail = "Processing prompt...",
            )

        composeRule.setContent {
            Box(modifier = Modifier.fillMaxWidth().height(viewportHeight)) {
                TestChatWorkspace(tab = workingTab, messages = streamingMessages)
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("Processing prompt...").assertIsDisplayed()

        // Shrinking the viewport (e.g. soft keyboard opening) while pinned must keep the latest
        // inline streaming status visible without showing the scroll-to-bottom FAB.
        viewportHeight = 420.dp
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Processing prompt...").assertIsDisplayed()
        composeRule.onNodeWithTag("scroll_to_bottom_fab").assertDoesNotExist()

        // Restore height and scroll up; shrinking the viewport while unpinned must NOT yank back.
        viewportHeight = 915.dp
        composeRule.waitForIdle()
        scrollUp(times = 6)
        composeRule.onNodeWithText("FIRST_USER_TURN_MARKER").assertIsDisplayed()
        composeRule.onNodeWithTag("scroll_to_bottom_fab").assertIsDisplayed()

        viewportHeight = 420.dp
        composeRule.waitForIdle()
        composeRule.onNodeWithText("FIRST_USER_TURN_MARKER").assertIsDisplayed()
    }
}
