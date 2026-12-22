package com.appevol.agentsterm.chaos

import android.graphics.Bitmap
import android.net.Uri
import com.appevol.agentsterm.attachments.AttachmentController
import com.appevol.agentsterm.attachments.PendingAttachmentState
import com.appevol.agentsterm.attachments.PreparedImage
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.AttachmentLimits
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.debug.DebugRecorder
import com.appevol.agentsterm.data.settings.ConnectionSettings
import com.appevol.agentsterm.sync.AgentsTermApiClient
import com.appevol.agentsterm.sync.AgentsTermRepository
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatAndRestNetworkChaosTest {
    private class InMemorySettings(private var cfg: ConnectionConfig) : ConnectionSettings {
        private var lastTabId: String? = null
        private val cwds = mutableMapOf<String, String>()

        override fun loadConnection(): ConnectionConfig = cfg

        override fun saveConnection(config: ConnectionConfig) {
            cfg = config
        }

        override fun loadLastTabId(): String? = lastTabId

        override fun saveLastTabId(tabId: String?) {
            lastTabId = tabId
        }

        override fun loadLastCwd(host: String): String? = cwds[host]

        override fun saveLastCwd(host: String, cwd: String?) {
            if (cwd == null) cwds.remove(host) else cwds[host] = cwd
        }
    }

    private lateinit var daemon: ChaosMockDaemon
    private lateinit var server: MockWebServer
    private lateinit var proxy: TcpChaosProxy
    private lateinit var api: AgentsTermApiClient
    private lateinit var config: ConnectionConfig

    @Before
    fun setUp() {
        daemon = ChaosMockDaemon()
        server = MockWebServer().apply { dispatcher = daemon }
        server.start()
        proxy = TcpChaosProxy(server.hostName, server.port)
        api =
            AgentsTermApiClient(
                debugRecorder = DebugRecorder(),
                attachmentReadTimeoutMs = 500L,
                connectTimeoutMs = 1_000L,
                readTimeoutMs = 2_000L,
                writeTimeoutMs = 400L,
                pingIntervalMs = 250L,
            )
        config = ConnectionConfig(host = proxy.host, port = proxy.port, token = "tok_chaos")
    }

    @After
    fun tearDown() {
        api.httpClient.dispatcher.executorService.shutdown()
        api.httpClient.connectionPool.evictAll()
        api.wsClient.connectionPool.evictAll()
        proxy.close()
        server.shutdown()
    }

    private fun waitUntil(timeoutMs: Long = 6_000L, what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20L)
        }
        assertTrue("Timed out after ${timeoutMs}ms waiting for: $what", condition())
    }

    @Test
    fun chatWsSilentBlackholeTriggersPingTimeoutBackoffAndDeltaCatchUp() {
        val tab = TabRecord(id = "tab_1", title = "Chaos", agent = AgentKind.Claude, cwd = "/tmp")
        val msg1 =
            ChatMessage(
                id = "msg_1",
                tabId = "tab_1",
                role = MessageRole.USER,
                text = "Initial prompt",
                status = MessageStatus.COMPLETE,
            )
        daemon.seedTab(tab, listOf(msg1))

        val repo =
            AgentsTermRepository(
                api = api,
                settings = InMemorySettings(config),
                reconnectBaseDelayMs = 40L,
                reconnectMaxDelayMs = 320L,
                deltaFlushIntervalMs = 5L,
                ioDispatcher = Dispatchers.IO,
            )

        try {
            repo.connect(config)
            waitUntil(what = "initial WS connect and tab sync") {
                repo.chromeState.value.connectionState == ConnectionState.CONNECTED &&
                    repo.activeMessages.value.map { it.id } == listOf("msg_1")
            }

            // Inject a silent half-open blackhole (no FIN/RST). OkHttp pingInterval (250ms) must
            // detect it.
            proxy.setBlackhole(true)
            waitUntil(what = "OkHttp ping timeout to drop CONNECTED state") {
                repo.chromeState.value.connectionState != ConnectionState.CONNECTED
            }

            // Switch to fast RST on new connects briefly to verify multiple backoff reconnect
            // attempts
            // without spinning tightly.
            val acceptedBeforeBackoff = proxy.stats().accepted
            proxy.setProfile(
                ChaosProfile(
                    serverToClient = DirectionFault(resetAfterBytes = 0L),
                ),
            )
            waitUntil(what = "exponential backoff reconnect attempts") {
                proxy.stats().accepted >= acceptedBeforeBackoff + 3
            }

            // Append messages on the daemon while disconnected.
            val msg2 =
                ChatMessage(
                    id = "msg_2",
                    tabId = "tab_1",
                    role = MessageRole.ASSISTANT,
                    text = "Offline reply",
                    status = MessageStatus.COMPLETE,
                )
            val msg3 =
                ChatMessage(
                    id = "msg_3",
                    tabId = "tab_1",
                    role = MessageRole.USER,
                    text = "Follow up",
                    status = MessageStatus.COMPLETE,
                )
            daemon.pushMessage("tab_1", msg2, broadcastLive = false)
            daemon.pushMessage("tab_1", msg3, broadcastLive = false)

            // Lift faults and verify automatic reconnect + afterSeq delta catch-up.
            proxy.clearFaults()
            waitUntil(what = "reconnect and catch up missing messages") {
                repo.chromeState.value.connectionState == ConnectionState.CONNECTED &&
                    repo.activeMessages.value.map { it.id } == listOf("msg_1", "msg_2", "msg_3")
            }

            val resubscribe = daemon.subscribeRequests.lastOrNull { it.afterSeq == 1L }
            assertNotNull("Expected incremental TabSubscribe(afterSeq=1) on reconnect", resubscribe)
            assertEquals(daemon.streamEpoch, resubscribe?.streamEpoch)
        } finally {
            repo.close()
        }
    }

    @Test
    fun chatWsMidFrameResetAndFragmentedJitterRecoverCleanly() {
        val tab = TabRecord(id = "tab_frag", title = "Frag", agent = AgentKind.Claude, cwd = "/tmp")
        daemon.seedTab(tab)

        proxy.setProfile(
            ChaosProfile(
                clientToServer =
                    DirectionFault(maxChunkBytes = 11, minJitterMs = 0L, maxJitterMs = 2L),
                serverToClient =
                    DirectionFault(maxChunkBytes = 11, minJitterMs = 0L, maxJitterMs = 2L),
                seed = 0x1234_ABCDL,
            ),
        )

        val repo =
            AgentsTermRepository(
                api = api,
                settings = InMemorySettings(config),
                reconnectBaseDelayMs = 40L,
                reconnectMaxDelayMs = 200L,
                deltaFlushIntervalMs = 5L,
                ioDispatcher = Dispatchers.IO,
            )

        try {
            repo.connect(config)
            waitUntil(what = "initial fragmented WS sync") {
                repo.chromeState.value.connectionState == ConnectionState.CONNECTED &&
                    daemon.subscribeRequests.isNotEmpty()
            }

            daemon.pushMessage(
                "tab_frag",
                ChatMessage(
                    id = "msg_stream",
                    tabId = "tab_frag",
                    role = MessageRole.ASSISTANT,
                    text = "",
                    status = MessageStatus.STREAMING,
                ),
            )
            daemon.pushDelta("tab_frag", "msg_stream", "Part one ")
            waitUntil(what = "first streaming delta received") {
                repo.activeMessages.value.firstOrNull()?.text?.contains("Part one") == true
            }

            // Inject mid-stream TCP RST while daemon finishes the message.
            proxy.resetAllActive()
            daemon.pushDelta("tab_frag", "msg_stream", "Part two.", broadcastLive = false)
            daemon.pushMessageUpdated(
                "tab_frag",
                ChatMessage(
                    id = "msg_stream",
                    tabId = "tab_frag",
                    role = MessageRole.ASSISTANT,
                    text = "Part one Part two.",
                    status = MessageStatus.COMPLETE,
                ),
                broadcastLive = false,
            )

            waitUntil(what = "repository reconnects and converges to final message") {
                val msg = repo.activeMessages.value.singleOrNull()
                repo.chromeState.value.connectionState == ConnectionState.CONNECTED &&
                    msg?.status == MessageStatus.COMPLETE &&
                    msg.text == "Part one Part two."
            }
        } finally {
            repo.close()
        }
    }

    @Test
    fun idempotentSendEditAndInterruptDeduplicateOnPreResponseRst() = runBlocking {
        val tab =
            TabRecord(
                id = "tab_mut",
                title = "Mut",
                agent = AgentKind.Claude,
                cwd = "/tmp",
                status = TabStatus.WORKING,
            )
        daemon.seedTab(tab)

        fun armPreResponseRst() {
            proxy.setProfile(
                ChaosProfile(
                    serverToClient =
                        DirectionFault(
                            resetAfterBytes = 0L,
                            resetClientOnly = true,
                            oneShotReset = true,
                        ),
                ),
            )
        }

        // 1. Send message: RST right before response reaches OkHttp -> automatic retry
        // deduplicates.
        armPreResponseRst()
        val sendResp =
            api.sendMessage(
                config = config,
                tabId = "tab_mut",
                text = "Hello chaos",
                clientMutationId = "mut_android_send_1",
            )
        val sentMsg = sendResp.userMessage
        assertNotNull(sentMsg)
        assertEquals(2, daemon.sendHttpAttempts.get())
        assertEquals(1, daemon.messagesFor("tab_mut").size)

        // 2. Edit message: RST right before response -> automatic retry deduplicates.
        armPreResponseRst()
        val editResp =
            api.editMessage(
                config = config,
                tabId = "tab_mut",
                messageId = sentMsg!!.id,
                text = "Edited chaos",
                clientMutationId = "mut_android_edit_1",
            )
        assertEquals("Edited chaos", editResp.userMessage?.text)
        assertEquals(2, daemon.editHttpAttempts.get())
        assertEquals(1, daemon.messagesFor("tab_mut").size)

        // 3. Interrupt with prompt: RST right before response -> automatic retry deduplicates.
        armPreResponseRst()
        val interruptTab =
            api.interruptTab(
                config = config,
                tabId = "tab_mut",
                processQueue = false,
                text = "Interrupt prompt",
                clientMutationId = "mut_android_int_1",
            )
        assertEquals(2, daemon.interruptHttpAttempts.get())
        assertEquals(1, interruptTab?.queuedMessages?.size)
        assertEquals("Interrupt prompt", interruptTab?.queuedMessages?.single()?.text)
        assertEquals(3, daemon.committedCount())
    }

    @Test
    fun attachmentAndArtifactDownloadsRetryOnMidBodyRst() = runBlocking {
        val payload = ByteArray(16_384) { i -> (i * 31).toByte() }
        val uploaded =
            api.uploadAttachment(
                config = config,
                tabId = "tab_dl",
                bytes = payload,
                mimeType = "application/octet-stream",
                fileName = "blob.bin",
            )

        val html = "<html><body>" + "A".repeat(16_384) + "</body></html>"
        daemon.seedArtifact(
            tabId = "tab_dl",
            artifact =
                HtmlArtifact(
                    id = "art_1",
                    tabId = "tab_dl",
                    title = "Report",
                    mimeType = "text/html",
                    bytes = html.length.toLong(),
                ),
            htmlContent = html,
        )

        // Inject one-shot mid-body RST after 4,096 bytes for attachment download.
        proxy.setProfile(
            ChaosProfile(
                serverToClient = DirectionFault(resetAfterBytes = 4_096L, oneShotReset = true),
            ),
        )
        val downloadedBytes = api.downloadAttachment(config, "tab_dl", uploaded.id)
        assertArrayEquals(payload, downloadedBytes)
        assertTrue(proxy.stats().resetsInjected >= 1L)

        // Inject one-shot mid-body RST after 4,096 bytes for HTML artifact download.
        val resetsBeforeArtifact = proxy.stats().resetsInjected
        proxy.setProfile(
            ChaosProfile(
                serverToClient = DirectionFault(resetAfterBytes = 4_096L, oneShotReset = true),
            ),
        )
        val downloadedHtml = api.downloadArtifactContent(config, "tab_dl", "art_1")
        assertEquals(html, downloadedHtml)
        assertTrue(proxy.stats().resetsInjected >= resetsBeforeArtifact + 1L)
    }

    @Test
    fun throttledAttachmentUploadSucceedsAndBlackholeOrRstFailsCleanlyInController() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val errors = mutableListOf<String>()
        val payloadsByName =
            mapOf(
                "slow.png" to ByteArray(2_400) { 0x2A },
                "blackhole.png" to ByteArray(2_048) { 0x4B },
                "reset.png" to ByteArray(8_192) { 0x6C },
                "recovery.png" to ByteArray(1_024) { 0x7D },
            )
        val controller =
            AttachmentController(
                scope = scope,
                open = { uri, _ ->
                    val name = uri.lastPathSegment.orEmpty()
                    val bytes = payloadsByName.getValue(name)
                    val loader: () -> PreparedImage = {
                        PreparedImage(
                            bytes = bytes,
                            mimeType = "image/png",
                            thumbnail = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888),
                        )
                    }
                    loader
                },
                upload = { tabId, bytes, mimeType, fileName ->
                    runCatching {
                        api.uploadAttachment(
                            config = config,
                            tabId = tabId,
                            bytes = bytes,
                            mimeType = mimeType,
                            fileName = fileName,
                        )
                    }
                        .onFailure { err ->
                            if (err !is IOException && err is RuntimeException) throw err
                        }
                },
                onError = { synchronized(errors) { errors.add(it) } },
                workDispatcher = Dispatchers.IO,
            )

        val limits = AttachmentLimits(maxBytes = 1024L * 1024L, maxPerMessage = 8)
        try {
            // 1. 2 KB/s throttled upload succeeds intact.
            proxy.setProfile(
                ChaosProfile(clientToServer = DirectionFault(bytesPerSec = 2_048L)),
            )
            val slowStartMs = System.currentTimeMillis()
            controller.attach("tab_up", listOf(Uri.parse("content://chaos/slow.png")), limits)
            waitUntil(timeoutMs = 8_000L, what = "2 KB/s throttled upload to finish") {
                controller.pendingByTab.value["tab_up"]?.singleOrNull()?.state ==
                    PendingAttachmentState.Ready
            }
            val elapsedMs = System.currentTimeMillis() - slowStartMs
            assertTrue("Expected throttled upload >= 700ms, was ${elapsedMs}ms", elapsedMs >= 700L)
            val readyAtt = controller.pendingByTab.value["tab_up"]!!.single().uploaded!!
            assertArrayEquals(
                payloadsByName["slow.png"],
                daemon.storedAttachmentBytes("tab_up", readyAtt.id),
            )
            controller.clear("tab_up")

            // 2. Silent blackhole during upload hits readTimeout cleanly -> Failed state.
            proxy.setBlackhole(true)
            controller.attach("tab_up", listOf(Uri.parse("content://chaos/blackhole.png")), limits)
            waitUntil(what = "blackholed upload to fail cleanly") {
                controller.pendingByTab.value["tab_up"]?.singleOrNull()?.state ==
                    PendingAttachmentState.Failed
            }
            controller.clear("tab_up")

            // 3. Mid-upload TCP RST after 1,024 bytes -> Failed state, followed by clean recovery.
            proxy.setProfile(
                ChaosProfile(
                    clientToServer = DirectionFault(resetAfterBytes = 1_024L, oneShotReset = true),
                ),
            )
            controller.attach("tab_up", listOf(Uri.parse("content://chaos/reset.png")), limits)
            waitUntil(what = "mid-upload RST to fail cleanly") {
                controller.pendingByTab.value["tab_up"]?.singleOrNull()?.state ==
                    PendingAttachmentState.Failed
            }
            controller.clear("tab_up")

            controller.attach("tab_up", listOf(Uri.parse("content://chaos/recovery.png")), limits)
            waitUntil(what = "post-RST recovery upload to succeed") {
                controller.pendingByTab.value["tab_up"]?.singleOrNull()?.state ==
                    PendingAttachmentState.Ready
            }
            val recAtt = controller.pendingByTab.value["tab_up"]!!.single().uploaded!!
            assertArrayEquals(
                payloadsByName["recovery.png"],
                daemon.storedAttachmentBytes("tab_up", recAtt.id),
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun slowLinkLargeTabSyncAt2KbPerSecCompletesWithZeroFalseWatchdogTeardowns() {
        val tab = TabRecord(id = "tab_slow", title = "Slow", agent = AgentKind.Claude, cwd = "/tmp")
        val largeMessages =
            (1..6).map { i ->
                ChatMessage(
                    id = "msg_slow_$i",
                    tabId = "tab_slow",
                    role = MessageRole.ASSISTANT,
                    text = "Chunk $i " + "X".repeat(650),
                    status = MessageStatus.COMPLETE,
                )
            }
        daemon.seedTab(tab, largeMessages)

        val recorder = DebugRecorder()
        val slowApi =
            AgentsTermApiClient(
                debugRecorder = recorder,
                connectTimeoutMs = 2_000L,
                readTimeoutMs = 10_000L,
                writeTimeoutMs = 2_000L,
                pingIntervalMs = 30_000L,
            )
        val repo =
            AgentsTermRepository(
                api = slowApi,
                settings = InMemorySettings(config),
                debugRecorder = recorder,
                reconnectBaseDelayMs = 40L,
                reconnectMaxDelayMs = 200L,
                deltaFlushIntervalMs = 5L,
                ioDispatcher = Dispatchers.IO,
                syncWatchdogTimeoutMs = 700L,
            )
        try {
            proxy.setProfile(
                ChaosProfile(serverToClient = DirectionFault(bytesPerSec = 2_048L)),
            )
            val startMs = System.currentTimeMillis()
            repo.connect(config)
            waitUntil(timeoutMs = 12_000L, what = "2 KB/s large tab_sync to complete") {
                repo.chromeState.value.connectionState == ConnectionState.CONNECTED &&
                    repo.activeMessages.value.size == largeMessages.size
            }
            val elapsedMs = System.currentTimeMillis() - startMs
            assertTrue(
                "Expected slow transfer > 700ms watchdog window, got ${elapsedMs}ms",
                elapsedMs > 900L,
            )
            assertEquals(
                "Expected zero false watchdog teardowns",
                0,
                recorder.snapshot().count { it.event == "tab_sync_watchdog_timeout" },
            )
            assertEquals(
                "Expected single WS connection without retry loops",
                1L,
                proxy.stats().accepted,
            )
        } finally {
            repo.close()
            slowApi.httpClient.dispatcher.executorService.shutdown()
            slowApi.httpClient.connectionPool.evictAll()
            slowApi.wsClient.connectionPool.evictAll()
        }
    }

    @Test
    fun foregroundResumeOnSilentlyBlackholedWsRecoversViaSyncWatchdog() {
        val tab = TabRecord(id = "tab_wd", title = "Watchdog", agent = AgentKind.Claude, cwd = "/t")
        val msg1 =
            ChatMessage(
                id = "msg_1",
                tabId = "tab_wd",
                role = MessageRole.USER,
                text = "Before background",
                status = MessageStatus.COMPLETE,
            )
        daemon.seedTab(tab, listOf(msg1))

        val recorder = DebugRecorder()
        val longPingApi =
            AgentsTermApiClient(
                debugRecorder = recorder,
                connectTimeoutMs = 1_000L,
                readTimeoutMs = 2_000L,
                writeTimeoutMs = 400L,
                pingIntervalMs = 30_000L,
            )
        val repo =
            AgentsTermRepository(
                api = longPingApi,
                settings = InMemorySettings(config),
                debugRecorder = recorder,
                reconnectBaseDelayMs = 40L,
                reconnectMaxDelayMs = 200L,
                deltaFlushIntervalMs = 5L,
                ioDispatcher = Dispatchers.IO,
                syncWatchdogTimeoutMs = 350L,
            )
        try {
            repo.connect(config)
            waitUntil(what = "initial WS connect and sync") {
                repo.chromeState.value.connectionState == ConnectionState.CONNECTED &&
                    repo.activeMessages.value.map { it.id } == listOf("msg_1")
            }

            // Simulate backgrounding + silent half-open blackhole + new daemon message.
            repo.onBackground()
            proxy.setBlackhole(true)
            daemon.pushMessage(
                "tab_wd",
                ChatMessage(
                    id = "msg_2",
                    tabId = "tab_wd",
                    role = MessageRole.ASSISTANT,
                    text = "Arrived during blackhole",
                    status = MessageStatus.COMPLETE,
                ),
                broadcastLive = false,
            )

            // Resume foreground -> tab_subscribe hits blackhole -> watchdog fires in ~350ms
            // instead of waiting 30s for pingInterval.
            val acceptedBefore = proxy.stats().accepted
            val resumeStartMs = System.currentTimeMillis()
            repo.ensureConnectedOnForeground()
            waitUntil(timeoutMs = 3_000L, what = "watchdog timeout to trigger reconnect") {
                recorder.snapshot().any { it.event == "tab_sync_watchdog_timeout" } &&
                    proxy.stats().accepted > acceptedBefore
            }
            val detectMs = System.currentTimeMillis() - resumeStartMs
            assertTrue(
                "Expected fast watchdog recovery < 2500ms, got ${detectMs}ms",
                detectMs < 2_500L,
            )

            proxy.clearFaults()
            waitUntil(what = "recover and sync msg_2") {
                repo.chromeState.value.connectionState == ConnectionState.CONNECTED &&
                    repo.activeMessages.value.map { it.id } == listOf("msg_1", "msg_2")
            }
        } finally {
            repo.close()
            longPingApi.httpClient.dispatcher.executorService.shutdown()
            longPingApi.httpClient.connectionPool.evictAll()
            longPingApi.wsClient.connectionPool.evictAll()
        }
    }

    @Test
    fun idleRestSocketTransmitsZeroBytesWhileWsStaysLive() = runBlocking {
        val restProxy = TcpChaosProxy(server.hostName, server.port)
        val wsProxy = TcpChaosProxy(server.hostName, server.port)
        val splitApi =
            AgentsTermApiClient(
                debugRecorder = DebugRecorder(),
                connectTimeoutMs = 1_000L,
                readTimeoutMs = 2_000L,
                writeTimeoutMs = 400L,
                pingIntervalMs = 200L,
            )
        val restConfig =
            ConnectionConfig(host = restProxy.host, port = restProxy.port, token = "tok_chaos")
        val wsConfig =
            ConnectionConfig(host = wsProxy.host, port = wsProxy.port, token = "tok_chaos")
        val wsOpened = java.util.concurrent.CountDownLatch(1)
        val wsClosed = java.util.concurrent.CountDownLatch(1)
        val ws =
            splitApi.openWebSocket(
                config = wsConfig,
                onOpen = { wsOpened.countDown() },
                onEvent = {},
                onClosed = { _, _ -> wsClosed.countDown() },
            )
        try {
            daemon.seedTab(
                TabRecord(id = "tab_idle", title = "Idle", agent = AgentKind.Claude, cwd = "/tmp"),
            )
            assertTrue(
                "WS failed to open",
                wsOpened.await(3, java.util.concurrent.TimeUnit.SECONDS),
            )
            splitApi.getTabMessages(restConfig, "tab_idle")
            val restBefore = restProxy.stats()
            val wsBefore = wsProxy.stats()

            // Hold idle across multiple 200ms WS ping intervals.
            Thread.sleep(1_100L)

            val restAfter = restProxy.stats()
            val wsAfter = wsProxy.stats()
            assertEquals(
                "Idle REST socket must transmit zero client->server bytes",
                restBefore.bytesClientToServer,
                restAfter.bytesClientToServer,
            )
            assertEquals(
                "Idle REST socket must receive zero server->client bytes",
                restBefore.bytesServerToClient,
                restAfter.bytesServerToClient,
            )
            assertTrue(
                "WS socket should remain alive with ping traffic",
                wsAfter.bytesClientToServer > wsBefore.bytesClientToServer,
            )
            assertFalse(wsClosed.count == 0L)
        } finally {
            ws.close(1000, "done")
            splitApi.httpClient.dispatcher.executorService.shutdown()
            splitApi.httpClient.connectionPool.evictAll()
            splitApi.wsClient.connectionPool.evictAll()
            restProxy.close()
            wsProxy.close()
        }
    }
}
