package com.appevol.agentsterm.ui.chat

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.markdown.MarkdownParser
import com.appevol.agentsterm.markdown.MdBlock
import com.appevol.agentsterm.ui.markdown.InlineTextStyle
import com.appevol.agentsterm.ui.markdown.MarkdownLinkHandler
import com.appevol.agentsterm.ui.markdown.MarkdownTableStyle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** How [ChatTabFeedPipeline] and [ChatFeedStore] schedule and cache Markdown parsing. */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatFeedMarkdownParsingTest {

    @Test
    fun chatTabFeedPipelinePrepareFrameFastSkipsIdleMessagesAndRespectsStreamingCap() = runTest {
        val bgDispatcher = StandardTestDispatcher(testScheduler)
        val tab = TabRecord(id = "tab1", title = "Tab 1", agent = AgentKind.Claude, cwd = "/tmp")
        val pipeline =
            ChatTabFeedPipeline(
                tabId = tab.id,
                scope = this,
                parseDispatcher = bgDispatcher,
                syncThresholdChars = 4_096,
                streamingSyncThresholdChars = 256,
            )
        val idleMessages =
            (1..6).map { idx ->
                ChatMessage(
                    id = "idle_$idx",
                    tabId = "tab1",
                    role = MessageRole.ASSISTANT,
                    text = "Completed message $idx with `code_$idx`.",
                    status = MessageStatus.COMPLETE,
                )
            }
        val streamingId = "stream_1"
        val initialTable = "| H1 | H2 |\n| --- | --- |\n| row_0 | detail_0 |"
        val largeStreamingTable =
            initialTable + "\n" + (1..16).joinToString("\n") { "| row_$it | detail_$it |" }
        assertTrue(largeStreamingTable.length > 256)

        val initialStreamingMsg =
            ChatMessage(
                id = streamingId,
                tabId = "tab1",
                role = MessageRole.ASSISTANT,
                text = initialTable,
                status = MessageStatus.STREAMING,
            )
        val initialList = idleMessages + initialStreamingMsg

        // First frame parses all 6 idle messages and the initial streaming frame synchronously.
        pipeline.update(ChatFeedInput.fromTab(tab = tab, messages = initialList))
        assertEquals(0, pipeline.prepareFrameFastSkipCount)
        assertEquals(7, pipeline.prepareFrameSessionChecks)
        val initialStreamBlocks =
            pipeline.textBlocksFor(
                message = initialStreamingMsg,
                blockIndex = 0,
                markdown = initialStreamingMsg.text,
                isStreaming = true,
            )
        assertEquals(MarkdownParser.parse(initialTable), initialStreamBlocks)

        // Growing the streaming non-fence tail past streamingSyncThresholdChars (256) offloads
        // onto parseDispatcher while fast-skipping all 6 committed idle messages.
        val streamingMsg = initialStreamingMsg.copy(text = largeStreamingTable)
        val expandedList = idleMessages + streamingMsg
        pipeline.update(ChatFeedInput.fromTab(tab = tab, messages = expandedList))
        assertEquals(6, pipeline.prepareFrameFastSkipCount)
        assertEquals(8, pipeline.prepareFrameSessionChecks)
        assertEquals(
            "Streaming re-parse exceeding streamingSyncThresholdChars should defer off-UI",
            initialStreamBlocks,
            pipeline.textBlocksFor(
                message = streamingMsg,
                blockIndex = 0,
                markdown = streamingMsg.text,
                isStreaming = true,
            ),
        )
        advanceUntilIdle()
        assertEquals(
            MarkdownParser.parse(largeStreamingTable),
            pipeline.textBlocksFor(
                message = streamingMsg,
                blockIndex = 0,
                markdown = streamingMsg.text,
                isStreaming = true,
            ),
        )

        // Subsequent streaming deltas must fast-skip all 6 idle committed messages and only touch
        // the active streaming message.
        var growingText = largeStreamingTable
        repeat(5) { step ->
            val skipsBefore = pipeline.prepareFrameFastSkipCount
            val checksBefore = pipeline.prepareFrameSessionChecks
            growingText += "\n| extra_$step | value_$step |"
            val updated = idleMessages + streamingMsg.copy(text = growingText)
            pipeline.update(ChatFeedInput.fromTab(tab = tab, messages = updated))
            assertEquals(6, pipeline.prepareFrameFastSkipCount - skipsBefore)
            assertEquals(1, pipeline.prepareFrameSessionChecks - checksBefore)
        }
        advanceUntilIdle()

        // Mutating an idle message invalidates its fast-skip entry and re-parses the new text.
        val editedIdle = idleMessages[1].copy(text = "Edited **content**.")
        val withEdit =
            idleMessages.toMutableList().apply { set(1, editedIdle) } +
                streamingMsg.copy(text = growingText)
        val skipsBeforeEdit = pipeline.prepareFrameFastSkipCount
        val checksBeforeEdit = pipeline.prepareFrameSessionChecks
        pipeline.update(ChatFeedInput.fromTab(tab = tab, messages = withEdit))
        assertEquals(5, pipeline.prepareFrameFastSkipCount - skipsBeforeEdit)
        assertEquals(2, pipeline.prepareFrameSessionChecks - checksBeforeEdit)
        assertEquals(
            MarkdownParser.parse("Edited **content**."),
            pipeline.textBlocksFor(
                message = editedIdle,
                blockIndex = 0,
                markdown = editedIdle.text,
                isStreaming = false,
            ),
        )

        // Finalizing the streaming message (streaming -> complete) runs once, then all 7 messages
        // fast-skip on the following prepareFrame.
        val finalizedMsg = streamingMsg.copy(text = growingText, status = MessageStatus.COMPLETE)
        val allComplete = withEdit.dropLast(1) + finalizedMsg
        val checksBeforeFinalize = pipeline.prepareFrameSessionChecks
        pipeline.prepareFrame(allComplete)
        assertEquals(1, pipeline.prepareFrameSessionChecks - checksBeforeFinalize)
        assertEquals(
            MarkdownParser.parse(growingText),
            pipeline.textBlocksFor(
                message = finalizedMsg,
                blockIndex = 0,
                markdown = finalizedMsg.text,
                isStreaming = false,
            ),
        )

        val skipsAfterFinalize = pipeline.prepareFrameFastSkipCount
        val checksAfterFinalize = pipeline.prepareFrameSessionChecks
        pipeline.prepareFrame(allComplete)
        assertEquals(7, pipeline.prepareFrameFastSkipCount - skipsAfterFinalize)
        assertEquals(0, pipeline.prepareFrameSessionChecks - checksAfterFinalize)

        // Replacing messages with a same-size set of new IDs evicts old cached entries cleanly.
        val replacement =
            allComplete.indices.map { idx ->
                ChatMessage(
                    id = "replaced_$idx",
                    tabId = "tab1",
                    role = MessageRole.ASSISTANT,
                    text = "Fresh $idx",
                    status = MessageStatus.COMPLETE,
                )
            }
        pipeline.update(ChatFeedInput.fromTab(tab = tab, messages = replacement))
        assertEquals(
            MarkdownParser.parse("Fresh 0"),
            pipeline.textBlocksFor(
                message = replacement[0],
                blockIndex = 0,
                markdown = replacement[0].text,
                isStreaming = false,
            ),
        )
    }

    @Test
    fun chatTabFeedPipelinePrepareFrameParsesNewestWithinBudgetAndDefersOlderOffUiThread() =
        runTest {
            val bgDispatcher = StandardTestDispatcher(testScheduler)
            val tab =
                TabRecord(id = "tab1", title = "Tab 1", agent = AgentKind.Claude, cwd = "/tmp")
            val pipeline =
                ChatTabFeedPipeline(
                    tabId = tab.id,
                    scope = this,
                    parseDispatcher = bgDispatcher,
                    syncThresholdChars = 220,
                )
            val messages =
                (1..5).map { idx ->
                    ChatMessage(
                        id = "m$idx",
                        tabId = "tab1",
                        role = MessageRole.ASSISTANT,
                        text = "Message $idx: " + "a".repeat(88),
                        status = MessageStatus.COMPLETE,
                    )
                }

            // Total ~500 chars across 5 messages; budget=220 should sync-parse newest two (m5, m4)
            // only and immediately launch off-UI parses for m1..m3.
            pipeline.update(ChatFeedInput.fromTab(tab = tab, messages = messages))

            assertTrue(
                "Newest message m5 should parse synchronously",
                pipeline
                    .textBlocksFor(messages[4], 0, messages[4].text, isStreaming = false)
                    .isNotEmpty(),
            )
            assertTrue(
                "Second newest message m4 should fit in remaining sync budget",
                pipeline
                    .textBlocksFor(messages[3], 0, messages[3].text, isStreaming = false)
                    .isNotEmpty(),
            )
            for (idx in 0..2) {
                assertTrue(
                    "Older message m${idx + 1} should defer off-UI until background dispatcher drains",
                    pipeline
                        .textBlocksFor(messages[idx], 0, messages[idx].text, isStreaming = false)
                        .isEmpty(),
                )
            }

            val commitBefore = pipeline.commitVersion
            advanceUntilIdle()

            assertTrue(
                "Background commits should bump commitVersion",
                pipeline.commitVersion > commitBefore,
            )
            for (idx in messages.indices) {
                assertEquals(
                    MarkdownParser.parse(messages[idx].text),
                    pipeline.textBlocksFor(
                        messages[idx],
                        0,
                        messages[idx].text,
                        isStreaming = false,
                    ),
                )
            }
        }

    @Test
    fun chatFeedStoreRetainsLruTabsAndClearsEvictedOrClosedTabs() = runTest {
        val bgDispatcher = StandardTestDispatcher(testScheduler)
        val store =
            ChatFeedStore(
                scope = this,
                parseDispatcher = bgDispatcher,
                syncThresholdChars = 0,
                maxTabs = 3,
            )
        val inlineStyle = InlineTextStyle(codeColor = Color.Blue, linkColor = Color.Blue)
        val sampleInlines =
            (MarkdownParser.parse("Check `token`").single() as MdBlock.Paragraph).content
        val sampleTable =
            MarkdownParser.parse("| A | B |\n| --- | --- |\n| 1 | 2 |").single() as MdBlock.Table
        val tableStyle =
            MarkdownTableStyle(
                headerTextStyle = TextStyle(fontSize = 14.sp),
                bodyTextStyle = TextStyle(fontSize = 14.sp),
                headerBackground = Color.DarkGray,
                borderColor = Color.Gray,
            )

        val entry1 = store.entryFor("t1")
        val entry2 = store.entryFor("t2")
        val entry3 = store.entryFor("t3")
        assertEquals(3, store.cachedTabCount)

        // Populate all sub-caches in entry2's renderCache and touch t1 so t2 becomes LRU.
        val builtBeforeEvict =
            entry2.renderCache.inlineTextCache.getOrBuild(sampleInlines, inlineStyle)
        entry2.renderCache.tableColumnWidthCache.getOrCompute(
            table = sampleTable,
            availableWidthPx = 800,
            density = 2f,
            fontScale = 1f,
            tableStyle = tableStyle,
        ) {
            intArrayOf(100, 120)
        }
        entry2.renderCache.horizontalScrollStore.stateFor("table_1").apply {
            updateBounds(contentWidthPx = 600, viewportWidthPx = 300)
            scrollToPx(120f)
        }
        entry2.renderCache.linkRouter.attach(MarkdownLinkHandler { _, _ -> })
        assertSame(entry1, store.entryFor("t1"))

        // Adding t4 evicts t2 and clears its entire renderCache deterministically.
        val entry4 = store.entryFor("t4")
        assertEquals(3, store.cachedTabCount)
        assertEquals(0, entry2.renderCache.tableColumnWidthCache.size)
        assertEquals(0, entry2.renderCache.horizontalScrollStore.entryCount)
        assertFalse(entry2.renderCache.linkRouter.isAttached)
        assertNotSame(
            builtBeforeEvict,
            entry2.renderCache.inlineTextCache.getOrBuild(sampleInlines, inlineStyle),
        )
        assertSame(entry1, store.entryFor("t1"))
        assertSame(entry3, store.entryFor("t3"))
        assertSame(entry4, store.entryFor("t4"))

        // Requesting t2 again allocates a fresh entry (evicting t1, now LRU).
        val entry2Reloaded = store.entryFor("t2")
        assertNotSame(entry2, entry2Reloaded)

        // retainTabs drops closed tabs; close() clears everything.
        entry4.renderCache.horizontalScrollStore.stateFor("table_4")
        store.retainTabs(setOf("t4"))
        assertEquals(1, store.cachedTabCount)
        assertSame(entry4, store.entryFor("t4"))
        assertEquals(1, entry4.renderCache.horizontalScrollStore.entryCount)

        store.close()
        assertEquals(0, store.cachedTabCount)
        assertEquals(0, entry4.renderCache.horizontalScrollStore.entryCount)
    }
}
