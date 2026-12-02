package com.appevol.agentsterm.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

const val MESSAGES_PAGE_SIZE = 20
private val DEFAULT_HISTORY_RETRY_DELAYS_MS = listOf(1_000L, 2_000L, 4_000L)

internal fun shouldShowTabLoadingIndicator(state: WorkspaceState, tabId: String): Boolean {
    val hasLocalContent =
        !state.messagesByTab[tabId].isNullOrEmpty() || !state.artifactsByTab[tabId].isNullOrEmpty()
    if (hasLocalContent) return false
    if (tabId in state.historyErrorByTab) return false
    val tab = state.tabs.firstOrNull { it.id == tabId }
    return tab == null || tab.hasServerHistory
}

internal fun isTabUpToDateOnSnapshot(
    state: WorkspaceState,
    tab: TabRecord,
    knownTotalCount: Int?,
): Boolean {
    val localMessages = state.messagesByTab[tab.id].orEmpty()
    if (localMessages.isEmpty()) {
        return !tab.hasServerHistory
    }
    val lastLocal = localMessages.last()
    if (lastLocal.status == "streaming") {
        // Mutable tail may have progressed or been interrupted while disconnected.
        return false
    }
    val serverLastId = tab.lastMessageId ?: return false
    if (serverLastId != lastLocal.id) return false
    if (tab.messageCount > 0 && knownTotalCount != null && knownTotalCount != tab.messageCount) {
        return false
    }
    return true
}

internal fun computeIncrementalAfterId(messages: List<ChatMessage>): String? {
    if (messages.isEmpty()) return null
    val last = messages.last()
    return if (last.status == "streaming") {
        // Messages before the streaming tail are immutable; re-fetch only from the tail onward.
        if (messages.size >= 2) messages[messages.size - 2].id else null
    } else {
        // Tail is finalized and immutable; fetch only messages appended strictly after it.
        last.id
    }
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

private fun reconcileFetchedMessage(existing: ChatMessage?, incoming: ChatMessage): ChatMessage {
    if (existing == null) return incoming
    val reconciled =
        if (
            existing.status == "streaming" &&
                incoming.status == "streaming" &&
                existing.text.length > incoming.text.length
        ) {
            // Keep newer in-memory streaming text that arrived via WS while the GET was in flight.
            existing.copy(
                toolCalls =
                    if (incoming.toolCalls.size > existing.toolCalls.size) incoming.toolCalls
                    else existing.toolCalls,
                artifacts =
                    if (incoming.artifacts.isNotEmpty()) incoming.artifacts else existing.artifacts,
            )
        } else {
            reconcileUpdatedMessageSegments(existing, incoming)
        }
    return if (reconciled.artifacts.isEmpty() && existing.artifacts.isNotEmpty()) {
        reconciled.copy(artifacts = existing.artifacts)
    } else {
        reconciled
    }
}

private fun mergeIncrementalMessages(
    existing: List<ChatMessage>,
    incoming: List<ChatMessage>,
    anchorIdx: Int,
): List<ChatMessage> {
    val prefix = existing.subList(0, anchorIdx + 1)
    val existingTail = existing.subList(anchorIdx + 1, existing.size)
    val existingTailById = existingTail.associateBy { it.id }
    val mergedTail = ArrayList<ChatMessage>(incoming.size + existingTail.size)
    val incomingIds = HashSet<String>(incoming.size * 2)
    for (msg in incoming) {
        incomingIds.add(msg.id)
        mergedTail.add(reconcileFetchedMessage(existingTailById[msg.id], msg))
    }
    val newestIncomingTs = incoming.lastOrNull()?.createdAt ?: 0L
    for (msg in existingTail) {
        if (msg.id !in incomingIds && msg.createdAt >= newestIncomingTs) {
            mergedTail.add(msg)
        }
    }
    if (mergedTail.isEmpty() && existingTail.isEmpty()) return existing
    return ArrayList<ChatMessage>(prefix.size + mergedTail.size).apply {
        addAll(prefix)
        addAll(mergedTail)
    }
}

private fun mergePageMessages(
    existing: List<ChatMessage>,
    incoming: List<ChatMessage>,
): List<ChatMessage> {
    val existingById = existing.associateBy { it.id }
    val merged = ArrayList<ChatMessage>(incoming.size + 2)
    val incomingIds = HashSet<String>(incoming.size * 2)
    for (msg in incoming) {
        incomingIds.add(msg.id)
        merged.add(reconcileFetchedMessage(existingById[msg.id], msg))
    }
    // Preserve any newer WS messages that arrived after this page snapshot was taken on the VM.
    val newestIncomingTs = incoming.lastOrNull()?.createdAt ?: return merged
    for (msg in existing) {
        if (msg.id !in incomingIds && msg.createdAt >= newestIncomingTs) {
            merged.add(msg)
        }
    }
    return merged
}

internal fun mergeLoadedMessages(
    existing: List<ChatMessage>,
    incoming: List<ChatMessage>,
    requestedAfterId: String?,
    incremental: Boolean,
    serverArtifacts: List<HtmlArtifact>,
): List<ChatMessage> {
    val anchorIdx =
        if (requestedAfterId != null && incremental) {
            existing.indexOfLast { it.id == requestedAfterId }
        } else {
            -1
        }
    val combined =
        if (anchorIdx >= 0) {
            mergeIncrementalMessages(existing, incoming, anchorIdx)
        } else {
            mergePageMessages(existing, incoming)
        }
    return refreshMessageArtifacts(combined, serverArtifacts)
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
 * Coordinates per-tab message sync state, append-only incremental catch-up, backward pagination,
 * and automatic failure recovery (#166) for [AgentsTermRepository]. All `*Locked` methods require
 * the caller to hold [lock].
 */
internal class TabMessageSyncTracker(
    private val scope: CoroutineScope,
    private val lock: Any,
    private val readState: () -> WorkspaceState,
    private val updateState: ((WorkspaceState) -> WorkspaceState) -> WorkspaceState,
    private val pendingDeltas: PendingDeltaBuffer,
    private val api: AgentsTermApiClient,
    private val debugRecorder: DebugRecorder?,
    private val currentGeneration: () -> Long,
    private val pageSize: Int = MESSAGES_PAGE_SIZE,
    private val retryDelaysMs: List<Long> = DEFAULT_HISTORY_RETRY_DELAYS_MS,
) {
    private val syncedTabIds = mutableSetOf<String>()
    private val staleTabIds = mutableSetOf<String>()
    private val knownTotalCountByTab = mutableMapOf<String, Int>()
    private val refreshJobs = mutableMapOf<String, Job>()
    private val olderPageJobs = mutableMapOf<String, Job>()
    private val retryJobs = mutableMapOf<String, Job>()

    fun markSyncedAndUpdate(
        tabId: String,
        totalCount: Int = 0,
        hasMoreBefore: Boolean = false,
        transform: (WorkspaceState) -> WorkspaceState,
    ) {
        synchronized(lock) {
            syncedTabIds.add(tabId)
            staleTabIds.remove(tabId)
            knownTotalCountByTab[tabId] = totalCount
            retryJobs.remove(tabId)?.cancel()
            updateState { cur ->
                val next = transform(cur)
                next.copy(
                    syncedTabIds = syncedTabIds.toSet(),
                    hasMoreBeforeByTab = next.hasMoreBeforeByTab + (tabId to hasMoreBefore),
                    historyErrorByTab = next.historyErrorByTab - tabId,
                    olderPageErrorByTab = next.olderPageErrorByTab - tabId,
                )
            }
        }
    }

    fun onEnvelopeAppliedLocked(
        envelope: WsServerEnvelope,
        existedBefore: Boolean,
        selectedAfter: String?,
    ): Boolean {
        when (envelope.type) {
            "snapshot" -> onSnapshotAppliedLocked(envelope.tabs.orEmpty())
            "tab_deleted" -> envelope.tabId?.let { onTabDeletedLocked(it) }
            "tab_created" -> onTabCreatedLocked(envelope.tab)
            "message_created" -> onMessageCreatedLocked(envelope.tabId, existedBefore)
        }
        if (selectedAfter == null || isSyncedLocked(selectedAfter)) return false
        val eventTabId = envelope.tabId ?: envelope.tab?.id
        return eventTabId == selectedAfter &&
            envelope.type in setOf("message_created", "message_updated", "tab_updated")
    }

    fun dispatchEnvelopeEffects(
        envelope: WsServerEnvelope,
        selectedBefore: String?,
        selectedAfter: String?,
        activeUnsyncedNeedsRecovery: Boolean,
        onSnapshot: () -> Unit,
        onTabDeleted: (String) -> Unit,
    ) {
        when (envelope.type) {
            "tab_deleted" -> {
                envelope.tabId?.let(onTabDeleted)
                if (selectedBefore != selectedAfter) {
                    selectedAfter?.let(::refreshIfNeeded)
                }
            }
            "snapshot" -> {
                onSnapshot()
                selectedAfter?.let(::refreshIfNeeded)
            }
            "tab_created" -> {
                if (selectedBefore == null) selectedAfter?.let(::refreshIfNeeded)
            }
            else -> {
                if (activeUnsyncedNeedsRecovery) selectedAfter?.let(::refreshIfNeeded)
            }
        }
    }

    private fun onTabCreatedLocked(tab: TabRecord?) {
        if (tab == null || tab.hasServerHistory) return
        if (!readState().messagesByTab[tab.id].isNullOrEmpty()) return
        syncedTabIds.add(tab.id)
        staleTabIds.remove(tab.id)
        knownTotalCountByTab[tab.id] = 0
        updateState {
            it.copy(
                syncedTabIds = syncedTabIds.toSet(),
                hasMoreBeforeByTab = it.hasMoreBeforeByTab + (tab.id to false),
                historyErrorByTab = it.historyErrorByTab - tab.id,
            )
        }
    }

    private fun onMessageCreatedLocked(tabId: String?, existedBefore: Boolean) {
        if (tabId == null || existedBefore || tabId !in syncedTabIds) return
        val cur = knownTotalCountByTab[tabId] ?: readState().messagesByTab[tabId]?.size ?: 0
        knownTotalCountByTab[tabId] = cur + 1
    }

    private fun classifyTabOnSnapshotLocked(
        curState: WorkspaceState,
        tab: TabRecord,
        newlySyncedEmpty: MutableSet<String>,
    ) {
        if (tab.id in syncedTabIds) {
            if (isTabUpToDateOnSnapshot(curState, tab, knownTotalCountByTab[tab.id])) return
            if (curState.messagesByTab[tab.id].isNullOrEmpty()) {
                // Previously empty tab gained messages while offline: treat as unsynced so
                // selecting it shows a loading indicator instead of EmptyChatState.
                syncedTabIds.remove(tab.id)
                staleTabIds.remove(tab.id)
            } else {
                staleTabIds.add(tab.id)
            }
        } else if (!tab.hasServerHistory && curState.messagesByTab[tab.id].isNullOrEmpty()) {
            syncedTabIds.add(tab.id)
            staleTabIds.remove(tab.id)
            knownTotalCountByTab[tab.id] = 0
            newlySyncedEmpty.add(tab.id)
        }
    }

    private fun onSnapshotAppliedLocked(incomingTabs: List<TabRecord>) {
        val incomingById = incomingTabs.associateBy { it.id }
        syncedTabIds.retainAll(incomingById.keys)
        staleTabIds.retainAll(incomingById.keys)
        knownTotalCountByTab.keys.retainAll(incomingById.keys)
        cancelAllRetriesLocked()
        cancelJobsNotInLocked(incomingById.keys)

        val curState = readState()
        val newlySyncedEmpty = mutableSetOf<String>()
        for (tab in incomingTabs) {
            classifyTabOnSnapshotLocked(curState, tab, newlySyncedEmpty)
        }

        updateState { s ->
            s.copy(
                syncedTabIds = syncedTabIds.toSet(),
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

    fun onTabDeletedLocked(tabId: String) {
        syncedTabIds.remove(tabId)
        staleTabIds.remove(tabId)
        knownTotalCountByTab.remove(tabId)
        refreshJobs.remove(tabId)?.cancel()
        olderPageJobs.remove(tabId)?.cancel()
        retryJobs.remove(tabId)?.cancel()
    }

    fun needsSyncLocked(tabId: String): Boolean =
        tabId !in syncedTabIds || tabId in staleTabIds || tabId in readState().historyErrorByTab

    fun isSyncedLocked(tabId: String): Boolean = tabId in syncedTabIds

    fun selectTab(tabId: String) {
        val needsRefresh: Boolean
        synchronized(lock) {
            pendingDeltas.cancelScheduledFlush()
            cancelOtherRefreshesLocked(keepTabId = tabId)
            cancelOtherRetriesLocked(keepTabId = tabId)
            updateState { current ->
                pendingDeltas
                    .applyTo(current, tabId = tabId, consume = true)
                    .copy(selectedTabId = tabId)
            }
            pendingDeltas.markActiveFlushed()
            needsRefresh = needsSyncLocked(tabId)
        }
        if (needsRefresh) {
            refresh(tabId)
        }
    }

    /**
     * Cancels in-flight jobs on socket reset while preserving cached sync state so reconnects to
     * the same VM can skip unchanged tabs and catch up incrementally.
     */
    fun onSocketResetLocked(clearCachedSync: Boolean = false) {
        cancelOtherRefreshesLocked()
        cancelAllOlderPageJobsLocked()
        cancelAllRetriesLocked()
        if (clearCachedSync) {
            syncedTabIds.clear()
            staleTabIds.clear()
            knownTotalCountByTab.clear()
            updateState {
                it.copy(
                    syncedTabIds = emptySet(),
                    hasMoreBeforeByTab = emptyMap(),
                    historyErrorByTab = emptyMap(),
                    olderPageErrorByTab = emptyMap(),
                )
            }
        }
    }

    fun refreshIfNeeded(tabId: String) {
        val shouldRefresh = synchronized(lock) { needsSyncLocked(tabId) }
        if (shouldRefresh) {
            refresh(tabId)
        }
    }

    fun refreshOnForeground(tabId: String) {
        // Probe incrementally (or load initial page if unsynced) without clearing cached messages.
        refresh(tabId, force = false)
    }

    fun retryHistory(tabId: String) {
        synchronized(lock) {
            retryJobs.remove(tabId)?.cancel()
            updateState { it.copy(historyErrorByTab = it.historyErrorByTab - tabId) }
        }
        refresh(tabId, force = true, retryAttempt = 0)
    }

    fun refresh(tabId: String, force: Boolean = false, retryAttempt: Int = 0) {
        val cfg: ConnectionConfig
        val generation: Long
        val afterId: String?
        var jobRef: Job? = null
        synchronized(lock) {
            val currentState = readState()
            cfg = currentState.config
            if (!cfg.isValid) return
            val existing = refreshJobs[tabId]
            if (existing != null && existing.isActive) {
                if (!force) return
                existing.cancel()
            }
            retryJobs.remove(tabId)?.cancel()
            generation = currentGeneration()
            val localMessages = currentState.messagesByTab[tabId].orEmpty()
            afterId = if (tabId in syncedTabIds) computeIncrementalAfterId(localMessages) else null
            if (shouldShowTabLoadingIndicator(currentState, tabId)) {
                updateState { it.copy(loadingTabIds = it.loadingTabIds + tabId) }
            }
            val launched =
                scope.launch(start = CoroutineStart.LAZY) {
                    executeRefresh(
                        cfg = cfg,
                        tabId = tabId,
                        generation = generation,
                        afterId = afterId,
                        retryAttempt = retryAttempt,
                        jobProvider = { jobRef },
                    )
                }
            jobRef = launched
            refreshJobs[tabId] = launched
        }
        jobRef?.start()
    }

    private suspend fun executeRefresh(
        cfg: ConnectionConfig,
        tabId: String,
        generation: Long,
        afterId: String?,
        retryAttempt: Int,
        jobProvider: () -> Job?,
    ) {
        var failed = false
        try {
            runCatching { api.getTabMessages(cfg, tabId, after = afterId, limit = pageSize) }
                .onFailure { err -> if (err is CancellationException) throw err }
                .onSuccess { res -> applyRefreshSuccess(tabId, generation, afterId, res) }
                .onFailure { err ->
                    failed = true
                    applyRefreshFailure(tabId, generation, afterId, retryAttempt, err)
                }
        } finally {
            finishRefreshJob(tabId, generation, retryAttempt, failed, jobProvider())
        }
    }

    private fun applyRefreshSuccess(
        tabId: String,
        generation: Long,
        afterId: String?,
        res: TabMessagesResponse,
    ) {
        debugRecorder?.record(
            "state",
            "refresh_tab_messages_ok",
            "Loaded ${res.messages.size} messages for tab $tabId " +
                "(status=${res.tab.status}, incremental=${res.incremental}, " +
                "total=${res.totalCount}, hasMore=${res.hasMore})",
        )
        synchronized(lock) {
            if (generation != currentGeneration()) return
            syncedTabIds.add(tabId)
            staleTabIds.remove(tabId)
            pendingDeltas.clear(tabId = tabId)
            val updatedState = updateState { cur ->
                applyTabMessagesLoaded(
                        state = cur,
                        tabId = tabId,
                        res = res,
                        requestedAfterId = afterId,
                    )
                    .copy(syncedTabIds = syncedTabIds.toSet())
            }
            knownTotalCountByTab[tabId] =
                maxOf(
                    res.totalCount,
                    res.tab.messageCount,
                    updatedState.messagesByTab[tabId]?.size ?: 0,
                )
        }
    }

    private fun applyRefreshFailure(
        tabId: String,
        generation: Long,
        afterId: String?,
        retryAttempt: Int,
        err: Throwable,
    ) {
        val detail = err.message ?: err::class.java.simpleName
        debugRecorder?.record(
            "error",
            "refresh_tab_messages_failed",
            "Failed to load messages for tab $tabId (attempt=$retryAttempt, after=$afterId): $detail",
        )
        synchronized(lock) {
            if (generation != currentGeneration()) return
            updateState { it.copy(historyErrorByTab = it.historyErrorByTab + (tabId to detail)) }
        }
    }

    private fun finishRefreshJob(
        tabId: String,
        generation: Long,
        retryAttempt: Int,
        failed: Boolean,
        jobRef: Job?,
    ) {
        synchronized(lock) {
            val isCurrentJob = refreshJobs[tabId] === jobRef
            if (isCurrentJob) {
                refreshJobs.remove(tabId)
            }
            if (isCurrentJob || tabId !in refreshJobs) {
                updateState { it.copy(loadingTabIds = it.loadingTabIds - tabId) }
            }
            if (failed && isCurrentJob && canScheduleRetryLocked(tabId, generation, retryAttempt)) {
                scheduleRetryLocked(tabId, generation, retryAttempt)
            }
        }
    }

    private fun canScheduleRetryLocked(
        tabId: String,
        generation: Long,
        retryAttempt: Int,
    ): Boolean =
        generation == currentGeneration() &&
            readState().selectedTabId == tabId &&
            retryAttempt < retryDelaysMs.size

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
                .onSuccess { res -> applyOlderPageSuccess(tabId, generation, res) }
                .onFailure { err -> applyOlderPageFailure(tabId, generation, err) }
        } finally {
            synchronized(lock) {
                if (olderPageJobs[tabId] === jobProvider()) {
                    olderPageJobs.remove(tabId)
                }
                updateState { it.copy(loadingOlderTabIds = it.loadingOlderTabIds - tabId) }
            }
        }
    }

    private fun applyOlderPageSuccess(tabId: String, generation: Long, res: TabMessagesResponse) {
        debugRecorder?.record(
            "state",
            "load_older_messages_ok",
            "Prepended ${res.messages.size} earlier messages for tab $tabId " +
                "(hasMore=${res.hasMore}, total=${res.totalCount})",
        )
        synchronized(lock) {
            if (generation != currentGeneration()) return
            val updated = updateState { cur -> applyOlderTabMessagesLoaded(cur, tabId, res) }
            knownTotalCountByTab[tabId] =
                maxOf(
                    res.totalCount,
                    res.tab.messageCount,
                    updated.messagesByTab[tabId]?.size ?: 0,
                )
        }
    }

    private fun applyOlderPageFailure(tabId: String, generation: Long, err: Throwable) {
        val detail = err.message ?: err::class.java.simpleName
        debugRecorder?.record(
            "error",
            "load_older_messages_failed",
            "Failed to load earlier messages for tab $tabId: $detail",
        )
        synchronized(lock) {
            if (generation != currentGeneration()) return
            updateState {
                it.copy(olderPageErrorByTab = it.olderPageErrorByTab + (tabId to detail))
            }
        }
    }

    private fun scheduleRetryLocked(tabId: String, generation: Long, attempt: Int) {
        retryJobs.remove(tabId)?.cancel()
        val delayMs = retryDelaysMs[attempt]
        retryJobs[tabId] = scope.launch {
            delay(delayMs)
            val shouldRun =
                synchronized(lock) {
                    retryJobs.remove(tabId)
                    generation == currentGeneration() &&
                        readState().selectedTabId == tabId &&
                        needsSyncLocked(tabId) &&
                        refreshJobs[tabId]?.isActive != true
                }
            if (shouldRun) {
                refresh(tabId, force = false, retryAttempt = attempt + 1)
            }
        }
    }

    private fun cancelJobsNotInLocked(validIds: Set<String>) {
        val cancelledLoading = mutableSetOf<String>()
        val iter = refreshJobs.entries.iterator()
        while (iter.hasNext()) {
            val (id, job) = iter.next()
            if (id !in validIds) {
                iter.remove()
                job.cancel()
                cancelledLoading.add(id)
            }
        }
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
        if (cancelledLoading.isNotEmpty() || cancelledOlder.isNotEmpty()) {
            updateState {
                it.copy(
                    loadingTabIds = it.loadingTabIds - cancelledLoading,
                    loadingOlderTabIds = it.loadingOlderTabIds - cancelledOlder,
                )
            }
        }
    }

    private fun cancelOtherRefreshesLocked(keepTabId: String? = null) {
        val cancelledIds = mutableListOf<String>()
        val iter = refreshJobs.entries.iterator()
        while (iter.hasNext()) {
            val (id, job) = iter.next()
            if (id != keepTabId) {
                iter.remove()
                job.cancel()
                cancelledIds.add(id)
            }
        }
        if (cancelledIds.isNotEmpty()) {
            updateState { it.copy(loadingTabIds = it.loadingTabIds - cancelledIds.toSet()) }
        }
    }

    private fun cancelAllOlderPageJobsLocked() {
        if (olderPageJobs.isEmpty()) return
        val ids = olderPageJobs.keys.toSet()
        olderPageJobs.values.forEach { it.cancel() }
        olderPageJobs.clear()
        updateState { it.copy(loadingOlderTabIds = it.loadingOlderTabIds - ids) }
    }

    private fun cancelOtherRetriesLocked(keepTabId: String? = null) {
        val iter = retryJobs.entries.iterator()
        while (iter.hasNext()) {
            val (id, job) = iter.next()
            if (id != keepTabId) {
                iter.remove()
                job.cancel()
            }
        }
    }

    private fun cancelAllRetriesLocked() {
        retryJobs.values.forEach { it.cancel() }
        retryJobs.clear()
    }
}
