package com.appevol.agentsterm.macrobenchmark

import android.content.Intent
import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val EXTRA_BENCHMARK_MODE = "mode"
private const val MODE_STREAMING_REPLY = "streaming_reply"
private const val STREAM_COMPLETE_TIMEOUT_MS = 30_000L
private const val GESTURE_MARGIN_DIVISOR = 5

/**
 * Generates an ART Baseline Profile covering cold startup, heavy Markdown chat scrolling, tab
 * switching, and live streaming replies.
 *
 * The generated `*-baseline-prof.txt` is written to
 * `macrobenchmark/build/outputs/connected_android_test_additional_output/` and copied into the
 * `macrobenchmark-results/baseline-profile/` CI artifact so it can be checked into
 * `app/src/main/baseline-prof.txt`.
 */
@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {
    @get:Rule val baselineProfileRule = BaselineProfileRule()

    @Test
    fun generateBaselineProfile() {
        baselineProfileRule.collect(
            packageName = TARGET_PACKAGE_NAME,
            maxIterations = 3,
            stableIterations = 1,
            includeInStartupProfile = false,
        ) {
            // 1. Cold startup path.
            pressHome()
            startActivityAndWait()

            // 2. Heavy chat scroll & tab switching path.
            pressHome()
            startActivityAndWait(
                Intent(BENCHMARK_ACTIVITY_ACTION).apply { setPackage(TARGET_PACKAGE_NAME) },
            )
            val list =
                checkNotNull(
                    device.wait(Until.findObject(By.res("chat_message_list")), UI_WAIT_TIMEOUT_MS),
                ) {
                    "Seeded chat_message_list did not appear within ${UI_WAIT_TIMEOUT_MS}ms"
                }
            list.setGestureMargin(device.displayWidth / GESTURE_MARGIN_DIVISOR)
            repeat(2) {
                list.fling(Direction.UP)
                device.waitForIdle(FLING_SETTLE_TIMEOUT_MS)
            }
            device.findObject(By.res("tool_run_header"))?.let { header ->
                header.click()
                device.waitForIdle(FLING_SETTLE_TIMEOUT_MS)
            }
            for (tabId in listOf("bench-tab-2", "bench-tab-pty", "bench-tab-1")) {
                device
                    .wait(Until.findObject(By.res("quick_tab_$tabId")), UI_WAIT_TIMEOUT_MS)
                    ?.let { tab ->
                        tab.click()
                        device.waitForIdle(FLING_SETTLE_TIMEOUT_MS)
                    }
            }

            // 3. Streaming reply path.
            pressHome()
            startActivityAndWait(
                Intent(BENCHMARK_ACTIVITY_ACTION).apply {
                    setPackage(TARGET_PACKAGE_NAME)
                    putExtra(EXTRA_BENCHMARK_MODE, MODE_STREAMING_REPLY)
                },
            )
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
            check(
                device.wait(
                    Until.hasObject(By.res("benchmark_stream_complete")),
                    STREAM_COMPLETE_TIMEOUT_MS,
                ),
            ) {
                "Streaming reply did not complete within ${STREAM_COMPLETE_TIMEOUT_MS}ms"
            }
            device.waitForIdle(FLING_SETTLE_TIMEOUT_MS)
        }
    }
}
