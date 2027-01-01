package com.appevol.agentsterm

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.CreateTabRequest
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.sync.AgentsTermApiClient
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AgentChatAndTabsE2ETest {

    @get:Rule(order = 0)
    val windowFocusDiagnostics = AgentsTermE2EHarness.windowFocusDiagnosticsRule()

    @get:Rule(order = 1) val composeRule = createEmptyComposeRule()

    private lateinit var harness: AgentsTermE2EHarness

    @Before
    fun setUp() {
        harness = AgentsTermE2EHarness(composeRule)
        harness.setUp()
    }

    @After
    fun tearDown() {
        harness.tearDown()
    }

    @Test
    fun createTabBrowseDirectoryAndStreamAgentChatEndToEnd() {
        val activeDaemon = harness.startDaemon()
        harness.launchMainActivity()
        harness.connectDirectlyThroughUi(activeDaemon)

        harness.waitForText("Connected to ci-test-vm")

        // Open New Tab sheet from empty workspace
        harness.waitForTag("empty_new_tab_button")
        composeRule
            .onNodeWithTag("empty_new_tab_button")
            .performSemanticsAction(SemanticsActions.OnClick)
        harness.waitForText("New Persistent Agent Tab")

        // Wait for VM directory listing (/home/ci -> projects) and browse into projects
        harness.waitForText("projects")
        composeRule
            .onNodeWithText("projects")
            .performScrollTo()
            .performSemanticsAction(SemanticsActions.OnClick)
        harness.waitForText("agents-term")

        // Pick Claude agent, enter a custom tab title, and create the tab
        harness
            .scrollNewTabTo("agent_selector", "agent_option_claude")
            .performSemanticsAction(SemanticsActions.OnClick)
        harness.enterNewTabName("E2E Claude Tab")
        harness.submitNewTab("E2E Claude Tab")
        val createdTab = activeDaemon.snapshotTabs().single { it.title == "E2E Claude Tab" }
        assertEquals(AgentKind.Claude, createdTab.agent)
        assertEquals("/home/ci/projects", createdTab.cwd)
        harness.waitForTag("composer_input")

        // On an agent tab the composer `+` menu offers Camera, Photos, Files and Skills, and the
        // HTML Artifacts skill can be picked.
        harness.waitForTag("composer_plus_button")
        composeRule.onNodeWithTag("composer_plus_button").performClick()
        harness.waitForTag("composer_menu_skills")
        harness.waitForTag("attach_camera")
        harness.waitForTag("attach_photos")
        harness.waitForTag("attach_files")
        composeRule.onNodeWithTag("composer_menu_skills").performClick()
        harness.waitForTag("skills_picker_sheet")
        composeRule
            .onNodeWithTag("skill_option_html-artifacts")
            .assertIsDisplayed()
            .assertIsEnabled()
        harness.pressBack()
        harness.waitForTagGone("skills_picker_sheet")

        // Send a prompt and verify streamed reasoning, tool call, markdown text, and usage stats
        harness.sendComposerMessage("Summarize the repo", dismissKeyboardAfter = true)

        harness.waitForText("Summarize the repo")
        harness.waitForText("Repository is clean on main branch.")

        // Wait for MessageUpdated (which carries usage) instead of asserting right after the text
        // delta arrives, and ensure the footer is scrolled into view.
        harness.waitForText("120 in · 45 out", substring = true)
        composeRule
            .onNodeWithTag("chat_message_list")
            .performScrollToNode(hasText("120 in · 45 out", substring = true))
        composeRule.onNodeWithText("120 in · 45 out", substring = true).assertIsDisplayed()

        // Expand Reasoning accordion and check reasoning content
        composeRule.onNodeWithText("Reasoning").performSemanticsAction(SemanticsActions.OnClick)
        harness.waitForText("Inspecting repository context for: Summarize the repo")
        composeRule.onNodeWithText("Reasoning").performSemanticsAction(SemanticsActions.OnClick)

        // Expand Tool Call card and check command output
        composeRule.onNodeWithText("Bash").performSemanticsAction(SemanticsActions.OnClick)
        harness.waitForText("On branch main", substring = true)
    }

    @Test
    fun interruptWorkingAgentAndRetryBlockedPermissionWithFullAccess() {
        val seedTab =
            TabRecord(
                id = "tab_seed",
                title = "Antigravity · app",
                agent = AgentKind.Agy,
                cwd = "/home/ci/projects",
                permissionMode = PermissionMode.DEFAULT,
                status = TabStatus.IDLE,
            )
        val activeDaemon = harness.startDaemon(initialTabs = listOf(seedTab))
        harness.launchWithPairingUri(activeDaemon)

        // Confirming the deep link connects into the workspace with the seed tab active
        harness.waitForText("Antigravity · app")
        harness.waitForTag("composer_input")

        // 1) Trigger a long-running working turn; tapping send while empty shows hint and does NOT
        // interrupt
        harness.sendComposerMessage("hold_working long job")

        harness.waitForText("Processing prompt...")
        harness.waitForTag("streaming_working_badge")
        composeRule.onNodeWithTag("send_button").performSemanticsAction(SemanticsActions.OnClick)
        harness.waitForTag("hold_to_interrupt_hint")
        assertTrue(
            "Accidental tap must not interrupt active turn",
            activeDaemon.interruptedTabIds.isEmpty(),
        )

        // 2) Typing while working queues messages by default; queued items can be inspected and
        // removed. Wait for each item to be acknowledged by the daemon (showing its remove button)
        // because optimistic pending rows count toward "Queued (N)" before exposing remove.
        harness.sendComposerMessage("First queued follow-up")
        harness.waitForTag("queued_messages_tray")
        harness.waitForText("Queued (1)")
        harness.waitForText("First queued follow-up")
        harness.waitForCondition("first queued item confirmed with remove button") {
            composeRule
                .onAllNodes(hasContentDescription("Remove queued message"))
                .fetchSemanticsNodes()
                .size == 1
        }
        assertTrue(
            "Queueing must not interrupt active turn",
            activeDaemon.interruptedTabIds.isEmpty(),
        )

        harness.sendComposerMessage("Drop this queued item")
        harness.waitForText("Queued (2)")
        harness.waitForText("Drop this queued item")
        harness.waitForCondition("second queued item confirmed with remove button") {
            composeRule
                .onAllNodes(hasContentDescription("Remove queued message"))
                .fetchSemanticsNodes()
                .size == 2
        }

        // Remove the second queued item via its semantics click action
        composeRule.onAllNodesWithTag("remove_queued_q_104").let { nodes ->
            if (nodes.fetchSemanticsNodes().isNotEmpty()) {
                nodes[0].performSemanticsAction(SemanticsActions.OnClick)
            } else {
                // Fallback by content description if counter shifts
                composeRule
                    .onAllNodes(hasContentDescription("Remove queued message"))[1]
                    .performSemanticsAction(SemanticsActions.OnClick)
            }
        }
        harness.waitForText("Queued (1)")

        // 3) Press & hold send button with a draft to force interrupt AND process all queued
        // messages + draft
        composeRule.onNodeWithTag("composer_input").performTextInput("Final urgent follow-up")
        composeRule.waitForIdle()
        composeRule
            .onNodeWithTag("send_button")
            .performSemanticsAction(SemanticsActions.OnLongClick)

        harness.waitForText("Repository is clean on main branch.")
        harness.waitForText("First queued follow-up\n\nFinal urgent follow-up")
        harness.closeSoftKeyboard()
        composeRule
            .onNodeWithTag("chat_message_list")
            .performScrollToNode(hasText("Interrupted by user"))
        harness.waitForText("Interrupted by user")
        assertTrue(activeDaemon.interruptedTabIds.contains("tab_seed"))
        assertTrue(
            composeRule.onAllNodesWithTag("queued_messages_tray").fetchSemanticsNodes().isEmpty(),
        )

        // 4) Trigger another working turn and press & hold empty send button to stop cleanly
        harness.sendComposerMessage("hold_working stop only")
        harness.waitForText("Processing prompt...")
        composeRule
            .onNodeWithTag("send_button")
            .performSemanticsAction(SemanticsActions.OnLongClick)
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule.onAllNodesWithText("Processing prompt...").fetchSemanticsNodes().isEmpty()
        }

        // 5) Trigger a permission-blocked turn and retry with Full Access
        harness.sendComposerMessage("needs_permission run tests", dismissKeyboardAfter = true)

        harness.waitForTag("allow_full_access_button")
        composeRule.onNodeWithText("Permission Required").assertIsDisplayed()
        composeRule
            .onNodeWithTag("allow_full_access_button")
            .performSemanticsAction(SemanticsActions.OnClick)

        harness.waitForText("Full access granted. Command completed successfully.")
        assertTrue(activeDaemon.receivedOverrideModes.contains(PermissionMode.FULL_ACCESS))
    }

    @Test
    fun newTabControlsTrackTheLastSlotAcrossClients() {
        val tabs =
            (1..9).map {
                TabRecord(
                    id = "tab_$it",
                    title = "Tab $it",
                    agent = AgentKind.Shell,
                    cwd = "/home/ci",
                )
            }
        val activeDaemon = harness.startDaemon(initialTabs = tabs)
        val uri = activeDaemon.pairingUri()
        harness.launchWithPairingUri(activeDaemon)
        harness.waitForText("Tab 1")
        composeRule.onNodeWithTag("quick_tab_new_button").performClick()
        harness.waitForTag("create_tab_button")

        val otherClient = AgentsTermApiClient()
        val config = requireNotNull(ConnectionConfig.parsePairingUri(uri))
        val tenth = runBlocking {
            otherClient.createTab(config, CreateTabRequest(agent = AgentKind.Claude))
        }
        val limitLabel = "10-tab limit reached"
        composeRule.waitUntil(10_000L) {
            composeRule
                .onAllNodes(hasTestTag("create_tab_button") and hasText(limitLabel))
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        composeRule.onNodeWithTag("create_tab_button").assertIsDisplayed().assertIsNotEnabled()
        harness.pressBack()
        composeRule.onNodeWithTag("quick_tab_new_button").assertIsNotEnabled()
        composeRule.onNodeWithTag("open_drawer_button").performClick()
        harness.waitForText("PERSISTENT TABS (10)")
        composeRule
            .onNodeWithTag("drawer_new_tab_button")
            .assertIsNotEnabled()
            .assertTextContains(limitLabel)

        runBlocking { otherClient.deleteTab(config, tenth.id) }
        harness.waitForText("PERSISTENT TABS (9)")
        composeRule.onNodeWithTag("drawer_new_tab_button").assertIsEnabled().performClick()
        composeRule
            .onNodeWithTag("create_tab_button")
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()
        harness.waitForTagGone("create_tab_button")
        harness.waitForTag("quick_tab_tab_11")
        composeRule.onNodeWithTag("quick_tab_new_button").assertIsNotEnabled()
    }

    @Test
    fun manageMultipleTabsDrawerRenameCloseAndSettingsRoundTrip() {
        val tab1 =
            TabRecord(
                id = "tab_1",
                title = "Primary Agent",
                agent = AgentKind.Agy,
                cwd = "/home/ci/projects",
                status = TabStatus.IDLE,
                taskSummary = "Inspect CI build logs",
            )
        val msg1 =
            ChatMessage(
                id = "m_1",
                tabId = "tab_1",
                role = MessageRole.ASSISTANT,
                text = "Hello from Primary Agent",
                status = MessageStatus.COMPLETE,
            )
        val activeDaemon =
            harness.startDaemon(
                initialTabs = listOf(tab1),
                initialMessages = mapOf("tab_1" to listOf(msg1)),
            )
        harness.launchWithPairingUri(activeDaemon)

        harness.waitForText("Hello from Primary Agent")

        // Create a second tab (Shell) via the bottom tab strip + button
        composeRule.onNodeWithTag("quick_tab_new_button").performClick()
        harness.waitForText("New Persistent Agent Tab")
        composeRule.onNodeWithTag("agent_option_shell").performScrollTo().performClick()
        harness.enterNewTabName("Build Shell")
        harness.submitNewTab("Build Shell")

        // Quick tab strip appears with 2 tabs; switch back to tab_1 and verify its summary &
        // transcript load
        harness.waitForTag("quick_tab_tab_1")
        composeRule.onNodeWithTag("quick_tab_tab_1").performClick()
        harness.waitForTag("tab_task_summary_card")
        harness.waitForText("Inspect CI build logs")
        composeRule.onNodeWithTag("dismiss_task_summary_button").performClick()
        harness.waitForText("Hello from Primary Agent")
        assertTrue(activeDaemon.markedReadTabIds.contains("tab_1"))

        // Open navigation drawer and switch back to the second tab (tab_2)
        composeRule.onNodeWithTag("open_drawer_button").performClick()
        harness.waitForText("PERSISTENT TABS (2)")
        composeRule.onNodeWithTag("drawer_tab_tab_2").performClick()
        harness.waitForText("Build Shell")

        // Rename active tab via long-press tab options sheet
        harness.closeSoftKeyboard()
        harness.waitForTag("quick_tab_tab_2")
        composeRule
            .onNodeWithTag("quick_tab_tab_2")
            .performSemanticsAction(SemanticsActions.OnLongClick)
        harness.waitForTag("tab_option_rename")
        composeRule.onNodeWithTag("tab_option_rename").performClick()
        harness.waitForText("Rename Tab")
        composeRule
            .onNode(hasSetTextAction() and hasText("Build Shell"))
            .performTextReplacement("Renamed Shell")
        composeRule.onNodeWithText("Save").performClick()
        harness.waitForTextGone("Rename Tab")
        harness.waitForText("Renamed Shell")

        // Open VM Connection Settings and navigate back to workspace
        composeRule.onNodeWithTag("overflow_menu_button").performClick()
        composeRule.onNodeWithText("VM Connection Settings").performClick()
        harness.waitForTag("connect_back_button")
        composeRule.onNodeWithTag("connect_back_button").performClick()
        harness.waitForText("Renamed Shell")

        // Close the active tab via long-press tab options sheet and confirm fallback to Primary
        // Agent
        harness.closeSoftKeyboard()
        harness.waitForTag("quick_tab_tab_2")
        composeRule
            .onNodeWithTag("quick_tab_tab_2")
            .performSemanticsAction(SemanticsActions.OnLongClick)
        harness.waitForTag("tab_option_close")
        composeRule.onNodeWithTag("tab_option_close").performClick()
        harness.waitForText("Hello from Primary Agent")
    }

    @Test
    fun emptyAgentCompletionShowsFallbackNoticeAndAllowsSubsequentTurn() {
        val seedTab =
            TabRecord(
                id = "tab_agy_empty",
                title = "agents-term",
                agent = AgentKind.Agy,
                cwd = "/home/ci/projects/agents-term",
                permissionMode = PermissionMode.FULL_ACCESS,
                status = TabStatus.IDLE,
            )
        val activeDaemon = harness.startDaemon(initialTabs = listOf(seedTab))
        harness.launchWithPairingUri(activeDaemon)
        harness.waitForTag("composer_input")

        // 1) Reproduce empty completion from debug dump 3445b6c8: should show clear fallback text
        harness.sendComposerMessage("simulate_empty_response")

        harness.waitForText("No response text was returned by the agent.")

        // 2) Subsequent normal prompt on the same agy tab still streams and completes cleanly
        harness.sendComposerMessage("Can you say something?")

        harness.waitForText("Can you say something?")
        harness.waitForText("Repository is clean on main branch.")
    }

    @Test
    fun modelPickerAndSlashModelCommandSwitchAgentModelEndToEnd() {
        val activeDaemon = harness.startDaemon()
        harness.launchWithPairingUri(activeDaemon)
        harness.waitForText("Connected to ci-test-vm")

        // 1) Create a Claude tab with a specific initial model picked in NewTabSheet
        harness.waitForTag("empty_new_tab_button")
        composeRule
            .onNodeWithTag("empty_new_tab_button")
            .performSemanticsAction(SemanticsActions.OnClick)
        harness.waitForText("New Persistent Agent Tab")
        harness
            .scrollNewTabTo("agent_selector", "agent_option_claude")
            .performSemanticsAction(SemanticsActions.OnClick)
        harness
            .scrollNewTabTo("model_selector", "new_tab_model_claude-sonnet-5-5")
            .performSemanticsAction(SemanticsActions.OnClick)
        harness.enterNewTabName("Claude Model Tab")
        harness.submitNewTab("Claude Model Tab")
        harness.waitForTag("model_picker_chip")
        composeRule.onNodeWithTag("model_picker_chip").assertTextContains("Sonnet 5.5")
        assertEquals("claude-sonnet-5-5", activeDaemon.tabModel("tab_1"))

        // 2) Tap the per-tab model picker chip and switch to Opus 5.5
        composeRule
            .onNodeWithTag("model_picker_chip")
            .performSemanticsAction(SemanticsActions.OnClick)
        harness.waitForTag("model_option_claude-opus-5-5")
        composeRule
            .onNodeWithTag("model_option_claude-opus-5-5")
            .performScrollTo()
            .performSemanticsAction(SemanticsActions.OnClick)

        composeRule.waitUntil(timeoutMillis = 10_000L) {
            activeDaemon.tabModel("tab_1") == "claude-opus-5-5" &&
                composeRule
                    .onAllNodes(
                        hasTestTag("model_picker_chip") and hasText("Opus 5.5", substring = true),
                    )
                    .fetchSemanticsNodes()
                    .isNotEmpty()
        }
        composeRule.onNodeWithTag("model_picker_chip").assertTextContains("Opus 5.5")

        // 3) Use /model default slash command in composer to reset to CLI default
        harness.sendComposerMessage("/model default")
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            activeDaemon.tabModel("tab_1") == null &&
                composeRule
                    .onAllNodes(
                        hasTestTag("model_picker_chip") and
                            hasText("Default model", substring = true),
                    )
                    .fetchSemanticsNodes()
                    .isNotEmpty()
        }
        composeRule.onNodeWithTag("model_picker_chip").assertTextContains("Default model")

        // 4) Use /model (bare command) to open the ModelPickerSheet and apply a custom model ID
        harness.sendComposerMessage("/model", dismissKeyboardAfter = true)
        harness.waitForTag("custom_model_input")
        val customModelId = "claude-custom-exp"
        repeat(3) { attempt ->
            composeRule
                .onNodeWithTag("custom_model_input")
                .performScrollTo()
                .performTextReplacement(customModelId)
            harness.closeSoftKeyboard()
            val retained =
                composeRule
                    .onNodeWithTag("custom_model_input")
                    .performScrollTo()
                    .fetchSemanticsNode()
                    .config
                    .getOrNull(SemanticsProperties.EditableText)
                    ?.text
            if (retained == customModelId) return@repeat
            if (attempt == 2) {
                assertEquals(
                    "custom_model_input did not retain '$customModelId' after IME dismissal",
                    customModelId,
                    retained,
                )
            }
        }
        composeRule
            .onNodeWithTag("custom_model_apply_button")
            .performScrollTo()
            .assertIsEnabled()
            .performSemanticsAction(SemanticsActions.OnClick)

        composeRule.waitUntil(timeoutMillis = 10_000L) {
            activeDaemon.tabModel("tab_1") == customModelId &&
                composeRule
                    .onAllNodes(
                        hasTestTag("model_picker_chip") and
                            hasText(customModelId, substring = true),
                    )
                    .fetchSemanticsNodes()
                    .isNotEmpty()
        }
        composeRule.onNodeWithTag("model_picker_chip").assertTextContains(customModelId)

        // 5) Shell tabs should NOT display the model picker chip
        harness.closeSoftKeyboard()
        harness.waitForTag("quick_tab_new_button")
        composeRule
            .onNodeWithTag("quick_tab_new_button")
            .performSemanticsAction(SemanticsActions.OnClick)
        harness.waitForText("New Persistent Agent Tab")
        harness
            .scrollNewTabTo("agent_selector", "agent_option_shell")
            .performSemanticsAction(SemanticsActions.OnClick)
        harness.enterNewTabName("Plain Shell")
        harness.submitNewTab("Plain Shell")
        harness.waitForTag("pty_terminal_canvas")
        assertTrue(
            "Shell tab should not show model picker chip",
            composeRule.onAllNodesWithTag("model_picker_chip").fetchSemanticsNodes().isEmpty(),
        )
    }

    @Test
    fun newTabDefaultsToLastFolderLocationAndFallsBackToHomeWhenDeleted() {
        val activeDaemon = harness.startDaemon()
        harness.launchWithPairingUri(activeDaemon)
        harness.waitForText("Connected to ci-test-vm")

        // 1) Browse to /home/ci/projects/agents-term and create a tab there
        composeRule.onNodeWithTag("empty_new_tab_button").performClick()
        harness.waitForText("New Persistent Agent Tab")
        harness.waitForText("projects")
        composeRule.onNodeWithText("projects").performScrollTo().performClick()
        harness.waitForText("agents-term")
        composeRule.onNodeWithText("agents-term").performScrollTo().performClick()
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule
                .onAllNodes(
                    hasTestTag("new_tab_cwd_input") and hasText("/home/ci/projects/agents-term"),
                )
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        harness.enterNewTabName("Worktree Tab")
        harness.submitNewTab("Worktree Tab")

        // 2) Close the tab (returning to empty workspace) and open New Tab: must remember last
        // folder
        harness.closeSoftKeyboard()
        harness.waitForTag("quick_tab_tab_1")
        composeRule
            .onNodeWithTag("quick_tab_tab_1")
            .performSemanticsAction(SemanticsActions.OnLongClick)
        harness.waitForTag("tab_option_close")
        composeRule.onNodeWithTag("tab_option_close").performClick()
        harness.waitForText("Connected to ci-test-vm")

        composeRule.onNodeWithTag("empty_new_tab_button").performClick()
        harness.waitForText("New Persistent Agent Tab")
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule
                .onAllNodes(
                    hasTestTag("new_tab_cwd_input") and hasText("/home/ci/projects/agents-term"),
                )
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        composeRule
            .onNodeWithTag("new_tab_cwd_input")
            .assertTextContains("/home/ci/projects/agents-term")

        // Dismiss sheet before simulating folder deletion
        harness.pressBack()
        harness.waitForTag("empty_new_tab_button")

        // 3) Delete /home/ci/projects/agents-term on VM and open New Tab: must fall back to
        // /home/ci
        activeDaemon.deleteDirectory("/home/ci/projects/agents-term")
        composeRule.onNodeWithTag("empty_new_tab_button").performClick()
        harness.waitForText("New Persistent Agent Tab")
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule
                .onAllNodes(hasTestTag("new_tab_cwd_input") and hasText("/home/ci"))
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        composeRule.onNodeWithTag("new_tab_cwd_input").assertTextContains("/home/ci")
        harness.waitForText("projects")
        harness.waitForText("scripts")
    }

    @Test
    fun multiToolTurnGroupsCallsAndExpandsDetailsOnTap() {
        val seedTab =
            TabRecord(
                id = "tab_tools",
                title = "Claude · agents-term",
                agent = AgentKind.Claude,
                cwd = "/home/ci/projects/agents-term",
                permissionMode = PermissionMode.FULL_ACCESS,
                status = TabStatus.IDLE,
            )
        val activeDaemon = harness.startDaemon(initialTabs = listOf(seedTab))
        harness.launchWithPairingUri(activeDaemon)
        harness.waitForTag("composer_input")

        harness.sendComposerMessage("multi_tool_turn check repo")

        harness.waitForText("Checking repository state first.")
        harness.waitForText("3 tool calls · 3 done")
        harness.waitForText("All repository checks passed.")

        // Individual completed calls stay collapsed until the summary row is tapped
        assertTrue(
            composeRule.onAllNodesWithText("Check git status").fetchSemanticsNodes().isEmpty(),
        )

        composeRule.onNodeWithTag("tool_run_header").performClick()
        harness.waitForText("Check git status")
        harness.waitForText("git diff --stat")
        harness.waitForText("Run unit tests")

        composeRule.onNodeWithText("Run unit tests").performClick()
        harness.waitForText("28 passed")
    }

    @Test
    fun systemPromptDefaultsOnNewTabCanBeEditedOrLeftEmptyEndToEnd() {
        val activeDaemon = harness.startDaemon()
        harness.launchWithPairingUri(activeDaemon)
        harness.waitForText("Connected to ci-test-vm")

        // 1) Default new coding-agent tab includes the default mobile + live-debugging system
        // prompt
        composeRule.onNodeWithTag("empty_new_tab_button").performClick()
        harness.waitForText("New Persistent Agent Tab")
        composeRule.onNodeWithTag("agent_option_claude").performScrollTo().performClick()
        harness.enterNewTabName("Default Prompt Tab")
        harness.submitNewTab("Default Prompt Tab")
        composeRule.waitUntil(timeoutMillis = 10_000L) { activeDaemon.hasTab("tab_1") }
        val defaultSaved = activeDaemon.tabSystemPrompt("tab_1")
        assertEquals(FakeAgentsTermDaemon.FAKE_DEFAULT_FULL_ACCESS_SYSTEM_PROMPT, defaultSaved)

        // 2) Create a Plan Only tab and verify default prompt omits the full-access close-tab line
        harness.closeSoftKeyboard()
        harness.waitForTag("quick_tab_new_button")
        composeRule.onNodeWithTag("quick_tab_new_button").performClick()
        harness.waitForText("New Persistent Agent Tab")
        composeRule.onNodeWithTag("agent_option_claude").performScrollTo().performClick()
        harness.scrollNewTabTo("permission_mode", "new_tab_permission_plan").performClick()
        harness.enterNewTabName("Plan Prompt Tab")
        harness.submitNewTab("Plan Prompt Tab")
        composeRule.waitUntil(timeoutMillis = 10_000L) { activeDaemon.hasTab("tab_2") }
        val planSaved = activeDaemon.tabSystemPrompt("tab_2")
        assertEquals(FakeAgentsTermDaemon.FAKE_DEFAULT_SYSTEM_PROMPT, planSaved)

        // 3) Create a coding-agent tab with system prompt toggled OFF (empty)
        harness.closeSoftKeyboard()
        harness.waitForTag("quick_tab_new_button")
        composeRule.onNodeWithTag("quick_tab_new_button").performClick()
        harness.waitForText("New Persistent Agent Tab")
        composeRule.onNodeWithTag("agent_option_agy").performScrollTo().performClick()
        harness.scrollNewTabTo("system_prompt", "new_tab_system_prompt_switch").performClick()
        harness.enterNewTabName("Empty Prompt Tab")
        harness.submitNewTab("Empty Prompt Tab")
        composeRule.waitUntil(timeoutMillis = 10_000L) { activeDaemon.hasTab("tab_3") }
        assertNull(activeDaemon.tabSystemPrompt("tab_3"))

        // 4) Shell tab does not show system prompt controls
        harness.closeSoftKeyboard()
        harness.waitForTag("quick_tab_new_button")
        composeRule.onNodeWithTag("quick_tab_new_button").performClick()
        harness.waitForText("New Persistent Agent Tab")
        composeRule.onNodeWithTag("agent_option_shell").performScrollTo().performClick()
        assertTrue(
            "Shell tab should not show system prompt toggle",
            composeRule
                .onAllNodesWithTag("new_tab_system_prompt_switch")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
    }

    @Test
    fun finishedTaskTabShowsDoneIndicatorsInPersistentTabsMenuAndCanBeClosed() {
        val activeTab =
            TabRecord(
                id = "tab_active",
                title = "Active Agent",
                agent = AgentKind.Agy,
                cwd = "/home/ci/projects",
                status = TabStatus.IDLE,
            )
        val finishedTab =
            TabRecord(
                id = "tab_done",
                title = "Finished Agent",
                agent = AgentKind.Claude,
                cwd = "/home/ci/projects",
                status = TabStatus.DONE,
                statusDetail = "Task finished",
                lastMessagePreview = "This task is finished — you can close this tab.",
            )
        val activeDaemon = harness.startDaemon(initialTabs = listOf(activeTab, finishedTab))
        harness.launchWithPairingUri(activeDaemon)

        // Quick tab strip shows checkmark icon on the finished tab
        harness.waitForTag("quick_tab_done_icon_tab_done", useUnmergedTree = true)
        composeRule
            .onNodeWithTag("quick_tab_done_icon_tab_done", useUnmergedTree = true)
            .assertIsDisplayed()

        // Selecting the finished tab keeps Done indicator in the quick tab strip (not the top bar)
        composeRule.onNodeWithTag("quick_tab_tab_done").performClick()
        composeRule.waitForIdle()
        composeRule
            .onNodeWithTag("quick_tab_done_icon_tab_done", useUnmergedTree = true)
            .assertIsDisplayed()

        // Open Persistent Tabs drawer, verify finished-task UI, and close finished tabs
        verifyAndCloseFinishedTabInDrawer(finishedTabId = "tab_done", activeTabId = "tab_active")

        // Select remaining active tab, trigger a turn that finishes its task, verify Done appears,
        // then mark active
        composeRule.onNodeWithTag("drawer_tab_tab_active").performClick()
        composeRule.waitForIdle()
        harness.waitForTag("composer_input")
        harness.sendComposerMessage("finish_task ship update", dismissKeyboardAfter = true)

        harness.waitForTag("quick_tab_done_icon_tab_active", useUnmergedTree = true)
        harness.waitForTag("quick_tab_tab_active")
        composeRule
            .onNodeWithTag("quick_tab_tab_active")
            .performSemanticsAction(SemanticsActions.OnLongClick)
        harness.waitForTag("tab_option_toggle_task_done")
        composeRule.onNodeWithTag("tab_option_toggle_task_done").assertTextContains("Active")
        composeRule.onNodeWithTag("tab_option_toggle_task_done").performClick()

        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule
                .onAllNodesWithTag("quick_tab_done_icon_tab_active", useUnmergedTree = true)
                .fetchSemanticsNodes()
                .isEmpty()
        }
    }

    private fun verifyAndCloseFinishedTabInDrawer(finishedTabId: String, activeTabId: String) {
        composeRule.onNodeWithTag("open_drawer_button").performClick()
        harness.waitForTag("drawer_finished_count_badge")
        composeRule.onNodeWithTag("drawer_finished_count_badge").assertTextContains("1 finished")
        composeRule
            .onNodeWithTag("drawer_tab_done_icon_$finishedTabId", useUnmergedTree = true)
            .assertIsDisplayed()

        composeRule.onNodeWithTag("drawer_close_finished_button").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule
                .onAllNodesWithTag("drawer_tab_$finishedTabId")
                .fetchSemanticsNodes()
                .isEmpty() &&
                composeRule
                    .onAllNodesWithTag("drawer_tab_$activeTabId")
                    .fetchSemanticsNodes()
                    .isNotEmpty()
        }
        assertTrue(
            "Finished count badge should disappear after closing finished tabs",
            composeRule
                .onAllNodesWithTag("drawer_finished_count_badge")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
    }

    @Test
    fun inlineVmImagesAndImageLinksRenderInAgentTabAndOpenFullScreenViewer() {
        val tab =
            TabRecord(
                id = "tab_inline_e2e",
                title = "Garden Tea Preview",
                agent = AgentKind.Claude,
                cwd = "/home/ci/projects",
            )
        val assistantMsg =
            ChatMessage(
                id = "msg_inline_1",
                tabId = tab.id,
                role = MessageRole.ASSISTANT,
                text =
                    """
                    Generated concept screens:

                    ![Garden Tea Connect](/tmp/e2e/connect.png)

                    - [drawer_mockup.png](file:///tmp/e2e/drawer_mockup.png) — Navigation drawer
                    - [missing_draft.png](file:///tmp/e2e/missing_draft.png) — Missing file
                    """
                        .trimIndent(),
                status = MessageStatus.COMPLETE,
            )
        val activeDaemon =
            harness.startDaemon(
                initialTabs = listOf(tab),
                initialMessages = mapOf(tab.id to listOf(assistantMsg)),
            )
        activeDaemon.seedInlineImage(
            tabId = tab.id,
            path = "/tmp/e2e/connect.png",
            bytes = solidPngBytes(240, 360, Color.rgb(93, 123, 97)),
        )
        activeDaemon.seedInlineImage(
            tabId = tab.id,
            path = "/tmp/e2e/drawer_mockup.png",
            bytes = solidPngBytes(320, 200, Color.rgb(140, 90, 106)),
        )

        harness.launchWithPairingUri(activeDaemon)
        harness.waitForText("Generated concept screens:")

        composeRule.waitUntil(timeoutMillis = 15_000L) {
            composeRule.onAllNodesWithTag("markdown_inline_image").fetchSemanticsNodes().size == 2
        }
        composeRule.onNodeWithText("Garden Tea Connect").assertIsDisplayed()
        assertTrue(
            "Missing VM image link should collapse quietly",
            composeRule
                .onAllNodesWithTag("markdown_inline_image_missing")
                .fetchSemanticsNodes()
                .isEmpty(),
        )

        composeRule
            .onAllNodesWithTag("markdown_inline_image")[0]
            .performSemanticsAction(SemanticsActions.OnClick)
        harness.waitForTag("inline_image_viewer")
        harness.waitForTag("inline_image_viewer_image", timeoutMs = 15_000L)
        composeRule.onNodeWithTag("inline_image_viewer_copy_path").assertIsDisplayed()
        composeRule.onNodeWithTag("inline_image_viewer_share").assertIsDisplayed()
        composeRule.onNodeWithTag("inline_image_viewer_close").performClick()
        harness.waitForTagGone("inline_image_viewer")
    }

    private fun solidPngBytes(width: Int, height: Int, color: Int): ByteArray {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(color)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        return out.toByteArray()
    }
}
