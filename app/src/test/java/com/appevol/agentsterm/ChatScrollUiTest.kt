package com.appevol.agentsterm

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.ui.chat.ChatWorkspace
import com.appevol.agentsterm.ui.chat.ChatWorkspaceActions
import com.appevol.agentsterm.ui.markdown.LocalMarkdownSyncParseThreshold
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Scroll-pinning UI tests.
 *
 * Tall streaming replies parse Markdown off the UI thread once they exceed the streaming sync
 * threshold. Under a busy `:app:testDebugUnitTest` worker that background work can finish after
 * [androidx.compose.ui.test.junit4.ComposeTestRule.waitForIdle], so one-shot `assertIsDisplayed()`
 * calls flake (see #336). These tests isolate scroll behavior by forcing synchronous Markdown
 * parsing and by waiting until the expected nodes are actually on screen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp")
class ChatScrollUiTest {

    @get:Rule val composeRule = createComposeRule()

    private val testTab =
        TabRecord(
            id = "tab_scroll",
            title = "Antigravity · agents-term",
            agent = "agy",
            cwd = "/home/ned/projects/agents-term",
            status = "idle",
        )

    private fun longParagraphs(prefix: String, count: Int): String =
        (1..count).joinToString("\n\n") { idx ->
            "$prefix paragraph $idx: Lorem ipsum dolor sit amet, consectetur adipiscing elit, sed do eiusmod tempor incididunt."
        }

    private fun setChatContent(content: @Composable () -> Unit) {
        composeRule.setContent {
            // Keep scroll assertions on the UI thread's parse path so full-suite CPU contention on
            // Dispatchers.Default cannot delay markdownCommitVersion / auto-scroll (issue #336).
            CompositionLocalProvider(LocalMarkdownSyncParseThreshold provides Int.MAX_VALUE) {
                AgentsTermTheme { content() }
            }
        }
    }

    private fun waitUntilTextDisplayed(
        text: String,
        substring: Boolean = false,
        timeoutMillis: Long = WAIT_TIMEOUT_MS,
    ) {
        composeRule.waitUntil(timeoutMillis = timeoutMillis) {
            composeRule
                .onAllNodesWithText(text, substring = substring)
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isNotEmpty()
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(text, substring = substring).assertIsDisplayed()
    }

    private fun waitUntilTagDisplayed(tag: String, timeoutMillis: Long = WAIT_TIMEOUT_MS) {
        composeRule.waitUntil(timeoutMillis = timeoutMillis) {
            composeRule
                .onAllNodesWithTag(tag)
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isNotEmpty()
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(tag).assertIsDisplayed()
    }

    private fun waitUntilTagGone(tag: String, timeoutMillis: Long = WAIT_TIMEOUT_MS) {
        composeRule.waitUntil(timeoutMillis = timeoutMillis) {
            composeRule
                .onAllNodesWithTag(tag)
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isEmpty()
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(tag).assertDoesNotExist()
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
                role = "assistant",
                text = text,
                status = "streaming",
            ),
        )

    private fun multiTurnConversation(): List<ChatMessage> =
        listOf(
            ChatMessage(
                id = "u1",
                tabId = testTab.id,
                role = "user",
                text = "FIRST_USER_TURN_MARKER",
            ),
            ChatMessage(
                id = "a1",
                tabId = testTab.id,
                role = "assistant",
                text = longParagraphs("Turn 1", 12),
                status = "complete",
            ),
            ChatMessage(id = "u2", tabId = testTab.id, role = "user", text = "Second question"),
            ChatMessage(
                id = "a2",
                tabId = testTab.id,
                role = "assistant",
                text = longParagraphs("Turn 2", 12),
                status = "complete",
            ),
            ChatMessage(id = "u3", tabId = testTab.id, role = "user", text = "Third question"),
            ChatMessage(
                id = "a3",
                tabId = testTab.id,
                role = "assistant",
                text = "${longParagraphs("Turn 3", 12)}\n\nFINAL_BOTTOM_MARKER",
                status = "complete",
            ),
        )

    @Test
    fun scrollToBottomFabAppearsWhenScrollingUpAfterStartingEmpty() {
        var messages by mutableStateOf<List<ChatMessage>>(emptyList())

        setChatContent {
            ChatWorkspace(
                tab = testTab,
                messages = messages,
                isLoading = false,
                isConnected = true,
            )
        }

        // Start from an empty tab (repro for stale remember capture of initial empty messages).
        composeRule.onNodeWithTag("scroll_to_bottom_fab").assertDoesNotExist()

        messages = multiTurnConversation()
        composeRule.waitForIdle()

        // Should land at the bottom of the last message with FAB hidden.
        waitUntilTextDisplayed("FINAL_BOTTOM_MARKER", substring = true)
        waitUntilTagGone("scroll_to_bottom_fab")

        // Scroll up multiple screens; FAB must appear.
        scrollUp(times = 3)

        waitUntilTagDisplayed("scroll_to_bottom_fab")

        // Tapping FAB returns to the bottom of the last message and hides the FAB.
        composeRule.onNodeWithTag("scroll_to_bottom_fab").performClick()
        composeRule.waitForIdle()

        waitUntilTextDisplayed("FINAL_BOTTOM_MARKER", substring = true)
        waitUntilTagGone("scroll_to_bottom_fab")
    }

    @Test
    fun tallStreamingMessageStaysPinnedToBottomAndStopsYankingWhenUserScrollsUp() {
        var messages by mutableStateOf<List<ChatMessage>>(emptyList())
        val baseUser =
            ChatMessage(id = "u1", tabId = testTab.id, role = "user", text = "FIRST_PROMPT_AT_TOP")

        setChatContent {
            ChatWorkspace(
                tab = testTab.copy(status = "working"),
                messages = messages,
                isLoading = false,
                isConnected = true,
            )
        }

        val chunk1 =
            "TOP_OF_STREAM_MARKER\n\n${longParagraphs("Stream A", 18)}\n\nLIVE_TAIL_CHUNK_1"
        messages = streamingTurn(baseUser, chunk1)
        composeRule.waitForIdle()
        // Tall streaming reply must stay pinned to its bottom, not yanked to its top.
        waitUntilTextDisplayed("LIVE_TAIL_CHUNK_1", substring = true)
        waitUntilTagGone("scroll_to_bottom_fab")

        val chunk2 = "$chunk1\n\n${longParagraphs("Stream B", 6)}\n\nLIVE_TAIL_CHUNK_2"
        messages = streamingTurn(baseUser, chunk2)
        composeRule.waitForIdle()
        waitUntilTextDisplayed("LIVE_TAIL_CHUNK_2", substring = true)
        waitUntilTagGone("scroll_to_bottom_fab")

        // User scrolls up to read the top of the conversation while streaming continues.
        scrollUp(times = 8, startFraction = 0.2f, endFraction = 0.9f)
        waitUntilTextDisplayed("FIRST_PROMPT_AT_TOP")
        waitUntilTagDisplayed("scroll_to_bottom_fab")

        // Further streaming deltas (>40 chars) must NOT yank the viewport back down.
        val chunk3 = "$chunk2\n\n${longParagraphs("Stream C", 4)}\n\nLIVE_TAIL_CHUNK_3"
        messages = streamingTurn(baseUser, chunk3)
        composeRule.waitForIdle()
        waitUntilTextDisplayed("FIRST_PROMPT_AT_TOP")
        waitUntilTagDisplayed("scroll_to_bottom_fab")

        // Tapping FAB scrolls to the bottom of the streaming reply and resumes auto-scroll.
        composeRule.onNodeWithTag("scroll_to_bottom_fab").performClick()
        composeRule.waitForIdle()
        waitUntilTextDisplayed("LIVE_TAIL_CHUNK_3", substring = true)
        waitUntilTagGone("scroll_to_bottom_fab")

        val chunk4 = "$chunk3\n\n${longParagraphs("Stream D", 3)}\n\nLIVE_TAIL_CHUNK_4"
        messages = streamingTurn(baseUser, chunk4)
        composeRule.waitForIdle()
        waitUntilTextDisplayed("LIVE_TAIL_CHUNK_4", substring = true)
        waitUntilTagGone("scroll_to_bottom_fab")
    }

    @Test
    fun scrollingUpWithinSingleTallLastMessageShowsFabAndFabJumpsToBottom() {
        val messages =
            listOf(
                ChatMessage(
                    id = "u1",
                    tabId = testTab.id,
                    role = "user",
                    text = "Explain everything",
                ),
                ChatMessage(
                    id = "a1",
                    tabId = testTab.id,
                    role = "assistant",
                    text =
                        "START_OF_TALL_MESSAGE\n\n${longParagraphs("Detail", 22)}\n\nEND_OF_TALL_MESSAGE",
                    status = "complete",
                ),
            )

        setChatContent {
            ChatWorkspace(
                tab = testTab,
                messages = messages,
                isLoading = false,
                isConnected = true,
            )
        }

        composeRule.waitForIdle()
        waitUntilTextDisplayed("END_OF_TALL_MESSAGE", substring = true)
        waitUntilTagGone("scroll_to_bottom_fab")

        // Scroll up modestly while still inside the same last message item.
        composeRule.onNodeWithTag("chat_message_list").performTouchInput {
            swipeDown(startY = height * 0.35f, endY = height * 0.75f, durationMillis = 150)
        }
        composeRule.waitForIdle()

        waitUntilTagDisplayed("scroll_to_bottom_fab")

        // Tapping FAB returns to the bottom of that tall message (not its top).
        composeRule.onNodeWithTag("scroll_to_bottom_fab").performClick()
        composeRule.waitForIdle()

        waitUntilTextDisplayed("END_OF_TALL_MESSAGE", substring = true)
        waitUntilTagGone("scroll_to_bottom_fab")
    }

    @Test
    fun manuallyScrollingBackToBottomHidesFabAndResumesAutoScroll() {
        val baseUser =
            ChatMessage(id = "u1", tabId = testTab.id, role = "user", text = "Keep going")
        var streamText = longParagraphs("Initial", 20) + "\n\nSTREAM_BEFORE_SCROLL"
        var messages by
            mutableStateOf(
                listOf(
                    baseUser,
                    ChatMessage(
                        id = "a1",
                        tabId = testTab.id,
                        role = "assistant",
                        text = streamText,
                        status = "streaming",
                    ),
                ),
            )

        setChatContent {
            ChatWorkspace(
                tab = testTab.copy(status = "working"),
                messages = messages,
                isLoading = false,
                isConnected = true,
            )
        }

        composeRule.waitForIdle()
        waitUntilTagGone("scroll_to_bottom_fab")

        // Scroll up to pause auto-scroll.
        repeat(2) {
            composeRule.onNodeWithTag("chat_message_list").performTouchInput {
                swipeDown(startY = height * 0.25f, endY = height * 0.85f, durationMillis = 150)
            }
            composeRule.waitForIdle()
        }
        waitUntilTagDisplayed("scroll_to_bottom_fab")

        // Manually scroll all the way back down to the bottom.
        repeat(6) {
            composeRule.onNodeWithTag("chat_message_list").performTouchInput {
                swipeUp(startY = height * 0.85f, endY = height * 0.15f, durationMillis = 120)
            }
            composeRule.waitForIdle()
        }
        waitUntilTagGone("scroll_to_bottom_fab")

        // New streaming content should auto-scroll again.
        streamText = "$streamText\n\n${longParagraphs("More", 4)}\n\nRESUMED_STREAM_END"
        messages =
            listOf(
                baseUser,
                ChatMessage(
                    id = "a1",
                    tabId = testTab.id,
                    role = "assistant",
                    text = streamText,
                    status = "streaming",
                ),
            )
        composeRule.waitForIdle()

        waitUntilTextDisplayed("RESUMED_STREAM_END", substring = true)
        waitUntilTagGone("scroll_to_bottom_fab")
    }

    @Test
    fun sendingMessageWhileScrolledUpRepinsToBottom() {
        var messages by mutableStateOf(multiTurnConversation())

        setChatContent {
            ChatWorkspace(
                tab = testTab,
                messages = messages,
                isLoading = false,
                isConnected = true,
                actions =
                    ChatWorkspaceActions(
                        onSendMessage = { text ->
                            messages =
                                messages +
                                    ChatMessage(
                                        id = "u_new",
                                        tabId = testTab.id,
                                        role = "user",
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
        waitUntilTagDisplayed("scroll_to_bottom_fab")

        // Send a new message; viewport must scroll to show it and hide the FAB.
        composeRule.onNodeWithTag("composer_input").performTextInput("NEW_SENT_PROMPT_MARKER")
        composeRule.onNodeWithTag("send_button").performClick()
        composeRule.waitForIdle()

        waitUntilTextDisplayed("NEW_SENT_PROMPT_MARKER")
        assertTrue(
            composeRule
                .onAllNodesWithText("NEW_SENT_PROMPT_MARKER")
                .fetchSemanticsNodes()
                .isNotEmpty(),
        )
        waitUntilTagGone("scroll_to_bottom_fab")
    }

    companion object {
        private const val WAIT_TIMEOUT_MS = 5_000L
    }
}
