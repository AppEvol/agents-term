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
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private const val NEW_TAB_PASSES_PER_ITERATION = 2

internal fun MacrobenchmarkScope.openNewTabSheetAndCreateTabStep() {
    val newTabButton =
        checkNotNull(
            device.wait(Until.findObject(By.res("quick_tab_new_button")), UI_WAIT_TIMEOUT_MS),
        ) {
            "quick_tab_new_button did not appear within ${UI_WAIT_TIMEOUT_MS}ms"
        }
    newTabButton.click()

    val sheetAppeared = device.wait(Until.hasObject(By.res("new_tab_sheet")), UI_WAIT_TIMEOUT_MS)
    check(sheetAppeared) {
        "new_tab_sheet did not appear within ${UI_WAIT_TIMEOUT_MS}ms"
    }

    val dirChipsAppeared =
        device.wait(Until.hasObject(By.res("new_tab_dir_chips")), UI_WAIT_TIMEOUT_MS)
    check(dirChipsAppeared) {
        "new_tab_dir_chips did not appear within ${UI_WAIT_TIMEOUT_MS}ms"
    }
    device.waitForIdle(FLING_SETTLE_TIMEOUT_MS)

    val createButton =
        checkNotNull(
            device.wait(Until.findObject(By.res("create_tab_button")), UI_WAIT_TIMEOUT_MS),
        ) {
            "create_tab_button did not appear within ${UI_WAIT_TIMEOUT_MS}ms"
        }
    createButton.click()

    val sheetDismissed = device.wait(Until.gone(By.res("new_tab_sheet")), UI_WAIT_TIMEOUT_MS)
    check(sheetDismissed) {
        "new_tab_sheet did not dismiss within ${UI_WAIT_TIMEOUT_MS}ms"
    }

    val chatReady = device.wait(Until.hasObject(By.res("chat_message_list")), UI_WAIT_TIMEOUT_MS)
    check(chatReady) {
        "chat_message_list did not become ready after creating tab within ${UI_WAIT_TIMEOUT_MS}ms"
    }
    device.waitForIdle(FLING_SETTLE_TIMEOUT_MS)
}

@OptIn(ExperimentalMetricApi::class)
@RunWith(AndroidJUnit4::class)
class NewTabMacrobenchmark {
    @get:Rule val benchmarkRule = MacrobenchmarkRule()

    @Test fun openNewTabSheetAndCreateTab() = runNewTabFlow(CompilationMode.None())

    @Test
    fun openNewTabSheetAndCreateTabWithBaselineProfile() =
        runNewTabFlow(
            CompilationMode.Partial(
                baselineProfileMode = BaselineProfileMode.Require,
            ),
        )

    private fun runNewTabFlow(compilationMode: CompilationMode) =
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
                        sectionName = "Workspace.toChromeState",
                        mode = TraceSectionMetric.Mode.Sum,
                        label = "workspaceToChromeState",
                    ),
                ),
            compilationMode = compilationMode,
            iterations = macrobenchmarkIterations(),
            startupMode = StartupMode.WARM,
            setupBlock = {
                launchSeededWorkspace()
            },
        ) {
            // Pass 1 exercises cold directory loading during the sheet slide-up; pass 2 exercises
            // warm cached directory chips + background revalidation (4 seeded + 2 created <= 10).
            val passes = if (isBenchmarkSmokeMode()) 1 else NEW_TAB_PASSES_PER_ITERATION
            repeat(passes) {
                openNewTabSheetAndCreateTabStep()
            }
        }

    private fun MacrobenchmarkScope.launchSeededWorkspace() {
        pressHome()
        val intent =
            Intent(BENCHMARK_ACTIVITY_ACTION).apply {
                setPackage(TARGET_PACKAGE_NAME)
            }
        startActivityAndWait(intent)
        val listReady =
            device.wait(Until.hasObject(By.res("chat_message_list")), UI_WAIT_TIMEOUT_MS)
        check(listReady) {
            "Seeded chat_message_list did not appear within ${UI_WAIT_TIMEOUT_MS}ms"
        }
        val newButtonReady =
            device.wait(Until.hasObject(By.res("quick_tab_new_button")), UI_WAIT_TIMEOUT_MS)
        check(newButtonReady) {
            "quick_tab_new_button did not appear within ${UI_WAIT_TIMEOUT_MS}ms"
        }
        device.waitForIdle(FLING_SETTLE_TIMEOUT_MS)
    }
}
