package com.appevol.agentsterm.sync

import com.appevol.agentsterm.data.AckReminderHandoffRequest
import com.appevol.agentsterm.data.AckReminderRequest
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.AgentModelsResponse
import com.appevol.agentsterm.data.AgentUsageResponse
import com.appevol.agentsterm.data.AttachReminderHtmlArtifactRequest
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.CheckConflictsRequest
import com.appevol.agentsterm.data.CheckConflictsResponse
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.CreateReminderRequest
import com.appevol.agentsterm.data.CreateTabRequest
import com.appevol.agentsterm.data.DaemonUpdatePhase
import com.appevol.agentsterm.data.DaemonUpdateStatus
import com.appevol.agentsterm.data.DebugDumpUploadRequest
import com.appevol.agentsterm.data.DebugDumpUploadResponse
import com.appevol.agentsterm.data.DeleteReminderResponse
import com.appevol.agentsterm.data.EnvelopeResult
import com.appevol.agentsterm.data.FsListResponse
import com.appevol.agentsterm.data.HostHealth
import com.appevol.agentsterm.data.HostHealthDetailsResponse
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.MAX_OPEN_TABS
import com.appevol.agentsterm.data.MessageAttachment
import com.appevol.agentsterm.data.MessageReplyRef
import com.appevol.agentsterm.data.MessageSkill
import com.appevol.agentsterm.data.MessageSkillInput
import com.appevol.agentsterm.data.NoteStatus
import com.appevol.agentsterm.data.OutgoingDeliveryState
import com.appevol.agentsterm.data.OutgoingTarget
import com.appevol.agentsterm.data.PendingDeltaBuffer
import com.appevol.agentsterm.data.PendingOutgoingMessage
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.PinnedMessageSummary
import com.appevol.agentsterm.data.ReminderMediaResponse
import com.appevol.agentsterm.data.ReminderNote
import com.appevol.agentsterm.data.SavedVmHost
import com.appevol.agentsterm.data.SendMessageResponse
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.SingleReminderResponse
import com.appevol.agentsterm.data.TabHistoryUiState
import com.appevol.agentsterm.data.TabNotesMutationResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.TabStore
import com.appevol.agentsterm.data.ToolCallStatus
import com.appevol.agentsterm.data.UpcomingRemindersResponse
import com.appevol.agentsterm.data.UpdateMessageRequest
import com.appevol.agentsterm.data.UpdateReminderRequest
import com.appevol.agentsterm.data.UpdateTabRequest
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.data.WorkspaceState
import com.appevol.agentsterm.data.WorkspaceStore
import com.appevol.agentsterm.data.WsClientMessage
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.encodeAgentsTermJson
import com.appevol.agentsterm.data.isShell
import com.appevol.agentsterm.data.markPendingOutgoingItemFailed
import com.appevol.agentsterm.data.normalizeFsPath
import com.appevol.agentsterm.data.removePendingOutgoingItem
import com.appevol.agentsterm.data.toTabRecord
import com.appevol.agentsterm.data.upsertPendingOutgoingItem
import com.appevol.agentsterm.debug.AppStateRequestHandler
import com.appevol.agentsterm.debug.DebugRecorder
import com.appevol.agentsterm.storage.ConnectionSettings
import com.appevol.agentsterm.trace.AppTrace
import com.appevol.agentsterm.trace.appTrace
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.WebSocket

private inline fun <T> runCatchingCancellable(block: () -> T): Result<T> =
    runCatching(block).onFailure { err -> if (err is CancellationException) throw err }

private const val DEFAULT_RECONNECT_BASE_DELAY_MS = 1_500L
private const val DEFAULT_RECONNECT_MAX_DELAY_MS = 15_000L
private const val DEFAULT_DELTA_FLUSH_INTERVAL_MS = 60L
private const val FOREGROUND_CONNECT_GRACE_MS = 2_000L

private fun persistConnectionConfig(
    settings: ConnectionSettings,
    config: ConnectionConfig,
    debugRecorder: DebugRecorder?,
) {
    if (!settings.saveConnectionChecked(config)) {
        debugRecorder?.record(
            category = "storage",
            event = "token_encrypt_failed",
            detail =
                "Connected to ${config.host}:${config.port}, but AndroidKeyStore failed " +
                    "to encrypt the pairing token; credential was not persisted.",
        )
    }
}

data class ResolvedDirectoryListing(
    val listing: FsListResponse,
    val fellBackToHome: Boolean,
)

/**
 * Loads the preferred initial folder for a new agent tab, falling back to the VM user's home
 * directory when the preferred folder has been deleted or is no longer a valid directory.
 */
suspend fun resolveInitialDirectoryListing(
    preferredPath: String?,
    homeCwd: String?,
    listDirectories: suspend (String?) -> Result<FsListResponse>,
): Result<ResolvedDirectoryListing> {
    val normalizedHome = homeCwd?.trim()?.takeIf { it.isNotEmpty() }?.let(::normalizeFsPath)
    val candidate = preferredPath?.trim()?.takeIf { it.isNotEmpty() } ?: normalizedHome
    val normalizedCandidate = candidate?.let(::normalizeFsPath)

    suspend fun loadWithRetry(path: String?): Result<FsListResponse> {
        var result = listDirectories(path)
        if (result.isFailure && result.exceptionOrNull()?.isAuthError != true) {
            result = listDirectories(path)
        }
        return result
    }

    suspend fun loadHomeFallback(): Result<ResolvedDirectoryListing> =
        loadWithRetry(normalizedHome).map { homeListing ->
            ResolvedDirectoryListing(listing = homeListing, fellBackToHome = true)
        }

    val initialResult = loadWithRetry(candidate)
    if (initialResult.isFailure) {
        if (initialResult.exceptionOrNull()?.isAuthError == true) {
            return initialResult.map { ResolvedDirectoryListing(it, fellBackToHome = false) }
        }
        if (normalizedCandidate != null && normalizedCandidate != normalizedHome) {
            return loadHomeFallback()
        }
        return initialResult.map { ResolvedDirectoryListing(it, fellBackToHome = false) }
    }

    val listing = initialResult.getOrThrow()
    val resolvedPath = normalizeFsPath(listing.path)
    if (normalizedHome != null && resolvedPath == normalizedHome) {
        return Result.success(ResolvedDirectoryListing(listing, fellBackToHome = false))
    }

    if (listing.exists == false) {
        return loadHomeFallback()
    }

    return Result.success(ResolvedDirectoryListing(listing, fellBackToHome = false))
}

private fun applyRefreshedAgentModels(
    chrome: WorkspaceChromeState,
    agent: AgentKind,
    resp: AgentModelsResponse,
): WorkspaceChromeState {
    val info = chrome.serverInfo ?: return chrome
    val updatedAgents =
        info.agents.map { existing ->
            if (existing.type == agent) {
                existing.copy(
                    defaultModel = resp.defaultModel ?: existing.defaultModel,
                    models = resp.models.ifEmpty { existing.models },
                )
            } else {
                existing
            }
        }
    return chrome.copy(serverInfo = info.copy(agents = updatedAgents))
}

private enum class ForegroundAction {
    NONE,
    RECONNECT,
    REFRESH_ACTIVE_TAB,
}

private fun resolveForegroundAction(
    connectionState: ConnectionState,
    shouldStayConnected: Boolean,
    hasActiveSocket: Boolean,
    msSinceConnectAttempt: Long,
    graceMs: Long,
): ForegroundAction {
    val withinConnectGrace =
        connectionState == ConnectionState.CONNECTING &&
            hasActiveSocket &&
            msSinceConnectAttempt < graceMs
    return when {
        !shouldStayConnected -> ForegroundAction.NONE
        connectionState == ConnectionState.AUTH_ERROR -> ForegroundAction.NONE
        connectionState == ConnectionState.CONNECTED -> ForegroundAction.REFRESH_ACTIVE_TAB
        withinConnectGrace -> ForegroundAction.NONE
        else -> ForegroundAction.RECONNECT
    }
}

private fun computeReconnectDelayMs(
    baseDelayMs: Long,
    maxDelayMs: Long,
    attempt: Int,
): Long = (baseDelayMs * (1 shl attempt.coerceAtMost(4))).coerceAtMost(maxDelayMs)

private fun flushPendingDeltasForActiveTabLocked(
    pendingDeltas: PendingDeltaBuffer,
    store: WorkspaceStore,
) {
    val activeTabId = store.chromeState.value.activeTab?.id ?: return
    if (pendingDeltas.applyToStore(store, tabId = activeTabId, consume = true)) {
        pendingDeltas.markActiveFlushed()
    }
}

private fun dispatchAppStateRequest(
    scope: CoroutineScope,
    event: WsServerEvent.AppStateRequest,
    handler: AppStateRequestHandler,
    debugRecorder: DebugRecorder?,
    resolveSocket: () -> WebSocket?,
) {
    scope.launch {
        val response =
            handler.handleRequest(
                requestId = event.requestId,
                command = event.command,
                args = (event.args as? Map<*, *>).orEmpty().mapKeys { it.key.toString() },
            )
        val sent = resolveSocket()?.send(response) ?: false
        if (!sent) {
            debugRecorder?.record(
                category = "app_state",
                event = "app_state_response_dropped",
                detail =
                    "Could not send response for '${event.command}' (socket closed or replaced)",
            )
        }
    }
}

private suspend fun fetchDirectoryListing(
    api: AgentsTermApiClient,
    cfg: ConnectionConfig,
    path: String?,
    query: String?,
    limit: Int?,
    debugRecorder: DebugRecorder?,
): Result<FsListResponse> = runCatchingCancellable {
    api.listDirectories(cfg, path, query = query, limit = limit)
}
    .onSuccess { res ->
        debugRecorder?.record(
            "state",
            "list_directories_ok",
            "listDirectories(${path ?: "default"}, q=${query ?: ""}) -> path=${res.path} parent=${res.parent} dirs=${res.directories.size}/${res.totalCount} truncated=${res.truncated}",
        )
    }
    .onFailure { err ->
        debugRecorder?.record(
            "error",
            "list_directories_failed",
            "listDirectories(${path ?: "default"}) failed: ${err.message ?: err::class.java.simpleName}",
        )
    }

private suspend fun resolveAndPersistInitialDirectories(
    cfg: ConnectionConfig,
    homeCwd: String?,
    preferredPath: String?,
    settings: ConnectionSettings,
    debugRecorder: DebugRecorder?,
    listDirectories: suspend (String?) -> Result<FsListResponse>,
    updateLastCwd: (String) -> Unit,
): Result<FsListResponse> {
    val outcome =
        resolveInitialDirectoryListing(
            preferredPath = preferredPath,
            homeCwd = homeCwd,
            listDirectories = listDirectories,
        )
    outcome.onSuccess { resolved ->
        if (resolved.fellBackToHome && resolved.listing.path.isNotBlank()) {
            debugRecorder?.record(
                "state",
                "cwd_fallback_home",
                "Preferred folder '${preferredPath ?: "default"}' missing/deleted; fell back to '${resolved.listing.path}'",
            )
            settings.saveLastCwd(cfg.host, resolved.listing.path)
            updateLastCwd(resolved.listing.path)
        }
    }
    return outcome.map { it.listing }
}

private fun isHostChanged(prevConfig: ConnectionConfig, nextConfig: ConnectionConfig): Boolean =
    prevConfig.host.isNotBlank() &&
        (prevConfig.host != nextConfig.host || prevConfig.port != nextConfig.port)

private fun applyEnvelopeAndDispatchEffects(
    event: WsServerEvent,
    lastSavedTabId: String?,
    pendingDeltas: PendingDeltaBuffer,
    tabMessageSync: TabMessageSyncTracker,
    toolCallDetailsCache: ToolCallDetailsCache,
    store: WorkspaceStore,
    withSocketLockIfCurrent: (() -> Unit) -> Unit,
    onSnapshotLocked: () -> Unit,
    onSnapshot: () -> Unit,
): String? {
    var result: EnvelopeResult? = null
    withSocketLockIfCurrent {
        if (event.isLiveTailEvent) {
            when (tabMessageSync.classifyLiveTailEventLocked(event)) {
                LiveTailDecision.DROP -> return@withSocketLockIfCurrent
                LiveTailDecision.RESUBSCRIBE -> {
                    event.liveTailTabId()?.let(tabMessageSync::recoverFromGapLocked)
                    return@withSocketLockIfCurrent
                }
                LiveTailDecision.APPLY -> Unit
            }
        }
        if (event is WsServerEvent.Snapshot) {
            onSnapshotLocked()
        }
        appTrace(AppTrace.WS_APPLY_ENVELOPE) {
            pendingDeltas.prepareStoreForEvent(store, event)
            result =
                store.applyEvent(
                    event = event,
                    preferredTabId = lastSavedTabId,
                    clearVisibleUnread = true,
                )
        }
        if (event.isLiveTailEvent) {
            event.liveTailTabId()?.let { tabId ->
                tabMessageSync.onLiveTailEventAppliedLocked(tabId, event.liveTailSeq())
            }
        }
        tabMessageSync.onWorkspaceEnvelopeAppliedLocked(event)
    }
    val applied = result ?: return null
    tabMessageSync.dispatchWorkspaceEnvelopeEffects(
        event = event,
        selectedBefore = applied.selectedBefore,
        selectedAfter = applied.selectedAfter,
        onSnapshot = onSnapshot,
        toolCallDetailsCache = toolCallDetailsCache,
    )
    // The daemon flags a tab unread whenever its turn ends, including the tab on
    // screen. Return it so the caller clears it before the user switches away.
    return applied.unreadVisibleTabId
}

private fun handleLiveMessageDeltaLocked(
    event: WsServerEvent.MessageDelta,
    tabMessageSync: TabMessageSyncTracker,
    pendingDeltas: PendingDeltaBuffer,
    store: WorkspaceStore,
    onScheduledFlush: () -> Unit,
) {
    when (tabMessageSync.classifyLiveTailEventLocked(event)) {
        LiveTailDecision.DROP -> return
        LiveTailDecision.RESUBSCRIBE -> {
            event.liveTailTabId()?.let(tabMessageSync::recoverFromGapLocked)
            return
        }
        LiveTailDecision.APPLY -> Unit
    }
    val existing = store.tabMessages(event.tabId)
    val hasMessage =
        existing.isNotEmpty() &&
            (existing.lastOrNull()?.id == event.messageId ||
                existing.any { it.id == event.messageId })
    if (!hasMessage) return
    pendingDeltas.recordDelta(
        event = event,
        activeTabId = store.chromeState.value.activeTab?.id,
        flushNow = { id ->
            appTrace(AppTrace.WS_FLUSH_DELTAS) {
                pendingDeltas.applyToStore(store, tabId = id, consume = true)
            }
        },
        onScheduledFlush = onScheduledFlush,
    )
}

private suspend fun executeTestAndConnect(
    api: AgentsTermApiClient,
    settings: ConnectionSettings,
    debugRecorder: DebugRecorder?,
    config: ConnectionConfig,
    store: WorkspaceStore,
    clockMs: () -> Long,
    preserveCurrentOnFailure: Boolean,
    onBeforePersist: () -> Unit,
    connect: (ConnectionConfig) -> Unit,
): Result<ServerInfo> = runCatchingCancellable {
    val info = api.getInfo(config)
    onBeforePersist()
    persistConnectionConfig(settings, config, debugRecorder)
    settings.saveVmHost(
        SavedVmHost(
            host = config.host.trim(),
            port = config.port,
            token = config.token.trim(),
            hostname = info.hostname.trim(),
            lastConnectedAtMs = clockMs(),
        ),
    )
    val savedLastCwd = settings.loadLastCwd(config.host)
    store.updateChrome {
        it.copy(
            config = config,
            serverInfo = info,
            lastCwd = savedLastCwd,
            connectionError = null,
        )
    }
    connect(config)
    info
}
    .onFailure { err ->
        val switchingToOtherHost = isHostChanged(store.chromeState.value.config, config)
        if (!preserveCurrentOnFailure || !switchingToOtherHost) {
            store.updateChrome {
                it.copy(
                    connectionState =
                        if (err.isAuthError) ConnectionState.AUTH_ERROR else ConnectionState.ERROR,
                    connectionError = err.message ?: "Unable to reach VM",
                )
            }
        }
    }

private suspend fun executeCreateTab(
    api: AgentsTermApiClient,
    settings: ConnectionSettings,
    debugRecorder: DebugRecorder?,
    tabMessageSync: TabMessageSyncTracker,
    chrome: WorkspaceChromeState,
    request: CreateTabRequest,
    showBanner: (String) -> Unit,
): Result<TabRecord> {
    val cfg = chrome.config
    debugRecorder?.record(
        "ui",
        "create_tab",
        "Creating tab agent=${request.agent} cwd=${request.cwd} mode=${request.permissionMode} " +
            "hasSystemPrompt=${!request.systemPrompt.isNullOrBlank()}",
    )
    return runCatchingCancellable {
        check(chrome.canCreateTab) {
            "The limit is $MAX_OPEN_TABS open tabs. Close a tab to make room."
        }
        val tab = api.createTab(cfg, request)
        settings.saveLastTabId(cfg.host, cfg.port, tab.id)
        val resolvedCwd = tab.cwd.trim().takeIf { it.isNotEmpty() }
        if (resolvedCwd != null) settings.saveLastCwd(cfg.host, resolvedCwd)
        tabMessageSync.markSyncedAndUpdate(tabId = tab.id, seq = tab.seq) { targetStore ->
            targetStore.applyTabCreated(tab, resolvedCwd, markSynced = true)
        }
        tab
    }
        .onFailure { err -> showBanner(err.message ?: "Failed to create tab") }
}

private suspend fun executeReviveClosedTab(
    api: AgentsTermApiClient,
    settings: ConnectionSettings,
    debugRecorder: DebugRecorder?,
    tabMessageSync: TabMessageSyncTracker,
    chrome: WorkspaceChromeState,
    tabId: String,
    showBanner: (String) -> Unit,
    refreshClosedTabs: suspend () -> Result<List<TabRecord>>,
): Result<TabRecord> {
    val cfg = chrome.config
    debugRecorder?.record("ui", "revive_closed_tab", "Reviving closed tab $tabId")
    return runCatchingCancellable {
        check(chrome.canCreateTab) {
            "The limit is $MAX_OPEN_TABS open tabs. Close a tab to make room."
        }
        val resp = api.reviveClosedTab(cfg, tabId)
        settings.saveLastTabId(cfg.host, cfg.port, resp.tab.id)
        tabMessageSync.markSyncedAndUpdate(
            tabId = resp.tab.id,
            seq = resp.seq,
            hasMoreBefore = resp.hasMore,
            streamEpoch = resp.streamEpoch,
        ) { targetStore ->
            targetStore.applyTabRevived(resp)
        }
        resp.tab
    }
        .onFailure { err ->
            showBanner(err.message ?: "Failed to revive tab")
            runCatchingCancellable { refreshClosedTabs() }
        }
}

private suspend fun executeSetMessagePinned(
    api: AgentsTermApiClient,
    debugRecorder: DebugRecorder?,
    store: WorkspaceStore,
    tabId: String,
    messageId: String,
    pinned: Boolean,
    showBanner: (String) -> Unit,
): Result<ChatMessage> {
    val cfg = store.chromeState.value.config
    debugRecorder?.record(
        "ui",
        "set_message_pinned",
        "Updating tab=$tabId message=$messageId pinned=$pinned",
    )
    return runCatchingCancellable {
        val updated =
            api.updateMessage(cfg, tabId, messageId, UpdateMessageRequest(pinned = pinned))
        store.applyMessagePinState(tabId, updated)
        updated
    }
        .onFailure { err ->
            val fallback = if (pinned) "Failed to pin message" else "Failed to unpin message"
            showBanner(err.message ?: fallback)
        }
}

// Existing sync/WebSocket repository facade tracked for :app modularization (#450).
@Suppress("LargeClass", "TooManyFunctions")
class AgentsTermRepository(
    private val api: AgentsTermApiClient,
    private val settings: ConnectionSettings,
    private val debugRecorder: DebugRecorder? = null,
    private val onOperationalError: ((String) -> Unit)? = null,
    private val reconnectBaseDelayMs: Long = DEFAULT_RECONNECT_BASE_DELAY_MS,
    private val reconnectMaxDelayMs: Long = DEFAULT_RECONNECT_MAX_DELAY_MS,
    private val deltaFlushIntervalMs: Long = DEFAULT_DELTA_FLUSH_INTERVAL_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    private val socketLock = Any()
    private val createTabMutex = Mutex()

    private val store =
        WorkspaceStore(
            settings.loadConnection().let { cfg ->
                WorkspaceChromeState(
                    config = cfg,
                    lastCwd = settings.loadLastCwd(cfg.host),
                )
            },
        )

    val chromeState: StateFlow<WorkspaceChromeState> = store.chromeState
    val activeStatusDetail: StateFlow<String?> = store.activeStatusDetail
    val activeMessages: StateFlow<List<ChatMessage>> = store.activeMessages
    val activePendingOutgoing: StateFlow<List<PendingOutgoingMessage>> = store.activePendingOutgoing
    val activeArtifacts: StateFlow<List<HtmlArtifact>> = store.activeArtifacts
    val activePinnedMessages: StateFlow<List<PinnedMessageSummary>> = store.activePinnedMessages
    val activeTabHistory: StateFlow<TabHistoryUiState> = store.activeHistory
    val hostHealth: StateFlow<HostHealth?> = store.hostHealth

    fun tabStore(tabId: String): TabStore? = store.tabStore(tabId)

    val tabStoreCount: Int
        get() = store.tabStoreCount

    private var tabMessageSyncRef: TabMessageSyncTracker? = null
    private val pendingDeltas =
        PendingDeltaBuffer(scope, deltaFlushIntervalMs, clockMs) { tabId, maxSeq ->
            tabMessageSyncRef?.onDeltasFlushedLocked(tabId, maxSeq)
        }
    private val tabMessageSync =
        TabMessageSyncTracker(
                scope = scope,
                lock = socketLock,
                store = store,
                pendingDeltas = pendingDeltas,
                api = api,
                sendWsFrame = { frame -> webSocket?.send(frame) == true },
                debugRecorder = debugRecorder,
                currentGeneration = { socketGeneration },
            )
            .also { tabMessageSyncRef = it }

    private val toolCallDetailsCache =
        ToolCallDetailsCache(
            scope = scope,
            api = api,
            configProvider = { store.chromeState.value.config },
            debugRecorder = debugRecorder,
        )
    val toolCallDetails: StateFlow<Map<ToolCallDetailKey, ToolCallDetailState>> =
        toolCallDetailsCache.details
    private var webSocket: WebSocket? = null
    private var reconnectJob: Job? = null
    private var shouldStayConnected = false
    private var isInForeground = true
    private var hostHealthSubscribed = false
    private var reconnectAttempt = 0
    private var socketGeneration = 0L
    private var receivedSnapshotForGeneration = 0L
    private var lastConnectAttemptMs = 0L

    private val foregroundProbe: () -> Boolean = { synchronized(socketLock) { isInForeground } }

    init {
        api.isAppInForeground = foregroundProbe
    }

    val outgoingPrompts: OutgoingPromptController =
        OutgoingPromptController(
            api = api,
            debugRecorder = debugRecorder,
            clockMs = clockMs,
            store = store,
            showBanner = ::showBanner,
            onOperationalError = onOperationalError,
        )

    /** Answers app state inspection requests from the VM; null disables the feature entirely. */
    @Volatile var appStateHandler: AppStateRequestHandler? = null

    /** Supplies the phone's permanent notes snapshot for live daemon read/search/conflict RPCs. */
    @Volatile var phoneNotesProvider: (() -> List<ReminderNote>)? = null

    /** Receives temporary host checkout / handoff / deletion events from the daemon WebSocket. */
    @Volatile var reminderHostEventListener: ReminderHostEventListener? = null

    /** Returns an immutable point-in-time workspace snapshot without buffered streaming deltas. */
    fun snapshotState(): WorkspaceState = store.snapshot()

    /** Returns a point-in-time snapshot that includes any buffered deltas not yet flushed to UI. */
    fun snapshotStateWithPendingDeltas(): WorkspaceState =
        synchronized(socketLock) { pendingDeltas.applyTo(store.snapshot(), consume = false) }

    private fun flushActiveTabDeltas(expectedGeneration: Long?) {
        appTrace(AppTrace.WS_FLUSH_DELTAS) {
            synchronized(socketLock) {
                pendingDeltas.onScheduledFlushEntered()
                val staleLive =
                    expectedGeneration != null &&
                        (expectedGeneration != socketGeneration || !shouldStayConnected)
                if (staleLive) return@appTrace
                flushPendingDeltasForActiveTabLocked(pendingDeltas, store)
            }
        }
    }

    private fun handleMessageDelta(event: WsServerEvent.MessageDelta, generation: Long) {
        synchronized(socketLock) {
            if (generation != socketGeneration || !shouldStayConnected) return
            handleLiveMessageDeltaLocked(
                event = event,
                tabMessageSync = tabMessageSync,
                pendingDeltas = pendingDeltas,
                store = store,
                onScheduledFlush = { flushActiveTabDeltas(generation) },
            )
        }
    }

    private fun handleTabSync(
        config: ConnectionConfig,
        event: WsServerEvent.TabSync,
        generation: Long,
    ) {
        val unreadVisibleTabId =
            synchronized(socketLock) {
                if (generation != socketGeneration || !shouldStayConnected) return
                tabMessageSync.onTabSyncLocked(event)
            }
        unreadVisibleTabId?.let { markTabRead(config, it) }
    }

    fun initializeAutoConnect() {
        val cfg = settings.loadConnection()
        store.updateChrome {
            it.copy(
                config = cfg,
                lastCwd = settings.loadLastCwd(cfg.host),
            )
        }
        if (cfg.isValid) {
            connect(cfg)
        }
    }

    suspend fun testAndConnect(
        config: ConnectionConfig,
        preserveCurrentOnFailure: Boolean = false,
        onBeforePersist: () -> Unit = {},
    ): Result<ServerInfo> =
        executeTestAndConnect(
            api = api,
            settings = settings,
            debugRecorder = debugRecorder,
            config = config,
            store = store,
            clockMs = clockMs,
            preserveCurrentOnFailure = preserveCurrentOnFailure,
            onBeforePersist = onBeforePersist,
            connect = ::connect,
        )

    fun connect(config: ConnectionConfig = store.chromeState.value.config) {
        if (!config.isValid) return
        synchronized(socketLock) {
            shouldStayConnected = true
            reconnectAttempt = 0
            reconnectJob?.cancel()
            reconnectJob = null
        }
        openSocketNow(config)
    }

    fun disconnect() {
        val socketToClose: WebSocket?
        synchronized(socketLock) {
            shouldStayConnected = false
            socketGeneration++
            reconnectJob?.cancel()
            reconnectJob = null
            pendingDeltas.clear()
            tabMessageSync.onSocketResetLocked(clearCachedSync = false)
            socketToClose = webSocket
            webSocket = null
            store.clearHostHealth()
            store.updateChrome { it.copy(connectionState = ConnectionState.DISCONNECTED) }
        }
        socketToClose?.close(1000, "User disconnected")
    }

    /**
     * Releases all resources owned by this ViewModel-scoped repository: clears the app-state
     * handler, closes the active WebSocket and pending timers, detaches the foreground probe from
     * the shared [api], and cancels the internal coroutine scope.
     */
    override fun close() {
        appStateHandler = null
        disconnect()
        if (api.isAppInForeground === foregroundProbe) {
            api.isAppInForeground = { true }
        }
        scope.cancel()
    }

    fun setHostHealthSubscribed(subscribed: Boolean) {
        val frameToSend =
            synchronized(socketLock) {
                if (hostHealthSubscribed == subscribed) return
                hostHealthSubscribed = subscribed
                if (webSocket != null && isInForeground) {
                    webSocket to
                        encodeAgentsTermJson<WsClientMessage>(
                            WsClientMessage.HostHealthSubscribe(enabled = subscribed),
                        )
                } else {
                    null
                }
            }
        frameToSend?.let { (socket, payload) -> socket?.send(payload) }
    }

    suspend fun fetchHostHealthDetails(): Result<HostHealthDetailsResponse> {
        val config = store.chromeState.value.config
        if (!config.isValid) {
            return Result.failure(IllegalStateException("Not connected to a VM"))
        }
        return runCatchingCancellable { api.getHostHealthDetails(config) }
            .onSuccess { details -> store.updateHostHealth(details.health) }
    }

    fun onBackground() {
        val unsubscribeFrame =
            synchronized(socketLock) {
                isInForeground = false
                reconnectJob?.cancel()
                reconnectJob = null
                tabMessageSync.unsubscribeActiveTabLocked()
                if (hostHealthSubscribed && webSocket != null) {
                    webSocket to
                        encodeAgentsTermJson<WsClientMessage>(
                            WsClientMessage.HostHealthSubscribe(enabled = false),
                        )
                } else {
                    null
                }
            }
        unsubscribeFrame?.let { (socket, payload) -> socket?.send(payload) }
    }

    fun ensureConnectedOnForeground() {
        val chrome = store.chromeState.value
        if (!chrome.config.isValid) {
            synchronized(socketLock) { isInForeground = true }
            return
        }
        val (action, resubscribeHealth) =
            synchronized(socketLock) {
                isInForeground = true
                val act =
                    resolveForegroundAction(
                        connectionState = chrome.connectionState,
                        shouldStayConnected = shouldStayConnected,
                        hasActiveSocket = webSocket != null,
                        msSinceConnectAttempt = clockMs() - lastConnectAttemptMs,
                        graceMs = FOREGROUND_CONNECT_GRACE_MS,
                    )
                val healthFrame =
                    if (
                        act != ForegroundAction.RECONNECT &&
                            hostHealthSubscribed &&
                            webSocket != null
                    ) {
                        webSocket to
                            encodeAgentsTermJson<WsClientMessage>(
                                WsClientMessage.HostHealthSubscribe(enabled = true),
                            )
                    } else {
                        null
                    }
                act to healthFrame
            }
        resubscribeHealth?.let { (socket, payload) -> socket?.send(payload) }
        when (action) {
            ForegroundAction.RECONNECT -> connect(chrome.config)
            ForegroundAction.REFRESH_ACTIVE_TAB ->
                chrome.selectedTabId?.let { tabMessageSync.subscribeTab(it) }
            ForegroundAction.NONE -> Unit
        }
    }

    private fun prepareSocketGeneration(
        config: ConnectionConfig,
        expectedGeneration: Long?,
    ): Long? {
        val previousSocket: WebSocket?
        val generation: Long
        synchronized(socketLock) {
            if (!shouldStayConnected) return null
            if (
                expectedGeneration != null &&
                    (expectedGeneration != socketGeneration || !isInForeground)
            ) {
                return null
            }
            reconnectJob?.cancel()
            reconnectJob = null
            pendingDeltas.clear()
            val prevConfig = store.chromeState.value.config
            val hostChanged = isHostChanged(prevConfig, config)
            if (hostChanged) toolCallDetailsCache.clearAll()
            tabMessageSync.onSocketResetLocked(clearCachedSync = hostChanged)
            generation = ++socketGeneration
            lastConnectAttemptMs = clockMs()
            previousSocket = webSocket
            webSocket = null
            val resolvedLastCwd =
                if (prevConfig.host == config.host) store.chromeState.value.lastCwd
                else settings.loadLastCwd(config.host)
            store.applyConnectingState(config, hostChanged, resolvedLastCwd)
        }
        previousSocket?.cancel()
        return generation
    }

    private fun handleSocketOpened(generation: Long) {
        synchronized(socketLock) {
            if (generation != socketGeneration || !shouldStayConnected) return
            reconnectAttempt = 0
            reconnectJob?.cancel()
            reconnectJob = null
            store.updateChrome {
                it.copy(
                    connectionState = ConnectionState.CONNECTED,
                    isWorkspaceSynced = false,
                    connectionError = null,
                )
            }
        }
    }

    private fun handleSocketEnvelope(
        config: ConnectionConfig,
        generation: Long,
        lastSavedTabId: String?,
        event: WsServerEvent,
    ) {
        when (event) {
            is WsServerEvent.AppStateRequest -> handleAppStateRequest(event, generation)
            is WsServerEvent.PhoneNotesRequest -> handlePhoneNotesRequest(event, generation)
            is WsServerEvent.TabSync -> handleTabSync(config, event, generation)
            is WsServerEvent.MessageDelta -> handleMessageDelta(event, generation)
            else -> {
                applyEnvelopeAndDispatchEffects(
                        event = event,
                        lastSavedTabId = lastSavedTabId,
                        pendingDeltas = pendingDeltas,
                        tabMessageSync = tabMessageSync,
                        toolCallDetailsCache = toolCallDetailsCache,
                        store = store,
                        withSocketLockIfCurrent = { block ->
                            synchronized(socketLock) {
                                if (generation == socketGeneration && shouldStayConnected) block()
                            }
                        },
                        onSnapshotLocked = { receivedSnapshotForGeneration = generation },
                        onSnapshot = {
                            if (event is WsServerEvent.Snapshot) {
                                val hostname = event.server.hostname.trim()
                                if (hostname.isNotEmpty() && config.isValid) {
                                    settings.saveVmHost(
                                        SavedVmHost(
                                            host = config.host.trim(),
                                            port = config.port,
                                            token = config.token.trim(),
                                            hostname = hostname,
                                            lastConnectedAtMs = 0L,
                                        ),
                                    )
                                }
                            }
                            sendAppHello()
                            sendHostHealthSubscriptionIfNeeded()
                        },
                    )
                    ?.let { markTabRead(config, it) }
                dispatchReminderHostEvent(event)
            }
        }
    }

    private fun handleSocketClosed(
        config: ConnectionConfig,
        generation: Long,
        socketClosed: AtomicBoolean,
        reason: String?,
        httpStatusCode: Int?,
    ) {
        if (!socketClosed.compareAndSet(false, true)) return
        val shouldReconnect =
            synchronized(socketLock) {
                if (generation != socketGeneration) return
                webSocket = null
                tabMessageSync.onSocketResetLocked(clearCachedSync = false)
                val isAuthFailure = isAuthStatusCode(httpStatusCode)
                val stayConnected = shouldStayConnected
                store.applySocketClosed(stayConnected, isAuthFailure, isInForeground, reason)
                stayConnected && !isAuthFailure && isInForeground
            }
        if (shouldReconnect) scheduleReconnect(config, expectedGeneration = generation)
    }

    private fun attachSocketOrCancel(
        generation: Long,
        socketClosed: AtomicBoolean,
        newSocket: WebSocket,
    ) {
        val superseded =
            synchronized(socketLock) {
                if (generation != socketGeneration || !shouldStayConnected) {
                    true
                } else {
                    if (!socketClosed.get()) {
                        webSocket = newSocket
                        if (
                            receivedSnapshotForGeneration == generation &&
                                !tabMessageSync.hasActiveSubscriptionLocked()
                        ) {
                            store.chromeState.value.selectedTabId?.let {
                                tabMessageSync.subscribeTabLocked(it)
                            }
                        }
                        if (
                            receivedSnapshotForGeneration == generation &&
                                hostHealthSubscribed &&
                                isInForeground
                        ) {
                            newSocket.send(
                                encodeAgentsTermJson<WsClientMessage>(
                                    WsClientMessage.HostHealthSubscribe(enabled = true),
                                ),
                            )
                        }
                    }
                    false
                }
            }
        if (superseded) newSocket.cancel()
    }

    private fun openSocketNow(
        config: ConnectionConfig,
        expectedGeneration: Long? = null,
    ) {
        val generation = prepareSocketGeneration(config, expectedGeneration) ?: return
        val lastSavedTabId = settings.loadLastTabId(config.host, config.port)
        val socketClosed = AtomicBoolean(false)
        val newSocket =
            api.openWebSocket(
                config = config,
                onOpen = { handleSocketOpened(generation) },
                onEvent = { envelope ->
                    handleSocketEnvelope(config, generation, lastSavedTabId, envelope)
                },
                onClosed = { reason, httpStatusCode ->
                    handleSocketClosed(config, generation, socketClosed, reason, httpStatusCode)
                },
            )
        attachSocketOrCancel(generation, socketClosed, newSocket)
    }

    /** Sends the current `app_hello` (e.g. after the user toggles remote inspection). */
    fun sendAppHello() {
        val handler = appStateHandler ?: return
        val socket = synchronized(socketLock) { webSocket } ?: return
        socket.send(handler.helloJson())
    }

    private fun sendHostHealthSubscriptionIfNeeded() {
        val pair =
            synchronized(socketLock) {
                if (hostHealthSubscribed && isInForeground && webSocket != null) {
                    webSocket to
                        encodeAgentsTermJson<WsClientMessage>(
                            WsClientMessage.HostHealthSubscribe(enabled = true),
                        )
                } else {
                    null
                }
            }
        pair?.let { (socket, payload) -> socket?.send(payload) }
    }

    private fun handleAppStateRequest(event: WsServerEvent.AppStateRequest, generation: Long) {
        val handler = appStateHandler ?: return
        dispatchAppStateRequest(scope, event, handler, debugRecorder) {
            synchronized(socketLock) { if (generation == socketGeneration) webSocket else null }
        }
    }

    private fun handlePhoneNotesRequest(event: WsServerEvent.PhoneNotesRequest, generation: Long) {
        val notes = phoneNotesProvider?.invoke().orEmpty()
        val socket =
            synchronized(socketLock) { if (generation == socketGeneration) webSocket else null }
                ?: return
        val payload =
            encodeAgentsTermJson<WsClientMessage>(
                WsClientMessage.PhoneNotesResponse(
                    requestId = event.requestId,
                    reminders = notes,
                ),
            )
        socket.send(payload)
    }

    private fun dispatchReminderHostEvent(event: WsServerEvent) {
        val listener = reminderHostEventListener ?: return
        when (event) {
            is WsServerEvent.Snapshot ->
                listener.onHostReminderSnapshot(event.reminders, event.pendingDeletedReminderIds)
            is WsServerEvent.ReminderCreated -> listener.onHostReminderUpserted(event.reminder)
            is WsServerEvent.ReminderUpdated -> listener.onHostReminderUpserted(event.reminder)
            is WsServerEvent.ReminderDeleted -> listener.onHostReminderDeleted(event.reminderId)
            else -> Unit
        }
    }

    private fun scheduleReconnect(
        config: ConnectionConfig,
        expectedGeneration: Long,
    ) {
        synchronized(socketLock) {
            if (expectedGeneration != socketGeneration || !shouldStayConnected || !isInForeground)
                return
            reconnectJob?.cancel()
            val delayMs =
                computeReconnectDelayMs(
                    reconnectBaseDelayMs,
                    reconnectMaxDelayMs,
                    reconnectAttempt++,
                )
            reconnectJob = scope.launch {
                delay(delayMs)
                openSocketNow(config, expectedGeneration = expectedGeneration)
            }
        }
    }

    fun selectTab(tabId: String) {
        debugRecorder?.record("ui", "select_tab", "Selected tab $tabId")
        val cfg = store.chromeState.value.config
        settings.saveLastTabId(cfg.host, cfg.port, tabId)
        tabMessageSync.selectTab(tabId)
        markTabRead(cfg, tabId)
    }

    private fun markTabRead(cfg: ConnectionConfig, tabId: String) {
        if (!cfg.isValid) return
        scope.launch {
            runCatchingCancellable { api.markRead(cfg, tabId) }
        }
    }

    fun refreshTabMessages(tabId: String, force: Boolean = false) =
        tabMessageSync.subscribeTab(tabId, forceReset = force)

    fun retryTabHistory(tabId: String) = tabMessageSync.retryHistory(tabId)

    fun loadOlderMessages(tabId: String) = tabMessageSync.loadOlderMessages(tabId)

    fun loadToolCallDetails(
        tabId: String,
        messageId: String,
        toolCallId: String,
        expectedStatus: ToolCallStatus? = null,
        force: Boolean = false,
    ) = toolCallDetailsCache.load(tabId, messageId, toolCallId, expectedStatus, force)

    suspend fun createTab(request: CreateTabRequest): Result<TabRecord> = createTabMutex.withLock {
        executeCreateTab(
            api = api,
            settings = settings,
            debugRecorder = debugRecorder,
            tabMessageSync = tabMessageSync,
            chrome = store.chromeState.value,
            request = request,
            showBanner = ::showBanner,
        )
    }

    /** Opens and selects a terminal tab that signs in to [tabId]'s agent. */
    suspend fun openSignInTab(tabId: String): Result<TabRecord> = createTabMutex.withLock {
        val chrome = store.chromeState.value
        val cfg = chrome.config
        debugRecorder?.record("ui", "sign_in_tab", "Opening sign-in terminal for tab=$tabId")
        runCatchingCancellable {
            check(chrome.canCreateTab) {
                "The limit is $MAX_OPEN_TABS open tabs. Close a tab to make room."
            }
            val tab = api.openSignInTab(cfg, tabId)
            settings.saveLastTabId(cfg.host, cfg.port, tab.id)
            tabMessageSync.markSyncedAndUpdate(
                tabId = tab.id,
                seq = tab.seq,
            ) { targetStore ->
                targetStore.applyTabCreated(tab, resolvedCwd = null, markSynced = true)
            }
            tab
        }
            .onFailure { err -> showBanner(err.message ?: "Failed to open the sign-in terminal") }
    }

    suspend fun updateTab(tabId: String, request: UpdateTabRequest): Result<TabRecord> {
        val cfg = store.chromeState.value.config
        return runCatchingCancellable {
            val tab = api.updateTab(cfg, tabId, request)
            val updatedLastCwd =
                if (!request.cwd.isNullOrBlank()) {
                    tab.cwd
                        .trim()
                        .takeIf { it.isNotEmpty() }
                        ?.also { settings.saveLastCwd(cfg.host, it) }
                } else {
                    null
                }
            store.applyTabReplaced(tab, updatedLastCwd)
            tab
        }
            .onFailure { err ->
                showBanner(err.message ?: "Failed to update tab")
            }
    }

    suspend fun updateTabModel(tabId: String, model: String?): Result<TabRecord> {
        val normalized = model?.trim().orEmpty()
        debugRecorder?.record(
            "ui",
            "update_tab_model",
            "Updating tab=$tabId model=${normalized.ifEmpty { "(default)" }}",
        )
        return updateTab(tabId, UpdateTabRequest(model = normalized))
    }

    suspend fun updateTabStatus(tabId: String, status: TabStatus): Result<TabRecord> {
        debugRecorder?.record(
            "ui",
            "update_tab_status",
            "Updating tab=$tabId status=${status.wireValue}",
        )
        return updateTab(tabId, UpdateTabRequest(status = status))
    }

    suspend fun refreshAgentModels(
        agent: AgentKind,
        forceRefresh: Boolean = false,
    ): Result<AgentModelsResponse> {
        val cfg = store.chromeState.value.config
        if (!cfg.isValid)
            return Result.failure(IllegalStateException("Not connected to a VM daemon"))
        return runCatchingCancellable {
            api.getAgentModels(cfg, agent, refresh = forceRefresh).also { resp ->
                store.updateChrome { applyRefreshedAgentModels(it, agent, resp) }
            }
        }
    }

    suspend fun fetchAgentUsage(agent: AgentKind): Result<AgentUsageResponse> {
        val cfg = store.chromeState.value.config
        if (!cfg.isValid)
            return Result.failure(IllegalStateException("Not connected to a VM daemon"))
        return runCatchingCancellable { api.getAgentUsage(cfg, agent) }
    }

    suspend fun deleteTab(tabId: String): Result<TabRecord?> {
        val cfg = store.chromeState.value.config
        debugRecorder?.record("ui", "delete_tab", "Deleting tab $tabId")
        return runCatchingCancellable {
            val resp = api.deleteTab(cfg, tabId)
            var nextSelected: String? = null
            synchronized(socketLock) {
                pendingDeltas.clear(tabId = tabId)
                tabMessageSync.onTabDeletedLocked(tabId)
                val curChrome = store.chromeState.value
                val remaining = curChrome.tabs.filterNot { it.id == tabId }
                val candidateSelected =
                    if (curChrome.selectedTabId == tabId) remaining.lastOrNull()?.id
                    else curChrome.selectedTabId
                if (candidateSelected != null) {
                    pendingDeltas.applyToStore(store, tabId = candidateSelected, consume = true)
                }
                nextSelected =
                    store.applyTabDeleted(
                        tabId = tabId,
                        archived = resp.closedTab?.toTabRecord(),
                        prunedTabIds = resp.prunedTabIds,
                    )
            }
            toolCallDetailsCache.clearTab(tabId)
            settings.saveLastTabId(cfg.host, cfg.port, nextSelected)
            nextSelected?.let { tabMessageSync.subscribeTab(it) }
            resp.closedTab?.toTabRecord()
        }
            .onFailure { err ->
                showBanner(err.message ?: "Failed to delete tab")
            }
    }

    suspend fun refreshClosedTabs(): Result<List<TabRecord>> {
        val cfg = store.chromeState.value.config
        if (!cfg.isValid)
            return Result.failure(IllegalStateException("Not connected to a VM daemon"))
        return runCatchingCancellable {
            val resp = api.listClosedTabs(cfg)
            val closedTabs = resp.closedTabs.map { it.toTabRecord() }
            store.updateChrome { it.copy(closedTabs = closedTabs) }
            closedTabs
        }
    }

    suspend fun reviveClosedTab(tabId: String): Result<TabRecord> = createTabMutex.withLock {
        executeReviveClosedTab(
            api = api,
            settings = settings,
            debugRecorder = debugRecorder,
            tabMessageSync = tabMessageSync,
            chrome = store.chromeState.value,
            tabId = tabId,
            showBanner = ::showBanner,
            refreshClosedTabs = ::refreshClosedTabs,
        )
    }

    suspend fun sendMessage(
        tabId: String,
        text: String,
        overridePermissionMode: PermissionMode? = null,
        attachmentIds: List<String> = emptyList(),
        skills: List<MessageSkillInput> = emptyList(),
        attachments: List<MessageAttachment> = emptyList(),
        clientMutationId: String? = null,
        replyTo: MessageReplyRef? = null,
    ): Result<Unit> =
        outgoingPrompts.sendMessage(
            tabId = tabId,
            text = text,
            overridePermissionMode = overridePermissionMode,
            attachmentIds = attachmentIds,
            skills = skills,
            attachments = attachments,
            clientMutationId = clientMutationId,
            replyTo = replyTo,
        )

    suspend fun setMessagePinned(
        tabId: String,
        messageId: String,
        pinned: Boolean,
    ): Result<ChatMessage> =
        executeSetMessagePinned(api, debugRecorder, store, tabId, messageId, pinned, ::showBanner)

    suspend fun editMessage(
        tabId: String,
        messageId: String,
        text: String,
        overridePermissionMode: PermissionMode? = null,
        attachmentIds: List<String> = emptyList(),
        skills: List<MessageSkillInput> = emptyList(),
        replyToMessageId: String? = null,
    ): Result<SendMessageResponse> {
        val chrome = store.chromeState.value
        val mutationId = UUID.randomUUID().toString()
        debugRecorder?.record(
            "ui",
            "edit_message",
            "Editing message tab=$tabId msg=$messageId len=${text.length} mut=$mutationId attachments=${attachmentIds.size} skills=${skills.size} replyTo=${replyToMessageId ?: "none"}",
            payload = sendMessageDebugPayload(chrome, tabId, text),
        )
        return runCatchingCancellable {
            api.editMessage(
                config = chrome.config,
                tabId = tabId,
                messageId = messageId,
                text = text,
                overridePermissionMode = overridePermissionMode,
                attachmentIds = attachmentIds,
                skills = skills,
                clientMutationId = mutationId,
                replyToMessageId = replyToMessageId,
            )
        }
            .onFailure { err ->
                debugRecorder?.record(
                    "error",
                    "edit_message_failed",
                    "Edit message failed tab=$tabId msg=$messageId: ${err.message ?: err::class.java.simpleName}",
                )
            }
    }

    suspend fun sendStdin(
        tabId: String,
        data: String? = null,
        eof: Boolean = false,
    ): Result<Unit> {
        val cfg = store.chromeState.value.config
        debugRecorder?.record(
            "ui",
            "send_stdin",
            "Sending stdin to tab=$tabId len=${data?.length ?: 0} eof=$eof",
        )
        return runCatchingCancellable {
            api.sendStdin(cfg, tabId, data = data, eof = eof)
        }
            .onFailure { err ->
                showBanner(err.message ?: "Failed to send input")
            }
    }

    suspend fun interruptTab(
        tabId: String,
        processQueue: Boolean = false,
        text: String? = null,
        overridePermissionMode: PermissionMode? = null,
        attachmentIds: List<String> = emptyList(),
        skills: List<MessageSkillInput> = emptyList(),
        attachments: List<MessageAttachment> = emptyList(),
        clientMutationId: String? = null,
        replyTo: MessageReplyRef? = null,
    ) {
        outgoingPrompts.interruptTab(
            tabId = tabId,
            processQueue = processQueue,
            text = text,
            overridePermissionMode = overridePermissionMode,
            attachmentIds = attachmentIds,
            skills = skills,
            attachments = attachments,
            clientMutationId = clientMutationId,
            replyTo = replyTo,
        )
    }

    suspend fun updateQueuedMessage(
        tabId: String,
        queuedId: String,
        text: String,
        attachmentIds: List<String> = emptyList(),
        replyToMessageId: String? = null,
    ): Result<TabRecord> {
        val chrome = store.chromeState.value
        debugRecorder?.record(
            "ui",
            "update_queued_message",
            "Updating queued=$queuedId on tab=$tabId len=${text.length} attachments=${attachmentIds.size} replyTo=${replyToMessageId ?: "none"}",
            payload = sendMessageDebugPayload(chrome, tabId, text),
        )
        return runCatchingCancellable {
            val updated =
                api.updateQueuedMessage(
                    config = chrome.config,
                    tabId = tabId,
                    queuedId = queuedId,
                    text = text,
                    attachmentIds = attachmentIds,
                    replyToMessageId = replyToMessageId,
                ) ?: error("Server did not return updated tab")
            store.applyTabReplaced(updated)
            updated
        }
            .onFailure { err ->
                debugRecorder?.record(
                    "error",
                    "update_queued_message_failed",
                    "Update queued message failed tab=$tabId queued=$queuedId: ${err.message ?: err::class.java.simpleName}",
                )
            }
    }

    suspend fun removeQueuedMessage(tabId: String, queuedId: String) {
        val cfg = store.chromeState.value.config
        debugRecorder?.record(
            "ui",
            "remove_queued_message",
            "Removing queued=$queuedId from tab=$tabId",
        )
        runCatchingCancellable {
            api.removeQueuedMessage(cfg, tabId, queuedId)?.let { updated ->
                store.applyTabReplaced(updated)
            }
        }
            .onFailure { err -> showBanner(err.message ?: "Failed to remove queued message") }
    }

    suspend fun loadInitialDirectories(preferredPath: String?): Result<FsListResponse> =
        resolveAndPersistInitialDirectories(
            cfg = store.chromeState.value.config,
            homeCwd = store.chromeState.value.serverInfo?.defaultCwd,
            preferredPath = preferredPath,
            settings = settings,
            debugRecorder = debugRecorder,
            listDirectories = { path -> listDirectories(path) },
            updateLastCwd = { path -> store.updateChrome { it.copy(lastCwd = path) } },
        )

    suspend fun listDirectories(
        path: String?,
        query: String? = null,
        limit: Int? = null,
    ): Result<FsListResponse> =
        fetchDirectoryListing(
            api,
            store.chromeState.value.config,
            path,
            query,
            limit,
            debugRecorder,
        )

    suspend fun uploadDebugDump(request: DebugDumpUploadRequest): Result<DebugDumpUploadResponse> {
        val cfg = store.chromeState.value.config
        if (!cfg.isValid) {
            return Result.failure(IllegalStateException("Not connected to a VM daemon"))
        }
        return runCatchingCancellable { api.uploadDebugDump(cfg, request) }
    }

    suspend fun listReminders(
        status: NoteStatus? = null,
        tag: String? = null,
        query: String? = null,
        scheduledOnly: Boolean? = null,
        notesOnly: Boolean? = null,
    ): Result<List<ReminderNote>> = withValidConfig { cfg ->
        val notes = api.listReminders(cfg, status, tag, query, scheduledOnly, notesOnly)
        val isUnfiltered =
            status == null &&
                tag.isNullOrBlank() &&
                query.isNullOrBlank() &&
                scheduledOnly == null &&
                notesOnly == null
        if (isUnfiltered) store.applyRemindersReplaced(notes)
        notes
    }

    suspend fun createReminder(request: CreateReminderRequest): Result<SingleReminderResponse> =
        withValidConfig { cfg ->
            api.createReminder(cfg, request).also { store.applyReminderUpserted(it.reminder) }
        }

    suspend fun getReminder(noteId: String): Result<ReminderNote> = withValidConfig { cfg ->
        api.getReminder(cfg, noteId).also(store::applyReminderUpserted)
    }

    suspend fun updateReminder(
        noteId: String,
        request: UpdateReminderRequest,
        clearSchedule: Boolean = false,
    ): Result<SingleReminderResponse> = withValidConfig { cfg ->
        api.updateReminder(cfg, noteId, request, clearSchedule = clearSchedule).also {
            store.applyReminderUpserted(it.reminder)
        }
    }

    suspend fun deleteReminder(
        noteId: String,
        actorTabId: String? = null,
    ): Result<DeleteReminderResponse> = withValidConfig { cfg ->
        api.deleteReminder(cfg, noteId, actorTabId).also { store.applyReminderDeleted(noteId) }
    }

    suspend fun ackReminder(
        noteId: String,
        request: AckReminderRequest,
    ): Result<ReminderNote> = withValidConfig { cfg ->
        api.ackReminder(cfg, noteId, request).also(store::applyReminderUpserted)
    }

    suspend fun ackReminderHandoff(
        noteId: String,
        updatedAt: Long? = null,
        deleted: Boolean = false,
    ): Result<Unit> = withValidConfig { cfg ->
        api.ackReminderHandoff(
            cfg,
            noteId,
            AckReminderHandoffRequest(updatedAt = updatedAt, deleted = deleted),
        )
    }

    suspend fun stageReminderMedia(
        noteId: String,
        mediaId: String,
        bytes: ByteArray,
        mimeType: String,
    ): Result<Unit> = withValidConfig { cfg ->
        api.stageReminderMedia(cfg, noteId, mediaId, bytes, mimeType)
    }

    suspend fun uploadReminderImage(
        noteId: String,
        bytes: ByteArray,
        mimeType: String,
        filename: String? = null,
        actorTabId: String? = null,
    ): Result<ReminderMediaResponse> = withValidConfig { cfg ->
        api.uploadReminderImage(cfg, noteId, bytes, mimeType, filename, actorTabId).also {
            store.applyReminderUpserted(it.reminder)
        }
    }

    suspend fun attachReminderArtifact(
        noteId: String,
        request: AttachReminderHtmlArtifactRequest,
    ): Result<ReminderMediaResponse> = withValidConfig { cfg ->
        api.attachReminderArtifact(cfg, noteId, request).also {
            store.applyReminderUpserted(it.reminder)
        }
    }

    suspend fun downloadReminderMedia(noteId: String, mediaId: String): Result<ByteArray> =
        withValidConfig { cfg ->
            api.downloadReminderMedia(cfg, noteId, mediaId)
        }

    suspend fun deleteReminderMedia(
        noteId: String,
        mediaId: String,
        actorTabId: String? = null,
    ): Result<ReminderNote> = withValidConfig { cfg ->
        api.deleteReminderMedia(cfg, noteId, mediaId, actorTabId).also(store::applyReminderUpserted)
    }

    suspend fun getUpcomingReminders(
        fromMs: Long? = null,
        toMs: Long? = null,
        days: Int? = null,
    ): Result<UpcomingRemindersResponse> = withValidConfig { cfg ->
        api.getUpcomingReminders(cfg, fromMs, toMs, days)
    }

    suspend fun checkReminderConflicts(
        request: CheckConflictsRequest,
    ): Result<CheckConflictsResponse> = withValidConfig { cfg ->
        api.checkReminderConflicts(cfg, request)
    }

    suspend fun attachTabNotes(
        tabId: String,
        noteIds: List<String>,
        notes: List<ReminderNote> = emptyList(),
    ): Result<TabNotesMutationResponse> = withValidConfig { cfg ->
        api.attachTabNotes(cfg, tabId, noteIds, notes).also { resp ->
            store.applyTabReplaced(resp.tab)
            resp.reminders.forEach(store::applyReminderUpserted)
        }
    }

    suspend fun detachTabNote(
        tabId: String,
        noteId: String,
    ): Result<TabNotesMutationResponse> = withValidConfig { cfg ->
        api.detachTabNote(cfg, tabId, noteId).also { resp ->
            store.applyTabReplaced(resp.tab)
            resp.reminders.forEach(store::applyReminderUpserted)
        }
    }

    private suspend inline fun <T> withValidConfig(
        block: (ConnectionConfig) -> T,
    ): Result<T> {
        val cfg = store.chromeState.value.config
        if (!cfg.isValid) {
            return Result.failure(IllegalStateException("Not connected to a VM daemon"))
        }
        return runCatchingCancellable { block(cfg) }
    }

    fun applyArtifactUpdate(tabId: String, artifact: HtmlArtifact) {
        store.upsertArtifact(tabId, artifact)
    }

    fun updateDaemonUpdateStatus(status: DaemonUpdateStatus?) {
        store.updateChrome {
            it.copy(
                daemonUpdateStatus = status?.takeUnless { s -> s.state == DaemonUpdatePhase.Idle },
            )
        }
    }

    fun clearBanner() {
        store.updateChrome { it.copy(bannerMessage = null) }
    }

    fun showBanner(msg: String) {
        debugRecorder?.record("error", "banner_message", msg)
        store.updateChrome { it.copy(bannerMessage = msg) }
        onOperationalError?.invoke(msg)
    }
}

class OutgoingPromptController
internal constructor(
    private val api: AgentsTermApiClient,
    private val debugRecorder: DebugRecorder?,
    private val clockMs: () -> Long,
    private val store: WorkspaceStore,
    private val showBanner: (String) -> Unit,
    private val onOperationalError: ((String) -> Unit)?,
) {
    suspend fun sendMessage(
        tabId: String,
        text: String,
        overridePermissionMode: PermissionMode? = null,
        attachmentIds: List<String> = emptyList(),
        skills: List<MessageSkillInput> = emptyList(),
        attachments: List<MessageAttachment> = emptyList(),
        clientMutationId: String? = null,
        replyTo: MessageReplyRef? = null,
    ): Result<Unit> {
        val chrome = store.chromeState.value
        val resolvedAttachments = resolveAttachments(attachments, attachmentIds)
        val mutationId = normalizeOrCreateMutationId(clientMutationId)
        val existingPending = findPending(tabId, mutationId)
        val effectiveReplyTo = replyTo ?: existingPending?.replyTo
        val target =
            existingPending?.target
                ?: if (chrome.tabs.firstOrNull { it.id == tabId }?.status == TabStatus.WORKING) {
                    OutgoingTarget.QUEUE
                } else {
                    OutgoingTarget.MESSAGE
                }
        val pendingItem =
            PendingOutgoingMessage(
                clientMutationId = mutationId,
                tabId = tabId,
                text = text,
                overridePermissionMode = overridePermissionMode,
                attachments = resolvedAttachments,
                skills = skills.map { MessageSkill(id = it.id, name = it.name) },
                skillInputs = skills,
                replyTo = effectiveReplyTo,
                createdAt = existingPending?.createdAt ?: clockMs(),
                target = target,
                deliveryState = OutgoingDeliveryState.SENDING,
            )
        store.updateTabPendingOutgoing(tabId, createIfMissing = true) {
            upsertPendingOutgoingItem(it, pendingItem)
        }
        debugRecorder?.record(
            "ui",
            "send_message",
            "Sending message to tab=$tabId len=${text.length} mut=$mutationId overrideMode=${overridePermissionMode?.wireValue ?: "none"} skills=${skills.size} replyTo=${effectiveReplyTo?.messageId ?: "none"}",
            payload = sendMessageDebugPayload(chrome, tabId, text),
        )
        return runCatchingCancellable {
            val resp =
                api.sendMessage(
                    config = chrome.config,
                    tabId = tabId,
                    text = text,
                    overridePermissionMode = overridePermissionMode,
                    attachmentIds = resolvedAttachments.map { it.id },
                    skills = skills,
                    clientMutationId = mutationId,
                    replyToMessageId = effectiveReplyTo?.messageId,
                )
            applySendMessageResponse(store, tabId, mutationId, resp)
            Unit
        }
            .onFailure { err ->
                recordFailure(tabId, mutationId, err, fallbackMessage = "Failed to send message")
            }
    }

    suspend fun interruptTab(
        tabId: String,
        processQueue: Boolean,
        text: String?,
        overridePermissionMode: PermissionMode?,
        attachmentIds: List<String>,
        skills: List<MessageSkillInput>,
        attachments: List<MessageAttachment>,
        clientMutationId: String?,
        replyTo: MessageReplyRef? = null,
    ) {
        val chrome = store.chromeState.value
        val resolvedAttachments = resolveAttachments(attachments, attachmentIds)
        val trimmedText = text?.trim().orEmpty()
        val hasPrompt = trimmedText.isNotEmpty() || resolvedAttachments.isNotEmpty()
        val mutationId = if (hasPrompt) normalizeOrCreateMutationId(clientMutationId) else null
        val effectiveReplyTo =
            if (hasPrompt) replyTo ?: mutationId?.let { findPending(tabId, it)?.replyTo } else null
        if (mutationId != null) {
            upsertPendingInterrupt(
                tabId = tabId,
                mutationId = mutationId,
                trimmedText = trimmedText,
                overridePermissionMode = overridePermissionMode,
                resolvedAttachments = resolvedAttachments,
                skills = skills,
                processQueue = processQueue,
                replyTo = effectiveReplyTo,
            )
        }
        debugRecorder?.record(
            "ui",
            "interrupt_tab",
            "Interrupting tab=$tabId processQueue=$processQueue hasText=${trimmedText.isNotEmpty()} mut=${mutationId ?: "none"} skills=${skills.size} replyTo=${effectiveReplyTo?.messageId ?: "none"}",
        )
        runCatchingCancellable {
            val updated =
                api.interruptTab(
                    config = chrome.config,
                    tabId = tabId,
                    processQueue = processQueue,
                    text = trimmedText.takeIf { it.isNotEmpty() },
                    overridePermissionMode = overridePermissionMode,
                    attachmentIds = resolvedAttachments.map { it.id },
                    skills = skills,
                    clientMutationId = mutationId,
                    replyToMessageId = effectiveReplyTo?.messageId,
                )
            if (updated != null) {
                // Interrupt with prompt targets the queue tray; once the daemon accepts it,
                // the prompt is either already in updated.queuedMessages (processQueue=false)
                // or drained into a turn (processQueue=true), so clear the pending queue row.
                store.applyTabReplaced(updated, clearPendingMutationId = mutationId)
            } else if (mutationId != null) {
                store.updateTabPendingOutgoing(tabId) { removePendingOutgoingItem(it, mutationId) }
            }
        }
            .onFailure { err ->
                if (mutationId != null) {
                    recordFailure(tabId, mutationId, err, fallbackMessage = "Failed to interrupt")
                } else {
                    showBanner(err.message ?: "Failed to interrupt")
                }
            }
    }

    suspend fun retry(tabId: String, clientMutationId: String) {
        val pending = findPending(tabId, clientMutationId) ?: return
        if (pending.deliveryState != OutgoingDeliveryState.FAILED) return
        if (pending.isInterruptWithPrompt) {
            interruptTab(
                tabId = pending.tabId,
                processQueue = pending.processQueue,
                text = pending.text.takeIf { it.isNotBlank() },
                overridePermissionMode = pending.overridePermissionMode,
                attachmentIds = emptyList(),
                skills = pending.skillInputs,
                attachments = pending.attachments,
                clientMutationId = pending.clientMutationId,
                replyTo = pending.replyTo,
            )
        } else {
            sendMessage(
                tabId = pending.tabId,
                text = pending.text,
                overridePermissionMode = pending.overridePermissionMode,
                attachmentIds = emptyList(),
                skills = pending.skillInputs,
                attachments = pending.attachments,
                clientMutationId = pending.clientMutationId,
                replyTo = pending.replyTo,
            )
        }
    }

    fun dismiss(tabId: String, clientMutationId: String) {
        store.updateTabPendingOutgoing(tabId) { removePendingOutgoingItem(it, clientMutationId) }
    }

    private fun upsertPendingInterrupt(
        tabId: String,
        mutationId: String,
        trimmedText: String,
        overridePermissionMode: PermissionMode?,
        resolvedAttachments: List<MessageAttachment>,
        skills: List<MessageSkillInput>,
        processQueue: Boolean,
        replyTo: MessageReplyRef? = null,
    ) {
        val existingPending = findPending(tabId, mutationId)
        val pendingItem =
            PendingOutgoingMessage(
                clientMutationId = mutationId,
                tabId = tabId,
                text = trimmedText,
                overridePermissionMode = overridePermissionMode,
                attachments = resolvedAttachments,
                skills = skills.map { MessageSkill(id = it.id, name = it.name) },
                skillInputs = skills,
                replyTo = replyTo ?: existingPending?.replyTo,
                createdAt = existingPending?.createdAt ?: clockMs(),
                target = OutgoingTarget.QUEUE,
                isInterruptWithPrompt = true,
                processQueue = processQueue,
                deliveryState = OutgoingDeliveryState.SENDING,
            )
        store.updateTabPendingOutgoing(tabId, createIfMissing = true) {
            upsertPendingOutgoingItem(it, pendingItem)
        }
    }

    private fun recordFailure(
        tabId: String,
        mutationId: String,
        err: Throwable,
        fallbackMessage: String,
    ) {
        val message = err.message ?: fallbackMessage
        val retryable = isRetryableSendError(err)
        debugRecorder?.record(
            "error",
            "send_message_failed",
            "Prompt send failed tab=$tabId mut=$mutationId retryable=$retryable: $message",
        )
        val marked =
            store.updateTabPendingOutgoing(tabId) {
                markPendingOutgoingItemFailed(it, mutationId, message, retryable)
            }
        if (marked) {
            onOperationalError?.invoke(message)
        }
    }

    private fun resolveAttachments(
        attachments: List<MessageAttachment>,
        attachmentIds: List<String>,
    ): List<MessageAttachment> =
        if (attachments.isNotEmpty()) attachments
        else attachmentIds.map { MessageAttachment(id = it) }

    private fun normalizeOrCreateMutationId(clientMutationId: String?): String =
        clientMutationId?.trim()?.takeIf { it.isNotEmpty() } ?: UUID.randomUUID().toString()

    private fun findPending(tabId: String, mutationId: String): PendingOutgoingMessage? =
        store.tabPendingOutgoing(tabId).firstOrNull { it.clientMutationId == mutationId }
}

private fun applySendMessageResponse(
    store: WorkspaceStore,
    tabId: String,
    mutationId: String,
    resp: SendMessageResponse,
) {
    resp.tab?.let { store.applyTabReplaced(it) }
    val userMessage = resp.userMessage
    when {
        userMessage != null ->
            store.confirmPendingOutgoing(
                tabId = tabId,
                clientMutationId = mutationId,
                serverMessageId = userMessage.id,
            )
        resp.queued == true && resp.queuedMessage != null ->
            store.updateTabPendingOutgoing(tabId) { removePendingOutgoingItem(it, mutationId) }
        resp.queued == false ->
            store.updateTabPendingOutgoing(tabId) { removePendingOutgoingItem(it, mutationId) }
        else -> Unit
    }
}

private const val HTTP_REQUEST_TIMEOUT = 408
private const val HTTP_CONFLICT = 409
private const val HTTP_TOO_MANY_REQUESTS = 429
private const val HTTP_SERVER_ERROR_MIN = 500

private fun isRetryableSendError(err: Throwable): Boolean {
    if (err !is HttpStatusException) return true
    return err.statusCode >= HTTP_SERVER_ERROR_MIN ||
        err.statusCode == HTTP_REQUEST_TIMEOUT ||
        err.statusCode == HTTP_CONFLICT ||
        err.statusCode == HTTP_TOO_MANY_REQUESTS
}

/**
 * Omits raw user input for shell tabs (and unknown tabs, failing closed) so shell commands and
 * inline secrets are never written into the debug event buffer.
 */
private fun sendMessageDebugPayload(
    chrome: WorkspaceChromeState,
    tabId: String,
    text: String,
): String? {
    val tab = chrome.tabs.firstOrNull { it.id == tabId }
    return if (tab == null || tab.agent.isShell) null else text.take(500)
}
