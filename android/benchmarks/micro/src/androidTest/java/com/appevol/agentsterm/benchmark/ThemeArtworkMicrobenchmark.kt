package com.appevol.agentsterm.benchmark

import androidx.benchmark.ExperimentalBenchmarkConfigApi
import androidx.benchmark.MicrobenchmarkConfig
import androidx.benchmark.junit4.BenchmarkRule
import androidx.benchmark.junit4.measureRepeated
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.appevol.agentsterm.ui.theme.ThemeArtworkBenchmarks
import com.appevol.agentsterm.ui.theme.ThemeArtworkCanvas
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Measures cold build/bake cost and steady-state redraw cost (latency + allocations) across every
 * procedural mascot and theme artwork pipeline in `:core-ui`:
 * - Inked vector mascots (`Comic`, `Steampunk`)
 * - Offscreen-baked `ImageBitmap` scenes (`Daylight` hero, `Christmas`, `Garden Tea`, `Vacation`,
 *   `Fever Museum`, & `Paris` drawers)
 * - Unified `RecordedScene` vector scenes (`Cyberpunk`, `Retro Desktop`, `Daylight` isometric,
 *   `Comic` inked drawer)
 */
@OptIn(ExperimentalBenchmarkConfigApi::class)
@RunWith(AndroidJUnit4::class)
class ThemeArtworkMicrobenchmark {

    @get:Rule
    val benchmarkRule = BenchmarkRule(config = MicrobenchmarkConfig(traceAppTagEnabled = true))

    @Test
    fun mascotComicBuildAndDraw() {
        val target = ThemeArtworkCanvas(MASCOT_WIDTH_PX, MASCOT_HEIGHT_PX, BENCH_DENSITY)
        benchmarkRule.measureRepeated {
            ThemeArtworkBenchmarks.prepareComicMascot(target).draw()
        }
    }

    @Test
    fun mascotComicRedraw() {
        val target = ThemeArtworkCanvas(MASCOT_WIDTH_PX, MASCOT_HEIGHT_PX, BENCH_DENSITY)
        val prepared = ThemeArtworkBenchmarks.prepareComicMascot(target)
        benchmarkRule.measureRepeated { prepared.draw() }
    }

    @Test
    fun mascotSteampunkBuildAndDraw() {
        val target = ThemeArtworkCanvas(MASCOT_WIDTH_PX, MASCOT_HEIGHT_PX, BENCH_DENSITY)
        benchmarkRule.measureRepeated {
            ThemeArtworkBenchmarks.prepareSteampunkMascot(target).draw()
        }
    }

    @Test
    fun mascotSteampunkRedraw() {
        val target = ThemeArtworkCanvas(MASCOT_WIDTH_PX, MASCOT_HEIGHT_PX, BENCH_DENSITY)
        val prepared = ThemeArtworkBenchmarks.prepareSteampunkMascot(target)
        benchmarkRule.measureRepeated { prepared.draw() }
    }

    @Test
    fun daylightHeroBakeBitmap() {
        val target = ThemeArtworkCanvas(HERO_WIDTH_PX, HERO_HEIGHT_PX, BENCH_DENSITY)
        benchmarkRule.measureRepeated {
            ThemeArtworkBenchmarks.bakeDaylightHero(target).draw()
        }
    }

    @Test
    fun daylightHeroRedrawBaked() {
        val target = ThemeArtworkCanvas(HERO_WIDTH_PX, HERO_HEIGHT_PX, BENCH_DENSITY)
        val prepared = ThemeArtworkBenchmarks.bakeDaylightHero(target)
        benchmarkRule.measureRepeated { prepared.draw() }
    }

    @Test
    fun christmasDrawerBakeBitmap() {
        val target = ThemeArtworkCanvas(DRAWER_WIDTH_PX, DRAWER_HEIGHT_PX, BENCH_DENSITY)
        benchmarkRule.measureRepeated {
            ThemeArtworkBenchmarks.bakeChristmasDrawer(target).draw()
        }
    }

    @Test
    fun christmasDrawerRedrawBaked() {
        val target = ThemeArtworkCanvas(DRAWER_WIDTH_PX, DRAWER_HEIGHT_PX, BENCH_DENSITY)
        val prepared = ThemeArtworkBenchmarks.bakeChristmasDrawer(target)
        benchmarkRule.measureRepeated { prepared.draw() }
    }

    @Test
    fun gardenTeaDrawerBakeBitmap() {
        val target = ThemeArtworkCanvas(DRAWER_WIDTH_PX, DRAWER_HEIGHT_PX, BENCH_DENSITY)
        benchmarkRule.measureRepeated {
            ThemeArtworkBenchmarks.bakeGardenTeaDrawer(target).draw()
        }
    }

    @Test
    fun vacationDrawerBakeBitmap() {
        val target = ThemeArtworkCanvas(DRAWER_WIDTH_PX, DRAWER_HEIGHT_PX, BENCH_DENSITY)
        benchmarkRule.measureRepeated {
            ThemeArtworkBenchmarks.bakeVacationDrawer(target).draw()
        }
    }

    @Test
    fun feverMuseumDrawerBakeBitmap() {
        val target = ThemeArtworkCanvas(DRAWER_WIDTH_PX, DRAWER_HEIGHT_PX, BENCH_DENSITY)
        benchmarkRule.measureRepeated {
            ThemeArtworkBenchmarks.bakeFeverMuseumDrawer(target).draw()
        }
    }

    @Test
    fun parisDrawerBakeBitmap() {
        val target = ThemeArtworkCanvas(DRAWER_WIDTH_PX, DRAWER_HEIGHT_PX, BENCH_DENSITY)
        benchmarkRule.measureRepeated {
            ThemeArtworkBenchmarks.bakeParisDrawer(target).draw()
        }
    }

    @Test
    fun cyberpunkDrawerBuildAndDraw() {
        val target = ThemeArtworkCanvas(DRAWER_WIDTH_PX, DRAWER_HEIGHT_PX, BENCH_DENSITY)
        benchmarkRule.measureRepeated {
            ThemeArtworkBenchmarks.prepareCyberpunkDrawer(target).draw()
        }
    }

    @Test
    fun cyberpunkDrawerRedraw() {
        val target = ThemeArtworkCanvas(DRAWER_WIDTH_PX, DRAWER_HEIGHT_PX, BENCH_DENSITY)
        val prepared = ThemeArtworkBenchmarks.prepareCyberpunkDrawer(target)
        benchmarkRule.measureRepeated { prepared.draw() }
    }

    @Test
    fun retroDeskDrawerBuildAndDraw() {
        val target = ThemeArtworkCanvas(DRAWER_WIDTH_PX, DRAWER_HEIGHT_PX, BENCH_DENSITY)
        benchmarkRule.measureRepeated {
            ThemeArtworkBenchmarks.prepareRetroDeskDrawer(target).draw()
        }
    }

    @Test
    fun retroDeskDrawerRedraw() {
        val target = ThemeArtworkCanvas(DRAWER_WIDTH_PX, DRAWER_HEIGHT_PX, BENCH_DENSITY)
        val prepared = ThemeArtworkBenchmarks.prepareRetroDeskDrawer(target)
        benchmarkRule.measureRepeated { prepared.draw() }
    }

    @Test
    fun daylightDrawerIsoBuildAndDraw() {
        val target = ThemeArtworkCanvas(DRAWER_WIDTH_PX, DRAWER_HEIGHT_PX, BENCH_DENSITY)
        benchmarkRule.measureRepeated {
            ThemeArtworkBenchmarks.prepareDaylightDrawer(target).draw()
        }
    }

    @Test
    fun daylightDrawerIsoRedraw() {
        val target = ThemeArtworkCanvas(DRAWER_WIDTH_PX, DRAWER_HEIGHT_PX, BENCH_DENSITY)
        val prepared = ThemeArtworkBenchmarks.prepareDaylightDrawer(target)
        benchmarkRule.measureRepeated { prepared.draw() }
    }

    @Test
    fun comicDrawerInkedBuildAndDraw() {
        val target = ThemeArtworkCanvas(DRAWER_WIDTH_PX, DRAWER_HEIGHT_PX, BENCH_DENSITY)
        benchmarkRule.measureRepeated {
            ThemeArtworkBenchmarks.prepareComicDrawer(target).draw()
        }
    }

    @Test
    fun comicDrawerInkedRedraw() {
        val target = ThemeArtworkCanvas(DRAWER_WIDTH_PX, DRAWER_HEIGHT_PX, BENCH_DENSITY)
        val prepared = ThemeArtworkBenchmarks.prepareComicDrawer(target)
        benchmarkRule.measureRepeated { prepared.draw() }
    }

    private companion object {
        // Matches Pixel 8/9 logical dimensions at 2.625x density (412dp phone width).
        const val BENCH_DENSITY = 2.625f
        const val MASCOT_WIDTH_PX = 260
        const val MASCOT_HEIGHT_PX = 273
        const val HERO_WIDTH_PX = 980
        const val HERO_HEIGHT_PX = 420
        const val DRAWER_WIDTH_PX = 766
        const val DRAWER_HEIGHT_PX = 598
    }
}
