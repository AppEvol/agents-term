package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class ScenePrimitivesTest {

    @get:Rule val composeRule = createComposeRule()

    @Test
    fun recordedSceneReplaysAllPrimitivesOntoCanvas() {
        val target = ThemeArtworkCanvas(widthPx = 128, heightPx = 128, density = 2f)
        val scene =
            RecordedSceneBuilder()
                .apply {
                    rect(SolidColor(Color.Blue), Rect(4f, 4f, 40f, 40f), alpha = 0.8f)
                    val triangle =
                        Path().apply {
                            moveTo(60f, 10f)
                            lineTo(110f, 10f)
                            lineTo(85f, 50f)
                            close()
                        }
                    fill(triangle, SolidColor(Color.Red))
                    stroke(triangle, SolidColor(Color.Black), Stroke(2f))
                    circle(SolidColor(Color.Green), radius = 14f, center = Offset(30f, 90f))
                    scaledCircle(
                        SolidColor(Color.Yellow),
                        radius = 18f,
                        center = Offset(90f, 90f),
                        scaleY = 0.5f,
                    )
                    val clipBox = Path().apply { addRect(Rect(45f, 60f, 75f, 110f)) }
                    clip(clipBox) {
                        rect(SolidColor(Color.Cyan), Rect(40f, 55f, 80f, 115f))
                    }
                    custom { drawCircle(Color.Magenta, radius = 6f, center = Offset(64f, 64f)) }
                }
                .build()

        target.drawIntoTarget { scene.draw(this) }
        assertTrue(
            "Expected RecordedScene to paint non-transparent pixels",
            target.countNonTransparentPixels() > 1000,
        )
    }

    @Test
    fun themeArtworkBenchmarkEntriesRenderNonEmptyPixels() {
        val entries: List<Pair<String, (ThemeArtworkCanvas) -> PreparedThemeArtwork>> =
            listOf(
                "comicMascot" to ThemeArtworkBenchmarks::prepareComicMascot,
                "steampunkMascot" to ThemeArtworkBenchmarks::prepareSteampunkMascot,
                "daylightHero" to ThemeArtworkBenchmarks::bakeDaylightHero,
                "christmasDrawer" to ThemeArtworkBenchmarks::bakeChristmasDrawer,
                "gardenTeaDrawer" to ThemeArtworkBenchmarks::bakeGardenTeaDrawer,
                "vacationDrawer" to ThemeArtworkBenchmarks::bakeVacationDrawer,
                "feverMuseumDrawer" to ThemeArtworkBenchmarks::bakeFeverMuseumDrawer,
                "parisDrawer" to ThemeArtworkBenchmarks::bakeParisDrawer,
                "cyberpunkDrawer" to ThemeArtworkBenchmarks::prepareCyberpunkDrawer,
                "retroDeskDrawer" to ThemeArtworkBenchmarks::prepareRetroDeskDrawer,
                "daylightDrawer" to ThemeArtworkBenchmarks::prepareDaylightDrawer,
                "comicDrawer" to ThemeArtworkBenchmarks::prepareComicDrawer,
            )
        for ((name, prepare) in entries) {
            val target = ThemeArtworkCanvas(widthPx = 240, heightPx = 180, density = 2f)
            val prepared = prepare(target)
            prepared.draw()
            val painted = target.countNonTransparentPixels()
            assertTrue("Expected $name to draw pixels, got $painted", painted > 500)
        }
    }

    @Test
    fun drawerWhitespaceArtworkIncludesMascotForInkedThemes() {
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.COMIC) {
                Box(Modifier.size(300.dp, 500.dp)) {
                    DrawerWhitespaceArtwork(
                        modifier = Modifier.size(300.dp, 500.dp),
                        availableTopOffsetPx = { 0f },
                    )
                }
            }
        }
        composeRule.onNodeWithTag("drawer_backdrop_mascot").assertIsDisplayed()
    }
}
