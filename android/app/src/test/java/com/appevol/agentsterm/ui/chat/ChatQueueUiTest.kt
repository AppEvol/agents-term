package com.appevol.agentsterm.ui.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.OutgoingDeliveryState
import com.appevol.agentsterm.data.OutgoingTarget
import com.appevol.agentsterm.data.PendingOutgoingMessage
import com.appevol.agentsterm.data.QueuedMessage
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp")
class ChatQueueUiTest {

    @get:Rule val composeRule = createComposeRule()

    private val workingTab =
        TabRecord(
            id = "tab_1",
            title = "Antigravity · app",
            agent = AgentKind.Agy,
            cwd = "/home/ned/projects/agents-term",
            status = TabStatus.WORKING,
            statusDetail = "Antigravity is thinking…",
        )

    @Test
    fun tappingSendWhileWorkingQueuesDraftAndEmptyTapShowsHintWithoutInterrupting() {
        val sent = mutableListOf<String>()
        val forced = mutableListOf<String?>()

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = workingTab,
                    messages = emptyList(),
                    isLoading = false,
                    isConnected = true,
                    actions =
                        ChatWorkspaceActions(
                            onSendMessage = { sent.add(it) },
                            onInterrupt = { forced.add("<legacy>") },
                            onForceInterrupt = { forced.add(it) },
                        ),
                )
            }
        }

        // Single-tap stop button no longer exists; empty tap shows hold hint instead of
        // interrupting
        assertTrue(
            composeRule.onAllNodesWithTag("stop_agent_button").fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("send_button").performClick()
        composeRule.onNodeWithTag("hold_to_interrupt_hint").assertIsDisplayed()
        assertTrue("Single tap while working must never interrupt", forced.isEmpty())
        assertTrue(sent.isEmpty())

        // Typing a message and tapping send queues it by default without interrupting
        composeRule.onNodeWithTag("composer_input").performTextInput("Follow-up prompt")
        composeRule.onNodeWithTag("send_button").performClick()
        assertEquals(listOf("Follow-up prompt"), sent)
        assertTrue("Queueing a message must not interrupt", forced.isEmpty())
    }

    @Test
    fun queuedMessagesTrayDisplaysItemsAndAllowsRemoval() {
        val removed = mutableListOf<String>()
        val queued =
            listOf(
                QueuedMessage(id = "q_1", text = "First queued task"),
                QueuedMessage(id = "q_2", text = "Second queued task"),
            )

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = workingTab.copy(queuedMessages = queued),
                    messages = emptyList(),
                    isLoading = false,
                    isConnected = true,
                    actions =
                        ChatWorkspaceActions(
                            onRemoveQueuedMessage = { removed.add(it) },
                        ),
                )
            }
        }

        composeRule.onNodeWithTag("queued_messages_tray").assertIsDisplayed()
        composeRule.onNodeWithText("Queued (2)").assertIsDisplayed()
        composeRule.onNodeWithText("Hold send to interrupt & run").assertIsDisplayed()
        composeRule.onNodeWithText("First queued task").assertIsDisplayed()
        composeRule.onNodeWithText("Second queued task").assertIsDisplayed()

        composeRule.onNodeWithTag("remove_queued_q_1").performClick()
        assertEquals(listOf("q_1"), removed)
    }

    @Test
    fun pressingAndHoldingSendForcesInterruptAndIncludesDraft() {
        val sent = mutableListOf<String>()
        val forced = mutableListOf<String?>()

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab =
                        workingTab.copy(
                            queuedMessages =
                                listOf(QueuedMessage(id = "q_1", text = "Queued first")),
                        ),
                    messages = emptyList(),
                    isLoading = false,
                    isConnected = true,
                    actions =
                        ChatWorkspaceActions(
                            onSendMessage = { sent.add(it) },
                            onForceInterrupt = { forced.add(it) },
                        ),
                )
            }
        }

        composeRule.onNodeWithTag("composer_input").performTextInput("Urgent change")
        composeRule.onNodeWithTag("send_button").performTouchInput { longClick() }

        assertEquals(listOf<String?>("Urgent change"), forced)
        assertTrue("Long press must force interrupt instead of normal send", sent.isEmpty())
    }

    @Test
    fun pressingAndHoldingEmptySendStopsAgentAndDraggingOffCancelsHold() {
        val forced = mutableListOf<String?>()

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = workingTab,
                    messages = emptyList(),
                    isLoading = false,
                    isConnected = true,
                    actions =
                        ChatWorkspaceActions(
                            onForceInterrupt = { forced.add(it) },
                        ),
                )
            }
        }

        // Dragging finger off the button during hold cancels the interrupt
        composeRule.onNodeWithTag("send_button").performTouchInput {
            down(center)
            advanceEventTime(150L)
            moveBy(Offset(-250f, 0f))
            advanceEventTime(600L)
            up()
        }
        assertTrue("Dragging off send button must cancel hold-to-interrupt", forced.isEmpty())

        // Holding without dragging off triggers interrupt with null draft
        composeRule.onNodeWithTag("send_button").performTouchInput { longClick() }
        assertEquals(listOf<String?>(null), forced)
    }

    @Test
    fun workingAnimationsAppearOnlyWhileActiveAndStreaming() {
        val streamingMsg =
            ChatMessage(
                id = "msg_stream",
                model = "model-a",
                tabId = "tab_1",
                role = MessageRole.ASSISTANT,
                text = "",
                status = MessageStatus.STREAMING,
            )

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = workingTab,
                    messages = listOf(streamingMsg),
                    throughput = mapOf("model-a" to "50 tokens/s"),
                    isLoading = false,
                    isConnected = true,
                )
            }
        }

        composeRule.onNodeWithTag("working_progress_bar").assertDoesNotExist()
        composeRule
            .onNodeWithTag("composer_status_detail")
            .assertIsDisplayed()
            .assertTextEquals("Antigravity is thinking…")
        composeRule
            .onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate))
            .assertCountEquals(0)
        composeRule.onNodeWithTag("streaming_working_badge").assertIsDisplayed()
        composeRule.onNodeWithText("50 tokens/s").assertIsDisplayed()
        composeRule.onNodeWithTag("streaming_activity_indicator").assertIsDisplayed()
    }

    @Test
    fun optimisticSendingAndFailedUserBubblesSupportRetryAndDismiss() {
        val retried = mutableListOf<String>()
        val dismissed = mutableListOf<String>()
        val idleTab = workingTab.copy(status = TabStatus.IDLE, statusDetail = null)
        val pendingSending =
            PendingOutgoingMessage(
                clientMutationId = "mut-sending",
                tabId = "tab_1",
                text = "Optimistic prompt",
                target = OutgoingTarget.MESSAGE,
                deliveryState = OutgoingDeliveryState.SENDING,
            )
        val pendingFailed =
            PendingOutgoingMessage(
                clientMutationId = "mut-failed",
                tabId = "tab_1",
                text = "Failed prompt",
                target = OutgoingTarget.MESSAGE,
                deliveryState = OutgoingDeliveryState.FAILED,
                errorMessage = "Connection timed out",
                isRetryable = true,
            )

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = idleTab,
                    messages = emptyList(),
                    pendingOutgoing = listOf(pendingSending, pendingFailed),
                    isLoading = false,
                    isConnected = true,
                    actions =
                        ChatWorkspaceActions(
                            onRetryPendingOutgoing = { retried.add(it) },
                            onDismissPendingOutgoing = { dismissed.add(it) },
                        ),
                )
            }
        }

        // Empty chat state must be hidden while optimistic messages exist.
        composeRule.onNodeWithTag("empty_chat_agent_icon").assertDoesNotExist()
        composeRule.onNodeWithText("Optimistic prompt").assertIsDisplayed()
        composeRule.onNodeWithTag("pending_message_sending_mut-sending").assertIsDisplayed()
        composeRule.onNodeWithText("Failed prompt").assertIsDisplayed()
        composeRule.onNodeWithTag("pending_message_failed_mut-failed").assertIsDisplayed()

        composeRule.onNodeWithTag("retry_pending_mut-failed").performClick()
        assertEquals(listOf("mut-failed"), retried)

        composeRule.onNodeWithTag("dismiss_pending_mut-failed").performClick()
        assertEquals(listOf("mut-failed"), dismissed)
    }

    @Test
    fun optimisticQueuedItemRendersInTrayAndAllowsRetryAndDismiss() {
        val retried = mutableListOf<String>()
        val dismissed = mutableListOf<String>()
        val pendingQueued =
            PendingOutgoingMessage(
                clientMutationId = "mut-q-fail",
                tabId = "tab_1",
                text = "Queued follow-up",
                target = OutgoingTarget.QUEUE,
                deliveryState = OutgoingDeliveryState.FAILED,
                errorMessage = "Queue full",
                isRetryable = true,
            )

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = workingTab,
                    messages = emptyList(),
                    pendingOutgoing = listOf(pendingQueued),
                    isLoading = false,
                    isConnected = true,
                    actions =
                        ChatWorkspaceActions(
                            onRetryPendingOutgoing = { retried.add(it) },
                            onDismissPendingOutgoing = { dismissed.add(it) },
                        ),
                )
            }
        }

        composeRule.onNodeWithTag("queued_messages_tray").assertIsDisplayed()
        composeRule.onNodeWithText("Queued (1)").assertIsDisplayed()
        composeRule.onNodeWithTag("pending_queued_item_mut-q-fail").assertIsDisplayed()
        composeRule.onNodeWithTag("retry_pending_queued_mut-q-fail").performClick()
        assertEquals(listOf("mut-q-fail"), retried)
        composeRule.onNodeWithTag("dismiss_pending_queued_mut-q-fail").performClick()
        assertEquals(listOf("mut-q-fail"), dismissed)
    }

    @Test
    fun queuedTrayDisappearsOncePendingQueuedItemClearsAfterCombinedDrain() {
        var tab by
            mutableStateOf(
                workingTab.copy(
                    queuedMessages =
                        listOf(
                            QueuedMessage(
                                id = "q_1",
                                text = "First queued follow-up",
                                clientMutationId = "mut-q-1",
                            ),
                        ),
                ),
            )
        var pending by
            mutableStateOf(
                listOf(
                    PendingOutgoingMessage(
                        clientMutationId = "mut-q-2",
                        tabId = "tab_1",
                        text = "Final urgent follow-up",
                        target = OutgoingTarget.QUEUE,
                        isInterruptWithPrompt = true,
                        processQueue = true,
                        deliveryState = OutgoingDeliveryState.SENDING,
                    ),
                ),
            )

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = tab,
                    messages = emptyList(),
                    pendingOutgoing = pending,
                    isLoading = false,
                    isConnected = true,
                )
            }
        }

        composeRule.onNodeWithTag("queued_messages_tray").assertIsDisplayed()
        composeRule.onNodeWithText("Queued (2)").assertIsDisplayed()

        // After combined interrupt drain completes, both queuedMessages and pendingOutgoing clear.
        tab = tab.copy(queuedMessages = emptyList())
        pending = emptyList()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("queued_messages_tray").assertDoesNotExist()
    }
}
