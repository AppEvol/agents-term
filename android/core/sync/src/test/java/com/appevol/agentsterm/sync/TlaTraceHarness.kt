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
import com.appevol.agentsterm.data.WsClientMessage
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.decodeAgentsTermJson
import com.appevol.agentsterm.data.settings.ConnectionSettings
import com.appevol.agentsterm.testing.RepoTestInput
import com.appevol.agentsterm.testing.TestIo
import com.appevol.agentsterm.testing.TestSandbox
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString

internal object TlcTraceValidator {
    private val tlaJarPath: String by lazy {
        val result = TestIo.runRepoScript(RepoTestInput.TLA_RUNNER_SCRIPT, "--ensure-jar")
        val output = result.output.trim()
        check(!result.timedOut && result.exitCode == 0) {
            "Failed to prepare tla2tools.jar (exit=${result.exitCode}):\n$output"
        }
        output.lineSequence().last().trim()
    }

    fun validateTrace(
        traceModuleSource: String,
        label: String,
        specName: String = "TabHistorySyncTrace",
    ) {
        TestSandbox.create("tla-trace-$label-").use { sandbox ->
            val metaDir = sandbox.dir("meta")
            sandbox.file("TraceData.tla").writeText(traceModuleSource)
            val result =
                TestIo.runTlc(
                    tlaJarPath = tlaJarPath,
                    specName = specName,
                    workDir = sandbox.root,
                    metaDir = metaDir,
                    timeoutSeconds = 60,
                )
            if (result.timedOut || result.exitCode != 0) {
                val lines = result.output.lines()
                val errors = lines.filter { it.startsWith("Error:") }.joinToString("\n")
                val tail = lines.takeLast(20).joinToString("\n")
                val stepSnippet = extractTraceSnippet(traceModuleSource, result.output)
                throw AssertionError(
                    "TLC trace validation failed for '$label' " +
                        "(exit=${result.exitCode}):\n$errors\n---\n$tail$stepSnippet",
                )
            }
        }
    }

    private fun extractTraceSnippet(traceModuleSource: String, tlcOutput: String): String {
        val lastIdx =
            Regex("""/\\ idx = (\d+)""")
                .findAll(tlcOutput)
                .lastOrNull()
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull() ?: return ""
        val stepIndex = lastIdx - 1
        val pos = traceModuleSource.indexOf("step |-> $stepIndex,")
        if (pos < 0) return ""
        val from = (pos - 800).coerceAtLeast(0)
        val to = (pos + 900).coerceAtMost(traceModuleSource.length)
        return "\nTrace around step $stepIndex:\n" + traceModuleSource.substring(from, to)
    }
}

internal class TlaTraceRecorder(private val allTabs: List<String>) {
    private val records = mutableListOf<String>()

    fun record(
        action: String,
        connected: Boolean,
        gen: Int,
        serverTabs: Set<String>,
        serverMsgs: Map<String, List<ChatMessage>>,
        serverTabStatuses: Map<String, TabStatus>,
        repo: AgentsTermRepository,
    ) {
        val step = records.size
        val uiState = repo.snapshotState()
        val chromeState = repo.chromeState.value
        val effState = repo.snapshotStateWithPendingDeltas()
        val clientTabs = uiState.tabs.map { it.id }.toSet()
        val clientTabStatuses = uiState.tabs.associate { it.id to it.status }
        val selected = uiState.selectedTabId ?: "NONE"
        val rec = buildString {
            append("  [\n")
            append("    step |-> ").append(step).append(",\n")
            append("    action |-> ").append(tlaStr(action)).append(",\n")
            append("    connected |-> ").append(if (connected) "TRUE" else "FALSE").append(",\n")
            append("    hasLiveSnapshot |-> ")
                .append(if (uiState.isWorkspaceSynced) "TRUE" else "FALSE")
                .append(",\n")
            append("    gen |-> ").append(gen).append(",\n")
            append("    serverTabs |-> ").append(tlaStringSet(serverTabs)).append(",\n")
            append("    clientTabs |-> ").append(tlaStringSet(clientTabs)).append(",\n")
            append("    selectedTab |-> ").append(tlaStr(selected)).append(",\n")
            append("    syncedTabs |-> ").append(tlaStringSet(uiState.syncedTabIds)).append(",\n")
            append("    loadingTabs |-> ").append(tlaStringSet(uiState.loadingTabIds)).append(",\n")
            append("    syncingTabs |-> ")
                .append(tlaStringSet(uiState.syncingLatestTabIds))
                .append(",\n")
            append("    clientFinishedTabs |-> ")
                .append(tlaStringSet(uiState.finishedTabIds))
                .append(",\n")
            append("    clientChromeFinishedTabs |-> ")
                .append(tlaStringSet(chromeState.finishedTabIds))
                .append(",\n")
            append("    serverTabStatus |-> ")
                .append(tlaTabStatusMap(serverTabStatuses))
                .append(",\n")
            append("    clientTabStatus |-> ")
                .append(tlaTabStatusMap(clientTabStatuses))
                .append(",\n")
            append("    serverMsgs |-> ").append(tlaTabMsgsMap(serverMsgs)).append(",\n")
            append("    clientMsgs |-> ").append(tlaTabMsgsMap(uiState.messagesByTab)).append(",\n")
            append("    effectiveMsgs |-> ")
                .append(tlaTabMsgsMap(effState.messagesByTab))
                .append("\n")
            append("  ]")
        }
        records.add(rec)
    }

    fun toTlaModule(): String = buildString {
        append("---- MODULE TraceData ----\n")
        append("EXTENDS Integers, Sequences\n\n")
        append("TraceTabs == ").append(tlaStringSet(allTabs.toSet())).append("\n\n")
        append("Trace == <<\n")
        append(records.joinToString(",\n"))
        append("\n>>\n")
        append("====\n")
    }

    private fun tlaStr(value: String): String = "\"$value\""

    private fun tlaStringSet(values: Set<String>): String =
        values.sorted().joinToString(prefix = "{", postfix = "}", separator = ", ") { tlaStr(it) }

    private fun tlaTabStatusMap(map: Map<String, TabStatus>): String {
        val entries = allTabs.map { tabId ->
            val statusStr =
                when (map[tabId]) {
                    TabStatus.WORKING -> "working"
                    TabStatus.DONE -> "done"
                    else -> "idle"
                }
            "$tabId |-> ${tlaStr(statusStr)}"
        }
        return entries.joinToString(prefix = "[", postfix = "]", separator = ", ")
    }

    private fun tlaTabMsgsMap(map: Map<String, List<ChatMessage>>): String {
        val entries = allTabs.map { tabId -> "$tabId |-> ${tlaMsgSeq(map[tabId].orEmpty())}" }
        return entries.joinToString(prefix = "[", postfix = "]", separator = ", ")
    }

    private fun tlaMsgSeq(msgs: List<ChatMessage>): String {
        if (msgs.isEmpty()) return "<<>>"
        return msgs.joinToString(prefix = "<<", postfix = ">>", separator = ", ") { msg ->
            val numericId = msg.id.removePrefix("m").toInt()
            val tlaStatus = if (msg.status == MessageStatus.STREAMING) "streaming" else "done"
            "[id |-> $numericId, status |-> ${tlaStr(tlaStatus)}, " +
                "textLen |-> ${msg.text.length}, thinkLen |-> ${(msg.thinking ?: "").length}]"
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class TabSyncVerificationHarness(
    private val testScope: TestScope,
    dispatcher: TestDispatcher,
    val allTabs: List<String> = listOf("t1", "t2"),
    val deltaFlushIntervalMs: Long = 50L,
    val recorder: TlaTraceRecorder = TlaTraceRecorder(allTabs),
) {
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

    class FakeSocket(
        private val onOpenCb: () -> Unit,
        private val onEventCb: (WsServerEvent) -> Unit,
        private val onClosedCb: (String?, Int?) -> Unit,
        private val onClientSend: (FakeSocket, String) -> Unit,
    ) : WebSocket {
        var closed = false
            private set

        var subscribedTabId: String? = null
        val outboundFifo = ArrayDeque<WsServerEvent>()

        fun emitOpen() = onOpenCb()

        fun emitEvent(ev: WsServerEvent) {
            if (!closed) onEventCb(ev)
        }

        fun emitClosed(reason: String = "EOF") {
            if (!closed) {
                closed = true
                subscribedTabId = null
                outboundFifo.clear()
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
            subscribedTabId = null
            outboundFifo.clear()
            return true
        }

        override fun cancel() {
            closed = true
            subscribedTabId = null
            outboundFifo.clear()
        }
    }

    class PendingGet(
        val tabId: String,
        val before: String?,
        val capturedResponse: TabMessagesResponse,
        private val deferred: CompletableDeferred<TabMessagesResponse>,
    ) {
        var onBeforeReturn: (() -> Unit)? = null

        fun isCompleted(): Boolean = deferred.isCompleted

        fun complete() {
            deferred.complete(capturedResponse)
        }
    }

    private inner class ControllableApi : AgentsTermApiClient() {
        val sockets = mutableListOf<FakeSocket>()
        val pendingGets = mutableListOf<PendingGet>()
        val subscribeLog = mutableListOf<WsClientMessage.TabSubscribe>()
        var autoCompleteGets = false

        override suspend fun markRead(config: ConnectionConfig, tabId: String) = Unit

        override suspend fun deleteTab(config: ConnectionConfig, tabId: String): DeleteTabResponse =
            DeleteTabResponse(ok = true, prunedTabIds = emptyList())

        override fun openWebSocket(
            config: ConnectionConfig,
            onOpen: () -> Unit,
            onEvent: (WsServerEvent) -> Unit,
            onClosed: (String?, Int?) -> Unit,
        ): WebSocket =
            FakeSocket(onOpen, onEvent, onClosed, ::handleClientWsSend).also { sockets.add(it) }

        override suspend fun getTabMessages(
            config: ConnectionConfig,
            tabId: String,
            afterSeq: Long?,
            before: String?,
            limit: Int?,
        ): TabMessagesResponse {
            val captured = buildOlderMessagesResponse(tabId, before, limit)
            if (autoCompleteGets) return captured
            val deferred = CompletableDeferred<TabMessagesResponse>()
            val pending = PendingGet(tabId, before, captured, deferred)
            pendingGets.add(pending)
            val result = deferred.await()
            pending.onBeforeReturn?.invoke()
            return result
        }
    }

    private val api = ControllableApi()
    private val config = ConnectionConfig(host = "127.0.0.1", port = 7501, token = "tok")
    private var virtualClockMs = 1_000L
    private var msgSeq = 0

    val serverTabs = linkedSetOf<String>()
    val serverMsgs = mutableMapOf<String, MutableList<ChatMessage>>()
    private val serverTabSeq = mutableMapOf<String, Long>()
    private val serverMsgSeq = mutableMapOf<String, MutableMap<String, Long>>()
    private val streamEpoch = "tla_epoch_1"
    var holdWsFifo: Boolean = false
    var connected = false
        private set

    var gen = 1
        private set

    val repo =
        AgentsTermRepository(
            api = api,
            settings = MemorySettings(config),
            reconnectBaseDelayMs = 60_000L,
            reconnectMaxDelayMs = 60_000L,
            deltaFlushIntervalMs = deltaFlushIntervalMs,
            clockMs = { virtualClockMs },
            ioDispatcher = dispatcher,
        )

    private val currentSocket: FakeSocket
        get() = api.sockets.last()

    fun pendingGets(): List<PendingGet> = api.pendingGets.filterNot { it.isCompleted() }

    fun pendingFifoSize(): Int =
        if (connected && api.sockets.isNotEmpty()) currentSocket.outboundFifo.size else 0

    fun subscribeCalls(): List<WsClientMessage.TabSubscribe> = api.subscribeLog.toList()

    private fun enqueueOrDeliver(sock: FakeSocket, ev: WsServerEvent) {
        if (sock.closed) return
        if (holdWsFifo || sock.outboundFifo.isNotEmpty()) {
            sock.outboundFifo.addLast(ev)
        } else {
            sock.emitEvent(ev)
        }
    }

    private fun handleClientWsSend(sock: FakeSocket, raw: String) {
        when (val req = decodeAgentsTermJson<WsClientMessage>(raw)) {
            is WsClientMessage.TabSubscribe -> {
                api.subscribeLog.add(req)
                if (req.tabId !in serverTabs) {
                    sock.subscribedTabId = null
                    return
                }
                sock.subscribedTabId = req.tabId
                val sync = buildTabSyncEnvelope(req)
                enqueueOrDeliver(sock, sync)
            }
            is WsClientMessage.TabUnsubscribe -> {
                if (req.tabId == null || sock.subscribedTabId == req.tabId) {
                    sock.subscribedTabId = null
                }
            }
            else -> Unit
        }
    }

    fun deliverNextFifoFrame(): WsServerEvent? {
        if (!connected || currentSocket.outboundFifo.isEmpty()) return null
        val frame = currentSocket.outboundFifo.removeFirst()
        currentSocket.emitEvent(frame)
        testScope.runCurrent()
        val action =
            when (frame) {
                is WsServerEvent.TabSync -> "tab_sync"
                is WsServerEvent.MessageDelta -> "ws_delta"
                is WsServerEvent.MessageCreated -> "server_create_message"
                is WsServerEvent.MessageUpdated -> "server_finish_message"
                else -> "tab_sync"
            }
        record(action)
        return frame
    }

    fun deliverAllFifo() {
        while (connected && currentSocket.outboundFifo.isNotEmpty()) {
            deliverNextFifoFrame()
        }
    }

    fun connectInitial(initialTabs: List<String> = emptyList()) {
        initialTabs.forEach { tabId ->
            serverTabs.add(tabId)
            serverMsgs.putIfAbsent(tabId, mutableListOf())
            serverTabSeq.putIfAbsent(tabId, 0L)
            serverMsgSeq.putIfAbsent(tabId, mutableMapOf())
        }
        repo.connect(config)
        testScope.runCurrent()
        currentSocket.emitOpen()
        connected = true
        currentSocket.emitEvent(
            WsServerEvent.Snapshot(
                tabs = serverTabRecords(),
                streamEpoch = streamEpoch,
            ),
        )
        testScope.runCurrent()
        record("init")
    }

    fun serverCreateTab(tabId: String) {
        serverTabs.add(tabId)
        serverMsgs[tabId] = mutableListOf()
        serverTabSeq[tabId] = 0L
        serverMsgSeq[tabId] = mutableMapOf()
        if (connected) {
            currentSocket.emitEvent(WsServerEvent.TabCreated(tab = tabRecord(tabId)))
            testScope.runCurrent()
        }
        record("server_create_tab")
    }

    fun serverCreateMessage(
        tabId: String,
        status: MessageStatus = MessageStatus.STREAMING,
        text: String = "",
        thinking: String = "",
    ): ChatMessage {
        msgSeq += 1
        val msg =
            ChatMessage(
                id = "m$msgSeq",
                tabId = tabId,
                role = MessageRole.ASSISTANT,
                text = text,
                thinking = thinking.ifEmpty { null },
                status = status,
                createdAt = msgSeq.toLong(),
            )
        serverMsgs.getOrPut(tabId) { mutableListOf() }.add(msg)
        val seq = (serverTabSeq[tabId] ?: 0L) + 1L
        serverTabSeq[tabId] = seq
        serverMsgSeq.getOrPut(tabId) { mutableMapOf() }[msg.id] = seq
        if (connected && currentSocket.subscribedTabId == tabId) {
            enqueueOrDeliver(
                currentSocket,
                WsServerEvent.MessageCreated(
                    tabId = tabId,
                    seq = seq,
                    message = msg,
                ),
            )
            testScope.runCurrent()
        }
        record("server_create_message")
        return msg
    }

    fun serverStreamDelta(
        tabId: String,
        textDelta: String? = null,
        thinkingDelta: String? = null,
        advanceClockMs: Long = 10L,
    ) {
        virtualClockMs += advanceClockMs
        val list = serverMsgs[tabId] ?: error("Unknown tab $tabId")
        val tail = list.last()
        check(tail.status == MessageStatus.STREAMING) {
            "Cannot stream delta to non-streaming message"
        }
        val updated =
            tail.copy(
                text = tail.text + (textDelta ?: ""),
                thinking =
                    if (thinkingDelta != null) (tail.thinking ?: "") + thinkingDelta
                    else tail.thinking,
            )
        list[list.lastIndex] = updated
        val seq = (serverTabSeq[tabId] ?: 0L) + 1L
        serverTabSeq[tabId] = seq
        serverMsgSeq.getOrPut(tabId) { mutableMapOf() }[tail.id] = seq
        if (connected && currentSocket.subscribedTabId == tabId) {
            enqueueOrDeliver(
                currentSocket,
                WsServerEvent.MessageDelta(
                    tabId = tabId,
                    seq = seq,
                    messageId = tail.id,
                    textDelta = textDelta,
                    thinkingDelta = thinkingDelta,
                ),
            )
            testScope.runCurrent()
        }
        record("ws_delta")
    }

    fun serverFinishMessage(tabId: String) {
        val list = serverMsgs[tabId] ?: error("Unknown tab $tabId")
        val tail = list.last()
        val done = tail.copy(status = MessageStatus.COMPLETE)
        list[list.lastIndex] = done
        val seq = (serverTabSeq[tabId] ?: 0L) + 1L
        serverTabSeq[tabId] = seq
        serverMsgSeq.getOrPut(tabId) { mutableMapOf() }[done.id] = seq
        if (connected && currentSocket.subscribedTabId == tabId) {
            enqueueOrDeliver(
                currentSocket,
                WsServerEvent.MessageUpdated(
                    tabId = tabId,
                    seq = seq,
                    message = done,
                ),
            )
            testScope.runCurrent()
        }
        record("server_finish_message")
    }

    fun deliverTabUpdated(tabId: String) {
        if (connected && tabId in serverTabs) {
            currentSocket.emitEvent(WsServerEvent.TabUpdated(tab = tabRecord(tabId)))
            testScope.runCurrent()
        }
        record("tab_updated")
    }

    fun reconnectOpenOnly() {
        check(!connected) { "Already connected" }
        repo.connect(config)
        testScope.runCurrent()
        currentSocket.emitOpen()
        connected = true
        testScope.runCurrent()
        record("reconnect_open")
    }

    fun deliverReconnectSnapshot() {
        check(connected) { "Must be open before delivering snapshot" }
        currentSocket.emitEvent(
            WsServerEvent.Snapshot(
                tabs = serverTabRecords(),
                streamEpoch = streamEpoch,
            ),
        )
        testScope.runCurrent()
        record("ws_snapshot")
    }

    fun serverDeleteTab(tabId: String, recordStep: Boolean = true) {
        serverTabs.remove(tabId)
        serverMsgs.remove(tabId)
        serverTabSeq.remove(tabId)
        serverMsgSeq.remove(tabId)
        if (connected) {
            if (currentSocket.subscribedTabId == tabId) {
                currentSocket.subscribedTabId = null
            }
            currentSocket.emitEvent(WsServerEvent.TabDeleted(tabId = tabId))
            testScope.runCurrent()
        }
        if (recordStep) {
            record("tab_deleted")
        }
    }

    fun selectTab(tabId: String) {
        repo.selectTab(tabId)
        testScope.runCurrent()
        record("select_tab")
    }

    fun backgroundUnsubscribe() {
        repo.onBackground()
        testScope.runCurrent()
        record("tab_unsubscribe")
    }

    fun foregroundResubscribe() {
        repo.ensureConnectedOnForeground()
        testScope.runCurrent()
        record("tab_subscribe")
    }

    fun startLoadOlder(tabId: String) {
        repo.loadOlderMessages(tabId)
        testScope.runCurrent()
        record("http_older_start")
    }

    fun completePendingGet(pending: PendingGet, action: String = "http_older_ok") {
        pending.complete()
        testScope.runCurrent()
        record(action)
    }

    fun flushPendingTimer() {
        virtualClockMs += deltaFlushIntervalMs + 10L
        testScope.advanceTimeBy(deltaFlushIntervalMs + 10L)
        testScope.runCurrent()
        record("flush_pending")
    }

    fun disconnect() {
        check(connected) { "Already disconnected" }
        connected = false
        gen += 1
        currentSocket.emitClosed("network drop")
        testScope.runCurrent()
        record("disconnect")
    }

    fun reconnectSnapshot() {
        check(!connected) { "Already connected" }
        repo.connect(config)
        testScope.runCurrent()
        currentSocket.emitOpen()
        connected = true
        currentSocket.emitEvent(
            WsServerEvent.Snapshot(
                tabs = serverTabRecords(),
                streamEpoch = streamEpoch,
            ),
        )
        testScope.runCurrent()
        record("ws_snapshot")
    }

    fun settleAndCheck() {
        holdWsFifo = false
        fun drainAll() {
            var guard = 0
            while (guard < 25) {
                guard += 1
                var progressed = false
                while (connected && currentSocket.outboundFifo.isNotEmpty()) {
                    currentSocket.emitEvent(currentSocket.outboundFifo.removeFirst())
                    testScope.runCurrent()
                    progressed = true
                }
                if (pendingGets().isNotEmpty()) {
                    pendingGets().first().complete()
                    testScope.runCurrent()
                    progressed = true
                }
                if (!progressed) break
            }
        }
        drainAll()
        val tabIds = repo.snapshotState().tabs.map { it.id }
        for (tabId in tabIds) {
            if (repo.snapshotState().selectedTabId != tabId) {
                repo.selectTab(tabId)
                testScope.runCurrent()
                drainAll()
            } else {
                // Re-subscribe in case tab was backgrounded/unsubscribed.
                repo.ensureConnectedOnForeground()
                testScope.runCurrent()
                drainAll()
            }
        }
        virtualClockMs += deltaFlushIntervalMs + 10L
        testScope.advanceTimeBy(deltaFlushIntervalMs + 10L)
        testScope.runCurrent()
        drainAll()
        record("settle_check")
    }

    fun close() {
        repo.disconnect()
    }

    private fun record(action: String) {
        recorder.record(
            action = action,
            connected = connected,
            gen = gen,
            serverTabs = serverTabs.toSet(),
            serverMsgs = serverMsgs.mapValues { it.value.toList() },
            serverTabStatuses = serverTabs.associateWith { tabRecord(it).status },
            repo = repo,
        )
    }

    private fun serverTabRecords(): List<TabRecord> = serverTabs.map(::tabRecord)

    private fun tabRecord(tabId: String): TabRecord {
        val msgs = serverMsgs[tabId].orEmpty()
        val lastStatus = msgs.lastOrNull()?.status
        return TabRecord(
            id = tabId,
            title = "Tab $tabId",
            agent = AgentKind.Claude,
            cwd = "/work",
            status =
                when (lastStatus) {
                    MessageStatus.STREAMING -> TabStatus.WORKING
                    MessageStatus.COMPLETE -> TabStatus.DONE
                    else -> TabStatus.IDLE
                },
            lastMessagePreview = msgs.lastOrNull()?.text,
            messageCount = msgs.size,
            lastMessageId = msgs.lastOrNull()?.id,
            seq = serverTabSeq[tabId] ?: 0L,
        )
    }

    private fun buildTabSyncEnvelope(req: WsClientMessage.TabSubscribe): WsServerEvent {
        val tabId = req.tabId
        val all = serverMsgs[tabId].orEmpty().toList()
        val tab = tabRecord(tabId)
        val tabSeq = tab.seq
        val msgSeqs = serverMsgSeq[tabId].orEmpty()
        val size = req.limit ?: MESSAGES_PAGE_SIZE
        val effectiveAfter = if (req.streamEpoch == streamEpoch) req.afterSeq else null
        if (effectiveAfter == tabSeq) {
            return WsServerEvent.TabSync(
                tabId = tabId,
                mode = TabSyncMode.UP_TO_DATE,
                syncId = req.syncId,
                tab = tab,
                messages = emptyList(),
                hasMore = false,
                totalCount = all.size,
                seq = tabSeq,
                streamEpoch = streamEpoch,
                prevMessageId = all.lastOrNull()?.id,
            )
        }
        if (effectiveAfter != null && effectiveAfter < tabSeq) {
            val firstPos = all.indexOfFirst { (msgSeqs[it.id] ?: 0L) > effectiveAfter }
            if (firstPos < 0) {
                return WsServerEvent.TabSync(
                    tabId = tabId,
                    mode = TabSyncMode.UP_TO_DATE,
                    syncId = req.syncId,
                    tab = tab,
                    messages = emptyList(),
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
            hasMore = start > 0,
            totalCount = all.size,
            seq = tabSeq,
            streamEpoch = streamEpoch,
        )
    }

    private fun buildOlderMessagesResponse(
        tabId: String,
        before: String?,
        limit: Int?,
    ): TabMessagesResponse {
        val all = serverMsgs[tabId].orEmpty().toList()
        val tab = tabRecord(tabId)
        val tabSeq = tab.seq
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
}
