package com.appevol.agentsterm.macrobenchmark

import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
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
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

internal const val TARGET_PACKAGE_NAME = "com.appevol.agentsterm"
internal const val BENCHMARK_ACTIVITY_ACTION = "com.appevol.agentsterm.BENCHMARK"
internal const val UI_WAIT_TIMEOUT_MS = 15_000L
internal const val FLING_SETTLE_TIMEOUT_MS = 1_500L
private const val UI_STALE_RETRY_INTERVAL_MS = 50L
private const val UI_STALE_MAX_RETRIES = 3
private const val GESTURE_MARGIN_DIVISOR = 5
// 40 steps (~200ms) spans multiple frames even on slow CI emulators (~80-100ms/frame), avoiding
// single-frame batched swipes that horizontalScroll drops or misclassifies as tab taps.
private const val QUICK_TAB_SWIPE_STEPS = 40
private const val QUICK_TAB_MAX_SWIPES_PER_DIR = 4
private const val QUICK_TAB_INSET_PX = 8
private const val QUICK_TAB_SETTLE_WAIT_MS = 300L

internal fun MacrobenchmarkScope.safeVisibleBounds(selector: BySelector): Rect? =
    try {
        device.findObject(selector)?.visibleBounds
    } catch (_: StaleObjectException) {
        null
    }

private fun MacrobenchmarkScope.waitForVisibleBounds(
    selector: BySelector,
    timeoutMs: Long,
): Rect? {
    val deadline = SystemClock.uptimeMillis() + timeoutMs
    while (true) {
        val remainingMs = deadline - SystemClock.uptimeMillis()
        if (remainingMs <= 0L) {
            return null
        }
        val node = device.wait(Until.findObject(selector), remainingMs) ?: return null
        try {
            return node.visibleBounds
        } catch (_: StaleObjectException) {
            val sleepMs =
                (deadline - SystemClock.uptimeMillis()).coerceIn(0L, UI_STALE_RETRY_INTERVAL_MS)
            if (sleepMs > 0L) {
                SystemClock.sleep(sleepMs)
            }
        }
    }
}

internal fun MacrobenchmarkScope.clickObjectWhenReady(
    selector: BySelector,
    timeoutMs: Long = UI_WAIT_TIMEOUT_MS,
    missingMessage: () -> String,
) {
    val deadline = SystemClock.uptimeMillis() + timeoutMs
    while (true) {
        val remainingMs = deadline - SystemClock.uptimeMillis()
        if (remainingMs <= 0L) {
            error(missingMessage())
        }
        val target = device.wait(Until.findObject(selector), remainingMs) ?: error(missingMessage())
        try {
            target.click()
            return
        } catch (_: StaleObjectException) {
            val sleepMs =
                (deadline - SystemClock.uptimeMillis()).coerceIn(0L, UI_STALE_RETRY_INTERVAL_MS)
            if (sleepMs > 0L) {
                SystemClock.sleep(sleepMs)
            }
        }
    }
}

internal fun MacrobenchmarkScope.clickObjectIfPresent(selector: BySelector): Boolean {
    repeat(UI_STALE_MAX_RETRIES) { attempt ->
        val target = device.findObject(selector) ?: return false
        try {
            target.click()
            return true
        } catch (_: StaleObjectException) {
            if (attempt + 1 < UI_STALE_MAX_RETRIES) {
                SystemClock.sleep(UI_STALE_RETRY_INTERVAL_MS)
            }
        }
    }
    return false
}

internal fun MacrobenchmarkScope.clickQuickTabWhenReady(
    tabId: String,
    timeoutMs: Long = UI_WAIT_TIMEOUT_MS,
    missingMessage: () -> String,
) {
    val deadline = SystemClock.uptimeMillis() + timeoutMs
    while (true) {
        val remainingMs = deadline - SystemClock.uptimeMillis()
        if (remainingMs <= 0L) {
            error(missingMessage())
        }
        val tabButton = findQuickTab(tabId, remainingMs) ?: error(missingMessage())
        try {
            tabButton.click()
            return
        } catch (_: StaleObjectException) {
            val sleepMs =
                (deadline - SystemClock.uptimeMillis()).coerceIn(0L, UI_STALE_RETRY_INTERVAL_MS)
            if (sleepMs > 0L) {
                SystemClock.sleep(sleepMs)
            }
        }
    }
}

internal fun MacrobenchmarkScope.clickQuickTabIfPresent(
    tabId: String,
    timeoutMs: Long = UI_WAIT_TIMEOUT_MS,
): Boolean {
    val deadline = SystemClock.uptimeMillis() + timeoutMs
    while (true) {
        val remainingMs = deadline - SystemClock.uptimeMillis()
        if (remainingMs <= 0L) {
            return false
        }
        val tabButton = findQuickTab(tabId, remainingMs) ?: return false
        try {
            tabButton.click()
            return true
        } catch (_: StaleObjectException) {
            val sleepMs =
                (deadline - SystemClock.uptimeMillis()).coerceIn(0L, UI_STALE_RETRY_INTERVAL_MS)
            if (sleepMs > 0L) {
                SystemClock.sleep(sleepMs)
            }
        }
    }
}

internal fun MacrobenchmarkScope.flingChatList(direction: Direction) {
    val margin = device.displayWidth / GESTURE_MARGIN_DIVISOR
    var lastStale: StaleObjectException? = null
    repeat(UI_STALE_MAX_RETRIES) { attempt ->
        val list =
            checkNotNull(
                device.wait(Until.findObject(By.res("chat_message_list")), UI_WAIT_TIMEOUT_MS),
            ) {
                "chat_message_list not found"
            }
        try {
            list.setGestureMargin(margin)
            list.fling(direction)
            return
        } catch (e: StaleObjectException) {
            lastStale = e
            if (attempt + 1 < UI_STALE_MAX_RETRIES) {
                SystemClock.sleep(UI_STALE_RETRY_INTERVAL_MS)
            }
        }
    }
    throw checkNotNull(lastStale)
}

private fun MacrobenchmarkScope.findVisibleQuickTabInStrip(
    tabSelector: BySelector,
    minClickableX: Int,
    maxClickableX: Int,
    waitMs: Long = 0L,
): UiObject2? {
    val findDeadline = SystemClock.uptimeMillis() + waitMs
    var staleRetries = 0
    while (true) {
        val candidate = findQuickTabCandidate(tabSelector, waitMs, findDeadline) ?: return null
        val bounds =
            try {
                candidate.visibleBounds
            } catch (_: StaleObjectException) {
                val shouldRetry =
                    if (waitMs > 0L) {
                        sleepWithinDeadline(findDeadline)
                    } else if (++staleRetries < UI_STALE_MAX_RETRIES) {
                        SystemClock.sleep(UI_STALE_RETRY_INTERVAL_MS)
                        true
                    } else {
                        false
                    }
                if (!shouldRetry) {
                    return null
                }
                continue
            }
        return candidate.takeIf {
            bounds.width() > 0 && bounds.centerX() in minClickableX..maxClickableX
        }
    }
}

private fun MacrobenchmarkScope.findQuickTabCandidate(
    tabSelector: BySelector,
    waitMs: Long,
    findDeadline: Long,
): UiObject2? {
    if (waitMs <= 0L) {
        return device.findObject(tabSelector)
    }
    val remainingMs = (findDeadline - SystemClock.uptimeMillis()).coerceAtLeast(0L)
    if (remainingMs <= 0L) {
        return null
    }
    return device.wait(Until.findObject(tabSelector), remainingMs)
}

private fun sleepWithinDeadline(deadlineMs: Long): Boolean {
    val sleepMs = (deadlineMs - SystemClock.uptimeMillis()).coerceIn(0L, UI_STALE_RETRY_INTERVAL_MS)
    if (sleepMs <= 0L) {
        return false
    }
    SystemClock.sleep(sleepMs)
    return true
}

internal fun MacrobenchmarkScope.findQuickTab(
    tabId: String,
    timeoutMs: Long = UI_WAIT_TIMEOUT_MS,
): UiObject2? {
    val tabSelector = By.res("quick_tab_$tabId")
    val stripBounds = waitForVisibleBounds(By.res("quick_tab_strip"), timeoutMs) ?: return null
    val notesBounds = safeVisibleBounds(By.res("quick_tab_notes"))
    val newBtnBounds = safeVisibleBounds(By.res("quick_tab_new_button"))
    val minClickableX = (notesBounds?.right ?: stripBounds.left) + QUICK_TAB_INSET_PX
    val maxClickableX = (newBtnBounds?.left ?: stripBounds.right) - QUICK_TAB_INSET_PX

    findVisibleQuickTabInStrip(tabSelector, minClickableX, maxClickableX)?.let {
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
        findVisibleQuickTabInStrip(
                tabSelector,
                minClickableX,
                maxClickableX,
                QUICK_TAB_SETTLE_WAIT_MS,
            )
            ?.let {
                return it
            }
    }
    repeat(QUICK_TAB_MAX_SWIPES_PER_DIR * 2) {
        device.swipe(swipeLeftX, swipeY, swipeRightX, swipeY, QUICK_TAB_SWIPE_STEPS)
        device.waitForIdle(FLING_SETTLE_TIMEOUT_MS)
        findVisibleQuickTabInStrip(
                tabSelector,
                minClickableX,
                maxClickableX,
                QUICK_TAB_SETTLE_WAIT_MS,
            )
            ?.let {
                return it
            }
    }
    return findVisibleQuickTabInStrip(
        tabSelector,
        minClickableX,
        maxClickableX,
        QUICK_TAB_SETTLE_WAIT_MS,
    )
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
            // Chat opens pinned at the bottom: fling UP toward earlier messages through dense
            // inline code chips, long bullet lists, tables, code blocks, and collapsed tool runs.
            repeat(if (smoke) 1 else 2) {
                flingChatList(Direction.UP)
                device.waitForIdle(FLING_SETTLE_TIMEOUT_MS)
            }
            // Expand a visible tool call run card (if present) so expanded tool rows are exercised
            // too.
            if (clickObjectIfPresent(By.res("tool_run_header"))) {
                device.waitForIdle(FLING_SETTLE_TIMEOUT_MS)
            }
            if (!smoke) {
                flingChatList(Direction.UP)
                device.waitForIdle(FLING_SETTLE_TIMEOUT_MS)
            }
            // Fling back DOWN toward the latest turn.
            repeat(if (smoke) 1 else 2) {
                flingChatList(Direction.DOWN)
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
                clickQuickTabWhenReady(tabId, UI_WAIT_TIMEOUT_MS) {
                    val stripB = safeVisibleBounds(By.res("quick_tab_strip"))
                    val notesB = safeVisibleBounds(By.res("quick_tab_notes"))
                    val newBtnB = safeVisibleBounds(By.res("quick_tab_new_button"))
                    val candB = safeVisibleBounds(By.res("quick_tab_$tabId"))
                    "Quick tab '$tabId' did not appear within ${UI_WAIT_TIMEOUT_MS}ms " +
                        "(strip=$stripB, notes=$notesB, newBtn=$newBtnB, cand=$candB)"
                }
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

                flingChatList(Direction.UP)
                device.waitForIdle(FLING_SETTLE_TIMEOUT_MS)
                flingChatList(Direction.DOWN)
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
}
