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
private const val MODE_PTY_TERMINAL = "pty_terminal"
private const val PTY_COMPLETE_TIMEOUT_MS = 30_000L

@OptIn(ExperimentalMetricApi::class)
@RunWith(AndroidJUnit4::class)
class PtyTerminalMacrobenchmark {
    @get:Rule val benchmarkRule = MacrobenchmarkRule()

    @Test
    fun ptyHighThroughputOutput() =
        benchmarkRule.measureRepeated(
            packageName = TARGET_PACKAGE_NAME,
            metrics =
                listOf(
                    FrameTimingMetric(),
                    TraceSectionMetric(
                        sectionName = "Recomposer:recompose",
                        mode = TraceSectionMetric.Mode.Sum,
                        label = "recomposerRecompose",
                    ),
                    TraceSectionMetric(
                        sectionName = "Compose:recompose",
                        mode = TraceSectionMetric.Mode.Sum,
                        label = "composeRecompose",
                    ),
                    TraceSectionMetric(
                        sectionName = "TerminalCanvas.draw",
                        mode = TraceSectionMetric.Mode.Sum,
                        label = "terminalCanvasDraw",
                    ),
                    TraceSectionMetric(
                        sectionName = "Terminal.decodeFrame",
                        mode = TraceSectionMetric.Mode.Sum,
                        label = "terminalDecodeFrame",
                    ),
                    TraceSectionMetric(
                        sectionName = "Terminal.linkDetect",
                        mode = TraceSectionMetric.Mode.Sum,
                        label = "terminalLinkDetect",
                    ),
                    TraceSectionMetric(
                        sectionName = "Terminal.plainText",
                        mode = TraceSectionMetric.Mode.Sum,
                        label = "terminalPlainText",
                    ),
                ),
            compilationMode = CompilationMode.None(),
            iterations = macrobenchmarkIterations(),
            startupMode = StartupMode.WARM,
            setupBlock = {
                launchPtyWorkspace()
            },
        ) {
            val startButton =
                checkNotNull(
                    device.wait(
                        Until.findObject(By.res("benchmark_pty_start")),
                        UI_WAIT_TIMEOUT_MS,
                    ),
                ) {
                    "benchmark_pty_start did not appear within ${UI_WAIT_TIMEOUT_MS}ms"
                }
            startButton.click()

            val completed =
                device.wait(
                    Until.hasObject(By.res("benchmark_pty_complete")),
                    PTY_COMPLETE_TIMEOUT_MS,
                )
            check(completed) {
                "PTY benchmark did not reach benchmark_pty_complete within ${PTY_COMPLETE_TIMEOUT_MS}ms"
            }
            device.waitForIdle(FLING_SETTLE_TIMEOUT_MS)
        }

    private fun MacrobenchmarkScope.launchPtyWorkspace() {
        pressHome()
        val intent =
            Intent(BENCHMARK_ACTIVITY_ACTION).apply {
                setPackage(TARGET_PACKAGE_NAME)
                putExtra(EXTRA_BENCHMARK_MODE, MODE_PTY_TERMINAL)
            }
        startActivityAndWait(intent)
        val canvasReady =
            device.wait(Until.hasObject(By.res("pty_terminal_canvas")), UI_WAIT_TIMEOUT_MS)
        check(canvasReady) {
            "Seeded pty_terminal_canvas did not appear within ${UI_WAIT_TIMEOUT_MS}ms"
        }
        val startReady =
            device.wait(Until.hasObject(By.res("benchmark_pty_start")), UI_WAIT_TIMEOUT_MS)
        check(startReady) { "benchmark_pty_start did not appear within ${UI_WAIT_TIMEOUT_MS}ms" }
        device.waitForIdle(FLING_SETTLE_TIMEOUT_MS)
    }
}
