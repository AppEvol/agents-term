package com.appevol.agentsterm.pbt

import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.DeleteTabResponse
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.MessageAttachment
import com.appevol.agentsterm.data.MessageReplyRef
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageSegment
import com.appevol.agentsterm.data.MessageSegmentType
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.PendingDeltaBuffer
import com.appevol.agentsterm.data.TabMessagesResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.TabSyncMode
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.ToolCallStatus
import com.appevol.agentsterm.data.WorkspaceState
import com.appevol.agentsterm.data.WsClientMessage
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.applyDeltaToMessage
import com.appevol.agentsterm.data.applySequencedMessages
import com.appevol.agentsterm.data.decodeAgentsTermJson
import com.appevol.agentsterm.data.derivePinnedMessages
import com.appevol.agentsterm.data.hasSameChromeAs
import com.appevol.agentsterm.data.prependOlderMessages
import com.appevol.agentsterm.data.settings.ConnectionSettings
import com.appevol.agentsterm.sync.AgentsTermApiClient
import com.appevol.agentsterm.sync.AgentsTermRepository
import com.appevol.agentsterm.sync.MESSAGES_PAGE_SIZE
import com.appevol.agentsterm.ui.chat.ChatFeedInput
import com.appevol.agentsterm.ui.chat.ChatFeedStore
import com.appevol.agentsterm.ui.chat.ChatTabFeedPipeline
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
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
class TabHistorySyncPbtTest {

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
        var subscribedTabId: String? = null
        val outboundFifo = ArrayDeque<WsServerEvent>()

        fun emitOpen() = onOpenCb()

        fun emitEvent(ev: WsServerEvent) {
            if (!closed) onEventCb(ev)
        }

        fun enqueueOrDeliver(ev: WsServerEvent, hold: Boolean) {
            if (closed) return
            if (hold || outboundFifo.isNotEmpty()) {
                outboundFifo.addLast(ev)
            } else {
                onEventCb(ev)
            }
        }

        fun drainOne(): Boolean {
            if (closed || outboundFifo.isEmpty()) return false
            val next = outboundFifo.removeFirst()
            onEventCb(next)
            return true
        }

        fun drainAll() {
            while (!closed && outboundFifo.isNotEmpty()) {
                val next = outboundFifo.removeFirst()
                onEventCb(next)
            }
        }

        fun emitClosed(reason: String = "EOF") {
            if (!closed) {
                closed = true
                outboundFifo.clear()
                subscribedTabId = null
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
            outboundFifo.clear()
            subscribedTabId = null
            return true
        }

        override fun cancel() {
            closed = true
            outboundFifo.clear()
            subscribedTabId = null
        }
    }

    private data class MessageFetchCall(
        val tabId: String,
        val afterSeq: Long?,
        val before: String?,
        val limit: Int?,
    )

    private class HeldGet(
        val snapshot: TabMessagesResponse?,
        val error: Throwable?,
        val gate: CompletableDeferred<Unit> = CompletableDeferred(),
    )

    private class OracleApiClient : AgentsTermApiClient() {
        val sockets = ArrayList<FakeSocket>()
        val messageCalls = ArrayList<MessageFetchCall>()
        val openTabIds = ArrayList<String>()
        val messagesByTab = LinkedHashMap<String, MutableList<ChatMessage>>()
        val artifactsByTab = LinkedHashMap<String, MutableList<HtmlArtifact>>()
        val tabSeqById = LinkedHashMap<String, Long>()
        val truncatedAtSeqByTab = LinkedHashMap<String, Long>()
        val msgUpdatedSeqByTab = LinkedHashMap<String, MutableMap<String, Long>>()
        var streamEpoch: String = "pbt_epoch_1"
        var nextEpochNum = 2
        var failNextMessageGets = 0
        var holdGets = false
        val heldGets = ArrayList<HeldGet>()
        var nextMsgSeq = 1
        var nextTabSeq = 1
        var nextToolSeq = 1
        var nextArtifactSeq = 1
        var nextAttachmentSeq = 1
        var nextTimestamp = 1_000L

        val currentSocket: FakeSocket?
            get() = sockets.lastOrNull()?.takeUnless { it.closed }

        fun bumpSeq(tabId: String, msgId: String?): Long {
            val next = (tabSeqById[tabId] ?: 0L) + 1L
            tabSeqById[tabId] = next
            if (msgId != null) {
                msgUpdatedSeqByTab.getOrPut(tabId) { LinkedHashMap() }[msgId] = next
            }
            return next
        }

        fun tabRecord(tabId: String): TabRecord {
            val msgs = messagesByTab[tabId].orEmpty()
            return TabRecord(
                id = tabId,
                title = "Tab $tabId",
                agent = AgentKind.Claude,
                cwd = "/work",
                status =
                    if (msgs.lastOrNull()?.status == MessageStatus.STREAMING) TabStatus.WORKING
                    else TabStatus.IDLE,
                lastMessagePreview = msgs.lastOrNull()?.text?.take(40),
                messageCount = msgs.size,
                lastMessageId = msgs.lastOrNull()?.id,
                seq = tabSeqById[tabId] ?: 0L,
            )
        }

        fun allTabRecords(): List<TabRecord> = openTabIds.map(::tabRecord)

        fun createServerTab(initialMessages: Int): TabRecord {
            val tabId = "tab_${nextTabSeq++}"
            openTabIds.add(tabId)
            val msgs = ArrayList<ChatMessage>()
            val msgSeqs = LinkedHashMap<String, Long>()
            repeat(initialMessages) {
                val ts = nextTimestamp++
                val id = "m${nextMsgSeq++}"
                msgs.add(
                    ChatMessage(
                        id = id,
                        tabId = tabId,
                        role = if (it % 2 == 0) MessageRole.USER else MessageRole.ASSISTANT,
                        text = "init_$id",
                        status = MessageStatus.COMPLETE,
                        createdAt = ts,
                        updatedAt = ts,
                    ),
                )
                msgSeqs[id] = (it + 1).toLong()
            }
            messagesByTab[tabId] = msgs
            tabSeqById[tabId] = initialMessages.toLong()
            msgUpdatedSeqByTab[tabId] = msgSeqs
            artifactsByTab[tabId] = ArrayList()
            return tabRecord(tabId)
        }

        fun deleteServerTab(tabId: String) {
            openTabIds.remove(tabId)
            messagesByTab.remove(tabId)
            tabSeqById.remove(tabId)
            truncatedAtSeqByTab.remove(tabId)
            msgUpdatedSeqByTab.remove(tabId)
            artifactsByTab.remove(tabId)
            for (sock in sockets) {
                if (sock.subscribedTabId == tabId) {
                    sock.subscribedTabId = null
                }
            }
        }

        private fun handleClientSend(socket: FakeSocket, raw: String) {
            val msg =
                runCatching { decodeAgentsTermJson<WsClientMessage>(raw) }.getOrNull() ?: return
            when (msg) {
                is WsClientMessage.TabSubscribe -> {
                    if (msg.tabId !in openTabIds) {
                        socket.subscribedTabId = null
                        return
                    }
                    socket.subscribedTabId = msg.tabId
                    val sync = buildTabSyncEvent(msg)
                    socket.enqueueOrDeliver(sync, hold = holdGets)
                }
                is WsClientMessage.TabUnsubscribe -> {
                    if (msg.tabId == null || socket.subscribedTabId == msg.tabId) {
                        socket.subscribedTabId = null
                    }
                }
                else -> Unit
            }
        }

        fun emitLiveTailIfSubscribed(tabId: String, ev: WsServerEvent) {
            val sock = currentSocket ?: return
            if (sock.subscribedTabId == tabId) {
                sock.enqueueOrDeliver(ev, hold = holdGets)
            }
        }

        fun emitWorkspaceEvent(ev: WsServerEvent) {
            currentSocket?.enqueueOrDeliver(ev, hold = holdGets)
        }

        private fun buildTabSyncEvent(req: WsClientMessage.TabSubscribe): WsServerEvent.TabSync {
            val tabId = req.tabId
            val all = messagesByTab[tabId].orEmpty().toList()
            val arts = artifactsByTab[tabId].orEmpty().toList()
            val pinned = derivePinnedMessages(all)
            val tab = tabRecord(tabId)
            val tabSeq = tab.seq
            val truncatedAt = truncatedAtSeqByTab[tabId] ?: 0L
            val updatedSeqs = msgUpdatedSeqByTab[tabId].orEmpty()
            val pageSize = (req.limit ?: MESSAGES_PAGE_SIZE).coerceAtLeast(1)
            val effectiveAfter =
                if (
                    req.streamEpoch == streamEpoch &&
                        req.afterSeq != null &&
                        req.afterSeq!! >= truncatedAt
                ) {
                    req.afterSeq
                } else {
                    null
                }
            if (effectiveAfter == tabSeq) {
                return WsServerEvent.TabSync(
                    tabId = tabId,
                    mode = TabSyncMode.UP_TO_DATE,
                    syncId = req.syncId,
                    tab = tab,
                    messages = emptyList(),
                    artifacts = emptyList(),
                    pinnedMessages = emptyList(),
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
                        pinnedMessages = emptyList(),
                        hasMore = false,
                        totalCount = all.size,
                        seq = tabSeq,
                        streamEpoch = streamEpoch,
                        prevMessageId = all.lastOrNull()?.id,
                    )
                }
                if (all.size - firstPos <= pageSize) {
                    return WsServerEvent.TabSync(
                        tabId = tabId,
                        mode = TabSyncMode.DELTA,
                        syncId = req.syncId,
                        tab = tab,
                        messages = all.subList(firstPos, all.size),
                        artifacts = arts,
                        pinnedMessages = pinned,
                        hasMore = firstPos > 0,
                        totalCount = all.size,
                        seq = tabSeq,
                        streamEpoch = streamEpoch,
                        prevMessageId = if (firstPos > 0) all[firstPos - 1].id else null,
                    )
                }
            }
            val start = (all.size - pageSize).coerceAtLeast(0)
            return WsServerEvent.TabSync(
                tabId = tabId,
                mode = TabSyncMode.RESET,
                syncId = req.syncId,
                tab = tab,
                messages = all.subList(start, all.size),
                artifacts = arts,
                pinnedMessages = pinned,
                hasMore = start > 0,
                totalCount = all.size,
                seq = tabSeq,
                streamEpoch = streamEpoch,
            )
        }

        override suspend fun markRead(config: ConnectionConfig, tabId: String) = Unit

        override suspend fun deleteTab(config: ConnectionConfig, tabId: String): DeleteTabResponse {
            deleteServerTab(tabId)
            return DeleteTabResponse(ok = true, prunedTabIds = emptyList())
        }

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
            val computedError =
                if (failNextMessageGets > 0) {
                    failNextMessageGets--
                    IOException("Transient daemon failure")
                } else {
                    null
                }
            val computedResponse =
                if (computedError == null) {
                    buildMessagesResponse(tabId, afterSeq, before, limit)
                } else {
                    null
                }
            if (holdGets) {
                val held = HeldGet(computedResponse, computedError)
                heldGets.add(held)
                held.gate.await()
            }
            if (computedError != null) throw computedError
            return computedResponse!!
        }

        fun releaseHeld(oldest: Boolean) {
            if (currentSocket?.drainOne() == true) return
            if (heldGets.isEmpty()) return
            val idx = if (oldest) 0 else heldGets.lastIndex
            heldGets.removeAt(idx).gate.complete(Unit)
        }

        fun releaseAllHeld() {
            currentSocket?.drainAll()
            val copy = heldGets.toList()
            heldGets.clear()
            for (held in copy) {
                held.gate.complete(Unit)
            }
        }

        private fun buildMessagesResponse(
            tabId: String,
            afterSeq: Long?,
            before: String?,
            limit: Int?,
        ): TabMessagesResponse {
            val all = messagesByTab[tabId].orEmpty().toList()
            val arts = artifactsByTab[tabId].orEmpty().toList()
            val pinned = derivePinnedMessages(all)
            val tab = tabRecord(tabId)
            val tabSeq = tab.seq
            val truncatedAt = truncatedAtSeqByTab[tabId] ?: 0L
            val updatedSeqs = msgUpdatedSeqByTab[tabId].orEmpty()
            val pageSize = (limit ?: MESSAGES_PAGE_SIZE).coerceAtLeast(1)
            return when {
                afterSeq != null && afterSeq >= truncatedAt -> {
                    when {
                        afterSeq == tabSeq ->
                            TabMessagesResponse(
                                tab = tab,
                                messages = emptyList(),
                                artifacts = arts,
                                pinnedMessages = pinned,
                                hasMore = false,
                                totalCount = all.size,
                                incremental = true,
                                seq = tabSeq,
                                streamEpoch = streamEpoch,
                                prevMessageId = all.lastOrNull()?.id,
                            )
                        afterSeq < tabSeq -> {
                            val firstPos = all.indexOfFirst {
                                (updatedSeqs[it.id] ?: 0L) > afterSeq
                            }
                            when {
                                firstPos < 0 ->
                                    TabMessagesResponse(
                                        tab = tab,
                                        messages = emptyList(),
                                        artifacts = arts,
                                        pinnedMessages = pinned,
                                        hasMore = false,
                                        totalCount = all.size,
                                        incremental = true,
                                        seq = tabSeq,
                                        streamEpoch = streamEpoch,
                                        prevMessageId = all.lastOrNull()?.id,
                                    )
                                all.size - firstPos <= pageSize ->
                                    TabMessagesResponse(
                                        tab = tab,
                                        messages = all.subList(firstPos, all.size),
                                        artifacts = arts,
                                        pinnedMessages = pinned,
                                        hasMore = firstPos > 0,
                                        totalCount = all.size,
                                        incremental = true,
                                        seq = tabSeq,
                                        streamEpoch = streamEpoch,
                                        prevMessageId =
                                            if (firstPos > 0) all[firstPos - 1].id else null,
                                    )
                                else -> {
                                    val start = (all.size - pageSize).coerceAtLeast(0)
                                    TabMessagesResponse(
                                        tab = tab,
                                        messages = all.subList(start, all.size),
                                        artifacts = arts,
                                        pinnedMessages = pinned,
                                        hasMore = start > 0,
                                        totalCount = all.size,
                                        incremental = false,
                                        seq = tabSeq,
                                        streamEpoch = streamEpoch,
                                    )
                                }
                            }
                        }
                        else -> {
                            val start = (all.size - pageSize).coerceAtLeast(0)
                            TabMessagesResponse(
                                tab = tab,
                                messages = all.subList(start, all.size),
                                artifacts = arts,
                                pinnedMessages = pinned,
                                hasMore = start > 0,
                                totalCount = all.size,
                                incremental = false,
                                seq = tabSeq,
                                streamEpoch = streamEpoch,
                            )
                        }
                    }
                }

                before != null -> {
                    val pos = all.indexOfFirst { it.id == before }
                    val start = (pos - pageSize).coerceAtLeast(0)
                    TabMessagesResponse(
                        tab = tab,
                        messages = if (pos > 0) all.subList(start, pos) else emptyList(),
                        artifacts = arts,
                        pinnedMessages = pinned,
                        hasMore = start > 0,
                        totalCount = all.size,
                        incremental = false,
                        seq = tabSeq,
                        streamEpoch = streamEpoch,
                    )
                }

                else -> {
                    val start = (all.size - pageSize).coerceAtLeast(0)
                    TabMessagesResponse(
                        tab = tab,
                        messages = all.subList(start, all.size),
                        artifacts = arts,
                        pinnedMessages = pinned,
                        hasMore = start > 0,
                        totalCount = all.size,
                        incremental = false,
                        seq = tabSeq,
                        streamEpoch = streamEpoch,
                    )
                }
            }
        }
    }

    private sealed interface SyncAction {
        data class CreateTab(val initialMessages: Int) : SyncAction

        data class SelectTab(val idx: Int) : SyncAction

        data class DeleteTabRemote(val idx: Int) : SyncAction

        data class DeleteTabLocal(val idx: Int) : SyncAction

        data class AppendMessage(
            val tabIdx: Int,
            val streaming: Boolean,
            val withTool: Boolean,
            val withArtifact: Boolean,
            val withAttachments: Boolean = false,
            val withReplyTo: Boolean = false,
            val withInlineImage: Boolean = false,
            val withSegments: Boolean = false,
            val emitWs: Boolean,
        ) : SyncAction

        data class EmitDelta(
            val tabIdx: Int,
            val textDelta: String?,
            val thinkingDelta: String?,
            val emitWs: Boolean,
        ) : SyncAction

        data class UpdateToolStatus(
            val tabIdx: Int,
            val nextStatus: ToolCallStatus,
            val emitWs: Boolean,
        ) : SyncAction

        data class FinalizeTail(val tabIdx: Int, val suffix: String, val emitWs: Boolean) :
            SyncAction

        data class TogglePin(
            val tabIdx: Int,
            val msgIdx: Int,
            val pinned: Boolean,
            val emitWs: Boolean,
        ) : SyncAction

        data class TruncateTail(
            val tabIdx: Int,
            val fromEndOffset: Int,
            val emitWs: Boolean,
        ) : SyncAction

        data class LoadOlder(val tabIdx: Int) : SyncAction

        data class RetryHistory(val tabIdx: Int) : SyncAction

        data class FailNextGets(val count: Int) : SyncAction

        data class ToggleHoldGets(val hold: Boolean) : SyncAction

        data class ReleaseHeldGet(val oldest: Boolean) : SyncAction

        data class Reconnect(val switchHost: Boolean, val bumpEpoch: Boolean = false) : SyncAction

        data object BackgroundForeground : SyncAction

        data class AdvanceTime(val ms: Long) : SyncAction
    }

    private sealed interface DeltaOp {
        data class Record(
            val tabIdx: Int,
            val msgIdx: Int,
            val text: String?,
            val thinking: String?,
            val advanceMs: Long,
        ) : DeltaOp

        data class SwitchActive(val tabIdx: Int) : DeltaOp

        data object FlushScheduled : DeltaOp

        data class PrepareNonDeltaEvent(val tabIdx: Int, val type: String) : DeltaOp
    }

    @Test
    fun statefulTabHistorySyncAndRecoveryMatchesOracle() = runTest {
        forAllSuspend(
            name = "stateful_tab_history_sync_and_recovery",
            config = PropertyConfig(iterations = 90, baseSeed = 0x5359_4E43_0001L),
            generate = ::generateSyncActions,
            shrink = { actions, isFailing ->
                shrinkListSuspend(actions, maxSteps = 200, isFailing = isFailing)
            },
            check = { actions -> runSyncScenario(actions) },
        )
    }

    @Test
    fun pendingDeltaBufferMatchesDirectDeltaApplication() = runTest {
        forAllSuspend(
            name = "pending_delta_buffer_equivalence",
            config = PropertyConfig(iterations = 120, baseSeed = 0x5359_4E43_0002L),
            generate = ::generateDeltaOps,
            shrink = { ops, isFailing ->
                shrinkListSuspend(ops, maxSteps = 180, isFailing = isFailing)
            },
            check = { ops -> verifyPendingDeltaBuffer(ops) },
        )
    }

    @Test
    fun mergeAndPrependPreserveUniquenessOrderAndPrefixIdentity() {
        forAll(
            name = "merge_loaded_messages_invariants",
            config = PropertyConfig(iterations = 150, baseSeed = 0x5359_4E43_0003L),
            generate = ::generateMergeScenario,
            check = ::verifyMergeScenario,
        )
    }

    private suspend fun runSyncScenario(actions: List<SyncAction>) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var virtualNowMs = 10_000L
        val api = OracleApiClient()
        var cfg = ConnectionConfig(host = "127.0.0.1", port = 7501, token = "tok")
        val repo =
            AgentsTermRepository(
                api = api,
                settings = MemorySettings(cfg),
                deltaFlushIntervalMs = 60L,
                clockMs = { virtualNowMs },
                ioDispatcher = dispatcher,
            )
        val feedStore =
            ChatFeedStore(
                scope = this,
                ownerDispatcher = dispatcher,
                parseDispatcher = dispatcher,
                clockMs = { virtualNowMs },
            )
        feedStore.observeWorkspace(chromeState = repo.chromeState, tabStoreFor = repo::tabStore)

        // Start with one initial tab so every scenario immediately exercises live sync.
        val t0 = api.createServerTab(initialMessages = 3)
        repo.connect(cfg)
        api.sockets.last().emitOpen()
        api.sockets
            .last()
            .emitEvent(
                WsServerEvent.Snapshot(
                    tabs = api.allTabRecords(),
                    activeTabId = t0.id,
                    streamEpoch = api.streamEpoch,
                ),
            )
        runCurrent()

        val ctx =
            SyncRunContext(
                api = api,
                repo = repo,
                config = cfg,
                advanceVirtualTime = { deltaMs ->
                    advanceTimeBy(deltaMs)
                    virtualNowMs += deltaMs
                },
                runScheduled = { runCurrent() },
                bumpClock = { deltaMs -> virtualNowMs += deltaMs },
            )

        try {
            for ((step, action) in actions.withIndex()) {
                executeSyncAction(ctx, action)
                runCurrent()
                assertStepInvariants(
                    stepLabel = "step #$step ($action)",
                    api = api,
                    repo = repo,
                )
            }

            quiesceAndVerify(api, repo, feedStore, this, dispatcher, virtualNowMs) { deltaMs ->
                advanceTimeBy(deltaMs)
                virtualNowMs += deltaMs
                runCurrent()
            }
        } finally {
            feedStore.close()
            repo.close()
        }
    }

    private class SyncRunContext(
        val api: OracleApiClient,
        val repo: AgentsTermRepository,
        var config: ConnectionConfig,
        val advanceVirtualTime: (Long) -> Unit,
        val runScheduled: () -> Unit,
        val bumpClock: (Long) -> Unit,
    )

    private suspend fun executeSyncAction(ctx: SyncRunContext, action: SyncAction) {
        when (action) {
            is SyncAction.CreateTab -> executeCreateTab(ctx, action)
            is SyncAction.SelectTab -> pickOpenTab(ctx.api, action.idx)?.let(ctx.repo::selectTab)
            is SyncAction.DeleteTabRemote -> executeDeleteTabRemote(ctx, action.idx)
            is SyncAction.DeleteTabLocal -> executeDeleteTabLocal(ctx, action.idx)
            is SyncAction.AppendMessage -> applyAppendMessage(ctx.api, action)
            is SyncAction.EmitDelta -> applyEmitDelta(ctx.api, action)
            is SyncAction.UpdateToolStatus -> applyUpdateToolStatus(ctx.api, action)
            is SyncAction.FinalizeTail -> applyFinalizeTail(ctx.api, action)
            is SyncAction.TogglePin -> applyTogglePin(ctx.api, action)
            is SyncAction.TruncateTail -> applyTruncateTail(ctx.api, action)
            is SyncAction.LoadOlder ->
                pickOpenTab(ctx.api, action.tabIdx)?.let(ctx.repo::loadOlderMessages)
            is SyncAction.RetryHistory ->
                pickOpenTab(ctx.api, action.tabIdx)?.let(ctx.repo::retryTabHistory)
            is SyncAction.FailNextGets -> {
                ctx.api.failNextMessageGets =
                    (ctx.api.failNextMessageGets + action.count).coerceAtMost(2)
            }
            is SyncAction.ToggleHoldGets -> {
                ctx.api.holdGets = action.hold
                if (!action.hold) ctx.api.releaseAllHeld()
            }
            is SyncAction.ReleaseHeldGet -> ctx.api.releaseHeld(action.oldest)
            is SyncAction.Reconnect -> executeReconnect(ctx, action.switchHost, action.bumpEpoch)
            SyncAction.BackgroundForeground -> {
                ctx.repo.onBackground()
                ctx.bumpClock(2_500L)
                ctx.repo.ensureConnectedOnForeground()
            }
            is SyncAction.AdvanceTime -> ctx.advanceVirtualTime(action.ms)
        }
    }

    private fun executeCreateTab(ctx: SyncRunContext, action: SyncAction.CreateTab) {
        if (ctx.api.openTabIds.size >= 6) return
        val created = ctx.api.createServerTab(action.initialMessages)
        ctx.api.emitWorkspaceEvent(WsServerEvent.TabCreated(tab = created))
    }

    private fun executeDeleteTabRemote(ctx: SyncRunContext, idx: Int) {
        val tabId = pickOpenTab(ctx.api, idx) ?: return
        if (ctx.api.openTabIds.size <= 1) return
        ctx.api.deleteServerTab(tabId)
        ctx.api.emitWorkspaceEvent(WsServerEvent.TabDeleted(tabId = tabId))
    }

    private suspend fun executeDeleteTabLocal(ctx: SyncRunContext, idx: Int) {
        val tabId = pickOpenTab(ctx.api, idx) ?: return
        if (ctx.api.openTabIds.size <= 1) return
        ctx.repo.deleteTab(tabId)
    }

    private fun executeReconnect(
        ctx: SyncRunContext,
        switchHost: Boolean,
        bumpEpoch: Boolean,
    ) {
        ctx.api.holdGets = false
        ctx.api.releaseAllHeld()
        if (bumpEpoch) {
            ctx.api.streamEpoch = "pbt_epoch_${ctx.api.nextEpochNum++}"
        }
        ctx.api.currentSocket?.emitClosed("simulated_drop")
        if (switchHost) {
            ctx.config = ctx.config.copy(port = if (ctx.config.port == 7501) 7502 else 7501)
            ctx.repo.connect(ctx.config)
        } else {
            ctx.advanceVirtualTime(2_000L)
            ctx.runScheduled()
        }
        val nextSock = ctx.api.sockets.last()
        nextSock.emitOpen()
        nextSock.emitEvent(
            WsServerEvent.Snapshot(
                tabs = ctx.api.allTabRecords(),
                activeTabId = ctx.api.openTabIds.firstOrNull(),
                streamEpoch = ctx.api.streamEpoch,
            ),
        )
    }

    private fun quiesceAndVerify(
        api: OracleApiClient,
        repo: AgentsTermRepository,
        feedStore: ChatFeedStore,
        scope: kotlinx.coroutines.CoroutineScope,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        virtualNowMs: Long,
        advance: (Long) -> Unit,
    ) {
        api.failNextMessageGets = 0
        api.holdGets = false
        api.releaseAllHeld()
        advance(0L)
        repeat(4) { advance(5_000L) }
        val activeId = repo.snapshotState().activeTab?.id
        if (activeId != null && activeId in repo.snapshotState().historyErrorByTab) {
            repo.retryTabHistory(activeId)
            advance(0L)
        }
        assertQuiescenceInvariants(api, repo, feedStore, scope, dispatcher, virtualNowMs, advance)
    }

    private fun applyAppendMessage(api: OracleApiClient, action: SyncAction.AppendMessage) {
        val tabId = pickOpenTab(api, action.tabIdx) ?: return
        val list = api.messagesByTab[tabId] ?: return
        val ts = api.nextTimestamp++
        val id = "m${api.nextMsgSeq++}"
        val isAssistant =
            action.streaming || action.withTool || action.withArtifact || action.withInlineImage
        val tools = buildSampleTools(api, id, action)
        val artifacts = buildSampleArtifacts(api, tabId, id, ts, action)
        val attachments = buildSampleAttachments(api, isAssistant, action)
        val replyTo = buildSampleReplyTo(list, action)
        val bodyText = buildSampleBodyText(id, isAssistant, action)
        val segments = buildSampleSegments(isAssistant, bodyText, tools, action)
        val msg =
            ChatMessage(
                id = id,
                tabId = tabId,
                role = if (isAssistant) MessageRole.ASSISTANT else MessageRole.USER,
                text = bodyText,
                toolCalls = tools,
                segments = segments,
                attachments = attachments,
                artifacts = artifacts,
                replyTo = replyTo,
                status = if (action.streaming) MessageStatus.STREAMING else MessageStatus.COMPLETE,
                createdAt = ts,
                updatedAt = ts,
            )
        list.add(msg)
        val seq = api.bumpSeq(tabId, msg.id)
        if (action.emitWs) {
            api.emitLiveTailIfSubscribed(
                tabId,
                WsServerEvent.MessageCreated(tabId = tabId, seq = seq, message = msg),
            )
        }
    }

    private fun buildSampleTools(
        api: OracleApiClient,
        msgId: String,
        action: SyncAction.AppendMessage,
    ): List<ToolCallItem> {
        if (!action.withTool) return emptyList()
        return listOf(
            ToolCallItem(
                id = "tc_${api.nextToolSeq++}",
                name = "Bash",
                inputSummary = "echo $msgId",
                status = if (action.streaming) ToolCallStatus.RUNNING else ToolCallStatus.DONE,
            ),
        )
    }

    private fun buildSampleArtifacts(
        api: OracleApiClient,
        tabId: String,
        msgId: String,
        ts: Long,
        action: SyncAction.AppendMessage,
    ): List<HtmlArtifact> {
        if (!action.withArtifact) return emptyList()
        val art =
            HtmlArtifact(
                id = "art_${api.nextArtifactSeq++}",
                tabId = tabId,
                messageId = msgId,
                title = "Art $msgId",
                sha256 = "sha_$msgId",
                createdAt = ts,
            )
        api.artifactsByTab.getOrPut(tabId) { ArrayList() }.add(art)
        return listOf(art)
    }

    private fun buildSampleAttachments(
        api: OracleApiClient,
        isAssistant: Boolean,
        action: SyncAction.AppendMessage,
    ): List<MessageAttachment> {
        if (isAssistant || !action.withAttachments) return emptyList()
        val imgId = "att_${api.nextAttachmentSeq++}"
        val fileId = "att_${api.nextAttachmentSeq++}"
        return listOf(
            MessageAttachment(
                id = imgId,
                name = "$imgId.png",
                mimeType = "image/png",
                bytes = 1_024L,
            ),
            MessageAttachment(
                id = fileId,
                name = "$fileId.pdf",
                mimeType = "application/pdf",
                bytes = 4_096L,
            ),
        )
    }

    private fun buildSampleReplyTo(
        list: List<ChatMessage>,
        action: SyncAction.AppendMessage,
    ): MessageReplyRef? {
        if (!action.withReplyTo || list.isEmpty()) return null
        val target = list[Math.floorMod(action.tabIdx, list.size)]
        return MessageReplyRef(
            messageId = target.id,
            role = target.role,
            preview = target.text.take(40),
        )
    }

    private fun buildSampleBodyText(
        msgId: String,
        isAssistant: Boolean,
        action: SyncAction.AppendMessage,
    ): String =
        if (isAssistant && action.withInlineImage) {
            "body_$msgId\n\n![img $msgId](/tmp/pbt_$msgId.png)"
        } else {
            "body_$msgId"
        }

    private fun buildSampleSegments(
        isAssistant: Boolean,
        bodyText: String,
        tools: List<ToolCallItem>,
        action: SyncAction.AppendMessage,
    ): List<MessageSegment> {
        if (!isAssistant || !action.withSegments || tools.isEmpty()) return emptyList()
        return listOf(
            MessageSegment(type = MessageSegmentType.TEXT, text = bodyText),
            MessageSegment(type = MessageSegmentType.TOOL, toolCallId = tools.first().id),
        )
    }

    private fun applyTogglePin(api: OracleApiClient, action: SyncAction.TogglePin) {
        val tabId = pickOpenTab(api, action.tabIdx) ?: return
        val list = api.messagesByTab[tabId] ?: return
        if (list.isEmpty()) return
        val pos = Math.floorMod(action.msgIdx, list.size)
        val cur = list[pos]
        if (cur.pinned == action.pinned) return
        val updated =
            cur.copy(
                pinned = action.pinned,
                pinnedAt = if (action.pinned) api.nextTimestamp++ else null,
            )
        list[pos] = updated
        val seq = api.bumpSeq(tabId, updated.id)
        if (action.emitWs) {
            api.emitLiveTailIfSubscribed(
                tabId,
                WsServerEvent.MessageUpdated(tabId = tabId, seq = seq, message = updated),
            )
        }
    }

    private fun applyTruncateTail(api: OracleApiClient, action: SyncAction.TruncateTail) {
        val tabId = pickOpenTab(api, action.tabIdx) ?: return
        val list = api.messagesByTab[tabId] ?: return
        if (list.size <= 1) return
        val cutFrom = (list.size - action.fromEndOffset.coerceIn(1, list.size - 1)).coerceAtLeast(1)
        val fromId = list[cutFrom].id
        val removedIds = HashSet<String>()
        while (list.size > cutFrom) {
            val removed = list.removeAt(list.lastIndex)
            removedIds.add(removed.id)
            api.msgUpdatedSeqByTab[tabId]?.remove(removed.id)
        }
        api.artifactsByTab[tabId]?.removeAll { it.messageId in removedIds }
        val seq = api.bumpSeq(tabId, null)
        api.truncatedAtSeqByTab[tabId] = seq
        if (action.emitWs) {
            api.emitLiveTailIfSubscribed(
                tabId,
                WsServerEvent.MessagesTruncated(
                    tabId = tabId,
                    seq = seq,
                    fromMessageId = fromId,
                    pinnedMessages = derivePinnedMessages(list),
                    remainingCount = list.size,
                ),
            )
            api.emitWorkspaceEvent(WsServerEvent.TabUpdated(tab = api.tabRecord(tabId)))
        }
    }

    private fun applyEmitDelta(api: OracleApiClient, action: SyncAction.EmitDelta) {
        val tabId = pickOpenTab(api, action.tabIdx) ?: return
        val list = api.messagesByTab[tabId] ?: return
        val lastIdx = list.lastIndex
        if (lastIdx < 0 || list[lastIdx].status != MessageStatus.STREAMING) return
        val updated = applyDeltaToMessage(list[lastIdx], action.textDelta, action.thinkingDelta)
        list[lastIdx] = updated
        val seq = api.bumpSeq(tabId, updated.id)
        if (action.emitWs) {
            api.emitLiveTailIfSubscribed(
                tabId,
                WsServerEvent.MessageDelta(
                    tabId = tabId,
                    seq = seq,
                    messageId = updated.id,
                    textDelta = action.textDelta,
                    thinkingDelta = action.thinkingDelta,
                ),
            )
        }
    }

    private fun applyUpdateToolStatus(api: OracleApiClient, action: SyncAction.UpdateToolStatus) {
        val tabId = pickOpenTab(api, action.tabIdx) ?: return
        val list = api.messagesByTab[tabId] ?: return
        val lastIdx = list.lastIndex
        if (lastIdx < 0) return
        val msg = list[lastIdx]
        if (msg.status != MessageStatus.STREAMING || msg.toolCalls.isEmpty()) return
        val updatedTool = msg.toolCalls.last().copy(status = action.nextStatus, output = "ok")
        val nextTools = msg.toolCalls.dropLast(1) + updatedTool
        list[lastIdx] = msg.copy(toolCalls = nextTools)
        val seq = api.bumpSeq(tabId, msg.id)
        if (action.emitWs) {
            api.emitLiveTailIfSubscribed(
                tabId,
                WsServerEvent.ToolUpdate(
                    tabId = tabId,
                    seq = seq,
                    messageId = msg.id,
                    toolCall = updatedTool,
                ),
            )
        }
    }

    private fun applyFinalizeTail(api: OracleApiClient, action: SyncAction.FinalizeTail) {
        val tabId = pickOpenTab(api, action.tabIdx) ?: return
        val list = api.messagesByTab[tabId] ?: return
        val lastIdx = list.lastIndex
        if (lastIdx < 0 || list[lastIdx].status != MessageStatus.STREAMING) return
        val finalized =
            applyDeltaToMessage(list[lastIdx], action.suffix, null)
                .copy(status = MessageStatus.COMPLETE)
        list[lastIdx] = finalized
        val seq = api.bumpSeq(tabId, finalized.id)
        if (action.emitWs) {
            api.emitLiveTailIfSubscribed(
                tabId,
                WsServerEvent.MessageUpdated(
                    tabId = tabId,
                    seq = seq,
                    message = finalized,
                ),
            )
            api.emitWorkspaceEvent(
                WsServerEvent.TabUpdated(tab = api.tabRecord(tabId)),
            )
        }
    }

    private fun assertStepInvariants(
        stepLabel: String,
        api: OracleApiClient,
        repo: AgentsTermRepository,
    ) {
        val state = repo.snapshotState()
        val openIds = state.tabs.mapTo(HashSet()) { it.id }

        // 1. No resurrected/leaked deleted tab IDs in sync metadata maps/sets.
        assertTrue(
            "$stepLabel: syncedTabIds leaked deleted tab (${state.syncedTabIds} vs $openIds)",
            openIds.containsAll(state.syncedTabIds),
        )
        assertTrue(
            "$stepLabel: loadingTabIds leaked deleted tab",
            openIds.containsAll(state.loadingTabIds),
        )
        assertTrue(
            "$stepLabel: loadingOlderTabIds leaked deleted tab",
            openIds.containsAll(state.loadingOlderTabIds),
        )
        assertTrue(
            "$stepLabel: historyErrorByTab leaked deleted tab",
            openIds.containsAll(state.historyErrorByTab.keys),
        )
        assertTrue(
            "$stepLabel: olderPageErrorByTab leaked deleted tab",
            openIds.containsAll(state.olderPageErrorByTab.keys),
        )
        assertTrue(
            "$stepLabel: messagesByTab leaked deleted tab (${state.messagesByTab.keys} vs $openIds)",
            openIds.containsAll(state.messagesByTab.keys),
        )

        // 2. No duplicate message IDs in any tab, and order matches canonical server order.
        for ((tabId, localMsgs) in state.messagesByTab) {
            val ids = localMsgs.map { it.id }
            assertEquals("$stepLabel: duplicate message IDs in $tabId", ids.toSet().size, ids.size)
            val serverOrder = api.messagesByTab[tabId]?.mapIndexed { i, m -> m.id to i }?.toMap()
            if (serverOrder != null) {
                var prevPos = -1
                for (id in ids) {
                    val pos = serverOrder[id] ?: continue
                    assertTrue(
                        "$stepLabel: out-of-order messages in $tabId ($ids)",
                        pos > prevPos,
                    )
                    prevPos = pos
                }
            }
        }

        // 3. Normalized store flows stay in lockstep with point-in-time snapshot.
        val expectedChrome = state.toChromeState()
        val actualChrome = repo.chromeState.value
        assertEquals(
            "$stepLabel: tabStoreCount diverged from open tabs",
            openIds.size,
            repo.tabStoreCount,
        )
        assertEquals(
            "$stepLabel: chromeState tabs count diverged",
            expectedChrome.tabs.size,
            actualChrome.tabs.size,
        )
        for (i in expectedChrome.tabs.indices) {
            assertTrue(
                "$stepLabel: chromeState tab[$i] diverged from snapshot",
                expectedChrome.tabs[i].hasSameChromeAs(actualChrome.tabs[i]),
            )
        }
        assertEquals(
            "$stepLabel: chromeState non-tab fields diverged from snapshot",
            expectedChrome.copy(tabs = actualChrome.tabs),
            actualChrome,
        )
        assertEquals(
            "$stepLabel: activeMessages diverged from state",
            state.activeMessages,
            repo.activeMessages.value,
        )
        assertEquals(
            "$stepLabel: activePendingOutgoing diverged from state",
            state.activePendingOutgoing,
            repo.activePendingOutgoing.value,
        )
        assertEquals(
            "$stepLabel: activeArtifacts diverged from state",
            state.activeArtifacts,
            repo.activeArtifacts.value,
        )
        assertEquals(
            "$stepLabel: activeTabHistory diverged from state",
            state.activeTabHistoryState,
            repo.activeTabHistory.value,
        )
        assertEquals(
            "$stepLabel: activeStatusDetail diverged from state",
            state.activeTab?.statusDetail,
            repo.activeStatusDetail.value,
        )
    }

    private fun assertQuiescenceInvariants(
        api: OracleApiClient,
        repo: AgentsTermRepository,
        feedStore: ChatFeedStore,
        scope: kotlinx.coroutines.CoroutineScope,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        virtualNowMs: Long,
        advance: (Long) -> Unit,
    ) {
        val state = repo.snapshotState()
        assertTrue(
            "Stuck loadingTabIds after quiescence: ${state.loadingTabIds}",
            state.loadingTabIds.isEmpty(),
        )
        assertTrue(
            "Stuck loadingOlderTabIds after quiescence: ${state.loadingOlderTabIds}",
            state.loadingOlderTabIds.isEmpty(),
        )

        val activeTab = state.activeTab ?: return
        val tabId = activeTab.id
        // If offline WS events were skipped (emitWs=false), a foreground resume probe catches up.
        if (
            state.messagesByTab[tabId]?.map { it.id } !=
                api.messagesByTab[tabId]?.takeLast(state.messagesByTab[tabId]?.size ?: 0)?.map {
                    it.id
                } || tabId !in state.syncedTabIds
        ) {
            repo.onBackground()
            advance(2_500L)
            repo.ensureConnectedOnForeground()
            advance(100L)
        } else {
            // Even when IDs match, probe once if server modified text/status/tools without WS.
            repo.onBackground()
            advance(2_500L)
            repo.ensureConnectedOnForeground()
            advance(100L)
        }

        val syncedState = repo.snapshotState()
        val historyUi = syncedState.activeTabHistoryState
        assertTrue("Active tab $tabId should be synced (t=$virtualNowMs)", historyUi.isSynced)
        assertFalse("Active tab $tabId should not be loading", historyUi.isLoading)
        assertNull("Active tab $tabId should have no history error", historyUi.historyError)

        // Load all remaining older pages and assert 100% reconstruction + reference identity.
        var safety = 0
        while (repo.snapshotState().activeTabHistoryState.hasMoreBefore && safety++ < 20) {
            val beforeMsgs = repo.snapshotState().activeMessages
            val firstBefore = beforeMsgs.firstOrNull()
            repo.loadOlderMessages(tabId)
            advance(100L)
            val afterMsgs = repo.snapshotState().activeMessages
            if (firstBefore != null) {
                val idx = afterMsgs.indexOfFirst { it.id == firstBefore.id }
                assertTrue("Existing message disappeared after prepend", idx >= 0)
                assertSame(
                    "Prepending older page broke object identity",
                    firstBefore,
                    afterMsgs[idx],
                )
            }
        }

        val fullLocal = repo.snapshotState().activeMessages
        val fullServer = api.messagesByTab[tabId].orEmpty()
        assertEquals(
            "Full history IDs mismatch for $tabId",
            fullServer.map { it.id },
            fullLocal.map { it.id },
        )
        for (i in fullServer.indices) {
            val s = fullServer[i]
            val l = fullLocal[i]
            assertEquals("Text mismatch for ${s.id}", s.text, l.text)
            assertEquals("Status mismatch for ${s.id}", s.status, l.status)
            assertEquals("ToolCalls mismatch for ${s.id}", s.toolCalls, l.toolCalls)
            assertEquals("Segments mismatch for ${s.id}", s.segments, l.segments)
            assertEquals("Attachments mismatch for ${s.id}", s.attachments, l.attachments)
            assertEquals("Artifacts mismatch for ${s.id}", s.artifacts, l.artifacts)
            assertEquals("ReplyTo mismatch for ${s.id}", s.replyTo, l.replyTo)
            assertEquals("Pinned mismatch for ${s.id}", s.pinned, l.pinned)
            assertEquals("PinnedAt mismatch for ${s.id}", s.pinnedAt, l.pinnedAt)
        }
        assertEquals(
            "Pinned summaries mismatch for $tabId",
            derivePinnedMessages(fullServer),
            repo.tabStore(tabId)?.pinnedMessages?.value.orEmpty(),
        )

        // Verify the live ChatFeedStore (accumulated across all deltas, truncations, and
        // reconnects) matches a fresh cold ChatTabFeedPipeline build from the server oracle.
        advance(100L)
        feedStore.syncNow()
        advance(100L)
        val liveFeed = feedStore.activeFeed.value
        val activeRecord = requireNotNull(repo.chromeState.value.activeTab)
        val coldPipeline =
            ChatTabFeedPipeline(
                tabId = tabId,
                scope = scope,
                parseDispatcher = dispatcher,
                syncThresholdChars = Int.MAX_VALUE,
            )
        val coldSnapshot =
            coldPipeline.update(
                ChatFeedInput.fromTab(
                    tab = activeRecord,
                    messages = fullServer,
                    tabArtifacts = api.artifactsByTab[tabId].orEmpty().toList(),
                    useLiveStatusDetailFlow = true,
                ),
            )
        coldPipeline.close()
        assertEquals("ChatFeedStore tabId mismatch", tabId, liveFeed.tabId)
        assertEquals(
            "ChatFeedStore message IDs diverged from cold build",
            coldSnapshot.messages.map { it.id },
            liveFeed.snapshot.messages.map { it.id },
        )
        assertEquals(
            "ChatFeedStore item keys diverged from cold build",
            coldSnapshot.items.map { it.key },
            liveFeed.snapshot.items.map { it.key },
        )

        // If all messages are finalized, reconnecting with an unchanged snapshot must issue 0 GETs.
        if (fullServer.none { it.status == MessageStatus.STREAMING }) {
            val callsBefore = api.messageCalls.size
            val firstRef = fullLocal.firstOrNull()
            api.currentSocket?.emitClosed("idle_reconnect")
            advance(2_000L)
            val nextSock = api.sockets.last()
            nextSock.emitOpen()
            nextSock.emitEvent(
                WsServerEvent.Snapshot(
                    tabs = api.allTabRecords(),
                    activeTabId = tabId,
                ),
            )
            advance(100L)
            assertEquals(
                "Unchanged finalized tab must issue 0 HTTP GETs on reconnect",
                callsBefore,
                api.messageCalls.size,
            )
            if (firstRef != null) {
                assertSame(firstRef, repo.snapshotState().activeMessages.first())
            }
        }
    }

    private suspend fun verifyPendingDeltaBuffer(ops: List<DeltaOp>) = runTest {
        val tabs = listOf("t1", "t2")
        val initialMsgs = tabs.associateWith { tid ->
            listOf(
                ChatMessage(
                    id = "${tid}_m1",
                    tabId = tid,
                    role = MessageRole.ASSISTANT,
                    status = MessageStatus.STREAMING,
                ),
                ChatMessage(
                    id = "${tid}_m2",
                    tabId = tid,
                    role = MessageRole.ASSISTANT,
                    status = MessageStatus.STREAMING,
                ),
            )
        }
        var bufferedState =
            WorkspaceState(
                tabs =
                    tabs.map {
                        TabRecord(id = it, title = it, agent = AgentKind.Claude, cwd = "/w")
                    },
                selectedTabId = "t1",
                messagesByTab = initialMsgs,
            )
        var directState = bufferedState
        var nowMs = 1_000L
        lateinit var buffer: PendingDeltaBuffer
        buffer =
            PendingDeltaBuffer(
                scope = this,
                flushIntervalMs = 60L,
                clockMs = { nowMs },
            )

        for (op in ops) {
            when (op) {
                is DeltaOp.Record -> {
                    nowMs += op.advanceMs
                    val tabId = tabs[op.tabIdx % tabs.size]
                    val msgId = "${tabId}_m${(op.msgIdx % 2) + 1}"
                    val env =
                        WsServerEvent.MessageDelta(
                            tabId = tabId,
                            messageId = msgId,
                            textDelta = op.text,
                            thinkingDelta = op.thinking,
                        )
                    buffer.recordDelta(
                        event = env,
                        activeTabId = bufferedState.selectedTabId,
                        flushNow = { id ->
                            bufferedState =
                                buffer.applyTo(bufferedState, tabId = id, consume = true)
                        },
                        onScheduledFlush = {
                            buffer.onScheduledFlushEntered()
                            val active = bufferedState.selectedTabId
                            if (active != null) {
                                bufferedState =
                                    buffer.applyTo(bufferedState, tabId = active, consume = true)
                                buffer.markActiveFlushed(nowMs)
                            }
                        },
                    )
                    directState = applyDirectDelta(directState, tabId, msgId, op.text, op.thinking)
                }

                is DeltaOp.SwitchActive -> {
                    val nextTab = tabs[op.tabIdx % tabs.size]
                    buffer.cancelScheduledFlush()
                    bufferedState =
                        buffer
                            .applyTo(bufferedState, tabId = nextTab, consume = true)
                            .copy(selectedTabId = nextTab)
                    buffer.markActiveFlushed(nowMs)
                    directState = directState.copy(selectedTabId = nextTab)
                }

                DeltaOp.FlushScheduled -> {
                    advanceTimeBy(100L)
                    nowMs += 100L
                    runCurrent()
                }

                is DeltaOp.PrepareNonDeltaEvent -> {
                    val tabId = tabs[op.tabIdx % tabs.size]
                    val env: WsServerEvent =
                        when (op.type) {
                            "tool_update" ->
                                WsServerEvent.ToolUpdate(
                                    tabId = tabId,
                                    messageId = "${tabId}_m1",
                                    toolCall =
                                        ToolCallItem(
                                            id = "tc_prep",
                                            name = "Bash",
                                            status = ToolCallStatus.DONE,
                                        ),
                                )
                            "message_updated" ->
                                WsServerEvent.MessageUpdated(
                                    tabId = tabId,
                                    message =
                                        ChatMessage(
                                            id = "${tabId}_m1",
                                            tabId = tabId,
                                            role = MessageRole.ASSISTANT,
                                        ),
                                )
                            else ->
                                WsServerEvent.TabUpdated(
                                    tab =
                                        TabRecord(
                                            id = tabId,
                                            title = tabId,
                                            agent = AgentKind.Claude,
                                            cwd = "/w",
                                        ),
                                )
                        }
                    bufferedState = buffer.prepareStateForEvent(bufferedState, env)
                }
            }
            // Point-in-time snapshot with pending deltas must ALWAYS equal direct state!
            val snapshot = buffer.applyTo(bufferedState, consume = false)
            assertEquals(directState.messagesByTab, snapshot.messagesByTab)
        }

        // After draining everything, bufferedState itself must equal directState.
        val drained = buffer.applyTo(bufferedState, consume = true)
        assertEquals(directState.messagesByTab, drained.messagesByTab)
    }

    private fun applyDirectDelta(
        state: WorkspaceState,
        tabId: String,
        msgId: String,
        textDelta: String?,
        thinkingDelta: String?,
    ): WorkspaceState {
        val list = state.messagesByTab[tabId] ?: return state
        val updated = list.map { msg ->
            if (msg.id == msgId) applyDeltaToMessage(msg, textDelta, thinkingDelta) else msg
        }
        return state.copy(messagesByTab = state.messagesByTab + (tabId to updated))
    }

    private data class MergeScenario(
        val existing: List<ChatMessage>,
        val incoming: List<ChatMessage>,
        val anchorId: String?,
        val incremental: Boolean,
        val older: List<ChatMessage>,
        val artifacts: List<HtmlArtifact>,
    )

    private fun buildCanonicalMessages(rng: PbtRng, total: Int): List<ChatMessage> =
        (1..total).map { i ->
            val isLast = i == total
            val streaming = isLast && rng.nextBoolean()
            val tools =
                if (isLast && rng.nextBoolean()) {
                    listOf(
                        ToolCallItem(id = "tc1", name = "Bash", status = ToolCallStatus.RUNNING),
                    )
                } else {
                    emptyList()
                }
            ChatMessage(
                id = "m$i",
                tabId = "t1",
                role = if (i % 2 == 1) MessageRole.USER else MessageRole.ASSISTANT,
                text = "v1_$i" + if (streaming) "_long_stream" else "",
                thinking = if (streaming && rng.nextBoolean()) "think_short" else null,
                toolCalls = tools,
                status = if (streaming) MessageStatus.STREAMING else MessageStatus.COMPLETE,
                createdAt = i.toLong() * 10L,
            )
        }

    private fun maybeStaleIncoming(rng: PbtRng, msg: ChatMessage): ChatMessage {
        if (msg.status != MessageStatus.STREAMING || !rng.nextBoolean()) return msg
        return msg.copy(
            text = msg.text.dropLast(rng.nextInt(0, msg.text.length.coerceAtMost(6))),
            thinking = msg.thinking.orEmpty() + "_more_thinking",
            toolCalls =
                msg.toolCalls.map { it.copy(status = ToolCallStatus.DONE, output = "finished") },
        )
    }

    private fun generateMergeScenario(rng: PbtRng): MergeScenario {
        val total = rng.nextInt(1, 14)
        val canonical = buildCanonicalMessages(rng, total)
        val split = rng.nextInt(0, total + 1)
        val existing = canonical.subList(0, split).toList()
        val incremental = rng.nextBoolean() && existing.isNotEmpty()
        val anchorIdx = if (incremental) rng.nextInt(0, existing.size) else -1
        val anchorId = if (anchorIdx >= 0) existing[anchorIdx].id else null
        val incomingStart = if (incremental) anchorIdx + 1 else rng.nextInt(0, total + 1)
        val incoming = canonical.subList(incomingStart, total).map { maybeStaleIncoming(rng, it) }
        val older =
            (0 until rng.nextInt(0, 4)).map { k ->
                ChatMessage(
                    id = "old_$k",
                    tabId = "t1",
                    role = MessageRole.USER,
                    text = "old $k",
                    createdAt = k.toLong(),
                )
            }
        val artifacts =
            if (rng.nextBoolean()) {
                listOf(HtmlArtifact(id = "a1", tabId = "t1", title = "Updated", createdAt = 5L))
            } else {
                emptyList()
            }
        return MergeScenario(existing, incoming, anchorId, incremental, older, artifacts)
    }

    private fun verifyMergeScenario(s: MergeScenario) {
        val res =
            TabMessagesResponse(
                tab =
                    TabRecord(
                        id = "t1",
                        title = "T1",
                        agent = AgentKind.Claude,
                        cwd = "/work",
                        seq = 10L,
                    ),
                messages = s.incoming,
                artifacts = s.artifacts,
                hasMore = !s.incremental && s.incoming.size < s.existing.size,
                totalCount = maxOf(s.existing.size, s.incoming.size),
                incremental = s.incremental,
                seq = 10L,
                streamEpoch = "pbt_epoch_1",
                prevMessageId = s.anchorId,
            )
        val (merged, _) =
            applySequencedMessages(
                existing = s.existing,
                res = res,
                existingHasMoreBefore = false,
            )
        val ids = merged.map { it.id }
        assertEquals("Duplicate IDs after applySequencedMessages", ids.toSet().size, ids.size)
        verifyPrefixIdentity(s, merged)

        val prepended = prependOlderMessages(merged, s.older, s.artifacts)
        val prepIds = prepended.map { it.id }
        assertEquals("Duplicate IDs after prependOlderMessages", prepIds.toSet().size, prepIds.size)
        assertTrue("Prepended list lost existing messages", prepIds.containsAll(ids))
    }

    private fun verifyPrefixIdentity(s: MergeScenario, merged: List<ChatMessage>) {
        if (!s.incremental || s.anchorId == null || s.incoming.isEmpty()) return
        val anchorIdx = s.existing.indexOfLast { it.id == s.anchorId }
        if (anchorIdx < 0) return
        for (i in 0..anchorIdx) {
            assertEquals(s.existing[i].id, merged[i].id)
            if (s.existing[i].artifacts.isEmpty()) {
                assertSame(s.existing[i], merged[i])
            }
        }
    }

    private fun pickOpenTab(api: OracleApiClient, idx: Int): String? {
        if (api.openTabIds.isEmpty()) return null
        return api.openTabIds[Math.floorMod(idx, api.openTabIds.size)]
    }

    private fun generateSyncActions(rng: PbtRng): List<SyncAction> {
        val count = rng.nextInt(8, 28)
        return List(count) {
            rng.weighted(
                listOf(
                    2 to { SyncAction.CreateTab(rng.pick(listOf(0, 1, 5, 23))) },
                    3 to { SyncAction.SelectTab(rng.nextInt(6)) },
                    2 to { SyncAction.DeleteTabRemote(rng.nextInt(6)) },
                    1 to { SyncAction.DeleteTabLocal(rng.nextInt(6)) },
                    5 to
                        {
                            SyncAction.AppendMessage(
                                tabIdx = rng.nextInt(6),
                                streaming = rng.nextBoolean(),
                                withTool = rng.chance(1, 3),
                                withArtifact = rng.chance(1, 4),
                                withAttachments = rng.chance(1, 3),
                                withReplyTo = rng.chance(1, 3),
                                withInlineImage = rng.chance(1, 4),
                                withSegments = rng.chance(1, 2),
                                emitWs = rng.chance(3, 4),
                            )
                        },
                    4 to
                        {
                            SyncAction.EmitDelta(
                                tabIdx = rng.nextInt(6),
                                textDelta =
                                    if (rng.chance(3, 4)) " ${rng.nextAsciiWord(1, 5)}" else null,
                                thinkingDelta =
                                    if (rng.chance(1, 3)) " th_${rng.nextAsciiWord(1, 3)}"
                                    else null,
                                emitWs = rng.chance(3, 4),
                            )
                        },
                    2 to
                        {
                            SyncAction.UpdateToolStatus(
                                tabIdx = rng.nextInt(6),
                                nextStatus =
                                    rng.pick(listOf(ToolCallStatus.DONE, ToolCallStatus.ERROR)),
                                emitWs = rng.chance(3, 4),
                            )
                        },
                    3 to
                        {
                            SyncAction.FinalizeTail(
                                tabIdx = rng.nextInt(6),
                                suffix = if (rng.nextBoolean()) " done." else "",
                                emitWs = rng.chance(3, 4),
                            )
                        },
                    2 to
                        {
                            SyncAction.TogglePin(
                                tabIdx = rng.nextInt(6),
                                msgIdx = rng.nextInt(25),
                                pinned = rng.nextBoolean(),
                                emitWs = rng.chance(3, 4),
                            )
                        },
                    1 to
                        {
                            SyncAction.TruncateTail(
                                tabIdx = rng.nextInt(6),
                                fromEndOffset = rng.nextInt(1, 4),
                                emitWs = rng.chance(3, 4),
                            )
                        },
                    2 to { SyncAction.LoadOlder(rng.nextInt(6)) },
                    1 to { SyncAction.RetryHistory(rng.nextInt(6)) },
                    2 to { SyncAction.FailNextGets(rng.nextInt(1, 3)) },
                    2 to { SyncAction.ToggleHoldGets(rng.nextBoolean()) },
                    2 to { SyncAction.ReleaseHeldGet(rng.nextBoolean()) },
                    2 to
                        {
                            SyncAction.Reconnect(
                                switchHost = rng.chance(1, 4),
                                bumpEpoch = rng.chance(1, 3),
                            )
                        },
                    2 to { SyncAction.BackgroundForeground },
                    2 to { SyncAction.AdvanceTime(rng.pick(listOf(30L, 80L, 1_100L))) },
                ),
            )
        }
    }

    private fun generateDeltaOps(rng: PbtRng): List<DeltaOp> {
        val count = rng.nextInt(5, 25)
        return List(count) {
            rng.weighted(
                listOf(
                    6 to
                        {
                            DeltaOp.Record(
                                tabIdx = rng.nextInt(2),
                                msgIdx = rng.nextInt(2),
                                text = if (rng.chance(3, 4)) rng.nextAsciiWord(1, 6) else null,
                                thinking = if (rng.chance(1, 2)) rng.nextAsciiWord(1, 4) else null,
                                advanceMs = rng.pick(listOf(0L, 10L, 30L, 70L)),
                            )
                        },
                    2 to { DeltaOp.SwitchActive(rng.nextInt(2)) },
                    2 to { DeltaOp.FlushScheduled },
                    2 to
                        {
                            DeltaOp.PrepareNonDeltaEvent(
                                tabIdx = rng.nextInt(2),
                                type =
                                    rng.pick(
                                        listOf("tool_update", "message_updated", "tab_updated"),
                                    ),
                            )
                        },
                ),
            )
        }
    }
}
