package com.appevol.agentsterm

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextReplacement
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.MessageReplyRef
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.ShellMode
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.terminal.PtyConnectRequest
import com.appevol.agentsterm.terminal.PtySocketClient
import com.appevol.agentsterm.terminal.PtyTabSession
import com.appevol.agentsterm.terminal.model.TerminalThemePalette
import com.appevol.agentsterm.ui.chat.ChatWorkspace
import com.appevol.agentsterm.ui.chat.EditMessageOverlayContent
import com.appevol.agentsterm.ui.terminal.PtyTerminalWorkspace
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import com.appevol.agentsterm.ui.theme.AppThemeId
import com.appevol.agentsterm.ui.workspace.TabDraftRegistry
import com.appevol.agentsterm.ui.workspace.rememberTabDrafts
import kotlinx.coroutines.Dispatchers
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Compose `StateRestorationTester` verification covering per-tab composer drafts across async empty
 * frames and tab reordering, [EditMessageOverlayContent] draft & reply-strip preservation,
 * [PtyTerminalWorkspace] font-size restoration & fresh session reattachment, and [ChatWorkspace]
 * scroll isolation across tabs.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h915dp-420dpi")
class ComposeStateRestorationTest {

    @get:Rule val composeRule = createComposeRule()

    private fun sampleTab(id: String, isPty: Boolean = false): TabRecord =
        TabRecord(
            id = id,
            title = "Tab $id",
            agent = if (isPty) AgentKind.Shell else AgentKind.Claude,
            cwd = "/work",
            status = TabStatus.IDLE,
            shellMode = if (isPty) ShellMode.PTY else null,
        )

    @Test
    fun rememberTabDraftsRestoresPerTabDraftsAcrossEmptyFrameAndReordering() {
        val restorationTester = StateRestorationTester(composeRule)
        val config = ConnectionConfig(host = "vm-a.ts.net", port = 7501, token = "tok")
        val tabA = sampleTab("tab_a")
        val tabB = sampleTab("tab_b")
        var chromeState by
            mutableStateOf(
                WorkspaceChromeState(
                    config = config,
                    connectionState = ConnectionState.CONNECTED,
                    tabs = listOf(tabA, tabB),
                    selectedTabId = tabA.id,
                ),
            )
        var compositionCycle = 0
        var holdEmptyFrameAfterRestore by mutableStateOf(true)
        var latestRegistry: TabDraftRegistry? = null

        restorationTester.setContent {
            val cycle = remember { ++compositionCycle }
            val effectiveState =
                if (cycle > 1 && holdEmptyFrameAfterRestore) {
                    chromeState.copy(tabs = emptyList(), selectedTabId = null)
                } else {
                    chromeState
                }
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                latestRegistry = rememberTabDrafts(effectiveState)
            }
        }
        composeRule.waitForIdle()

        composeRule.runOnUiThread {
            latestRegistry?.activeDraft?.setTextAndPlaceCursorAtEnd("Draft for A")
            latestRegistry?.prefillDraft(tabB.id, "Draft for B")
        }
        composeRule.waitForIdle()

        // Simulate process death followed by frame 1 where WS snapshot has not loaded tabs yet.
        restorationTester.emulateSavedInstanceStateRestore()
        composeRule.waitForIdle()
        assertNull(latestRegistry?.activeDraft)

        // Frame 2 delivers tabs in reversed order [tabB, tabA] with tabB selected.
        chromeState = chromeState.copy(tabs = listOf(tabB, tabA), selectedTabId = tabB.id)
        holdEmptyFrameAfterRestore = false
        composeRule.waitForIdle()

        assertEquals("Draft for B", latestRegistry?.activeDraft?.text?.toString())
        // Verify tabA's draft also restored to tabA (not lost or swapped with tabB).
        chromeState = chromeState.copy(selectedTabId = tabA.id)
        composeRule.waitForIdle()
        assertEquals("Draft for A", latestRegistry?.activeDraft?.text?.toString())
    }

    @Test
    fun editMessageOverlayRestoresUnsavedEditsAndClearedReplyStrip() {
        val restorationTester = StateRestorationTester(composeRule)
        val message =
            ChatMessage(
                id = "m_edit_restore",
                tabId = "tab_1",
                role = MessageRole.USER,
                text = "Original prompt",
                replyTo =
                    MessageReplyRef(
                        messageId = "m_prev",
                        role = MessageRole.ASSISTANT,
                        preview = "Earlier answer",
                    ),
            )
        var submittedText: String? = null
        var submittedReplyId: String? = "unset"

        restorationTester.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                EditMessageOverlayContent(
                    message = message,
                    agentLabel = "Claude",
                    isConnected = true,
                    attachments = null,
                    onSubmit = { editedText, replyToMessageId ->
                        submittedText = editedText
                        submittedReplyId = replyToMessageId
                        Result.success(Unit)
                    },
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithTag("edit_message_reply_strip").assertIsDisplayed()
        composeRule.onNodeWithTag("edit_message_clear_reply").performClick()
        composeRule.onNodeWithTag("edit_message_reply_strip").assertDoesNotExist()
        composeRule.onNodeWithTag("edit_message_input").performTextReplacement("Edited after pause")

        restorationTester.emulateSavedInstanceStateRestore()

        composeRule.onNodeWithTag("edit_message_reply_strip").assertDoesNotExist()
        composeRule.onNodeWithText("Edited after pause").assertIsDisplayed()

        composeRule.onNodeWithTag("edit_message_send").performClick()
        composeRule.waitForIdle()
        assertEquals("Edited after pause", submittedText)
        assertEquals(null, submittedReplyId)
    }

    @Test
    fun ptyTerminalWorkspaceRestoresFontSizeAndReattachesFreshSession() {
        val restorationTester = StateRestorationTester(composeRule)
        var activeTab by mutableStateOf(sampleTab("tab_pty_restore", isPty = true))
        val otherPtyTab = sampleTab("tab_pty_other", isPty = true)
        // Use unconfigured ConnectionConfig so Robolectric does not load libghostty_vt_jni.so
        // inside its SandboxClassLoader (which would block plain-JUnit VT fuzz tests in this JVM).
        val config = ConnectionConfig()
        val unusedSocketClient =
            object : PtySocketClient {
                override fun openPtySocket(
                    request: PtyConnectRequest,
                    listener: WebSocketListener,
                ): WebSocket = error("Should not open WebSocket without configured connection")
            }

        val firstSession =
            PtyTabSession(
                tabId = activeTab.id,
                initialConfig = config,
                initialPalette = TerminalThemePalette.Dark,
                socketClient = unusedSocketClient,
                ioDispatcher = Dispatchers.IO,
            )
        var session = firstSession

        try {
            restorationTester.setContent {
                AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                    PtyTerminalWorkspace(
                        tab = activeTab,
                        session = session,
                        palette = TerminalThemePalette.Dark,
                        onShowMessage = {},
                    )
                }
            }
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("pty_key_zoom_in").performScrollTo()
            composeRule.onNodeWithTag("pty_key_font_size").assertTextEquals("13sp")

            composeRule.onNodeWithTag("pty_key_zoom_in").performClick()
            composeRule.onNodeWithTag("pty_key_zoom_in").performClick()
            composeRule.waitForIdle()

            val zoomedSp = "15sp"
            composeRule.onNodeWithTag("pty_key_font_size").assertTextEquals(zoomedSp)

            // Replace session instance to simulate process death recreating PtySessionManager.
            firstSession.close()
            session =
                PtyTabSession(
                    tabId = activeTab.id,
                    initialConfig = config,
                    initialPalette = TerminalThemePalette.Dark,
                    socketClient = unusedSocketClient,
                    ioDispatcher = Dispatchers.IO,
                )

            restorationTester.emulateSavedInstanceStateRestore()
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("pty_key_font_size").assertTextEquals(zoomedSp)
            assertNotSame(firstSession, session)
            assertNotNull(session.uiState.value)

            // Switching to a different PTY tab must reset font size back to default.
            activeTab = otherPtyTab
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("pty_key_font_size").assertTextEquals("13sp")
        } finally {
            session.close()
        }
    }

    @Test
    fun chatScreenRestoresScrollPositionForSameTabAndIsolatesDifferentTab() {
        val restorationTester = StateRestorationTester(composeRule)
        val tabA = sampleTab("tab_scroll_a")
        val tabB = sampleTab("tab_scroll_b")
        val messagesA =
            (1..40).map { idx ->
                ChatMessage(
                    id = "m_a_$idx",
                    tabId = tabA.id,
                    role = if (idx % 2 == 1) MessageRole.USER else MessageRole.ASSISTANT,
                    text = "Tab A message $idx with enough text to occupy vertical feed height.",
                    status = MessageStatus.COMPLETE,
                )
            }
        val messagesB =
            (1..40).map { idx ->
                ChatMessage(
                    id = "m_b_$idx",
                    tabId = tabB.id,
                    role = if (idx % 2 == 1) MessageRole.USER else MessageRole.ASSISTANT,
                    text = "Tab B message $idx distinct content.",
                    status = MessageStatus.COMPLETE,
                )
            }
        var activeTab by mutableStateOf(tabA)
        var activeMessages by mutableStateOf(messagesA)

        restorationTester.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                ChatWorkspace(
                    tab = activeTab,
                    messages = activeMessages,
                    isLoading = false,
                    isConnected = true,
                )
            }
        }
        composeRule.waitForIdle()

        // Scroll up to the top of tabA's message list.
        composeRule.onNodeWithTag("chat_message_list").performScrollToIndex(0)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Tab A message 1 ", substring = true).assertIsDisplayed()

        // Restore with same tabA: top scroll position must be preserved (auto-scroll does not jump
        // back to bottom on restore).
        restorationTester.emulateSavedInstanceStateRestore()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Tab A message 1 ", substring = true).assertIsDisplayed()

        // Switching to a different tabB must NOT inherit tabA's scroll-to-top state.
        activeTab = tabB
        activeMessages = messagesB
        composeRule.waitForIdle()
        assertTrue(
            composeRule.onAllNodesWithTextSafe("Tab B message 40").isNotEmpty(),
        )
    }

    private fun androidx.compose.ui.test.junit4.ComposeTestRule.onAllNodesWithTextSafe(
        text: String,
    ) = onAllNodes(androidx.compose.ui.test.hasText(text, substring = true)).fetchSemanticsNodes()
}
