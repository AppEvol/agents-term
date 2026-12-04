package com.appevol.agentsterm.ui.workspace

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.data.AvailableAgentInfo
import com.appevol.agentsterm.data.FsDirectoryEntry
import com.appevol.agentsterm.data.FsListResponse
import com.appevol.agentsterm.data.SHELL_MODE_COMMAND
import com.appevol.agentsterm.data.SHELL_MODE_PTY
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
@Config(sdk = [36], qualifiers = "w360dp-h800dp")
class NewTabSheetTest {

    @get:Rule val composeRule = createComposeRule()

    private val defaultAgents =
        listOf(
            AvailableAgentInfo("agy", "Antigravity", "Antigravity CLI", "agy", true),
            AvailableAgentInfo("claude", "Claude Code", "Claude CLI", "claude", true),
            AvailableAgentInfo("codex", "Codex", "Codex CLI", "codex", true),
            AvailableAgentInfo(
                "shell",
                "Shell",
                "Persistent bash (keeps directory, env vars, and stdin)",
                "bash",
                true,
            ),
        )

    @Test
    fun portraitPhoneShowsAllFourTabOptionsWithoutHorizontalScrolling() {
        composeRule.setContent {
            AgentsTermTheme {
                Box(modifier = Modifier.width(360.dp)) {
                    NewTabSheetContent(
                        agents = defaultAgents,
                        defaultCwd = "/home/ned",
                        canCreateTab = true,
                        onLoadDirectories = { Result.success(FsListResponse(path = "/home/ned")) },
                        onCreate = { _, _, _, _, _, _, _ -> },
                    )
                }
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithText("Tab Type").assertIsDisplayed()

        for (type in listOf("agy", "claude", "codex", "shell")) {
            val node = composeRule.onNodeWithTag("agent_option_$type")
            node.assertIsDisplayed()
            val bounds = node.getBoundsInRoot()
            assertTrue(
                "Expected agent_option_$type ($bounds) to fit within 360dp portrait width",
                bounds.left >= 0.dp && bounds.right <= 360.dp,
            )
        }

        val agyBounds = composeRule.onNodeWithTag("agent_option_agy").getBoundsInRoot()
        val claudeBounds = composeRule.onNodeWithTag("agent_option_claude").getBoundsInRoot()
        val codexBounds = composeRule.onNodeWithTag("agent_option_codex").getBoundsInRoot()
        val shellBounds = composeRule.onNodeWithTag("agent_option_shell").getBoundsInRoot()

        // 2-column layout: agy + claude on row 1, codex + shell on row 2
        assertTrue(
            "Expected claude ($claudeBounds) to be to the right of agy ($agyBounds)",
            claudeBounds.left >= agyBounds.right,
        )
        assertTrue(
            "Expected shell ($shellBounds) to be below claude ($claudeBounds)",
            shellBounds.top >= claudeBounds.bottom,
        )
        assertTrue(
            "Expected shell ($shellBounds) to be to the right of codex ($codexBounds)",
            shellBounds.left >= codexBounds.right,
        )
    }

    @Test
    fun selectingShellUpdatesTitleAndShowsCapabilityDescription() {
        composeRule.setContent {
            AgentsTermTheme {
                NewTabSheetContent(
                    agents = emptyList(),
                    defaultCwd = "/home/ned",
                    canCreateTab = true,
                    onLoadDirectories = { Result.success(FsListResponse(path = "/home/ned")) },
                    onCreate = { _, _, _, _, _, _, _ -> },
                )
            }
        }

        composeRule.waitForIdle()
        composeRule
            .onNodeWithTag("new_tab_sheet_title")
            .assertTextEquals("New Persistent Agent Tab")
        assertEquals(
            0,
            composeRule.onAllNodesWithTag("new_tab_shell_description").fetchSemanticsNodes().size,
        )

        composeRule.onNodeWithTag("agent_option_shell").performClick()
        composeRule.waitForIdle()

        composeRule
            .onNodeWithTag("new_tab_sheet_title")
            .assertTextEquals("New Persistent Shell Tab")
        composeRule
            .onNodeWithTag("new_tab_shell_description")
            .assertIsDisplayed()
            .assertTextContains(
                "Persistent bash (keeps directory, env vars, and stdin)",
                substring = true,
            )
            .assertTextContains("Stdin mode", substring = true)
    }

    @Test
    fun longWorkingDirectoryShowsFolderBasenameAndPlacesCursorAtEnd() {
        val longPath = "/home/nednguyen_google_com/projects/agents-term"
        val parentPath = "/home/nednguyen_google_com/projects"
        composeRule.setContent {
            AgentsTermTheme {
                NewTabSheetContent(
                    agents = defaultAgents,
                    defaultCwd = longPath,
                    canCreateTab = true,
                    onLoadDirectories = { requested ->
                        when (requested) {
                            parentPath ->
                                Result.success(
                                    FsListResponse(
                                        path = parentPath,
                                        parent = "/home/nednguyen_google_com",
                                        directories =
                                            listOf(FsDirectoryEntry("agents-term", longPath)),
                                    ),
                                )

                            else ->
                                Result.success(
                                    FsListResponse(
                                        path = longPath,
                                        parent = parentPath,
                                        directories =
                                            listOf(
                                                FsDirectoryEntry(
                                                    "daemon-rs",
                                                    "$longPath/daemon-rs",
                                                ),
                                            ),
                                    ),
                                )
                        }
                    },
                    onCreate = { _, _, _, _, _, _, _ -> },
                )
            }
        }

        composeRule.waitForIdle()
        composeRule
            .onNodeWithTag("new_tab_cwd_basename")
            .assertIsDisplayed()
            .assertTextEquals("agents-term")

        val initialSelection =
            composeRule
                .onNodeWithTag("new_tab_cwd_input")
                .fetchSemanticsNode()
                .config[SemanticsProperties.TextSelectionRange]
        assertEquals(TextRange(longPath.length), initialSelection)

        // Tapping parent folder updates both the basename pill and end-of-path selection
        composeRule.onNodeWithTag("parent_folder_button").performClick()
        composeRule.waitForIdle()

        composeRule
            .onNodeWithTag("new_tab_cwd_basename")
            .assertIsDisplayed()
            .assertTextEquals("projects")
        val parentSelection =
            composeRule
                .onNodeWithTag("new_tab_cwd_input")
                .fetchSemanticsNode()
                .config[SemanticsProperties.TextSelectionRange]
        assertEquals(TextRange(parentPath.length), parentSelection)

        // Manually editing the path updates the basename pill live
        composeRule.onNodeWithTag("new_tab_cwd_input").performTextReplacement("/var/log/custom-app")
        composeRule.waitForIdle()
        composeRule
            .onNodeWithTag("new_tab_cwd_basename")
            .assertIsDisplayed()
            .assertTextEquals("custom-app")
    }

    @Test
    fun retroThemeAndOddAgentCountRenderCleanly() {
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.RETRO_DESKTOP) {
                Box(modifier = Modifier.width(360.dp)) {
                    NewTabSheetContent(
                        agents = defaultAgents.take(3),
                        defaultCwd = "/home/ned/work/repo",
                        canCreateTab = true,
                        onLoadDirectories = {
                            Result.success(FsListResponse(path = "/home/ned/work/repo"))
                        },
                        onCreate = { _, _, _, _, _, _, _ -> },
                    )
                }
            }
        }

        composeRule.waitForIdle()
        val agyBounds = composeRule.onNodeWithTag("agent_option_agy").getBoundsInRoot()
        val codexBounds = composeRule.onNodeWithTag("agent_option_codex").getBoundsInRoot()
        assertEquals(
            (agyBounds.right - agyBounds.left).value,
            (codexBounds.right - codexBounds.left).value,
            1f,
        )
        composeRule
            .onNodeWithTag("new_tab_cwd_basename")
            .assertIsDisplayed()
            .assertTextEquals("repo")
    }

    @Test
    fun createErrorDisplaysBannerAndIsCreatingDisablesButton() {
        val errorMsg = "Working directory does not exist: /bad/path"
        composeRule.setContent {
            AgentsTermTheme {
                NewTabSheetContent(
                    agents = defaultAgents,
                    defaultCwd = "/bad/path",
                    canCreateTab = true,
                    onLoadDirectories = { Result.success(FsListResponse(path = "/bad/path")) },
                    onCreate = { _, _, _, _, _, _, _ -> },
                    createError = errorMsg,
                    isCreating = true,
                )
            }
        }

        composeRule.waitForIdle()
        composeRule
            .onNodeWithTag("new_tab_create_error")
            .assertIsDisplayed()
            .assertTextContains(errorMsg, substring = true)

        composeRule
            .onNodeWithTag("create_tab_button")
            .assertIsDisplayed()
            .assertIsNotEnabled()
            .assertTextEquals("Creating…")
    }

    @Test
    fun newTabButtonLabelReturnsNeutralNewTabString() {
        var resolvedLabel = ""
        composeRule.setContent {
            AgentsTermTheme {
                resolvedLabel = newTabButtonLabel(canCreateTab = true)
            }
        }

        composeRule.waitForIdle()
        assertEquals("New Tab", resolvedLabel)
    }

    @Test
    fun shellModeDefaultsToPtyFirstAndAllowsCommandModeOnCapableDaemon() {
        var createdAgent: String? = null
        var createdShellMode: String? = null
        composeRule.setContent {
            AgentsTermTheme {
                NewTabSheetContent(
                    agents = defaultAgents,
                    defaultCwd = "/home/ned",
                    canCreateTab = true,
                    ptySupported = true,
                    onLoadDirectories = { Result.success(FsListResponse(path = "/home/ned")) },
                    onCreate = { agent, _, _, _, _, _, shellMode ->
                        createdAgent = agent
                        createdShellMode = shellMode
                    },
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("agent_option_shell").performClick()
        composeRule.waitForIdle()

        val ptyBounds =
            composeRule
                .onNodeWithTag("new_tab_shell_mode_pty")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        val commandBounds =
            composeRule
                .onNodeWithTag("new_tab_shell_mode_command")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
        assertTrue(
            "Expected PTY chip before Command chip, got pty=$ptyBounds command=$commandBounds",
            ptyBounds.top < commandBounds.top ||
                (ptyBounds.top == commandBounds.top && ptyBounds.left < commandBounds.left),
        )
        composeRule
            .onNodeWithTag("new_tab_shell_description")
            .assertTextContains("Interactive Bash terminal (PTY)", substring = true)

        // Default selection is Interactive terminal (PTY).
        composeRule.onNodeWithTag("create_tab_button").performClick()
        composeRule.waitForIdle()
        assertEquals("shell", createdAgent)
        assertEquals(SHELL_MODE_PTY, createdShellMode)

        // Switching to Command mode updates description and passes shellMode="command".
        composeRule.onNodeWithTag("new_tab_shell_mode_command").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule
            .onNodeWithTag("new_tab_shell_description")
            .assertTextContains("Stdin mode", substring = true)
        composeRule.onNodeWithTag("create_tab_button").performClick()
        composeRule.waitForIdle()
        assertEquals("shell", createdAgent)
        assertEquals(SHELL_MODE_COMMAND, createdShellMode)
    }

    @Test
    fun olderDaemonWithoutPtyHidesShellModeSelectorAndOmitsShellMode() {
        var createdShellMode: String? = "unset"
        composeRule.setContent {
            AgentsTermTheme {
                NewTabSheetContent(
                    agents = defaultAgents,
                    defaultCwd = "/home/ned",
                    canCreateTab = true,
                    ptySupported = false,
                    onLoadDirectories = { Result.success(FsListResponse(path = "/home/ned")) },
                    onCreate = { _, _, _, _, _, _, shellMode ->
                        createdShellMode = shellMode
                    },
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("agent_option_shell").performClick()
        composeRule.waitForIdle()

        assertEquals(
            0,
            composeRule.onAllNodesWithTag("new_tab_shell_mode_pty").fetchSemanticsNodes().size,
        )
        composeRule.onNodeWithTag("create_tab_button").performClick()
        composeRule.waitForIdle()
        assertNull(createdShellMode)
    }

    @Test
    fun createTabButtonStaysVisibleInStickyFooterWhenFormExceedsViewport() {
        val viewportHeight = 420.dp
        val manyDirs =
            (1..18).map { idx -> FsDirectoryEntry("subdir-$idx", "/home/ned/subdir-$idx") }
        var createdTitle: String? = null

        composeRule.setContent {
            AgentsTermTheme {
                Box(modifier = Modifier.width(360.dp).height(viewportHeight)) {
                    NewTabSheetContent(
                        agents = defaultAgents,
                        defaultCwd = "/home/ned",
                        canCreateTab = true,
                        onLoadDirectories = {
                            Result.success(
                                FsListResponse(
                                    path = "/home/ned",
                                    parent = "/home",
                                    directories = manyDirs,
                                ),
                            )
                        },
                        onCreate = { _, _, _, title, _, _, _ -> createdTitle = title },
                    )
                }
            }
        }

        composeRule.waitForIdle()
        val initialButtonBounds =
            composeRule.onNodeWithTag("create_tab_button").assertIsDisplayed().getBoundsInRoot()
        assertTrue(
            "Expected create_tab_button ($initialButtonBounds) to stay inside $viewportHeight viewport",
            initialButtonBounds.top >= 0.dp && initialButtonBounds.bottom <= viewportHeight,
        )

        // Scrolling the form down to Tab Name keeps the sticky Create Tab button pinned on screen.
        composeRule
            .onNodeWithTag("new_tab_name_input")
            .performScrollTo()
            .performTextReplacement("Pinned Footer Tab")
        composeRule.waitForIdle()

        val afterScrollButtonBounds =
            composeRule.onNodeWithTag("create_tab_button").assertIsDisplayed().getBoundsInRoot()
        assertEquals(initialButtonBounds.top.value, afterScrollButtonBounds.top.value, 1f)
        assertEquals(initialButtonBounds.bottom.value, afterScrollButtonBounds.bottom.value, 1f)

        composeRule.onNodeWithTag("create_tab_button").performClick()
        composeRule.waitForIdle()
        assertEquals("Pinned Footer Tab", createdTitle)
    }

    @Test
    fun tabNameImeDoneSubmitsWhenAllowedAndNoOpsWhenDisabledOrCreating() {
        var canCreateTab by mutableStateOf(false)
        var isCreating by mutableStateOf(false)
        var createCount = 0
        var createdAgent: String? = null
        var createdCwd: String? = null
        var createdTitle: String? = null

        composeRule.setContent {
            AgentsTermTheme {
                NewTabSheetContent(
                    agents = defaultAgents,
                    defaultCwd = "/home/ned/repo",
                    canCreateTab = canCreateTab,
                    isCreating = isCreating,
                    onLoadDirectories = {
                        Result.success(FsListResponse(path = "/home/ned/repo"))
                    },
                    onCreate = { agent, cwd, _, title, _, _, _ ->
                        createCount += 1
                        createdAgent = agent
                        createdCwd = cwd
                        createdTitle = title
                    },
                )
            }
        }

        composeRule.waitForIdle()
        composeRule
            .onNodeWithTag("new_tab_name_input")
            .performScrollTo()
            .performTextReplacement("  Quick Tab  ")
        composeRule.waitForIdle()

        // Blocked while tab limit is reached (canCreateTab = false).
        composeRule.onNodeWithTag("new_tab_name_input").performImeAction()
        composeRule.waitForIdle()
        assertEquals(0, createCount)

        // Blocked while a create request is already in flight (isCreating = true).
        canCreateTab = true
        isCreating = true
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("new_tab_name_input").performImeAction()
        composeRule.waitForIdle()
        assertEquals(0, createCount)

        // Submits once allowed and idle, trimming the entered title.
        isCreating = false
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("new_tab_name_input").performImeAction()
        composeRule.waitForIdle()
        assertEquals(1, createCount)
        assertEquals("agy", createdAgent)
        assertEquals("/home/ned/repo", createdCwd)
        assertEquals("Quick Tab", createdTitle)
    }

    @Test
    fun resolveCwdBasenameHandlesEdgeCases() {
        assertEquals(
            "agents-term",
            resolveCwdBasename("/home/nednguyen_google_com/projects/agents-term"),
        )
        assertEquals(
            "agents-term",
            resolveCwdBasename("/home/nednguyen_google_com/projects/agents-term/"),
        )
        assertEquals("/", resolveCwdBasename("/"))
        assertEquals("/", resolveCwdBasename("///"))
        assertEquals("~", resolveCwdBasename("~"))
        assertEquals("~", resolveCwdBasename("~/"))
        assertEquals("", resolveCwdBasename("   "))
    }
}
