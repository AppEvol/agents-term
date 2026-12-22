package com.appevol.agentsterm.sync

import androidx.compose.ui.graphics.Color
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.DeleteTabResponse
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.MAX_CLOSED_TABS
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.ShellMode
import com.appevol.agentsterm.data.TabMessagesResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.ToolCallStatus
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.settings.ConnectionSettings
import com.appevol.agentsterm.data.toClosedTabSummary
import com.appevol.agentsterm.markdown.MdInline
import com.appevol.agentsterm.terminal.PtyConnectRequest
import com.appevol.agentsterm.terminal.PtyConnectionState
import com.appevol.agentsterm.terminal.PtySessionManager
import com.appevol.agentsterm.terminal.PtySocketClient
import com.appevol.agentsterm.terminal.model.TerminalThemePalette
import com.appevol.agentsterm.ui.chat.ChatFeedInput
import com.appevol.agentsterm.ui.chat.ChatFeedStore
import com.appevol.agentsterm.ui.markdown.InlineTextCache
import com.appevol.agentsterm.ui.markdown.InlineTextStyle
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM resource-leak soak tests covering Android repository state maps, tool-call detail caches,
 * Markdown/feed LRU caches, and [PtySessionManager] (including native `libghostty-vt` sessions and
 * WebSocket lifecycles) across 150+ tab open/stream/close cycles.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ResourceLeakSoakTest {

    private val testConfig = ConnectionConfig(host = "127.0.0.1", port = 7501, token = "tok_soak")

    private class InMemorySettings(private var connection: ConnectionConfig) : ConnectionSettings {
        private var lastTabId: String? = null
        private val lastCwdByHost = mutableMapOf<String, String>()

        override fun loadConnection(): ConnectionConfig = connection

        override fun saveConnection(config: ConnectionConfig) {
            connection = config
        }

        override fun loadLastTabId(): String? = lastTabId

        override fun saveLastTabId(tabId: String?) {
            lastTabId = tabId
        }

        override fun loadLastCwd(host: String): String? = lastCwdByHost[host.trim().lowercase()]

        override fun saveLastCwd(host: String, cwd: String?) {
            val key = host.trim().lowercase()
            if (cwd.isNullOrBlank()) lastCwdByHost.remove(key) else lastCwdByHost[key] = cwd.trim()
        }
    }

    private class TrackedWebSocket(
        private val onOpenCb: () -> Unit,
        private val onEventCb: (WsServerEvent) -> Unit,
        private val onClosedCb: (String?, Int?) -> Unit,
    ) : WebSocket {
        private val ended = AtomicBoolean(false)

        val isEnded: Boolean
            get() = ended.get()

        fun emitOpen() = onOpenCb()

        fun emitEvent(envelope: WsServerEvent) = onEventCb(envelope)

        fun emitDropped() {
            if (ended.compareAndSet(false, true)) {
                onClosedCb("network_drop", null)
            }
        }

        override fun request(): Request = Request.Builder().url("http://127.0.0.1:7501/ws").build()

        override fun queueSize(): Long = 0L

        override fun send(text: String): Boolean = !ended.get()

        override fun send(bytes: ByteString): Boolean = !ended.get()

        override fun close(code: Int, reason: String?): Boolean {
            ended.set(true)
            return true
        }

        override fun cancel() {
            if (ended.compareAndSet(false, true)) {
                onClosedCb("Canceled", null)
            }
        }
    }

    private class SoakApiClient : AgentsTermApiClient() {
        val sockets = mutableListOf<TrackedWebSocket>()
        var failToolDetails = false

        override suspend fun markRead(config: ConnectionConfig, tabId: String) = Unit

        override fun openWebSocket(
            config: ConnectionConfig,
            onOpen: () -> Unit,
            onEvent: (WsServerEvent) -> Unit,
            onClosed: (String?, Int?) -> Unit,
        ): WebSocket {
            val ws = TrackedWebSocket(onOpen, onEvent, onClosed)
            sockets.add(ws)
            return ws
        }

        override suspend fun getTabMessages(
            config: ConnectionConfig,
            tabId: String,
            afterSeq: Long?,
            before: String?,
            limit: Int?,
        ): TabMessagesResponse =
            TabMessagesResponse(
                tab =
                    TabRecord(
                        id = tabId,
                        title = "Tab $tabId",
                        agent = AgentKind.Claude,
                        cwd = "/tmp",
                    ),
                messages = emptyList(),
            )

        override suspend fun deleteTab(config: ConnectionConfig, tabId: String): DeleteTabResponse {
            val closed =
                TabRecord(
                    id = tabId,
                    title = "Tab $tabId",
                    agent = AgentKind.Claude,
                    cwd = "/tmp",
                    status = TabStatus.IDLE,
                    closedAt = System.currentTimeMillis(),
                )
            return DeleteTabResponse(
                ok = true,
                closedTab = closed.toClosedTabSummary(),
                prunedTabIds = emptyList(),
            )
        }

        override suspend fun getToolCallDetails(
            config: ConnectionConfig,
            tabId: String,
            messageId: String,
            toolCallId: String,
        ): ToolCallItem {
            if (failToolDetails) {
                throw IOException("simulated tool-detail failure for $toolCallId")
            }
            return ToolCallItem(
                id = toolCallId,
                name = "Bash",
                status = ToolCallStatus.DONE,
                inputJson = "{\"command\":\"echo $toolCallId\"}",
                output = "ok-$toolCallId",
            )
        }
    }

    private class FakePtySocket(
        private val url: String,
        private val listener: WebSocketListener,
    ) : WebSocket {
        private val ended = AtomicBoolean(false)

        val isEnded: Boolean
            get() = ended.get()

        fun openAndStream(sessionId: String, payloadText: String) {
            val req = request()
            val response =
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(101)
                    .message("Switching Protocols")
                    .build()
            listener.onOpen(this, response)
            val bytes = payloadText.encodeToByteArray()
            val nextSeq = bytes.size.toLong()
            listener.onMessage(
                this,
                """{"type":"ready","sessionId":"$sessionId","cols":80,"rows":24,""" +
                    """"baseSeq":0,"nextSeq":$nextSeq,"replayFrom":0,"truncated":false,"running":true}""",
            )
            val buf = ByteBuffer.allocate(8 + bytes.size).order(ByteOrder.BIG_ENDIAN)
            buf.putLong(0L)
            buf.put(bytes)
            listener.onMessage(this, buf.array().toByteString())
            listener.onMessage(this, """{"type":"replay_end","seq":$nextSeq}""")
        }

        override fun request(): Request = Request.Builder().url(url).build()

        override fun queueSize(): Long = 0L

        override fun send(text: String): Boolean = !ended.get()

        override fun send(bytes: ByteString): Boolean = !ended.get()

        override fun close(code: Int, reason: String?): Boolean {
            ended.set(true)
            return true
        }

        override fun cancel() {
            ended.set(true)
        }
    }

    private class TrackingPtySocketClient : PtySocketClient {
        val sockets = CopyOnWriteArrayList<FakePtySocket>()

        override fun openPtySocket(
            request: PtyConnectRequest,
            listener: WebSocketListener,
        ): WebSocket {
            val url =
                "http://${request.config.host}:${request.config.port}/api/tabs/${request.tabId}/pty"
            val ws = FakePtySocket(url, listener)
            sockets.add(ws)
            ws.openAndStream(
                sessionId = "sess_${request.tabId}",
                payloadText = "soak output for ${request.tabId}\r\n",
            )
            return ws
        }
    }

    @Test
    fun repositoryAndToolDetailsSoakBoundsStateAndJobsAcrossTabAndSnapshotChurn() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = SoakApiClient()
        val repo =
            AgentsTermRepository(
                api = api,
                settings = InMemorySettings(testConfig),
                ioDispatcher = dispatcher,
            )

        repo.connect(testConfig)
        var activeWs = api.sockets.last()
        activeWs.emitOpen()
        activeWs.emitEvent(WsServerEvent.Snapshot(tabs = emptyList()))
        runCurrent()

        // Exercise 160 tabs: mix live tab_deleted events and offline snapshot pruning (tabs deleted
        // while disconnected), plus streaming deltas, artifacts, and tool-call detail loads.
        val totalCycles = 160
        for (i in 1..totalCycles) {
            val tabId = "tab_soak_$i"
            val msgId = "msg_soak_$i"
            val toolId = "tc_soak_$i"
            val tab =
                TabRecord(id = tabId, title = "Soak $i", agent = AgentKind.Claude, cwd = "/tmp")

            activeWs.emitEvent(WsServerEvent.TabCreated(tab = tab))
            activeWs.emitEvent(
                WsServerEvent.MessageCreated(
                    tabId = tabId,
                    message =
                        ChatMessage(
                            id = msgId,
                            tabId = tabId,
                            role = MessageRole.ASSISTANT,
                            text = "Start $i ",
                            status = MessageStatus.STREAMING,
                        ),
                ),
            )
            activeWs.emitEvent(
                WsServerEvent.MessageDelta(
                    tabId = tabId,
                    messageId = msgId,
                    textDelta = "chunk-$i ",
                ),
            )
            activeWs.emitEvent(
                WsServerEvent.ArtifactCreated(
                    tabId = tabId,
                    artifact =
                        HtmlArtifact(
                            id = "art_$i",
                            tabId = tabId,
                            messageId = msgId,
                            title = "Artifact $i",
                            createdAt = i.toLong(),
                        ),
                ),
            )
            api.failToolDetails = (i % 3 == 0)
            repo.loadToolCallDetails(tabId = tabId, messageId = msgId, toolCallId = toolId)
            advanceTimeBy(100L)
            runCurrent()

            if (i % 4 == 0) {
                // Simulate disconnect + reconnect where the tab was deleted while offline.
                activeWs.emitDropped()
                advanceTimeBy(2_000L)
                runCurrent()
                activeWs = api.sockets.last()
                activeWs.emitOpen()
                activeWs.emitEvent(
                    WsServerEvent.Snapshot(
                        tabs = emptyList(),
                        closedTabs = emptyList(),
                    ),
                )
            } else {
                activeWs.emitEvent(
                    WsServerEvent.TabDeleted(
                        tabId = tabId,
                        closedTab = tab.copy(closedAt = i * 1_000L).toClosedTabSummary(),
                    ),
                )
            }
            runCurrent()
        }

        val state = repo.snapshotState()
        assertEquals("tabStoreCount leaked evicted TabStores", 0, repo.tabStoreCount)
        for (i in 1..totalCycles) {
            assertNull("TabStore leaked for tab_soak_$i", repo.tabStore("tab_soak_$i"))
        }
        assertTrue("tabs should be empty, had ${state.tabs.size}", state.tabs.isEmpty())
        assertTrue(
            "closedTabs exceeded cap: ${state.closedTabs.size}",
            state.closedTabs.size <= MAX_CLOSED_TABS,
        )
        assertTrue(
            "messagesByTab leaked ${state.messagesByTab.size} entries",
            state.messagesByTab.isEmpty(),
        )
        assertTrue(
            "artifactsByTab leaked ${state.artifactsByTab.size} entries",
            state.artifactsByTab.isEmpty(),
        )
        assertTrue("loadingTabIds leaked", state.loadingTabIds.isEmpty())
        assertTrue("loadingOlderTabIds leaked", state.loadingOlderTabIds.isEmpty())
        assertTrue("syncedTabIds leaked", state.syncedTabIds.isEmpty())
        assertTrue("hasMoreBeforeByTab leaked", state.hasMoreBeforeByTab.isEmpty())
        assertTrue("historyErrorByTab leaked", state.historyErrorByTab.isEmpty())
        assertTrue("olderPageErrorByTab leaked", state.olderPageErrorByTab.isEmpty())
        assertTrue(
            "toolCallDetails leaked ${repo.toolCallDetails.value.size} entries",
            repo.toolCallDetails.value.isEmpty(),
        )

        // Also verify repeated tool-detail errors on a live tab never exceed the 120-entry LRU cap.
        val liveTab =
            TabRecord(id = "tab_err_cap", title = "ErrCap", agent = AgentKind.Claude, cwd = "/tmp")
        activeWs.emitEvent(WsServerEvent.TabCreated(tab = liveTab))
        api.failToolDetails = true
        for (i in 1..150) {
            repo.loadToolCallDetails(tabId = liveTab.id, messageId = "m_err", toolCallId = "tc_$i")
        }
        runCurrent()
        val errDetails = repo.toolCallDetails.value
        assertTrue(
            "toolCallDetails error entries exceeded 120-entry cap: ${errDetails.size}",
            errDetails.size <= 120,
        )
        assertTrue(errDetails.values.all { it is ToolCallDetailState.Error })

        // Disconnect and confirm every opened socket is closed/cancelled and no jobs linger.
        repo.disconnect()
        advanceUntilIdle()
        assertTrue("expected multiple reconnect sockets", api.sockets.size > 1)
        assertTrue(
            "leaked open WebSocket(s): ${api.sockets.count { !it.isEnded }}",
            api.sockets.all { it.isEnded },
        )
    }

    @Test
    fun markdownAndFeedCacheSoakBoundsEntriesAndCancelsWorkersAcross150Tabs() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val feedStore =
            ChatFeedStore(
                scope = this,
                parseDispatcher = dispatcher,
                syncThresholdChars = 64,
                streamingSyncThresholdChars = 32,
            )
        val inlineStyle =
            InlineTextStyle(
                codeColor = Color.Cyan,
                linkColor = Color.Blue,
            )

        // Churn 150 distinct tabs through streaming markdown + feed items + inline cache builds.
        for (i in 1..150) {
            val tabId = "tab_md_$i"
            val tab = TabRecord(id = tabId, title = "MD $i", agent = AgentKind.Claude, cwd = "/tmp")
            val entry = feedStore.entryFor(tabId)
            val msgId = "msg_md_$i"
            val text = buildString {
                append("## Heading $i\n\n")
                append("Paragraph with `inline_code_$i` and **bold**.\n\n")
                append("```kotlin\nfun soak$i() = println($i)\n```\n")
            }
            val msg =
                ChatMessage(
                    id = msgId,
                    tabId = tabId,
                    role = MessageRole.ASSISTANT,
                    text = text,
                    status = MessageStatus.STREAMING,
                )
            val items =
                entry.pipeline
                    .update(ChatFeedInput.fromTab(tab = tab, messages = listOf(msg)))
                    .items
            assertTrue("expected rendered feed items for $tabId", items.isNotEmpty())
            entry.renderCache.inlineTextCache.getOrBuild(
                content = listOf(MdInline.Text("Run "), MdInline.Code("cmd_$i")),
                style = inlineStyle,
            )
            // LRU cap must hold continuously throughout the soak.
            assertTrue(
                "ChatFeedStore exceeded 6-tab LRU cap: ${feedStore.cachedTabCount}",
                feedStore.cachedTabCount <= 6,
            )
        }
        advanceUntilIdle()

        // Churn > DEFAULT_MAX_ENTRIES inline builds inside a single tab and assert bounded size.
        val heavyEntry = feedStore.entryFor("tab_inline_heavy")
        for (i in 1..(InlineTextCache.DEFAULT_MAX_ENTRIES + 250)) {
            heavyEntry.renderCache.inlineTextCache.getOrBuild(
                content = listOf(MdInline.Text("Line $i "), MdInline.Code("k_$i")),
                style = inlineStyle,
            )
        }
        assertTrue(
            "InlineTextCache exceeded DEFAULT_MAX_ENTRIES: ${heavyEntry.renderCache.inlineTextCache.entryCount}",
            heavyEntry.renderCache.inlineTextCache.entryCount <=
                InlineTextCache.DEFAULT_MAX_ENTRIES,
        )

        // Churn 150 distinct messages in one tab and verify update() evicts inactive messages.
        val singleTab =
            TabRecord(
                id = "tab_inline_heavy",
                title = "Heavy",
                agent = AgentKind.Claude,
                cwd = "/tmp",
            )
        var lastMsg: ChatMessage? = null
        for (i in 1..150) {
            val msg =
                ChatMessage(
                    id = "m_single_$i",
                    tabId = singleTab.id,
                    role = MessageRole.ASSISTANT,
                    text = "Reply $i with `code_$i`",
                    status = MessageStatus.COMPLETE,
                )
            heavyEntry.pipeline.update(
                ChatFeedInput.fromTab(tab = singleTab, messages = listOf(msg)),
            )
            lastMsg = msg
        }
        assertEquals(1, heavyEntry.pipeline.feedItemCache.cachedMessageCount)
        assertTrue(heavyEntry.pipeline.feedItemCache.containsMessage(lastMsg!!.id))

        // Evict all tabs and verify zero cached tabs or active parse coroutines remain.
        feedStore.retainTabs(emptySet())
        advanceUntilIdle()
        assertEquals(0, feedStore.cachedTabCount)
    }

    @Test
    fun ptySessionManagerSoakClosesSessionsAndWebSocketsAcross150Tabs() = runTest {
        val socketClient = TrackingPtySocketClient()
        val manager = PtySessionManager(socketClient = socketClient)
        val chromeState =
            MutableStateFlow(
                WorkspaceChromeState(
                    config = testConfig,
                    connectionState = ConnectionState.CONNECTED,
                    tabs = emptyList(),
                ),
            )
        val observerScope =
            kotlinx.coroutines.CoroutineScope(
                kotlinx.coroutines.SupervisorJob() + StandardTestDispatcher(testScheduler),
            )
        manager.observeWorkspace(observerScope, chromeState)
        runCurrent()

        try {
            // 150 PTY tabs opened in batches of 5, streamed via libghostty-vt, resized, and pruned.
            val batchSize = 5
            val batches = 30
            for (batch in 0 until batches) {
                val batchTabs =
                    (0 until batchSize).map { offset ->
                        val id = "tab_pty_${batch * batchSize + offset}"
                        TabRecord(
                            id = id,
                            title = "PTY $id",
                            agent = AgentKind.Shell,
                            shellMode = ShellMode.PTY,
                            cwd = "/tmp",
                        )
                    }
                chromeState.value = chromeState.value.copy(tabs = batchTabs)
                runCurrent()

                val sessions = batchTabs.map { tab ->
                    manager
                        .getOrCreate(
                            tabId = tab.id,
                            config = testConfig,
                            palette = TerminalThemePalette.Dark,
                        )
                        .also { session ->
                            session.resize(cols = 80, rows = 24)
                            session.connect()
                        }
                }
                assertEquals(batchSize, manager.sessionCount)
                for (session in sessions) {
                    assertEquals(
                        PtyConnectionState.CONNECTED,
                        session.uiState.value.connectionState,
                    )
                }

                // Alternate closing via workspace tab pruning vs. explicit remove().
                if (batch % 2 == 0) {
                    chromeState.value = chromeState.value.copy(tabs = emptyList())
                    runCurrent()
                } else {
                    for (tab in batchTabs) {
                        manager.remove(tab.id)
                    }
                }
                assertEquals(0, manager.sessionCount)
            }

            assertEquals(150, socketClient.sockets.size)
            assertTrue(
                "leaked open PTY WebSocket(s): ${socketClient.sockets.count { !it.isEnded }}",
                socketClient.sockets.all { it.isEnded },
            )
        } finally {
            manager.closeAll()
            observerScope.cancel()
        }
    }

    @Test
    fun reconnectWatchdogAndTabSwitchSoakLeaksZeroWatchdogTimers() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = SoakApiClient()
        val recorder = com.appevol.agentsterm.data.debug.DebugRecorder()
        val repo =
            AgentsTermRepository(
                api = api,
                settings = InMemorySettings(testConfig),
                debugRecorder = recorder,
                ioDispatcher = dispatcher,
                syncWatchdogTimeoutMs = 8_000L,
                reconnectRandomUnit = { 0.5 },
            )
        try {
            repo.connect(testConfig)
            runCurrent()
            for (cycle in 1..60) {
                val tabA =
                    TabRecord(
                        id = "tab_wd_a_$cycle",
                        title = "A$cycle",
                        agent = AgentKind.Claude,
                        cwd = "/tmp",
                    )
                val tabB =
                    TabRecord(
                        id = "tab_wd_b_$cycle",
                        title = "B$cycle",
                        agent = AgentKind.Claude,
                        cwd = "/tmp",
                    )
                val ws = api.sockets.last()
                ws.emitOpen()
                ws.emitEvent(
                    WsServerEvent.Snapshot(
                        tabs = listOf(tabA, tabB),
                        streamEpoch = "ep_$cycle",
                    ),
                )
                runCurrent()
                repo.selectTab(tabA.id)
                advanceTimeBy(1_000L)
                repo.selectTab(tabB.id)
                advanceTimeBy(1_000L)
                ws.emitDropped()
                advanceTimeBy(300L)
                runCurrent()
            }

            // Disconnect and advance well past the max 30s watchdog cap: zero stale watchdog
            // timers may fire or open sockets after disconnect.
            val socketsAtDisconnect = api.sockets.size
            repo.disconnect()
            advanceTimeBy(120_000L)
            runCurrent()

            assertEquals(socketsAtDisconnect, api.sockets.size)
            assertTrue(
                "Expected zero leaked watchdog timeouts after disconnect/tab-switch soak",
                recorder.snapshot().none { it.event == "tab_sync_watchdog_timeout" },
            )
            assertTrue(
                "leaked open WebSocket(s): ${api.sockets.count { !it.isEnded }}",
                api.sockets.all { it.isEnded },
            )
        } finally {
            repo.close()
        }
    }
}
