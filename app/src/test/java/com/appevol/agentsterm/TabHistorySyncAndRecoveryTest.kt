package com.appevol.agentsterm

import com.appevol.agentsterm.data.AgentsTermApiClient
import com.appevol.agentsterm.data.AgentsTermRepository
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionSettings
import com.appevol.agentsterm.data.DeleteTabResponse
import com.appevol.agentsterm.data.MESSAGES_PAGE_SIZE
import com.appevol.agentsterm.data.TabMessagesResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.ToolCallDetailKey
import com.appevol.agentsterm.data.ToolCallDetailState
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.WsServerEnvelope
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
        private val onEventCb: (WsServerEnvelope) -> Unit,
        private val onClosedCb: (String?, Int?) -> Unit,
    ) : WebSocket {
        fun emitOpen() = onOpenCb()

        fun emitEvent(ev: WsServerEnvelope) = onEventCb(ev)

        fun emitClosed(reason: String = "EOF") = onClosedCb(reason, null)

        override fun request(): Request = Request.Builder().url("http://127.0.0.1:7501/ws").build()

        override fun queueSize(): Long = 0L

        override fun send(text: String): Boolean = true

        override fun send(bytes: ByteString): Boolean = true

        override fun close(code: Int, reason: String?): Boolean = true

        override fun cancel() = Unit
    }

    private data class MessageFetchCall(
        val tabId: String,
        val after: String?,
        val before: String?,
        val limit: Int?,
    )

    private class ScriptedApiClient : AgentsTermApiClient() {
        val sockets = mutableListOf<FakeSocket>()
        val messageCalls = mutableListOf<MessageFetchCall>()
        val toolDetailCalls = mutableListOf<ToolCallDetailKey>()
        val messagesByTab = mutableMapOf<String, MutableList<ChatMessage>>()
        val toolDetailsByKey = mutableMapOf<ToolCallDetailKey, ToolCallItem>()
        var failNextMessageGets = 0
        var failMessageGetError: Throwable = IOException("Daemon restarting")
        var failNextToolDetailGet = false

        override suspend fun markRead(config: ConnectionConfig, tabId: String) = Unit

        override suspend fun deleteTab(config: ConnectionConfig, tabId: String): DeleteTabResponse =
            DeleteTabResponse(ok = true)

        override fun openWebSocket(
            config: ConnectionConfig,
            onOpen: () -> Unit,
            onEvent: (WsServerEnvelope) -> Unit,
            onClosed: (String?, Int?) -> Unit,
        ): WebSocket = FakeSocket(onOpen, onEvent, onClosed).also { sockets.add(it) }

        override suspend fun getTabMessages(
            config: ConnectionConfig,
            tabId: String,
            after: String?,
            before: String?,
            limit: Int?,
        ): TabMessagesResponse {
            messageCalls.add(MessageFetchCall(tabId, after, before, limit))
            if (failNextMessageGets > 0) {
                failNextMessageGets--
                throw failMessageGetError
            }
            val all = messagesByTab[tabId].orEmpty().toList()
            val tab =
                TabRecord(
                    id = tabId,
                    title = "Tab $tabId",
                    agent = "claude",
                    cwd = "/work",
                    status = if (all.lastOrNull()?.status == "streaming") "working" else "idle",
                    lastMessagePreview = all.lastOrNull()?.text,
                    messageCount = all.size,
                    lastMessageId = all.lastOrNull()?.id,
                )
            return when {
                after != null -> {
                    val pos = all.indexOfFirst { it.id == after }
                    if (pos >= 0) {
                        TabMessagesResponse(
                            tab = tab,
                            messages = all.subList(pos + 1, all.size),
                            hasMore = false,
                            totalCount = all.size,
                            incremental = true,
                        )
                    } else {
                        val size = limit ?: MESSAGES_PAGE_SIZE
                        val start = (all.size - size).coerceAtLeast(0)
                        TabMessagesResponse(
                            tab = tab,
                            messages = all.subList(start, all.size),
                            hasMore = start > 0,
                            totalCount = all.size,
                            incremental = false,
                        )
                    }
                }

                before != null -> {
                    val pos = all.indexOfFirst { it.id == before }
                    val size = limit ?: MESSAGES_PAGE_SIZE
                    val start = (pos - size).coerceAtLeast(0)
                    TabMessagesResponse(
                        tab = tab,
                        messages = if (pos > 0) all.subList(start, pos) else emptyList(),
                        hasMore = start > 0,
                        totalCount = all.size,
                        incremental = false,
                    )
                }

                else -> {
                    val size = limit ?: MESSAGES_PAGE_SIZE
                    val start = (all.size - size).coerceAtLeast(0)
                    TabMessagesResponse(
                        tab = tab,
                        messages = all.subList(start, all.size),
                        hasMore = start > 0,
                        totalCount = all.size,
                        incremental = false,
                    )
                }
            }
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
        role: String = "assistant",
        text: String = "Message $id",
        status: String = "complete",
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

    private fun tabFor(tabId: String, msgs: List<ChatMessage>): TabRecord =
        TabRecord(
            id = tabId,
            title = "Tab $tabId",
            agent = "claude",
            cwd = "/work",
            status = if (msgs.lastOrNull()?.status == "streaming") "working" else "idle",
            lastMessagePreview = msgs.lastOrNull()?.text,
            messageCount = msgs.size,
            lastMessageId = msgs.lastOrNull()?.id,
        )

    @Test
    fun reconnectSkipsUnchangedTabsAndUsesIncrementalAfterForChangedOrStreamingTabs() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = ScriptedApiClient()
        val initialMsgs =
            mutableListOf(
                msg("m1", role = "user", createdAt = 1L),
                msg("m2", role = "assistant", createdAt = 2L),
            )
        api.messagesByTab["tab_1"] = initialMsgs
        val repo =
            AgentsTermRepository(
                api = api,
                settings = MemorySettings(testConfig),
                ioDispatcher = dispatcher,
            )

        repo.connect(testConfig)
        api.sockets[0].emitOpen()
        api.sockets[0].emitEvent(
            WsServerEnvelope(
                type = "snapshot",
                tabs = listOf(tabFor("tab_1", initialMsgs)),
                activeTabId = "tab_1",
            ),
        )
        runCurrent()
        assertEquals(1, api.messageCalls.size)
        assertEquals(
            MessageFetchCall("tab_1", after = null, before = null, limit = 20),
            api.messageCalls[0],
        )
        val cachedM1 = repo.state.value.activeMessages[0]
        val cachedM2 = repo.state.value.activeMessages[1]

        // Reconnect with identical (messageCount, lastMessageId) and finalized tail -> ZERO
        // fetches!
        api.sockets[0].emitClosed()
        advanceTimeBy(2_000L)
        runCurrent()
        api.sockets[1].emitOpen()
        api.sockets[1].emitEvent(
            WsServerEnvelope(
                type = "snapshot",
                tabs = listOf(tabFor("tab_1", initialMsgs)),
                activeTabId = "tab_1",
            ),
        )
        runCurrent()
        assertEquals(
            "Unchanged finalized tab must skip HTTP fetch on reconnect",
            1,
            api.messageCalls.size,
        )
        assertSame(cachedM1, repo.state.value.activeMessages[0])
        assertSame(cachedM2, repo.state.value.activeMessages[1])

        // While disconnected, a new streaming turn starts (m3 + m4). Reconnect fetches ?after=m2
        // only.
        initialMsgs.add(msg("m3", role = "user", createdAt = 3L))
        initialMsgs.add(
            msg("m4", role = "assistant", text = "Part 1", status = "streaming", createdAt = 4L),
        )
        api.sockets[1].emitClosed()
        advanceTimeBy(2_000L)
        runCurrent()
        api.sockets[2].emitOpen()
        api.sockets[2].emitEvent(
            WsServerEnvelope(
                type = "snapshot",
                tabs = listOf(tabFor("tab_1", initialMsgs)),
                activeTabId = "tab_1",
            ),
        )
        runCurrent()
        assertEquals(2, api.messageCalls.size)
        assertEquals(
            MessageFetchCall("tab_1", after = "m2", before = null, limit = 20),
            api.messageCalls[1],
        )
        assertEquals(listOf("m1", "m2", "m3", "m4"), repo.state.value.activeMessages.map { it.id })
        assertSame(
            "Immutable prefix m1 must keep object identity",
            cachedM1,
            repo.state.value.activeMessages[0],
        )
        assertSame(
            "Immutable prefix m2 must keep object identity",
            cachedM2,
            repo.state.value.activeMessages[1],
        )

        // Reconnect while tail m4 was streaming (and daemon finished m4) -> fetches ?after=m3 only!
        initialMsgs[3] =
            msg(
                "m4",
                role = "assistant",
                text = "Part 1 + done",
                status = "complete",
                createdAt = 4L,
            )
        api.sockets[2].emitClosed()
        advanceTimeBy(2_000L)
        runCurrent()
        api.sockets[3].emitOpen()
        api.sockets[3].emitEvent(
            WsServerEnvelope(
                type = "snapshot",
                tabs = listOf(tabFor("tab_1", initialMsgs)),
                activeTabId = "tab_1",
            ),
        )
        runCurrent()
        assertEquals(3, api.messageCalls.size)
        assertEquals(
            MessageFetchCall("tab_1", after = "m3", before = null, limit = 20),
            api.messageCalls[2],
        )
        assertEquals("Part 1 + done", repo.state.value.activeMessages[3].text)
        assertSame(cachedM1, repo.state.value.activeMessages[0])
    }

    @Test
    fun foregroundResumeUsesIncrementalAfterProbe() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = ScriptedApiClient()
        val msgs = mutableListOf(msg("m1", createdAt = 1L), msg("m2", createdAt = 2L))
        api.messagesByTab["tab_1"] = msgs
        val repo =
            AgentsTermRepository(
                api = api,
                settings = MemorySettings(testConfig),
                ioDispatcher = dispatcher,
            )

        repo.connect(testConfig)
        api.sockets[0].emitOpen()
        api.sockets[0].emitEvent(
            WsServerEnvelope(
                type = "snapshot",
                tabs = listOf(tabFor("tab_1", msgs)),
                activeTabId = "tab_1",
            ),
        )
        runCurrent()
        val cachedM1 = repo.state.value.activeMessages[0]

        repo.onBackground()
        repo.ensureConnectedOnForeground()
        runCurrent()
        assertEquals(2, api.messageCalls.size)
        assertEquals(
            MessageFetchCall("tab_1", after = "m2", before = null, limit = 20),
            api.messageCalls[1],
        )
        assertSame(cachedM1, repo.state.value.activeMessages[0])
    }

    @Test
    fun paginationLoads20PerPageAndPrependsOlderMessagesPreservingExistingReferences() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = ScriptedApiClient()
        val all = (1..25).map { i -> msg("m$i", createdAt = i.toLong()) }.toMutableList()
        api.messagesByTab["tab_1"] = all
        val repo =
            AgentsTermRepository(
                api = api,
                settings = MemorySettings(testConfig),
                ioDispatcher = dispatcher,
            )

        repo.connect(testConfig)
        api.sockets[0].emitOpen()
        api.sockets[0].emitEvent(
            WsServerEnvelope(
                type = "snapshot",
                tabs = listOf(tabFor("tab_1", all)),
                activeTabId = "tab_1",
            ),
        )
        runCurrent()

        assertEquals(20, repo.state.value.activeMessages.size)
        assertEquals("m6", repo.state.value.activeMessages.first().id)
        assertEquals("m25", repo.state.value.activeMessages.last().id)
        assertTrue(repo.state.value.activeTabHistoryState.hasMoreBefore)
        val cachedM6 = repo.state.value.activeMessages.first()

        // First older-page attempt fails -> surfaces olderPageError, keeps existing messages.
        api.failNextMessageGets = 1
        repo.loadOlderMessages("tab_1")
        runCurrent()
        assertEquals(20, repo.state.value.activeMessages.size)
        assertTrue(repo.state.value.activeTabHistoryState.olderPageError != null)

        // Retry succeeds -> prepends m1..m5 cleanly and clears hasMoreBefore.
        repo.loadOlderMessages("tab_1")
        runCurrent()
        assertEquals(
            MessageFetchCall("tab_1", after = null, before = "m6", limit = 20),
            api.messageCalls.last(),
        )
        assertEquals((1..25).map { "m$it" }, repo.state.value.activeMessages.map { it.id })
        assertSame(cachedM6, repo.state.value.activeMessages[5])
        assertFalse(repo.state.value.activeTabHistoryState.hasMoreBefore)
        assertNull(repo.state.value.activeTabHistoryState.olderPageError)
    }

    @Test
    fun issue166FailedInitialFetchRecoversAfterNewWsMessageWithoutDuplicates() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = ScriptedApiClient()
        val serverMsgs = (1..18).map { i -> msg("m$i", createdAt = i.toLong()) }.toMutableList()
        api.messagesByTab["tab_1"] = serverMsgs
        // Fail initial GET and the automatic recovery triggered by WS; succeed on retry/backoff.
        api.failNextMessageGets = 2
        val repo =
            AgentsTermRepository(
                api = api,
                settings = MemorySettings(testConfig),
                ioDispatcher = dispatcher,
            )

        repo.connect(testConfig)
        api.sockets[0].emitOpen()
        api.sockets[0].emitEvent(
            WsServerEnvelope(
                type = "snapshot",
                tabs = listOf(tabFor("tab_1", serverMsgs)),
                activeTabId = "tab_1",
            ),
        )
        runCurrent()

        // Cold populated tab failed its initial history GET -> must be marked unsynced with error.
        val afterFail = repo.state.value.activeTabHistoryState
        assertFalse(afterFail.isLoading)
        assertFalse(afterFail.isSynced)
        assertTrue(afterFail.historyError != null)
        assertTrue(repo.state.value.activeMessages.isEmpty())

        // A new WS message arrives while initial history is still unavailable (#166 scenario).
        val newMsg = msg("m19", role = "user", text = "Follow up", createdAt = 19L)
        serverMsgs.add(newMsg)
        api.sockets[0].emitEvent(
            WsServerEnvelope(type = "message_created", tabId = "tab_1", message = newMsg),
        )
        runCurrent()
        // The second GET also failed, so UI has [m19] but still knows history is incomplete!
        assertEquals(listOf("m19"), repo.state.value.activeMessages.map { it.id })
        assertFalse(repo.state.value.activeTabHistoryState.isSynced)
        assertTrue(repo.state.value.activeTabHistoryState.historyError != null)

        // Endpoint recovers -> automatic backoff retry restores all 19 messages in order, no dupes!
        advanceTimeBy(1_500L)
        runCurrent()
        val recovered = repo.state.value.activeMessages
        assertEquals((1..19).map { "m$it" }, recovered.map { it.id })
        assertTrue(repo.state.value.activeTabHistoryState.isSynced)
        assertNull(repo.state.value.activeTabHistoryState.historyError)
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
                status = "running",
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
            WsServerEnvelope(
                type = "snapshot",
                tabs = listOf(tabFor("tab_1", emptyList())),
                activeTabId = "tab_1",
            ),
        )
        runCurrent()

        // First load fails -> Error state.
        api.failNextToolDetailGet = true
        repo.loadToolCallDetails("tab_1", "m1", "tc_1", expectedStatus = "running")
        runCurrent()
        assertTrue(repo.toolCallDetails.value[key] is ToolCallDetailState.Error)

        // Retry succeeds -> Loaded state and cached for subsequent requests with same status.
        repo.loadToolCallDetails("tab_1", "m1", "tc_1", expectedStatus = "running", force = true)
        runCurrent()
        val loadedRunning = repo.toolCallDetails.value[key] as ToolCallDetailState.Loaded
        assertEquals("running...", loadedRunning.output)
        assertEquals(2, api.toolDetailCalls.size)

        repo.loadToolCallDetails("tab_1", "m1", "tc_1", expectedStatus = "running")
        runCurrent()
        assertEquals(
            "Cached tool details must not re-fetch for same status",
            2,
            api.toolDetailCalls.size,
        )

        // Status transitions running -> done: force refresh loads completed output.
        api.toolDetailsByKey[key] =
            api.toolDetailsByKey[key]!!.copy(output = "all passed", status = "done")
        repo.loadToolCallDetails("tab_1", "m1", "tc_1", expectedStatus = "done", force = true)
        runCurrent()
        val loadedDone = repo.toolCallDetails.value[key] as ToolCallDetailState.Loaded
        assertEquals("all passed", loadedDone.output)
        assertEquals(3, api.toolDetailCalls.size)

        // Deleting the tab evicts its cached tool details.
        repo.deleteTab("tab_1")
        runCurrent()
        assertNull(repo.toolCallDetails.value[key])
    }
}
