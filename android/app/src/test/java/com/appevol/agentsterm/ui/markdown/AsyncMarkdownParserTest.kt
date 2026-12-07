package com.appevol.agentsterm.ui.markdown

import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AsyncMarkdownParserTest {

    @Test
    fun asyncSessionUsesTighterStreamingBudgetWhileKeepingStaticAndOpenFenceSync() = runTest {
        val bgDispatcher = StandardTestDispatcher(testScheduler)
        val commits = mutableListOf<List<MdBlock>>()
        val session =
            AsyncMarkdownSession(
                scope = this,
                parseDispatcher = bgDispatcher,
                syncThresholdChars = 4_096,
                streamingSyncThresholdChars = 512,
                onAsyncCommit = { commits.add(it) },
            )

        // Static document well above streamingSyncThresholdChars (512) but below syncThresholdChars
        // (4096) still parses synchronously on frame 1 for zero first-frame jump.
        val staticDoc = (1..20).joinToString("\n\n") { "Static paragraph $it " + "x".repeat(60) }
        assertTrue(staticDoc.length in 1_000..4_000)
        val staticBlocks = session.requestBlocks(staticDoc, isStreaming = false)
        session.launchIfNeeded()
        assertEquals(MarkdownParser.parse(staticDoc), staticBlocks)
        assertEquals(0, session.asyncDispatchCount)

        // Open fenced code block streaming past 1,500 chars stays synchronous via O(delta)
        // estimation.
        val fenceSession =
            AsyncMarkdownSession(
                scope = this,
                parseDispatcher = bgDispatcher,
                syncThresholdChars = 4_096,
                streamingSyncThresholdChars = 512,
            )
        val sb = StringBuilder("Intro.\n\n```kotlin\n")
        fenceSession.requestBlocks(sb.toString(), isStreaming = true)
        fenceSession.launchIfNeeded()
        for (i in 1..60) {
            sb.append("val line$i = \"some code payload $i\"\n")
            val blocks = fenceSession.requestBlocks(sb.toString(), isStreaming = true)
            fenceSession.launchIfNeeded()
            assertEquals(2, blocks.size)
        }
        assertTrue(sb.length > 1_500)
        assertEquals(
            "Open code fence appends should remain synchronous without background dispatches",
            0,
            fenceSession.asyncDispatchCount,
        )

        // Large non-fence streaming tail (> 512 chars) dispatches onto parseDispatcher instead of
        // stalling the UI thread.
        val tableSession =
            AsyncMarkdownSession(
                scope = this,
                parseDispatcher = bgDispatcher,
                syncThresholdChars = 4_096,
                streamingSyncThresholdChars = 512,
                onAsyncCommit = { commits.add(it) },
            )
        val initialTable = "| Col A | Col B |\n| --- | --- |\n| r0 | v0 |"
        val initialBlocks = tableSession.requestBlocks(initialTable, isStreaming = true)
        tableSession.launchIfNeeded()
        assertEquals(1, initialBlocks.size)
        assertEquals(0, tableSession.asyncDispatchCount)

        val largeTable =
            initialTable + "\n" + (1..30).joinToString("\n") { "| row_$it | value_payload_$it |" }
        assertTrue(largeTable.length in 700..3_000)
        val beforeDrain = tableSession.requestBlocks(largeTable, isStreaming = true)
        tableSession.launchIfNeeded()
        assertEquals(1, tableSession.asyncDispatchCount)
        assertEquals(initialBlocks, beforeDrain)

        advanceUntilIdle()
        assertEquals(MarkdownParser.parse(largeTable), tableSession.blocks)
    }

    @Test
    fun chatMarkdownCachePrepareFrameFastSkipsIdleMessagesAndRespectsStreamingCap() = runTest {
        val bgDispatcher = StandardTestDispatcher(testScheduler)
        val cache =
            ChatMarkdownCache(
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
        cache.prepareFrame(initialList)
        assertEquals(0, cache.prepareFrameFastSkipCount)
        assertEquals(7, cache.prepareFrameSessionChecks)
        val initialStreamBlocks =
            cache.textBlocksFor(
                message = initialStreamingMsg,
                blockIndex = 0,
                markdown = initialStreamingMsg.text,
                isStreaming = true,
            )
        assertEquals(MarkdownParser.parse(initialTable), initialStreamBlocks)
        cache.flushPending(initialList.mapTo(HashSet()) { it.id })

        // Growing the streaming non-fence tail past streamingSyncThresholdChars (256) offloads
        // onto parseDispatcher while fast-skipping all 6 committed idle messages.
        val streamingMsg = initialStreamingMsg.copy(text = largeStreamingTable)
        val expandedList = idleMessages + streamingMsg
        cache.prepareFrame(expandedList)
        assertEquals(6, cache.prepareFrameFastSkipCount)
        assertEquals(8, cache.prepareFrameSessionChecks)
        assertEquals(
            "Streaming re-parse exceeding streamingSyncThresholdChars should defer off-UI",
            initialStreamBlocks,
            cache.textBlocksFor(
                message = streamingMsg,
                blockIndex = 0,
                markdown = streamingMsg.text,
                isStreaming = true,
            ),
        )
        cache.flushPending(expandedList.mapTo(HashSet()) { it.id })
        advanceUntilIdle()
        assertEquals(
            MarkdownParser.parse(largeStreamingTable),
            cache.textBlocksFor(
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
            val skipsBefore = cache.prepareFrameFastSkipCount
            val checksBefore = cache.prepareFrameSessionChecks
            growingText += "\n| extra_$step | value_$step |"
            val updated = idleMessages + streamingMsg.copy(text = growingText)
            cache.prepareFrame(updated)
            assertEquals(6, cache.prepareFrameFastSkipCount - skipsBefore)
            assertEquals(1, cache.prepareFrameSessionChecks - checksBefore)
            cache.flushPending(updated.mapTo(HashSet()) { it.id })
        }
        advanceUntilIdle()

        // Mutating an idle message invalidates its fast-skip entry and re-parses the new text.
        val editedIdle = idleMessages[1].copy(text = "Edited **content**.")
        val withEdit = idleMessages.toMutableList().apply { set(1, editedIdle) } + streamingMsg
        val skipsBeforeEdit = cache.prepareFrameFastSkipCount
        val checksBeforeEdit = cache.prepareFrameSessionChecks
        cache.prepareFrame(withEdit)
        assertEquals(5, cache.prepareFrameFastSkipCount - skipsBeforeEdit)
        assertEquals(2, cache.prepareFrameSessionChecks - checksBeforeEdit)
        assertEquals(
            MarkdownParser.parse("Edited **content**."),
            cache.textBlocksFor(
                message = editedIdle,
                blockIndex = 0,
                markdown = editedIdle.text,
                isStreaming = false,
            ),
        )

        // Finalizing the streaming message (streaming -> complete) runs once, then all 7 messages
        // fast-skip on the following frame.
        val finalizedMsg = streamingMsg.copy(text = growingText, status = MessageStatus.COMPLETE)
        val allComplete = withEdit.dropLast(1) + finalizedMsg
        val checksBeforeFinalize = cache.prepareFrameSessionChecks
        cache.prepareFrame(allComplete)
        assertEquals(1, cache.prepareFrameSessionChecks - checksBeforeFinalize)
        assertEquals(
            MarkdownParser.parse(growingText),
            cache.textBlocksFor(
                message = finalizedMsg,
                blockIndex = 0,
                markdown = finalizedMsg.text,
                isStreaming = false,
            ),
        )

        val skipsAfterFinalize = cache.prepareFrameFastSkipCount
        val checksAfterFinalize = cache.prepareFrameSessionChecks
        cache.prepareFrame(allComplete)
        assertEquals(7, cache.prepareFrameFastSkipCount - skipsAfterFinalize)
        assertEquals(0, cache.prepareFrameSessionChecks - checksAfterFinalize)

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
        cache.prepareFrame(replacement)
        cache.flushPending(replacement.mapTo(HashSet()) { it.id })
        assertEquals(
            MarkdownParser.parse("Fresh 0"),
            cache.textBlocksFor(
                message = replacement[0],
                blockIndex = 0,
                markdown = replacement[0].text,
                isStreaming = false,
            ),
        )
    }
}
