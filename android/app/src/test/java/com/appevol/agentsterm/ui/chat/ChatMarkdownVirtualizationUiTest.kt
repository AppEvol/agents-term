package com.appevol.agentsterm.ui.chat

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.text.AnnotatedString
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.ui.markdown.ChatMarkdownCacheStore
import com.appevol.agentsterm.ui.markdown.LocalChatMarkdownCacheStore
import com.appevol.agentsterm.ui.markdown.LocalMarkdownParseDispatcher
import com.appevol.agentsterm.ui.markdown.LocalMarkdownTableColumnWidthCache
import com.appevol.agentsterm.ui.markdown.MarkdownTableColumnWidthCache
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
@Config(sdk = [36], qualifiers = "w411dp-h640dp-420dpi")
class ChatMarkdownVirtualizationUiTest {

    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val testTab =
        TabRecord(
            id = "tab_virt",
            title = "Claude · agents-term",
            agent = AgentKind.Claude,
            cwd = "/home/ned/projects/agents-term",
            status = TabStatus.IDLE,
        )

    @Composable
    private fun TestChatWorkspace(messages: List<ChatMessage>) {
        val parseDispatcher = remember { UnconfinedTestDispatcher() }
        CompositionLocalProvider(LocalMarkdownParseDispatcher provides parseDispatcher) {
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

    @Test
    fun longMarkdownTableVirtualizesOffscreenRowsAndComputesColumnWidthsOnce() {
        val rowsMarkdown = buildString {
            appendLine("Summary before table:")
            appendLine()
            appendLine("| Row | Metric | Notes |")
            appendLine("| :--- | ---: | :--- |")
            for (i in 1..40) {
                val label = "TABLE_ROW_${i.toString().padStart(2, '0')}"
                appendLine("| $label | ${i * 10}ms | Benchmark sample entry $i |")
            }
        }
        val cache = MarkdownTableColumnWidthCache()
        val messages =
            listOf(
                ChatMessage(
                    id = "m_table",
                    tabId = testTab.id,
                    role = MessageRole.ASSISTANT,
                    text = rowsMarkdown,
                    status = MessageStatus.COMPLETE,
                ),
            )

        composeRule.setContent {
            CompositionLocalProvider(LocalMarkdownTableColumnWidthCache provides cache) {
                TestChatWorkspace(messages = messages)
            }
        }
        composeRule.waitForIdle()

        // Bottom-pinned feed renders the tail of the 40-row table while keeping row 01 uncomposed.
        composeRule.onNodeWithText("TABLE_ROW_40").assertIsDisplayed()
        composeRule.onNodeWithText("TABLE_ROW_01").assertDoesNotExist()
        assertEquals(
            "Column widths should be computed exactly once for the entire table",
            1,
            cache.missCount,
        )
        assertTrue(
            "Sibling rows should hit the column-width cache (hits=${cache.hitCount})",
            cache.hitCount > 0,
        )

        // Scroll to the top of the feed: row 01 binds using cached widths and row 40 is recycled.
        composeRule.onNodeWithTag("chat_message_list").performScrollToIndex(0)
        composeRule.waitForIdle()

        composeRule.onNodeWithText("TABLE_ROW_01").assertIsDisplayed()
        composeRule.onNodeWithText("TABLE_ROW_40").assertDoesNotExist()
        assertEquals(
            "Scrolling to the top of the table must reuse cached column widths",
            1,
            cache.missCount,
        )
    }

    @Test
    fun wideVirtualizedTableRowsScrollHorizontallyInLockstep() {
        val wideTableMarkdown =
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
                    id = "m_wide",
                    tabId = testTab.id,
                    role = MessageRole.ASSISTANT,
                    text = wideTableMarkdown,
                    status = MessageStatus.COMPLETE,
                ),
            )

        composeRule.setContent { TestChatWorkspace(messages = messages) }
        composeRule.waitForIdle()

        val initialHeaderLeft =
            composeRule.onNodeWithText("Device").fetchSemanticsNode().boundsInRoot.left
        val initialRow1Left =
            composeRule.onNodeWithText("Pixel 9a").fetchSemanticsNode().boundsInRoot.left
        val initialRow2Left =
            composeRule.onNodeWithText("Galaxy S25").fetchSemanticsNode().boundsInRoot.left

        composeRule.onNodeWithText("Pixel 9a").performTouchInput {
            swipeLeft(startX = right - 10f, endX = left + 10f)
        }
        composeRule.waitForIdle()

        val afterHeaderLeft =
            composeRule.onNodeWithText("Device").fetchSemanticsNode().boundsInRoot.left
        val afterRow1Left =
            composeRule.onNodeWithText("Pixel 9a").fetchSemanticsNode().boundsInRoot.left
        val afterRow2Left =
            composeRule.onNodeWithText("Galaxy S25").fetchSemanticsNode().boundsInRoot.left

        val headerDelta = initialHeaderLeft - afterHeaderLeft
        val row1Delta = initialRow1Left - afterRow1Left
        val row2Delta = initialRow2Left - afterRow2Left

        assertTrue(
            "Expected horizontal drag to shift wide table left (delta=$row1Delta)",
            row1Delta > 20f,
        )
        assertEquals("Header must scroll in lockstep with body row 1", row1Delta, headerDelta, 2f)
        assertEquals("Body row 2 must scroll in lockstep with body row 1", row1Delta, row2Delta, 2f)
    }

    @Test
    fun longCodeBlockVirtualizesOffscreenChunksAndCopiesFullCode() {
        val codeLines =
            (1..65).map { idx ->
                val tag = "CODE_LINE_${idx.toString().padStart(2, '0')}"
                if (idx == 5) {
                    "val $tag = \"long_overflowing_payload_to_verify_horizontal_scroll_sync_across_chunks_0123456789\""
                } else {
                    "val $tag = $idx"
                }
            }
        val rawCode = codeLines.joinToString("\n")
        val markdown = "```kotlin\n$rawCode\n```"
        val clipboard = RecordingClipboardManager()
        val messages =
            listOf(
                ChatMessage(
                    id = "m_code",
                    tabId = testTab.id,
                    role = MessageRole.ASSISTANT,
                    text = markdown,
                    status = MessageStatus.COMPLETE,
                ),
            )

        composeRule.setContent {
            CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                TestChatWorkspace(messages = messages)
            }
        }
        composeRule.waitForIdle()

        // Bottom-pinned feed displays the last chunk while the first chunk stays uncomposed.
        composeRule.onNodeWithText("CODE_LINE_65", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("CODE_LINE_01", substring = true).assertDoesNotExist()

        // Scroll to the top: header and chunk 0 appear while the final chunk is recycled.
        composeRule.onNodeWithTag("chat_message_list").performScrollToIndex(0)
        composeRule.waitForIdle()

        composeRule.onNodeWithText("CODE_LINE_01", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("CODE_LINE_65", substring = true).assertDoesNotExist()

        // Tapping Copy on the virtualized header copies the complete 65-line code block.
        composeRule.onNodeWithContentDescription("Copy code").performClick()
        composeRule.waitForIdle()
        assertEquals(rawCode, clipboard.lastText)
    }

    @Test
    fun horizontalScrollOffsetSurvivesTabSwitchAndPtySwitchViaRenderCache() {
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val store =
            ChatMarkdownCacheStore(
                scope = storeScope,
                parseDispatcher = UnconfinedTestDispatcher(),
            )
        val tabA = testTab.copy(id = "tab_scroll_a", title = "Tab A")
        val tabB = testTab.copy(id = "tab_scroll_b", title = "Tab B")
        val wideTableMarkdown =
            """
            | Device | Width | Height | Density | Scale | Released | Chipset | Battery |
            | --- | --- | --- | --- | --- | --- | --- | --- |
            | Pixel 9a | 412dp | 923dp | 420dpi | 2.625 | 2025 | Tensor G4 | 5100mAh |
            | Galaxy S25 | 360dp | 780dp | 480dpi | 3.0 | 2025 | Snapdragon 8 Elite | 4000mAh |
            """
                .trimIndent()
        val msgsA =
            listOf(
                ChatMessage(
                    id = "m_wide_a",
                    tabId = tabA.id,
                    role = MessageRole.ASSISTANT,
                    text = wideTableMarkdown,
                    status = MessageStatus.COMPLETE,
                ),
            )
        val msgsB =
            listOf(
                ChatMessage(
                    id = "m_plain_b",
                    tabId = tabB.id,
                    role = MessageRole.ASSISTANT,
                    text = "Tab B plain message",
                    status = MessageStatus.COMPLETE,
                ),
            )
        var activeTab by mutableStateOf(tabA)
        var activeMessages by mutableStateOf(msgsA)
        var showPty by mutableStateOf(false)

        try {
            composeRule.setContent {
                AgentsTermTheme {
                    if (showPty) {
                        Text("Simulated PTY View")
                    } else {
                        CompositionLocalProvider(LocalChatMarkdownCacheStore provides store) {
                            ChatWorkspace(
                                tab = activeTab,
                                messages = activeMessages,
                                isLoading = false,
                                isConnected = true,
                            )
                        }
                    }
                }
            }
            composeRule.waitForIdle()

            val initialLeft =
                composeRule.onNodeWithText("Pixel 9a").fetchSemanticsNode().boundsInRoot.left
            composeRule.onNodeWithText("Pixel 9a").performTouchInput {
                swipeLeft(startX = right - 10f, endX = left + 10f)
            }
            composeRule.waitForIdle()

            val scrolledLeft =
                composeRule.onNodeWithText("Pixel 9a").fetchSemanticsNode().boundsInRoot.left
            assertTrue(
                "Expected horizontal swipe to shift table left (initial=$initialLeft, after=$scrolledLeft)",
                initialLeft - scrolledLeft > 20f,
            )

            // Switch to Tab B and back to Tab A: horizontal offset must survive via renderCache.
            activeTab = tabB
            activeMessages = msgsB
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Tab B plain message").assertIsDisplayed()

            activeTab = tabA
            activeMessages = msgsA
            composeRule.waitForIdle()
            val afterTabSwitchLeft =
                composeRule.onNodeWithText("Pixel 9a").fetchSemanticsNode().boundsInRoot.left
            assertEquals(
                "Horizontal table scroll offset must survive tab switches",
                scrolledLeft,
                afterTabSwitchLeft,
                2f,
            )

            // Switch to PTY (unmounts ChatWorkspace) and back to Tab A: offset must still survive.
            showPty = true
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Simulated PTY View").assertIsDisplayed()

            showPty = false
            composeRule.waitForIdle()
            val afterPtySwitchLeft =
                composeRule.onNodeWithText("Pixel 9a").fetchSemanticsNode().boundsInRoot.left
            assertEquals(
                "Horizontal table scroll offset must survive Chat -> PTY -> Chat switches",
                scrolledLeft,
                afterPtySwitchLeft,
                2f,
            )
        } finally {
            store.cancelAll()
            storeScope.cancel()
        }
    }

    private class RecordingClipboardManager : ClipboardManager {
        var lastText: String? = null
            private set

        override fun setText(annotatedString: AnnotatedString) {
            lastText = annotatedString.text
        }

        override fun getText(): AnnotatedString? = lastText?.let(::AnnotatedString)
    }
}
