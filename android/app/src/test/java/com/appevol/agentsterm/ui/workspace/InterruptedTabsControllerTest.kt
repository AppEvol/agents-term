package com.appevol.agentsterm.ui.workspace

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageSkillInput
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.QueuedMessage
import com.appevol.agentsterm.data.SendMessageResponse
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.TabMessagesResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.UpdateTabRequest
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.settings.ConnectionSettings
import com.appevol.agentsterm.sync.AgentsTermApiClient
import com.appevol.agentsterm.sync.AgentsTermRepository
import com.appevol.agentsterm.ui.settings.SettingsScreen
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp")
class InterruptedTabsControllerTest {
    @get:Rule val composeRule = createComposeRule()

    private val testConfig = ConnectionConfig(host = "100.64.0.1", port = 7501, token = "tok-123")

    private fun sampleTab(
        id: String,
        agent: AgentKind = AgentKind.Claude,
        status: TabStatus = TabStatus.IDLE,
        interruptedByRestart: Boolean = false,
        lastMessageId: String? = "msg_$id",
        queuedMessages: List<QueuedMessage> = emptyList(),
    ): TabRecord =
        TabRecord(
            id = id,
            title = "Tab $id",
            agent = agent,
            cwd = "/work",
            status = status,
            interruptedByRestart = interruptedByRestart,
            lastMessageId = lastMessageId,
            queuedMessages = queuedMessages,
        )

    private fun createConnectedRepo(
        api: RecordingApiClient,
        dispatcher: CoroutineDispatcher,
        initialTabs: List<TabRecord>,
        activeTabId: String? = initialTabs.firstOrNull()?.id,
    ): Pair<AgentsTermRepository, FakeWsHandle> {
        api.initialTabs = initialTabs
        api.initialActiveTabId = activeTabId
        val repo =
            AgentsTermRepository(
                api = api,
                settings = FakeConnectionSettings(testConfig),
                ioDispatcher = dispatcher,
                // Fake WS handles do not reply with tab_sync during 10s countdown advances.
                syncWatchdogTimeoutMs = 0L,
            )
        repo.connect(testConfig)
        val socket = api.openedSockets.last()
        socket.deliverOpen()
        socket.deliverEvent(WsServerEvent.Snapshot(tabs = initialTabs, activeTabId = activeTabId))
        return repo to socket
    }

    @Test
    fun eligibilityExcludesUserStoppedIdleWaitingShellWorkingAndQueuedTabs() {
        val eligible = sampleTab("t1", interruptedByRestart = true)
        val idleWaiting = sampleTab("t2", interruptedByRestart = false)
        val shellTab = sampleTab("t3", agent = AgentKind.Shell, interruptedByRestart = true)
        val workingTab = sampleTab("t4", status = TabStatus.WORKING, interruptedByRestart = true)
        val doneTab = sampleTab("t5", status = TabStatus.DONE, interruptedByRestart = true)
        val queuedTab =
            sampleTab(
                "t6",
                interruptedByRestart = true,
                queuedMessages = listOf(QueuedMessage(id = "q1", text = "next")),
            )

        assertTrue(eligible.isEligibleForRestartContinue())
        assertFalse(idleWaiting.isEligibleForRestartContinue())
        assertFalse(shellTab.isEligibleForRestartContinue())
        assertFalse(workingTab.isEligibleForRestartContinue())
        assertFalse(doneTab.isEligibleForRestartContinue())
        assertFalse(queuedTab.isEligibleForRestartContinue())
    }

    @Test
    fun fiveSecondCountdownAutomaticallySendsContinueOnlyToRestartInterruptedTabs() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = RecordingApiClient()
        val t1 = sampleTab("t1", interruptedByRestart = true, lastMessageId = "m1")
        val t2 = sampleTab("t2", interruptedByRestart = true, lastMessageId = "m2")
        val tIdle = sampleTab("t3", interruptedByRestart = false, lastMessageId = "m3")
        val tShell =
            sampleTab(
                "t4",
                agent = AgentKind.Shell,
                interruptedByRestart = true,
                lastMessageId = "m4",
            )
        val (repo, _) = createConnectedRepo(api, dispatcher, listOf(t1, t2, tIdle, tShell))
        val prefs = FakeInterruptedPrefs(enabled = true)
        val controller =
            InterruptedTabsController(
                repo = repo,
                loadAutoContinueEnabled = prefs::loadAutoContinueInterruptedTabs,
                saveAutoContinueEnabled = prefs::saveAutoContinueInterruptedTabs,
                scope = backgroundScope,
                countdownSeconds = 5,
                countdownTickMs = 1_000L,
            )
        runCurrent()

        assertEquals(listOf("t1", "t2"), controller.uiState.value.interruptedTabs.map { it.id })
        assertEquals(5, controller.uiState.value.countdownSecondsRemaining)
        assertTrue(api.sentMessages.isEmpty())

        advanceTimeBy(4_000L)
        runCurrent()
        assertEquals(1, controller.uiState.value.countdownSecondsRemaining)
        assertTrue(api.sentMessages.isEmpty())

        advanceTimeBy(1_000L)
        runCurrent()

        assertEquals(2, api.sentMessages.size)
        assertEquals("t1", api.sentMessages[0].tabId)
        assertEquals("continue", api.sentMessages[0].text)
        assertEquals("auto_continue:t1:m1", api.sentMessages[0].clientMutationId)
        assertEquals("t2", api.sentMessages[1].tabId)
        assertEquals("continue", api.sentMessages[1].text)
        assertEquals("auto_continue:t2:m2", api.sentMessages[1].clientMutationId)
        assertNull(controller.uiState.value.countdownSecondsRemaining)
        repo.close()
    }

    @Test
    fun cancelStopsCountdownWithoutRestartingForRemainingTabUntilNewInterruptionArrives() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val api = RecordingApiClient()
            val t1 = sampleTab("t1", interruptedByRestart = true, lastMessageId = "m1")
            val t2 = sampleTab("t2", interruptedByRestart = true, lastMessageId = "m2")
            val (repo, socket) = createConnectedRepo(api, dispatcher, listOf(t1, t2))
            val prefs = FakeInterruptedPrefs(enabled = true)
            val controller =
                InterruptedTabsController(
                    repo = repo,
                    loadAutoContinueEnabled = prefs::loadAutoContinueInterruptedTabs,
                    saveAutoContinueEnabled = prefs::saveAutoContinueInterruptedTabs,
                    scope = backgroundScope,
                    countdownSeconds = 5,
                    countdownTickMs = 1_000L,
                )
            runCurrent()
            assertEquals(5, controller.uiState.value.countdownSecondsRemaining)

            // Cancel during countdown: banner stays in manual mode and never auto-sends.
            advanceTimeBy(2_000L)
            runCurrent()
            controller.cancelAutoContinue()
            runCurrent()
            assertNull(controller.uiState.value.countdownSecondsRemaining)
            assertTrue(controller.uiState.value.isAutoContinueCancelled)
            assertEquals(2, controller.uiState.value.interruptedTabs.size)

            // User manually resumes t1: t2 must NOT restart countdown since it was cancelled.
            socket.deliverEvent(
                WsServerEvent.TabUpdated(
                    tab = t1.copy(status = TabStatus.WORKING, interruptedByRestart = false),
                ),
            )
            runCurrent()
            advanceTimeBy(10_000L)
            runCurrent()
            assertTrue(api.sentMessages.isEmpty())
            assertEquals(listOf("t2"), controller.uiState.value.interruptedTabs.map { it.id })
            assertNull(controller.uiState.value.countdownSecondsRemaining)

            // A brand-new interrupted tab t3 starts a fresh countdown and only auto-continues t3.
            val t3 = sampleTab("t3", interruptedByRestart = true, lastMessageId = "m3")
            socket.deliverEvent(WsServerEvent.TabCreated(tab = t3))
            runCurrent()
            assertEquals(5, controller.uiState.value.countdownSecondsRemaining)

            advanceTimeBy(5_000L)
            runCurrent()
            assertEquals(listOf("t3"), api.sentMessages.map { it.tabId })
            repo.close()
        }

    @Test
    fun continueNowSendsImmediatelyAndDismissClearsFlagOnDaemon() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = RecordingApiClient()
        val t1 = sampleTab("t1", interruptedByRestart = true, lastMessageId = "m1")
        val (repo, socket) = createConnectedRepo(api, dispatcher, listOf(t1))
        val prefs = FakeInterruptedPrefs(enabled = false)
        val controller =
            InterruptedTabsController(
                repo = repo,
                loadAutoContinueEnabled = prefs::loadAutoContinueInterruptedTabs,
                saveAutoContinueEnabled = prefs::saveAutoContinueInterruptedTabs,
                scope = backgroundScope,
                countdownSeconds = 5,
                countdownTickMs = 1_000L,
            )
        runCurrent()

        // Auto-continue is disabled -> no countdown, manual banner only.
        assertNull(controller.uiState.value.countdownSecondsRemaining)
        advanceTimeBy(10_000L)
        runCurrent()
        assertTrue(api.sentMessages.isEmpty())

        // Tapping Dismiss clears interruptedByRestart via PATCH.
        controller.dismissInterruptedTabs()
        runCurrent()
        assertEquals(listOf("t1" to false), api.updatedInterruptedFlags)
        assertTrue(api.sentMessages.isEmpty())

        // New interrupted tab -> manual Continue now sends immediately.
        val t2 = sampleTab("t2", interruptedByRestart = true, lastMessageId = "m2")
        socket.deliverEvent(WsServerEvent.TabCreated(tab = t2))
        runCurrent()
        controller.continueAllNow()
        runCurrent()
        assertEquals(listOf("t2"), api.sentMessages.map { it.tabId })
        assertEquals("continue", api.sentMessages.single().text)
        repo.close()
    }

    @Test
    fun leavingWorkspacePausesCountdownAndTransientFailureDoesNotLoop() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = RecordingApiClient(failNextSend = true)
        val t1 = sampleTab("t1", interruptedByRestart = true, lastMessageId = "m1")
        val (repo, _) = createConnectedRepo(api, dispatcher, listOf(t1))
        val prefs = FakeInterruptedPrefs(enabled = true)
        val visible = MutableStateFlow(false)
        val controller =
            InterruptedTabsController(
                repo = repo,
                loadAutoContinueEnabled = prefs::loadAutoContinueInterruptedTabs,
                saveAutoContinueEnabled = prefs::saveAutoContinueInterruptedTabs,
                scope = backgroundScope,
                isWorkspaceVisible = visible,
                countdownSeconds = 5,
                countdownTickMs = 1_000L,
            )
        runCurrent()

        // While on Settings (not visible), countdown does not run or send.
        assertNull(controller.uiState.value.countdownSecondsRemaining)
        advanceTimeBy(10_000L)
        runCurrent()
        assertTrue(api.sentMessages.isEmpty())

        // Returning to Workspace starts the 5s countdown.
        visible.value = true
        runCurrent()
        assertEquals(5, controller.uiState.value.countdownSecondsRemaining)

        // Countdown fires once, hits transient error, and does NOT auto-retry in a loop.
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(1, api.sendAttempts)
        assertNull(controller.uiState.value.countdownSecondsRemaining)
        assertTrue(controller.uiState.value.isAutoContinueCancelled)

        advanceTimeBy(15_000L)
        runCurrent()
        assertEquals(1, api.sendAttempts)
        repo.close()
    }

    @Test
    fun interruptedTabsBannerShowsCountdownAndManualModes() {
        var continued = 0
        var cancelled = 0
        var dismissed = 0
        val state =
            mutableStateOf(
                InterruptedTabsUiState(
                    interruptedTabs =
                        listOf(
                            sampleTab("t1", interruptedByRestart = true),
                            sampleTab("t2", interruptedByRestart = true),
                        ),
                    countdownSecondsRemaining = 4,
                    isAutoContinueEnabled = true,
                ),
            )

        composeRule.setContent {
            AgentsTermTheme {
                InterruptedTabsBanner(
                    uiState = state.value,
                    onContinueNow = { continued++ },
                    onCancelAutoContinue = { cancelled++ },
                    onDismiss = { dismissed++ },
                )
            }
        }

        composeRule.onNodeWithTag("interrupted_tabs_banner").assertIsDisplayed()
        composeRule
            .onNodeWithText("2 tabs interrupted by restart — continuing in 4s…")
            .assertIsDisplayed()
        composeRule.onNodeWithTag("banner_continue_interrupted_button").performClick()
        composeRule.onNodeWithTag("banner_cancel_auto_continue_button").performClick()
        assertEquals(1, continued)
        assertEquals(1, cancelled)

        // Switch to cancelled/manual mode: shows Continue all + Dismiss.
        state.value =
            state.value.copy(countdownSecondsRemaining = null, isAutoContinueCancelled = true)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("2 tabs interrupted by daemon restart").assertIsDisplayed()
        composeRule.onNodeWithText("Continue all").assertIsDisplayed()
        composeRule.onNodeWithTag("banner_dismiss_interrupted_button").performClick()
        assertEquals(1, dismissed)
    }

    @Test
    fun settingsScreenExposesAutoContinueInterruptedTabsSwitch() {
        var toggledTo: Boolean? = null
        composeRule.setContent {
            AgentsTermTheme {
                SettingsScreen(
                    workspaceState = WorkspaceChromeState(),
                    onBack = {},
                    onOpenVmConnection = {},
                    autoContinueInterruptedTabs = true,
                    onSetAutoContinueInterruptedTabs = { toggledTo = it },
                )
            }
        }

        composeRule.onNodeWithTag("settings_list").performScrollToKey("vm_connection")
        composeRule
            .onNodeWithTag("settings_auto_continue_interrupted_switch")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        assertEquals(false, toggledTo)
    }
}

private data class RecordedSend(
    val tabId: String,
    val text: String,
    val clientMutationId: String?,
)

private class FakeWsHandle(
    private val onOpen: () -> Unit,
    private val onEvent: (WsServerEvent) -> Unit,
) {
    val socket: WebSocket =
        object : WebSocket {
            override fun request(): Request = Request.Builder().url("http://localhost/ws").build()

            override fun queueSize(): Long = 0L

            override fun send(text: String): Boolean = true

            override fun send(bytes: ByteString): Boolean = true

            override fun close(code: Int, reason: String?): Boolean = true

            override fun cancel() = Unit
        }

    fun deliverOpen() = onOpen()

    fun deliverEvent(event: WsServerEvent) = onEvent(event)
}

private class RecordingApiClient(
    private var failNextSend: Boolean = false,
) : AgentsTermApiClient() {
    val openedSockets = CopyOnWriteArrayList<FakeWsHandle>()
    val sentMessages = mutableListOf<RecordedSend>()
    val updatedInterruptedFlags = mutableListOf<Pair<String, Boolean?>>()
    var initialTabs: List<TabRecord> = emptyList()
    var initialActiveTabId: String? = null
    var sendAttempts = 0

    override suspend fun getInfo(config: ConnectionConfig, refresh: Boolean): ServerInfo =
        ServerInfo(hostname = "test-vm", version = "0.6.0", protocolVersion = 1)

    override suspend fun getTabMessages(
        config: ConnectionConfig,
        tabId: String,
        afterSeq: Long?,
        before: String?,
        limit: Int?,
    ): TabMessagesResponse =
        TabMessagesResponse(
            tab =
                initialTabs.firstOrNull { it.id == tabId }
                    ?: TabRecord(id = tabId, title = "Tab $tabId", agent = AgentKind.Claude),
            messages = emptyList(),
            hasMore = false,
        )

    override suspend fun markRead(config: ConnectionConfig, tabId: String) = Unit

    override fun openWebSocket(
        config: ConnectionConfig,
        onOpen: () -> Unit,
        onEvent: (WsServerEvent) -> Unit,
        onClosed: (reason: String?, httpStatusCode: Int?) -> Unit,
    ): WebSocket {
        val handle = FakeWsHandle(onOpen = onOpen, onEvent = onEvent)
        openedSockets += handle
        return handle.socket
    }

    override suspend fun sendMessage(
        config: ConnectionConfig,
        tabId: String,
        text: String,
        overridePermissionMode: PermissionMode?,
        attachmentIds: List<String>,
        skills: List<MessageSkillInput>,
        clientMutationId: String?,
        replyToMessageId: String?,
    ): SendMessageResponse {
        sendAttempts += 1
        if (failNextSend) {
            failNextSend = false
            throw IOException("simulated transient failure")
        }
        sentMessages +=
            RecordedSend(tabId = tabId, text = text, clientMutationId = clientMutationId)
        val userMsg =
            ChatMessage(
                id = "u_$sendAttempts",
                tabId = tabId,
                role = MessageRole.USER,
                text = text,
                status = MessageStatus.COMPLETE,
                clientMutationId = clientMutationId,
            )
        val asstMsg =
            ChatMessage(
                id = "a_$sendAttempts",
                tabId = tabId,
                role = MessageRole.ASSISTANT,
                text = "",
                status = MessageStatus.STREAMING,
            )
        return SendMessageResponse(userMessage = userMsg, assistantMessage = asstMsg)
    }

    override suspend fun updateTab(
        config: ConnectionConfig,
        tabId: String,
        body: UpdateTabRequest,
    ): TabRecord {
        updatedInterruptedFlags += tabId to body.interruptedByRestart
        return TabRecord(
            id = tabId,
            title = "Tab $tabId",
            agent = AgentKind.Claude,
            cwd = "/work",
            interruptedByRestart = body.interruptedByRestart ?: false,
        )
    }
}

private class FakeInterruptedPrefs(
    private var enabled: Boolean = true,
) {
    fun loadAutoContinueInterruptedTabs(): Boolean = enabled

    fun saveAutoContinueInterruptedTabs(enabled: Boolean) {
        this.enabled = enabled
    }
}

private class FakeConnectionSettings(
    private var config: ConnectionConfig,
) : ConnectionSettings {
    override fun loadConnection(): ConnectionConfig = config

    override fun saveConnection(config: ConnectionConfig) {
        this.config = config
    }

    override fun loadLastTabId(): String? = null

    override fun saveLastTabId(tabId: String?) = Unit
}
