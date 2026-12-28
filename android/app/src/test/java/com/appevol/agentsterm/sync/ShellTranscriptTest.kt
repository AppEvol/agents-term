package com.appevol.agentsterm.sync

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.UsageStats
import com.appevol.agentsterm.ui.chat.ChatWorkspace
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp")
class ShellTranscriptTest {

    @get:Rule val composeRule = createComposeRule()

    private val idleShellTab =
        TabRecord(
            id = "tab_shell",
            title = "Shell · repo",
            agent = AgentKind.Shell,
            cwd = "/home/ned/projects/agents-term",
            status = TabStatus.IDLE,
        )

    @Test
    fun quietSuccessCommandShowsExitZeroWithoutEmptyCodeBlockOrPlaceholder() {
        val messages =
            listOf(
                ChatMessage(id = "u1", tabId = "tab_shell", role = MessageRole.USER, text = "true"),
                ChatMessage(
                    id = "a1",
                    tabId = "tab_shell",
                    role = MessageRole.ASSISTANT,
                    text = "",
                    status = MessageStatus.COMPLETE,
                    exitCode = 0,
                    usage = UsageStats(durationMs = 18L),
                ),
                ChatMessage(
                    id = "u2",
                    tabId = "tab_shell",
                    role = MessageRole.USER,
                    text = "export FOO=bar",
                ),
                ChatMessage(
                    id = "a2",
                    tabId = "tab_shell",
                    role = MessageRole.ASSISTANT,
                    text = "",
                    status = MessageStatus.COMPLETE,
                    exitCode = 0,
                    usage = null,
                ),
            )

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = idleShellTab,
                    messages = messages,
                    isLoading = false,
                    isConnected = true,
                )
            }
        }

        composeRule
            .onNodeWithTag("shell_exit_code_a1")
            .assertIsDisplayed()
            .assertTextEquals("Exit 0")
        composeRule.onNodeWithText("18ms").assertIsDisplayed()
        composeRule
            .onNodeWithTag("shell_exit_code_a2")
            .assertIsDisplayed()
            .assertTextEquals("Exit 0")
        assertTrue(
            "Quiet Shell command must not render empty-agent placeholder",
            composeRule
                .onAllNodesWithText("No response text was returned by the agent.")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        assertTrue(
            "Quiet Shell command must not render an empty code block",
            composeRule
                .onAllNodesWithContentDescription("Copy code")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
    }

    @Test
    fun quietFailureCommandShowsExitOneWithoutDuplicateErrorBanner() {
        val messages =
            listOf(
                ChatMessage(
                    id = "u1",
                    tabId = "tab_shell",
                    role = MessageRole.USER,
                    text = "false",
                ),
                ChatMessage(
                    id = "a_false",
                    tabId = "tab_shell",
                    role = MessageRole.ASSISTANT,
                    text = "",
                    status = MessageStatus.ERROR,
                    error = "Exited with code 1",
                    exitCode = 1,
                ),
            )

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = idleShellTab,
                    messages = messages,
                    isLoading = false,
                    isConnected = true,
                )
            }
        }

        composeRule
            .onNodeWithTag("shell_exit_code_a_false")
            .assertIsDisplayed()
            .assertTextEquals("Exit 1")
        assertTrue(
            "Redundant 'Exited with code 1' banner must not duplicate Exit 1 badge",
            composeRule.onAllNodesWithText("Exited with code 1").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            composeRule
                .onAllNodesWithText("No response text was returned by the agent.")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
    }

    @Test
    fun realErrorWithoutExitCodeAndDetailedErrorStillRenderErrorBanner() {
        val messages =
            listOf(
                ChatMessage(id = "u1", tabId = "tab_shell", role = MessageRole.USER, text = "pwd"),
                ChatMessage(
                    id = "a_cwd_err",
                    tabId = "tab_shell",
                    role = MessageRole.ASSISTANT,
                    text = "",
                    status = MessageStatus.ERROR,
                    error = "Working directory does not exist: /bad",
                    exitCode = null,
                ),
                ChatMessage(
                    id = "u2",
                    tabId = "tab_shell",
                    role = MessageRole.USER,
                    text = "oom-cmd",
                ),
                ChatMessage(
                    id = "a_detail_err",
                    tabId = "tab_shell",
                    role = MessageRole.ASSISTANT,
                    text = "",
                    status = MessageStatus.ERROR,
                    error = "Process terminated by SIGKILL",
                    exitCode = 137,
                ),
            )

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = idleShellTab,
                    messages = messages,
                    isLoading = false,
                    isConnected = true,
                )
            }
        }

        composeRule.onNodeWithText("Working directory does not exist: /bad").assertIsDisplayed()
        composeRule.onNodeWithTag("shell_exit_code_a_cwd_err").assertDoesNotExist()
        composeRule
            .onNodeWithTag("shell_exit_code_a_detail_err")
            .assertIsDisplayed()
            .assertTextEquals("Exit 137")
        composeRule.onNodeWithText("Process terminated by SIGKILL").assertIsDisplayed()
    }
}
