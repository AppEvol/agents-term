package com.appevol.agentsterm.sync

import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageSkillInput
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.OutgoingDeliveryState
import com.appevol.agentsterm.data.OutgoingTarget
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
import com.appevol.agentsterm.ui.chat.ChatFeedInput
import com.appevol.agentsterm.ui.chat.ChatFeedItem
import com.appevol.agentsterm.ui.chat.ChatTabFeedPipeline
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OptimisticSendReconciliationTest {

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

        fun emitOpen() = onOpenCb()

        fun emitEvent(ev: WsServerEvent) {
            if (!closed) onEventCb(ev)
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
            onClosedCb(reason, null)
            return true
        }

        override fun cancel() {
            closed = true
        }
    }

    private data class RecordedSend(
        val tabId: String,
        val text: String,
        val clientMutationId: String?,
        val isInterrupt: Boolean,
    )

    private class ControlledApiClient : AgentsTermApiClient() {
        val sockets = mutableListOf<FakeSocket>()
        val sentCalls = mutableListOf<RecordedSend>()
        val pendingSendGates = ArrayDeque<CompletableDeferred<Result<SendMessageResponse>>>()
        val pendingInterruptGates = ArrayDeque<CompletableDeferred<Result<TabRecord?>>>()
        val subscribeReqs = mutableListOf<WsClientMessage.TabSubscribe>()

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
            sentCalls.add(RecordedSend(tabId, text, clientMutationId, isInterrupt = false))
            val gate = pendingSendGates.removeFirst()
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
            sentCalls.add(RecordedSend(tabId, text.orEmpty(), clientMutationId, isInterrupt = true))
            val gate = pendingInterruptGates.removeFirst()
            return gate.await().getOrThrow()
        }

        override fun openWebSocket(
            config: ConnectionConfig,
            onOpen: () -> Unit,
            onEvent: (WsServerEvent) -> Unit,
            onClosed: (String?, Int?) -> Unit,
        ): WebSocket =
            FakeSocket(onOpen, onEvent, onClosed) { _, raw ->
                    val parsed = runCatching {
                        decodeAgentsTermJson<WsClientMessage>(raw)
                    }
                        .getOrNull()
                    if (parsed is WsClientMessage.TabSubscribe) {
                        subscribeReqs.add(parsed)
                    }
                }
                .also { sockets.add(it) }
    }

    private fun bootstrapRepo(
        api: ControlledApiClient,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        tab: TabRecord =
            TabRecord(id = "t1", title = "Tab", agent = AgentKind.Claude, cwd = "/work"),
    ): Pair<AgentsTermRepository, FakeSocket> {
        val cfg = ConnectionConfig(host = "127.0.0.1", port = 7501, token = "tok")
        val repo =
            AgentsTermRepository(
                api = api,
                settings = MemorySettings(cfg),
                ioDispatcher = dispatcher,
            )
        repo.connect(cfg)
        val sock = api.sockets.single()
        sock.emitOpen()
        sock.emitEvent(
            WsServerEvent.Snapshot(
                tabs = listOf(tab),
                activeTabId = tab.id,
                streamEpoch = "epoch_1",
                ts = 1000L,
            ),
        )
        val sub = api.subscribeReqs.last()
        sock.emitEvent(
            WsServerEvent.TabSync(
                tabId = tab.id,
                mode = TabSyncMode.UP_TO_DATE,
                syncId = sub.syncId,
                tab = tab,
                seq = 0L,
                streamEpoch = "epoch_1",
            ),
        )
        return repo to sock
    }

    @Test
    fun httpBeatsWsKeepsOptimisticBubbleWithoutFlickerUntilMessageCreatedArrives() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = ControlledApiClient()
        val (repo, sock) = bootstrapRepo(api, dispatcher)
        val gate = CompletableDeferred<Result<SendMessageResponse>>()
        api.pendingSendGates.addLast(gate)

        val sendJob = launch(dispatcher) { repo.sendMessage("t1", "Hello optimistic") }
        runCurrent()

        // Immediately visible as SENDING before HTTP resolves.
        val pending = repo.activePendingOutgoing.value.single()
        assertEquals(OutgoingDeliveryState.SENDING, pending.deliveryState)
        assertEquals(OutgoingTarget.MESSAGE, pending.target)
        assertEquals("Hello optimistic", pending.text)
        assertTrue(repo.activeMessages.value.isEmpty())

        val mutId = pending.clientMutationId
        assertEquals(mutId, api.sentCalls.single().clientMutationId)

        // Stable LazyColumn key before reconciliation.
        val tab = repo.snapshotState().tabs.single()
        val pipeline = ChatTabFeedPipeline(tab.id, backgroundScope, dispatcher)
        val preFeed =
            pipeline
                .update(
                    ChatFeedInput.fromTab(
                        tab = tab,
                        messages = repo.activeMessages.value,
                        pendingOutgoing = repo.activePendingOutgoing.value,
                    ),
                )
                .items
        assertEquals(1, preFeed.size)
        val preKey = preFeed.single().key
        assertEquals("mut:$mutId:user", preKey)

        // HTTP Immediate response beats WS message_created: stays CONFIRMED_AWAITING_SYNC (no
        // flicker).
        val serverUser =
            ChatMessage(
                id = "msg_u1",
                tabId = "t1",
                role = MessageRole.USER,
                text = "Hello optimistic",
                clientMutationId = mutId,
            )
        val serverAsst =
            ChatMessage(
                id = "msg_a1",
                tabId = "t1",
                role = MessageRole.ASSISTANT,
                text = "",
                status = MessageStatus.STREAMING,
            )
        gate.complete(
            Result.success(
                SendMessageResponse(userMessage = serverUser, assistantMessage = serverAsst),
            ),
        )
        sendJob.join()
        runCurrent()

        val awaiting = repo.activePendingOutgoing.value.single()
        assertEquals(OutgoingDeliveryState.CONFIRMED_AWAITING_SYNC, awaiting.deliveryState)
        assertEquals("msg_u1", awaiting.serverMessageId)

        // WS message_created arrives -> pending item removed and feed keeps identical key!
        sock.emitEvent(
            WsServerEvent.MessageCreated(
                tabId = "t1",
                seq = 1L,
                message = serverUser,
            ),
        )
        assertTrue(repo.activePendingOutgoing.value.isEmpty())
        assertEquals(listOf(serverUser), repo.activeMessages.value)

        val postFeed =
            pipeline
                .update(
                    ChatFeedInput.fromTab(
                        tab = tab,
                        messages = repo.activeMessages.value,
                        pendingOutgoing = repo.activePendingOutgoing.value,
                    ),
                )
                .items
        assertEquals(1, postFeed.size)
        val postUserItem = postFeed.single() as ChatFeedItem.UserMessage
        assertEquals(preKey, postUserItem.key)
        assertEquals("msg_u1", postUserItem.messageId)
    }

    @Test
    fun wsBeatsHttpReconcilesWithoutDuplicates() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = ControlledApiClient()
        val (repo, sock) = bootstrapRepo(api, dispatcher)
        val gate = CompletableDeferred<Result<SendMessageResponse>>()
        api.pendingSendGates.addLast(gate)

        val sendJob = launch(dispatcher) { repo.sendMessage("t1", "Fast WS") }
        runCurrent()
        val mutId = repo.activePendingOutgoing.value.single().clientMutationId

        val serverUser =
            ChatMessage(
                id = "msg_u2",
                tabId = "t1",
                role = MessageRole.USER,
                text = "Fast WS",
                clientMutationId = mutId,
            )
        val serverAsst =
            ChatMessage(
                id = "msg_a2",
                tabId = "t1",
                role = MessageRole.ASSISTANT,
                text = "",
                status = MessageStatus.STREAMING,
            )

        // WS arrives BEFORE HTTP returns.
        sock.emitEvent(
            WsServerEvent.MessageCreated(
                tabId = "t1",
                seq = 1L,
                message = serverUser,
            ),
        )
        assertTrue(repo.activePendingOutgoing.value.isEmpty())
        assertEquals(1, repo.activeMessages.value.size)

        // HTTP returns afterwards: stays clean with zero pending items and zero duplicates.
        gate.complete(
            Result.success(
                SendMessageResponse(userMessage = serverUser, assistantMessage = serverAsst),
            ),
        )
        sendJob.join()
        runCurrent()

        assertTrue(repo.activePendingOutgoing.value.isEmpty())
        assertEquals(1, repo.activeMessages.value.size)
    }

    @Test
    fun failedSendCanManualRetryWithSameClientMutationIdAndAutoHealsOnTabSync() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = ControlledApiClient()
        val (repo, sock) = bootstrapRepo(api, dispatcher)

        // 1. First send fails with transient IO error -> becomes retryable FAILED.
        val failGate = CompletableDeferred<Result<SendMessageResponse>>()
        api.pendingSendGates.addLast(failGate)
        val job1 = launch(dispatcher) { repo.sendMessage("t1", "Flaky send") }
        runCurrent()
        val mutId = repo.activePendingOutgoing.value.single().clientMutationId
        failGate.complete(Result.failure(IOException("timeout")))
        job1.join()
        runCurrent()

        val failed = repo.activePendingOutgoing.value.single()
        assertEquals(OutgoingDeliveryState.FAILED, failed.deliveryState)
        assertTrue(failed.isRetryable)
        assertEquals("timeout", failed.errorMessage)

        // 2. Manual retry reuses the EXACT SAME clientMutationId.
        val failGate2 = CompletableDeferred<Result<SendMessageResponse>>()
        api.pendingSendGates.addLast(failGate2)
        val job2 = launch(dispatcher) { repo.outgoingPrompts.retry("t1", mutId) }
        runCurrent()
        assertEquals(
            OutgoingDeliveryState.SENDING,
            repo.activePendingOutgoing.value.single().deliveryState,
        )
        assertEquals(2, api.sentCalls.size)
        assertEquals(mutId, api.sentCalls[1].clientMutationId)
        failGate2.complete(Result.failure(IOException("still offline")))
        job2.join()
        runCurrent()
        assertEquals(
            OutgoingDeliveryState.FAILED,
            repo.activePendingOutgoing.value.single().deliveryState,
        )

        // 3. Server actually received it earlier -> tab_sync arrives and auto-heals FAILED bubble!
        repo.refreshTabMessages("t1")
        val sub = api.subscribeReqs.last()
        val recoveredUser =
            ChatMessage(
                id = "msg_u_rec",
                tabId = "t1",
                role = MessageRole.USER,
                text = "Flaky send",
                clientMutationId = mutId,
            )
        sock.emitEvent(
            WsServerEvent.TabSync(
                tabId = "t1",
                mode = TabSyncMode.DELTA,
                syncId = sub.syncId,
                tab = repo.snapshotState().tabs.single().copy(seq = 1L, messageCount = 1),
                messages = listOf(recoveredUser),
                seq = 1L,
                streamEpoch = "epoch_1",
            ),
        )
        assertTrue(
            "FAILED pending message must auto-heal once tab_sync contains its clientMutationId",
            repo.activePendingOutgoing.value.isEmpty(),
        )
        assertEquals(listOf(recoveredUser), repo.activeMessages.value)
    }

    @Test
    fun terminal400FailureIsNonRetryableAndCanBeDismissed() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = ControlledApiClient()
        val (repo, _) = bootstrapRepo(api, dispatcher)

        val gate = CompletableDeferred<Result<SendMessageResponse>>()
        api.pendingSendGates.addLast(gate)
        val job = launch(dispatcher) { repo.sendMessage("t1", "Bad request") }
        runCurrent()
        val mutId = repo.activePendingOutgoing.value.single().clientMutationId
        gate.complete(Result.failure(HttpStatusException(400, "Invalid attachment")))
        job.join()
        runCurrent()

        val failed = repo.activePendingOutgoing.value.single()
        assertEquals(OutgoingDeliveryState.FAILED, failed.deliveryState)
        assertFalse(failed.isRetryable)
        assertEquals("Invalid attachment", failed.errorMessage)

        repo.outgoingPrompts.dismiss("t1", mutId)
        assertTrue(repo.activePendingOutgoing.value.isEmpty())
    }

    @Test
    fun idleWorkingRacesCrossReconcileBetweenMessageAndQueueTargets() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = ControlledApiClient()
        val workingTab =
            TabRecord(
                id = "t1",
                title = "Tab",
                agent = AgentKind.Claude,
                cwd = "/work",
                status = TabStatus.WORKING,
            )
        val (repo, sock) = bootstrapRepo(api, dispatcher, tab = workingTab)

        // Case A: Sent while tab was working (target = QUEUE), but daemon had just finished and
        // started an immediate turn -> message_created reconciles the QUEUE-targeted pending item!
        val gateA = CompletableDeferred<Result<SendMessageResponse>>()
        api.pendingSendGates.addLast(gateA)
        val jobA = launch(dispatcher) { repo.sendMessage("t1", "Race to message") }
        runCurrent()
        val pendingA = repo.activePendingOutgoing.value.single()
        assertEquals(OutgoingTarget.QUEUE, pendingA.target)

        val msgA =
            ChatMessage(
                id = "msg_race_a",
                tabId = "t1",
                role = MessageRole.USER,
                text = "Race to message",
                clientMutationId = pendingA.clientMutationId,
            )
        sock.emitEvent(
            WsServerEvent.MessageCreated(tabId = "t1", seq = 1L, message = msgA),
        )
        assertTrue(repo.activePendingOutgoing.value.isEmpty())
        gateA.complete(
            Result.success(
                SendMessageResponse(
                    userMessage = msgA,
                    assistantMessage =
                        ChatMessage(
                            id = "msg_race_a_asst",
                            tabId = "t1",
                            role = MessageRole.ASSISTANT,
                        ),
                ),
            ),
        )
        jobA.join()
        runCurrent()
        assertTrue(repo.activePendingOutgoing.value.isEmpty())

        // Case B: Tab now looks idle, sent with target = MESSAGE, but daemon queued it ->
        // tab_updated with matching QueuedMessage.clientMutationId reconciles it cleanly!
        sock.emitEvent(
            WsServerEvent.TabUpdated(
                tab = workingTab.copy(status = TabStatus.IDLE),
            ),
        )
        val gateB = CompletableDeferred<Result<SendMessageResponse>>()
        api.pendingSendGates.addLast(gateB)
        val jobB = launch(dispatcher) { repo.sendMessage("t1", "Race to queue") }
        runCurrent()
        val pendingB = repo.activePendingOutgoing.value.single()
        assertEquals(OutgoingTarget.MESSAGE, pendingB.target)

        val queuedItem =
            QueuedMessage(
                id = "q_race_b",
                text = "Race to queue",
                clientMutationId = pendingB.clientMutationId,
            )
        val updatedTab =
            workingTab.copy(status = TabStatus.WORKING, queuedMessages = listOf(queuedItem))
        sock.emitEvent(WsServerEvent.TabUpdated(tab = updatedTab))
        assertTrue(repo.activePendingOutgoing.value.isEmpty())

        gateB.complete(
            Result.success(
                SendMessageResponse(queued = true, queuedMessage = queuedItem, tab = updatedTab),
            ),
        )
        jobB.join()
        runCurrent()
        assertTrue(repo.activePendingOutgoing.value.isEmpty())
    }

    @Test
    fun interruptWithPromptTracksPendingOutgoingAndRetriesWithSameClientMutationId() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = ControlledApiClient()
        val workingTab =
            TabRecord(
                id = "t1",
                title = "Tab",
                agent = AgentKind.Claude,
                cwd = "/work",
                status = TabStatus.WORKING,
            )
        val (repo, _) = bootstrapRepo(api, dispatcher, tab = workingTab)

        val failGate = CompletableDeferred<Result<TabRecord?>>()
        api.pendingInterruptGates.addLast(failGate)
        val job1 =
            launch(dispatcher) { repo.interruptTab("t1", processQueue = true, text = "Urgent fix") }
        runCurrent()

        val pending = repo.activePendingOutgoing.value.single()
        assertEquals(OutgoingTarget.QUEUE, pending.target)
        assertTrue(pending.isInterruptWithPrompt)
        assertNotNull(pending.clientMutationId)
        val mutId = pending.clientMutationId

        failGate.complete(Result.failure(IOException("network dropped")))
        job1.join()
        runCurrent()
        assertEquals(
            OutgoingDeliveryState.FAILED,
            repo.activePendingOutgoing.value.single().deliveryState,
        )

        // Retry uses same clientMutationId and reconciles when tab carries the queued message.
        val okGate = CompletableDeferred<Result<TabRecord?>>()
        api.pendingInterruptGates.addLast(okGate)
        val job2 = launch(dispatcher) { repo.outgoingPrompts.retry("t1", mutId) }
        runCurrent()
        assertEquals(2, api.sentCalls.size)
        assertTrue(api.sentCalls[1].isInterrupt)
        assertEquals(mutId, api.sentCalls[1].clientMutationId)

        val updatedTab =
            workingTab.copy(
                queuedMessages =
                    listOf(
                        QueuedMessage(
                            id = "q_int_1",
                            text = "Urgent fix",
                            clientMutationId = mutId,
                        ),
                    ),
            )
        okGate.complete(Result.success(updatedTab))
        job2.join()
        runCurrent()
        assertTrue(repo.activePendingOutgoing.value.isEmpty())
    }

    @Test
    fun interruptWithPromptProcessQueueCombinedWithExistingQueuedClearsPendingImmediately() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val api = ControlledApiClient()
            val queuedFirst =
                QueuedMessage(
                    id = "q_1",
                    text = "First queued follow-up",
                    clientMutationId = "mut-q-1",
                )
            val workingTab =
                TabRecord(
                    id = "t1",
                    title = "Tab",
                    agent = AgentKind.Claude,
                    cwd = "/work",
                    status = TabStatus.WORKING,
                    queuedMessages = listOf(queuedFirst),
                )
            val (repo, sock) = bootstrapRepo(api, dispatcher, tab = workingTab)

            // Long-press send with draft triggers interrupt(processQueue = true, text = ...)
            val gate = CompletableDeferred<Result<TabRecord?>>()
            api.pendingInterruptGates.addLast(gate)
            val job =
                launch(dispatcher) {
                    repo.interruptTab(
                        tabId = "t1",
                        processQueue = true,
                        text = "Final urgent follow-up",
                    )
                }
            runCurrent()

            val pending = repo.activePendingOutgoing.value.single()
            assertEquals(OutgoingTarget.QUEUE, pending.target)
            val mut2 = pending.clientMutationId

            // Daemon drains & combines mut-q-1 + mut2 into a single user message (carrying
            // clientMutationId = mut-q-1 and mergedClientMutationIds = [mut2]) and empties the
            // queue.
            val drainedTab = workingTab.copy(queuedMessages = emptyList())
            sock.emitEvent(
                WsServerEvent.MessageCreated(
                    tabId = "t1",
                    seq = 1L,
                    message =
                        ChatMessage(
                            id = "m_combined",
                            tabId = "t1",
                            role = MessageRole.USER,
                            text = "First queued follow-up\n\nFinal urgent follow-up",
                            clientMutationId = "mut-q-1",
                            mergedClientMutationIds = listOf(mut2),
                        ),
                ),
            )
            // Reconciled immediately on message_created via mergedClientMutationIds!
            assertTrue(repo.activePendingOutgoing.value.isEmpty())

            // Even if HTTP finishes before WS (or without mergedClientMutationIds), HTTP 200 OK
            // clears the QUEUE-target pending item atomically with updated tab.
            gate.complete(Result.success(drainedTab))
            job.join()
            runCurrent()
            assertTrue(repo.activePendingOutgoing.value.isEmpty())
            assertTrue(repo.snapshotState().activeTab!!.queuedMessages.isEmpty())
        }

    @Test
    fun interruptWithPromptHttpSuccessClearsPendingEvenBeforeWsMessageCreated() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = ControlledApiClient()
        val queuedFirst =
            QueuedMessage(
                id = "q_1",
                text = "First queued follow-up",
                clientMutationId = "mut-q-1",
            )
        val workingTab =
            TabRecord(
                id = "t1",
                title = "Tab",
                agent = AgentKind.Claude,
                cwd = "/work",
                status = TabStatus.WORKING,
                queuedMessages = listOf(queuedFirst),
            )
        val (repo, _) = bootstrapRepo(api, dispatcher, tab = workingTab)

        val gate = CompletableDeferred<Result<TabRecord?>>()
        api.pendingInterruptGates.addLast(gate)
        val job =
            launch(dispatcher) {
                repo.interruptTab(
                    tabId = "t1",
                    processQueue = true,
                    text = "Final urgent follow-up",
                )
            }
        runCurrent()
        assertEquals(1, repo.activePendingOutgoing.value.size)

        // HTTP 200 returns drained tab before WS message_created arrives.
        gate.complete(Result.success(workingTab.copy(queuedMessages = emptyList())))
        job.join()
        runCurrent()

        assertTrue(repo.activePendingOutgoing.value.isEmpty())
        assertTrue(repo.snapshotState().activeTab!!.queuedMessages.isEmpty())
    }

    @Test
    fun failedQueuedSendAutoHealsWhenTabSyncDeliversCombinedMessageWithMergedMutationId() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val api = ControlledApiClient()
            val workingTab =
                TabRecord(
                    id = "t1",
                    title = "Tab",
                    agent = AgentKind.Claude,
                    cwd = "/work",
                    status = TabStatus.WORKING,
                    queuedMessages =
                        listOf(
                            QueuedMessage(
                                id = "q_1",
                                text = "First queued",
                                clientMutationId = "mut-q-1",
                            ),
                        ),
                )
            val (repo, sock) = bootstrapRepo(api, dispatcher, tab = workingTab)

            // Second queued send's HTTP response drops after server actually accepted and merged
            // it.
            val failGate = CompletableDeferred<Result<SendMessageResponse>>()
            api.pendingSendGates.addLast(failGate)
            val job = launch(dispatcher) { repo.sendMessage("t1", "Second queued") }
            runCurrent()
            val mut2 = repo.activePendingOutgoing.value.single().clientMutationId
            failGate.complete(Result.failure(IOException("timeout")))
            job.join()
            runCurrent()
            assertEquals(
                OutgoingDeliveryState.FAILED,
                repo.activePendingOutgoing.value.single().deliveryState,
            )

            // Reconnect tab_sync delivers combined message with mergedClientMutationIds = [mut2].
            sock.emitEvent(
                WsServerEvent.TabSync(
                    tabId = "t1",
                    mode = TabSyncMode.RESET,
                    tab = workingTab.copy(status = TabStatus.IDLE, queuedMessages = emptyList()),
                    messages =
                        listOf(
                            ChatMessage(
                                id = "m_combined",
                                tabId = "t1",
                                role = MessageRole.USER,
                                text = "First queued\n\nSecond queued",
                                clientMutationId = "mut-q-1",
                                mergedClientMutationIds = listOf(mut2),
                            ),
                        ),
                    seq = 1L,
                    streamEpoch = "ep-1",
                ),
            )
            assertTrue(repo.activePendingOutgoing.value.isEmpty())
        }
}
