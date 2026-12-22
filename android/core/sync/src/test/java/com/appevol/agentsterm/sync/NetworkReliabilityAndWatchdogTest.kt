package com.appevol.agentsterm.sync

import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageSkillInput
import com.appevol.agentsterm.data.OutgoingDeliveryState
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.SendMessageResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.TabSyncMode
import com.appevol.agentsterm.data.WsClientMessage
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.debug.DebugRecorder
import com.appevol.agentsterm.data.decodeAgentsTermJson
import com.appevol.agentsterm.data.settings.ConnectionSettings
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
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
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NetworkReliabilityAndWatchdogTest {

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

    private class FakeNetworkMonitor(
        @Volatile override var isOnline: Boolean = true,
    ) : NetworkConnectivityMonitor {
        private val flow = MutableSharedFlow<NetworkConnectivityEvent>(extraBufferCapacity = 16)
        override val events: Flow<NetworkConnectivityEvent> = flow

        fun emit(event: NetworkConnectivityEvent, online: Boolean = isOnline) {
            isOnline = online
            check(flow.tryEmit(event))
        }

        override fun close() = Unit
    }

    private class FakeSocket(
        private val onOpenCb: () -> Unit,
        private val onEventCb: (WsServerEvent) -> Unit,
        private val onClosedCb: (String?, Int?) -> Unit,
    ) : WebSocket {
        var cancelled = false
            private set

        var cancelCount = 0
            private set

        val sentTexts = mutableListOf<String>()

        fun emitOpen() = onOpenCb()

        fun emitEvent(event: WsServerEvent) = onEventCb(event)

        fun emitClosed(reason: String = "Connection lost") = onClosedCb(reason, null)

        fun sentSubscribes(): List<WsClientMessage.TabSubscribe> = sentTexts.mapNotNull { raw ->
            runCatching { decodeAgentsTermJson<WsClientMessage>(raw) }.getOrNull()
                as? WsClientMessage.TabSubscribe
        }

        override fun request(): Request =
            Request.Builder().url("http://100.71.219.26:7501/ws").build()

        override fun queueSize(): Long = 0L

        override fun send(text: String): Boolean {
            if (cancelled) return false
            sentTexts.add(text)
            return true
        }

        override fun send(bytes: ByteString): Boolean = !cancelled

        override fun close(code: Int, reason: String?): Boolean = true

        override fun cancel() {
            cancelled = true
            cancelCount++
            onClosedCb("Canceled", null)
        }
    }

    private class FakeApiClient : AgentsTermApiClient() {
        val sockets = mutableListOf<FakeSocket>()
        var evictCount = 0
        var sendAttempts = 0
        var interruptAttempts = 0
        var failSend: Throwable? = null
        var failInterrupt: Throwable? = null

        override fun evictIdleConnections() {
            evictCount++
        }

        override fun openWebSocket(
            config: ConnectionConfig,
            onOpen: () -> Unit,
            onEvent: (WsServerEvent) -> Unit,
            onClosed: (String?, Int?) -> Unit,
        ): WebSocket =
            FakeSocket(onOpen, onEvent, onClosed).also {
                sockets.add(it)
            }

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
            sendAttempts++
            failSend?.let { throw it }
            return SendMessageResponse(
                userMessage =
                    ChatMessage(
                        id = "msg_ok_$sendAttempts",
                        tabId = tabId,
                        role = MessageRole.USER,
                        text = text,
                        clientMutationId = clientMutationId,
                    ),
            )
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
            interruptAttempts++
            failInterrupt?.let { throw it }
            return TabRecord(id = tabId, title = "T", agent = AgentKind.Claude, cwd = "/tmp")
        }
    }

    private val remoteConfig =
        ConnectionConfig(host = "100.71.219.26", port = 7501, token = "tok_test")

    private fun tabRecord(id: String = "tab_1", status: TabStatus = TabStatus.IDLE) =
        TabRecord(
            id = id,
            title = "Tab $id",
            agent = AgentKind.Claude,
            cwd = "/tmp",
            status = status,
        )

    private fun tabSyncEvent(
        tabId: String = "tab_1",
        syncId: Long,
        seq: Long = 1L,
        epoch: String = "ep_1",
    ) =
        WsServerEvent.TabSync(
            tabId = tabId,
            syncId = syncId,
            streamEpoch = epoch,
            mode = TabSyncMode.RESET,
            seq = seq,
            tab = tabRecord(tabId).copy(seq = seq),
            messages = emptyList(),
        )

    @Test
    fun networkStateTrackerIgnoresDefaultLinkChurnAndTracksLocalWifiAndVpnAddresses() {
        val tracker = NetworkStateTracker(initialDefaultNetwork = "wifi1")
        assertTrue(tracker.isOnline)

        // Same default network handle re-announced -> NO event (link-property churn is ignored by
        // AndroidNetworkConnectivityMonitor).
        assertNull(tracker.onDefaultNetworkAvailable("wifi1"))

        // Local-only Wi-Fi keeps isOnline true even when default internet validation is lost.
        assertNull(tracker.onNonVpnNetworkAvailable("wifi1"))
        assertNull(tracker.onDefaultNetworkLost("wifi1"))
        assertTrue(tracker.isOnline)

        // Regaining default on the same handle emits nothing; switching handle emits Changed.
        assertNull(tracker.onDefaultNetworkAvailable("wifi1"))
        assertEquals(NetworkConnectivityEvent.Changed, tracker.onDefaultNetworkAvailable("cell1"))
        assertNull(tracker.onDefaultNetworkLost("wifi1")) // stale handle ignored

        // Losing all non-VPN networks transitions offline -> Lost, then local-only Wi-Fi ->
        // Available.
        assertNull(tracker.onNonVpnNetworkLost("wifi1"))
        assertTrue(tracker.isOnline)
        assertEquals(NetworkConnectivityEvent.Lost, tracker.onDefaultNetworkLost("cell1"))
        assertFalse(tracker.isOnline)
        assertEquals(
            NetworkConnectivityEvent.Available,
            tracker.onNonVpnNetworkAvailable("local_wifi"),
        )
        assertTrue(tracker.isOnline)

        // VPN callbacks before settle record initial state without emitting.
        assertNull(tracker.onVpnNetworkAvailable("wg0"))
        assertNull(tracker.onVpnLinkPropertiesChanged("wg0", listOf("100.64.0.10/32")))
        tracker.onVpnSettled()

        // Same linkAddresses (DNS/route churn) -> NO event; changed IP -> VpnChanged.
        assertNull(tracker.onVpnLinkPropertiesChanged("wg0", listOf("100.64.0.10/32")))
        assertEquals(
            NetworkConnectivityEvent.VpnChanged,
            tracker.onVpnLinkPropertiesChanged("wg0", listOf("100.64.0.20/32")),
        )
        assertEquals(NetworkConnectivityEvent.VpnChanged, tracker.onVpnNetworkLost("wg0"))
        assertEquals(NetworkConnectivityEvent.VpnChanged, tracker.onVpnNetworkAvailable("ts0"))
        // First linkProperties right after add records baseline without double-emitting.
        assertNull(tracker.onVpnLinkPropertiesChanged("ts0", listOf("100.64.0.30/32")))
    }

    @Test
    fun networkEventCoalescerCollapsesHandoffBurst() = runTest {
        val emitted = mutableListOf<NetworkConnectivityEvent>()
        val coalescer =
            NetworkEventCoalescer(
                scope = this,
                debounceMs = 200L,
                initialOnline = true,
                onEmit = emitted::add,
            )

        coalescer.submit(NetworkConnectivityEvent.Lost)
        advanceTimeBy(50L)
        coalescer.submit(NetworkConnectivityEvent.Available)
        advanceTimeBy(199L)
        runCurrent()
        assertTrue(emitted.isEmpty())

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(listOf(NetworkConnectivityEvent.Changed), emitted)
    }

    @Test
    fun isLoopbackHostRecognizesAllLoopbackFormsSyntactically() {
        val loopbackHosts =
            listOf(
                "127.0.0.1",
                "127.42.0.9",
                "::1",
                "[::1]",
                "0:0:0:0:0:0:0:1",
                "0000:0000:0000:0000:0000:0000:0000:0001",
                "::ffff:127.0.0.1",
                "localhost",
                "LOCALHOST.",
                "http://127.0.0.1",
            )
        val remoteHosts =
            listOf(
                "100.71.219.26",
                "128.0.0.1",
                "127.0.0.256",
                "127.0.1",
                "localhost.localdomain",
                "my-vm.tail1234.ts.net",
                "192.168.1.10",
                "",
            )
        for (host in loopbackHosts) {
            assertTrue("Expected loopback for '$host'", isLoopbackHost(host))
        }
        for (host in remoteHosts) {
            assertFalse("Expected non-loopback for '$host'", isLoopbackHost(host))
        }
    }

    @Test
    fun defaultNetworkSwitchWhileConnectedDoesNotCancelSocketAndProbesViaTabSubscribe() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = FakeApiClient()
        val monitor = FakeNetworkMonitor(isOnline = true)
        val repo =
            AgentsTermRepository(
                api = api,
                settings = MemorySettings(remoteConfig),
                ioDispatcher = dispatcher,
                networkMonitor = monitor,
                syncWatchdogTimeoutMs = 8_000L,
                reconnectRandomUnit = { 0.5 },
            )
        try {
            repo.connect(remoteConfig)
            runCurrent()
            val ws = api.sockets.single()
            ws.emitOpen()
            ws.emitEvent(
                WsServerEvent.Snapshot(tabs = listOf(tabRecord("tab_1")), streamEpoch = "ep_1"),
            )
            runCurrent()
            val initialSubCount = ws.sentSubscribes().size
            ws.emitEvent(tabSyncEvent("tab_1", syncId = ws.sentSubscribes().last().syncId))
            runCurrent()

            // Default network switch & VPN change while CONNECTED must NOT cancel the live socket.
            monitor.emit(NetworkConnectivityEvent.Changed, online = true)
            runCurrent()
            monitor.emit(NetworkConnectivityEvent.VpnChanged, online = true)
            runCurrent()

            assertEquals(1, api.sockets.size)
            assertEquals(0, ws.cancelCount)
            assertEquals(2, api.evictCount)
            assertTrue(ws.sentSubscribes().size > initialSubCount)

            // Answering the liveness probe keeps the exact same socket generation alive.
            ws.emitEvent(
                tabSyncEvent("tab_1", syncId = ws.sentSubscribes().last().syncId, seq = 2L),
            )
            advanceTimeBy(20_000L)
            runCurrent()
            assertEquals(1, api.sockets.size)
            assertEquals(0, ws.cancelCount)
            assertEquals(ConnectionState.CONNECTED, repo.chromeState.value.connectionState)
        } finally {
            repo.close()
        }
    }

    @Test
    fun networkSwitchWhileConnectedWithNoSelectedTabKeepsSocketAlive() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = FakeApiClient()
        val monitor = FakeNetworkMonitor(isOnline = true)
        val repo =
            AgentsTermRepository(
                api = api,
                settings = MemorySettings(remoteConfig),
                ioDispatcher = dispatcher,
                networkMonitor = monitor,
                reconnectRandomUnit = { 0.5 },
            )
        try {
            repo.connect(remoteConfig)
            runCurrent()
            val ws = api.sockets.single()
            ws.emitOpen()
            ws.emitEvent(WsServerEvent.Snapshot(tabs = emptyList(), streamEpoch = "ep_1"))
            runCurrent()

            monitor.emit(NetworkConnectivityEvent.Changed, online = true)
            runCurrent()
            assertEquals(1, api.sockets.size)
            assertEquals(0, ws.cancelCount)
            assertEquals(1, api.evictCount)
        } finally {
            repo.close()
        }
    }

    @Test
    fun networkAvailableCancelsBackoffAndReconnectsImmediately() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = FakeApiClient()
        val monitor = FakeNetworkMonitor(isOnline = true)
        val repo =
            AgentsTermRepository(
                api = api,
                settings = MemorySettings(remoteConfig),
                reconnectBaseDelayMs = 10_000L,
                reconnectMaxDelayMs = 60_000L,
                ioDispatcher = dispatcher,
                networkMonitor = monitor,
                reconnectRandomUnit = { 0.5 },
            )
        try {
            repo.connect(remoteConfig)
            runCurrent()
            val ws1 = api.sockets.single()
            ws1.emitOpen()
            ws1.emitClosed("dropped")
            runCurrent()
            assertEquals(1, api.sockets.size)

            // Lost pauses retries and surfaces "Waiting for network…".
            monitor.emit(NetworkConnectivityEvent.Lost, online = false)
            runCurrent()
            assertEquals("Waiting for network…", repo.chromeState.value.connectionError)
            advanceTimeBy(60_000L)
            runCurrent()
            assertEquals(1, api.sockets.size)

            // Available cancels backoff and reconnects immediately.
            monitor.emit(NetworkConnectivityEvent.Available, online = true)
            runCurrent()
            assertEquals(2, api.sockets.size)
            assertEquals(1, api.evictCount)
        } finally {
            repo.close()
        }
    }

    @Test
    fun loopbackHostsIgnoreNetworkLostAndNeverPauseRetries() = runTest {
        for (host in listOf("127.0.0.1", "::1", "localhost")) {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val api = FakeApiClient()
            val monitor = FakeNetworkMonitor(isOnline = true)
            val cfg = ConnectionConfig(host = host, port = 7501, token = "tok_loop")
            val repo =
                AgentsTermRepository(
                    api = api,
                    settings = MemorySettings(cfg),
                    reconnectBaseDelayMs = 300L,
                    reconnectMaxDelayMs = 5_000L,
                    ioDispatcher = dispatcher,
                    networkMonitor = monitor,
                    reconnectRandomUnit = { 0.5 },
                )
            try {
                repo.connect(cfg)
                runCurrent()
                val ws1 = api.sockets.single()
                ws1.emitOpen()

                monitor.emit(NetworkConnectivityEvent.Lost, online = false)
                runCurrent()
                assertEquals(
                    "Loopback host $host must not show offline status",
                    ConnectionState.CONNECTED,
                    repo.chromeState.value.connectionState,
                )
                assertNull(repo.chromeState.value.connectionError)

                ws1.emitClosed("restart")
                runCurrent()
                assertFalse(
                    repo.chromeState.value.connectionError == "Waiting for network…",
                )
                advanceTimeBy(300L)
                runCurrent()
                assertEquals(
                    "Loopback host $host must keep retrying when OS reports Lost",
                    2,
                    api.sockets.size,
                )
            } finally {
                repo.close()
            }
        }
    }

    @Test
    fun syncWatchdogResetsOnIncomingFramesAndBacksOff8s16s30sUntilSyncSucceeds() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = FakeApiClient()
        val recorder = DebugRecorder()
        val repo =
            AgentsTermRepository(
                api = api,
                settings = MemorySettings(remoteConfig),
                debugRecorder = recorder,
                ioDispatcher = dispatcher,
                syncWatchdogTimeoutMs = 8_000L,
                reconnectRandomUnit = { 0.5 },
            )
        try {
            repo.connect(remoteConfig)
            runCurrent()
            val ws1 = api.sockets.single()
            ws1.emitOpen()
            ws1.emitEvent(
                WsServerEvent.Snapshot(tabs = listOf(tabRecord("tab_1")), streamEpoch = "ep_1"),
            )
            runCurrent()

            // Incoming traffic at 5s, 10s, and 15s keeps extending the 8s watchdog.
            val pingStatus =
                WsServerEvent.TabStatus(tabId = "tab_1", status = TabStatus.WORKING, updatedAt = 1L)
            advanceTimeBy(5_000L)
            ws1.emitEvent(pingStatus)
            runCurrent()
            advanceTimeBy(5_000L)
            ws1.emitEvent(pingStatus)
            runCurrent()
            advanceTimeBy(5_000L)
            ws1.emitEvent(pingStatus)
            runCurrent()
            assertEquals(1, api.sockets.size)

            // Silent stall fires after 8s -> reconnect #2 (backs off to 16s).
            advanceTimeBy(7_999L)
            runCurrent()
            assertEquals(1, api.sockets.size)
            advanceTimeBy(1L)
            runCurrent()
            assertEquals(2, api.sockets.size)
            assertEquals(1, api.evictCount)

            val ws2 = api.sockets[1]
            ws2.emitOpen()
            ws2.emitEvent(
                WsServerEvent.Snapshot(tabs = listOf(tabRecord("tab_1")), streamEpoch = "ep_1"),
            )
            runCurrent()
            advanceTimeBy(15_999L)
            runCurrent()
            assertEquals(2, api.sockets.size)
            advanceTimeBy(1L)
            runCurrent()
            assertEquals(3, api.sockets.size)

            // Third consecutive stall backs off to 30s cap (not 32s).
            val ws3 = api.sockets[2]
            ws3.emitOpen()
            ws3.emitEvent(
                WsServerEvent.Snapshot(tabs = listOf(tabRecord("tab_1")), streamEpoch = "ep_1"),
            )
            runCurrent()
            advanceTimeBy(29_999L)
            runCurrent()
            assertEquals(3, api.sockets.size)
            advanceTimeBy(1L)
            runCurrent()
            assertEquals(4, api.sockets.size)

            // Fourth stall stays capped at 30s, then matching tab_sync resets backoff back to 8s.
            val ws4 = api.sockets[3]
            ws4.emitOpen()
            ws4.emitEvent(
                WsServerEvent.Snapshot(tabs = listOf(tabRecord("tab_1")), streamEpoch = "ep_1"),
            )
            runCurrent()
            advanceTimeBy(29_999L)
            runCurrent()
            assertEquals(4, api.sockets.size)
            ws4.emitEvent(tabSyncEvent("tab_1", syncId = ws4.sentSubscribes().last().syncId))
            runCurrent()

            // Probe again after success -> fires at baseline 8s!
            repo.refreshTabMessages("tab_1")
            runCurrent()
            advanceTimeBy(7_999L)
            runCurrent()
            assertEquals(4, api.sockets.size)
            advanceTimeBy(1L)
            runCurrent()
            assertEquals(5, api.sockets.size)

            val watchdogEvents =
                recorder.snapshot().filter { it.event == "tab_sync_watchdog_timeout" }
            assertEquals(4, watchdogEvents.size)
        } finally {
            repo.close()
        }
    }

    @Test
    fun staleWatchdogTimerAfterReconnectTabSwitchOrUnsubscribeIsNoOp() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = FakeApiClient()
        val recorder = DebugRecorder()
        val repo =
            AgentsTermRepository(
                api = api,
                settings = MemorySettings(remoteConfig),
                debugRecorder = recorder,
                ioDispatcher = dispatcher,
                syncWatchdogTimeoutMs = 8_000L,
                reconnectRandomUnit = { 0.5 },
            )
        try {
            repo.connect(remoteConfig)
            runCurrent()
            val ws1 = api.sockets.single()
            ws1.emitOpen()
            ws1.emitEvent(
                WsServerEvent.Snapshot(
                    tabs = listOf(tabRecord("tab_1"), tabRecord("tab_2")),
                    streamEpoch = "ep_1",
                ),
            )
            runCurrent()

            // Switch tab at 4s, then unsubscribe via background at 6s -> old timers must never
            // fire.
            advanceTimeBy(4_000L)
            repo.selectTab("tab_2")
            runCurrent()
            advanceTimeBy(2_000L)
            repo.onBackground()
            advanceTimeBy(30_000L)
            runCurrent()
            assertEquals(1, api.sockets.size)
            assertTrue(
                recorder.snapshot().none { it.event == "tab_sync_watchdog_timeout" },
            )

            // Foreground subscribe followed by manual reconnect cancels previous generation timer.
            repo.ensureConnectedOnForeground()
            runCurrent()
            advanceTimeBy(4_000L)
            repo.connect(remoteConfig)
            runCurrent()
            val ws2 = api.sockets[1]
            ws2.emitOpen()
            advanceTimeBy(30_000L)
            runCurrent()
            assertEquals(2, api.sockets.size)
            assertTrue(
                recorder.snapshot().none { it.event == "tab_sync_watchdog_timeout" },
            )
        } finally {
            repo.close()
        }
    }

    @Test
    fun failedSendAndInterruptPromptsNeverAutoRetryOnReconnectOrSnapshot() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = FakeApiClient()
        val repo =
            AgentsTermRepository(
                api = api,
                settings = MemorySettings(remoteConfig),
                ioDispatcher = dispatcher,
                syncWatchdogTimeoutMs = 0L,
                reconnectRandomUnit = { 0.5 },
            )
        try {
            repo.connect(remoteConfig)
            runCurrent()
            val ws1 = api.sockets.single()
            ws1.emitOpen()
            ws1.emitEvent(
                WsServerEvent.Snapshot(
                    tabs = listOf(tabRecord("tab_1", status = TabStatus.WORKING)),
                    streamEpoch = "ep_1",
                ),
            )
            runCurrent()

            api.failSend = IOException("network down")
            api.failInterrupt = IOException("network down")
            repo.outgoingPrompts.sendMessage(
                tabId = "tab_1",
                text = "hello",
                clientMutationId = "mut_send_1",
            )
            repo.outgoingPrompts.interruptTab(
                tabId = "tab_1",
                processQueue = false,
                text = "stop and read",
                overridePermissionMode = null,
                attachmentIds = emptyList(),
                skills = emptyList(),
                attachments = emptyList(),
                clientMutationId = "mut_int_1",
            )
            runCurrent()
            assertEquals(1, api.sendAttempts)
            assertEquals(1, api.interruptAttempts)
            val failedStates =
                repo.tabStore("tab_1")!!.pendingOutgoing.value.associate {
                    it.clientMutationId to it.deliveryState
                }
            assertEquals(OutgoingDeliveryState.FAILED, failedStates["mut_send_1"])
            assertEquals(OutgoingDeliveryState.FAILED, failedStates["mut_int_1"])

            // Even after backend recovers and WS reconnects + Snapshot + tab_sync arrive, FAILED
            // items must NEVER auto-retry without explicit user retry().
            api.failSend = null
            api.failInterrupt = null
            ws1.emitClosed("dropped")
            advanceTimeBy(300L)
            runCurrent()
            val ws2 = api.sockets[1]
            ws2.emitOpen()
            ws2.emitEvent(
                WsServerEvent.Snapshot(
                    tabs = listOf(tabRecord("tab_1", status = TabStatus.WORKING)),
                    streamEpoch = "ep_1",
                ),
            )
            runCurrent()
            ws2.emitEvent(tabSyncEvent("tab_1", syncId = ws2.sentSubscribes().last().syncId))
            advanceTimeBy(10_000L)
            runCurrent()

            assertEquals(1, api.sendAttempts)
            assertEquals(1, api.interruptAttempts)
            val stillFailed =
                repo.tabStore("tab_1")!!.pendingOutgoing.value.associate {
                    it.clientMutationId to it.deliveryState
                }
            assertEquals(OutgoingDeliveryState.FAILED, stillFailed["mut_send_1"])
            assertEquals(OutgoingDeliveryState.FAILED, stillFailed["mut_int_1"])

            // Explicit user retry() DOES resend using the same clientMutationId.
            repo.outgoingPrompts.retry("tab_1", "mut_send_1")
            repo.outgoingPrompts.retry("tab_1", "mut_int_1")
            runCurrent()
            assertEquals(2, api.sendAttempts)
            assertEquals(2, api.interruptAttempts)
        } finally {
            repo.close()
        }
    }
}
