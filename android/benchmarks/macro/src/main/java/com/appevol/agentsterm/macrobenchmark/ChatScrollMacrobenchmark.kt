package com.appevol.agentsterm.macrobenchmark

import android.content.Intent
import androidx.benchmark.macro.BaselineProfileMode
import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.ExperimentalMetricApi
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.TraceSectionMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

internal const val TARGET_PACKAGE_NAME = "com.appevol.agentsterm"
internal const val BENCHMARK_ACTIVITY_ACTION = "com.appevol.agentsterm.BENCHMARK"
internal const val UI_WAIT_TIMEOUT_MS = 15_000L
internal const val FLING_SETTLE_TIMEOUT_MS = 1_500L
private const val GESTURE_MARGIN_DIVISOR = 5
// 40 steps (~200ms) spans multiple frames even on slow CI emulators (~80-100ms/frame), avoiding
// single-frame batched swipes that horizontalScroll drops or misclassifies as tab taps.
private const val QUICK_TAB_SWIPE_STEPS = 40
private const val QUICK_TAB_MAX_SWIPES_PER_DIR = 4
private const val QUICK_TAB_INSET_PX = 8
private const val QUICK_TAB_SETTLE_WAIT_MS = 300L

internal fun MacrobenchmarkScope.findQuickTab(
    tabId: String,
    timeoutMs: Long = UI_WAIT_TIMEOUT_MS,
): UiObject2? {
    val tabSelector = By.res("quick_tab_$tabId")
    val strip = device.wait(Until.findObject(By.res("quick_tab_strip")), timeoutMs) ?: return null
    val stripBounds = strip.visibleBounds
    val notesBounds = device.findObject(By.res("quick_tab_notes"))?.visibleBounds
    val newBtnBounds = device.findObject(By.res("quick_tab_new_button"))?.visibleBounds
    val minClickableX = (notesBounds?.right ?: stripBounds.left) + QUICK_TAB_INSET_PX
    val maxClickableX = (newBtnBounds?.left ?: stripBounds.right) - QUICK_TAB_INSET_PX

    fun findVisibleInStrip(waitMs: Long = 0L): UiObject2? {
        val candidate =
            if (waitMs > 0L) {
                device.wait(Until.findObject(tabSelector), waitMs)
            } else {
                device.findObject(tabSelector)
            } ?: return null
        val b = candidate.visibleBounds
        return candidate.takeIf { b.width() > 0 && b.centerX() in minClickableX..maxClickableX }
    }

    findVisibleInStrip()?.let {
        return it
    }

    // Use the Notes / New Tab pill vertical center rather than stripBounds.centerY() because
    // quick_tab_strip includes navigationBarsPadding() at the bottom of the screen.
    val swipeY =
        (notesBounds?.centerY() ?: newBtnBounds?.centerY() ?: stripBounds.centerY()).coerceIn(
            stripBounds.top + QUICK_TAB_INSET_PX,
            (stripBounds.bottom - QUICK_TAB_INSET_PX).coerceAtLeast(stripBounds.top),
        )
    val spanX = (maxClickableX - minClickableX).coerceAtLeast(0)
    val swipeMarginX = (spanX / 10).coerceAtLeast(QUICK_TAB_INSET_PX)
    val swipeLeftX = (minClickableX + swipeMarginX).coerceAtMost(maxClickableX)
    val swipeRightX = (maxClickableX - swipeMarginX).coerceAtLeast(minClickableX)
    if (swipeRightX <= swipeLeftX) {
        return device.wait(Until.findObject(tabSelector), timeoutMs)
    }

    repeat(QUICK_TAB_MAX_SWIPES_PER_DIR) {
        device.swipe(swipeRightX, swipeY, swipeLeftX, swipeY, QUICK_TAB_SWIPE_STEPS)
        device.waitForIdle(FLING_SETTLE_TIMEOUT_MS)
        findVisibleInStrip(QUICK_TAB_SETTLE_WAIT_MS)?.let {
            return it
        }
    }
    repeat(QUICK_TAB_MAX_SWIPES_PER_DIR * 2) {
        device.swipe(swipeLeftX, swipeY, swipeRightX, swipeY, QUICK_TAB_SWIPE_STEPS)
        device.waitForIdle(FLING_SETTLE_TIMEOUT_MS)
        findVisibleInStrip(QUICK_TAB_SETTLE_WAIT_MS)?.let {
            return it
        }
    }
    return findVisibleInStrip(QUICK_TAB_SETTLE_WAIT_MS)
}

@OptIn(ExperimentalMetricApi::class)
@RunWith(AndroidJUnit4::class)
class ChatScrollMacrobenchmark {
    @get:Rule val benchmarkRule = MacrobenchmarkRule()

    @Test fun heavyChatScroll() = runHeavyChatScroll(CompilationMode.None())

    @Test
    fun heavyChatScrollWithBaselineProfile() =
        runHeavyChatScroll(
            CompilationMode.Partial(
                baselineProfileMode = BaselineProfileMode.Require,
            ),
        )

    private fun runHeavyChatScroll(compilationMode: CompilationMode) =
        benchmarkRule.measureRepeated(
            packageName = TARGET_PACKAGE_NAME,
            metrics =
                listOf(
                    FrameTimingMetric(),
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
                ),
            compilationMode = compilationMode,
            iterations = macrobenchmarkIterations(),
            startupMode = StartupMode.WARM,
            setupBlock = {
                launchSeededWorkspace()
            },
        ) {
            val smoke = isBenchmarkSmokeMode()
            val list = requireChatList()
            // Chat opens pinned at the bottom: fling UP toward earlier messages through dense
            // inline code chips, long bullet lists, tables, code blocks, and collapsed tool runs.
            repeat(if (smoke) 1 else 2) {
                list.fling(Direction.UP)
                device.waitForIdle(FLING_SETTLE_TIMEOUT_MS)
            }
            // Expand a visible tool call run card (if present) so expanded tool rows are exercised
            // too.
            device.findObject(By.res("tool_run_header"))?.let { header ->
                header.click()
                device.waitForIdle(FLING_SETTLE_TIMEOUT_MS)
            }
            if (!smoke) {
                list.fling(Direction.UP)
                device.waitForIdle(FLING_SETTLE_TIMEOUT_MS)
            }
            // Fling back DOWN toward the latest turn.
            repeat(if (smoke) 1 else 2) {
                list.fling(Direction.DOWN)
                device.waitForIdle(FLING_SETTLE_TIMEOUT_MS)
            }
        }

    @Test
    fun tabSwitchingAndScroll() =
        benchmarkRule.measureRepeated(
            packageName = TARGET_PACKAGE_NAME,
            metrics =
                listOf(
                    FrameTimingMetric(),
                    TraceSectionMetric(
                        sectionName = "ChatMarkdownCache.prepareFrame",
                        mode = TraceSectionMetric.Mode.Sum,
                        label = "chatMarkdownPrepareFrame",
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
                        sectionName = "ChatFeed.buildItems",
                        mode = TraceSectionMetric.Mode.Sum,
                        label = "chatFeedBuildItems",
                    ),
                ),
            compilationMode = CompilationMode.None(),
            iterations = macrobenchmarkIterations(),
            startupMode = StartupMode.WARM,
            setupBlock = {
                launchSeededWorkspace()
            },
        ) {
            // Switch across chat tabs AND through the interactive PTY tab (`bench-tab-pty`) back
            // to chat so Chat -> PTY -> Chat InlineTextCache invalidation (#324) is captured.
            val tabSequence =
                if (isBenchmarkSmokeMode()) {
                    listOf("bench-tab-2", "bench-tab-pty", "bench-tab-1")
                } else {
                    listOf(
                        "bench-tab-2",
                        "bench-tab-pty",
                        "bench-tab-1",
                        "bench-tab-3",
                        "bench-tab-1",
                    )
                }
            for (tabId in tabSequence) {
                val tabButton =
                    checkNotNull(findQuickTab(tabId, UI_WAIT_TIMEOUT_MS)) {
                        val stripB = device.findObject(By.res("quick_tab_strip"))?.visibleBounds
                        val notesB = device.findObject(By.res("quick_tab_notes"))?.visibleBounds
                        val newBtnB =
                            device.findObject(By.res("quick_tab_new_button"))?.visibleBounds
                        val candB = device.findObject(By.res("quick_tab_$tabId"))?.visibleBounds
                        "Quick tab '$tabId' did not appear within ${UI_WAIT_TIMEOUT_MS}ms " +
                            "(strip=$stripB, notes=$notesB, newBtn=$newBtnB, cand=$candB)"
                    }
                tabButton.click()
                device.waitForIdle(FLING_SETTLE_TIMEOUT_MS)

                if (tabId == "bench-tab-pty") {
                    val ptyReady =
                        device.wait(
                            Until.hasObject(By.res("pty_terminal_canvas")),
                            UI_WAIT_TIMEOUT_MS,
                        )
                    check(ptyReady) {
                        "pty_terminal_canvas did not appear after switching to $tabId"
                    }
                    continue
                }

                val list = requireChatList()
                list.fling(Direction.UP)
                device.waitForIdle(FLING_SETTLE_TIMEOUT_MS)
                list.fling(Direction.DOWN)
                device.waitForIdle(FLING_SETTLE_TIMEOUT_MS)
            }
        }

    private fun MacrobenchmarkScope.launchSeededWorkspace() {
        pressHome()
        val intent =
            Intent(BENCHMARK_ACTIVITY_ACTION).apply {
                setPackage(TARGET_PACKAGE_NAME)
            }
        startActivityAndWait(intent)
        val ready = device.wait(Until.hasObject(By.res("chat_message_list")), UI_WAIT_TIMEOUT_MS)
        check(ready) { "Seeded chat_message_list did not appear within ${UI_WAIT_TIMEOUT_MS}ms" }
        device.waitForIdle(FLING_SETTLE_TIMEOUT_MS)
    }

    private fun MacrobenchmarkScope.requireChatList(): UiObject2 {
        val list =
            checkNotNull(
                device.wait(Until.findObject(By.res("chat_message_list")), UI_WAIT_TIMEOUT_MS),
            ) {
                "chat_message_list not found"
            }
        list.setGestureMargin(device.displayWidth / GESTURE_MARGIN_DIVISOR)
        return list
    }
}
