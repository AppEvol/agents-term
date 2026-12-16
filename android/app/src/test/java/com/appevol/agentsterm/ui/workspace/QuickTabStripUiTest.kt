package com.appevol.agentsterm.ui.workspace

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.MAX_OPEN_TABS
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp")
class QuickTabStripUiTest {

    @get:Rule val composeRule = createComposeRule()

    private fun makeTabs(count: Int): List<TabRecord> =
        (1..count).map { index ->
            TabRecord(
                id = "tab_$index",
                title = "Workspace tab $index",
                agent = AgentKind.Agy,
                cwd = "/home/ned/projects/agents-term",
                status = if (index % 2 == 0) TabStatus.WORKING else TabStatus.IDLE,
                unread = index == 2,
            )
        }

    @Test
    fun computeScrollTargetBringsOffScreenAndClippedTabsIntoView() {
        // Completely off-screen on the right -> clamps to maxScroll for last tab
        assertEquals(
            385,
            computeQuickTabScrollTarget(
                tabLeft = 636,
                tabRight = 784,
                viewportWidth = 411,
                currentScroll = 0,
                maxScroll = 385,
                edgeMarginPx = 12,
            ),
        )

        // Completely off-screen on the left -> clamps to 0 for first tab
        assertEquals(
            0,
            computeQuickTabScrollTarget(
                tabLeft = 12,
                tabRight = 160,
                viewportWidth = 411,
                currentScroll = 385,
                maxScroll = 385,
                edgeMarginPx = 12,
            ),
        )

        // Partially clipped middle tab on the right -> centers cleanly
        assertEquals(
            193,
            computeQuickTabScrollTarget(
                tabLeft = 324,
                tabRight = 472,
                viewportWidth = 411,
                currentScroll = 0,
                maxScroll = 385,
                edgeMarginPx = 12,
            ),
        )
    }

    @Test
    fun computeScrollTargetReturnsNullWhenTabIsAlreadyVisible() {
        // Already comfortably visible -> no scroll needed
        assertNull(
            computeQuickTabScrollTarget(
                tabLeft = 168,
                tabRight = 316,
                viewportWidth = 411,
                currentScroll = 0,
                maxScroll = 385,
                edgeMarginPx = 12,
            ),
        )

        // First tab at scroll 0 -> no scroll needed
        assertNull(
            computeQuickTabScrollTarget(
                tabLeft = 12,
                tabRight = 160,
                viewportWidth = 411,
                currentScroll = 0,
                maxScroll = 385,
                edgeMarginPx = 12,
            ),
        )

        // Last tab already at maxScroll -> no scroll needed
        assertNull(
            computeQuickTabScrollTarget(
                tabLeft = 636,
                tabRight = 784,
                viewportWidth = 411,
                currentScroll = 385,
                maxScroll = 385,
                edgeMarginPx = 12,
            ),
        )

        // No overflow -> no scroll needed
        assertNull(
            computeQuickTabScrollTarget(
                tabLeft = 12,
                tabRight = 160,
                viewportWidth = 411,
                currentScroll = 0,
                maxScroll = 0,
                edgeMarginPx = 12,
            ),
        )
    }

    @Test
    fun newlyCreatedActiveTabAtEndAutoScrollsIntoView() {
        var tabs by mutableStateOf(makeTabs(4))
        var activeId by mutableStateOf("tab_1")

        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.RETRO_DESKTOP) {
                Box(modifier = Modifier.fillMaxWidth()) {
                    QuickTabStrip(
                        tabs = tabs,
                        activeTabId = activeId,
                        onSelect = { activeId = it },
                    )
                }
            }
        }

        composeRule.waitForIdle()
        val stripBounds = composeRule.onNodeWithTag("quick_tab_strip").getBoundsInRoot()
        composeRule.onNodeWithTag("quick_tab_tab_1").assertIsSelected().assertIsDisplayed()

        // Append a new 5th and 6th tab and activate the newest tab (simulating New Tab creation)
        composeRule.runOnIdle {
            tabs = makeTabs(6)
            activeId = "tab_6"
        }
        composeRule.waitForIdle()

        val activeBounds = composeRule.onNodeWithTag("quick_tab_tab_6").getBoundsInRoot()
        composeRule.onNodeWithTag("quick_tab_tab_6").assertIsSelected().assertIsDisplayed()
        composeRule
            .onNodeWithTag("quick_tab_indicator_tab_6", useUnmergedTree = true)
            .assertIsDisplayed()
        assertTrue(
            "Expected newly created tab_6 ($activeBounds) to be within strip bounds ($stripBounds)",
            activeBounds.left >= stripBounds.left - 1.dp &&
                activeBounds.right <= stripBounds.right + 1.dp,
        )
    }

    @Test
    fun initialOffScreenSelectedTabIsScrolledIntoViewImmediately() {
        val tabs = makeTabs(6)
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                QuickTabStrip(
                    tabs = tabs,
                    activeTabId = "tab_6",
                    onSelect = {},
                )
            }
        }

        composeRule.waitForIdle()
        val stripBounds = composeRule.onNodeWithTag("quick_tab_strip").getBoundsInRoot()
        val activeBounds = composeRule.onNodeWithTag("quick_tab_tab_6").getBoundsInRoot()
        composeRule.onNodeWithTag("quick_tab_tab_6").assertIsSelected().assertIsDisplayed()
        composeRule
            .onNodeWithTag("quick_tab_indicator_tab_6", useUnmergedTree = true)
            .assertIsDisplayed()
        assertTrue(
            "Expected initial active tab_6 ($activeBounds) to be within strip ($stripBounds)",
            activeBounds.left >= stripBounds.left - 1.dp &&
                activeBounds.right <= stripBounds.right + 1.dp,
        )
    }

    @Test
    fun selectingEarlierTabScrollsBackAndOnlySelectedTabShowsBoldIndicator() {
        val tabs = makeTabs(6)
        var activeId by mutableStateOf("tab_6")

        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.DAYLIGHT) {
                QuickTabStrip(
                    tabs = tabs,
                    activeTabId = activeId,
                    finishedTabIds = setOf("tab_3"),
                    onSelect = { activeId = it },
                )
            }
        }

        composeRule.waitForIdle()
        composeRule
            .onNodeWithTag("quick_tab_indicator_tab_6", useUnmergedTree = true)
            .assertIsDisplayed()
        assertTrue(
            composeRule
                .onAllNodesWithTag("quick_tab_indicator_tab_1", useUnmergedTree = true)
                .fetchSemanticsNodes()
                .isEmpty(),
        )

        // Simulate selecting tab_1 from the drawer while scrolled at the far right
        composeRule.runOnIdle { activeId = "tab_1" }
        composeRule.waitForIdle()

        val stripBounds = composeRule.onNodeWithTag("quick_tab_strip").getBoundsInRoot()
        val tab1Bounds = composeRule.onNodeWithTag("quick_tab_tab_1").getBoundsInRoot()
        composeRule.onNodeWithTag("quick_tab_tab_1").assertIsSelected().assertIsDisplayed()
        composeRule.onNodeWithTag("quick_tab_tab_6").assertIsNotSelected()
        composeRule
            .onNodeWithTag("quick_tab_indicator_tab_1", useUnmergedTree = true)
            .assertIsDisplayed()
        assertTrue(
            composeRule
                .onAllNodesWithTag("quick_tab_indicator_tab_6", useUnmergedTree = true)
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        assertTrue(
            "Expected tab_1 ($tab1Bounds) to scroll back into strip ($stripBounds)",
            tab1Bounds.left >= stripBounds.left - 1.dp &&
                tab1Bounds.right <= stripBounds.right + 1.dp,
        )

        // Switching to a middle finished tab centers it into view and keeps both done icon &
        // indicator
        composeRule.runOnIdle { activeId = "tab_3" }
        composeRule.waitForIdle()
        val tab3Bounds = composeRule.onNodeWithTag("quick_tab_tab_3").getBoundsInRoot()
        composeRule.onNodeWithTag("quick_tab_tab_3").assertIsSelected().assertIsDisplayed()
        composeRule
            .onNodeWithTag("quick_tab_done_icon_tab_3", useUnmergedTree = true)
            .assertIsDisplayed()
        composeRule
            .onNodeWithTag("quick_tab_indicator_tab_3", useUnmergedTree = true)
            .assertIsDisplayed()
        assertTrue(
            "Expected middle tab_3 ($tab3Bounds) to be fully within strip ($stripBounds)",
            tab3Bounds.left >= stripBounds.left - 1.dp &&
                tab3Bounds.right <= stripBounds.right + 1.dp,
        )
    }

    @Test
    fun manualHorizontalScrollIsNotOverriddenWhileActiveTabStaysUnchanged() {
        val tabs = makeTabs(6)
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.RETRO_DESKTOP) {
                QuickTabStrip(
                    tabs = tabs,
                    activeTabId = "tab_6",
                    onSelect = {},
                )
            }
        }

        composeRule.waitForIdle()
        val beforeLeft = composeRule.onNodeWithTag("quick_tab_tab_1").getBoundsInRoot().left

        // User swipes right to peek at earlier tabs while staying on tab_6
        composeRule.onNodeWithTag("quick_tab_strip").performTouchInput {
            swipeRight()
        }
        composeRule.waitForIdle()

        val afterLeft = composeRule.onNodeWithTag("quick_tab_tab_1").getBoundsInRoot().left
        assertTrue(
            "Expected manual swipe right to reveal earlier tabs (before=$beforeLeft, after=$afterLeft)",
            afterLeft > beforeLeft,
        )
    }

    @Test
    fun workspaceScaffoldShowsSelectedTabAndUpdatesOnTap() {
        val tabs = makeTabs(5)
        var selectedId by mutableStateOf("tab_5")

        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.RETRO_DESKTOP) {
                Column {
                    WorkspaceScaffold(
                        state =
                            WorkspaceChromeState(
                                config = ConnectionConfig(host = "100.71.219.26", port = 7501),
                                connectionState = ConnectionState.CONNECTED,
                                tabs = tabs,
                                selectedTabId = selectedId,
                            ),
                        isExpanded = false,
                        snackbarHostState = remember { SnackbarHostState() },
                        actions = WorkspaceActions(onSelectTab = { selectedId = it }),
                    )
                }
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("quick_tab_tab_5").assertIsSelected().assertIsDisplayed()
        composeRule
            .onNodeWithTag("quick_tab_indicator_tab_5", useUnmergedTree = true)
            .assertIsDisplayed()

        composeRule.onNodeWithTag("quick_tab_tab_4").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("quick_tab_tab_4").assertIsSelected().assertIsDisplayed()
        composeRule
            .onNodeWithTag("quick_tab_indicator_tab_4", useUnmergedTree = true)
            .assertIsDisplayed()
    }

    @Test
    fun workspaceScaffoldShowsPinnedTabsLeftWithIconAndOverflowPinToggle() {
        val tabs =
            listOf(
                TabRecord(id = "tab_1", title = "Unpinned", agent = AgentKind.Agy, cwd = "/home"),
                TabRecord(
                    id = "tab_2",
                    title = "Pinned",
                    agent = AgentKind.Claude,
                    cwd = "/home",
                    pinned = true,
                ),
            )
        var showOverflow by mutableStateOf(false)
        val toggledPins = mutableListOf<Pair<String, Boolean>>()

        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                WorkspaceScaffold(
                    state =
                        WorkspaceChromeState(
                            config = ConnectionConfig(host = "100.71.219.26", port = 7501),
                            connectionState = ConnectionState.CONNECTED,
                            tabs = tabs,
                            selectedTabId = "tab_2",
                        ),
                    isExpanded = false,
                    snackbarHostState = remember { SnackbarHostState() },
                    uiState = WorkspaceChromeUiState(showOverflowMenu = showOverflow),
                    actions =
                        WorkspaceActions(
                            onToggleOverflow = { showOverflow = it },
                            onTogglePinTab = { tab, pin -> toggledPins += tab.id to pin },
                        ),
                )
            }
        }

        composeRule.waitForIdle()
        val pinnedLeft = composeRule.onNodeWithTag("quick_tab_tab_2").getBoundsInRoot().left
        val unpinnedLeft = composeRule.onNodeWithTag("quick_tab_tab_1").getBoundsInRoot().left
        assertTrue(
            "Expected pinned tab ($pinnedLeft) left of unpinned ($unpinnedLeft)",
            pinnedLeft < unpinnedLeft,
        )
        composeRule
            .onNodeWithTag("quick_tab_pinned_icon_tab_2", useUnmergedTree = true)
            .assertIsDisplayed()
        composeRule.onNodeWithTag("quick_tab_pinned_divider").assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithTag("topbar_pinned_icon").fetchSemanticsNodes().isEmpty(),
        )

        // Overflow menu toggles pin state for the active tab.
        composeRule.onNodeWithTag("overflow_menu_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("menu_toggle_pin_tab").assertIsDisplayed().performClick()
        assertEquals(listOf("tab_2" to false), toggledPins)
    }

    @Test
    fun notesTabPillIsIconOnlyWhenUnselectedAndShowsLabelWhenSelected() {
        val tabs = makeTabs(2)
        var notesSelected by mutableStateOf(false)

        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.COMIC) {
                QuickTabStrip(
                    tabs = tabs,
                    activeTabId = "tab_1",
                    isNotesSelected = notesSelected,
                    notesBadgeCount = 2,
                    onSelectNotes = { notesSelected = true },
                    onSelect = { notesSelected = false },
                )
            }
        }

        composeRule.onNodeWithTag("quick_tab_notes").assertIsNotSelected().assertIsDisplayed()
        composeRule
            .onNodeWithTag("quick_tab_notes_badge", useUnmergedTree = true)
            .assertIsDisplayed()
        composeRule.onNodeWithText("Notes", useUnmergedTree = true).assertDoesNotExist()

        composeRule.onNodeWithTag("quick_tab_notes").performClick()
        composeRule.onNodeWithTag("quick_tab_notes").assertIsSelected()
        composeRule.onNodeWithText("Notes", useUnmergedTree = true).assertIsDisplayed()
        composeRule
            .onNodeWithTag("quick_tab_indicator_notes", useUnmergedTree = true)
            .assertIsDisplayed()
    }

    @Test
    fun workspaceScaffoldDocksQuickTabStripWithNewTabButtonAtBottomAndOmitsTopPlusButton() {
        var tabs by mutableStateOf(makeTabs(2))
        var newTabClicks = 0

        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                WorkspaceScaffold(
                    state =
                        WorkspaceChromeState(
                            config = ConnectionConfig(host = "100.71.219.26", port = 7501),
                            connectionState = ConnectionState.CONNECTED,
                            tabs = tabs,
                            selectedTabId = "tab_1",
                        ),
                    isExpanded = false,
                    snackbarHostState = remember { SnackbarHostState() },
                    actions = WorkspaceActions(onNewTab = { newTabClicks++ }),
                )
            }
        }

        composeRule.waitForIdle()
        assertTrue(
            composeRule.onAllNodesWithTag("top_new_tab_button").fetchSemanticsNodes().isEmpty(),
        )
        val topBarBounds = composeRule.onNodeWithTag("workspace_top_bar").getBoundsInRoot()
        val stripBounds = composeRule.onNodeWithTag("quick_tab_strip").getBoundsInRoot()
        val newBtnBounds = composeRule.onNodeWithTag("quick_tab_new_button").getBoundsInRoot()
        val notesBounds = composeRule.onNodeWithTag("quick_tab_notes").getBoundsInRoot()
        val indicatorBounds =
            composeRule
                .onNodeWithTag("quick_tab_indicator_tab_1", useUnmergedTree = true)
                .getBoundsInRoot()
        val tabBounds = composeRule.onNodeWithTag("quick_tab_tab_1").getBoundsInRoot()

        assertTrue(
            "Expected quick_tab_strip ($stripBounds) docked below workspace_top_bar ($topBarBounds)",
            stripBounds.top > topBarBounds.bottom,
        )
        assertTrue(
            "Expected quick_tab_new_button ($newBtnBounds) at trailing edge right of notes ($notesBounds)",
            newBtnBounds.left > notesBounds.right,
        )
        assertTrue(
            "Expected active tab indicator ($indicatorBounds) at top edge of bottom tab pill ($tabBounds)",
            indicatorBounds.top <= tabBounds.top + 1.dp,
        )

        composeRule.onNodeWithTag("quick_tab_new_button").assertIsEnabled().performClick()
        assertEquals(1, newTabClicks)

        composeRule.runOnIdle { tabs = makeTabs(MAX_OPEN_TABS) }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("quick_tab_new_button").assertIsNotEnabled()
    }
}
