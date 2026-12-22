package com.appevol.agentsterm.ui

import android.view.KeyEvent
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import androidx.activity.ComponentActivity
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.AgentModelOption
import com.appevol.agentsterm.data.AvailableAgentInfo
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.FsDirectoryEntry
import com.appevol.agentsterm.data.FsListResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.debug.appWindowRoots
import com.appevol.agentsterm.terminal.PtyConnectionState
import com.appevol.agentsterm.terminal.PtyTabUiState
import com.appevol.agentsterm.terminal.model.GhosttyCellWide
import com.appevol.agentsterm.terminal.model.GhosttyCursorStyle
import com.appevol.agentsterm.terminal.model.GhosttyKey
import com.appevol.agentsterm.terminal.model.GhosttyMods
import com.appevol.agentsterm.terminal.model.TerminalCell
import com.appevol.agentsterm.terminal.model.TerminalCursor
import com.appevol.agentsterm.terminal.model.TerminalFrame
import com.appevol.agentsterm.terminal.model.TerminalRow
import com.appevol.agentsterm.terminal.model.TerminalScrollbar
import com.appevol.agentsterm.terminal.model.TerminalThemePalette
import com.appevol.agentsterm.ui.terminal.PtyTerminalActions
import com.appevol.agentsterm.ui.terminal.PtyTerminalContent
import com.appevol.agentsterm.ui.terminal.PtyTerminalDisplayState
import com.appevol.agentsterm.ui.terminal.TerminalImeInputView
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import com.appevol.agentsterm.ui.workspace.ModelPickerSheetContent
import com.appevol.agentsterm.ui.workspace.NewTabSheet
import com.appevol.agentsterm.ui.workspace.NewTabSheetContent
import com.appevol.agentsterm.ui.workspace.TabSidebarBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class UiTreeSemanticsUiTest {

    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val sampleAgents =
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
                models =
                    listOf(
                        AgentModelOption(id = "claude-sonnet", name = "Sonnet"),
                        AgentModelOption(id = "claude-opus", name = "Opus"),
                    ),
                defaultModel = "claude-sonnet",
            ),
            AvailableAgentInfo(
                type = AgentKind.Codex,
                name = "Codex",
                label = "Codex",
                description = "Codex CLI",
                binary = "codex",
                available = true,
            ),
            AvailableAgentInfo(
                type = AgentKind.Shell,
                name = "Shell",
                label = "Shell",
                description = "Interactive shell",
                binary = "bash",
                available = true,
            ),
        )

    @Test
    fun newTabSheetExposesSelectedSemanticsAndLandmarksAcrossToggleStates() {
        composeRule.setContent {
            AgentsTermTheme {
                NewTabSheetContent(
                    agents = sampleAgents,
                    defaultCwd = "/home/ned",
                    canCreateTab = true,
                    onLoadDirectories = { path ->
                        val resolved = path ?: "/home/ned"
                        Result.success(
                            FsListResponse(
                                exists = true,
                                path = resolved,
                                parent = "/home",
                                directories =
                                    listOf(
                                        FsDirectoryEntry(
                                            name = "projects",
                                            path = "/home/ned/projects",
                                        ),
                                        FsDirectoryEntry(name = "notes", path = "/home/ned/notes"),
                                    ),
                            ),
                        )
                    },
                    onCreate = { _, _, _, _, _, _, _ -> },
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("new_tab_sheet").assertIsDisplayed()
        val titleSemantics =
            composeRule.onNodeWithTag("new_tab_sheet_title").fetchSemanticsNode().config
        assertNotNull(titleSemantics.getOrNull(SemanticsProperties.Heading))

        // Initial agent selection: Antigravity selected, others unselected.
        composeRule.onNodeWithTag("agent_option_agy").assertIsSelected()
        composeRule.onNodeWithTag("agent_option_claude").assertIsNotSelected()
        composeRule.onNodeWithTag("agent_option_codex").assertIsNotSelected()
        composeRule.onNodeWithTag("agent_option_shell").assertIsNotSelected()

        // Switch to Shell and verify agent + shell mode selection semantics.
        composeRule.onNodeWithTag("agent_option_shell").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("agent_option_shell").assertIsSelected()
        composeRule.onNodeWithTag("agent_option_agy").assertIsNotSelected()

        composeRule.onNodeWithTag("new_tab_shell_mode_pty").assertIsSelected()
        composeRule.onNodeWithTag("new_tab_shell_mode_command").assertIsNotSelected()

        composeRule.onNodeWithTag("new_tab_shell_mode_command").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("new_tab_shell_mode_command").assertIsSelected()
        composeRule.onNodeWithTag("new_tab_shell_mode_pty").assertIsNotSelected()

        // Directory chips expose stable testTags and selected semantics.
        composeRule.onNodeWithTag("new_tab_sheet_list").performScrollToKey("cwd_browser")
        composeRule
            .onNodeWithTag("new_tab_dir_chip_projects")
            .assertIsDisplayed()
            .assertIsNotSelected()
        composeRule
            .onNodeWithTag("new_tab_dir_chip_notes")
            .assertIsDisplayed()
            .assertIsNotSelected()

        // Switch to Claude and verify model & permission mode chips expose selected semantics.
        composeRule.onNodeWithTag("new_tab_sheet_list").performScrollToKey("agent_selector")
        composeRule.onNodeWithTag("agent_option_claude").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("agent_option_claude").assertIsSelected()

        composeRule.onNodeWithTag("new_tab_sheet_list").performScrollToKey("model_selector")
        composeRule.onNodeWithTag("new_tab_model_default").assertIsSelected()
        composeRule.onNodeWithTag("new_tab_model_claude-opus").assertIsNotSelected()
        composeRule.onNodeWithTag("new_tab_model_claude-opus").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("new_tab_model_claude-opus").assertIsSelected()
        composeRule.onNodeWithTag("new_tab_model_default").assertIsNotSelected()

        composeRule.onNodeWithTag("new_tab_sheet_list").performScrollToKey("permission_mode")
        composeRule.onNodeWithTag("new_tab_permission_full-access").assertIsSelected()
        composeRule.onNodeWithTag("new_tab_permission_plan").assertIsNotSelected()
        composeRule.onNodeWithTag("new_tab_permission_plan").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("new_tab_permission_plan").assertIsSelected()
        composeRule.onNodeWithTag("new_tab_permission_full-access").assertIsNotSelected()
    }

    @Test
    fun ptyKeyCapExposesSelectedAndToggleableSemanticsAndSafeInputAnchor() {
        var ctrlLatched by mutableStateOf(false)
        var altLatched by mutableStateOf(false)
        val secretLine = "TOP_SECRET_TOKEN_VALUE"

        composeRule.setContent {
            AgentsTermTheme {
                PtyTerminalContent(
                    uiState =
                        PtyTabUiState(
                            connectionState = PtyConnectionState.CONNECTED,
                            frame = sampleFrame(text = secretLine, passwordInput = true),
                        ),
                    display =
                        PtyTerminalDisplayState(
                            palette = TerminalThemePalette.Dark,
                            ctrlLatched = ctrlLatched,
                            altLatched = altLatched,
                        ),
                    actions =
                        PtyTerminalActions(
                            onToggleCtrl = { ctrlLatched = !ctrlLatched },
                            onToggleAlt = { altLatched = !altLatched },
                        ),
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("pty_control_toolbar").assertIsDisplayed()
        composeRule.onNodeWithTag("pty_toolbar").assertIsDisplayed()

        // Ctrl and Alt start unlatched.
        composeRule.onNodeWithTag("pty_key_ctrl").assertIsNotSelected().assertIsOff()
        composeRule.onNodeWithTag("pty_key_alt").assertIsNotSelected().assertIsOff()

        // Toggling Ctrl latches Ctrl only.
        composeRule.onNodeWithTag("pty_key_ctrl").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("pty_key_ctrl").assertIsSelected().assertIsOn()
        composeRule.onNodeWithTag("pty_key_alt").assertIsNotSelected().assertIsOff()

        // Toggling Alt latches Alt; tapping Ctrl again unlatches Ctrl.
        composeRule.onNodeWithTag("pty_key_alt").performScrollTo().performClick()
        composeRule.onNodeWithTag("pty_key_ctrl").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("pty_key_ctrl").assertIsNotSelected().assertIsOff()
        composeRule.onNodeWithTag("pty_key_alt").assertIsSelected().assertIsOn()

        // TerminalImeInputAnchor exposes privacy-safe metadata and zero raw terminal text.
        val anchorConfig =
            composeRule.onNodeWithTag("pty_terminal_input").fetchSemanticsNode().config
        val contentDesc =
            anchorConfig.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" ")
        val stateDesc = anchorConfig.getOrNull(SemanticsProperties.StateDescription)
        assertEquals("PTY terminal input", contentDesc)
        assertNotNull(stateDesc)
        assertTrue(stateDesc!!.contains("connected"))
        assertTrue(stateDesc.contains("password"))
        assertFalse(stateDesc.contains(secretLine))
    }

    @Test
    fun terminalImeInputViewAcceptsCommitTextAndKeyEventChordsWithoutComposeSemantics() {
        val view = TerminalImeInputView(RuntimeEnvironment.getApplication())
        val committed = mutableListOf<String>()
        val specialKeys = mutableListOf<Pair<Int, Int>>()
        view.onCommitText = { committed += it }
        view.onSpecialKey = { key, mods, _, _ -> specialKeys += (key to mods) }

        assertTrue(view.onCheckIsTextEditor())
        val ic = view.onCreateInputConnection(EditorInfo())
        assertTrue(ic.commitText("echo hi\n", 1))
        assertEquals(listOf("echo hi"), committed)
        assertEquals(listOf(GhosttyKey.ENTER to GhosttyMods.NONE), specialKeys)

        specialKeys.clear()
        val chords =
            listOf(
                KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_C, 0, KeyEvent.META_CTRL_ON),
                KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB),
                KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE),
                KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP),
                KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN),
                KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT),
                KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT),
            )
        for (event in chords) {
            assertTrue("Expected view to handle $event", view.dispatchKeyEvent(event))
        }
        assertEquals(
            listOf(
                GhosttyKey.C to GhosttyMods.CTRL,
                GhosttyKey.TAB to GhosttyMods.NONE,
                GhosttyKey.ESCAPE to GhosttyMods.NONE,
                GhosttyKey.ARROW_UP to GhosttyMods.NONE,
                GhosttyKey.ARROW_DOWN to GhosttyMods.NONE,
                GhosttyKey.ARROW_LEFT to GhosttyMods.NONE,
                GhosttyKey.ARROW_RIGHT to GhosttyMods.NONE,
            ),
            specialKeys,
        )
    }

    @Test
    fun modalBottomSheetDismissesCleanlyViaDialogOnBackPressedDispatcher() {
        var sheetOpen by mutableStateOf(true)
        var dismissCount = 0

        composeRule.setContent {
            AgentsTermTheme {
                if (sheetOpen) {
                    NewTabSheet(
                        agents = sampleAgents,
                        defaultCwd = "/home/ned",
                        canCreateTab = true,
                        onLoadDirectories = {
                            Result.success(FsListResponse(exists = true, path = "/home/ned"))
                        },
                        onDismiss = {
                            dismissCount++
                            sheetOpen = false
                        },
                        onCreate = { _, _, _, _, _, _, _ -> },
                    )
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("new_tab_sheet").assertIsDisplayed()

        composeRule.runOnUiThread {
            val roots = appWindowRoots(composeRule.activity)
            val modalRoot = roots.lastOrNull { view ->
                view !== composeRule.activity.window.decorView &&
                    ((view.layoutParams as? WindowManager.LayoutParams)?.flags ?: 0) and
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE == 0
            }
            assertNotNull(
                "Expected focusable modal window root in appWindowRoots=$roots",
                modalRoot,
            )
            val owner = modalRoot!!.findViewTreeOnBackPressedDispatcherOwner()
            assertNotNull(
                "Expected OnBackPressedDispatcherOwner on modalRoot=$modalRoot (all roots=$roots)",
                owner,
            )
            assertTrue(
                "Expected enabled back callback on modal dialog dispatcher",
                owner!!.onBackPressedDispatcher.hasEnabledCallbacks(),
            )
            owner.onBackPressedDispatcher.onBackPressed()
        }
        composeRule.waitForIdle()

        assertFalse("Expected ModalBottomSheet to close on back press", sheetOpen)
        assertEquals(1, dismissCount)
        composeRule.onNodeWithTag("new_tab_sheet").assertDoesNotExist()
    }

    @Test
    fun drawerTabsExposeSelectedSemanticsAndLandmark() {
        val tabs =
            listOf(
                TabRecord(
                    id = "tab_a",
                    title = "Tab Alpha",
                    agent = AgentKind.Claude,
                    cwd = "/home/ned",
                    status = TabStatus.IDLE,
                ),
                TabRecord(
                    id = "tab_b",
                    title = "Tab Beta",
                    agent = AgentKind.Codex,
                    cwd = "/home/ned",
                    status = TabStatus.IDLE,
                ),
            )
        var selectedTabId by mutableStateOf("tab_a")

        composeRule.setContent {
            AgentsTermTheme {
                TabSidebarBody(
                    state =
                        WorkspaceChromeState(
                            config = ConnectionConfig(host = "127.0.0.1", port = 7501),
                            connectionState = ConnectionState.CONNECTED,
                            tabs = tabs,
                            selectedTabId = selectedTabId,
                        ),
                    onSelectTab = { selectedTabId = it },
                    onNewTab = {},
                    onDeleteTab = {},
                    onOpenSettings = {},
                    onReconnect = {},
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("workspace_drawer").assertIsDisplayed()
        composeRule.onNodeWithTag("drawer_tab_tab_a").assertIsSelected()
        composeRule.onNodeWithTag("drawer_tab_tab_b").assertIsNotSelected()

        composeRule.onNodeWithTag("drawer_tab_tab_b").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("drawer_tab_tab_b").assertIsSelected()
        composeRule.onNodeWithTag("drawer_tab_tab_a").assertIsNotSelected()
    }

    @Test
    fun modelPickerExposesSelectedSemanticsAndLandmark() {
        var selectedModel by mutableStateOf<String?>("claude-sonnet")

        composeRule.setContent {
            AgentsTermTheme {
                ModelPickerSheetContent(
                    agentLabel = "Claude",
                    currentModel = selectedModel,
                    defaultModel = "claude-sonnet",
                    models =
                        listOf(
                            AgentModelOption(id = "claude-sonnet", name = "Sonnet"),
                            AgentModelOption(id = "claude-opus", name = "Opus"),
                        ),
                    isRefreshing = false,
                    onRefresh = {},
                    onSelectModel = { selectedModel = it },
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("model_picker_sheet").assertIsDisplayed()
        composeRule.onNodeWithTag("model_option_claude-sonnet").assertIsSelected()
        composeRule.onNodeWithTag("model_option_claude-opus").assertIsNotSelected()
        composeRule.onNodeWithTag("model_option_default").assertIsNotSelected()

        composeRule.onNodeWithTag("model_option_claude-opus").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("model_option_claude-opus").assertIsSelected()
        composeRule.onNodeWithTag("model_option_claude-sonnet").assertIsNotSelected()
    }

    private fun sampleFrame(text: String, passwordInput: Boolean): TerminalFrame {
        val row0 =
            TerminalRow(
                text.map { ch ->
                    TerminalCell(
                        text = ch.toString(),
                        fgArgb = 0xFFE6EDF3.toInt(),
                        bgArgb = 0,
                        styleFlags = 0,
                        wide = GhosttyCellWide.NARROW,
                    )
                },
            )
        return TerminalFrame(
            cols = 40,
            rows = 8,
            defaultFgArgb = 0xFFE6EDF3.toInt(),
            defaultBgArgb = 0xFF0D1117.toInt(),
            cursorArgb = 0xFF58A6FF.toInt(),
            cursor =
                TerminalCursor(
                    visible = true,
                    inViewport = true,
                    x = text.length,
                    y = 0,
                    style = GhosttyCursorStyle.BLOCK,
                    blinking = false,
                    passwordInput = passwordInput,
                    wideTail = false,
                ),
            isAlternateScreen = false,
            bellRung = false,
            title = "bash",
            scrollbar = TerminalScrollbar(total = 8, offset = 0, len = 8),
            grid = listOf(row0) + List(7) { TerminalRow.EMPTY },
            revision = 1L,
        )
    }
}
