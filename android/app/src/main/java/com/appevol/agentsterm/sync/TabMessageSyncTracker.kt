package com.appevol.agentsterm.sync

import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.PendingDeltaBuffer
import com.appevol.agentsterm.data.TabMessagesResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabSyncMode
import com.appevol.agentsterm.data.WorkspaceState
import com.appevol.agentsterm.data.WsClientMessage
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.encodeAgentsTermJson
import com.appevol.agentsterm.data.hasServerHistory
import com.appevol.agentsterm.data.reconcilePendingOutgoingMap
import com.appevol.agentsterm.debug.DebugRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

const val MESSAGES_PAGE_SIZE = 20

internal val WsServerEvent.isLiveTailEvent: Boolean
    get() =
        when (this) {
            is WsServerEvent.MessageCreated,
            is WsServerEvent.MessageDelta,
            is WsServerEvent.ToolUpdate,
            is WsServerEvent.MessageUpdated,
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
            is WsServerEvent.AppStateRequest,
            is WsServerEvent.Unknown -> false
        }

internal fun WsServerEvent.liveTailTabId(): String? =
    when (this) {
        is WsServerEvent.MessageCreated -> tabId.takeIf { it.isNotBlank() }
        is WsServerEvent.MessageDelta -> tabId.takeIf { it.isNotBlank() }
        is WsServerEvent.ToolUpdate -> tabId.takeIf { it.isNotBlank() }
        is WsServerEvent.MessageUpdated -> tabId.takeIf { it.isNotBlank() }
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

internal fun shouldShowTabLoadingIndicator(state: WorkspaceState, tabId: String): Boolean {
    val hasLocalContent =
        !state.messagesByTab[tabId].isNullOrEmpty() || !state.artifactsByTab[tabId].isNullOrEmpty()
    if (hasLocalContent) return false
    if (tabId in state.historyErrorByTab) return false
    val tab = state.tabs.firstOrNull { it.id == tabId }
    return tab == null || tab.hasServerHistory
}

private fun refreshMessageArtifacts(
    messages: List<ChatMessage>,
    serverArtifacts: List<HtmlArtifact>,
): List<ChatMessage> {
    if (messages.isEmpty() || serverArtifacts.isEmpty()) return messages
    val byId = serverArtifacts.associateBy { it.id }
    var changed = false
    val updated = messages.map { msg ->
        if (msg.artifacts.isEmpty()) {
            msg
        } else {
            var msgChanged = false
            val nextArtifacts =
                msg.artifacts.map { cur ->
                    val fresh = byId[cur.id]
                    if (fresh != null && fresh != cur) {
                        msgChanged = true
                        fresh
                    } else {
                        cur
                    }
                }
            if (msgChanged) {
                changed = true
                msg.copy(artifacts = nextArtifacts)
            } else {
                msg
            }
        }
    }
    return if (changed) updated else messages
}

/**
 * Applies a sequenced `tab_sync` / `GET /api/tabs/{id}/messages` payload onto [existing] without
 * string-length or timestamp heuristics. Returns the updated message list and `hasMoreBefore` flag.
 */
internal fun applySequencedMessages(
    existing: List<ChatMessage>,
    res: TabMessagesResponse,
    existingHasMoreBefore: Boolean,
): Pair<List<ChatMessage>, Boolean> {
    val (combined, nextHasMore) =
        if (!res.incremental) {
            res.messages to res.hasMore
        } else {
            spliceIncrementalMessages(existing, res, existingHasMoreBefore)
        }
    return refreshMessageArtifacts(combined, res.artifacts) to nextHasMore
}

private fun spliceIncrementalMessages(
    existing: List<ChatMessage>,
    res: TabMessagesResponse,
    existingHasMoreBefore: Boolean,
): Pair<List<ChatMessage>, Boolean> {
    if (res.messages.isEmpty()) return existing to existingHasMoreBefore
    val prevId = res.prevMessageId ?: return res.messages to false
    val anchorIdx = existing.indexOfLast { it.id == prevId }
    if (anchorIdx < 0) return res.messages to res.hasMore
    val combined =
        ArrayList<ChatMessage>(anchorIdx + 1 + res.messages.size).apply {
            addAll(existing.subList(0, anchorIdx + 1))
            addAll(res.messages)
        }
    return combined to existingHasMoreBefore
}

internal fun prependOlderMessages(
    existing: List<ChatMessage>,
    older: List<ChatMessage>,
    serverArtifacts: List<HtmlArtifact>,
): List<ChatMessage> {
    if (older.isEmpty()) return refreshMessageArtifacts(existing, serverArtifacts)
    val existingIds = existing.mapTo(HashSet(existing.size * 2)) { it.id }
    val uniqueOlder = older.filter { it.id !in existingIds }
    if (uniqueOlder.isEmpty()) return refreshMessageArtifacts(existing, serverArtifacts)
    val combined =
        ArrayList<ChatMessage>(uniqueOlder.size + existing.size).apply {
            addAll(uniqueOlder)
            addAll(existing)
        }
    return refreshMessageArtifacts(combined, serverArtifacts)
}

/**
 * Coordinates the active-tab WebSocket live-tail plane (`tab_subscribe` / `tab_unsubscribe` <->
 * `tab_sync` + sequenced live events) and immutable HTTP backward pagination (`?before=`) for
 * [AgentsTermRepository]. All `*Locked` methods require the caller to hold [lock].
 */
internal class TabMessageSyncTracker(
    private val scope: CoroutineScope,
    private val lock: Any,
    private val readState: () -> WorkspaceState,
    private val updateState: ((WorkspaceState) -> WorkspaceState) -> WorkspaceState,
    private val pendingDeltas: PendingDeltaBuffer,
    private val api: AgentsTermApiClient,
    private val sendWsFrame: (String) -> Boolean,
    private val debugRecorder: DebugRecorder?,
    private val currentGeneration: () -> Long,
    private val pageSize: Int = MESSAGES_PAGE_SIZE,
) {
    private var currentStreamEpoch: String? = null
    private val syncedTabIds = mutableSetOf<String>()
    private val appliedSeqByTab = mutableMapOf<String, Long>()
    private var subscribedTabId: String? = null
    private var pendingSyncId: Long? = null
    private var nextSyncId: Long = 0L
    private val olderPageJobs = mutableMapOf<String, Job>()

    fun hasActiveSubscriptionLocked(): Boolean = subscribedTabId != null

    /**
     * Highest contiguous sequence reflected in `WorkspaceState` + `PendingDeltaBuffer` for [tabId].
     */
    fun effectiveSeqLocked(tabId: String): Long? {
        val applied = appliedSeqByTab[tabId] ?: return null
        val buffered = pendingDeltas.maxSeqForTab(tabId) ?: 0L
        return maxOf(applied, buffered)
    }

    /** Advances [appliedSeqByTab] whenever [PendingDeltaBuffer] flushes deltas into state. */
    fun onDeltasFlushedLocked(tabId: String, flushedMaxSeq: Long) {
        if (flushedMaxSeq <= 0L) return
        val cur = appliedSeqByTab[tabId] ?: return
        if (flushedMaxSeq > cur) {
            appliedSeqByTab[tabId] = flushedMaxSeq
        }
    }

    /** Advances [appliedSeqByTab] after applying a contiguous non-delta sequenced WS event. */
    fun onLiveTailEventAppliedLocked(tabId: String, seq: Long?) {
        if (seq == null || seq <= 0L) return
        val cur = appliedSeqByTab[tabId]
        if (cur == null || seq > cur) {
            appliedSeqByTab[tabId] = seq
        }
    }

    /**
     * Gates an incoming active-tab live-tail WS frame (`message_*` / `artifact_*`) against the
     * current subscription and [appliedSeqByTab] + [PendingDeltaBuffer].
     */
    fun classifyLiveTailEventLocked(event: WsServerEvent): LiveTailDecision {
        val tabId = event.liveTailTabId() ?: return LiveTailDecision.APPLY
        val curState = readState()
        if (curState.tabs.none { it.id == tabId }) return LiveTailDecision.DROP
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
        val currentState = readState()
        if (!currentState.config.isValid || currentState.tabs.none { it.id == tabId }) return

        val prevSubscribed = subscribedTabId
        if (prevSubscribed != null && prevSubscribed != tabId) {
            flushPendingDeltasLocked(prevSubscribed)
        }

        val syncId = ++nextSyncId
        val frame = buildSubscribeFrameLocked(tabId, syncId, forceReset)
        val showLoading = shouldShowTabLoadingIndicator(currentState, tabId)
        subscribedTabId = tabId
        pendingSyncId = syncId
        updateLoadingForSubscribeLocked(tabId, prevSubscribed, showLoading)

        if (!sendWsFrame(frame) && pendingSyncId == syncId) {
            subscribedTabId = null
            pendingSyncId = null
            if (showLoading) {
                updateState { it.copy(loadingTabIds = it.loadingTabIds - tabId) }
            }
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
    ) {
        val prevToClear = prevSubscribed?.takeIf { it != tabId }
        if (!showLoading && prevToClear == null) return
        updateState { cur ->
            val cleared =
                if (prevToClear != null) cur.loadingTabIds - prevToClear else cur.loadingTabIds
            cur.copy(loadingTabIds = if (showLoading) cleared + tabId else cleared)
        }
    }

    fun unsubscribeActiveTabLocked() {
        val currentTab = subscribedTabId
        if (currentTab != null) {
            flushPendingDeltasLocked(currentTab)
        }
        subscribedTabId = null
        pendingSyncId = null
        if (currentTab != null) {
            updateState { it.copy(loadingTabIds = it.loadingTabIds - currentTab) }
            sendWsFrame(encodeAgentsTermJson(WsClientMessage.TabUnsubscribe(tabId = currentTab)))
        }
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
        if (readState().tabs.none { it.id == tabId }) return null

        if (event.syncId == pendingSyncId) pendingSyncId = null
        event.streamEpoch.takeIf { it.isNotBlank() }?.let { currentStreamEpoch = it }
        pendingDeltas.clear(tabId = tabId)

        val mode = event.mode
        val seq = if (event.seq > 0L) event.seq else event.tab.seq
        val syncedTab = event.tab
        recordTabSyncDebug(tabId, mode, event, seq)

        syncedTabIds.add(tabId)
        appliedSeqByTab[tabId] = seq

        var unreadVisibleTabId: String? = null
        updateState { cur ->
            val next = applyTabSyncToState(cur, tabId, mode, syncedTab, event, seq)
            val (cleared, visibleId) = clearVisibleUnreadOnTab(next, tabId)
            unreadVisibleTabId = visibleId
            cleared
        }
        return unreadVisibleTabId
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

    private fun clearVisibleUnreadOnTab(
        state: WorkspaceState,
        tabId: String,
    ): Pair<WorkspaceState, String?> {
        val visibleUnread =
            state.activeTab?.takeIf { it.id == tabId && it.unread }?.id ?: return state to null
        val updated =
            state.copy(
                tabs =
                    state.tabs.map { if (it.id == visibleUnread) it.copy(unread = false) else it },
            )
        return updated to visibleUnread
    }

    private fun applyTabSyncToState(
        cur: WorkspaceState,
        tabId: String,
        mode: TabSyncMode,
        syncedTab: TabRecord,
        event: WsServerEvent.TabSync,
        seq: Long,
    ): WorkspaceState {
        if (mode == TabSyncMode.UP_TO_DATE) {
            val nextPending =
                reconcilePendingOutgoingMap(
                    pendingByTab = cur.pendingOutgoingByTab,
                    tabId = tabId,
                    serverMessages = cur.messagesByTab[tabId].orEmpty(),
                    serverQueued = syncedTab.queuedMessages,
                )
            return cur.copy(
                tabs = cur.tabs.map { if (it.id == syncedTab.id) syncedTab else it },
                pendingOutgoingByTab = nextPending,
                loadingTabIds = cur.loadingTabIds - tabId,
                syncedTabIds = syncedTabIds.toSet(),
                historyErrorByTab = cur.historyErrorByTab - tabId,
            )
        }
        val response =
            TabMessagesResponse(
                tab = syncedTab,
                messages = event.messages,
                artifacts = event.artifacts,
                hasMore = event.hasMore,
                totalCount = if (event.totalCount > 0) event.totalCount else event.messages.size,
                incremental = mode == TabSyncMode.DELTA,
                seq = seq,
                streamEpoch = event.streamEpoch,
                prevMessageId = event.prevMessageId,
            )
        return applyTabMessagesLoaded(cur, tabId, response)
            .copy(
                syncedTabIds = syncedTabIds.toSet(),
                olderPageErrorByTab =
                    if (mode == TabSyncMode.RESET) cur.olderPageErrorByTab - tabId
                    else cur.olderPageErrorByTab,
            )
    }

    fun markSyncedAndUpdate(
        tabId: String,
        seq: Long = 0L,
        hasMoreBefore: Boolean = false,
        streamEpoch: String? = null,
        subscribeAfter: Boolean = true,
        transform: (WorkspaceState) -> WorkspaceState,
    ) {
        synchronized(lock) {
            val prevSelected = readState().selectedTabId
            if (prevSelected != null && prevSelected != tabId) {
                flushPendingDeltasLocked(prevSelected)
            }
            if (!streamEpoch.isNullOrBlank() && currentStreamEpoch == null) {
                currentStreamEpoch = streamEpoch
            }
            syncedTabIds.add(tabId)
            appliedSeqByTab[tabId] = seq
            pendingDeltas.clear(tabId = tabId)
            updateState { cur ->
                transform(cur)
                    .copy(
                        syncedTabIds = syncedTabIds.toSet(),
                        hasMoreBeforeByTab = cur.hasMoreBeforeByTab + (tabId to hasMoreBefore),
                        historyErrorByTab = cur.historyErrorByTab - tabId,
                        olderPageErrorByTab = cur.olderPageErrorByTab - tabId,
                    )
            }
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
    ) {
        when (event) {
            is WsServerEvent.TabDeleted -> {
                toolCallDetailsCache.clearTab(event.tabId)
                if (selectedBefore != selectedAfter) {
                    selectedAfter?.let { subscribeTab(it) }
                }
            }
            is WsServerEvent.Snapshot -> {
                val openIds = event.tabs.mapTo(HashSet()) { it.id }
                toolCallDetailsCache.retainTabs(openIds)
                onSnapshot()
                selectedAfter?.let { subscribeTab(it) }
            }
            is WsServerEvent.TabCreated -> {
                if (selectedBefore == null) selectedAfter?.let { subscribeTab(it) }
            }
            else -> Unit
        }
    }

    private fun onTabCreatedLocked(tab: TabRecord?) {
        if (tab == null || tab.hasServerHistory || tab.seq > 0L) return
        if (!readState().messagesByTab[tab.id].isNullOrEmpty()) return
        syncedTabIds.add(tab.id)
        appliedSeqByTab[tab.id] = 0L
        updateState {
            it.copy(
                syncedTabIds = syncedTabIds.toSet(),
                hasMoreBeforeByTab = it.hasMoreBeforeByTab + (tab.id to false),
                historyErrorByTab = it.historyErrorByTab - tab.id,
            )
        }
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
        syncedTabIds.retainAll(incomingById.keys)
        if (epochChanged) appliedSeqByTab.clear()
        else appliedSeqByTab.keys.retainAll(incomingById.keys)
        cancelOlderJobsNotInLocked(incomingById.keys)

        val newlySyncedEmpty =
            reconcileTabsOnSnapshotLocked(readState(), incomingTabs, epochChanged)
        updateState { s ->
            s.copy(
                syncedTabIds = syncedTabIds.toSet(),
                loadingTabIds = emptySet(),
                hasMoreBeforeByTab =
                    s.hasMoreBeforeByTab.filterKeys { it in incomingById } +
                        newlySyncedEmpty.associateWith { false },
                historyErrorByTab =
                    s.historyErrorByTab.filterKeys {
                        it in incomingById && it !in newlySyncedEmpty
                    },
                olderPageErrorByTab = s.olderPageErrorByTab.filterKeys { it in incomingById },
            )
        }
    }

    private fun reconcileTabsOnSnapshotLocked(
        curState: WorkspaceState,
        incomingTabs: List<TabRecord>,
        epochChanged: Boolean,
    ): Set<String> {
        val newlySyncedEmpty = mutableSetOf<String>()
        for (tab in incomingTabs) {
            val localEmpty = curState.messagesByTab[tab.id].isNullOrEmpty()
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
        }
        olderPageJobs.remove(tabId)?.cancel()
    }

    fun selectTab(tabId: String) {
        synchronized(lock) {
            val prevTabId = readState().selectedTabId
            pendingDeltas.cancelScheduledFlush()
            if (prevTabId != null && prevTabId != tabId) {
                flushPendingDeltasLocked(prevTabId)
            }
            cancelOtherOlderPageJobsLocked(keepTabId = tabId)
            updateState { current ->
                pendingDeltas
                    .applyTo(current, tabId = tabId, consume = true)
                    .copy(selectedTabId = tabId)
            }
            pendingDeltas.markActiveFlushed()
            val curState = readState()
            val tab = curState.tabs.firstOrNull { it.id == tabId }
            val emptyGainedHistory =
                tab != null &&
                    curState.messagesByTab[tabId].isNullOrEmpty() &&
                    (tab.hasServerHistory || tab.seq > 0L)
            if (emptyGainedHistory) {
                syncedTabIds.remove(tabId)
                appliedSeqByTab.remove(tabId)
                updateState { it.copy(syncedTabIds = syncedTabIds.toSet()) }
            }
            val needsSubscribe =
                subscribedTabId != tabId ||
                    pendingSyncId != null ||
                    tabId in curState.historyErrorByTab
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
        cancelAllOlderPageJobsLocked()
        if (clearCachedSync) {
            currentStreamEpoch = null
            syncedTabIds.clear()
            appliedSeqByTab.clear()
            updateState {
                it.copy(
                    loadingTabIds = emptySet(),
                    syncedTabIds = emptySet(),
                    hasMoreBeforeByTab = emptyMap(),
                    historyErrorByTab = emptyMap(),
                    olderPageErrorByTab = emptyMap(),
                )
            }
        } else {
            updateState { it.copy(loadingTabIds = emptySet()) }
        }
    }

    fun retryHistory(tabId: String) {
        synchronized(lock) {
            updateState { it.copy(historyErrorByTab = it.historyErrorByTab - tabId) }
            subscribeTabLocked(tabId, forceReset = true)
        }
    }

    fun loadOlderMessages(tabId: String) {
        val cfg: ConnectionConfig
        val generation: Long
        val oldestId: String
        var jobRef: Job? = null
        synchronized(lock) {
            val currentState = readState()
            cfg = currentState.config
            if (!cfg.isValid || tabId !in syncedTabIds) return
            if (currentState.hasMoreBeforeByTab[tabId] != true) return
            if (olderPageJobs[tabId]?.isActive == true) return
            oldestId = currentState.messagesByTab[tabId]?.firstOrNull()?.id ?: return
            generation = currentGeneration()
            updateState {
                it.copy(
                    loadingOlderTabIds = it.loadingOlderTabIds + tabId,
                    olderPageErrorByTab = it.olderPageErrorByTab - tabId,
                )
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
                updateState { it.copy(loadingOlderTabIds = it.loadingOlderTabIds - tabId) }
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
            if (readState().tabs.none { it.id == tabId }) return
            updateState { cur -> applyOlderTabMessagesLoaded(cur, tabId, res) }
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
            if (readState().tabs.none { it.id == tabId }) return
            updateState {
                it.copy(olderPageErrorByTab = it.olderPageErrorByTab + (tabId to detail))
            }
        }
    }

    private fun flushPendingDeltasLocked(tabId: String) {
        updateState { cur -> pendingDeltas.applyTo(cur, tabId = tabId, consume = true) }
    }

    private fun cancelOlderJobsNotInLocked(validIds: Set<String>) {
        val cancelledOlder = mutableSetOf<String>()
        val olderIter = olderPageJobs.entries.iterator()
        while (olderIter.hasNext()) {
            val (id, job) = olderIter.next()
            if (id !in validIds) {
                olderIter.remove()
                job.cancel()
                cancelledOlder.add(id)
            }
        }
        if (cancelledOlder.isNotEmpty()) {
            updateState { it.copy(loadingOlderTabIds = it.loadingOlderTabIds - cancelledOlder) }
        }
    }

    private fun cancelOtherOlderPageJobsLocked(keepTabId: String) {
        val cancelledOlder = mutableSetOf<String>()
        val olderIter = olderPageJobs.entries.iterator()
        while (olderIter.hasNext()) {
            val (id, job) = olderIter.next()
            if (id != keepTabId) {
                olderIter.remove()
                job.cancel()
                cancelledOlder.add(id)
            }
        }
        if (cancelledOlder.isNotEmpty()) {
            updateState { it.copy(loadingOlderTabIds = it.loadingOlderTabIds - cancelledOlder) }
        }
    }

    private fun cancelAllOlderPageJobsLocked() {
        if (olderPageJobs.isEmpty()) return
        val ids = olderPageJobs.keys.toSet()
        olderPageJobs.values.forEach { it.cancel() }
        olderPageJobs.clear()
        updateState { it.copy(loadingOlderTabIds = it.loadingOlderTabIds - ids) }
    }
}
