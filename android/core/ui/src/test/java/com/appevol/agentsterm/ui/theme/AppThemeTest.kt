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
import com.appevol.agentsterm.terminal.model.TerminalThemePalette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        assertTrue(
            contrast(Hacking90sOnGreenContainerMuted, Hacking90sGreenContainer) >= 4.5f,
        )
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
        // The hero's title and subtitle are lettered straight onto its sky.
        assertTrue(contrast(ComicInk, ComicSky) >= 7f)
        // The lettering of a disabled control or text box.
        assertTrue(contrast(ComicInkMuted, ComicPaperDeep) >= 4.5f)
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
        // The hero's text is lettered straight onto the workshop's wall, and the phone's own dark
        // status icons sit on the evening sky.
        assertTrue(contrast(SteamInk, SteamParchment) >= 7f)
        assertTrue(contrast(SteamInk, SteamSkyDeep) >= 4.5f)
        // The lettering of a disabled control or text box.
        assertTrue(contrast(inks.inkMuted, inks.panelDeep) >= 4.5f)
    }

    @Test
    fun cyberpunkThemeMaintainsReadableContrastAndTerminalPalette() {
        var palette: TerminalThemePalette? = null
        var showsBackdrop = false
        var isDark = false
        var lightStatusIcons = false
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.CYBERPUNK) {
                palette = AppTheme.terminalPalette
                showsBackdrop = AppTheme.chrome.panesShowBackdrop
                isDark = AppTheme.isDark
                lightStatusIcons = AppTheme.lightStatusBarIcons
            }
        }

        composeRule.runOnIdle {
            assertEquals(TerminalThemePalette.Cyberpunk, palette)
            assertTrue(showsBackdrop)
            assertTrue(isDark)
            assertTrue(lightStatusIcons)
        }
        assertEquals(AppThemeId.CYBERPUNK, AppThemeId.fromStorageKey("cyberpunk"))
        assertEquals(AppThemeId.CYBERPUNK, AppThemeId.fromStorageKey("night_glass"))

        val scheme = CyberpunkTheme.colorScheme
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
        val statuses = with(CyberpunkTheme.colors) { listOf(info, success, warning, danger) }
        for (surface in surfaces) {
            assertEquals(1f, surface.alpha)
            assertTrue(contrast(scheme.onSurface, surface) >= 7f)
            assertTrue(contrast(scheme.onSurfaceVariant, surface) >= 4.5f)
            assertTrue(contrast(scheme.primary, surface) >= 4.5f)
            assertTrue(contrast(scheme.secondary, surface) >= 4.5f)
            assertTrue(statuses.all { contrast(it, surface) >= 3f })
        }
        assertTrue(contrast(scheme.onPrimary, scheme.primary) >= 7f)
        assertTrue(contrast(scheme.onSecondary, scheme.secondary) >= 7f)
        assertTrue(contrast(scheme.onPrimaryContainer, scheme.primaryContainer) >= 7f)
        assertTrue(contrast(scheme.onSecondaryContainer, scheme.secondaryContainer) >= 7f)
        assertTrue(contrast(scheme.inverseOnSurface, scheme.inverseSurface) >= 7f)
        val chrome = CyberpunkTheme.chrome
        assertTrue(chrome.primaryAction is PrimaryActionStyle.Brushed)
        assertTrue(contrast(chrome.primaryAction.content, CyberpunkActionStart) >= 4.5f)
        assertTrue(contrast(chrome.primaryAction.content, CyberpunkActionEnd) >= 4.5f)
        assertTrue(contrast(chrome.titleBar.content, CyberpunkBarTop) >= 7f)
        assertTrue(contrast(chrome.titleBar.content, CyberpunkBarBottom) >= 7f)
        assertTrue(contrast(chrome.titleBar.mutedContent, CyberpunkBarTop) >= 4.5f)
        assertTrue(contrast(chrome.panelHeader.content, CyberpunkHeaderTop) >= 7f)
        assertTrue(contrast(chrome.panelHeader.mutedContent, CyberpunkHeaderTop) >= 4.5f)
        assertTrue(chrome.titleBar.cyber != null)
        assertTrue(chrome.panelHeader.cyber != null)
        assertTrue(chrome.backdrop is Backdrop.CyberCircuit)
        for (row in listOf(CyberpunkSelectedRowStart, CyberpunkSelectedRowEnd)) {
            assertTrue(contrast(scheme.onSurface, row) >= 7f)
            assertTrue(contrast(scheme.onSurfaceVariant, row) >= 4.5f)
        }
        // A switch shows its state by the thumb and the edge of its track.
        assertTrue(contrast(CyberpunkNeonCyan, CyberpunkSwitchTrackOn) >= 4.5f)
        assertTrue(contrast(CyberpunkInkFaint, CyberpunkSurfaceContainerHigh) >= 3f)
        assertTrue(contrast(CyberpunkQuietCyan, CyberpunkSurfaceContainer) >= 3f)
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
        assertTrue(contrast(scheme.onPrimary, scheme.primary) >= 4.5f)
        assertTrue(contrast(scheme.onPrimaryContainer, scheme.primaryContainer) >= 7f)
        assertTrue(contrast(scheme.onSecondaryContainer, scheme.secondaryContainer) >= 7f)
        assertTrue(contrast(scheme.inverseOnSurface, scheme.inverseSurface) >= 7f)
        val chrome = GardenTeaTheme.chrome
        assertTrue(chrome.primaryAction is PrimaryActionStyle.Brushed)
        assertTrue(contrast(chrome.primaryAction.content, GardenTeaActionStart) >= 4.5f)
        assertTrue(contrast(chrome.primaryAction.content, GardenTeaActionEnd) >= 4.5f)
        assertTrue(contrast(chrome.titleBar.content, GardenTeaBarTop) >= 4.5f)
        assertTrue(contrast(chrome.titleBar.content, GardenTeaBarBottom) >= 4.5f)
        assertTrue(contrast(chrome.titleBar.mutedContent, GardenTeaBarTop) >= 4.5f)
        assertTrue(contrast(chrome.panelHeader.content, GardenTeaHeaderWash) >= 7f)
        assertTrue(contrast(chrome.panelHeader.mutedContent, GardenTeaHeaderWash) >= 4.5f)
        assertTrue(contrast(GardenTeaTheme.colors.success, GardenTeaSageWash) >= 4.5f)
        // The drawer draws a selected tab's summary at 85% of this color.
        val selectedSummary =
            GardenTeaOnRoseBlushMuted.copy(alpha = 0.85f).compositeOver(scheme.primaryContainer)
        assertTrue(contrast(selectedSummary, scheme.primaryContainer) >= 4.5f)
        assertTrue(chrome.titleBar.botanical != null)
        assertTrue(chrome.panelHeader.botanical != null)
        assertTrue(chrome.backdrop is Backdrop.Botanical)
    }

    @Test
    fun vacationThemeMaintainsReadableContrastAndTerminalPalette() {
        var palette: TerminalThemePalette? = null
        var showsBackdrop = false
        var isDark = true
        var lightStatusIcons = false
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.VACATION) {
                palette = AppTheme.terminalPalette
                showsBackdrop = AppTheme.chrome.panesShowBackdrop
                isDark = AppTheme.isDark
                lightStatusIcons = AppTheme.lightStatusBarIcons
            }
        }

        composeRule.runOnIdle {
            assertEquals(TerminalThemePalette.Vacation, palette)
            assertTrue(showsBackdrop)
            assertEquals(false, isDark)
            assertTrue(lightStatusIcons)
        }
        assertEquals(AppThemeId.VACATION, AppThemeId.fromStorageKey("vacation"))

        val scheme = VacationTheme.colorScheme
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
        val statuses = with(VacationTheme.colors) { listOf(info, success, warning, danger) }
        for (surface in surfaces) {
            assertEquals(1f, surface.alpha)
            assertTrue(contrast(scheme.onSurface, surface) >= 7f)
            assertTrue(contrast(scheme.onSurfaceVariant, surface) >= 4.5f)
            assertTrue(contrast(scheme.primary, surface) >= 4.5f)
            assertTrue(statuses.all { contrast(it, surface) >= 3f })
        }
        assertTrue(contrast(scheme.onPrimary, scheme.primary) >= 4.5f)
        assertTrue(contrast(scheme.onSecondary, scheme.secondary) >= 4.5f)
        assertTrue(contrast(scheme.onPrimaryContainer, scheme.primaryContainer) >= 7f)
        assertTrue(contrast(scheme.onSecondaryContainer, scheme.secondaryContainer) >= 7f)
        assertTrue(contrast(scheme.inverseOnSurface, scheme.inverseSurface) >= 7f)
        assertTrue(contrast(VacationTerracottaText, scheme.background) >= 4.5f)
        assertTrue(contrast(VacationGoldDeep, scheme.surfaceContainer) >= 4.5f)
        assertTrue(contrast(VacationInkFaint, scheme.surfaceContainerHighest) >= 4.5f)
        val chrome = VacationTheme.chrome
        assertTrue(chrome.primaryAction is PrimaryActionStyle.Brushed)
        assertTrue(contrast(chrome.primaryAction.content, VacationTerracotta) >= 4.5f)
        assertTrue(contrast(chrome.primaryAction.content, VacationTerracottaDeep) >= 4.5f)
        assertTrue(contrast(chrome.titleBar.content, VacationEmeraldBarTop) >= 7f)
        assertTrue(contrast(chrome.titleBar.content, VacationEmeraldBarBottom) >= 7f)
        assertTrue(contrast(chrome.titleBar.mutedContent, VacationEmeraldBarTop) >= 4.5f)
        assertTrue(contrast(VacationSuccess, VacationLotusJade) >= 4.5f)
        assertTrue(contrast(VacationInk, VacationGoldLight) >= 4.5f)
        assertTrue(contrast(VacationOnTerracottaBlushMuted, VacationTerracottaBlush) >= 4.5f)
        assertTrue(contrast(chrome.panelHeader.content, VacationAlabaster) >= 7f)
        assertTrue(chrome.titleBar.vacation != null)
        assertTrue(chrome.backdrop is Backdrop.Vacation)
    }

    @Test
    fun feverMuseumThemeMaintainsReadableContrastAndTerminalPalette() {
        var palette: TerminalThemePalette? = null
        var showsBackdrop = false
        var isDark = false
        var lightStatusIcons = false
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.FEVER_MUSEUM) {
                palette = AppTheme.terminalPalette
                showsBackdrop = AppTheme.chrome.panesShowBackdrop
                isDark = AppTheme.isDark
                lightStatusIcons = AppTheme.lightStatusBarIcons
            }
        }

        composeRule.runOnIdle {
            assertEquals(TerminalThemePalette.FeverMuseum, palette)
            assertTrue(showsBackdrop)
            assertTrue(isDark)
            assertTrue(lightStatusIcons)
        }
        assertEquals(AppThemeId.FEVER_MUSEUM, AppThemeId.fromStorageKey("fever_museum"))

        val scheme = FeverMuseumTheme.colorScheme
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
        val statuses = with(FeverMuseumTheme.colors) { listOf(info, success, warning, danger) }
        for (surface in surfaces) {
            assertEquals(1f, surface.alpha)
            assertTrue(contrast(scheme.onSurface, surface) >= 7f)
            assertTrue(contrast(scheme.onSurfaceVariant, surface) >= 4.5f)
            assertTrue(contrast(scheme.primary, surface) >= 4.5f)
            assertTrue(statuses.all { contrast(it, surface) >= 3f })
        }
        assertTrue(contrast(scheme.onPrimary, scheme.primary) >= 4.5f)
        assertTrue(contrast(scheme.onSecondary, scheme.secondary) >= 4.5f)
        assertTrue(contrast(scheme.onPrimaryContainer, scheme.primaryContainer) >= 7f)
        assertTrue(contrast(scheme.onSecondaryContainer, scheme.secondaryContainer) >= 7f)
        assertTrue(contrast(scheme.inverseOnSurface, scheme.inverseSurface) >= 7f)
        assertTrue(contrast(FeverMuseumParchmentFaint, scheme.surfaceContainerHighest) >= 4.5f)
        val chrome = FeverMuseumTheme.chrome
        assertTrue(chrome.primaryAction is PrimaryActionStyle.Brushed)
        assertTrue(contrast(chrome.primaryAction.content, FeverMuseumCrimson) >= 4.5f)
        assertTrue(contrast(chrome.primaryAction.content, FeverMuseumCrimsonDeep) >= 7f)
        assertTrue(contrast(chrome.titleBar.content, FeverMuseumOxbloodTop) >= 7f)
        assertTrue(contrast(chrome.titleBar.content, FeverMuseumOxbloodBottom) >= 7f)
        assertTrue(contrast(chrome.titleBar.mutedContent, FeverMuseumOxbloodTop) >= 4.5f)
        assertTrue(contrast(FeverMuseumVerdigris, FeverMuseumVerdigrisContainer) >= 4.5f)
        assertTrue(contrast(FeverMuseumGoldLight, FeverMuseumPlaqueBg) >= 4.5f)
        assertTrue(contrast(FeverMuseumOnCrimsonMuted, FeverMuseumCrimsonContainer) >= 4.5f)
        assertTrue(chrome.titleBar.feverMuseum != null)
        assertTrue(chrome.backdrop is Backdrop.FeverMuseum)
    }

    @Test
    fun parisThemeMaintainsReadableContrastAndTerminalPalette() {
        var palette: TerminalThemePalette? = null
        var showsBackdrop = false
        var isDark = true
        var lightStatusIcons = false
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.PARIS) {
                palette = AppTheme.terminalPalette
                showsBackdrop = AppTheme.chrome.panesShowBackdrop
                isDark = AppTheme.isDark
                lightStatusIcons = AppTheme.lightStatusBarIcons
            }
        }

        composeRule.runOnIdle {
            assertEquals(TerminalThemePalette.Paris, palette)
            assertTrue(showsBackdrop)
            assertFalse(isDark)
            assertTrue(lightStatusIcons)
        }
        assertEquals(AppThemeId.PARIS, AppThemeId.fromStorageKey("paris"))

        val scheme = ParisTheme.colorScheme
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
        val statuses = with(ParisTheme.colors) { listOf(info, success, warning, danger) }
        for (surface in surfaces) {
            assertEquals(1f, surface.alpha)
            assertTrue(contrast(scheme.onSurface, surface) >= 7f)
            assertTrue(contrast(scheme.onSurfaceVariant, surface) >= 4.5f)
            assertTrue(contrast(scheme.primary, surface) >= 4.5f)
            assertTrue(statuses.all { contrast(it, surface) >= 3f })
        }
        assertTrue(contrast(scheme.onPrimary, scheme.primary) >= 4.5f)
        assertTrue(contrast(scheme.onSecondary, scheme.secondary) >= 4.5f)
        assertTrue(contrast(scheme.onPrimaryContainer, scheme.primaryContainer) >= 7f)
        assertTrue(contrast(scheme.onSecondaryContainer, scheme.secondaryContainer) >= 7f)
        assertTrue(contrast(scheme.inverseOnSurface, scheme.inverseSurface) >= 7f)
        assertTrue(contrast(ParisInkFaint, scheme.surfaceContainerHighest) >= 4.5f)
        val chrome = ParisTheme.chrome
        assertTrue(chrome.primaryAction is PrimaryActionStyle.Brushed)
        assertTrue(contrast(chrome.primaryAction.content, ParisRouge) >= 4.5f)
        assertTrue(contrast(chrome.primaryAction.content, ParisRougeDeep) >= 7f)
        assertTrue(contrast(chrome.titleBar.content, ParisEnamelTop) >= 7f)
        assertTrue(contrast(chrome.titleBar.content, ParisEnamelBottom) >= 7f)
        assertTrue(contrast(chrome.titleBar.mutedContent, ParisEnamelTop) >= 4.5f)
        assertTrue(contrast(ParisSuccess, ParisBouquinisteMint) >= 4.5f)
        assertTrue(contrast(ParisHeroBadgeText, ParisHeroBadgeBg) >= 7f)
        assertTrue(contrast(ParisOnRoseBlushMuted, ParisRoseBlush) >= 4.5f)
        assertTrue(chrome.titleBar.paris != null)
        assertTrue(chrome.backdrop is Backdrop.Paris)
    }

    @Test
    fun halftoneJellyfishDarkThemeMaintainsReadableContrastAndTerminalPalette() {
        var palette: TerminalThemePalette? = null
        var showsBackdrop = false
        var isDark = false
        var lightStatusIcons = false
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.HALFTONE_JELLYFISH_DARK) {
                palette = AppTheme.terminalPalette
                showsBackdrop = AppTheme.chrome.panesShowBackdrop
                isDark = AppTheme.isDark
                lightStatusIcons = AppTheme.lightStatusBarIcons
            }
        }

        composeRule.runOnIdle {
            assertEquals(TerminalThemePalette.HalftoneJellyfishDark, palette)
            assertTrue(showsBackdrop)
            assertTrue(isDark)
            assertTrue(lightStatusIcons)
        }
        assertEquals(
            AppThemeId.HALFTONE_JELLYFISH_DARK,
            AppThemeId.fromStorageKey("halftone_jellyfish_dark"),
        )
        assertHalftoneJellyfishContrast(HalftoneJellyfishDarkTheme, expectedIsDark = true)
    }

    @Test
    fun halftoneJellyfishLightThemeMaintainsReadableContrastAndTerminalPalette() {
        var palette: TerminalThemePalette? = null
        var showsBackdrop = false
        var isDark = true
        var lightStatusIcons = true
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.HALFTONE_JELLYFISH_LIGHT) {
                palette = AppTheme.terminalPalette
                showsBackdrop = AppTheme.chrome.panesShowBackdrop
                isDark = AppTheme.isDark
                lightStatusIcons = AppTheme.lightStatusBarIcons
            }
        }

        composeRule.runOnIdle {
            assertEquals(TerminalThemePalette.HalftoneJellyfishLight, palette)
            assertTrue(showsBackdrop)
            assertEquals(false, isDark)
            assertEquals(false, lightStatusIcons)
        }
        assertEquals(
            AppThemeId.HALFTONE_JELLYFISH_LIGHT,
            AppThemeId.fromStorageKey("halftone_jellyfish_light"),
        )
        assertHalftoneJellyfishContrast(HalftoneJellyfishLightTheme, expectedIsDark = false)
    }

    private fun assertHalftoneJellyfishContrast(spec: AppThemeSpec, expectedIsDark: Boolean) {
        val scheme = spec.colorScheme
        val chrome = spec.chrome
        val backdrop = chrome.backdrop as Backdrop.HalftoneJellyfish
        val texture = backdrop.texture
        assertEquals(expectedIsDark, texture.isDark)
        assertTrue(chrome.panesShowBackdrop)
        assertTrue(chrome.titleBar.halftone != null)
        assertTrue(chrome.panelHeader.halftone != null)

        val surfaces =
            listOf(
                scheme.background,
                scheme.surface,
                scheme.surfaceContainerLowest,
                scheme.surfaceContainerLow,
                scheme.surfaceContainer,
                scheme.surfaceContainerHigh,
                scheme.surfaceContainerHighest,
                texture.elevatedSurface,
            )
        val statuses = with(spec.colors) { listOf(info, success, warning, danger) }
        for (surface in surfaces) {
            assertEquals(1f, surface.alpha)
            assertTrue(contrast(scheme.onSurface, surface) >= 7f)
            assertTrue(contrast(scheme.onSurfaceVariant, surface) >= 4.5f)
            assertTrue(contrast(scheme.primary, surface) >= 4.5f)
            assertTrue(statuses.all { contrast(it, surface) >= 3f })
        }
        assertTrue(contrast(scheme.onPrimary, scheme.primary) >= 4.5f)
        assertTrue(contrast(scheme.onPrimaryContainer, scheme.primaryContainer) >= 4.5f)
        assertTrue(contrast(scheme.onSecondaryContainer, scheme.secondaryContainer) >= 4.5f)
        assertTrue(contrast(scheme.inverseOnSurface, scheme.inverseSurface) >= 7f)
        assertTrue(contrast(chrome.primaryAction.content, chrome.primaryAction.fill) >= 4.5f)
        assertTrue(contrast(texture.selectedChipContent, texture.selectedChipBg) >= 4.5f)
        // A selected drawer card's summary and status colors, and the finished-tabs badge.
        val selectedMuted = texture.selectedChipContent.copy(alpha = 0.78f)
        val selectedSummary = selectedMuted.compositeOver(texture.selectedChipBg)
        assertTrue(contrast(selectedSummary, texture.selectedChipBg) >= 4.5f)
        assertTrue(statuses.all { contrast(it, texture.selectedChipBg) >= 3f })
        val success = spec.colors.success
        val badge = success.copy(alpha = 0.16f).compositeOver(scheme.background)
        assertTrue(contrast(success, badge) >= 4.5f)
        assertEquals(1f, texture.heroBackground.alpha)
        assertTrue(contrast(texture.heroTitle, texture.heroBackground) >= 7f)
        assertTrue(contrast(texture.heroSubtitle, texture.heroBackground) >= 4.5f)
        assertTrue(
            contrast(
                texture.heroBadgeText,
                texture.heroBadgeBg.compositeOver(texture.heroBackground),
            ) >= 4.5f,
        )
    }

    @Test
    fun retroDesktopThemeMaintainsReadableContrastAndTerminalPalette() {
        var palette: TerminalThemePalette? = null
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.RETRO_DESKTOP) {
                palette = AppTheme.terminalPalette
            }
        }

        composeRule.runOnIdle { assertEquals(TerminalThemePalette.Retro, palette) }
        val scheme = RetroDesktopTheme.colorScheme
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
        val statuses = with(RetroDesktopTheme.colors) { listOf(info, success, warning, danger) }
        for (surface in surfaces) {
            assertEquals(1f, surface.alpha)
            assertTrue(contrast(scheme.onSurface, surface) >= 7f)
            assertTrue(contrast(scheme.onSurfaceVariant, surface) >= 4.5f)
            assertTrue(statuses.all { contrast(it, surface) >= 3f })
        }
        assertTrue(contrast(RetroInkDisabled, RetroButtonFaceDisabled) >= 4.5f)
        assertTrue(contrast(scheme.onPrimary, scheme.primary) >= 4.5f)
        val chrome = RetroDesktopTheme.chrome
        assertTrue(contrast(chrome.primaryAction.content, chrome.primaryAction.fill) >= 4.5f)
        assertTrue(contrast(chrome.titleBar.content, Color(0xFF0053EE)) >= 4.5f)
        for (face in RetroTitleBarFallbackColors) {
            assertTrue(contrast(chrome.titleBar.content, face) >= 4.5f)
            assertTrue(contrast(chrome.titleBar.mutedContent, face) >= 4.5f)
        }
        val selected = checkNotNull(chrome.selectedRow)
        assertTrue(contrast(selected.content, RetroSelection) >= 4.5f)
        assertTrue(contrast(selected.content, RetroSelectedRow) >= 7f)
        assertTrue(contrast(selected.mutedContent, RetroSelectedRow) >= 4.5f)
        // The drawer's header card is pale, down to the deepest blue along its bottom edge.
        val header = chrome.panelHeader
        for (face in RetroTaskHeaderColors) {
            assertTrue(contrast(header.content, face) >= 7f)
            assertTrue(contrast(header.mutedContent, face) >= 4.5f)
            // Meter readings are set in the status colors, so they count as text here.
            with(header.semantic) {
                for (status in listOf(info, success, warning, danger)) {
                    assertTrue(contrast(status, face) >= 4.5f)
                }
                assertTrue(contrast(idle, face) >= 3f)
            }
        }
    }

    @Test
    fun midnightThemeMaintainsReadableContrastAndTerminalPalette() {
        var palette: TerminalThemePalette? = null
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) { palette = AppTheme.terminalPalette }
        }

        composeRule.runOnIdle { assertEquals(TerminalThemePalette.Midnight, palette) }
        val scheme = MidnightTheme.colorScheme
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
        val statuses = with(MidnightTheme.colors) { listOf(info, success, warning, danger) }
        for (surface in surfaces) {
            assertEquals(1f, surface.alpha)
            assertTrue(contrast(scheme.onSurface, surface) >= 7f)
            assertTrue(contrast(scheme.onSurfaceVariant, surface) >= 4.5f)
            assertTrue(contrast(scheme.primary, surface) >= 4.5f)
            assertTrue(statuses.all { contrast(it, surface) >= 3f })
        }
        assertTrue(contrast(scheme.onPrimary, scheme.primary) >= 7f)
        val chrome = MidnightTheme.chrome
        assertTrue(chrome.primaryAction is PrimaryActionStyle.Brushed)
        assertTrue(contrast(chrome.primaryAction.content, MidnightActionStart) >= 4.5f)
        assertTrue(contrast(chrome.primaryAction.content, MidnightActionEnd) >= 4.5f)
        assertEquals(DarkOutlineVariant, chrome.titleBar.bottomDivider)
        assertTrue(contrast(MidnightInkDisabled, scheme.surfaceContainerHigh) >= 4.5f)
        // Cards, and the panels they lie on, are distinct steps.
        assertTrue(scheme.surface.luminance() < scheme.surfaceContainer.luminance())
        assertTrue(
            scheme.surfaceContainer.luminance() < scheme.surfaceContainerHigh.luminance(),
        )
    }

    @Test
    fun daylightThemeMaintainsReadableContrastAndTerminalPalette() {
        var palette: TerminalThemePalette? = null
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.DAYLIGHT) { palette = AppTheme.terminalPalette }
        }

        composeRule.runOnIdle { assertEquals(TerminalThemePalette.Daylight, palette) }
        val scheme = DaylightTheme.colorScheme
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
        val statuses = with(DaylightTheme.colors) { listOf(info, success, warning, danger) }
        for (surface in surfaces) {
            assertEquals(1f, surface.alpha)
            assertTrue(contrast(scheme.onSurface, surface) >= 7f)
            assertTrue(contrast(scheme.onSurfaceVariant, surface) >= 4.5f)
            assertTrue(contrast(scheme.primary, surface) >= 4.5f)
            assertTrue(statuses.all { contrast(it, surface) >= 3f })
        }
        assertTrue(contrast(scheme.onPrimary, scheme.primary) >= 4.5f)
        assertNotEquals(LightSurfaceContainerHigh, LightOutlineVariant)
        assertEquals(LightOutlineVariant, DaylightTheme.chrome.titleBar.bottomDivider)
        assertTrue(contrast(DaylightInkDisabled, scheme.surfaceContainerHigh) >= 4.5f)
        val washes =
            listOf(
                DaylightHeaderTop,
                DaylightHeaderBottom,
                DaylightHeroGround,
                DaylightHeroGroundBlue,
                DaylightHeroGroundMint,
            )
        for (wash in washes) {
            assertTrue(contrast(scheme.onSurface, wash) >= 7f)
            assertTrue(contrast(scheme.onSurfaceVariant, wash) >= 4.5f)
            assertTrue(statuses.all { contrast(it, wash) >= 3f })
        }
    }

    @Test
    fun inkedThemesLetterStatusesInReadableColors() {
        for (theme in listOf(ComicTheme, SteampunkTheme)) {
            val inks = (theme.chrome.panels as PanelStyle.Inked).inks
            val colors = theme.colors
            for (surface in listOf(inks.page, inks.panel)) {
                for (status in listOf(colors.info, colors.success, colors.warning, colors.danger)) {
                    assertTrue("$status on ${theme.id}", contrast(status, surface) >= 4.5f)
                }
            }
            assertTrue(contrast(colors.onWarning, colors.warning) >= 4.5f)
        }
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
                AppThemeId.CYBERPUNK,
                AppThemeId.CHRISTMAS,
                AppThemeId.GARDEN_TEA,
                AppThemeId.VACATION,
                AppThemeId.FEVER_MUSEUM,
                AppThemeId.PARIS,
                AppThemeId.HALFTONE_JELLYFISH_DARK,
                AppThemeId.HALFTONE_JELLYFISH_LIGHT,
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
    fun handDrawnTextBoxTakesTypedTextAndKeepsItsLabel() {
        var theme by mutableStateOf(AppThemeId.COMIC)
        var text by mutableStateOf("")
        composeRule.setContent {
            AgentsTermTheme(theme = theme) {
                ThemedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("Host") },
                    modifier = Modifier.testTag("field"),
                )
            }
        }

        for (id in listOf(AppThemeId.COMIC, AppThemeId.STEAMPUNK)) {
            theme = id
            text = ""
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("field").performTextInput("devbox")
            composeRule.runOnIdle { assertEquals("$id", "devbox", text) }
            composeRule.onNodeWithText("Host", useUnmergedTree = true).assertIsDisplayed()
        }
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
        var popupAlpha = 0f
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
                popupAlpha = AppTheme.surfaces.popupContainer.alpha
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
            assertEquals("$candidate popupContainer must be opaque", 1f, popupAlpha)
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
