package com.appevol.agentsterm

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.appevol.agentsterm.data.AppThemeId
import com.appevol.agentsterm.data.PtyTheme
import com.appevol.agentsterm.data.SettingsStore
import com.appevol.agentsterm.terminal.TerminalThemePalette
import com.appevol.agentsterm.ui.PtyThemePickerCard
import com.appevol.agentsterm.ui.ThemePickerCard
import com.appevol.agentsterm.ui.terminal.terminalThemePalette
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.BrassBrush
import com.appevol.agentsterm.ui.theme.ComicFontFamily
import com.appevol.agentsterm.ui.theme.ComicPaperLight
import com.appevol.agentsterm.ui.theme.ComicTealPale
import com.appevol.agentsterm.ui.theme.ComicTheme
import com.appevol.agentsterm.ui.theme.ControlStyle
import com.appevol.agentsterm.ui.theme.DaylightTheme
import com.appevol.agentsterm.ui.theme.GLOW_MID_AT
import com.appevol.agentsterm.ui.theme.GLOW_MID_LEFT
import com.appevol.agentsterm.ui.theme.GlassActionBlue
import com.appevol.agentsterm.ui.theme.GlassActionViolet
import com.appevol.agentsterm.ui.theme.GlassGlowViolet
import com.appevol.agentsterm.ui.theme.GlowTexture
import com.appevol.agentsterm.ui.theme.Hacking90sTheme
import com.appevol.agentsterm.ui.theme.MidnightTheme
import com.appevol.agentsterm.ui.theme.MonoTextFontFamily
import com.appevol.agentsterm.ui.theme.NightGlassTheme
import com.appevol.agentsterm.ui.theme.PanelFrame
import com.appevol.agentsterm.ui.theme.RetroDesktopTheme
import com.appevol.agentsterm.ui.theme.SteampunkTheme
import com.appevol.agentsterm.ui.theme.ThemedAlertDialog
import com.appevol.agentsterm.ui.theme.ThemedButton
import com.appevol.agentsterm.ui.theme.ThemedFilterChip
import com.appevol.agentsterm.ui.theme.ThemedSwitch
import com.appevol.agentsterm.ui.theme.ThemedTextButton
import com.appevol.agentsterm.ui.theme.ThemedTextField
import com.appevol.agentsterm.ui.theme.TitleBarIconButton
import com.appevol.agentsterm.ui.theme.appThemeSpec
import com.appevol.agentsterm.ui.theme.inkBorder
import com.appevol.agentsterm.ui.theme.isGlassPanels
import com.appevol.agentsterm.ui.theme.isInkedControls
import com.appevol.agentsterm.ui.theme.solid
import com.appevol.agentsterm.ui.theme.themedCorner
import kotlin.math.hypot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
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
    fun retroDesktopLookIsTheDefaultTheme() {
        assertEquals(AppThemeId.RETRO_DESKTOP, AppThemeId.Default)
        assertEquals(AppThemeId.RETRO_DESKTOP, AppThemeId.fromStorageKey(null))
        assertEquals(
            AppThemeId.RETRO_DESKTOP,
            AppThemeId.fromStorageKey("a_theme_from_a_newer_build"),
        )

        val store = SettingsStore(ApplicationProvider.getApplicationContext<Context>())
        assertEquals(AppThemeId.RETRO_DESKTOP, store.loadAppTheme())
    }

    @Test
    fun chosenThemeSurvivesARestart() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        for (theme in AppThemeId.entries) {
            SettingsStore(context).saveAppTheme(theme)
            assertEquals(theme, SettingsStore(context).loadAppTheme())
            assertEquals(theme, AppThemeId.fromStorageKey(theme.storageKey))
        }
    }

    @Test
    fun ptyThemeSelectionPersistsAndCanOverrideTheAppPalette() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = SettingsStore(context)
        var choice by mutableStateOf(store.loadPtyTheme())
        var appTheme by mutableStateOf(AppThemeId.MIDNIGHT)
        var palette = TerminalThemePalette.Light
        composeRule.setContent {
            AgentsTermTheme(theme = appTheme) {
                palette = terminalThemePalette(choice)
                PtyThemePickerCard(choice) {
                    choice = it
                    store.savePtyTheme(it)
                }
            }
        }

        composeRule.onNodeWithText("Follow app theme").assertIsSelected()
        composeRule.runOnIdle { assertEquals(TerminalThemePalette.Dark, palette) }
        composeRule.onNodeWithText("Light").performClick()
        composeRule.runOnIdle {
            assertEquals(TerminalThemePalette.Light, palette)
            assertEquals(PtyTheme.LIGHT, SettingsStore(context).loadPtyTheme())
            appTheme = AppThemeId.DAYLIGHT
        }
        composeRule.onNodeWithText("Dark").performClick()
        composeRule.runOnIdle { assertEquals(TerminalThemePalette.Dark, palette) }
        composeRule.onNodeWithText("Follow app theme").performClick()
        composeRule.runOnIdle {
            assertEquals(TerminalThemePalette.Light, palette)
            appTheme = AppThemeId.MIDNIGHT
        }
        composeRule.runOnIdle { assertEquals(TerminalThemePalette.Dark, palette) }
    }

    @Test
    fun matchSystemFollowsThePhonesDarkMode() {
        assertSame(MidnightTheme, appThemeSpec(AppThemeId.SYSTEM, systemInDarkTheme = true))
        assertSame(DaylightTheme, appThemeSpec(AppThemeId.SYSTEM, systemInDarkTheme = false))
        for (dark in listOf(true, false)) {
            assertSame(RetroDesktopTheme, appThemeSpec(AppThemeId.RETRO_DESKTOP, dark))
            assertSame(MidnightTheme, appThemeSpec(AppThemeId.MIDNIGHT, dark))
            assertSame(DaylightTheme, appThemeSpec(AppThemeId.DAYLIGHT, dark))
            assertSame(Hacking90sTheme, appThemeSpec(AppThemeId.HACKING_90S, dark))
            assertSame(ComicTheme, appThemeSpec(AppThemeId.COMIC, dark))
            assertSame(SteampunkTheme, appThemeSpec(AppThemeId.STEAMPUNK, dark))
            assertSame(NightGlassTheme, appThemeSpec(AppThemeId.NIGHT_GLASS, dark))
        }
    }

    @Test
    fun hacking90sThemeIsGreenOnBlackInAMonospacedFontWithItsOwnTerminalColors() {
        var ptyTheme by mutableStateOf(PtyTheme.FOLLOW_APP)
        var palette = TerminalThemePalette.Light
        var bodyFont: FontFamily? = null
        var corner: Shape? = null
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.HACKING_90S) {
                palette = terminalThemePalette(ptyTheme)
                bodyFont = MaterialTheme.typography.bodyLarge.fontFamily
                corner = themedCorner(14.dp)
            }
        }

        composeRule.runOnIdle {
            assertEquals(TerminalThemePalette.Hacking90s, palette)
            assertEquals(MonoTextFontFamily, bodyFont)
            assertEquals(RoundedCornerShape(6.dp), corner)
        }
        // Text has to stay readable on every surface it can sit on.
        val scheme = Hacking90sTheme.colorScheme
        for (surface in listOf(scheme.background, scheme.surface, scheme.surfaceContainerHighest)) {
            assertTrue(contrast(scheme.onSurface, surface) >= 7f)
            assertTrue(contrast(scheme.onSurfaceVariant, surface) >= 4.5f)
        }
        assertTrue(contrast(scheme.onPrimary, scheme.primary) >= 7f)
        val chrome = Hacking90sTheme.chrome
        assertTrue(contrast(chrome.onPrimaryAction, chrome.primaryAction) >= 7f)

        // An explicit terminal choice still wins over the app theme.
        ptyTheme = PtyTheme.LIGHT
        composeRule.runOnIdle { assertEquals(TerminalThemePalette.Light, palette) }
        ptyTheme = PtyTheme.DARK
        composeRule.runOnIdle { assertEquals(TerminalThemePalette.Dark, palette) }
    }

    @Test
    fun comicThemeIsInkOnPaperInAHandLetteredFont() {
        var bodyFont: FontFamily? = null
        var corner: Shape? = null
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.COMIC) {
                bodyFont = MaterialTheme.typography.bodyLarge.fontFamily
                corner = themedCorner(14.dp)
            }
        }

        composeRule.runOnIdle {
            assertEquals(ComicFontFamily, bodyFont)
            assertEquals(RoundedCornerShape(12.dp), corner)
        }
        val scheme = ComicTheme.colorScheme
        for (surface in listOf(scheme.background, scheme.surface, scheme.surfaceContainerHighest)) {
            assertTrue(contrast(scheme.onSurface, surface) >= 7f)
            assertTrue(contrast(scheme.onSurfaceVariant, surface) >= 4.5f)
        }
        assertTrue(contrast(scheme.onPrimary, scheme.primary) >= 4.5f)
        val chrome = ComicTheme.chrome
        assertEquals(ControlStyle.COMIC, chrome.controls)
        assertTrue(chrome.paper != null)
        assertTrue(contrast(chrome.onPrimaryAction, chrome.primaryAction) >= 7f)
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
    fun steampunkThemeIsWalnutInkOnParchmentInBrassFrames() {
        var inked = false
        var border: BorderStroke? = null
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.STEAMPUNK) {
                inked = isInkedControls
                border = inkBorder()
            }
        }
        // It shares the comic theme's layout, with a brass frame where the comic one has ink.
        composeRule.runOnIdle {
            assertTrue(inked)
            assertEquals(BrassBrush, border?.brush)
        }

        val scheme = SteampunkTheme.colorScheme
        for (surface in listOf(scheme.background, scheme.surface, scheme.surfaceContainerHighest)) {
            assertTrue(contrast(scheme.onSurface, surface) >= 7f)
            assertTrue(contrast(scheme.onSurfaceVariant, surface) >= 4.5f)
        }
        assertTrue(contrast(scheme.onPrimary, scheme.primary) >= 4.5f)
        val chrome = SteampunkTheme.chrome
        assertEquals(ControlStyle.STEAMPUNK, chrome.controls)
        assertTrue(chrome.gearwork != null)
        assertTrue(contrast(chrome.onPrimaryAction, chrome.primaryAction) >= 7f)
        val inks = checkNotNull(chrome.inks)
        assertEquals(PanelFrame.BRASS, inks.frame)
        for (face in listOf(inks.page, inks.panel, inks.panelDeep, inks.action, inks.accentPale)) {
            assertTrue(contrast(inks.ink, face) >= 7f)
        }
        assertTrue(contrast(inks.accent, inks.accentPale) >= 4.5f)
        assertTrue(contrast(inks.panel, inks.finished) >= 4.5f)
        assertTrue(contrast(inks.panel, inks.danger) >= 4.5f)
        // The title sits on the brass-framed plate of a sky bar.
        val sky = checkNotNull(chrome.titleBar.sky)
        assertEquals(PanelFrame.BRASS, sky.frame)
        assertTrue(contrast(chrome.titleBar.content, sky.panel) >= 7f)
        assertTrue(contrast(chrome.titleBar.mutedContent, sky.panel) >= 4.5f)
        val selected = checkNotNull(chrome.selectedRow)
        assertTrue(contrast(selected.content, inks.accentPale) >= 7f)
        assertTrue(contrast(selected.mutedContent, inks.accentPale) >= 4.5f)
    }

    @Test
    fun nightGlassTextStaysReadableOnEveryPaneOverEveryLight() {
        var glass = false
        var palette = TerminalThemePalette.Light
        var menu = Color.Unspecified
        var sheet = Color.Unspecified
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.NIGHT_GLASS) {
                glass = isGlassPanels
                palette = terminalThemePalette()
                menu = MaterialTheme.colorScheme.surfaceContainerHigh.solid()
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
        val glow = checkNotNull(chrome.glow)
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
        assertTrue(chrome.primaryActionBrush != null)
        assertTrue(contrast(chrome.onPrimaryAction, GlassActionViolet) >= 4.5f)
        assertTrue(contrast(chrome.onPrimaryAction, GlassActionBlue) >= 4.5f)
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
    fun eachThemeAppliesItsOwnColorsAndCorners() {
        var theme by mutableStateOf(AppThemeId.RETRO_DESKTOP)
        var background = Color.Unspecified
        var success = Color.Unspecified
        var corner: Shape? = null
        composeRule.setContent {
            AgentsTermTheme(theme = theme) {
                background = MaterialTheme.colorScheme.background
                success = AppTheme.colors.success
                corner = themedCorner(14.dp)
            }
        }

        composeRule.waitForIdle()
        assertEquals(RetroDesktopTheme.colorScheme.background, background)
        assertEquals(RetroDesktopTheme.colors.success, success)
        // The retro look squares off every corner the app asks for.
        assertEquals(RoundedCornerShape(4.dp), corner)

        theme = AppThemeId.MIDNIGHT
        composeRule.waitForIdle()
        assertEquals(MidnightTheme.colorScheme.background, background)
        assertNotEquals(RetroDesktopTheme.colors.success, success)
        assertEquals(RoundedCornerShape(14.dp), corner)
    }

    @Test
    fun themePickerOffersEveryThemeAndReportsTheTappedOne() {
        var selected by mutableStateOf(AppThemeId.RETRO_DESKTOP)
        composeRule.setContent {
            AgentsTermTheme(theme = selected) {
                ThemePickerCard(selected = selected, onSelect = { selected = it })
            }
        }

        composeRule.onNodeWithTag("theme_option_retro_desktop").assertIsSelected()
        for (theme in AppThemeId.entries.reversed()) {
            composeRule.onNodeWithTag("theme_option_${theme.storageKey}").performClick()
            composeRule.waitForIdle()
            assertEquals(theme, selected)
            composeRule.onNodeWithTag("theme_option_${theme.storageKey}").assertIsSelected()
        }
        composeRule.onNodeWithTag("theme_option_midnight").assertIsNotSelected()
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
}
