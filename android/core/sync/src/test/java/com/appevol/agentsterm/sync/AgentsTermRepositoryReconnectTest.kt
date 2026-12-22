package com.appevol.agentsterm.sync

import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.CreateTabRequest
import com.appevol.agentsterm.data.FsDirectoryEntry
import com.appevol.agentsterm.data.FsListResponse
import com.appevol.agentsterm.data.HostHealth
import com.appevol.agentsterm.data.HostHealthDetailsResponse
import com.appevol.agentsterm.data.HostHealthLevel
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.TabMessagesResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.TabSyncMode
import com.appevol.agentsterm.data.WsClientMessage
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.debug.AppStateRequestHandler
import com.appevol.agentsterm.data.debug.DebugRecorder
import com.appevol.agentsterm.data.decodeAgentsTermJson
import com.appevol.agentsterm.data.decodeWsServerEvent
import com.appevol.agentsterm.data.settings.ConnectionSettings
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AgentsTermRepositoryReconnectTest {

    private class InMemorySettings(
        private var connection: ConnectionConfig = ConnectionConfig(),
        private var lastTabId: String? = null,
        private val lastCwdByHost: MutableMap<String, String> = mutableMapOf(),
    ) : ConnectionSettings {
        override fun loadConnection(): ConnectionConfig = connection

        override fun saveConnection(config: ConnectionConfig) {
            connection = config
        }

        override fun loadLastTabId(): String? = lastTabId

        override fun saveLastTabId(tabId: String?) {
            lastTabId = tabId
        }

        override fun loadLastCwd(host: String): String? = lastCwdByHost[host.trim().lowercase()]

        override fun saveLastCwd(host: String, cwd: String?) {
            val key = host.trim().lowercase()
            if (cwd.isNullOrBlank()) {
                lastCwdByHost.remove(key)
            } else {
                lastCwdByHost[key] = cwd.trim()
            }
        }
    }

    private class FakeWebSocketHandle(
        val index: Int,
        private val onOpenCb: () -> Unit,
        private val onEventCb: (WsServerEvent) -> Unit,
        private val onClosedCb: (String?, Int?) -> Unit,
        private val fireClosedOnCancel: Boolean,
        private val cancelReason: String = "Canceled",
    ) : WebSocket {
        var cancelled = false
            private set

        var closed = false
            private set

        val sentTexts = mutableListOf<String>()

        fun emitOpen() = onOpenCb()

        fun emitEvent(envelope: WsServerEvent) = onEventCb(envelope)

        fun emitClosed(reason: String?, httpStatusCode: Int? = null) =
            onClosedCb(reason, httpStatusCode)

        override fun request(): Request =
            Request.Builder().url("http://100.71.219.26:7501/ws").build()

        override fun queueSize(): Long = 0L

        fun sentSubscribes(): List<WsClientMessage.TabSubscribe> = sentTexts.mapNotNull { raw ->
            runCatching { decodeAgentsTermJson<WsClientMessage>(raw) }.getOrNull()
                as? WsClientMessage.TabSubscribe
        }

        fun sentHostHealthSubscribes(): List<Boolean> = sentTexts.mapNotNull { raw ->
            (runCatching { decodeAgentsTermJson<WsClientMessage>(raw) }.getOrNull()
                    as? WsClientMessage.HostHealthSubscribe)
                ?.enabled
        }

        override fun send(text: String): Boolean {
            if (cancelled || closed) return false
            sentTexts.add(text)
            return true
        }

        override fun send(bytes: ByteString): Boolean = !cancelled && !closed

        override fun close(code: Int, reason: String?): Boolean {
            closed = true
            return true
        }

        override fun cancel() {
            cancelled = true
            if (fireClosedOnCancel) {
                onClosedCb(cancelReason, null)
            }
        }
    }

    private open class FakeApiClient(
        var fireClosedOnCancel: Boolean = true,
        var cancelReason: String = "Canceled",
        private val fsMap: MutableMap<String, FsListResponse> = mutableMapOf(),
    ) : AgentsTermApiClient() {
        val sockets = mutableListOf<FakeWebSocketHandle>()
        val listDirCalls = mutableListOf<String?>()
        val markReadCalls = mutableListOf<String>()
        var createTabCalls = 0
        var evictIdleConnectionsCalls = 0
        var hostHealthDetailsResponse: HostHealthDetailsResponse? = null

        override fun evictIdleConnections() {
            evictIdleConnectionsCalls++
        }

        override suspend fun getHostHealthDetails(
            config: ConnectionConfig,
        ): HostHealthDetailsResponse =
            hostHealthDetailsResponse ?: error("No fake host health details configured")

        override suspend fun markRead(config: ConnectionConfig, tabId: String) {
            markReadCalls.add(tabId)
        }

        override fun openWebSocket(
            config: ConnectionConfig,
            onOpen: () -> Unit,
            onEvent: (WsServerEvent) -> Unit,
            onClosed: (String?, Int?) -> Unit,
        ): WebSocket {
            val handle =
                FakeWebSocketHandle(
                    index = sockets.size + 1,
                    onOpenCb = onOpen,
                    onEventCb = onEvent,
                    onClosedCb = onClosed,
                    fireClosedOnCancel = fireClosedOnCancel,
                    cancelReason = cancelReason,
                )
            sockets.add(handle)
            return handle
        }

        override suspend fun createTab(
            config: ConnectionConfig,
            body: CreateTabRequest,
        ): TabRecord {
            yield()
            createTabCalls++
            val cwd = body.cwd ?: "/home/test"
            return TabRecord(
                id = "tab_created_$createTabCalls",
                title = body.title ?: "Tab",
                agent = body.agent ?: AgentKind.Agy,
                cwd = cwd,
                permissionMode = body.permissionMode ?: PermissionMode.FULL_ACCESS,
                model = body.model,
            )
        }

        override suspend fun listDirectories(
            config: ConnectionConfig,
            path: String?,
            query: String?,
            limit: Int?,
        ): FsListResponse {
            listDirCalls.add(path)
            val resolved = path ?: "/home/test"
            return fsMap[resolved]
                ?: FsListResponse(
                    path = resolved,
                    parent = resolved.substringBeforeLast('/').ifBlank { "/" },
                    directories = emptyList(),
                    exists = false,
                )
        }

        override suspend fun getTabMessages(
            config: ConnectionConfig,
            tabId: String,
            afterSeq: Long?,
            before: String?,
            limit: Int?,
        ): TabMessagesResponse =
            TabMessagesResponse(
                tab =
                    TabRecord(id = tabId, title = "Tab", agent = AgentKind.Agy, cwd = "/home/test"),
                messages = emptyList(),
            )
    }

    private val testConfig =
        ConnectionConfig(host = "100.71.219.26", port = 7501, token = "tok_test")

    @Test
    fun supersededSocketFailureDoesNotTriggerReconnectStorm() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = FakeApiClient(fireClosedOnCancel = true, cancelReason = "Canceled")
        val settings = InMemorySettings(connection = testConfig)
        val repo =
            AgentsTermRepository(
                api = api,
                settings = settings,
                ioDispatcher = dispatcher,
            )

        // Socket 1 starts connecting
        repo.connect(testConfig)
        assertEquals(1, api.sockets.size)
        assertEquals(ConnectionState.CONNECTING, repo.snapshotState().connectionState)

        // Overlapping reconnect cancels Socket 1 (firing onClosed("Canceled")) and opens Socket 2
        repo.connect(testConfig)
        assertEquals(2, api.sockets.size)
        assertTrue(api.sockets[0].cancelled)
        assertFalse(api.sockets[1].cancelled)
        assertEquals(ConnectionState.CONNECTING, repo.snapshotState().connectionState)
        assertNull(repo.snapshotState().connectionError)

        // Socket 2 connects cleanly
        api.sockets[1].emitOpen()
        assertEquals(ConnectionState.CONNECTED, repo.snapshotState().connectionState)

        // Advance well past multiple 1.5s reconnect intervals — no storm may occur
        advanceTimeBy(10_000L)
        runCurrent()

        assertEquals(2, api.sockets.size)
        assertFalse(api.sockets[1].cancelled)
        assertEquals(ConnectionState.CONNECTED, repo.snapshotState().connectionState)
        assertNull(repo.snapshotState().connectionError)
    }

    @Test
    fun asyncStaleSocketCallbacksAfterReplacementAreIgnored() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = FakeApiClient(fireClosedOnCancel = false)
        val settings = InMemorySettings(connection = testConfig)
        val repo =
            AgentsTermRepository(
                api = api,
                settings = settings,
                ioDispatcher = dispatcher,
            )

        repo.connect(testConfig)
        val socket1 = api.sockets[0]
        socket1.emitOpen()
        assertEquals(ConnectionState.CONNECTED, repo.snapshotState().connectionState)

        // Replace with Socket 2 while Socket 1's async callbacks arrive afterwards
        repo.connect(testConfig)
        val socket2 = api.sockets[1]
        assertTrue(socket1.cancelled)
        socket2.emitOpen()
        assertEquals(ConnectionState.CONNECTED, repo.snapshotState().connectionState)

        // Stale callbacks from Socket 1 arrive out-of-order after Socket 2 is already live
        socket1.emitEvent(
            WsServerEvent.Snapshot(
                tabs =
                    listOf(
                        TabRecord(
                            id = "stale_tab",
                            title = "Stale",
                            agent = AgentKind.Agy,
                            cwd = "/tmp",
                        ),
                    ),
                activeTabId = "stale_tab",
            ),
        )
        socket1.emitClosed("Socket closed")

        advanceTimeBy(10_000L)
        runCurrent()

        assertEquals(2, api.sockets.size)
        assertFalse(socket2.cancelled)
        assertEquals(ConnectionState.CONNECTED, repo.snapshotState().connectionState)
        assertNull(repo.snapshotState().connectionError)
        assertTrue(repo.snapshotState().tabs.isEmpty())
    }

    @Test
    fun foregroundResumeKeepsFreshConnectingSocketButRecoversStaleAttempt() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var nowMs = 10_000L
        val api = FakeApiClient(fireClosedOnCancel = true, cancelReason = "Canceled")
        val settings = InMemorySettings(connection = testConfig)
        val repo =
            AgentsTermRepository(
                api = api,
                settings = settings,
                clockMs = { nowMs },
                ioDispatcher = dispatcher,
            )

        // Socket 1 begins connecting at t=10_000ms
        repo.connect(testConfig)
        assertEquals(1, api.sockets.size)

        // 19ms later (matching debug dump 8721ebe4), app resumes to foreground: should keep Socket
        // 1
        nowMs += 19L
        repo.ensureConnectedOnForeground()
        assertEquals(1, api.sockets.size)
        assertFalse(api.sockets[0].cancelled)

        // 3s later, Socket 1 is still stuck CONNECTING: foreground resume should supersede it
        // cleanly
        nowMs += 3_000L
        repo.ensureConnectedOnForeground()
        assertEquals(2, api.sockets.size)
        assertTrue(api.sockets[0].cancelled)

        api.sockets[1].emitOpen()
        advanceTimeBy(10_000L)
        runCurrent()

        assertEquals(2, api.sockets.size)
        assertEquals(ConnectionState.CONNECTED, repo.snapshotState().connectionState)
    }

    @Test
    fun activeSocketDropReconnectsWithBackoffAndStabilizesOnceConnected() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = FakeApiClient(fireClosedOnCancel = true)
        val settings = InMemorySettings(connection = testConfig)
        val repo =
            AgentsTermRepository(
                api = api,
                settings = settings,
                ioDispatcher = dispatcher,
                reconnectRandomUnit = { 0.5 },
            )

        repo.connect(testConfig)
        api.sockets[0].emitOpen()
        assertEquals(ConnectionState.CONNECTED, repo.snapshotState().connectionState)

        // Active socket drops -> schedules 300ms fast reconnect
        api.sockets[0].emitClosed("Software caused connection abort")
        assertEquals(ConnectionState.ERROR, repo.snapshotState().connectionState)

        advanceTimeBy(299L)
        runCurrent()
        assertEquals(1, api.sockets.size)

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(2, api.sockets.size)

        // Second attempt fails -> schedules 600ms backoff
        api.sockets[1].emitClosed("timeout")
        advanceTimeBy(599L)
        runCurrent()
        assertEquals(2, api.sockets.size)

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(3, api.sockets.size)

        // Third attempt connects and stays connected
        api.sockets[2].emitOpen()
        assertEquals(ConnectionState.CONNECTED, repo.snapshotState().connectionState)

        advanceTimeBy(20_000L)
        runCurrent()
        assertEquals(3, api.sockets.size)
        assertEquals(ConnectionState.CONNECTED, repo.snapshotState().connectionState)
    }

    @Test
    fun disconnectCancelsPendingReconnectAndIgnoresLateFailure() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = FakeApiClient(fireClosedOnCancel = false)
        val settings = InMemorySettings(connection = testConfig)
        val repo =
            AgentsTermRepository(
                api = api,
                settings = settings,
                ioDispatcher = dispatcher,
            )

        repo.connect(testConfig)
        val socket1 = api.sockets[0]
        socket1.emitOpen()
        socket1.emitClosed("connection lost")
        assertEquals(ConnectionState.ERROR, repo.snapshotState().connectionState)

        // User disconnects while reconnect timer is pending
        repo.disconnect()
        assertEquals(ConnectionState.DISCONNECTED, repo.snapshotState().connectionState)

        // Late failure callback from closed socket should not change state or reconnect
        socket1.emitClosed("Socket closed")
        advanceTimeBy(30_000L)
        runCurrent()

        assertEquals(1, api.sockets.size)
        assertEquals(ConnectionState.DISCONNECTED, repo.snapshotState().connectionState)
    }

    @Test
    fun resolveInitialDirectoryKeepsExistingEmptyFolderAndFallsBackWhenDeleted() = runTest {
        val homeListing =
            FsListResponse(
                exists = true,
                path = "/home/ned",
                parent = "/home",
                directories = listOf(FsDirectoryEntry("projects", "/home/ned/projects")),
            )
        val projectsListing =
            FsListResponse(
                exists = true,
                path = "/home/ned/projects",
                parent = "/home/ned",
                directories =
                    listOf(FsDirectoryEntry("empty-repo", "/home/ned/projects/empty-repo")),
            )
        val emptyRepoListing =
            FsListResponse(
                exists = true,
                path = "/home/ned/projects/empty-repo",
                parent = "/home/ned/projects",
                directories = emptyList(),
            )
        val fs =
            mutableMapOf(
                "/home/ned" to homeListing,
                "/home/ned/projects" to projectsListing,
                "/home/ned/projects/empty-repo" to emptyRepoListing,
            )
        suspend fun fetch(path: String?): Result<FsListResponse> {
            val key = path ?: "/home/ned"
            val listing =
                fs[key]
                    ?: FsListResponse(
                        exists = true,
                        path = key,
                        parent = key.substringBeforeLast('/').ifBlank { "/" },
                        directories = emptyList(),
                    )
            return Result.success(listing)
        }

        // 1) Existing folder with subdirs stays without fallback
        val withSubdirs =
            resolveInitialDirectoryListing("/home/ned/projects", "/home/ned", ::fetch).getOrThrow()
        assertEquals("/home/ned/projects", withSubdirs.listing.path)
        assertFalse(withSubdirs.fellBackToHome)

        // 2) Existing empty folder stays without fallback
        val emptyExisting =
            resolveInitialDirectoryListing("/home/ned/projects/empty-repo", "/home/ned", ::fetch)
                .getOrThrow()
        assertEquals("/home/ned/projects/empty-repo", emptyExisting.listing.path)
        assertFalse(emptyExisting.fellBackToHome)

        // 3) Daemon returning explicit exists=false falls back to home
        val deletedExplicit =
            resolveInitialDirectoryListing("/home/ned/.hidden-gone", "/home/ned") { p ->
                    if (p == "/home/ned/.hidden-gone") {
                        Result.success(
                            FsListResponse(
                                path = p,
                                parent = "/home/ned",
                                directories = emptyList(),
                                exists = false,
                            ),
                        )
                    } else {
                        Result.success(homeListing)
                    }
                }
                .getOrThrow()
        assertEquals("/home/ned", deletedExplicit.listing.path)
        assertTrue(deletedExplicit.fellBackToHome)

        // 5) Daemon returning HTTP 404/error for missing dir falls back to home
        val deletedError =
            resolveInitialDirectoryListing("/home/ned/projects/missing", "/home/ned") { p ->
                    if (p == "/home/ned/projects/missing") {
                        Result.failure(IOException("HTTP 404: Not Found"))
                    } else {
                        Result.success(homeListing)
                    }
                }
                .getOrThrow()
        assertEquals("/home/ned", deletedError.listing.path)
        assertTrue(deletedError.fellBackToHome)
    }

    @Test
    fun concurrentCreatesShareTheLastSlotEvenWithAnOlderDaemon() = runTest {
        val api = FakeApiClient()
        val repo =
            AgentsTermRepository(
                api,
                InMemorySettings(testConfig),
                ioDispatcher = StandardTestDispatcher(testScheduler),
            )
        val tabs =
            (1..9).map {
                TabRecord(
                    id = "t$it",
                    title = "Tab $it",
                    agent = AgentKind.Shell,
                    cwd = "/home/test",
                )
            }
        repo.connect(testConfig)
        val socket = api.sockets.single()
        socket.emitEvent(WsServerEvent.Snapshot(tabs = tabs))

        val request = CreateTabRequest(agent = AgentKind.Claude)
        val results = List(2) { async { repo.createTab(request) } }.awaitAll()
        assertEquals(1, results.count { it.isSuccess })
        assertEquals(1, api.createTabCalls)
        assertEquals(10, repo.snapshotState().tabs.size)

        socket.emitEvent(WsServerEvent.TabDeleted(tabId = tabs.first().id))
        assertTrue(repo.createTab(request).isSuccess)
        assertEquals(10, repo.snapshotState().tabs.size)
    }

    @Test
    fun repositoryPersistsLastCwdOnCreateAndResetsToHomeWhenFolderDeleted() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val homeListing =
            FsListResponse(
                exists = true,
                path = "/home/test",
                parent = "/home",
                directories = listOf(FsDirectoryEntry("projects", "/home/test/projects")),
            )
        val projectsListing =
            FsListResponse(
                exists = true,
                path = "/home/test/projects",
                parent = "/home/test",
                directories =
                    listOf(FsDirectoryEntry("worktree-a", "/home/test/projects/worktree-a")),
            )
        val worktreeListing =
            FsListResponse(
                exists = true,
                path = "/home/test/projects/worktree-a",
                parent = "/home/test/projects",
                directories = emptyList(),
            )
        val fsMap =
            mutableMapOf(
                "/home/test" to homeListing,
                "/home/test/projects" to projectsListing,
                "/home/test/projects/worktree-a" to worktreeListing,
            )
        val api = FakeApiClient(fsMap = fsMap)
        val settings = InMemorySettings(connection = testConfig)
        val repo = AgentsTermRepository(api = api, settings = settings, ioDispatcher = dispatcher)

        repo.connect(testConfig)
        api.sockets[0].emitOpen()
        api.sockets[0].emitEvent(
            WsServerEvent.Snapshot(
                server = ServerInfo(version = "0.1.0", hostname = "vm", defaultCwd = "/home/test"),
                tabs = emptyList(),
            ),
        )

        // Creating a tab persists lastCwd in both WorkspaceState and ConnectionSettings
        val created =
            repo.createTab(
                CreateTabRequest(agent = AgentKind.Agy, cwd = "/home/test/projects/worktree-a"),
            )
        assertTrue(created.isSuccess)
        assertEquals("/home/test/projects/worktree-a", repo.snapshotState().lastCwd)
        assertEquals("/home/test/projects/worktree-a", settings.loadLastCwd(testConfig.host))

        // New repository instance (simulating app restart) restores lastCwd from settings
        val restartedRepo =
            AgentsTermRepository(api = api, settings = settings, ioDispatcher = dispatcher)
        assertEquals("/home/test/projects/worktree-a", restartedRepo.snapshotState().lastCwd)

        // While worktree-a still exists, loadInitialDirectories keeps it
        val initialExisting = repo.loadInitialDirectories(repo.snapshotState().lastCwd).getOrThrow()
        assertEquals("/home/test/projects/worktree-a", initialExisting.path)
        assertEquals("/home/test/projects/worktree-a", repo.snapshotState().lastCwd)

        // Delete worktree-a on the VM -> loadInitialDirectories falls back to home and updates
        // lastCwd
        fsMap.remove("/home/test/projects/worktree-a")
        fsMap["/home/test/projects"] = projectsListing.copy(directories = emptyList())

        val afterDelete = repo.loadInitialDirectories(repo.snapshotState().lastCwd).getOrThrow()
        assertEquals("/home/test", afterDelete.path)
        assertEquals("/home/test", repo.snapshotState().lastCwd)
        assertEquals("/home/test", settings.loadLastCwd(testConfig.host))
    }

    private class RecordingAppStateHandler : AppStateRequestHandler {
        val requests = mutableListOf<Triple<String, String, Map<String, Any?>>>()

        override fun helloJson(): String = """{"type":"app_hello"}"""

        override suspend fun handleRequest(
            requestId: String,
            command: String,
            args: Map<String, Any?>,
        ): String {
            requests.add(Triple(requestId, command, args))
            return """{"type":"app_state_response","requestId":"$requestId","ok":true}"""
        }
    }

    @Test
    fun turnFinishingOnTheVisibleTabIsMarkedReadButOtherTabsStayUnread() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = FakeApiClient(fireClosedOnCancel = false)
        val repo =
            AgentsTermRepository(
                api = api,
                settings = InMemorySettings(connection = testConfig),
                ioDispatcher = dispatcher,
            )
        val visible =
            TabRecord(
                id = "t1",
                title = "Visible",
                agent = AgentKind.Claude,
                cwd = "/home/test",
                status = TabStatus.WORKING,
            )
        val other =
            TabRecord(
                id = "t2",
                title = "Other",
                agent = AgentKind.Claude,
                cwd = "/home/test",
                status = TabStatus.WORKING,
            )

        repo.connect(testConfig)
        val socket = api.sockets[0]
        socket.emitOpen()
        socket.emitEvent(
            WsServerEvent.Snapshot(tabs = listOf(visible, other), activeTabId = "t1"),
        )
        runCurrent()
        assertEquals(emptyList<String>(), api.markReadCalls)

        // The daemon flags every finished turn unread, including the tab on screen.
        socket.emitEvent(
            WsServerEvent.TabUpdated(
                tab = visible.copy(status = TabStatus.DONE, unread = true),
            ),
        )
        runCurrent()
        assertEquals(listOf("t1"), api.markReadCalls)
        assertEquals(0, repo.snapshotState().attentionCount)

        socket.emitEvent(
            WsServerEvent.TabUpdated(
                tab = other.copy(status = TabStatus.DONE, unread = true),
            ),
        )
        runCurrent()
        assertEquals(listOf("t1"), api.markReadCalls)
        assertEquals(1, repo.snapshotState().attentionCount)
    }

    @Test
    fun appStateRequestsAreAnsweredOnTheSocketAndHelloFollowsSnapshot() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = FakeApiClient(fireClosedOnCancel = false)
        val repo =
            AgentsTermRepository(
                api = api,
                settings = InMemorySettings(connection = testConfig),
                ioDispatcher = dispatcher,
            )
        val handler = RecordingAppStateHandler()
        repo.appStateHandler = handler

        repo.connect(testConfig)
        val socket = api.sockets[0]
        socket.emitOpen()
        socket.emitEvent(WsServerEvent.Snapshot(tabs = emptyList()))
        runCurrent()
        assertEquals(listOf("""{"type":"app_hello"}"""), socket.sentTexts)

        val stateBefore = repo.snapshotState()
        socket.emitEvent(
            WsServerEvent.AppStateRequest(
                requestId = "r1",
                command = "logs",
                args = mapOf("limit" to 5.0),
            ),
        )
        runCurrent()
        assertEquals(
            listOf(Triple("r1", "logs", mapOf<String, Any?>("limit" to 5.0))),
            handler.requests,
        )
        assertEquals(
            """{"type":"app_state_response","requestId":"r1","ok":true}""",
            socket.sentTexts.last(),
        )
        // Requests never touch workspace state.
        assertEquals(stateBefore, repo.snapshotState())

        repo.sendAppHello()
        assertEquals(3, socket.sentTexts.size)
    }

    @Test
    fun appStateResponseIsDroppedWhenSocketWasReplaced() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = FakeApiClient(fireClosedOnCancel = false)
        val repo =
            AgentsTermRepository(
                api = api,
                settings = InMemorySettings(connection = testConfig),
                ioDispatcher = dispatcher,
            )
        repo.appStateHandler = RecordingAppStateHandler()

        repo.connect(testConfig)
        val socket1 = api.sockets[0]
        socket1.emitOpen()
        socket1.emitEvent(
            WsServerEvent.AppStateRequest(requestId = "r1", command = "state"),
        )
        // Reconnect before the handler coroutine runs.
        repo.connect(testConfig)
        val socket2 = api.sockets[1]
        socket2.emitOpen()
        runCurrent()

        assertTrue(socket1.sentTexts.isEmpty())
        assertTrue(socket2.sentTexts.isEmpty())
    }

    @Test
    fun appStateRequestDecodesFromDaemonJson() {
        val env =
            decodeWsServerEvent(
                """{"type":"app_state_request","requestId":"abc","command":"logs","args":{"limit":5,"categories":["http"]}}""",
            )
                as WsServerEvent.AppStateRequest
        assertEquals("abc", env.requestId)
        assertEquals("logs", env.command)
        assertEquals(5.0, (env.args as Map<*, *>)["limit"])
        assertEquals(listOf("http"), (env.args as Map<*, *>)["categories"])
    }

    @Test
    fun authFailureStopsReconnectLoopAndIgnoresForegroundResumeUntilRepaired() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = FakeApiClient(fireClosedOnCancel = false)
        val settings = InMemorySettings(connection = testConfig)
        val repo =
            AgentsTermRepository(
                api = api,
                settings = settings,
                ioDispatcher = dispatcher,
            )

        repo.connect(testConfig)
        assertEquals(1, api.sockets.size)

        // Daemon rejects the saved bearer token with HTTP 401
        api.sockets[0].emitClosed("HTTP 401: Unauthorized", httpStatusCode = HTTP_UNAUTHORIZED)
        assertEquals(ConnectionState.AUTH_ERROR, repo.snapshotState().connectionState)
        assertEquals("HTTP 401: Unauthorized", repo.snapshotState().connectionError)

        // Must not spin in a backoff reconnect loop
        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(1, api.sockets.size)
        assertEquals(ConnectionState.AUTH_ERROR, repo.snapshotState().connectionState)

        // Returning to foreground must also not retry the rejected token
        repo.ensureConnectedOnForeground()
        runCurrent()
        assertEquals(1, api.sockets.size)
        assertEquals(ConnectionState.AUTH_ERROR, repo.snapshotState().connectionState)

        // Re-pairing with a fresh token connects cleanly
        val repairedConfig = testConfig.copy(token = "tok_fresh")
        repo.connect(repairedConfig)
        assertEquals(2, api.sockets.size)
        api.sockets[1].emitOpen()
        assertEquals(ConnectionState.CONNECTED, repo.snapshotState().connectionState)
        assertNull(repo.snapshotState().connectionError)
    }

    @Test
    fun backgroundPausesReconnectRetriesUntilForegroundResume() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = FakeApiClient(fireClosedOnCancel = false)
        val settings = InMemorySettings(connection = testConfig)
        val repo =
            AgentsTermRepository(
                api = api,
                settings = settings,
                ioDispatcher = dispatcher,
            )

        repo.connect(testConfig)
        api.sockets[0].emitOpen()
        assertEquals(ConnectionState.CONNECTED, repo.snapshotState().connectionState)

        // App moves to background; active socket is kept until Android aborts it
        repo.onBackground()
        assertFalse(api.sockets[0].cancelled)
        assertEquals(ConnectionState.CONNECTED, repo.snapshotState().connectionState)

        // Android freezes the process and aborts the socket while backgrounded:
        // treat as a clean disconnect (no false ERROR banner) and pause retries.
        api.sockets[0].emitClosed("Software caused connection abort")
        assertEquals(ConnectionState.DISCONNECTED, repo.snapshotState().connectionState)
        assertNull(repo.snapshotState().connectionError)

        // No doomed background reconnect attempts should fire while backgrounded
        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(1, api.sockets.size)

        // Returning to foreground reconnects immediately
        repo.ensureConnectedOnForeground()
        assertEquals(2, api.sockets.size)
        api.sockets[1].emitOpen()
        assertEquals(ConnectionState.CONNECTED, repo.snapshotState().connectionState)
    }

    @Test
    fun backgroundCancelsAlreadyScheduledReconnectTimer() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = FakeApiClient(fireClosedOnCancel = false)
        val settings = InMemorySettings(connection = testConfig)
        val repo =
            AgentsTermRepository(
                api = api,
                settings = settings,
                ioDispatcher = dispatcher,
            )

        repo.connect(testConfig)
        api.sockets[0].emitOpen()
        api.sockets[0].emitClosed("connection lost")
        assertEquals(ConnectionState.ERROR, repo.snapshotState().connectionState)

        // Move to background before the fast 300ms (±25% jitter) retry timer fires
        advanceTimeBy(100L)
        repo.onBackground()

        advanceTimeBy(30_000L)
        runCurrent()
        assertEquals(1, api.sockets.size)

        // Resuming foreground triggers immediate reconnect
        repo.ensureConnectedOnForeground()
        assertEquals(2, api.sockets.size)
    }

    @Test
    fun resolveInitialDirectoryDoesNotRetryOrFallbackOnAuthError() = runTest {
        var attempts = 0
        val result =
            resolveInitialDirectoryListing(
                preferredPath = "/home/ned/projects",
                homeCwd = "/home/ned",
            ) {
                attempts++
                Result.failure(HttpStatusException(HTTP_UNAUTHORIZED, "Invalid bearer token"))
            }

        assertTrue(result.isFailure)
        assertEquals(1, attempts)
    }

    @Test
    fun forbiddenAuthFailureStopsReconnectLoopAndSkipsDirectoryRetries() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = FakeApiClient(fireClosedOnCancel = false)
        val settings = InMemorySettings(connection = testConfig)
        val repo =
            AgentsTermRepository(
                api = api,
                settings = settings,
                ioDispatcher = dispatcher,
            )

        repo.connect(testConfig)
        api.sockets[0].emitClosed("HTTP 403: Forbidden", httpStatusCode = HTTP_FORBIDDEN)
        assertEquals(ConnectionState.AUTH_ERROR, repo.snapshotState().connectionState)

        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(1, api.sockets.size)

        var fsAttempts = 0
        val fsResult =
            resolveInitialDirectoryListing(
                preferredPath = "/home/ned/projects",
                homeCwd = "/home/ned",
            ) {
                fsAttempts++
                Result.failure(HttpStatusException(HTTP_FORBIDDEN, "Forbidden"))
            }
        assertTrue(fsResult.isFailure)
        assertEquals(1, fsAttempts)
    }

    @Test
    fun backgroundSocketFailureLogsWsEventInsteadOfError() {
        val recorder = DebugRecorder()

        recordWebSocketFailure(
            debugRecorder = recorder,
            reason = "Software caused connection abort",
            httpStatusCode = null,
            isInForeground = false,
        )
        recordWebSocketFailure(
            debugRecorder = recorder,
            reason = "Software caused connection abort",
            httpStatusCode = null,
            isInForeground = true,
        )
        recordWebSocketFailure(
            debugRecorder = recorder,
            reason = "HTTP 401: Unauthorized",
            httpStatusCode = HTTP_UNAUTHORIZED,
            isInForeground = false,
        )

        val events = recorder.snapshot()
        assertEquals(3, events.size)
        assertEquals("ws", events[0].category)
        assertEquals("ws_background_closed", events[0].event)
        assertEquals("error", events[1].category)
        assertEquals("ws_failure", events[1].event)
        assertEquals("error", events[2].category)
        assertEquals("ws_failure", events[2].event)
    }

    @Test
    fun repositorySuspendCallsRethrowCancellationWithoutShowingErrorBanner() = runTest {
        val cancellingApi =
            object : AgentsTermApiClient() {
                override suspend fun createTab(
                    config: ConnectionConfig,
                    body: CreateTabRequest,
                ): TabRecord = throw CancellationException("caller cancelled")

                override suspend fun listDirectories(
                    config: ConnectionConfig,
                    path: String?,
                    query: String?,
                    limit: Int?,
                ): FsListResponse = throw CancellationException("caller cancelled")

                override suspend fun getHostHealthDetails(
                    config: ConnectionConfig,
                ): com.appevol.agentsterm.data.HostHealthDetailsResponse =
                    throw CancellationException("caller cancelled")
            }
        val repo =
            AgentsTermRepository(
                api = cancellingApi,
                settings = InMemorySettings(connection = testConfig),
                ioDispatcher = StandardTestDispatcher(testScheduler),
            )

        var createCancelled = false
        try {
            repo.createTab(CreateTabRequest(agent = AgentKind.Agy))
        } catch (_: CancellationException) {
            createCancelled = true
        }
        assertTrue("createTab must propagate CancellationException", createCancelled)
        assertNull(
            "Cancellation must not surface as an error banner",
            repo.snapshotState().bannerMessage,
        )

        var listCancelled = false
        try {
            repo.listDirectories("/home/test")
        } catch (_: CancellationException) {
            listCancelled = true
        }
        assertTrue("listDirectories must propagate CancellationException", listCancelled)

        var healthCancelled = false
        try {
            repo.fetchHostHealthDetails()
        } catch (_: CancellationException) {
            healthCancelled = true
        }
        assertTrue("fetchHostHealthDetails must propagate CancellationException", healthCancelled)
    }

    @Test
    fun emptyTabSkipsLoadingIndicatorAndSyncedTabsUseIncrementalSubscribe() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val httpFetchCounts = mutableMapOf<String, Int>()
        val api =
            object : FakeApiClient(fireClosedOnCancel = false) {
                override suspend fun getTabMessages(
                    config: ConnectionConfig,
                    tabId: String,
                    afterSeq: Long?,
                    before: String?,
                    limit: Int?,
                ): TabMessagesResponse {
                    httpFetchCounts[tabId] = (httpFetchCounts[tabId] ?: 0) + 1
                    return super.getTabMessages(config, tabId, afterSeq, before, limit)
                }
            }
        val repo =
            AgentsTermRepository(
                api = api,
                settings = InMemorySettings(connection = testConfig),
                ioDispatcher = dispatcher,
            )

        val populatedTab =
            TabRecord(
                id = "tab_pop",
                title = "Populated",
                agent = AgentKind.Agy,
                cwd = "/home/test",
                status = TabStatus.DONE,
                lastMessagePreview = "Hello",
                messageCount = 1,
                lastMessageId = "m1",
                seq = 1L,
            )
        val emptyTab =
            TabRecord(
                id = "tab_empty",
                title = "Empty",
                agent = AgentKind.Claude,
                cwd = "/home/test",
                status = TabStatus.IDLE,
            )
        val msg =
            ChatMessage(
                id = "m1",
                tabId = "tab_pop",
                role = MessageRole.ASSISTANT,
                text = "Hello",
                status = MessageStatus.COMPLETE,
            )

        repo.connect(testConfig)
        val sock = api.sockets[0]
        sock.emitOpen()
        sock.emitEvent(
            WsServerEvent.Snapshot(
                tabs = listOf(populatedTab, emptyTab),
                activeTabId = "tab_pop",
                streamEpoch = "ep_1",
            ),
        )
        // Unloaded populated tab sends tab_subscribe(afterSeq=null) and enters loadingTabIds.
        assertTrue("tab_pop" in repo.snapshotState().loadingTabIds)
        val sub1 = sock.sentSubscribes().last()
        assertEquals("tab_pop", sub1.tabId)
        assertNull(sub1.afterSeq)
        sock.emitEvent(
            WsServerEvent.TabSync(
                tabId = "tab_pop",
                mode = TabSyncMode.RESET,
                syncId = sub1.syncId,
                tab = populatedTab,
                messages = listOf(msg),
                seq = 1L,
                streamEpoch = "ep_1",
            ),
        )
        assertFalse("tab_pop" in repo.snapshotState().loadingTabIds)

        // Switching to a known-empty tab sends tab_subscribe(afterSeq=0) and never enters
        // loadingTabIds or issues HTTP GET /messages.
        repo.selectTab("tab_empty")
        assertFalse("tab_empty" in repo.snapshotState().loadingTabIds)
        val subEmpty = sock.sentSubscribes().last()
        assertEquals("tab_empty", subEmpty.tabId)
        assertEquals(0L, subEmpty.afterSeq)
        sock.emitEvent(
            WsServerEvent.TabSync(
                tabId = "tab_empty",
                mode = TabSyncMode.UP_TO_DATE,
                syncId = subEmpty.syncId,
                tab = emptyTab,
                seq = 0L,
                streamEpoch = "ep_1",
            ),
        )
        assertFalse("tab_empty" in repo.snapshotState().loadingTabIds)

        // Subsequent switches between synced tabs send incremental afterSeq and never flash
        // loading.
        repo.selectTab("tab_pop")
        val subPop2 = sock.sentSubscribes().last()
        assertEquals("tab_pop", subPop2.tabId)
        assertEquals(1L, subPop2.afterSeq)
        assertEquals("ep_1", subPop2.streamEpoch)
        sock.emitEvent(
            WsServerEvent.TabSync(
                tabId = "tab_pop",
                mode = TabSyncMode.UP_TO_DATE,
                syncId = subPop2.syncId,
                tab = populatedTab,
                seq = 1L,
                streamEpoch = "ep_1",
            ),
        )
        repo.selectTab("tab_empty")
        runCurrent()
        assertTrue(httpFetchCounts.isEmpty())
        assertTrue(repo.snapshotState().loadingTabIds.isEmpty())
    }

    @Test
    fun createTabAndFirstTabCreatedWsEventNeverShowLoadingSpinner() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val createdTab =
            TabRecord(
                id = "tab_new",
                title = "New Tab",
                agent = AgentKind.Claude,
                cwd = "/home/test",
                status = TabStatus.IDLE,
            )
        var fetchCount = 0
        val api =
            object : FakeApiClient(fireClosedOnCancel = false) {
                override suspend fun createTab(
                    config: ConnectionConfig,
                    body: CreateTabRequest,
                ): TabRecord = createdTab

                override suspend fun getTabMessages(
                    config: ConnectionConfig,
                    tabId: String,
                    afterSeq: Long?,
                    before: String?,
                    limit: Int?,
                ): TabMessagesResponse {
                    fetchCount++
                    return super.getTabMessages(config, tabId, afterSeq, before, limit)
                }
            }
        val repo =
            AgentsTermRepository(
                api = api,
                settings = InMemorySettings(connection = testConfig),
                ioDispatcher = dispatcher,
            )

        repo.connect(testConfig)
        api.sockets[0].emitOpen()
        api.sockets[0].emitEvent(
            WsServerEvent.Snapshot(tabs = emptyList(), streamEpoch = "ep_1"),
        )
        runCurrent()

        // Simulate tab_created WS arriving when workspace had 0 tabs before POST /api/tabs returns.
        api.sockets[0].emitEvent(WsServerEvent.TabCreated(tab = createdTab))
        assertTrue(
            "Fresh empty tab from tab_created must not enter loadingTabIds",
            repo.snapshotState().loadingTabIds.isEmpty(),
        )
        runCurrent()
        assertTrue(repo.snapshotState().loadingTabIds.isEmpty())
        assertEquals(0, fetchCount)

        // Switching back after createTab must not re-fetch or show a loading indicator.
        val res = repo.createTab(CreateTabRequest(agent = AgentKind.Claude, cwd = "/home/test"))
        assertTrue(res.isSuccess)
        repo.selectTab("tab_new")
        runCurrent()
        assertEquals(0, fetchCount)
        assertTrue(repo.snapshotState().loadingTabIds.isEmpty())
    }

    @Test
    fun switchingTabsSupersedesStaleSyncAndReconnectResyncsSmartly() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = FakeApiClient(fireClosedOnCancel = false)
        val repo =
            AgentsTermRepository(
                api = api,
                settings = InMemorySettings(connection = testConfig),
                ioDispatcher = dispatcher,
            )

        val tabA =
            TabRecord(
                id = "tab_a",
                title = "A",
                agent = AgentKind.Agy,
                cwd = "/home/test",
                status = TabStatus.DONE,
                lastMessagePreview = "Msg A",
                messageCount = 1,
                lastMessageId = "ma1",
                seq = 1L,
            )
        val tabB =
            TabRecord(
                id = "tab_b",
                title = "B",
                agent = AgentKind.Agy,
                cwd = "/home/test",
                status = TabStatus.DONE,
                lastMessagePreview = "Msg B",
                messageCount = 1,
                lastMessageId = "mb1",
                seq = 1L,
            )
        val tabEmpty =
            TabRecord(
                id = "tab_empty",
                title = "Empty",
                agent = AgentKind.Claude,
                cwd = "/home/test",
                status = TabStatus.IDLE,
            )
        val msgB =
            ChatMessage(
                id = "mb1",
                tabId = "tab_b",
                role = MessageRole.ASSISTANT,
                text = "Msg B",
                status = MessageStatus.COMPLETE,
            )

        repo.connect(testConfig)
        val sock = api.sockets[0]
        sock.emitOpen()
        sock.emitEvent(
            WsServerEvent.Snapshot(
                tabs = listOf(tabA, tabB, tabEmpty),
                activeTabId = "tab_a",
                streamEpoch = "ep_1",
            ),
        )
        runCurrent()
        assertEquals(setOf("tab_a"), repo.snapshotState().loadingTabIds)
        val subA = sock.sentSubscribes().last()
        assertEquals("tab_a", subA.tabId)

        // Switching to tab_b clears tab_a's loading indicator and supersedes tab_a's pending sync.
        repo.selectTab("tab_b")
        runCurrent()
        assertEquals(setOf("tab_b"), repo.snapshotState().loadingTabIds)
        val subB = sock.sentSubscribes().last()
        assertEquals("tab_b", subB.tabId)

        // Stale tab_sync for tab_a is ignored.
        sock.emitEvent(
            WsServerEvent.TabSync(
                tabId = "tab_a",
                mode = TabSyncMode.RESET,
                syncId = subA.syncId,
                tab = tabA,
                messages = emptyList(),
                seq = 1L,
                streamEpoch = "ep_1",
            ),
        )
        assertEquals(setOf("tab_b"), repo.snapshotState().loadingTabIds)

        sock.emitEvent(
            WsServerEvent.TabSync(
                tabId = "tab_b",
                mode = TabSyncMode.RESET,
                syncId = subB.syncId,
                tab = tabB,
                messages = listOf(msgB),
                seq = 1L,
                streamEpoch = "ep_1",
            ),
        )
        runCurrent()
        assertTrue(repo.snapshotState().loadingTabIds.isEmpty())

        // Reconnect snapshot: cached tab_b re-subscribes silently without spinner,
        // while tab_empty that gained messages while offline DOES show loading when selected.
        val tabEmptyNowPopulated =
            tabEmpty.copy(
                status = TabStatus.DONE,
                lastMessagePreview = "Arrived offline",
                messageCount = 1,
                lastMessageId = "me1",
                seq = 1L,
            )
        sock.emitEvent(
            WsServerEvent.Snapshot(
                tabs = listOf(tabA, tabB, tabEmptyNowPopulated),
                activeTabId = "tab_b",
                streamEpoch = "ep_1",
            ),
        )
        assertFalse(
            "Cached tab_b must refresh silently on reconnect",
            "tab_b" in repo.snapshotState().loadingTabIds,
        )
        val subBReconnect = sock.sentSubscribes().last()
        assertEquals("tab_b", subBReconnect.tabId)
        assertEquals(1L, subBReconnect.afterSeq)
        sock.emitEvent(
            WsServerEvent.TabSync(
                tabId = "tab_b",
                mode = TabSyncMode.UP_TO_DATE,
                syncId = subBReconnect.syncId,
                tab = tabB,
                seq = 1L,
                streamEpoch = "ep_1",
            ),
        )
        runCurrent()

        repo.selectTab("tab_empty")
        assertTrue(
            "Previously empty tab that gained messages offline should show loading until synced",
            "tab_empty" in repo.snapshotState().loadingTabIds,
        )
        val subEmpty = sock.sentSubscribes().last()
        assertEquals("tab_empty", subEmpty.tabId)
        assertNull(subEmpty.afterSeq)
        sock.emitEvent(
            WsServerEvent.TabSync(
                tabId = "tab_empty",
                mode = TabSyncMode.RESET,
                syncId = subEmpty.syncId,
                tab = tabEmptyNowPopulated,
                messages =
                    listOf(
                        ChatMessage(
                            id = "me1",
                            tabId = "tab_empty",
                            role = MessageRole.ASSISTANT,
                            text = "Arrived offline",
                            status = MessageStatus.COMPLETE,
                        ),
                    ),
                seq = 1L,
                streamEpoch = "ep_1",
            ),
        )
        runCurrent()
        assertTrue(repo.snapshotState().loadingTabIds.isEmpty())
        assertEquals("Arrived offline", repo.snapshotState().activeMessages.single().text)
    }

    @Test
    fun hostHealthSubscriptionPausesOnBackgroundResumesOnForegroundAndRefreshesViaDetails() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val api = FakeApiClient()
            val cfg = ConnectionConfig(host = "100.71.219.26", port = 7501, token = "tok")
            val sample =
                HostHealth(
                    cpuPercent = 31.0,
                    cpuCores = 8,
                    loadAvg1m = 1.2,
                    cpuLevel = HostHealthLevel.NORMAL,
                    cpuLevelSince = 1_699_990_000_000L,
                    memoryUsedBytes = 12L * 1024 * 1024 * 1024,
                    memoryTotalBytes = 32L * 1024 * 1024 * 1024,
                    memoryPercent = 37.5,
                    memoryLevel = HostHealthLevel.NORMAL,
                    memoryLevelSince = 1_699_990_000_000L,
                    historyIntervalSecs = 180,
                    historyWindowSecs = 21_600,
                    sampledAt = 1_700_000_000_000L,
                    history = emptyList(),
                )
            api.hostHealthDetailsResponse =
                HostHealthDetailsResponse(
                    health = sample.copy(cpuPercent = 88.0, cpuLevel = HostHealthLevel.ELEVATED),
                    swapUsedBytes = 0L,
                    swapTotalBytes = 0L,
                    diskUsedBytes = 200L * 1024 * 1024 * 1024,
                    diskAvailableBytes = 800L * 1024 * 1024 * 1024,
                    diskTotalBytes = 1000L * 1024 * 1024 * 1024,
                    uptimeSecs = 3600L,
                )

            val repo =
                AgentsTermRepository(
                    api = api,
                    settings = InMemorySettings(connection = cfg),
                    debugRecorder = DebugRecorder(),
                    ioDispatcher = dispatcher,
                )

            repo.connect(cfg)
            val sock1 = api.sockets.single()
            sock1.emitOpen()
            sock1.emitEvent(
                WsServerEvent.Snapshot(
                    server = ServerInfo(version = "1.0.0", hostname = "dev-vm"),
                    hostHealth = sample,
                ),
            )
            runCurrent()
            assertEquals(sample, repo.hostHealth.value)
            assertEquals(emptyList<Boolean>(), sock1.sentHostHealthSubscribes())

            // Opening drawer subscribes; backgrounding unsubscribes; foregrounding re-subscribes.
            repo.setHostHealthSubscribed(true)
            assertEquals(listOf(true), sock1.sentHostHealthSubscribes())

            repo.onBackground()
            assertEquals(listOf(true, false), sock1.sentHostHealthSubscribes())

            repo.ensureConnectedOnForeground()
            assertEquals(listOf(true, false, true), sock1.sentHostHealthSubscribes())

            // Fetching details updates the cached hostHealth flow too.
            val fetched = repo.fetchHostHealthDetails().getOrThrow()
            assertEquals(88.0, fetched.health.cpuPercent, 0.01)
            assertEquals(HostHealthLevel.ELEVATED, repo.hostHealth.value?.cpuLevel)

            // Closing drawer unsubscribes; explicit disconnect clears cached health.
            repo.setHostHealthSubscribed(false)
            assertEquals(listOf(true, false, true, false), sock1.sentHostHealthSubscribes())

            repo.disconnect()
            assertNull(repo.hostHealth.value)
            repo.close()
        }

    @Test
    fun backgroundDisconnectsWebSocketAfterFiveMinutesAndReconnectsOnForeground() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = FakeApiClient(fireClosedOnCancel = false)
        val recorder = DebugRecorder()
        val repo =
            AgentsTermRepository(
                api = api,
                settings = InMemorySettings(connection = testConfig),
                debugRecorder = recorder,
                ioDispatcher = dispatcher,
            )

        try {
            repo.connect(testConfig)
            api.sockets[0].emitOpen()
            assertEquals(ConnectionState.CONNECTED, repo.snapshotState().connectionState)

            repo.onBackground()
            // Still connected throughout the 5-minute grace window.
            advanceTimeBy(DEFAULT_BACKGROUND_DISCONNECT_DELAY_MS - 1L)
            runCurrent()
            assertFalse(api.sockets[0].closed)
            assertEquals(ConnectionState.CONNECTED, repo.snapshotState().connectionState)
            assertEquals(0, api.evictIdleConnectionsCalls)

            // At 5 minutes, socket closes cleanly, idle HTTP pool is evicted, and no retry starts.
            advanceTimeBy(1L)
            runCurrent()
            assertTrue(api.sockets[0].closed)
            assertEquals(ConnectionState.DISCONNECTED, repo.snapshotState().connectionState)
            assertNull(repo.snapshotState().connectionError)
            assertEquals(1, api.evictIdleConnectionsCalls)
            assertTrue(
                recorder.snapshot().any { it.event == "ws_background_disconnected" },
            )

            // Stays silent while remaining in background.
            advanceTimeBy(DEFAULT_BACKGROUND_DISCONNECT_DELAY_MS)
            runCurrent()
            assertEquals(1, api.sockets.size)

            // Returning to foreground reconnects immediately.
            repo.ensureConnectedOnForeground()
            assertEquals(2, api.sockets.size)
            api.sockets[1].emitOpen()
            assertEquals(ConnectionState.CONNECTED, repo.snapshotState().connectionState)
        } finally {
            repo.close()
        }
    }

    @Test
    fun foregroundBeforeBackgroundGraceCancelsDisconnectTimer() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = FakeApiClient(fireClosedOnCancel = false)
        val repo =
            AgentsTermRepository(
                api = api,
                settings = InMemorySettings(connection = testConfig),
                ioDispatcher = dispatcher,
            )

        try {
            repo.connect(testConfig)
            api.sockets[0].emitOpen()

            repo.onBackground()
            advanceTimeBy(60_000L)
            runCurrent()
            assertFalse(api.sockets[0].closed)

            repo.ensureConnectedOnForeground()
            advanceTimeBy(DEFAULT_BACKGROUND_DISCONNECT_DELAY_MS * 2)
            runCurrent()
            assertFalse(api.sockets[0].closed)
            assertEquals(ConnectionState.CONNECTED, repo.snapshotState().connectionState)
            assertEquals(1, api.sockets.size)
        } finally {
            repo.close()
        }
    }

    @Test
    fun backgroundWallClockPastFiveMinutesDisconnectsOnNextFrameAfterSleep() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = FakeApiClient(fireClosedOnCancel = false)
        var nowMs = 1_000_000L
        val repo =
            AgentsTermRepository(
                api = api,
                settings = InMemorySettings(connection = testConfig),
                clockMs = { nowMs },
                ioDispatcher = dispatcher,
            )

        try {
            repo.connect(testConfig)
            api.sockets[0].emitOpen()

            repo.onBackground()
            // Simulate deep CPU sleep where monotonic coroutine delay did not advance,
            // while wall-clock time passed 5 minutes before a frame wakes the process.
            nowMs += DEFAULT_BACKGROUND_DISCONNECT_DELAY_MS
            api.sockets[0].emitEvent(
                WsServerEvent.TabStatus(
                    tabId = "tab_1",
                    status = TabStatus.IDLE,
                ),
            )
            runCurrent()

            assertTrue(api.sockets[0].closed)
            assertEquals(ConnectionState.DISCONNECTED, repo.snapshotState().connectionState)
            assertEquals(1, api.evictIdleConnectionsCalls)
        } finally {
            repo.close()
        }
    }

    @Test
    fun backgroundEventsDoNotMarkReadOrAutoSubscribeWhileInGraceWindow() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val api = FakeApiClient(fireClosedOnCancel = false)
        val repo =
            AgentsTermRepository(
                api = api,
                settings = InMemorySettings(connection = testConfig),
                ioDispatcher = dispatcher,
            )

        try {
            repo.connect(testConfig)
            val sock = api.sockets[0]
            sock.emitOpen()
            val tab1 =
                TabRecord(
                    id = "tab_1",
                    title = "Tab 1",
                    agent = AgentKind.Claude,
                    cwd = "/tmp",
                    status = TabStatus.WORKING,
                    createdAt = 1L,
                    updatedAt = 1L,
                )
            val tab2 =
                TabRecord(
                    id = "tab_2",
                    title = "Tab 2",
                    agent = AgentKind.Claude,
                    cwd = "/tmp",
                    status = TabStatus.IDLE,
                    createdAt = 2L,
                    updatedAt = 2L,
                )
            sock.emitEvent(
                WsServerEvent.Snapshot(
                    tabs = listOf(tab1, tab2),
                    activeTabId = "tab_1",
                    streamEpoch = "ep_1",
                ),
            )
            runCurrent()
            val subscribesBeforeBackground = sock.sentSubscribes().size

            repo.onBackground()
            // Selected tab finishes with unread=true while backgrounded -> must NOT POST markRead.
            sock.emitEvent(
                WsServerEvent.TabUpdated(
                    tab = tab1.copy(status = TabStatus.IDLE, unread = true, updatedAt = 3L),
                ),
            )
            // Selected tab deleted while backgrounded -> must NOT auto-subscribe replacement tab.
            sock.emitEvent(WsServerEvent.TabDeleted(tabId = "tab_1"))
            runCurrent()

            assertEquals(emptyList<String>(), api.markReadCalls)
            assertEquals(subscribesBeforeBackground, sock.sentSubscribes().size)
        } finally {
            repo.close()
        }
    }
}
