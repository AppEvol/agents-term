package com.appevol.agentsterm.ui.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageReplyRef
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
    fun holdToInterruptResetsOnDisconnectMidHold() {
        val forced = mutableListOf<String?>()
        var isConnected by mutableStateOf(true)

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = workingTab,
                    messages = emptyList(),
                    isLoading = false,
                    isConnected = isConnected,
                    actions = ChatWorkspaceActions(onForceInterrupt = { forced.add(it) }),
                )
            }
        }

        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.onNodeWithTag("send_button").performTouchInput { down(center) }
            composeRule.mainClock.advanceTimeBy(150L)
            composeRule.onNodeWithText("Keep holding to interrupt…").assertIsDisplayed()
            composeRule.runOnIdle { isConnected = false }
            repeat(2) { composeRule.mainClock.advanceTimeByFrame() }
            composeRule.onAllNodesWithText("Keep holding to interrupt…").assertCountEquals(0)
            composeRule.mainClock.advanceTimeBy(600L)
            composeRule.onNodeWithTag("send_button").performTouchInput { up() }
            assertTrue("Disconnect mid-hold must not interrupt", forced.isEmpty())
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    @Test
    fun holdToInterruptResetsOnTabSwitchMidHold() {
        val forced = mutableListOf<String?>()
        var currentTab by mutableStateOf(workingTab)
        val otherWorkingTab = workingTab.copy(id = "tab_2", title = "Antigravity · daemon")

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = currentTab,
                    messages = emptyList(),
                    isLoading = false,
                    isConnected = true,
                    actions = ChatWorkspaceActions(onForceInterrupt = { forced.add(it) }),
                )
            }
        }

        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.onNodeWithTag("send_button").performTouchInput { down(center) }
            composeRule.mainClock.advanceTimeBy(150L)
            composeRule.onNodeWithText("Keep holding to interrupt…").assertIsDisplayed()
            composeRule.runOnIdle { currentTab = otherWorkingTab }
            repeat(2) { composeRule.mainClock.advanceTimeByFrame() }
            composeRule.onAllNodesWithText("Keep holding to interrupt…").assertCountEquals(0)
            composeRule.mainClock.advanceTimeBy(600L)
            composeRule.onNodeWithTag("send_button").performTouchInput { up() }
            assertTrue("Tab switch mid-hold must not interrupt the new tab", forced.isEmpty())
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
    }

    @Test
    fun workingAnimationsAppearOnlyWhileActiveAndStreaming() {
        var streamingMsg by
            mutableStateOf(
                ChatMessage(
                    id = "msg_stream",
                    model = "model-a",
                    tabId = "tab_1",
                    role = MessageRole.ASSISTANT,
                    text = "",
                    status = MessageStatus.STREAMING,
                ),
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

        // Empty streaming reply shows the Working badge in the header and live status above the
        // composer, without an inline thinking indicator row in the feed.
        composeRule.onNodeWithTag("working_progress_bar").assertDoesNotExist()
        composeRule.onNodeWithTag("streaming_activity_indicator").assertDoesNotExist()
        composeRule
            .onNodeWithTag("composer_status_detail")
            .assertIsDisplayed()
            .assertTextEquals("Antigravity is thinking…")
        composeRule.onAllNodesWithText("Antigravity is thinking…").assertCountEquals(1)
        composeRule
            .onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate))
            .assertCountEquals(0)
        composeRule.onNodeWithTag("streaming_working_badge").assertIsDisplayed()
        composeRule.onNodeWithText("50 tokens/s").assertIsDisplayed()

        // Once streaming text arrives, the composer continues showing the live status line once.
        streamingMsg = streamingMsg.copy(text = "Inspecting files…")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("streaming_activity_indicator").assertDoesNotExist()
        composeRule
            .onNodeWithTag("composer_status_detail")
            .assertIsDisplayed()
            .assertTextEquals("Antigravity is thinking…")
        composeRule.onAllNodesWithText("Antigravity is thinking…").assertCountEquals(1)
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

    @Test
    fun queuedMessagesTrayCollapsesOverflowWithoutMidLineClippingAndTogglesExpand() {
        val queued =
            (1..5).map { idx ->
                QueuedMessage(id = "q_$idx", text = "Queued follow-up task #$idx")
            }

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = workingTab.copy(queuedMessages = queued),
                    messages = emptyList(),
                    isLoading = false,
                    isConnected = true,
                )
            }
        }

        composeRule.onNodeWithTag("queued_messages_tray").assertIsDisplayed()
        composeRule.onNodeWithText("Queued (5)").assertIsDisplayed()

        // First 3 items render completely inside the list bounds; items 4-5 are collapsed behind
        // the expand toggle instead of getting sliced mid-line.
        val listBounds = composeRule.onNodeWithTag("queued_messages_list").getBoundsInRoot()
        for (idx in 1..3) {
            val itemNode =
                composeRule.onNodeWithTag("queued_message_item_q_$idx").assertIsDisplayed()
            val itemBounds = itemNode.getBoundsInRoot()
            assertTrue(
                "Item $idx bottom (${itemBounds.bottom}) clipped past list (${listBounds.bottom})",
                itemBounds.bottom <= listBounds.bottom,
            )
        }
        composeRule.onNodeWithTag("queued_message_item_q_4").assertDoesNotExist()
        composeRule.onNodeWithTag("queued_message_item_q_5").assertDoesNotExist()

        composeRule
            .onNodeWithTag("queued_tray_expand_toggle")
            .assertIsDisplayed()
            .assertTextEquals("+2 more queued")
            .performClick()

        composeRule.onNodeWithTag("queued_message_item_q_4").assertIsDisplayed()
        composeRule.onNodeWithTag("queued_message_item_q_5").assertIsDisplayed()
        composeRule
            .onNodeWithTag("queued_tray_expand_toggle")
            .assertIsDisplayed()
            .assertTextEquals("Show less")
            .performClick()

        composeRule.onNodeWithTag("queued_message_item_q_4").assertDoesNotExist()
        composeRule.onNodeWithTag("queued_tray_expand_toggle").assertTextEquals("+2 more queued")
    }

    @Test
    fun queuedMessagesTrayShowsScrollOverflowIndicatorWhenExpandedListOverflows() {
        val queued =
            (1..12).map { idx ->
                QueuedMessage(
                    id = "q_$idx",
                    text = "Long queued prompt #$idx with enough detail to occupy a full row",
                )
            }

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = workingTab.copy(queuedMessages = queued),
                    messages = emptyList(),
                    isLoading = false,
                    isConnected = true,
                )
            }
        }

        composeRule
            .onNodeWithTag("queued_tray_expand_toggle")
            .assertIsDisplayed()
            .assertTextEquals("+9 more queued")
            .performClick()

        composeRule.waitForIdle()
        val scrollRange =
            composeRule
                .onNodeWithTag("queued_messages_list")
                .fetchSemanticsNode()
                .config[SemanticsProperties.VerticalScrollAxisRange]
        assertEquals(0f, scrollRange.value(), 0.01f)
        assertTrue(
            "Expected expanded queued list to overflow vertically",
            scrollRange.maxValue() > 0f,
        )
    }

    @Test
    fun queuedMessagesTrayKeepsFailedPendingItemVisibleWhenCollapsed() {
        val queued =
            (1..3).map { idx ->
                QueuedMessage(id = "q_$idx", text = "Queued task #$idx")
            }
        val failedPending =
            PendingOutgoingMessage(
                clientMutationId = "mut-q-fail-4",
                tabId = "tab_1",
                text = "Failed fourth task",
                target = OutgoingTarget.QUEUE,
                deliveryState = OutgoingDeliveryState.FAILED,
                errorMessage = "Network error",
                isRetryable = true,
            )
        val sendingPending =
            PendingOutgoingMessage(
                clientMutationId = "mut-q-send-5",
                tabId = "tab_1",
                text = "Sending fifth task",
                target = OutgoingTarget.QUEUE,
                deliveryState = OutgoingDeliveryState.SENDING,
            )

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = workingTab.copy(queuedMessages = queued),
                    messages = emptyList(),
                    pendingOutgoing = listOf(failedPending, sendingPending),
                    isLoading = false,
                    isConnected = true,
                )
            }
        }

        composeRule.onNodeWithText("Queued (5)").assertIsDisplayed()
        composeRule.onNodeWithTag("pending_queued_item_mut-q-fail-4").assertIsDisplayed()
        composeRule.onNodeWithTag("retry_pending_queued_mut-q-fail-4").assertIsDisplayed()
        composeRule.onNodeWithTag("pending_queued_item_mut-q-send-5").assertDoesNotExist()
        composeRule
            .onNodeWithTag("queued_tray_expand_toggle")
            .assertIsDisplayed()
            .assertTextEquals("+1 more queued")
    }

    @Test
    fun longPressingQueuedMessageOpensEditOverlayAndSubmitsUpdatedText() {
        val original =
            QueuedMessage(
                id = "q_1",
                text = "Original queued prompt",
                replyTo =
                    MessageReplyRef(
                        messageId = "msg_a1",
                        role = MessageRole.ASSISTANT,
                        preview = "Previous answer",
                    ),
            )
        var preparedId: String? = null
        var submitted: Triple<String, String, String?>? = null

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = workingTab.copy(queuedMessages = listOf(original)),
                    messages = emptyList(),
                    isLoading = false,
                    isConnected = true,
                    actions =
                        ChatWorkspaceActions(
                            onPrepareEditQueuedMessage = { preparedId = it.id },
                            onEditQueuedMessage = { queued, editedText, replyToId ->
                                submitted = Triple(queued.id, editedText, replyToId)
                                Result.success(Unit)
                            },
                        ),
                )
            }
        }

        composeRule.onNodeWithTag("queued_message_item_q_1").performTouchInput { longClick() }

        assertEquals("q_1", preparedId)
        composeRule.onNodeWithTag("edit_message_overlay").assertIsDisplayed()
        composeRule
            .onNodeWithTag("edit_message_title")
            .assertIsDisplayed()
            .assertTextEquals("Edit queued message")
        composeRule.onNodeWithTag("edit_message_notice").assertDoesNotExist()
        composeRule.onNodeWithTag("edit_message_reply_strip").assertIsDisplayed()

        composeRule.onNodeWithTag("edit_message_clear_reply").performClick()
        composeRule.onNodeWithTag("edit_message_reply_strip").assertDoesNotExist()

        composeRule.onNodeWithTag("edit_message_input").performTextClearance()
        composeRule.onNodeWithTag("edit_message_input").performTextInput("Updated queued prompt")
        composeRule.onNodeWithTag("edit_message_send").performClick()

        composeRule.waitForIdle()
        assertEquals(Triple("q_1", "Updated queued prompt", null), submitted)
        composeRule.onNodeWithTag("edit_message_overlay").assertDoesNotExist()
    }

    @Test
    fun editQueuedOverlayShowsNoticeAndDisablesSaveIfQueuedMessageDrainsWhileEditing() {
        var tab by
            mutableStateOf(
                workingTab.copy(
                    queuedMessages = listOf(QueuedMessage(id = "q_1", text = "Follow-up")),
                ),
            )

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = tab,
                    messages = emptyList(),
                    isLoading = false,
                    isConnected = true,
                    actions =
                        ChatWorkspaceActions(
                            onEditQueuedMessage = { _, _, _ -> Result.success(Unit) },
                        ),
                )
            }
        }

        composeRule.onNodeWithTag("queued_message_item_q_1").performTouchInput { longClick() }
        composeRule.onNodeWithTag("edit_message_overlay").assertIsDisplayed()
        composeRule.onNodeWithTag("edit_message_notice").assertDoesNotExist()

        // Simulate daemon draining the queue while user is still editing.
        tab = tab.copy(queuedMessages = emptyList())
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("edit_message_overlay").assertIsDisplayed()
        composeRule.onNodeWithTag("edit_message_notice").assertIsDisplayed()
        composeRule.onNodeWithTag("edit_message_send").assertIsNotEnabled()
    }
}
