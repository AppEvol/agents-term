package com.appevol.agentsterm.ui.workspace

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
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
import com.appevol.agentsterm.data.ShellMode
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
        messageCount: Int = 0,
    ) =
        TabRecord(
            id = id,
            title = title,
            agent = AgentKind.Claude,
            cwd = "/home/ned/repo",
            permissionMode = permissionMode,
            pinned = pinned,
            status = status,
            messageCount = messageCount,
        )

    @Test
    fun agentTabShowsFolderLocationQuickActionsAndConfigRowsAndInvokesCallbacks() {
        val triggered = mutableListOf<String>()
        val copiedEntries = mutableListOf<String>()
        val messages = mutableListOf<String>()
        composeRule.setContent {
            val realClipboard = LocalClipboard.current
            val recordingClipboard =
                object : Clipboard {
                    override val nativeClipboard
                        get() = realClipboard.nativeClipboard

                    override suspend fun getClipEntry(): ClipEntry? = null

                    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
                        clipEntry?.clipData?.getItemAt(0)?.text?.toString()?.let(copiedEntries::add)
                    }
                }
            CompositionLocalProvider(LocalClipboard provides recordingClipboard) {
                AgentsTermTheme {
                    TabOptionsContent(
                        uiState =
                            TabOptionsUiState(
                                tab =
                                    sampleAgentTab(
                                        pinned = false,
                                        permissionMode = PermissionMode.PLAN,
                                        messageCount = 0,
                                    ),
                                agentLabel = "Claude",
                                isFinished = false,
                            ),
                        actions =
                            TabOptionsActions(
                                onRename = { triggered += "rename" },
                                onChangeFolder = { triggered += "change_folder" },
                                onTogglePin = { triggered += "pin" },
                                onToggleTaskDone = { triggered += "done" },
                                onClose = { triggered += "close" },
                                onChangePermission = { triggered += "permission" },
                                onFindInTab = { triggered += "find" },
                                onShowMessage = { messages += it },
                            ),
                    )
                }
            }
        }

        composeRule.onNodeWithTag("tab_options_sheet").assertIsDisplayed()
        composeRule
            .onNodeWithTag("tab_option_folder")
            .assertIsDisplayed()
            .assertTextContains("/home/ned/repo")
            .performClick()
        composeRule.onNodeWithTag("tab_option_copy_folder").assertIsDisplayed().performClick()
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
        composeRule
            .onNodeWithTag("tab_option_find")
            .assertIsDisplayed()
            .assertTextContains("Find in tab")
            .performClick()
        composeRule
            .onNodeWithTag("tab_option_permission")
            .assertTextContains("Plan Only")
            .performClick()
        for (removedTag in listOf("tab_option_model", "tab_option_system_prompt")) {
            assertTrue(
                "Expected $removedTag to be absent from TabOptionsSheet",
                composeRule.onAllNodesWithTag(removedTag).fetchSemanticsNodes().isEmpty(),
            )
        }

        assertEquals(listOf("/home/ned/repo"), copiedEntries)
        assertEquals(listOf("Copied folder path"), messages)
        assertEquals(
            listOf("change_folder", "rename", "pin", "done", "close", "find", "permission"),
            triggered,
        )
        composeRule.assertAccessible("TabOptionsSheet_Agent")
    }

    @Test
    fun startedAgentTabLocksFolderToCopyOnly() {
        val triggered = mutableListOf<String>()
        val copiedEntries = mutableListOf<String>()
        val messages = mutableListOf<String>()
        composeRule.setContent {
            val realClipboard = LocalClipboard.current
            val recordingClipboard =
                object : Clipboard {
                    override val nativeClipboard
                        get() = realClipboard.nativeClipboard

                    override suspend fun getClipEntry(): ClipEntry? = null

                    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
                        clipEntry?.clipData?.getItemAt(0)?.text?.toString()?.let(copiedEntries::add)
                    }
                }
            CompositionLocalProvider(LocalClipboard provides recordingClipboard) {
                AgentsTermTheme {
                    TabOptionsContent(
                        uiState =
                            TabOptionsUiState(
                                tab = sampleAgentTab(messageCount = 2),
                                agentLabel = "Claude",
                                isFinished = false,
                            ),
                        actions =
                            TabOptionsActions(
                                onChangeFolder = { triggered += "change_folder" },
                                onShowMessage = { messages += it },
                            ),
                    )
                }
            }
        }

        composeRule
            .onNodeWithTag("tab_option_folder")
            .assertIsDisplayed()
            .assertTextContains("/home/ned/repo")
            .performClick()
        assertTrue(
            composeRule.onAllNodesWithTag("tab_option_copy_folder").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(triggered.isEmpty())
        assertEquals(listOf("/home/ned/repo"), copiedEntries)
        assertEquals(listOf("Copied folder path"), messages)
        composeRule.assertAccessible("TabOptionsSheet_AgentStarted")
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
        composeRule.onNodeWithTag("tab_option_permission").assertTextContains("Full Access")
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
                        ),
                    actions = TabOptionsActions(),
                )
            }
        }

        composeRule
            .onNodeWithTag("tab_option_folder")
            .assertIsDisplayed()
            .assertTextContains("/home/ned/repo")
        composeRule.onNodeWithTag("tab_option_rename").assertIsDisplayed()
        composeRule.onNodeWithTag("tab_option_toggle_pin").assertIsDisplayed()
        composeRule.onNodeWithTag("tab_option_close").assertIsDisplayed()
        composeRule.onNodeWithTag("tab_option_find").assertIsDisplayed()
        for (hiddenTag in
            listOf(
                "tab_option_toggle_task_done",
                "tab_option_permission",
            )) {
            assertTrue(
                "Expected $hiddenTag to be hidden for shell tabs",
                composeRule.onAllNodesWithTag(hiddenTag).fetchSemanticsNodes().isEmpty(),
            )
        }
        composeRule.assertAccessible("TabOptionsSheet_Shell")
    }

    @Test
    fun ptyShellTabHidesFolderLocationAndFindInTab() {
        val ptyTab =
            TabRecord(
                id = "tab_pty",
                title = "Terminal",
                agent = AgentKind.Shell,
                shellMode = ShellMode.PTY,
                cwd = "/home/ned",
                status = TabStatus.IDLE,
            )

        composeRule.setContent {
            AgentsTermTheme {
                TabOptionsContent(
                    uiState =
                        TabOptionsUiState(
                            tab = ptyTab,
                            agentLabel = "Terminal",
                            isFinished = false,
                        ),
                    actions = TabOptionsActions(),
                )
            }
        }

        assertTrue(
            composeRule.onAllNodesWithTag("tab_option_folder").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            composeRule.onAllNodesWithTag("tab_option_copy_folder").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            composeRule.onAllNodesWithTag("tab_option_find").fetchSemanticsNodes().isEmpty(),
        )
        composeRule.assertAccessible("TabOptionsSheet_PtyShell")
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
}
