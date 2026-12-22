package com.appevol.agentsterm.sync

import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageSegment
import com.appevol.agentsterm.data.MessageSegmentType
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.TabMessagesResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.TabSyncMode
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.ToolCallStatus
import com.appevol.agentsterm.data.UpdateTabRequest
import com.appevol.agentsterm.data.WorkspaceState
import com.appevol.agentsterm.data.WsClientMessage
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.applyDeltaToMessage
import com.appevol.agentsterm.data.debug.DebugRecorder
import com.appevol.agentsterm.data.debug.formatIsoUtc
import com.appevol.agentsterm.data.debug.sanitizeDebugText
import com.appevol.agentsterm.data.decodeAgentsTermJson
import com.appevol.agentsterm.data.reduceWorkspaceEvent
import com.appevol.agentsterm.data.settings.ConnectionSettings
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StreamingPerfTest {

    private class InMemorySettings(
        private var connection: ConnectionConfig = ConnectionConfig(),
    ) : ConnectionSettings {
        private var lastTabId: String? = null

        override fun loadConnection(): ConnectionConfig = connection

        override fun saveConnection(config: ConnectionConfig) {
            connection = config
        }

        override fun loadLastTabId(): String? = lastTabId

        override fun saveLastTabId(tabId: String?) {
            lastTabId = tabId
        }

        override fun loadLastCwd(host: String): String? = null

        override fun saveLastCwd(host: String, cwd: String?) = Unit
    }

    private class FakeWebSocket(
        private val onOpenCb: () -> Unit,
        private val onEventCb: (WsServerEvent) -> Unit,
        private val onSubscribe: (FakeWebSocket, WsClientMessage.TabSubscribe) -> Unit =
            { ws, req ->
                ws.emitEvent(
                    WsServerEvent.TabSync(
                        tabId = req.tabId,
                        tab = ws.tabFor(req.tabId),
                        mode = TabSyncMode.UP_TO_DATE,
                        syncId = req.syncId,
                        seq = req.afterSeq ?: 0L,
                        streamEpoch = "perf_ep",
                    ),
                )
            },
    ) : WebSocket {
        private val knownTabs = mutableMapOf<String, TabRecord>()

        fun tabFor(tabId: String): TabRecord =
            knownTabs[tabId]
                ?: TabRecord(id = tabId, title = tabId, agent = AgentKind.Agy, cwd = "/tmp")

        fun emitOpen() = onOpenCb()

        fun emitEvent(env: WsServerEvent) {
            when (env) {
                is WsServerEvent.Snapshot -> env.tabs.forEach { knownTabs[it.id] = it }
                is WsServerEvent.TabCreated -> knownTabs[env.tab.id] = env.tab
                is WsServerEvent.TabUpdated -> knownTabs[env.tab.id] = env.tab
                else -> Unit
            }
            onEventCb(env)
        }

        override fun request(): Request = Request.Builder().url("http://127.0.0.1:7501/ws").build()

        override fun queueSize(): Long = 0L

        override fun send(text: String): Boolean {
            val parsed = runCatching { decodeAgentsTermJson<WsClientMessage>(text) }.getOrNull()
            if (parsed is WsClientMessage.TabSubscribe) {
                onSubscribe(this, parsed)
            }
            return true
        }

        override fun send(bytes: ByteString): Boolean = true

        override fun close(code: Int, reason: String?): Boolean = true

        override fun cancel() = Unit
    }

    private class FakeApi(
        private val tabMessages: Map<String, List<ChatMessage>> = emptyMap(),
    ) : AgentsTermApiClient() {
        val sockets = mutableListOf<FakeWebSocket>()
        var getMessagesEnabled = false

        override suspend fun markRead(config: ConnectionConfig, tabId: String) = Unit

        override suspend fun updateTab(
            config: ConnectionConfig,
            tabId: String,
            body: UpdateTabRequest,
        ): TabRecord =
            TabRecord(
                id = tabId,
                title = body.title ?: tabId,
                agent = AgentKind.Agy,
                cwd = body.cwd ?: "/tmp",
                status = body.status ?: TabStatus.IDLE,
                pinned = body.pinned ?: false,
            )

        override suspend fun getTabMessages(
            config: ConnectionConfig,
            tabId: String,
            afterSeq: Long?,
            before: String?,
            limit: Int?,
        ): TabMessagesResponse {
            if (!getMessagesEnabled) {
                error("refresh disabled in test")
            }
            return TabMessagesResponse(
                tab = TabRecord(id = tabId, title = tabId, agent = AgentKind.Agy, cwd = "/tmp"),
                messages = tabMessages[tabId].orEmpty(),
            )
        }

        override fun openWebSocket(
            config: ConnectionConfig,
            onOpen: () -> Unit,
            onEvent: (WsServerEvent) -> Unit,
            onClosed: (String?, Int?) -> Unit,
        ): WebSocket =
            FakeWebSocket(
                    onOpenCb = onOpen,
                    onEventCb = onEvent,
                    onSubscribe = { ws, req ->
                        val seeded = tabMessages[req.tabId]
                        if (seeded != null) {
                            ws.emitEvent(
                                WsServerEvent.TabSync(
                                    tabId = req.tabId,
                                    tab = ws.tabFor(req.tabId),
                                    mode = TabSyncMode.RESET,
                                    syncId = req.syncId,
                                    messages = seeded,
                                    seq = seeded.size.toLong(),
                                    streamEpoch = "perf_ep",
                                ),
                            )
                        } else {
                            ws.emitEvent(
                                WsServerEvent.TabSync(
                                    tabId = req.tabId,
                                    tab = ws.tabFor(req.tabId),
                                    mode = TabSyncMode.UP_TO_DATE,
                                    syncId = req.syncId,
                                    seq = req.afterSeq ?: 0L,
                                    streamEpoch = "perf_ep",
                                ),
                            )
                        }
                    },
                )
                .also { sockets.add(it) }
    }

    private val testConfig = ConnectionConfig(host = "127.0.0.1", port = 7501, token = "tok")

    @Test
    fun activeTabDeltasCoalesceWithLeadingAndTrailingFlush() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var nowMs = 1_000L
        val api = FakeApi()
        val repo =
            AgentsTermRepository(
                api = api,
                settings = InMemorySettings(testConfig),
                deltaFlushIntervalMs = 60L,
                clockMs = { nowMs },
                ioDispatcher = dispatcher,
            )

        val tab =
            TabRecord(
                id = "t1",
                title = "Tab 1",
                agent = AgentKind.Agy,
                cwd = "/tmp",
                status = TabStatus.WORKING,
            )
        repo.connect(testConfig)
        val socket = api.sockets.single()
        socket.emitOpen()
        socket.emitEvent(
            WsServerEvent.Snapshot(tabs = listOf(tab), activeTabId = "t1"),
        )
        socket.emitEvent(
            WsServerEvent.MessageCreated(
                tabId = "t1",
                message =
                    ChatMessage(
                        id = "m1",
                        tabId = "t1",
                        role = MessageRole.ASSISTANT,
                        text = "",
                        status = MessageStatus.STREAMING,
                    ),
            ),
        )
        runCurrent()

        val emissions = mutableListOf<String>()
        val collectJob =
            launch(dispatcher) {
                repo.activeMessages.collect { msgs ->
                    msgs.singleOrNull()?.text?.let { emissions.add(it) }
                }
            }
        runCurrent()
        emissions.clear()

        // First delta flushes immediately (leading edge).
        socket.emitEvent(
            WsServerEvent.MessageDelta(
                tabId = "t1",
                messageId = "m1",
                textDelta = "chunk0 ",
            ),
        )
        runCurrent()
        assertEquals("chunk0 ", repo.activeMessages.value.single().text)

        // Rapid burst within the 60ms window is coalesced into StringBuilder without emitting
        // state.
        for (i in 1..9) {
            nowMs += 5L
            socket.emitEvent(
                WsServerEvent.MessageDelta(
                    tabId = "t1",
                    messageId = "m1",
                    textDelta = "chunk$i ",
                ),
            )
        }
        runCurrent()
        assertEquals("chunk0 ", repo.activeMessages.value.single().text)

        // Once the 60ms throttle window elapses, all 9 buffered deltas flush in one state emission.
        nowMs += 60L
        advanceTimeBy(60L)
        runCurrent()
        val expected = (0..9).joinToString("") { "chunk$it " }
        assertEquals(expected, repo.activeMessages.value.single().text)
        assertEquals(listOf("chunk0 ", expected), emissions)

        collectJob.cancel()
    }

    @Test
    fun structuralEventFlushesBufferedDeltasBeforeApplyingToolUpdate() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var nowMs = 1_000L
        val api = FakeApi()
        val repo =
            AgentsTermRepository(
                api = api,
                settings = InMemorySettings(testConfig),
                deltaFlushIntervalMs = 60L,
                clockMs = { nowMs },
                ioDispatcher = dispatcher,
            )

        val tab =
            TabRecord(
                id = "t1",
                title = "Tab 1",
                agent = AgentKind.Agy,
                cwd = "/tmp",
                status = TabStatus.WORKING,
            )
        repo.connect(testConfig)
        val socket = api.sockets.single()
        socket.emitOpen()
        socket.emitEvent(
            WsServerEvent.Snapshot(tabs = listOf(tab), activeTabId = "t1"),
        )
        socket.emitEvent(
            WsServerEvent.MessageCreated(
                tabId = "t1",
                message =
                    ChatMessage(
                        id = "m1",
                        tabId = "t1",
                        role = MessageRole.ASSISTANT,
                        text = "",
                        status = MessageStatus.STREAMING,
                    ),
            ),
        )
        // Leading delta flushes immediately, second delta is buffered inside the 60ms window.
        socket.emitEvent(
            WsServerEvent.MessageDelta(
                tabId = "t1",
                messageId = "m1",
                textDelta = "Before ",
            ),
        )
        nowMs += 10L
        socket.emitEvent(
            WsServerEvent.MessageDelta(
                tabId = "t1",
                messageId = "m1",
                textDelta = "tool.",
            ),
        )
        // Tool call arrives before the 60ms timer fires: buffered text must be flushed first.
        socket.emitEvent(
            WsServerEvent.ToolUpdate(
                tabId = "t1",
                messageId = "m1",
                toolCall =
                    ToolCallItem(
                        id = "tc1",
                        name = "Bash",
                        inputSummary = "ls",
                        status = ToolCallStatus.RUNNING,
                    ),
            ),
        )
        nowMs += 10L
        socket.emitEvent(
            WsServerEvent.MessageDelta(
                tabId = "t1",
                messageId = "m1",
                textDelta = "\n\nAfter tool.",
            ),
        )
        nowMs += 60L
        advanceTimeBy(60L)
        runCurrent()

        val msg = repo.activeMessages.value.single()
        assertEquals("Before tool.\n\nAfter tool.", msg.text)
        assertEquals(
            listOf(
                MessageSegment(type = MessageSegmentType.TEXT, text = "Before tool."),
                MessageSegment(type = MessageSegmentType.TOOL, toolCallId = "tc1"),
                MessageSegment(type = MessageSegmentType.TEXT, text = "After tool."),
            ),
            msg.segments,
        )
    }

    @Test
    fun backgroundTabDeltasDoNotEmitWorkspaceStateUntilSelected() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val expectedText = (0 until 25).joinToString("") { "part$it " }
        val api =
            FakeApi(
                tabMessages =
                    mapOf(
                        "t2" to
                            listOf(
                                ChatMessage(
                                    id = "m2",
                                    tabId = "t2",
                                    role = MessageRole.ASSISTANT,
                                    text = expectedText,
                                    status = MessageStatus.STREAMING,
                                ),
                            ),
                    ),
            )
        val repo =
            AgentsTermRepository(
                api = api,
                settings = InMemorySettings(testConfig),
                deltaFlushIntervalMs = 60L,
                ioDispatcher = dispatcher,
            )

        val t1 =
            TabRecord(
                id = "t1",
                title = "Active",
                agent = AgentKind.Agy,
                cwd = "/tmp",
                status = TabStatus.IDLE,
            )
        val t2 =
            TabRecord(
                id = "t2",
                title = "Background",
                agent = AgentKind.Agy,
                cwd = "/tmp",
                status = TabStatus.WORKING,
            )
        repo.connect(testConfig)
        val socket = api.sockets.single()
        socket.emitOpen()
        socket.emitEvent(
            WsServerEvent.Snapshot(tabs = listOf(t1, t2), activeTabId = "t1"),
        )
        runCurrent()

        var chromeEmissions = 0
        var activeMessageEmissions = 0
        var bgTabMessageEmissions = 0
        val chromeJob = launch(dispatcher) { repo.chromeState.collect { chromeEmissions++ } }
        val activeJob =
            launch(dispatcher) { repo.activeMessages.collect { activeMessageEmissions++ } }
        val bgTabJob =
            launch(dispatcher) {
                repo.tabStore("t2")!!.messages.collect { bgTabMessageEmissions++ }
            }
        runCurrent()
        chromeEmissions = 0
        activeMessageEmissions = 0
        bgTabMessageEmissions = 0

        // Unsubscribed background tab frames are ignored with zero chrome or per-tab emissions.
        repeat(25) { i ->
            socket.emitEvent(
                WsServerEvent.MessageDelta(
                    tabId = "t2",
                    messageId = "m2",
                    textDelta = "part$i ",
                ),
            )
        }
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(0, chromeEmissions)
        assertEquals(0, activeMessageEmissions)
        assertEquals(0, bgTabMessageEmissions)

        // Switching to t2 subscribes and delivers its coalesced state via atomic tab_sync.
        repo.selectTab("t2")
        assertEquals(expectedText, repo.activeMessages.value.single().text)
        assertEquals(expectedText, repo.tabStore("t2")!!.messages.value.single().text)

        chromeJob.cancel()
        activeJob.cancel()
        bgTabJob.cancel()
    }

    @Test
    fun deltaLogAggregatorBatchesFramesAndSanitizerFastPathAvoidsAllocations() {
        var nowMs = 10_000L
        val recorder = DebugRecorder(maxEvents = 600)
        val aggregator =
            WsFrameLogAggregator(
                debugRecorder = recorder,
                flushIntervalMs = 5_000L,
                clockMs = { nowMs },
            )

        repeat(500) { i ->
            nowMs += 5L // 2.5s total, still within the 5s batch window
            aggregator.onFrame(
                WsServerEvent.MessageDelta(
                    tabId = "t${i % 3}",
                    messageId = "m1",
                    textDelta = "abcd",
                    thinkingDelta = if (i % 2 == 0) "xy" else null,
                ),
                rawText = "{}",
            )
        }
        assertEquals(0, recorder.count)

        nowMs += 3_000L // crosses 5s window on next delta
        aggregator.onFrame(
            WsServerEvent.MessageDelta(
                tabId = "t0",
                messageId = "m1",
                textDelta = "z",
            ),
            rawText = "{}",
        )
        assertEquals(1, recorder.count)
        val batch = recorder.snapshot().single()
        assertEquals("ws_frame_batch", batch.event)
        assertTrue(batch.detail.contains("frames=501"))
        assertTrue(batch.detail.contains("deltas=501"))
        assertTrue(batch.detail.contains("textChars=2001"))
        assertTrue(batch.detail.contains("thinkingChars=500"))
        assertTrue(batch.detail.contains("tabs=3"))

        // Clean strings take the zero-allocation fast path.
        val clean = "type=message_updated tab=t1 msg=m1 msgStatus=complete"
        assertSame(clean, sanitizeDebugText(clean))
        assertEquals("1970-01-01T00:00:00.000Z", formatIsoUtc(0L))
    }

    @Test
    fun tenTabStreamingEmitsZeroChromeStateUpdatesAndPreservesFinishedTabs() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var nowMs = 1_000L
        val api = FakeApi()
        val repo =
            AgentsTermRepository(
                api = api,
                settings = InMemorySettings(testConfig),
                deltaFlushIntervalMs = 60L,
                clockMs = { nowMs },
                ioDispatcher = dispatcher,
            )

        val tabs =
            (1..10).map { i ->
                TabRecord(
                    id = "t$i",
                    title = "Tab $i",
                    agent = if (i == 9) AgentKind.Shell else AgentKind.Agy,
                    cwd = "/tmp/p$i",
                    status =
                        when {
                            i == 10 -> TabStatus.WORKING
                            i <= 4 -> TabStatus.DONE
                            else -> TabStatus.IDLE
                        },
                    lastMessagePreview =
                        when {
                            i <= 4 -> "All done!"
                            i <= 8 -> "Waiting..."
                            else -> null
                        },
                )
            }
        repo.connect(testConfig)
        val socket = api.sockets.single()
        socket.emitOpen()
        socket.emitEvent(
            WsServerEvent.Snapshot(tabs = tabs, activeTabId = "t10"),
        )
        socket.emitEvent(
            WsServerEvent.MessageCreated(
                tabId = "t10",
                message =
                    ChatMessage(
                        id = "m-10",
                        tabId = "t10",
                        role = MessageRole.ASSISTANT,
                        text = "",
                        status = MessageStatus.STREAMING,
                    ),
            ),
        )
        runCurrent()

        val expectedFinished = setOf("t1", "t2", "t3", "t4")
        assertEquals(expectedFinished, repo.chromeState.value.finishedTabIds)

        var chromeEmissions = 0
        var activeMessageEmissions = 0
        val chromeJob = launch(dispatcher) { repo.chromeState.collect { chromeEmissions++ } }
        val messagesJob =
            launch(dispatcher) { repo.activeMessages.collect { activeMessageEmissions++ } }
        runCurrent()
        chromeEmissions = 0
        activeMessageEmissions = 0

        // Emit 100 streaming deltas across multiple 60ms flush windows on active working tab t10.
        repeat(100) { idx ->
            nowMs += 15L
            socket.emitEvent(
                WsServerEvent.MessageDelta(
                    tabId = "t10",
                    messageId = "m-10",
                    textDelta = "chunk-$idx ",
                ),
            )
            if (idx % 5 == 4) {
                advanceTimeBy(60L)
                runCurrent()
            }
        }
        nowMs += 60L
        advanceTimeBy(60L)
        runCurrent()

        assertEquals(0, chromeEmissions)
        assertTrue(activeMessageEmissions > 0)
        assertEquals(expectedFinished, repo.chromeState.value.finishedTabIds)
        val expectedText = (0 until 100).joinToString("") { "chunk-$it " }
        val finalMsg = repo.activeMessages.value.single()
        assertEquals(expectedText, finalMsg.text)
        assertSame(finalMsg.text, finalMsg.segments.single().text)

        chromeJob.cancel()
        messagesJob.cancel()
    }

    @Test
    fun finishedTabIdsTracksServerStatusTransitionsAccurately() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = FakeApi()
        val repo =
            AgentsTermRepository(
                api = api,
                settings = InMemorySettings(testConfig),
                deltaFlushIntervalMs = 60L,
                ioDispatcher = dispatcher,
            )

        val t1 =
            TabRecord(
                id = "t1",
                title = "Tab 1",
                agent = AgentKind.Agy,
                cwd = "/tmp",
                status = TabStatus.IDLE,
            )
        val t2 =
            TabRecord(
                id = "t2",
                title = "Tab 2",
                agent = AgentKind.Agy,
                cwd = "/tmp",
                status = TabStatus.IDLE,
            )
        val t3 =
            TabRecord(
                id = "t3",
                title = "Tab 3",
                agent = AgentKind.Shell,
                cwd = "/tmp",
                status = TabStatus.DONE,
            )
        repo.connect(testConfig)
        val socket = api.sockets.single()
        socket.emitOpen()
        socket.emitEvent(
            WsServerEvent.Snapshot(tabs = listOf(t1, t2, t3), activeTabId = "t1"),
        )
        runCurrent()
        assertEquals(emptySet<String>(), repo.chromeState.value.finishedTabIds)

        // 1. message_updated on an IDLE tab must NOT mark it finished or emit chromeState.
        var chromeEmissions = 0
        val chromeJob = launch(dispatcher) { repo.chromeState.collect { chromeEmissions++ } }
        runCurrent()
        chromeEmissions = 0
        socket.emitEvent(
            WsServerEvent.MessageUpdated(
                tabId = "t1",
                message =
                    ChatMessage(
                        id = "m1",
                        tabId = "t1",
                        role = MessageRole.ASSISTANT,
                        text = "Task complete.",
                        status = MessageStatus.COMPLETE,
                    ),
            ),
        )
        runCurrent()
        assertEquals(0, chromeEmissions)
        assertEquals(emptySet<String>(), repo.chromeState.value.finishedTabIds)
        chromeJob.cancel()

        // 2. tab_updated to status=DONE marks t1 and t2 finished.
        socket.emitEvent(WsServerEvent.TabUpdated(tab = t1.copy(status = TabStatus.DONE)))
        socket.emitEvent(WsServerEvent.TabUpdated(tab = t2.copy(status = TabStatus.DONE)))
        runCurrent()
        assertEquals(setOf("t1", "t2"), repo.chromeState.value.finishedTabIds)
        assertEquals(repo.snapshotState().finishedTabIds, repo.chromeState.value.finishedTabIds)

        // 3. Server tab_status transition back to IDLE clears t1 from finishedTabIds.
        socket.emitEvent(
            WsServerEvent.TabStatus(tabId = "t1", status = TabStatus.IDLE, statusDetail = null),
        )
        runCurrent()
        assertEquals(setOf("t2"), repo.chromeState.value.finishedTabIds)
        assertEquals(repo.snapshotState().finishedTabIds, repo.chromeState.value.finishedTabIds)

        // 4. tab_updated to WORKING and then back to DONE restores finished.
        socket.emitEvent(WsServerEvent.TabUpdated(tab = t1.copy(status = TabStatus.WORKING)))
        runCurrent()
        assertEquals(setOf("t2"), repo.chromeState.value.finishedTabIds)
        socket.emitEvent(WsServerEvent.TabUpdated(tab = t1.copy(status = TabStatus.DONE)))
        runCurrent()
        assertEquals(setOf("t1", "t2"), repo.chromeState.value.finishedTabIds)
        assertEquals(repo.snapshotState().finishedTabIds, repo.chromeState.value.finishedTabIds)

        // 5. tab_deleted removes t2 while preserving t1.
        socket.emitEvent(WsServerEvent.TabDeleted(tabId = "t2"))
        runCurrent()
        assertEquals(setOf("t1"), repo.chromeState.value.finishedTabIds)
        assertEquals(repo.snapshotState().finishedTabIds, repo.chromeState.value.finishedTabIds)
    }

    @Test
    fun pureTextStreamingSharesStringReferenceAndMultiSegmentToolInterleavingMatches() {
        // Pure-text streaming shares exact String reference between msg.text and single segment.
        var msg =
            ChatMessage(
                id = "m1",
                tabId = "t1",
                role = MessageRole.ASSISTANT,
                text = "",
                status = MessageStatus.STREAMING,
            )
        repeat(25) { idx ->
            msg =
                applyDeltaToMessage(
                    msg = msg,
                    textDelta = StringBuilder("segment-$idx "),
                    thinkingDelta = if (idx % 5 == 0) StringBuilder("think-$idx ") else null,
                )
            assertSame(msg.text, msg.segments.single().text)
        }
        assertEquals((0 until 25).joinToString("") { "segment-$it " }, msg.text)
        assertEquals("think-0 think-5 think-10 think-15 think-20 ", msg.thinking)

        // Also verify reduceWorkspaceEvent(MessageDelta) shares exact reference and handles
        // multi-segment tool interleaving.
        val tab =
            TabRecord(
                id = "t1",
                title = "Tab 1",
                agent = AgentKind.Agy,
                cwd = "/tmp",
                status = TabStatus.WORKING,
            )
        var state =
            WorkspaceState(
                tabs = listOf(tab),
                selectedTabId = "t1",
                messagesByTab =
                    mapOf(
                        "t1" to
                            listOf(
                                ChatMessage(
                                    id = "m2",
                                    tabId = "t1",
                                    role = MessageRole.ASSISTANT,
                                    text = "",
                                    status = MessageStatus.STREAMING,
                                ),
                            ),
                    ),
            )
        state =
            reduceWorkspaceEvent(
                state,
                WsServerEvent.MessageDelta(
                    tabId = "t1",
                    messageId = "m2",
                    textDelta = "Intro ",
                ),
            )
        state =
            reduceWorkspaceEvent(
                state,
                WsServerEvent.MessageDelta(
                    tabId = "t1",
                    messageId = "m2",
                    textDelta = "text.",
                ),
            )
        val beforeTool = state.activeMessages.single()
        assertEquals("Intro text.", beforeTool.text)
        assertSame(beforeTool.text, beforeTool.segments.single().text)

        state =
            reduceWorkspaceEvent(
                state,
                WsServerEvent.ToolUpdate(
                    tabId = "t1",
                    messageId = "m2",
                    toolCall =
                        ToolCallItem(id = "tc1", name = "Bash", status = ToolCallStatus.DONE),
                ),
            )
        state =
            reduceWorkspaceEvent(
                state,
                WsServerEvent.MessageDelta(
                    tabId = "t1",
                    messageId = "m2",
                    textDelta = "\n\nMiddle ",
                ),
            )
        state =
            reduceWorkspaceEvent(
                state,
                WsServerEvent.MessageDelta(
                    tabId = "t1",
                    messageId = "m2",
                    textDelta = "body.",
                ),
            )
        state =
            reduceWorkspaceEvent(
                state,
                WsServerEvent.ToolUpdate(
                    tabId = "t1",
                    messageId = "m2",
                    toolCall =
                        ToolCallItem(id = "tc2", name = "Read", status = ToolCallStatus.DONE),
                ),
            )
        state =
            reduceWorkspaceEvent(
                state,
                WsServerEvent.MessageDelta(
                    tabId = "t1",
                    messageId = "m2",
                    textDelta = "\r\nFinal.",
                ),
            )

        val interleaved = state.activeMessages.single()
        assertEquals("Intro text.\n\nMiddle body.\r\nFinal.", interleaved.text)
        assertEquals(
            listOf(
                MessageSegment(type = MessageSegmentType.TEXT, text = "Intro text."),
                MessageSegment(type = MessageSegmentType.TOOL, toolCallId = "tc1"),
                MessageSegment(type = MessageSegmentType.TEXT, text = "Middle body."),
                MessageSegment(type = MessageSegmentType.TOOL, toolCallId = "tc2"),
                MessageSegment(type = MessageSegmentType.TEXT, text = "Final."),
            ),
            interleaved.segments,
        )
    }

    @Test
    fun liveMessageDeltasFlushThroughPendingDeltaBufferWithoutChromeEmissions() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var nowMs = 5_000L
        val api = FakeApi()
        val repo =
            AgentsTermRepository(
                api = api,
                settings = InMemorySettings(testConfig),
                deltaFlushIntervalMs = 60L,
                clockMs = { nowMs },
                ioDispatcher = dispatcher,
            )
        val tab =
            TabRecord(
                id = "t1",
                title = "Bench",
                agent = AgentKind.Agy,
                cwd = "/tmp",
                status = TabStatus.WORKING,
                seq = 1L,
            )
        val streamingMsg =
            ChatMessage(
                id = "m1",
                tabId = "t1",
                role = MessageRole.ASSISTANT,
                text = "",
                status = MessageStatus.STREAMING,
            )
        repo.connect(testConfig)
        val socket = api.sockets.single()
        socket.emitOpen()
        socket.emitEvent(
            WsServerEvent.Snapshot(
                tabs = listOf(tab),
                activeTabId = "t1",
                streamEpoch = "epoch-1",
            ),
        )
        socket.emitEvent(
            WsServerEvent.TabSync(
                tabId = "t1",
                tab = tab,
                mode = com.appevol.agentsterm.data.TabSyncMode.RESET,
                messages = listOf(streamingMsg),
                totalCount = 1,
                seq = 1L,
                streamEpoch = "epoch-1",
                syncId = 1L,
            ),
        )
        runCurrent()

        var chromeEmissions = 0
        val chromeJob = launch(dispatcher) { repo.chromeState.collect { chromeEmissions++ } }
        runCurrent()
        chromeEmissions = 0

        socket.emitEvent(
            WsServerEvent.MessageDelta(
                tabId = "t1",
                messageId = "m1",
                textDelta = "first ",
                seq = 2L,
            ),
        )
        assertEquals("first ", repo.activeMessages.value.single().text)

        nowMs += 10L
        socket.emitEvent(
            WsServerEvent.MessageDelta(
                tabId = "t1",
                messageId = "m1",
                textDelta = "second ",
                seq = 3L,
            ),
        )
        // Buffered within 60ms window until the throttle window expires.
        assertEquals("first ", repo.activeMessages.value.single().text)

        nowMs += 60L
        socket.emitEvent(
            WsServerEvent.MessageDelta(
                tabId = "t1",
                messageId = "m1",
                textDelta = "third",
                seq = 4L,
            ),
        )
        assertEquals("first second third", repo.activeMessages.value.single().text)
        assertEquals(0, chromeEmissions)

        chromeJob.cancel()
        repo.close()
    }

    @Test
    fun tabStatusProgressUpdatesSkipChromeStateAndIsolateActiveStatusDetail() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tActive =
            TabRecord(
                id = "t1",
                title = "Active",
                agent = AgentKind.Agy,
                cwd = "/tmp",
                status = TabStatus.WORKING,
                statusDetail = "Starting agy…",
            )
        val tBg =
            TabRecord(
                id = "t2",
                title = "Background",
                agent = AgentKind.Claude,
                cwd = "/tmp",
                status = TabStatus.WORKING,
                statusDetail = "Starting claude…",
            )
        val api = FakeApi()
        val repo =
            AgentsTermRepository(
                api = api,
                settings = InMemorySettings(testConfig),
                deltaFlushIntervalMs = 60L,
                ioDispatcher = dispatcher,
            )
        repo.connect(testConfig)
        val socket = api.sockets.single()
        socket.emitOpen()
        socket.emitEvent(
            WsServerEvent.Snapshot(tabs = listOf(tActive, tBg), activeTabId = "t1"),
        )
        runCurrent()

        var chromeEmissions = 0
        val observedActiveDetails = mutableListOf<String?>()
        val chromeJob =
            launch(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)) {
                var first = true
                repo.chromeState.collect {
                    if (first) first = false else chromeEmissions++
                }
            }
        val detailJob =
            launch(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)) {
                var first = true
                repo.activeStatusDetail.collect { detail ->
                    if (first) first = false else observedActiveDetails.add(detail)
                }
            }

        // Background tab progress-only tab_status frames emit neither chromeState nor
        // activeStatusDetail, while still updating canonical state.
        repeat(25) { i ->
            socket.emitEvent(
                WsServerEvent.TabStatus(
                    tabId = "t2",
                    status = TabStatus.WORKING,
                    statusDetail = "Background step $i",
                    updatedAt = 2_000L + i * 500L,
                ),
            )
        }
        assertEquals(0, chromeEmissions)
        assertEquals(emptyList<String?>(), observedActiveDetails)
        assertEquals(
            "Background step 24",
            repo.tabStore("t2")!!.statusDetail.value,
        )
        assertEquals(
            "Background step 24",
            repo.snapshotState().tabs.first { it.id == "t2" }.statusDetail,
        )

        // Active tab progress-only tab_status frames emit ONLY activeStatusDetail, never
        // chromeState.
        repeat(10) { i ->
            socket.emitEvent(
                WsServerEvent.TabStatus(
                    tabId = "t1",
                    status = TabStatus.WORKING,
                    statusDetail = "Active step $i",
                    updatedAt = 20_000L + i * 500L,
                ),
            )
        }
        assertEquals(0, chromeEmissions)
        assertEquals(10, observedActiveDetails.size)
        assertEquals("Active step 9", observedActiveDetails.last())
        assertEquals("Active step 9", repo.activeStatusDetail.value)

        // Status transitions (working -> done) MUST emit chromeState and update finishedTabIds.
        socket.emitEvent(
            WsServerEvent.TabStatus(
                tabId = "t2",
                status = TabStatus.DONE,
                statusDetail = "Task finished",
                updatedAt = 30_000L,
            ),
        )
        assertEquals(1, chromeEmissions)
        assertTrue("t2" in repo.chromeState.value.finishedTabIds)
        assertEquals("Active step 9", repo.activeStatusDetail.value)

        chromeJob.cancel()
        detailJob.cancel()
    }

    @Test
    fun pinningAndUnpinningTabEmitsChromeStateAndUpdatesOrder() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val t1 =
            TabRecord(
                id = "t1",
                title = "t1",
                agent = AgentKind.Agy,
                cwd = "/tmp",
                status = TabStatus.IDLE,
            )
        val t2 =
            TabRecord(
                id = "t2",
                title = "t2",
                agent = AgentKind.Agy,
                cwd = "/tmp",
                status = TabStatus.DONE,
            )
        val api = FakeApi()
        val repo =
            AgentsTermRepository(
                api = api,
                settings = InMemorySettings(testConfig),
                deltaFlushIntervalMs = 60L,
                ioDispatcher = dispatcher,
            )
        repo.connect(testConfig)
        val socket = api.sockets.single()
        socket.emitOpen()
        socket.emitEvent(
            WsServerEvent.Snapshot(tabs = listOf(t1, t2), activeTabId = "t1"),
        )
        runCurrent()

        assertEquals(listOf("t1", "t2"), repo.chromeState.value.orderedTabs.map { it.id })
        assertEquals(setOf("t2"), repo.chromeState.value.closableFinishedTabIds)

        var chromeEmissions = 0
        val chromeJob =
            launch(kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)) {
                var first = true
                repo.chromeState.collect {
                    if (first) first = false else chromeEmissions++
                }
            }

        // Pin via HTTP PATCH (changing only pinned + updatedAt) must emit chromeState.
        socket.emitEvent(
            WsServerEvent.TabUpdated(
                tab = t2.copy(pinned = true, updatedAt = 10_000L),
            ),
        )
        assertEquals(1, chromeEmissions)
        assertTrue(repo.chromeState.value.tabs.first { it.id == "t2" }.pinned)
        assertEquals(listOf("t2", "t1"), repo.chromeState.value.orderedTabs.map { it.id })
        assertEquals(emptySet<String>(), repo.chromeState.value.closableFinishedTabIds)

        // Unpin via HTTP updateTab (changing only pinned) must emit chromeState and restore order.
        val unpinned =
            repo.updateTab("t2", UpdateTabRequest(status = TabStatus.DONE, pinned = false))
        assertTrue(unpinned.isSuccess)
        assertEquals(2, chromeEmissions)
        assertTrue(!repo.chromeState.value.tabs.first { it.id == "t2" }.pinned)
        assertEquals(listOf("t1", "t2"), repo.chromeState.value.orderedTabs.map { it.id })
        assertEquals(setOf("t2"), repo.chromeState.value.closableFinishedTabIds)

        chromeJob.cancel()
    }
}
