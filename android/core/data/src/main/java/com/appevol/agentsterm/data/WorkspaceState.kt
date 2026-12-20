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
    val isSyncingLatest: Boolean = false,
    val hasMoreBefore: Boolean = false,
    val isLoadingOlder: Boolean = false,
    val historyError: String? = null,
    val olderPageError: String? = null,
)

/**
 * Immutable point-in-time snapshot of the entire workspace (used by diagnostics, trace harnesses,
 * offline benchmark fixtures, and pure reducer tests). Live UI and streaming updates flow through
 * [WorkspaceStore] and per-tab [TabStore] slices instead.
 */
data class WorkspaceState(
    val config: ConnectionConfig = ConnectionConfig(),
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val isWorkspaceSynced: Boolean = connectionState == ConnectionState.CONNECTED,
    val connectionEpoch: Int = 0,
    val connectionError: String? = null,
    val serverInfo: ServerInfo? = null,
    val tabs: List<TabRecord> = emptyList(),
    val closedTabs: List<TabRecord> = emptyList(),
    val selectedTabId: String? = null,
    val lastCwd: String? = null,
    val messagesByTab: Map<String, List<ChatMessage>> = emptyMap(),
    val pendingOutgoingByTab: Map<String, List<PendingOutgoingMessage>> = emptyMap(),
    val artifactsByTab: Map<String, List<HtmlArtifact>> = emptyMap(),
    val pinnedMessagesByTab: Map<String, List<PinnedMessageSummary>> = emptyMap(),
    val loadingTabIds: Set<String> = emptySet(),
    val syncedTabIds: Set<String> = emptySet(),
    val syncingLatestTabIds: Set<String> = emptySet(),
    val unconfirmedFinishedTabIds: Set<String> = emptySet(),
    val loadingOlderTabIds: Set<String> = emptySet(),
    val hasMoreBeforeByTab: Map<String, Boolean> = emptyMap(),
    val historyErrorByTab: Map<String, String> = emptyMap(),
    val olderPageErrorByTab: Map<String, String> = emptyMap(),
    val bannerMessage: String? = null,
    val daemonUpdateStatus: DaemonUpdateStatus? = null,
    /** The VM's virtual desktop, as last reported by the daemon. */
    val desktopStatus: DesktopStatus = DesktopStatus(),
    val throughput: List<ModelThroughput> = emptyList(),
    val reminders: List<ReminderNote> = emptyList(),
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

    val activePinnedMessages: List<PinnedMessageSummary>
        get() = activeTab?.let { pinnedMessagesByTab[it.id] }.orEmpty()

    val activeTabHistoryState: TabHistoryUiState
        get() = activeTab?.let(::historyStateFor) ?: TabHistoryUiState()

    fun historyStateFor(tab: TabRecord): TabHistoryUiState =
        TabHistoryUiState(
            isLoading = tab.id in loadingTabIds,
            isSynced = tab.id in syncedTabIds,
            isSyncingLatest = tab.id in syncingLatestTabIds,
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

    private fun isFinishedUnconfirmed(tab: TabRecord): Boolean {
        if (tab.id in unconfirmedFinishedTabIds) return true
        if (pendingOutgoingByTab[tab.id].orEmpty().isNotEmpty()) return true
        if (tab.id in loadingTabIds || tab.id in syncingLatestTabIds) return true
        val msgs = messagesByTab[tab.id].orEmpty()
        if (
            tab.id == activeTab?.id &&
                (msgs.any { it.status == MessageStatus.STREAMING } ||
                    msgs.lastOrNull()?.role == MessageRole.USER)
        ) {
            return true
        }
        return false
    }

    /**
     * A tab is marked finished only when the live daemon connection is synced, the server reports
     * [TabStatus.DONE] with no queued work, and no local in-flight send, streaming message, or
     * pending `tab_sync` makes its state unclear.
     */
    fun isTabFinished(tab: TabRecord): Boolean =
        !tab.agent.isShell &&
            tab.status == TabStatus.DONE &&
            tab.queuedMessages.isEmpty() &&
            connectionState == ConnectionState.CONNECTED &&
            isWorkspaceSynced &&
            !isFinishedUnconfirmed(tab)

    /** Display-safe status that never renders [TabStatus.DONE] when [isTabFinished] is false. */
    fun displayStatusOf(tab: TabRecord): TabStatus =
        if (tab.status == TabStatus.DONE && !isTabFinished(tab)) TabStatus.IDLE else tab.status

    val finishedTabIds: Set<String>
        get() = tabs.filter { isTabFinished(it) }.mapTo(LinkedHashSet()) { it.id }

    /** Finished tabs eligible for bulk "Close finished" (pinned tabs are excluded). */
    val closableFinishedTabIds: Set<String>
        get() = tabs.filter { !it.pinned && isTabFinished(it) }.mapTo(LinkedHashSet()) { it.id }

    fun toChromeState(): WorkspaceChromeState =
        appTrace(AppTrace.WORKSPACE_TO_CHROME_STATE) {
            val effectiveUnconfirmed =
                tabs
                    .filter { it.status == TabStatus.DONE && isFinishedUnconfirmed(it) }
                    .mapTo(LinkedHashSet()) { it.id }
            WorkspaceChromeState(
                config = config,
                connectionState = connectionState,
                isWorkspaceSynced = isWorkspaceSynced,
                connectionEpoch = connectionEpoch,
                connectionError = connectionError,
                serverInfo = serverInfo,
                tabs = tabs,
                closedTabs = closedTabs,
                selectedTabId = selectedTabId,
                lastCwd = lastCwd,
                bannerMessage = bannerMessage,
                daemonUpdateStatus = daemonUpdateStatus,
                desktopStatus = desktopStatus,
                throughput = throughput,
                reminders = reminders,
                unconfirmedFinishedTabIds = effectiveUnconfirmed,
            )
        }
}

/**
 * Canonical workspace-level chrome state (connection, open/closed tabs, selection, banners,
 * throughput). Per-tab content (messages, pending outgoing, artifacts, history/loading, ephemeral
 * status detail) lives in per-tab [TabStore] instances so streaming deltas and progress updates
 * never recompose the top bar, quick tab strip, drawer, or settings.
 */
data class WorkspaceChromeState(
    val config: ConnectionConfig = ConnectionConfig(),
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val isWorkspaceSynced: Boolean = connectionState == ConnectionState.CONNECTED,
    /**
     * Monotonic counter incremented on every daemon `Snapshot` (connect/reconnect). Unlike
     * observing `connectionState` transitions in Compose, this cannot be missed by `StateFlow`
     * conflation when the app reconnects while backgrounded or within a single frame.
     */
    val connectionEpoch: Int = 0,
    val connectionError: String? = null,
    val serverInfo: ServerInfo? = null,
    val tabs: List<TabRecord> = emptyList(),
    val closedTabs: List<TabRecord> = emptyList(),
    val selectedTabId: String? = null,
    val lastCwd: String? = null,
    val bannerMessage: String? = null,
    val daemonUpdateStatus: DaemonUpdateStatus? = null,
    /** The VM's virtual desktop, as last reported by the daemon. */
    val desktopStatus: DesktopStatus = DesktopStatus(),
    val throughput: List<ModelThroughput> = emptyList(),
    val reminders: List<ReminderNote> = emptyList(),
    /**
     * Tabs whose server status is [TabStatus.DONE] but whose local state is still unclear
     * (in-flight outgoing prompt, pending `tab_sync`, or locally cached `STREAMING` message).
     */
    val unconfirmedFinishedTabIds: Set<String> = emptySet(),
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

    /**
     * A tab is marked finished only when the live daemon connection is synced, the server reports
     * [TabStatus.DONE] with no queued work, and no local in-flight send, streaming message, or
     * pending `tab_sync` makes its state unclear.
     */
    fun isTabFinished(tab: TabRecord): Boolean =
        !tab.agent.isShell &&
            tab.status == TabStatus.DONE &&
            tab.queuedMessages.isEmpty() &&
            connectionState == ConnectionState.CONNECTED &&
            isWorkspaceSynced &&
            tab.id !in unconfirmedFinishedTabIds

    /** Display-safe status that never renders [TabStatus.DONE] when [isTabFinished] is false. */
    fun displayStatusOf(tab: TabRecord): TabStatus =
        if (tab.status == TabStatus.DONE && !isTabFinished(tab)) TabStatus.IDLE else tab.status

    val finishedTabIds: Set<String>
        get() = tabs.filter { isTabFinished(it) }.mapTo(LinkedHashSet()) { it.id }

    /** Finished tabs eligible for bulk "Close finished" (pinned tabs are excluded). */
    val closableFinishedTabIds: Set<String>
        get() = tabs.filter { !it.pinned && isTabFinished(it) }.mapTo(LinkedHashSet()) { it.id }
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

/** Pure event reducer for WebSocket server events — delegates to [WorkspaceStore]. */
fun reduceWorkspaceEvent(
    state: WorkspaceState,
    event: WsServerEvent,
    preferredTabId: String? = null,
): WorkspaceState =
    when (event) {
        is WsServerEvent.TabSync,
        is WsServerEvent.AppStateRequest,
        is WsServerEvent.PhoneNotesRequest,
        is WsServerEvent.Unknown -> state
        else ->
            WorkspaceStore.fromSnapshot(state)
                .apply { applyEvent(event, preferredTabId = preferredTabId) }
                .snapshot()
    }

internal fun upsertMessage(existing: List<ChatMessage>, msg: ChatMessage): List<ChatMessage> =
    if (existing.any { it.id == msg.id }) {
        existing.map { if (it.id == msg.id) msg else it }
    } else {
        existing + msg
    }

internal fun applyMessageDelta(
    existing: List<ChatMessage>,
    messageId: String,
    textDelta: String?,
    thinkingDelta: String?,
): List<ChatMessage> {
    for (idx in existing.lastIndex downTo 0) {
        val msg = existing[idx]
        if (msg.id == messageId) {
            val updatedMsg = applyDeltaToMessage(msg, textDelta, thinkingDelta)
            if (updatedMsg === msg) return existing
            return ArrayList(existing).apply { set(idx, updatedMsg) }
        }
    }
    return existing
}

internal fun applyToolUpdate(
    existing: List<ChatMessage>,
    messageId: String,
    toolCall: ToolCallItem,
): List<ChatMessage> {
    for (idx in existing.lastIndex downTo 0) {
        val msg = existing[idx]
        if (msg.id == messageId) {
            val tools =
                if (msg.toolCalls.any { it.id == toolCall.id }) {
                    msg.toolCalls.map { if (it.id == toolCall.id) toolCall else it }
                } else {
                    msg.toolCalls + toolCall
                }
            val updatedMsg =
                msg.copy(
                    toolCalls = tools,
                    segments = appendToolToSegments(msg.segments, toolCall.id),
                )
            return ArrayList(existing).apply { set(idx, updatedMsg) }
        }
    }
    return existing
}

internal fun applyMessageUpdated(
    existing: List<ChatMessage>,
    msg: ChatMessage,
    hasMoreBefore: Boolean = false,
): List<ChatMessage> {
    if (existing.any { it.id == msg.id }) {
        return existing.map { cur ->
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
    }
    if (hasMoreBefore && existing.isNotEmpty() && msg.createdAt <= existing.first().createdAt) {
        return existing
    }
    return existing + msg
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

internal fun upsertArtifactIntoMessages(
    messages: List<ChatMessage>,
    artifact: HtmlArtifact,
): List<ChatMessage> {
    val msgId = artifact.messageId?.takeIf { it.isNotBlank() }
    val hasTarget = messages.any {
        it.id == msgId || it.artifacts.any { shown -> shown.id == artifact.id }
    }
    if (!hasTarget) return messages
    return messages.map { msg ->
        if (msg.id == msgId || msg.artifacts.any { it.id == artifact.id }) {
            msg.copy(artifacts = mergeArtifactLists(msg.artifacts, listOf(artifact)))
        } else {
            msg
        }
    }
}

internal fun collectTabArtifacts(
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

internal fun computeDeletedClosedTabs(
    existingClosed: List<TabRecord>,
    tabId: String,
    archived: TabRecord?,
    prunedTabIds: List<String>,
): List<TabRecord> {
    // The daemon may already have expired older tabs during a periodic prune.
    val expiresBefore = archived?.closedAt?.minus(CLOSED_TAB_RETENTION_MS)
    val retained = existingClosed.filterNot {
        it.id in prunedTabIds || (expiresBefore != null && (it.closedAt ?: 0L) <= expiresBefore)
    }
    return if (archived == null || archived in retained) {
        retained
    } else {
        (listOf(archived) + retained.filterNot { it.id == tabId })
            .sortedByDescending { it.closedAt }
            .take(MAX_CLOSED_TABS)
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

/**
 * Applies a sequenced `tab_sync` / `GET /api/tabs/{id}/messages` payload onto [existing] without
 * string-length or timestamp heuristics. Returns the updated message list and `hasMoreBefore` flag.
 */
fun applySequencedMessages(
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

fun prependOlderMessages(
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
