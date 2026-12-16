package com.appevol.agentsterm.ui.workspace

import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.ui.assertAccessible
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
class TabOptionsSheetUiTest {

    @get:Rule val composeRule = createComposeRule()

    private fun sampleAgentTab(
        id: String = "tab_agent",
        title: String = "Claude · repo",
        pinned: Boolean = false,
        status: TabStatus = TabStatus.IDLE,
        permissionMode: PermissionMode = PermissionMode.DEFAULT,
    ) =
        TabRecord(
            id = id,
            title = title,
            agent = AgentKind.Claude,
            cwd = "/home/ned/repo",
            permissionMode = permissionMode,
            pinned = pinned,
            status = status,
        )

    @Test
    fun agentTabShowsQuickActionRowAndConfigRowsAndInvokesCallbacks() {
        val triggered = mutableListOf<String>()
        composeRule.setContent {
            AgentsTermTheme {
                TabOptionsContent(
                    uiState =
                        TabOptionsUiState(
                            tab =
                                sampleAgentTab(
                                    pinned = false,
                                    permissionMode = PermissionMode.PLAN,
                                ),
                            agentLabel = "Claude",
                            isFinished = false,
                            modelLabel = "Sonnet",
                            systemPromptStatus = SystemPromptStatus.CUSTOM,
                        ),
                    actions =
                        TabOptionsActions(
                            onRename = { triggered += "rename" },
                            onTogglePin = { triggered += "pin" },
                            onToggleTaskDone = { triggered += "done" },
                            onClose = { triggered += "close" },
                            onChangeModel = { triggered += "model" },
                            onChangePermission = { triggered += "permission" },
                            onChangeSystemPrompt = { triggered += "system_prompt" },
                        ),
                )
            }
        }

        composeRule.onNodeWithTag("tab_options_sheet").assertIsDisplayed()
        composeRule.onNodeWithTag("tab_option_rename").assertTextContains("Rename").performClick()
        composeRule
            .onNodeWithTag("tab_option_toggle_pin")
            .assertTextContains("Pin")
            .assertContentDescriptionEquals("Pin tab")
            .performClick()
        composeRule
            .onNodeWithTag("tab_option_toggle_task_done")
            .assertTextContains("Done")
            .assertContentDescriptionEquals("Mark task done")
            .performClick()
        composeRule.onNodeWithTag("tab_option_close").assertTextContains("Close").performClick()
        composeRule.onNodeWithTag("tab_option_model").assertTextContains("Sonnet").performClick()
        composeRule
            .onNodeWithTag("tab_option_permission")
            .assertTextContains("Plan Only")
            .performClick()
        composeRule
            .onNodeWithTag("tab_option_system_prompt")
            .assertTextContains("Custom")
            .performClick()

        assertEquals(
            listOf("rename", "pin", "done", "close", "model", "permission", "system_prompt"),
            triggered,
        )
        composeRule.assertAccessible("TabOptionsSheet_Agent")
    }

    @Test
    fun pinnedAndFinishedAgentTabShowsUnpinAndActiveLabels() {
        composeRule.setContent {
            AgentsTermTheme {
                TabOptionsContent(
                    uiState =
                        TabOptionsUiState(
                            tab =
                                sampleAgentTab(
                                    pinned = true,
                                    status = TabStatus.DONE,
                                    permissionMode = PermissionMode.FULL_ACCESS,
                                ),
                            agentLabel = "Claude",
                            isFinished = true,
                            modelLabel = null,
                            systemPromptStatus = SystemPromptStatus.DEFAULT,
                        ),
                    actions = TabOptionsActions(),
                )
            }
        }

        composeRule
            .onNodeWithTag("tab_option_toggle_pin")
            .assertTextContains("Unpin")
            .assertContentDescriptionEquals("Unpin tab")
        composeRule
            .onNodeWithTag("tab_option_toggle_task_done")
            .assertTextContains("Active")
            .assertContentDescriptionEquals("Mark as active")
        composeRule.onNodeWithTag("tab_option_model").assertTextContains("Default")
        composeRule.onNodeWithTag("tab_option_permission").assertTextContains("Full Access")
        composeRule.onNodeWithTag("tab_option_system_prompt").assertTextContains("Default")
    }

    @Test
    fun workingAgentTabHidesTaskDoneToggle() {
        composeRule.setContent {
            AgentsTermTheme {
                TabOptionsContent(
                    uiState =
                        TabOptionsUiState(
                            tab = sampleAgentTab(status = TabStatus.WORKING),
                            agentLabel = "Claude",
                            isFinished = false,
                            modelLabel = "Sonnet",
                            systemPromptStatus = SystemPromptStatus.EMPTY,
                        ),
                    actions = TabOptionsActions(),
                )
            }
        }

        composeRule.onNodeWithTag("tab_option_rename").assertIsDisplayed()
        composeRule.onNodeWithTag("tab_option_toggle_pin").assertIsDisplayed()
        composeRule.onNodeWithTag("tab_option_close").assertIsDisplayed()
        assertTrue(
            composeRule
                .onAllNodesWithTag("tab_option_toggle_task_done")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        composeRule.onNodeWithTag("tab_option_system_prompt").assertTextContains("Empty")
    }

    @Test
    fun shellTabHidesAgentOnlyOptionsAndPassesAccessibilityAudit() {
        val shellTab =
            TabRecord(
                id = "tab_shell",
                title = "Build Shell",
                agent = AgentKind.Shell,
                cwd = "/home/ned/repo",
                status = TabStatus.IDLE,
            )

        composeRule.setContent {
            AgentsTermTheme {
                TabOptionsContent(
                    uiState =
                        TabOptionsUiState(
                            tab = shellTab,
                            agentLabel = "Shell",
                            isFinished = false,
                            modelLabel = null,
                            systemPromptStatus = SystemPromptStatus.EMPTY,
                        ),
                    actions = TabOptionsActions(),
                )
            }
        }

        composeRule.onNodeWithTag("tab_option_rename").assertIsDisplayed()
        composeRule.onNodeWithTag("tab_option_toggle_pin").assertIsDisplayed()
        composeRule.onNodeWithTag("tab_option_close").assertIsDisplayed()
        for (hiddenTag in
            listOf(
                "tab_option_toggle_task_done",
                "tab_option_model",
                "tab_option_permission",
                "tab_option_system_prompt",
            )) {
            assertTrue(
                "Expected $hiddenTag to be hidden for shell tabs",
                composeRule.onAllNodesWithTag(hiddenTag).fetchSemanticsNodes().isEmpty(),
            )
        }
        composeRule.assertAccessible("TabOptionsSheet_Shell")
    }

    @Test
    fun drawerTabLongPressOpensTabOptionsForActiveAndInactiveTabs() {
        val tabs =
            listOf(
                sampleAgentTab(id = "tab_1", title = "Tab One"),
                sampleAgentTab(id = "tab_2", title = "Tab Two"),
            )
        val opened = mutableListOf<String>()

        composeRule.setContent {
            AgentsTermTheme {
                TabSidebarBody(
                    state =
                        WorkspaceChromeState(
                            config = ConnectionConfig(host = "100.71.219.26", port = 7501),
                            connectionState = ConnectionState.CONNECTED,
                            tabs = tabs,
                            selectedTabId = "tab_1",
                        ),
                    onSelectTab = {},
                    onNewTab = {},
                    onDeleteTab = {},
                    onOpenTabOptions = { tabId -> opened += tabId },
                    onOpenSettings = {},
                    onReconnect = {},
                )
            }
        }

        composeRule.onNodeWithTag("drawer_tab_tab_1").performTouchInput { longClick() }
        composeRule.onNodeWithTag("drawer_tab_tab_2").performTouchInput { longClick() }
        assertEquals(listOf("tab_1", "tab_2"), opened)
    }

    @Test
    fun resolveSystemPromptStatusDistinguishesEmptyDefaultAndCustom() {
        assertEquals(SystemPromptStatus.EMPTY, resolveSystemPromptStatus(null, "default prompt"))
        assertEquals(SystemPromptStatus.EMPTY, resolveSystemPromptStatus("   ", "default prompt"))
        assertEquals(
            SystemPromptStatus.DEFAULT,
            resolveSystemPromptStatus("  default prompt  ", "default prompt"),
        )
        assertEquals(
            SystemPromptStatus.CUSTOM,
            resolveSystemPromptStatus("Be concise.", "default prompt"),
        )
    }
}
