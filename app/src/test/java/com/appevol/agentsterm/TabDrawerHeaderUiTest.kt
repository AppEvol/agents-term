package com.appevol.agentsterm

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import com.appevol.agentsterm.data.AppThemeId
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.ui.TabDrawerContent
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The drawer is 320dp wide. Its tab-list header holds a title, a "N finished" badge and the "Close
 * finished" button, which do not all fit in the wider (monospaced) themes or with a larger system
 * font size.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
// Real text measurement: the default Robolectric graphics make every label a few pixels wide.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TabDrawerHeaderUiTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun finishedBadgeAndCloseFinishedButtonStayOnOneLineInEveryTheme() {
        val tabs =
            (1..12).map {
                TabRecord(id = "tab_$it", title = "Tab $it", agent = "claude", cwd = "/home")
            }
        val state =
            WorkspaceChromeState(tabs = tabs, finishedTabIds = tabs.drop(1).map { it.id }.toSet())
        var theme by mutableStateOf(AppThemeId.entries.first())
        composeRule.setContent {
            // A larger system font size leaves the row short of room in every theme.
            val largerText = Density(LocalDensity.current.density, fontScale = 1.3f)
            CompositionLocalProvider(LocalDensity provides largerText) {
                AgentsTermTheme(theme = theme) {
                    TabDrawerContent(
                        state = state,
                        onSelectTab = {},
                        onNewTab = {},
                        onDeleteTab = {},
                        onOpenSettings = {},
                        onReconnect = {},
                    )
                }
            }
        }

        for (candidate in AppThemeId.entries) {
            theme = candidate
            composeRule.waitForIdle()
            for (tag in listOf("drawer_finished_count_badge", "drawer_close_finished_button")) {
                val node = composeRule.onNodeWithTag(tag).assertIsDisplayed()
                val height = node.getBoundsInRoot().height
                // One line of label text is about 25dp tall with its padding; two would be 46dp.
                assertTrue("$tag is $height tall in $candidate: its text wrapped", height < 34.dp)
            }
        }
    }
}
