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
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import org.junit.Assert.assertEquals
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
    fun overflowMenuUsesHumanReadablePermissionModeLabels() {
        var mode by mutableStateOf(PermissionMode.DEFAULT)
        composeRule.setContent {
            val tab =
                TabRecord(
                    id = "tab_perm",
                    title = "Claude · repo",
                    agent = AgentKind.Claude,
                    cwd = "/home/ned/repo",
                    permissionMode = mode,
                    status = TabStatus.IDLE,
                )
            AgentsTermTheme {
                WorkspaceTopBar(
                    state = workspaceState(tab),
                    activeTab = tab,
                    activeTabFinished = false,
                    activeModelInfo = "Sonnet",
                    isExpanded = false,
                    uiState = WorkspaceChromeUiState(showOverflowMenu = true),
                    actions = WorkspaceActions(),
                )
            }
        }

        val expectedLabels =
            listOf(
                PermissionMode.DEFAULT to "Permission mode (Ask / Safe)",
                PermissionMode.PLAN to "Permission mode (Plan Only)",
                PermissionMode.ACCEPT_EDITS to "Permission mode (Accept Edits)",
                PermissionMode.FULL_ACCESS to "Permission mode (Full Access)",
            )
        for ((nextMode, expected) in expectedLabels) {
            mode = nextMode
            composeRule.waitForIdle()
            composeRule
                .onNodeWithTag("menu_permission_mode")
                .assertIsDisplayed()
                .assertTextEquals(expected)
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
    fun topBarOmitsDuplicateDefaultSubtitleAndShowsCleanFinishedIcon() {
        var activeTab by
            mutableStateOf(
                TabRecord(
                    id = "tab_default",
                    title = "Antigravity · agents-term",
                    agent = AgentKind.Agy,
                    cwd = "/home/ned/projects/agents-term",
                    status = TabStatus.IDLE,
                ),
            )
        var finished by mutableStateOf(false)

        composeRule.setContent {
            AgentsTermTheme {
                Box(modifier = Modifier.width(360.dp)) {
                    WorkspaceTopBar(
                        state = workspaceState(activeTab),
                        activeTab = activeTab,
                        activeTabFinished = finished,
                        activeModelInfo = "Pro",
                        isExpanded = false,
                        uiState = WorkspaceChromeUiState(debugSharingEnabled = true),
                        actions = WorkspaceActions(),
                    )
                }
            }
        }

        // Default title omits redundant "Antigravity · agents-term" subtitle.
        composeRule
            .onNodeWithTag("top_bar_tab_title")
            .assertIsDisplayed()
            .assertTextEquals("Antigravity · agents-term")
        assertTrue(
            composeRule.onAllNodesWithTag("top_bar_tab_subtitle").fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("top_bar_status_dot").assertIsDisplayed()

        // Default title + finished shows checkmark icon without redundant "Finished" badge.
        activeTab = activeTab.copy(status = TabStatus.DONE)
        finished = true
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("topbar_done_icon").assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithTag("topbar_done_badge").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            composeRule.onAllNodesWithTag("top_bar_tab_subtitle").fetchSemanticsNodes().isEmpty(),
        )

        // Custom title + finished shows full "Antigravity · agents-term" subtitle without badge.
        activeTab = activeTab.copy(title = "Release Prep", status = TabStatus.DONE)
        finished = true
        composeRule.waitForIdle()
        composeRule
            .onNodeWithTag("top_bar_tab_title")
            .assertIsDisplayed()
            .assertTextEquals("Release Prep")
        composeRule
            .onNodeWithTag("top_bar_tab_subtitle")
            .assertIsDisplayed()
            .assertTextEquals("Antigravity · agents-term")
        composeRule.onNodeWithTag("topbar_done_icon").assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithTag("topbar_done_badge").fetchSemanticsNodes().isEmpty(),
        )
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
