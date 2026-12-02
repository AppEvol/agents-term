package com.appevol.agentsterm.macrobenchmark

import android.content.Intent
import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.ExperimentalMetricApi
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.MacrobenchmarkScope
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
private const val STREAM_COMPLETE_TIMEOUT_MS = 30_000L

@OptIn(ExperimentalMetricApi::class)
@RunWith(AndroidJUnit4::class)
class StreamingReplyMacrobenchmark {
    @get:Rule val benchmarkRule = MacrobenchmarkRule()

    @Test
    fun streamingReply() =
        benchmarkRule.measureRepeated(
            packageName = TARGET_PACKAGE_NAME,
            metrics =
                listOf(
                    FrameTimingMetric(),
                    TraceSectionMetric(
                        sectionName = "StreamingMarkdown.update",
                        mode = TraceSectionMetric.Mode.Sum,
                        label = "streamingMarkdownUpdate",
                    ),
                    TraceSectionMetric(
                        sectionName = "MarkdownParser.parseDocument",
                        mode = TraceSectionMetric.Mode.Sum,
                        label = "markdownParseDocument",
                    ),
                    TraceSectionMetric(
                        sectionName = "MarkdownInline.build",
                        mode = TraceSectionMetric.Mode.Sum,
                        label = "markdownInlineBuild",
                    ),
                    TraceSectionMetric(
                        sectionName = "Markdown.inlineCodeChips",
                        mode = TraceSectionMetric.Mode.Sum,
                        label = "markdownCodeChips",
                    ),
                    TraceSectionMetric(
                        sectionName = "MarkdownTable.measure",
                        mode = TraceSectionMetric.Mode.Sum,
                        label = "markdownTableMeasure",
                    ),
                    TraceSectionMetric(
                        sectionName = "ChatMarkdownCache.prepareFrame",
                        mode = TraceSectionMetric.Mode.Sum,
                        label = "chatMarkdownPrepareFrame",
                    ),
                    TraceSectionMetric(
                        sectionName = "ChatFeed.buildItems",
                        mode = TraceSectionMetric.Mode.Sum,
                        label = "chatFeedBuildItems",
                    ),
                    TraceSectionMetric(
                        sectionName = "Workspace.toChromeState",
                        mode = TraceSectionMetric.Mode.Sum,
                        label = "workspaceToChromeState",
                    ),
                    TraceSectionMetric(
                        sectionName = "Ws.reduceEvent",
                        mode = TraceSectionMetric.Mode.Sum,
                        label = "wsReduceEvent",
                    ),
                ),
            compilationMode = CompilationMode.None(),
            iterations = 3,
            startupMode = StartupMode.WARM,
            setupBlock = {
                launchStreamingWorkspace()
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
                "Streaming reply benchmark did not reach benchmark_stream_complete within ${STREAM_COMPLETE_TIMEOUT_MS}ms"
            }
            device.waitForIdle(FLING_SETTLE_TIMEOUT_MS)
        }

    private fun MacrobenchmarkScope.launchStreamingWorkspace() {
        pressHome()
        val intent =
            Intent(BENCHMARK_ACTIVITY_ACTION).apply {
                setPackage(TARGET_PACKAGE_NAME)
                putExtra(EXTRA_BENCHMARK_MODE, MODE_STREAMING_REPLY)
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
