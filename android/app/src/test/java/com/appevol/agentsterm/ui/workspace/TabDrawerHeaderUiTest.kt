package com.appevol.agentsterm.ui.workspace

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import com.appevol.agentsterm.ui.theme.AppThemeId
import org.junit.Assert.assertEquals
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
                TabRecord(
                    id = "tab_$it",
                    title = "Tab $it",
                    agent = AgentKind.Claude,
                    cwd = "/home",
                )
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

    @Test
    fun pinnedTabsAppearFirstWithDividerAndHideCloseFinishedWhenOnlyPinnedAreDone() {
        val unpinnedDone =
            TabRecord(
                id = "tab_u1",
                title = "Unpinned",
                agent = AgentKind.Claude,
                cwd = "/home",
                status = TabStatus.DONE,
            )
        val pinnedDone =
            TabRecord(
                id = "tab_p1",
                title = "Pinned",
                agent = AgentKind.Agy,
                cwd = "/home",
                status = TabStatus.DONE,
                pinned = true,
            )
        var state by
            mutableStateOf(
                WorkspaceChromeState(
                    tabs = listOf(unpinnedDone, pinnedDone),
                    finishedTabIds = setOf("tab_p1"),
                ),
            )
        val toggledPins = mutableListOf<Pair<String, Boolean>>()
        val deletedIds = mutableListOf<String>()

        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                TabDrawerContent(
                    state = state,
                    onSelectTab = {},
                    onNewTab = {},
                    onDeleteTab = { deletedIds += it },
                    onTogglePinTab = { tab, pin -> toggledPins += tab.id to pin },
                    onOpenSettings = {},
                    onReconnect = {},
                )
            }
        }

        composeRule.waitForIdle()
        // Pinned tab renders above unpinned tab with a divider between them.
        val pinnedTop = composeRule.onNodeWithTag("drawer_tab_tab_p1").getBoundsInRoot().top
        val unpinnedTop = composeRule.onNodeWithTag("drawer_tab_tab_u1").getBoundsInRoot().top
        assertTrue(
            "Expected pinned tab ($pinnedTop) above unpinned ($unpinnedTop)",
            pinnedTop < unpinnedTop,
        )
        composeRule.onNodeWithTag("drawer_pinned_divider").assertIsDisplayed()

        // Only a pinned tab is finished -> finished badge shows, but Close finished button is
        // hidden.
        composeRule.onNodeWithTag("drawer_finished_count_badge").assertIsDisplayed()
        assertTrue(
            composeRule
                .onAllNodesWithTag("drawer_close_finished_button")
                .fetchSemanticsNodes()
                .isEmpty(),
        )

        // Pin and delete controls both work directly on pinned and unpinned tabs.
        composeRule.onNodeWithTag("pin_tab_tab_p1").performClick()
        composeRule.onNodeWithTag("pin_tab_tab_u1").performClick()
        composeRule.onNodeWithTag("delete_tab_tab_p1").performClick()
        assertEquals(listOf("tab_p1" to false, "tab_u1" to true), toggledPins)
        assertEquals(listOf("tab_p1"), deletedIds)

        // Once an unpinned tab is also finished, Close finished button appears.
        composeRule.runOnIdle {
            state = state.copy(finishedTabIds = setOf("tab_p1", "tab_u1"))
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("drawer_close_finished_button").assertIsDisplayed()
    }
}
