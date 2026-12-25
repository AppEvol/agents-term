package com.appevol.agentsterm.ui.workspace

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.FsDirectoryEntry
import com.appevol.agentsterm.data.FsListResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.ui.assertAccessible
import com.appevol.agentsterm.ui.chat.EmptyChatState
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
class ChangeFolderSheetUiTest {

    @get:Rule val composeRule = createComposeRule()

    @Test
    fun changeFolderSheetBrowsesSubfolderEnablesSaveAndInvokesCallback() {
        var savedCwd: String? = null
        val listings =
            mapOf(
                "/home/ned/wrong" to
                    FsListResponse(
                        exists = true,
                        path = "/home/ned/wrong",
                        parent = "/home/ned",
                        directories = emptyList(),
                    ),
                "/home/ned" to
                    FsListResponse(
                        exists = true,
                        path = "/home/ned",
                        parent = "/home",
                        directories =
                            listOf(
                                FsDirectoryEntry("right-repo", "/home/ned/right-repo"),
                                FsDirectoryEntry("wrong", "/home/ned/wrong"),
                            ),
                    ),
                "/home/ned/right-repo" to
                    FsListResponse(
                        exists = true,
                        path = "/home/ned/right-repo",
                        parent = "/home/ned",
                        directories = emptyList(),
                    ),
            )

        composeRule.setContent {
            AgentsTermTheme {
                ChangeFolderSheetContent(
                    tabTitle = "Claude · wrong",
                    currentCwd = "/home/ned/wrong",
                    onLoadDirectories = { path ->
                        Result.success(
                            listings[path] ?: FsListResponse(exists = true, path = path.orEmpty()),
                        )
                    },
                    onSave = { savedCwd = it },
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("change_folder_sheet").assertIsDisplayed()
        composeRule.onNodeWithTag("change_folder_save").assertIsNotEnabled()

        composeRule.onNodeWithTag("change_folder_parent_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("change_folder_dir_chip_right-repo").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("change_folder_cwd_basename").assertTextContains("right-repo")
        composeRule.onNodeWithTag("change_folder_save").assertIsEnabled().performClick()

        assertEquals("/home/ned/right-repo", savedCwd)
        composeRule.assertAccessible("ChangeFolderSheet")
    }

    @Test
    fun changeFolderSheetShowsInlineErrorBanner() {
        composeRule.setContent {
            AgentsTermTheme {
                ChangeFolderSheetContent(
                    tabTitle = "Claude · wrong",
                    currentCwd = "/home/ned/wrong",
                    onLoadDirectories = {
                        Result.success(FsListResponse(exists = true, path = "/home/ned/wrong"))
                    },
                    onSave = {},
                    saveError = "Cannot change folder after the first message",
                )
            }
        }

        composeRule.waitForIdle()
        composeRule
            .onNodeWithTag("change_folder_error")
            .assertIsDisplayed()
            .assertTextContains("Cannot change folder after the first message")
    }

    @Test
    fun emptyChatStateShowsChangeFolderChipWhenEditableAndPlainTextWhenWorking() {
        var changeFolderClicks = 0
        val emptyTab =
            TabRecord(
                id = "tab_1",
                title = "Claude · wrong",
                agent = AgentKind.Claude,
                cwd = "/home/ned/wrong",
                status = TabStatus.IDLE,
                messageCount = 0,
            )

        composeRule.setContent {
            AgentsTermTheme {
                EmptyChatState(
                    tab = emptyTab,
                    agentLabel = "Claude",
                    onPickPrompt = {},
                    onChangeFolder = { changeFolderClicks++ },
                )
            }
        }

        composeRule
            .onNodeWithTag("empty_chat_change_folder")
            .assertIsDisplayed()
            .assertTextContains("/home/ned/wrong")
            .performClick()
        assertEquals(1, changeFolderClicks)
        composeRule.assertAccessible("EmptyChatState_EditableFolder")
    }

    @Test
    fun emptyChatStateHidesChangeFolderChipWhenTabIsWorking() {
        val workingTab =
            TabRecord(
                id = "tab_2",
                title = "Claude · repo",
                agent = AgentKind.Claude,
                cwd = "/home/ned/repo",
                status = TabStatus.WORKING,
                messageCount = 0,
            )

        composeRule.setContent {
            AgentsTermTheme {
                EmptyChatState(
                    tab = workingTab,
                    agentLabel = "Claude",
                    onPickPrompt = {},
                    onChangeFolder = {},
                )
            }
        }

        assertTrue(
            composeRule
                .onAllNodesWithTag("empty_chat_change_folder")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
    }
}
