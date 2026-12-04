package com.appevol.agentsterm.ui.chat

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageSegment
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.UsageStats
import com.appevol.agentsterm.ui.markdown.ChatMarkdownCache
import com.appevol.agentsterm.ui.markdown.LocalMarkdownIconPainters
import com.appevol.agentsterm.ui.markdown.MarkdownIconPainters
import com.appevol.agentsterm.ui.markdown.MarkdownStyle
import com.appevol.agentsterm.ui.markdown.MarkdownText
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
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
@Config(sdk = [36], qualifiers = "w411dp-h2000dp-420dpi")
class ChatStreamAndIconsPerfTest {

    private class CountingPainter : Painter() {
        var drawCount: Int = 0
            private set

        override val intrinsicSize: Size = Size(24f, 24f)

        override fun DrawScope.onDraw() {
            drawCount++
        }
    }

    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val testTab =
        TabRecord(
            id = "tab_perf",
            title = "Claude · agents-term",
            agent = "claude",
            cwd = "/home/ned/projects/agents-term",
            status = "idle",
        )

    private fun drawDecorView() {
        val view = composeRule.activity.window.decorView
        val bitmap =
            Bitmap.createBitmap(
                view.width.coerceAtLeast(1),
                view.height.coerceAtLeast(1),
                Bitmap.Config.ARGB_8888,
            )
        composeRule.runOnUiThread { view.draw(Canvas(bitmap)) }
        bitmap.recycle()
    }

    @Test
    fun sharedIconPaintersAreReusedAcrossChatAndMarkdownItems() {
        val checkBox = CountingPainter()
        val checkBoxOutlineBlank = CountingPainter()
        val contentCopy = CountingPainter()
        val check = CountingPainter()
        val markdownPainters =
            MarkdownIconPainters(
                checkBox = checkBox,
                checkBoxOutlineBlank = checkBoxOutlineBlank,
                contentCopy = contentCopy,
                check = check,
            )

        val agent = CountingPainter()
        val psychology = CountingPainter()
        val expandMore18 = CountingPainter()
        val expandLess18 = CountingPainter()
        val expandMore16 = CountingPainter()
        val expandLess16 = CountingPainter()
        val statusCheckCircle = CountingPainter()
        val statusErrorOutline = CountingPainter()
        val statusShield = CountingPainter()
        val statusBuild = CountingPainter()
        val errorBannerOutline = CountingPainter()
        val permissionShield = CountingPainter()
        val chatPainters =
            ChatIconPainters(
                agent = agent,
                psychology = psychology,
                expandMore18 = expandMore18,
                expandLess18 = expandLess18,
                expandMore16 = expandMore16,
                expandLess16 = expandLess16,
                toolStatus =
                    ToolStatusIconPainters(
                        checkCircle = statusCheckCircle,
                        errorOutline = statusErrorOutline,
                        shield = statusShield,
                        build = statusBuild,
                    ),
                errorBannerOutline = errorBannerOutline,
                permissionShield = permissionShield,
            )

        val tools =
            listOf(
                ToolCallItem("tc1", "Bash", "git status", status = "done", durationMs = 40L),
                ToolCallItem("tc2", "Bash", "git diff", status = "done", durationMs = 50L),
            )
        val firstReplyText =
            """
            - [x] First done task
            - [ ] First open task

            ```kotlin
            val shared = true
            ```
            """
                .trimIndent()
        val secondReplyText =
            """
            - [x] Second done task
            - [ ] Second open task
            """
                .trimIndent()
        val messages =
            listOf(
                ChatMessage(
                    id = "a1",
                    tabId = testTab.id,
                    role = "assistant",
                    thinking = "Inspecting workspace state.",
                    text = firstReplyText,
                    toolCalls = tools,
                    segments =
                        listOf(
                            MessageSegment("tool", toolCallId = "tc1"),
                            MessageSegment("tool", toolCallId = "tc2"),
                            MessageSegment("text", text = firstReplyText),
                        ),
                    error = "Non-fatal warning",
                    status = "complete",
                ),
                ChatMessage(
                    id = "a2",
                    tabId = testTab.id,
                    role = "assistant",
                    text = secondReplyText,
                    status = "complete",
                ),
            )

        composeRule.setContent {
            CompositionLocalProvider(
                LocalMarkdownIconPainters provides markdownPainters,
                LocalChatIconPainters provides chatPainters,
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
        drawDecorView()

        assertTrue("Expected shared agent painter reused across both headers", agent.drawCount >= 2)
        assertTrue("Expected shared checkbox painter reused", checkBox.drawCount >= 2)
        assertTrue(
            "Expected shared unchecked box painter reused",
            checkBoxOutlineBlank.drawCount >= 2,
        )
        assertTrue(
            "Expected shared copy painter reused across code block and message footers",
            contentCopy.drawCount >= 3,
        )
        assertTrue("Expected shared psychology painter used", psychology.drawCount >= 1)
        assertTrue(
            "Expected shared 18dp expand chevron reused across thinking & tool run",
            expandMore18.drawCount >= 2,
        )
        assertTrue("Expected shared tool status checkmark used", statusCheckCircle.drawCount >= 1)
        assertTrue(
            "Expected shared error banner outline painter used",
            errorBannerOutline.drawCount >= 1,
        )

        // Copying a code block draws the shared check painter.
        composeRule.onNodeWithContentDescription("Copy code").performClick()
        composeRule.waitForIdle()
        drawDecorView()
        assertTrue("Expected shared check painter used after copy", check.drawCount >= 1)

        // Expanding the tool run draws the shared 18dp collapse chevron and 16dp row chevrons.
        composeRule.onNodeWithTag("tool_run_header").performClick()
        composeRule.waitForIdle()
        drawDecorView()
        assertTrue("Expected shared 18dp collapse chevron used", expandLess18.drawCount >= 1)
        assertTrue(
            "Expected shared 16dp expand chevron reused across tool rows",
            expandMore16.drawCount >= 2,
        )
    }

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
    fun chatFeedItemContentAcceptsOnlyStableParameters() {
        // Compose compiler emits static `$stable = 0` on @Immutable concrete classes.
        val stableClasses =
            listOf(
                ChatFeedItem.MarkdownBlock::class.java,
                ChatFeedItem.MarkdownListItem::class.java,
                ChatFeedItem.AssistantHeader::class.java,
                ChatFeedItem.AssistantFooter::class.java,
                MarkdownStyle::class.java,
                ChatWorkspaceActions::class.java,
            )
        for (clazz in stableClasses) {
            val stableField = clazz.getDeclaredField("\$stable")
            stableField.isAccessible = true
            assertEquals(
                "Expected ${clazz.simpleName} to have Compose \$stable == 0",
                0,
                stableField.getInt(null),
            )
        }
        // Verify ChatFeedItemContent no longer accepts unstable TabRecord or Map parameters.
        val chatScreenKt = Class.forName("com.appevol.agentsterm.ui.chat.ChatScreenKt")
        val contentMethod =
            chatScreenKt.declaredMethods.firstOrNull { it.name == "ChatFeedItemContent" }
        assertTrue("Expected ChatFeedItemContent method", contentMethod != null)
        val params = checkNotNull(contentMethod).parameterTypes.toList()
        assertTrue("ChatFeedItemContent must not take TabRecord", TabRecord::class.java !in params)
        assertTrue("ChatFeedItemContent must not take Map", Map::class.java !in params)
        assertTrue("ChatFeedItemContent must take ChatFeedItem", ChatFeedItem::class.java in params)
        assertTrue(
            "ChatFeedItemContent must take MarkdownStyle",
            MarkdownStyle::class.java in params,
        )
        assertTrue(
            "ChatFeedItemContent must take ChatWorkspaceActions",
            ChatWorkspaceActions::class.java in params,
        )
    }

    @Test
    fun buildChatFeedItemsKeepsUnchangedItemsStableAcrossStreamingAndThroughputUpdates() = runTest {
        val bgDispatcher = StandardTestDispatcher(testScheduler)
        val cache = ChatMarkdownCache(scope = this, parseDispatcher = bgDispatcher)
        val completedMsg =
            ChatMessage(
                id = "m1",
                tabId = testTab.id,
                role = "assistant",
                text = "Stable intro.\n\n- Stable item 1\n- Stable item 2",
                model = "claude-sonnet",
                usage = UsageStats(inputTokens = 100L, outputTokens = 200L),
                status = "complete",
            )
        val streamingBase =
            ChatMessage(
                id = "m2",
                tabId = testTab.id,
                role = "assistant",
                text = "Frozen first paragraph.\n\nLive tail line\n",
                model = "claude-sonnet",
                status = "streaming",
            )

        val items1 =
            buildChatFeedItems(
                tab = testTab.copy(status = "working", updatedAt = 1L),
                messages = listOf(completedMsg, streamingBase),
                tabArtifacts = emptyList(),
                throughput = mapOf("claude-sonnet" to "42 tok/s"),
                markdownCache = cache,
            )
        val items2 =
            buildChatFeedItems(
                tab = testTab.copy(status = "working", updatedAt = 2L),
                messages =
                    listOf(
                        completedMsg,
                        streamingBase.copy(text = streamingBase.text + "growing."),
                    ),
                tabArtifacts = emptyList(),
                throughput = mapOf("claude-sonnet" to "58 tok/s"),
                markdownCache = cache,
            )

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
                role = "assistant",
                text = "Earlier stable reply.",
                model = "claude-opus",
                status = "complete",
            )
        var tab by mutableStateOf(testTab.copy(status = "working", updatedAt = 1L))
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
                                role = "assistant",
                                text = streamingText,
                                model = "claude-sonnet",
                                status = "streaming",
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
}
