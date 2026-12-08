package com.appevol.agentsterm.ui.chat

import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.unit.IntSize
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageSegment
import com.appevol.agentsterm.data.MessageSegmentType
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.OutgoingDeliveryState
import com.appevol.agentsterm.data.OutgoingTarget
import com.appevol.agentsterm.data.PendingOutgoingMessage
import com.appevol.agentsterm.data.TabHistoryUiState
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.ToolCallStatus
import com.appevol.agentsterm.data.UsageStats
import com.appevol.agentsterm.ui.markdown.LocalMarkdownParseDispatcher
import com.appevol.agentsterm.ui.markdown.MdBlock
import com.appevol.agentsterm.ui.markdown.MdInline
import com.appevol.agentsterm.ui.markdown.NoMagnifier
import com.appevol.agentsterm.ui.markdown.SelectionToolbarTestHarness
import com.appevol.agentsterm.ui.markdown.VIRTUALIZED_CODE_BLOCK_THRESHOLD_LINES
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [36],
    qualifiers = "w411dp-h915dp-420dpi",
    shadows = [NoMagnifier::class],
)
class ChatMessageSelectionSheetTest {

    @get:Rule val composeRule = createComposeRule()

    private val testTab =
        TabRecord(
            id = "tab_select_sheet",
            title = "Claude · agents-term",
            agent = AgentKind.Claude,
            cwd = "/home/ned/projects/agents-term",
            status = TabStatus.IDLE,
        )

    private class RecordingHapticFeedback : HapticFeedback {
        val events = mutableListOf<HapticFeedbackType>()

        override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
            events.add(hapticFeedbackType)
        }
    }

    @Composable
    private fun TestChat(
        messages: List<ChatMessage>,
        tab: TabRecord = testTab,
        pendingOutgoing: List<PendingOutgoingMessage> = emptyList(),
        historyState: TabHistoryUiState = TabHistoryUiState(isLoading = false),
        haptic: HapticFeedback? = null,
        uriHandler: UriHandler? = null,
    ) {
        val parseDispatcher = remember { UnconfinedTestDispatcher() }
        val effectiveHaptic = haptic ?: LocalHapticFeedback.current
        val effectiveUriHandler = uriHandler ?: LocalUriHandler.current
        CompositionLocalProvider(
            LocalMarkdownParseDispatcher provides parseDispatcher,
            LocalHapticFeedback provides effectiveHaptic,
            LocalUriHandler provides effectiveUriHandler,
        ) {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = tab,
                    messages = messages,
                    isLoading = false,
                    isConnected = true,
                    agentLabel = "Claude",
                    pendingOutgoing = pendingOutgoing,
                    historyState = historyState,
                )
            }
        }
    }

    @Test
    fun longPressOnMarkdownBlockListTableCodeChunkAndUserMessageOpensSheet() {
        val haptic = RecordingHapticFeedback()
        val codeLines =
            (1..(VIRTUALIZED_CODE_BLOCK_THRESHOLD_LINES + 6)).joinToString("\n") {
                "val line_$it = $it"
            }
        val assistantMarkdown =
            """
            Paragraph alpha content.

            - List item beta

            | ColA | ColB |
            | --- | --- |
            | CellGamma | CellDelta |

            ```kotlin
            $codeLines
            ```
            """
                .trimIndent()
        val messages =
            listOf(
                ChatMessage(
                    id = "u1",
                    tabId = testTab.id,
                    role = MessageRole.USER,
                    text = "User prompt omega",
                ),
                ChatMessage(
                    id = "a1",
                    tabId = testTab.id,
                    role = MessageRole.ASSISTANT,
                    text = assistantMarkdown,
                    status = MessageStatus.COMPLETE,
                ),
            )

        composeRule.setContent { TestChat(messages = messages, haptic = haptic) }
        composeRule.waitForIdle()

        // 1. Long-press virtualized code chunk at the bottom of the feed -> overlay -> Select text.
        composeRule.onNodeWithText("val line_30", substring = true).performTouchInput {
            longClick()
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_message_action_overlay").assertIsDisplayed()
        composeRule.onNodeWithTag("message_action_select_text").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_message_selection_sheet").assertIsDisplayed()
        composeRule
            .onNode(
                hasAnyAncestor(hasTestTag("select_text_sheet_body")) and
                    hasText("Paragraph alpha content.", substring = true),
            )
            .assertExists()
        assertEquals(listOf(HapticFeedbackType.LongPress), haptic.events)
        composeRule.onNodeWithTag("select_text_done_button").performClick()
        composeRule.waitForIdle()
        composeRule.onAllNodesWithTag("chat_message_selection_sheet").assertCountEquals(0)

        // Scroll to the top so user bubble, paragraph, list item, and table row are visible.
        composeRule.onNodeWithTag("chat_message_list").performScrollToIndex(0)
        composeRule.waitForIdle()

        // 2. Long-press user message bubble -> overlay -> Select text.
        composeRule.onNodeWithText("User prompt omega").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_message_action_overlay").assertIsDisplayed()
        composeRule.onNodeWithTag("message_action_select_text").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_message_selection_sheet").assertIsDisplayed()
        composeRule
            .onNode(
                hasAnyAncestor(hasTestTag("select_text_sheet_body")) and
                    hasText("User prompt omega"),
            )
            .assertIsDisplayed()
        composeRule.onNodeWithTag("select_text_done_button").performClick()
        composeRule.waitForIdle()

        // 3. Long-press markdown paragraph, list item, and table row -> overlay -> Select text.
        for (targetText in listOf("Paragraph alpha content.", "List item beta", "CellGamma")) {
            composeRule.onNodeWithText(targetText, substring = true).performTouchInput {
                longClick()
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("chat_message_action_overlay").assertIsDisplayed()
            composeRule.onNodeWithTag("message_action_select_text").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("chat_message_selection_sheet").assertIsDisplayed()
            composeRule.onNodeWithTag("select_text_done_button").performClick()
            composeRule.waitForIdle()
            composeRule.onAllNodesWithTag("chat_message_selection_sheet").assertCountEquals(0)
        }
        assertEquals(5, haptic.events.size)
    }

    @Test
    fun longPressOnNonSelectableChromeAndHeadersDoesNotOpenSheetWhileOffsetFeedItemStillWorks() {
        val toolCall =
            ToolCallItem(
                id = "tool_1",
                name = "Read",
                inputSummary = "ChatScreen.kt",
                status = ToolCallStatus.DONE,
            )
        val messages =
            listOf(
                ChatMessage(
                    id = "a1",
                    tabId = testTab.id,
                    role = MessageRole.ASSISTANT,
                    text = "Selectable reply below headers.",
                    toolCalls = listOf(toolCall),
                    segments =
                        listOf(
                            MessageSegment(type = MessageSegmentType.TOOL, toolCallId = "tool_1"),
                            MessageSegment(
                                type = MessageSegmentType.TEXT,
                                text = "Selectable reply below headers.",
                            ),
                        ),
                    status = MessageStatus.COMPLETE,
                    usage = UsageStats(inputTokens = 55L, outputTokens = 77L),
                ),
            )
        val historyState =
            TabHistoryUiState(
                isLoading = false,
                isSynced = true,
                hasMoreBefore = true,
                historyError = "Temporary sync issue",
            )

        composeRule.setContent {
            TestChat(messages = messages, historyState = historyState)
        }
        composeRule.waitForIdle()

        // Non-message leading headers must NOT open the message action overlay or selection sheet.
        for (tag in listOf("chat_history_error_banner", "load_earlier_messages_button")) {
            composeRule.onNodeWithTag(tag).performTouchInput { longClick() }
            composeRule.waitForIdle()
            composeRule.onAllNodesWithTag("chat_message_action_overlay").assertCountEquals(0)
            composeRule.onAllNodesWithTag("chat_message_selection_sheet").assertCountEquals(0)
        }

        // Long-pressing the actual Markdown block below those 2 leading header items still resolves
        // the exact message through headerItemCount offset accounting.
        composeRule.onNodeWithText("Selectable reply below headers.").performTouchInput {
            longClick()
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_message_action_overlay").assertIsDisplayed()
        composeRule.onNodeWithTag("message_action_select_text").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_message_selection_sheet").assertIsDisplayed()
    }

    @Test
    fun verticalAndHorizontalDragsCancelLongPressAndKeepScrollingWorking() {
        val longBody =
            (1..25).joinToString("\n\n") { idx ->
                "SCROLL_PARA_${idx.toString().padStart(2, '0')}: Multi-line body text for scroll check."
            }
        val wideTable =
            """
            | Device | Width | Height | Density | Scale | Released | Chipset | Battery |
            | --- | --- | --- | --- | --- | --- | --- | --- |
            | Pixel 9a | 412dp | 923dp | 420dpi | 2.625 | 2025 | Tensor G4 | 5100mAh |
            | Galaxy S25 | 360dp | 780dp | 480dpi | 3.0 | 2025 | Snapdragon 8 Elite | 4000mAh |
            """
                .trimIndent()
        val messages =
            listOf(
                ChatMessage(
                    id = "a1",
                    tabId = testTab.id,
                    role = MessageRole.ASSISTANT,
                    text = "$longBody\n\n$wideTable",
                    status = MessageStatus.COMPLETE,
                ),
            )

        composeRule.setContent { TestChat(messages = messages) }
        composeRule.waitForIdle()

        // 1. Horizontal swipe on wide virtualized table scrolls horizontally and does NOT open
        // the Select Text sheet.
        val beforeLeft =
            composeRule.onNodeWithText("Pixel 9a").fetchSemanticsNode().boundsInRoot.left
        composeRule.onNodeWithText("Pixel 9a").performTouchInput {
            swipeLeft(startX = right - 10f, endX = left + 10f, durationMillis = 650L)
        }
        composeRule.waitForIdle()
        val afterLeft =
            composeRule.onNodeWithText("Pixel 9a").fetchSemanticsNode().boundsInRoot.left
        assertTrue(
            "Expected horizontal table scroll (delta=${beforeLeft - afterLeft})",
            beforeLeft - afterLeft > 20f,
        )
        composeRule.onAllNodesWithTag("chat_message_action_overlay").assertCountEquals(0)
        composeRule.onAllNodesWithTag("chat_message_selection_sheet").assertCountEquals(0)

        // 2. Slow vertical drag (> longPressTimeoutMillis) past touch slop scrolls the feed and
        // does NOT trigger the long-press overlay.
        composeRule.onNodeWithTag("chat_message_list").performTouchInput {
            swipeDown(
                startY = height * 0.25f,
                endY = height * 0.85f,
                durationMillis = 700L,
            )
        }
        composeRule.waitForIdle()
        composeRule.onAllNodesWithTag("chat_message_action_overlay").assertCountEquals(0)
        composeRule.onAllNodesWithTag("chat_message_selection_sheet").assertCountEquals(0)
    }

    @Test
    fun linkTapOpensLinkWithoutOpeningSheetAndLongPressOnLinkOpensSheetWithoutFiringLink() {
        val openedUris = mutableListOf<String>()
        val handler =
            object : UriHandler {
                override fun openUri(uri: String) {
                    openedUris.add(uri)
                }
            }
        val messages =
            listOf(
                ChatMessage(
                    id = "a1",
                    tabId = testTab.id,
                    role = MessageRole.ASSISTANT,
                    text = "[Open docs](https://example.com/select-sheet)",
                    status = MessageStatus.COMPLETE,
                ),
            )

        composeRule.setContent { TestChat(messages = messages, uriHandler = handler) }
        composeRule.waitForIdle()

        // Short tap opens the link and does not open the action overlay or Select Text sheet.
        composeRule.onNodeWithText("Open docs").performTouchInput { click() }
        composeRule.waitForIdle()
        assertEquals(listOf("https://example.com/select-sheet"), openedUris)
        composeRule.onAllNodesWithTag("chat_message_action_overlay").assertCountEquals(0)
        composeRule.onAllNodesWithTag("chat_message_selection_sheet").assertCountEquals(0)

        // Long-pressing the same link opens the action overlay (and Select Text) while suppressing
        // the link click on finger-up.
        composeRule.onNodeWithText("Open docs").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_message_action_overlay").assertIsDisplayed()
        assertEquals(
            "Long-press finger-up must not also fire the underlying Markdown link",
            1,
            openedUris.size,
        )
        composeRule.onNodeWithTag("message_action_select_text").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_message_selection_sheet").assertIsDisplayed()
    }

    @Test
    fun longPressSurvivesStreamingDeltasWithoutRestartingGestureDetector() {
        var streamingText by mutableStateOf("Streaming initial prefix")
        val streamingTab = testTab.copy(status = TabStatus.WORKING)

        composeRule.setContent {
            TestChat(
                tab = streamingTab,
                messages =
                    listOf(
                        ChatMessage(
                            id = "a_stream",
                            tabId = streamingTab.id,
                            role = MessageRole.ASSISTANT,
                            text = streamingText,
                            status = MessageStatus.STREAMING,
                        ),
                    ),
            )
        }
        composeRule.waitForIdle()

        // Press down, hold partway, mutate streaming message text mid-hold, then finish hold.
        composeRule.onNodeWithText("Streaming initial prefix").performTouchInput {
            down(center)
            advanceEventTime(200L)
        }
        streamingText = "Streaming initial prefix plus live delta"
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Streaming initial prefix plus live delta").performTouchInput {
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100L)
            up()
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("chat_message_action_overlay").assertIsDisplayed()
        composeRule.onNodeWithTag("message_action_select_text").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_message_selection_sheet").assertIsDisplayed()
        composeRule
            .onNode(
                hasAnyAncestor(hasTestTag("select_text_sheet_body")) and
                    hasText("Streaming initial prefix plus live delta"),
            )
            .assertIsDisplayed()
    }

    @Test
    fun footerSelectTextButtonOpensSheetCopyAllCopiesMessageAndDoneDismisses() {
        val selection = SelectionToolbarTestHarness()
        val messages =
            listOf(
                ChatMessage(
                    id = "u1",
                    tabId = testTab.id,
                    role = MessageRole.USER,
                    text = "git status --short",
                ),
                ChatMessage(
                    id = "a1",
                    tabId = testTab.id,
                    role = MessageRole.ASSISTANT,
                    text = "Clean working tree.\n\nRun `git log -n 1`.",
                    status = MessageStatus.COMPLETE,
                ),
            )

        composeRule.setContent { selection.Provide { TestChat(messages = messages) } }
        composeRule.waitForIdle()

        // Assistant footer Select text button -> Copy all -> Done.
        composeRule.onNodeWithTag("select_text_button_a1").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_message_selection_sheet").assertIsDisplayed()

        composeRule.onNodeWithTag("select_text_copy_all_button").performClick()
        composeRule.waitForIdle()
        assertEquals("Clean working tree.\n\nRun `git log -n 1`.", selection.copiedText)
        composeRule.onNodeWithText("Copied").assertIsDisplayed()

        composeRule.onNodeWithTag("select_text_done_button").performClick()
        composeRule.waitForIdle()
        composeRule.onAllNodesWithTag("chat_message_selection_sheet").assertCountEquals(0)

        // User footer Select text button -> Copy all -> Done.
        composeRule.onNodeWithTag("select_text_button_u1").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_message_selection_sheet").assertIsDisplayed()
        composeRule.onNodeWithTag("select_text_copy_all_button").performClick()
        composeRule.waitForIdle()
        assertEquals("git status --short", selection.copiedText)
        composeRule.onNodeWithTag("select_text_done_button").performClick()
        composeRule.waitForIdle()
        composeRule.onAllNodesWithTag("chat_message_selection_sheet").assertCountEquals(0)
    }

    @Test
    fun multiSegmentAssistantMessageWithInterleavedToolsSelectsAcrossTextSegmentsOnly() {
        val selection = SelectionToolbarTestHarness()
        val tool =
            ToolCallItem(
                id = "t1",
                name = "Read",
                inputSummary = "TOOL_NOISE_EXCLUDED",
                status = ToolCallStatus.DONE,
            )
        val messages =
            listOf(
                ChatMessage(
                    id = "a_multi",
                    tabId = testTab.id,
                    role = MessageRole.ASSISTANT,
                    text = "Before tool `alpha_fn`\n\nAfter tool `beta_fn`",
                    toolCalls = listOf(tool),
                    segments =
                        listOf(
                            MessageSegment(
                                type = MessageSegmentType.TEXT,
                                text = "Before tool `alpha_fn`",
                            ),
                            MessageSegment(type = MessageSegmentType.TOOL, toolCallId = "t1"),
                            MessageSegment(
                                type = MessageSegmentType.TEXT,
                                text = "After tool `beta_fn`",
                            ),
                        ),
                    status = MessageStatus.COMPLETE,
                ),
            )

        composeRule.setContent { selection.Provide { TestChat(messages = messages) } }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("select_text_button_a_multi").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_message_selection_sheet").assertIsDisplayed()

        composeRule
            .onNode(
                hasAnyAncestor(hasTestTag("select_text_sheet_body")) and
                    hasText("Before tool", substring = true),
            )
            .performTouchInput { longClick() }
        composeRule.waitForIdle()

        val selectAll = composeRule.runOnUiThread {
            selection.toolbar.action(TextContextMenuKeys.SelectAllKey)
        }
        assertNotNull(selectAll)
        composeRule.runOnUiThread { checkNotNull(selectAll).invoke() }
        composeRule.waitForIdle()
        composeRule.runOnUiThread {
            checkNotNull(selection.toolbar.action(TextContextMenuKeys.CopyKey)).invoke()
        }
        composeRule.waitForIdle()

        val copied = checkNotNull(selection.copiedText)
        assertTrue(
            "Expected first segment clean text: $copied",
            copied.contains("Before tool alpha_fn"),
        )
        assertTrue(
            "Expected second segment clean text: $copied",
            copied.contains("After tool beta_fn"),
        )
        assertFalse(
            "Tool summary should not appear in Select Text sheet: $copied",
            copied.contains("TOOL_NOISE_EXCLUDED"),
        )
    }

    @Test
    fun normalTapsOnToolAccordionsStillWorkAndOptimisticPendingUserMessageCanOpenSelectSheet() {
        val tool =
            ToolCallItem(
                id = "t_tap",
                name = "Read",
                inputSummary = "ChatScreen.kt",
                inputJson = """{"path":"ChatScreen.kt"}""",
                output = "OK_TOOL_OUTPUT_BODY",
                status = ToolCallStatus.DONE,
            )
        val pending =
            PendingOutgoingMessage(
                clientMutationId = "mut_1",
                tabId = testTab.id,
                text = "Optimistic pending command",
                target = OutgoingTarget.MESSAGE,
                deliveryState = OutgoingDeliveryState.SENDING,
            )
        val messages =
            listOf(
                ChatMessage(
                    id = "a_tap",
                    tabId = testTab.id,
                    role = MessageRole.ASSISTANT,
                    text = "Done checking.",
                    toolCalls = listOf(tool),
                    segments =
                        listOf(
                            MessageSegment(type = MessageSegmentType.TOOL, toolCallId = "t_tap"),
                            MessageSegment(
                                type = MessageSegmentType.TEXT,
                                text = "Done checking.",
                            ),
                        ),
                    status = MessageStatus.COMPLETE,
                ),
            )

        composeRule.setContent {
            TestChat(messages = messages, pendingOutgoing = listOf(pending))
        }
        composeRule.waitForIdle()

        // Normal tap on tool accordion expands details without opening Select Text sheet.
        composeRule.onNodeWithTag("tool_call_card_t_tap").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("OK_TOOL_OUTPUT_BODY", substring = true).assertIsDisplayed()
        composeRule.onAllNodesWithTag("chat_message_selection_sheet").assertCountEquals(0)

        // Long-pressing an optimistic pending user message (not yet in server `messages`) opens
        // the action overlay (with Select text available and Reply/Pin gated until committed).
        composeRule.onNodeWithText("Optimistic pending command").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_message_action_overlay").assertIsDisplayed()
        composeRule.onAllNodesWithTag("message_action_reply").assertCountEquals(0)
        composeRule.onAllNodesWithTag("message_action_pin").assertCountEquals(0)
        composeRule.onNodeWithTag("message_action_select_text").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_message_selection_sheet").assertIsDisplayed()
        composeRule
            .onNode(
                hasAnyAncestor(hasTestTag("select_text_sheet_body")) and
                    hasText("Optimistic pending command"),
            )
            .assertIsDisplayed()
    }

    @Test
    fun openingSelectionSheetWithFeedStoreReusesCommittedBlocksAndRenderCache() {
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val store =
            ChatFeedStore(
                scope = storeScope,
                parseDispatcher = UnconfinedTestDispatcher(),
            )
        val messages =
            listOf(
                ChatMessage(
                    id = "a_cached",
                    tabId = testTab.id,
                    role = MessageRole.ASSISTANT,
                    text =
                        """
                        Cached paragraph with `inline_token` and [docs](https://example.com/cache).

                        | Stage | Cost |
                        | :--- | ---: |
                        | Sheet | 0ms |
                        """
                            .trimIndent(),
                    status = MessageStatus.COMPLETE,
                ),
            )
        val activeFeed = store.updateTab(ChatFeedInput.fromTab(testTab, messages))

        try {
            composeRule.setContent {
                AgentsTermTheme {
                    ChatWorkspaceContent(
                        tab = testTab,
                        feedSnapshot = activeFeed.snapshot,
                        renderCache = requireNotNull(activeFeed.renderCache),
                        selectionBlocksLookup = activeFeed.selectionBlocksLookup,
                        isLoading = false,
                        isConnected = true,
                    )
                }
            }
            composeRule.waitForIdle()

            val renderCache = requireNotNull(activeFeed.renderCache)
            val initialInlineBuilds = renderCache.inlineTextCache.buildCount
            assertTrue("Expected initial inline builds >= 1", initialInlineBuilds >= 1)

            // Opening Select Text sheet must reuse both committed parsed MdBlocks and
            // MarkdownRenderCache's InlineTextCache without rebuilding inline spans.
            composeRule.onNodeWithTag("select_text_button_a_cached").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("chat_message_selection_sheet").assertIsDisplayed()
            composeRule
                .onNode(
                    hasAnyAncestor(hasTestTag("select_text_sheet_body")) and
                        hasText("Cached paragraph", substring = true),
                )
                .assertIsDisplayed()

            assertEquals(
                "Opening Select Text sheet should reuse cached inline text via LocalMarkdownRenderCache",
                initialInlineBuilds,
                renderCache.inlineTextCache.buildCount,
            )
        } finally {
            store.close()
            storeScope.cancel()
        }
    }

    @Test
    fun findFeedItemAtYRespectsViewportStartOffsetHeaderCountAndBounds() {
        val item0 =
            ChatFeedItem.MarkdownBlock(
                key = "a1:text:0:md:0",
                messageId = "a1",
                block = MdBlock.Paragraph(listOf(MdInline.Text("First"))),
                isFirstInSegment = true,
            )
        val item1 =
            ChatFeedItem.MarkdownBlock(
                key = "a1:text:0:md:1",
                messageId = "a1",
                block = MdBlock.Paragraph(listOf(MdInline.Text("Second"))),
                isFirstInSegment = false,
            )
        val feedItems = listOf(item0, item1)

        // Simulates top contentPadding = 40px (viewportStartOffset = -40), 1 leading header item,
        // item0 partially scrolled under top padding (offset = -20, size = 100), item1 below it
        // (offset = 80, size = 100), and bottom sentinel at index 3 (offset = 180, size = 40).
        val layoutInfo =
            FakeLazyListLayoutInfo(
                viewportStartOffset = -40,
                visibleItemsInfo =
                    listOf(
                        FakeLazyListItemInfo(
                            index = 0,
                            key = "load_earlier_messages",
                            offset = -70,
                            size = 50,
                        ),
                        FakeLazyListItemInfo(index = 1, key = item0.key, offset = -20, size = 100),
                        FakeLazyListItemInfo(index = 2, key = item1.key, offset = 80, size = 100),
                        FakeLazyListItemInfo(
                            index = 3,
                            key = "__chat_bottom_sentinel__",
                            offset = 180,
                            size = 40,
                        ),
                    ),
            )

        // localY = 10 -> contentY = -30 -> hits header item (index 0) -> null
        assertNull(
            findFeedItemAtY(layoutInfo, localY = 10f, headerItemCount = 1, feedItems = feedItems),
        )
        // localY = 25 -> contentY = -15 -> inside item0 [-20, 80) -> item0
        assertSame(
            item0,
            findFeedItemAtY(layoutInfo, localY = 25f, headerItemCount = 1, feedItems = feedItems),
        )
        // localY = 150 -> contentY = 110 -> inside item1 [80, 180) -> item1
        assertSame(
            item1,
            findFeedItemAtY(layoutInfo, localY = 150f, headerItemCount = 1, feedItems = feedItems),
        )
        // localY = 230 -> contentY = 190 -> hits bottom sentinel [180, 220) -> null
        assertNull(
            findFeedItemAtY(layoutInfo, localY = 230f, headerItemCount = 1, feedItems = feedItems),
        )
        // localY = 400 -> contentY = 360 -> below all items -> null
        assertNull(
            findFeedItemAtY(layoutInfo, localY = 400f, headerItemCount = 1, feedItems = feedItems),
        )
    }

    private data class FakeLazyListItemInfo(
        override val index: Int,
        override val key: Any,
        override val offset: Int,
        override val size: Int,
        override val contentType: Any? = null,
    ) : LazyListItemInfo

    private data class FakeLazyListLayoutInfo(
        override val visibleItemsInfo: List<LazyListItemInfo>,
        override val viewportStartOffset: Int,
        override val viewportEndOffset: Int = 900,
        override val totalItemsCount: Int = visibleItemsInfo.size,
        override val viewportSize: IntSize = IntSize(411, 900),
        override val orientation: Orientation = Orientation.Vertical,
        override val reverseLayout: Boolean = false,
        override val beforeContentPadding: Int = -viewportStartOffset,
        override val afterContentPadding: Int = 0,
        override val mainAxisItemSpacing: Int = 0,
    ) : LazyListLayoutInfo
}
