package com.appevol.agentsterm.ui.chat

import android.content.ClipboardManager
import android.content.Context
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.height
import androidx.test.core.app.ApplicationProvider
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.DeniedAction
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageSegment
import com.appevol.agentsterm.data.MessageSegmentType
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.ToolCallStatus
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp")
class ChatToolCallsUiTest {

    @get:Rule val composeRule = createComposeRule()

    private val testTab =
        TabRecord(
            id = "tab_1",
            title = "Claude · agents-term",
            agent = AgentKind.Claude,
            cwd = "/home/ned/projects/agents-term",
            status = TabStatus.IDLE,
        )

    @Test
    fun runningToolRunStaysCollapsedToSummaryHeaderUntilExpanded() {
        val tools =
            listOf(
                ToolCallItem(
                    "t1",
                    "Bash",
                    "cd ~/projects/app && git status",
                    """{"command":"cd ~/projects/app && git status","description":"Check git status"}""",
                    "clean",
                    ToolCallStatus.DONE,
                    120L,
                ),
                ToolCallItem(
                    "t2",
                    "Bash",
                    "cd ~/projects/app && git diff",
                    """{"command":"cd ~/projects/app && git diff","description":"Inspect diff"}""",
                    "0 changes",
                    ToolCallStatus.DONE,
                    90L,
                ),
                ToolCallItem(
                    "t3",
                    "Bash",
                    "cd ~/projects/app && git log -n 5",
                    """{"command":"cd ~/projects/app && git log -n 5","description":"Read recent commits"}""",
                    "abc123",
                    ToolCallStatus.DONE,
                    80L,
                ),
                ToolCallItem(
                    "t4",
                    "Bash",
                    "cd ~/projects/app && ls -la",
                    """{"command":"cd ~/projects/app && ls -la","description":"List workspace files"}""",
                    "README.md",
                    ToolCallStatus.DONE,
                    60L,
                ),
                ToolCallItem(
                    "t5",
                    "Bash",
                    "cd ~/projects/app && pytest",
                    """{"command":"cd ~/projects/app && pytest","description":"Run daemon tests"}""",
                    "28 passed",
                    ToolCallStatus.DONE,
                    450L,
                ),
                ToolCallItem(
                    "t6",
                    "Bash",
                    "cd ~/projects/app && gradle test",
                    """{"command":"cd ~/projects/app && gradle test","description":"Run Android unit tests"}""",
                    null,
                    ToolCallStatus.RUNNING,
                    null,
                ),
            )
        val message =
            ChatMessage(
                id = "msg_running",
                tabId = "tab_1",
                role = MessageRole.ASSISTANT,
                text = "Checking the repository.",
                toolCalls = tools,
                segments =
                    listOf(
                        MessageSegment(MessageSegmentType.TEXT, text = "Checking the repository."),
                    ) + tools.map { MessageSegment(MessageSegmentType.TOOL, toolCallId = it.id) },
                status = MessageStatus.STREAMING,
            )

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab =
                        testTab.copy(
                            status = TabStatus.WORKING,
                            statusDetail = "Running Bash: Run Android unit tests",
                        ),
                    messages = listOf(message),
                    isLoading = false,
                    isConnected = true,
                )
            }
        }

        // Summary header collapses all 6 calls into one stable row (active command stays in
        // composer status)
        composeRule.onNodeWithText("6 tool calls · 5 done · 1 running").assertIsDisplayed()
        // Only the group header keeps a sandclock indicator
        composeRule
            .onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate))
            .assertCountEquals(1)
        // Individual tool call rows remain hidden until the header is tapped
        assertTrue(
            composeRule.onAllNodesWithText("Check git status").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            composeRule.onAllNodesWithText("Run daemon tests").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            composeRule.onAllNodesWithTag("tool_call_card_t6").fetchSemanticsNodes().isEmpty(),
        )

        // Tapping the group header reveals all 6 calls with their meaningful descriptions
        composeRule.onNodeWithTag("tool_run_header").performClick()
        composeRule.onNodeWithText("Check git status").assertIsDisplayed()
        composeRule.onNodeWithText("Run daemon tests").assertIsDisplayed()
        composeRule.onNodeWithText("Run Android unit tests").assertIsDisplayed()

        // Tapping an individual call expands its output
        composeRule.onNodeWithTag("tool_call_card_t5").performClick()
        composeRule.onNodeWithText("28 passed").assertIsDisplayed()
    }

    @Test
    fun completedInterleavedTurnRendersStepsAndCollapsedToolRunsInOrder() {
        val t1 =
            ToolCallItem(
                "t1",
                "Bash",
                "cd ~/projects/app && git status",
                status = ToolCallStatus.DONE,
                durationMs = 110L,
            )
        val t2 =
            ToolCallItem(
                "t2",
                "Bash",
                "cd ~/projects/app && git diff",
                status = ToolCallStatus.DONE,
                durationMs = 140L,
            )
        val t3 =
            ToolCallItem(
                "t3",
                "Bash",
                "cd ~/projects/app && pytest",
                status = ToolCallStatus.DONE,
                durationMs = 300L,
            )
        val t4 =
            ToolCallItem(
                "t4",
                "Bash",
                "cd ~/projects/app && gradle test",
                status = ToolCallStatus.DONE,
                durationMs = 900L,
            )
        val message =
            ChatMessage(
                id = "msg_interleaved",
                tabId = "tab_1",
                role = MessageRole.ASSISTANT,
                text =
                    "First I will inspect git.\n\nNow I will run the suites.\n\nEverything passed.",
                toolCalls = listOf(t1, t2, t3, t4),
                segments =
                    listOf(
                        MessageSegment(MessageSegmentType.TEXT, text = "First I will inspect git."),
                        MessageSegment(MessageSegmentType.TOOL, toolCallId = "t1"),
                        MessageSegment(MessageSegmentType.TOOL, toolCallId = "t2"),
                        MessageSegment(
                            MessageSegmentType.TEXT,
                            text = "Now I will run the suites.",
                        ),
                        MessageSegment(MessageSegmentType.TOOL, toolCallId = "t3"),
                        MessageSegment(MessageSegmentType.TOOL, toolCallId = "t4"),
                        MessageSegment(MessageSegmentType.TEXT, text = "Everything passed."),
                    ),
                status = MessageStatus.COMPLETE,
            )

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = testTab,
                    messages = listOf(message),
                    isLoading = false,
                    isConnected = true,
                )
            }
        }

        val step1Top =
            composeRule
                .onNodeWithText("First I will inspect git.")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
                .top
        val step2Top =
            composeRule
                .onNodeWithText("Now I will run the suites.")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
                .top
        val finalTop =
            composeRule
                .onNodeWithText("Everything passed.")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
                .top

        // Finished calls are collapsed into summary rows (none of the individual commands shown
        // yet)
        val groupNodes = composeRule.onAllNodesWithText("2 tool calls · 2 done")
        assertTrue(groupNodes.fetchSemanticsNodes().size == 2)
        val group1Top = groupNodes[0].getUnclippedBoundsInRoot().top
        val group2Top = groupNodes[1].getUnclippedBoundsInRoot().top
        assertTrue(composeRule.onAllNodesWithText("git status").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("pytest").fetchSemanticsNodes().isEmpty())

        // Verify strict chronological vertical layout: step 1 -> tools 1 -> step 2 -> tools 2 ->
        // final answer
        assertTrue(
            "Expected step1 < group1 < step2 < group2 < final",
            step1Top < group1Top &&
                group1Top < step2Top &&
                step2Top < group2Top &&
                group2Top < finalTop,
        )
    }

    @Test
    fun liveRunKeepsCardHeightConstantAcrossRunningGapsTextAndCompletion() {
        fun call(
            id: String,
            description: String,
            status: ToolCallStatus,
            durationMs: Long? = null,
        ) =
            ToolCallItem(
                id = id,
                name = "Bash",
                inputSummary = "git $id",
                inputJson = """{"command":"git $id","description":"$description"}""",
                status = status,
                durationMs = durationMs,
            )
        val t1Done = call("t1", "Check git status", ToolCallStatus.DONE, 100L)
        val t2Running = call("t2", "Inspect diff", ToolCallStatus.RUNNING)
        val t2Done = call("t2", "Inspect diff", ToolCallStatus.DONE, 100L)

        fun message(
            calls: List<ToolCallItem>,
            status: MessageStatus,
            trailingText: String? = null,
        ): ChatMessage {
            val segments = buildList {
                calls.forEach { add(MessageSegment(MessageSegmentType.TOOL, toolCallId = it.id)) }
                if (trailingText != null) {
                    add(MessageSegment(MessageSegmentType.TEXT, text = trailingText))
                }
            }
            return ChatMessage(
                id = "msg_between_calls",
                tabId = "tab_1",
                role = MessageRole.ASSISTANT,
                text = trailingText.orEmpty(),
                toolCalls = calls,
                segments = segments,
                status = status,
            )
        }

        var current by mutableStateOf(message(listOf(t1Done, t2Running), MessageStatus.STREAMING))

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = testTab.copy(status = TabStatus.WORKING),
                    messages = listOf(current),
                    isLoading = false,
                    isConnected = true,
                )
            }
        }

        val runningHeight =
            composeRule.onNodeWithTag("tool_run_group").getUnclippedBoundsInRoot().height
        composeRule.onNodeWithText("2 tool calls · 1 done · 1 running").assertIsDisplayed()
        composeRule
            .onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate))
            .assertCountEquals(1)
        assertTrue(composeRule.onAllNodesWithText("Inspect diff").fetchSemanticsNodes().isEmpty())

        // Inter-call gap while still streaming: header stays active without flashing duration or
        // changing height.
        current = message(listOf(t1Done, t2Done), MessageStatus.STREAMING)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("2 tool calls · 2 done").assertIsDisplayed()
        composeRule
            .onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate))
            .assertCountEquals(1)
        assertTrue(composeRule.onAllNodesWithText("200ms").fetchSemanticsNodes().isEmpty())
        assertEquals(
            runningHeight,
            composeRule.onNodeWithTag("tool_run_group").getUnclippedBoundsInRoot().height,
        )

        // Assistant starts streaming text after the tool run: icon flips from sandclock to
        // checkmark
        // and duration appears, while card height stays strictly identical.
        current =
            message(listOf(t1Done, t2Done), MessageStatus.STREAMING, trailingText = "Looks clean.")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("2 tool calls · 2 done").assertIsDisplayed()
        composeRule.onNodeWithText("200ms").assertIsDisplayed()
        composeRule
            .onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate))
            .assertCountEquals(0)
        assertEquals(
            runningHeight,
            composeRule.onNodeWithTag("tool_run_group").getUnclippedBoundsInRoot().height,
        )

        // Turn completes: height stays identical.
        current =
            message(listOf(t1Done, t2Done), MessageStatus.COMPLETE, trailingText = "Looks clean.")
        composeRule.waitForIdle()
        assertEquals(
            runningHeight,
            composeRule.onNodeWithTag("tool_run_group").getUnclippedBoundsInRoot().height,
        )
    }

    @Test
    fun parallelRunningCallsKeepCollapsedCardHeightConstantAndRevealAllWhenExpanded() {
        fun tool(id: String, desc: String, status: ToolCallStatus, durationMs: Long? = null) =
            ToolCallItem(
                id = id,
                name = "read_file",
                inputSummary = desc,
                inputJson = """{"description":"$desc"}""",
                status = status,
                durationMs = durationMs,
            )

        fun msg(calls: List<ToolCallItem>, status: MessageStatus = MessageStatus.STREAMING) =
            ChatMessage(
                id = "msg_parallel",
                tabId = "tab_1",
                role = MessageRole.ASSISTANT,
                toolCalls = calls,
                segments =
                    calls.map { MessageSegment(MessageSegmentType.TOOL, toolCallId = it.id) },
                status = status,
            )

        val t1Done = tool("t1", "Read ChatScreen.kt", ToolCallStatus.DONE, 90L)
        val t2Run = tool("t2", "Read WorkingIndicators.kt", ToolCallStatus.RUNNING)
        val t3Run = tool("t3", "Read Controls.kt", ToolCallStatus.RUNNING)
        val t4Run = tool("t4", "Read Models.kt", ToolCallStatus.RUNNING)

        var current by mutableStateOf(msg(listOf(t1Done, t2Run)))

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = testTab.copy(status = TabStatus.WORKING),
                    messages = listOf(current),
                    isLoading = false,
                    isConnected = true,
                )
            }
        }

        val initialHeight =
            composeRule.onNodeWithTag("tool_run_group").getUnclippedBoundsInRoot().height
        composeRule.onNodeWithText("2 tool calls · 1 done · 1 running").assertIsDisplayed()
        assertTrue(
            composeRule
                .onAllNodesWithText("Read WorkingIndicators.kt")
                .fetchSemanticsNodes()
                .isEmpty(),
        )

        // Starting two more calls in parallel keeps the collapsed card at the exact same height.
        current = msg(listOf(t1Done, t2Run, t3Run, t4Run))
        composeRule.waitForIdle()
        composeRule.onNodeWithText("4 tool calls · 1 done · 3 running").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("Read Models.kt").fetchSemanticsNodes().isEmpty())
        assertEquals(
            initialHeight,
            composeRule.onNodeWithTag("tool_run_group").getUnclippedBoundsInRoot().height,
        )

        // Completing all calls keeps the collapsed card height identical.
        current =
            msg(
                listOf(
                    t1Done,
                    t2Run.copy(status = ToolCallStatus.DONE, durationMs = 50L),
                    t3Run.copy(status = ToolCallStatus.DONE, durationMs = 60L),
                    ToolCallItem(
                        id = "t4",
                        name = "update_steps",
                        inputSummary = "",
                        status = ToolCallStatus.DONE,
                        durationMs = 40L,
                    ),
                ),
                status = MessageStatus.COMPLETE,
            )
        composeRule.waitForIdle()
        composeRule.onNodeWithText("4 tool calls · 4 done").assertIsDisplayed()
        assertEquals(
            initialHeight,
            composeRule.onNodeWithTag("tool_run_group").getUnclippedBoundsInRoot().height,
        )

        // Expanding reveals every call in the run.
        composeRule.onNodeWithTag("tool_run_header").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Read ChatScreen.kt").assertIsDisplayed()
        composeRule.onNodeWithText("Read WorkingIndicators.kt").assertIsDisplayed()
        composeRule.onNodeWithText("Read Controls.kt").assertIsDisplayed()
        composeRule.onNodeWithText("update_steps").assertIsDisplayed()
    }

    @Test
    fun toolCallGroupUpdatesAndExpandsCleanlyWhenAnimationsAreDisabled() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previousScale =
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            )
        Settings.Global.putFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            0f,
        )
        try {
            val t1 =
                ToolCallItem(
                    "t1",
                    "Bash",
                    "git status",
                    output = "clean",
                    status = ToolCallStatus.DONE,
                    durationMs = 80L,
                )
            val t2 =
                ToolCallItem(
                    "t2",
                    "Bash",
                    "git diff",
                    output = "no diff",
                    status = ToolCallStatus.RUNNING,
                )
            val t3 =
                ToolCallItem(
                    "t3",
                    "Bash",
                    "gradle test",
                    output = "all passed",
                    status = ToolCallStatus.RUNNING,
                )

            fun msg(calls: List<ToolCallItem>, status: MessageStatus = MessageStatus.STREAMING) =
                ChatMessage(
                    id = "msg_no_anim",
                    tabId = "tab_1",
                    role = MessageRole.ASSISTANT,
                    toolCalls = calls,
                    segments =
                        calls.map { MessageSegment(MessageSegmentType.TOOL, toolCallId = it.id) },
                    status = status,
                )

            var current by mutableStateOf(msg(listOf(t1)))

            composeRule.setContent {
                AgentsTermTheme {
                    ChatWorkspace(
                        tab = testTab.copy(status = TabStatus.WORKING),
                        messages = listOf(current),
                        isLoading = false,
                        isConnected = true,
                    )
                }
            }

            composeRule.onNodeWithText("git status").assertIsDisplayed()

            current = msg(listOf(t1, t2, t3))
            composeRule.waitForIdle()
            val runningHeight =
                composeRule.onNodeWithTag("tool_run_group").getUnclippedBoundsInRoot().height
            composeRule.onNodeWithText("3 tool calls · 1 done · 2 running").assertIsDisplayed()
            assertTrue(
                composeRule.onAllNodesWithText("gradle test").fetchSemanticsNodes().isEmpty(),
            )

            current =
                msg(
                    listOf(
                        t1,
                        t2.copy(status = ToolCallStatus.DONE, durationMs = 50L),
                        t3.copy(status = ToolCallStatus.DONE, durationMs = 70L),
                    ),
                    status = MessageStatus.COMPLETE,
                )
            composeRule.waitForIdle()
            assertEquals(
                runningHeight,
                composeRule.onNodeWithTag("tool_run_group").getUnclippedBoundsInRoot().height,
            )

            composeRule.onNodeWithTag("tool_run_header").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("git status").assertIsDisplayed()
            composeRule.onNodeWithText("git diff").assertIsDisplayed()
            composeRule.onNodeWithText("gradle test").assertIsDisplayed()

            composeRule.onNodeWithTag("tool_call_card_t1").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("clean").assertIsDisplayed()
        } finally {
            Settings.Global.putFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                previousScale,
            )
        }
    }

    @Test
    fun singleToolCallRendersDirectlyWithoutGroupWrapperAndExpandsOutputOnTap() {
        val onlyTool =
            ToolCallItem(
                id = "t_only",
                name = "Bash",
                inputSummary = "cd ~/projects/app && git status",
                output = "On branch main\nnothing to commit",
                status = ToolCallStatus.DONE,
                durationMs = 120L,
            )
        val message =
            ChatMessage(
                id = "msg_single",
                tabId = "tab_1",
                role = MessageRole.ASSISTANT,
                text = "Repository is clean.",
                toolCalls = listOf(onlyTool),
                segments =
                    listOf(
                        MessageSegment(MessageSegmentType.TOOL, toolCallId = "t_only"),
                        MessageSegment(MessageSegmentType.TEXT, text = "Repository is clean."),
                    ),
                status = MessageStatus.COMPLETE,
            )

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = testTab,
                    messages = listOf(message),
                    isLoading = false,
                    isConnected = true,
                )
            }
        }

        // Single tool call shows directly with stripped cd prefix and expands on tap
        composeRule.onNodeWithText("Bash").assertIsDisplayed()
        composeRule.onNodeWithText("git status").assertIsDisplayed()
        composeRule.onNodeWithText("Bash").performClick()
        composeRule.onNodeWithText("On branch main\nnothing to commit").assertIsDisplayed()
    }

    @Test
    fun fullAccessDeniedActionsShowAgentSettingsNoticeWithoutRetryButton() {
        val message =
            ChatMessage(
                id = "msg_full_access_denied",
                tabId = "tab_1",
                role = MessageRole.ASSISTANT,
                text = "Toolchain install didn't happen because curl was denied.",
                deniedActions =
                    listOf(
                        DeniedAction(
                            "Bash",
                            "Bash",
                            "Check sudo and install Rust toolchain via rustup",
                        ),
                        DeniedAction(
                            "Bash",
                            "Bash",
                            "Download the official rustup installer binary",
                        ),
                    ),
                // Null permissionMode verifies fallback to tab.permissionMode for older daemon
                // messages.
                permissionMode = null,
                status = MessageStatus.COMPLETE,
            )

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab =
                        testTab.copy(
                            agent = AgentKind.Claude,
                            permissionMode = PermissionMode.FULL_ACCESS,
                            status = TabStatus.IDLE,
                        ),
                    messages = listOf(message),
                    isLoading = false,
                    isConnected = true,
                )
            }
        }

        composeRule.onNodeWithText("Denied by Agent Settings").assertIsDisplayed()
        composeRule.onNodeWithText("~/.claude/settings.json", substring = true).assertIsDisplayed()
        composeRule
            .onNodeWithText(
                "Bash (Check sudo and install Rust toolchain via rustup)",
                substring = true,
            )
            .assertIsDisplayed()
        composeRule
            .onNodeWithText(
                "Bash (Download the official rustup installer binary)",
                substring = true,
            )
            .assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithText("Permission Required").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            composeRule
                .onAllNodesWithTag("allow_full_access_button")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
    }

    @Test
    fun signedOutAgentShowsSignInCardInsteadOfTheRawError() {
        var signIns = 0
        var retries = 0
        val user =
            ChatMessage(
                id = "msg_u1",
                tabId = "tab_1",
                role = MessageRole.USER,
                text = "hi",
                status = MessageStatus.COMPLETE,
            )
        val failed =
            ChatMessage(
                id = "msg_a1",
                tabId = "tab_1",
                role = MessageRole.ASSISTANT,
                status = MessageStatus.ERROR,
                error = "Antigravity is not signed in on this VM.",
                signInCommand = "agy",
            )

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = testTab.copy(agent = AgentKind.Agy, status = TabStatus.BLOCKED),
                    messages = listOf(user, failed),
                    isLoading = false,
                    isConnected = true,
                    agentLabel = "Antigravity",
                    actions =
                        ChatWorkspaceActions(
                            onSignIn = { signIns++ },
                            onRetryLastPrompt = { retries++ },
                        ),
                )
            }
        }

        composeRule.onNodeWithText("Sign in to Antigravity").assertIsDisplayed()
        composeRule.onNodeWithText("agy").assertIsDisplayed()
        assertTrue(
            composeRule
                .onAllNodesWithText("Antigravity is not signed in on this VM.")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        composeRule.onNodeWithTag("sign_in_button").performClick()
        composeRule.onNodeWithTag("sign_in_retry_button").performClick()
        assertEquals(1, signIns)
        assertEquals(1, retries)
    }

    @Test
    fun restrictedModeDeniedActionsShowRetryOnlyOnLatestNonWorkingMessage() {
        var retried = 0
        val firstUser =
            ChatMessage(
                id = "msg_u1",
                tabId = "tab_1",
                role = MessageRole.USER,
                text = "Run tests",
                status = MessageStatus.COMPLETE,
            )
        val blockedAssistant =
            ChatMessage(
                id = "msg_a1",
                tabId = "tab_1",
                role = MessageRole.ASSISTANT,
                text = "Need permission.",
                deniedActions = listOf(DeniedAction("Bash", "Bash", "gradle test")),
                permissionMode = PermissionMode.DEFAULT,
                status = MessageStatus.COMPLETE,
            )
        var currentMessages by mutableStateOf(listOf(firstUser, blockedAssistant))

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab =
                        testTab.copy(
                            permissionMode = PermissionMode.DEFAULT,
                            status = TabStatus.BLOCKED,
                        ),
                    messages = currentMessages,
                    isLoading = false,
                    isConnected = true,
                    actions =
                        ChatWorkspaceActions(
                            onRetryFullAccess = { retried++ },
                        ),
                )
            }
        }

        composeRule.onNodeWithText("Permission Required").assertIsDisplayed()
        composeRule.onNodeWithText("Bash (gradle test)", substring = true).assertIsDisplayed()
        composeRule.onNodeWithTag("allow_full_access_button").assertIsDisplayed().performClick()
        assertEquals(1, retried)

        // Once a follow-up turn arrives (e.g. a full-access override that still hits a deny rule),
        // the older message drops its stale retry button and the full-access message shows the
        // policy notice.
        currentMessages =
            listOf(
                firstUser,
                blockedAssistant,
                ChatMessage(
                    id = "msg_u2",
                    tabId = "tab_1",
                    role = MessageRole.USER,
                    text = "Run tests",
                    status = MessageStatus.COMPLETE,
                ),
                ChatMessage(
                    id = "msg_a2",
                    tabId = "tab_1",
                    role = MessageRole.ASSISTANT,
                    text = "Still denied by deny rule.",
                    deniedActions =
                        listOf(DeniedAction("Bash", "Bash", "curl https://example.com")),
                    permissionMode = PermissionMode.FULL_ACCESS,
                    status = MessageStatus.COMPLETE,
                ),
            )
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Denied by Agent Settings").assertIsDisplayed()
        assertTrue(
            composeRule
                .onAllNodesWithTag("allow_full_access_button")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
    }

    @Test
    fun expandedToolCallInputAndOutputSupportCopyWrapAndOverflowCue() {
        val longSegment = (1..60).joinToString("_") { "segment$it" }
        val longInput =
            """{"command":"cd /home/ned/projects/agents-term && ./scripts/static-checks.sh --verbose --args=$longSegment"}"""
        val longOutput = "MAX_WS_MESSAGE_BYTES_EXCEEDED_DIAGNOSTIC_LINE: $longSegment/tail_marker"
        val tool =
            ToolCallItem(
                id = "t_details",
                name = "Bash",
                inputSummary = "static-checks.sh",
                inputJson = longInput,
                output = longOutput,
                status = ToolCallStatus.DONE,
                durationMs = 240L,
            )
        val message =
            ChatMessage(
                id = "msg_details",
                tabId = "tab_1",
                role = MessageRole.ASSISTANT,
                toolCalls = listOf(tool),
                segments =
                    listOf(MessageSegment(MessageSegmentType.TOOL, toolCallId = "t_details")),
                status = MessageStatus.COMPLETE,
            )

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = testTab,
                    messages = listOf(message),
                    isLoading = false,
                    isConnected = true,
                )
            }
        }

        // Expand the single tool call to reveal its Input and Output code containers.
        composeRule.onNodeWithTag("tool_call_card_t_details").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("tool_detail_input_t_details").assertIsDisplayed()
        composeRule.onNodeWithTag("tool_detail_output_t_details").assertIsDisplayed()
        // Long unwrapped lines overflow horizontally (triggering horizontal fading edges).
        val inputScrollRange =
            composeRule
                .onNodeWithTag("tool_detail_text_input_t_details")
                .fetchSemanticsNode()
                .config[SemanticsProperties.HorizontalScrollAxisRange]
        val outputScrollRange =
            composeRule
                .onNodeWithTag("tool_detail_text_output_t_details")
                .fetchSemanticsNode()
                .config[SemanticsProperties.HorizontalScrollAxisRange]
        assertTrue(
            "Expected unwrapped input to overflow horizontally",
            inputScrollRange.maxValue() > 0f,
        )
        assertTrue(
            "Expected unwrapped output to overflow horizontally",
            outputScrollRange.maxValue() > 0f,
        )

        // Toggling Wrap on Output removes horizontal overflow and wraps text in place.
        composeRule.onNodeWithTag("tool_detail_wrap_output_t_details").performClick()
        composeRule.waitForIdle()
        assertNull(
            composeRule
                .onNodeWithTag("tool_detail_text_output_t_details")
                .fetchSemanticsNode()
                .config
                .getOrNull(SemanticsProperties.HorizontalScrollAxisRange),
        )
        composeRule.onNodeWithTag("tool_detail_text_output_t_details").assertIsDisplayed()

        // Copying Input updates the clipboard and displays Copied feedback.
        val clipboard =
            ApplicationProvider.getApplicationContext<Context>()
                .getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        composeRule.onNodeWithTag("tool_detail_copy_input_t_details").performClick()
        composeRule.waitForIdle()
        assertEquals(longInput, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        composeRule.onNodeWithText("Copied").assertIsDisplayed()

        // Copying Output updates the clipboard with the full output text.
        composeRule.onNodeWithTag("tool_detail_copy_output_t_details").performClick()
        composeRule.waitForIdle()
        assertEquals(longOutput, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
    }

    @Test
    fun stoppedToolCallsRenderNeutralStoppedStatusInsteadOfRedError() {
        val groupTools =
            listOf(
                ToolCallItem(
                    id = "t_done",
                    name = "Bash",
                    inputSummary = "git status",
                    output = "clean",
                    status = ToolCallStatus.DONE,
                    durationMs = 80L,
                ),
                ToolCallItem(
                    id = "t_stopped",
                    name = "Bash",
                    inputSummary = "sleep 60",
                    output = "exit code 130",
                    status = ToolCallStatus.STOPPED,
                    durationMs = 400L,
                ),
            )
        val legacyStoppedTool =
            ToolCallItem(
                id = "t_legacy_stopped",
                name = "Bash",
                inputSummary = "cargo test",
                output = "Request interrupted by user for tool use",
                status = ToolCallStatus.ERROR,
                durationMs = 120L,
            )
        val realErrorTool =
            ToolCallItem(
                id = "t_real_error",
                name = "Bash",
                inputSummary = "false",
                output = "Exit code 1: syntax error",
                status = ToolCallStatus.ERROR,
                durationMs = 50L,
            )
        val messages =
            listOf(
                ChatMessage(
                    id = "msg_stopped_group",
                    tabId = "tab_1",
                    role = MessageRole.ASSISTANT,
                    toolCalls = groupTools,
                    segments =
                        groupTools.map {
                            MessageSegment(MessageSegmentType.TOOL, toolCallId = it.id)
                        },
                    status = MessageStatus.INTERRUPTED,
                ),
                ChatMessage(
                    id = "msg_legacy_stopped",
                    tabId = "tab_1",
                    role = MessageRole.ASSISTANT,
                    toolCalls = listOf(legacyStoppedTool),
                    segments =
                        listOf(
                            MessageSegment(
                                MessageSegmentType.TOOL,
                                toolCallId = "t_legacy_stopped",
                            ),
                        ),
                    status = MessageStatus.INTERRUPTED,
                ),
                ChatMessage(
                    id = "msg_real_error",
                    tabId = "tab_1",
                    role = MessageRole.ASSISTANT,
                    toolCalls = listOf(realErrorTool),
                    segments =
                        listOf(
                            MessageSegment(MessageSegmentType.TOOL, toolCallId = "t_real_error"),
                        ),
                    status = MessageStatus.COMPLETE,
                ),
            )

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = testTab,
                    messages = messages,
                    isLoading = false,
                    isConnected = true,
                )
            }
        }

        // Grouped stopped run shows "stopped" summary and neutral stop icon (not error icon).
        composeRule.onNodeWithText("2 tool calls · 1 done · 1 stopped").assertIsDisplayed()
        composeRule
            .onNodeWithTag("tool_run_status_stopped", useUnmergedTree = true)
            .assertIsDisplayed()
        composeRule
            .onNodeWithTag("tool_run_status_error", useUnmergedTree = true)
            .assertDoesNotExist()

        // Expand group and verify row shows stopped status, not error status.
        composeRule.onNodeWithTag("tool_run_header").performClick()
        composeRule.waitForIdle()
        composeRule
            .onNodeWithTag("tool_status_stopped_t_stopped", useUnmergedTree = true)
            .assertIsDisplayed()
        composeRule
            .onNodeWithTag("tool_status_error_t_stopped", useUnmergedTree = true)
            .assertDoesNotExist()

        // Legacy ERROR with user-interrupted message also renders as stopped, not red error.
        composeRule
            .onNodeWithTag("tool_status_stopped_t_legacy_stopped", useUnmergedTree = true)
            .assertIsDisplayed()
        composeRule
            .onNodeWithTag("tool_status_error_t_legacy_stopped", useUnmergedTree = true)
            .assertDoesNotExist()

        // Real tool failure still renders with the error icon.
        composeRule
            .onNodeWithTag("tool_status_error_t_real_error", useUnmergedTree = true)
            .assertIsDisplayed()
        composeRule
            .onNodeWithTag("tool_status_stopped_t_real_error", useUnmergedTree = true)
            .assertDoesNotExist()
    }
}
