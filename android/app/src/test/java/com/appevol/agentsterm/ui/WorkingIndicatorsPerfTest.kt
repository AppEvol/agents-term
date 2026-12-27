package com.appevol.agentsterm.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import com.appevol.agentsterm.ui.theme.AppThemeId
import com.appevol.agentsterm.ui.theme.ThemedWorkingIndicator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h915dp")
class WorkingIndicatorsPerfTest {

    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private fun drawCurrentFrame() {
        val view = composeRule.activity.window.decorView
        val width = view.width.coerceAtLeast(1)
        val height = view.height.coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            composeRule.runOnUiThread { view.draw(Canvas(bitmap)) }
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun workingPulseDotsDoesNotRecomposeAcrossFramesInAllThemes() {
        val concreteThemes = AppThemeId.entries.filter { it != AppThemeId.SYSTEM }
        var activeTheme by mutableStateOf(concreteThemes.first())
        var compositions = 0
        composeRule.mainClock.autoAdvance = false

        composeRule.setContent {
            AgentsTermTheme(theme = activeTheme) {
                CompositionLocalProvider(
                    LocalWorkingIndicatorCompositionObserver provides { compositions += 1 },
                ) {
                    WorkingPulseDots()
                }
            }
        }

        for (theme in concreteThemes) {
            activeTheme = theme
            Snapshot.sendApplyNotifications()
            composeRule.mainClock.advanceTimeByFrame()
            drawCurrentFrame()
            val baselineCompositions = compositions

            repeat(15) {
                composeRule.mainClock.advanceTimeBy(16L)
                drawCurrentFrame()
            }

            assertEquals(
                "WorkingPulseDots in $theme should defer animation reads and never recompose on frame ticks",
                baselineCompositions,
                compositions,
            )
        }
    }

    @Test
    fun themedWorkingIndicatorDefersPhaseReadToDrawPhaseInAllThemes() {
        val concreteThemes = AppThemeId.entries.filter { it != AppThemeId.SYSTEM }
        var activeTheme by mutableStateOf(concreteThemes.first())
        var inComposition = false
        var readDuringComposition = false
        var phaseReads = 0
        var hostCompositions = 0
        var phase by mutableFloatStateOf(0f)

        composeRule.mainClock.autoAdvance = false

        composeRule.setContent {
            val theme = activeTheme
            hostCompositions += 1
            inComposition = true
            SideEffect { inComposition = false }
            AgentsTermTheme(theme = theme) {
                ThemedWorkingIndicator(
                    phase = {
                        if (inComposition) readDuringComposition = true
                        phaseReads += 1
                        phase
                    },
                )
            }
        }

        for (theme in concreteThemes) {
            activeTheme = theme
            phase = 0f
            Snapshot.sendApplyNotifications()
            composeRule.mainClock.advanceTimeByFrame()
            drawCurrentFrame()
            readDuringComposition = false
            phaseReads = 0
            val baselineHostCompositions = hostCompositions

            repeat(8) { step ->
                phase = (step + 1) * 0.125f
                composeRule.mainClock.advanceTimeBy(16L)
                drawCurrentFrame()
            }

            assertFalse(
                "ThemedWorkingIndicator ($theme) must not read phase() during composition",
                readDuringComposition,
            )
            assertEquals(
                "ThemedWorkingIndicator ($theme) host must not recompose when phase changes",
                baselineHostCompositions,
                hostCompositions,
            )
            assertTrue(
                "ThemedWorkingIndicator ($theme) should read phase() during draw",
                phaseReads > 0,
            )
        }
    }

    @Test
    fun sandclockIndicatorRendersAcrossDrainAndFlipPhasesWithoutRecomposing() {
        var compositions = 0
        composeRule.mainClock.autoAdvance = false

        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                CompositionLocalProvider(
                    LocalWorkingIndicatorCompositionObserver provides { compositions += 1 },
                ) {
                    SandclockIndicator(color = Color.Cyan, modifier = Modifier.size(20.dp))
                }
            }
        }

        composeRule.mainClock.advanceTimeByFrame()
        drawCurrentFrame()
        // Step through a full 2000ms cycle (drain 0..1440ms, flip 1440..2000ms, and wrap-around).
        repeat(24) {
            composeRule.mainClock.advanceTimeBy(100L)
            drawCurrentFrame()
        }

        assertEquals(
            "SandclockIndicator should not recompose during animation frames",
            1,
            compositions,
        )
    }
}
