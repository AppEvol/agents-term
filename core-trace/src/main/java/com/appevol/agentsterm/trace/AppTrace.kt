package com.appevol.agentsterm.trace

import androidx.tracing.Trace

/**
 * Stable Perfetto / Systrace section names emitted by the app and queried by macrobenchmarks via
 * `TraceSectionMetric`.
 *
 * Section names must remain static identifiers — never include user content (messages, prompts,
 * paths, or tokens).
 */
object AppTrace {
    const val MARKDOWN_PARSE_DOCUMENT = "MarkdownParser.parseDocument"
    const val STREAMING_MARKDOWN_UPDATE = "StreamingMarkdown.update"
    const val STREAMING_MARKDOWN_OPEN_FENCE = "StreamingMarkdown.openFenceFastPath"
    const val ASYNC_MARKDOWN_BG_PARSE = "AsyncMarkdown.bgParse"
    const val CHAT_MARKDOWN_PREPARE_FRAME = "ChatMarkdownCache.prepareFrame"
    const val CHAT_FEED_BUILD_ITEMS = "ChatFeed.buildItems"
    const val MARKDOWN_INLINE_BUILD = "MarkdownInline.build"
    const val MARKDOWN_CODE_CHIPS = "Markdown.inlineCodeChips"
    const val MARKDOWN_TABLE_MEASURE = "MarkdownTable.measure"
    const val WS_DECODE_ENVELOPE = "Ws.decodeEnvelope"
    const val WS_APPLY_ENVELOPE = "Ws.applyEnvelope"
    const val WS_REDUCE_EVENT = "Ws.reduceEvent"
    const val WS_FLUSH_DELTAS = "Ws.flushDeltas"
    const val WORKSPACE_TO_CHROME_STATE = "Workspace.toChromeState"
    const val TERMINAL_CANVAS_DRAW = "TerminalCanvas.draw"
    const val TERMINAL_DECODE_FRAME = "Terminal.decodeFrame"
    const val TERMINAL_LINK_DETECT = "Terminal.linkDetect"
    const val TERMINAL_PLAIN_TEXT = "Terminal.plainText"
}

/**
 * Whether Android's `androidx.tracing.Trace` runtime is usable in the current process.
 *
 * Plain JVM unit tests run against unmocked Android framework stubs whose `Trace` methods throw
 * `RuntimeException("Method ... not mocked.")`. Checking once avoids per-call exception overhead
 * while keeping zero-cost tracing active on Android devices, emulators, and Robolectric.
 */
val isAndroidTracingAvailable: Boolean =
    try {
        Trace.isEnabled()
        true
    } catch (_: RuntimeException) {
        false
    } catch (_: LinkageError) {
        false
    }

/** Wraps [block] in an Android Perfetto / Systrace section named [label]. */
inline fun <T> appTrace(label: String, block: () -> T): T {
    if (!isAndroidTracingAvailable) return block()
    Trace.beginSection(label)
    return try {
        block()
    } finally {
        Trace.endSection()
    }
}
