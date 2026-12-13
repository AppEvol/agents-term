package com.appevol.agentsterm.ui.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class VirtualizedMarkdownUnitTest {

    @Test
    fun splitCodeBlockReturnsNullWhenAtOrBelowThreshold() {
        assertNull(splitCodeBlockIntoChunks(""))
        val twentyFourLines = (1..24).joinToString("\n") { "line $it" }
        assertNull(splitCodeBlockIntoChunks(twentyFourLines))
    }

    @Test
    fun splitCodeBlockSplitsIntoFixedLineChunksAndFindsLongestLine() {
        val lines =
            (1..25).map { idx ->
                if (idx == 14) {
                    "val longestLineInBlock = \"this line is intentionally much wider than all others\""
                } else {
                    "val line$idx = $idx"
                }
            }
        val code = lines.joinToString("\n")

        val result = splitCodeBlockIntoChunks(code)
        assertNotNull(result)
        result!!
        assertEquals(2, result.chunks.size)
        assertEquals(20, result.chunks[0].lines().size)
        assertEquals(5, result.chunks[1].lines().size)
        assertEquals(code, result.chunks.joinToString("\n"))
        assertEquals(lines[13], result.longestLine)
    }

    @Test
    fun splitCodeBlockExactMultipleOfChunkSizePreservesAllLines() {
        val code = (1..60).joinToString("\n") { "line_$it" }
        val result = splitCodeBlockIntoChunks(code)
        assertNotNull(result)
        result!!
        assertEquals(3, result.chunks.size)
        assertEquals(20, result.chunks[0].lines().size)
        assertEquals(20, result.chunks[1].lines().size)
        assertEquals(20, result.chunks[2].lines().size)
        assertEquals(code, result.chunks.joinToString("\n"))
    }

    @Test
    fun splitCodeBlockPreservesTrailingNewlineAndFindsTailLongestLine() {
        val longestTail = "final_line_is_longest_0123456789_0123456789"
        val codeWithTail = (1..24).joinToString("\n") { "l$it" } + "\n" + longestTail
        val tailResult = splitCodeBlockIntoChunks(codeWithTail)
        assertNotNull(tailResult)
        assertEquals(longestTail, tailResult!!.longestLine)
        assertEquals(codeWithTail, tailResult.chunks.joinToString("\n"))

        val codeWithTrailingNewline = (1..25).joinToString("\n") { "row_$it" } + "\n"
        val trailingResult = splitCodeBlockIntoChunks(codeWithTrailingNewline)
        assertNotNull(trailingResult)
        assertEquals(codeWithTrailingNewline, trailingResult!!.chunks.joinToString("\n"))
    }

    @Test
    fun sharedHorizontalScrollStateConsumesAndClampsDeltas() {
        val state = SharedHorizontalScrollState()
        // No overflow yet -> zero consumption.
        assertEquals(0f, state.scrollableState.dispatchRawDelta(-50f), 0.01f)
        assertEquals(0f, state.offsetPx, 0.01f)

        state.updateBounds(contentWidthPx = 900, viewportWidthPx = 400)
        assertEquals(500f, state.maxOffsetPx, 0.01f)

        // Dragging finger left (negative delta) scrolls content right (positive offset).
        val consumed1 = state.scrollableState.dispatchRawDelta(-120f)
        assertEquals(-120f, consumed1, 0.01f)
        assertEquals(120f, state.offsetPx, 0.01f)

        // Dragging beyond max clamps and reports only the consumed delta.
        val consumed2 = state.scrollableState.dispatchRawDelta(-600f)
        assertEquals(-380f, consumed2, 0.01f)
        assertEquals(500f, state.offsetPx, 0.01f)

        // Dragging right (positive delta) scrolls back toward 0.
        val consumed3 = state.scrollableState.dispatchRawDelta(200f)
        assertEquals(200f, consumed3, 0.01f)
        assertEquals(300f, state.offsetPx, 0.01f)

        // Shrinking bounds clamps offsetPx to new maxOffsetPx.
        state.updateBounds(contentWidthPx = 550, viewportWidthPx = 400)
        assertEquals(150f, state.maxOffsetPx, 0.01f)
        assertEquals(150f, state.offsetPx, 0.01f)
    }

    @Test
    fun sharedHorizontalScrollStateSyncChunkBoundsExpandsAndResetsOnViewportChange() {
        val state = SharedHorizontalScrollState()
        state.syncChunkBounds(contentWidthPx = 600, viewportWidthPx = 400, reset = true)
        assertEquals(200f, state.maxOffsetPx, 0.01f)

        // A wider sibling chunk expands maxOffsetPx; a narrower sibling does not shrink it.
        state.syncChunkBounds(contentWidthPx = 750, viewportWidthPx = 400, reset = false)
        assertEquals(350f, state.maxOffsetPx, 0.01f)
        state.syncChunkBounds(contentWidthPx = 500, viewportWidthPx = 400, reset = false)
        assertEquals(350f, state.maxOffsetPx, 0.01f)

        state.scrollToPx(320f)
        assertEquals(320f, state.offsetPx, 0.01f)

        // Viewport widening resets bounds and clamps offset.
        state.syncChunkBounds(contentWidthPx = 750, viewportWidthPx = 600, reset = false)
        assertEquals(150f, state.maxOffsetPx, 0.01f)
        assertEquals(150f, state.offsetPx, 0.01f)
    }

    @Test
    fun sharedHorizontalScrollStoreCachesByKeyAndEvictsLru() {
        val store = SharedHorizontalScrollStore(maxEntries = 2)
        val first = store.stateFor("table_a")
        assertSame(first, store.stateFor("table_a"))
        val second = store.stateFor("table_b")
        // Touch table_a so table_b becomes least recently used.
        assertSame(first, store.stateFor("table_a"))
        store.stateFor("table_c")

        assertSame(first, store.stateFor("table_a"))
        assertNotSame(second, store.stateFor("table_b"))

        store.clear()
        assertNotSame(first, store.stateFor("table_a"))
    }
}
