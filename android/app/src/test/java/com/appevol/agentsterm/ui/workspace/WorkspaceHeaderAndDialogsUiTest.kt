package com.appevol.agentsterm.ui.workspace

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.AvailableAgentInfo
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.ShellMode
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp")
class WorkspaceHeaderAndDialogsUiTest {

    @get:Rule val composeRule = createComposeRule()

    private val serverInfo =
        ServerInfo(
            version = "1.0.0",
            hostname = "dev-vm",
            agents =
                listOf(
                    AvailableAgentInfo(
                        type = AgentKind.Agy,
                        name = "Antigravity",
                        label = "Antigravity",
                        description = "Antigravity CLI",
                        binary = "agy",
                        available = true,
                    ),
                    AvailableAgentInfo(
                        type = AgentKind.Claude,
                        name = "Claude Code",
                        label = "Claude",
                        description = "Claude CLI",
                        binary = "claude",
                        available = true,
                    ),
                ),
        )

    private fun workspaceState(tab: TabRecord): WorkspaceChromeState =
        WorkspaceChromeState(
            config = ConnectionConfig(host = "100.71.219.26", port = 7501),
            connectionState = ConnectionState.CONNECTED,
            serverInfo = serverInfo,
            tabs = listOf(tab),
            selectedTabId = tab.id,
        )

    @Test
    fun overflowMenuShowsOnlyWorkspaceAndAppActions() {
        composeRule.setContent {
            val tab =
                TabRecord(
                    id = "tab_perm",
                    title = "Claude · repo",
                    agent = AgentKind.Claude,
                    cwd = "/home/ned/repo",
                    permissionMode = PermissionMode.DEFAULT,
                    status = TabStatus.IDLE,
                )
            AgentsTermTheme {
                WorkspaceTopBar(
                    state = workspaceState(tab),
                    activeTab = tab,
                    activeModelInfo = "Sonnet",
                    isExpanded = false,
                    uiState = WorkspaceChromeUiState(showOverflowMenu = true),
                    actions = WorkspaceActions(),
                )
            }
        }

        composeRule.onNodeWithTag("menu_desktop").assertIsDisplayed()
        composeRule.onNodeWithTag("menu_app_settings").assertIsDisplayed()
        composeRule.onNodeWithTag("menu_vm_settings").assertIsDisplayed()
        for (removedTag in
            listOf(
                "menu_rename_tab",
                "menu_toggle_pin_tab",
                "menu_change_model",
                "menu_permission_mode",
                "menu_system_prompt",
                "menu_toggle_task_done",
                "menu_close_tab",
                "menu_recently_closed_tabs",
            )) {
            assertTrue(
                "Expected $removedTag to be absent from overflow menu",
                composeRule.onAllNodesWithTag(removedTag).fetchSemanticsNodes().isEmpty(),
            )
        }
    }

    @Test
    fun permissionModeDialogShowsCheckmarkAndRadioSemanticsOnSelectedOption() {
        var selectedMode by mutableStateOf(PermissionMode.PLAN)
        val clicks = mutableListOf<PermissionMode>()
        composeRule.setContent {
            AgentsTermTheme {
                PermissionModeDialog(
                    currentMode = selectedMode,
                    onSelectMode = { chosen ->
                        clicks.add(chosen)
                        selectedMode = chosen
                    },
                    onDismiss = {},
                )
            }
        }

        composeRule
            .onNodeWithTag("permission_option_plan")
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            .assertIsSelected()
        composeRule
            .onNodeWithTag("permission_option_selected_plan", useUnmergedTree = true)
            .assertIsDisplayed()
        composeRule.onNodeWithTag("permission_option_full-access").assertIsNotSelected()
        assertTrue(
            composeRule
                .onAllNodesWithTag("permission_option_selected_full-access", useUnmergedTree = true)
                .fetchSemanticsNodes()
                .isEmpty(),
        )

        composeRule.onNodeWithText("Full Access").performClick()
        composeRule.waitForIdle()

        assertEquals(listOf(PermissionMode.FULL_ACCESS), clicks)
        composeRule.onNodeWithTag("permission_option_full-access").assertIsSelected()
        composeRule
            .onNodeWithTag("permission_option_selected_full-access", useUnmergedTree = true)
            .assertIsDisplayed()
        composeRule.onNodeWithTag("permission_option_plan").assertIsNotSelected()
        assertTrue(
            composeRule
                .onAllNodesWithTag("permission_option_selected_plan", useUnmergedTree = true)
                .fetchSemanticsNodes()
                .isEmpty(),
        )
    }

    // Wider screen avoids a known Robolectric + Material3 AlertDialog/TextField
    // measure oscillation at 340dp..480dp portrait widths (see DaemonSelfUpdateTest).
    @Test
    @Config(sdk = [36], qualifiers = "w600dp-h915dp")
    fun renameTabDialogDisablesBlankSaveTrimsAndSubmitsOnImeDone() {
        val saved = mutableListOf<String>()
        var dismissCount = 0
        val tab =
            TabRecord(
                id = "tab_rename",
                title = "Initial Tab",
                agent = AgentKind.Agy,
                cwd = "/home/ned/projects/agents-term",
            )
        composeRule.setContent {
            AgentsTermTheme {
                RenameTabDialog(
                    tab = tab,
                    onSave = { saved.add(it) },
                    onDismiss = { dismissCount += 1 },
                )
            }
        }

        composeRule.onNodeWithTag("rename_tab_save_button").assertIsEnabled()

        // Blank / whitespace input disables Save and ignores IME Done without dismissing.
        composeRule.onNodeWithTag("rename_tab_input").performTextReplacement("")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("rename_tab_save_button").assertIsNotEnabled()
        composeRule.onNodeWithTag("rename_tab_input").performImeAction()
        composeRule.waitForIdle()
        assertTrue(saved.isEmpty())
        assertEquals(0, dismissCount)

        composeRule.onNodeWithTag("rename_tab_input").performTextReplacement("   ")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("rename_tab_save_button").assertIsNotEnabled()
        composeRule.onNodeWithTag("rename_tab_input").performImeAction()
        composeRule.waitForIdle()
        assertTrue(saved.isEmpty())
        assertEquals(0, dismissCount)

        // Non-blank input enables Save and trims on both IME Done and Save button click.
        composeRule.onNodeWithTag("rename_tab_input").performTextReplacement("  Header Polish  ")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("rename_tab_save_button").assertIsEnabled()
        composeRule.onNodeWithTag("rename_tab_input").performImeAction()
        composeRule.waitForIdle()
        assertEquals(listOf("Header Polish"), saved)

        composeRule.onNodeWithTag("rename_tab_save_button").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("Header Polish", "Header Polish"), saved)
        assertEquals(0, dismissCount)
    }

    @Test
    fun shouldConfirmCloseTabPromptsOnlyForWorkingAgentTabs() {
        for (agent in listOf(AgentKind.Claude, AgentKind.Agy, AgentKind.Codex)) {
            val base = TabRecord(id = "t_${agent.wireValue}", title = "Tab", agent = agent)
            assertTrue(shouldConfirmCloseTab(base.copy(status = TabStatus.WORKING)))
            for (nonWorking in TabStatus.entries.filter { it != TabStatus.WORKING }) {
                assertFalse(shouldConfirmCloseTab(base.copy(status = nonWorking)))
            }
        }
        val shell = TabRecord(id = "t_shell", title = "Shell", agent = AgentKind.Shell)
        assertFalse(shouldConfirmCloseTab(shell.copy(status = TabStatus.WORKING)))
        assertFalse(shouldConfirmCloseTab(shell.copy(status = TabStatus.IDLE)))
    }

    @Test
    fun confirmCloseWorkingTabDialogWarnsUpdatesWhenFinishedAndHandlesActions() {
        var tab by
            mutableStateOf(
                TabRecord(
                    id = "tab_busy",
                    title = "Claude · danang-sandbox",
                    agent = AgentKind.Claude,
                    cwd = "/home/ned/projects/danang-sandbox",
                    status = TabStatus.WORKING,
                    statusDetail = "Running Bash: npm test",
                ),
            )
        var confirmClicks = 0
        var dismissClicks = 0

        composeRule.setContent {
            AgentsTermTheme {
                ConfirmCloseWorkingTabDialog(
                    tab = tab,
                    onConfirmClose = { confirmClicks += 1 },
                    onDismiss = { dismissClicks += 1 },
                )
            }
        }

        composeRule.onNodeWithTag("confirm_close_working_tab_dialog").assertIsDisplayed()
        composeRule.onNodeWithText("Close active tab?").assertIsDisplayed()
        composeRule.onNodeWithText("Claude · danang-sandbox", substring = true).assertIsDisplayed()
        composeRule
            .onNodeWithText("keeps it running in the background", substring = true)
            .assertIsDisplayed()
        composeRule
            .onNodeWithTag("confirm_close_working_tab_status_detail")
            .assertIsDisplayed()
            .assertTextEquals("Running Bash: npm test")
        composeRule
            .onNodeWithTag("confirm_close_working_tab_confirm_button")
            .assertIsDisplayed()
            .assertTextContains("Stop & close")
        composeRule
            .onNodeWithTag("confirm_close_working_tab_cancel_button")
            .assertIsDisplayed()
            .assertTextContains("Keep open")

        composeRule.onNodeWithTag("confirm_close_working_tab_cancel_button").performClick()
        composeRule.waitForIdle()
        assertEquals(1, dismissClicks)
        assertEquals(0, confirmClicks)

        // If the agent finishes while the dialog is open, the copy updates cleanly.
        tab = tab.copy(status = TabStatus.DONE, statusDetail = "Task finished")
        composeRule.waitForIdle()
        assertTrue(
            composeRule
                .onAllNodesWithTag("confirm_close_working_tab_status_detail")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        composeRule.onNodeWithText("has finished running", substring = true).assertIsDisplayed()
        composeRule
            .onNodeWithTag("confirm_close_working_tab_confirm_button")
            .assertTextContains("Close tab")
            .performClick()
        composeRule.waitForIdle()
        assertEquals(1, confirmClicks)
        assertEquals(1, dismissClicks)
    }

    @Test
    fun topBarShowsModelPickerAndHarnessNameWithoutStatusIndicators() {
        var activeTab by
            mutableStateOf(
                TabRecord(
                    id = "tab_default",
                    title = "Antigravity · agents-term",
                    agent = AgentKind.Agy,
                    cwd = "/home/ned/projects/agents-term",
                    status = TabStatus.WORKING,
                    pinned = true,
                ),
            )
        var activeModelInfo by mutableStateOf<String?>("Default · Gemini 4 Neon (High)")
        var modelPickerOpens = 0
        var taskSummaryToggles = 0

        composeRule.setContent {
            AgentsTermTheme {
                Box(modifier = Modifier.width(360.dp)) {
                    WorkspaceTopBar(
                        state = workspaceState(activeTab),
                        activeTab = activeTab,
                        activeModelInfo = activeModelInfo,
                        isExpanded = false,
                        uiState = WorkspaceChromeUiState(debugSharingEnabled = true),
                        actions =
                            WorkspaceActions(
                                onChangeModel = { modelPickerOpens += 1 },
                                onToggleTaskSummary = { taskSummaryToggles += 1 },
                            ),
                    )
                }
            }
        }

        // Agent tab replaces title with tappable model picker and shows harness name only.
        composeRule
            .onNodeWithTag("model_picker_chip")
            .assertIsDisplayed()
            .assertTextEquals("Default · Gemini 4 Neon (High)")
            .performClick()
        assertEquals(1, modelPickerOpens)
        composeRule
            .onNodeWithTag("top_bar_tab_subtitle")
            .assertIsDisplayed()
            .assertTextEquals("Antigravity")
            .performClick()
        assertEquals(1, taskSummaryToggles)
        assertTrue(
            composeRule.onAllNodesWithTag("top_bar_status_dot").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            composeRule.onAllNodesWithTag("topbar_pinned_icon").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            composeRule.onAllNodesWithTag("topbar_done_icon").fetchSemanticsNodes().isEmpty(),
        )

        // Finished Claude tab shows custom model label and "Claude Code" without done icon.
        activeTab =
            activeTab.copy(
                title = "Release Prep",
                agent = AgentKind.Claude,
                status = TabStatus.DONE,
            )
        activeModelInfo = "Opus 5.5"
        composeRule.waitForIdle()
        composeRule
            .onNodeWithTag("model_picker_chip")
            .assertIsDisplayed()
            .assertTextEquals("Opus 5.5")
        composeRule
            .onNodeWithTag("top_bar_tab_subtitle")
            .assertIsDisplayed()
            .assertTextEquals("Claude Code")
        assertTrue(
            composeRule.onAllNodesWithTag("topbar_done_icon").fetchSemanticsNodes().isEmpty(),
        )

        // PTY shell tab keeps tab title, shows "PTY Shell" harness subtitle, and hides model
        // picker.
        activeTab =
            activeTab.copy(
                title = "Terminal · agents-term",
                agent = AgentKind.Shell,
                shellMode = ShellMode.PTY,
                status = TabStatus.IDLE,
            )
        activeModelInfo = null
        composeRule.waitForIdle()
        assertTrue(
            composeRule.onAllNodesWithTag("model_picker_chip").fetchSemanticsNodes().isEmpty(),
        )
        composeRule
            .onNodeWithTag("top_bar_tab_title")
            .assertIsDisplayed()
            .assertTextEquals("Terminal · agents-term")
        composeRule
            .onNodeWithTag("top_bar_tab_subtitle")
            .assertIsDisplayed()
            .assertTextEquals("PTY Shell")
    }

    @Test
    fun taskSummaryBannerStripsMarkdownFromLatestPreviewButKeepsWorkingStatusVerbatim() {
        var activeTab by
            mutableStateOf(
                TabRecord(
                    id = "tab_md",
                    title = "Antigravity · agents-term",
                    agent = AgentKind.Agy,
                    cwd = "/home/ned/projects/agents-term",
                    status = TabStatus.IDLE,
                    taskSummary = "Verify Markdown rendering across blocks",
                    lastMessagePreview =
                        "# Markdown Stress Test Testing inline `MarkdownText`, **bold** and " +
                            "[PR #40](https://github.com/AppEvol/agents-term/pull/40)",
                ),
            )
        composeRule.setContent {
            AgentsTermTheme {
                ActiveTabSummaryBanner(
                    activeTab = activeTab,
                    showTaskSummary = true,
                    showTaskSummaryWhenEmpty = false,
                    imeVisible = false,
                    activeTabFinished = false,
                    onDismiss = {},
                )
            }
        }

        composeRule
            .onNodeWithTag("tab_task_summary_latest")
            .assertIsDisplayed()
            .assertTextEquals(
                "Latest: Markdown Stress Test Testing inline MarkdownText, bold and PR #40",
            )

        // Working status detail (shell command) is preserved verbatim.
        activeTab =
            activeTab.copy(
                status = TabStatus.WORKING,
                statusDetail = "rg -n '*Markdown*' android/",
            )
        composeRule.waitForIdle()
        composeRule
            .onNodeWithTag("tab_task_summary_latest")
            .assertIsDisplayed()
            .assertTextEquals("rg -n '*Markdown*' android/")
    }
}
