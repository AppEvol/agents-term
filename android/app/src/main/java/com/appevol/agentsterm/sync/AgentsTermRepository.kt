package com.appevol.agentsterm.sync

import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.AgentModelsResponse
import com.appevol.agentsterm.data.AgentUsageResponse
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.CreateTabRequest
import com.appevol.agentsterm.data.DaemonUpdatePhase
import com.appevol.agentsterm.data.DaemonUpdateStatus
import com.appevol.agentsterm.data.DebugDumpUploadRequest
import com.appevol.agentsterm.data.DebugDumpUploadResponse
import com.appevol.agentsterm.data.DeleteTabResponse
import com.appevol.agentsterm.data.FsListResponse
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.MAX_OPEN_TABS
import com.appevol.agentsterm.data.MessageAttachment
import com.appevol.agentsterm.data.MessageSkill
import com.appevol.agentsterm.data.MessageSkillInput
import com.appevol.agentsterm.data.OutgoingDeliveryState
import com.appevol.agentsterm.data.OutgoingTarget
import com.appevol.agentsterm.data.PendingDeltaBuffer
import com.appevol.agentsterm.data.PendingOutgoingMessage
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.ReviveTabResponse
import com.appevol.agentsterm.data.SendMessageResponse
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.TabMessagesResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.ToolCallStatus
import com.appevol.agentsterm.data.UpdateTabRequest
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.data.WorkspaceState
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.applyDeletedTab
import com.appevol.agentsterm.data.computeFinishedTabIdsIncremental
import com.appevol.agentsterm.data.hasSameChromeAs
import com.appevol.agentsterm.data.isShell
import com.appevol.agentsterm.data.markPendingOutgoingConfirmedOrReconcile
import com.appevol.agentsterm.data.markPendingOutgoingFailed
import com.appevol.agentsterm.data.mergeArtifactLists
import com.appevol.agentsterm.data.normalizeFsPath
import com.appevol.agentsterm.data.reconcilePendingOutgoingMap
import com.appevol.agentsterm.data.reduceWorkspaceEvent
import com.appevol.agentsterm.data.removePendingOutgoing
import com.appevol.agentsterm.data.toTabRecord
import com.appevol.agentsterm.data.upsertArtifactInWorkspace
import com.appevol.agentsterm.data.upsertPendingOutgoing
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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

private fun applyCreatedTab(
    state: WorkspaceState,
    tab: TabRecord,
    resolvedCwd: String?,
): WorkspaceState =
    state.copy(
        tabs = if (state.tabs.any { it.id == tab.id }) state.tabs else state.tabs + tab,
        selectedTabId = tab.id,
        lastCwd = resolvedCwd ?: state.lastCwd,
        messagesByTab =
            if (tab.id in state.messagesByTab) state.messagesByTab
            else state.messagesByTab + (tab.id to emptyList()),
    )

private fun applyReplacedTab(
    state: WorkspaceState,
    tab: TabRecord,
    updatedLastCwd: String? = null,
): WorkspaceState =
    state.copy(
        tabs = state.tabs.map { if (it.id == tab.id) tab else it },
        pendingOutgoingByTab =
            reconcilePendingOutgoingMap(
                pendingByTab = state.pendingOutgoingByTab,
                tabId = tab.id,
                serverMessages = state.messagesByTab[tab.id].orEmpty(),
                serverQueued = tab.queuedMessages,
            ),
        lastCwd = updatedLastCwd ?: state.lastCwd,
    )

private fun collectTabArtifacts(
    tabId: String,
    messages: List<ChatMessage>,
    topLevelArtifacts: List<HtmlArtifact>,
): List<HtmlArtifact> {
    val fromMessages = messages.flatMap { it.artifacts }
    val normalized =
        (fromMessages + topLevelArtifacts).map { art ->
            if (art.tabId.isBlank()) art.copy(tabId = tabId) else art
        }
    return mergeArtifactLists(emptyList(), normalized)
}

private fun applyRevivedTab(
    state: WorkspaceState,
    resp: ReviveTabResponse,
): WorkspaceState {
    val revived = resp.tab
    val updatedTabs =
        if (state.tabs.any { it.id == revived.id }) {
            state.tabs.map { if (it.id == revived.id) revived else it }
        } else {
            state.tabs + revived
        }
    val mergedArtifacts = collectTabArtifacts(revived.id, resp.messages, resp.artifacts)
    return state.copy(
        tabs = updatedTabs,
        closedTabs = state.closedTabs.filterNot { it.id == revived.id },
        selectedTabId = revived.id,
        messagesByTab = state.messagesByTab + (revived.id to resp.messages),
        artifactsByTab = state.artifactsByTab + (revived.id to mergedArtifacts),
    )
}

private fun applyRefreshedAgentModels(
    state: WorkspaceState,
    agent: AgentKind,
    resp: AgentModelsResponse,
): WorkspaceState {
    val info = state.serverInfo ?: return state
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
    return state.copy(serverInfo = info.copy(agents = updatedAgents))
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

private data class EnvelopeTransition(
    val nextState: WorkspaceState,
    val selectedBefore: String?,
    val selectedAfter: String?,
    val unreadVisibleTabId: String?,
)

private fun applyWorkspaceEnvelope(
    current: WorkspaceState,
    pendingDeltas: PendingDeltaBuffer,
    event: WsServerEvent,
    preferredTabId: String?,
): EnvelopeTransition =
    appTrace(AppTrace.WS_APPLY_ENVELOPE) {
        val prepped = pendingDeltas.prepareStateForEvent(current, event)
        val reduced = reduceWorkspaceEvent(prepped, event, preferredTabId = preferredTabId)
        val visibleId = reduced.activeTab?.takeIf { it.unread }?.id
        val next =
            if (visibleId == null) {
                reduced
            } else {
                // Cleared locally too, so later events do not ask again while the
                // daemon's own update is still on its way.
                reduced.copy(
                    tabs =
                        reduced.tabs.map {
                            if (it.id == visibleId) it.copy(unread = false) else it
                        },
                )
            }
        EnvelopeTransition(
            nextState = next,
            selectedBefore = current.selectedTabId,
            selectedAfter = reduced.selectedTabId,
            unreadVisibleTabId = visibleId,
        )
    }

internal fun applyTabMessagesLoaded(
    state: WorkspaceState,
    tabId: String,
    res: TabMessagesResponse,
): WorkspaceState {
    val existingMessages = state.messagesByTab[tabId].orEmpty()
    val (mergedMessages, nextHasMore) =
        applySequencedMessages(
            existing = existingMessages,
            res = res,
            existingHasMoreBefore = state.hasMoreBeforeByTab[tabId] == true,
        )
    val mergedArtifacts = collectTabArtifacts(tabId, mergedMessages, res.artifacts)
    val nextPending =
        reconcilePendingOutgoingMap(
            pendingByTab = state.pendingOutgoingByTab,
            tabId = tabId,
            serverMessages = mergedMessages,
            serverQueued = res.tab.queuedMessages,
        )
    return state.copy(
        tabs = state.tabs.map { if (it.id == res.tab.id) res.tab else it },
        messagesByTab = state.messagesByTab + (tabId to mergedMessages),
        pendingOutgoingByTab = nextPending,
        artifactsByTab = state.artifactsByTab + (tabId to mergedArtifacts),
        loadingTabIds = state.loadingTabIds - tabId,
        hasMoreBeforeByTab = state.hasMoreBeforeByTab + (tabId to nextHasMore),
        historyErrorByTab = state.historyErrorByTab - tabId,
    )
}

internal fun applyOlderTabMessagesLoaded(
    state: WorkspaceState,
    tabId: String,
    res: TabMessagesResponse,
): WorkspaceState {
    val existingMessages = state.messagesByTab[tabId].orEmpty()
    val mergedMessages =
        prependOlderMessages(
            existing = existingMessages,
            older = res.messages,
            serverArtifacts = res.artifacts,
        )
    val mergedArtifacts = collectTabArtifacts(tabId, mergedMessages, res.artifacts)
    return state.copy(
        tabs = state.tabs.map { if (it.id == res.tab.id) res.tab else it },
        messagesByTab = state.messagesByTab + (tabId to mergedMessages),
        artifactsByTab = state.artifactsByTab + (tabId to mergedArtifacts),
        loadingOlderTabIds = state.loadingOlderTabIds - tabId,
        hasMoreBeforeByTab = state.hasMoreBeforeByTab + (tabId to res.hasMore),
        olderPageErrorByTab = state.olderPageErrorByTab - tabId,
    )
}

private fun applyDeletedTabWithPendingFlush(
    state: WorkspaceState,
    pendingDeltas: PendingDeltaBuffer,
    tabId: String,
    resp: DeleteTabResponse?,
): WorkspaceState {
    val remaining = state.tabs.filterNot { it.id == tabId }
    val candidateSelected =
        if (state.selectedTabId == tabId) remaining.lastOrNull()?.id else state.selectedTabId
    val flushed =
        candidateSelected?.let { pendingDeltas.applyTo(state, tabId = it, consume = true) } ?: state
    return applyDeletedTab(
        flushed,
        tabId,
        resp?.closedTab?.toTabRecord(),
        resp?.prunedTabIds.orEmpty(),
    )
}

private fun computeReconnectDelayMs(
    baseDelayMs: Long,
    maxDelayMs: Long,
    attempt: Int,
): Long = (baseDelayMs * (1 shl attempt.coerceAtMost(4))).coerceAtMost(maxDelayMs)

private fun applyConnectingState(
    current: WorkspaceState,
    config: ConnectionConfig,
    hostChanged: Boolean,
    settings: ConnectionSettings,
): WorkspaceState =
    current.copy(
        config = config,
        lastCwd =
            if (current.config.host == config.host) current.lastCwd
            else settings.loadLastCwd(config.host),
        connectionState = ConnectionState.CONNECTING,
        connectionError = null,
        messagesByTab = if (hostChanged) emptyMap() else current.messagesByTab,
        pendingOutgoingByTab = if (hostChanged) emptyMap() else current.pendingOutgoingByTab,
        artifactsByTab = if (hostChanged) emptyMap() else current.artifactsByTab,
    )

private fun applySocketClosed(
    state: WorkspaceState,
    stayConnected: Boolean,
    isAuthFailure: Boolean,
    isInForeground: Boolean,
    reason: String?,
): WorkspaceState {
    val nextState =
        when {
            !stayConnected -> ConnectionState.DISCONNECTED
            isAuthFailure -> ConnectionState.AUTH_ERROR
            !isInForeground -> ConnectionState.DISCONNECTED
            else -> ConnectionState.ERROR
        }
    val nextError =
        if (nextState == ConnectionState.DISCONNECTED && stayConnected) {
            null
        } else {
            reason ?: "Disconnected from VM"
        }
    return state.copy(
        connectionState = nextState,
        connectionError = nextError,
    )
}

private fun hasSameConnectionChrome(prev: WorkspaceState, next: WorkspaceState): Boolean =
    prev.config === next.config &&
        prev.connectionState === next.connectionState &&
        prev.connectionError === next.connectionError &&
        prev.serverInfo === next.serverInfo

private fun hasSameTabsChrome(prev: List<TabRecord>, next: List<TabRecord>): Boolean {
    if (prev === next) return true
    if (prev.size != next.size) return false
    for (i in prev.indices) {
        if (!prev[i].hasSameChromeAs(next[i])) return false
    }
    return true
}

private fun hasSameTabChrome(
    prev: WorkspaceState,
    next: WorkspaceState,
    tabsChromeSame: Boolean,
): Boolean =
    tabsChromeSame &&
        prev.closedTabs === next.closedTabs &&
        prev.selectedTabId === next.selectedTabId &&
        prev.reopenedTabIds === next.reopenedTabIds

private fun hasSameAuxChrome(prev: WorkspaceState, next: WorkspaceState): Boolean =
    prev.lastCwd === next.lastCwd &&
        prev.loadingTabIds === next.loadingTabIds &&
        prev.bannerMessage === next.bannerMessage &&
        prev.daemonUpdateStatus === next.daemonUpdateStatus

private fun hasSameIdleTabMessages(prev: WorkspaceState, next: WorkspaceState): Boolean {
    if (prev.messagesByTab === next.messagesByTab) return true
    for (tab in next.tabs) {
        val isIdleAgent =
            !tab.agent.isShell && tab.status == TabStatus.IDLE && tab.id !in next.reopenedTabIds
        if (isIdleAgent && prev.messagesByTab[tab.id] !== next.messagesByTab[tab.id]) {
            return false
        }
    }
    return true
}

private fun canSkipChromeUpdate(
    prev: WorkspaceState,
    next: WorkspaceState,
    tabsChromeSame: Boolean,
): Boolean {
    if (prev.throughput !== next.throughput) return false
    if (!hasSameConnectionChrome(prev, next)) return false
    if (!hasSameTabChrome(prev, next, tabsChromeSame)) return false
    if (!hasSameAuxChrome(prev, next)) return false
    return hasSameIdleTabMessages(prev, next)
}

/**
 * Owns the canonical [WorkspaceState] flow and synchronizes derived flows ([chromeState],
 * [activeStatusDetail], [activeMessages], [activeArtifacts]) under a dedicated [stateLock] on the
 * caller's thread.
 *
 * Lock ordering: callers holding `AgentsTermRepository.socketLock` may call [update], acquiring
 * [stateLock] inside `socketLock`; this store never acquires `socketLock`.
 */
private class WorkspaceStateStore(initial: WorkspaceState) {
    private val stateLock = Any()
    private val _state = MutableStateFlow(initial)
    private val _chromeState = MutableStateFlow(initial.toChromeState())
    private val _activeStatusDetail = MutableStateFlow(initial.activeTab?.statusDetail)
    private val _activeMessages = MutableStateFlow(initial.activeMessages)
    private val _activePendingOutgoing = MutableStateFlow(initial.activePendingOutgoing)
    private val _activeArtifacts = MutableStateFlow(initial.activeArtifacts)

    val value: WorkspaceState
        get() = _state.value

    val state: StateFlow<WorkspaceState> = _state.asStateFlow()
    val chromeState: StateFlow<WorkspaceChromeState> = _chromeState.asStateFlow()
    val activeStatusDetail: StateFlow<String?> = _activeStatusDetail.asStateFlow()
    val activeMessages: StateFlow<List<ChatMessage>> = _activeMessages.asStateFlow()
    val activePendingOutgoing: StateFlow<List<PendingOutgoingMessage>> =
        _activePendingOutgoing.asStateFlow()
    val activeArtifacts: StateFlow<List<HtmlArtifact>> = _activeArtifacts.asStateFlow()

    fun update(transform: (WorkspaceState) -> WorkspaceState): WorkspaceState =
        synchronized(stateLock) {
            val prev = _state.value
            val next = transform(prev)
            if (next !== prev) {
                _state.value = next
                syncDerivedFlowsLocked(prev, next)
            }
            next
        }

    private fun syncDerivedFlowsLocked(prev: WorkspaceState, next: WorkspaceState) {
        val tabsChromeSame = hasSameTabsChrome(prev.tabs, next.tabs)
        if (!canSkipChromeUpdate(prev, next, tabsChromeSame)) {
            val nextFinished =
                computeFinishedTabIdsIncremental(prev, next, _chromeState.value.finishedTabIds)
            val nextChrome = next.toChromeState(finishedTabIdsOverride = nextFinished)
            if (nextChrome != _chromeState.value) {
                _chromeState.value = nextChrome
            }
        }
        if (prev.selectedTabId !== next.selectedTabId || prev.tabs !== next.tabs) {
            val nextDetail = next.activeTab?.statusDetail
            if (nextDetail != _activeStatusDetail.value) {
                _activeStatusDetail.value = nextDetail
            }
        }
        syncActiveListFlowsLocked(prev, next, tabsChromeSame)
    }

    private fun syncActiveListFlowsLocked(
        prev: WorkspaceState,
        next: WorkspaceState,
        tabsChromeSame: Boolean,
    ) {
        val activeTabChanged = prev.selectedTabId !== next.selectedTabId || !tabsChromeSame
        if (activeTabChanged || prev.messagesByTab !== next.messagesByTab) {
            val nextActiveMsgs = next.activeMessages
            if (nextActiveMsgs !== _activeMessages.value) {
                _activeMessages.value = nextActiveMsgs
            }
        }
        if (activeTabChanged || prev.pendingOutgoingByTab !== next.pendingOutgoingByTab) {
            val nextActivePending = next.activePendingOutgoing
            if (nextActivePending !== _activePendingOutgoing.value) {
                _activePendingOutgoing.value = nextActivePending
            }
        }
        if (activeTabChanged || prev.artifactsByTab !== next.artifactsByTab) {
            val nextActiveArts = next.activeArtifacts
            if (nextActiveArts !== _activeArtifacts.value) {
                _activeArtifacts.value = nextActiveArts
            }
        }
    }
}

private fun applyBenchmarkDeltaBufferedLocked(
    pendingDeltas: PendingDeltaBuffer,
    event: WsServerEvent,
    flushNow: Boolean,
    readState: () -> WorkspaceState,
    updateState: ((WorkspaceState) -> WorkspaceState) -> WorkspaceState,
    onScheduledFlush: () -> Unit,
) {
    if (event !is WsServerEvent.MessageDelta) {
        updateState { current ->
            val prepped = pendingDeltas.prepareStateForEvent(current, event)
            reduceWorkspaceEvent(prepped, event)
        }
        return
    }
    val tabId = event.tabId
    if (flushNow) {
        pendingDeltas.cancelScheduledFlush()
        pendingDeltas.recordDelta(
            event = event,
            activeTabId = null,
            flushNow = {},
            onScheduledFlush = {},
        )
        appTrace(AppTrace.WS_FLUSH_DELTAS) {
            updateState { cur -> pendingDeltas.applyTo(cur, tabId = tabId, consume = true) }
        }
        pendingDeltas.markActiveFlushed()
    } else {
        pendingDeltas.recordDelta(
            event = event,
            activeTabId = readState().activeTab?.id,
            flushNow = { id ->
                appTrace(AppTrace.WS_FLUSH_DELTAS) {
                    updateState { cur -> pendingDeltas.applyTo(cur, tabId = id, consume = true) }
                }
            },
            onScheduledFlush = onScheduledFlush,
        )
    }
}

private fun flushPendingDeltasForActiveTabLocked(
    pendingDeltas: PendingDeltaBuffer,
    readState: () -> WorkspaceState,
    updateState: ((WorkspaceState) -> WorkspaceState) -> WorkspaceState,
) {
    val activeTabId = readState().activeTab?.id ?: return
    var flushed = false
    updateState { current ->
        val next = pendingDeltas.applyTo(current, tabId = activeTabId, consume = true)
        if (next !== current) flushed = true
        next
    }
    if (flushed) pendingDeltas.markActiveFlushed()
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
    debugRecorder: DebugRecorder?,
): Result<FsListResponse> = runCatchingCancellable {
    api.listDirectories(cfg, path)
}
    .onSuccess { res ->
        debugRecorder?.record(
            "state",
            "list_directories_ok",
            "listDirectories(${path ?: "default"}) -> path=${res.path} parent=${res.parent} dirs=${res.directories.size}",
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
    stateStore: WorkspaceStateStore,
    withSocketLockIfCurrent: (() -> Unit) -> Unit,
    onSnapshotLocked: () -> Unit,
    onSnapshot: () -> Unit,
): String? {
    var transition: EnvelopeTransition? = null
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
        stateStore.update { current ->
            applyWorkspaceEnvelope(current, pendingDeltas, event, lastSavedTabId)
                .also { transition = it }
                .nextState
        }
        if (event.isLiveTailEvent) {
            event.liveTailTabId()?.let { tabId ->
                tabMessageSync.onLiveTailEventAppliedLocked(tabId, event.liveTailSeq())
            }
        }
        tabMessageSync.onWorkspaceEnvelopeAppliedLocked(event)
    }
    val applied = transition ?: return null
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
    readState: () -> WorkspaceState,
    updateState: ((WorkspaceState) -> WorkspaceState) -> WorkspaceState,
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
    val existing = readState().messagesByTab[event.tabId]
    val hasMessage =
        existing != null &&
            (existing.lastOrNull()?.id == event.messageId ||
                existing.any { it.id == event.messageId })
    if (!hasMessage) return
    pendingDeltas.recordDelta(
        event = event,
        activeTabId = readState().activeTab?.id,
        flushNow = { id ->
            appTrace(AppTrace.WS_FLUSH_DELTAS) {
                updateState { cur -> pendingDeltas.applyTo(cur, tabId = id, consume = true) }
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
    updateState: ((WorkspaceState) -> WorkspaceState) -> WorkspaceState,
    connect: (ConnectionConfig) -> Unit,
): Result<ServerInfo> = runCatchingCancellable {
    val info = api.getInfo(config)
    persistConnectionConfig(settings, config, debugRecorder)
    val savedLastCwd = settings.loadLastCwd(config.host)
    updateState {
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
        updateState {
            it.copy(
                connectionState =
                    if (err.isAuthError) ConnectionState.AUTH_ERROR else ConnectionState.ERROR,
                connectionError = err.message ?: "Unable to reach VM",
            )
        }
    }

private suspend fun executeCreateTab(
    api: AgentsTermApiClient,
    settings: ConnectionSettings,
    debugRecorder: DebugRecorder?,
    tabMessageSync: TabMessageSyncTracker,
    workspace: WorkspaceState,
    request: CreateTabRequest,
    showBanner: (String) -> Unit,
): Result<TabRecord> {
    val cfg = workspace.config
    debugRecorder?.record(
        "ui",
        "create_tab",
        "Creating tab agent=${request.agent} cwd=${request.cwd} mode=${request.permissionMode} " +
            "hasSystemPrompt=${!request.systemPrompt.isNullOrBlank()}",
    )
    return runCatchingCancellable {
        check(workspace.canCreateTab) {
            "The limit is $MAX_OPEN_TABS open tabs. Close a tab to make room."
        }
        val tab = api.createTab(cfg, request)
        settings.saveLastTabId(tab.id)
        val resolvedCwd = tab.cwd.trim().takeIf { it.isNotEmpty() }
        if (resolvedCwd != null) settings.saveLastCwd(cfg.host, resolvedCwd)
        tabMessageSync.markSyncedAndUpdate(tabId = tab.id, seq = tab.seq) {
            applyCreatedTab(it, tab, resolvedCwd)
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
    workspace: WorkspaceState,
    tabId: String,
    showBanner: (String) -> Unit,
    refreshClosedTabs: suspend () -> Result<List<TabRecord>>,
): Result<TabRecord> {
    val cfg = workspace.config
    debugRecorder?.record("ui", "revive_closed_tab", "Reviving closed tab $tabId")
    return runCatchingCancellable {
        check(workspace.canCreateTab) {
            "The limit is $MAX_OPEN_TABS open tabs. Close a tab to make room."
        }
        val resp = api.reviveClosedTab(cfg, tabId)
        settings.saveLastTabId(resp.tab.id)
        tabMessageSync.markSyncedAndUpdate(
            tabId = resp.tab.id,
            seq = resp.seq,
            hasMoreBefore = resp.hasMore,
            streamEpoch = resp.streamEpoch,
        ) {
            applyRevivedTab(it, resp)
        }
        resp.tab
    }
        .onFailure { err ->
            showBanner(err.message ?: "Failed to revive tab")
            runCatchingCancellable { refreshClosedTabs() }
        }
}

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
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    private val socketLock = Any()
    private val createTabMutex = Mutex()

    private val _state =
        WorkspaceStateStore(
            settings.loadConnection().let { cfg ->
                WorkspaceState(
                    config = cfg,
                    lastCwd = settings.loadLastCwd(cfg.host),
                )
            },
        )

    val state: StateFlow<WorkspaceState> = _state.state
    val chromeState: StateFlow<WorkspaceChromeState> = _state.chromeState
    val activeStatusDetail: StateFlow<String?> = _state.activeStatusDetail
    val activeMessages: StateFlow<List<ChatMessage>> = _state.activeMessages
    val activePendingOutgoing: StateFlow<List<PendingOutgoingMessage>> =
        _state.activePendingOutgoing
    val activeArtifacts: StateFlow<List<HtmlArtifact>> = _state.activeArtifacts

    private var tabMessageSyncRef: TabMessageSyncTracker? = null
    private val pendingDeltas =
        PendingDeltaBuffer(scope, deltaFlushIntervalMs, clockMs) { tabId, maxSeq ->
            tabMessageSyncRef?.onDeltasFlushedLocked(tabId, maxSeq)
        }
    private val tabMessageSync =
        TabMessageSyncTracker(
                scope = scope,
                lock = socketLock,
                readState = { _state.value },
                updateState = ::updateState,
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
            configProvider = { _state.value.config },
            debugRecorder = debugRecorder,
        )
    val toolCallDetails: StateFlow<Map<ToolCallDetailKey, ToolCallDetailState>> =
        toolCallDetailsCache.details
    private var webSocket: WebSocket? = null
    private var reconnectJob: Job? = null
    private var shouldStayConnected = false
    private var isInForeground = true
    private var reconnectAttempt = 0
    private var socketGeneration = 0L
    private var receivedSnapshotForGeneration = 0L
    private var lastConnectAttemptMs = 0L

    init {
        api.isAppInForeground = { synchronized(socketLock) { isInForeground } }
    }

    val outgoingPrompts: OutgoingPromptController =
        OutgoingPromptController(
            api = api,
            debugRecorder = debugRecorder,
            clockMs = clockMs,
            readState = { _state.value },
            updateState = ::updateState,
            showBanner = ::showBanner,
            onOperationalError = onOperationalError,
        )

    private fun updateState(transform: (WorkspaceState) -> WorkspaceState): WorkspaceState =
        _state.update(transform)

    internal fun replaceStateForBenchmark(state: WorkspaceState) {
        synchronized(socketLock) {
            pendingDeltas.clear()
            tabMessageSync.onSocketResetLocked(clearCachedSync = true)
            updateState { state }
        }
    }

    internal fun applyBenchmarkEvent(event: WsServerEvent) {
        synchronized(socketLock) {
            updateState { cur ->
                reduceWorkspaceEvent(pendingDeltas.prepareStateForEvent(cur, event), event)
            }
        }
    }

    internal fun applyBenchmarkDeltaBuffered(event: WsServerEvent, flushNow: Boolean = false) =
        synchronized(socketLock) {
            applyBenchmarkDeltaBufferedLocked(
                pendingDeltas,
                event,
                flushNow,
                { _state.value },
                ::updateState,
            ) {
                flushActiveTabDeltas(expectedGeneration = null)
            }
        }

    /** Answers app state inspection requests from the VM; null disables the feature entirely. */
    @Volatile var appStateHandler: AppStateRequestHandler? = null

    /** Returns a point-in-time snapshot that includes any buffered deltas not yet flushed to UI. */
    fun snapshotStateWithPendingDeltas(): WorkspaceState =
        synchronized(socketLock) { pendingDeltas.applyTo(_state.value, consume = false) }

    private fun flushActiveTabDeltas(expectedGeneration: Long?) {
        appTrace(AppTrace.WS_FLUSH_DELTAS) {
            synchronized(socketLock) {
                pendingDeltas.onScheduledFlushEntered()
                val staleLive =
                    expectedGeneration != null &&
                        (expectedGeneration != socketGeneration || !shouldStayConnected)
                if (staleLive) return@appTrace
                flushPendingDeltasForActiveTabLocked(pendingDeltas, { _state.value }, ::updateState)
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
                readState = { _state.value },
                updateState = ::updateState,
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
        updateState {
            it.copy(
                config = cfg,
                lastCwd = settings.loadLastCwd(cfg.host),
            )
        }
        if (cfg.isValid) {
            connect(cfg)
        }
    }

    suspend fun testAndConnect(config: ConnectionConfig): Result<ServerInfo> =
        executeTestAndConnect(api, settings, debugRecorder, config, ::updateState, ::connect)

    fun connect(config: ConnectionConfig = _state.value.config) {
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
            updateState {
                it.copy(connectionState = ConnectionState.DISCONNECTED)
            }
        }
        socketToClose?.close(1000, "User disconnected")
    }

    fun onBackground() {
        synchronized(socketLock) {
            isInForeground = false
            reconnectJob?.cancel()
            reconnectJob = null
            tabMessageSync.unsubscribeActiveTabLocked()
        }
    }

    fun ensureConnectedOnForeground() {
        val s = _state.value
        if (!s.config.isValid) {
            synchronized(socketLock) { isInForeground = true }
            return
        }
        val action =
            synchronized(socketLock) {
                isInForeground = true
                resolveForegroundAction(
                    connectionState = s.connectionState,
                    shouldStayConnected = shouldStayConnected,
                    hasActiveSocket = webSocket != null,
                    msSinceConnectAttempt = clockMs() - lastConnectAttemptMs,
                    graceMs = FOREGROUND_CONNECT_GRACE_MS,
                )
            }
        when (action) {
            ForegroundAction.RECONNECT -> connect(s.config)
            ForegroundAction.REFRESH_ACTIVE_TAB ->
                s.selectedTabId?.let { tabMessageSync.subscribeTab(it) }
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
            val hostChanged = isHostChanged(_state.value.config, config)
            if (hostChanged) toolCallDetailsCache.clearAll()
            tabMessageSync.onSocketResetLocked(clearCachedSync = hostChanged)
            generation = ++socketGeneration
            lastConnectAttemptMs = clockMs()
            previousSocket = webSocket
            webSocket = null
            updateState { applyConnectingState(it, config, hostChanged, settings) }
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
            updateState {
                it.copy(connectionState = ConnectionState.CONNECTED, connectionError = null)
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
            is WsServerEvent.TabSync -> handleTabSync(config, event, generation)
            is WsServerEvent.MessageDelta -> handleMessageDelta(event, generation)
            else ->
                applyEnvelopeAndDispatchEffects(
                        event = event,
                        lastSavedTabId = lastSavedTabId,
                        pendingDeltas = pendingDeltas,
                        tabMessageSync = tabMessageSync,
                        toolCallDetailsCache = toolCallDetailsCache,
                        stateStore = _state,
                        withSocketLockIfCurrent = { block ->
                            synchronized(socketLock) {
                                if (generation == socketGeneration && shouldStayConnected) block()
                            }
                        },
                        onSnapshotLocked = { receivedSnapshotForGeneration = generation },
                        onSnapshot = ::sendAppHello,
                    )
                    ?.let { markTabRead(config, it) }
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
                updateState {
                    applySocketClosed(it, stayConnected, isAuthFailure, isInForeground, reason)
                }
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
                            _state.value.selectedTabId?.let {
                                tabMessageSync.subscribeTabLocked(it)
                            }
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
        val lastSavedTabId = settings.loadLastTabId()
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

    private fun handleAppStateRequest(event: WsServerEvent.AppStateRequest, generation: Long) {
        val handler = appStateHandler ?: return
        dispatchAppStateRequest(scope, event, handler, debugRecorder) {
            synchronized(socketLock) { if (generation == socketGeneration) webSocket else null }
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
        settings.saveLastTabId(tabId)
        tabMessageSync.selectTab(tabId)
        markTabRead(_state.value.config, tabId)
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
            workspace = _state.value,
            request = request,
            showBanner = ::showBanner,
        )
    }

    /** Opens and selects a terminal tab that signs in to [tabId]'s agent. */
    suspend fun openSignInTab(tabId: String): Result<TabRecord> = createTabMutex.withLock {
        val workspace = _state.value
        val cfg = workspace.config
        debugRecorder?.record("ui", "sign_in_tab", "Opening sign-in terminal for tab=$tabId")
        runCatchingCancellable {
            check(workspace.canCreateTab) {
                "The limit is $MAX_OPEN_TABS open tabs. Close a tab to make room."
            }
            val tab = api.openSignInTab(cfg, tabId)
            settings.saveLastTabId(tab.id)
            tabMessageSync.markSyncedAndUpdate(
                tabId = tab.id,
                seq = tab.seq,
            ) {
                applyCreatedTab(it, tab, resolvedCwd = null)
            }
            tab
        }
            .onFailure { err -> showBanner(err.message ?: "Failed to open the sign-in terminal") }
    }

    suspend fun updateTab(tabId: String, request: UpdateTabRequest): Result<TabRecord> {
        val cfg = _state.value.config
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
            updateState { applyReplacedTab(it, tab, updatedLastCwd) }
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

    suspend fun updateTabSystemPrompt(tabId: String, systemPrompt: String?): Result<TabRecord> {
        val normalized = systemPrompt?.trim().orEmpty()
        debugRecorder?.record(
            "ui",
            "update_tab_system_prompt",
            "Updating tab=$tabId systemPrompt=${if (normalized.isEmpty()) "(empty)" else "len=${normalized.length}"}",
        )
        return updateTab(tabId, UpdateTabRequest(systemPrompt = normalized))
    }

    suspend fun updateTabStatus(tabId: String, status: TabStatus): Result<TabRecord> {
        debugRecorder?.record(
            "ui",
            "update_tab_status",
            "Updating tab=$tabId status=${status.wireValue}",
        )
        updateState { cur ->
            val nextReopened =
                if (status == TabStatus.IDLE) cur.reopenedTabIds + tabId
                else cur.reopenedTabIds - tabId
            cur.copy(reopenedTabIds = nextReopened)
        }
        return updateTab(tabId, UpdateTabRequest(status = status))
    }

    suspend fun refreshAgentModels(
        agent: AgentKind,
        forceRefresh: Boolean = false,
    ): Result<AgentModelsResponse> {
        val cfg = _state.value.config
        if (!cfg.isValid)
            return Result.failure(IllegalStateException("Not connected to a VM daemon"))
        return runCatchingCancellable {
            api.getAgentModels(cfg, agent, refresh = forceRefresh).also { resp ->
                updateState { applyRefreshedAgentModels(it, agent, resp) }
            }
        }
    }

    suspend fun fetchAgentUsage(agent: AgentKind): Result<AgentUsageResponse> {
        val cfg = _state.value.config
        if (!cfg.isValid)
            return Result.failure(IllegalStateException("Not connected to a VM daemon"))
        return runCatchingCancellable { api.getAgentUsage(cfg, agent) }
    }

    suspend fun deleteTab(tabId: String): Result<TabRecord?> {
        val cfg = _state.value.config
        debugRecorder?.record("ui", "delete_tab", "Deleting tab $tabId")
        return runCatchingCancellable {
            val resp = api.deleteTab(cfg, tabId)
            var nextSelected: String? = null
            synchronized(socketLock) {
                pendingDeltas.clear(tabId = tabId)
                tabMessageSync.onTabDeletedLocked(tabId)
                updateState { cur ->
                    applyDeletedTabWithPendingFlush(cur, pendingDeltas, tabId, resp).also {
                        nextSelected = it.selectedTabId
                    }
                }
            }
            toolCallDetailsCache.clearTab(tabId)
            settings.saveLastTabId(nextSelected)
            nextSelected?.let { tabMessageSync.subscribeTab(it) }
            resp.closedTab?.toTabRecord()
        }
            .onFailure { err ->
                showBanner(err.message ?: "Failed to delete tab")
            }
    }

    suspend fun refreshClosedTabs(): Result<List<TabRecord>> {
        val cfg = _state.value.config
        if (!cfg.isValid)
            return Result.failure(IllegalStateException("Not connected to a VM daemon"))
        return runCatchingCancellable {
            val resp = api.listClosedTabs(cfg)
            val closedTabs = resp.closedTabs.map { it.toTabRecord() }
            updateState { it.copy(closedTabs = closedTabs) }
            closedTabs
        }
    }

    suspend fun reviveClosedTab(tabId: String): Result<TabRecord> = createTabMutex.withLock {
        executeReviveClosedTab(
            api = api,
            settings = settings,
            debugRecorder = debugRecorder,
            tabMessageSync = tabMessageSync,
            workspace = _state.value,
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
    ): Result<Unit> =
        outgoingPrompts.sendMessage(
            tabId = tabId,
            text = text,
            overridePermissionMode = overridePermissionMode,
            attachmentIds = attachmentIds,
            skills = skills,
            attachments = attachments,
            clientMutationId = clientMutationId,
        )

    suspend fun sendStdin(
        tabId: String,
        data: String? = null,
        eof: Boolean = false,
    ): Result<Unit> {
        val cfg = _state.value.config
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
        )
    }

    suspend fun removeQueuedMessage(tabId: String, queuedId: String) {
        val cfg = _state.value.config
        debugRecorder?.record(
            "ui",
            "remove_queued_message",
            "Removing queued=$queuedId from tab=$tabId",
        )
        runCatchingCancellable {
            api.removeQueuedMessage(cfg, tabId, queuedId)?.let { updated ->
                updateState { applyReplacedTab(it, updated) }
            }
        }
            .onFailure { err -> showBanner(err.message ?: "Failed to remove queued message") }
    }

    suspend fun loadInitialDirectories(preferredPath: String?): Result<FsListResponse> =
        resolveAndPersistInitialDirectories(
            cfg = _state.value.config,
            homeCwd = _state.value.serverInfo?.defaultCwd,
            preferredPath = preferredPath,
            settings = settings,
            debugRecorder = debugRecorder,
            listDirectories = ::listDirectories,
            updateLastCwd = { path -> updateState { it.copy(lastCwd = path) } },
        )

    suspend fun listDirectories(path: String?): Result<FsListResponse> =
        fetchDirectoryListing(api, _state.value.config, path, debugRecorder)

    suspend fun uploadDebugDump(request: DebugDumpUploadRequest): Result<DebugDumpUploadResponse> {
        val cfg = _state.value.config
        if (!cfg.isValid) {
            return Result.failure(IllegalStateException("Not connected to a VM daemon"))
        }
        return runCatchingCancellable { api.uploadDebugDump(cfg, request) }
    }

    fun applyArtifactUpdate(tabId: String, artifact: HtmlArtifact) {
        updateState { upsertArtifactInWorkspace(it, tabId, artifact) }
    }

    fun updateDaemonUpdateStatus(status: DaemonUpdateStatus?) {
        updateState {
            it.copy(
                daemonUpdateStatus = status?.takeUnless { s -> s.state == DaemonUpdatePhase.Idle },
            )
        }
    }

    fun clearBanner() {
        updateState { it.copy(bannerMessage = null) }
    }

    fun showBanner(msg: String) {
        debugRecorder?.record("error", "banner_message", msg)
        updateState { it.copy(bannerMessage = msg) }
        onOperationalError?.invoke(msg)
    }
}

class OutgoingPromptController
internal constructor(
    private val api: AgentsTermApiClient,
    private val debugRecorder: DebugRecorder?,
    private val clockMs: () -> Long,
    private val readState: () -> WorkspaceState,
    private val updateState: ((WorkspaceState) -> WorkspaceState) -> WorkspaceState,
    private val showBanner: (String) -> Unit,
    private val onOperationalError: ((String) -> Unit)?,
) {
    suspend fun sendMessage(
        tabId: String,
        text: String,
        overridePermissionMode: PermissionMode?,
        attachmentIds: List<String>,
        skills: List<MessageSkillInput>,
        attachments: List<MessageAttachment>,
        clientMutationId: String?,
    ): Result<Unit> {
        val currentState = readState()
        val resolvedAttachments = resolveAttachments(attachments, attachmentIds)
        val mutationId = normalizeOrCreateMutationId(clientMutationId)
        val existingPending = findPending(currentState, tabId, mutationId)
        val target =
            existingPending?.target
                ?: if (
                    currentState.tabs.firstOrNull { it.id == tabId }?.status == TabStatus.WORKING
                ) {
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
                createdAt = existingPending?.createdAt ?: clockMs(),
                target = target,
                deliveryState = OutgoingDeliveryState.SENDING,
            )
        updateState { upsertPendingOutgoing(it, pendingItem) }
        debugRecorder?.record(
            "ui",
            "send_message",
            "Sending message to tab=$tabId len=${text.length} mut=$mutationId overrideMode=${overridePermissionMode?.wireValue ?: "none"} skills=${skills.size}",
            payload = sendMessageDebugPayload(currentState, tabId, text),
        )
        return runCatchingCancellable {
            val resp =
                api.sendMessage(
                    config = currentState.config,
                    tabId = tabId,
                    text = text,
                    overridePermissionMode = overridePermissionMode,
                    attachmentIds = resolvedAttachments.map { it.id },
                    skills = skills,
                    clientMutationId = mutationId,
                )
            updateState { applySendMessageResponse(it, tabId, mutationId, resp) }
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
    ) {
        val currentState = readState()
        val resolvedAttachments = resolveAttachments(attachments, attachmentIds)
        val trimmedText = text?.trim().orEmpty()
        val hasPrompt = trimmedText.isNotEmpty() || resolvedAttachments.isNotEmpty()
        val mutationId = if (hasPrompt) normalizeOrCreateMutationId(clientMutationId) else null
        if (mutationId != null) {
            upsertPendingInterrupt(
                currentState = currentState,
                tabId = tabId,
                mutationId = mutationId,
                trimmedText = trimmedText,
                overridePermissionMode = overridePermissionMode,
                resolvedAttachments = resolvedAttachments,
                skills = skills,
                processQueue = processQueue,
            )
        }
        debugRecorder?.record(
            "ui",
            "interrupt_tab",
            "Interrupting tab=$tabId processQueue=$processQueue hasText=${trimmedText.isNotEmpty()} mut=${mutationId ?: "none"} skills=${skills.size}",
        )
        runCatchingCancellable {
            val updated =
                api.interruptTab(
                    config = currentState.config,
                    tabId = tabId,
                    processQueue = processQueue,
                    text = trimmedText.takeIf { it.isNotEmpty() },
                    overridePermissionMode = overridePermissionMode,
                    attachmentIds = resolvedAttachments.map { it.id },
                    skills = skills,
                    clientMutationId = mutationId,
                )
            updateState { cur ->
                val withTab = if (updated != null) applyReplacedTab(cur, updated) else cur
                if (mutationId != null) {
                    // Interrupt with prompt targets the queue tray; once the daemon accepts it,
                    // the prompt is either already in updated.queuedMessages (processQueue=false)
                    // or drained into a turn (processQueue=true), so clear the pending queue row.
                    removePendingOutgoing(withTab, tabId, mutationId)
                } else {
                    withTab
                }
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
        val pending = findPending(readState(), tabId, clientMutationId) ?: return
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
            )
        }
    }

    fun dismiss(tabId: String, clientMutationId: String) {
        updateState { removePendingOutgoing(it, tabId, clientMutationId) }
    }

    private fun upsertPendingInterrupt(
        currentState: WorkspaceState,
        tabId: String,
        mutationId: String,
        trimmedText: String,
        overridePermissionMode: PermissionMode?,
        resolvedAttachments: List<MessageAttachment>,
        skills: List<MessageSkillInput>,
        processQueue: Boolean,
    ) {
        val existingPending = findPending(currentState, tabId, mutationId)
        val pendingItem =
            PendingOutgoingMessage(
                clientMutationId = mutationId,
                tabId = tabId,
                text = trimmedText,
                overridePermissionMode = overridePermissionMode,
                attachments = resolvedAttachments,
                skills = skills.map { MessageSkill(id = it.id, name = it.name) },
                skillInputs = skills,
                createdAt = existingPending?.createdAt ?: clockMs(),
                target = OutgoingTarget.QUEUE,
                isInterruptWithPrompt = true,
                processQueue = processQueue,
                deliveryState = OutgoingDeliveryState.SENDING,
            )
        updateState { upsertPendingOutgoing(it, pendingItem) }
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
        var marked = false
        updateState { cur ->
            val next = markPendingOutgoingFailed(cur, tabId, mutationId, message, retryable)
            marked = next !== cur
            next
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

    private fun findPending(
        state: WorkspaceState,
        tabId: String,
        mutationId: String,
    ): PendingOutgoingMessage? =
        state.pendingOutgoingByTab[tabId]?.firstOrNull { it.clientMutationId == mutationId }
}

private fun applySendMessageResponse(
    state: WorkspaceState,
    tabId: String,
    mutationId: String,
    resp: SendMessageResponse,
): WorkspaceState {
    val withTab = resp.tab?.let { applyReplacedTab(state, it) } ?: state
    val userMessage = resp.userMessage
    return when {
        userMessage != null ->
            markPendingOutgoingConfirmedOrReconcile(
                state = withTab,
                tabId = tabId,
                clientMutationId = mutationId,
                serverMessageId = userMessage.id,
            )
        resp.queued == true && resp.queuedMessage != null ->
            removePendingOutgoing(withTab, tabId, mutationId)
        resp.queued == false -> removePendingOutgoing(withTab, tabId, mutationId)
        else -> withTab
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
    state: WorkspaceState,
    tabId: String,
    text: String,
): String? {
    val tab = state.tabs.firstOrNull { it.id == tabId }
    return if (tab == null || tab.agent.isShell) null else text.take(500)
}
