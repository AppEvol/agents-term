package com.appevol.agentsterm

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.printToString
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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
import com.appevol.agentsterm.storage.SettingsStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.junit.runners.model.Statement

@RunWith(AndroidJUnit4::class)
class WorkspaceFeaturesE2ETest {

    @get:Rule(order = 0)
    val windowFocusDiagnostics = TestRule { base, _ ->
        object : Statement() {
            override fun evaluate() {
                try {
                    base.evaluate()
                } catch (err: AssertionError) {
                    if ("[window focus at failure]" in err.message.orEmpty()) throw err
                    val focus = queryWindowFocusDiagnostics()
                    throw AssertionError("${err.message}\n[window focus at failure] $focus", err)
                }
            }
        }
    }

    @get:Rule(order = 1) val composeRule = createEmptyComposeRule()

    private var scenario: ActivityScenario<MainActivity>? = null
    private var daemon: FakeAgentsTermDaemon? = null

    @Before
    fun setUp() {
        shell("am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context
            .getSharedPreferences(SettingsStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        context
            .getSharedPreferences(SettingsStore.LOCAL_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @After
    fun tearDown() {
        scenario?.close()
        scenario = null
        daemon?.close()
        daemon = null
    }

    private fun shell(command: String): String {
        val fd =
            InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().use { it.readText() }
    }

    private fun queryWindowFocusDiagnostics(): String = runCatching {
        val lines =
            sequenceOf("dumpsys window displays", "dumpsys window")
                .map { shell(it) }
                .map { output ->
                    output
                        .lineSequence()
                        .filter {
                            "mCurrentFocus" in it || "mFocusedApp" in it || "mObscuringWindow" in it
                        }
                        .map { it.trim() }
                        .distinct()
                        .toList()
                }
                .firstOrNull { it.isNotEmpty() }
                .orEmpty()
        if (lines.isEmpty()) "(none found)" else lines.joinToString(" | ")
    }
        .getOrElse { "unavailable: $it" }

    private fun closeSoftKeyboard() {
        scenario?.onActivity { activity ->
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            for (root in appWindowRoots(activity).asReversed()) {
                val focused = root.findFocus()
                val token = focused?.windowToken ?: root.windowToken
                focused?.clearFocus()
                WindowCompat.getInsetsController(activity.window, root)
                    .hide(WindowInsetsCompat.Type.ime())
                imm?.hideSoftInputFromWindow(token, 0)
            }
        }
        composeRule.waitUntil(timeoutMillis = 3_000L) {
            var imeVisible = false
            scenario?.onActivity { activity ->
                imeVisible =
                    appWindowRoots(activity).any { root ->
                        ViewCompat.getRootWindowInsets(root)
                            ?.isVisible(WindowInsetsCompat.Type.ime()) == true
                    }
            }
            !imeVisible
        }
        composeRule.waitForIdle()
    }

    private fun launchWithPairingUri(activeDaemon: FakeAgentsTermDaemon) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val deepLink =
            Intent(Intent.ACTION_VIEW, Uri.parse(activeDaemon.pairingUri())).apply {
                setClass(context, MainActivity::class.java)
            }
        scenario = ActivityScenario.launch(deepLink)
        // Connect deep links only pre-fill the Connect screen; the user must tap Connect.
        waitForTag("connect_button")
        composeRule.waitForIdle()
        composeRule
            .onNodeWithTag("connect_button")
            .performScrollTo()
            .performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun formatTimeoutDiagnostics(header: String): String {
        val focus = queryWindowFocusDiagnostics()
        val reqs = daemon?.recordedRequests?.joinToString("\n  ") ?: "(no daemon)"
        val roots = runCatching {
            composeRule.onAllNodes(isRoot()).printToString(maxDepth = Int.MAX_VALUE)
        }
            .getOrElse { it.toString() }
        return "$header\n" +
            "[window focus at failure] $focus\n" +
            "Daemon requests:\n  $reqs\n" +
            "Compose roots:\n$roots"
    }

    private fun waitForCondition(
        description: String,
        timeoutMs: Long = 10_000L,
        condition: () -> Boolean,
    ) {
        try {
            composeRule.waitUntil(timeoutMillis = timeoutMs, condition = condition)
        } catch (err: ComposeTimeoutException) {
            throw AssertionError(
                formatTimeoutDiagnostics("Timed out waiting for $description."),
                err,
            )
        }
    }

    private fun waitForText(text: String, substring: Boolean = false, timeoutMs: Long = 10_000L) {
        waitForCondition("text='$text' (substring=$substring)", timeoutMs) {
            composeRule
                .onAllNodesWithText(text, substring = substring)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
    }

    private fun waitForTag(
        tag: String,
        timeoutMs: Long = 10_000L,
        useUnmergedTree: Boolean = false,
    ) {
        waitForCondition("tag='$tag'", timeoutMs) {
            composeRule
                .onAllNodesWithTag(tag, useUnmergedTree = useUnmergedTree)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
    }

    private fun waitForTagGone(
        tag: String,
        timeoutMs: Long = 10_000L,
        useUnmergedTree: Boolean = false,
    ) {
        waitForCondition("tag='$tag' to disappear", timeoutMs) {
            composeRule
                .onAllNodesWithTag(tag, useUnmergedTree = useUnmergedTree)
                .fetchSemanticsNodes()
                .isEmpty()
        }
    }

    private fun scrollSettingsTo(sectionKey: String, tag: String): SemanticsNodeInteraction {
        waitForTag("settings_list")
        composeRule.onNodeWithTag("settings_list").performScrollToKey(sectionKey)
        waitForTag(tag)
        return composeRule.onNodeWithTag(tag).performScrollTo()
    }

    private fun scrollNewTabTo(sectionKey: String, tag: String): SemanticsNodeInteraction {
        waitForTag("new_tab_sheet_list")
        composeRule.onNodeWithTag("new_tab_sheet_list").performScrollToKey(sectionKey)
        waitForTag(tag)
        return composeRule.onNodeWithTag(tag).performScrollTo()
    }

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
        val response = checkNotNull(daemon).requestAppState(command, argsJson)
        composeRule.waitForIdle()
        assertEquals("$command failed: $response", true, response["ok"])
        return response["result"] as Map<*, *>
    }

    @Test
    fun controlBackHidesNewTabSheetKeyboardAndKeepsSheetOpen() {
        val activeDaemon =
            FakeAgentsTermDaemon().also {
                daemon = it
                it.start()
            }
        launchWithPairingUri(activeDaemon)
        waitForTag("empty_new_tab_button")
        enableAppControl(activeDaemon)
        composeRule.onNodeWithTag("empty_new_tab_button").performClick()
        waitForTag("new_tab_sheet_list")

        val setting = shell("settings get secure show_ime_with_hard_keyboard").trim()
        try {
            shell("settings put secure show_ime_with_hard_keyboard 1")
            scrollNewTabTo("tab_name", "new_tab_name_input").performClick()
            waitForSheetIme(true)
            assertEquals("keyboard_hidden", appCommand("key", """{"key":"back"}""")["outcome"])
            waitForSheetIme(false)
            composeRule.onNodeWithTag("new_tab_name_input").assertIsDisplayed()
        } finally {
            if (setting == "null") shell("settings delete secure show_ime_with_hard_keyboard")
            else shell("settings put secure show_ime_with_hard_keyboard $setting")
        }
    }

    private fun waitForSheetIme(visible: Boolean) {
        waitForCondition("sheet window IME visible=$visible") {
            var matches = false
            checkNotNull(scenario).onActivity { activity ->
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
            FakeAgentsTermDaemon(
                    initialTabs = listOf(liveTab),
                    initialMessages = mapOf("tab_live" to listOf(liveMsg)),
                    initialClosedTabs = olderClosed,
                )
                .also {
                    it.start()
                    daemon = it
                }

        launchWithPairingUri(activeDaemon)
        waitForText("Transcript preserved after revive")

        // Close the active tab; the empty workspace offers Recently Closed Tabs.
        composeRule.onNodeWithTag("overflow_menu_button").performClick()
        composeRule.onNodeWithText("Close tab").performClick()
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
            FakeAgentsTermDaemon(initialTabs = listOf(tab)).also {
                it.start()
                daemon = it
            }

        launchWithPairingUri(activeDaemon)
        waitForTag("composer_input")

        // Switch permission mode from default -> plan.
        composeRule.onNodeWithTag("overflow_menu_button").performClick()
        waitForText("Permission mode (default)")
        composeRule.onNodeWithText("Permission mode (default)").performClick()
        waitForText("Tool Permission Mode")
        composeRule.onNodeWithText("Plan Only (read-only)").performClick()
        waitForCondition("daemon permission mode to become plan") {
            activeDaemon.tabPermissionMode("tab_perm") == PermissionMode.PLAN
        }

        // Switch permission mode from plan -> full-access.
        composeRule.onNodeWithTag("overflow_menu_button").performClick()
        waitForText("Permission mode (plan)")
        composeRule.onNodeWithText("Permission mode (plan)").performClick()
        waitForText("Tool Permission Mode")
        composeRule.onNodeWithText("Full Access (auto-approve tools)").performClick()
        waitForCondition("daemon permission mode to become full-access") {
            activeDaemon.tabPermissionMode("tab_perm") == PermissionMode.FULL_ACCESS
        }

        composeRule.onNodeWithTag("overflow_menu_button").performClick()
        waitForText("Permission mode (full-access)")
        composeRule.onNodeWithText("Permission mode (full-access)").assertIsDisplayed()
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
            FakeAgentsTermDaemon(initialTabs = listOf(tab)).also {
                it.start()
                daemon = it
            }

        launchWithPairingUri(activeDaemon)
        waitForTag("overflow_menu_button")

        // Open Settings, verify default Retro Desktop theme, then switch to Midnight.
        composeRule.onNodeWithTag("overflow_menu_button").performClick()
        composeRule.onNodeWithTag("menu_app_settings").performClick()
        waitForTag("theme_option_retro_desktop")
        composeRule.onNodeWithTag("theme_option_retro_desktop").assertIsSelected()

        composeRule.onNodeWithTag("theme_option_midnight").performScrollTo().performClick()
        composeRule.onNodeWithTag("theme_option_midnight").assertIsSelected()

        // Cold-restart MainActivity and verify Midnight stays selected.
        scenario?.close()
        scenario = ActivityScenario.launch(MainActivity::class.java)
        waitForTag("overflow_menu_button")
        composeRule.onNodeWithTag("overflow_menu_button").performClick()
        composeRule.onNodeWithTag("menu_app_settings").performClick()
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
            FakeAgentsTermDaemon(
                    initialTabs = listOf(alpha, beta),
                    initialMessages = mapOf("tab_alpha" to listOf(alphaMsg)),
                )
                .also {
                    it.start()
                    daemon = it
                }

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
        return FakeAgentsTermDaemon(
                initialTabs = listOf(tab),
                extraModelsByAgent = mapOf(AgentKind.Claude to extraClaudeModels),
                agentUsageByType = mapOf(AgentKind.Claude to claudeUsage),
            )
            .also {
                it.start()
                daemon = it
            }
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
            FakeAgentsTermDaemon(
                    initialTabs = listOf(alpha, empty, beta),
                    initialMessages =
                        mapOf(
                            "tab_alpha" to listOf(alphaMsg),
                            "tab_beta" to listOf(betaMsg),
                        ),
                )
                .also {
                    it.start()
                    daemon = it
                }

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
            FakeAgentsTermDaemon(initialTabs = emptyList()).also {
                it.start()
                daemon = it
            }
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
        composeRule.onNodeWithTag("top_new_tab_button").performClick()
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
