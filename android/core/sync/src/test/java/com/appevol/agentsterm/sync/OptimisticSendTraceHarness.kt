package com.appevol.agentsterm.sync

import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageSkillInput
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.OutgoingDeliveryState
import com.appevol.agentsterm.data.PendingOutgoingMessage
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.QueuedMessage
import com.appevol.agentsterm.data.SendMessageResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.TabSyncMode
import com.appevol.agentsterm.data.WsClientMessage
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.decodeAgentsTermJson
import com.appevol.agentsterm.data.settings.ConnectionSettings
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString

internal class OptimisticSendTraceRecorder {
    private val records = mutableListOf<String>()

    fun record(
        action: String,
        serverWorking: Boolean,
        serverDone: Boolean,
        serverMsgs: List<ChatMessage>,
        serverQueue: List<QueuedMessage>,
        hasUnreadWorkingWs: Boolean,
        repo: AgentsTermRepository,
        tabId: String,
    ) {
        val step = records.size
        val ui = repo.snapshotState()
        val chrome = repo.chromeState.value
        val tab = ui.tabs.firstOrNull { it.id == tabId }
        val chromeTab = chrome.tabs.firstOrNull { it.id == tabId }
        val clientWorking = tab?.status == TabStatus.WORKING
        val clientDone = tab?.status == TabStatus.DONE
        val clientFinished = tab != null && ui.isTabFinished(tab)
        val clientChromeFinished = chromeTab != null && chrome.isTabFinished(chromeTab)
        val clientMsgs = ui.messagesByTab[tabId].orEmpty().filter { it.role == MessageRole.USER }
        val clientQueue = tab?.queuedMessages.orEmpty()
        val clientPending = repo.tabStore(tabId)?.pendingOutgoing?.value.orEmpty()
        val rec = buildString {
            append("  [\n")
            append("    step |-> ").append(step).append(",\n")
            append("    action |-> ").append(strLit(action)).append(",\n")
            append("    serverWorking |-> ").append(boolLit(serverWorking)).append(",\n")
            append("    serverDone |-> ").append(boolLit(serverDone)).append(",\n")
            append("    serverMsgs |-> ")
                .append(msgSeqLit(serverMsgs.filter { it.role == MessageRole.USER }))
                .append(",\n")
            append("    serverQueue |-> ").append(queueSeqLit(serverQueue)).append(",\n")
            append("    clientWorking |-> ").append(boolLit(clientWorking)).append(",\n")
            append("    clientDone |-> ").append(boolLit(clientDone)).append(",\n")
            append("    clientFinished |-> ").append(boolLit(clientFinished)).append(",\n")
            append("    clientChromeFinished |-> ")
                .append(boolLit(clientChromeFinished))
                .append(",\n")
            append("    hasUnreadWorkingWs |-> ").append(boolLit(hasUnreadWorkingWs)).append(",\n")
            append("    clientMsgs |-> ").append(msgSeqLit(clientMsgs)).append(",\n")
            append("    clientQueue |-> ").append(queueSeqLit(clientQueue)).append(",\n")
            append("    clientPending |-> ").append(pendingSeqLit(clientPending)).append("\n")
            append("  ]")
        }
        records.add(rec)
    }

    fun toTlaModule(): String = buildString {
        append("---- MODULE TraceData ----\n")
        append("EXTENDS Integers, Sequences\n\n")
        append("Trace == <<\n")
        append(records.joinToString(",\n"))
        append("\n>>\n")
        append("====\n")
    }

    private fun boolLit(v: Boolean): String = if (v) "TRUE" else "FALSE"

    private fun strLit(s: String): String = "\"$s\""

    private fun strSetLit(items: Collection<String>): String =
        if (items.isEmpty()) "{}" else items.sorted().joinToString(", ", "{", "}") { strLit(it) }

    private fun msgSeqLit(msgs: List<ChatMessage>): String {
        if (msgs.isEmpty()) return "<<>>"
        return msgs.joinToString(", ", "<<", ">>") { msg ->
            val muts = buildSet {
                msg.clientMutationId?.takeIf { it.isNotBlank() }?.let(::add)
                msg.mergedClientMutationIds.filter { it.isNotBlank() }.forEach(::add)
            }
            "[ id |-> ${strLit(msg.id)}, muts |-> ${strSetLit(muts)} ]"
        }
    }

    private fun queueSeqLit(queue: List<QueuedMessage>): String {
        if (queue.isEmpty()) return "<<>>"
        return queue.joinToString(", ", "<<", ">>") { q -> strLit(q.clientMutationId ?: q.id) }
    }

    private fun pendingSeqLit(pending: List<PendingOutgoingMessage>): String {
        if (pending.isEmpty()) return "<<>>"
        return pending.joinToString(", ", "<<", ">>") { p ->
            val status =
                when (p.deliveryState) {
                    OutgoingDeliveryState.SENDING -> "sending"
                    OutgoingDeliveryState.CONFIRMED_AWAITING_SYNC -> "confirmed"
                    OutgoingDeliveryState.FAILED -> "failed"
                }
            "[ mut |-> ${strLit(p.clientMutationId)}, status |-> ${strLit(status)} ]"
        }
    }
}

internal enum class InFlightOpKind {
    SEND,
    INTERRUPT_DRAIN,
    INTERRUPT_QUEUE,
}

internal class InFlightHttpCall(
    val mutationId: String,
    val text: String,
    val op: InFlightOpKind,
    val sendGate: CompletableDeferred<Result<SendMessageResponse>>? = null,
    val interruptGate: CompletableDeferred<Result<TabRecord?>>? = null,
    var serverHandled: Boolean = false,
    var preparedSendResp: SendMessageResponse? = null,
    var preparedInterruptResp: TabRecord? = null,
    var job: Job? = null,
)

@OptIn(ExperimentalCoroutinesApi::class)
internal class OptimisticSendVerificationHarness(
    private val testScope: TestScope,
    dispatcher: TestDispatcher,
    val recorder: OptimisticSendTraceRecorder = OptimisticSendTraceRecorder(),
) {
    val tabId = "t1"
    var serverWorking = false
        private set

    var serverDone = false
        private set

    val serverMsgs = mutableListOf<ChatMessage>()
    val serverQueue = mutableListOf<QueuedMessage>()
    private var serverSeq = 0L
    private var serverUpdatedAt = 100L
    private var nextMsgNum = 1
    private var nextQueuedNum = 1
    private var clock = 1_000L

    private val wsFifo = ArrayDeque<WsServerEvent>()
    val inFlightCalls = mutableListOf<InFlightHttpCall>()

    private val cfg = ConnectionConfig(host = "127.0.0.1", port = 7501, token = "tok")
    private val settings = InMemoryConnSettings(cfg)
    private val api = ScriptedSendApiClient()
    val repo =
        AgentsTermRepository(
            api = api,
            settings = settings,
            clockMs = { ++clock },
            ioDispatcher = dispatcher,
        )

    private var socket: ScriptedSocket? = null

    fun connectInitial() {
        repo.connect(cfg)
        testScope.runCurrent()
        socket = api.sockets.last()
        socket?.emitOpen()
        testScope.runCurrent()
        socket?.emitEvent(
            WsServerEvent.Snapshot(
                tabs = listOf(currentServerTab()),
                activeTabId = tabId,
            ),
        )
        testScope.runCurrent()
        val sub = api.subscribeReqs.removeLastOrNull()
        if (sub != null) {
            socket?.emitEvent(
                WsServerEvent.TabSync(
                    tabId = tabId,
                    syncId = sub.syncId,
                    mode = TabSyncMode.RESET,
                    seq = serverSeq,
                    tab = currentServerTab(),
                    messages = serverMsgs.toList(),
                ),
            )
            testScope.runCurrent()
        }
        record("init")
    }

    fun clientStartSend(mutationId: String, text: String = "prompt-$mutationId") {
        val gate = CompletableDeferred<Result<SendMessageResponse>>()
        api.nextSendGate = gate
        val call = InFlightHttpCall(mutationId, text, InFlightOpKind.SEND, sendGate = gate)
        inFlightCalls.add(call)
        call.job = testScope.launch {
            repo.outgoingPrompts.sendMessage(
                tabId = tabId,
                text = text,
                clientMutationId = mutationId,
            )
        }
        testScope.runCurrent()
        record("client_start_send")
    }

    fun clientStartInterrupt(
        mutationId: String,
        processQueue: Boolean,
        text: String = "interrupt-$mutationId",
    ) {
        val gate = CompletableDeferred<Result<TabRecord?>>()
        api.nextInterruptGate = gate
        val op =
            if (processQueue) InFlightOpKind.INTERRUPT_DRAIN else InFlightOpKind.INTERRUPT_QUEUE
        val call = InFlightHttpCall(mutationId, text, op, interruptGate = gate)
        inFlightCalls.add(call)
        call.job = testScope.launch {
            repo.outgoingPrompts.interruptTab(
                tabId = tabId,
                processQueue = processQueue,
                text = text,
                overridePermissionMode = null,
                attachmentIds = emptyList(),
                skills = emptyList(),
                attachments = emptyList(),
                clientMutationId = mutationId,
            )
        }
        testScope.runCurrent()
        record("client_start_interrupt")
    }

    fun clientRetryFailed(mutationId: String) {
        val pending =
            repo.tabStore(tabId)?.pendingOutgoing?.value?.firstOrNull {
                it.clientMutationId == mutationId
            } ?: return
        val op =
            when {
                !pending.isInterruptWithPrompt -> InFlightOpKind.SEND
                pending.processQueue -> InFlightOpKind.INTERRUPT_DRAIN
                else -> InFlightOpKind.INTERRUPT_QUEUE
            }
        val call =
            if (op == InFlightOpKind.SEND) {
                val gate = CompletableDeferred<Result<SendMessageResponse>>()
                api.nextSendGate = gate
                InFlightHttpCall(mutationId, pending.text, op, sendGate = gate)
            } else {
                val gate = CompletableDeferred<Result<TabRecord?>>()
                api.nextInterruptGate = gate
                InFlightHttpCall(mutationId, pending.text, op, interruptGate = gate)
            }
        inFlightCalls.add(call)
        call.job = testScope.launch { repo.outgoingPrompts.retry(tabId, mutationId) }
        testScope.runCurrent()
        record("client_retry")
    }

    fun clientDismissFailed(mutationId: String) {
        repo.outgoingPrompts.dismiss(tabId, mutationId)
        testScope.runCurrent()
        record("client_dismiss")
    }

    fun serverHandleCall(call: InFlightHttpCall) {
        check(!call.serverHandled) { "Call ${call.mutationId} already handled by server" }
        call.serverHandled = true
        if (call.op == InFlightOpKind.SEND) {
            handleServerSend(call)
            record("server_handle_send")
        } else {
            handleServerInterrupt(call)
            record("server_handle_interrupt")
        }
    }

    fun serverCompleteTurn() {
        check(serverWorking) { "No active server turn to complete" }
        if (serverQueue.isEmpty()) {
            serverWorking = false
            serverDone = true
            val reply =
                ChatMessage(
                    id = "msg_${nextMsgNum++}",
                    tabId = tabId,
                    role = MessageRole.ASSISTANT,
                    text = "Done.",
                    status = MessageStatus.COMPLETE,
                    createdAt = ++clock,
                    updatedAt = clock,
                )
            serverMsgs.add(reply)
            serverSeq += 1L
            serverUpdatedAt += 10L
            wsFifo.addLast(
                WsServerEvent.MessageCreated(tabId = tabId, seq = serverSeq, message = reply),
            )
            wsFifo.addLast(WsServerEvent.TabUpdated(currentServerTab()))
        } else {
            val drainedMuts = serverQueue.mapNotNull { it.clientMutationId }
            val combinedText = serverQueue.joinToString("\n\n") { it.text }
            serverQueue.clear()
            startServerTurn(combinedText, drainedMuts)
        }
        record("server_complete_turn")
    }

    fun deliverHttpOk(call: InFlightHttpCall) {
        check(call.serverHandled) {
            "Cannot deliver HTTP OK before server handled ${call.mutationId}"
        }
        inFlightCalls.remove(call)
        if (call.sendGate != null) {
            call.sendGate.complete(Result.success(requireNotNull(call.preparedSendResp)))
        } else if (call.interruptGate != null) {
            call.interruptGate.complete(Result.success(call.preparedInterruptResp))
        }
        testScope.runCurrent()
        record("http_ok")
    }

    fun deliverHttpFail(call: InFlightHttpCall, message: String = "network timeout") {
        inFlightCalls.remove(call)
        val err = IOException(message)
        call.sendGate?.complete(Result.failure(err))
        call.interruptGate?.complete(Result.failure(err))
        testScope.runCurrent()
        record("http_fail")
    }

    fun deliverNextWs(): Boolean {
        val next = wsFifo.removeFirstOrNull() ?: return false
        socket?.emitEvent(next)
        testScope.runCurrent()
        record("ws_deliver")
        return true
    }

    fun deliverAllWs() {
        while (deliverNextWs()) {
            // drain
        }
    }

    fun pendingWsCount(): Int = wsFifo.size

    fun deliverTabSync() {
        wsFifo.clear()
        socket?.emitEvent(
            WsServerEvent.TabSync(
                tabId = tabId,
                syncId = 0L,
                mode = TabSyncMode.RESET,
                seq = serverSeq,
                tab = currentServerTab(),
                messages = serverMsgs.toList(),
            ),
        )
        testScope.runCurrent()
        record("tab_sync")
    }

    fun settleAndCheck() {
        // Complete any remaining HTTP calls and drain WS FIFO.
        for (call in inFlightCalls.toList()) {
            if (!call.serverHandled) {
                serverHandleCall(call)
            }
            deliverHttpOk(call)
        }
        deliverAllWs()
        // Dismiss any leftover failed items only if server never committed them.
        val serverCommitted =
            serverMsgs
                .flatMap { listOfNotNull(it.clientMutationId) + it.mergedClientMutationIds }
                .toSet() + serverQueue.mapNotNull { it.clientMutationId }.toSet()
        val leftoverFailed =
            repo.tabStore(tabId)?.pendingOutgoing?.value.orEmpty().filter {
                it.deliveryState == OutgoingDeliveryState.FAILED &&
                    it.clientMutationId !in serverCommitted
            }
        for (failed in leftoverFailed) {
            clientDismissFailed(failed.clientMutationId)
        }
        record("settle_check")
    }

    fun close() {
        for (call in inFlightCalls.toList()) {
            call.job?.cancel()
        }
        inFlightCalls.clear()
        repo.close()
    }

    private fun handleServerSend(call: InFlightHttpCall) {
        val existingMsg = findServerMsgByMutation(call.mutationId)
        if (existingMsg != null) {
            call.preparedSendResp =
                SendMessageResponse(
                    queued = false,
                    userMessage = existingMsg,
                    tab = currentServerTab(),
                )
            return
        }
        val existingQueued = serverQueue.firstOrNull { it.clientMutationId == call.mutationId }
        if (existingQueued != null) {
            call.preparedSendResp =
                SendMessageResponse(
                    queued = true,
                    queuedMessage = existingQueued,
                    tab = currentServerTab(),
                )
            return
        }
        if (serverWorking) {
            val q =
                QueuedMessage(
                    id = "q_${nextQueuedNum++}",
                    text = call.text,
                    createdAt = ++clock,
                    clientMutationId = call.mutationId,
                )
            serverQueue.add(q)
            serverUpdatedAt += 10L
            val tabSnap = currentServerTab()
            wsFifo.addLast(WsServerEvent.TabUpdated(tabSnap))
            call.preparedSendResp =
                SendMessageResponse(queued = true, queuedMessage = q, tab = tabSnap)
        } else {
            val drainedMuts = serverQueue.mapNotNull { it.clientMutationId } + call.mutationId
            val combinedText = (serverQueue.map { it.text } + call.text).joinToString("\n\n")
            serverQueue.clear()
            val msg = startServerTurn(combinedText, drainedMuts)
            call.preparedSendResp =
                SendMessageResponse(
                    queued = false,
                    userMessage = msg,
                    tab = currentServerTab(),
                )
        }
    }

    private fun handleServerInterrupt(call: InFlightHttpCall) {
        val existingMsg = findServerMsgByMutation(call.mutationId)
        val existingQueued = serverQueue.firstOrNull { it.clientMutationId == call.mutationId }
        if (existingMsg != null || existingQueued != null) {
            call.preparedInterruptResp = currentServerTab()
            return
        }
        if (call.op == InFlightOpKind.INTERRUPT_DRAIN) {
            val drainedMuts = serverQueue.mapNotNull { it.clientMutationId } + call.mutationId
            val combinedText = (serverQueue.map { it.text } + call.text).joinToString("\n\n")
            serverQueue.clear()
            startServerTurn(combinedText, drainedMuts)
            call.preparedInterruptResp = currentServerTab()
        } else {
            val q =
                QueuedMessage(
                    id = "q_${nextQueuedNum++}",
                    text = call.text,
                    createdAt = ++clock,
                    clientMutationId = call.mutationId,
                )
            serverWorking = false
            serverDone = false
            serverQueue.add(q)
            serverUpdatedAt += 10L
            val tabSnap = currentServerTab()
            wsFifo.addLast(WsServerEvent.TabUpdated(tabSnap))
            call.preparedInterruptResp = tabSnap
        }
    }

    private fun startServerTurn(text: String, mutationIds: List<String>): ChatMessage {
        val distinct = mutationIds.distinct()
        val msg =
            ChatMessage(
                id = "msg_${nextMsgNum++}",
                tabId = tabId,
                role = MessageRole.USER,
                text = text,
                status = MessageStatus.COMPLETE,
                createdAt = ++clock,
                updatedAt = clock,
                clientMutationId = distinct.firstOrNull(),
                mergedClientMutationIds = distinct.drop(1),
            )
        serverMsgs.add(msg)
        serverSeq += 1L
        serverWorking = true
        serverDone = false
        serverUpdatedAt += 10L
        wsFifo.addLast(WsServerEvent.MessageCreated(tabId = tabId, seq = serverSeq, message = msg))
        wsFifo.addLast(WsServerEvent.TabUpdated(currentServerTab()))
        return msg
    }

    private fun findServerMsgByMutation(mutId: String): ChatMessage? = serverMsgs.firstOrNull {
        it.clientMutationId == mutId || mutId in it.mergedClientMutationIds
    }

    private fun currentServerTab(): TabRecord =
        TabRecord(
            id = tabId,
            title = "Claude",
            agent = AgentKind.Claude,
            cwd = "/tmp",
            status =
                when {
                    serverWorking -> TabStatus.WORKING
                    serverDone -> TabStatus.DONE
                    else -> TabStatus.IDLE
                },
            queuedMessages = serverQueue.toList(),
            updatedAt = serverUpdatedAt,
            messageCount = serverMsgs.size,
            lastMessageId = serverMsgs.lastOrNull()?.id,
            seq = serverSeq,
        )

    private fun record(action: String) {
        val hasUnreadWorkingWs = wsFifo.any { ev ->
            when (ev) {
                is WsServerEvent.MessageCreated -> ev.message.role == MessageRole.USER
                is WsServerEvent.TabUpdated ->
                    ev.tab.status == TabStatus.WORKING || ev.tab.queuedMessages.isNotEmpty()
                else -> false
            }
        }
        recorder.record(
            action = action,
            serverWorking = serverWorking,
            serverDone = serverDone,
            serverMsgs = serverMsgs.toList(),
            serverQueue = serverQueue.toList(),
            hasUnreadWorkingWs = hasUnreadWorkingWs,
            repo = repo,
            tabId = tabId,
        )
    }

    private class InMemoryConnSettings(private var cfg: ConnectionConfig) : ConnectionSettings {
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

    private class ScriptedSocket(
        private val onOpenCb: () -> Unit,
        private val onEventCb: (WsServerEvent) -> Unit,
        private val onClosedCb: (String?, Int?) -> Unit,
        private val onSend: (String) -> Unit,
    ) : WebSocket {
        private var closed = false

        fun emitOpen() = onOpenCb()

        fun emitEvent(event: WsServerEvent) {
            if (!closed) onEventCb(event)
        }

        override fun request(): Request = Request.Builder().url("http://127.0.0.1:7501/ws").build()

        override fun queueSize(): Long = 0L

        override fun send(text: String): Boolean {
            if (closed) return false
            onSend(text)
            return true
        }

        override fun send(bytes: ByteString): Boolean = !closed

        override fun close(code: Int, reason: String?): Boolean {
            closed = true
            onClosedCb(reason, null)
            return true
        }

        override fun cancel() {
            closed = true
        }
    }

    private class ScriptedSendApiClient : AgentsTermApiClient() {
        val sockets = mutableListOf<ScriptedSocket>()
        val subscribeReqs = mutableListOf<WsClientMessage.TabSubscribe>()
        var nextSendGate: CompletableDeferred<Result<SendMessageResponse>>? = null
        var nextInterruptGate: CompletableDeferred<Result<TabRecord?>>? = null

        override suspend fun markRead(config: ConnectionConfig, tabId: String) = Unit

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
            val gate = requireNotNull(nextSendGate) { "No pending send gate" }
            nextSendGate = null
            return gate.await().getOrThrow()
        }

        override suspend fun interruptTab(
            config: ConnectionConfig,
            tabId: String,
            processQueue: Boolean,
            text: String?,
            overridePermissionMode: PermissionMode?,
            attachmentIds: List<String>,
            skills: List<MessageSkillInput>,
            clientMutationId: String?,
            replyToMessageId: String?,
        ): TabRecord? {
            val gate = requireNotNull(nextInterruptGate) { "No pending interrupt gate" }
            nextInterruptGate = null
            return gate.await().getOrThrow()
        }

        override fun openWebSocket(
            config: ConnectionConfig,
            onOpen: () -> Unit,
            onEvent: (WsServerEvent) -> Unit,
            onClosed: (String?, Int?) -> Unit,
        ): WebSocket =
            ScriptedSocket(onOpen, onEvent, onClosed) { raw ->
                    val parsed = runCatching {
                        decodeAgentsTermJson<WsClientMessage>(raw)
                    }
                        .getOrNull()
                    if (parsed is WsClientMessage.TabSubscribe) {
                        subscribeReqs.add(parsed)
                    }
                }
                .also(sockets::add)
    }
}
