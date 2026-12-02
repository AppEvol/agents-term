package com.appevol.agentsterm.trace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppTraceTest {
    @Test
    fun appTraceRunsBlockAndReturnsValueOnJvm() {
        val result = appTrace(AppTrace.MARKDOWN_PARSE_DOCUMENT) { 40 + 2 }
        assertEquals(42, result)
    }

    @Test(expected = IllegalStateException::class)
    fun appTracePropagatesExceptions() {
        appTrace(AppTrace.WS_REDUCE_EVENT) { error("boom") }
    }

    @Test
    fun sectionNamesStayWithinAndroidTraceLimit() {
        val names =
            listOf(
                AppTrace.MARKDOWN_PARSE_DOCUMENT,
                AppTrace.STREAMING_MARKDOWN_UPDATE,
                AppTrace.STREAMING_MARKDOWN_OPEN_FENCE,
                AppTrace.ASYNC_MARKDOWN_BG_PARSE,
                AppTrace.CHAT_MARKDOWN_PREPARE_FRAME,
                AppTrace.CHAT_FEED_BUILD_ITEMS,
                AppTrace.MARKDOWN_INLINE_BUILD,
                AppTrace.MARKDOWN_CODE_CHIPS,
                AppTrace.MARKDOWN_TABLE_MEASURE,
                AppTrace.WS_DECODE_ENVELOPE,
                AppTrace.WS_APPLY_ENVELOPE,
                AppTrace.WS_REDUCE_EVENT,
                AppTrace.WS_FLUSH_DELTAS,
                AppTrace.WORKSPACE_TO_CHROME_STATE,
                AppTrace.TERMINAL_CANVAS_DRAW,
                AppTrace.TERMINAL_DECODE_FRAME,
                AppTrace.TERMINAL_LINK_DETECT,
                AppTrace.TERMINAL_PLAIN_TEXT,
            )
        assertEquals(names.size, names.toSet().size)
        for (name in names) {
            assertTrue("Empty trace section name", name.isNotBlank())
            assertTrue("Trace section name exceeds 127 chars: $name", name.length <= 127)
        }
    }
}
