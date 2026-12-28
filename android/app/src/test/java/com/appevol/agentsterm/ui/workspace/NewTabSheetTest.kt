package com.appevol.agentsterm.ui.workspace

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsPropertiesAndroid
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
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
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.AvailableAgentInfo
import com.appevol.agentsterm.data.FsDirectoryEntry
import com.appevol.agentsterm.data.FsListResponse
import com.appevol.agentsterm.data.ShellMode
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import com.appevol.agentsterm.ui.theme.AppThemeId
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
                description = "Persistent bash (keeps directory, env vars, and stdin)",
                binary = "bash",
                available = true,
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
                        onLoadDirectories = {
                            Result.success(FsListResponse(exists = true, path = "/home/ned"))
                        },
                        onCreate = { _, _, _, _, _, _, _ -> },
                    )
                }
            }
        }

        composeRule.waitForIdle()

        for (type in listOf("agy", "claude", "codex", "shell")) {
            val node = composeRule.onNodeWithTag("agent_option_$type")
            node.assertIsDisplayed()
            val bounds = node.getBoundsInRoot()
            assertTrue(
                "Expected agent_option_$type ($bounds) to fit within 360dp portrait width",
                bounds.left >= 0.dp && bounds.right <= 360.dp,
            )
        }
    }

    @Test
    fun selectingShellUpdatesTitleAndShowsCapabilityDescription() {
        composeRule.setContent {
            AgentsTermTheme {
                NewTabSheetContent(
                    agents = defaultAgents,
                    defaultCwd = "/home/ned",
                    canCreateTab = true,
                    onLoadDirectories = {
                        Result.success(FsListResponse(exists = true, path = "/home/ned"))
                    },
                    onCreate = { _, _, _, _, _, _, _ -> },
                )
            }
        }

        composeRule.waitForIdle()
        val initialTitle =
            composeRule
                .onNodeWithTag("new_tab_sheet_title")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .config[SemanticsProperties.Text]
                .joinToString("") { it.text }
        assertEquals(
            0,
            composeRule.onAllNodesWithTag("new_tab_shell_description").fetchSemanticsNodes().size,
        )

        composeRule.onNodeWithTag("agent_option_shell").performClick()
        composeRule.waitForIdle()

        val shellTitle =
            composeRule
                .onNodeWithTag("new_tab_sheet_title")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .config[SemanticsProperties.Text]
                .joinToString("") { it.text }
        assertNotEquals(initialTitle, shellTitle)
        composeRule.onNodeWithTag("new_tab_shell_description").assertIsDisplayed()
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
                                        exists = true,
                                        path = parentPath,
                                        parent = "/home/nednguyen_google_com",
                                        directories =
                                            listOf(FsDirectoryEntry("agents-term", longPath)),
                                    ),
                                )

                            else ->
                                Result.success(
                                    FsListResponse(
                                        exists = true,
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
                            Result.success(
                                FsListResponse(exists = true, path = "/home/ned/work/repo"),
                            )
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
                    onLoadDirectories = {
                        Result.success(FsListResponse(exists = true, path = "/bad/path"))
                    },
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
    fun emptyAgentsListDisablesCreateButtonWithoutHardcodedFallback() {
        composeRule.setContent {
            AgentsTermTheme {
                NewTabSheetContent(
                    agents = emptyList(),
                    defaultCwd = "/home/ned",
                    canCreateTab = true,
                    onLoadDirectories = {
                        Result.success(FsListResponse(exists = true, path = "/home/ned"))
                    },
                    onCreate = { _, _, _, _, _, _, _ -> },
                )
            }
        }

        composeRule.waitForIdle()
        assertEquals(
            0,
            composeRule.onAllNodesWithTag("agent_option_agy").fetchSemanticsNodes().size,
        )
        assertEquals(
            0,
            composeRule.onAllNodesWithTag("agent_option_shell").fetchSemanticsNodes().size,
        )
        composeRule.onNodeWithTag("create_tab_button").assertIsDisplayed().assertIsNotEnabled()
    }

    @Test
    fun shellModeDefaultsToPtyFirstAndAllowsCommandMode() {
        var createdAgent: AgentKind? = null
        var createdShellMode: ShellMode? = null
        var createdCwd: String? = null
        composeRule.setContent {
            AgentsTermTheme {
                NewTabSheetContent(
                    agents = defaultAgents,
                    defaultCwd = "/home/ned/projects/agents-term",
                    canCreateTab = true,
                    onLoadDirectories = {
                        Result.success(
                            FsListResponse(
                                exists = true,
                                path = "/home/ned/projects/agents-term",
                                parent = "/home/ned/projects",
                            ),
                        )
                    },
                    onCreate = { agent, cwd, _, _, _, _, shellMode ->
                        createdAgent = agent
                        createdShellMode = shellMode
                        createdCwd = cwd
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

        // Default selection is Interactive terminal (PTY), which has no folder picker and passes
        // empty cwd.
        assertTrue(
            "PTY mode should hide the working directory browser",
            composeRule.onAllNodesWithTag("new_tab_cwd_input").fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("create_tab_button").performClick()
        composeRule.waitForIdle()
        assertEquals(AgentKind.Shell, createdAgent)
        assertEquals(ShellMode.PTY, createdShellMode)
        assertEquals("", createdCwd)

        // Switching to Command mode reveals the working directory browser and passes cwd +
        // shellMode=COMMAND.
        composeRule.onNodeWithTag("new_tab_shell_mode_command").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule
            .onNodeWithTag("new_tab_shell_description")
            .assertTextContains("Stdin mode", substring = true)
        composeRule.onNodeWithTag("new_tab_cwd_input").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("create_tab_button").performClick()
        composeRule.waitForIdle()
        assertEquals(AgentKind.Shell, createdAgent)
        assertEquals(ShellMode.COMMAND, createdShellMode)
        assertEquals("/home/ned/projects/agents-term", createdCwd)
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
                                    exists = true,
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
        composeRule.onNodeWithTag("new_tab_sheet_list").performScrollToKey("tab_name")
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
        var createdAgent: AgentKind? = null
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
                        Result.success(FsListResponse(exists = true, path = "/home/ned/repo"))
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
        composeRule.onNodeWithTag("new_tab_sheet_list").performScrollToKey("tab_name")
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
        assertEquals(AgentKind.Agy, createdAgent)
        assertEquals("/home/ned/repo", createdCwd)
        assertEquals("Quick Tab", createdTitle)
    }

    @Test
    fun newTabSheetLazilyComposesBelowTheFoldSectionsAndPreservesStateAcrossScroll() {
        val manyDirs =
            (1..18).map { idx -> FsDirectoryEntry("subdir-$idx", "/home/ned/subdir-$idx") }
        var createdTitle: String? = null
        var createdSystemPrompt: String? = "UNSET"

        composeRule.setContent {
            AgentsTermTheme {
                Box(modifier = Modifier.width(360.dp).height(420.dp)) {
                    NewTabSheetContent(
                        agents = defaultAgents,
                        defaultCwd = "/home/ned",
                        canCreateTab = true,
                        onLoadDirectories = {
                            Result.success(
                                FsListResponse(
                                    exists = true,
                                    path = "/home/ned",
                                    parent = "/home",
                                    directories = manyDirs,
                                ),
                            )
                        },
                        onCreate = { _, _, _, title, _, systemPrompt, _ ->
                            createdTitle = title
                            createdSystemPrompt = systemPrompt
                        },
                    )
                }
            }
        }

        composeRule.waitForIdle()
        // Frame 1 renders top controls + sticky footer without composing below-the-fold sections.
        composeRule.onNodeWithTag("new_tab_sheet_title").assertIsDisplayed()
        composeRule.onNodeWithTag("agent_option_agy").assertIsDisplayed()
        composeRule.onNodeWithTag("create_tab_button").assertIsDisplayed()
        composeRule.onNodeWithTag("new_tab_system_prompt_switch").assertDoesNotExist()
        composeRule.onNodeWithTag("new_tab_name_input").assertDoesNotExist()

        // Scroll to lower sections, toggle system prompt off and enter a tab name, then scroll back
        // to top and focus a top control so lower items dispose while state stays preserved.
        composeRule.onNodeWithTag("new_tab_sheet_list").performScrollToKey("system_prompt")
        composeRule.onNodeWithTag("new_tab_system_prompt_switch").performScrollTo().performClick()
        composeRule.onNodeWithTag("new_tab_sheet_list").performScrollToKey("tab_name")
        composeRule
            .onNodeWithTag("new_tab_name_input")
            .performScrollTo()
            .performTextReplacement("Lazy Sheet Tab")
        composeRule.onNodeWithTag("new_tab_sheet_list").performScrollToKey("title")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("new_tab_system_prompt_switch").assertDoesNotExist()

        // Submitting still uses the preserved tab title and system prompt toggle even after
        // scrolling back to the top and disposing the system_prompt item.
        composeRule.onNodeWithTag("create_tab_button").performClick()
        composeRule.waitForIdle()
        assertEquals("Lazy Sheet Tab", createdTitle)
        assertEquals("", createdSystemPrompt)
    }

    @Test
    fun manySubdirectoriesStayInCompactRowKeepingModelPermissionAndCreateVisible() {
        val viewportHeight = 800.dp
        val manyDirs =
            (1..20).map { idx ->
                FsDirectoryEntry(
                    name = "repository-folder-${idx.toString().padStart(2, '0')}",
                    path = "/home/ned/repository-folder-${idx.toString().padStart(2, '0')}",
                )
            }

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
                                    exists = true,
                                    path = "/home/ned",
                                    parent = "/home",
                                    directories = manyDirs,
                                    truncated = false,
                                    totalCount = manyDirs.size,
                                ),
                            )
                        },
                        onCreate = { _, _, _, _, _, _, _ -> },
                    )
                }
            }
        }

        composeRule.waitForIdle()
        val chipsBounds =
            composeRule.onNodeWithTag("new_tab_dir_chips").assertIsDisplayed().getBoundsInRoot()
        val chipsHeight = chipsBounds.bottom - chipsBounds.top
        assertTrue(
            "Expected bounded single-row directory strip height <= 56.dp, got $chipsHeight",
            chipsHeight <= 56.dp,
        )

        // Model, Tool Permission Mode, and Create Tab all remain visible without scrolling.
        val modelBounds =
            composeRule.onNodeWithTag("new_tab_model_default").assertIsDisplayed().getBoundsInRoot()
        val permBounds =
            composeRule
                .onNodeWithTag("new_tab_permission_full-access")
                .assertIsDisplayed()
                .getBoundsInRoot()
        val createBounds =
            composeRule.onNodeWithTag("create_tab_button").assertIsDisplayed().getBoundsInRoot()
        assertTrue("Expected model selector inside viewport", modelBounds.bottom <= viewportHeight)
        assertTrue(
            "Expected permission mode selector inside viewport",
            permBounds.bottom <= viewportHeight,
        )
        assertTrue(
            "Expected create_tab_button inside viewport",
            createBounds.bottom <= viewportHeight,
        )

        // Canonical permission mode labels match #43.
        composeRule.onNodeWithTag("new_tab_permission_full-access").assertTextEquals("Full Access")
        composeRule
            .onNodeWithTag("new_tab_permission_accept-edits")
            .assertTextEquals("Accept Edits")
        composeRule.onNodeWithTag("new_tab_permission_plan").assertTextEquals("Plan Only")
        composeRule.onNodeWithTag("new_tab_permission_default").assertTextEquals("Ask / Safe")

        // Filter field is collapsed by default for non-truncated directories and opens via toggle.
        composeRule.onNodeWithTag("new_tab_dir_filter_input").assertDoesNotExist()
        composeRule.onNodeWithTag("new_tab_dir_filter_toggle").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("new_tab_dir_filter_input").assertIsDisplayed()
    }

    @Test
    fun truncatedDirectoryShowsNoticeAndQueriesServerFilter() {
        val cappedDirs =
            (1..50).map { idx ->
                FsDirectoryEntry(
                    name = "tmp-item-${idx.toString().padStart(3, '0')}",
                    path = "/tmp/tmp-item-${idx.toString().padStart(3, '0')}",
                )
            }
        val filterQueries = mutableListOf<Pair<String?, String?>>()

        composeRule.setContent {
            AgentsTermTheme {
                NewTabSheetContent(
                    agents = defaultAgents,
                    defaultCwd = "/tmp",
                    canCreateTab = true,
                    onLoadDirectories = {
                        Result.success(
                            FsListResponse(
                                exists = true,
                                path = "/tmp",
                                parent = "/",
                                directories = cappedDirs,
                                truncated = true,
                                totalCount = 2072,
                            ),
                        )
                    },
                    onFilterDirectories = { path, query ->
                        filterQueries.add(path to query)
                        if (query.isNullOrBlank()) {
                            Result.success(
                                FsListResponse(
                                    exists = true,
                                    path = "/tmp",
                                    parent = "/",
                                    directories = cappedDirs,
                                    truncated = true,
                                    totalCount = 2072,
                                ),
                            )
                        } else {
                            Result.success(
                                FsListResponse(
                                    exists = true,
                                    path = "/tmp",
                                    parent = "/",
                                    directories =
                                        listOf(
                                            FsDirectoryEntry("zebra-target", "/tmp/zebra-target"),
                                        ),
                                    truncated = false,
                                    totalCount = 1,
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
            .onNodeWithTag("new_tab_dir_truncated_notice")
            .assertIsDisplayed()
            .assertTextContains("Showing 50 of 2072 folders", substring = true)
        composeRule.onNodeWithTag("new_tab_dir_filter_input").assertIsDisplayed()

        // Typing a filter query triggers server-side filtering and displays the remote match.
        composeRule.onNodeWithTag("new_tab_dir_filter_input").performTextReplacement("zebra")
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.waitForIdle()

        assertTrue(
            "Expected onFilterDirectories('/tmp', 'zebra'), got $filterQueries",
            filterQueries.contains("/tmp" to "zebra"),
        )
        composeRule.onNodeWithTag("new_tab_dir_chip_zebra-target").assertIsDisplayed()
        composeRule.onNodeWithTag("new_tab_dir_truncated_notice").assertDoesNotExist()

        // Clearing the filter restores the capped listing.
        composeRule.onNodeWithTag("new_tab_dir_filter_clear").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertTrue(
            "Expected onFilterDirectories('/tmp', null) on clear, got $filterQueries",
            filterQueries.contains("/tmp" to null),
        )
        composeRule.onNodeWithTag("new_tab_dir_truncated_notice").assertIsDisplayed()
    }

    @Test
    fun tappingFilteredDirectoryChipNavigatesWithoutSpuriousParentRefetch() {
        val cappedDirs =
            (1..50).map { idx ->
                FsDirectoryEntry(
                    name = "tmp-item-${idx.toString().padStart(3, '0')}",
                    path = "/tmp/tmp-item-${idx.toString().padStart(3, '0')}",
                )
            }
        val filterQueries = mutableListOf<Pair<String?, String?>>()
        val childLoadGate = CompletableDeferred<Result<FsListResponse>>()

        composeRule.setContent {
            AgentsTermTheme {
                NewTabSheetContent(
                    agents = defaultAgents,
                    defaultCwd = "/tmp",
                    canCreateTab = true,
                    onLoadDirectories = { requested ->
                        if (requested == "/tmp/zebra-target") {
                            childLoadGate.await()
                        } else {
                            Result.success(
                                FsListResponse(
                                    exists = true,
                                    path = "/tmp",
                                    parent = "/",
                                    directories = cappedDirs,
                                    truncated = true,
                                    totalCount = 2072,
                                ),
                            )
                        }
                    },
                    onFilterDirectories = { path, query ->
                        filterQueries.add(path to query)
                        Result.success(
                            FsListResponse(
                                exists = true,
                                path = "/tmp",
                                parent = "/",
                                directories =
                                    listOf(FsDirectoryEntry("zebra-target", "/tmp/zebra-target")),
                                truncated = false,
                                totalCount = 1,
                            ),
                        )
                    },
                    onCreate = { _, _, _, _, _, _, _ -> },
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("new_tab_dir_filter_input").performTextReplacement("zebra")
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.waitForIdle()
        assertEquals(listOf("/tmp" to "zebra"), filterQueries)

        // Tap the matched chip while the child directory load is still in flight: must NOT
        // fire a spurious onFilterDirectories("/tmp", null) call on the parent directory.
        composeRule.onNodeWithTag("new_tab_dir_chip_zebra-target").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("/tmp" to "zebra"), filterQueries)

        childLoadGate.complete(
            Result.success(
                FsListResponse(
                    exists = true,
                    path = "/tmp/zebra-target",
                    parent = "/tmp",
                    directories = emptyList(),
                    truncated = false,
                    totalCount = 0,
                ),
            ),
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("new_tab_cwd_basename").assertTextEquals("zebra-target")
        composeRule.onNodeWithTag("new_tab_dir_filter_input").assertDoesNotExist()
        assertEquals(listOf("/tmp" to "zebra"), filterQueries)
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

    @Test
    fun coldOpenReservesStableDirectoryRowHeightAndParentSlotUntilListingArrives() {
        val listingGate = CompletableDeferred<Result<FsListResponse>>()

        composeRule.setContent {
            AgentsTermTheme {
                Box(modifier = Modifier.width(360.dp).height(800.dp)) {
                    NewTabSheetContent(
                        agents = defaultAgents,
                        defaultCwd = "/home/ned/project",
                        canCreateTab = true,
                        onLoadDirectories = { listingGate.await() },
                        onCreate = { _, _, _, _, _, _, _ -> },
                    )
                }
            }
        }

        composeRule.waitForIdle()
        // While /api/fs is in flight, a 48dp placeholder slot is reserved and chips are absent.
        val loadingBounds =
            composeRule.onNodeWithTag("new_tab_dir_loading").assertIsDisplayed().getBoundsInRoot()
        assertEquals(48f, (loadingBounds.bottom - loadingBounds.top).value, 1f)
        composeRule.onNodeWithTag("new_tab_dir_chips").assertDoesNotExist()
        composeRule.onNodeWithTag("parent_folder_button").assertDoesNotExist()

        val modelTopBefore =
            composeRule.onNodeWithTag("new_tab_model_default").getBoundsInRoot().top
        val cwdBoundsBefore = composeRule.onNodeWithTag("new_tab_cwd_input").getBoundsInRoot()
        val cwdWidthBefore = cwdBoundsBefore.right - cwdBoundsBefore.left

        listingGate.complete(
            Result.success(
                FsListResponse(
                    exists = true,
                    path = "/home/ned/project",
                    parent = "/home/ned",
                    directories =
                        listOf(
                            FsDirectoryEntry("android", "/home/ned/project/android"),
                            FsDirectoryEntry("daemon", "/home/ned/project/daemon"),
                        ),
                    totalCount = 2,
                ),
            ),
        )
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("new_tab_dir_loading").assertDoesNotExist()
        composeRule.onNodeWithTag("new_tab_dir_chips").assertIsDisplayed()
        composeRule.onNodeWithTag("parent_folder_button").assertIsDisplayed()

        val modelTopAfter = composeRule.onNodeWithTag("new_tab_model_default").getBoundsInRoot().top
        val cwdBoundsAfter = composeRule.onNodeWithTag("new_tab_cwd_input").getBoundsInRoot()
        val cwdWidthAfter = cwdBoundsAfter.right - cwdBoundsAfter.left

        assertEquals(
            "Expected no vertical shift below directory chips when listing arrives",
            modelTopBefore.value,
            modelTopAfter.value,
            1f,
        )
        assertEquals(
            "Expected no horizontal shrink of CWD input when parent folder button arrives",
            cwdWidthBefore.value,
            cwdWidthAfter.value,
            1f,
        )
    }

    @Test
    fun coldOpenCollapsesLoadingPlaceholderWhenDirectoryIsEmptyOrFails() {
        val emptyGate = CompletableDeferred<Result<FsListResponse>>()

        composeRule.setContent {
            AgentsTermTheme {
                NewTabSheetContent(
                    agents = defaultAgents,
                    defaultCwd = "/home/ned/empty",
                    canCreateTab = true,
                    onLoadDirectories = { emptyGate.await() },
                    onCreate = { _, _, _, _, _, _, _ -> },
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("new_tab_dir_loading").assertIsDisplayed()

        emptyGate.complete(
            Result.success(
                FsListResponse(
                    exists = true,
                    path = "/home/ned/empty",
                    parent = "/home/ned",
                    directories = emptyList(),
                    totalCount = 0,
                ),
            ),
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("new_tab_dir_loading").assertDoesNotExist()
        composeRule.onNodeWithTag("new_tab_dir_chips").assertDoesNotExist()
    }

    @Test
    fun coldOpenCollapsesLoadingPlaceholderOnListingError() {
        val errorGate = CompletableDeferred<Result<FsListResponse>>()

        composeRule.setContent {
            AgentsTermTheme {
                NewTabSheetContent(
                    agents = defaultAgents,
                    defaultCwd = "/home/ned/offline",
                    canCreateTab = true,
                    onLoadDirectories = { errorGate.await() },
                    onCreate = { _, _, _, _, _, _, _ -> },
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("new_tab_dir_loading").assertIsDisplayed()

        errorGate.complete(Result.failure(IOException("daemon unreachable")))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("new_tab_dir_loading").assertDoesNotExist()
        composeRule
            .onNodeWithText("Directory listing error: daemon unreachable")
            .assertIsDisplayed()
    }

    @Test
    fun warmOpenRendersInitialFsListingImmediatelyAndRefreshesWithoutClobberingEditedCwd() {
        val cachedListing =
            FsListResponse(
                exists = true,
                path = "/home/ned/project",
                parent = "/home/ned",
                directories =
                    listOf(FsDirectoryEntry("cached-dir", "/home/ned/project/cached-dir")),
                totalCount = 1,
            )
        val refreshGate = CompletableDeferred<Result<FsListResponse>>()
        var filterCalls = 0

        composeRule.setContent {
            AgentsTermTheme {
                NewTabSheetContent(
                    agents = defaultAgents,
                    defaultCwd = "/home/ned/project",
                    canCreateTab = true,
                    initialFsListing = cachedListing,
                    onLoadInitialDirectories = { refreshGate.await() },
                    onLoadDirectories = { Result.success(cachedListing) },
                    onFilterDirectories = { _, _ ->
                        filterCalls += 1
                        Result.success(cachedListing)
                    },
                    onCreate = { _, _, _, _, _, _, _ -> },
                )
            }
        }

        composeRule.waitForIdle()
        // Cached chips & parent button appear immediately before background refresh resolves.
        composeRule.onNodeWithTag("new_tab_dir_loading").assertDoesNotExist()
        composeRule.onNodeWithTag("new_tab_dir_chips").assertIsDisplayed()
        composeRule.onNodeWithTag("new_tab_dir_chip_cached-dir").assertIsDisplayed()
        composeRule.onNodeWithTag("parent_folder_button").assertIsDisplayed()
        assertEquals("Warm open must not trigger a redundant filter request", 0, filterCalls)

        // User edits CWD while stale-while-revalidate refresh is still in flight.
        composeRule.onNodeWithTag("new_tab_cwd_input").performTextReplacement("/home/ned/custom")
        composeRule.waitForIdle()

        refreshGate.complete(
            Result.success(
                cachedListing.copy(
                    directories =
                        listOf(FsDirectoryEntry("fresh-dir", "/home/ned/project/fresh-dir")),
                ),
            ),
        )
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("new_tab_dir_chip_fresh-dir").assertIsDisplayed()
        composeRule.onNodeWithTag("new_tab_cwd_input").assertTextEquals("/home/ned/custom")
        assertEquals(0, filterCalls)
    }

    @Test
    fun newTabSheetDismissRequestedAnimatesHideAndInvokesOnDismissOnce() {
        var sheetOpen by mutableStateOf(true)
        var dismissRequested by mutableStateOf(false)
        var dismissCount = 0

        composeRule.setContent {
            AgentsTermTheme {
                if (sheetOpen) {
                    NewTabSheet(
                        agents = defaultAgents,
                        defaultCwd = "/home/ned",
                        canCreateTab = true,
                        dismissRequested = dismissRequested,
                        onLoadDirectories = {
                            Result.success(FsListResponse(exists = true, path = "/home/ned"))
                        },
                        onDismiss = {
                            dismissCount += 1
                            sheetOpen = false
                        },
                        onCreate = { _, _, _, _, _, _, _ -> },
                    )
                }
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("new_tab_sheet").assertIsDisplayed()
        composeRule.onNodeWithTag("create_tab_button").assertIsEnabled()

        // Verify ModalBottomSheet propagates testTagsAsResourceId for UIAutomator / benchmarks.
        val sheetNode = composeRule.onNodeWithTag("new_tab_sheet").fetchSemanticsNode()
        var ancestor = sheetNode.parent
        var hasTestTagsAsResourceId = false
        while (ancestor != null) {
            if (
                ancestor.config.contains(SemanticsPropertiesAndroid.TestTagsAsResourceId) &&
                    ancestor.config[SemanticsPropertiesAndroid.TestTagsAsResourceId]
            ) {
                hasTestTagsAsResourceId = true
                break
            }
            ancestor = ancestor.parent
        }
        assertTrue(
            "Expected NewTabSheet dialog window to set testTagsAsResourceId = true",
            hasTestTagsAsResourceId,
        )

        dismissRequested = true
        composeRule.waitForIdle()

        assertEquals(1, dismissCount)
        assertFalse(sheetOpen)
        composeRule.onNodeWithTag("new_tab_sheet").assertDoesNotExist()
    }

    @Test
    fun dirFilterToggleRemainsVisibleWithQueryAndClearsWhenClosed() {
        val dirs =
            listOf("alpha", "beta", "gamma", "delta", "epsilon").map { name ->
                FsDirectoryEntry(name, "/home/ned/$name")
            }
        val listing =
            FsListResponse(
                exists = true,
                path = "/home/ned",
                parent = "/home",
                directories = dirs,
                totalCount = dirs.size,
            )

        composeRule.setContent {
            AgentsTermTheme {
                NewTabSheetContent(
                    agents = defaultAgents,
                    defaultCwd = "/home/ned",
                    canCreateTab = true,
                    initialFsListing = listing,
                    onLoadDirectories = { Result.success(listing) },
                    onCreate = { _, _, _, _, _, _, _ -> },
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("new_tab_dir_filter_toggle").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("new_tab_dir_filter_input").assertIsDisplayed()
        composeRule.onNodeWithTag("new_tab_dir_filter_input").performTextReplacement("alp")
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("new_tab_dir_filter_toggle").assertIsDisplayed().performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("new_tab_dir_filter_input").assertDoesNotExist()
        composeRule.onNodeWithTag("new_tab_dir_chip_beta").assertIsDisplayed()
    }

    @Test
    fun selectingMissingHarnessShowsInstallCardAndTriggersInstallAndRecheck() {
        var agentsState by
            mutableStateOf(
                listOf(
                    AvailableAgentInfo(
                        type = AgentKind.Agy,
                        name = "Antigravity",
                        label = "Antigravity",
                        description = "Antigravity CLI",
                        binary = "agy",
                        available = true,
                        installCommand =
                            "curl -fsSL https://antigravity.google/cli/install.sh | bash",
                    ),
                    AvailableAgentInfo(
                        type = AgentKind.Claude,
                        name = "Claude Code",
                        label = "Claude",
                        description = "Claude CLI",
                        binary = "claude",
                        available = false,
                        installCommand = "curl -fsSL https://claude.ai/install.sh | bash",
                    ),
                    AvailableAgentInfo(
                        type = AgentKind.Shell,
                        name = "Shell",
                        label = "Shell",
                        description = "Persistent bash",
                        binary = "bash",
                        available = true,
                    ),
                ),
            )
        var installedAgent: AgentKind? = null
        var recheckCount = 0
        var createCount = 0

        composeRule.setContent {
            AgentsTermTheme {
                NewTabSheetContent(
                    agents = agentsState,
                    defaultCwd = "/home/ned",
                    canCreateTab = true,
                    onLoadDirectories = {
                        Result.success(FsListResponse(exists = true, path = "/home/ned"))
                    },
                    onCreate = { _, _, _, _, _, _, _ -> createCount++ },
                    onInstallAgent = { installedAgent = it },
                    onRecheckAgents = { recheckCount++ },
                )
            }
        }

        composeRule.waitForIdle()
        // Initial selection picks the first available agent (agy), not the missing one.
        composeRule.onNodeWithTag("new_tab_missing_harness_card").assertDoesNotExist()
        composeRule.onNodeWithTag("create_tab_button").assertTextEquals("Create Tab")

        // Selecting the missing Claude harness swaps to the install card and Install CTA.
        composeRule.onNodeWithTag("agent_option_claude").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("new_tab_missing_harness_card").assertIsDisplayed()
        composeRule
            .onNodeWithTag("new_tab_install_command")
            .assertIsDisplayed()
            .assertTextEquals("curl -fsSL https://claude.ai/install.sh | bash")
        composeRule.onNodeWithTag("new_tab_name_input").assertDoesNotExist()
        composeRule.onNodeWithTag("new_tab_model_default").assertDoesNotExist()

        composeRule
            .onNodeWithTag("new_tab_recheck_agents_button")
            .assertIsDisplayed()
            .performClick()
        assertEquals(1, recheckCount)

        composeRule
            .onNodeWithTag("create_tab_button")
            .assertIsEnabled()
            .assertTextEquals("Install Claude Code")
            .performClick()
        assertEquals(AgentKind.Claude, installedAgent)
        assertEquals(0, createCount)

        // Once re-check discovers the binary, normal tab creation controls reappear in place.
        agentsState = agentsState.map {
            if (it.type == AgentKind.Claude) it.copy(available = true) else it
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("new_tab_missing_harness_card").assertDoesNotExist()
        composeRule
            .onNodeWithTag("create_tab_button")
            .assertIsEnabled()
            .assertTextEquals("Create Tab")
    }

    @Test
    fun missingHarnessWithoutInstallCommandDisablesInstallButtonForOlderDaemon() {
        val olderDaemonAgents =
            listOf(
                AvailableAgentInfo(
                    type = AgentKind.Codex,
                    name = "Codex",
                    label = "Codex",
                    description = "Codex CLI",
                    binary = "codex",
                    available = false,
                    installCommand = null,
                ),
            )

        composeRule.setContent {
            AgentsTermTheme {
                NewTabSheetContent(
                    agents = olderDaemonAgents,
                    defaultCwd = "/home/ned",
                    canCreateTab = true,
                    onLoadDirectories = {
                        Result.success(FsListResponse(exists = true, path = "/home/ned"))
                    },
                    onCreate = { _, _, _, _, _, _, _ -> },
                    onInstallAgent = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("new_tab_missing_harness_card").assertIsDisplayed()
        composeRule.onNodeWithTag("new_tab_install_command").assertDoesNotExist()
        composeRule
            .onNodeWithTag("create_tab_button")
            .assertIsNotEnabled()
            .assertTextEquals("Install Codex")
    }
}
