package com.appevol.agentsterm.ui.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.TabHistoryUiState
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.ToolCallStatus
import com.appevol.agentsterm.ui.assertAccessible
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
class ChatSearchUiTest {

    @get:Rule val composeRule = createComposeRule()

    private fun sampleTab() =
        TabRecord(
            id = "tab_search",
            title = "Search Test",
            agent = AgentKind.Claude,
            cwd = "/home/ned/projects/agents-term",
            status = TabStatus.IDLE,
        )

    @Test
    fun searchBarCountsNavigatesTogglesModesAndPassesAccessibilityAudit() {
        var searchOpen by mutableStateOf(true)
        var loadedOlderCount = 0
        val messages =
            listOf(
                ChatMessage(
                    id = "m1",
                    tabId = "tab_search",
                    role = MessageRole.USER,
                    text = "Check Alpha and alpha_suffix in logs",
                    status = MessageStatus.COMPLETE,
                ),
                ChatMessage(
                    id = "m2",
                    tabId = "tab_search",
                    role = MessageRole.ASSISTANT,
                    text = "Found alpha at `line 12` and ALPHA at `line 42`.",
                    status = MessageStatus.COMPLETE,
                ),
            )

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = sampleTab(),
                    messages = messages,
                    isLoading = false,
                    isConnected = true,
                    historyState = TabHistoryUiState(isSynced = true, hasMoreBefore = true),
                    actions = ChatWorkspaceActions(onLoadOlderMessages = { loadedOlderCount++ }),
                    searchControl =
                        ChatSearchControl(
                            isOpen = searchOpen,
                            focusNonce = 1,
                            onDismiss = { searchOpen = false },
                        ),
                )
            }
        }

        composeRule.onNodeWithTag("chat_search_bar").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_search_prev").assertIsNotEnabled()
        composeRule.onNodeWithTag("chat_search_next").assertIsNotEnabled()

        // Case-insensitive search finds Alpha, alpha_suffix, alpha, ALPHA -> 4 matches.
        composeRule.onNodeWithTag("chat_search_input").performTextInput("alpha")
        composeRule.onNodeWithTag("chat_search_count").assertTextEquals("1/4")
        composeRule.onNodeWithTag("chat_search_prev").assertIsEnabled()
        composeRule.onNodeWithTag("chat_search_next").assertIsEnabled()

        // Step forward and wrap around from 4/4 -> 1/4, then backward -> 4/4.
        composeRule.onNodeWithTag("chat_search_next").performClick()
        composeRule.onNodeWithTag("chat_search_count").assertTextEquals("2/4")
        composeRule.onNodeWithTag("chat_search_next").performClick()
        composeRule.onNodeWithTag("chat_search_count").assertTextEquals("3/4")
        composeRule.onNodeWithTag("chat_search_next").performClick()
        composeRule.onNodeWithTag("chat_search_count").assertTextEquals("4/4")
        composeRule.onNodeWithTag("chat_search_next").performClick()
        composeRule.onNodeWithTag("chat_search_count").assertTextEquals("1/4")
        composeRule.onNodeWithTag("chat_search_prev").performClick()
        composeRule.onNodeWithTag("chat_search_count").assertTextEquals("4/4")

        // Accessibility audit while active with query, count, clear, toggles, and Load earlier.
        composeRule.assertAccessible("ChatSearchBar_Active")

        // Toggle Whole Word: drops `alpha_suffix` -> 3 matches.
        composeRule.onNodeWithTag("chat_search_toggle_whole_word").performClick()
        composeRule.onNodeWithTag("chat_search_count").assertTextEquals("1/3")

        // Toggle Match Case: only lowercase `alpha` remains -> 1 match.
        composeRule.onNodeWithTag("chat_search_toggle_case").performClick()
        composeRule.onNodeWithTag("chat_search_count").assertTextEquals("1/1")

        // Toggle Regex mode and test valid + invalid patterns.
        composeRule.onNodeWithTag("chat_search_toggle_whole_word").performClick()
        composeRule.onNodeWithTag("chat_search_toggle_case").performClick()
        composeRule.onNodeWithTag("chat_search_toggle_regex").performClick()
        composeRule.onNodeWithTag("chat_search_clear").performClick()
        composeRule.onNodeWithTag("chat_search_input").performTextInput("line \\d+")
        composeRule.onNodeWithTag("chat_search_count").assertTextEquals("1/2")

        composeRule.onNodeWithTag("chat_search_input").performTextClearance()
        composeRule.onNodeWithTag("chat_search_input").performTextInput("[unclosed")
        composeRule.onNodeWithTag("chat_search_regex_error").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_search_next").assertIsNotEnabled()

        // Clear invalid regex so Load earlier is shown, then tap Load earlier.
        composeRule.onNodeWithTag("chat_search_clear").performClick()
        composeRule.onNodeWithTag("chat_search_load_earlier").assertIsDisplayed().performClick()
        assertEquals(1, loadedOlderCount)

        // Close dismisses search bar.
        composeRule.onNodeWithTag("chat_search_close").performClick()
        assertFalse(searchOpen)
        assertTrue(
            composeRule.onAllNodesWithTag("chat_search_bar").fetchSemanticsNodes().isEmpty(),
        )
    }

    @Test
    fun searchAutoExpandsCollapsedThinkingAndGroupedToolCallsOnActiveMatch() {
        val messages =
            listOf(
                ChatMessage(
                    id = "m1",
                    tabId = "tab_search",
                    role = MessageRole.ASSISTANT,
                    thinking = "Internal reasoning mentions secret_beacon_one.",
                    text = "Done checking.",
                    toolCalls =
                        listOf(
                            ToolCallItem(
                                id = "tc_1",
                                name = "ReadFile",
                                inputSummary = "first.kt",
                                status = ToolCallStatus.DONE,
                            ),
                            ToolCallItem(
                                id = "tc_2",
                                name = "RunShell",
                                inputSummary = "second.sh",
                                output = "Output contains secret_beacon_two",
                                status = ToolCallStatus.DONE,
                            ),
                        ),
                    status = MessageStatus.COMPLETE,
                ),
            )

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = sampleTab(),
                    messages = messages,
                    isLoading = false,
                    isConnected = true,
                    searchControl = ChatSearchControl(isOpen = true, focusNonce = 1),
                )
            }
        }

        composeRule.onNodeWithTag("chat_search_input").performTextInput("secret_beacon")
        composeRule.onNodeWithTag("chat_search_count").assertTextEquals("1/2")
        // First match is inside collapsed thinking card -> auto-expands to reveal text.
        composeRule
            .onNodeWithText("Internal reasoning mentions secret_beacon_one.")
            .assertIsDisplayed()

        // Stepping to match 2 auto-expands the tool group and tc_2's output block.
        composeRule.onNodeWithTag("chat_search_next").performClick()
        composeRule.onNodeWithTag("chat_search_count").assertTextEquals("2/2")
        composeRule.onNodeWithTag("tool_detail_text_output_tc_2").assertIsDisplayed()
    }
}
