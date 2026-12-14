package com.appevol.agentsterm.benchmark

import androidx.benchmark.ExperimentalBenchmarkConfigApi
import androidx.benchmark.MicrobenchmarkConfig
import androidx.benchmark.junit4.BenchmarkRule
import androidx.benchmark.junit4.measureRepeated
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.appevol.agentsterm.ui.markdown.MarkdownParser
import com.appevol.agentsterm.ui.markdown.StreamingMarkdownState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalBenchmarkConfigApi::class)
@RunWith(AndroidJUnit4::class)
class MarkdownMicrobenchmark {

    @get:Rule
    val benchmarkRule = BenchmarkRule(config = MicrobenchmarkConfig(traceAppTagEnabled = true))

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

    /**
     * Isolates the `isStreaming = true -> false` turn-completion transition so regressions or fixes
     * in `StreamingMarkdownState.updateStatic()` (full re-parse & frozen block churn, #324) are
     * measured directly without being amortized into the streaming chunks.
     */
    @Test
    fun streamMarkdownFinalizeStatic() {
        val chunks = STREAMING_CHUNKS
        val finalDoc = chunks.last()
        benchmarkRule.measureRepeated {
            val state = runWithMeasurementDisabled {
                StreamingMarkdownState().apply {
                    for (prefix in chunks) {
                        update(prefix, isStreaming = true)
                    }
                }
            }
            state.update(finalDoc, isStreaming = false)
        }
    }

    /**
     * Measures `isStreaming = true -> false` when a trailing delta arrives on the final update,
     * verifying tail-only parsing while reusing frozen prefix blocks (#324).
     */
    @Test
    fun streamMarkdownFinalizeStaticWithTrailingDelta() {
        val streamingPrefixes = STREAMING_CHUNKS.dropLast(1)
        val finalDoc = STREAMING_CHUNKS.last()
        benchmarkRule.measureRepeated {
            val state = runWithMeasurementDisabled {
                StreamingMarkdownState().apply {
                    for (prefix in streamingPrefixes) {
                        update(prefix, isStreaming = true)
                    }
                }
            }
            state.update(finalDoc, isStreaming = false)
        }
    }

    /**
     * Captures the non-fence streaming tail re-parse cost of a growing 24-row GFM table with inline
     * code spans (#323 / #326).
     */
    @Test
    fun streamMarkdownGrowingTableTail() {
        val prefixes = GROWING_TABLE_PREFIXES
        benchmarkRule.measureRepeated {
            val state = StreamingMarkdownState()
            for (prefix in prefixes) {
                state.update(prefix, isStreaming = true)
            }
        }
    }

    /**
     * Tracks full-document parsing performance for replies containing display math AST constructs
     * (fractions, boxed aligned equations, matrices, integrals, and inline math).
     */
    @Test
    fun parseMathHeavyReply() {
        benchmarkRule.measureRepeated {
            MarkdownParser.parse(MATH_HEAVY_REPLY)
        }
    }

    /** Tracks incremental streaming updates while a math-heavy reply streams in. */
    @Test
    fun streamMathHeavyReply() {
        val chunks = MATH_STREAMING_CHUNKS
        benchmarkRule.measureRepeated {
            val state = StreamingMarkdownState()
            for (prefix in chunks) {
                state.update(prefix, isStreaming = true)
            }
            state.update(chunks.last(), isStreaming = false)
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
            appendLine(
                "> Quote block summarizing **hot-path** behavior with `inlineCode()` and https://example.com/trace",
            )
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

        val GROWING_TABLE_PREFIXES: List<String> = buildList {
            val sb = StringBuilder()
            sb.appendLine("## Perf Breakdown")
            sb.appendLine()
            sb.appendLine("| Stage | File | P50 | P95 | Status |")
            sb.appendLine("| :--- | :--- | ---: | ---: | :---: |")
            add(sb.toString())
            for (row in 1..24) {
                sb.appendLine(
                    "| Pass $row | `ui/markdown/Stage$row.kt` | ${row * 3}.2 ms | ${row * 5}.7 ms | `ok` |",
                )
                add(sb.toString())
            }
        }

        val MATH_HEAVY_REPLY: String = buildString {
            appendLine("## Physics & Optimization Summary")
            appendLine()
            appendLine(
                "Inline expressions like \$\\alpha^2 + \\beta_{10}\$ on \$\\mathbb{R}^n\$ stay fast.",
            )
            appendLine()
            appendLine("\\[")
            appendLine("\\boxed{")
            appendLine("\\begin{aligned}")
            appendLine("i\\hbar \\frac{\\partial \\psi}{\\partial t} &= \\hat{H}\\psi \\\\")
            appendLine("\\nabla \\cdot \\vec{E} &= \\frac{\\rho}{\\varepsilon_0} \\\\")
            appendLine("E &= mc^2")
            appendLine("\\end{aligned}")
            appendLine("}")
            appendLine("\\]")
            appendLine()
            appendLine("\$\$")
            appendLine(
                "x = \\frac{-b \\pm \\sqrt{b^2 - 4ac}}{2a}, \\qquad \\sum_{n=1}^{\\infty} \\frac{1}{n^2} = \\frac{\\pi^2}{6}",
            )
            appendLine("\$\$")
            appendLine()
            appendLine("\\[")
            appendLine(
                "R(\\theta) = \\begin{pmatrix} \\cos\\theta & -\\sin\\theta \\\\ \\sin\\theta & \\cos\\theta \\end{pmatrix}",
            )
            appendLine("\\]")
            appendLine()
            appendLine("\$\$")
            appendLine(
                "\\underbrace{a^2 + b^2}_{\\text{legs}} = \\underbrace{c^2}_{\\text{hypotenuse}}",
            )
            appendLine("\$\$")
        }

        val MATH_STREAMING_CHUNKS: List<String> = buildList {
            val step = 48
            var end = step
            while (end < MATH_HEAVY_REPLY.length) {
                add(MATH_HEAVY_REPLY.substring(0, end))
                end += step
            }
            add(MATH_HEAVY_REPLY)
        }
    }
}
