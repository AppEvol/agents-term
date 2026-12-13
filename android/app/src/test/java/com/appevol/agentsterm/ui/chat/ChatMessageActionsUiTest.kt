package com.appevol.agentsterm.ui.chat

import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.MessageAttachment
import com.appevol.agentsterm.data.MessageReplyRef
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageSkill
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.PinnedMessageSummary
import com.appevol.agentsterm.data.ShellMode
import com.appevol.agentsterm.data.TabHistoryUiState
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.ToolCallStatus
import com.appevol.agentsterm.data.UsageStats
import com.appevol.agentsterm.data.appendDraftText
import com.appevol.agentsterm.ui.markdown.LocalMarkdownParseDispatcher
import com.appevol.agentsterm.ui.markdown.NoMagnifier
import com.appevol.agentsterm.ui.markdown.SelectionToolbarTestHarness
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertEquals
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
class ChatMessageActionsUiTest {

    @get:Rule val composeRule = createComposeRule()

    private val claudeTab =
        TabRecord(
            id = "tab_claude",
            title = "Claude · repo",
            agent = AgentKind.Claude,
            cwd = "/home/ned/repo",
            status = TabStatus.IDLE,
        )

    private val codexTab =
        TabRecord(
            id = "tab_codex",
            title = "Codex · review",
            agent = AgentKind.Codex,
            cwd = "/home/ned/repo",
            status = TabStatus.IDLE,
        )

    private val shellTab =
        TabRecord(
            id = "tab_shell",
            title = "Shell · repo",
            agent = AgentKind.Shell,
            shellMode = ShellMode.COMMAND,
            cwd = "/home/ned/repo",
            status = TabStatus.IDLE,
        )

    @Composable
    private fun TestChatHost(
        tab: TabRecord = claudeTab,
        messages: List<ChatMessage>,
        pinnedMessages: List<PinnedMessageSummary>? = null,
        replyTarget: MessageReplyRef? = null,
        forwardableTabs: List<TabRecord> = listOf(claudeTab, codexTab),
        historyState: TabHistoryUiState = TabHistoryUiState(isLoading = false),
        actions: ChatWorkspaceActions = ChatWorkspaceActions(),
        selection: SelectionToolbarTestHarness? = null,
    ) {
        val parseDispatcher = remember { UnconfinedTestDispatcher() }
        val body: @Composable () -> Unit = {
            CompositionLocalProvider(LocalMarkdownParseDispatcher provides parseDispatcher) {
                AgentsTermTheme {
                    if (pinnedMessages != null) {
                        ChatWorkspace(
                            tab = tab,
                            messages = messages,
                            isLoading = false,
                            isConnected = true,
                            agentLabel = "Claude",
                            historyState = historyState,
                            actions = actions,
                            pinnedMessages = pinnedMessages,
                            replyTarget = replyTarget,
                            forwardableTabs = forwardableTabs,
                        )
                    } else {
                        ChatWorkspace(
                            tab = tab,
                            messages = messages,
                            isLoading = false,
                            isConnected = true,
                            agentLabel = "Claude",
                            historyState = historyState,
                            actions = actions,
                            replyTarget = replyTarget,
                            forwardableTabs = forwardableTabs,
                        )
                    }
                }
            }
        }
        if (selection != null) {
            selection.Provide(body)
        } else {
            body()
        }
    }

    @Test
    fun longPressOverlayActionsCopyAndShellReplyGating() {
        val selection = SelectionToolbarTestHarness()
        val snackbars = mutableListOf<String>()
        val messages =
            listOf(
                ChatMessage(
                    id = "u1",
                    tabId = claudeTab.id,
                    role = MessageRole.USER,
                    text = "Check the diff",
                    createdAt = 1_700_000_000_000L,
                ),
                ChatMessage(
                    id = "a1",
                    tabId = claudeTab.id,
                    role = MessageRole.ASSISTANT,
                    text = "Everything looks clean.",
                    status = MessageStatus.COMPLETE,
                    createdAt = 1_700_000_005_000L,
                ),
            )

        composeRule.setContent {
            TestChatHost(
                messages = messages,
                selection = selection,
                actions = ChatWorkspaceActions(onShowMessage = { snackbars += it }),
            )
        }
        composeRule.waitForIdle()

        // Long-press assistant message opens Signal-style overlay with expected actions and NO
        // Delete.
        composeRule.onNodeWithText("Everything looks clean.").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_message_action_overlay").assertIsDisplayed()
        composeRule.onNodeWithTag("message_action_preview_card").assertIsDisplayed()
        composeRule.onNodeWithTag("message_action_reply").assertIsDisplayed()
        composeRule.onNodeWithTag("message_action_forward").assertIsDisplayed()
        composeRule.onNodeWithTag("message_action_copy").assertIsDisplayed()
        composeRule.onNodeWithTag("message_action_select_text").assertIsDisplayed()
        composeRule.onNodeWithTag("message_action_select").assertIsDisplayed()
        composeRule.onNodeWithTag("message_action_info").assertIsDisplayed()
        composeRule.onNodeWithTag("message_action_pin").assertIsDisplayed()
        composeRule.onAllNodesWithTag("message_action_delete").assertCountEquals(0)

        // Tap Copy -> copies exact body, shows snackbar, dismisses overlay.
        composeRule.onNodeWithTag("message_action_copy").performClick()
        composeRule.waitForIdle()
        assertEquals("Everything looks clean.", selection.copiedText)
        assertEquals(listOf("Message copied"), snackbars)
        composeRule.onAllNodesWithTag("chat_message_action_overlay").assertCountEquals(0)
    }

    @Test
    fun overlayPreviewDrawsAssistantMarkdownRendered() {
        val messages =
            listOf(
                ChatMessage(
                    id = "a1",
                    tabId = claudeTab.id,
                    role = MessageRole.ASSISTANT,
                    text = "Merged **PR 7** today.",
                    status = MessageStatus.COMPLETE,
                ),
            )
        composeRule.setContent { TestChatHost(messages = messages) }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Merged PR 7 today.").performTouchInput { longClick() }
        composeRule.waitForIdle()

        val inPreview = hasAnyAncestor(hasTestTag("message_action_preview_card"))
        composeRule.onNode(hasText("Merged PR 7 today.") and inPreview).assertIsDisplayed()
        composeRule.onAllNodes(hasText("**", substring = true) and inPreview).assertCountEquals(0)
    }

    @Test
    fun previewSourceKeepsShortMessagesAndCutsLongOnesAtALine() {
        assertEquals("One line.", messagePreviewSource("One line."))

        val line = "A line of a long message that goes on and on.\n"
        val preview = messagePreviewSource(line.repeat(200))
        assertTrue(preview.length < line.length * 200)
        assertEquals(line.trimEnd(), preview.lines().first())
        // Whole lines only, then a blank line and the ellipsis.
        assertEquals(line.trimEnd(), preview.lines().dropLast(2).last())
        assertEquals(listOf("", "…"), preview.lines().takeLast(2))

        // An unbroken run of emoji is cut between characters, never inside a surrogate pair.
        val emoji = messagePreviewSource("a" + "\uD83D\uDE00".repeat(2000))
        assertTrue(Character.isLowSurrogate(emoji.removeSuffix("\n\n…").last()))
    }

    @Test
    fun shellTabHidesReplyActionInOverlay() {
        val messages =
            listOf(
                ChatMessage(
                    id = "s1",
                    tabId = shellTab.id,
                    role = MessageRole.USER,
                    text = "ls -la",
                ),
            )
        composeRule.setContent { TestChatHost(tab = shellTab, messages = messages) }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("ls -la").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_message_action_overlay").assertIsDisplayed()
        composeRule.onAllNodesWithTag("message_action_reply").assertCountEquals(0)
        composeRule.onNodeWithTag("message_action_copy").assertIsDisplayed()
        composeRule.onNodeWithTag("message_action_pin").assertIsDisplayed()
    }

    @Test
    fun multiSelectModeTogglesSelectAllBulkCopiesChronologicallyAndForwards() {
        val selection = SelectionToolbarTestHarness()
        val snackbars = mutableListOf<String>()
        val forwardedCalls = mutableListOf<Pair<String, String>>()
        val messages =
            listOf(
                ChatMessage(
                    id = "u1",
                    tabId = claudeTab.id,
                    role = MessageRole.USER,
                    text = "First prompt",
                ),
                ChatMessage(
                    id = "a1",
                    tabId = claudeTab.id,
                    role = MessageRole.ASSISTANT,
                    text = "First answer",
                    status = MessageStatus.COMPLETE,
                ),
                ChatMessage(
                    id = "u2",
                    tabId = claudeTab.id,
                    role = MessageRole.USER,
                    text = "Second prompt",
                ),
            )

        composeRule.setContent {
            TestChatHost(
                messages = messages,
                selection = selection,
                actions =
                    ChatWorkspaceActions(
                        onShowMessage = { snackbars += it },
                        onForwardToTab = { tabId, text -> forwardedCalls += tabId to text },
                    ),
            )
        }
        composeRule.waitForIdle()

        // Enter multi-select from u2 (reverse tap order to verify chronological output).
        composeRule.onNodeWithText("Second prompt").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("message_action_select").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("chat_multi_select_top_bar").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_multi_select_bottom_bar").assertIsDisplayed()
        composeRule.onNodeWithText("1 selected").assertIsDisplayed()

        // Tap u1 to add it to selection -> 2 selected.
        composeRule.onNodeWithText("First prompt").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("2 selected").assertIsDisplayed()

        // Tap Select all -> 3 selected.
        composeRule.onNodeWithTag("multi_select_toggle_all_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("3 selected").assertIsDisplayed()

        // Bulk Forward -> opens Forward sheet with plural title -> choose Codex tab.
        composeRule.onNodeWithTag("multi_select_forward_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_forward_sheet").assertIsDisplayed()
        composeRule.onNodeWithText("Forward 3 messages").assertIsDisplayed()
        composeRule.onNodeWithTag("forward_tab_${codexTab.id}").performClick()
        composeRule.waitForIdle()

        val expectedFormatted = "You:\nFirst prompt\n\nClaude:\nFirst answer\n\nYou:\nSecond prompt"
        assertEquals(listOf(codexTab.id to expectedFormatted), forwardedCalls)
        composeRule.onAllNodesWithTag("chat_multi_select_top_bar").assertCountEquals(0)

        // Re-enter multi-select on u1, add a1, and bulk Copy.
        composeRule.onNodeWithText("First prompt").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("message_action_select").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("First answer").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("multi_select_copy_button").performClick()
        composeRule.waitForIdle()

        assertEquals("You:\nFirst prompt\n\nClaude:\nFirst answer", selection.copiedText)
        assertEquals(listOf("2 messages copied"), snackbars)
        composeRule.onAllNodesWithTag("chat_multi_select_top_bar").assertCountEquals(0)
    }

    @Test
    fun replyActionShowsComposerBannerDismissesAndRendersTappableReplyQuote() {
        var replyTarget by mutableStateOf<MessageReplyRef?>(null)
        val messages =
            listOf(
                ChatMessage(
                    id = "a1",
                    tabId = claudeTab.id,
                    role = MessageRole.ASSISTANT,
                    text = "Quoted root response",
                    status = MessageStatus.COMPLETE,
                ),
                ChatMessage(
                    id = "u2",
                    tabId = claudeTab.id,
                    role = MessageRole.USER,
                    text = "Follow-up question",
                    replyTo =
                        MessageReplyRef(
                            messageId = "a1",
                            role = MessageRole.ASSISTANT,
                            preview = "Quoted root response",
                        ),
                ),
            )

        composeRule.setContent {
            TestChatHost(
                messages = messages,
                replyTarget = replyTarget,
                actions =
                    ChatWorkspaceActions(
                        onSetReplyTarget = { replyTarget = it },
                        onClearReplyTarget = { replyTarget = null },
                    ),
            )
        }
        composeRule.waitForIdle()

        // Existing reply quote pill is rendered inside u2; tapping it highlights a1 briefly and
        // auto-clears the highlight after the pulse duration.
        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithTag("message_reply_quote_u2").assertIsDisplayed().performClick()
        composeRule.mainClock.advanceTimeBy(150L)
        composeRule.onAllNodesWithTag("message_jump_highlight_a1")[0].assertExists()
        composeRule.mainClock.advanceTimeBy(1_500L)
        composeRule.onAllNodesWithTag("message_jump_highlight_a1").assertCountEquals(0)
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()

        // Long-pressing a1 -> Reply shows composer reply banner; clear button dismisses it.
        composeRule.onAllNodesWithText("Quoted root response")[0].performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("message_action_reply").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("composer_reply_banner").assertIsDisplayed()
        composeRule.onNodeWithText("Replying to Claude").assertIsDisplayed()
        assertEquals("a1", replyTarget?.messageId)

        composeRule.onNodeWithTag("composer_reply_clear_button").performClick()
        composeRule.waitForIdle()
        composeRule.onAllNodesWithTag("composer_reply_banner").assertCountEquals(0)
    }

    @Test
    fun forwardSheetPrefillsBlankAndNonBlankDraftsAndSupportsAndroidShare() {
        val sharedPayloads = mutableListOf<String>()
        val targetDrafts = mutableMapOf(codexTab.id to "Existing draft")
        val messages =
            listOf(
                ChatMessage(
                    id = "a1",
                    tabId = claudeTab.id,
                    role = MessageRole.ASSISTANT,
                    text = "Reusable snippet",
                    status = MessageStatus.COMPLETE,
                ),
            )

        composeRule.setContent {
            TestChatHost(
                messages = messages,
                actions =
                    ChatWorkspaceActions(
                        onForwardToTab = { tabId, text ->
                            targetDrafts[tabId] =
                                appendDraftText(targetDrafts[tabId].orEmpty(), text)
                        },
                        onShareText = { sharedPayloads += it },
                    ),
            )
        }
        composeRule.waitForIdle()

        // Forward to tab with existing draft appends with blank line separator.
        composeRule.onNodeWithText("Reusable snippet").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("message_action_forward").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_forward_sheet").assertIsDisplayed()
        composeRule.onNodeWithTag("forward_tab_${codexTab.id}").performClick()
        composeRule.waitForIdle()
        assertEquals("Existing draft\n\nReusable snippet", targetDrafts[codexTab.id])

        // Forward via Android Share invokes onShareText.
        composeRule.onNodeWithText("Reusable snippet").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("message_action_forward").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("forward_share_android_button").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("Reusable snippet"), sharedPayloads)
    }

    @Test
    fun messageInfoSheetDisplaysStructuredMetadataAndCopiesMessageId() {
        val selection = SelectionToolbarTestHarness()
        val snackbars = mutableListOf<String>()
        val richMessage =
            ChatMessage(
                id = "msg_info_99",
                tabId = claudeTab.id,
                role = MessageRole.ASSISTANT,
                text = "Alpha beta\nGamma",
                status = MessageStatus.COMPLETE,
                model = "claude-sonnet-4-5",
                permissionMode = PermissionMode.ACCEPT_EDITS,
                exitCode = 0,
                createdAt = 1_700_000_000_000L,
                updatedAt = 1_700_000_010_000L,
                pinned = true,
                pinnedAt = 1_700_000_020_000L,
                usage =
                    UsageStats(
                        inputTokens = 1_200L,
                        cachedInputTokens = 800L,
                        outputTokens = 350L,
                        thinkingTokens = 120L,
                        costUsd = 0.0125,
                        sessionCostUsd = 0.0850,
                        durationMs = 2_400L,
                    ),
                attachments = listOf(MessageAttachment(id = "att1")),
                toolCalls =
                    listOf(ToolCallItem(id = "tc1", name = "Read", status = ToolCallStatus.DONE)),
                skills = listOf(MessageSkill(id = "sk1", name = "HTML Artifacts")),
                artifacts = listOf(HtmlArtifact(id = "art1", title = "Perf Dashboard")),
                replyTo =
                    MessageReplyRef(
                        messageId = "u0",
                        role = MessageRole.USER,
                        preview = "Show perf",
                    ),
                error = "Non-fatal warning",
            )

        composeRule.setContent {
            selection.Provide {
                AgentsTermTheme {
                    ChatMessageInfoSheetContent(
                        message = richMessage,
                        agentLabel = "Claude",
                        onDismiss = {},
                        onShowMessage = { snackbars += it },
                        locale = Locale.US,
                        timeZone = TimeZone.getTimeZone("UTC"),
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("chat_message_info_sheet").assertIsDisplayed()
        composeRule.onNodeWithText("msg_info_99").assertIsDisplayed()
        composeRule.onNodeWithText("claude-sonnet-4-5").assertIsDisplayed()
        composeRule.onNodeWithText("Accept edits").assertIsDisplayed()
        composeRule.onNodeWithText("1,200 in (800 cached) · 350 out").assertIsDisplayed()
        composeRule.onNodeWithText("120").assertIsDisplayed()
        composeRule.onNodeWithText("$0.0125").assertIsDisplayed()
        composeRule.onNodeWithText("$0.0850").assertIsDisplayed()
        composeRule.onNodeWithText("16 chars · 3 words · 2 lines").assertIsDisplayed()
        composeRule.onNodeWithText("HTML Artifacts").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Perf Dashboard").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Non-fatal warning").performScrollTo().assertIsDisplayed()

        composeRule.onNodeWithTag("message_info_copy_id_button").performScrollTo().performClick()
        composeRule.waitForIdle()
        assertEquals("msg_info_99", selection.copiedText)
        assertEquals(listOf("Copied message ID"), snackbars)
    }

    @Test
    fun pinTogglePinnedBannerCycleSheetAndCrossPageJump() {
        val pinEvents = mutableListOf<Pair<String, Boolean>>()
        val olderMsg =
            ChatMessage(
                id = "m_old",
                tabId = claudeTab.id,
                role = MessageRole.USER,
                text = "Old pinned decision from page 1",
                createdAt = 100L,
                pinned = true,
                pinnedAt = 1_500L,
            )
        val recentMsg =
            ChatMessage(
                id = "m_new",
                tabId = claudeTab.id,
                role = MessageRole.ASSISTANT,
                text = "Recent pinned summary",
                status = MessageStatus.COMPLETE,
                createdAt = 2_000L,
                pinned = true,
                pinnedAt = 3_000L,
            )
        var loadedMessages by mutableStateOf(listOf(recentMsg))
        var hasMoreBefore by mutableStateOf(true)
        var loadOlderCount = 0
        val pinnedSummaries =
            listOf(
                PinnedMessageSummary(
                    id = "m_new",
                    role = MessageRole.ASSISTANT,
                    preview = "Recent pinned summary",
                    createdAt = 2_000L,
                    pinnedAt = 3_000L,
                ),
                PinnedMessageSummary(
                    id = "m_old",
                    role = MessageRole.USER,
                    preview = "Old pinned decision from page 1",
                    createdAt = 100L,
                    pinnedAt = 1_500L,
                ),
            )

        composeRule.setContent {
            TestChatHost(
                messages = loadedMessages,
                pinnedMessages = pinnedSummaries,
                historyState =
                    TabHistoryUiState(
                        isLoading = false,
                        isSynced = true,
                        hasMoreBefore = hasMoreBefore,
                    ),
                actions =
                    ChatWorkspaceActions(
                        onTogglePinMessage = { msg, pin -> pinEvents += msg.id to pin },
                        onLoadOlderMessages = {
                            loadOlderCount++
                            loadedMessages = listOf(olderMsg, recentMsg)
                            hasMoreBefore = false
                        },
                    ),
            )
        }
        composeRule.waitForIdle()

        // Pinned banner shows "Pinned 1 of 2" and pinned badge appears on recentMsg.
        composeRule.onNodeWithTag("chat_pinned_banner").assertIsDisplayed()
        composeRule.onNodeWithText("Pinned 1 of 2").assertIsDisplayed()
        composeRule.onNodeWithTag("message_pinned_badge_m_new").assertIsDisplayed()

        // Long-pressing already-pinned message offers "Unpin".
        composeRule.onNodeWithText("Recent pinned summary").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNode(hasTestTag("message_action_pin") and hasText("Unpin")).assertExists()
        composeRule.onNodeWithTag("message_action_pin").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("m_new" to false), pinEvents)

        // Open Pinned Messages sheet -> jump to unloaded m_old -> triggers onLoadOlderMessages
        // and highlights m_old once loaded.
        composeRule.onNodeWithTag("pinned_banner_list_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_pinned_messages_sheet").assertIsDisplayed()
        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithTag("pinned_sheet_item_m_old").performClick()
        // Advance frames so onLoadOlderMessages -> feedSnapshot recomposition -> jump effect runs.
        repeat(4) { composeRule.mainClock.advanceTimeBy(50L) }

        assertEquals(1, loadOlderCount)
        composeRule.onAllNodesWithTag("message_jump_highlight_m_old")[0].assertExists()
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        assertTrue(loadedMessages.any { it.id == "m_old" })
    }

    @Test
    fun forwardToCurrentTabDirectlyPrefillsStandaloneDraftWhenNoExternalCallback() {
        val messages =
            listOf(
                ChatMessage(
                    id = "a1",
                    tabId = claudeTab.id,
                    role = MessageRole.ASSISTANT,
                    text = "Draft snippet",
                    status = MessageStatus.COMPLETE,
                ),
            )
        var draftTextProvider: () -> String = { "" }
        composeRule.setContent {
            val parseDispatcher = remember { UnconfinedTestDispatcher() }
            val draft = rememberTextFieldState("Start")
            draftTextProvider = { draft.text.toString() }
            CompositionLocalProvider(LocalMarkdownParseDispatcher provides parseDispatcher) {
                AgentsTermTheme {
                    ChatWorkspace(
                        tab = claudeTab,
                        messages = messages,
                        isLoading = false,
                        isConnected = true,
                        agentLabel = "Claude",
                        draft = draft,
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Draft snippet").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("message_action_forward").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("forward_tab_${claudeTab.id}").performClick()
        composeRule.waitForIdle()

        assertEquals("Start\n\nDraft snippet", draftTextProvider())
    }

    @Test
    fun editActionShownOnlyForCommittedUserMessagesInAgentTabsAndSubmitsEditedText() {
        val u1 =
            ChatMessage(
                id = "u1",
                tabId = claudeTab.id,
                role = MessageRole.USER,
                text = "1+2",
                status = MessageStatus.COMPLETE,
            )
        val a1 =
            ChatMessage(
                id = "a1",
                tabId = claudeTab.id,
                role = MessageRole.ASSISTANT,
                text = "3",
                status = MessageStatus.COMPLETE,
            )
        val submitted = mutableListOf<Triple<String, String, String?>>()
        var failNext = true

        composeRule.setContent {
            TestChatHost(
                tab = claudeTab,
                messages = listOf(u1, a1),
                actions =
                    ChatWorkspaceActions(
                        onEditMessage = { msg, text, replyToId ->
                            submitted += Triple(msg.id, text, replyToId)
                            if (failNext) {
                                failNext = false
                                Result.failure(IllegalStateException("Network unavailable"))
                            } else {
                                Result.success(Unit)
                            }
                        },
                    ),
            )
        }
        composeRule.waitForIdle()

        // Assistant message must NOT offer Edit.
        composeRule.onNodeWithText("3").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_message_action_overlay").assertIsDisplayed()
        composeRule.onAllNodesWithTag("message_action_edit").assertCountEquals(0)
        composeRule.onNodeWithTag("chat_message_action_overlay").performClick()
        composeRule.waitForIdle()

        // Committed user message in agent tab MUST offer Edit and open the Edit message overlay.
        composeRule.onNodeWithText("1+2").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("message_action_edit").assertIsDisplayed().performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("edit_message_overlay").assertIsDisplayed()
        composeRule.onNodeWithTag("edit_message_title").assertIsDisplayed()
        composeRule.onNodeWithTag("edit_message_notice").assertIsDisplayed()

        // Edit text; first submit fails -> inline error shown and overlay stays open with draft
        // intact.
        composeRule.onNodeWithTag("edit_message_input").performTextReplacement("1+2+3")
        composeRule.onNodeWithTag("edit_message_send").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("edit_message_error").assertIsDisplayed()
        composeRule.onNodeWithTag("edit_message_overlay").assertIsDisplayed()

        // Retry submit succeeds -> overlay closes and callback received edited text.
        composeRule.onNodeWithTag("edit_message_send").performClick()
        composeRule.waitForIdle()
        composeRule.onAllNodesWithTag("edit_message_overlay").assertCountEquals(0)
        assertEquals(
            listOf(Triple("u1", "1+2+3", null), Triple("u1", "1+2+3", null)),
            submitted,
        )
    }

    @Test
    fun editActionHiddenInShellTabsAndDismissLeavesConversationUntouched() {
        val shellUser =
            ChatMessage(
                id = "su1",
                tabId = shellTab.id,
                role = MessageRole.USER,
                text = "echo hi",
                status = MessageStatus.COMPLETE,
            )
        var editCount = 0
        composeRule.setContent {
            TestChatHost(
                tab = shellTab,
                messages = listOf(shellUser),
                actions =
                    ChatWorkspaceActions(
                        onEditMessage = { _, _, _ ->
                            editCount++
                            Result.success(Unit)
                        },
                    ),
            )
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("echo hi").performTouchInput { longClick() }
        composeRule.waitForIdle()
        composeRule.onAllNodesWithTag("message_action_edit").assertCountEquals(0)
        assertEquals(0, editCount)
    }
}
