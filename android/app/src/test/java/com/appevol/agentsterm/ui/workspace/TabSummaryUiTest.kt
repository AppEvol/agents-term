package com.appevol.agentsterm.ui.workspace

import android.view.View
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.data.WorkspaceState
import com.appevol.agentsterm.data.resolveTabTaskSummary
import com.appevol.agentsterm.ui.markdown.LocalMarkdownParseDispatcher
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp")
class TabSummaryUiTest {

    @get:Rule val composeRule = createComposeRule()

    private val tabA =
        TabRecord(
            id = "tab_a",
            title = "Antigravity · agents-term",
            agent = AgentKind.Agy,
            cwd = "/home/ned/projects/agents-term",
            status = TabStatus.IDLE,
            lastMessagePreview = "Merged PR #23 and cleaned up worktree.",
            taskSummary = "Clean up app-state leftovers and update AGENTS.md",
        )

    private val tabB =
        TabRecord(
            id = "tab_b",
            title = "Antigravity · agents-term",
            agent = AgentKind.Agy,
            cwd = "/home/ned/projects/agents-term",
            status = TabStatus.WORKING,
            statusDetail = "Running ./gradlew testDebugUnitTest",
            lastMessagePreview = "I meant properly",
            taskSummary = "Fix daemon restart survival over SSH",
        )

    private val tabEmpty =
        TabRecord(
            id = "tab_empty",
            title = "Claude · agents-term",
            agent = AgentKind.Claude,
            cwd = "/home/ned/projects/agents-term",
            status = TabStatus.IDLE,
        )

    @Composable
    private fun TestWorkspaceHost(
        tabs: List<TabRecord>,
        initialSelectedId: String,
        messagesByTab: Map<String, List<ChatMessage>> = emptyMap(),
        initialSummaryTabId: String? = null,
        onHostView: ((View) -> Unit)? = null,
    ) {
        onHostView?.invoke(LocalView.current)
        var selectedId by remember { mutableStateOf(initialSelectedId) }
        var summaryTabId by remember { mutableStateOf(initialSummaryTabId) }
        var allowEmpty by remember { mutableStateOf(false) }
        val state =
            WorkspaceState(
                config = ConnectionConfig(host = "100.71.219.26", port = 7501),
                connectionState = ConnectionState.CONNECTED,
                tabs = tabs,
                selectedTabId = selectedId,
                messagesByTab = messagesByTab,
            )
        fun isVisibleFor(tabId: String): Boolean {
            if (summaryTabId != tabId) return false
            val tab = tabs.firstOrNull { it.id == tabId } ?: return false
            return resolveTabTaskSummary(tab) != null || allowEmpty
        }
        AgentsTermTheme {
            WorkspaceScaffold(
                state = state.toChromeState(),
                tabContent = TabContentSource.static(messages = state.activeMessages),
                isExpanded = false,
                snackbarHostState = remember { SnackbarHostState() },
                uiState =
                    WorkspaceChromeUiState(
                        showTaskSummary = summaryTabId == selectedId,
                        showTaskSummaryWhenEmpty = allowEmpty,
                    ),
                actions =
                    WorkspaceActions(
                        onSelectTab = { tappedId ->
                            if (tappedId == selectedId) {
                                if (isVisibleFor(tappedId)) {
                                    summaryTabId = null
                                    allowEmpty = false
                                } else {
                                    summaryTabId = tappedId
                                    allowEmpty = true
                                }
                            } else {
                                selectedId = tappedId
                                summaryTabId = tappedId
                                allowEmpty = false
                            }
                        },
                        onToggleTaskSummary = {
                            if (isVisibleFor(selectedId)) {
                                summaryTabId = null
                                allowEmpty = false
                            } else {
                                summaryTabId = selectedId
                                allowEmpty = true
                            }
                        },
                        onDismissTaskSummary = {
                            summaryTabId = null
                            allowEmpty = false
                        },
                    ),
            )
        }
    }

    @Test
    fun switchingTabsRestoresEachDraftAndSendingClearsOnlyItsTab() {
        composeRule.setContent {
            TestWorkspaceHost(tabs = listOf(tabA, tabB), initialSelectedId = tabA.id)
        }
        val input = composeRule.onNodeWithTag("composer_input")
        val first = "Review this change.\nKeep the second line too."
        input.performTextInput(first)
        composeRule.onNodeWithTag("quick_tab_tab_b").performClick()
        input.performTextInput("Follow up")
        composeRule.onNodeWithTag("quick_tab_tab_a").performClick()
        input.assertTextEquals(first)
        composeRule.onNodeWithTag("send_button").performClick()
        composeRule.onNodeWithTag("quick_tab_tab_b").performClick()
        input.assertTextEquals("Follow up")
        composeRule.onNodeWithTag("quick_tab_tab_a").performClick()
        input.performTextInput("New message")
        input.assertTextEquals("New message")
    }

    @Test
    fun tappingTabShowsSummaryCardAndReTappingOrDismissingHidesIt() {
        composeRule.setContent {
            TestWorkspaceHost(tabs = listOf(tabA, tabB, tabEmpty), initialSelectedId = "tab_a")
        }

        // Hidden initially before user taps a tab
        assertTrue(
            composeRule.onAllNodesWithTag("tab_task_summary_card").fetchSemanticsNodes().isEmpty(),
        )

        // Tapping another tab switches to it and displays its task summary + live status detail
        composeRule.onNodeWithTag("quick_tab_tab_b").performClick()
        composeRule.onNodeWithTag("tab_task_summary_card").assertIsDisplayed()
        composeRule
            .onNodeWithTag("tab_task_summary_text", useUnmergedTree = true)
            .assertIsDisplayed()
            .assertTextEquals("Fix daemon restart survival over SSH")
        composeRule
            .onNodeWithTag("tab_task_summary_latest", useUnmergedTree = true)
            .assertIsDisplayed()
            .assertTextEquals("Running ./gradlew testDebugUnitTest")

        // Tapping tab_a immediately updates the summary card to tab_a's task & latest outcome
        composeRule.onNodeWithTag("quick_tab_tab_a").performClick()
        composeRule
            .onNodeWithTag("tab_task_summary_text", useUnmergedTree = true)
            .assertIsDisplayed()
            .assertTextEquals("Clean up app-state leftovers and update AGENTS.md")
        composeRule
            .onNodeWithTag("tab_task_summary_latest", useUnmergedTree = true)
            .assertIsDisplayed()
            .assertTextEquals("Latest: Merged PR #23 and cleaned up worktree.")

        // Tapping the already-active tab hides the summary card; tapping top bar subtitle re-opens
        // it
        composeRule.onNodeWithTag("quick_tab_tab_a").performClick()
        composeRule.waitForIdle()
        assertTrue(
            composeRule.onAllNodesWithTag("tab_task_summary_card").fetchSemanticsNodes().isEmpty(),
        )

        composeRule.onNodeWithTag("top_bar_tab_subtitle").performClick()
        composeRule.onNodeWithTag("tab_task_summary_card").assertIsDisplayed()

        // Tapping dismiss button hides the card
        composeRule.onNodeWithTag("dismiss_task_summary_button").performClick()
        composeRule.waitForIdle()
        assertTrue(
            composeRule.onAllNodesWithTag("tab_task_summary_card").fetchSemanticsNodes().isEmpty(),
        )

        // Switching to a brand-new empty tab keeps the card hidden until explicitly toggled
        composeRule.onNodeWithTag("quick_tab_tab_empty").performClick()
        composeRule.waitForIdle()
        assertTrue(
            composeRule.onAllNodesWithTag("tab_task_summary_card").fetchSemanticsNodes().isEmpty(),
        )

        // Tapping the active empty tab explicitly reveals the empty-state hint
        composeRule.onNodeWithTag("quick_tab_tab_empty").performClick()
        composeRule
            .onNodeWithTag("tab_task_summary_empty", useUnmergedTree = true)
            .assertIsDisplayed()
    }

    @Test
    fun summaryCardStaysHiddenWithoutServerTaskSummaryEvenWhenMessagesExist() {
        val noSummaryTab = tabA.copy(taskSummary = null, lastMessagePreview = "Ok done")
        val messages =
            mapOf(
                noSummaryTab.id to
                    listOf(
                        ChatMessage(
                            id = "u1",
                            tabId = noSummaryTab.id,
                            role = MessageRole.USER,
                            text = "Add offline cache for models",
                        ),
                        ChatMessage(
                            id = "a1",
                            tabId = noSummaryTab.id,
                            role = MessageRole.ASSISTANT,
                            text = "Ok done",
                        ),
                    ),
            )
        composeRule.setContent {
            TestWorkspaceHost(
                tabs = listOf(noSummaryTab),
                initialSelectedId = noSummaryTab.id,
                messagesByTab = messages,
                initialSummaryTabId = noSummaryTab.id,
            )
        }

        composeRule.waitForIdle()
        assertTrue(
            composeRule.onAllNodesWithTag("tab_task_summary_card").fetchSemanticsNodes().isEmpty(),
        )
        // Explicitly tapping the subtitle reveals the empty-state hint without scanning messages.
        composeRule.onNodeWithTag("top_bar_tab_subtitle").performClick()
        composeRule
            .onNodeWithTag("tab_task_summary_empty", useUnmergedTree = true)
            .assertIsDisplayed()
    }

    @Test
    fun topBarOmitsDoneIndicatorWhileQuickTabStripShowsItAndSubtitleOpensSummary() {
        val doneTab = tabA.copy(status = TabStatus.DONE)
        composeRule.setContent {
            TestWorkspaceHost(tabs = listOf(doneTab), initialSelectedId = doneTab.id)
        }

        composeRule
            .onNodeWithTag("quick_tab_done_icon_tab_a", useUnmergedTree = true)
            .assertIsDisplayed()
        assertTrue(
            composeRule.onAllNodesWithTag("topbar_done_icon").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            composeRule.onAllNodesWithTag("topbar_done_badge").fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithTag("top_bar_tab_subtitle").performClick()
        composeRule.onNodeWithTag("tab_task_summary_card").assertIsDisplayed()
    }

    @Test
    fun taskSummaryBannerShowsSyncingInsteadOfFinishedWhileTabSyncIsInFlight() {
        val doneTab = tabA.copy(status = TabStatus.DONE)
        val syncingHistory =
            kotlinx.coroutines.flow.MutableStateFlow(
                com.appevol.agentsterm.data.TabHistoryUiState(
                    isSynced = true,
                    isSyncingLatest = true,
                ),
            )
        composeRule.setContent {
            AgentsTermTheme {
                ActiveTabSummaryBanner(
                    activeTab = doneTab,
                    showTaskSummary = true,
                    showTaskSummaryWhenEmpty = false,
                    imeVisible = false,
                    activeTabFinished = false,
                    activeTabHistoryFlow = syncingHistory,
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithTag("tab_task_summary_card").assertIsDisplayed()
        composeRule.onNodeWithText("Syncing…").assertIsDisplayed()
        composeRule.onNodeWithText("Finished").assertDoesNotExist()
    }

    @Test
    fun drawerPrefersTaskSummaryOverLastMessagePreview() {
        val legacyWithPreviewOnly =
            TabRecord(
                id = "tab_c",
                title = "Shell · agents-term",
                agent = AgentKind.Shell,
                cwd = "/home/ned/projects/agents-term",
                lastMessagePreview = "git status",
            )
        composeRule.setContent {
            AgentsTermTheme {
                TabSidebarBody(
                    state =
                        WorkspaceChromeState(
                            config = ConnectionConfig(host = "100.71.219.26", port = 7501),
                            connectionState = ConnectionState.CONNECTED,
                            tabs = listOf(tabB, legacyWithPreviewOnly),
                            selectedTabId = tabB.id,
                        ),
                    onSelectTab = {},
                    onNewTab = {},
                    onDeleteTab = {},
                    onOpenSettings = {},
                    onReconnect = {},
                )
            }
        }

        composeRule
            .onNodeWithTag("drawer_tab_summary_tab_b", useUnmergedTree = true)
            .assertIsDisplayed()
            .assertTextEquals("Fix daemon restart survival over SSH")
        composeRule
            .onNodeWithTag("drawer_tab_summary_tab_c", useUnmergedTree = true)
            .assertIsDisplayed()
            .assertTextEquals("git status")
    }

    @Test
    fun taskSummaryAutoCollapsesWhileSoftKeyboardIsVisibleAndRestoresOnDismiss() {
        var hostView: View? = null

        composeRule.setContent {
            TestWorkspaceHost(
                tabs = listOf(tabA, tabB),
                initialSelectedId = tabA.id,
                initialSummaryTabId = tabA.id,
                onHostView = { hostView = it },
            )
        }

        composeRule.onNodeWithTag("tab_task_summary_card").assertIsDisplayed()

        composeRule.runOnUiThread {
            val view = requireNotNull(hostView)
            val shown =
                WindowInsetsCompat.Builder()
                    .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, 600))
                    .setVisible(WindowInsetsCompat.Type.ime(), true)
                    .build()
            ViewCompat.dispatchApplyWindowInsets(view.rootView, shown)
        }
        composeRule.waitForIdle()
        assertTrue(
            "Task summary card should auto-collapse while soft keyboard is visible",
            composeRule.onAllNodesWithTag("tab_task_summary_card").fetchSemanticsNodes().isEmpty(),
        )

        composeRule.runOnUiThread {
            val view = requireNotNull(hostView)
            val hidden =
                WindowInsetsCompat.Builder()
                    .setInsets(WindowInsetsCompat.Type.ime(), Insets.NONE)
                    .setVisible(WindowInsetsCompat.Type.ime(), false)
                    .build()
            ViewCompat.dispatchApplyWindowInsets(view.rootView, hidden)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("tab_task_summary_card").assertIsDisplayed()
    }

    @Test
    fun switchingTabsClearsComposerFocusAndHidesSoftKeyboard() {
        var hideCalls = 0
        val fakeKeyboardController =
            object : SoftwareKeyboardController {
                override fun show() = Unit

                override fun hide() {
                    hideCalls++
                }
            }

        composeRule.setContent {
            CompositionLocalProvider(
                LocalSoftwareKeyboardController provides fakeKeyboardController,
            ) {
                TestWorkspaceHost(tabs = listOf(tabA, tabB), initialSelectedId = tabA.id)
            }
        }

        val input = composeRule.onNodeWithTag("composer_input")
        input.performClick()
        composeRule.waitForIdle()
        input.assertIsFocused()

        composeRule.onNodeWithTag("quick_tab_tab_b").performClick()
        composeRule.waitForIdle()

        input.assertIsNotFocused()
        assertTrue("Switching tabs must hide the soft keyboard", hideCalls >= 1)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun tappingSummaryCardScrollsChatFeedToTopAndPreservesDismissAndTabSwitch() {
        val tabAMessages =
            (1..24).map { idx ->
                ChatMessage(
                    id = "a_$idx",
                    tabId = tabA.id,
                    role = if (idx % 2 == 1) MessageRole.USER else MessageRole.ASSISTANT,
                    text =
                        when (idx) {
                            1 -> "FIRST_TAB_A_MESSAGE_MARKER"
                            24 -> "LAST_TAB_A_MESSAGE_MARKER"
                            else ->
                                "Tab A message #$idx with enough body text to fill multiple " +
                                    "lines in the chat feed viewport."
                        },
                    status = MessageStatus.COMPLETE,
                )
            }
        val tabBMessages =
            (1..24).map { idx ->
                ChatMessage(
                    id = "b_$idx",
                    tabId = tabB.id,
                    role = if (idx % 2 == 1) MessageRole.USER else MessageRole.ASSISTANT,
                    text =
                        when (idx) {
                            1 -> "FIRST_TAB_B_MESSAGE_MARKER"
                            24 -> "LAST_TAB_B_MESSAGE_MARKER"
                            else ->
                                "Tab B message #$idx with enough body text to fill multiple " +
                                    "lines in the chat feed viewport."
                        },
                    status = MessageStatus.COMPLETE,
                )
            }

        composeRule.setContent {
            val parseDispatcher = remember { UnconfinedTestDispatcher() }
            CompositionLocalProvider(LocalMarkdownParseDispatcher provides parseDispatcher) {
                TestWorkspaceHost(
                    tabs = listOf(tabA, tabB),
                    initialSelectedId = tabA.id,
                    messagesByTab = mapOf(tabA.id to tabAMessages, tabB.id to tabBMessages),
                    initialSummaryTabId = tabA.id,
                )
            }
        }
        composeRule.waitForIdle()

        // Starts pinned at the bottom of tab A's conversation.
        composeRule.onNodeWithText("LAST_TAB_A_MESSAGE_MARKER").assertIsDisplayed()
        assertTrue(
            "First message should start off-screen above the viewport",
            composeRule
                .onAllNodesWithText("FIRST_TAB_A_MESSAGE_MARKER")
                .fetchSemanticsNodes()
                .isEmpty(),
        )

        // Summary card advertises the scroll-to-top click action label.
        val summaryCardNode = composeRule.onNodeWithTag("tab_task_summary_card")
        summaryCardNode.assertIsDisplayed()
        assertEquals(
            "Scroll to top",
            summaryCardNode.fetchSemanticsNode().config.getOrNull(SemanticsActions.OnClick)?.label,
        )

        // Tapping the summary card smoothly scrolls the feed to the top and reveals the bottom FAB.
        summaryCardNode.performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("FIRST_TAB_A_MESSAGE_MARKER").assertIsDisplayed()
        composeRule.onNodeWithTag("scroll_to_bottom_fab").assertIsDisplayed()

        // Switching to tab B keeps tab B anchored at its bottom (no spurious scroll-to-top).
        composeRule.onNodeWithTag("quick_tab_tab_b").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("LAST_TAB_B_MESSAGE_MARKER").assertIsDisplayed()
        assertTrue(
            "Tab B should start at the bottom rather than inheriting tab A's scroll-to-top",
            composeRule
                .onAllNodesWithText("FIRST_TAB_B_MESSAGE_MARKER")
                .fetchSemanticsNodes()
                .isEmpty(),
        )

        // Tapping tab B's dismiss button dismisses the card without scrolling tab B to the top.
        composeRule.onNodeWithTag("dismiss_task_summary_button").performClick()
        composeRule.waitForIdle()
        assertTrue(
            composeRule.onAllNodesWithTag("tab_task_summary_card").fetchSemanticsNodes().isEmpty(),
        )
        composeRule.onNodeWithText("LAST_TAB_B_MESSAGE_MARKER").assertIsDisplayed()
    }

    @Test
    fun summaryCardExpandAndDismissControlsDoNotTriggerScrollToTop() {
        val longSummaryTab =
            tabA.copy(
                taskSummary =
                    listOf(
                            "Line 1: Implement scroll-to-top when tapping the task summary card.",
                            "Line 2: Keep long task descriptions truncated to three lines by default.",
                            "Line 3: Preserve an explicit Show more and Show less control underneath.",
                            "Line 4: Ensure tapping Show more does not trigger scroll-to-top.",
                            "Line 5: Ensure tapping the summary body scrolls the feed to the top.",
                        )
                        .joinToString("\n"),
            )
        var cardClicks = 0
        var dismissClicks = 0

        composeRule.setContent {
            AgentsTermTheme {
                ActiveTabSummaryBanner(
                    activeTab = longSummaryTab,
                    showTaskSummary = true,
                    showTaskSummaryWhenEmpty = false,
                    imeVisible = false,
                    activeTabFinished = false,
                    onClick = { cardClicks++ },
                    onDismiss = { dismissClicks++ },
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("toggle_task_summary_expand").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals("Expanding summary must not trigger card scroll-to-top", 0, cardClicks)
        composeRule
            .onNodeWithTag("toggle_task_summary_expand")
            .assertTextEquals("Show less")
            .performClick()
        composeRule.waitForIdle()
        assertEquals("Collapsing summary must not trigger card scroll-to-top", 0, cardClicks)

        composeRule.onNodeWithTag("tab_task_summary_card").performClick()
        composeRule.waitForIdle()
        assertEquals(1, cardClicks)
        assertEquals(0, dismissClicks)

        composeRule.onNodeWithTag("dismiss_task_summary_button").performClick()
        composeRule.waitForIdle()
        assertEquals(1, cardClicks)
        assertEquals(1, dismissClicks)
    }
}
