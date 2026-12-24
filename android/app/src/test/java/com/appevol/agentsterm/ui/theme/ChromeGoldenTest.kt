package com.appevol.agentsterm.ui.theme

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.core.app.ActivityScenario
import com.appevol.agentsterm.testing.RepoTestInput
import com.appevol.agentsterm.testing.TestIo
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Golden image tests for the app chrome: the surfaces around the chat that every theme draws its
 * own way (the tab drawer, the workspace bars, the composer, the connect screen, the themed
 * controls, and dialogs and menus).
 *
 * Each test draws one [Surface] in one theme, on one phone width at the default font size, and
 * compares the pixels with the image checked in under `src/test/snapshots/chrome`. A change to how
 * themes are built that is meant to leave the app looking the same must leave every image as it is.
 *
 * The compose test clock holds animations that never end (working dots, the falling code of the 90s
 * Hacking hero) on their first frame, so each run draws the same pixels.
 *
 * When a change to the chrome's look is intended, record new images on Linux and review them like
 * code:
 *
 *     gradle :app:testDebugUnitTest --tests '*ChromeGoldenTest*' -Pgoldens=record
 *
 * When a test fails, `app/build/outputs/roborazzi` has an image for each failure that shows the
 * golden, the new rendering and their difference side by side.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class ChromeGoldenTest(private val surface: Surface, private val theme: AppThemeId) {
    /**
     * A piece of chrome to draw. A surface with a [windowHeightDp] of its own fills the window (or
     * floats over it); the others are as tall as their content.
     */
    enum class Surface(
        val windowHeightDp: Int = DEFAULT_WINDOW_HEIGHT_DP,
        /** Dialogs and menus open in a window of their own, so the whole screen is captured. */
        val floating: Boolean = false,
        val supportedThemes: List<AppThemeId> = themes,
        val content: @Composable () -> Unit,
    ) {
        DRAWER(windowHeightDp = 760, content = { DrawerScene() }),
        DRAWER_WHITESPACE(
            windowHeightDp = 880,
            supportedThemes =
                listOf(
                    AppThemeId.HALFTONE_JELLYFISH_DARK,
                    AppThemeId.HALFTONE_JELLYFISH_LIGHT,
                    AppThemeId.CYBERPUNK,
                    // The themes whose mascot stands in the drawer's free space.
                    AppThemeId.COMIC,
                    AppThemeId.STEAMPUNK,
                ),
            content = { DrawerWhitespaceScene() },
        ),
        WORKSPACE_BAR(content = { WorkspaceBarScene() }),
        COMPOSER_IDLE(content = { ComposerSceneContent(ComposerScene.IDLE) }),
        COMPOSER_WORKING(content = { ComposerSceneContent(ComposerScene.WORKING) }),
        COMPOSER_SLASH(content = { ComposerSceneContent(ComposerScene.SLASH) }),
        CONNECT(windowHeightDp = 880, content = { ConnectScene() }),
        CONTROLS(content = { ControlsScene() }),
        ALERT_DIALOG(windowHeightDp = 420, floating = true, content = { AlertDialogScene() }),
        OVERFLOW_MENU(windowHeightDp = 620, floating = true, content = { OverflowMenuScene() }),
        DESKTOP_PANE(content = { DesktopPaneScene() }),
        DESKTOP_VIEWER(windowHeightDp = 560, floating = true, content = { DesktopViewerScene() }),
        DESKTOP_CONTROL(windowHeightDp = 420, content = { DesktopControlScene() }),
        MESSAGE_ACTIONS_ASSISTANT(
            windowHeightDp = 760,
            floating = true,
            content = { MessageActionOverlayScene(MessageActionScene.ASSISTANT) },
        ),
        MESSAGE_ACTIONS_USER(
            windowHeightDp = 760,
            floating = true,
            content = { MessageActionOverlayScene(MessageActionScene.USER) },
        );

        /** The first half of the golden's file name, and of the test's name (see [parameters]). */
        override fun toString(): String = name.lowercase()
    }

    @get:Rule val compose = createEmptyComposeRule()

    // Capturing every window of the screen, which a dialog or a menu needs, is still experimental.
    @OptIn(ExperimentalRoborazziApi::class)
    @Test
    fun matchesGolden() {
        RuntimeEnvironment.setQualifiers("w${WIDTH_DP}dp-h${surface.windowHeightDp}dp-${DPI}dpi")
        RuntimeEnvironment.setFontScale(1f)
        val golden =
            TestIo.repoFile(
                RepoTestInput.APP_SNAPSHOTS,
                "chrome/${surface}__${theme.name.lowercase()}.png",
            )

        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    AgentsTermTheme(theme = theme) {
                        Box(Modifier.testTag(ROOT_TAG)) { surface.content() }
                    }
                }
            }
            compose.waitForIdle()
            if (surface.floating) {
                captureScreenRoboImage(golden)
            } else {
                compose.onNodeWithTag(ROOT_TAG).captureRoboImage(golden)
            }
        }
    }

    companion object {
        private const val ROOT_TAG = "chrome-golden-root"

        /** Google Pixel 8, 9 and 9a, at a whole-number density to keep the images small. */
        private const val WIDTH_DP = 412
        private const val DPI = 320

        /** Taller than any surface that is only as tall as its content. */
        private const val DEFAULT_WINDOW_HEIGHT_DP = 1200

        /** Every theme with a look of its own. */
        private val themes = AppThemeId.entries - AppThemeId.SYSTEM

        // The CI report attaches a failure's diff image by reading "<surface> on <THEME>" from the
        // test's name (infra/reporting/junit_converter.py), so keep this pattern.
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0} on {1}")
        fun parameters(): List<Array<Any>> =
            Surface.entries.flatMap { surface ->
                surface.supportedThemes.map { theme -> arrayOf(surface, theme) }
            }
    }
}
