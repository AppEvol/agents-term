package com.appevol.agentsterm.sync

import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.MessageReplyRef
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageSkillInput
import com.appevol.agentsterm.data.OutgoingDeliveryState
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.PinnedMessageSummary
import com.appevol.agentsterm.data.SendMessageResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabSyncMode
import com.appevol.agentsterm.data.UpdateMessageRequest
import com.appevol.agentsterm.data.WsClientMessage
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.decodeAgentsTermJson
import com.appevol.agentsterm.data.settings.ConnectionSettings
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MessagePinAndReplySyncTest {
    private val validConfig = ConnectionConfig(host = "100.64.0.10", port = 7501, token = "tok")

    private class MemorySettings(private var cfg: ConnectionConfig) : ConnectionSettings {
        override fun loadConnection(): ConnectionConfig = cfg

        override fun saveConnection(config: ConnectionConfig) {
            cfg = config
        }

        override fun saveConnectionChecked(config: ConnectionConfig): Boolean {
            cfg = config
            return true
        }

        override fun loadLastTabId(): String? = null

        override fun saveLastTabId(tabId: String?) = Unit

        override fun loadLastCwd(host: String): String? = null

        override fun saveLastCwd(host: String, cwd: String?) = Unit
    }

    private class NoOpSocket(private val onSend: (String) -> Unit) : WebSocket {
        override fun request(): Request =
            Request.Builder().url("http://100.64.0.10:7501/ws").build()

        override fun queueSize(): Long = 0L

        override fun send(text: String): Boolean {
            onSend(text)
            return true
        }

        override fun send(bytes: ByteString): Boolean = true

        override fun close(code: Int, reason: String?): Boolean = true

        override fun cancel() = Unit
    }

    private class FakePinAndReplyApi : AgentsTermApiClient() {
        var wsOnOpen: (() -> Unit)? = null
        var wsOnEvent: ((WsServerEvent) -> Unit)? = null
        val subscribeFrames = mutableListOf<WsClientMessage.TabSubscribe>()
        val updateCalls = mutableListOf<Triple<String, String, UpdateMessageRequest>>()
        val sendCalls = mutableListOf<Pair<String, String?>>()
        val editCalls = mutableListOf<Triple<String, String, String>>()
        var nextUpdateResult: ((String, String, UpdateMessageRequest) -> ChatMessage)? = null
        var failNextSend = false

        override suspend fun markRead(config: ConnectionConfig, tabId: String) = Unit

        override suspend fun updateMessage(
            config: ConnectionConfig,
            tabId: String,
            messageId: String,
            body: UpdateMessageRequest,
        ): ChatMessage {
            updateCalls += Triple(tabId, messageId, body)
            val handler = nextUpdateResult
            if (handler != null) return handler(tabId, messageId, body)
            return ChatMessage(
                id = messageId,
                tabId = tabId,
                pinned = body.pinned == true,
                pinnedAt = if (body.pinned == true) 5_000L else null,
            )
        }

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
            sendCalls += text to replyToMessageId
            if (failNextSend) {
                failNextSend = false
                throw IOException("transient offline")
            }
            return SendMessageResponse(
                userMessage =
                    ChatMessage(
                        id = "msg_sent_1",
                        tabId = tabId,
                        role = MessageRole.USER,
                        text = text,
                        clientMutationId = clientMutationId,
                        replyTo = replyToMessageId?.let { MessageReplyRef(messageId = it) },
                    ),
            )
        }

        override suspend fun editMessage(
            config: ConnectionConfig,
            tabId: String,
            messageId: String,
            text: String,
            overridePermissionMode: PermissionMode?,
            attachmentIds: List<String>,
            skills: List<MessageSkillInput>,
            clientMutationId: String?,
            replyToMessageId: String?,
        ): SendMessageResponse {
            editCalls += Triple(tabId, messageId, text)
            return SendMessageResponse(
                userMessage =
                    ChatMessage(
                        id = "msg_edited_1",
                        tabId = tabId,
                        role = MessageRole.USER,
                        text = text,
                        clientMutationId = clientMutationId,
                        replyTo = replyToMessageId?.let { MessageReplyRef(messageId = it) },
                    ),
            )
        }

        override fun openWebSocket(
            config: ConnectionConfig,
            onOpen: () -> Unit,
            onEvent: (WsServerEvent) -> Unit,
            onClosed: (reason: String?, httpStatusCode: Int?) -> Unit,
        ): WebSocket {
            wsOnOpen = onOpen
            wsOnEvent = onEvent
            return NoOpSocket { raw ->
                val parsed = runCatching { decodeAgentsTermJson<WsClientMessage>(raw) }.getOrNull()
                if (parsed is WsClientMessage.TabSubscribe) subscribeFrames += parsed
            }
        }
    }

    @Test
    fun setMessagePinnedUpdatesStateHandlesWsIdempotentlyAndSurfacesErrors() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = FakePinAndReplyApi()
        val repo =
            AgentsTermRepository(
                api = api,
                settings = MemorySettings(validConfig),
                ioDispatcher = dispatcher,
            )
        try {
            val tab =
                TabRecord(id = "t1", title = "Claude", agent = AgentKind.Claude, cwd = "/repo")
            val m1 = ChatMessage(id = "m1", tabId = "t1", text = "Key decision", createdAt = 100L)
            repo.connect(validConfig)
            api.wsOnOpen?.invoke()
            api.wsOnEvent?.invoke(
                WsServerEvent.Snapshot(
                    tabs = listOf(tab),
                    activeTabId = "t1",
                    streamEpoch = "ep1",
                ),
            )
            val syncId = api.subscribeFrames.last().syncId
            api.wsOnEvent?.invoke(
                WsServerEvent.TabSync(
                    tabId = "t1",
                    mode = TabSyncMode.RESET,
                    syncId = syncId,
                    tab = tab.copy(seq = 1L),
                    messages = listOf(m1),
                    pinnedMessages = emptyList(),
                    seq = 1L,
                    streamEpoch = "ep1",
                    totalCount = 1,
                ),
            )
            assertTrue(repo.activePinnedMessages.value.isEmpty())

            // Pin via HTTP PATCH -> immediately updates activeMessages & activePinnedMessages.
            api.nextUpdateResult = { _, _, body ->
                m1.copy(pinned = body.pinned == true, pinnedAt = 2_000L)
            }
            val pinResult = repo.setMessagePinned("t1", "m1", pinned = true)
            assertTrue(pinResult.isSuccess)
            assertEquals(1, api.updateCalls.size)
            assertEquals(true, api.updateCalls.single().third.pinned)
            assertTrue(repo.activeMessages.value.single().pinned)
            assertEquals(listOf("m1"), repo.activePinnedMessages.value.map { it.id })

            // Subsequent contiguous WS MessageUpdated (seq=2) applies cleanly without resubscribe.
            val subscribesBeforeWs = api.subscribeFrames.size
            api.wsOnEvent?.invoke(
                WsServerEvent.MessageUpdated(
                    tabId = "t1",
                    seq = 2L,
                    message = m1.copy(pinned = true, pinnedAt = 2_000L),
                ),
            )
            assertEquals(subscribesBeforeWs, api.subscribeFrames.size)
            assertEquals(listOf("m1"), repo.activePinnedMessages.value.map { it.id })

            // HTTP failure surfaces banner without corrupting existing pin state.
            api.nextUpdateResult = { _, _, _ -> throw IOException("network down") }
            val failResult = repo.setMessagePinned("t1", "m1", pinned = false)
            assertTrue(failResult.isFailure)
            assertEquals("network down", repo.chromeState.value.bannerMessage)
            assertTrue(repo.activeMessages.value.single().pinned)
        } finally {
            repo.close()
        }
    }

    @Test
    fun tabSyncForwardsPinnedMessagesFromUnloadedOlderPages() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = FakePinAndReplyApi()
        val repo =
            AgentsTermRepository(
                api = api,
                settings = MemorySettings(validConfig),
                ioDispatcher = dispatcher,
            )
        try {
            val tab =
                TabRecord(id = "t1", title = "Claude", agent = AgentKind.Claude, cwd = "/repo")
            val latestMsg =
                ChatMessage(id = "m20", tabId = "t1", text = "Newest", createdAt = 2_000L)
            val olderPinnedSummary =
                PinnedMessageSummary(
                    id = "m1",
                    role = MessageRole.ASSISTANT,
                    preview = "Pinned answer on page 1",
                    createdAt = 100L,
                    pinnedAt = 1_500L,
                )
            repo.connect(validConfig)
            api.wsOnOpen?.invoke()
            api.wsOnEvent?.invoke(
                WsServerEvent.Snapshot(
                    tabs = listOf(tab),
                    activeTabId = "t1",
                    streamEpoch = "ep1",
                ),
            )
            val syncId = api.subscribeFrames.last().syncId
            api.wsOnEvent?.invoke(
                WsServerEvent.TabSync(
                    tabId = "t1",
                    mode = TabSyncMode.RESET,
                    syncId = syncId,
                    tab = tab.copy(seq = 20L),
                    messages = listOf(latestMsg),
                    pinnedMessages = listOf(olderPinnedSummary),
                    hasMore = true,
                    totalCount = 20,
                    seq = 20L,
                    streamEpoch = "ep1",
                ),
            )

            assertEquals(listOf("m20"), repo.activeMessages.value.map { it.id })
            assertEquals(listOf(olderPinnedSummary), repo.activePinnedMessages.value)
        } finally {
            repo.close()
        }
    }

    @Test
    fun replyToPropagatesThroughOptimisticPendingAndPreservesAcrossRetry() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = FakePinAndReplyApi()
        val repo =
            AgentsTermRepository(
                api = api,
                settings = MemorySettings(validConfig),
                ioDispatcher = dispatcher,
            )
        try {
            val tab =
                TabRecord(id = "t1", title = "Claude", agent = AgentKind.Claude, cwd = "/repo")
            val replyRef =
                MessageReplyRef(
                    messageId = "msg_orig",
                    role = MessageRole.ASSISTANT,
                    preview = "Original answer",
                )
            repo.connect(validConfig)
            api.wsOnOpen?.invoke()
            api.wsOnEvent?.invoke(
                WsServerEvent.Snapshot(tabs = listOf(tab), activeTabId = "t1", streamEpoch = "ep1"),
            )

            // First attempt fails transiently; optimistic pending item must keep replyTo.
            api.failNextSend = true
            val failed = repo.sendMessage(tabId = "t1", text = "Follow up", replyTo = replyRef)
            advanceUntilIdle()
            assertTrue(failed.isFailure)
            val pending = repo.activePendingOutgoing.value.single()
            assertEquals(OutgoingDeliveryState.FAILED, pending.deliveryState)
            assertEquals(replyRef, pending.replyTo)
            assertEquals(replyRef, pending.toOptimisticChatMessage().replyTo)
            assertEquals(listOf("Follow up" to "msg_orig"), api.sendCalls)

            // Retrying the failed prompt must still send replyToMessageId="msg_orig".
            repo.outgoingPrompts.retry("t1", pending.clientMutationId)
            advanceUntilIdle()
            assertEquals(
                listOf("Follow up" to "msg_orig", "Follow up" to "msg_orig"),
                api.sendCalls,
            )
            val confirmed = repo.activePendingOutgoing.value.firstOrNull()
            assertNotNull(confirmed)
            assertEquals(OutgoingDeliveryState.CONFIRMED_AWAITING_SYNC, confirmed?.deliveryState)
            assertNull(confirmed?.errorMessage)
            assertFalse(confirmed?.replyTo == null)
        } finally {
            repo.close()
        }
    }

    @Test
    fun messagesTruncatedClearsBufferedDeltasTruncatesTailAndContinuesLiveTail() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = FakePinAndReplyApi()
        val repo =
            AgentsTermRepository(
                api = api,
                settings = MemorySettings(validConfig),
                ioDispatcher = dispatcher,
            )
        try {
            val tab =
                TabRecord(id = "t1", title = "Claude", agent = AgentKind.Claude, cwd = "/repo")
            val u1 = ChatMessage(id = "u1", tabId = "t1", role = MessageRole.USER, text = "1+1")
            val a1 =
                ChatMessage(
                    id = "a1",
                    tabId = "t1",
                    role = MessageRole.ASSISTANT,
                    text = "2",
                    pinned = true,
                    pinnedAt = 100L,
                )
            val u2 = ChatMessage(id = "u2", tabId = "t1", role = MessageRole.USER, text = "2+2")
            val a2 =
                ChatMessage(
                    id = "a2",
                    tabId = "t1",
                    role = MessageRole.ASSISTANT,
                    text = "4",
                    pinned = true,
                    pinnedAt = 200L,
                )
            val pinnedA1 =
                PinnedMessageSummary(
                    id = "a1",
                    role = MessageRole.ASSISTANT,
                    preview = "2",
                    pinnedAt = 100L,
                )
            val pinnedA2 =
                PinnedMessageSummary(
                    id = "a2",
                    role = MessageRole.ASSISTANT,
                    preview = "4",
                    pinnedAt = 200L,
                )

            repo.connect(validConfig)
            api.wsOnOpen?.invoke()
            api.wsOnEvent?.invoke(
                WsServerEvent.Snapshot(tabs = listOf(tab), activeTabId = "t1", streamEpoch = "ep1"),
            )
            val syncId = api.subscribeFrames.last().syncId
            api.wsOnEvent?.invoke(
                WsServerEvent.TabSync(
                    tabId = "t1",
                    mode = TabSyncMode.RESET,
                    syncId = syncId,
                    tab = tab.copy(seq = 4L),
                    messages = listOf(u1, a1, u2, a2),
                    pinnedMessages = listOf(pinnedA2, pinnedA1),
                    seq = 4L,
                    streamEpoch = "ep1",
                    totalCount = 4,
                ),
            )
            val subscribesBefore = api.subscribeFrames.size

            // Simulate an in-flight delta on a2 right before MessagesTruncated arrives.
            api.wsOnEvent?.invoke(
                WsServerEvent.MessageDelta(
                    tabId = "t1",
                    seq = 5L,
                    messageId = "a2",
                    textDelta = " trailing",
                ),
            )

            // Issue edit API call and deliver contiguous MessagesTruncated + new MessageCreated.
            val editRes = repo.editMessage(tabId = "t1", messageId = "u2", text = "2+3")
            assertTrue(editRes.isSuccess)
            assertEquals(listOf(Triple("t1", "u2", "2+3")), api.editCalls)

            api.wsOnEvent?.invoke(
                WsServerEvent.MessagesTruncated(
                    tabId = "t1",
                    seq = 6L,
                    fromMessageId = "u2",
                    remainingCount = 2,
                    pinnedMessages = listOf(pinnedA1),
                ),
            )
            val u2Edited =
                ChatMessage(id = "u2_new", tabId = "t1", role = MessageRole.USER, text = "2+3")
            api.wsOnEvent?.invoke(
                WsServerEvent.MessageCreated(
                    tabId = "t1",
                    seq = 7L,
                    message = u2Edited,
                ),
            )

            assertEquals(subscribesBefore, api.subscribeFrames.size)
            assertEquals(listOf("u1", "a1", "u2_new"), repo.activeMessages.value.map { it.id })
            assertEquals(listOf(pinnedA1), repo.activePinnedMessages.value)
        } finally {
            repo.close()
        }
    }
}
