package com.appevol.agentsterm.benchmark

import androidx.benchmark.junit4.BenchmarkRule
import androidx.benchmark.junit4.measureRepeated
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.appevol.agentsterm.markdown.ChatMarkdownDocument
import com.appevol.agentsterm.ui.markdown.MarkdownParser
import com.appevol.agentsterm.ui.markdown.StreamingMarkdownState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MarkdownMicrobenchmark {

    @get:Rule
    val benchmarkRule = BenchmarkRule()

    @Test
    fun parseRichChatReply() {
        benchmarkRule.measureRepeated {
            MarkdownParser.parse(RICH_CHAT_REPLY)
        }
    }

    @Test
    fun streamMarkdownIncrementalTail() {
        val chunks = STREAMING_CHUNKS
        benchmarkRule.measureRepeated {
            val state = StreamingMarkdownState()
            for (prefix in chunks) {
                state.update(prefix, isStreaming = true)
            }
            state.update(chunks.last(), isStreaming = false)
        }
    }

    @Test
    fun streamMarkdownOpenFenceFastPath() {
        val prefixes = OPEN_FENCE_PREFIXES
        benchmarkRule.measureRepeated {
            val state = StreamingMarkdownState()
            for (prefix in prefixes) {
                state.update(prefix, isStreaming = true)
            }
        }
    }

    @Test
    fun upstreamParseRichChatReply() {
        benchmarkRule.measureRepeated { ChatMarkdownDocument().update(RICH_CHAT_REPLY, false) }
    }

    @Test
    fun upstreamStreamIncrementalTail() {
        benchmarkRule.measureRepeated {
            val document = ChatMarkdownDocument()
            STREAMING_CHUNKS.forEach { document.update(it, true) }
            document.update(STREAMING_CHUNKS.last(), false)
        }
    }

    @Test
    fun upstreamStreamOpenFence() {
        benchmarkRule.measureRepeated {
            val document = ChatMarkdownDocument()
            OPEN_FENCE_PREFIXES.forEach { document.update(it, true) }
        }
    }

    private companion object {
        val RICH_CHAT_REPLY: String = buildString {
            appendLine("## Architecture Summary")
            appendLine()
            appendLine(
                "Updated the streaming parser in `StreamingMarkdownState.kt` to freeze finalized " +
                    "blocks and keep **inline** *styles*, ~~old paths~~, and " +
                    "[documentation links](https://developer.android.com/topic/performance/benchmarking/microbenchmark-overview) " +
                    "consistent across frames.",
            )
            appendLine()
            appendLine("• Freeze finalized top-level blocks using parser source spans")
            appendLine("• Fast-path open fenced code blocks without re-parsing the prefix")
            appendLine("- [x] Keep full-document parity when streaming finishes")
            appendLine("- [ ] Track benchmark regressions in CI")
            appendLine()
            appendLine("| Metric | Before | After | Notes |")
            appendLine("| :--- | ---: | ---: | :---: |")
            for (row in 1..12) {
                appendLine("| Step $row | ${row * 14} ms | ${row * 3} ms | `ok` |")
            }
            appendLine()
            appendLine("> Quote block summarizing **hot-path** behavior with `inlineCode()` and https://example.com/trace")
            appendLine()
            appendLine("```kotlin")
            for (line in 1..40) {
                appendLine("fun processChunk$line(input: String): Int = input.length + $line")
            }
            appendLine("```")
        }

        val STREAMING_CHUNKS: List<String> = buildList {
            val step = 64
            var end = step
            while (end < RICH_CHAT_REPLY.length) {
                add(RICH_CHAT_REPLY.substring(0, end))
                end += step
            }
            add(RICH_CHAT_REPLY)
        }

        val OPEN_FENCE_PREFIXES: List<String> = buildList {
            val sb = StringBuilder()
            sb.appendLine("## Generated Patch")
            sb.appendLine()
            sb.appendLine("```kotlin")
            add(sb.toString())
            for (line in 1..60) {
                sb.appendLine("val value$line = computeMetric($line, \"segment-$line\")")
                add(sb.toString())
            }
        }
    }
}
