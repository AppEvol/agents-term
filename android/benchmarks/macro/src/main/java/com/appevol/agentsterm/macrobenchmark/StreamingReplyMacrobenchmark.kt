package com.appevol.agentsterm.macrobenchmark

import android.content.Intent
import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.ExperimentalMetricApi
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.benchmark.macro.Metric
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.TraceSectionMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val EXTRA_BENCHMARK_MODE = "mode"
private const val MODE_STREAMING_REPLY = "streaming_reply"
private const val MODE_STREAMING_HEAVY = "streaming_reply_heavy"
private const val MODE_STREAMING_STATUS_CHURN = "streaming_status_churn"
private const val STREAM_COMPLETE_TIMEOUT_MS = 30_000L

@OptIn(ExperimentalMetricApi::class)
@RunWith(AndroidJUnit4::class)
class StreamingReplyMacrobenchmark {
    @get:Rule val benchmarkRule = MacrobenchmarkRule()

    @Test
    fun streamingReply() =
        runStreamingReplyBenchmark(
            mode = MODE_STREAMING_REPLY,
            includeFlushDeltas = false,
        )

    @Test
    fun streamingReplyHeavyWorkspace() =
        runStreamingReplyBenchmark(
            mode = MODE_STREAMING_HEAVY,
            includeFlushDeltas = true,
        )

    @Test
    fun streamingStatusChurnMultiTab() =
        runStreamingReplyBenchmark(
            mode = MODE_STREAMING_STATUS_CHURN,
            includeFlushDeltas = true,
        )

    private fun runStreamingReplyBenchmark(mode: String, includeFlushDeltas: Boolean) =
        benchmarkRule.measureRepeated(
            packageName = TARGET_PACKAGE_NAME,
            metrics = streamingMetrics(includeFlushDeltas = includeFlushDeltas),
            compilationMode = CompilationMode.None(),
            iterations = macrobenchmarkIterations(),
            startupMode = StartupMode.WARM,
            setupBlock = {
                launchStreamingWorkspace(mode = mode)
            },
        ) {
            val startButton =
                checkNotNull(
                    device.wait(
                        Until.findObject(By.res("benchmark_stream_start")),
                        UI_WAIT_TIMEOUT_MS,
                    ),
                ) {
                    "benchmark_stream_start did not appear within ${UI_WAIT_TIMEOUT_MS}ms"
                }
            startButton.click()

            val completed =
                device.wait(
                    Until.hasObject(By.res("benchmark_stream_complete")),
                    STREAM_COMPLETE_TIMEOUT_MS,
                )
            check(completed) {
                "Streaming reply benchmark ($mode) did not reach benchmark_stream_complete within ${STREAM_COMPLETE_TIMEOUT_MS}ms"
            }
            device.waitForIdle(FLING_SETTLE_TIMEOUT_MS)
        }

    private fun streamingMetrics(includeFlushDeltas: Boolean): List<Metric> = buildList {
        add(FrameTimingMetric())
        add(
            TraceSectionMetric(
                sectionName = "Recomposer:recompose",
                mode = TraceSectionMetric.Mode.Sum,
                label = "recomposerRecompose",
            ),
        )
        add(
            TraceSectionMetric(
                sectionName = "Compose:recompose",
                mode = TraceSectionMetric.Mode.Sum,
                label = "composeRecompose",
            ),
        )
        add(
            TraceSectionMetric(
                sectionName = "StreamingMarkdown.update",
                mode = TraceSectionMetric.Mode.Sum,
                label = "streamingMarkdownUpdate",
            ),
        )
        add(
            TraceSectionMetric(
                sectionName = "MarkdownParser.parseDocument",
                mode = TraceSectionMetric.Mode.Sum,
                label = "markdownParseDocument",
            ),
        )
        add(
            TraceSectionMetric(
                sectionName = "MarkdownInline.build",
                mode = TraceSectionMetric.Mode.Sum,
                label = "markdownInlineBuild",
            ),
        )
        add(
            TraceSectionMetric(
                sectionName = "Markdown.inlineCodeChips",
                mode = TraceSectionMetric.Mode.Sum,
                label = "markdownCodeChips",
            ),
        )
        add(
            TraceSectionMetric(
                sectionName = "MarkdownTable.measure",
                mode = TraceSectionMetric.Mode.Sum,
                label = "markdownTableMeasure",
            ),
        )
        add(
            TraceSectionMetric(
                sectionName = "ChatMarkdownCache.prepareFrame",
                mode = TraceSectionMetric.Mode.Sum,
                label = "chatMarkdownPrepareFrame",
            ),
        )
        add(
            TraceSectionMetric(
                sectionName = "ChatFeed.buildItems",
                mode = TraceSectionMetric.Mode.Sum,
                label = "chatFeedBuildItems",
            ),
        )
        add(
            TraceSectionMetric(
                sectionName = "Workspace.toChromeState",
                mode = TraceSectionMetric.Mode.Sum,
                label = "workspaceToChromeState",
            ),
        )
        add(
            TraceSectionMetric(
                sectionName = "Ws.reduceEvent",
                mode = TraceSectionMetric.Mode.Sum,
                label = "wsReduceEvent",
            ),
        )
        if (includeFlushDeltas) {
            add(
                TraceSectionMetric(
                    sectionName = "Ws.flushDeltas",
                    mode = TraceSectionMetric.Mode.Sum,
                    label = "wsFlushDeltas",
                ),
            )
        }
    }

    private fun MacrobenchmarkScope.launchStreamingWorkspace(mode: String) {
        pressHome()
        val intent =
            Intent(BENCHMARK_ACTIVITY_ACTION).apply {
                setPackage(TARGET_PACKAGE_NAME)
                putExtra(EXTRA_BENCHMARK_MODE, mode)
            }
        startActivityAndWait(intent)
        val listReady =
            device.wait(Until.hasObject(By.res("chat_message_list")), UI_WAIT_TIMEOUT_MS)
        check(listReady) {
            "Seeded chat_message_list did not appear within ${UI_WAIT_TIMEOUT_MS}ms"
        }
        val startReady =
            device.wait(Until.hasObject(By.res("benchmark_stream_start")), UI_WAIT_TIMEOUT_MS)
        check(startReady) { "benchmark_stream_start did not appear within ${UI_WAIT_TIMEOUT_MS}ms" }
        device.waitForIdle(FLING_SETTLE_TIMEOUT_MS)
    }
}
