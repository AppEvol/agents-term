package com.appevol.agentsterm.ui.chat

import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.UsageStats
import com.appevol.agentsterm.ui.markdown.LocalMarkdownParseDispatcher
import com.appevol.agentsterm.ui.markdown.LocalMarkdownSyncParseThreshold
import com.appevol.agentsterm.ui.markdown.NoMagnifier
import com.appevol.agentsterm.ui.markdown.SelectionToolbarTestHarness
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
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

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [36],
    qualifiers = "w411dp-h915dp",
    shadows = [NoMagnifier::class],
)
class ChatMarkdownBlocksVirtualizationUiTest {

    @get:Rule val composeRule = createComposeRule()

    private val testTab =
        TabRecord(
            id = "tab_virt",
            title = "Antigravity · agents-term",
            agent = AgentKind.Agy,
            cwd = "/home/ned/projects/agents-term",
            status = TabStatus.IDLE,
        )

    @Composable
    private fun TestChatWorkspace(
        messages: List<ChatMessage>,
        tab: TabRecord = testTab,
        agentLabel: String? = null,
    ) {
        val parseDispatcher = remember { UnconfinedTestDispatcher() }
        CompositionLocalProvider(LocalMarkdownParseDispatcher provides parseDispatcher) {
            AgentsTermTheme {
                if (agentLabel != null) {
                    ChatWorkspace(
                        tab = tab,
                        messages = messages,
                        isLoading = false,
                        isConnected = true,
                        agentLabel = agentLabel,
                    )
                } else {
                    ChatWorkspace(
                        tab = tab,
                        messages = messages,
                        isLoading = false,
                        isConnected = true,
                    )
                }
            }
        }
    }

    @Test
    fun singleLongAssistantReplyVirtualizesOffscreenMarkdownBlocks() {
        val longReply =
            (1..40).joinToString("\n\n") { idx ->
                val tag = "BLOCK_${idx.toString().padStart(2, '0')}"
                "$tag: Paragraph spanning multiple lines on mobile."
            }
        val messages =
            listOf(
                ChatMessage(
                    id = "u1",
                    tabId = testTab.id,
                    role = MessageRole.USER,
                    text = "Explain every step",
                ),
                ChatMessage(
                    id = "a1",
                    tabId = testTab.id,
                    role = MessageRole.ASSISTANT,
                    text = longReply,
                    status = MessageStatus.COMPLETE,
                ),
            )

        composeRule.setContent { TestChatWorkspace(messages = messages) }
        composeRule.waitForIdle()

        // Viewport is pinned to the bottom: last block is visible, first block is virtualized
        // offscreen.
        composeRule.onNodeWithText("BLOCK_40", substring = true).assertIsDisplayed()
        assertTrue(
            "Expected top block of a 40-block single message to stay uncomposed while scrolled to bottom",
            composeRule
                .onAllNodesWithText("BLOCK_01", substring = true)
                .fetchSemanticsNodes()
                .isEmpty(),
        )

        // Scroll all the way up to the top of the same single message.
        repeat(16) {
            composeRule.onNodeWithTag("chat_message_list").performTouchInput {
                swipeDown(startY = height * 0.2f, endY = height * 0.9f, durationMillis = 120)
            }
            composeRule.waitForIdle()
        }

        // Top block is now displayed and far-bottom block has been recycled offscreen.
        composeRule.onNodeWithText("BLOCK_01", substring = true).assertIsDisplayed()
        assertTrue(
            "Expected bottom block to be recycled offscreen after scrolling to the top",
            composeRule
                .onAllNodesWithText("BLOCK_40", substring = true)
                .fetchSemanticsNodes()
                .isEmpty(),
        )
    }

    @Test
    fun largeMessageParsesOffUiThreadAndAutoScrollsToBottomWhenCommitted() {
        val bgDispatcher = StandardTestDispatcher()
        val largeReply =
            (1..30).joinToString("\n\n") { idx ->
                "ASYNC_PARA_$idx: " + "lorem ipsum dolor sit amet ".repeat(8)
            } + "\n\nASYNC_FINAL_SENTINEL"
        val messages =
            listOf(
                ChatMessage(
                    id = "u1",
                    tabId = testTab.id,
                    role = MessageRole.USER,
                    text = "Generate large doc",
                ),
                ChatMessage(
                    id = "a1",
                    tabId = testTab.id,
                    role = MessageRole.ASSISTANT,
                    text = largeReply,
                    status = MessageStatus.COMPLETE,
                ),
            )

        composeRule.setContent {
            CompositionLocalProvider(
                LocalMarkdownParseDispatcher provides bgDispatcher,
                LocalMarkdownSyncParseThreshold provides 256,
            ) {
                AgentsTermTheme {
                    ChatWorkspace(
                        tab = testTab,
                        messages = messages,
                        isLoading = false,
                        isConnected = true,
                    )
                }
            }
        }
        composeRule.waitForIdle()

        // Before background dispatcher runs, the >256-char reply has not blocked the UI thread.
        assertTrue(
            composeRule
                .onAllNodesWithText("ASYNC_FINAL_SENTINEL", substring = true)
                .fetchSemanticsNodes()
                .isEmpty(),
        )

        // Run the background parse dispatcher and let Compose commit + auto-scroll.
        bgDispatcher.scheduler.advanceUntilIdle()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("ASYNC_FINAL_SENTINEL", substring = true).assertIsDisplayed()
    }

    @Test
    fun virtualizedMarkdownBlockPreservesSelectionAndCleanCopy() {
        val selection = SelectionToolbarTestHarness()
        val messages =
            listOf(
                ChatMessage(
                    id = "a1",
                    tabId = testTab.id,
                    role = MessageRole.ASSISTANT,
                    text = "Run `gradle :app:testDebugUnitTest` now",
                    status = MessageStatus.COMPLETE,
                ),
            )

        composeRule.setContent { selection.Provide { TestChatWorkspace(messages = messages) } }
        composeRule.waitForIdle()

        // Scrolling feed does not wrap LazyColumn in a SelectionContainer: long-pressing a
        // virtualized Markdown block opens the message action overlay (and from it the on-demand
        // Select Text sheet) instead of activating an inline feed selection toolbar.
        composeRule.onNodeWithText("Run", substring = true).performTouchInput { longClick() }
        composeRule.waitForIdle()
        assertNull(
            "Feed LazyColumn must not host an active SelectionContainer toolbar",
            composeRule.runOnUiThread {
                selection.toolbar.action(TextContextMenuKeys.SelectAllKey)
            },
        )
        composeRule.onNodeWithTag("chat_message_action_overlay").assertIsDisplayed()
        composeRule.onNodeWithTag("message_action_select_text").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_message_selection_sheet").assertIsDisplayed()

        // Inside the sheet's MarkdownSelectionContainer, long-press + SelectAll + Copy copies
        // clean text without inline code chip padding or invisible break hints.
        composeRule
            .onNode(
                hasAnyAncestor(hasTestTag("select_text_sheet_body")) and
                    hasText("Run", substring = true),
            )
            .performTouchInput { longClick() }
        composeRule.waitForIdle()
        val selectAll = composeRule.runOnUiThread {
            selection.toolbar.action(TextContextMenuKeys.SelectAllKey)
        }
        assertNotNull("long press inside Select Text sheet activates selection toolbar", selectAll)
        composeRule.runOnUiThread { checkNotNull(selectAll).invoke() }
        composeRule.waitForIdle()
        composeRule.runOnUiThread {
            checkNotNull(selection.toolbar.action(TextContextMenuKeys.CopyKey)).invoke()
        }
        composeRule.waitForIdle()
        assertEquals("Run gradle :app:testDebugUnitTest now", selection.copiedText)
    }

    @Test
    fun longTopLevelBulletListVirtualizesOffscreenItems() {
        val longBulletList =
            (1..50).joinToString("\n") { idx ->
                val tag = "LIST_ITEM_${idx.toString().padStart(2, '0')}"
                "- $tag: Detailed checklist item with `code_$idx` spanning lines on mobile."
            }
        val messages =
            listOf(
                ChatMessage(
                    id = "u1",
                    tabId = testTab.id,
                    role = MessageRole.USER,
                    text = "List all items",
                ),
                ChatMessage(
                    id = "a1",
                    tabId = testTab.id,
                    role = MessageRole.ASSISTANT,
                    text = longBulletList,
                    status = MessageStatus.COMPLETE,
                ),
            )

        composeRule.setContent { TestChatWorkspace(messages = messages) }
        composeRule.waitForIdle()

        // Pinned to bottom: tail list item is visible while item 01 stays virtualized offscreen.
        composeRule.onNodeWithText("LIST_ITEM_50", substring = true).assertIsDisplayed()
        assertTrue(
            "Expected first item of a 50-item top-level list to stay uncomposed while scrolled to bottom",
            composeRule
                .onAllNodesWithText("LIST_ITEM_01", substring = true)
                .fetchSemanticsNodes()
                .isEmpty(),
        )

        repeat(16) {
            composeRule.onNodeWithTag("chat_message_list").performTouchInput {
                swipeDown(startY = height * 0.2f, endY = height * 0.9f, durationMillis = 120)
            }
            composeRule.waitForIdle()
        }

        composeRule.onNodeWithText("LIST_ITEM_01", substring = true).assertIsDisplayed()
        assertTrue(
            "Expected last list item to be recycled offscreen after scrolling to top",
            composeRule
                .onAllNodesWithText("LIST_ITEM_50", substring = true)
                .fetchSemanticsNodes()
                .isEmpty(),
        )
    }

    @Test
    fun selectionSheetCopiesAcrossMarkdownBlocksAndExcludesNonMarkdownChrome() {
        val selection = SelectionToolbarTestHarness()
        val messages =
            listOf(
                ChatMessage(
                    id = "u1",
                    tabId = testTab.id,
                    role = MessageRole.USER,
                    text = "USER_PROMPT_EXCLUDED",
                ),
                ChatMessage(
                    id = "a1",
                    tabId = testTab.id,
                    role = MessageRole.ASSISTANT,
                    text = "First `alpha_code` paragraph\n\n- Second `beta_code` item",
                    status = MessageStatus.COMPLETE,
                    usage = UsageStats(inputTokens = 123L, outputTokens = 456L),
                ),
            )

        composeRule.setContent {
            selection.Provide {
                TestChatWorkspace(messages = messages, agentLabel = "Antigravity")
            }
        }
        composeRule.waitForIdle()

        // Open the on-demand Select Text sheet via the explicit footer action button.
        composeRule.onNodeWithTag("select_text_button_a1").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("chat_message_selection_sheet").assertIsDisplayed()

        composeRule
            .onNode(
                hasAnyAncestor(hasTestTag("select_text_sheet_body")) and
                    hasText("First", substring = true),
            )
            .performTouchInput { longClick() }
        composeRule.waitForIdle()
        val selectAll = composeRule.runOnUiThread {
            selection.toolbar.action(TextContextMenuKeys.SelectAllKey)
        }
        assertNotNull(
            "Expected SelectAll action inside ChatMessageSelectionSheet MarkdownSelectionContainer",
            selectAll,
        )
        composeRule.runOnUiThread { checkNotNull(selectAll).invoke() }
        composeRule.waitForIdle()
        composeRule.runOnUiThread {
            checkNotNull(selection.toolbar.action(TextContextMenuKeys.CopyKey)).invoke()
        }
        composeRule.waitForIdle()

        val copied = checkNotNull(selection.copiedText)
        assertTrue(
            "Expected first paragraph without layout-only chars: $copied",
            copied.contains("First alpha_code paragraph"),
        )
        assertTrue(
            "Expected flattened list item without layout-only chars: $copied",
            copied.contains("Second beta_code item"),
        )
        assertFalse(
            "User message must not be included in assistant Select Text sheet: $copied",
            copied.contains("USER_PROMPT_EXCLUDED"),
        )
        assertFalse(
            "Assistant header must not be included in Select Text sheet: $copied",
            copied.contains("Antigravity"),
        )
        assertFalse(
            "Assistant footer must not be included in Select Text sheet: $copied",
            copied.contains("123 in"),
        )
        assertFalse(
            "Sheet header chrome must stay outside MarkdownSelectionContainer: $copied",
            copied.contains("Copy all") || copied.contains("Done"),
        )
    }

    @Test
    fun switchingTabsWithSharedFeedStorePreservesInlineTextCache() {
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val store =
            ChatFeedStore(
                scope = storeScope,
                parseDispatcher = UnconfinedTestDispatcher(),
            )
        val tabA = testTab.copy(id = "tab_a", title = "Tab A")
        val tabB = testTab.copy(id = "tab_b", title = "Tab B")
        val msgsA =
            listOf(
                ChatMessage(
                    id = "ma1",
                    tabId = tabA.id,
                    role = MessageRole.ASSISTANT,
                    text = "Tab A `alpha_token`",
                    status = MessageStatus.COMPLETE,
                ),
            )
        val msgsB =
            listOf(
                ChatMessage(
                    id = "mb1",
                    tabId = tabB.id,
                    role = MessageRole.ASSISTANT,
                    text = "Tab B `beta_token`",
                    status = MessageStatus.COMPLETE,
                ),
            )
        var activeTab by mutableStateOf(tabA)
        var activeFeed by mutableStateOf(store.updateTab(ChatFeedInput.fromTab(tabA, msgsA)))

        try {
            composeRule.setContent {
                AgentsTermTheme {
                    ChatWorkspaceContent(
                        tab = activeTab,
                        feedSnapshot = activeFeed.snapshot,
                        renderCache = requireNotNull(activeFeed.renderCache),
                        isLoading = false,
                        isConnected = true,
                    )
                }
            }
            composeRule.waitForIdle()
            val entryA = store.entryFor(tabA.id)
            val initialBuildsA = entryA.renderCache.inlineTextCache.buildCount
            assertTrue("Expected Tab A inline text to build once", initialBuildsA >= 1)

            // Switch to Tab B and then back to Tab A.
            activeTab = tabB
            activeFeed = store.updateTab(ChatFeedInput.fromTab(tabB, msgsB))
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Tab B", substring = true).assertIsDisplayed()

            activeTab = tabA
            activeFeed = store.updateTab(ChatFeedInput.fromTab(tabA, msgsA))
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Tab A", substring = true).assertIsDisplayed()

            assertSame(entryA, store.entryFor(tabA.id))
            assertEquals(
                "Returning to Tab A should hit retained InlineTextCache without rebuilding",
                initialBuildsA,
                entryA.renderCache.inlineTextCache.buildCount,
            )
        } finally {
            store.close()
            storeScope.cancel()
        }
    }

    @Test
    fun chatToPtyToChatWithoutHoistedLinkHandlerPreservesRenderCachesAndReattachesLinkRouter() {
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val store =
            ChatFeedStore(
                scope = storeScope,
                parseDispatcher = UnconfinedTestDispatcher(),
            )
        val tabA = testTab.copy(id = "tab_a", title = "Tab A")
        val msgsA =
            listOf(
                ChatMessage(
                    id = "ma1",
                    tabId = tabA.id,
                    role = MessageRole.ASSISTANT,
                    text =
                        """
                        Inspect `InlineTextCache.kt` and [docs](https://example.com/perf) with `CodeChip` preserved across PTY switches.

                        | Stage | Cost |
                        | :--- | ---: |
                        | Cache | 0ms |
                        """
                            .trimIndent(),
                    status = MessageStatus.COMPLETE,
                ),
            )
        val openedFirst = mutableListOf<String>()
        val openedSecond = mutableListOf<String>()
        val firstUriHandler =
            object : UriHandler {
                override fun openUri(uri: String) {
                    openedFirst += uri
                }
            }
        val secondUriHandler =
            object : UriHandler {
                override fun openUri(uri: String) {
                    openedSecond += uri
                }
            }
        var activeUriHandler by mutableStateOf<UriHandler>(firstUriHandler)
        var showPty by mutableStateOf(false)
        val feedA = store.updateTab(ChatFeedInput.fromTab(tabA, msgsA))

        try {
            composeRule.setContent {
                AgentsTermTheme {
                    if (showPty) {
                        Text("Simulated PTY Tab")
                    } else {
                        // Intentionally no LocalMarkdownLinkHandler hoisting: ChatWorkspaceContent
                        // recreates rememberMarkdownLinkHandler() on every remount and attaches it
                        // to MarkdownRenderCache.linkRouter.
                        CompositionLocalProvider(
                            LocalUriHandler provides activeUriHandler,
                        ) {
                            ChatWorkspaceContent(
                                tab = tabA,
                                feedSnapshot = feedA.snapshot,
                                renderCache = requireNotNull(feedA.renderCache),
                                isLoading = false,
                                isConnected = true,
                            )
                        }
                    }
                }
            }
            composeRule.waitForIdle()
            val entryA = store.entryFor(tabA.id)
            val renderCacheA = entryA.renderCache
            val initialBuilds = renderCacheA.inlineTextCache.buildCount
            val initialChips = renderCacheA.inlineTextCache.chipBuildCount
            val initialTableMisses = renderCacheA.tableColumnWidthCache.missCount
            assertTrue("Expected initial inline build", initialBuilds >= 1)
            assertTrue("Expected initial code chip computation", initialChips >= 1)
            assertEquals("Expected single table column-width measure", 1, initialTableMisses)
            assertTrue(
                "Expected linkRouter attached while mounted",
                renderCacheA.linkRouter.isAttached,
            )

            // Frame-1 tap invokes the initial UriHandler.
            composeRule.onNodeWithText("docs", substring = true).performFirstLinkClick()
            assertEquals(listOf("https://example.com/perf"), openedFirst)

            // Switch to PTY tab (disposes ChatWorkspaceContent): handler detaches so no Context
            // leaks.
            showPty = true
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Simulated PTY Tab").assertIsDisplayed()
            assertFalse(
                "Unmounting ChatWorkspaceContent must detach linkRouter to avoid leaking Activity/Context",
                renderCacheA.linkRouter.isAttached,
            )

            // Remount ChatWorkspaceContent with a fresh UriHandler / recreated MarkdownLinkHandler.
            activeUriHandler = secondUriHandler
            showPty = false
            composeRule.waitForIdle()
            composeRule.onNodeWithText("InlineTextCache.kt", substring = true).assertIsDisplayed()
            assertTrue(
                "Remounting ChatWorkspaceContent must re-attach linkRouter",
                renderCacheA.linkRouter.isAttached,
            )

            assertSame(entryA, store.entryFor(tabA.id))
            assertEquals(
                "Chat -> PTY -> Chat must reuse cached BuiltInlineText without rebuilding",
                initialBuilds,
                renderCacheA.inlineTextCache.buildCount,
            )
            assertEquals(
                "Chat -> PTY -> Chat must reuse cached CodeChips without recomputing",
                initialChips,
                renderCacheA.inlineTextCache.chipBuildCount,
            )
            assertEquals(
                "Chat -> PTY -> Chat must reuse cached table column widths without re-measuring",
                initialTableMisses,
                renderCacheA.tableColumnWidthCache.missCount,
            )

            // Tapping the cached link must dispatch to the newly attached handler, not the old one.
            composeRule.onNodeWithText("docs", substring = true).performFirstLinkClick()
            assertEquals(listOf("https://example.com/perf"), openedFirst)
            assertEquals(listOf("https://example.com/perf"), openedSecond)
        } finally {
            store.close()
            storeScope.cancel()
        }
    }
}
