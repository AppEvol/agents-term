package com.appevol.agentsterm.ui.workspace

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.AgentModelOption
import com.appevol.agentsterm.data.AvailableAgentInfo
import com.appevol.agentsterm.data.MAX_OPEN_TABS
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.data.matchesSearchQuery
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import com.appevol.agentsterm.ui.theme.AppThemeId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TabDrawerSearchUiTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val serverInfo =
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
                                AgentModelOption(id = "claude-opus-4-6", name = "Opus 4.6"),
                            ),
                    ),
                    AvailableAgentInfo(
                        type = AgentKind.Codex,
                        name = "Codex CLI",
                        label = "Codex CLI",
                    ),
                ),
        )

    private val openAuthTab =
        TabRecord(
            id = "open_auth",
            title = "Auth refactor",
            agent = AgentKind.Claude,
            cwd = "/home/ned/payments",
            model = "claude-opus-4-6",
            status = TabStatus.IDLE,
            pinned = true,
            taskSummary = "Migrate OAuth flow",
        )

    private val openShellTab =
        TabRecord(
            id = "open_shell",
            title = "Deploy shell",
            agent = AgentKind.Shell,
            cwd = "/home/ned/infra",
            status = TabStatus.IDLE,
            lastMessagePreview = "kubectl apply finished",
        )

    private val closedBillingTab =
        TabRecord(
            id = "closed_billing",
            title = "Billing webhook fix",
            agent = AgentKind.Codex,
            cwd = "/home/ned/payments",
            model = "gpt-5.4",
            taskSummary = "Fix retry backoff",
            closedAt = 1_700_000_000_000L - 120_000L,
        )

    @Test
    fun searchToggleExpandsSearchInputEvenWhenNoTabsExist() {
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                TabSidebarBody(
                    state = WorkspaceChromeState(tabs = emptyList(), closedTabs = emptyList()),
                    onSelectTab = {},
                    onNewTab = {},
                    onDeleteTab = {},
                    onOpenSettings = {},
                    onReconnect = {},
                )
            }
        }

        composeRule.onNodeWithTag("drawer_tab_search_toggle").assertIsDisplayed()
        assertTrue(
            composeRule
                .onAllNodesWithTag("drawer_tab_search_input")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        composeRule.onNodeWithTag("drawer_tab_search_toggle").performClick()
        composeRule.onNodeWithTag("drawer_tab_search_input").assertIsDisplayed().assertIsFocused()
    }

    @Test
    fun searchFiltersBothOpenAndClosedTabsAndSupportsSelectReviveAndClear() {
        var selectedId: String? = null
        var revivedId: String? = null
        var resetKey by mutableIntStateOf(0)

        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                TabSidebarBody(
                    state =
                        WorkspaceChromeState(
                            serverInfo = serverInfo,
                            tabs = listOf(openAuthTab, openShellTab),
                            closedTabs = listOf(closedBillingTab),
                        ),
                    resetSearchKey = resetKey,
                    nowMs = 1_700_000_000_000L,
                    onSelectTab = { selectedId = it },
                    onNewTab = {},
                    onDeleteTab = {},
                    onReviveClosedTab = { revivedId = it },
                    onOpenSettings = {},
                    onReconnect = {},
                )
            }
        }

        // Before searching: open tabs are visible, search input and closed tabs are hidden.
        composeRule.onNodeWithTag("drawer_tab_search_toggle").assertIsDisplayed()
        assertTrue(
            composeRule
                .onAllNodesWithTag("drawer_tab_search_input")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        composeRule.onNodeWithTag("drawer_tab_open_auth").assertIsDisplayed()
        composeRule.onNodeWithTag("drawer_tab_open_shell").assertIsDisplayed()
        assertTrue(
            composeRule
                .onAllNodesWithTag("drawer_closed_tab_closed_billing")
                .fetchSemanticsNodes()
                .isEmpty(),
        )

        // Tap search toggle to reveal search input; query matching folder shared by one open tab
        // and one closed tab shows both sections.
        composeRule.onNodeWithTag("drawer_tab_search_toggle").performClick()
        composeRule.onNodeWithTag("drawer_tab_search_input").performTextInput("payments")
        composeRule.onNodeWithTag("drawer_tab_open_auth").assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithTag("drawer_tab_open_shell").fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("drawer_search_closed_header").assertIsDisplayed()
        composeRule.onNodeWithTag("drawer_closed_tab_closed_billing").assertIsDisplayed()

        // Selecting a matching open tab invokes onSelectTab.
        composeRule.onNodeWithTag("drawer_tab_open_auth").performClick()
        assertEquals("open_auth", selectedId)

        // Query matching only a closed tab shows it inline and allows reviving directly.
        composeRule.onNodeWithTag("drawer_tab_search_input").performTextReplacement("webhook")
        assertTrue(
            composeRule.onAllNodesWithTag("drawer_tab_open_auth").fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("drawer_closed_tab_closed_billing").assertIsDisplayed()
        composeRule
            .onNodeWithTag("drawer_revive_tab_closed_billing")
            .assertIsEnabled()
            .performClick()
        assertEquals("closed_billing", revivedId)

        // Non-matching query displays empty-search state.
        composeRule
            .onNodeWithTag("drawer_tab_search_input")
            .performTextReplacement("definitely-no-match")
        composeRule.onNodeWithTag("drawer_search_no_matches").assertIsDisplayed()

        // Clear button restores the unfiltered open tab list.
        composeRule.onNodeWithTag("drawer_tab_search_clear").performClick()
        composeRule.onNodeWithTag("drawer_tab_open_auth").assertIsDisplayed()
        composeRule.onNodeWithTag("drawer_tab_open_shell").assertIsDisplayed()
        assertTrue(
            composeRule
                .onAllNodesWithTag("drawer_closed_tab_closed_billing")
                .fetchSemanticsNodes()
                .isEmpty(),
        )

        // Incrementing resetSearchKey (triggered on drawer close) clears query and collapses bar.
        composeRule.onNodeWithTag("drawer_tab_search_input").performTextInput("webhook")
        composeRule.onNodeWithTag("drawer_closed_tab_closed_billing").assertIsDisplayed()
        composeRule.runOnIdle { resetKey += 1 }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("drawer_tab_open_shell").assertIsDisplayed()
        assertTrue(
            composeRule
                .onAllNodesWithTag("drawer_tab_search_input")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        assertTrue(
            composeRule
                .onAllNodesWithTag("drawer_closed_tab_closed_billing")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
    }

    @Test
    fun searchClosedResultsDisableReviveWhenOpenTabLimitIsReached() {
        var revived = false
        val maxTabs =
            (1..MAX_OPEN_TABS).map { i ->
                TabRecord(
                    id = "open_$i",
                    title = "Open Tab $i",
                    agent = AgentKind.Claude,
                    cwd = "/home/ned/app",
                )
            }

        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                TabSidebarBody(
                    state =
                        WorkspaceChromeState(
                            serverInfo = serverInfo,
                            tabs = maxTabs,
                            closedTabs = listOf(closedBillingTab),
                        ),
                    nowMs = 1_700_000_000_000L,
                    onSelectTab = {},
                    onNewTab = {},
                    onDeleteTab = {},
                    onReviveClosedTab = { revived = true },
                    onOpenSettings = {},
                    onReconnect = {},
                )
            }
        }

        composeRule.onNodeWithTag("drawer_tab_search_toggle").performClick()
        composeRule.onNodeWithTag("drawer_tab_search_input").performTextInput("Billing")
        composeRule.onNodeWithTag("drawer_search_closed_limit_banner").assertIsDisplayed()
        composeRule.onNodeWithTag("drawer_revive_tab_closed_billing").assertIsNotEnabled()
        composeRule.onNodeWithTag("drawer_revive_tab_closed_billing").performClick()
        assertFalse(revived)
    }

    @Test
    fun matchesSearchQueryCoversVisibleMetadataAndIgnoresShellModel() {
        val agents = serverInfo.agents
        assertTrue(openAuthTab.matchesSearchQuery("   ", agents))
        assertTrue(openAuthTab.matchesSearchQuery("claude code", agents))
        assertTrue(openAuthTab.matchesSearchQuery("opus", agents))
        assertTrue(openAuthTab.matchesSearchQuery("oauth", agents))
        assertTrue(openShellTab.matchesSearchQuery("kubectl", agents))
        assertFalse(openAuthTab.matchesSearchQuery("home", agents))

        val shellWithStaleModel = openShellTab.copy(model = "hidden-model")
        assertFalse(shellWithStaleModel.matchesSearchQuery("hidden-model", agents))
    }

    @Test
    fun searchMatchesFormattedCatalogModelDisplayName() {
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                TabSidebarBody(
                    state =
                        WorkspaceChromeState(
                            serverInfo = serverInfo,
                            tabs = listOf(openAuthTab, openShellTab),
                        ),
                    onSelectTab = {},
                    onNewTab = {},
                    onDeleteTab = {},
                    onOpenSettings = {},
                    onReconnect = {},
                )
            }
        }

        composeRule.onNodeWithTag("drawer_tab_search_toggle").performClick()
        composeRule.onNodeWithTag("drawer_tab_search_input").performTextInput("Opus 4.6")
        composeRule.onNodeWithTag("drawer_tab_open_auth").assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithTag("drawer_tab_open_shell").fetchSemanticsNodes().isEmpty(),
        )
    }

    @Test
    fun closedTabCardShowsCatalogModelDisplayName() {
        val closedClaudeTab =
            TabRecord(
                id = "closed_claude",
                title = "Old Opus task",
                agent = AgentKind.Claude,
                cwd = "/home/ned/payments",
                model = "claude-opus-4-6",
                closedAt = 1_700_000_000_000L - 60_000L,
            )

        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                ClosedTabCard(
                    tab = closedClaudeTab,
                    agentLabel = "Claude Code",
                    closedAgoLabel = "1m ago",
                    isReviving = false,
                    enabled = true,
                    onRevive = {},
                    availableAgents = serverInfo.agents,
                )
            }
        }

        composeRule.onNodeWithText("Opus 4.6").assertIsDisplayed()
        composeRule.onNodeWithText("claude-opus-4-6").assertDoesNotExist()
    }
}
