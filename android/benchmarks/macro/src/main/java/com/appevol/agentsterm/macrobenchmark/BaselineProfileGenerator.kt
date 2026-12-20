package com.appevol.agentsterm.macrobenchmark

import android.content.Intent
import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val EXTRA_BENCHMARK_MODE = "mode"
private const val MODE_STREAMING_REPLY = "streaming_reply"
private const val STREAM_COMPLETE_TIMEOUT_MS = 30_000L
private const val GESTURE_MARGIN_DIVISOR = 5
private const val BASELINE_PROFILE_MAX_ITERATIONS = 2
private const val BASELINE_PROFILE_STABLE_ITERATIONS = 1
private const val BENCHMARK_HARNESS_DESCRIPTOR_PREFIX = "Lcom/appevol/agentsterm/benchmark/"

private fun excludeBenchmarkHarnessRules(rule: String): Boolean =
    !rule.contains(BENCHMARK_HARNESS_DESCRIPTOR_PREFIX)

/**
 * Generates unobfuscated ART Baseline & Startup Profiles against the unminified
 * `:app:benchmarkProfile` variant, covering cold startup, heavy Markdown chat scrolling, tab
 * switching (including PTY), New Tab sheet creation, and live streaming replies.
 *
 * Each flow is a separate `@Test` method so CI can fan out profile generation across parallel
 * emulator shards, merge and validate the unobfuscated `baseline-prof.txt` and `startup-prof.txt`
 * outputs (with benchmark-only harness classes excluded), and feed the artifact into official
 * `:app:release` builds and cached `:app:benchmark` macrobenchmark builds.
 */
@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {
    @get:Rule val baselineProfileRule = BaselineProfileRule()

    @Test
    fun generateStartupProfile() {
        collectProfile(includeInStartupProfile = true) {
            pressHome()
            startActivityAndWait()
        }
    }

    @Test
    fun generateChatScrollAndTabSwitchBaselineProfile() {
        collectProfile(includeInStartupProfile = false) {
            launchBenchmarkMode()
            val list = requireChatMessageList()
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
                findQuickTab(tabId, UI_WAIT_TIMEOUT_MS)?.let { tab ->
                    tab.click()
                    device.waitForIdle(FLING_SETTLE_TIMEOUT_MS)
                }
            }
        }
    }

    @Test
    fun generateNewTabSheetBaselineProfile() {
        collectProfile(includeInStartupProfile = false) {
            launchBenchmarkMode()
            requireChatMessageList()
            openNewTabSheetAndCreateTabStep()
        }
    }

    @Test
    fun generateStreamingReplyBaselineProfile() {
        collectProfile(includeInStartupProfile = false) {
            launchBenchmarkMode(mode = MODE_STREAMING_REPLY)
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

    private fun collectProfile(
        includeInStartupProfile: Boolean,
        profileBlock: MacrobenchmarkScope.() -> Unit,
    ) {
        baselineProfileRule.collect(
            packageName = TARGET_PACKAGE_NAME,
            maxIterations = BASELINE_PROFILE_MAX_ITERATIONS,
            stableIterations = BASELINE_PROFILE_STABLE_ITERATIONS,
            includeInStartupProfile = includeInStartupProfile,
            filterPredicate = ::excludeBenchmarkHarnessRules,
            profileBlock = profileBlock,
        )
    }

    private fun MacrobenchmarkScope.launchBenchmarkMode(mode: String? = null) {
        pressHome()
        startActivityAndWait(
            Intent(BENCHMARK_ACTIVITY_ACTION).apply {
                setPackage(TARGET_PACKAGE_NAME)
                if (mode != null) {
                    putExtra(EXTRA_BENCHMARK_MODE, mode)
                }
            },
        )
    }

    private fun MacrobenchmarkScope.requireChatMessageList(): UiObject2 =
        checkNotNull(
            device.wait(Until.findObject(By.res("chat_message_list")), UI_WAIT_TIMEOUT_MS),
        ) {
            "Seeded chat_message_list did not appear within ${UI_WAIT_TIMEOUT_MS}ms"
        }
}
