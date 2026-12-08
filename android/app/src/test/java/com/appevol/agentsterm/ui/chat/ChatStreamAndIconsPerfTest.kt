package com.appevol.agentsterm.ui.chat

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.UsageStats
import com.appevol.agentsterm.ui.markdown.LocalMarkdownRenderCache
import com.appevol.agentsterm.ui.markdown.MarkdownRenderCache
import com.appevol.agentsterm.ui.markdown.MarkdownText
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h2000dp-420dpi")
class ChatStreamAndIconsPerfTest {

    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val testTab =
        TabRecord(
            id = "tab_perf",
            title = "Claude · agents-term",
            agent = AgentKind.Claude,
            cwd = "/home/ned/projects/agents-term",
            status = TabStatus.IDLE,
        )

    @Test
    fun standaloneMarkdownTextRendersTaskAndCodeIconsWithoutOuterProvider() {
        composeRule.setContent {
            AgentsTermTheme {
                MarkdownText(
                    markdown =
                        """
                        - [x] Finished item
                        - [ ] Pending item

                        ```sh
                        echo ok
                        ```
                        """
                            .trimIndent(),
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Finished item").assertIsDisplayed()
        composeRule.onNodeWithText("Pending item").assertIsDisplayed()
        composeRule.onNodeWithText("echo ok").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Copy code").assertIsDisplayed()
    }

    @Test
    fun buildChatFeedItemsKeepsUnchangedItemsStableAcrossStreamingAndThroughputUpdates() = runTest {
        val bgDispatcher = StandardTestDispatcher(testScheduler)
        val pipeline =
            ChatTabFeedPipeline(tabId = testTab.id, scope = this, parseDispatcher = bgDispatcher)
        val completedMsg =
            ChatMessage(
                id = "m1",
                tabId = testTab.id,
                role = MessageRole.ASSISTANT,
                text = "Stable intro.\n\n- Stable item 1\n- Stable item 2",
                model = "claude-sonnet",
                usage = UsageStats(inputTokens = 100L, outputTokens = 200L),
                status = MessageStatus.COMPLETE,
            )
        val streamingBase =
            ChatMessage(
                id = "m2",
                tabId = testTab.id,
                role = MessageRole.ASSISTANT,
                text = "Frozen first paragraph.\n\nLive tail line\n",
                model = "claude-sonnet",
                status = MessageStatus.STREAMING,
            )

        val items1 =
            pipeline
                .update(
                    ChatFeedInput.fromTab(
                        tab = testTab.copy(status = TabStatus.WORKING, updatedAt = 1L),
                        messages = listOf(completedMsg, streamingBase),
                        throughput = mapOf("claude-sonnet" to "42 tok/s"),
                    ),
                )
                .items
        val items2 =
            pipeline
                .update(
                    ChatFeedInput.fromTab(
                        tab = testTab.copy(status = TabStatus.WORKING, updatedAt = 2L),
                        messages =
                            listOf(
                                completedMsg,
                                streamingBase.copy(text = streamingBase.text + "growing."),
                            ),
                        throughput = mapOf("claude-sonnet" to "58 tok/s"),
                    ),
                )
                .items

        // Completed message header stays identical (rate stays null) and all its markdown blocks
        // keep exact equality and MdBlock reference identity.
        val header1 = items1.first { it.key == "m1:header" } as ChatFeedItem.AssistantHeader
        val header2 = items2.first { it.key == "m1:header" } as ChatFeedItem.AssistantHeader
        assertNull(header1.rate)
        assertEquals(header1, header2)

        val para1 = items1.first { it.key == "m1:text:0:md:0" } as ChatFeedItem.MarkdownBlock
        val para2 = items2.first { it.key == "m1:text:0:md:0" } as ChatFeedItem.MarkdownBlock
        assertEquals(para1, para2)
        assertSame(para1.block, para2.block)

        val list1 =
            items1.first { it.key == "m1:text:0:md:1:li:0" } as ChatFeedItem.MarkdownListItem
        val list2 =
            items2.first { it.key == "m1:text:0:md:1:li:0" } as ChatFeedItem.MarkdownListItem
        assertEquals(list1, list2)
        assertSame(list1.item, list2.item)

        // Frozen first paragraph of the streaming message also preserves exact MdBlock identity.
        val frozen1 = items1.first { it.key == "m2:text:0:md:0" } as ChatFeedItem.MarkdownBlock
        val frozen2 = items2.first { it.key == "m2:text:0:md:0" } as ChatFeedItem.MarkdownBlock
        assertEquals(frozen1, frozen2)
        assertSame(frozen1.block, frozen2.block)

        // Streaming header and completed footer reflect the updated throughput rate.
        val streamHeader1 = items1.first { it.key == "m2:header" } as ChatFeedItem.AssistantHeader
        val streamHeader2 = items2.first { it.key == "m2:header" } as ChatFeedItem.AssistantHeader
        assertEquals("42 tok/s", streamHeader1.rate)
        assertEquals("58 tok/s", streamHeader2.rate)

        val footer1 = items1.first { it.key == "m1:footer" } as ChatFeedItem.AssistantFooter
        val footer2 = items2.first { it.key == "m1:footer" } as ChatFeedItem.AssistantFooter
        assertEquals("100 in · 200 out · 42 tok/s", footer1.usageSummary)
        assertEquals("100 in · 200 out · 58 tok/s", footer2.usageSummary)
    }

    @Test
    fun chatWorkspaceUpdatesStreamingRateAndTailWhilePreservingEarlierMessages() {
        val completed =
            ChatMessage(
                id = "m1",
                tabId = testTab.id,
                role = MessageRole.ASSISTANT,
                text = "Earlier stable reply.",
                model = "claude-opus",
                status = MessageStatus.COMPLETE,
            )
        var tab by mutableStateOf(testTab.copy(status = TabStatus.WORKING, updatedAt = 1L))
        var streamingText by mutableStateOf("Streaming chunk one")
        var throughput by mutableStateOf(mapOf("claude-sonnet" to "45 tok/s"))

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = tab,
                    messages =
                        listOf(
                            completed,
                            ChatMessage(
                                id = "m2",
                                tabId = testTab.id,
                                role = MessageRole.ASSISTANT,
                                text = streamingText,
                                model = "claude-sonnet",
                                status = MessageStatus.STREAMING,
                            ),
                        ),
                    isLoading = false,
                    isConnected = true,
                    throughput = throughput,
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Earlier stable reply.").assertIsDisplayed()
        composeRule.onNodeWithText("Streaming chunk one").assertIsDisplayed()
        composeRule.onNodeWithText("45 tok/s").assertIsDisplayed()

        tab = tab.copy(updatedAt = 2L)
        streamingText = "Streaming chunk one and two"
        throughput = mapOf("claude-sonnet" to "61 tok/s")
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Earlier stable reply.").assertIsDisplayed()
        composeRule.onNodeWithText("Streaming chunk one and two").assertIsDisplayed()
        composeRule.onNodeWithText("61 tok/s").assertIsDisplayed()
    }

    @Test
    fun switchingRenderCacheAndAgentPaintersDoesNotInvalidateNonReadingNodesAndReusesPainters() {
        val cacheA = MarkdownRenderCache()
        val cacheB = MarkdownRenderCache()
        var activeCache by mutableStateOf(cacheA)
        var activeAgent by mutableStateOf<AgentKind>(AgentKind.Claude)
        var observedPainters: ChatIconPainters? = null
        val nonReaderRecomposeCount = intArrayOf(0)
        val cacheReaderRecomposeCount = intArrayOf(0)
        val painterReaderRecomposeCount = intArrayOf(0)
        val onNonReaderRecompose: () -> Unit = { nonReaderRecomposeCount[0]++ }
        val onCacheReaderRecompose: () -> Unit = { cacheReaderRecomposeCount[0]++ }
        val onPainterReaderRecompose: () -> Unit = { painterReaderRecomposeCount[0]++ }

        composeRule.setContent {
            AgentsTermTheme {
                val painters = rememberChatIconPainters(activeAgent)
                observedPainters = painters
                CompositionLocalProvider(
                    LocalMarkdownRenderCache provides activeCache,
                    LocalChatIconPainters provides painters,
                ) {
                    NonReadingChild(onRecompose = onNonReaderRecompose)
                    RenderCacheReadingChild(onRecompose = onCacheReaderRecompose)
                    ChatIconPainterReadingChild(onRecompose = onPainterReaderRecompose)
                }
            }
        }
        composeRule.waitForIdle()

        val claudePainters = requireNotNull(observedPainters)
        assertEquals(1, nonReaderRecomposeCount[0])
        assertEquals(1, cacheReaderRecomposeCount[0])
        assertEquals(1, painterReaderRecomposeCount[0])

        // Switching only renderCache (same-agent tab switch) must not invalidate non-readers or
        // painter-only readers, and must keep the exact same ChatIconPainters instance.
        activeCache = cacheB
        composeRule.waitForIdle()
        assertSame(claudePainters, observedPainters)
        assertEquals(1, nonReaderRecomposeCount[0])
        assertEquals(2, cacheReaderRecomposeCount[0])
        assertEquals(1, painterReaderRecomposeCount[0])

        // Switching to a different agent (Claude -> Codex) updates painter readers without
        // invalidating non-readers or cache-only readers.
        activeAgent = AgentKind.Codex
        composeRule.waitForIdle()
        val codexPainters = requireNotNull(observedPainters)
        assertNotSame(claudePainters, codexPainters)
        assertEquals(1, nonReaderRecomposeCount[0])
        assertEquals(2, cacheReaderRecomposeCount[0])
        assertEquals(2, painterReaderRecomposeCount[0])

        // Returning to Claude reuses the cached Claude ChatIconPainters + VectorPainter instance.
        activeAgent = AgentKind.Claude
        composeRule.waitForIdle()
        assertSame(claudePainters, observedPainters)
        assertEquals(1, nonReaderRecomposeCount[0])
        assertEquals(2, cacheReaderRecomposeCount[0])
        assertEquals(3, painterReaderRecomposeCount[0])
    }
}

@Composable
private fun NonReadingChild(onRecompose: () -> Unit) {
    SideEffect { onRecompose() }
    Text("static-child")
}

@Composable
private fun RenderCacheReadingChild(onRecompose: () -> Unit) {
    val cache = LocalMarkdownRenderCache.current
    SideEffect { onRecompose() }
    Text("cache-child-${cache != null}")
}

@Composable
private fun ChatIconPainterReadingChild(onRecompose: () -> Unit) {
    val painters = LocalChatIconPainters.current
    SideEffect { onRecompose() }
    Text("painter-child-${painters != null}")
}
