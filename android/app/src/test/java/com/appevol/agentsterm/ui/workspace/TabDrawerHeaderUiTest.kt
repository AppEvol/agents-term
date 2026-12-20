package com.appevol.agentsterm.ui.workspace

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.AgentModelOption
import com.appevol.agentsterm.data.AvailableAgentInfo
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import com.appevol.agentsterm.ui.theme.AppThemeId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
                    status = if (it == 1) TabStatus.IDLE else TabStatus.DONE,
                )
            }
        val state =
            WorkspaceChromeState(
                connectionState = ConnectionState.CONNECTED,
                tabs = tabs,
            )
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
            val drawerBounds = composeRule.onNodeWithTag("workspace_drawer").getBoundsInRoot()
            val headerNode =
                composeRule.onNodeWithTag("drawer_open_tabs_header").assertIsDisplayed()
            headerNode.assertTextEquals("PERSISTENT TABS (12)")
            assertTrue(
                "drawer_open_tabs_header wrapped in $candidate: ${headerNode.getBoundsInRoot().height}",
                headerNode.getBoundsInRoot().height < 34.dp,
            )
            val badgeNode =
                composeRule.onNodeWithTag("drawer_finished_count_badge").assertIsDisplayed()
            val closeNode =
                composeRule.onNodeWithTag("drawer_close_finished_button").assertIsDisplayed()
            val badgeBounds = badgeNode.getBoundsInRoot()
            val closeBounds = closeNode.getBoundsInRoot()
            // One line of label text is about 25dp tall with its padding; two would be 46dp.
            assertTrue(
                "drawer_finished_count_badge is ${badgeBounds.height} tall in $candidate: its text wrapped",
                badgeBounds.height < 34.dp,
            )
            assertTrue(
                "drawer_close_finished_button is ${closeBounds.height} tall in $candidate: its text wrapped",
                closeBounds.height < 34.dp,
            )
            assertTrue(
                "Finished badge (${badgeBounds.right}) overlaps Close finished (${closeBounds.left}) in $candidate",
                badgeBounds.right <= closeBounds.left,
            )
            assertTrue(
                "Close finished (${closeBounds.right}) clips outside drawer (${drawerBounds.right}) in $candidate",
                closeBounds.right <= drawerBounds.right,
            )
        }
    }

    @Test
    fun pinnedTabsAppearFirstWithDividerAndHideCloseFinishedWhenOnlyPinnedAreDone() {
        val unpinnedIdle =
            TabRecord(
                id = "tab_u1",
                title = "Unpinned",
                agent = AgentKind.Claude,
                cwd = "/home",
                status = TabStatus.IDLE,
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
                    connectionState = ConnectionState.CONNECTED,
                    tabs = listOf(unpinnedIdle, pinnedDone),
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
            state =
                state.copy(tabs = listOf(unpinnedIdle.copy(status = TabStatus.DONE), pinnedDone))
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("drawer_close_finished_button").assertIsDisplayed()
    }

    @Test
    fun formatDrawerTabModelLabelResolvesKnownCatalogModelsAndSkipsDefaultsAndShell() {
        val serverInfo =
            ServerInfo(
                version = "1.0.0",
                hostname = "dev-vm",
                agents =
                    listOf(
                        AvailableAgentInfo(
                            type = AgentKind.Claude,
                            name = "Claude Code",
                            label = "Claude Code",
                            defaultModel = "claude-sonnet-5-5",
                            models =
                                listOf(
                                    AgentModelOption(id = "claude-opus-5-5", name = "Opus 5.5"),
                                    AgentModelOption(id = "claude-sonnet-5-5", name = "Sonnet 5.5"),
                                ),
                        ),
                        AvailableAgentInfo(
                            type = AgentKind.Codex,
                            name = "Codex CLI",
                            label = "Codex CLI",
                            models =
                                listOf(
                                    AgentModelOption(id = "gpt-5.4-codex", name = "GPT-5.4 Codex"),
                                ),
                        ),
                    ),
            )
        val knownClaude =
            TabRecord(
                id = "tab_known_claude",
                title = "Claude Known",
                agent = AgentKind.Claude,
                cwd = "/home/dev/app",
                model = "claude-opus-5-5",
            )
        val knownCodex =
            TabRecord(
                id = "tab_known_codex",
                title = "Codex Known",
                agent = AgentKind.Codex,
                cwd = "/home/dev/daemon",
                model = "gpt-5.4-codex",
            )
        val customModel =
            TabRecord(
                id = "tab_custom",
                title = "Claude Custom",
                agent = AgentKind.Claude,
                cwd = "/home/dev/exp",
                model = "claude-custom-exp",
            )
        val defaultModelTab =
            TabRecord(
                id = "tab_default",
                title = "Claude Default",
                agent = AgentKind.Claude,
                cwd = "/home/dev/default",
                model = null,
            )
        val shellTab =
            TabRecord(
                id = "tab_shell",
                title = "Shell",
                agent = AgentKind.Shell,
                cwd = "/home/dev/shell",
                model = "stale-shell-model",
            )

        assertEquals("Opus 5.5", formatDrawerTabModelLabel(knownClaude, serverInfo.agents))
        assertEquals("GPT-5.4 Codex", formatDrawerTabModelLabel(knownCodex, serverInfo.agents))
        assertEquals("claude-custom-exp", formatDrawerTabModelLabel(customModel, serverInfo.agents))
        assertNull(formatDrawerTabModelLabel(defaultModelTab, serverInfo.agents))
        assertNull(formatDrawerTabModelLabel(shellTab, serverInfo.agents))
    }

    @Test
    fun drawerTabCardsShowOnlyStatusIconTitleSummaryAndVerticalActionStack() {
        val serverInfo =
            ServerInfo(
                version = "1.0.0",
                hostname = "dev-vm",
                agents =
                    listOf(
                        AvailableAgentInfo(
                            type = AgentKind.Claude,
                            name = "Claude Code",
                            label = "Claude Code",
                            models =
                                listOf(
                                    AgentModelOption(id = "claude-opus-5-5", name = "Opus 5.5"),
                                ),
                        ),
                    ),
            )
        val workingTab =
            TabRecord(
                id = "tab_working",
                title = "cpu and ram load",
                agent = AgentKind.Claude,
                cwd = "/home/dev/agents-term",
                model = "claude-opus-5-5",
                status = TabStatus.WORKING,
                taskSummary = "Add live CPU and RAM health monitoring below the machine card",
            )
        val finishedTab =
            TabRecord(
                id = "tab_finished",
                title = "update ghost",
                agent = AgentKind.Claude,
                cwd = "/home/dev/agents-term",
                status = TabStatus.DONE,
                taskSummary = "Update the Ghost lib version",
            )
        val state =
            WorkspaceChromeState(
                connectionState = ConnectionState.CONNECTED,
                serverInfo = serverInfo,
                tabs = listOf(workingTab, finishedTab),
                selectedTabId = workingTab.id,
            )

        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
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

        // Status icons and summaries remain visible.
        composeRule
            .onNodeWithTag("drawer_tab_status_tab_working", useUnmergedTree = true)
            .assertIsDisplayed()
        composeRule
            .onNodeWithTag("drawer_tab_done_icon_tab_finished", useUnmergedTree = true)
            .assertIsDisplayed()
        composeRule
            .onNodeWithTag("drawer_tab_summary_tab_working", useUnmergedTree = true)
            .assertIsDisplayed()
        composeRule
            .onNodeWithTag("drawer_tab_summary_tab_finished", useUnmergedTree = true)
            .assertIsDisplayed()

        // Redundant metadata and status text rows are omitted from the tab cards.
        composeRule.onNodeWithText("Claude Code · agents-term").assertDoesNotExist()
        composeRule.onNodeWithText("Opus 5.5").assertDoesNotExist()
        composeRule.onNodeWithText("Working").assertDoesNotExist()
        composeRule.onNodeWithText("Waiting for instructions").assertDoesNotExist()
        composeRule.onNodeWithText("Finished").assertDoesNotExist()
        composeRule.onNodeWithText("Task finished · safe to close").assertDoesNotExist()

        // Pin and close/delete buttons stack vertically on the trailing edge.
        val pinBounds = composeRule.onNodeWithTag("pin_tab_tab_working").getBoundsInRoot()
        val deleteBounds = composeRule.onNodeWithTag("delete_tab_tab_working").getBoundsInRoot()
        assertTrue(
            "Expected pin button ($pinBounds) vertically above delete button ($deleteBounds)",
            pinBounds.bottom <= deleteBounds.top + 1.dp,
        )
        assertEquals(
            "Expected pin and delete buttons to align horizontally",
            pinBounds.left.value,
            deleteBounds.left.value,
            1f,
        )
    }

    @Test
    fun thumbFirstDrawerPlacesNewTabAndNotesSearchAtBottomBelowTabs() {
        val state =
            WorkspaceChromeState(
                tabs =
                    listOf(
                        TabRecord(
                            id = "tab_1",
                            title = "Primary",
                            agent = AgentKind.Claude,
                            cwd = "/home",
                        ),
                    ),
            )

        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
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

        val tabsHeaderBounds =
            composeRule.onNodeWithTag("drawer_open_tabs_header").getBoundsInRoot()
        val recentBounds =
            composeRule.onNodeWithTag("drawer_recently_closed_button").getBoundsInRoot()
        val settingsBounds =
            composeRule.onNodeWithTag("drawer_app_settings_button").getBoundsInRoot()
        val notesBounds = composeRule.onNodeWithTag("drawer_tab_notes").getBoundsInRoot()
        val searchBounds = composeRule.onNodeWithTag("drawer_tab_search_toggle").getBoundsInRoot()
        val newTabBounds = composeRule.onNodeWithTag("drawer_new_tab_button").getBoundsInRoot()

        assertTrue(
            "Expected tabs header above Recently closed ($tabsHeaderBounds vs $recentBounds)",
            tabsHeaderBounds.bottom < recentBounds.top,
        )
        assertTrue(
            "Expected Recently closed above Settings ($recentBounds vs $settingsBounds)",
            recentBounds.bottom <= settingsBounds.top,
        )
        assertTrue(
            "Expected Settings above Notes ($settingsBounds vs $notesBounds)",
            settingsBounds.bottom <= notesBounds.top,
        )
        assertTrue(
            "Expected Notes and Search above New Tab ($notesBounds / $searchBounds vs $newTabBounds)",
            notesBounds.bottom <= newTabBounds.top && searchBounds.bottom <= newTabBounds.top,
        )
    }
}
