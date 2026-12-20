package com.appevol.agentsterm.chaos

import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.EditMessageRequest
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.InterruptTabRequest
import com.appevol.agentsterm.data.MessageAttachment
import com.appevol.agentsterm.data.MessageReplyRef
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.PinnedMessageSummary
import com.appevol.agentsterm.data.QueueActionResponse
import com.appevol.agentsterm.data.QueuedMessage
import com.appevol.agentsterm.data.SendMessageRequest
import com.appevol.agentsterm.data.SendMessageResponse
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.TabMessagesResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.TabSyncMode
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.ToolCallResponse
import com.appevol.agentsterm.data.UploadAttachmentResponse
import com.appevol.agentsterm.data.WsClientMessage
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.decodeAgentsTermJson
import com.appevol.agentsterm.data.derivePinnedMessages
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
    initialStreamEpoch: String = "epoch_chaos_1",
) : Dispatcher() {
    data class SeededInlineImage(
        val bytes: ByteArray,
        val mimeType: String = "image/png",
        val etag: String,
    )

    private val lock = Any()
    @Volatile
    var streamEpoch: String = initialStreamEpoch
        private set

    private val tabs = linkedMapOf<String, TabRecord>()
    private val messagesByTab = linkedMapOf<String, MutableList<ChatMessage>>()
    private val seqByTab = linkedMapOf<String, Long>()
    private val truncatedAtSeqByTab = linkedMapOf<String, Long>()
    private val msgSeqByTab = linkedMapOf<String, MutableMap<String, Long>>()
    private val attachmentsByKey = linkedMapOf<Pair<String, String>, ByteArray>()
    private val attachmentMetaByKey = linkedMapOf<Pair<String, String>, MessageAttachment>()
    private val artifactsByKey = linkedMapOf<Pair<String, String>, String>()
    private val artifactMetaByTab = linkedMapOf<String, MutableList<HtmlArtifact>>()
    private val inlineImagesByKey = linkedMapOf<Pair<String, String>, SeededInlineImage>()
    private val toolDetailsByKey = linkedMapOf<Triple<String, String, String>, ToolCallItem>()

    private val mutationResults = linkedMapOf<String, Any>()
    private val activeSockets = CopyOnWriteArrayList<WebSocket>()
    private val nextMsgId = AtomicLong(0L)
    private val nextAttId = AtomicLong(0L)

    val failAttachmentDownloads = java.util.concurrent.atomic.AtomicBoolean(false)

    val wsOpenCount = AtomicInteger(0)
    val wsConnectTimestampsMs = CopyOnWriteArrayList<Long>()
    val subscribeRequests = CopyOnWriteArrayList<WsClientMessage.TabSubscribe>()
    val sendHttpAttempts = AtomicInteger(0)
    val editHttpAttempts = AtomicInteger(0)
    val interruptHttpAttempts = AtomicInteger(0)
    val uploadHttpAttempts = AtomicInteger(0)
    val inlineImageRequests = AtomicInteger(0)
    val inlineImageNotModifiedCount = AtomicInteger(0)
    val toolDetailRequests = AtomicInteger(0)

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

    fun seedArtifact(
        tabId: String,
        artifact: HtmlArtifact,
        htmlContent: String,
        broadcastLive: Boolean = false,
    ) {
        val event: WsServerEvent
        synchronized(lock) {
            artifactsByKey[tabId to artifact.id] = htmlContent
            val list = artifactMetaByTab.getOrPut(tabId) { mutableListOf() }
            val existingIdx = list.indexOfFirst { it.id == artifact.id }
            val isUpdate = existingIdx >= 0
            if (isUpdate) list[existingIdx] = artifact else list.add(artifact)
            val msgId = artifact.messageId
            if (msgId != null) {
                val msgs = messagesByTab[tabId]
                val mIdx = msgs?.indexOfLast { it.id == msgId } ?: -1
                if (msgs != null && mIdx >= 0) {
                    val cur = msgs[mIdx]
                    val nextArts = cur.artifacts.filterNot { it.id == artifact.id } + artifact
                    msgs[mIdx] = cur.copy(artifacts = nextArts)
                    val seq = (seqByTab[tabId] ?: 0L) + 1L
                    seqByTab[tabId] = seq
                    msgSeqByTab.getOrPut(tabId) { linkedMapOf() }[msgId] = seq
                    tabs[tabId]?.let { tabs[tabId] = it.copy(seq = seq) }
                }
            }
            event =
                if (isUpdate) {
                    WsServerEvent.ArtifactUpdated(tabId = tabId, artifact = artifact)
                } else {
                    WsServerEvent.ArtifactCreated(tabId = tabId, artifact = artifact)
                }
        }
        if (broadcastLive) broadcast(event)
    }

    fun seedInlineImage(
        tabId: String,
        path: String,
        bytes: ByteArray,
        etag: String,
        mimeType: String = "image/png",
    ) {
        synchronized(lock) {
            inlineImagesByKey[tabId to path] =
                SeededInlineImage(bytes = bytes.copyOf(), mimeType = mimeType, etag = etag)
        }
    }

    fun seedAttachment(tabId: String, attachment: MessageAttachment, bytes: ByteArray) {
        synchronized(lock) {
            attachmentsByKey[tabId to attachment.id] = bytes.copyOf()
            attachmentMetaByKey[tabId to attachment.id] = attachment
        }
    }

    fun seedToolDetail(tabId: String, messageId: String, toolCall: ToolCallItem) {
        synchronized(lock) { toolDetailsByKey[Triple(tabId, messageId, toolCall.id)] = toolCall }
    }

    fun pushToolUpdate(
        tabId: String,
        messageId: String,
        toolCall: ToolCallItem,
        broadcastLive: Boolean = true,
    ): Long {
        val event: WsServerEvent.ToolUpdate
        val seq: Long
        synchronized(lock) {
            seq = (seqByTab[tabId] ?: 0L) + 1L
            seqByTab[tabId] = seq
            val list = messagesByTab.getOrPut(tabId) { mutableListOf() }
            val idx = list.indexOfLast { it.id == messageId }
            if (idx >= 0) {
                val cur = list[idx]
                val nextTools =
                    if (cur.toolCalls.any { it.id == toolCall.id }) {
                        cur.toolCalls.map { if (it.id == toolCall.id) toolCall else it }
                    } else {
                        cur.toolCalls + toolCall
                    }
                list[idx] = cur.copy(toolCalls = nextTools)
            }
            msgSeqByTab.getOrPut(tabId) { linkedMapOf() }[messageId] = seq
            tabs[tabId]?.let { tabs[tabId] = it.copy(seq = seq) }
            event =
                WsServerEvent.ToolUpdate(
                    tabId = tabId,
                    messageId = messageId,
                    toolCall = toolCall,
                    seq = seq,
                )
        }
        if (broadcastLive) broadcast(event)
        return seq
    }

    fun truncateFrom(tabId: String, fromMessageId: String, broadcastLive: Boolean = true): Long {
        val event: WsServerEvent.MessagesTruncated
        val seq: Long
        synchronized(lock) {
            val list = messagesByTab.getOrPut(tabId) { mutableListOf() }
            val idx = list.indexOfFirst { it.id == fromMessageId }
            if (idx >= 0) {
                while (list.size > idx) {
                    val removed = list.removeAt(list.lastIndex)
                    msgSeqByTab[tabId]?.remove(removed.id)
                }
            }
            seq = (seqByTab[tabId] ?: 0L) + 1L
            seqByTab[tabId] = seq
            truncatedAtSeqByTab[tabId] = seq
            tabs[tabId]?.let { tabs[tabId] = it.copy(seq = seq) }
            event =
                WsServerEvent.MessagesTruncated(
                    tabId = tabId,
                    fromMessageId = fromMessageId,
                    seq = seq,
                )
        }
        if (broadcastLive) broadcast(event)
        return seq
    }

    fun restartWithNewEpoch(newEpoch: String) {
        val socketsToClose: List<WebSocket>
        synchronized(lock) {
            streamEpoch = newEpoch
            socketsToClose = activeSockets.toList()
            activeSockets.clear()
        }
        for (ws in socketsToClose) {
            ws.close(1001, "Daemon restarting")
        }
    }

    fun updateTabRecord(tabId: String, transform: (TabRecord) -> TabRecord) {
        synchronized(lock) { tabs[tabId]?.let { tabs[tabId] = transform(it) } }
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
            listOf("image") if method == "GET" ->
                handleGetInlineImage(
                    tabId = tabId,
                    path = request.requestUrl?.queryParameter("path").orEmpty(),
                    ifNoneMatch = request.getHeader("If-None-Match"),
                )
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
            "GET" ->
                handleGetMessages(
                    tabId = tabId,
                    afterSeq = afterSeq,
                    before = request.requestUrl?.queryParameter("before"),
                    limit = request.requestUrl?.queryParameter("limit")?.toIntOrNull(),
                )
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
            rest.size == 4 && rest[0] == "messages" && rest[2] == "tools" && method == "GET" ->
                handleGetToolDetail(tabId, rest[1], rest[3])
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
            val arts = artifactMetaByTab[sub.tabId]?.toList().orEmpty()
            val pinned: List<PinnedMessageSummary> = derivePinnedMessages(allMsgs)
            val curSeq = seqByTab[sub.tabId] ?: 0L
            val truncatedAt = truncatedAtSeqByTab[sub.tabId] ?: 0L
            val afterSeq = sub.afterSeq
            val canIncremental =
                sub.streamEpoch == streamEpoch && afterSeq != null && afterSeq >= truncatedAt
            if (!canIncremental) {
                buildResetTabSync(sub, tab, allMsgs, arts, pinned, curSeq)
            } else {
                buildIncrementalTabSync(
                    sub = sub,
                    tab = tab,
                    allMsgs = allMsgs,
                    msgSeqs = msgSeqByTab[sub.tabId].orEmpty(),
                    arts = arts,
                    pinned = pinned,
                    curSeq = curSeq,
                    afterSeq = afterSeq,
                )
            }
        }

    private fun buildResetTabSync(
        sub: WsClientMessage.TabSubscribe,
        tab: TabRecord,
        allMsgs: List<ChatMessage>,
        arts: List<HtmlArtifact>,
        pinned: List<PinnedMessageSummary>,
        curSeq: Long,
    ): WsServerEvent.TabSync {
        val pageLimit = sub.limit?.coerceAtLeast(1) ?: allMsgs.size.coerceAtLeast(1)
        val start = (allMsgs.size - pageLimit).coerceAtLeast(0)
        return WsServerEvent.TabSync(
            mode = TabSyncMode.RESET,
            tabId = sub.tabId,
            syncId = sub.syncId,
            tab = tab,
            messages = allMsgs.subList(start, allMsgs.size).toList(),
            artifacts = arts,
            pinnedMessages = pinned,
            hasMore = start > 0,
            totalCount = allMsgs.size,
            seq = curSeq,
            streamEpoch = streamEpoch,
        )
    }

    private fun buildIncrementalTabSync(
        sub: WsClientMessage.TabSubscribe,
        tab: TabRecord,
        allMsgs: List<ChatMessage>,
        msgSeqs: Map<String, Long>,
        arts: List<HtmlArtifact>,
        pinned: List<PinnedMessageSummary>,
        curSeq: Long,
        afterSeq: Long,
    ): WsServerEvent.TabSync {
        val delta = allMsgs.filter { (msgSeqs[it.id] ?: 0L) > afterSeq }
        val mode =
            if (delta.isEmpty() && afterSeq == curSeq) TabSyncMode.UP_TO_DATE else TabSyncMode.DELTA
        val firstIdx =
            delta.firstOrNull()?.let { first -> allMsgs.indexOfFirst { it.id == first.id } } ?: -1
        val prevId =
            when {
                delta.isEmpty() -> allMsgs.lastOrNull()?.id
                firstIdx > 0 -> allMsgs[firstIdx - 1].id
                else -> null
            }
        return WsServerEvent.TabSync(
            mode = mode,
            tabId = sub.tabId,
            syncId = sub.syncId,
            tab = tab,
            messages = delta,
            artifacts = if (mode == TabSyncMode.UP_TO_DATE) emptyList() else arts,
            pinnedMessages = if (mode == TabSyncMode.UP_TO_DATE) emptyList() else pinned,
            hasMore = firstIdx > 0,
            totalCount = allMsgs.size,
            seq = curSeq,
            streamEpoch = streamEpoch,
            prevMessageId = prevId,
        )
    }

    private fun handleGetMessages(
        tabId: String,
        afterSeq: Long?,
        before: String?,
        limit: Int?,
    ): MockResponse {
        val resp =
            synchronized(lock) {
                val tab = tabs[tabId] ?: return MockResponse().setResponseCode(404)
                val allMsgs = messagesByTab[tabId].orEmpty()
                val msgSeqs = msgSeqByTab[tabId].orEmpty()
                val curSeq = seqByTab[tabId] ?: 0L
                val arts = artifactMetaByTab[tabId]?.toList().orEmpty()
                val pinned = derivePinnedMessages(allMsgs)
                if (before != null) {
                    val pos =
                        allMsgs
                            .indexOfFirst { it.id == before }
                            .let { if (it < 0) allMsgs.size else it }
                    val size = (limit ?: 20).coerceAtLeast(1)
                    val start = (pos - size).coerceAtLeast(0)
                    TabMessagesResponse(
                        tab = tab,
                        messages = allMsgs.subList(start, pos).toList(),
                        artifacts = arts,
                        pinnedMessages = pinned,
                        hasMore = start > 0,
                        totalCount = allMsgs.size,
                        incremental = false,
                        seq = curSeq,
                        streamEpoch = streamEpoch,
                    )
                } else {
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
                        artifacts = arts,
                        pinnedMessages = pinned,
                        totalCount = allMsgs.size,
                        incremental = incremental,
                        seq = curSeq,
                        streamEpoch = streamEpoch,
                    )
                }
            }
        return jsonOk(encodeAgentsTermJson(resp))
    }

    private fun handleGetInlineImage(
        tabId: String,
        path: String,
        ifNoneMatch: String?,
    ): MockResponse {
        inlineImageRequests.incrementAndGet()
        val entry =
            synchronized(lock) { inlineImagesByKey[tabId to path] }
                ?: return MockResponse().setResponseCode(404)
        if (ifNoneMatch != null && ifNoneMatch.trim() == entry.etag) {
            inlineImageNotModifiedCount.incrementAndGet()
            return MockResponse().setResponseCode(304).addHeader("ETag", entry.etag)
        }
        return MockResponse()
            .setResponseCode(200)
            .addHeader("Content-Type", entry.mimeType)
            .addHeader("ETag", entry.etag)
            .setBody(Buffer().write(entry.bytes))
    }

    private fun handleGetToolDetail(
        tabId: String,
        messageId: String,
        toolCallId: String,
    ): MockResponse {
        toolDetailRequests.incrementAndGet()
        val detail =
            synchronized(lock) {
                toolDetailsByKey[Triple(tabId, messageId, toolCallId)]
                    ?: messagesByTab[tabId]
                        ?.lastOrNull { it.id == messageId }
                        ?.toolCalls
                        ?.lastOrNull { it.id == toolCallId }
            } ?: return MockResponse().setResponseCode(404)
        return jsonOk(encodeAgentsTermJson(ToolCallResponse(toolCall = detail)))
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
                val attachments =
                    req.attachments.orEmpty().map { id ->
                        attachmentMetaByKey[tabId to id]
                            ?: MessageAttachment(
                                id = id,
                                name = "$id.bin",
                                mimeType = "application/octet-stream",
                                bytes = attachmentsByKey[tabId to id]?.size?.toLong() ?: 0L,
                            )
                    }
                val replyRef =
                    req.replyToMessageId?.let { targetId ->
                        messagesByTab[tabId]
                            ?.lastOrNull { it.id == targetId }
                            ?.let { target ->
                                MessageReplyRef(
                                    messageId = target.id,
                                    role = target.role,
                                    preview = target.text.take(80),
                                )
                            }
                    }
                val userMsg =
                    ChatMessage(
                        id = "msg_u_${nextMsgId.incrementAndGet()}",
                        tabId = tabId,
                        role = MessageRole.USER,
                        text = req.text.orEmpty(),
                        status = MessageStatus.COMPLETE,
                        attachments = attachments,
                        replyTo = replyRef,
                        clientMutationId = req.clientMutationId,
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
        val meta =
            MessageAttachment(
                id = attId,
                name = fileName,
                mimeType = mime,
                bytes = bytes.size.toLong(),
            )
        synchronized(lock) {
            attachmentsByKey[tabId to attId] = bytes
            attachmentMetaByKey[tabId to attId] = meta
        }
        val resp = UploadAttachmentResponse(attachment = meta)
        return jsonOk(encodeAgentsTermJson(resp))
    }

    private fun handleDownloadAttachment(tabId: String, attId: String): MockResponse {
        if (failAttachmentDownloads.get()) {
            return MockResponse()
                .setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST)
        }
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
