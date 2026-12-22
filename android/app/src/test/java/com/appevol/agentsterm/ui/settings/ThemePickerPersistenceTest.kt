package com.appevol.agentsterm.ui.settings

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.appevol.agentsterm.storage.SettingsStore
import com.appevol.agentsterm.terminal.model.TerminalThemePalette
import com.appevol.agentsterm.ui.terminal.terminalThemePalette
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import com.appevol.agentsterm.ui.theme.AppThemeId
import com.appevol.agentsterm.ui.theme.PtyTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class ThemePickerPersistenceTest {

    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun missingOrUnknownStoredThemeFallsBackToDefaultTheme() {
        assertEquals(AppThemeId.Default, AppThemeId.fromStorageKey(null))
        assertEquals(
            AppThemeId.Default,
            AppThemeId.fromStorageKey("a_theme_from_a_newer_build"),
        )

        val store = SettingsStore(ApplicationProvider.getApplicationContext<Context>())
        assertEquals(AppThemeId.Default, store.loadAppTheme())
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
        composeRule.runOnIdle { assertEquals(TerminalThemePalette.Midnight, palette) }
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
            assertEquals(TerminalThemePalette.Daylight, palette)
            appTheme = AppThemeId.MIDNIGHT
        }
        composeRule.runOnIdle { assertEquals(TerminalThemePalette.Midnight, palette) }
    }

    @Test
    fun hacking90sSupportsExplicitPtyOverride() {
        var ptyTheme by mutableStateOf(PtyTheme.FOLLOW_APP)
        var palette = TerminalThemePalette.Light
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.HACKING_90S) {
                palette = terminalThemePalette(ptyTheme)
            }
        }

        composeRule.runOnIdle { assertEquals(TerminalThemePalette.Hacking90s, palette) }
        ptyTheme = PtyTheme.LIGHT
        composeRule.runOnIdle { assertEquals(TerminalThemePalette.Light, palette) }
        ptyTheme = PtyTheme.DARK
        composeRule.runOnIdle { assertEquals(TerminalThemePalette.Dark, palette) }
    }

    @Test
    fun themePickerOffersEveryThemeAndReportsTheTappedOne() {
        var selected by mutableStateOf(AppThemeId.RETRO_DESKTOP)
        composeRule.setContent {
            AgentsTermTheme(theme = selected) {
                AppearanceScreen(
                    appTheme = selected,
                    onSelectTheme = { selected = it },
                    onBack = {},
                )
            }
        }

        composeRule.onNodeWithTag("theme_option_retro_desktop").assertIsSelected()
        for (theme in AppThemeId.entries.reversed()) {
            val tag = "theme_option_${theme.storageKey}"
            composeRule.onNodeWithTag("appearance_list").performScrollToNode(hasTestTag(tag))
            composeRule.onNodeWithTag(tag).performClick()
            composeRule.waitForIdle()
            assertEquals(theme, selected)
            composeRule.onNodeWithTag(tag).assertIsSelected()
        }
        composeRule
            .onNodeWithTag("appearance_list")
            .performScrollToNode(hasTestTag("theme_option_midnight"))
        composeRule.onNodeWithTag("theme_option_midnight").assertIsNotSelected()
    }

    @Test
    fun appearanceFiltersByBrightnessAndUpdatesActiveBanner() {
        var selected by mutableStateOf(AppThemeId.RETRO_DESKTOP)
        composeRule.setContent {
            AgentsTermTheme(theme = selected) {
                AppearanceScreen(
                    appTheme = selected,
                    onSelectTheme = { selected = it },
                    onBack = {},
                )
            }
        }

        composeRule.onNodeWithTag("theme_filter_dark").performClick()
        composeRule.onNodeWithTag("theme_option_midnight").assertExists()
        composeRule.onNodeWithTag("theme_option_daylight").assertDoesNotExist()
        composeRule.onNodeWithTag("theme_option_system").assertDoesNotExist()

        composeRule.onNodeWithTag("theme_option_midnight").performClick()
        composeRule.waitForIdle()
        assertEquals(AppThemeId.MIDNIGHT, selected)
        composeRule
            .onNode(
                hasTestTag("active_theme_summary") and hasAnyDescendant(hasText("Midnight")),
            )
            .assertExists()

        composeRule.onNodeWithTag("theme_filter_light").performClick()
        composeRule.onNodeWithTag("theme_option_daylight").assertExists()
        composeRule.onNodeWithTag("theme_option_midnight").assertDoesNotExist()
        composeRule.onNodeWithTag("theme_option_system").assertDoesNotExist()

        composeRule.onNodeWithTag("theme_filter_all").performClick()
        composeRule
            .onNodeWithTag("appearance_list")
            .performScrollToNode(hasTestTag("theme_option_system"))
        composeRule.onNodeWithTag("theme_option_system").assertExists()
    }
}
