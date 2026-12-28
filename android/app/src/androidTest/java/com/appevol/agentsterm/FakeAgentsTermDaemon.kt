package com.appevol.agentsterm

import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.AgentModelOption
import com.appevol.agentsterm.data.AgentModelsResponse
import com.appevol.agentsterm.data.AgentUsageItem
import com.appevol.agentsterm.data.AgentUsageResponse
import com.appevol.agentsterm.data.AgentsTermMoshi
import com.appevol.agentsterm.data.ArtifactCapabilities
import com.appevol.agentsterm.data.AttachmentLimits
import com.appevol.agentsterm.data.AvailableAgentInfo
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ClosedTabsResponse
import com.appevol.agentsterm.data.CreateTabRequest
import com.appevol.agentsterm.data.DaemonRollbackRequest
import com.appevol.agentsterm.data.DaemonSelfUpdateInfo
import com.appevol.agentsterm.data.DaemonUpdatePhase
import com.appevol.agentsterm.data.DaemonUpdateRequest
import com.appevol.agentsterm.data.DaemonUpdateStatus
import com.appevol.agentsterm.data.DebugDumpUploadRequest
import com.appevol.agentsterm.data.DebugDumpUploadResponse
import com.appevol.agentsterm.data.DeleteTabResponse
import com.appevol.agentsterm.data.DeniedAction
import com.appevol.agentsterm.data.FsDirectoryEntry
import com.appevol.agentsterm.data.FsListResponse
import com.appevol.agentsterm.data.InterruptTabRequest
import com.appevol.agentsterm.data.MAX_CLOSED_TABS
import com.appevol.agentsterm.data.MAX_OPEN_TABS
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageSegment
import com.appevol.agentsterm.data.MessageSegmentType
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.ModelThroughput
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.PtyCapabilities
import com.appevol.agentsterm.data.QueueActionResponse
import com.appevol.agentsterm.data.QueuedMessage
import com.appevol.agentsterm.data.ReviveTabResponse
import com.appevol.agentsterm.data.SendMessageRequest
import com.appevol.agentsterm.data.SendMessageResponse
import com.appevol.agentsterm.data.SendStdinRequest
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.ShellMode
import com.appevol.agentsterm.data.SingleTabResponse
import com.appevol.agentsterm.data.SkillsCapabilities
import com.appevol.agentsterm.data.TabMessagesResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.TabSyncMode
import com.appevol.agentsterm.data.TabsResponse
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.ToolCallResponse
import com.appevol.agentsterm.data.ToolCallStatus
import com.appevol.agentsterm.data.UpdateTabRequest
import com.appevol.agentsterm.data.UsageStats
import com.appevol.agentsterm.data.WhenBusy
import com.appevol.agentsterm.data.WsClientMessage
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.decodeAgentsTermJson
import com.appevol.agentsterm.data.encodeAgentsTermJson
import com.appevol.agentsterm.data.isShell
import com.appevol.agentsterm.data.toClosedTabSummary
import com.appevol.agentsterm.updates.EXPECTED_DAEMON_PROTOCOL_VERSION
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.GzipSource
import okio.buffer

/**
 * In-process fake AgentsTerm VM daemon implementing the full HTTP + WebSocket contract expected by
 * the Android client so E2E tests exercise real OkHttp networking, JSON serialization,
 * ViewModel/Repository state management, and Jetpack Compose UI.
 */
class FakeAgentsTermDaemon(
    val token: String = "e2e-test-token",
    val hostname: String = "ci-test-vm",
    initialTabs: List<TabRecord> = emptyList(),
    initialMessages: Map<String, List<ChatMessage>> = emptyMap(),
    initialClosedTabs: List<TabRecord> = emptyList(),
    initialClosedMessages: Map<String, List<ChatMessage>> = emptyMap(),
    extraModelsByAgent: Map<AgentKind, List<AgentModelOption>> = emptyMap(),
    private val agentUsageByType: Map<AgentKind, AgentUsageResponse> = emptyMap(),
    protocolVersion: Int? = EXPECTED_DAEMON_PROTOCOL_VERSION,
    initialBuildHash: String = BuildConfig.EXPECTED_DAEMON_BUILD_HASH,
    initialSelfUpdate: DaemonSelfUpdateInfo? = null,
    private val initialThroughput: List<ModelThroughput> = emptyList(),
) : AutoCloseable {

    companion object {
        const val FAKE_DEFAULT_SYSTEM_PROMPT =
            "You are responding inside AgentsTerm on a mobile screen. Keep formatting concise."
        const val FAKE_DEFAULT_FULL_ACCESS_SYSTEM_PROMPT =
            "$FAKE_DEFAULT_SYSTEM_PROMPT\n\nFull access mode is enabled."
    }

    private val lock = Any()
    private val tabCounter = AtomicInteger(initialTabs.size)
    private val msgCounter = AtomicInteger(100)
    private val executor = Executors.newCachedThreadPool()

    private val streamEpoch = "fake_epoch_${System.nanoTime()}"
    private val messagesByTab =
        initialMessages.mapValues { it.value.toMutableList() }.toMutableMap()
    private val tabSeqById =
        initialTabs
            .associate { it.id to initialMessages[it.id].orEmpty().size.toLong() }
            .toMutableMap()
    private val messageUpdatedSeqByTab =
        initialMessages
            .mapValues { (_, msgs) ->
                msgs.mapIndexed { idx, msg -> msg.id to (idx + 1).toLong() }.toMap().toMutableMap()
            }
            .toMutableMap()
    private val tabs =
        initialTabs
            .map { tab ->
                val msgs = initialMessages[tab.id].orEmpty()
                tab.copy(
                    messageCount = msgs.size,
                    lastMessageId = msgs.lastOrNull()?.id,
                    seq = tabSeqById[tab.id] ?: msgs.size.toLong(),
                )
            }
            .toMutableList()
    private val closedTabs = initialClosedTabs.toMutableList()
    private val closedMessagesByTab =
        initialClosedMessages.mapValues { it.value.toMutableList() }.toMutableMap()
    val recordedStdinByTab: MutableList<Pair<String, SendStdinRequest>> = CopyOnWriteArrayList()

    private val extraRoutes =
        FakeDaemonExtraRoutes(
            lock = lock,
            findTabLocked = { id -> tabs.firstOrNull { it.id == id } },
            allocateNextSeqLocked = { id -> allocateNextSeqLocked(id, msgId = null) },
            broadcast = ::broadcast,
            uploadedDebugDumps = { uploadedDebugDumps.toList() },
            connectedClientCount = { activeSockets.size },
            latestAppHello = ::latestAppHello,
            requestAppCommand = { cmd, argsJson, timeoutMs ->
                requestAppState(cmd, argsJson, timeoutMs)
            },
            jsonResponse = ::jsonResponse,
        )

    fun seedPtyOutput(tabId: String, bytes: ByteArray) = extraRoutes.seedPtyOutput(tabId, bytes)

    fun seedInlineImage(
        tabId: String,
        path: String,
        bytes: ByteArray,
        mimeType: String = "image/png",
        etag: String = "\"fake-${path.hashCode()}\"",
    ) = extraRoutes.seedInlineImage(tabId, path, bytes, mimeType, etag)

    fun recordedPtyInputs(): List<Pair<String, ByteArray>> = extraRoutes.recordedPtyInputs.toList()

    private fun withMessageMetaLocked(tab: TabRecord): TabRecord {
        val msgs = messagesByTab[tab.id].orEmpty()
        val seq = tabSeqById[tab.id] ?: msgs.size.toLong()
        return tab.copy(
            messageCount = msgs.size,
            lastMessageId = msgs.lastOrNull()?.id,
            seq = seq,
        )
    }

    private sealed interface FakeMutationOutcome {
        data class Queued(val queuedMessageId: String) : FakeMutationOutcome

        data class Turn(val userMessageId: String, val assistantMessageId: String) :
            FakeMutationOutcome

        data object Removed : FakeMutationOutcome
    }

    private val mutationDedupByTab =
        mutableMapOf<String, LinkedHashMap<String, FakeMutationOutcome>>()

    private fun recordMutationLocked(
        tabId: String,
        mutationId: String?,
        outcome: FakeMutationOutcome,
    ) {
        val id = mutationId?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val map = mutationDedupByTab.getOrPut(tabId) { LinkedHashMap() }
        map[id] = outcome
        while (map.size > 128) {
            val oldest = map.keys.firstOrNull() ?: break
            map.remove(oldest)
        }
    }

    private fun resolveMutationSendResponseLocked(
        tabId: String,
        mutationId: String?,
    ): SendMessageResponse? {
        val id = mutationId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val outcome = mutationDedupByTab[tabId]?.get(id) ?: return null
        return when (outcome) {
            is FakeMutationOutcome.Turn -> {
                val msgs = messagesByTab[tabId].orEmpty()
                val userMsg = msgs.lastOrNull { it.id == outcome.userMessageId }
                val asstMsg = msgs.lastOrNull { it.id == outcome.assistantMessageId }
                if (userMsg != null && asstMsg != null) {
                    SendMessageResponse(userMessage = userMsg, assistantMessage = asstMsg)
                } else {
                    SendMessageResponse(queued = false)
                }
            }
            is FakeMutationOutcome.Queued -> {
                val tab = tabs.firstOrNull { it.id == tabId }
                val queued = tab?.queuedMessages?.firstOrNull { it.id == outcome.queuedMessageId }
                if (tab != null && queued != null) {
                    SendMessageResponse(queued = true, queuedMessage = queued, tab = tab)
                } else {
                    SendMessageResponse(queued = false)
                }
            }
            FakeMutationOutcome.Removed -> SendMessageResponse(queued = false)
        }
    }

    private val activeSockets = CopyOnWriteArrayList<WebSocket>()
    private val subscribedTabBySocket = ConcurrentHashMap<WebSocket, String>()

    val interruptedTabIds = CopyOnWriteArrayList<String>()
    val markedReadTabIds = CopyOnWriteArrayList<String>()
    val receivedOverrideModes = CopyOnWriteArrayList<PermissionMode>()
    val uploadedDebugDumps = CopyOnWriteArrayList<DebugDumpUploadRequest>()
    val recordedRequests = CopyOnWriteArrayList<String>()
    val recordedDaemonUpdateRequests = CopyOnWriteArrayList<DaemonUpdateRequest>()
    val daemonUpdateCancelCount = AtomicInteger(0)
    val recordedDaemonRollbackRequests = CopyOnWriteArrayList<DaemonRollbackRequest>()
    val webSocketUpgradeCount = AtomicInteger(0)
    val usageFetchCount = AtomicInteger(0)

    private class FetchGate {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
    }

    private val messageFetchGates = ConcurrentHashMap<String, FetchGate>()
    private val wildcardMessageFetchGate = AtomicReference<FetchGate?>(null)
    private val messageFetchCounts = ConcurrentHashMap<String, AtomicInteger>()

    fun tabMessagesFetchCount(tabId: String): Int = messageFetchCounts[tabId]?.get() ?: 0

    fun pauseTabMessagesFetch(tabId: String) {
        messageFetchGates.put(tabId, FetchGate())?.release?.countDown()
    }

    fun pauseAllTabMessagesFetches() {
        wildcardMessageFetchGate.getAndSet(FetchGate())?.release?.countDown()
    }

    fun awaitTabMessagesFetchStarted(tabId: String, timeoutMs: Long = 10_000L): Boolean {
        val gate = messageFetchGates[tabId] ?: wildcardMessageFetchGate.get() ?: return false
        return gate.entered.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    fun releaseTabMessagesFetch(tabId: String) {
        messageFetchGates.remove(tabId)?.release?.countDown()
    }

    fun releaseAllTabMessagesFetches() {
        wildcardMessageFetchGate.getAndSet(null)?.release?.countDown()
        val keys = messageFetchGates.keys.toList()
        for (key in keys) {
            messageFetchGates.remove(key)?.release?.countDown()
        }
    }

    /** Raw text frames the app sent over the WebSocket (app_hello, app_state_response). */
    val receivedAppFrames = CopyOnWriteArrayList<String>()
    private val appStateRequestCounter = AtomicInteger(0)

    @Suppress("UNCHECKED_CAST")
    private fun parseFrame(raw: String): Map<String, Any?> =
        (AgentsTermMoshi.adapter(Any::class.java).fromJson(raw) as? Map<String, Any?>).orEmpty()

    /** `reporter.enabled` from the most recent app_hello frame, or null if none arrived yet. */
    @Suppress("UNCHECKED_CAST")
    fun latestAppHello(): Map<String, Any?>? =
        receivedAppFrames
            .map { parseFrame(it) }
            .lastOrNull { it["type"] == "app_hello" }
            ?.let { it["reporter"] as? Map<String, Any?> }

    /**
     * Sends an app_state_request like the real daemon's broker and waits for the app's response.
     * Returns the parsed app_state_response frame.
     */
    fun requestAppState(
        command: String,
        argsJson: String = "{}",
        timeoutMs: Long = 15_000L,
    ): Map<String, Any?> {
        val requestId = "e2e-req-${appStateRequestCounter.incrementAndGet()}"
        val frame =
            """{"type":"app_state_request","requestId":"$requestId","command":"$command","args":$argsJson}"""
        check(activeSockets.isNotEmpty()) { "No app WebSocket connected" }
        for (ws in activeSockets) ws.send(frame)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            receivedAppFrames
                .map { parseFrame(it) }
                .firstOrNull { it["type"] == "app_state_response" && it["requestId"] == requestId }
                ?.let {
                    return it
                }
            Thread.sleep(50)
        }
        throw AssertionError(
            "App did not answer app_state_request '$command' within ${timeoutMs}ms",
        )
    }

    fun dropAllWebSockets() {
        val snapshot = activeSockets.toList()
        activeSockets.clear()
        subscribedTabBySocket.clear()
        for (ws in snapshot) {
            runCatching { ws.close(1001, "Simulated network drop") }
        }
    }

    @Volatile
    private var serverInfo =
        ServerInfo(
            version = "0.3.0-e2e",
            protocolVersion = protocolVersion ?: 0,
            commit = initialBuildHash.take(7),
            buildHash = initialBuildHash,
            runtime = "rust",
            hostname = hostname,
            tailscaleIp = "127.0.0.1",
            defaultCwd = "/home/ci",
            defaultSystemPrompt = FAKE_DEFAULT_SYSTEM_PROMPT,
            defaultSystemPromptFullAccess = FAKE_DEFAULT_FULL_ACCESS_SYSTEM_PROMPT,
            selfUpdate = initialSelfUpdate ?: DaemonSelfUpdateInfo(),
            attachments =
                AttachmentLimits(
                    maxBytes = 8L * 1024 * 1024,
                    maxPerMessage = 8,
                    mimeTypes = listOf("image/png", "image/jpeg"),
                ),
            artifacts =
                ArtifactCapabilities(
                    maxBytes = 2L * 1024 * 1024,
                    maxPerTab = 50,
                    mimeTypes = listOf("text/html"),
                ),
            skills = SkillsCapabilities(maxPerMessage = 5, maxInstructionBytes = 16 * 1024),
            pty = PtyCapabilities(version = 1, maxCols = 512, maxRows = 256, bufferBytes = 2097152),
            agents =
                listOf(
                    AvailableAgentInfo(
                        type = AgentKind.Agy,
                        name = "Antigravity",
                        label = "Antigravity",
                        description = "Antigravity CLI",
                        binary = "agy",
                        available = true,
                        installCommand =
                            "curl -fsSL https://antigravity.google/cli/install.sh | bash",
                        defaultModel = "gemini-4-neon-high",
                        models =
                            listOf(
                                AgentModelOption(
                                    "gemini-4-neon-high",
                                    "Gemini 4 Neon (High)",
                                    isDefault = true,
                                ),
                                AgentModelOption("gemini-4-neon-xhigh", "Gemini 4 Neon (XHigh)"),
                                AgentModelOption(
                                    "gemini-3.8-flash-high",
                                    "Gemini 3.8 Flash (High)",
                                ),
                            ),
                    ),
                    AvailableAgentInfo(
                        type = AgentKind.Claude,
                        name = "Claude Code",
                        label = "Claude",
                        description = "Claude CLI",
                        binary = "claude",
                        available = true,
                        installCommand = "curl -fsSL https://claude.ai/install.sh | bash",
                        defaultModel = null,
                        models =
                            listOf(
                                AgentModelOption(
                                    "claude-opus-5-5",
                                    "Opus 5.5",
                                    "For complex work and everyday tasks",
                                ),
                                AgentModelOption(
                                    "claude-sonnet-5-5",
                                    "Sonnet 5.5",
                                    "Most efficient for simpler tasks",
                                ),
                                AgentModelOption(
                                    "claude-haiku-5-5",
                                    "Haiku 5.5",
                                    "Fastest for quick answers",
                                ),
                            ) + extraModelsByAgent[AgentKind.Claude].orEmpty(),
                    ),
                    AvailableAgentInfo(
                        type = AgentKind.Codex,
                        name = "Codex",
                        label = "Codex",
                        description = "Codex CLI",
                        binary = "codex",
                        available = true,
                        installCommand = "curl -fsSL https://chatgpt.com/codex/install.sh | sh",
                        defaultModel = "gpt-6-astra",
                        models =
                            listOf(
                                AgentModelOption("gpt-6.2-sol", "GPT-6.2-Sol"),
                                AgentModelOption("gpt-6-astra", "GPT-6-Astra", isDefault = true),
                            ) + extraModelsByAgent[AgentKind.Codex].orEmpty(),
                    ),
                    AvailableAgentInfo(
                        type = AgentKind.Shell,
                        name = "Shell",
                        label = "Shell",
                        description = "Persistent bash",
                        binary = "bash",
                        available = true,
                    ),
                ),
        )

    fun tabModel(tabId: String): String? =
        synchronized(lock) {
            tabs.firstOrNull { it.id == tabId }?.model
        }

    fun tabPermissionMode(tabId: String): PermissionMode? =
        synchronized(lock) {
            tabs.firstOrNull { it.id == tabId }?.permissionMode
        }

    fun hasTab(tabId: String): Boolean = synchronized(lock) { tabs.any { it.id == tabId } }

    fun snapshotTabs(): List<TabRecord> = synchronized(lock) { tabs.toList() }

    fun closedTabIds(): List<String> = synchronized(lock) { closedTabs.map { it.id } }

    fun tabSystemPrompt(tabId: String): String? =
        synchronized(lock) {
            tabs.firstOrNull { it.id == tabId }?.systemPrompt
        }

    /** Simulates a completed assistant turn on [tabId] while the user is viewing another tab. */
    fun completeBackgroundReply(tabId: String, replyText: String) {
        val now = System.currentTimeMillis()
        val (updatedTab, replyMsg) =
            synchronized(lock) {
                val idx = tabs.indexOfFirst { it.id == tabId }
                check(idx >= 0) { "Tab $tabId not found" }
                val msg =
                    ChatMessage(
                        id = "msg_${msgCounter.incrementAndGet()}",
                        tabId = tabId,
                        role = MessageRole.ASSISTANT,
                        text = replyText,
                        status = MessageStatus.COMPLETE,
                        createdAt = now,
                        updatedAt = now,
                    )
                messagesByTab.getOrPut(tabId) { mutableListOf() }.add(msg)
                val next =
                    withMessageMetaLocked(
                        tabs[idx].copy(
                            status = TabStatus.IDLE,
                            statusDetail = null,
                            unread = true,
                            lastMessagePreview = replyText,
                            updatedAt = now,
                        ),
                    )
                tabs[idx] = next
                next to msg
            }
        broadcast(WsServerEvent.MessageCreated(tabId = tabId, message = replyMsg))
        broadcast(WsServerEvent.TabUpdated(tab = updatedTab))
    }

    private val fsListings =
        mutableMapOf(
            "/home/ci" to
                FsListResponse(
                    exists = true,
                    path = "/home/ci",
                    parent = "/home",
                    directories =
                        listOf(
                            FsDirectoryEntry("projects", "/home/ci/projects"),
                            FsDirectoryEntry("scripts", "/home/ci/scripts"),
                        ),
                ),
            "/home/ci/projects" to
                FsListResponse(
                    exists = true,
                    path = "/home/ci/projects",
                    parent = "/home/ci",
                    directories =
                        listOf(
                            FsDirectoryEntry("agents-term", "/home/ci/projects/agents-term"),
                        ),
                ),
            "/home/ci/projects/agents-term" to
                FsListResponse(
                    exists = true,
                    path = "/home/ci/projects/agents-term",
                    parent = "/home/ci/projects",
                    directories = emptyList(),
                ),
            "/home" to
                FsListResponse(
                    exists = true,
                    path = "/home",
                    parent = "/",
                    directories =
                        listOf(
                            FsDirectoryEntry("ci", "/home/ci"),
                        ),
                ),
        )

    fun deleteDirectory(path: String) {
        val normalized = path.trimEnd('/').ifEmpty { "/" }
        synchronized(lock) {
            fsListings.keys
                .filter { it == normalized || it.startsWith("$normalized/") }
                .forEach { fsListings.remove(it) }
            val parent = normalized.substringBeforeLast('/').ifBlank { "/" }
            val parentListing = fsListings[parent]
            if (parentListing != null) {
                fsListings[parent] =
                    parentListing.copy(
                        directories =
                            parentListing.directories.filterNot {
                                it.path.trimEnd('/') == normalized
                            },
                    )
            }
        }
    }

    private val server =
        MockWebServer().apply {
            dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        try {
                            val resp = handleRequest(request)
                            recordedRequests.add("  -> ${resp.status}")
                            resp
                        } catch (t: Throwable) {
                            recordedRequests.add("  -> EXCEPTION: $t")
                            throw t
                        }
                }
        }

    val host: String = "127.0.0.1"
    val port: Int
        get() = server.port

    fun start() {
        server.start(InetAddress.getByName(host), 0)
    }

    fun pairingUri(): String = "agentsterm://connect?host=$host&port=$port&token=$token"

    private fun handleRequest(request: RecordedRequest): MockResponse {
        val path = request.requestUrl?.encodedPath.orEmpty()
        val method = request.method.orEmpty().uppercase()
        recordedRequests.add("$method ${request.path.orEmpty()} (url=${request.requestUrl})")

        if (!isAuthorized(request)) {
            return jsonResponse(401, """{"error":"Invalid bearer token"}""")
        }

        return handleCoreRoute(method, path, request)
            ?: extraRoutes.handleCoreExtraRoute(method, path, request)
            ?: handleAgentModelsRoute(method, path)
            ?: handleAgentUsageRoute(method, path)
            ?: handleAgentInstallRoute(method, path)
            ?: handleTabsCollectionRoute(method, path, request)
            ?: handleClosedTabsRoute(method, path)
            ?: handleToolCallRoute(method, path)
            ?: extraRoutes.handleTabExtraRoute(method, path, request)
            ?: handleTabSubResourceRoute(method, path, request)
            ?: jsonResponse(404, """{"error":"Unknown endpoint $method $path"}""")
    }

    private fun handleCoreRoute(
        method: String,
        path: String,
        request: RecordedRequest,
    ): MockResponse? =
        when {
            path == "/ws" -> handleWebSocketUpgrade()
            method == "GET" && path == "/api/info" ->
                jsonResponse(200, encodeAgentsTermJson(serverInfo))
            path == "/api/daemon/update" -> handleDaemonUpdateRoute(method, request)
            method == "POST" && path == "/api/daemon/rollback" ->
                handleDaemonRollback(request.body.readUtf8())
            method == "GET" && path == "/api/fs" -> handleFsListRoute(request)
            method == "POST" && path == "/api/debug/dumps" -> handleDebugDumpUpload(request)
            else -> null
        }

    private fun handleDaemonUpdateRoute(method: String, request: RecordedRequest): MockResponse =
        when (method) {
            "GET" -> jsonResponse(200, encodeAgentsTermJson(currentUpdateStatus))
            "POST" -> handleStartDaemonUpdate(request.body.readUtf8())
            "DELETE" -> handleCancelDaemonUpdate()
            else -> jsonResponse(405, """{"error":"Method not allowed"}""")
        }

    private fun handleFsListRoute(request: RecordedRequest): MockResponse {
        val requestedPath = request.requestUrl?.queryParameter("path") ?: serverInfo.defaultCwd
        val query = request.requestUrl?.queryParameter("q")?.trim()?.takeIf { it.isNotEmpty() }
        val limit =
            (request.requestUrl?.queryParameter("limit")?.trim()?.toIntOrNull() ?: 50).coerceIn(
                1,
                200,
            )
        val baseListing =
            synchronized(lock) { fsListings[requestedPath] }
                ?: FsListResponse(
                    path = requestedPath,
                    parent = requestedPath.trimEnd('/').substringBeforeLast('/').ifBlank { "/" },
                    directories = emptyList(),
                    exists = false,
                )
        val filtered =
            if (query != null) {
                baseListing.directories.filter { it.name.contains(query, ignoreCase = true) }
            } else {
                baseListing.directories
            }
        val truncated = filtered.size > limit
        val listing =
            baseListing.copy(
                directories = if (truncated) filtered.take(limit) else filtered,
                truncated = truncated,
                totalCount = filtered.size,
            )
        return jsonResponse(200, encodeAgentsTermJson(listing))
    }

    private fun readRequestBodyUtf8(request: RecordedRequest): String =
        if (request.getHeader("Content-Encoding")?.trim().equals("gzip", ignoreCase = true)) {
            GzipSource(request.body).buffer().use { it.readUtf8() }
        } else {
            request.body.readUtf8()
        }

    private fun handleDebugDumpUpload(request: RecordedRequest): MockResponse {
        val req = decodeAgentsTermJson<DebugDumpUploadRequest>(readRequestBodyUtf8(request))
        uploadedDebugDumps.add(req)
        val remoteDir = "/home/ci/.agents-term/debug-dumps/20261124_${req.dumpId}"
        val resp =
            DebugDumpUploadResponse(
                ok = true,
                dumpId = req.dumpId.orEmpty(),
                remoteDir = remoteDir,
                latestSymlink = "/home/ci/.agents-term/debug-dumps/latest",
                files = listOf("summary.md", "meta.json", "state.json", "events.ndjson"),
            )
        return jsonResponse(200, encodeAgentsTermJson(resp))
    }

    private fun handleAgentModelsRoute(method: String, path: String): MockResponse? {
        val agentModelsMatch =
            Regex("^/api/agents/([^/]+)/models$").matchEntire(path) ?: return null
        if (method != "GET") return null
        val agentType = AgentKind.fromWireValue(agentModelsMatch.groupValues[1])
        val found = serverInfo.agents.firstOrNull { it.type == agentType }
        val resp =
            AgentModelsResponse(
                agent = agentType,
                defaultModel = found?.defaultModel,
                models = found?.models.orEmpty(),
            )
        return jsonResponse(200, encodeAgentsTermJson(resp))
    }

    private fun handleAgentInstallRoute(method: String, path: String): MockResponse? {
        val match = Regex("^/api/agents/([^/]+)/install$").matchEntire(path) ?: return null
        if (method != "POST") return jsonResponse(405, """{"error":"Method not allowed"}""")
        val agentType = AgentKind.fromWireValue(match.groupValues[1])
        val label =
            when (agentType) {
                AgentKind.Agy -> "Antigravity"
                AgentKind.Claude -> "Claude"
                AgentKind.Codex -> "Codex"
                AgentKind.Shell,
                is AgentKind.Other ->
                    return jsonResponse(400, """{"error":"Unknown or non-installable agent"}""")
            }
        val now = System.currentTimeMillis()
        val installTab =
            TabRecord(
                id = "tab_${tabCounter.incrementAndGet()}",
                title = "Install · $label",
                agent = AgentKind.Shell,
                cwd = serverInfo.defaultCwd,
                shellMode = ShellMode.PTY,
                status = TabStatus.IDLE,
                createdAt = now,
                updatedAt = now,
            )
        synchronized(lock) {
            if (tabs.size >= MAX_OPEN_TABS) {
                return jsonResponse(409, """{"error":"Open tab limit reached"}""")
            }
            tabs.add(installTab)
            messagesByTab[installTab.id] = mutableListOf()
        }
        broadcast(WsServerEvent.TabCreated(tab = installTab))
        return jsonResponse(200, encodeAgentsTermJson(SingleTabResponse(installTab)))
    }

    private fun handleTabsCollectionRoute(
        method: String,
        path: String,
        request: RecordedRequest,
    ): MockResponse? {
        if (path != "/api/tabs") return null
        return when (method) {
            "GET" -> {
                val response =
                    synchronized(lock) {
                        TabsResponse(
                            tabs = tabs.map(::withMessageMetaLocked),
                            activeTabId = tabs.firstOrNull()?.id,
                            closedTabs = closedTabs.map { it.toClosedTabSummary() },
                        )
                    }
                jsonResponse(200, encodeAgentsTermJson(response))
            }

            "POST" -> handleCreateTab(request.body.readUtf8())

            else -> null
        }
    }

    private fun defaultTabTitle(
        agent: AgentKind,
        shellMode: ShellMode?,
        cwd: String,
    ): String {
        if (agent.isShell && shellMode == ShellMode.PTY) return "Terminal"
        val folder = cwd.trimEnd('/').substringAfterLast('/').ifBlank { cwd }
        val defaultLabel =
            when (agent) {
                AgentKind.Agy -> "Antigravity"
                AgentKind.Claude -> "Claude"
                AgentKind.Codex -> "Codex"
                AgentKind.Shell -> "Shell"
                is AgentKind.Other -> agent.wireValue
            }
        return "$defaultLabel · $folder"
    }

    private fun handleCreateTab(body: String): MockResponse {
        val req = decodeAgentsTermJson<CreateTabRequest>(body)
        val id = "tab_${tabCounter.incrementAndGet()}"
        val agent = req.agent ?: AgentKind.Agy
        val resolvedShellMode = if (agent.isShell) req.shellMode ?: ShellMode.COMMAND else null
        val cwd =
            if (resolvedShellMode == ShellMode.PTY) {
                serverInfo.defaultCwd
            } else {
                req.cwd?.ifBlank { null } ?: serverInfo.defaultCwd
            }
        val now = System.currentTimeMillis()
        val tab =
            TabRecord(
                id = id,
                title =
                    req.title?.ifBlank { null } ?: defaultTabTitle(agent, resolvedShellMode, cwd),
                agent = agent,
                cwd = cwd,
                permissionMode = req.permissionMode ?: PermissionMode.FULL_ACCESS,
                model = req.model?.trim()?.ifEmpty { null },
                systemPrompt =
                    if (agent.isShell) null else req.systemPrompt?.trim()?.ifEmpty { null },
                shellMode = resolvedShellMode,
                status = TabStatus.IDLE,
                createdAt = now,
                updatedAt = now,
            )
        synchronized(lock) {
            if (tabs.size >= MAX_OPEN_TABS) {
                return jsonResponse(409, """{"error":"Open tab limit reached"}""")
            }
            tabs.add(tab)
            messagesByTab[id] = mutableListOf()
        }
        broadcast(WsServerEvent.TabCreated(tab = tab))
        return jsonResponse(200, encodeAgentsTermJson(SingleTabResponse(tab)))
    }

    private fun handleToolCallRoute(method: String, path: String): MockResponse? {
        val toolMatch =
            Regex("^/api/tabs/([^/]+)/messages/([^/]+)/tools/([^/]+)$").matchEntire(path)
                ?: return null
        return if (method == "GET") {
            handleGetToolCallDetails(
                tabId = toolMatch.groupValues[1],
                messageId = toolMatch.groupValues[2],
                toolCallId = toolMatch.groupValues[3],
            )
        } else {
            jsonResponse(405, """{"error":"Method not allowed"}""")
        }
    }

    private fun handleTabSubResourceRoute(
        method: String,
        path: String,
        request: RecordedRequest,
    ): MockResponse? {
        val tabSubMatch =
            Regex(
                    "^/api/tabs/([^/]+)(?:/(messages|interrupt|read|queue|stdin|sign-in)(?:/([^/]+))?)?$",
                )
                .matchEntire(path) ?: return null
        val tabId = tabSubMatch.groupValues[1]
        val subResource = tabSubMatch.groupValues[2]
        val itemId = tabSubMatch.groupValues[3]

        if (subResource.isEmpty()) {
            return when (method) {
                "PATCH" -> handleUpdateTab(tabId, request.body.readUtf8())
                "DELETE" -> handleDeleteTab(tabId)
                else -> jsonResponse(405, """{"error":"Method not allowed"}""")
            }
        }

        return when (subResource) {
            "messages" -> handleTabMessagesRoute(method, tabId, request)
            "queue" -> handleTabQueueRoute(method, tabId, itemId)
            "interrupt" -> handleInterrupt(tabId, request.body.readUtf8())
            "read" -> handleMarkRead(tabId)
            "stdin" ->
                if (method == "POST") handleSendStdin(tabId, request.body.readUtf8())
                else jsonResponse(405, """{"error":"Method not allowed"}""")
            "sign-in" ->
                if (method == "POST") handleSignInTab(tabId)
                else jsonResponse(405, """{"error":"Method not allowed"}""")
            else -> jsonResponse(404, """{"error":"Not found"}""")
        }
    }

    private fun handleTabMessagesRoute(
        method: String,
        tabId: String,
        request: RecordedRequest,
    ): MockResponse =
        when (method) {
            "GET" -> handleGetMessages(tabId, request)
            "POST" -> handleSendMessage(tabId, request.body.readUtf8())
            else -> jsonResponse(405, """{"error":"Method not allowed"}""")
        }

    private fun handleTabQueueRoute(method: String, tabId: String, itemId: String): MockResponse =
        when {
            method != "DELETE" -> jsonResponse(405, """{"error":"Method not allowed"}""")
            itemId.isNotEmpty() -> handleRemoveQueuedMessage(tabId, itemId)
            else -> jsonResponse(404, """{"error":"Not found"}""")
        }

    private fun isAuthorized(request: RecordedRequest): Boolean {
        if (token.isBlank()) return true
        val authHeader = request.getHeader("Authorization")
        return authHeader == "Bearer $token"
    }

    private fun handleWebSocketUpgrade(): MockResponse {
        webSocketUpgradeCount.incrementAndGet()
        return MockResponse()
            .withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        activeSockets.add(webSocket)
                        val snapshot =
                            synchronized(lock) {
                                WsServerEvent.Snapshot(
                                    server = serverInfo,
                                    tabs = tabs.map(::withMessageMetaLocked),
                                    closedTabs = closedTabs.map { it.toClosedTabSummary() },
                                    activeTabId = tabs.firstOrNull()?.id,
                                    streamEpoch = streamEpoch,
                                    throughput = initialThroughput,
                                    ts = System.currentTimeMillis(),
                                )
                            }
                        webSocket.send(encodeAgentsTermJson(snapshot))
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        receivedAppFrames.add(text)
                        handleClientWsFrame(webSocket, text)
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        activeSockets.remove(webSocket)
                        subscribedTabBySocket.remove(webSocket)
                        webSocket.close(1000, null)
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        activeSockets.remove(webSocket)
                        subscribedTabBySocket.remove(webSocket)
                    }

                    override fun onFailure(
                        webSocket: WebSocket,
                        t: Throwable,
                        response: Response?,
                    ) {
                        activeSockets.remove(webSocket)
                        subscribedTabBySocket.remove(webSocket)
                    }
                },
            )
    }

    private fun resolveNextInterruptedByRestart(cur: TabRecord, req: UpdateTabRequest): Boolean =
        when {
            req.interruptedByRestart == false -> false
            req.status == TabStatus.DONE && !cur.agent.isShell -> false
            else -> cur.interruptedByRestart
        }

    private fun validateUpdateTabCwdLocked(
        cur: TabRecord,
        requestedCwd: String?,
    ): MockResponse? {
        if (requestedCwd == null) return null
        if (cur.agent.isShell && cur.shellMode == ShellMode.PTY) {
            return jsonResponse(
                400,
                """{"error":"Interactive PTY tabs always start in the home folder"}""",
            )
        }
        if (requestedCwd == cur.cwd) return null
        if (cur.status == TabStatus.WORKING) {
            return jsonResponse(
                409,
                """{"error":"Cannot change folder while tab is running"}""",
            )
        }
        val hasMessages =
            !messagesByTab[cur.id].isNullOrEmpty() ||
                cur.messageCount > 0 ||
                cur.sessionRef != null ||
                cur.queuedMessages.isNotEmpty()
        return if (hasMessages) {
            jsonResponse(409, """{"error":"Cannot change folder after the first message"}""")
        } else {
            null
        }
    }

    private fun resolveUpdatedTabTitle(
        cur: TabRecord,
        requestedTitle: String?,
        nextCwd: String,
    ): String =
        when {
            requestedTitle != null -> requestedTitle
            nextCwd != cur.cwd && cur.title == defaultTabTitle(cur.agent, cur.shellMode, cur.cwd) ->
                defaultTabTitle(cur.agent, cur.shellMode, nextCwd)
            else -> cur.title
        }

    private fun handleUpdateTab(tabId: String, body: String): MockResponse {
        val req = decodeAgentsTermJson<UpdateTabRequest>(body)
        val updated =
            synchronized(lock) {
                val idx = tabs.indexOfFirst { it.id == tabId }
                if (idx < 0) return jsonResponse(404, """{"error":"Tab not found"}""")
                val cur = tabs[idx]
                val requestedCwd = req.cwd?.trim()?.takeIf { it.isNotEmpty() }
                validateUpdateTabCwdLocked(cur, requestedCwd)?.let {
                    return it
                }
                val nextCwd = requestedCwd ?: cur.cwd
                val nextTitle = resolveUpdatedTabTitle(cur, req.title, nextCwd)
                val reqModel = req.model
                val nextModel =
                    if (reqModel != null) {
                        reqModel.trim().ifEmpty { null }
                    } else {
                        cur.model
                    }
                val reqSystemPrompt = req.systemPrompt
                val nextSystemPrompt =
                    if (reqSystemPrompt != null) {
                        if (cur.agent.isShell) null else reqSystemPrompt.trim().ifEmpty { null }
                    } else {
                        cur.systemPrompt
                    }
                val nextStatus =
                    if (req.status in setOf(TabStatus.DONE, TabStatus.IDLE) && !cur.agent.isShell) {
                        req.status!!
                    } else {
                        cur.status
                    }
                val nextStatusDetail =
                    when {
                        req.status == TabStatus.DONE && !cur.agent.isShell -> "Task finished"
                        req.status == TabStatus.IDLE && !cur.agent.isShell -> null
                        else -> cur.statusDetail
                    }
                val next =
                    cur.copy(
                        title = nextTitle,
                        cwd = nextCwd,
                        permissionMode = req.permissionMode ?: cur.permissionMode,
                        model = nextModel,
                        systemPrompt = nextSystemPrompt,
                        status = nextStatus,
                        statusDetail = nextStatusDetail,
                        pinned = req.pinned ?: cur.pinned,
                        interruptedByRestart = resolveNextInterruptedByRestart(cur, req),
                        updatedAt = System.currentTimeMillis(),
                    )
                tabs[idx] = next
                next
            }
        broadcast(WsServerEvent.TabUpdated(tab = updated))
        return jsonResponse(200, encodeAgentsTermJson(SingleTabResponse(updated)))
    }

    private fun handleAgentUsageRoute(method: String, path: String): MockResponse? {
        val match = Regex("^/api/agents/([^/]+)/usage$").matchEntire(path) ?: return null
        if (method != "GET") return jsonResponse(405, """{"error":"Method not allowed"}""")
        val agentType = AgentKind.fromWireValue(match.groupValues[1])
        usageFetchCount.incrementAndGet()
        val now = System.currentTimeMillis()
        val resp =
            agentUsageByType[agentType]
                ?: AgentUsageResponse(
                    agent = agentType,
                    fetchedAt = now,
                    plan = "Pro",
                    items =
                        listOf(
                            AgentUsageItem(
                                id = "session",
                                label = "5-hour session",
                                subtitle = "All models",
                                remainingPercent = 82.0,
                                usedPercent = 18.0,
                                resetsAtMs = now + 7_200_000L,
                            ),
                        ),
                )
        return jsonResponse(200, encodeAgentsTermJson(resp))
    }

    private fun handleClosedTabsRoute(method: String, path: String): MockResponse? {
        if (path == "/api/tabs/closed") {
            if (method != "GET") return jsonResponse(405, """{"error":"Method not allowed"}""")
            val resp =
                synchronized(lock) {
                    ClosedTabsResponse(closedTabs = closedTabs.map { it.toClosedTabSummary() })
                }
            return jsonResponse(200, encodeAgentsTermJson(resp))
        }
        val reviveMatch =
            Regex("^/api/tabs/closed/([^/]+)/revive$").matchEntire(path) ?: return null
        if (method != "POST") return jsonResponse(405, """{"error":"Method not allowed"}""")
        return handleReviveClosedTab(reviveMatch.groupValues[1])
    }

    private fun handleReviveClosedTab(tabId: String): MockResponse {
        val (revived, restoredMessages) =
            synchronized(lock) {
                if (tabs.size >= MAX_OPEN_TABS) {
                    return jsonResponse(409, """{"error":"Tab limit reached"}""")
                }
                val idx = closedTabs.indexOfFirst { it.id == tabId }
                if (idx < 0) return jsonResponse(404, """{"error":"Closed tab not found"}""")
                val archived = closedTabs.removeAt(idx)
                val restored =
                    archived.copy(
                        status = TabStatus.IDLE,
                        statusDetail = null,
                        pinned = false,
                        closedAt = null,
                        updatedAt = System.currentTimeMillis(),
                    )
                val msgs = closedMessagesByTab.remove(tabId)?.toMutableList() ?: mutableListOf()
                val revivedSeq = (tabSeqById[tabId] ?: 0L).coerceAtLeast(msgs.size.toLong())
                tabSeqById[tabId] = revivedSeq
                messageUpdatedSeqByTab[tabId] =
                    msgs.mapIndexed { idx, m -> m.id to (idx + 1).toLong() }.toMap().toMutableMap()
                val enriched =
                    restored.copy(
                        messageCount = msgs.size,
                        lastMessageId = msgs.lastOrNull()?.id,
                        seq = revivedSeq,
                    )
                tabs.add(enriched)
                messagesByTab[tabId] = msgs
                enriched to msgs.toList()
            }
        broadcast(
            WsServerEvent.TabCreated(tab = revived),
        )
        return jsonResponse(
            200,
            encodeAgentsTermJson(
                ReviveTabResponse(
                    tab = revived,
                    messages = restoredMessages,
                    hasMore = false,
                    totalCount = restoredMessages.size,
                    seq = revived.seq,
                    streamEpoch = streamEpoch,
                ),
            ),
        )
    }

    private fun handleDeleteTab(tabId: String): MockResponse {
        val (archived, prunedIds) =
            synchronized(lock) {
                val idx = tabs.indexOfFirst { it.id == tabId }
                val removed = if (idx >= 0) tabs.removeAt(idx) else null
                val removedMsgs = messagesByTab.remove(tabId)
                if (removed != null) {
                    val now = System.currentTimeMillis()
                    val closed = removed.copy(pinned = false, closedAt = now, updatedAt = now)
                    closedTabs.removeAll { it.id == tabId }
                    closedTabs.add(0, closed)
                    val pruned = mutableListOf<String>()
                    while (closedTabs.size > MAX_CLOSED_TABS) {
                        val dropped = closedTabs.removeAt(closedTabs.lastIndex)
                        pruned.add(dropped.id)
                        closedMessagesByTab.remove(dropped.id)
                    }
                    if (removedMsgs != null) {
                        closedMessagesByTab[tabId] = removedMsgs
                    }
                    closed to pruned
                } else {
                    null to emptyList<String>()
                }
            }
        subscribedTabBySocket.entries.removeIf { it.value == tabId }
        broadcast(
            WsServerEvent.TabDeleted(
                tabId = tabId,
                closedTab = archived?.toClosedTabSummary(),
                prunedTabIds = prunedIds,
            ),
        )
        return jsonResponse(
            200,
            encodeAgentsTermJson(
                DeleteTabResponse(
                    ok = true,
                    closedTab = archived?.toClosedTabSummary(),
                    prunedTabIds = prunedIds,
                ),
            ),
        )
    }

    private fun buildAfterSeqMessagesResponse(
        enrichedTab: TabRecord,
        all: List<ChatMessage>,
        tabSeq: Long,
        updatedSeqs: Map<String, Long>,
        afterSeq: Long,
        limit: Int?,
    ): TabMessagesResponse {
        if (afterSeq == tabSeq) {
            return TabMessagesResponse(
                tab = enrichedTab,
                messages = emptyList(),
                hasMore = false,
                totalCount = all.size,
                incremental = true,
                seq = tabSeq,
                streamEpoch = streamEpoch,
                prevMessageId = all.lastOrNull()?.id,
            )
        }
        if (afterSeq < tabSeq) {
            val firstPos = all.indexOfFirst { (updatedSeqs[it.id] ?: 0L) > afterSeq }
            val maxInc = limit ?: 200
            if (firstPos < 0) {
                return TabMessagesResponse(
                    tab = enrichedTab,
                    messages = emptyList(),
                    hasMore = false,
                    totalCount = all.size,
                    incremental = true,
                    seq = tabSeq,
                    streamEpoch = streamEpoch,
                    prevMessageId = all.lastOrNull()?.id,
                )
            }
            if (all.size - firstPos <= maxInc) {
                return TabMessagesResponse(
                    tab = enrichedTab,
                    messages = all.subList(firstPos, all.size),
                    hasMore = firstPos > 0,
                    totalCount = all.size,
                    incremental = true,
                    seq = tabSeq,
                    streamEpoch = streamEpoch,
                    prevMessageId = if (firstPos > 0) all[firstPos - 1].id else null,
                )
            }
        }
        val pageSize = limit ?: 20
        val start = (all.size - pageSize).coerceAtLeast(0)
        return TabMessagesResponse(
            tab = enrichedTab,
            messages = all.subList(start, all.size),
            hasMore = start > 0,
            totalCount = all.size,
            incremental = false,
            seq = tabSeq,
            streamEpoch = streamEpoch,
        )
    }

    private fun handleGetMessages(tabId: String, request: RecordedRequest): MockResponse {
        messageFetchCounts.computeIfAbsent(tabId) { AtomicInteger(0) }.incrementAndGet()
        val gate = messageFetchGates[tabId] ?: wildcardMessageFetchGate.get()
        if (gate != null) {
            gate.entered.countDown()
            gate.release.await(15, TimeUnit.SECONDS)
        }
        val url = request.requestUrl
        val afterSeq = url?.queryParameter("afterSeq")?.trim()?.toLongOrNull()
        val before = url?.queryParameter("before")?.trim()?.takeIf { it.isNotEmpty() }
        val limit = url?.queryParameter("limit")?.toIntOrNull()?.coerceIn(1, 200)
        val resp =
            synchronized(lock) {
                val tab =
                    tabs.firstOrNull { it.id == tabId }
                        ?: return jsonResponse(404, """{"error":"Tab not found"}""")
                val all = messagesByTab[tabId].orEmpty().toList()
                val enrichedTab = withMessageMetaLocked(tab)
                val tabSeq = enrichedTab.seq
                val updatedSeqs = messageUpdatedSeqByTab[tabId].orEmpty()
                when {
                    afterSeq != null ->
                        buildAfterSeqMessagesResponse(
                            enrichedTab,
                            all,
                            tabSeq,
                            updatedSeqs,
                            afterSeq,
                            limit,
                        )

                    before != null -> {
                        val pos = all.indexOfFirst { it.id == before }
                        if (pos < 0) {
                            TabMessagesResponse(
                                tab = enrichedTab,
                                messages = emptyList(),
                                hasMore = false,
                                totalCount = all.size,
                                incremental = false,
                                seq = tabSeq,
                                streamEpoch = streamEpoch,
                            )
                        } else {
                            val pageSize = limit ?: 20
                            val start = (pos - pageSize).coerceAtLeast(0)
                            TabMessagesResponse(
                                tab = enrichedTab,
                                messages = all.subList(start, pos),
                                hasMore = start > 0,
                                totalCount = all.size,
                                incremental = false,
                                seq = tabSeq,
                                streamEpoch = streamEpoch,
                            )
                        }
                    }

                    limit != null -> {
                        val start = (all.size - limit).coerceAtLeast(0)
                        TabMessagesResponse(
                            tab = enrichedTab,
                            messages = all.subList(start, all.size),
                            artifacts = extraRoutes.artifactsForTabLocked(tabId),
                            hasMore = start > 0,
                            totalCount = all.size,
                            incremental = false,
                            seq = tabSeq,
                            streamEpoch = streamEpoch,
                        )
                    }

                    else ->
                        TabMessagesResponse(
                            tab = enrichedTab,
                            messages = all,
                            artifacts = extraRoutes.artifactsForTabLocked(tabId),
                            hasMore = false,
                            totalCount = all.size,
                            incremental = false,
                            seq = tabSeq,
                            streamEpoch = streamEpoch,
                        )
                }
            }
        return jsonResponse(200, encodeAgentsTermJson(resp))
    }

    private fun handleGetToolCallDetails(
        tabId: String,
        messageId: String,
        toolCallId: String,
    ): MockResponse {
        val toolCall =
            synchronized(lock) {
                if (tabs.none { it.id == tabId }) {
                    return jsonResponse(404, """{"error":"Tab not found"}""")
                }
                messagesByTab[tabId]
                    .orEmpty()
                    .firstOrNull { it.id == messageId }
                    ?.toolCalls
                    ?.firstOrNull { it.id == toolCallId }
            } ?: return jsonResponse(404, """{"error":"Tool call not found"}""")
        return jsonResponse(
            200,
            encodeAgentsTermJson(
                ToolCallResponse(
                    toolCall =
                        toolCall.copy(
                            hasDetails =
                                toolCall.hasDetails ||
                                    !toolCall.inputJson.isNullOrBlank() ||
                                    !toolCall.output.isNullOrBlank(),
                        ),
                ),
            ),
        )
    }

    private fun handleSendMessage(tabId: String, body: String): MockResponse {
        val req = decodeAgentsTermJson<SendMessageRequest>(body)
        req.overridePermissionMode?.let { receivedOverrideModes.add(it) }
        val mutId = req.clientMutationId?.trim()?.takeIf { it.isNotEmpty() }

        val now = System.currentTimeMillis()
        var duplicateResp: SendMessageResponse? = null
        val queuedResult =
            synchronized(lock) {
                val idx = tabs.indexOfFirst { it.id == tabId }
                if (idx < 0) return jsonResponse(404, """{"error":"Tab not found"}""")
                val existing = resolveMutationSendResponseLocked(tabId, mutId)
                if (existing != null) {
                    duplicateResp = existing
                    null
                } else {
                    val cur = tabs[idx]
                    if (cur.status == TabStatus.WORKING) {
                        val item =
                            QueuedMessage(
                                id = "q_${msgCounter.incrementAndGet()}",
                                text = req.text.orEmpty().trim(),
                                overridePermissionMode = req.overridePermissionMode,
                                createdAt = now,
                                clientMutationId = mutId,
                            )
                        val updated =
                            cur.copy(
                                queuedMessages = cur.queuedMessages + item,
                                updatedAt = now,
                            )
                        tabs[idx] = updated
                        recordMutationLocked(tabId, mutId, FakeMutationOutcome.Queued(item.id))
                        Pair(updated, item)
                    } else {
                        null
                    }
                }
            }
        duplicateResp?.let {
            return jsonResponse(200, encodeAgentsTermJson(it))
        }
        if (queuedResult != null) {
            val (updatedTab, item) = queuedResult
            broadcast(WsServerEvent.TabUpdated(tab = updatedTab))
            return jsonResponse(
                200,
                encodeAgentsTermJson(
                    SendMessageResponse(queued = true, queuedMessage = item, tab = updatedTab),
                ),
            )
        }

        val started =
            startTurnInternal(
                tabId = tabId,
                promptText = req.text.orEmpty(),
                mutationIds = listOfNotNull(mutId),
            ) ?: return jsonResponse(404, """{"error":"Tab not found"}""")

        executor.submit {
            emitTurnEvents(
                tab = started.tab,
                userMsg = started.userMsg,
                assistantMsg = started.assistantMsg,
                prompt = started.effectivePrompt,
                overridePermissionMode = req.overridePermissionMode,
            )
        }

        return jsonResponse(
            200,
            encodeAgentsTermJson(
                SendMessageResponse(
                    userMessage = started.userMsg,
                    assistantMessage = started.assistantMsg,
                ),
            ),
        )
    }

    private data class StartedTurn(
        val tab: TabRecord,
        val userMsg: ChatMessage,
        val assistantMsg: ChatMessage,
        val effectivePrompt: String,
    )

    private fun startTurnInternal(
        tabId: String,
        promptText: String,
        mutationIds: List<String> = emptyList(),
    ): StartedTurn? {
        val now = System.currentTimeMillis()
        return synchronized(lock) {
            val idx = tabs.indexOfFirst { it.id == tabId }
            if (idx < 0) return@synchronized null
            val cur = tabs[idx]
            val queuedMutIds = cur.queuedMessages.mapNotNull { it.clientMutationId }
            val allMutIds = (queuedMutIds + mutationIds).distinct()
            val combinedText =
                if (cur.queuedMessages.isNotEmpty()) {
                    (cur.queuedMessages.map { it.text } + promptText.trim())
                        .filter { it.isNotBlank() }
                        .joinToString("\n\n")
                } else {
                    promptText
                }
            val userMsg =
                ChatMessage(
                    id = "msg_${msgCounter.incrementAndGet()}",
                    tabId = tabId,
                    role = MessageRole.USER,
                    text = combinedText,
                    status = MessageStatus.COMPLETE,
                    createdAt = now,
                    updatedAt = now,
                    clientMutationId = allMutIds.firstOrNull(),
                    mergedClientMutationIds =
                        if (allMutIds.size > 1) allMutIds.drop(1) else emptyList(),
                )
            val assistantMsg =
                ChatMessage(
                    id = "msg_${msgCounter.incrementAndGet()}",
                    tabId = tabId,
                    role = MessageRole.ASSISTANT,
                    text = "",
                    status = MessageStatus.STREAMING,
                    createdAt = now + 1,
                    updatedAt = now + 1,
                )
            val msgs = messagesByTab.getOrPut(tabId) { mutableListOf() }
            msgs.add(userMsg)
            msgs.add(assistantMsg)
            for (mid in allMutIds) {
                recordMutationLocked(
                    tabId,
                    mid,
                    FakeMutationOutcome.Turn(userMsg.id, assistantMsg.id),
                )
            }
            val updated =
                cur.copy(
                    status = TabStatus.WORKING,
                    statusDetail = "Processing prompt...",
                    lastMessagePreview = combinedText,
                    queuedMessages = emptyList(),
                    updatedAt = now,
                )
            tabs[idx] = updated
            StartedTurn(updated, userMsg, assistantMsg, combinedText)
        }
    }

    private fun handleRemoveQueuedMessage(tabId: String, queuedId: String): MockResponse {
        val updated =
            synchronized(lock) {
                val idx = tabs.indexOfFirst { it.id == tabId }
                if (idx < 0) return jsonResponse(404, """{"error":"Tab not found"}""")
                val cur = tabs[idx]
                for (q in cur.queuedMessages) {
                    if (q.id == queuedId) {
                        recordMutationLocked(tabId, q.clientMutationId, FakeMutationOutcome.Removed)
                    }
                }
                val next =
                    cur.copy(
                        queuedMessages = cur.queuedMessages.filterNot { it.id == queuedId },
                        updatedAt = System.currentTimeMillis(),
                    )
                tabs[idx] = next
                next
            }
        broadcast(WsServerEvent.TabUpdated(tab = updated))
        return jsonResponse(
            200,
            encodeAgentsTermJson(QueueActionResponse(ok = true, tab = updated)),
        )
    }

    private fun emitFinishTaskTurn(tab: TabRecord, assistantMsg: ChatMessage) {
        val doneText =
            "All done! This task is finished — you can close this tab whenever you're ready."
        broadcast(
            WsServerEvent.MessageDelta(
                tabId = tab.id,
                messageId = assistantMsg.id,
                textDelta = doneText,
            ),
        )
        val completeMsg =
            assistantMsg.copy(
                text = doneText,
                status = MessageStatus.COMPLETE,
                usage = UsageStats(inputTokens = 60L, outputTokens = 20L, durationMs = 200L),
                updatedAt = System.currentTimeMillis(),
            )
        replaceMessage(tab.id, completeMsg)
        val doneTab =
            updateTabState(tab.id, status = TabStatus.DONE, statusDetail = "Task finished")
        broadcast(WsServerEvent.MessageUpdated(tabId = tab.id, message = completeMsg))
        if (doneTab != null) {
            broadcast(WsServerEvent.TabUpdated(tab = doneTab))
        }
    }

    private fun emitTurnEvents(
        tab: TabRecord,
        userMsg: ChatMessage,
        assistantMsg: ChatMessage,
        prompt: String,
        overridePermissionMode: PermissionMode?,
    ) {
        broadcast(WsServerEvent.MessageCreated(tabId = tab.id, message = userMsg))
        broadcast(
            WsServerEvent.MessageCreated(tabId = tab.id, message = assistantMsg),
        )
        broadcast(WsServerEvent.TabUpdated(tab = tab))

        if (prompt.contains("hold_working")) {
            // Stay in working state until client calls POST /api/tabs/:id/interrupt
            return
        }

        if (prompt.contains("finish_task")) {
            emitFinishTaskTurn(tab, assistantMsg)
            return
        }

        if (prompt.contains("simulate_empty_response")) {
            // Reproduces the dump scenario where a daemon finishes a turn with empty text and no
            // error
            val emptyComplete =
                assistantMsg.copy(
                    text = "",
                    status = MessageStatus.COMPLETE,
                    usage = UsageStats(durationMs = 320L),
                    updatedAt = System.currentTimeMillis(),
                )
            replaceMessage(tab.id, emptyComplete)
            val idleTab = updateTabState(tab.id, status = TabStatus.IDLE, statusDetail = null)
            broadcast(
                WsServerEvent.MessageUpdated(tabId = tab.id, message = emptyComplete),
            )
            if (idleTab != null) {
                broadcast(WsServerEvent.TabUpdated(tab = idleTab))
            }
            return
        }

        if (prompt.contains("multi_tool_turn")) {
            val step1 = "Checking repository state first."
            broadcast(
                WsServerEvent.MessageDelta(
                    tabId = tab.id,
                    messageId = assistantMsg.id,
                    textDelta = step1,
                ),
            )
            val tool1 =
                ToolCallItem(
                    id = "tool_${assistantMsg.id}_1",
                    name = "Bash",
                    inputSummary = "Check git status",
                    inputJson =
                        """{"command":"cd ~/projects/agents-term && git status","description":"Check git status"}""",
                    output = "On branch main",
                    status = ToolCallStatus.DONE,
                    durationMs = 110L,
                )
            val tool2 =
                ToolCallItem(
                    id = "tool_${assistantMsg.id}_2",
                    name = "Bash",
                    inputSummary = "git diff --stat",
                    inputJson = """{"command":"cd ~/projects/agents-term && git diff --stat"}""",
                    output = "0 files changed",
                    status = ToolCallStatus.DONE,
                    durationMs = 140L,
                )
            val tool3 =
                ToolCallItem(
                    id = "tool_${assistantMsg.id}_3",
                    name = "Bash",
                    inputSummary = "Run unit tests",
                    inputJson =
                        """{"command":"cd ~/projects/agents-term && pytest","description":"Run unit tests"}""",
                    output = "28 passed",
                    status = ToolCallStatus.DONE,
                    durationMs = 350L,
                )
            for (tc in listOf(tool1, tool2, tool3)) {
                broadcast(
                    WsServerEvent.ToolUpdate(
                        tabId = tab.id,
                        messageId = assistantMsg.id,
                        toolCall =
                            tc.copy(
                                status = ToolCallStatus.RUNNING,
                                output = null,
                                durationMs = null,
                            ),
                    ),
                )
                broadcast(
                    WsServerEvent.ToolUpdate(
                        tabId = tab.id,
                        messageId = assistantMsg.id,
                        toolCall = tc,
                    ),
                )
            }
            val step2 = "All repository checks passed."
            broadcast(
                WsServerEvent.MessageDelta(
                    tabId = tab.id,
                    messageId = assistantMsg.id,
                    textDelta = "\n\n$step2",
                ),
            )
            val completeMsg =
                assistantMsg.copy(
                    text = "$step1\n\n$step2",
                    toolCalls = listOf(tool1, tool2, tool3),
                    segments =
                        listOf(
                            MessageSegment(MessageSegmentType.TEXT, text = step1),
                            MessageSegment(MessageSegmentType.TOOL, toolCallId = tool1.id),
                            MessageSegment(MessageSegmentType.TOOL, toolCallId = tool2.id),
                            MessageSegment(MessageSegmentType.TOOL, toolCallId = tool3.id),
                            MessageSegment(MessageSegmentType.TEXT, text = step2),
                        ),
                    status = MessageStatus.COMPLETE,
                    usage = UsageStats(inputTokens = 210L, outputTokens = 64L, durationMs = 720L),
                    updatedAt = System.currentTimeMillis(),
                )
            replaceMessage(tab.id, completeMsg)
            val idleTab = updateTabState(tab.id, status = TabStatus.IDLE, statusDetail = null)
            broadcast(
                WsServerEvent.MessageUpdated(tabId = tab.id, message = completeMsg),
            )
            if (idleTab != null) {
                broadcast(WsServerEvent.TabUpdated(tab = idleTab))
            }
            return
        }

        if (
            prompt.contains("needs_permission") &&
                overridePermissionMode != PermissionMode.FULL_ACCESS
        ) {
            val blockedMsg =
                assistantMsg.copy(
                    text = "I need permission before running the command.",
                    deniedActions =
                        listOf(
                            DeniedAction(
                                action = "bash",
                                displayName = "Run Shell Command",
                                detail = "gradle test",
                            ),
                        ),
                    status = MessageStatus.COMPLETE,
                    updatedAt = System.currentTimeMillis(),
                )
            val blockedTab =
                updateTabState(
                    tab.id,
                    status = TabStatus.BLOCKED,
                    statusDetail = "Waiting for approval",
                )
            replaceMessage(tab.id, blockedMsg)
            broadcast(
                WsServerEvent.MessageUpdated(tabId = tab.id, message = blockedMsg),
            )
            if (blockedTab != null) {
                broadcast(WsServerEvent.TabUpdated(tab = blockedTab))
            }
            return
        }

        val thinkingText = "Inspecting repository context for: $prompt"
        broadcast(
            WsServerEvent.MessageDelta(
                tabId = tab.id,
                messageId = assistantMsg.id,
                thinkingDelta = thinkingText,
            ),
        )

        val runningTool =
            ToolCallItem(
                id = "tool_${assistantMsg.id}",
                name = "Bash",
                inputSummary = "git status",
                inputJson = """{"command":"git status"}""",
                status = ToolCallStatus.RUNNING,
            )
        broadcast(
            WsServerEvent.ToolUpdate(
                tabId = tab.id,
                messageId = assistantMsg.id,
                toolCall = runningTool,
            ),
        )

        val doneTool =
            runningTool.copy(
                output = "On branch main\nnothing to commit",
                status = ToolCallStatus.DONE,
                durationMs = 120L,
            )
        broadcast(
            WsServerEvent.ToolUpdate(
                tabId = tab.id,
                messageId = assistantMsg.id,
                toolCall = doneTool,
            ),
        )

        val chunk1 =
            if (overridePermissionMode == PermissionMode.FULL_ACCESS) {
                "Full access granted. "
            } else {
                "Repository is clean on "
            }
        val chunk2 =
            if (overridePermissionMode == PermissionMode.FULL_ACCESS) {
                "Command completed successfully."
            } else {
                "main branch."
            }
        val fullText = chunk1 + chunk2

        broadcast(
            WsServerEvent.MessageDelta(
                tabId = tab.id,
                messageId = assistantMsg.id,
                textDelta = chunk1,
            ),
        )
        broadcast(
            WsServerEvent.MessageDelta(
                tabId = tab.id,
                messageId = assistantMsg.id,
                textDelta = chunk2,
            ),
        )

        val completeMsg =
            assistantMsg.copy(
                text = fullText,
                thinking = thinkingText,
                toolCalls = listOf(doneTool),
                status = MessageStatus.COMPLETE,
                usage = UsageStats(inputTokens = 120L, outputTokens = 45L, durationMs = 450L),
                updatedAt = System.currentTimeMillis(),
            )
        replaceMessage(tab.id, completeMsg)
        val idleTab = updateTabState(tab.id, status = TabStatus.IDLE, statusDetail = null)
        broadcast(WsServerEvent.MessageUpdated(tabId = tab.id, message = completeMsg))
        if (idleTab != null) {
            broadcast(WsServerEvent.TabUpdated(tab = idleTab))
        }
    }

    private fun findAlreadyDispatchedInterruptTab(tabId: String, mutId: String?): TabRecord? {
        if (mutId == null) return null
        return synchronized(lock) {
            val outcome = mutationDedupByTab[tabId]?.get(mutId)
            if (outcome is FakeMutationOutcome.Turn || outcome is FakeMutationOutcome.Removed) {
                tabs.firstOrNull { it.id == tabId }
            } else {
                null
            }
        }
    }

    private fun interruptStreamingAssistantMessage(tabId: String): ChatMessage? =
        synchronized(lock) {
            val list = messagesByTab[tabId] ?: return@synchronized null
            val idx = list.indexOfLast {
                it.role == MessageRole.ASSISTANT && it.status == MessageStatus.STREAMING
            }
            if (idx < 0) return@synchronized null
            val updated =
                list[idx].copy(
                    status = MessageStatus.INTERRUPTED,
                    updatedAt = System.currentTimeMillis(),
                )
            list[idx] = updated
            updated
        }

    private fun applyInterruptQueueMutation(
        tabId: String,
        req: InterruptTabRequest,
        mutId: String?,
    ): Triple<String, PermissionMode?, List<String>>? =
        synchronized(lock) {
            val idx = tabs.indexOfFirst { it.id == tabId }
            if (idx < 0) return@synchronized null
            val cur = tabs[idx]
            val draftText = req.text?.trim()?.takeIf { it.isNotEmpty() }
            val alreadyQueued =
                mutId != null && mutationDedupByTab[tabId]?.get(mutId) is FakeMutationOutcome.Queued
            val allQueued =
                if (draftText != null && !alreadyQueued) {
                    val item =
                        QueuedMessage(
                            id = "q_${msgCounter.incrementAndGet()}",
                            text = draftText,
                            overridePermissionMode = req.overridePermissionMode,
                            createdAt = System.currentTimeMillis(),
                            clientMutationId = mutId,
                        )
                    recordMutationLocked(tabId, mutId, FakeMutationOutcome.Queued(item.id))
                    cur.queuedMessages + item
                } else {
                    cur.queuedMessages
                }
            if (req.processQueue == true && allQueued.isNotEmpty()) {
                val combined = allQueued.joinToString("\n\n") { it.text }
                val override = allQueued.mapNotNull { it.overridePermissionMode }.lastOrNull()
                val mutIds = allQueued.mapNotNull { it.clientMutationId }
                tabs[idx] =
                    cur.copy(
                        queuedMessages = emptyList(),
                        updatedAt = System.currentTimeMillis(),
                    )
                Triple(combined, override, mutIds)
            } else {
                tabs[idx] =
                    cur.copy(
                        queuedMessages = allQueued,
                        status = TabStatus.IDLE,
                        statusDetail = null,
                        updatedAt = System.currentTimeMillis(),
                    )
                null
            }
        }

    private fun handleInterrupt(tabId: String, body: String): MockResponse {
        val req =
            if (body.isNotBlank()) {
                runCatching { decodeAgentsTermJson<InterruptTabRequest>(body) }
                    .getOrDefault(InterruptTabRequest())
            } else {
                InterruptTabRequest()
            }
        val mutId = req.clientMutationId?.trim()?.takeIf { it.isNotEmpty() }
        val alreadyDispatched = findAlreadyDispatchedInterruptTab(tabId, mutId)
        if (alreadyDispatched != null) {
            return jsonResponse(
                200,
                encodeAgentsTermJson(QueueActionResponse(ok = true, tab = alreadyDispatched)),
            )
        }
        interruptedTabIds.add(tabId)
        interruptStreamingAssistantMessage(tabId)?.let { interruptedMsg ->
            broadcast(
                WsServerEvent.MessageUpdated(tabId = tabId, message = interruptedMsg),
            )
        }
        val combinedToRun = applyInterruptQueueMutation(tabId, req, mutId)

        if (combinedToRun != null) {
            val (combinedPrompt, overrideMode, mutIds) = combinedToRun
            val started = startTurnInternal(tabId, combinedPrompt, mutationIds = mutIds)
            if (started != null) {
                executor.submit {
                    emitTurnEvents(
                        tab = started.tab,
                        userMsg = started.userMsg,
                        assistantMsg = started.assistantMsg,
                        prompt = started.effectivePrompt,
                        overridePermissionMode = overrideMode,
                    )
                }
                return jsonResponse(
                    200,
                    encodeAgentsTermJson(QueueActionResponse(ok = true, tab = started.tab)),
                )
            }
        }

        val idleTab = synchronized(lock) { tabs.firstOrNull { it.id == tabId } }
        if (idleTab != null) {
            broadcast(WsServerEvent.TabUpdated(tab = idleTab))
        }
        return jsonResponse(
            200,
            encodeAgentsTermJson(QueueActionResponse(ok = true, tab = idleTab)),
        )
    }

    private fun handleSendStdin(tabId: String, body: String): MockResponse {
        val tab =
            synchronized(lock) { tabs.firstOrNull { it.id == tabId } }
                ?: return jsonResponse(404, """{"error":"Tab not found"}""")
        if (tab.agent.isShell && tab.shellMode == ShellMode.PTY) {
            return jsonResponse(
                400,
                """{"error":"Interactive PTY tabs use the PTY WebSocket stream"}""",
            )
        }
        val req =
            if (body.isBlank()) SendStdinRequest() else decodeAgentsTermJson<SendStdinRequest>(body)
        val hasData = !req.data.isNullOrEmpty()
        if (!hasData && req.eof != true) {
            return jsonResponse(400, """{"error":"Provide stdin data or eof: true"}""")
        }
        recordedStdinByTab.add(tabId to req)
        return jsonResponse(200, """{"ok":true}""")
    }

    private fun handleSignInTab(tabId: String): MockResponse {
        val agentTab =
            synchronized(lock) { tabs.firstOrNull { it.id == tabId } }
                ?: return jsonResponse(404, """{"error":"Tab not found"}""")
        if (agentTab.agent.isShell) {
            return jsonResponse(400, """{"error":"This tab has no agent to sign in to"}""")
        }
        val label =
            when (agentTab.agent) {
                AgentKind.Agy -> "Antigravity"
                AgentKind.Claude -> "Claude"
                AgentKind.Codex -> "Codex"
                AgentKind.Shell -> "Shell"
                is AgentKind.Other -> agentTab.agent.wireValue
            }
        val now = System.currentTimeMillis()
        val signInTab =
            TabRecord(
                id = "tab_${tabCounter.incrementAndGet()}",
                title = "Sign in · $label",
                agent = AgentKind.Shell,
                cwd = serverInfo.defaultCwd,
                shellMode = ShellMode.PTY,
                status = TabStatus.IDLE,
                createdAt = now,
                updatedAt = now,
            )
        synchronized(lock) {
            if (tabs.size >= MAX_OPEN_TABS) {
                return jsonResponse(409, """{"error":"Open tab limit reached"}""")
            }
            tabs.add(signInTab)
            messagesByTab[signInTab.id] = mutableListOf()
        }
        broadcast(WsServerEvent.TabCreated(tab = signInTab))
        return jsonResponse(200, encodeAgentsTermJson(SingleTabResponse(signInTab)))
    }

    private fun handleMarkRead(tabId: String): MockResponse {
        markedReadTabIds.add(tabId)
        synchronized(lock) {
            val idx = tabs.indexOfFirst { it.id == tabId }
            if (idx >= 0) {
                tabs[idx] = tabs[idx].copy(unread = false)
            }
        }
        return jsonResponse(200, """{"ok":true}""")
    }

    private fun updateTabState(
        tabId: String,
        status: TabStatus,
        statusDetail: String?,
    ): TabRecord? {
        return synchronized(lock) {
            val idx = tabs.indexOfFirst { it.id == tabId }
            if (idx < 0) return null
            val next =
                withMessageMetaLocked(
                    tabs[idx].copy(
                        status = status,
                        statusDetail = statusDetail,
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
            tabs[idx] = next
            next
        }
    }

    private fun replaceMessage(tabId: String, updated: ChatMessage) {
        synchronized(lock) {
            val list = messagesByTab.getOrPut(tabId) { mutableListOf() }
            val idx = list.indexOfFirst { it.id == updated.id }
            if (idx >= 0) {
                list[idx] = updated
            } else {
                list.add(updated)
            }
            val tabIdx = tabs.indexOfFirst { it.id == tabId }
            if (tabIdx >= 0) {
                tabs[tabIdx] = withMessageMetaLocked(tabs[tabIdx])
            }
        }
    }

    private fun handleClientWsFrame(webSocket: WebSocket, raw: String) {
        val msg = runCatching { decodeAgentsTermJson<WsClientMessage>(raw) }.getOrNull() ?: return
        when (msg) {
            is WsClientMessage.TabSubscribe -> handleTabSubscribe(webSocket, msg)
            is WsClientMessage.TabUnsubscribe -> {
                val target = msg.tabId?.trim()?.takeIf { it.isNotEmpty() }
                if (target == null) {
                    subscribedTabBySocket.remove(webSocket)
                } else {
                    subscribedTabBySocket.remove(webSocket, target)
                }
            }
            is WsClientMessage.AppHello,
            is WsClientMessage.AppStateResponse,
            is WsClientMessage.HostHealthSubscribe,
            is WsClientMessage.PhoneNotesResponse,
            is WsClientMessage.SendStdin -> Unit
        }
    }

    private fun handleTabSubscribe(webSocket: WebSocket, req: WsClientMessage.TabSubscribe) {
        val tabId = req.tabId.trim()
        if (tabId.isEmpty()) return
        val needsPayloadFetch =
            synchronized(lock) {
                val tab = tabs.firstOrNull { it.id == tabId } ?: return
                val tabSeq = withMessageMetaLocked(tab).seq
                val effectiveAfter = if (req.streamEpoch == streamEpoch) req.afterSeq else null
                effectiveAfter != tabSeq
            }
        val gate =
            if (needsPayloadFetch) messageFetchGates[tabId] ?: wildcardMessageFetchGate.get()
            else null
        if (needsPayloadFetch) {
            messageFetchCounts.computeIfAbsent(tabId) { AtomicInteger(0) }.incrementAndGet()
        }
        val deliver = {
            if (gate != null) {
                gate.entered.countDown()
                gate.release.await(15, TimeUnit.SECONDS)
            }
            val syncFrame =
                synchronized(lock) {
                    val tab = tabs.firstOrNull { it.id == tabId } ?: return@synchronized null
                    val all = messagesByTab[tabId].orEmpty().toList()
                    val enrichedTab = withMessageMetaLocked(tab)
                    val tabSeq = enrichedTab.seq
                    val updatedSeqs = messageUpdatedSeqByTab[tabId].orEmpty()
                    val effectiveAfter = if (req.streamEpoch == streamEpoch) req.afterSeq else null
                    val limit = (req.limit ?: 20).coerceIn(1, 200)
                    subscribedTabBySocket[webSocket] = tabId
                    buildTabSyncEvent(
                        tabId = tabId,
                        syncId = req.syncId,
                        enrichedTab = enrichedTab,
                        all = all,
                        tabSeq = tabSeq,
                        updatedSeqs = updatedSeqs,
                        effectiveAfter = effectiveAfter,
                        limit = limit,
                    )
                }
            if (syncFrame != null) {
                webSocket.send(encodeAgentsTermJson(syncFrame))
            }
        }
        if (gate != null) {
            executor.submit(deliver)
        } else {
            deliver()
        }
    }

    private fun buildTabSyncEvent(
        tabId: String,
        syncId: Long,
        enrichedTab: TabRecord,
        all: List<ChatMessage>,
        tabSeq: Long,
        updatedSeqs: Map<String, Long>,
        effectiveAfter: Long?,
        limit: Int,
    ): WsServerEvent.TabSync {
        val artifacts = extraRoutes.artifactsForTabLocked(tabId)
        if (effectiveAfter == tabSeq) {
            return WsServerEvent.TabSync(
                tabId = tabId,
                mode = TabSyncMode.UP_TO_DATE,
                syncId = syncId,
                tab = enrichedTab,
                messages = emptyList(),
                artifacts = emptyList(),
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
                    syncId = syncId,
                    tab = enrichedTab,
                    messages = emptyList(),
                    artifacts = emptyList(),
                    hasMore = false,
                    totalCount = all.size,
                    seq = tabSeq,
                    streamEpoch = streamEpoch,
                    prevMessageId = all.lastOrNull()?.id,
                )
            }
            if (all.size - firstPos <= limit) {
                return WsServerEvent.TabSync(
                    tabId = tabId,
                    mode = TabSyncMode.DELTA,
                    syncId = syncId,
                    tab = enrichedTab,
                    messages = all.subList(firstPos, all.size),
                    artifacts = artifacts,
                    hasMore = firstPos > 0,
                    totalCount = all.size,
                    seq = tabSeq,
                    streamEpoch = streamEpoch,
                    prevMessageId = if (firstPos > 0) all[firstPos - 1].id else null,
                )
            }
        }
        val start = (all.size - limit).coerceAtLeast(0)
        return WsServerEvent.TabSync(
            tabId = tabId,
            mode = TabSyncMode.RESET,
            syncId = syncId,
            tab = enrichedTab,
            messages = all.subList(start, all.size),
            artifacts = artifacts,
            hasMore = start > 0,
            totalCount = all.size,
            seq = tabSeq,
            streamEpoch = streamEpoch,
        )
    }

    private fun allocateNextSeqLocked(targetTabId: String, msgId: String?): Long {
        val nextSeq = (tabSeqById[targetTabId] ?: 0L) + 1L
        tabSeqById[targetTabId] = nextSeq
        if (msgId != null) {
            messageUpdatedSeqByTab.getOrPut(targetTabId) { mutableMapOf() }[msgId] = nextSeq
        }
        return nextSeq
    }

    private fun broadcast(event: WsServerEvent) {
        val targetTabId =
            when (event) {
                is WsServerEvent.MessageCreated -> event.tabId
                is WsServerEvent.MessageDelta -> event.tabId
                is WsServerEvent.ToolUpdate -> event.tabId
                is WsServerEvent.MessageUpdated -> event.tabId
                is WsServerEvent.MessagesTruncated -> event.tabId
                is WsServerEvent.ArtifactCreated -> event.tabId
                is WsServerEvent.ArtifactUpdated -> event.tabId
                else -> null
            }
        val sequenced =
            synchronized(lock) {
                when (event) {
                    is WsServerEvent.MessageCreated ->
                        if (event.seq <= 0L) {
                            event.copy(seq = allocateNextSeqLocked(event.tabId, event.message.id))
                        } else {
                            event
                        }
                    is WsServerEvent.MessageDelta ->
                        if (event.seq <= 0L) {
                            event.copy(seq = allocateNextSeqLocked(event.tabId, event.messageId))
                        } else {
                            event
                        }
                    is WsServerEvent.ToolUpdate ->
                        if (event.seq <= 0L) {
                            event.copy(seq = allocateNextSeqLocked(event.tabId, event.messageId))
                        } else {
                            event
                        }
                    is WsServerEvent.MessageUpdated ->
                        if (event.seq <= 0L) {
                            event.copy(seq = allocateNextSeqLocked(event.tabId, event.message.id))
                        } else {
                            event
                        }
                    is WsServerEvent.MessagesTruncated ->
                        if (event.seq <= 0L) {
                            event.copy(seq = allocateNextSeqLocked(event.tabId, null))
                        } else {
                            event
                        }
                    is WsServerEvent.ArtifactCreated ->
                        if (event.seq <= 0L) {
                            event.copy(seq = allocateNextSeqLocked(event.tabId, null))
                        } else {
                            event
                        }
                    is WsServerEvent.ArtifactUpdated ->
                        if (event.seq <= 0L) {
                            event.copy(seq = allocateNextSeqLocked(event.tabId, null))
                        } else {
                            event
                        }
                    else -> event
                }
            }
        val json = encodeAgentsTermJson(sequenced)
        for (ws in activeSockets) {
            if (targetTabId != null && subscribedTabBySocket[ws] != targetTabId) {
                continue
            }
            ws.send(json)
        }
    }

    @Volatile
    private var currentUpdateStatus: DaemonUpdateStatus =
        DaemonUpdateStatus(
            state = DaemonUpdatePhase.Idle,
            currentBuildHash = initialBuildHash,
            rollbackAvailable = initialSelfUpdate?.rollbackAvailable == true,
            previousBuildHash = initialSelfUpdate?.previousBuildHash,
        )

    private fun handleStartDaemonUpdate(body: String): MockResponse {
        val req = decodeAgentsTermJson<DaemonUpdateRequest>(body)
        recordedDaemonUpdateRequests.add(req)
        val workingIds =
            synchronized(lock) {
                tabs.filter { it.status == TabStatus.WORKING }.map { it.id }
            }
        val oldHash = serverInfo.buildHash.ifBlank { "e2e0000000000000000000000000000000000001" }
        val upgradedHash =
            req.expectedHash?.takeIf { it.isNotBlank() }
                ?: "e2e9999000000000000000000000000000000002"
        if (workingIds.isNotEmpty() && req.whenBusy == WhenBusy.DEFER) {
            val pending =
                DaemonUpdateStatus(
                    state = DaemonUpdatePhase.PendingRestart,
                    targetVersion = req.version,
                    targetBuildHash = upgradedHash,
                    currentBuildHash = oldHash,
                    activeTabIds = workingIds,
                    activeTurnsCount = workingIds.size,
                    whenBusy = WhenBusy.DEFER,
                    detail = "Staged update; waiting for ${workingIds.size} active tab(s)",
                    rollbackAvailable = serverInfo.selfUpdate.rollbackAvailable,
                    previousBuildHash = serverInfo.selfUpdate.previousBuildHash,
                    updatedAt = System.currentTimeMillis(),
                )
            currentUpdateStatus = pending
            broadcast(
                WsServerEvent.DaemonUpdateStatus(
                    update = pending,
                    ts = System.currentTimeMillis(),
                ),
            )
            return jsonResponse(202, encodeAgentsTermJson(pending))
        }

        val restarting =
            DaemonUpdateStatus(
                state = DaemonUpdatePhase.Restarting,
                targetVersion = req.version,
                targetBuildHash = upgradedHash,
                currentBuildHash = oldHash,
                whenBusy = req.whenBusy,
                detail = "Restarting daemon...",
                rollbackAvailable = true,
                previousBuildHash = oldHash,
                updatedAt = System.currentTimeMillis(),
            )
        currentUpdateStatus = restarting
        broadcast(
            WsServerEvent.DaemonUpdateStatus(
                update = restarting,
                ts = System.currentTimeMillis(),
            ),
        )
        scheduleSimulatedUpgradeRestart(oldHash = oldHash, upgradedHash = upgradedHash)
        return jsonResponse(202, encodeAgentsTermJson(restarting))
    }

    private fun scheduleSimulatedUpgradeRestart(oldHash: String, upgradedHash: String) {
        executor.submit {
            Thread.sleep(150)
            serverInfo =
                serverInfo.copy(
                    protocolVersion = EXPECTED_DAEMON_PROTOCOL_VERSION,
                    commit = upgradedHash.take(7),
                    buildHash = upgradedHash,
                    selfUpdate =
                        DaemonSelfUpdateInfo(
                            supported = true,
                            rollbackAvailable = true,
                            previousBuildHash = oldHash,
                            lastError = null,
                        ),
                )
            currentUpdateStatus =
                DaemonUpdateStatus(
                    state = DaemonUpdatePhase.Idle,
                    currentBuildHash = upgradedHash,
                    rollbackAvailable = true,
                    previousBuildHash = oldHash,
                    updatedAt = System.currentTimeMillis(),
                )
            dropAllWebSockets()
        }
    }

    private fun handleCancelDaemonUpdate(): MockResponse {
        daemonUpdateCancelCount.incrementAndGet()
        val idle =
            DaemonUpdateStatus(
                state = DaemonUpdatePhase.Idle,
                currentBuildHash = serverInfo.buildHash,
                rollbackAvailable = serverInfo.selfUpdate.rollbackAvailable,
                previousBuildHash = serverInfo.selfUpdate.previousBuildHash,
                updatedAt = System.currentTimeMillis(),
            )
        currentUpdateStatus = idle
        broadcast(
            WsServerEvent.DaemonUpdateStatus(
                update = idle,
                ts = System.currentTimeMillis(),
            ),
        )
        return jsonResponse(200, encodeAgentsTermJson(idle))
    }

    private fun handleDaemonRollback(body: String): MockResponse {
        val req =
            if (body.isNotBlank()) {
                runCatching { decodeAgentsTermJson<DaemonRollbackRequest>(body) }
                    .getOrDefault(DaemonRollbackRequest())
            } else {
                DaemonRollbackRequest()
            }
        recordedDaemonRollbackRequests.add(req)
        val prevHash =
            serverInfo.selfUpdate.previousBuildHash
                ?: return jsonResponse(404, """{"error":"No previous daemon backup available"}""")
        val restarting =
            DaemonUpdateStatus(
                state = DaemonUpdatePhase.Restarting,
                targetBuildHash = prevHash,
                currentBuildHash = serverInfo.buildHash,
                detail = "Reverting to previous daemon...",
                rollbackAvailable = true,
                previousBuildHash = prevHash,
                updatedAt = System.currentTimeMillis(),
            )
        currentUpdateStatus = restarting
        broadcast(
            WsServerEvent.DaemonUpdateStatus(
                update = restarting,
                ts = System.currentTimeMillis(),
            ),
        )
        executor.submit {
            Thread.sleep(150)
            serverInfo =
                serverInfo.copy(
                    commit = prevHash.take(7),
                    buildHash = prevHash,
                    selfUpdate =
                        DaemonSelfUpdateInfo(
                            supported = true,
                            rollbackAvailable = false,
                            previousBuildHash = null,
                            lastError = null,
                        ),
                )
            currentUpdateStatus =
                DaemonUpdateStatus(
                    state = DaemonUpdatePhase.Idle,
                    currentBuildHash = prevHash,
                    rollbackAvailable = false,
                    previousBuildHash = null,
                    updatedAt = System.currentTimeMillis(),
                )
            dropAllWebSockets()
        }
        return jsonResponse(202, encodeAgentsTermJson(restarting))
    }

    private fun jsonResponse(code: Int, body: String): MockResponse =
        MockResponse()
            .setResponseCode(code)
            .addHeader("Content-Type", "application/json; charset=utf-8")
            .addHeader("Connection", "close")
            .setBody(body)

    override fun close() {
        releaseAllTabMessagesFetches()
        for (ws in activeSockets) {
            runCatching { ws.close(1000, "test finished") }
        }
        activeSockets.clear()
        executor.shutdownNow()
        runCatching { server.shutdown() }
    }
}
