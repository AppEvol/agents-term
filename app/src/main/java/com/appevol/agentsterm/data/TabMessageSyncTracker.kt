package com.appevol.agentsterm.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal fun shouldShowTabLoadingIndicator(state: WorkspaceState, tabId: String): Boolean {
    val hasLocalContent =
        !state.messagesByTab[tabId].isNullOrEmpty() || !state.artifactsByTab[tabId].isNullOrEmpty()
    if (hasLocalContent) return false
    val tab = state.tabs.firstOrNull { it.id == tabId }
    return tab == null || !tab.isLikelyEmpty
}

/**
 * Coordinates per-tab message sync state and in-flight refresh jobs for [AgentsTermRepository]. All
 * `*Locked` methods require the caller to hold [lock].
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
) {
    private val syncedTabIds = mutableSetOf<String>()
    private val refreshJobs = mutableMapOf<String, Job>()

    fun markSyncedAndUpdate(tabId: String, transform: (WorkspaceState) -> WorkspaceState) {
        synchronized(lock) {
            syncedTabIds.add(tabId)
            updateState(transform)
        }
    }

    fun onEnvelopeLocked(envelope: WsServerEnvelope) {
        when (envelope.type) {
            "snapshot" -> syncedTabIds.clear()
            "tab_deleted" -> envelope.tabId?.let { onTabDeletedLocked(it) }
        }
    }

    fun onTabDeletedLocked(tabId: String) {
        syncedTabIds.remove(tabId)
        refreshJobs.remove(tabId)?.cancel()
    }

    fun selectTab(tabId: String) {
        val needsRefresh: Boolean
        synchronized(lock) {
            pendingDeltas.cancelScheduledFlush()
            cancelOtherRefreshesLocked(keepTabId = tabId)
            updateState { current ->
                pendingDeltas
                    .applyTo(current, tabId = tabId, consume = true)
                    .copy(
                        selectedTabId = tabId,
                    )
            }
            pendingDeltas.markActiveFlushed()
            needsRefresh = tabId !in syncedTabIds
        }
        if (needsRefresh) {
            refresh(tabId)
        }
    }

    fun resetLocked() {
        syncedTabIds.clear()
        cancelOtherRefreshesLocked()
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

    fun refresh(tabId: String, force: Boolean = false) {
        val cfg: ConnectionConfig
        val generation: Long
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
            generation = currentGeneration()
            if (shouldShowTabLoadingIndicator(currentState, tabId)) {
                updateState { it.copy(loadingTabIds = it.loadingTabIds + tabId) }
            }
            val launched =
                scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        runCatching { api.getTabMessages(cfg, tabId) }
                            .onFailure { err -> if (err is CancellationException) throw err }
                            .onSuccess { res ->
                                debugRecorder?.record(
                                    "state",
                                    "refresh_tab_messages_ok",
                                    "Loaded ${res.messages.size} messages for tab $tabId (status=${res.tab.status})",
                                )
                                synchronized(lock) {
                                    if (generation != currentGeneration()) return@synchronized
                                    syncedTabIds.add(tabId)
                                    pendingDeltas.clear(tabId = tabId)
                                    updateState { applyTabMessagesLoaded(it, tabId, res) }
                                }
                            }
                            .onFailure { err ->
                                debugRecorder?.record(
                                    "error",
                                    "refresh_tab_messages_failed",
                                    "Failed to load messages for tab $tabId: ${err.message ?: err::class.java.simpleName}",
                                )
                            }
                    } finally {
                        synchronized(lock) {
                            val isCurrentJob = refreshJobs[tabId] === jobRef
                            if (isCurrentJob) {
                                refreshJobs.remove(tabId)
                            }
                            if (isCurrentJob || tabId !in refreshJobs) {
                                updateState { it.copy(loadingTabIds = it.loadingTabIds - tabId) }
                            }
                        }
                    }
                }
            jobRef = launched
            refreshJobs[tabId] = launched
        }
        jobRef?.start()
    }
}
