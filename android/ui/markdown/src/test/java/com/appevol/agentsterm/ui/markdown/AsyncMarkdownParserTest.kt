package com.appevol.agentsterm.ui.markdown

import com.appevol.agentsterm.markdown.MarkdownParser
import com.appevol.agentsterm.markdown.MdBlock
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
    fun asyncSessionReportsCommittedAndIdleInsideFinalOnAsyncCommit() = runTest {
        val bgDispatcher = StandardTestDispatcher(testScheduler)
        val largeDoc = (1..12).joinToString("\n\n") { "Paragraph $it " + "x".repeat(40) }
        var idleDuringCommit = false
        lateinit var session: AsyncMarkdownSession
        session =
            AsyncMarkdownSession(
                scope = this,
                parseDispatcher = bgDispatcher,
                syncThresholdChars = 0,
                onAsyncCommit = { idleDuringCommit = session.isCommittedAndIdle(largeDoc, false) },
            )

        session.requestBlocks(largeDoc, isStreaming = false)
        session.launchIfNeeded()
        advanceUntilIdle()

        assertTrue(
            "Session must clear workerActive before final onAsyncCommit so listeners see idle",
            idleDuringCommit,
        )
        assertEquals(MarkdownParser.parse(largeDoc), session.blocks)
    }
}
