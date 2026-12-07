package com.appevol.agentsterm.ui.chat

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageSegment
import com.appevol.agentsterm.data.MessageSegmentType
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.TabHistoryUiState
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.ToolCallStatus
import com.appevol.agentsterm.sync.ToolCallDetailKey
import com.appevol.agentsterm.sync.ToolCallDetailState
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h640dp-420dpi")
class ChatHistoryAndLazyToolsUiTest {

    @get:Rule val composeRule = createComposeRule()

    private val populatedTab =
        TabRecord(
            id = "tab_hist",
            title = "Claude · repo",
            agent = AgentKind.Claude,
            cwd = "/home/dev/repo",
            status = TabStatus.IDLE,
            lastMessagePreview = "Earlier reply",
            messageCount = 18,
            lastMessageId = "m18",
        )

    @Test
    fun failedInitialHistoryShowsRecoveryStateInsteadOfEmptyChatState() {
        var retryCount = 0
        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = populatedTab,
                    messages = emptyList(),
                    isLoading = false,
                    historyState =
                        TabHistoryUiState(
                            isLoading = false,
                            isSynced = false,
                            historyError = "HTTP 503",
                        ),
                    isConnected = true,
                    actions = ChatWorkspaceActions(onRetryHistory = { retryCount++ }),
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("chat_history_error_state").assertIsDisplayed()
        composeRule.onNodeWithTag("empty_chat_agent_icon").assertDoesNotExist()
        composeRule.onNodeWithTag("chat_history_retry_button").performClick()
        assertEquals(1, retryCount)
    }

    @Test
    fun partialHistoryWithNewerWsMessageShowsTopRecoveryBanner() {
        var retryCount = 0
        val newerMessage =
            ChatMessage(
                id = "m19",
                tabId = populatedTab.id,
                role = MessageRole.USER,
                text = "New follow-up prompt",
                status = MessageStatus.COMPLETE,
            )
        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = populatedTab,
                    messages = listOf(newerMessage),
                    isLoading = false,
                    historyState =
                        TabHistoryUiState(
                            isLoading = false,
                            isSynced = false,
                            historyError = "Connection reset",
                        ),
                    isConnected = true,
                    actions = ChatWorkspaceActions(onRetryHistory = { retryCount++ }),
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("chat_history_error_banner").assertIsDisplayed()
        composeRule.onNodeWithText("New follow-up prompt").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_history_banner_retry_button").performClick()
        assertEquals(1, retryCount)
    }

    @Test
    fun loadEarlierHeaderInvokesPaginationCallback() {
        var loadOlderCount = 0
        val msg =
            ChatMessage(
                id = "m6",
                tabId = populatedTab.id,
                role = MessageRole.ASSISTANT,
                text = "Latest page message",
                status = MessageStatus.COMPLETE,
            )
        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = populatedTab,
                    messages = listOf(msg),
                    isLoading = false,
                    historyState =
                        TabHistoryUiState(
                            isLoading = false,
                            isSynced = true,
                            hasMoreBefore = true,
                        ),
                    isConnected = true,
                    actions = ChatWorkspaceActions(onLoadOlderMessages = { loadOlderCount++ }),
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("load_earlier_messages_button").assertIsDisplayed().performClick()
        assertEquals(1, loadOlderCount)
    }

    @Test
    fun toolCallRowLazyLoadsDetailsOnlyWhenExpandedAndSupportsErrorRetry() {
        val detailsFlow = MutableStateFlow<Map<ToolCallDetailKey, ToolCallDetailState>>(emptyMap())
        val loadCalls = mutableListOf<Pair<String, Boolean>>()
        val key = ToolCallDetailKey(populatedTab.id, "m_tool", "tc_lazy")
        val msg =
            ChatMessage(
                id = "m_tool",
                tabId = populatedTab.id,
                role = MessageRole.ASSISTANT,
                text = "Checked repo.",
                toolCalls =
                    listOf(
                        ToolCallItem(
                            id = "tc_lazy",
                            name = "Bash",
                            inputSummary = "git status",
                            inputJson = null,
                            output = null,
                            status = ToolCallStatus.DONE,
                            hasDetails = true,
                        ),
                    ),
                segments =
                    listOf(
                        MessageSegment(type = MessageSegmentType.TOOL, toolCallId = "tc_lazy"),
                        MessageSegment(type = MessageSegmentType.TEXT, text = "Checked repo."),
                    ),
                status = MessageStatus.COMPLETE,
            )

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = populatedTab,
                    messages = listOf(msg),
                    isLoading = false,
                    isConnected = true,
                    toolCallDetailsFlow = detailsFlow,
                    actions =
                        ChatWorkspaceActions(
                            onLoadToolDetails = { _, toolId, _, force ->
                                loadCalls.add(toolId to force)
                            },
                        ),
                )
            }
        }
        composeRule.waitForIdle()

        // Collapsed tool row must not fetch details eagerly.
        assertEquals(emptyList<Pair<String, Boolean>>(), loadCalls)

        // Expanding triggers on-demand load and displays loading indicator.
        composeRule.onNodeWithTag("tool_call_card_tc_lazy").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("tc_lazy" to false), loadCalls)
        composeRule.onNodeWithTag("tool_details_loading_tc_lazy").assertIsDisplayed()

        // Error state shows Retry button and calls force = true.
        detailsFlow.value = mapOf(key to ToolCallDetailState.Error("timeout"))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("tool_details_retry_tc_lazy").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("tc_lazy" to false, "tc_lazy" to true), loadCalls)

        // Loaded state renders full inputJson and output.
        detailsFlow.value =
            mapOf(
                key to
                    ToolCallDetailState.Loaded(
                        inputJson = """{"command":"git status"}""",
                        output = "On branch main",
                        status = ToolCallStatus.DONE,
                    ),
            )
        composeRule.waitForIdle()
        composeRule.onNodeWithText("On branch main").assertIsDisplayed()
    }
}
