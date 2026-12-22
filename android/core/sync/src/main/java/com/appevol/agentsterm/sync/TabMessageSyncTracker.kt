package com.appevol.agentsterm.sync

import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.PendingDeltaBuffer
import com.appevol.agentsterm.data.TabMessagesResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabSyncMode
import com.appevol.agentsterm.data.WorkspaceStore
import com.appevol.agentsterm.data.WsClientMessage
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.debug.DebugRecorder
import com.appevol.agentsterm.data.encodeAgentsTermJson
import com.appevol.agentsterm.data.hasServerHistory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

const val MESSAGES_PAGE_SIZE = 20
const val DEFAULT_SYNC_WATCHDOG_TIMEOUT_MS = 8_000L
const val MAX_SYNC_WATCHDOG_TIMEOUT_MS = 30_000L

internal fun computeSyncWatchdogTimeoutMs(
    baseTimeoutMs: Long,
    consecutiveTimeouts: Int,
): Long {
    if (baseTimeoutMs <= 0L) return 0L
    val cap = maxOf(baseTimeoutMs, MAX_SYNC_WATCHDOG_TIMEOUT_MS)
    var timeout = baseTimeoutMs
    repeat(consecutiveTimeouts.coerceAtLeast(0)) {
        if (timeout >= cap) return cap
        timeout = if (timeout > cap / 2L) cap else timeout * 2L
    }
    return timeout
}

internal val WsServerEvent.isLiveTailEvent: Boolean
    get() =
        when (this) {
            is WsServerEvent.MessageCreated,
            is WsServerEvent.MessageDelta,
            is WsServerEvent.ToolUpdate,
            is WsServerEvent.MessageUpdated,
            is WsServerEvent.MessagesTruncated,
            is WsServerEvent.ArtifactCreated,
            is WsServerEvent.ArtifactUpdated -> true

            is WsServerEvent.Snapshot,
            is WsServerEvent.TabCreated,
            is WsServerEvent.TabUpdated,
            is WsServerEvent.TabStatus,
            is WsServerEvent.TabDeleted,
            is WsServerEvent.TabSync,
            is WsServerEvent.ModelThroughput,
            is WsServerEvent.DaemonUpdateStatus,
            is WsServerEvent.DesktopStatus,
            is WsServerEvent.HostHealth,
            is WsServerEvent.ReminderCreated,
            is WsServerEvent.ReminderUpdated,
            is WsServerEvent.ReminderDeleted,
            is WsServerEvent.AppStateRequest,
            is WsServerEvent.PhoneNotesRequest,
            is WsServerEvent.Unknown -> false
        }

internal fun WsServerEvent.liveTailTabId(): String? =
    when (this) {
        is WsServerEvent.MessageCreated -> tabId.takeIf { it.isNotBlank() }
        is WsServerEvent.MessageDelta -> tabId.takeIf { it.isNotBlank() }
        is WsServerEvent.ToolUpdate -> tabId.takeIf { it.isNotBlank() }
        is WsServerEvent.MessageUpdated -> tabId.takeIf { it.isNotBlank() }
        is WsServerEvent.MessagesTruncated -> tabId.takeIf { it.isNotBlank() }
        is WsServerEvent.ArtifactCreated ->
            tabId.takeIf { it.isNotBlank() } ?: artifact.tabId.takeIf { it.isNotBlank() }
        is WsServerEvent.ArtifactUpdated ->
            tabId.takeIf { it.isNotBlank() } ?: artifact.tabId.takeIf { it.isNotBlank() }
        else -> null
    }

internal fun WsServerEvent.liveTailSeq(): Long? =
    when (this) {
        is WsServerEvent.MessageCreated -> seq.takeIf { it > 0L }
        is WsServerEvent.MessageDelta -> seq.takeIf { it > 0L }
        is WsServerEvent.ToolUpdate -> seq.takeIf { it > 0L }
        is WsServerEvent.MessageUpdated -> seq.takeIf { it > 0L }
        is WsServerEvent.MessagesTruncated -> seq.takeIf { it > 0L }
        is WsServerEvent.ArtifactCreated -> seq.takeIf { it > 0L }
        is WsServerEvent.ArtifactUpdated -> seq.takeIf { it > 0L }
        else -> null
    }

internal enum class LiveTailDecision {
    /** Apply the event directly onto state (or [PendingDeltaBuffer] for `message_delta`). */
    APPLY,

    /** Stale, duplicate, unsubscribed, or pre-`tab_sync` frame; ignore without side effects. */
    DROP,

    /** Contiguity gap detected on the subscribed tab; re-subscribe to re-sync cleanly. */
    RESUBSCRIBE,
}

internal fun shouldShowTabLoadingIndicator(store: WorkspaceStore, tabId: String): Boolean {
    val hasLocalContent =
        store.tabMessages(tabId).isNotEmpty() || store.tabArtifacts(tabId).isNotEmpty()
    if (hasLocalContent) return false
    if (store.tabHistory(tabId).historyError != null) return false
    val tab = store.latestTab(tabId)
    return tab == null || tab.hasServerHistory
}

internal fun shouldShowSyncingLatestIndicator(
    store: WorkspaceStore,
    tabId: String,
    appliedSeq: Long?,
): Boolean {
    val msgs = store.tabMessages(tabId)
    val hasLocalContent = msgs.isNotEmpty() || store.tabArtifacts(tabId).isNotEmpty()
    if (!hasLocalContent) return false
    val tab = store.latestTab(tabId) ?: return false
    if (appliedSeq == null || appliedSeq < tab.seq) return true
    return tab.status != com.appevol.agentsterm.data.TabStatus.WORKING &&
        msgs.any { it.status == com.appevol.agentsterm.data.MessageStatus.STREAMING }
}

/**
 * Coordinates the active-tab WebSocket live-tail plane (`tab_subscribe` / `tab_unsubscribe` <->
 * `tab_sync` + sequenced live events) and immutable HTTP backward pagination (`?before=`) for
 * [AgentsTermRepository]. All `*Locked` methods require the caller to hold [lock].
 */
internal class TabMessageSyncTracker(
    private val scope: CoroutineScope,
    private val lock: Any,
    private val store: WorkspaceStore,
    private val pendingDeltas: PendingDeltaBuffer,
    private val api: AgentsTermApiClient,
    private val sendWsFrame: (String) -> Boolean,
    private val debugRecorder: DebugRecorder?,
    private val currentGeneration: () -> Long,
    private val pageSize: Int = MESSAGES_PAGE_SIZE,
    private val syncWatchdogTimeoutMs: Long = DEFAULT_SYNC_WATCHDOG_TIMEOUT_MS,
    private val onSyncWatchdogTimeout: ((tabId: String, syncId: Long, generation: Long) -> Unit)? =
        null,
) {
    private var currentStreamEpoch: String? = null
    private val syncedTabIds = mutableSetOf<String>()
    private val appliedSeqByTab = mutableMapOf<String, Long>()
    private var subscribedTabId: String? = null
    private var pendingSyncId: Long? = null
    private var nextSyncId: Long = 0L
    private val olderPageJobs = mutableMapOf<String, Job>()
    private var syncWatchdogJob: Job? = null
    private var consecutiveWatchdogTimeouts: Int = 0

    fun hasActiveSubscriptionLocked(): Boolean = subscribedTabId != null

    internal fun currentSubscribedTabIdLocked(): String? = subscribedTabId

    internal fun hasPendingSyncLocked(): Boolean = pendingSyncId != null

    private fun pushSubscriptionStateToStoreLocked() {
        val pendingTabId = if (pendingSyncId != null) subscribedTabId else null
        store.syncSubscriptionState(
            subscribedTabId = subscribedTabId,
            pendingSyncTabId = pendingTabId,
            appliedSeqByTab = appliedSeqByTab,
        )
    }

    /**
     * Highest contiguous sequence reflected in [WorkspaceStore] + [PendingDeltaBuffer] for [tabId].
     */
    fun effectiveSeqLocked(tabId: String): Long? {
        val applied = appliedSeqByTab[tabId] ?: return null
        val buffered = pendingDeltas.maxSeqForTab(tabId) ?: 0L
        return maxOf(applied, buffered)
    }

    /** Advances [appliedSeqByTab] whenever [PendingDeltaBuffer] flushes deltas into store. */
    fun onDeltasFlushedLocked(tabId: String, flushedMaxSeq: Long) {
        if (flushedMaxSeq <= 0L) return
        val cur = appliedSeqByTab[tabId] ?: return
        if (flushedMaxSeq > cur) {
            appliedSeqByTab[tabId] = flushedMaxSeq
            store.updateTabAppliedSeq(tabId, flushedMaxSeq)
        }
    }

    /** Advances [appliedSeqByTab] after applying a contiguous non-delta sequenced WS event. */
    fun onLiveTailEventAppliedLocked(tabId: String, seq: Long?) {
        if (seq == null || seq <= 0L) return
        val cur = appliedSeqByTab[tabId]
        if (cur == null || seq > cur) {
            appliedSeqByTab[tabId] = seq
            store.updateTabAppliedSeq(tabId, seq)
        }
    }

    /**
     * Gates an incoming active-tab live-tail WS frame (`message_*` / `artifact_*`) against the
     * current subscription and [appliedSeqByTab] + [PendingDeltaBuffer].
     */
    fun classifyLiveTailEventLocked(event: WsServerEvent): LiveTailDecision {
        val tabId = event.liveTailTabId() ?: return LiveTailDecision.APPLY
        if (!store.hasTab(tabId)) return LiveTailDecision.DROP
        if (subscribedTabId != tabId || pendingSyncId != null) return LiveTailDecision.DROP
        val evSeq = event.liveTailSeq() ?: return LiveTailDecision.APPLY
        val effSeq = effectiveSeqLocked(tabId) ?: return LiveTailDecision.RESUBSCRIBE
        return when {
            evSeq <= effSeq -> LiveTailDecision.DROP
            evSeq == effSeq + 1L -> LiveTailDecision.APPLY
            else -> LiveTailDecision.RESUBSCRIBE
        }
    }

    /**
     * Sends `tab_subscribe` for [tabId] on the active WebSocket FIFO and marks [pendingSyncId]
     * until the matching atomic `tab_sync` arrives.
     */
    fun subscribeTab(tabId: String, forceReset: Boolean = false) {
        synchronized(lock) { subscribeTabLocked(tabId, forceReset = forceReset) }
    }

    fun subscribeTabLocked(tabId: String, forceReset: Boolean = false) {
        if (!store.chromeState.value.config.isValid || !store.hasTab(tabId)) return

        val prevSubscribed = subscribedTabId
        if (prevSubscribed != null && prevSubscribed != tabId) {
            flushPendingDeltasLocked(prevSubscribed)
        }

        val syncId = ++nextSyncId
        val generation = currentGeneration()
        val frame = buildSubscribeFrameLocked(tabId, syncId, forceReset)
        val showLoading = shouldShowTabLoadingIndicator(store, tabId)
        val afterSeq = if (forceReset || tabId !in syncedTabIds) null else appliedSeqByTab[tabId]
        val showSyncingLatest =
            !showLoading && shouldShowSyncingLatestIndicator(store, tabId, afterSeq)
        subscribedTabId = tabId
        pendingSyncId = syncId
        updateLoadingForSubscribeLocked(tabId, prevSubscribed, showLoading, showSyncingLatest)
        pushSubscriptionStateToStoreLocked()

        if (!sendWsFrame(frame) && pendingSyncId == syncId) {
            subscribedTabId = null
            pendingSyncId = null
            cancelSyncWatchdogLocked()
            if (showLoading || showSyncingLatest) {
                store.updateTabHistory(tabId) {
                    it.copy(isLoading = false, isSyncingLatest = false)
                }
            }
            pushSubscriptionStateToStoreLocked()
        } else if (pendingSyncId == syncId) {
            startSyncWatchdogLocked(tabId, syncId, generation)
        }
    }

    private fun buildSubscribeFrameLocked(
        tabId: String,
        syncId: Long,
        forceReset: Boolean,
    ): String {
        val afterSeq = if (forceReset || tabId !in syncedTabIds) null else appliedSeqByTab[tabId]
        return encodeAgentsTermJson(
            WsClientMessage.TabSubscribe(
                tabId = tabId,
                syncId = syncId,
                streamEpoch = if (afterSeq != null) currentStreamEpoch else null,
                afterSeq = afterSeq,
                limit = pageSize,
            ),
        )
    }

    private fun updateLoadingForSubscribeLocked(
        tabId: String,
        prevSubscribed: String?,
        showLoading: Boolean,
        showSyncingLatest: Boolean,
    ) {
        val prevToClear = prevSubscribed?.takeIf { it != tabId }
        if (prevToClear != null) {
            store.updateTabHistory(prevToClear) {
                it.copy(isLoading = false, isSyncingLatest = false)
            }
        }
        if (showLoading || showSyncingLatest) {
            store.updateTabHistory(tabId) {
                it.copy(
                    isLoading = showLoading || it.isLoading,
                    isSyncingLatest = showSyncingLatest,
                )
            }
        }
    }

    fun unsubscribeActiveTabLocked() {
        val currentTab = subscribedTabId
        if (currentTab != null) {
            flushPendingDeltasLocked(currentTab)
        }
        subscribedTabId = null
        pendingSyncId = null
        cancelSyncWatchdogLocked()
        if (currentTab != null) {
            store.updateTabHistory(currentTab) {
                it.copy(isLoading = false, isSyncingLatest = false)
            }
            val _ =
                sendWsFrame(
                    encodeAgentsTermJson(WsClientMessage.TabUnsubscribe(tabId = currentTab)),
                )
        }
        pushSubscriptionStateToStoreLocked()
    }

    /**
     * Resets/extends the active `tab_sync` watchdog whenever any WebSocket traffic arrives while a
     * sync response is pending, proving the underlying socket is still alive.
     */
    fun onSocketFrameReceivedLocked() {
        val tabId = subscribedTabId ?: return
        val syncId = pendingSyncId ?: return
        startSyncWatchdogLocked(tabId, syncId, currentGeneration())
    }

    /**
     * Handles a contiguity gap on [tabId] by dropping unapplied buffered deltas beyond
     * [appliedSeqByTab] and re-subscribing so the daemon sends a clean atomic `tab_sync`.
     */
    fun recoverFromGapLocked(tabId: String) {
        pendingDeltas.clear(tabId = tabId)
        subscribeTabLocked(tabId, forceReset = false)
    }

    /**
     * Applies an atomic `tab_sync` WS frame. Returns the visible tab ID if its `unread` flag was
     * cleared locally and should be acknowledged to the daemon.
     */
    fun onTabSyncLocked(event: WsServerEvent.TabSync): String? {
        val tabId = event.tabId.takeIf { it.isNotBlank() } ?: return null
        if (!matchesPendingTabSyncLocked(tabId, event.syncId)) return null
        if (!store.hasTab(tabId)) return null

        if (event.syncId == pendingSyncId) {
            pendingSyncId = null
            cancelSyncWatchdogLocked()
        }
        consecutiveWatchdogTimeouts = 0
        event.streamEpoch.takeIf { it.isNotBlank() }?.let { currentStreamEpoch = it }
        pendingDeltas.clear(tabId = tabId)

        val mode = event.mode
        val seq = if (event.seq > 0L) event.seq else event.tab.seq
        val syncedTab = event.tab
        recordTabSyncDebug(tabId, mode, event, seq)

        syncedTabIds.add(tabId)
        appliedSeqByTab[tabId] = seq

        val unreadVisible =
            if (mode == TabSyncMode.UP_TO_DATE) {
                store.applyTabSyncUpToDate(
                    tabId = tabId,
                    syncedTab = syncedTab,
                    clearVisibleUnread = true,
                )
            } else {
                val response =
                    TabMessagesResponse(
                        tab = syncedTab,
                        messages = event.messages,
                        artifacts = event.artifacts,
                        pinnedMessages = event.pinnedMessages,
                        hasMore = event.hasMore,
                        totalCount =
                            if (event.totalCount > 0) event.totalCount else event.messages.size,
                        incremental = mode == TabSyncMode.DELTA,
                        seq = seq,
                        streamEpoch = event.streamEpoch,
                        prevMessageId = event.prevMessageId,
                    )
                store.applyTabMessagesLoaded(
                    tabId = tabId,
                    res = response,
                    clearOlderPageError = mode == TabSyncMode.RESET,
                    markSynced = true,
                    clearVisibleUnread = true,
                )
            }
        pushSubscriptionStateToStoreLocked()
        return unreadVisible
    }

    private fun matchesPendingTabSyncLocked(tabId: String, syncId: Long): Boolean =
        subscribedTabId == tabId && (pendingSyncId == null || syncId == pendingSyncId)

    private fun recordTabSyncDebug(
        tabId: String,
        mode: TabSyncMode,
        event: WsServerEvent.TabSync,
        seq: Long,
    ) {
        debugRecorder?.record(
            "state",
            "tab_sync_ok",
            "Synced tab $tabId (mode=${mode.wireValue}, syncId=${event.syncId}, " +
                "msgs=${event.messages.size}, seq=$seq, hasMore=${event.hasMore})",
        )
    }

    fun markSyncedAndUpdate(
        tabId: String,
        seq: Long = 0L,
        hasMoreBefore: Boolean = false,
        streamEpoch: String? = null,
        subscribeAfter: Boolean = true,
        applyUpdate: (WorkspaceStore) -> Unit,
    ) {
        synchronized(lock) {
            val prevSelected = store.chromeState.value.selectedTabId
            if (prevSelected != null && prevSelected != tabId) {
                flushPendingDeltasLocked(prevSelected)
            }
            if (!streamEpoch.isNullOrBlank() && currentStreamEpoch == null) {
                currentStreamEpoch = streamEpoch
            }
            syncedTabIds.add(tabId)
            appliedSeqByTab[tabId] = seq
            pendingDeltas.clear(tabId = tabId)
            applyUpdate(store)
            store.updateTabHistory(tabId) {
                it.copy(
                    isLoading = false,
                    isSynced = true,
                    isSyncingLatest = false,
                    hasMoreBefore = hasMoreBefore,
                    historyError = null,
                    olderPageError = null,
                )
            }
            pushSubscriptionStateToStoreLocked()
            if (subscribeAfter && subscribedTabId != tabId) {
                subscribeTabLocked(tabId, forceReset = false)
            }
        }
    }

    fun onWorkspaceEnvelopeAppliedLocked(event: WsServerEvent) {
        when (event) {
            is WsServerEvent.Snapshot -> onSnapshotAppliedLocked(event.tabs, event.streamEpoch)
            is WsServerEvent.TabDeleted -> onTabDeletedLocked(event.tabId)
            is WsServerEvent.TabCreated -> onTabCreatedLocked(event.tab)
            else -> Unit
        }
    }

    fun dispatchWorkspaceEnvelopeEffects(
        event: WsServerEvent,
        selectedBefore: String?,
        selectedAfter: String?,
        onSnapshot: () -> Unit,
        toolCallDetailsCache: ToolCallDetailsCache,
        shouldSubscribeActiveTab: Boolean = true,
    ) =
        applyWorkspaceEnvelopeEffects(
            event = event,
            selectedBefore = selectedBefore,
            selectedAfter = selectedAfter,
            onSnapshot = onSnapshot,
            toolCallDetailsCache = toolCallDetailsCache,
            shouldSubscribeActiveTab = shouldSubscribeActiveTab,
            subscribeTab = ::subscribeTab,
        )

    private fun onTabCreatedLocked(tab: TabRecord?) {
        if (tab == null || tab.hasServerHistory || tab.seq > 0L) return
        if (store.tabMessages(tab.id).isNotEmpty()) return
        syncedTabIds.add(tab.id)
        appliedSeqByTab[tab.id] = 0L
        store.updateTabHistory(tab.id) {
            it.copy(
                isSynced = true,
                isSyncingLatest = false,
                hasMoreBefore = false,
                historyError = null,
            )
        }
        pushSubscriptionStateToStoreLocked()
    }

    private fun onSnapshotAppliedLocked(
        incomingTabs: List<TabRecord>,
        streamEpoch: String?,
    ) {
        val incomingEpoch = streamEpoch?.takeIf { it.isNotBlank() }
        val epochChanged =
            currentStreamEpoch != null &&
                incomingEpoch != null &&
                incomingEpoch != currentStreamEpoch
        if (incomingEpoch != null) currentStreamEpoch = incomingEpoch

        val incomingById = incomingTabs.associateBy { it.id }
        subscribedTabId = null
        pendingSyncId = null
        cancelSyncWatchdogLocked()
        syncedTabIds.retainAll(incomingById.keys)
        if (epochChanged) appliedSeqByTab.clear()
        else appliedSeqByTab.keys.retainAll(incomingById.keys)
        cancelOlderJobsNotInLocked(incomingById.keys)

        val newlySyncedEmpty = reconcileTabsOnSnapshotLocked(incomingTabs, epochChanged)
        for (tab in incomingTabs) {
            val isNewlyEmpty = tab.id in newlySyncedEmpty
            val isSynced = tab.id in syncedTabIds
            store.updateTabHistory(tab.id) { prev ->
                prev.copy(
                    isLoading = false,
                    isSynced = isSynced,
                    isSyncingLatest = false,
                    hasMoreBefore = if (isNewlyEmpty) false else prev.hasMoreBefore,
                    historyError = if (isNewlyEmpty) null else prev.historyError,
                )
            }
        }
        pushSubscriptionStateToStoreLocked()
    }

    private fun reconcileTabsOnSnapshotLocked(
        incomingTabs: List<TabRecord>,
        epochChanged: Boolean,
    ): Set<String> {
        val newlySyncedEmpty = mutableSetOf<String>()
        for (tab in incomingTabs) {
            val localEmpty = store.tabMessages(tab.id).isEmpty()
            val serverHasHistory = tab.hasServerHistory || tab.seq > 0L
            when {
                tab.id in syncedTabIds && localEmpty && serverHasHistory -> {
                    syncedTabIds.remove(tab.id)
                    appliedSeqByTab.remove(tab.id)
                }
                tab.id in syncedTabIds && epochChanged && localEmpty -> {
                    appliedSeqByTab[tab.id] = 0L
                }
                tab.id !in syncedTabIds && localEmpty && !serverHasHistory -> {
                    syncedTabIds.add(tab.id)
                    appliedSeqByTab[tab.id] = 0L
                    newlySyncedEmpty.add(tab.id)
                }
            }
        }
        return newlySyncedEmpty
    }

    fun onTabDeletedLocked(tabId: String) {
        syncedTabIds.remove(tabId)
        appliedSeqByTab.remove(tabId)
        if (subscribedTabId == tabId) {
            subscribedTabId = null
            pendingSyncId = null
            cancelSyncWatchdogLocked()
        }
        olderPageJobs.remove(tabId)?.cancel()
        pushSubscriptionStateToStoreLocked()
    }

    fun selectTab(tabId: String) {
        synchronized(lock) {
            val prevTabId = store.chromeState.value.selectedTabId
            pendingDeltas.cancelScheduledFlush()
            if (prevTabId != null && prevTabId != tabId) {
                flushPendingDeltasLocked(prevTabId)
            }
            cancelOtherOlderPageJobsLocked(keepTabId = tabId)
            pendingDeltas.applyToStore(store, tabId = tabId, consume = true)
            store.updateChrome { it.copy(selectedTabId = tabId) }
            pendingDeltas.markActiveFlushed()

            val tab = store.latestTab(tabId)
            val emptyGainedHistory =
                tab != null &&
                    store.tabMessages(tabId).isEmpty() &&
                    (tab.hasServerHistory || tab.seq > 0L)
            if (emptyGainedHistory) {
                syncedTabIds.remove(tabId)
                appliedSeqByTab.remove(tabId)
                store.updateTabHistory(tabId) { it.copy(isSynced = false) }
            }
            val needsSubscribe =
                subscribedTabId != tabId ||
                    pendingSyncId != null ||
                    store.tabHistory(tabId).historyError != null
            if (needsSubscribe) {
                subscribeTabLocked(tabId, forceReset = false)
            }
        }
    }

    /**
     * Clears active socket subscription state on disconnect/reconnect while preserving cached sync
     * cursors so reconnects to the same daemon epoch can catch up via `tab_sync` `"up_to_date"` /
     * `"delta"`.
     */
    fun onSocketResetLocked(clearCachedSync: Boolean = false) {
        subscribedTabId = null
        pendingSyncId = null
        cancelSyncWatchdogLocked()
        cancelAllOlderPageJobsLocked()
        if (clearCachedSync) {
            consecutiveWatchdogTimeouts = 0
            currentStreamEpoch = null
            syncedTabIds.clear()
            appliedSeqByTab.clear()
        }
        store.resetAllTabHistory(clearCachedSync = clearCachedSync)
        pushSubscriptionStateToStoreLocked()
    }

    fun retryHistory(tabId: String) {
        synchronized(lock) {
            store.updateTabHistory(tabId) { it.copy(historyError = null) }
            subscribeTabLocked(tabId, forceReset = true)
        }
    }

    fun loadOlderMessages(tabId: String) {
        val cfg: ConnectionConfig
        val generation: Long
        val oldestId: String
        var jobRef: Job? = null
        synchronized(lock) {
            cfg = store.chromeState.value.config
            if (!cfg.isValid || tabId !in syncedTabIds) return
            if (!store.tabHistory(tabId).hasMoreBefore) return
            if (olderPageJobs[tabId]?.isActive == true) return
            oldestId = store.tabMessages(tabId).firstOrNull()?.id ?: return
            generation = currentGeneration()
            store.updateTabHistory(tabId) {
                it.copy(isLoadingOlder = true, olderPageError = null)
            }
            val launched =
                scope.launch(start = CoroutineStart.LAZY) {
                    executeLoadOlderPage(cfg, tabId, generation, oldestId) { jobRef }
                }
            jobRef = launched
            olderPageJobs[tabId] = launched
        }
        jobRef?.start()
    }

    private suspend fun executeLoadOlderPage(
        cfg: ConnectionConfig,
        tabId: String,
        generation: Long,
        oldestId: String,
        jobProvider: () -> Job?,
    ) {
        try {
            runCatching { api.getTabMessages(cfg, tabId, before = oldestId, limit = pageSize) }
                .onFailure { err -> if (err is CancellationException) throw err }
                .onSuccess { res -> applyOlderPageSuccess(tabId, generation, res, jobProvider()) }
                .onFailure { err -> applyOlderPageFailure(tabId, generation, err, jobProvider()) }
        } finally {
            synchronized(lock) {
                if (olderPageJobs[tabId] === jobProvider()) {
                    olderPageJobs.remove(tabId)
                }
                store.updateTabHistory(tabId) { it.copy(isLoadingOlder = false) }
            }
        }
    }

    private fun applyOlderPageSuccess(
        tabId: String,
        generation: Long,
        res: TabMessagesResponse,
        jobRef: Job?,
    ) {
        debugRecorder?.record(
            "state",
            "load_older_messages_ok",
            "Prepended ${res.messages.size} earlier messages for tab $tabId " +
                "(hasMore=${res.hasMore}, total=${res.totalCount})",
        )
        synchronized(lock) {
            if (generation != currentGeneration()) return
            if (olderPageJobs[tabId] !== jobRef) return
            if (!store.hasTab(tabId)) return
            store.applyOlderTabMessagesLoaded(tabId, res)
        }
    }

    private fun applyOlderPageFailure(
        tabId: String,
        generation: Long,
        err: Throwable,
        jobRef: Job?,
    ) {
        val detail = err.message ?: err::class.java.simpleName
        debugRecorder?.record(
            "error",
            "load_older_messages_failed",
            "Failed to load earlier messages for tab $tabId: $detail",
        )
        synchronized(lock) {
            if (generation != currentGeneration()) return
            if (olderPageJobs[tabId] !== jobRef) return
            if (!store.hasTab(tabId)) return
            store.updateTabHistory(tabId) { it.copy(olderPageError = detail) }
        }
    }

    private fun flushPendingDeltasLocked(tabId: String) {
        pendingDeltas.applyToStore(store, tabId = tabId, consume = true)
    }

    private fun cancelOlderJobsNotInLocked(validIds: Set<String>) {
        val olderIter = olderPageJobs.entries.iterator()
        while (olderIter.hasNext()) {
            val (id, job) = olderIter.next()
            if (id !in validIds) {
                olderIter.remove()
                job.cancel()
                store.updateTabHistory(id) { it.copy(isLoadingOlder = false) }
            }
        }
    }

    private fun cancelOtherOlderPageJobsLocked(keepTabId: String) {
        val olderIter = olderPageJobs.entries.iterator()
        while (olderIter.hasNext()) {
            val (id, job) = olderIter.next()
            if (id != keepTabId) {
                olderIter.remove()
                job.cancel()
                store.updateTabHistory(id) { it.copy(isLoadingOlder = false) }
            }
        }
    }

    private fun startSyncWatchdogLocked(tabId: String, syncId: Long, generation: Long) {
        cancelSyncWatchdogLocked()
        val callback = onSyncWatchdogTimeout ?: return
        val timeoutMs =
            computeSyncWatchdogTimeoutMs(
                baseTimeoutMs = syncWatchdogTimeoutMs,
                consecutiveTimeouts = consecutiveWatchdogTimeouts,
            )
        if (timeoutMs <= 0L) return
        var jobRef: Job? = null
        val launched =
            scope.launch(start = CoroutineStart.LAZY) {
                delay(timeoutMs)
                val timedOut =
                    synchronized(lock) {
                        val matchesSubscription =
                            pendingSyncId == syncId && subscribedTabId == tabId
                        if (
                            syncWatchdogJob === jobRef &&
                                matchesSubscription &&
                                currentGeneration() == generation
                        ) {
                            syncWatchdogJob = null
                            consecutiveWatchdogTimeouts++
                            true
                        } else {
                            false
                        }
                    }
                if (timedOut) {
                    callback(tabId, syncId, generation)
                }
            }
        jobRef = launched
        syncWatchdogJob = launched
        launched.start()
    }

    private fun cancelSyncWatchdogLocked() {
        syncWatchdogJob?.cancel()
        syncWatchdogJob = null
    }

    private fun cancelAllOlderPageJobsLocked() {
        if (olderPageJobs.isEmpty()) return
        val ids = olderPageJobs.keys.toSet()
        olderPageJobs.values.forEach { it.cancel() }
        olderPageJobs.clear()
        for (id in ids) {
            store.updateTabHistory(id) { it.copy(isLoadingOlder = false) }
        }
    }
}

private fun applyWorkspaceEnvelopeEffects(
    event: WsServerEvent,
    selectedBefore: String?,
    selectedAfter: String?,
    onSnapshot: () -> Unit,
    toolCallDetailsCache: ToolCallDetailsCache,
    shouldSubscribeActiveTab: Boolean,
    subscribeTab: (String) -> Unit,
) {
    when (event) {
        is WsServerEvent.TabDeleted -> {
            toolCallDetailsCache.clearTab(event.tabId)
            if (shouldSubscribeActiveTab && selectedBefore != selectedAfter) {
                selectedAfter?.let(subscribeTab)
            }
        }
        is WsServerEvent.Snapshot -> {
            val openIds = event.tabs.mapTo(HashSet()) { it.id }
            toolCallDetailsCache.retainTabs(openIds)
            onSnapshot()
            if (shouldSubscribeActiveTab) {
                selectedAfter?.let(subscribeTab)
            }
        }
        is WsServerEvent.TabCreated -> {
            if (shouldSubscribeActiveTab && selectedBefore == null) {
                selectedAfter?.let(subscribeTab)
            }
        }
        else -> Unit
    }
}
