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

private const val EXTRA_THEME = "theme"
private const val DRAWER_PASSES_PER_ITERATION = 2

/**
 * Measures real GPU/HWUI frame timing when opening and closing the tab drawer across both
 * procedural vector artwork (`COMIC`: `InkedDrawerScene` + `MascotRobot` on `RecordedScene`) and
 * offscreen-baked bitmap artwork (`CHRISTMAS`: `PaintedDrawerScene` `ImageBitmap` + texture blit).
 */
@OptIn(ExperimentalMetricApi::class)
@RunWith(AndroidJUnit4::class)
class DrawerArtworkMacrobenchmark {
    @get:Rule val benchmarkRule = MacrobenchmarkRule()

    @Test fun openTabDrawerComicMascot() = runDrawerOpenBenchmark(themeName = "COMIC")

    @Test fun openTabDrawerChristmasPainted() = runDrawerOpenBenchmark(themeName = "CHRISTMAS")

    private fun runDrawerOpenBenchmark(themeName: String) =
        benchmarkRule.measureRepeated(
            packageName = TARGET_PACKAGE_NAME,
            metrics =
                listOf(
                    FrameTimingMetric(),
                    TraceSectionMetric(
                        sectionName = "Compose:recompose",
                        mode = TraceSectionMetric.Mode.Sum,
                        label = "composeRecompose",
                    ),
                ),
            compilationMode = CompilationMode.None(),
            iterations = macrobenchmarkIterations(),
            startupMode = StartupMode.WARM,
            setupBlock = { launchSeededWorkspace(themeName) },
        ) {
            val passes = if (isBenchmarkSmokeMode()) 1 else DRAWER_PASSES_PER_ITERATION
            repeat(passes) {
                val drawerButton =
                    checkNotNull(
                        device.wait(
                            Until.findObject(By.res("open_drawer_button")),
                            UI_WAIT_TIMEOUT_MS,
                        ),
                    ) {
                        "open_drawer_button did not appear within ${UI_WAIT_TIMEOUT_MS}ms"
                    }
                drawerButton.click()

                val artworkReady =
                    device.wait(
                        Until.hasObject(By.res("drawer_whitespace_artwork")),
                        UI_WAIT_TIMEOUT_MS,
                    )
                check(artworkReady) {
                    "drawer_whitespace_artwork did not appear for theme $themeName"
                }
                device.waitForIdle(FLING_SETTLE_TIMEOUT_MS)

                device.pressBack()
                val drawerClosed =
                    device.wait(
                        Until.gone(By.res("drawer_whitespace_artwork")),
                        UI_WAIT_TIMEOUT_MS,
                    )
                check(drawerClosed) {
                    "drawer_whitespace_artwork did not dismiss on back for theme $themeName"
                }
                device.waitForIdle(FLING_SETTLE_TIMEOUT_MS)
            }
        }

    private fun MacrobenchmarkScope.launchSeededWorkspace(themeName: String) {
        pressHome()
        val intent =
            Intent(BENCHMARK_ACTIVITY_ACTION).apply {
                setPackage(TARGET_PACKAGE_NAME)
                putExtra(EXTRA_THEME, themeName)
            }
        startActivityAndWait(intent)
        val ready = device.wait(Until.hasObject(By.res("chat_message_list")), UI_WAIT_TIMEOUT_MS)
        check(ready) {
            "Seeded chat_message_list did not appear for theme $themeName within ${UI_WAIT_TIMEOUT_MS}ms"
        }
        device.waitForIdle(FLING_SETTLE_TIMEOUT_MS)
    }
}
