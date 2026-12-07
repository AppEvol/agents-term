package com.appevol.agentsterm.data

import com.appevol.agentsterm.trace.AppTrace
import com.appevol.agentsterm.trace.appTrace

const val MAX_OPEN_TABS = 10
const val MAX_CLOSED_TABS = 50
const val CLOSED_TAB_RETENTION_MS = 24L * 60L * 60L * 1000L

/** What a tab is doing from the user's point of view. Every tab is in exactly one of these. */
enum class TabActivity {
    /** The agent is running a turn. */
    WORKING,

    /** The agent's turn ended and it is waiting for the next message. */
    WAITING,

    /** The task is done and the tab can be closed. */
    FINISHED,
}

data class TabHistoryUiState(
    val isLoading: Boolean = false,
    val isSynced: Boolean = true,
    val hasMoreBefore: Boolean = false,
    val isLoadingOlder: Boolean = false,
    val historyError: String? = null,
    val olderPageError: String? = null,
)

data class WorkspaceState(
    val config: ConnectionConfig = ConnectionConfig(),
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val connectionError: String? = null,
    val serverInfo: ServerInfo? = null,
    val tabs: List<TabRecord> = emptyList(),
    val closedTabs: List<TabRecord> = emptyList(),
    val selectedTabId: String? = null,
    val lastCwd: String? = null,
    val messagesByTab: Map<String, List<ChatMessage>> = emptyMap(),
    val pendingOutgoingByTab: Map<String, List<PendingOutgoingMessage>> = emptyMap(),
    val artifactsByTab: Map<String, List<HtmlArtifact>> = emptyMap(),
    val loadingTabIds: Set<String> = emptySet(),
    val syncedTabIds: Set<String> = emptySet(),
    val loadingOlderTabIds: Set<String> = emptySet(),
    val hasMoreBeforeByTab: Map<String, Boolean> = emptyMap(),
    val historyErrorByTab: Map<String, String> = emptyMap(),
    val olderPageErrorByTab: Map<String, String> = emptyMap(),
    val reopenedTabIds: Set<String> = emptySet(),
    val bannerMessage: String? = null,
    val daemonUpdateStatus: DaemonUpdateStatus? = null,
    val throughput: List<ModelThroughput> = emptyList(),
) {
    val canCreateTab: Boolean
        get() = tabs.size < MAX_OPEN_TABS

    val activeTab: TabRecord?
        get() = tabs.firstOrNull { it.id == selectedTabId } ?: orderedTabs.firstOrNull()

    /**
     * Canonical display order for tabs: pinned tabs first, then unpinned tabs, preserving relative
     * order within each group.
     */
    val orderedTabs: List<TabRecord>
        get() = orderTabsWithPinnedFirst(tabs)

    val activeMessages: List<ChatMessage>
        get() = activeTab?.let { messagesByTab[it.id] }.orEmpty()

    val activePendingOutgoing: List<PendingOutgoingMessage>
        get() = activeTab?.let { pendingOutgoingByTab[it.id] }.orEmpty()

    val activeArtifacts: List<HtmlArtifact>
        get() = activeTab?.let { artifactsByTab[it.id] }.orEmpty()

    val activeTabHistoryState: TabHistoryUiState
        get() = activeTab?.let(::historyStateFor) ?: TabHistoryUiState()

    fun historyStateFor(tab: TabRecord): TabHistoryUiState =
        TabHistoryUiState(
            isLoading = tab.id in loadingTabIds,
            isSynced = tab.id in syncedTabIds,
            hasMoreBefore = hasMoreBeforeByTab[tab.id] == true,
            isLoadingOlder = tab.id in loadingOlderTabIds,
            historyError = historyErrorByTab[tab.id],
            olderPageError = olderPageErrorByTab[tab.id],
        )

    /**
     * The drawer button's badge: tabs whose latest turn ended without the user opening the result.
     * The tab on screen never counts, since its result is already in front of the user. Each tab
     * counted here carries an unread dot in the drawer.
     */
    val attentionCount: Int
        get() = tabs.count { isTabUnread(it) }

    fun isTabUnread(tab: TabRecord): Boolean = tab.unread && tab.id != activeTab?.id

    /** Every tab is in exactly one of the three [TabActivity] states. */
    fun activityOf(tab: TabRecord): TabActivity =
        when {
            tab.status == TabStatus.WORKING -> TabActivity.WORKING
            isTabFinished(tab) -> TabActivity.FINISHED
            else -> TabActivity.WAITING
        }

    fun isTabFinished(tab: TabRecord): Boolean =
        isTabTaskFinished(
            tab = tab,
            messages = messagesByTab[tab.id].orEmpty(),
            manuallyReopened = tab.id in reopenedTabIds,
        )

    val finishedTabIds: Set<String>
        get() = tabs.filter { isTabFinished(it) }.map { it.id }.toSet()

    /** Finished tabs eligible for bulk "Close finished" (pinned tabs are excluded). */
    val closableFinishedTabIds: Set<String>
        get() = tabs.filter { !it.pinned && isTabFinished(it) }.mapTo(LinkedHashSet()) { it.id }

    fun toChromeState(finishedTabIdsOverride: Set<String>? = null): WorkspaceChromeState =
        appTrace(AppTrace.WORKSPACE_TO_CHROME_STATE) {
            WorkspaceChromeState(
                config = config,
                connectionState = connectionState,
                connectionError = connectionError,
                serverInfo = serverInfo,
                tabs = tabs,
                closedTabs = closedTabs,
                selectedTabId = selectedTabId,
                lastCwd = lastCwd,
                loadingTabIds = loadingTabIds,
                bannerMessage = bannerMessage,
                daemonUpdateStatus = daemonUpdateStatus,
                finishedTabIds = finishedTabIdsOverride ?: finishedTabIds,
                throughput = throughput,
            )
        }
}

/**
 * Workspace UI chrome snapshot derived from [WorkspaceState] without `messagesByTab`, so streaming
 * message deltas do not recompose the top bar, quick tab strip, drawer, or settings.
 */
data class WorkspaceChromeState(
    val config: ConnectionConfig = ConnectionConfig(),
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val connectionError: String? = null,
    val serverInfo: ServerInfo? = null,
    val tabs: List<TabRecord> = emptyList(),
    val closedTabs: List<TabRecord> = emptyList(),
    val selectedTabId: String? = null,
    val lastCwd: String? = null,
    val loadingTabIds: Set<String> = emptySet(),
    val bannerMessage: String? = null,
    val daemonUpdateStatus: DaemonUpdateStatus? = null,
    val finishedTabIds: Set<String> = emptySet(),
    val throughput: List<ModelThroughput> = emptyList(),
) {
    val canCreateTab: Boolean
        get() = tabs.size < MAX_OPEN_TABS

    val activeTab: TabRecord?
        get() = tabs.firstOrNull { it.id == selectedTabId } ?: orderedTabs.firstOrNull()

    /**
     * Canonical display order for tabs: pinned tabs first, then unpinned tabs, preserving relative
     * order within each group.
     */
    val orderedTabs: List<TabRecord>
        get() = orderTabsWithPinnedFirst(tabs)

    /**
     * The drawer button's badge: tabs whose latest turn ended without the user opening the result.
     * The tab on screen never counts, since its result is already in front of the user. Each tab
     * counted here carries an unread dot in the drawer.
     */
    val attentionCount: Int
        get() = tabs.count { isTabUnread(it) }

    fun isTabUnread(tab: TabRecord): Boolean = tab.unread && tab.id != activeTab?.id

    /** Every tab is in exactly one of the three [TabActivity] states. */
    fun activityOf(tab: TabRecord): TabActivity =
        when {
            tab.status == TabStatus.WORKING -> TabActivity.WORKING
            isTabFinished(tab) -> TabActivity.FINISHED
            else -> TabActivity.WAITING
        }

    fun isTabFinished(tab: TabRecord): Boolean = tab.id in finishedTabIds

    /** Finished tabs eligible for bulk "Close finished" (pinned tabs are excluded). */
    val closableFinishedTabIds: Set<String>
        get() =
            tabs.filter { !it.pinned && it.id in finishedTabIds }.mapTo(LinkedHashSet()) { it.id }
}

/**
 * Partitions [tabs] so pinned tabs appear before unpinned tabs while preserving relative order
 * within each group. Returns [tabs] directly when no tab is pinned.
 */
fun orderTabsWithPinnedFirst(tabs: List<TabRecord>): List<TabRecord> {
    if (tabs.size <= 1 || tabs.none { it.pinned }) return tabs
    val pinned = ArrayList<TabRecord>(tabs.size)
    val unpinned = ArrayList<TabRecord>(tabs.size)
    for (tab in tabs) {
        if (tab.pinned) pinned.add(tab) else unpinned.add(tab)
    }
    pinned.addAll(unpinned)
    return pinned
}

private fun canReuseFinishedTabState(
    prev: WorkspaceState,
    next: WorkspaceState,
    prevTab: TabRecord?,
    tab: TabRecord,
): Boolean {
    if (prevTab == null) return false
    val tabRelevantSame =
        prevTab === tab ||
            (prevTab.agent == tab.agent &&
                prevTab.status == tab.status &&
                prevTab.lastMessagePreview == tab.lastMessagePreview)
    return tabRelevantSame &&
        (tab.id in next.reopenedTabIds) == (tab.id in prev.reopenedTabIds) &&
        next.messagesByTab[tab.id] === prev.messagesByTab[tab.id]
}

/**
 * Incrementally updates `finishedTabIds` from [prev] to [next], reusing each unchanged tab's
 * membership in [prevFinished] without re-scanning [WORK_DONE_TOKEN] across untouched tabs.
 */
fun computeFinishedTabIdsIncremental(
    prev: WorkspaceState,
    next: WorkspaceState,
    prevFinished: Set<String>,
): Set<String> {
    if (next.tabs.isEmpty()) return emptySet()
    var prevTabById: Map<String, TabRecord>? = null
    val result = LinkedHashSet<String>(next.tabs.size)
    for (i in next.tabs.indices) {
        val tab = next.tabs[i]
        val prevTab =
            prev.tabs.getOrNull(i)?.takeIf { it.id == tab.id }
                ?: (prevTabById ?: prev.tabs.associateBy { it.id }.also { prevTabById = it })[
                    tab.id,
                ]
        val isFinished =
            if (canReuseFinishedTabState(prev, next, prevTab, tab)) {
                tab.id in prevFinished
            } else {
                next.isTabFinished(tab)
            }
        if (isFinished) {
            result.add(tab.id)
        }
    }
    return if (result == prevFinished) prevFinished else result
}

/** Pure event reducer for WebSocket server events — unit-testable without Android runtime. */
fun reduceWorkspaceEvent(
    state: WorkspaceState,
    event: WsServerEvent,
    preferredTabId: String? = null,
): WorkspaceState =
    appTrace(AppTrace.WS_REDUCE_EVENT) {
        when (event) {
            is WsServerEvent.Snapshot -> reduceSnapshotEvent(state, event, preferredTabId)
            is WsServerEvent.ModelThroughput -> state.copy(throughput = event.throughput)
            is WsServerEvent.TabCreated -> reduceTabCreatedEvent(state, event)
            is WsServerEvent.TabUpdated -> reduceTabUpdatedEvent(state, event)
            is WsServerEvent.TabStatus -> reduceTabStatusEvent(state, event)
            is WsServerEvent.TabDeleted ->
                applyDeletedTab(
                    state,
                    event.tabId,
                    event.closedTab?.toTabRecord(),
                    event.prunedTabIds,
                )
            is WsServerEvent.MessageCreated -> reduceMessageCreatedEvent(state, event)
            is WsServerEvent.MessageDelta -> reduceMessageDeltaEvent(state, event)
            is WsServerEvent.ToolUpdate -> reduceToolUpdateEvent(state, event)
            is WsServerEvent.MessageUpdated -> reduceMessageUpdatedEvent(state, event)
            is WsServerEvent.DaemonUpdateStatus ->
                state.copy(
                    daemonUpdateStatus =
                        if (event.update.state == DaemonUpdatePhase.Idle) null else event.update,
                )
            is WsServerEvent.ArtifactCreated ->
                reduceArtifactEvent(state, event.tabId, event.artifact)
            is WsServerEvent.ArtifactUpdated ->
                reduceArtifactEvent(state, event.tabId, event.artifact)
            is WsServerEvent.TabSync,
            is WsServerEvent.AppStateRequest,
            is WsServerEvent.Unknown -> state
        }
    }

private fun reduceSnapshotEvent(
    state: WorkspaceState,
    event: WsServerEvent.Snapshot,
    preferredTabId: String?,
): WorkspaceState {
    val incomingTabs = event.tabs
    val validCurrent = state.selectedTabId?.takeIf { id -> incomingTabs.any { it.id == id } }
    val validPreferred = preferredTabId?.takeIf { id -> incomingTabs.any { it.id == id } }
    val validServerActive = event.activeTabId?.takeIf { id -> incomingTabs.any { it.id == id } }
    val nextSelected =
        validCurrent ?: validPreferred ?: validServerActive ?: incomingTabs.firstOrNull()?.id
    val nextServer = event.server.takeUnless { it == ServerInfo() } ?: state.serverInfo
    val nextUpdateStatus =
        when {
            nextServer == null -> null
            state.daemonUpdateStatus?.isRestarting == true -> null
            else -> state.daemonUpdateStatus
        }
    val incomingIds = incomingTabs.mapTo(HashSet(incomingTabs.size * 2)) { it.id }
    val nextMessages =
        if (state.messagesByTab.keys.all { it in incomingIds }) {
            state.messagesByTab
        } else {
            state.messagesByTab.filterKeys { it in incomingIds }
        }
    val nextArtifacts =
        if (state.artifactsByTab.keys.all { it in incomingIds }) {
            state.artifactsByTab
        } else {
            state.artifactsByTab.filterKeys { it in incomingIds }
        }
    val nextReopened =
        if (state.reopenedTabIds.all { it in incomingIds }) {
            state.reopenedTabIds
        } else {
            state.reopenedTabIds.filterTo(LinkedHashSet()) { it in incomingIds }
        }
    val nextPendingOutgoing =
        reconcilePendingOutgoingOnSnapshot(
            pendingByTab = state.pendingOutgoingByTab,
            incomingTabs = incomingTabs,
            messagesByTab = nextMessages,
        )
    return state.copy(
        connectionState = ConnectionState.CONNECTED,
        connectionError = null,
        serverInfo = nextServer,
        throughput = event.throughput,
        tabs = incomingTabs,
        closedTabs = event.closedTabs.map { it.toTabRecord() },
        selectedTabId = nextSelected,
        messagesByTab = nextMessages,
        pendingOutgoingByTab = nextPendingOutgoing,
        artifactsByTab = nextArtifacts,
        reopenedTabIds = nextReopened,
        daemonUpdateStatus = nextUpdateStatus,
    )
}

private fun reduceTabCreatedEvent(
    state: WorkspaceState,
    event: WsServerEvent.TabCreated,
): WorkspaceState {
    val tab = event.tab
    val updated =
        if (state.tabs.any { it.id == tab.id }) {
            state.tabs.map { if (it.id == tab.id) tab else it }
        } else {
            state.tabs + tab
        }
    val nextClosed = state.closedTabs.filterNot { it.id == tab.id }
    return state.copy(
        tabs = updated,
        closedTabs = nextClosed,
        selectedTabId = state.selectedTabId ?: tab.id,
    )
}

private fun reduceTabUpdatedEvent(
    state: WorkspaceState,
    event: WsServerEvent.TabUpdated,
): WorkspaceState {
    val tab = event.tab
    val idx = state.tabs.indexOfFirst { it.id == tab.id }
    val nextReopened =
        if (
            (tab.status == TabStatus.WORKING || tab.status == TabStatus.DONE) &&
                tab.id in state.reopenedTabIds
        ) {
            state.reopenedTabIds - tab.id
        } else {
            state.reopenedTabIds
        }
    val nextPending =
        reconcilePendingOutgoingMap(
            pendingByTab = state.pendingOutgoingByTab,
            tabId = tab.id,
            serverMessages = state.messagesByTab[tab.id].orEmpty(),
            serverQueued = tab.queuedMessages,
        )
    val tabUnchanged = idx >= 0 && state.tabs[idx] == tab
    if (
        tabUnchanged &&
            nextReopened === state.reopenedTabIds &&
            nextPending === state.pendingOutgoingByTab
    ) {
        return state
    }
    val updated =
        if (idx >= 0) {
            ArrayList(state.tabs).apply { set(idx, tab) }
        } else {
            state.tabs + tab
        }
    return state.copy(
        tabs = updated,
        reopenedTabIds = nextReopened,
        pendingOutgoingByTab = nextPending,
    )
}

private fun reduceTabStatusEvent(
    state: WorkspaceState,
    event: WsServerEvent.TabStatus,
): WorkspaceState {
    val tabId = event.tabId
    val nextStatus = event.status
    val idx = state.tabs.indexOfFirst { it.id == tabId }
    if (idx < 0) return state
    val existing = state.tabs[idx]
    val nextDetail = event.statusDetail
    val nextUpdatedAt = if (event.updatedAt > 0L) event.updatedAt else existing.updatedAt
    val nextReopened =
        if (
            (nextStatus == TabStatus.WORKING || nextStatus == TabStatus.DONE) &&
                tabId in state.reopenedTabIds
        ) {
            state.reopenedTabIds - tabId
        } else {
            state.reopenedTabIds
        }
    val statusUnchanged =
        existing.status == nextStatus &&
            existing.statusDetail == nextDetail &&
            existing.updatedAt == nextUpdatedAt
    if (statusUnchanged && nextReopened === state.reopenedTabIds) {
        return state
    }
    val updatedTab =
        existing.copy(
            status = nextStatus,
            statusDetail = nextDetail,
            updatedAt = nextUpdatedAt,
        )
    val updatedTabs = ArrayList(state.tabs).apply { set(idx, updatedTab) }
    return state.copy(tabs = updatedTabs, reopenedTabIds = nextReopened)
}

private fun reduceMessageCreatedEvent(
    state: WorkspaceState,
    event: WsServerEvent.MessageCreated,
): WorkspaceState {
    val tabId = event.tabId
    val msg = event.message
    val existing = state.messagesByTab[tabId].orEmpty()
    val updated =
        if (existing.any { it.id == msg.id }) {
            existing.map { if (it.id == msg.id) msg else it }
        } else {
            existing + msg
        }
    val nextPending = reconcilePendingOutgoingOnMessage(state.pendingOutgoingByTab, tabId, msg)
    return state.copy(
        messagesByTab = state.messagesByTab + (tabId to updated),
        pendingOutgoingByTab = nextPending,
    )
}

private fun reduceMessageDeltaEvent(
    state: WorkspaceState,
    event: WsServerEvent.MessageDelta,
): WorkspaceState {
    val tabId = event.tabId
    val msgId = event.messageId
    val existing = state.messagesByTab[tabId] ?: return state
    for (idx in existing.lastIndex downTo 0) {
        val msg = existing[idx]
        if (msg.id == msgId) {
            val updatedMsg = applyDeltaToMessage(msg, event.textDelta, event.thinkingDelta)
            if (updatedMsg === msg) return state
            val updatedList = ArrayList(existing).apply { set(idx, updatedMsg) }
            return state.copy(messagesByTab = state.messagesByTab + (tabId to updatedList))
        }
    }
    return state
}

private fun reduceToolUpdateEvent(
    state: WorkspaceState,
    event: WsServerEvent.ToolUpdate,
): WorkspaceState {
    val tabId = event.tabId
    val msgId = event.messageId
    val tc = event.toolCall
    val existing = state.messagesByTab[tabId] ?: return state
    for (idx in existing.lastIndex downTo 0) {
        val msg = existing[idx]
        if (msg.id == msgId) {
            val tools =
                if (msg.toolCalls.any { it.id == tc.id }) {
                    msg.toolCalls.map { if (it.id == tc.id) tc else it }
                } else {
                    msg.toolCalls + tc
                }
            val updatedMsg =
                msg.copy(
                    toolCalls = tools,
                    segments = appendToolToSegments(msg.segments, tc.id),
                )
            val updatedList = ArrayList(existing).apply { set(idx, updatedMsg) }
            return state.copy(messagesByTab = state.messagesByTab + (tabId to updatedList))
        }
    }
    return state
}

private fun reduceMessageUpdatedEvent(
    state: WorkspaceState,
    event: WsServerEvent.MessageUpdated,
): WorkspaceState {
    val tabId = event.tabId
    val msg = event.message
    val existing = state.messagesByTab[tabId].orEmpty()
    val updated =
        if (existing.any { it.id == msg.id }) {
            existing.map { cur ->
                if (cur.id == msg.id) {
                    val reconciled = reconcileUpdatedMessageSegments(cur, msg)
                    if (reconciled.artifacts.isEmpty() && cur.artifacts.isNotEmpty()) {
                        reconciled.copy(artifacts = cur.artifacts)
                    } else {
                        reconciled
                    }
                } else {
                    cur
                }
            }
        } else {
            existing + msg
        }
    val nextArtifacts =
        if (msg.artifacts.isNotEmpty()) {
            val normalized =
                msg.artifacts.map { art ->
                    if (art.tabId.isBlank()) art.copy(tabId = tabId) else art
                }
            state.artifactsByTab +
                (tabId to mergeArtifactLists(state.artifactsByTab[tabId].orEmpty(), normalized))
        } else {
            state.artifactsByTab
        }
    return state.copy(
        messagesByTab = state.messagesByTab + (tabId to updated),
        artifactsByTab = nextArtifacts,
    )
}

private fun reduceArtifactEvent(
    state: WorkspaceState,
    eventTabId: String,
    artifact: HtmlArtifact,
): WorkspaceState {
    val tabId =
        eventTabId.takeIf { it.isNotBlank() }
            ?: artifact.tabId.takeIf { it.isNotBlank() }
            ?: return state
    return upsertArtifactInWorkspace(state, tabId, artifact)
}

fun mergeArtifactLists(
    existing: List<HtmlArtifact>,
    incoming: List<HtmlArtifact>,
): List<HtmlArtifact> {
    if (incoming.isEmpty()) return existing
    val byId = LinkedHashMap<String, HtmlArtifact>(existing.size + incoming.size)
    for (item in existing) byId[item.id] = item
    for (item in incoming) byId[item.id] = item
    return byId.values.sortedBy { it.createdAt }
}

fun upsertArtifactInWorkspace(
    state: WorkspaceState,
    tabId: String,
    rawArtifact: HtmlArtifact,
): WorkspaceState {
    val artifact = if (rawArtifact.tabId.isBlank()) rawArtifact.copy(tabId = tabId) else rawArtifact
    val nextTabArtifacts =
        mergeArtifactLists(state.artifactsByTab[tabId].orEmpty(), listOf(artifact))
    val msgId = artifact.messageId?.takeIf { it.isNotBlank() }
    // The owning message gains the artifact. Any other message already showing it (a later reply
    // that updated it) gets the new metadata too.
    val nextMessagesByTab =
        state.messagesByTab[tabId]
            ?.takeIf { msgs ->
                msgs.any { it.id == msgId || it.artifacts.any { shown -> shown.id == artifact.id } }
            }
            ?.let { msgs ->
                val updatedMessages = msgs.map { msg ->
                    if (msg.id == msgId || msg.artifacts.any { it.id == artifact.id }) {
                        msg.copy(artifacts = mergeArtifactLists(msg.artifacts, listOf(artifact)))
                    } else {
                        msg
                    }
                }
                state.messagesByTab + (tabId to updatedMessages)
            } ?: state.messagesByTab
    return state.copy(
        messagesByTab = nextMessagesByTab,
        artifactsByTab = state.artifactsByTab + (tabId to nextTabArtifacts),
    )
}

fun applyDeletedTab(
    state: WorkspaceState,
    tabId: String,
    archived: TabRecord?,
    prunedTabIds: List<String>,
): WorkspaceState {
    val remaining = state.tabs.filterNot { it.id == tabId }
    val nextSelected =
        if (state.selectedTabId == tabId) remaining.lastOrNull()?.id else state.selectedTabId
    // The daemon may already have expired older tabs during a periodic prune.
    val expiresBefore = archived?.closedAt?.minus(CLOSED_TAB_RETENTION_MS)
    val retained =
        state.closedTabs.filterNot {
            it.id in prunedTabIds || (expiresBefore != null && (it.closedAt ?: 0L) <= expiresBefore)
        }
    val nextClosed =
        if (archived == null || archived in retained) retained
        else
            (listOf(archived) + retained.filterNot { it.id == tabId })
                .sortedByDescending { it.closedAt }
                .take(MAX_CLOSED_TABS)
    return state.copy(
        tabs = remaining,
        closedTabs = nextClosed,
        selectedTabId = nextSelected,
        messagesByTab = state.messagesByTab - tabId,
        pendingOutgoingByTab = state.pendingOutgoingByTab - tabId,
        artifactsByTab = state.artifactsByTab - tabId,
        loadingTabIds = state.loadingTabIds - tabId,
        syncedTabIds = state.syncedTabIds - tabId,
        loadingOlderTabIds = state.loadingOlderTabIds - tabId,
        hasMoreBeforeByTab = state.hasMoreBeforeByTab - tabId,
        historyErrorByTab = state.historyErrorByTab - tabId,
        olderPageErrorByTab = state.olderPageErrorByTab - tabId,
        reopenedTabIds = state.reopenedTabIds - tabId,
    )
}
