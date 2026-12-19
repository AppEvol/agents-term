package com.appevol.agentsterm

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.AgentModelOption
import com.appevol.agentsterm.data.AgentUsageItem
import com.appevol.agentsterm.data.AgentUsageResponse
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.debug.appWindowRoots
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkspaceFeaturesE2ETest {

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

    private fun closeSoftKeyboard() = harness.closeSoftKeyboard()

    private fun launchWithPairingUri(activeDaemon: FakeAgentsTermDaemon) =
        harness.launchWithPairingUri(activeDaemon)

    private fun waitForCondition(
        description: String,
        timeoutMs: Long = 10_000L,
        condition: () -> Boolean,
    ) = harness.waitForCondition(description, timeoutMs, condition)

    private fun waitForText(text: String, substring: Boolean = false, timeoutMs: Long = 10_000L) =
        harness.waitForText(text, substring = substring, timeoutMs = timeoutMs)

    private fun waitForTag(
        tag: String,
        timeoutMs: Long = 10_000L,
        useUnmergedTree: Boolean = false,
    ) = harness.waitForTag(tag, timeoutMs = timeoutMs, useUnmergedTree = useUnmergedTree)

    private fun waitForTagGone(
        tag: String,
        timeoutMs: Long = 10_000L,
        useUnmergedTree: Boolean = false,
    ) = harness.waitForTagGone(tag, timeoutMs = timeoutMs, useUnmergedTree = useUnmergedTree)

    private fun scrollSettingsTo(sectionKey: String, tag: String) =
        harness.scrollSettingsTo(sectionKey, tag)

    private fun scrollNewTabTo(sectionKey: String, tag: String) =
        harness.scrollNewTabTo(sectionKey, tag)

    private fun enableAppControl(activeDaemon: FakeAgentsTermDaemon) {
        composeRule.onNodeWithTag("overflow_menu_button").performClick()
        composeRule.onNodeWithTag("menu_app_settings").performClick()
        for (tag in
            listOf(
                "debug_sharing_switch",
                "debug_remote_inspection_switch",
                "debug_remote_control_switch",
            )) {
            scrollSettingsTo("debug_sharing", tag).performClick()
        }
        waitForCondition("remote control enabled") {
            activeDaemon.latestAppHello()?.get("controlEnabled") == true
        }
        composeRule.onNodeWithTag("settings_back_button").performClick()
    }

    private fun appCommand(command: String, argsJson: String): Map<*, *> {
        val response = checkNotNull(harness.daemon).requestAppState(command, argsJson)
        composeRule.waitForIdle()
        assertEquals("$command failed: $response", true, response["ok"])
        return response["result"] as Map<*, *>
    }

    @Test
    fun controlBackHidesNewTabSheetKeyboardAndKeepsSheetOpen() {
        val activeDaemon = harness.registerDaemon(FakeAgentsTermDaemon().also { it.start() })
        launchWithPairingUri(activeDaemon)
        waitForTag("empty_new_tab_button")
        enableAppControl(activeDaemon)
        composeRule.onNodeWithTag("empty_new_tab_button").performClick()
        waitForTag("new_tab_sheet_list")

        val setting =
            AgentsTermE2EHarness.shell("settings get secure show_ime_with_hard_keyboard").trim()
        try {
            AgentsTermE2EHarness.shell("settings put secure show_ime_with_hard_keyboard 1")
            scrollNewTabTo("tab_name", "new_tab_name_input").performClick()
            waitForSheetIme(true)
            assertEquals("keyboard_hidden", appCommand("key", """{"key":"back"}""")["outcome"])
            waitForSheetIme(false)
            composeRule.onNodeWithTag("new_tab_name_input").assertIsDisplayed()
            assertEquals("dismissed", appCommand("key", """{"key":"back"}""")["outcome"])
            waitForTagGone("new_tab_sheet")
        } finally {
            if (setting == "null") {
                AgentsTermE2EHarness.shell("settings delete secure show_ime_with_hard_keyboard")
            } else {
                AgentsTermE2EHarness.shell(
                    "settings put secure show_ime_with_hard_keyboard $setting",
                )
            }
        }
    }

    private fun waitForSheetIme(visible: Boolean) {
        waitForCondition("sheet window IME visible=$visible") {
            var matches = false
            checkNotNull(harness.scenario).onActivity { activity ->
                val sheet =
                    appWindowRoots(activity).lastOrNull {
                        it !== activity.window.decorView && it.hasWindowFocus()
                    }
                matches =
                    sheet?.let {
                        ViewCompat.getRootWindowInsets(it)?.isVisible(WindowInsetsCompat.Type.ime())
                    } == visible
            }
            matches
        }
    }

    @Test
    fun recentlyClosedTabsSearchAndReviveRestoresTranscriptEndToEnd() {
        val now = System.currentTimeMillis()
        val liveTab =
            TabRecord(
                id = "tab_live",
                title = "Active Debug Tab",
                agent = AgentKind.Claude,
                cwd = "/home/ci/projects/agents-term",
                status = TabStatus.IDLE,
            )
        val liveMsg =
            ChatMessage(
                id = "m_live_1",
                tabId = "tab_live",
                role = MessageRole.ASSISTANT,
                text = "Transcript preserved after revive",
                status = MessageStatus.COMPLETE,
            )
        val olderClosed =
            (1..5).map { idx ->
                TabRecord(
                    id = "closed_$idx",
                    title = "Archived Worker $idx",
                    agent = AgentKind.Agy,
                    cwd = "/home/ci/projects",
                    status = TabStatus.IDLE,
                    closedAt = now - idx * 60_000L,
                )
            }
        val activeDaemon =
            harness.registerDaemon(
                FakeAgentsTermDaemon(
                        initialTabs = listOf(liveTab),
                        initialMessages = mapOf("tab_live" to listOf(liveMsg)),
                        initialClosedTabs = olderClosed,
                    )
                    .also { it.start() },
            )

        launchWithPairingUri(activeDaemon)
        waitForText("Transcript preserved after revive")

        // Close the active tab via long-press tab options; empty workspace offers Recently Closed
        // Tabs.
        closeSoftKeyboard()
        waitForTag("quick_tab_tab_live")
        composeRule
            .onNodeWithTag("quick_tab_tab_live")
            .performSemanticsAction(SemanticsActions.OnLongClick)
        waitForTag("tab_option_close")
        composeRule.onNodeWithTag("tab_option_close").performClick()
        waitForTag("empty_recently_closed_button")

        composeRule.onNodeWithTag("empty_recently_closed_button").performClick()
        waitForTag("recently_closed_search_input")

        // Search filters out non-matching tabs and locates the newly closed tab.
        composeRule
            .onNodeWithTag("recently_closed_search_input")
            .performTextReplacement("no-such-tab-xyz")
        waitForTag("recently_closed_no_matches")

        composeRule
            .onNodeWithTag("recently_closed_search_input")
            .performTextReplacement("Active Debug")
        waitForTag("closed_tab_tab_live")
        assertTrue(
            composeRule.onAllNodesWithTag("closed_tab_closed_1").fetchSemanticsNodes().isEmpty(),
        )

        // Revive the closed tab and confirm its transcript returns to the workspace.
        closeSoftKeyboard()
        composeRule
            .onNodeWithTag("revive_tab_tab_live")
            .performSemanticsAction(SemanticsActions.OnClick)
        waitForTagGone("recently_closed_search_input")
        waitForText("Active Debug Tab")
        waitForText("Transcript preserved after revive")
        assertTrue(activeDaemon.hasTab("tab_live"))
        assertFalse(activeDaemon.closedTabIds().contains("tab_live"))
    }

    @Test
    fun permissionModeDialogUpdatesActiveTabModeEndToEnd() {
        val tab =
            TabRecord(
                id = "tab_perm",
                title = "Claude · repo",
                agent = AgentKind.Claude,
                cwd = "/home/ci/projects",
                permissionMode = PermissionMode.DEFAULT,
                status = TabStatus.IDLE,
            )
        val activeDaemon =
            harness.registerDaemon(
                FakeAgentsTermDaemon(initialTabs = listOf(tab)).also { it.start() },
            )

        launchWithPairingUri(activeDaemon)
        waitForTag("composer_input")

        // Switch permission mode from default -> plan via long-press tab options.
        closeSoftKeyboard()
        waitForTag("quick_tab_tab_perm")
        composeRule
            .onNodeWithTag("quick_tab_tab_perm")
            .performSemanticsAction(SemanticsActions.OnLongClick)
        waitForTag("tab_option_permission")
        composeRule.onNodeWithTag("tab_option_permission").assertTextContains("Ask / Safe")
        composeRule.onNodeWithTag("tab_option_permission").performClick()
        waitForText("Tool Permission Mode")
        composeRule.onNodeWithTag("permission_option_default").assertIsSelected()
        composeRule.onNodeWithText("Plan Only").performClick()
        waitForCondition("daemon permission mode to become plan") {
            activeDaemon.tabPermissionMode("tab_perm") == PermissionMode.PLAN
        }

        // Switch permission mode from plan -> full-access.
        closeSoftKeyboard()
        waitForTag("quick_tab_tab_perm")
        composeRule
            .onNodeWithTag("quick_tab_tab_perm")
            .performSemanticsAction(SemanticsActions.OnLongClick)
        waitForTag("tab_option_permission")
        composeRule.onNodeWithTag("tab_option_permission").assertTextContains("Plan Only")
        composeRule.onNodeWithTag("tab_option_permission").performClick()
        waitForText("Tool Permission Mode")
        composeRule.onNodeWithTag("permission_option_plan").assertIsSelected()
        composeRule.onNodeWithText("Full Access").performClick()
        waitForCondition("daemon permission mode to become full-access") {
            activeDaemon.tabPermissionMode("tab_perm") == PermissionMode.FULL_ACCESS
        }

        closeSoftKeyboard()
        waitForTag("quick_tab_tab_perm")
        composeRule
            .onNodeWithTag("quick_tab_tab_perm")
            .performSemanticsAction(SemanticsActions.OnLongClick)
        waitForTag("tab_option_permission")
        composeRule.onNodeWithTag("tab_option_permission").assertTextContains("Full Access")
    }

    @Test
    fun themeSelectionInSettingsPersistsAcrossActivityRestart() {
        val tab =
            TabRecord(
                id = "tab_theme",
                title = "Antigravity · theme",
                agent = AgentKind.Agy,
                cwd = "/home/ci/projects",
                status = TabStatus.IDLE,
            )
        val activeDaemon =
            harness.registerDaemon(
                FakeAgentsTermDaemon(initialTabs = listOf(tab)).also { it.start() },
            )

        launchWithPairingUri(activeDaemon)
        waitForTag("overflow_menu_button")

        // Open Settings -> Appearance, verify default Retro Desktop theme, then switch to Midnight.
        composeRule.onNodeWithTag("overflow_menu_button").performClick()
        composeRule.onNodeWithTag("menu_app_settings").performClick()
        waitForTag("settings_appearance_card")
        composeRule.onNodeWithTag("settings_appearance_card").performClick()
        waitForTag("theme_option_retro_desktop")
        composeRule.onNodeWithTag("theme_option_retro_desktop").assertIsSelected()

        composeRule.onNodeWithTag("theme_option_midnight").performScrollTo().performClick()
        composeRule.onNodeWithTag("theme_option_midnight").assertIsSelected()

        // Cold-restart MainActivity and verify Midnight stays selected.
        harness.launchMainActivity()
        waitForTag("overflow_menu_button")
        composeRule.onNodeWithTag("overflow_menu_button").performClick()
        composeRule.onNodeWithTag("menu_app_settings").performClick()
        waitForTag("settings_appearance_card")
        composeRule.onNodeWithTag("settings_appearance_card").performClick()
        waitForTag("theme_option_midnight")
        composeRule.onNodeWithTag("theme_option_midnight").assertIsSelected()

        // Switch to Daylight to verify another live theme update.
        composeRule.onNodeWithTag("theme_option_daylight").performScrollTo().performClick()
        composeRule.onNodeWithTag("theme_option_daylight").assertIsSelected()
    }

    @Test
    fun backgroundTabCompletionShowsUnreadIndicatorsAndClearsOnSelect() {
        val alpha =
            TabRecord(
                id = "tab_alpha",
                title = "Alpha Agent",
                agent = AgentKind.Agy,
                cwd = "/home/ci/projects",
                status = TabStatus.IDLE,
            )
        val beta =
            TabRecord(
                id = "tab_beta",
                title = "Beta Agent",
                agent = AgentKind.Claude,
                cwd = "/home/ci/projects",
                status = TabStatus.IDLE,
            )
        val alphaMsg =
            ChatMessage(
                id = "m_alpha_1",
                tabId = "tab_alpha",
                role = MessageRole.ASSISTANT,
                text = "Hello from Alpha",
                status = MessageStatus.COMPLETE,
            )
        val activeDaemon =
            harness.registerDaemon(
                FakeAgentsTermDaemon(
                        initialTabs = listOf(alpha, beta),
                        initialMessages = mapOf("tab_alpha" to listOf(alphaMsg)),
                    )
                    .also { it.start() },
            )

        launchWithPairingUri(activeDaemon)
        waitForText("Hello from Alpha")
        assertTrue(
            composeRule
                .onAllNodesWithTag("quick_tab_unread_tab_beta", useUnmergedTree = true)
                .fetchSemanticsNodes()
                .isEmpty(),
        )

        // Complete a reply on the non-active Beta tab and confirm unread indicators appear.
        activeDaemon.completeBackgroundReply("tab_beta", "Background build finished cleanly.")
        waitForTag("quick_tab_unread_tab_beta", useUnmergedTree = true)

        enableAppControl(activeDaemon)
        composeRule.onNodeWithTag("open_drawer_button").performClick()
        waitForTag("drawer_tab_unread_tab_beta", useUnmergedTree = true)

        // Selecting Beta loads its transcript, sends mark-read, and clears its unread indicator.
        composeRule.waitForIdle()
        assertEquals(true, appCommand("ui", "{}")["drawerOpen"])
        assertEquals(
            0,
            (appCommand("ui", """{"tag":"quick_tab_tab_beta"}""")["nodeCount"] as Number).toInt(),
        )
        appCommand("tap", """{"text":"Beta Agent"}""")
        waitForText("Background build finished cleanly.")
        waitForCondition("tab_beta to be marked read") {
            activeDaemon.markedReadTabIds.contains("tab_beta")
        }
        waitForTagGone("quick_tab_unread_tab_beta", useUnmergedTree = true)
    }

    private fun startModelUsageDaemon(): FakeAgentsTermDaemon {
        val now = System.currentTimeMillis()
        val tab =
            TabRecord(
                id = "tab_usage",
                title = "Claude · quota",
                agent = AgentKind.Claude,
                cwd = "/home/ci/projects",
                status = TabStatus.IDLE,
            )
        val extraClaudeModels =
            listOf(
                AgentModelOption("claude-fast-4", "Fast 4", "Low-latency drafts"),
                AgentModelOption("claude-balanced-4", "Balanced 4", "Everyday coding"),
                AgentModelOption("claude-deep-4", "Deep 4", "Extended reasoning"),
                AgentModelOption("claude-exp-preview", "Experimental Preview", "Next-gen preview"),
            )
        val claudeUsage =
            AgentUsageResponse(
                agent = AgentKind.Claude,
                fetchedAt = now,
                plan = "Max",
                items =
                    listOf(
                        AgentUsageItem(
                            id = "five_hour",
                            label = "5-hour session",
                            subtitle = "All models",
                            remainingPercent = 76.0,
                            usedPercent = 24.0,
                            resetsAtMs = now + 3_600_000L,
                        ),
                        AgentUsageItem(
                            id = "weekly",
                            label = "Weekly allowance",
                            subtitle = "Opus & Sonnet",
                            remainingPercent = 42.0,
                            usedPercent = 58.0,
                            resetsAtMs = now + 86_400_000L,
                        ),
                    ),
            )
        return harness.registerDaemon(
            FakeAgentsTermDaemon(
                    initialTabs = listOf(tab),
                    extraModelsByAgent = mapOf(AgentKind.Claude to extraClaudeModels),
                    agentUsageByType = mapOf(AgentKind.Claude to claudeUsage),
                )
                .also { it.start() },
        )
    }

    @Test
    fun modelPickerSearchAndUsagePanelDisplayAndRefreshQuotasEndToEnd() {
        val activeDaemon = startModelUsageDaemon()

        launchWithPairingUri(activeDaemon)
        waitForTag("model_picker_chip")

        // Open ModelPickerSheet and inspect live usage quotas.
        composeRule.onNodeWithTag("model_picker_chip").performClick()
        waitForTag("model_picker_usage_button")
        composeRule.onNodeWithTag("model_picker_usage_button").performClick()

        waitForTag("model_picker_usage_panel")
        waitForText("MAX")
        waitForTag("model_usage_row_five_hour")
        waitForTag("model_usage_row_weekly")
        waitForText("76% left")
        waitForText("42% left")
        assertEquals(1, activeDaemon.usageFetchCount.get())

        // Re-tapping Usage refreshes quota data from the daemon.
        composeRule.onNodeWithTag("model_picker_usage_button").performClick()
        waitForCondition("usage refresh request") { activeDaemon.usageFetchCount.get() >= 2 }

        // Search filters the 7-model list and selects the matched model.
        waitForTag("model_picker_search_input")
        composeRule
            .onNodeWithTag("model_picker_search_input")
            .performScrollTo()
            .performTextReplacement("Experimental")
        waitForTag("model_option_claude-exp-preview")
        assertTrue(
            composeRule
                .onAllNodesWithTag("model_option_claude-opus-5-5")
                .fetchSemanticsNodes()
                .isEmpty(),
        )

        closeSoftKeyboard()
        composeRule
            .onNodeWithTag("model_option_claude-exp-preview")
            .performScrollTo()
            .performSemanticsAction(SemanticsActions.OnClick)
        waitForTagGone("model_picker_search_input")
        waitForCondition("model to update to claude-exp-preview") {
            activeDaemon.tabModel("tab_usage") == "claude-exp-preview"
        }
    }

    @Test
    fun emptyTabsOpenAndSwitchWithoutLoadingSpinnerWhileUnloadedPopulatedTabShowsSpinner() {
        val alpha =
            TabRecord(
                id = "tab_alpha",
                title = "Alpha Agent",
                agent = AgentKind.Agy,
                cwd = "/home/ci/projects",
                status = TabStatus.DONE,
                lastMessagePreview = "Hello from Alpha",
            )
        val empty =
            TabRecord(
                id = "tab_empty",
                title = "Empty Agent",
                agent = AgentKind.Claude,
                cwd = "/home/ci/projects",
                status = TabStatus.IDLE,
            )
        val beta =
            TabRecord(
                id = "tab_beta",
                title = "Beta Agent",
                agent = AgentKind.Codex,
                cwd = "/home/ci/projects",
                status = TabStatus.DONE,
                lastMessagePreview = "Earlier Beta reply",
            )
        val alphaMsg =
            ChatMessage(
                id = "m_alpha_1",
                tabId = "tab_alpha",
                role = MessageRole.ASSISTANT,
                text = "Hello from Alpha",
                status = MessageStatus.COMPLETE,
            )
        val betaMsg =
            ChatMessage(
                id = "m_beta_1",
                tabId = "tab_beta",
                role = MessageRole.ASSISTANT,
                text = "Earlier Beta reply",
                status = MessageStatus.COMPLETE,
            )
        val activeDaemon =
            harness.registerDaemon(
                FakeAgentsTermDaemon(
                        initialTabs = listOf(alpha, empty, beta),
                        initialMessages =
                            mapOf(
                                "tab_alpha" to listOf(alphaMsg),
                                "tab_beta" to listOf(betaMsg),
                            ),
                    )
                    .also { it.start() },
            )

        launchWithPairingUri(activeDaemon)
        waitForText("Hello from Alpha")

        // Cold-start switch to a known-empty tab (messageCount=0) renders EmptyChatState
        // immediately without issuing an HTTP history fetch or showing a loading spinner.
        activeDaemon.pauseTabMessagesFetch("tab_empty")
        composeRule.onNodeWithTag("quick_tab_tab_empty").performClick()
        waitForTag("empty_chat_agent_icon")
        assertTrue(
            "Empty tab must not show a loading spinner",
            composeRule.onAllNodesWithTag("chat_loading_indicator").fetchSemanticsNodes().isEmpty(),
        )
        assertEquals(
            "Known-empty tab must skip unnecessary GET /messages fetches",
            0,
            activeDaemon.tabMessagesFetchCount("tab_empty"),
        )
        activeDaemon.releaseTabMessagesFetch("tab_empty")

        // Switching away and back to the empty tab continues to skip fetches and never flashes a
        // loading screen.
        composeRule.onNodeWithTag("quick_tab_tab_alpha").performClick()
        waitForText("Hello from Alpha")
        activeDaemon.pauseTabMessagesFetch("tab_empty")
        composeRule.onNodeWithTag("quick_tab_tab_empty").performClick()
        waitForTag("empty_chat_agent_icon")
        assertTrue(
            "Synced empty tab must not show a loading spinner",
            composeRule.onAllNodesWithTag("chat_loading_indicator").fetchSemanticsNodes().isEmpty(),
        )
        assertEquals(
            "Synced empty tab should not re-fetch messages on tab switch",
            0,
            activeDaemon.tabMessagesFetchCount("tab_empty"),
        )
        activeDaemon.releaseTabMessagesFetch("tab_empty")

        // Positive control: an unloaded tab with existing conversation history DOES show the
        // loading spinner while its fetch is blocked, then renders cached messages without a
        // spinner on subsequent switches.
        activeDaemon.pauseTabMessagesFetch("tab_beta")
        composeRule.onNodeWithTag("quick_tab_tab_beta").performClick()
        assertTrue(
            "Expected message fetch for unloaded populated tab",
            activeDaemon.awaitTabMessagesFetchStarted("tab_beta"),
        )
        waitForTag("chat_loading_indicator")
        activeDaemon.releaseTabMessagesFetch("tab_beta")
        waitForText("Earlier Beta reply")
        waitForTagGone("chat_loading_indicator")

        composeRule.onNodeWithTag("quick_tab_tab_alpha").performClick()
        waitForText("Hello from Alpha")
        activeDaemon.pauseTabMessagesFetch("tab_beta")
        composeRule.onNodeWithTag("quick_tab_tab_beta").performClick()
        waitForText("Earlier Beta reply")
        assertTrue(
            "Synced populated tab must not show a loading spinner on re-select",
            composeRule.onAllNodesWithTag("chat_loading_indicator").fetchSemanticsNodes().isEmpty(),
        )
        assertEquals(
            "Synced populated tab should not re-fetch messages on tab switch",
            1,
            activeDaemon.tabMessagesFetchCount("tab_beta"),
        )
    }

    @Test
    fun creatingFirstTabInEmptyWorkspaceOpensWithoutLoadingSpinner() {
        val activeDaemon =
            harness.registerDaemon(
                FakeAgentsTermDaemon(initialTabs = emptyList()).also { it.start() },
            )
        activeDaemon.pauseAllTabMessagesFetches()

        launchWithPairingUri(activeDaemon)
        waitForTag("empty_new_tab_button")
        composeRule.onNodeWithTag("empty_new_tab_button").performClick()
        waitForTag("create_tab_button")
        closeSoftKeyboard()
        composeRule
            .onNodeWithTag("create_tab_button")
            .performSemanticsAction(SemanticsActions.OnClick)
        waitForTagGone("create_tab_button")

        // Even with GET /messages gated, the brand-new tab shows EmptyChatState with no spinner.
        waitForTag("empty_chat_agent_icon")
        assertTrue(
            "Newly created first tab must not show a loading spinner",
            composeRule.onAllNodesWithTag("chat_loading_indicator").fetchSemanticsNodes().isEmpty(),
        )

        // Create a second tab and switch back to the first tab while GET /messages stays gated.
        composeRule.onNodeWithTag("quick_tab_new_button").performClick()
        waitForTag("create_tab_button")
        closeSoftKeyboard()
        composeRule
            .onNodeWithTag("create_tab_button")
            .performSemanticsAction(SemanticsActions.OnClick)
        waitForTagGone("create_tab_button")
        waitForTag("quick_tab_tab_1")

        composeRule.onNodeWithTag("quick_tab_tab_1").performClick()
        waitForTag("empty_chat_agent_icon")
        assertTrue(
            "Switching back to a newly created empty tab must not show a loading spinner",
            composeRule.onAllNodesWithTag("chat_loading_indicator").fetchSemanticsNodes().isEmpty(),
        )
        activeDaemon.releaseAllTabMessagesFetches()
    }
}
