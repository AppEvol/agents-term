package com.appevol.agentsterm.ui.chat

import android.widget.Magnifier
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuItem
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuSession
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuDataProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuProvider
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.UsageStats
import com.appevol.agentsterm.ui.markdown.ChatMarkdownCacheStore
import com.appevol.agentsterm.ui.markdown.LocalChatMarkdownCacheStore
import com.appevol.agentsterm.ui.markdown.LocalMarkdownLinkHandler
import com.appevol.agentsterm.ui.markdown.LocalMarkdownParseDispatcher
import com.appevol.agentsterm.ui.markdown.LocalMarkdownSyncParseThreshold
import com.appevol.agentsterm.ui.markdown.rememberMarkdownLinkHandler
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [36],
    qualifiers = "w411dp-h915dp",
    shadows = [ChatMarkdownBlocksVirtualizationUiTest.NoMagnifier::class],
)
class ChatMarkdownBlocksVirtualizationUiTest {

    @Implements(Magnifier::class)
    class NoMagnifier {
        // Signature must match android.widget.Magnifier.show for Robolectric shadow binding.
        @Suppress("UnusedParameter")
        @Implementation
        fun show(sourceX: Float, sourceY: Float, magnifierX: Float, magnifierY: Float) = Unit

        @Implementation fun dismiss() = Unit

        @Implementation fun update() = Unit
    }

    private class FakeClipboard(private val real: Clipboard) : Clipboard {
        var copied: String? = null
        override val nativeClipboard
            get() = real.nativeClipboard

        override suspend fun getClipEntry(): ClipEntry? = null

        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
            copied = clipEntry?.clipData?.getItemAt(0)?.text?.toString()
        }
    }

    private class FakeTextContextMenuProvider : TextContextMenuProvider {
        private var dataProvider: TextContextMenuDataProvider? = null
        private var session: TextContextMenuSession? = null

        fun action(key: Any): (() -> Unit)? {
            val activeSession = session ?: return null
            val item =
                dataProvider
                    ?.data()
                    ?.components
                    ?.filterIsInstance<TextContextMenuItem>()
                    ?.firstOrNull { it.key == key } ?: return null
            return { item.onClick.invoke(activeSession) }
        }

        override suspend fun showTextContextMenu(dataProvider: TextContextMenuDataProvider) {
            val closed = CompletableDeferred<Unit>()
            val activeSession =
                object : TextContextMenuSession {
                    override fun close() {
                        closed.complete(Unit)
                    }
                }
            this.dataProvider = dataProvider
            this.session = activeSession
            try {
                closed.await()
            } finally {
                if (this.session === activeSession) {
                    this.session = null
                    this.dataProvider = null
                }
            }
        }
    }

    @get:Rule val composeRule = createComposeRule()

    private val testTab =
        TabRecord(
            id = "tab_virt",
            title = "Antigravity · agents-term",
            agent = AgentKind.Agy,
            cwd = "/home/ned/projects/agents-term",
            status = TabStatus.IDLE,
        )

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

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = testTab,
                    messages = messages,
                    isLoading = false,
                    isConnected = true,
                )
            }
        }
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
        lateinit var clipboard: FakeClipboard
        val toolbar = FakeTextContextMenuProvider()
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

        composeRule.setContent {
            val real = LocalClipboard.current
            clipboard = remember { FakeClipboard(real) }
            CompositionLocalProvider(
                LocalClipboard provides clipboard,
                LocalTextContextMenuToolbarProvider provides toolbar,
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

        composeRule.onNodeWithText("Run", substring = true).performTouchInput { longClick() }
        composeRule.waitForIdle()
        val selectAll = composeRule.runOnUiThread {
            toolbar.action(TextContextMenuKeys.SelectAllKey)
        }
        assertNotNull("long press selects text inside virtualized block", selectAll)
        composeRule.runOnUiThread { checkNotNull(selectAll).invoke() }
        composeRule.waitForIdle()
        composeRule.runOnUiThread {
            checkNotNull(toolbar.action(TextContextMenuKeys.CopyKey)).invoke()
        }
        composeRule.waitForIdle()
        assertEquals("Run gradle :app:testDebugUnitTest now", clipboard.copied)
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

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = testTab,
                    messages = messages,
                    isLoading = false,
                    isConnected = true,
                )
            }
        }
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
    fun hoistedSelectionCopiesAcrossMarkdownBlocksAndExcludesNonMarkdownChrome() {
        lateinit var clipboard: FakeClipboard
        val toolbar = FakeTextContextMenuProvider()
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
            val real = LocalClipboard.current
            clipboard = remember { FakeClipboard(real) }
            CompositionLocalProvider(
                LocalClipboard provides clipboard,
                LocalTextContextMenuToolbarProvider provides toolbar,
            ) {
                AgentsTermTheme {
                    ChatWorkspace(
                        tab = testTab,
                        messages = messages,
                        isLoading = false,
                        isConnected = true,
                        agentLabel = "Antigravity",
                    )
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("First", substring = true).performTouchInput { longClick() }
        composeRule.waitForIdle()
        val selectAll = composeRule.runOnUiThread {
            toolbar.action(TextContextMenuKeys.SelectAllKey)
        }
        assertNotNull(
            "Expected SelectAll action inside hoisted MarkdownSelectionContainer",
            selectAll,
        )
        composeRule.runOnUiThread { checkNotNull(selectAll).invoke() }
        composeRule.waitForIdle()
        composeRule.runOnUiThread {
            checkNotNull(toolbar.action(TextContextMenuKeys.CopyKey)).invoke()
        }
        composeRule.waitForIdle()

        val copied = checkNotNull(clipboard.copied)
        assertTrue(
            "Expected first paragraph without layout-only chars: $copied",
            copied.contains("First alpha_code paragraph"),
        )
        assertTrue(
            "Expected flattened list item without layout-only chars: $copied",
            copied.contains("Second beta_code item"),
        )
        assertFalse(
            "User message should be wrapped in DisableSelection: $copied",
            copied.contains("USER_PROMPT_EXCLUDED"),
        )
        assertFalse(
            "Assistant header should be wrapped in DisableSelection: $copied",
            copied.contains("Antigravity"),
        )
        assertFalse(
            "Assistant footer should be wrapped in DisableSelection: $copied",
            copied.contains("123 in"),
        )
    }

    @Test
    fun switchingTabsWithSharedCacheStorePreservesInlineTextCache() {
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val store =
            ChatMarkdownCacheStore(scope = storeScope, parseDispatcher = Dispatchers.Default)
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
        var activeMsgs by mutableStateOf(msgsA)

        try {
            composeRule.setContent {
                CompositionLocalProvider(LocalChatMarkdownCacheStore provides store) {
                    AgentsTermTheme {
                        ChatWorkspace(
                            tab = activeTab,
                            messages = activeMsgs,
                            isLoading = false,
                            isConnected = true,
                        )
                    }
                }
            }
            composeRule.waitForIdle()
            val cacheA = store.cacheFor(tabA.id)
            val initialBuildsA = cacheA.inlineTextCache.buildCount
            assertTrue("Expected Tab A inline text to build once", initialBuildsA >= 1)

            // Switch to Tab B and then back to Tab A.
            activeTab = tabB
            activeMsgs = msgsB
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Tab B", substring = true).assertIsDisplayed()

            activeTab = tabA
            activeMsgs = msgsA
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Tab A", substring = true).assertIsDisplayed()

            assertSame(cacheA, store.cacheFor(tabA.id))
            assertEquals(
                "Returning to Tab A should hit retained InlineTextCache without rebuilding",
                initialBuildsA,
                cacheA.inlineTextCache.buildCount,
            )
        } finally {
            store.cancelAll()
            storeScope.cancel()
        }
    }

    @Test
    fun chatToPtyToChatWithHoistedLinkHandlerPreservesInlineTextAndChipCache() {
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val store =
            ChatMarkdownCacheStore(scope = storeScope, parseDispatcher = Dispatchers.Default)
        val tabA = testTab.copy(id = "tab_a", title = "Tab A")
        val msgsA =
            listOf(
                ChatMessage(
                    id = "ma1",
                    tabId = tabA.id,
                    role = MessageRole.ASSISTANT,
                    text =
                        "Inspect `InlineTextCache.kt` and [docs](https://example.com/perf) " +
                            "with `CodeChip` preserved across PTY switches.",
                    status = MessageStatus.COMPLETE,
                ),
            )
        var showPty by mutableStateOf(false)

        try {
            composeRule.setContent {
                AgentsTermTheme {
                    val hoistedLinkHandler = rememberMarkdownLinkHandler()
                    if (showPty) {
                        Text("Simulated PTY Tab")
                    } else {
                        CompositionLocalProvider(
                            LocalChatMarkdownCacheStore provides store,
                            LocalMarkdownLinkHandler provides hoistedLinkHandler,
                        ) {
                            ChatWorkspace(
                                tab = tabA,
                                messages = msgsA,
                                isLoading = false,
                                isConnected = true,
                            )
                        }
                    }
                }
            }
            composeRule.waitForIdle()
            val cacheA = store.cacheFor(tabA.id)
            val initialBuilds = cacheA.inlineTextCache.buildCount
            val initialChips = cacheA.inlineTextCache.chipBuildCount
            assertTrue("Expected initial inline build", initialBuilds >= 1)
            assertTrue("Expected initial code chip computation", initialChips >= 1)

            // Switch to PTY tab (disposes ChatWorkspace) and back to Tab A.
            showPty = true
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Simulated PTY Tab").assertIsDisplayed()

            showPty = false
            composeRule.waitForIdle()
            composeRule.onNodeWithText("InlineTextCache.kt", substring = true).assertIsDisplayed()

            assertSame(cacheA, store.cacheFor(tabA.id))
            assertEquals(
                "Chat -> PTY -> Chat must reuse cached BuiltInlineText without rebuilding",
                initialBuilds,
                cacheA.inlineTextCache.buildCount,
            )
            assertEquals(
                "Chat -> PTY -> Chat must reuse cached CodeChips without recomputing",
                initialChips,
                cacheA.inlineTextCache.chipBuildCount,
            )
        } finally {
            store.cancelAll()
            storeScope.cancel()
        }
    }
}
