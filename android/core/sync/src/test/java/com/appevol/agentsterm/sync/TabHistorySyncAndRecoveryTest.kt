package com.appevol.agentsterm.sync

import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.DeleteTabResponse
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.TabMessagesResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.TabSyncMode
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.ToolCallStatus
import com.appevol.agentsterm.data.WsClientMessage
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.decodeAgentsTermJson
import com.appevol.agentsterm.data.settings.ConnectionSettings
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TabHistorySyncAndRecoveryTest {

    private class MemorySettings(private var cfg: ConnectionConfig) : ConnectionSettings {
        private var lastTabId: String? = null

        override fun loadConnection(): ConnectionConfig = cfg

        override fun saveConnection(config: ConnectionConfig) {
            cfg = config
        }

        override fun loadLastTabId(): String? = lastTabId

        override fun saveLastTabId(tabId: String?) {
            lastTabId = tabId
        }

        override fun loadLastCwd(host: String): String? = null

        override fun saveLastCwd(host: String, cwd: String?) = Unit
    }

    private class FakeSocket(
        private val onOpenCb: () -> Unit,
        private val onEventCb: (WsServerEvent) -> Unit,
        private val onClosedCb: (String?, Int?) -> Unit,
        private val onClientSend: (FakeSocket, String) -> Unit,
    ) : WebSocket {
        var closed = false
            private set

        fun emitOpen() = onOpenCb()

        fun emitEvent(ev: WsServerEvent) {
            if (!closed) onEventCb(ev)
        }

        fun emitClosed(reason: String = "EOF") {
            if (!closed) {
                closed = true
                onClosedCb(reason, null)
            }
        }

        override fun request(): Request = Request.Builder().url("http://127.0.0.1:7501/ws").build()

        override fun queueSize(): Long = 0L

        override fun send(text: String): Boolean {
            if (closed) return false
            onClientSend(this, text)
            return true
        }

        override fun send(bytes: ByteString): Boolean = !closed

        override fun close(code: Int, reason: String?): Boolean {
            closed = true
            return true
        }

        override fun cancel() {
            closed = true
        }
    }

    private data class MessageFetchCall(
        val tabId: String,
        val afterSeq: Long?,
        val before: String?,
        val limit: Int?,
    )

    private class ScriptedApiClient : AgentsTermApiClient() {
        val sockets = mutableListOf<FakeSocket>()
        val subscribeCalls = mutableListOf<WsClientMessage.TabSubscribe>()
        val unsubscribeCalls = mutableListOf<WsClientMessage.TabUnsubscribe>()
        val messageCalls = mutableListOf<MessageFetchCall>()
        val toolDetailCalls = mutableListOf<ToolCallDetailKey>()
        val messagesByTab = mutableMapOf<String, MutableList<ChatMessage>>()
        val tabSeqById = mutableMapOf<String, Long>()
        val msgSeqByTab = mutableMapOf<String, MutableMap<String, Long>>()
        var streamEpoch: String = "epoch_1"
        var autoReplyTabSync: Boolean = true
        val heldSyncReplies = mutableListOf<Pair<FakeSocket, WsServerEvent.TabSync>>()
        val toolDetailsByKey = mutableMapOf<ToolCallDetailKey, ToolCallItem>()
        var failNextMessageGets = 0
        var failMessageGetError: Throwable = IOException("Daemon restarting")
        var failNextToolDetailGet = false

        fun seedTab(tabId: String, msgs: List<ChatMessage>) {
            messagesByTab[tabId] = msgs.toMutableList()
            tabSeqById[tabId] = msgs.size.toLong()
            msgSeqByTab[tabId] =
                msgs.mapIndexed { idx, m -> m.id to (idx + 1).toLong() }.toMap().toMutableMap()
        }

        fun appendMessage(tabId: String, message: ChatMessage): Long {
            val nextSeq = (tabSeqById[tabId] ?: 0L) + 1L
            tabSeqById[tabId] = nextSeq
            messagesByTab.getOrPut(tabId) { mutableListOf() }.add(message)
            msgSeqByTab.getOrPut(tabId) { mutableMapOf() }[message.id] = nextSeq
            return nextSeq
        }

        fun replaceMessage(tabId: String, message: ChatMessage): Long {
            val nextSeq = (tabSeqById[tabId] ?: 0L) + 1L
            tabSeqById[tabId] = nextSeq
            val list = messagesByTab.getOrPut(tabId) { mutableListOf() }
            val idx = list.indexOfFirst { it.id == message.id }
            if (idx >= 0) list[idx] = message else list.add(message)
            msgSeqByTab.getOrPut(tabId) { mutableMapOf() }[message.id] = nextSeq
            return nextSeq
        }

        fun buildTabSync(req: WsClientMessage.TabSubscribe): WsServerEvent.TabSync {
            val tabId = req.tabId
            val all = messagesByTab[tabId].orEmpty().toList()
            val tabSeq = tabSeqById[tabId] ?: all.size.toLong()
            val updatedSeqs =
                msgSeqByTab[tabId]
                    ?: all.mapIndexed { idx, m -> m.id to (idx + 1).toLong() }.toMap()
            val tab =
                TabRecord(
                    id = tabId,
                    title = "Tab $tabId",
                    agent = AgentKind.Claude,
                    cwd = "/work",
                    status =
                        if (all.lastOrNull()?.status == MessageStatus.STREAMING) TabStatus.WORKING
                        else TabStatus.IDLE,
                    lastMessagePreview = all.lastOrNull()?.text,
                    messageCount = all.size,
                    lastMessageId = all.lastOrNull()?.id,
                    seq = tabSeq,
                )
            val size = req.limit ?: MESSAGES_PAGE_SIZE
            val effectiveAfter = if (req.streamEpoch == streamEpoch) req.afterSeq else null
            if (effectiveAfter == tabSeq) {
                return WsServerEvent.TabSync(
                    tabId = tabId,
                    mode = TabSyncMode.UP_TO_DATE,
                    syncId = req.syncId,
                    tab = tab,
                    messages = emptyList(),
                    artifacts = emptyList(),
                    hasMore = false,
                    totalCount = all.size,
                    seq = tabSeq,
                    streamEpoch = streamEpoch,
                    prevMessageId = all.lastOrNull()?.id,
                )
            }
            if (effectiveAfter != null && effectiveAfter < tabSeq) {
                val firstPos = all.indexOfFirst { (updatedSeqs[it.id] ?: 0L) > effectiveAfter }
                if (firstPos < 0) {
                    return WsServerEvent.TabSync(
                        tabId = tabId,
                        mode = TabSyncMode.UP_TO_DATE,
                        syncId = req.syncId,
                        tab = tab,
                        messages = emptyList(),
                        artifacts = emptyList(),
                        hasMore = false,
                        totalCount = all.size,
                        seq = tabSeq,
                        streamEpoch = streamEpoch,
                        prevMessageId = all.lastOrNull()?.id,
                    )
                }
                if (all.size - firstPos <= size) {
                    return WsServerEvent.TabSync(
                        tabId = tabId,
                        mode = TabSyncMode.DELTA,
                        syncId = req.syncId,
                        tab = tab,
                        messages = all.subList(firstPos, all.size),
                        artifacts = emptyList(),
                        hasMore = firstPos > 0,
                        totalCount = all.size,
                        seq = tabSeq,
                        streamEpoch = streamEpoch,
                        prevMessageId = if (firstPos > 0) all[firstPos - 1].id else null,
                    )
                }
            }
            val start = (all.size - size).coerceAtLeast(0)
            return WsServerEvent.TabSync(
                tabId = tabId,
                mode = TabSyncMode.RESET,
                syncId = req.syncId,
                tab = tab,
                messages = all.subList(start, all.size),
                artifacts = emptyList(),
                hasMore = start > 0,
                totalCount = all.size,
                seq = tabSeq,
                streamEpoch = streamEpoch,
            )
        }

        private fun handleClientSend(socket: FakeSocket, raw: String) {
            when (
                val parsed = runCatching { decodeAgentsTermJson<WsClientMessage>(raw) }.getOrNull()
            ) {
                is WsClientMessage.TabSubscribe -> {
                    subscribeCalls.add(parsed)
                    val sync = buildTabSync(parsed)
                    if (autoReplyTabSync) {
                        socket.emitEvent(sync)
                    } else {
                        heldSyncReplies.add(socket to sync)
                    }
                }
                is WsClientMessage.TabUnsubscribe -> unsubscribeCalls.add(parsed)
                else -> Unit
            }
        }

        override suspend fun markRead(config: ConnectionConfig, tabId: String) = Unit

        override suspend fun deleteTab(config: ConnectionConfig, tabId: String): DeleteTabResponse =
            DeleteTabResponse(ok = true, prunedTabIds = emptyList())

        override fun openWebSocket(
            config: ConnectionConfig,
            onOpen: () -> Unit,
            onEvent: (WsServerEvent) -> Unit,
            onClosed: (String?, Int?) -> Unit,
        ): WebSocket =
            FakeSocket(onOpen, onEvent, onClosed, ::handleClientSend).also { sockets.add(it) }

        override suspend fun getTabMessages(
            config: ConnectionConfig,
            tabId: String,
            afterSeq: Long?,
            before: String?,
            limit: Int?,
        ): TabMessagesResponse {
            messageCalls.add(MessageFetchCall(tabId, afterSeq, before, limit))
            if (failNextMessageGets > 0) {
                failNextMessageGets--
                throw failMessageGetError
            }
            val all = messagesByTab[tabId].orEmpty().toList()
            val tabSeq = tabSeqById[tabId] ?: all.size.toLong()
            val tab =
                TabRecord(
                    id = tabId,
                    title = "Tab $tabId",
                    agent = AgentKind.Claude,
                    cwd = "/work",
                    status =
                        if (all.lastOrNull()?.status == MessageStatus.STREAMING) TabStatus.WORKING
                        else TabStatus.IDLE,
                    lastMessagePreview = all.lastOrNull()?.text,
                    messageCount = all.size,
                    lastMessageId = all.lastOrNull()?.id,
                    seq = tabSeq,
                )
            val size = limit ?: MESSAGES_PAGE_SIZE
            val pos = if (before != null) all.indexOfFirst { it.id == before } else all.size
            val start = (pos - size).coerceAtLeast(0)
            return TabMessagesResponse(
                tab = tab,
                messages = if (pos > 0) all.subList(start, pos) else emptyList(),
                hasMore = start > 0,
                totalCount = all.size,
                incremental = false,
                seq = tabSeq,
                streamEpoch = streamEpoch,
            )
        }

        override suspend fun getToolCallDetails(
            config: ConnectionConfig,
            tabId: String,
            messageId: String,
            toolCallId: String,
        ): ToolCallItem {
            val key = ToolCallDetailKey(tabId, messageId, toolCallId)
            toolDetailCalls.add(key)
            if (failNextToolDetailGet) {
                failNextToolDetailGet = false
                throw IOException("tool fetch timeout")
            }
            return toolDetailsByKey[key] ?: error("Tool $key not found")
        }
    }

    private val testConfig = ConnectionConfig(host = "127.0.0.1", port = 7501, token = "tok")

    private fun msg(
        id: String,
        tabId: String = "tab_1",
        role: MessageRole = MessageRole.ASSISTANT,
        text: String = "Message $id",
        status: MessageStatus = MessageStatus.COMPLETE,
        createdAt: Long = 1_000L,
    ): ChatMessage =
        ChatMessage(
            id = id,
            tabId = tabId,
            role = role,
            text = text,
            status = status,
            createdAt = createdAt,
            updatedAt = createdAt,
        )

    private fun tabFor(
        tabId: String,
        msgs: List<ChatMessage>,
        seq: Long = msgs.size.toLong(),
    ): TabRecord =
        TabRecord(
            id = tabId,
            title = "Tab $tabId",
            agent = AgentKind.Claude,
            cwd = "/work",
            status =
                if (msgs.lastOrNull()?.status == MessageStatus.STREAMING) TabStatus.WORKING
                else TabStatus.IDLE,
            lastMessagePreview = msgs.lastOrNull()?.text,
            messageCount = msgs.size,
            lastMessageId = msgs.lastOrNull()?.id,
            seq = seq,
        )

    @Test
    fun reconnectUsesUpToDateDeltaAndResetTabSyncModes() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = ScriptedApiClient()
        api.seedTab(
            "tab_1",
            listOf(
                msg("m1", role = MessageRole.USER, createdAt = 1L),
                msg("m2", role = MessageRole.ASSISTANT, createdAt = 2L),
            ),
        )
        val repo =
            AgentsTermRepository(
                api = api,
                settings = MemorySettings(testConfig),
                ioDispatcher = dispatcher,
            )

        repo.connect(testConfig)
        api.sockets[0].emitOpen()
        api.sockets[0].emitEvent(
            WsServerEvent.Snapshot(
                tabs =
                    listOf(
                        tabFor("tab_1", api.messagesByTab["tab_1"]!!, api.tabSeqById["tab_1"]!!),
                    ),
                activeTabId = "tab_1",
                streamEpoch = api.streamEpoch,
            ),
        )
        runCurrent()
        assertTrue("Tail sync uses WS tab_subscribe, not HTTP GET", api.messageCalls.isEmpty())
        assertEquals(1, api.subscribeCalls.size)
        assertNull(api.subscribeCalls[0].afterSeq)
        val cachedM1 = repo.snapshotState().activeMessages[0]
        val cachedM2 = repo.snapshotState().activeMessages[1]

        // Reconnect with identical (streamEpoch, seq) -> tab_subscribe(afterSeq=2) -> up_to_date!
        api.sockets[0].emitClosed()
        advanceTimeBy(2_000L)
        runCurrent()
        api.sockets[1].emitOpen()
        api.sockets[1].emitEvent(
            WsServerEvent.Snapshot(
                tabs =
                    listOf(
                        tabFor("tab_1", api.messagesByTab["tab_1"]!!, api.tabSeqById["tab_1"]!!),
                    ),
                activeTabId = "tab_1",
                streamEpoch = api.streamEpoch,
            ),
        )
        runCurrent()
        assertEquals(2, api.subscribeCalls.size)
        assertEquals(2L, api.subscribeCalls[1].afterSeq)
        assertEquals("epoch_1", api.subscribeCalls[1].streamEpoch)
        assertSame(cachedM1, repo.snapshotState().activeMessages[0])
        assertSame(cachedM2, repo.snapshotState().activeMessages[1])

        // While disconnected, a new streaming turn starts (m3 at seq=3, m4 at seq=4).
        // Reconnect subscribes with afterSeq=2 and gets coalesced delta only.
        api.appendMessage("tab_1", msg("m3", role = MessageRole.USER, createdAt = 3L))
        api.appendMessage(
            "tab_1",
            msg(
                "m4",
                role = MessageRole.ASSISTANT,
                text = "Part 1",
                status = MessageStatus.STREAMING,
                createdAt = 4L,
            ),
        )
        api.sockets[1].emitClosed()
        advanceTimeBy(2_000L)
        runCurrent()
        api.sockets[2].emitOpen()
        api.sockets[2].emitEvent(
            WsServerEvent.Snapshot(
                tabs =
                    listOf(
                        tabFor("tab_1", api.messagesByTab["tab_1"]!!, api.tabSeqById["tab_1"]!!),
                    ),
                activeTabId = "tab_1",
                streamEpoch = api.streamEpoch,
            ),
        )
        runCurrent()
        assertEquals(3, api.subscribeCalls.size)
        assertEquals(2L, api.subscribeCalls[2].afterSeq)
        assertEquals(
            listOf("m1", "m2", "m3", "m4"),
            repo.snapshotState().activeMessages.map { it.id },
        )
        assertSame(
            "Immutable prefix m1 must keep object identity",
            cachedM1,
            repo.snapshotState().activeMessages[0],
        )
        assertSame(
            "Immutable prefix m2 must keep object identity",
            cachedM2,
            repo.snapshotState().activeMessages[1],
        )

        // Reconnect while tail m4 was finalized offline (seq=5) -> subscribes with afterSeq=4 only.
        api.replaceMessage(
            "tab_1",
            msg(
                "m4",
                role = MessageRole.ASSISTANT,
                text = "Part 1 + done",
                status = MessageStatus.COMPLETE,
                createdAt = 4L,
            ),
        )
        api.sockets[2].emitClosed()
        advanceTimeBy(2_000L)
        runCurrent()
        api.sockets[3].emitOpen()
        api.sockets[3].emitEvent(
            WsServerEvent.Snapshot(
                tabs =
                    listOf(
                        tabFor("tab_1", api.messagesByTab["tab_1"]!!, api.tabSeqById["tab_1"]!!),
                    ),
                activeTabId = "tab_1",
                streamEpoch = api.streamEpoch,
            ),
        )
        runCurrent()
        assertEquals(4, api.subscribeCalls.size)
        assertEquals(4L, api.subscribeCalls[3].afterSeq)
        assertEquals("Part 1 + done", repo.snapshotState().activeMessages[3].text)
        assertSame(cachedM1, repo.snapshotState().activeMessages[0])

        // Daemon restart changes streamEpoch -> client clears appliedSeq and does full reset sync.
        api.streamEpoch = "epoch_2"
        api.sockets[3].emitClosed()
        advanceTimeBy(2_000L)
        runCurrent()
        api.sockets[4].emitOpen()
        api.sockets[4].emitEvent(
            WsServerEvent.Snapshot(
                tabs =
                    listOf(
                        tabFor("tab_1", api.messagesByTab["tab_1"]!!, api.tabSeqById["tab_1"]!!),
                    ),
                activeTabId = "tab_1",
                streamEpoch = api.streamEpoch,
            ),
        )
        runCurrent()
        assertEquals(5, api.subscribeCalls.size)
        assertNull(api.subscribeCalls[4].afterSeq)
        assertTrue(api.messageCalls.isEmpty())
    }

    @Test
    fun backgroundUnsubscribesAndForegroundResubscribesIncrementally() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = ScriptedApiClient()
        api.seedTab("tab_1", listOf(msg("m1", createdAt = 1L), msg("m2", createdAt = 2L)))
        val repo =
            AgentsTermRepository(
                api = api,
                settings = MemorySettings(testConfig),
                ioDispatcher = dispatcher,
            )

        repo.connect(testConfig)
        api.sockets[0].emitOpen()
        api.sockets[0].emitEvent(
            WsServerEvent.Snapshot(
                tabs =
                    listOf(
                        tabFor("tab_1", api.messagesByTab["tab_1"]!!, api.tabSeqById["tab_1"]!!),
                    ),
                activeTabId = "tab_1",
                streamEpoch = api.streamEpoch,
            ),
        )
        runCurrent()
        val cachedM1 = repo.snapshotState().activeMessages[0]

        repo.onBackground()
        assertEquals(1, api.unsubscribeCalls.size)
        assertEquals("tab_1", api.unsubscribeCalls[0].tabId)

        // While backgrounded, a new message arrives on the daemon (not delivered while
        // unsubscribed).
        api.appendMessage("tab_1", msg("m3", text = "Arrived while backgrounded", createdAt = 3L))

        repo.ensureConnectedOnForeground()
        runCurrent()
        assertEquals(2, api.subscribeCalls.size)
        assertEquals(2L, api.subscribeCalls[1].afterSeq)
        assertEquals(listOf("m1", "m2", "m3"), repo.snapshotState().activeMessages.map { it.id })
        assertSame(cachedM1, repo.snapshotState().activeMessages[0])
    }

    @Test
    fun rapidTabSwitchAbaIgnoresStaleTabSyncAndPreSyncFrames() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = ScriptedApiClient().apply { autoReplyTabSync = false }
        api.seedTab("tab_1", listOf(msg("m1", tabId = "tab_1", text = "A1", createdAt = 1L)))
        api.seedTab("tab_2", listOf(msg("m2", tabId = "tab_2", text = "B1", createdAt = 2L)))
        val repo =
            AgentsTermRepository(
                api = api,
                settings = MemorySettings(testConfig),
                ioDispatcher = dispatcher,
            )

        repo.connect(testConfig)
        val sock = api.sockets[0]
        sock.emitOpen()
        sock.emitEvent(
            WsServerEvent.Snapshot(
                tabs =
                    listOf(
                        tabFor("tab_1", api.messagesByTab["tab_1"]!!, 1L),
                        tabFor("tab_2", api.messagesByTab["tab_2"]!!, 1L),
                    ),
                activeTabId = "tab_1",
                streamEpoch = api.streamEpoch,
            ),
        )
        // Rapid A -> B -> A switch before any tab_sync returns.
        repo.selectTab("tab_2")
        repo.selectTab("tab_1")
        assertEquals(3, api.heldSyncReplies.size)

        // Daemon appends m3 on tab_1 before replying to the 3rd subscribe, then delivers stale
        // replies (syncId=1, syncId=2) and a stale pre-sync live frame before syncId=3.
        val staleSync1 = api.heldSyncReplies[0].second
        val staleSync2 = api.heldSyncReplies[1].second
        val latestReq3 = api.subscribeCalls[2]
        val seq2 =
            api.appendMessage("tab_1", msg("m3", tabId = "tab_1", text = "A2", createdAt = 3L))
        val freshSync3 = api.buildTabSync(latestReq3)

        // Stale syncId=1 and syncId=2 must be ignored.
        sock.emitEvent(staleSync1)
        sock.emitEvent(staleSync2)
        // Pre-sync live frame arriving before syncId=3 must be ignored.
        sock.emitEvent(
            WsServerEvent.MessageCreated(
                tabId = "tab_1",
                seq = seq2,
                message = msg("m3", tabId = "tab_1", text = "A2", createdAt = 3L),
            ),
        )
        assertTrue(repo.snapshotState().activeMessages.isEmpty())
        assertTrue("tab_1" in repo.snapshotState().loadingTabIds)

        // Matching syncId=3 applies cleanly and subsequent live seq=3 applies in order.
        sock.emitEvent(freshSync3)
        assertEquals(listOf("m1", "m3"), repo.snapshotState().activeMessages.map { it.id })
        assertFalse("tab_1" in repo.snapshotState().loadingTabIds)

        val seq3 =
            api.appendMessage("tab_1", msg("m4", tabId = "tab_1", text = "A3", createdAt = 4L))
        sock.emitEvent(
            WsServerEvent.MessageCreated(
                tabId = "tab_1",
                seq = seq3,
                message = msg("m4", tabId = "tab_1", text = "A3", createdAt = 4L),
            ),
        )
        assertEquals(listOf("m1", "m3", "m4"), repo.snapshotState().activeMessages.map { it.id })
    }

    @Test
    fun paginationLoads20PerPageAndPrependsOlderMessagesPreservingExistingReferences() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = ScriptedApiClient()
        val all = (1..25).map { i -> msg("m$i", createdAt = i.toLong()) }
        api.seedTab("tab_1", all)
        val repo =
            AgentsTermRepository(
                api = api,
                settings = MemorySettings(testConfig),
                ioDispatcher = dispatcher,
            )

        repo.connect(testConfig)
        api.sockets[0].emitOpen()
        api.sockets[0].emitEvent(
            WsServerEvent.Snapshot(
                tabs = listOf(tabFor("tab_1", all)),
                activeTabId = "tab_1",
                streamEpoch = api.streamEpoch,
            ),
        )
        runCurrent()

        assertEquals(20, repo.snapshotState().activeMessages.size)
        assertEquals("m6", repo.snapshotState().activeMessages.first().id)
        assertEquals("m25", repo.snapshotState().activeMessages.last().id)
        assertTrue(repo.snapshotState().activeTabHistoryState.hasMoreBefore)
        val cachedM6 = repo.snapshotState().activeMessages.first()

        // First older-page attempt fails -> surfaces olderPageError, keeps existing messages.
        api.failNextMessageGets = 1
        repo.loadOlderMessages("tab_1")
        runCurrent()
        assertEquals(20, repo.snapshotState().activeMessages.size)
        assertTrue(repo.snapshotState().activeTabHistoryState.olderPageError != null)

        // Retry succeeds -> prepends m1..m5 cleanly over HTTP and clears hasMoreBefore.
        repo.loadOlderMessages("tab_1")
        runCurrent()
        assertEquals(
            MessageFetchCall("tab_1", afterSeq = null, before = "m6", limit = 20),
            api.messageCalls.last(),
        )
        assertEquals((1..25).map { "m$it" }, repo.snapshotState().activeMessages.map { it.id })
        assertSame(cachedM6, repo.snapshotState().activeMessages[5])
        assertFalse(repo.snapshotState().activeTabHistoryState.hasMoreBefore)
        assertNull(repo.snapshotState().activeTabHistoryState.olderPageError)
    }

    @Test
    fun sequenceGapOnSubscribedTabTriggersAtomicResubscribe() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = ScriptedApiClient()
        api.seedTab("tab_1", listOf(msg("m1", role = MessageRole.USER, createdAt = 1L)))
        val repo =
            AgentsTermRepository(
                api = api,
                settings = MemorySettings(testConfig),
                ioDispatcher = dispatcher,
            )

        repo.connect(testConfig)
        api.sockets[0].emitOpen()
        api.sockets[0].emitEvent(
            WsServerEvent.Snapshot(
                tabs = listOf(tabFor("tab_1", api.messagesByTab["tab_1"]!!, 1L)),
                activeTabId = "tab_1",
                streamEpoch = api.streamEpoch,
            ),
        )
        runCurrent()
        assertEquals(listOf("m1"), repo.snapshotState().activeMessages.map { it.id })

        // Server produces m2 (seq=2) without delivering its WS frame, then m3 (seq=3) IS delivered.
        val m2 = msg("m2", role = MessageRole.ASSISTANT, text = "Missed frame", createdAt = 2L)
        val m3 = msg("m3", role = MessageRole.USER, text = "After gap", createdAt = 3L)
        api.appendMessage("tab_1", m2) // seq = 2 (dropped)
        val seq3 = api.appendMessage("tab_1", m3) // seq = 3 (delivered)

        api.sockets[0].emitEvent(
            WsServerEvent.MessageCreated(tabId = "tab_1", seq = seq3, message = m3),
        )
        runCurrent()

        // Gap triggered tab_subscribe(afterSeq=1) and converged cleanly to [m1, m2, m3].
        assertEquals(2, api.subscribeCalls.size)
        assertEquals(1L, api.subscribeCalls[1].afterSeq)
        assertEquals(listOf("m1", "m2", "m3"), repo.snapshotState().activeMessages.map { it.id })
        assertTrue(repo.snapshotState().activeTabHistoryState.isSynced)
    }

    @Test
    fun lazyToolDetailsLoadsCachesHandlesErrorsAndClearsOnTabDelete() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = ScriptedApiClient()
        val key = ToolCallDetailKey("tab_1", "m1", "tc_1")
        api.toolDetailsByKey[key] =
            ToolCallItem(
                id = "tc_1",
                name = "Bash",
                inputSummary = "cargo test",
                inputJson = """{"command":"cargo test"}""",
                output = "running...",
                status = ToolCallStatus.RUNNING,
                hasDetails = true,
            )
        val repo =
            AgentsTermRepository(
                api = api,
                settings = MemorySettings(testConfig),
                ioDispatcher = dispatcher,
            )
        repo.connect(testConfig)
        api.sockets[0].emitOpen()
        api.sockets[0].emitEvent(
            WsServerEvent.Snapshot(
                tabs = listOf(tabFor("tab_1", emptyList())),
                activeTabId = "tab_1",
                streamEpoch = api.streamEpoch,
            ),
        )
        runCurrent()

        // First load fails -> Error state.
        api.failNextToolDetailGet = true
        repo.loadToolCallDetails("tab_1", "m1", "tc_1", expectedStatus = ToolCallStatus.RUNNING)
        runCurrent()
        assertTrue(repo.toolCallDetails.value[key] is ToolCallDetailState.Error)

        // Retry succeeds -> Loaded state and cached for subsequent requests with same status.
        repo.loadToolCallDetails(
            "tab_1",
            "m1",
            "tc_1",
            expectedStatus = ToolCallStatus.RUNNING,
            force = true,
        )
        runCurrent()
        val loadedRunning = repo.toolCallDetails.value[key] as ToolCallDetailState.Loaded
        assertEquals("running...", loadedRunning.output)
        assertEquals(2, api.toolDetailCalls.size)

        repo.loadToolCallDetails("tab_1", "m1", "tc_1", expectedStatus = ToolCallStatus.RUNNING)
        runCurrent()
        assertEquals(
            "Cached tool details must not re-fetch for same status",
            2,
            api.toolDetailCalls.size,
        )

        // Status transitions running -> done: force refresh loads completed output.
        api.toolDetailsByKey[key] =
            api.toolDetailsByKey[key]!!.copy(output = "all passed", status = ToolCallStatus.DONE)
        repo.loadToolCallDetails(
            "tab_1",
            "m1",
            "tc_1",
            expectedStatus = ToolCallStatus.DONE,
            force = true,
        )
        runCurrent()
        val loadedDone = repo.toolCallDetails.value[key] as ToolCallDetailState.Loaded
        assertEquals("all passed", loadedDone.output)
        assertEquals(3, api.toolDetailCalls.size)

        // Deleting the tab evicts its cached tool details.
        repo.deleteTab("tab_1")
        runCurrent()
        assertNull(repo.toolCallDetails.value[key])
    }

    @Test
    fun toolCallDetailsCacheIgnoresStaleCompletionAfterForceReloadOrClearTab() = runTest {
        val gate1 = CompletableDeferred<ToolCallItem>()
        val gate2 = CompletableDeferred<ToolCallItem>()
        val gate3 = CompletableDeferred<ToolCallItem>()
        var callCount = 0
        val api =
            object : AgentsTermApiClient() {
                override suspend fun getToolCallDetails(
                    config: ConnectionConfig,
                    tabId: String,
                    messageId: String,
                    toolCallId: String,
                ): ToolCallItem {
                    val idx = ++callCount
                    // Simulate the HTTP call returning right after cancellation checks pass.
                    return withContext(NonCancellable) {
                        when (idx) {
                            1 -> gate1.await()
                            2 -> gate2.await()
                            else -> gate3.await()
                        }
                    }
                }
            }
        val cache =
            ToolCallDetailsCache(
                scope = this,
                api = api,
                configProvider = { testConfig },
                debugRecorder = null,
            )
        val key = ToolCallDetailKey("tab_1", "m1", "tc_1")

        // Force-reload while call 1 is in flight; call 2 finishes first, then stale call 1.
        cache.load("tab_1", "m1", "tc_1", expectedStatus = ToolCallStatus.RUNNING)
        runCurrent()
        cache.load("tab_1", "m1", "tc_1", expectedStatus = ToolCallStatus.DONE, force = true)
        runCurrent()
        gate2.complete(
            ToolCallItem(
                id = "tc_1",
                name = "bash",
                inputSummary = "ls",
                output = "fresh output",
                status = ToolCallStatus.DONE,
            ),
        )
        runCurrent()
        gate1.complete(
            ToolCallItem(
                id = "tc_1",
                name = "bash",
                inputSummary = "ls",
                output = "stale output",
                status = ToolCallStatus.RUNNING,
            ),
        )
        runCurrent()
        val loaded = cache.details.value[key] as ToolCallDetailState.Loaded
        assertEquals("fresh output", loaded.output)
        assertEquals(ToolCallStatus.DONE, loaded.status)

        // Start call 3, clear the tab, then let stale call 3 return.
        cache.load("tab_1", "m1", "tc_1", expectedStatus = ToolCallStatus.DONE, force = true)
        runCurrent()
        cache.clearTab("tab_1")
        gate3.complete(
            ToolCallItem(
                id = "tc_1",
                name = "bash",
                inputSummary = "ls",
                output = "after clear",
                status = ToolCallStatus.DONE,
            ),
        )
        runCurrent()
        assertNull(cache.details.value[key])
    }

    @Test
    fun toolCallDetailsCacheRetainTabsClearsErrorsAndInFlightLoadsWhileKeepingLoaded() = runTest {
        val gate = CompletableDeferred<ToolCallItem>()
        val api =
            object : AgentsTermApiClient() {
                override suspend fun getToolCallDetails(
                    config: ConnectionConfig,
                    tabId: String,
                    messageId: String,
                    toolCallId: String,
                ): ToolCallItem =
                    when (toolCallId) {
                        "tc_loaded" ->
                            ToolCallItem(
                                id = "tc_loaded",
                                name = "bash",
                                inputSummary = "ok",
                                output = "cached ok",
                                status = ToolCallStatus.DONE,
                            )
                        "tc_err" -> error("offline")
                        else -> gate.await()
                    }
            }
        val cache =
            ToolCallDetailsCache(
                scope = this,
                api = api,
                configProvider = { testConfig },
                debugRecorder = null,
            )

        cache.load("tab_1", "m1", "tc_loaded", expectedStatus = ToolCallStatus.DONE)
        cache.load("tab_1", "m1", "tc_err", expectedStatus = ToolCallStatus.DONE)
        cache.load("tab_1", "m1", "tc_stuck", expectedStatus = ToolCallStatus.RUNNING)
        cache.load("tab_closed", "m2", "tc_loaded", expectedStatus = ToolCallStatus.DONE)
        runCurrent()

        val loadedKey = ToolCallDetailKey("tab_1", "m1", "tc_loaded")
        val errKey = ToolCallDetailKey("tab_1", "m1", "tc_err")
        val stuckKey = ToolCallDetailKey("tab_1", "m1", "tc_stuck")
        val closedKey = ToolCallDetailKey("tab_closed", "m2", "tc_loaded")
        assertTrue(cache.details.value[loadedKey] is ToolCallDetailState.Loaded)
        assertTrue(cache.details.value[errKey] is ToolCallDetailState.Error)
        assertTrue(cache.details.value[stuckKey] is ToolCallDetailState.Loading)
        assertTrue(cache.details.value[closedKey] is ToolCallDetailState.Loaded)

        // Fresh Snapshot on reconnect keeps loaded active-tab details and drops errors/in-flight
        // loads plus closed tabs.
        cache.retainTabs(setOf("tab_1"))
        runCurrent()

        assertTrue(cache.details.value[loadedKey] is ToolCallDetailState.Loaded)
        assertNull(cache.details.value[errKey])
        assertNull(cache.details.value[stuckKey])
        assertNull(cache.details.value[closedKey])
    }
}
