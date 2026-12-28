package com.appevol.agentsterm.benchmark

import android.app.Application
import com.appevol.agentsterm.connect.SshProfile
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.CreateTabRequest
import com.appevol.agentsterm.data.DebugDumpUploadResponse
import com.appevol.agentsterm.data.FsListResponse
import com.appevol.agentsterm.data.MAX_OPEN_TABS
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.PtyServerControl
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.TabMessagesResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.TabSyncMode
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.WorkspaceState
import com.appevol.agentsterm.data.WsClientMessage
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.decodeAgentsTermJson
import com.appevol.agentsterm.data.encodeAgentsTermJson
import com.appevol.agentsterm.debug.DebugDumpUploadState
import com.appevol.agentsterm.debug.DebugSharingSettings
import com.appevol.agentsterm.di.AppContainer
import com.appevol.agentsterm.di.DefaultAppContainer
import com.appevol.agentsterm.storage.AppSettings
import com.appevol.agentsterm.storage.CachedAppUpdateState
import com.appevol.agentsterm.sync.AgentsTermApiClient
import com.appevol.agentsterm.sync.AgentsTermRepository
import com.appevol.agentsterm.terminal.PtyConnectRequest
import com.appevol.agentsterm.terminal.PtySessionManager
import com.appevol.agentsterm.terminal.PtySocketClient
import com.appevol.agentsterm.ui.theme.AppThemeId
import com.appevol.agentsterm.ui.theme.PtyTheme
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.delay
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

internal val BENCHMARK_CONNECTION_CONFIG =
    ConnectionConfig(host = "127.0.0.1", port = 7501, token = "benchmark")

private const val BENCHMARK_STREAM_EPOCH = "benchmark-epoch"
private const val PTY_SEQ_HEADER_BYTES = 8
private const val DEFAULT_LIST_DIRECTORIES_DELAY_MS = 120L
private const val DEFAULT_CREATE_TAB_DELAY_MS = 20L
private const val DEFAULT_BENCHMARK_FS_LIST_LIMIT = 50
private const val MAX_BENCHMARK_FS_LIST_LIMIT = 200
private const val BASE_CREATED_TAB_TIMESTAMP_MS = 1_764_375_000_000L

/**
 * Benchmark-only [AppContainer] (compiled exclusively into `benchmark` / `benchmarkProfile` builds)
 * that drives the real [AgentsTermRepository] WebSocket/delta-buffer pipeline and real
 * [PtySessionManager] VT binary-frame pipeline completely offline, without adding any benchmark
 * hooks to production code in `src/main`.
 */
internal class BenchmarkAppContainer(
    application: Application,
    initialWorkspace: WorkspaceState,
    initialPtyBytesByTab: Map<String, ByteArray>,
    private val deltaFlushIntervalMs: Long,
    initialTheme: AppThemeId = AppThemeId.MIDNIGHT,
) : AppContainer by DefaultAppContainer(application) {

    override val autoStartSideEffects: Boolean = false

    private val benchmarkSettings: InMemoryBenchmarkSettings =
        InMemoryBenchmarkSettings(
            initialConfig = BENCHMARK_CONNECTION_CONFIG,
            initialSelectedTabId = initialWorkspace.selectedTabId,
            initialLastCwd =
                initialWorkspace.lastCwd
                    ?: initialWorkspace.serverInfo?.defaultCwd
                    ?: BenchmarkWorkloads.BENCHMARK_DEFAULT_CWD,
            initialTheme = initialTheme,
        )

    override val settings: AppSettings
        get() = benchmarkSettings

    val offlineApi: OfflineBenchmarkApiClient = OfflineBenchmarkApiClient(initialWorkspace)

    override val api: AgentsTermApiClient
        get() = offlineApi

    val offlinePtyClient: OfflineBenchmarkPtySocketClient =
        OfflineBenchmarkPtySocketClient(initialPtyBytesByTab)

    override val ptySocketClient: PtySocketClient
        get() = offlinePtyClient

    fun resetOfflineState() {
        offlineApi.resetToInitialWorkspace()
        benchmarkSettings.reset()
    }

    override fun createRepository(onOperationalError: (String) -> Unit): AgentsTermRepository =
        AgentsTermRepository(
            api = offlineApi,
            settings = settings,
            debugRecorder = debugRecorder,
            onOperationalError = onOperationalError,
            deltaFlushIntervalMs = deltaFlushIntervalMs,
            clockMs = clockMs,
            ioDispatcher = ioDispatcher,
        )

    override fun createPtySessionManager(): PtySessionManager =
        PtySessionManager(
            socketClient = offlinePtyClient,
            debugRecorder = debugRecorder,
        )
}

internal class OfflineBenchmarkApiClient(
    private val initialWorkspace: WorkspaceState,
    private val listDirectoriesDelayMs: Long = DEFAULT_LIST_DIRECTORIES_DELAY_MS,
    private val createTabDelayMs: Long = DEFAULT_CREATE_TAB_DELAY_MS,
) : AgentsTermApiClient() {
    private val lock = Any()
    private val initialTabIds = initialWorkspace.tabs.mapTo(LinkedHashSet()) { it.id }
    private val tabsById = initialWorkspace.tabs.associateByTo(LinkedHashMap()) { it.id }
    private val messagesByTab =
        initialWorkspace.messagesByTab.mapValuesTo(LinkedHashMap()) { (_, msgs) ->
            msgs.toMutableList()
        }
    private val artifactsByTab =
        initialWorkspace.artifactsByTab.mapValuesTo(LinkedHashMap()) { (_, arts) ->
            arts.toMutableList()
        }
    private val seqByTab =
        initialWorkspace.tabs.associateTo(LinkedHashMap()) { tab ->
            val msgCount = initialWorkspace.messagesByTab[tab.id]?.size?.toLong() ?: 0L
            tab.id to maxOf(tab.seq, msgCount, 1L)
        }
    private var createdTabCounter = 0

    @Volatile private var activeOnOpen: (() -> Unit)? = null
    @Volatile private var activeOnEvent: ((WsServerEvent) -> Unit)? = null

    /**
     * Restores seeded tabs, transcripts, and counters so repeated benchmark iterations start clean.
     */
    fun resetToInitialWorkspace() {
        synchronized(lock) {
            tabsById.clear()
            initialWorkspace.tabs.associateByTo(tabsById) { it.id }
            messagesByTab.clear()
            initialWorkspace.messagesByTab.mapValuesTo(messagesByTab) { (_, msgs) ->
                msgs.toMutableList()
            }
            artifactsByTab.clear()
            initialWorkspace.artifactsByTab.mapValuesTo(artifactsByTab) { (_, arts) ->
                arts.toMutableList()
            }
            seqByTab.clear()
            initialWorkspace.tabs.associateTo(seqByTab) { tab ->
                val msgCount = initialWorkspace.messagesByTab[tab.id]?.size?.toLong() ?: 0L
                tab.id to maxOf(tab.seq, msgCount, 1L)
            }
            createdTabCounter = 0
        }
    }

    override fun openWebSocket(
        config: ConnectionConfig,
        onOpen: () -> Unit,
        onEvent: (WsServerEvent) -> Unit,
        onClosed: (reason: String?, httpStatusCode: Int?) -> Unit,
    ): WebSocket {
        activeOnOpen = onOpen
        activeOnEvent = onEvent
        return OfflineLoopbackWebSocket(
            url = config.wsUrl(),
            onTextSent = { text -> handleClientFrame(text, onEvent) },
        )
    }

    /**
     * Delivers the initial `snapshot` synchronously once the repository has attached the socket.
     */
    fun deliverInitialSnapshot() {
        val onOpen = activeOnOpen ?: return
        val onEvent = activeOnEvent ?: return
        val snapshot =
            synchronized(lock) {
                WsServerEvent.Snapshot(
                    tabs = tabsById.values.map { it.copy(seq = seqByTab[it.id] ?: 1L) },
                    activeTabId = initialWorkspace.selectedTabId,
                    server = initialWorkspace.serverInfo ?: ServerInfo(),
                    streamEpoch = BENCHMARK_STREAM_EPOCH,
                )
            }
        onOpen()
        onEvent(snapshot)
    }

    /** Emits a synthetic WebSocket event through the repository's real live event pipeline. */
    fun emitEvent(event: WsServerEvent) {
        val onEvent = activeOnEvent ?: return
        val sequenced = synchronized(lock) { recordAndSequenceLocked(event) }
        onEvent(sequenced)
    }

    override suspend fun getInfo(config: ConnectionConfig, refresh: Boolean): ServerInfo =
        initialWorkspace.serverInfo ?: ServerInfo()

    override suspend fun markRead(config: ConnectionConfig, tabId: String) = Unit

    override suspend fun listDirectories(
        config: ConnectionConfig,
        path: String?,
        query: String?,
        limit: Int?,
    ): FsListResponse {
        if (listDirectoriesDelayMs > 0L) {
            delay(listDirectoriesDelayMs)
        }
        val defaultPath =
            initialWorkspace.serverInfo?.defaultCwd?.takeIf { it.isNotBlank() }
                ?: BenchmarkWorkloads.BENCHMARK_DEFAULT_CWD
        val rawPath = path?.trim()?.takeIf { it.isNotEmpty() } ?: defaultPath
        val resolvedPath = if (rawPath == "/") "/" else rawPath.trimEnd('/')
        val parent =
            if (resolvedPath == "/") {
                null
            } else {
                resolvedPath.substringBeforeLast('/', missingDelimiterValue = "").ifEmpty { "/" }
            }
        val allEntries = BenchmarkWorkloads.workspaceDirectoryEntries(resolvedPath)
        val filterQuery = query?.trim()?.takeIf { it.isNotEmpty() }
        val filtered =
            if (filterQuery == null) {
                allEntries
            } else {
                allEntries.filter { it.name.contains(filterQuery, ignoreCase = true) }
            }
        val totalCount = filtered.size
        val effectiveLimit =
            (limit ?: DEFAULT_BENCHMARK_FS_LIST_LIMIT).coerceIn(1, MAX_BENCHMARK_FS_LIST_LIMIT)
        val truncated = totalCount > effectiveLimit
        val directories = if (truncated) filtered.take(effectiveLimit) else filtered
        return FsListResponse(
            path = resolvedPath,
            parent = parent,
            directories = directories,
            exists = true,
            truncated = truncated,
            totalCount = totalCount,
        )
    }

    override suspend fun createTab(config: ConnectionConfig, body: CreateTabRequest): TabRecord {
        if (createTabDelayMs > 0L) {
            delay(createTabDelayMs)
        }
        val (created, evictedTabId) =
            synchronized(lock) {
                val index = ++createdTabCounter
                val id = "bench-tab-created-$index"
                val agent = body.agent ?: AgentKind.Agy
                val cwd =
                    body.cwd?.trim()?.takeIf { it.isNotEmpty() }
                        ?: initialWorkspace.serverInfo?.defaultCwd?.takeIf { it.isNotBlank() }
                        ?: BenchmarkWorkloads.BENCHMARK_DEFAULT_CWD
                val title =
                    body.title?.trim()?.takeIf { it.isNotEmpty() }
                        ?: cwd.trimEnd('/').substringAfterLast('/').takeIf { it.isNotEmpty() }
                        ?: agent.wireValue
                val nowMs = BASE_CREATED_TAB_TIMESTAMP_MS + index * 1_000L
                val tab =
                    TabRecord(
                        id = id,
                        title = title,
                        agent = agent,
                        cwd = cwd,
                        permissionMode = body.permissionMode ?: PermissionMode.FULL_ACCESS,
                        model = body.model,
                        systemPrompt = body.systemPrompt,
                        shellMode = body.shellMode,
                        status = TabStatus.IDLE,
                        createdAt = nowMs,
                        updatedAt = nowMs,
                        seq = 0L,
                        attachedNoteIds = body.attachedNoteIds.orEmpty(),
                    )
                // Keep at most MAX_OPEN_TABS - 1 open tabs after insertion so UI/repository
                // `canCreateTab` (`tabs.size < MAX_OPEN_TABS`) stays true across unbounded creates.
                var evicted: String? = null
                if (tabsById.size >= MAX_OPEN_TABS - 1) {
                    evicted = tabsById.keys.firstOrNull { it !in initialTabIds }
                    if (evicted != null) {
                        tabsById.remove(evicted)
                        messagesByTab.remove(evicted)
                        artifactsByTab.remove(evicted)
                        seqByTab.remove(evicted)
                    }
                }
                tabsById[tab.id] = tab
                messagesByTab[tab.id] = mutableListOf()
                artifactsByTab[tab.id] = mutableListOf()
                seqByTab[tab.id] = 0L
                tab to evicted
            }
        val onEvent = activeOnEvent
        if (evictedTabId != null) {
            onEvent?.invoke(WsServerEvent.TabDeleted(tabId = evictedTabId))
        }
        onEvent?.invoke(WsServerEvent.TabCreated(tab = created))
        return created
    }

    override suspend fun getTabMessages(
        config: ConnectionConfig,
        tabId: String,
        afterSeq: Long?,
        before: String?,
        limit: Int?,
    ): TabMessagesResponse =
        synchronized(lock) {
            val tab = tabsById[tabId] ?: TabRecord(id = tabId)
            val msgs = messagesByTab[tabId].orEmpty().toList()
            val arts = artifactsByTab[tabId].orEmpty().toList()
            val seq = seqByTab[tabId] ?: 1L
            TabMessagesResponse(
                tab = tab.copy(seq = seq),
                messages = msgs,
                artifacts = arts,
                hasMore = false,
                totalCount = msgs.size,
                incremental = false,
                seq = seq,
                streamEpoch = BENCHMARK_STREAM_EPOCH,
            )
        }

    override suspend fun getToolCallDetails(
        config: ConnectionConfig,
        tabId: String,
        messageId: String,
        toolCallId: String,
    ): ToolCallItem =
        synchronized(lock) {
            messagesByTab[tabId]
                ?.firstOrNull { it.id == messageId }
                ?.toolCalls
                ?.firstOrNull { it.id == toolCallId }
        } ?: ToolCallItem(id = toolCallId, name = "tool")

    private fun handleClientFrame(text: String, onEvent: (WsServerEvent) -> Unit) {
        val parsed = runCatching { decodeAgentsTermJson<WsClientMessage>(text) }.getOrNull()
        if (parsed !is WsClientMessage.TabSubscribe) return
        val tabId = parsed.tabId
        val syncEvent =
            synchronized(lock) {
                val tab = tabsById[tabId] ?: return
                val seq = seqByTab[tabId] ?: 1L
                val upToDate =
                    parsed.afterSeq != null &&
                        parsed.afterSeq == seq &&
                        parsed.streamEpoch == BENCHMARK_STREAM_EPOCH
                if (upToDate) {
                    WsServerEvent.TabSync(
                        tabId = tabId,
                        tab = tab.copy(seq = seq),
                        mode = TabSyncMode.UP_TO_DATE,
                        seq = seq,
                        streamEpoch = BENCHMARK_STREAM_EPOCH,
                        syncId = parsed.syncId,
                    )
                } else {
                    val msgs = messagesByTab[tabId].orEmpty().toList()
                    val arts = artifactsByTab[tabId].orEmpty().toList()
                    WsServerEvent.TabSync(
                        tabId = tabId,
                        tab = tab.copy(seq = seq),
                        mode = TabSyncMode.RESET,
                        messages = msgs,
                        artifacts = arts,
                        hasMore = false,
                        totalCount = msgs.size,
                        seq = seq,
                        streamEpoch = BENCHMARK_STREAM_EPOCH,
                        syncId = parsed.syncId,
                    )
                }
            }
        onEvent(syncEvent)
    }

    private fun recordAndSequenceLocked(event: WsServerEvent): WsServerEvent =
        when (event) {
            is WsServerEvent.MessageCreated -> {
                val nextSeq = nextSeqLocked(event.tabId)
                val list = messagesByTab.getOrPut(event.tabId) { mutableListOf() }
                val idx = list.indexOfFirst { it.id == event.message.id }
                if (idx >= 0) list[idx] = event.message else list.add(event.message)
                event.copy(seq = nextSeq)
            }
            is WsServerEvent.MessageDelta -> event.copy(seq = nextSeqLocked(event.tabId))
            is WsServerEvent.ToolUpdate -> event.copy(seq = nextSeqLocked(event.tabId))
            is WsServerEvent.MessageUpdated -> {
                val nextSeq = nextSeqLocked(event.tabId)
                val list = messagesByTab.getOrPut(event.tabId) { mutableListOf() }
                val idx = list.indexOfFirst { it.id == event.message.id }
                if (idx >= 0) list[idx] = event.message else list.add(event.message)
                event.copy(seq = nextSeq)
            }
            is WsServerEvent.MessagesTruncated -> {
                val nextSeq = nextSeqLocked(event.tabId)
                val list = messagesByTab.getOrPut(event.tabId) { mutableListOf() }
                val cut = list.indexOfFirst { it.id == event.fromMessageId }
                if (cut >= 0) {
                    list.subList(cut, list.size).clear()
                } else {
                    list.clear()
                }
                event.copy(seq = nextSeq)
            }
            is WsServerEvent.ArtifactCreated -> {
                val tabId = event.tabId.ifBlank { event.artifact.tabId }
                event.copy(seq = nextSeqLocked(tabId))
            }
            is WsServerEvent.ArtifactUpdated -> {
                val tabId = event.tabId.ifBlank { event.artifact.tabId }
                event.copy(seq = nextSeqLocked(tabId))
            }
            is WsServerEvent.TabUpdated -> {
                tabsById[event.tab.id] = event.tab
                event
            }
            else -> event
        }

    private fun nextSeqLocked(tabId: String): Long {
        val next = (seqByTab[tabId] ?: 1L) + 1L
        seqByTab[tabId] = next
        return next
    }
}

internal class OfflineBenchmarkPtySocketClient(
    private val initialBytesByTab: Map<String, ByteArray>,
) : PtySocketClient {
    private class ActivePtyChannel(
        val socket: WebSocket,
        val listener: WebSocketListener,
        var nextSeq: Long,
    )

    private val channels = ConcurrentHashMap<String, ActivePtyChannel>()

    override fun openPtySocket(request: PtyConnectRequest, listener: WebSocketListener): WebSocket {
        val url = "ws://${request.config.host}:${request.config.port}/api/tabs/${request.tabId}/pty"
        val socket = OfflineLoopbackWebSocket(url = url)
        val initialBytes = initialBytesByTab[request.tabId] ?: ByteArray(0)
        val initialSeq = initialBytes.size.toLong()
        val channel = ActivePtyChannel(socket = socket, listener = listener, nextSeq = initialSeq)
        channels[request.tabId] = channel

        val response =
            Response.Builder()
                .request(Request.Builder().url(url.replace("ws://", "http://")).build())
                .protocol(Protocol.HTTP_1_1)
                .code(101)
                .message("Switching Protocols")
                .build()
        listener.onOpen(socket, response)
        listener.onMessage(
            socket,
            encodeAgentsTermJson(
                PtyServerControl.Ready(
                    baseSeq = 0L,
                    cols = request.cols,
                    nextSeq = initialSeq,
                    replayFrom = 0L,
                    rows = request.rows,
                    running = true,
                    sessionId = "bench-pty-${request.tabId}",
                    truncated = false,
                ),
            ),
        )
        if (initialBytes.isNotEmpty()) {
            listener.onMessage(socket, buildPtyBinaryFrame(startSeq = 0L, payload = initialBytes))
        }
        listener.onMessage(
            socket,
            encodeAgentsTermJson(PtyServerControl.ReplayEnd(seq = initialSeq)),
        )
        return socket
    }

    /** Pushes a real 8-byte-sequenced VT binary frame into the live `PtyTabSession` pipeline. */
    fun emitOutput(tabId: String, vtBytes: ByteArray) {
        if (vtBytes.isEmpty()) return
        val channel = channels[tabId] ?: return
        val startSeq =
            synchronized(channel) {
                val seq = channel.nextSeq
                channel.nextSeq = seq + vtBytes.size
                seq
            }
        channel.listener.onMessage(
            channel.socket,
            buildPtyBinaryFrame(startSeq = startSeq, payload = vtBytes),
        )
    }
}

private fun buildPtyBinaryFrame(startSeq: Long, payload: ByteArray): ByteString {
    val framed = ByteArray(PTY_SEQ_HEADER_BYTES + payload.size)
    ByteBuffer.wrap(framed, 0, PTY_SEQ_HEADER_BYTES).order(ByteOrder.BIG_ENDIAN).putLong(startSeq)
    payload.copyInto(framed, destinationOffset = PTY_SEQ_HEADER_BYTES)
    return framed.toByteString()
}

private class OfflineLoopbackWebSocket(
    url: String,
    private val onTextSent: ((String) -> Unit)? = null,
) : WebSocket {
    private val syntheticRequest =
        Request.Builder()
            .url(url.replaceFirst("ws://", "http://").replaceFirst("wss://", "https://"))
            .build()

    override fun request(): Request = syntheticRequest

    override fun queueSize(): Long = 0L

    override fun send(text: String): Boolean {
        onTextSent?.invoke(text)
        return true
    }

    override fun send(bytes: ByteString): Boolean = true

    override fun close(code: Int, reason: String?): Boolean = true

    override fun cancel() = Unit
}

private class InMemoryBenchmarkSettings(
    private val initialConfig: ConnectionConfig,
    private val initialSelectedTabId: String?,
    private val initialLastCwd: String? = BenchmarkWorkloads.BENCHMARK_DEFAULT_CWD,
    private val initialTheme: AppThemeId = AppThemeId.MIDNIGHT,
) : AppSettings {
    @Volatile private var config: ConnectionConfig = initialConfig
    @Volatile private var lastTabId: String? = initialSelectedTabId
    @Volatile private var lastCwd: String? = initialLastCwd
    @Volatile private var ptyTheme: PtyTheme = PtyTheme.DARK
    @Volatile private var appTheme: AppThemeId = initialTheme

    fun reset() {
        config = initialConfig
        lastTabId = initialSelectedTabId
        lastCwd = initialLastCwd
        appTheme = initialTheme
    }

    override fun loadConnection(): ConnectionConfig = config

    override fun saveConnection(config: ConnectionConfig) {
        this.config = config
    }

    override fun loadLastTabId(): String? = lastTabId

    override fun saveLastTabId(tabId: String?) {
        lastTabId = tabId
    }

    override fun loadLastCwd(host: String): String? = lastCwd

    override fun saveLastCwd(host: String, cwd: String?) {
        lastCwd = cwd
    }

    override fun loadAppUpdateState(): CachedAppUpdateState = CachedAppUpdateState()

    override fun saveLastAppUpdateCheck(latestTag: String, checkedAtMs: Long) = Unit

    override fun saveDismissedAppUpdateTag(tag: String?) = Unit

    override fun loadSshProfile(): SshProfile = SshProfile()

    override fun saveSshProfile(profile: SshProfile) = Unit

    override fun getTrustedHostFingerprint(host: String, port: Int): String? = null

    override fun saveTrustedHostFingerprint(host: String, port: Int, fingerprint: String) = Unit

    override fun clearTrustedHostFingerprint(host: String, port: Int) = Unit

    override fun isHostBootstrapped(host: String): Boolean = false

    override fun markHostBootstrapped(host: String) = Unit

    override fun loadPtyTheme(): PtyTheme = ptyTheme

    override fun savePtyTheme(theme: PtyTheme) {
        ptyTheme = theme
    }

    override fun loadAppTheme(): AppThemeId = appTheme

    override fun saveAppTheme(theme: AppThemeId) {
        appTheme = theme
    }

    override fun loadDebugSharingSettings(): DebugSharingSettings = DebugSharingSettings()

    override fun saveDebugSharingSettings(settings: DebugSharingSettings) = Unit

    override fun loadLastDebugUpload(): DebugDumpUploadState = DebugDumpUploadState()

    override fun saveLastDebugUpload(response: DebugDumpUploadResponse, uploadedAt: Long) = Unit

    override fun loadAutoContinueInterruptedTabs(): Boolean = false
}
