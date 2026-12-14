package com.appevol.agentsterm.chaos

import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.EditMessageRequest
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.InterruptTabRequest
import com.appevol.agentsterm.data.MessageAttachment
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.QueueActionResponse
import com.appevol.agentsterm.data.QueuedMessage
import com.appevol.agentsterm.data.SendMessageRequest
import com.appevol.agentsterm.data.SendMessageResponse
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.TabMessagesResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.TabSyncMode
import com.appevol.agentsterm.data.UploadAttachmentResponse
import com.appevol.agentsterm.data.WsClientMessage
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.decodeAgentsTermJson
import com.appevol.agentsterm.data.encodeAgentsTermJson
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer

/**
 * Stateful `MockWebServer` [Dispatcher] modeling the daemon's `/ws` live-tail protocol, incremental
 * catch-up (`afterSeq` + `streamEpoch`), idempotent `clientMutationId` mutations, and
 * attachment/artifact byte transfers.
 */
class ChaosMockDaemon(
    val streamEpoch: String = "epoch_chaos_1",
) : Dispatcher() {
    private val lock = Any()
    private val tabs = linkedMapOf<String, TabRecord>()
    private val messagesByTab = linkedMapOf<String, MutableList<ChatMessage>>()
    private val seqByTab = linkedMapOf<String, Long>()
    private val msgSeqByTab = linkedMapOf<String, MutableMap<String, Long>>()
    private val attachmentsByKey = linkedMapOf<Pair<String, String>, ByteArray>()
    private val artifactsByKey = linkedMapOf<Pair<String, String>, String>()

    private val mutationResults = linkedMapOf<String, Any>()
    private val activeSockets = CopyOnWriteArrayList<WebSocket>()
    private val nextMsgId = AtomicLong(0L)
    private val nextAttId = AtomicLong(0L)

    val wsOpenCount = AtomicInteger(0)
    val wsConnectTimestampsMs = CopyOnWriteArrayList<Long>()
    val subscribeRequests = CopyOnWriteArrayList<WsClientMessage.TabSubscribe>()
    val sendHttpAttempts = AtomicInteger(0)
    val editHttpAttempts = AtomicInteger(0)
    val interruptHttpAttempts = AtomicInteger(0)
    val uploadHttpAttempts = AtomicInteger(0)

    fun seedTab(tab: TabRecord, initialMessages: List<ChatMessage> = emptyList()) {
        synchronized(lock) {
            tabs[tab.id] = tab
            messagesByTab[tab.id] = initialMessages.toMutableList()
            val msgSeqs = linkedMapOf<String, Long>()
            var seq = 0L
            for (msg in initialMessages) {
                seq++
                msgSeqs[msg.id] = seq
            }
            seqByTab[tab.id] = seq
            msgSeqByTab[tab.id] = msgSeqs
            tabs[tab.id] = tab.copy(seq = seq)
        }
    }

    fun seedArtifact(tabId: String, artifact: HtmlArtifact, htmlContent: String) {
        synchronized(lock) { artifactsByKey[tabId to artifact.id] = htmlContent }
    }

    fun storedAttachmentBytes(tabId: String, attachmentId: String): ByteArray? =
        synchronized(lock) { attachmentsByKey[tabId to attachmentId]?.copyOf() }

    fun pushMessage(tabId: String, message: ChatMessage, broadcastLive: Boolean = true): Long {
        val event: WsServerEvent.MessageCreated
        val seq: Long
        synchronized(lock) {
            seq = (seqByTab[tabId] ?: 0L) + 1L
            seqByTab[tabId] = seq
            messagesByTab.getOrPut(tabId) { mutableListOf() }.add(message)
            msgSeqByTab.getOrPut(tabId) { linkedMapOf() }[message.id] = seq
            tabs[tabId]?.let { tabs[tabId] = it.copy(seq = seq) }
            event = WsServerEvent.MessageCreated(tabId = tabId, message = message, seq = seq)
        }
        if (broadcastLive) broadcast(event)
        return seq
    }

    fun pushDelta(
        tabId: String,
        messageId: String,
        textDelta: String,
        broadcastLive: Boolean = true,
    ): Long {
        val event: WsServerEvent.MessageDelta
        val seq: Long
        synchronized(lock) {
            seq = (seqByTab[tabId] ?: 0L) + 1L
            seqByTab[tabId] = seq
            val list = messagesByTab.getOrPut(tabId) { mutableListOf() }
            val idx = list.indexOfLast { it.id == messageId }
            if (idx >= 0) {
                val cur = list[idx]
                list[idx] = cur.copy(text = cur.text + textDelta)
            }
            msgSeqByTab.getOrPut(tabId) { linkedMapOf() }[messageId] = seq
            tabs[tabId]?.let { tabs[tabId] = it.copy(seq = seq) }
            event =
                WsServerEvent.MessageDelta(
                    tabId = tabId,
                    messageId = messageId,
                    textDelta = textDelta,
                    seq = seq,
                )
        }
        if (broadcastLive) broadcast(event)
        return seq
    }

    fun pushMessageUpdated(
        tabId: String,
        message: ChatMessage,
        broadcastLive: Boolean = true,
    ): Long {
        val event: WsServerEvent.MessageUpdated
        val seq: Long
        synchronized(lock) {
            seq = (seqByTab[tabId] ?: 0L) + 1L
            seqByTab[tabId] = seq
            val list = messagesByTab.getOrPut(tabId) { mutableListOf() }
            val idx = list.indexOfLast { it.id == message.id }
            if (idx >= 0) list[idx] = message else list.add(message)
            msgSeqByTab.getOrPut(tabId) { linkedMapOf() }[message.id] = seq
            tabs[tabId]?.let { tabs[tabId] = it.copy(seq = seq) }
            event = WsServerEvent.MessageUpdated(tabId = tabId, message = message, seq = seq)
        }
        if (broadcastLive) broadcast(event)
        return seq
    }

    fun committedCount(): Int = synchronized(lock) { mutationResults.size }

    fun messagesFor(tabId: String): List<ChatMessage> =
        synchronized(lock) { messagesByTab[tabId]?.toList().orEmpty() }

    private fun broadcast(event: WsServerEvent) {
        val json = encodeAgentsTermJson(event)
        for (ws in activeSockets) {
            ws.send(json)
        }
    }

    override fun dispatch(request: RecordedRequest): MockResponse {
        val url = request.requestUrl ?: return MockResponse().setResponseCode(404)
        val segments = url.pathSegments
        if (segments == listOf("ws")) return handleWsUpgrade()
        if (segments.size >= 4 && segments[0] == "api" && segments[1] == "tabs") {
            return dispatchTabRoute(
                tabId = segments[2],
                rest = segments.drop(3),
                afterSeq = url.queryParameter("afterSeq")?.toLongOrNull(),
                request = request,
            )
        }
        return notFoundResponse()
    }

    private fun dispatchTabRoute(
        tabId: String,
        rest: List<String>,
        afterSeq: Long?,
        request: RecordedRequest,
    ): MockResponse {
        val method = request.method
        return when (rest) {
            listOf("messages") -> dispatchMessagesRoute(tabId, method, afterSeq, request)
            listOf("interrupt") if method == "POST" ->
                handleInterruptTab(tabId, request.body.readUtf8())
            listOf("attachments") if method == "POST" -> handleUploadAttachment(tabId, request)
            listOf("read") if method == "POST" ->
                MockResponse().setResponseCode(200).setBody("""{"ok":true}""")
            else -> dispatchNestedTabRoute(tabId, rest, method, request)
        }
    }

    private fun dispatchMessagesRoute(
        tabId: String,
        method: String?,
        afterSeq: Long?,
        request: RecordedRequest,
    ): MockResponse =
        when (method) {
            "GET" -> handleGetMessages(tabId, afterSeq)
            "POST" -> handleSendMessage(tabId, request.body.readUtf8())
            else -> MockResponse().setResponseCode(405)
        }

    private fun dispatchNestedTabRoute(
        tabId: String,
        rest: List<String>,
        method: String?,
        request: RecordedRequest,
    ): MockResponse =
        when {
            rest.size == 3 && rest[0] == "messages" && rest[2] == "edit" && method == "POST" ->
                handleEditMessage(tabId, rest[1], request.body.readUtf8())
            rest.size == 2 && rest[0] == "attachments" && method == "GET" ->
                handleDownloadAttachment(tabId, rest[1])
            rest.size == 3 && rest[0] == "artifacts" && rest[2] == "content" && method == "GET" ->
                handleDownloadArtifact(tabId, rest[1])
            else -> notFoundResponse()
        }

    private fun notFoundResponse(): MockResponse =
        MockResponse().setResponseCode(404).setBody("""{"error":"Not found"}""")

    private fun handleWsUpgrade(): MockResponse {
        wsConnectTimestampsMs.add(System.currentTimeMillis())
        return MockResponse()
            .withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        wsOpenCount.incrementAndGet()
                        activeSockets.add(webSocket)
                        val snapshot =
                            synchronized(lock) {
                                val list = tabs.values.toList()
                                WsServerEvent.Snapshot(
                                    server =
                                        ServerInfo(
                                            version = "1.0",
                                            protocolVersion = 1,
                                            hostname = "chaos-vm",
                                        ),
                                    tabs = list,
                                    activeTabId = list.firstOrNull()?.id,
                                    streamEpoch = streamEpoch,
                                )
                            }
                        webSocket.send(encodeAgentsTermJson<WsServerEvent>(snapshot))
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val msg =
                            runCatching { decodeAgentsTermJson<WsClientMessage>(text) }.getOrNull()
                                ?: return
                        if (msg is WsClientMessage.TabSubscribe) {
                            subscribeRequests.add(msg)
                            val reply = buildTabSync(msg)
                            if (reply != null) {
                                webSocket.send(encodeAgentsTermJson<WsServerEvent>(reply))
                            }
                        }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        activeSockets.remove(webSocket)
                        webSocket.close(1000, null)
                    }

                    override fun onFailure(
                        webSocket: WebSocket,
                        t: Throwable,
                        response: Response?,
                    ) {
                        activeSockets.remove(webSocket)
                    }
                },
            )
    }

    private fun buildTabSync(sub: WsClientMessage.TabSubscribe): WsServerEvent.TabSync? =
        synchronized(lock) {
            val tab = tabs[sub.tabId] ?: return null
            val allMsgs = messagesByTab[sub.tabId].orEmpty()
            val msgSeqs = msgSeqByTab[sub.tabId].orEmpty()
            val curSeq = seqByTab[sub.tabId] ?: 0L
            val canIncremental = sub.streamEpoch == streamEpoch && sub.afterSeq != null
            if (!canIncremental) {
                return WsServerEvent.TabSync(
                    mode = TabSyncMode.RESET,
                    tabId = sub.tabId,
                    syncId = sub.syncId,
                    tab = tab,
                    messages = allMsgs.toList(),
                    totalCount = allMsgs.size,
                    seq = curSeq,
                    streamEpoch = streamEpoch,
                )
            }
            val afterSeq = sub.afterSeq!!
            val delta = allMsgs.filter { (msgSeqs[it.id] ?: 0L) > afterSeq }
            val mode =
                if (delta.isEmpty() && afterSeq == curSeq) TabSyncMode.UP_TO_DATE
                else TabSyncMode.DELTA
            val firstIdx =
                delta.firstOrNull()?.let { first -> allMsgs.indexOfFirst { it.id == first.id } }
                    ?: -1
            val prevId =
                when {
                    delta.isEmpty() -> allMsgs.lastOrNull()?.id
                    firstIdx > 0 -> allMsgs[firstIdx - 1].id
                    else -> null
                }
            WsServerEvent.TabSync(
                mode = mode,
                tabId = sub.tabId,
                syncId = sub.syncId,
                tab = tab,
                messages = delta,
                totalCount = allMsgs.size,
                seq = curSeq,
                streamEpoch = streamEpoch,
                prevMessageId = prevId,
            )
        }

    private fun handleGetMessages(tabId: String, afterSeq: Long?): MockResponse {
        val resp =
            synchronized(lock) {
                val tab = tabs[tabId] ?: return MockResponse().setResponseCode(404)
                val allMsgs = messagesByTab[tabId].orEmpty()
                val msgSeqs = msgSeqByTab[tabId].orEmpty()
                val curSeq = seqByTab[tabId] ?: 0L
                val incremental = afterSeq != null
                val msgs =
                    if (afterSeq != null) {
                        allMsgs.filter { (msgSeqs[it.id] ?: 0L) > afterSeq }
                    } else {
                        allMsgs.toList()
                    }
                TabMessagesResponse(
                    tab = tab,
                    messages = msgs,
                    totalCount = allMsgs.size,
                    incremental = incremental,
                    seq = curSeq,
                    streamEpoch = streamEpoch,
                )
            }
        return jsonOk(encodeAgentsTermJson(resp))
    }

    private fun handleSendMessage(tabId: String, rawBody: String): MockResponse {
        sendHttpAttempts.incrementAndGet()
        val req = decodeAgentsTermJson<SendMessageRequest>(rawBody)
        val resp =
            synchronized(lock) {
                val key = req.clientMutationId?.let { "send:$tabId:$it" }
                if (key != null && mutationResults.containsKey(key)) {
                    return@synchronized mutationResults[key] as SendMessageResponse
                }
                val tab =
                    tabs[tabId]
                        ?: TabRecord(
                            id = tabId,
                            title = "Chaos",
                            agent = AgentKind.Claude,
                            cwd = "/tmp",
                        )
                val userMsg =
                    ChatMessage(
                        id = "msg_u_${nextMsgId.incrementAndGet()}",
                        tabId = tabId,
                        role = MessageRole.USER,
                        text = req.text.orEmpty(),
                        status = MessageStatus.COMPLETE,
                    )
                val seq = (seqByTab[tabId] ?: 0L) + 1L
                seqByTab[tabId] = seq
                messagesByTab.getOrPut(tabId) { mutableListOf() }.add(userMsg)
                msgSeqByTab.getOrPut(tabId) { linkedMapOf() }[userMsg.id] = seq
                val updatedTab = tab.copy(seq = seq)
                tabs[tabId] = updatedTab
                SendMessageResponse(userMessage = userMsg, queued = false, tab = updatedTab).also {
                    if (key != null) mutationResults[key] = it
                }
            }
        return jsonOk(encodeAgentsTermJson(resp))
    }

    private fun handleEditMessage(tabId: String, messageId: String, rawBody: String): MockResponse {
        editHttpAttempts.incrementAndGet()
        val req = decodeAgentsTermJson<EditMessageRequest>(rawBody)
        val resp =
            synchronized(lock) {
                val key = req.clientMutationId?.let { "edit:$tabId:$it" }
                if (key != null && mutationResults.containsKey(key)) {
                    return@synchronized mutationResults[key] as SendMessageResponse
                }
                val list = messagesByTab.getOrPut(tabId) { mutableListOf() }
                val idx = list.indexOfFirst { it.id == messageId }
                if (idx >= 0) {
                    while (list.size > idx) list.removeAt(list.lastIndex)
                }
                val editedMsg =
                    ChatMessage(
                        id = "msg_e_${nextMsgId.incrementAndGet()}",
                        tabId = tabId,
                        role = MessageRole.USER,
                        text = req.text.orEmpty(),
                        status = MessageStatus.COMPLETE,
                    )
                val seq = (seqByTab[tabId] ?: 0L) + 1L
                seqByTab[tabId] = seq
                list.add(editedMsg)
                msgSeqByTab.getOrPut(tabId) { linkedMapOf() }[editedMsg.id] = seq
                val updatedTab = (tabs[tabId] ?: TabRecord(id = tabId)).copy(seq = seq)
                tabs[tabId] = updatedTab
                SendMessageResponse(userMessage = editedMsg, queued = false, tab = updatedTab)
                    .also {
                        if (key != null) mutationResults[key] = it
                    }
            }
        return jsonOk(encodeAgentsTermJson(resp))
    }

    private fun handleInterruptTab(tabId: String, rawBody: String): MockResponse {
        interruptHttpAttempts.incrementAndGet()
        val req = decodeAgentsTermJson<InterruptTabRequest>(rawBody)
        val resp =
            synchronized(lock) {
                val key = req.clientMutationId?.let { "int:$tabId:$it" }
                if (key != null && mutationResults.containsKey(key)) {
                    return@synchronized mutationResults[key] as QueueActionResponse
                }
                val tab = tabs[tabId] ?: TabRecord(id = tabId, status = TabStatus.WORKING)
                val queued =
                    req.text?.let {
                        QueuedMessage(
                            id = "q_${nextMsgId.incrementAndGet()}",
                            text = it,
                            clientMutationId = req.clientMutationId,
                        )
                    }
                val updatedTab =
                    tab.copy(
                        queuedMessages =
                            if (queued != null) tab.queuedMessages + queued else tab.queuedMessages,
                    )
                tabs[tabId] = updatedTab
                QueueActionResponse(ok = true, tab = updatedTab).also {
                    if (key != null) mutationResults[key] = it
                }
            }
        return jsonOk(encodeAgentsTermJson(resp))
    }

    private fun handleUploadAttachment(tabId: String, request: RecordedRequest): MockResponse {
        uploadHttpAttempts.incrementAndGet()
        val bytes = request.body.readByteArray()
        val attId = "att_${nextAttId.incrementAndGet()}"
        val mime = request.getHeader("Content-Type") ?: "application/octet-stream"
        val fileName = request.requestUrl?.queryParameter("filename") ?: "$attId.bin"
        synchronized(lock) { attachmentsByKey[tabId to attId] = bytes }
        val resp =
            UploadAttachmentResponse(
                attachment =
                    MessageAttachment(
                        id = attId,
                        name = fileName,
                        mimeType = mime,
                        bytes = bytes.size.toLong(),
                    ),
            )
        return jsonOk(encodeAgentsTermJson(resp))
    }

    private fun handleDownloadAttachment(tabId: String, attId: String): MockResponse {
        val bytes =
            synchronized(lock) { attachmentsByKey[tabId to attId] }
                ?: return MockResponse().setResponseCode(404)
        return MockResponse()
            .setResponseCode(200)
            .addHeader("Content-Type", "application/octet-stream")
            .setBody(Buffer().write(bytes))
    }

    private fun handleDownloadArtifact(tabId: String, artifactId: String): MockResponse {
        val html =
            synchronized(lock) { artifactsByKey[tabId to artifactId] }
                ?: return MockResponse().setResponseCode(404)
        return MockResponse()
            .setResponseCode(200)
            .addHeader("Content-Type", "text/html; charset=utf-8")
            .setBody(html)
    }

    private fun jsonOk(body: String): MockResponse =
        MockResponse()
            .setResponseCode(200)
            .addHeader("Content-Type", "application/json")
            .setBody(body)
}
