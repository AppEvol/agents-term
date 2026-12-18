package com.appevol.agentsterm.ui.theme

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.terminal.TerminalThemePalette
import kotlin.math.hypot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class AppThemeTest {

    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun systemThemeIsDaylightOrMidnight() {
        assertEquals(
            appThemeSpec(AppThemeId.DAYLIGHT, systemInDarkTheme = false),
            appThemeSpec(AppThemeId.SYSTEM, systemInDarkTheme = false),
        )
        assertEquals(
            appThemeSpec(AppThemeId.MIDNIGHT, systemInDarkTheme = true),
            appThemeSpec(AppThemeId.SYSTEM, systemInDarkTheme = true),
        )
    }

    @Test
    fun matchSystemFollowsThePhonesDarkMode() {
        val systemDark = appThemeSpec(AppThemeId.SYSTEM, systemInDarkTheme = true)
        val systemLight = appThemeSpec(AppThemeId.SYSTEM, systemInDarkTheme = false)
        assertNotEquals(systemDark, systemLight)
        assertTrue(systemDark.colorScheme.background.luminance() < 0.5f)
        assertTrue(systemLight.colorScheme.background.luminance() > 0.5f)
        for (theme in AppThemeId.entries.filter { it != AppThemeId.SYSTEM }) {
            assertEquals(
                "Expected $theme to ignore systemInDarkTheme",
                appThemeSpec(theme, systemInDarkTheme = true),
                appThemeSpec(theme, systemInDarkTheme = false),
            )
        }
    }

    @Test
    fun hacking90sThemeMaintainsContrast() {
        var palette: TerminalThemePalette? = null
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.HACKING_90S) {
                palette = AppTheme.terminalPalette
            }
        }

        composeRule.runOnIdle { assertEquals(TerminalThemePalette.Hacking90s, palette) }
        // Text has to stay readable on every surface it can sit on.
        val scheme = Hacking90sTheme.colorScheme
        for (surface in listOf(scheme.background, scheme.surface, scheme.surfaceContainerHighest)) {
            assertTrue(contrast(scheme.onSurface, surface) >= 7f)
            assertTrue(contrast(scheme.onSurfaceVariant, surface) >= 4.5f)
        }
        assertTrue(contrast(scheme.onPrimary, scheme.primary) >= 7f)
        val chrome = Hacking90sTheme.chrome
        assertTrue(contrast(chrome.primaryAction.content, chrome.primaryAction.fill) >= 7f)
    }

    @Test
    fun comicThemeMaintainsReadableContrastAcrossSurfaces() {
        val scheme = ComicTheme.colorScheme
        for (surface in listOf(scheme.background, scheme.surface, scheme.surfaceContainerHighest)) {
            assertTrue(contrast(scheme.onSurface, surface) >= 7f)
            assertTrue(contrast(scheme.onSurfaceVariant, surface) >= 4.5f)
        }
        assertTrue(contrast(scheme.onPrimary, scheme.primary) >= 4.5f)
        val chrome = ComicTheme.chrome
        assertTrue(contrast(chrome.primaryAction.content, chrome.primaryAction.fill) >= 7f)
        // The title sits on the inked panel of a sky bar; the drawer's header is plain paper.
        val sky = checkNotNull(chrome.titleBar.sky)
        assertTrue(contrast(chrome.titleBar.content, sky.panel) >= 7f)
        assertTrue(contrast(chrome.titleBar.mutedContent, sky.panel) >= 4.5f)
        assertTrue(chrome.panelHeader.sky == null)
        assertTrue(contrast(chrome.panelHeader.content, ComicPaperLight) >= 7f)
        val selected = checkNotNull(chrome.selectedRow)
        assertTrue(contrast(selected.content, ComicTealPale) >= 7f)
        assertTrue(contrast(selected.mutedContent, ComicTealPale) >= 4.5f)
    }

    @Test
    fun steampunkThemeMaintainsReadableContrastAcrossSurfaces() {
        val scheme = SteampunkTheme.colorScheme
        for (surface in listOf(scheme.background, scheme.surface, scheme.surfaceContainerHighest)) {
            assertTrue(contrast(scheme.onSurface, surface) >= 7f)
            assertTrue(contrast(scheme.onSurfaceVariant, surface) >= 4.5f)
        }
        assertTrue(contrast(scheme.onPrimary, scheme.primary) >= 4.5f)
        val chrome = SteampunkTheme.chrome
        assertTrue(contrast(chrome.primaryAction.content, chrome.primaryAction.fill) >= 7f)
        val inks = (chrome.panels as PanelStyle.Inked).inks
        for (face in listOf(inks.page, inks.panel, inks.panelDeep, inks.action, inks.accentPale)) {
            assertTrue(contrast(inks.ink, face) >= 7f)
        }
        assertTrue(contrast(inks.accent, inks.accentPale) >= 4.5f)
        assertTrue(contrast(inks.panel, inks.finished) >= 4.5f)
        assertTrue(contrast(inks.panel, inks.danger) >= 4.5f)
        // The title sits on the brass-framed plate of a sky bar.
        val sky = checkNotNull(chrome.titleBar.sky)
        assertTrue(contrast(chrome.titleBar.content, sky.panel) >= 7f)
        assertTrue(contrast(chrome.titleBar.mutedContent, sky.panel) >= 4.5f)
        val selected = checkNotNull(chrome.selectedRow)
        assertTrue(contrast(selected.content, inks.accentPale) >= 7f)
        assertTrue(contrast(selected.mutedContent, inks.accentPale) >= 4.5f)
    }

    @Test
    fun nightGlassTextStaysReadableOnEveryPaneOverEveryLight() {
        var glass = false
        var palette: TerminalThemePalette? = null
        var menu = Color.Unspecified
        var sheet = Color.Unspecified
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.NIGHT_GLASS) {
                glass = AppTheme.chrome.panesShowBackdrop
                palette = AppTheme.terminalPalette
                menu = AppTheme.surfaces.floatingContainer
                sheet = MaterialTheme.colorScheme.surfaceContainerLow.solid()
            }
        }
        val scheme = NightGlassTheme.colorScheme
        val chrome = NightGlassTheme.chrome
        composeRule.runOnIdle {
            assertTrue(glass)
            assertEquals(TerminalThemePalette.NightGlass, palette)
            // What floats over content hides it; a color that is already solid is left alone.
            assertEquals(1f, menu.alpha)
            assertNotEquals(scheme.surface, menu)
            assertEquals(scheme.surfaceContainerLow, sheet)
        }

        // The page, sheets, code blocks and outlines are solid. Only the panes are see-through.
        val solids =
            listOf(
                scheme.background,
                scheme.surface,
                scheme.surfaceContainerLow,
                scheme.surfaceContainerLowest,
                scheme.outline,
                scheme.outlineVariant,
            )
        for (solid in solids) assertEquals(1f, solid.alpha)
        val panes =
            listOf(
                scheme.surfaceContainer,
                scheme.surfaceContainerHigh,
                scheme.surfaceContainerHighest,
            )
        for (pane in panes) assertTrue(pane.alpha < 0.25f)

        // Text is read on a pane, on a pane inside a pane, or on the bare page, over any point of
        // the backdrop. Walk the backdrop of a tall phone and check them all.
        val glow = (chrome.backdrop as Backdrop.Glow).texture
        val stack = scheme.surfaceContainerHighest.compositeOver(scheme.surfaceContainer)
        val faces = listOf(Color.Transparent, stack) + panes
        val statuses = with(NightGlassTheme.colors) { listOf(info, success, warning, danger) }
        val points = (0..20).flatMap { column -> (0..50).map { row -> column / 20f to row / 20f } }
        for ((x, y) in points) {
            val sky = glow.colorAt(scheme.background, x, y)
            for (face in faces.map { it.compositeOver(sky) }) {
                assertTrue(contrast(scheme.onSurface, face) >= 7f)
                assertTrue(contrast(scheme.onSurfaceVariant, face) >= 4.5f)
                assertTrue(contrast(scheme.primary, face) >= 4.5f)
                assertTrue(statuses.all { contrast(it, face) >= 3f })
            }
            // The title bar is a wash of violet over the top of the backdrop.
            val bar = GlassGlowViolet.copy(alpha = 0.2f).compositeOver(sky)
            assertTrue(y > 0.3f || contrast(chrome.titleBar.content, bar) >= 7f)
            assertTrue(y > 0.3f || contrast(chrome.titleBar.mutedContent, bar) >= 4.5f)
        }
        // Sheets and the drawer are solid, with panes on them.
        for (face in faces.map { it.compositeOver(scheme.surfaceContainerLow) }) {
            assertTrue(contrast(scheme.onSurface, face) >= 7f)
            assertTrue(contrast(scheme.onSurfaceVariant, face) >= 4.5f)
        }
        assertTrue(contrast(scheme.onSurface, scheme.surfaceContainerLowest) >= 7f)
        assertTrue(contrast(scheme.onPrimary, scheme.primary) >= 7f)
        assertTrue(contrast(scheme.onPrimaryContainer, scheme.primaryContainer) >= 7f)
        assertTrue(contrast(scheme.inverseOnSurface, scheme.inverseSurface) >= 7f)
        // The gradient of the button a screen expects you to press, end to end.
        assertTrue(chrome.primaryAction is PrimaryActionStyle.Brushed)
        assertTrue(contrast(chrome.primaryAction.content, GlassActionViolet) >= 4.5f)
        assertTrue(contrast(chrome.primaryAction.content, GlassActionBlue) >= 4.5f)
    }

    @Test
    fun christmasThemeMaintainsReadableContrastAndTerminalPalette() {
        var palette: TerminalThemePalette? = null
        var showsBackdrop = false
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.CHRISTMAS) {
                palette = AppTheme.terminalPalette
                showsBackdrop = AppTheme.chrome.panesShowBackdrop
            }
        }

        composeRule.runOnIdle {
            assertEquals(TerminalThemePalette.Christmas, palette)
            assertTrue(showsBackdrop)
        }
        val scheme = ChristmasTheme.colorScheme
        val surfaces =
            listOf(
                scheme.background,
                scheme.surface,
                scheme.surfaceContainerLowest,
                scheme.surfaceContainerLow,
                scheme.surfaceContainer,
                scheme.surfaceContainerHigh,
                scheme.surfaceContainerHighest,
            )
        val statuses = with(ChristmasTheme.colors) { listOf(info, success, warning, danger) }
        for (surface in surfaces) {
            assertEquals(1f, surface.alpha)
            assertTrue(contrast(scheme.onSurface, surface) >= 7f)
            assertTrue(contrast(scheme.onSurfaceVariant, surface) >= 4.5f)
            assertTrue(contrast(scheme.primary, surface) >= 4.5f)
            assertTrue(statuses.all { contrast(it, surface) >= 3f })
        }
        assertTrue(contrast(scheme.onPrimary, scheme.primary) >= 7f)
        assertTrue(contrast(scheme.onPrimaryContainer, scheme.primaryContainer) >= 7f)
        assertTrue(contrast(scheme.onSecondaryContainer, scheme.secondaryContainer) >= 7f)
        assertTrue(contrast(scheme.inverseOnSurface, scheme.inverseSurface) >= 7f)
        val chrome = ChristmasTheme.chrome
        assertTrue(chrome.primaryAction is PrimaryActionStyle.Brushed)
        assertTrue(contrast(chrome.primaryAction.content, ChristmasRibbonRed) >= 4.5f)
        assertTrue(contrast(chrome.primaryAction.content, ChristmasRibbonDeep) >= 4.5f)
        assertTrue(contrast(chrome.titleBar.content, ChristmasBarTop) >= 7f)
        assertTrue(contrast(chrome.titleBar.content, ChristmasBarBottom) >= 7f)
        assertTrue(contrast(chrome.titleBar.mutedContent, ChristmasBarTop) >= 4.5f)
        assertTrue(contrast(chrome.panelHeader.content, ChristmasHeaderTop) >= 7f)
        assertTrue(chrome.titleBar.garland != null)
        assertTrue(chrome.backdrop is Backdrop.Snowfall)
    }

    @Test
    fun gardenTeaThemeMaintainsReadableContrastAndTerminalPalette() {
        var palette: TerminalThemePalette? = null
        var showsBackdrop = false
        var isDark = true
        var lightStatusIcons = false
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.GARDEN_TEA) {
                palette = AppTheme.terminalPalette
                showsBackdrop = AppTheme.chrome.panesShowBackdrop
                isDark = AppTheme.isDark
                lightStatusIcons = AppTheme.lightStatusBarIcons
            }
        }

        composeRule.runOnIdle {
            assertEquals(TerminalThemePalette.GardenTea, palette)
            assertTrue(showsBackdrop)
            assertEquals(false, isDark)
            assertTrue(lightStatusIcons)
        }
        val scheme = GardenTeaTheme.colorScheme
        val surfaces =
            listOf(
                scheme.background,
                scheme.surface,
                scheme.surfaceContainerLowest,
                scheme.surfaceContainerLow,
                scheme.surfaceContainer,
                scheme.surfaceContainerHigh,
                scheme.surfaceContainerHighest,
            )
        val statuses = with(GardenTeaTheme.colors) { listOf(info, success, warning, danger) }
        for (surface in surfaces) {
            assertEquals(1f, surface.alpha)
            assertTrue(contrast(scheme.onSurface, surface) >= 7f)
            assertTrue(contrast(scheme.onSurfaceVariant, surface) >= 4.5f)
            assertTrue(contrast(scheme.primary, surface) >= 4.5f)
            assertTrue(statuses.all { contrast(it, surface) >= 3f })
        }
        assertTrue(contrast(scheme.onPrimary, scheme.primary) >= 7f)
        assertTrue(contrast(scheme.onPrimaryContainer, scheme.primaryContainer) >= 7f)
        assertTrue(contrast(scheme.onSecondaryContainer, scheme.secondaryContainer) >= 7f)
        assertTrue(contrast(scheme.inverseOnSurface, scheme.inverseSurface) >= 7f)
        val chrome = GardenTeaTheme.chrome
        assertTrue(chrome.primaryAction is PrimaryActionStyle.Brushed)
        assertTrue(contrast(chrome.primaryAction.content, GardenTeaActionStart) >= 4.5f)
        assertTrue(contrast(chrome.primaryAction.content, GardenTeaActionEnd) >= 4.5f)
        assertTrue(contrast(chrome.titleBar.content, GardenTeaBarTop) >= 7f)
        assertTrue(contrast(chrome.titleBar.content, GardenTeaBarBottom) >= 7f)
        assertTrue(contrast(chrome.titleBar.mutedContent, GardenTeaBarTop) >= 4.5f)
        assertTrue(contrast(chrome.panelHeader.content, GardenTeaHeaderWash) >= 7f)
        assertTrue(contrast(chrome.panelHeader.mutedContent, GardenTeaHeaderWash) >= 4.5f)
        assertTrue(chrome.titleBar.botanical != null)
        assertTrue(chrome.panelHeader.botanical != null)
        assertTrue(chrome.backdrop is Backdrop.Botanical)
    }

    /** The backdrop's color at a point, in screen widths: [background] under each light in turn. */
    private fun GlowTexture.colorAt(background: Color, x: Float, y: Float): Color =
        orbs.fold(background) { under, orb ->
            val distance = hypot(x - orb.x, y - orb.y) / orb.radius
            orb.color.copy(alpha = orb.alpha * lightLeftAt(distance)).compositeOver(under)
        }

    private fun lightLeftAt(distance: Float): Float =
        when {
            distance >= 1f -> 0f
            distance >= GLOW_MID_AT -> GLOW_MID_LEFT * (1f - distance) / (1f - GLOW_MID_AT)
            else -> 1f - (1f - GLOW_MID_LEFT) * distance / GLOW_MID_AT
        }

    private fun contrast(a: Color, b: Color): Float {
        val (light, dark) = listOf(a.luminance(), b.luminance()).sortedDescending()
        return (light + 0.05f) / (dark + 0.05f)
    }

    @Test
    fun eachThemeAppliesItsOwnColorsDynamically() {
        var theme by mutableStateOf(AppThemeId.RETRO_DESKTOP)
        var background = Color.Unspecified
        var success = Color.Unspecified
        composeRule.setContent {
            AgentsTermTheme(theme = theme) {
                background = MaterialTheme.colorScheme.background
                success = AppTheme.colors.success
            }
        }

        composeRule.waitForIdle()
        assertEquals(RetroDesktopTheme.colorScheme.background, background)
        assertEquals(RetroDesktopTheme.colors.success, success)

        theme = AppThemeId.MIDNIGHT
        composeRule.waitForIdle()
        assertEquals(MidnightTheme.colorScheme.background, background)
        assertNotEquals(RetroDesktopTheme.colors.success, success)
    }

    @Test
    fun retroDesktopLookDrawsItsOwnControlsAndTheyStillWork() {
        var theme by mutableStateOf(AppThemeId.RETRO_DESKTOP)
        var checked by mutableStateOf(false)
        var chip by mutableStateOf(false)
        var clicks = 0
        composeRule.setContent {
            AgentsTermTheme(theme = theme) {
                Column {
                    ThemedButton(onClick = { clicks++ }, modifier = Modifier.testTag("button")) {
                        Text("Go")
                    }
                    ThemedButton(
                        onClick = { clicks++ },
                        enabled = false,
                        modifier = Modifier.testTag("disabled"),
                    ) {
                        Text("No")
                    }
                    ThemedSwitch(
                        checked = checked,
                        onCheckedChange = { checked = it },
                        modifier = Modifier.testTag("switch"),
                    )
                    ThemedFilterChip(
                        selected = chip,
                        onClick = { chip = !chip },
                        label = { Text("Chip") },
                        modifier = Modifier.testTag("chip"),
                    )
                    TitleBarIconButton(
                        onClick = { clicks++ },
                        modifier = Modifier.testTag("caption"),
                    ) {
                        Text("+")
                    }
                }
            }
        }

        // The same taps do the same things whichever theme draws the controls.
        for (id in
            listOf(
                AppThemeId.RETRO_DESKTOP,
                AppThemeId.MIDNIGHT,
                AppThemeId.HACKING_90S,
                AppThemeId.COMIC,
                AppThemeId.STEAMPUNK,
                AppThemeId.NIGHT_GLASS,
                AppThemeId.CHRISTMAS,
                AppThemeId.GARDEN_TEA,
            )) {
            theme = id
            checked = false
            chip = false
            clicks = 0
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("button").assertHasClickAction().performClick()
            composeRule.onNodeWithTag("caption").assertHasClickAction().performClick()
            composeRule.onNodeWithTag("disabled").assertIsNotEnabled().performClick()
            composeRule.runOnIdle { assertEquals("$id", 2, clicks) }

            composeRule.onNodeWithTag("switch").assertIsOff().performClick()
            composeRule.onNodeWithTag("switch").assertIsOn()
            composeRule.runOnIdle { assertTrue("$id", checked) }

            composeRule.onNodeWithTag("chip").assertIsNotSelected().performClick()
            composeRule.onNodeWithTag("chip").assertIsSelected()
        }
    }

    @Test
    fun retroDesktopTextBoxTakesTypedTextAndKeepsItsLabel() {
        var text by mutableStateOf("")
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.RETRO_DESKTOP) {
                ThemedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("Host") },
                    modifier = Modifier.testTag("field"),
                )
            }
        }

        composeRule.onNodeWithText("Host").assertIsDisplayed()
        composeRule.onNodeWithTag("field").performTextInput("devbox")
        composeRule.runOnIdle { assertEquals("devbox", text) }
    }

    @Test
    fun retroDesktopDialogIsAWindowWhoseCloseButtonDismissesIt() {
        var dismissed = 0
        var saved = 0
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.RETRO_DESKTOP) {
                ThemedAlertDialog(
                    onDismissRequest = { dismissed++ },
                    title = { Text("Rename tab") },
                    text = { Text("Pick a new name.") },
                    confirmButton = {
                        ThemedTextButton(
                            onClick = { saved++ },
                            modifier = Modifier.testTag("save"),
                        ) {
                            Text("Save")
                        }
                    },
                    dismissButton = {
                        ThemedTextButton(onClick = { dismissed++ }) { Text("Cancel") }
                    },
                )
            }
        }

        composeRule.onNodeWithText("Rename tab").assertIsDisplayed()
        composeRule.onNodeWithText("Pick a new name.").assertIsDisplayed()
        composeRule.onNodeWithTag("save").performClick()
        composeRule.onNodeWithContentDescription("Close").performClick()
        composeRule.onNodeWithText("Cancel").performClick()
        composeRule.runOnIdle {
            assertEquals(1, saved)
            assertEquals(2, dismissed)
        }
    }

    @Test
    fun semanticThemeGettersStayConsistentAndOpaqueAcrossAllThemes() {
        var theme by mutableStateOf(AppThemeId.MIDNIGHT)
        var floatingAlpha = 0f
        var titleBarContent = Color.Unspecified
        var expectedTitleBarContent = Color.Unspecified
        var lightStatusIcons = false
        var expectedLightStatusIcons = false
        var isDark = false
        var expectedIsDark = false
        var terminalPalette: TerminalThemePalette? = null
        var expectedTerminalPalette: TerminalThemePalette? = null
        var cappedCorner = 0.dp
        var maxCorner = 0.dp
        var markdownBodySize = TextUnit.Unspecified
        var fontStyle = FontStyle.BRAND
        composeRule.setContent {
            AgentsTermTheme(theme = theme) {
                floatingAlpha = AppTheme.surfaces.floatingContainer.alpha
                titleBarContent = AppTheme.titleBar.content
                expectedTitleBarContent = AppTheme.chrome.titleBar.content
                lightStatusIcons = AppTheme.lightStatusBarIcons
                expectedLightStatusIcons = AppTheme.chrome.lightStatusBarIcons
                isDark = AppTheme.isDark
                expectedIsDark = AppTheme.spec.isDark
                terminalPalette = AppTheme.terminalPalette
                expectedTerminalPalette = AppTheme.spec.terminalPalette
                cappedCorner = themedCornerRadius(24.dp)
                maxCorner = AppTheme.chrome.maxCorner
                markdownBodySize = AppTheme.markdownFonts.bodySize
                fontStyle = AppTheme.spec.fonts
            }
        }

        for (candidate in AppThemeId.entries) {
            theme = candidate
            composeRule.waitForIdle()
            assertEquals("$candidate floatingContainer must be opaque", 1f, floatingAlpha)
            assertEquals("$candidate titleBar", expectedTitleBarContent, titleBarContent)
            assertEquals(
                "$candidate lightStatusBarIcons",
                expectedLightStatusIcons,
                lightStatusIcons,
            )
            assertEquals("$candidate isDark", expectedIsDark, isDark)
            assertEquals("$candidate terminalPalette", expectedTerminalPalette, terminalPalette)
            assertTrue("$candidate themedCornerRadius", cappedCorner <= maxCorner)
            assertEquals(
                "$candidate markdownFonts bodySize",
                fontStyle == FontStyle.MONO,
                markdownBodySize != TextUnit.Unspecified,
            )
        }
    }
}
