package com.appevol.agentsterm.data

import com.appevol.agentsterm.trace.AppTrace
import com.appevol.agentsterm.trace.appTrace
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Per-tab canonical reactive store owning focused [StateFlow] slices for a single open tab.
 *
 * Mutations are coordinated by [WorkspaceStore] under its `stateLock`. Every newly created
 * [TabStore] starts with `TabHistoryUiState(isSynced = false)` so unsynced tabs always trigger
 * initial `tab_sync` rather than inheriting the static-UI default `isSynced = true`.
 */
class TabStore(val tabId: String) {
    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    private val _pendingOutgoing = MutableStateFlow<List<PendingOutgoingMessage>>(emptyList())
    private val _artifacts = MutableStateFlow<List<HtmlArtifact>>(emptyList())
    private val _pinnedMessages = MutableStateFlow<List<PinnedMessageSummary>>(emptyList())
    private val _history = MutableStateFlow(TabHistoryUiState(isSynced = false))
    private val _statusDetail = MutableStateFlow<String?>(null)

    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()
    val pendingOutgoing: StateFlow<List<PendingOutgoingMessage>> = _pendingOutgoing.asStateFlow()
    val artifacts: StateFlow<List<HtmlArtifact>> = _artifacts.asStateFlow()
    val pinnedMessages: StateFlow<List<PinnedMessageSummary>> = _pinnedMessages.asStateFlow()
    val history: StateFlow<TabHistoryUiState> = _history.asStateFlow()
    val statusDetail: StateFlow<String?> = _statusDetail.asStateFlow()

    /** Latest full wire metadata (including ephemeral `statusDetail`, `updatedAt`, and `seq`). */
    @Volatile internal var latestTab: TabRecord? = null

    /** Highest applied per-tab sequence cursor (`-1` when not yet synced). */
    @Volatile internal var appliedSeq: Long = -1L

    /**
     * True while a `tab_subscribe` -> `tab_sync` round-trip is currently in flight for this tab.
     */
    @Volatile internal var pendingSync: Boolean = false

    internal fun setMessages(next: List<ChatMessage>): Boolean {
        if (next === _messages.value) return false
        _messages.value = next
        return true
    }

    internal fun setPendingOutgoing(next: List<PendingOutgoingMessage>): Boolean {
        if (next === _pendingOutgoing.value) return false
        _pendingOutgoing.value = next
        return true
    }

    internal fun setArtifacts(next: List<HtmlArtifact>): Boolean {
        if (next === _artifacts.value) return false
        _artifacts.value = next
        return true
    }

    internal fun setPinnedMessages(next: List<PinnedMessageSummary>): Boolean {
        if (next === _pinnedMessages.value || next == _pinnedMessages.value) return false
        _pinnedMessages.value = next
        return true
    }

    internal fun setHistory(next: TabHistoryUiState): Boolean {
        if (next == _history.value) return false
        _history.value = next
        return true
    }

    internal fun setStatusDetail(next: String?): Boolean {
        if (next == _statusDetail.value) return false
        _statusDetail.value = next
        return true
    }
}

/** Outcome of applying a WebSocket event to [WorkspaceStore]. */
data class EnvelopeResult(
    val selectedBefore: String?,
    val selectedAfter: String?,
    val unreadVisibleTabId: String?,
)

/**
 * Normalized canonical store for Android workspace state.
 *
 * Owns workspace-level [chromeState] and per-tab [TabStore] instances keyed by tab ID, plus
 * synchronous active-tab alias flows updated atomically inside [stateLock]. Hot per-tab streaming
 * deltas, tool updates, optimistic prompt updates, and progress-only `tab_status` frames mutate
 * only the targeted [TabStore] (and active alias when active) without touching [chromeState].
 *
 * Lock ordering: callers holding `AgentsTermRepository.socketLock` may call methods on this store
 * (acquiring [stateLock] inside `socketLock`). [WorkspaceStore] never acquires `socketLock`, calls
 * [PendingDeltaBuffer], or sends WebSocket frames.
 */
// Authoritative workspace state store owning all per-tab mutation operations (#450).
@Suppress("TooManyFunctions")
class WorkspaceStore(initialChrome: WorkspaceChromeState = WorkspaceChromeState()) {
    internal val stateLock = Any()
    internal val tabStores = LinkedHashMap<String, TabStore>()
    @Volatile internal var subscribedTabId: String? = null
    @Volatile internal var trackSubscriptionState: Boolean = false

    internal val mutableChromeState = MutableStateFlow(initialChrome)
    internal val mutableActiveMessages = MutableStateFlow<List<ChatMessage>>(emptyList())
    internal val mutableActivePendingOutgoing =
        MutableStateFlow<List<PendingOutgoingMessage>>(emptyList())
    internal val mutableActiveArtifacts = MutableStateFlow<List<HtmlArtifact>>(emptyList())
    internal val mutableActivePinnedMessages =
        MutableStateFlow<List<PinnedMessageSummary>>(emptyList())
    internal val mutableActiveHistory = MutableStateFlow(TabHistoryUiState())
    internal val mutableActiveStatusDetail = MutableStateFlow<String?>(null)
    internal val mutableHostHealth = MutableStateFlow<HostHealth?>(null)

    val chromeState: StateFlow<WorkspaceChromeState> = mutableChromeState.asStateFlow()
    val activeMessages: StateFlow<List<ChatMessage>> = mutableActiveMessages.asStateFlow()
    val activePendingOutgoing: StateFlow<List<PendingOutgoingMessage>> =
        mutableActivePendingOutgoing.asStateFlow()
    val activeArtifacts: StateFlow<List<HtmlArtifact>> = mutableActiveArtifacts.asStateFlow()
    val activePinnedMessages: StateFlow<List<PinnedMessageSummary>> =
        mutableActivePinnedMessages.asStateFlow()
    val activeHistory: StateFlow<TabHistoryUiState> = mutableActiveHistory.asStateFlow()
    val activeStatusDetail: StateFlow<String?> = mutableActiveStatusDetail.asStateFlow()
    val hostHealth: StateFlow<HostHealth?> = mutableHostHealth.asStateFlow()

    val tabStoreCount: Int
        get() = synchronized(stateLock) { tabStores.size }

    init {
        synchronized(stateLock) {
            for (tab in initialChrome.tabs) {
                tabStores[tab.id] =
                    TabStore(tab.id).apply {
                        latestTab = tab
                        setStatusDetail(tab.statusDetail)
                    }
            }
            syncAllActiveAliasesLocked()
        }
    }

    fun tabStore(tabId: String): TabStore? = synchronized(stateLock) { tabStores[tabId] }

    fun hasTab(tabId: String): Boolean =
        synchronized(stateLock) { mutableChromeState.value.tabs.any { it.id == tabId } }

    fun latestTab(tabId: String): TabRecord? =
        synchronized(stateLock) {
            tabStores[tabId]?.latestTab
                ?: mutableChromeState.value.tabs.firstOrNull { it.id == tabId }
        }

    fun tabMessages(tabId: String): List<ChatMessage> =
        synchronized(stateLock) { tabStores[tabId]?.messages?.value.orEmpty() }

    fun tabPendingOutgoing(tabId: String): List<PendingOutgoingMessage> =
        synchronized(stateLock) { tabStores[tabId]?.pendingOutgoing?.value.orEmpty() }

    fun tabArtifacts(tabId: String): List<HtmlArtifact> =
        synchronized(stateLock) { tabStores[tabId]?.artifacts?.value.orEmpty() }

    fun tabPinnedMessages(tabId: String): List<PinnedMessageSummary> =
        synchronized(stateLock) { tabStores[tabId]?.pinnedMessages?.value.orEmpty() }

    fun tabHistory(tabId: String): TabHistoryUiState =
        synchronized(stateLock) {
            tabStores[tabId]?.history?.value ?: TabHistoryUiState(isSynced = false)
        }

    fun clearHostHealth() {
        synchronized(stateLock) { mutableHostHealth.value = null }
    }

    fun updateHostHealth(health: HostHealth) {
        synchronized(stateLock) { applyHostHealthLocked(this, health) }
    }

    fun updateChrome(
        transform: (WorkspaceChromeState) -> WorkspaceChromeState,
    ): WorkspaceChromeState =
        synchronized(stateLock) {
            val prev = mutableChromeState.value
            val transformed = transform(prev)
            val next = withUnconfirmedFinishedTabIdsLocked(transformed)
            if (next !== prev && next != prev) {
                val prevActiveId = prev.activeTab?.id
                mutableChromeState.value = next
                if (next.activeTab?.id != prevActiveId) {
                    syncAllActiveAliasesLocked()
                }
            }
            mutableChromeState.value
        }

    fun syncSubscriptionState(
        subscribedTabId: String?,
        pendingSyncTabId: String?,
        appliedSeqByTab: Map<String, Long>,
    ) {
        synchronized(stateLock) {
            trackSubscriptionState = true
            this.subscribedTabId = subscribedTabId
            for ((tabId, tabStore) in tabStores) {
                tabStore.pendingSync = tabId == pendingSyncTabId
                tabStore.appliedSeq = appliedSeqByTab[tabId] ?: -1L
            }
            refreshUnconfirmedFinishedTabIdsLocked()
        }
    }

    fun updateTabAppliedSeq(tabId: String, seq: Long) {
        synchronized(stateLock) {
            val tabStore = tabStores[tabId] ?: return
            if (seq > tabStore.appliedSeq) {
                tabStore.appliedSeq = seq
                refreshUnconfirmedFinishedTabIdsLocked()
            }
        }
    }

    fun updateTabMessages(
        tabId: String,
        createIfMissing: Boolean = false,
        transform: (List<ChatMessage>) -> List<ChatMessage>,
    ): Boolean =
        synchronized(stateLock) {
            val store =
                if (createIfMissing) getOrCreateTabStoreLocked(tabId)
                else tabStores[tabId] ?: return false
            val next = transform(store.messages.value)
            if (!store.setMessages(next)) return false
            if (isActiveTabLocked(tabId)) mutableActiveMessages.value = next
            refreshUnconfirmedFinishedTabIdsLocked()
            true
        }

    fun updateTabPendingOutgoing(
        tabId: String,
        createIfMissing: Boolean = false,
        transform: (List<PendingOutgoingMessage>) -> List<PendingOutgoingMessage>,
    ): Boolean =
        synchronized(stateLock) {
            val store =
                if (createIfMissing) getOrCreateTabStoreLocked(tabId)
                else tabStores[tabId] ?: return false
            val next = transform(store.pendingOutgoing.value)
            if (!store.setPendingOutgoing(next)) return false
            if (isActiveTabLocked(tabId)) mutableActivePendingOutgoing.value = next
            refreshUnconfirmedFinishedTabIdsLocked()
            true
        }

    fun confirmPendingOutgoing(
        tabId: String,
        clientMutationId: String,
        serverMessageId: String? = null,
    ): Boolean =
        synchronized(stateLock) {
            val store = tabStores[tabId] ?: return false
            val serverQueued =
                store.latestTab?.queuedMessages
                    ?: mutableChromeState.value.tabs.firstOrNull { it.id == tabId }?.queuedMessages
                    ?: emptyList()
            val next =
                markPendingOutgoingConfirmedOrRemove(
                    existing = store.pendingOutgoing.value,
                    serverMessages = store.messages.value,
                    serverQueued = serverQueued,
                    clientMutationId = clientMutationId,
                    serverMessageId = serverMessageId,
                )
            if (!store.setPendingOutgoing(next)) return false
            if (isActiveTabLocked(tabId)) mutableActivePendingOutgoing.value = next
            refreshUnconfirmedFinishedTabIdsLocked()
            true
        }

    fun updateTabArtifacts(
        tabId: String,
        createIfMissing: Boolean = false,
        transform: (List<HtmlArtifact>) -> List<HtmlArtifact>,
    ): Boolean =
        synchronized(stateLock) {
            val store =
                if (createIfMissing) getOrCreateTabStoreLocked(tabId)
                else tabStores[tabId] ?: return false
            val next = transform(store.artifacts.value)
            if (!store.setArtifacts(next)) return false
            if (isActiveTabLocked(tabId)) mutableActiveArtifacts.value = next
            true
        }

    fun updateTabHistory(
        tabId: String,
        transform: (TabHistoryUiState) -> TabHistoryUiState,
    ): Boolean =
        synchronized(stateLock) {
            val store = tabStores[tabId] ?: return false
            val next = transform(store.history.value)
            if (!store.setHistory(next)) return false
            if (isActiveTabLocked(tabId)) mutableActiveHistory.value = next
            refreshUnconfirmedFinishedTabIdsLocked()
            true
        }

    fun updateTabStatusDetail(tabId: String, statusDetail: String?): Boolean =
        synchronized(stateLock) {
            val store = tabStores[tabId] ?: return false
            store.latestTab = store.latestTab?.copy(statusDetail = statusDetail)
            if (!store.setStatusDetail(statusDetail)) return false
            if (isActiveTabLocked(tabId)) mutableActiveStatusDetail.value = statusDetail
            true
        }

    fun upsertArtifact(tabId: String, rawArtifact: HtmlArtifact) {
        synchronized(stateLock) { upsertArtifactInStoreLocked(this, tabId, rawArtifact) }
    }

    fun applyMessageUpdated(tabId: String, message: ChatMessage) {
        synchronized(stateLock) { applyMessageUpdatedInStoreLocked(this, tabId, message) }
    }

    /**
     * Applies only the pin metadata from an out-of-band HTTP `PATCH /messages/:id` response so it
     * can never clobber newer streaming deltas already received over the WebSocket FIFO.
     */
    fun applyMessagePinState(tabId: String, message: ChatMessage) {
        synchronized(stateLock) { applyMessagePinStateInStoreLocked(this, tabId, message) }
    }

    fun applyEvent(
        event: WsServerEvent,
        preferredTabId: String? = null,
        clearVisibleUnread: Boolean = false,
    ): EnvelopeResult =
        appTrace(AppTrace.WS_REDUCE_EVENT) {
            synchronized(stateLock) {
                val selectedBefore = mutableChromeState.value.selectedTabId
                val unreadVisible =
                    applyEventToStoreLocked(this, event, preferredTabId, clearVisibleUnread)
                EnvelopeResult(
                    selectedBefore = selectedBefore,
                    selectedAfter = mutableChromeState.value.selectedTabId,
                    unreadVisibleTabId = unreadVisible,
                )
            }
        }

    fun applyTabCreated(
        tab: TabRecord,
        resolvedCwd: String?,
        markSynced: Boolean = false,
        hasMoreBefore: Boolean = false,
    ) {
        synchronized(stateLock) {
            val cur = mutableChromeState.value
            val store = getOrCreateTabStoreLocked(tab.id)
            store.latestTab = tab
            store.setStatusDetail(tab.statusDetail)
            if (markSynced) {
                store.setHistory(
                    store.history.value.copy(
                        isLoading = false,
                        isSynced = true,
                        hasMoreBefore = hasMoreBefore,
                        historyError = null,
                        olderPageError = null,
                    ),
                )
            }
            val nextTabs = if (cur.tabs.any { it.id == tab.id }) cur.tabs else cur.tabs + tab
            mutableChromeState.value =
                withUnconfirmedFinishedTabIdsLocked(
                    cur.copy(
                        tabs = nextTabs,
                        selectedTabId = tab.id,
                        lastCwd = resolvedCwd ?: cur.lastCwd,
                    ),
                )
            syncAllActiveAliasesLocked()
        }
    }

    fun applyTabReplaced(
        tab: TabRecord,
        updatedLastCwd: String? = null,
        clearPendingMutationId: String? = null,
    ) {
        synchronized(stateLock) {
            applyTabReplacedLocked(this, tab, updatedLastCwd, clearPendingMutationId)
        }
    }

    fun applyTabDeleted(
        tabId: String,
        archived: TabRecord?,
        prunedTabIds: List<String>,
    ): String? =
        synchronized(stateLock) {
            applyDeletedTabLocked(this, tabId, archived, prunedTabIds, clearVisibleUnread = false)
            mutableChromeState.value.selectedTabId
        }

    fun applyTabRevived(resp: ReviveTabResponse) {
        synchronized(stateLock) { applyTabRevivedLocked(this, resp) }
    }

    fun applyTabSyncUpToDate(
        tabId: String,
        syncedTab: TabRecord,
        clearVisibleUnread: Boolean = true,
    ): String? =
        synchronized(stateLock) {
            applyTabSyncUpToDateLocked(this, tabId, syncedTab, clearVisibleUnread)
        }

    fun applyTabMessagesLoaded(
        tabId: String,
        res: TabMessagesResponse,
        clearOlderPageError: Boolean = false,
        markSynced: Boolean = true,
        clearVisibleUnread: Boolean = false,
    ): String? =
        synchronized(stateLock) {
            applyTabMessagesLoadedLocked(
                store = this,
                tabId = tabId,
                res = res,
                clearOlderPageError = clearOlderPageError,
                markSynced = markSynced,
                clearVisibleUnread = clearVisibleUnread,
            )
        }

    fun applyOlderTabMessagesLoaded(tabId: String, res: TabMessagesResponse) {
        synchronized(stateLock) { applyOlderTabMessagesLoadedLocked(this, tabId, res) }
    }

    fun applyRemindersReplaced(reminders: List<ReminderNote>) {
        synchronized(stateLock) {
            updateChromeIfChangedLocked(this) { it.copy(reminders = reminders) }
        }
    }

    fun applyReminderUpserted(reminder: ReminderNote) {
        synchronized(stateLock) {
            updateChromeIfChangedLocked(this) {
                it.copy(reminders = upsertReminder(it.reminders, reminder))
            }
        }
    }

    fun applyReminderDeleted(reminderId: String) {
        synchronized(stateLock) {
            updateChromeIfChangedLocked(this) {
                it.copy(reminders = it.reminders.filterNot { note -> note.id == reminderId })
            }
        }
    }

    fun applyConnectingState(
        config: ConnectionConfig,
        hostChanged: Boolean,
        resolvedLastCwd: String?,
    ) {
        synchronized(stateLock) {
            val cur = mutableChromeState.value
            if (hostChanged) {
                tabStores.clear()
                mutableHostHealth.value = null
            }
            mutableChromeState.value =
                withUnconfirmedFinishedTabIdsLocked(
                    cur.copy(
                        config = config,
                        lastCwd =
                            if (cur.config.host == config.host) cur.lastCwd else resolvedLastCwd,
                        connectionState = ConnectionState.CONNECTING,
                        isWorkspaceSynced = false,
                        connectionError = null,
                        tabs = if (hostChanged) emptyList() else cur.tabs,
                        closedTabs = if (hostChanged) emptyList() else cur.closedTabs,
                        selectedTabId = if (hostChanged) null else cur.selectedTabId,
                        reminders = if (hostChanged) emptyList() else cur.reminders,
                    ),
                )
            if (hostChanged) syncAllActiveAliasesLocked()
        }
    }

    fun applySocketClosed(
        stayConnected: Boolean,
        isAuthFailure: Boolean,
        isInForeground: Boolean,
        reason: String?,
    ) {
        val nextState =
            when {
                !stayConnected -> ConnectionState.DISCONNECTED
                isAuthFailure -> ConnectionState.AUTH_ERROR
                !isInForeground -> ConnectionState.DISCONNECTED
                else -> ConnectionState.ERROR
            }
        val nextError =
            if (nextState == ConnectionState.DISCONNECTED && stayConnected) null
            else reason ?: "Disconnected from VM"
        synchronized(stateLock) {
            if (!stayConnected) {
                mutableHostHealth.value = null
            }
        }
        updateChrome {
            it.copy(
                connectionState = nextState,
                isWorkspaceSynced = false,
                connectionError = nextError,
            )
        }
    }

    fun resetAllTabHistory(clearCachedSync: Boolean) {
        synchronized(stateLock) {
            subscribedTabId = null
            val activeId = mutableChromeState.value.activeTab?.id
            for ((tabId, tabStore) in tabStores) {
                tabStore.pendingSync = false
                if (clearCachedSync) tabStore.appliedSeq = -1L
                val prev = tabStore.history.value
                val next =
                    if (clearCachedSync) TabHistoryUiState(isSynced = false)
                    else
                        prev.copy(
                            isLoading = false,
                            isSyncingLatest = false,
                            isLoadingOlder = false,
                        )
                if (tabStore.setHistory(next) && tabId == activeId) {
                    mutableActiveHistory.value = next
                }
            }
            refreshUnconfirmedFinishedTabIdsLocked()
        }
    }

    fun replaceFromSnapshot(state: WorkspaceState) {
        synchronized(stateLock) { replaceFromSnapshotLocked(this, state) }
    }

    /**
     * Builds an immutable point-in-time [WorkspaceState] snapshot under [stateLock]. Intended for
     * diagnostics, debug dumps, trace harnesses, and tests — never called on the hot streaming
     * path.
     */
    fun snapshot(): WorkspaceState = synchronized(stateLock) { buildSnapshotLocked(this) }

    internal fun getOrCreateTabStoreLocked(tabId: String): TabStore =
        tabStores.getOrPut(tabId) { TabStore(tabId) }

    internal fun isActiveTabLocked(tabId: String): Boolean =
        mutableChromeState.value.activeTab?.id == tabId

    internal fun computeUnconfirmedFinishedTabIdsLocked(chrome: WorkspaceChromeState): Set<String> {
        val activeId = chrome.activeTab?.id
        var result: LinkedHashSet<String>? = null
        for (tab in chrome.tabs) {
            if (tab.status != TabStatus.DONE || tab.agent.isShell) continue
            if (isTabFinishedUnconfirmedLocked(tab, activeId)) {
                if (result == null) result = LinkedHashSet(4)
                result.add(tab.id)
            }
        }
        return result ?: emptySet()
    }

    internal fun withUnconfirmedFinishedTabIdsLocked(
        chrome: WorkspaceChromeState,
    ): WorkspaceChromeState {
        val nextUnconfirmed = computeUnconfirmedFinishedTabIdsLocked(chrome)
        return if (nextUnconfirmed == chrome.unconfirmedFinishedTabIds) {
            chrome
        } else {
            chrome.copy(unconfirmedFinishedTabIds = nextUnconfirmed)
        }
    }

    internal fun refreshUnconfirmedFinishedTabIdsLocked() {
        val cur = mutableChromeState.value
        val next = withUnconfirmedFinishedTabIdsLocked(cur)
        if (next !== cur) {
            mutableChromeState.value = next
        }
    }

    private fun isTabFinishedUnconfirmedLocked(tab: TabRecord, activeTabId: String?): Boolean {
        val tabStore = tabStores[tab.id] ?: return false
        if (tabStore.pendingOutgoing.value.isNotEmpty()) return true
        val msgs = tabStore.messages.value
        val hasUnfinishedLocalMessage =
            msgs.any { it.status == MessageStatus.STREAMING } ||
                msgs.lastOrNull()?.role == MessageRole.USER
        return if (tab.id == activeTabId) {
            isActiveTabFinishedUnconfirmedLocked(tab, tabStore, hasUnfinishedLocalMessage)
        } else {
            isBackgroundTabFinishedUnconfirmedLocked(tab, tabStore, hasUnfinishedLocalMessage)
        }
    }

    private fun hasInFlightTabSync(tabStore: TabStore): Boolean {
        val hist = tabStore.history.value
        return tabStore.pendingSync || hist.isLoading || hist.isSyncingLatest
    }

    private fun isActiveTabFinishedUnconfirmedLocked(
        tab: TabRecord,
        tabStore: TabStore,
        hasUnfinishedLocalMessage: Boolean,
    ): Boolean {
        val hist = tabStore.history.value
        val syncBlocked = hasInFlightTabSync(tabStore) || hist.historyError != null
        val subscriptionBlocked =
            trackSubscriptionState && (!hist.isSynced || subscribedTabId != tab.id)
        val behindServerSeq = tabStore.appliedSeq >= 0L && tabStore.appliedSeq < tab.seq
        return syncBlocked || subscriptionBlocked || behindServerSeq || hasUnfinishedLocalMessage
    }

    private fun isBackgroundTabFinishedUnconfirmedLocked(
        tab: TabRecord,
        tabStore: TabStore,
        hasUnfinishedLocalMessage: Boolean,
    ): Boolean {
        if (hasInFlightTabSync(tabStore)) return true
        val cacheAtOrBeyondTabSeq = tabStore.appliedSeq < 0L || tabStore.appliedSeq >= tab.seq
        return hasUnfinishedLocalMessage && cacheAtOrBeyondTabSeq
    }

    private fun clearActiveAliasesLocked() {
        if (mutableActiveMessages.value.isNotEmpty()) mutableActiveMessages.value = emptyList()
        if (mutableActivePendingOutgoing.value.isNotEmpty()) {
            mutableActivePendingOutgoing.value = emptyList()
        }
        if (mutableActiveArtifacts.value.isNotEmpty()) {
            mutableActiveArtifacts.value = emptyList()
        }
        if (mutableActivePinnedMessages.value.isNotEmpty()) {
            mutableActivePinnedMessages.value = emptyList()
        }
        val emptyHistory = TabHistoryUiState()
        if (mutableActiveHistory.value != emptyHistory) {
            mutableActiveHistory.value = emptyHistory
        }
        if (mutableActiveStatusDetail.value != null) mutableActiveStatusDetail.value = null
    }

    internal fun syncAllActiveAliasesLocked() {
        val activeTab = mutableChromeState.value.activeTab
        if (activeTab == null) {
            clearActiveAliasesLocked()
            return
        }
        val store = tabStores[activeTab.id]
        val nextMessages = store?.messages?.value.orEmpty()
        val nextPending = store?.pendingOutgoing?.value.orEmpty()
        val nextArtifacts = store?.artifacts?.value.orEmpty()
        val nextPinned = store?.pinnedMessages?.value.orEmpty()
        val nextHistory = store?.history?.value ?: TabHistoryUiState(isSynced = false)
        val nextDetail = if (store != null) store.statusDetail.value else activeTab.statusDetail

        if (nextMessages !== mutableActiveMessages.value) {
            mutableActiveMessages.value = nextMessages
        }
        if (nextPending !== mutableActivePendingOutgoing.value) {
            mutableActivePendingOutgoing.value = nextPending
        }
        if (nextArtifacts !== mutableActiveArtifacts.value) {
            mutableActiveArtifacts.value = nextArtifacts
        }
        if (nextPinned !== mutableActivePinnedMessages.value) {
            mutableActivePinnedMessages.value = nextPinned
        }
        if (nextHistory != mutableActiveHistory.value) mutableActiveHistory.value = nextHistory
        if (nextDetail != mutableActiveStatusDetail.value) {
            mutableActiveStatusDetail.value = nextDetail
        }
    }

    companion object {
        fun fromSnapshot(state: WorkspaceState): WorkspaceStore =
            WorkspaceStore().apply { replaceFromSnapshot(state) }
    }
}

private fun activeTabOf(tabs: List<TabRecord>, selectedTabId: String?): TabRecord? =
    tabs.firstOrNull { it.id == selectedTabId } ?: orderTabsWithPinnedFirst(tabs).firstOrNull()

private fun hasCommittedQueuedMutation(
    queued: List<QueuedMessage>,
    serverMessages: List<ChatMessage>,
): Boolean {
    if (queued.isEmpty() || serverMessages.isEmpty()) return false
    val committedMuts = HashSet<String>(serverMessages.size)
    for (msg in serverMessages) {
        msg.clientMutationId?.takeIf { it.isNotBlank() }?.let(committedMuts::add)
        msg.mergedClientMutationIds.filterTo(committedMuts) { it.isNotBlank() }
    }
    return committedMuts.isNotEmpty() &&
        queued.any { q -> q.clientMutationId != null && q.clientMutationId in committedMuts }
}

private fun isStaleHttpTabSnapshot(
    existing: TabRecord,
    incoming: TabRecord,
    serverMessages: List<ChatMessage>,
): Boolean {
    if (existing.seq > incoming.seq) return true
    val hasStaleTimestamp =
        existing.seq == incoming.seq &&
            incoming.updatedAt > 0L &&
            existing.updatedAt > incoming.updatedAt
    if (hasStaleTimestamp) return true
    return hasCommittedQueuedMutation(incoming.queuedMessages, serverMessages)
}

private fun applyTabReplacementToStoreLocked(
    store: WorkspaceStore,
    tabStore: TabStore,
    effectiveTab: TabRecord,
    isStale: Boolean,
    clearPendingMutationId: String?,
) {
    val detailChanged =
        if (isStale) {
            false
        } else {
            tabStore.latestTab = effectiveTab
            tabStore.setStatusDetail(effectiveTab.statusDetail)
        }
    var nextPending =
        reconcilePendingOutgoingForTab(
            pending = tabStore.pendingOutgoing.value,
            serverMessages = tabStore.messages.value,
            serverQueued = effectiveTab.queuedMessages,
        )
    if (clearPendingMutationId != null) {
        nextPending = removePendingOutgoingItem(nextPending, clearPendingMutationId)
    }
    val pendingChanged = tabStore.setPendingOutgoing(nextPending)
    if (store.isActiveTabLocked(effectiveTab.id)) {
        if (detailChanged) store.mutableActiveStatusDetail.value = effectiveTab.statusDetail
        if (pendingChanged) store.mutableActivePendingOutgoing.value = nextPending
    }
}

private fun applyTabReplacedLocked(
    store: WorkspaceStore,
    tab: TabRecord,
    updatedLastCwd: String?,
    clearPendingMutationId: String?,
) {
    val cur = store.mutableChromeState.value
    val idx = cur.tabs.indexOfFirst { it.id == tab.id }
    val tabStore = store.tabStores[tab.id]
    val existingTab = if (idx >= 0) cur.tabs[idx] else tabStore?.latestTab
    val isStale =
        existingTab != null &&
            isStaleHttpTabSnapshot(
                existing = existingTab,
                incoming = tab,
                serverMessages = tabStore?.messages?.value.orEmpty(),
            )
    if (tabStore != null) {
        applyTabReplacementToStoreLocked(
            store = store,
            tabStore = tabStore,
            effectiveTab = if (isStale) existingTab else tab,
            isStale = isStale,
            clearPendingMutationId = clearPendingMutationId,
        )
    }
    val tabsNeedChromeUpdate = !isStale && idx >= 0 && !cur.tabs[idx].hasSameChromeAs(tab)
    val cwdChanged = updatedLastCwd != null && updatedLastCwd != cur.lastCwd
    if (tabsNeedChromeUpdate || cwdChanged) {
        val nextTabs =
            if (tabsNeedChromeUpdate) ArrayList(cur.tabs).apply { set(idx, tab) } else cur.tabs
        store.mutableChromeState.value =
            store.withUnconfirmedFinishedTabIdsLocked(
                cur.copy(tabs = nextTabs, lastCwd = updatedLastCwd ?: cur.lastCwd),
            )
    } else {
        store.refreshUnconfirmedFinishedTabIdsLocked()
    }
}

private fun applyTabRevivedLocked(store: WorkspaceStore, resp: ReviveTabResponse) {
    val cur = store.mutableChromeState.value
    val revived = resp.tab
    val updatedTabs =
        if (cur.tabs.any { it.id == revived.id }) {
            cur.tabs.map { if (it.id == revived.id) revived else it }
        } else {
            cur.tabs + revived
        }
    val tabStore = store.getOrCreateTabStoreLocked(revived.id)
    tabStore.latestTab = revived
    tabStore.setStatusDetail(revived.statusDetail)
    tabStore.setMessages(resp.messages)
    tabStore.setArtifacts(collectTabArtifacts(revived.id, resp.messages, resp.artifacts))
    tabStore.setPinnedMessages(resolveTabPinnedMessages(resp.pinnedMessages, resp.messages))
    tabStore.setHistory(TabHistoryUiState(isSynced = true, hasMoreBefore = resp.hasMore))
    store.mutableChromeState.value =
        store.withUnconfirmedFinishedTabIdsLocked(
            cur.copy(
                tabs = updatedTabs,
                closedTabs = cur.closedTabs.filterNot { it.id == revived.id },
                selectedTabId = revived.id,
            ),
        )
    store.syncAllActiveAliasesLocked()
}

private fun applyTabSyncUpToDateLocked(
    store: WorkspaceStore,
    tabId: String,
    syncedTab: TabRecord,
    clearVisibleUnread: Boolean,
): String? {
    val cur = store.mutableChromeState.value
    val idx = cur.tabs.indexOfFirst { it.id == tabId }
    if (idx < 0) return null
    val tabStore = store.getOrCreateTabStoreLocked(tabId)
    val isVisibleActive = cur.activeTab?.id == tabId
    val unreadVisible =
        if (clearVisibleUnread && isVisibleActive && syncedTab.unread) tabId else null
    val effectiveTab = if (unreadVisible != null) syncedTab.copy(unread = false) else syncedTab

    tabStore.latestTab = effectiveTab
    tabStore.pendingSync = false
    if (effectiveTab.seq > tabStore.appliedSeq) {
        tabStore.appliedSeq = effectiveTab.seq
    }
    val detailChanged = tabStore.setStatusDetail(effectiveTab.statusDetail)
    val nextPending =
        reconcilePendingOutgoingForTab(
            pending = tabStore.pendingOutgoing.value,
            serverMessages = tabStore.messages.value,
            serverQueued = effectiveTab.queuedMessages,
        )
    val pendingChanged = tabStore.setPendingOutgoing(nextPending)
    val historyChanged =
        tabStore.setHistory(
            tabStore.history.value.copy(
                isLoading = false,
                isSynced = true,
                isSyncingLatest = false,
                historyError = null,
            ),
        )
    val candidateChrome =
        if (!cur.tabs[idx].hasSameChromeAs(effectiveTab)) {
            cur.copy(tabs = ArrayList(cur.tabs).apply { set(idx, effectiveTab) })
        } else {
            cur
        }
    val nextChrome = store.withUnconfirmedFinishedTabIdsLocked(candidateChrome)
    if (nextChrome !== cur) {
        store.mutableChromeState.value = nextChrome
    }
    if (store.isActiveTabLocked(tabId)) {
        if (detailChanged) store.mutableActiveStatusDetail.value = effectiveTab.statusDetail
        if (pendingChanged) store.mutableActivePendingOutgoing.value = nextPending
        if (historyChanged) store.mutableActiveHistory.value = tabStore.history.value
    }
    return unreadVisible
}

private fun syncActiveSlicesFromTabStoreLocked(store: WorkspaceStore, tabId: String) {
    if (!store.isActiveTabLocked(tabId)) return
    val tabStore = store.tabStores[tabId] ?: return
    val msgs = tabStore.messages.value
    if (msgs !== store.mutableActiveMessages.value) store.mutableActiveMessages.value = msgs
    val pending = tabStore.pendingOutgoing.value
    if (pending !== store.mutableActivePendingOutgoing.value) {
        store.mutableActivePendingOutgoing.value = pending
    }
    val arts = tabStore.artifacts.value
    if (arts !== store.mutableActiveArtifacts.value) store.mutableActiveArtifacts.value = arts
    val pinned = tabStore.pinnedMessages.value
    if (pinned !== store.mutableActivePinnedMessages.value) {
        store.mutableActivePinnedMessages.value = pinned
    }
    val hist = tabStore.history.value
    if (hist != store.mutableActiveHistory.value) store.mutableActiveHistory.value = hist
    val detail = tabStore.statusDetail.value
    if (detail != store.mutableActiveStatusDetail.value) {
        store.mutableActiveStatusDetail.value = detail
    }
}

private fun applyTabMessagesLoadedLocked(
    store: WorkspaceStore,
    tabId: String,
    res: TabMessagesResponse,
    clearOlderPageError: Boolean,
    markSynced: Boolean,
    clearVisibleUnread: Boolean,
): String? {
    val cur = store.mutableChromeState.value
    val idx = cur.tabs.indexOfFirst { it.id == tabId }
    val tabStore =
        store.tabStores[tabId]
            ?: if (idx >= 0) store.getOrCreateTabStoreLocked(tabId) else return null
    val unreadVisible = tabId.takeIf {
        clearVisibleUnread && cur.activeTab?.id == tabId && res.tab.unread
    }
    val effectiveTab = if (unreadVisible != null) res.tab.copy(unread = false) else res.tab

    val (mergedMessages, nextHasMore) =
        applySequencedMessages(
            existing = tabStore.messages.value,
            res = res,
            existingHasMoreBefore = tabStore.history.value.hasMoreBefore,
        )
    val mergedArtifacts = collectTabArtifacts(tabId, mergedMessages, res.artifacts)
    val nextPending =
        reconcilePendingOutgoingForTab(
            pending = tabStore.pendingOutgoing.value,
            serverMessages = mergedMessages,
            serverQueued = effectiveTab.queuedMessages,
        )
    tabStore.latestTab = effectiveTab
    tabStore.pendingSync = false
    val resolvedSeq = if (res.seq > 0L) res.seq else effectiveTab.seq
    if (resolvedSeq > tabStore.appliedSeq) {
        tabStore.appliedSeq = resolvedSeq
    }
    tabStore.setStatusDetail(effectiveTab.statusDetail)
    tabStore.setMessages(mergedMessages)
    tabStore.setArtifacts(mergedArtifacts)
    tabStore.setPinnedMessages(resolveTabPinnedMessages(res.pinnedMessages, mergedMessages))
    tabStore.setPendingOutgoing(nextPending)
    tabStore.setHistory(
        tabStore.history.value.copy(
            isLoading = false,
            isSynced = markSynced || tabStore.history.value.isSynced,
            isSyncingLatest = false,
            hasMoreBefore = nextHasMore,
            historyError = null,
            olderPageError =
                if (clearOlderPageError) null else tabStore.history.value.olderPageError,
        ),
    )
    val candidateChrome =
        if (idx >= 0 && !cur.tabs[idx].hasSameChromeAs(effectiveTab)) {
            cur.copy(tabs = ArrayList(cur.tabs).apply { set(idx, effectiveTab) })
        } else {
            cur
        }
    val nextChrome = store.withUnconfirmedFinishedTabIdsLocked(candidateChrome)
    if (nextChrome !== cur) {
        store.mutableChromeState.value = nextChrome
    }
    syncActiveSlicesFromTabStoreLocked(store, tabId)
    return unreadVisible
}

private fun applyOlderTabMessagesLoadedLocked(
    store: WorkspaceStore,
    tabId: String,
    res: TabMessagesResponse,
) {
    val cur = store.mutableChromeState.value
    val idx = cur.tabs.indexOfFirst { it.id == tabId }
    val tabStore = store.tabStores[tabId] ?: return
    val mergedMessages =
        prependOlderMessages(
            existing = tabStore.messages.value,
            older = res.messages,
            serverArtifacts = res.artifacts,
        )
    val mergedArtifacts = collectTabArtifacts(tabId, mergedMessages, res.artifacts)
    val nextPinned = resolveTabPinnedMessages(res.pinnedMessages, mergedMessages)
    tabStore.latestTab = res.tab
    val detailChanged = tabStore.setStatusDetail(res.tab.statusDetail)
    val msgsChanged = tabStore.setMessages(mergedMessages)
    val artsChanged = tabStore.setArtifacts(mergedArtifacts)
    val pinnedChanged = tabStore.setPinnedMessages(nextPinned)
    val historyChanged =
        tabStore.setHistory(
            tabStore.history.value.copy(
                isLoadingOlder = false,
                hasMoreBefore = res.hasMore,
                olderPageError = null,
            ),
        )
    if (idx >= 0 && !cur.tabs[idx].hasSameChromeAs(res.tab)) {
        store.mutableChromeState.value =
            cur.copy(tabs = ArrayList(cur.tabs).apply { set(idx, res.tab) })
    }
    if (store.isActiveTabLocked(tabId)) {
        if (detailChanged) store.mutableActiveStatusDetail.value = res.tab.statusDetail
        if (msgsChanged) store.mutableActiveMessages.value = mergedMessages
        if (artsChanged) store.mutableActiveArtifacts.value = mergedArtifacts
        if (pinnedChanged) store.mutableActivePinnedMessages.value = nextPinned
        if (historyChanged) store.mutableActiveHistory.value = tabStore.history.value
    }
}

private fun replaceFromSnapshotLocked(store: WorkspaceStore, state: WorkspaceState) {
    store.tabStores.clear()
    val tabById = state.tabs.associateBy { it.id }
    val allTabIds = collectAllSnapshotTabIds(state)
    for (tabId in allTabIds) {
        val tabStore = TabStore(tabId)
        val tab = tabById[tabId]
        tabStore.latestTab = tab
        tabStore.setStatusDetail(tab?.statusDetail)
        val tabMessages = state.messagesByTab[tabId]
        tabMessages?.let { tabStore.setMessages(it) }
        state.pendingOutgoingByTab[tabId]?.let { tabStore.setPendingOutgoing(it) }
        state.artifactsByTab[tabId]?.let { tabStore.setArtifacts(it) }
        val pinned = state.pinnedMessagesByTab[tabId] ?: derivePinnedMessages(tabMessages.orEmpty())
        if (pinned.isNotEmpty()) tabStore.setPinnedMessages(pinned)
        tabStore.setHistory(
            TabHistoryUiState(
                isLoading = tabId in state.loadingTabIds,
                isSynced = tabId in state.syncedTabIds,
                isSyncingLatest = tabId in state.syncingLatestTabIds,
                hasMoreBefore = state.hasMoreBeforeByTab[tabId] == true,
                isLoadingOlder = tabId in state.loadingOlderTabIds,
                historyError = state.historyErrorByTab[tabId],
                olderPageError = state.olderPageErrorByTab[tabId],
            ),
        )
        store.tabStores[tabId] = tabStore
    }
    store.mutableChromeState.value = state.toChromeState()
    store.syncAllActiveAliasesLocked()
}

private fun collectAllSnapshotTabIds(state: WorkspaceState): LinkedHashSet<String> =
    LinkedHashSet<String>().apply {
        for (tab in state.tabs) add(tab.id)
        addAll(state.messagesByTab.keys)
        addAll(state.pendingOutgoingByTab.keys)
        addAll(state.artifactsByTab.keys)
        addAll(state.pinnedMessagesByTab.keys)
        addAll(state.loadingTabIds)
        addAll(state.syncedTabIds)
        addAll(state.syncingLatestTabIds)
        addAll(state.loadingOlderTabIds)
        addAll(state.hasMoreBeforeByTab.keys)
        addAll(state.historyErrorByTab.keys)
        addAll(state.olderPageErrorByTab.keys)
    }

private fun buildSnapshotLocked(store: WorkspaceStore): WorkspaceState {
    val chrome = store.mutableChromeState.value
    val mergedTabs = chrome.tabs.map { tab -> store.tabStores[tab.id]?.latestTab ?: tab }
    val messagesByTab = LinkedHashMap<String, List<ChatMessage>>()
    val pendingOutgoingByTab = LinkedHashMap<String, List<PendingOutgoingMessage>>()
    val artifactsByTab = LinkedHashMap<String, List<HtmlArtifact>>()
    val pinnedMessagesByTab = LinkedHashMap<String, List<PinnedMessageSummary>>()
    val loadingTabIds = LinkedHashSet<String>()
    val syncedTabIds = LinkedHashSet<String>()
    val syncingLatestTabIds = LinkedHashSet<String>()
    val loadingOlderTabIds = LinkedHashSet<String>()
    val hasMoreBeforeByTab = LinkedHashMap<String, Boolean>()
    val historyErrorByTab = LinkedHashMap<String, String>()
    val olderPageErrorByTab = LinkedHashMap<String, String>()

    for ((tabId, tabStore) in store.tabStores) {
        tabStore.messages.value.takeIf { it.isNotEmpty() }?.let { messagesByTab[tabId] = it }
        tabStore.pendingOutgoing.value
            .takeIf { it.isNotEmpty() }
            ?.let { pendingOutgoingByTab[tabId] = it }
        tabStore.artifacts.value.takeIf { it.isNotEmpty() }?.let { artifactsByTab[tabId] = it }
        tabStore.pinnedMessages.value
            .takeIf { it.isNotEmpty() }
            ?.let { pinnedMessagesByTab[tabId] = it }
        val hist = tabStore.history.value
        if (hist.isLoading) loadingTabIds.add(tabId)
        if (hist.isSynced) syncedTabIds.add(tabId)
        if (hist.isSyncingLatest) syncingLatestTabIds.add(tabId)
        if (hist.isLoadingOlder) loadingOlderTabIds.add(tabId)
        if (hist.hasMoreBefore) hasMoreBeforeByTab[tabId] = true
        hist.historyError?.let { historyErrorByTab[tabId] = it }
        hist.olderPageError?.let { olderPageErrorByTab[tabId] = it }
    }

    return WorkspaceState(
        config = chrome.config,
        connectionState = chrome.connectionState,
        isWorkspaceSynced = chrome.isWorkspaceSynced,
        connectionEpoch = chrome.connectionEpoch,
        connectionError = chrome.connectionError,
        serverInfo = chrome.serverInfo,
        tabs = mergedTabs,
        closedTabs = chrome.closedTabs,
        selectedTabId = chrome.selectedTabId,
        lastCwd = chrome.lastCwd,
        messagesByTab = messagesByTab,
        pendingOutgoingByTab = pendingOutgoingByTab,
        artifactsByTab = artifactsByTab,
        pinnedMessagesByTab = pinnedMessagesByTab,
        loadingTabIds = loadingTabIds,
        syncedTabIds = syncedTabIds,
        syncingLatestTabIds = syncingLatestTabIds,
        unconfirmedFinishedTabIds = chrome.unconfirmedFinishedTabIds,
        loadingOlderTabIds = loadingOlderTabIds,
        hasMoreBeforeByTab = hasMoreBeforeByTab,
        historyErrorByTab = historyErrorByTab,
        olderPageErrorByTab = olderPageErrorByTab,
        bannerMessage = chrome.bannerMessage,
        daemonUpdateStatus = chrome.daemonUpdateStatus,
        desktopStatus = chrome.desktopStatus,
        throughput = chrome.throughput,
        reminders = chrome.reminders,
    )
}

private inline fun updateChromeIfChangedLocked(
    store: WorkspaceStore,
    transform: (WorkspaceChromeState) -> WorkspaceChromeState,
): String? {
    val cur = store.mutableChromeState.value
    val next = transform(cur)
    if (next != cur) store.mutableChromeState.value = next
    return null
}

private fun applyEventToStoreLocked(
    store: WorkspaceStore,
    event: WsServerEvent,
    preferredTabId: String?,
    clearVisibleUnread: Boolean,
): String? =
    when (event) {
        is WsServerEvent.Snapshot ->
            applySnapshotEventLocked(store, event, preferredTabId, clearVisibleUnread)
        is WsServerEvent.ModelThroughput ->
            updateChromeIfChangedLocked(store) { it.copy(throughput = event.throughput) }
        is WsServerEvent.TabCreated -> applyTabCreatedEventLocked(store, event, clearVisibleUnread)
        is WsServerEvent.TabUpdated -> applyTabUpdatedEventLocked(store, event, clearVisibleUnread)
        is WsServerEvent.TabStatus -> applyTabStatusEventLocked(store, event, clearVisibleUnread)
        is WsServerEvent.TabDeleted ->
            applyDeletedTabLocked(
                store = store,
                tabId = event.tabId,
                archived = event.closedTab?.toTabRecord(),
                prunedTabIds = event.prunedTabIds,
                clearVisibleUnread = clearVisibleUnread,
            )
        is WsServerEvent.MessageCreated -> {
            applyMessageCreatedLocked(store, event)
            null
        }
        is WsServerEvent.MessageDelta -> {
            applyMessageDeltaLocked(store, event)
            null
        }
        is WsServerEvent.ToolUpdate -> {
            applyToolUpdateLocked(store, event)
            null
        }
        is WsServerEvent.MessageUpdated -> {
            applyMessageUpdatedLocked(store, event)
            null
        }
        is WsServerEvent.MessagesTruncated -> {
            applyMessagesTruncatedLocked(store, event)
            null
        }
        is WsServerEvent.DaemonUpdateStatus ->
            updateChromeIfChangedLocked(store) {
                it.copy(
                    daemonUpdateStatus =
                        event.update.takeUnless { u -> u.state == DaemonUpdatePhase.Idle },
                )
            }
        is WsServerEvent.DesktopStatus ->
            updateChromeIfChangedLocked(store) { it.copy(desktopStatus = event.desktop) }
        is WsServerEvent.HostHealth -> applyHostHealthLocked(store, event.health)
        is WsServerEvent.ArtifactCreated -> {
            applyArtifactEventLocked(store, event.tabId, event.artifact)
            null
        }
        is WsServerEvent.ArtifactUpdated -> {
            applyArtifactEventLocked(store, event.tabId, event.artifact)
            null
        }
        is WsServerEvent.ReminderCreated,
        is WsServerEvent.ReminderUpdated,
        is WsServerEvent.ReminderDeleted -> applyReminderEventLocked(store, event)
        is WsServerEvent.TabSync,
        is WsServerEvent.AppStateRequest,
        is WsServerEvent.PhoneNotesRequest,
        is WsServerEvent.Unknown -> null
    }

private fun applyHostHealthLocked(store: WorkspaceStore, incoming: HostHealth): String? {
    val prev = store.mutableHostHealth.value
    val merged = if (incoming.history != null) incoming else incoming.copy(history = prev?.history)
    if (merged != prev) {
        store.mutableHostHealth.value = merged
    }
    return null
}

private fun upsertReminder(
    existing: List<ReminderNote>,
    incoming: ReminderNote,
): List<ReminderNote> {
    val updated =
        if (existing.any { it.id == incoming.id }) {
            existing.map { if (it.id == incoming.id) incoming else it }
        } else {
            existing + incoming
        }
    return updated.sortedWith(
        compareByDescending<ReminderNote> { it.pinned }
            .thenByDescending { it.updatedAt }
            .thenBy { it.id },
    )
}

private fun applyReminderEventLocked(store: WorkspaceStore, event: WsServerEvent): String? =
    when (event) {
        is WsServerEvent.ReminderCreated ->
            updateChromeIfChangedLocked(store) {
                it.copy(reminders = upsertReminder(it.reminders, event.reminder))
            }
        is WsServerEvent.ReminderUpdated ->
            updateChromeIfChangedLocked(store) {
                it.copy(reminders = upsertReminder(it.reminders, event.reminder))
            }
        is WsServerEvent.ReminderDeleted ->
            updateChromeIfChangedLocked(store) {
                it.copy(reminders = it.reminders.filterNot { n -> n.id == event.reminderId })
            }
        else -> null
    }

private fun applySnapshotEventLocked(
    store: WorkspaceStore,
    event: WsServerEvent.Snapshot,
    preferredTabId: String?,
    clearVisibleUnread: Boolean,
): String? {
    val cur = store.mutableChromeState.value
    val incomingTabs = event.tabs
    val validCurrent = cur.selectedTabId?.takeIf { id -> incomingTabs.any { it.id == id } }
    val validPreferred = preferredTabId?.takeIf { id -> incomingTabs.any { it.id == id } }
    val validServerActive = event.activeTabId?.takeIf { id -> incomingTabs.any { it.id == id } }
    val nextSelected =
        validCurrent ?: validPreferred ?: validServerActive ?: incomingTabs.firstOrNull()?.id
    val nextServer = event.server.takeUnless { it == ServerInfo() } ?: cur.serverInfo
    val nextUpdateStatus =
        when {
            nextServer == null -> null
            cur.daemonUpdateStatus?.isRestarting == true -> null
            else -> cur.daemonUpdateStatus
        }

    val incomingIds = incomingTabs.mapTo(HashSet(incomingTabs.size * 2)) { it.id }
    store.tabStores.keys.retainAll(incomingIds)

    val visibleActive = activeTabOf(incomingTabs, nextSelected)
    val unreadVisibleId =
        if (clearVisibleUnread && visibleActive?.unread == true) visibleActive.id else null
    val effectiveTabs =
        if (unreadVisibleId == null) incomingTabs
        else incomingTabs.map { if (it.id == unreadVisibleId) it.copy(unread = false) else it }

    for (tab in effectiveTabs) {
        val tabStore = store.getOrCreateTabStoreLocked(tab.id)
        tabStore.latestTab = tab
        tabStore.setStatusDetail(tab.statusDetail)
        tabStore.setPendingOutgoing(
            reconcilePendingOutgoingForTab(
                pending = tabStore.pendingOutgoing.value,
                serverMessages = tabStore.messages.value,
                serverQueued = tab.queuedMessages,
            ),
        )
    }

    store.subscribedTabId = null
    for (tabStore in store.tabStores.values) {
        tabStore.pendingSync = false
    }
    store.mutableHostHealth.value = event.hostHealth
    store.mutableChromeState.value =
        store.withUnconfirmedFinishedTabIdsLocked(
            cur.copy(
                connectionState = ConnectionState.CONNECTED,
                isWorkspaceSynced = true,
                connectionEpoch = cur.connectionEpoch + 1,
                connectionError = null,
                serverInfo = nextServer,
                throughput = event.throughput,
                tabs = effectiveTabs,
                closedTabs = event.closedTabs.map { it.toTabRecord() },
                selectedTabId = nextSelected,
                daemonUpdateStatus = nextUpdateStatus,
                desktopStatus = event.desktop,
                reminders = event.reminders,
            ),
        )
    store.syncAllActiveAliasesLocked()
    return unreadVisibleId
}

private fun applyTabCreatedEventLocked(
    store: WorkspaceStore,
    event: WsServerEvent.TabCreated,
    clearVisibleUnread: Boolean,
): String? {
    val cur = store.mutableChromeState.value
    val tab = event.tab
    val nextSelected = cur.selectedTabId ?: tab.id
    val rawTabs =
        if (cur.tabs.any { it.id == tab.id }) cur.tabs.map { if (it.id == tab.id) tab else it }
        else cur.tabs + tab
    val visibleActive = activeTabOf(rawTabs, nextSelected)
    val unreadVisibleId =
        if (clearVisibleUnread && visibleActive?.unread == true) visibleActive.id else null
    val effectiveTab = if (unreadVisibleId == tab.id) tab.copy(unread = false) else tab
    val nextTabs =
        if (unreadVisibleId == null) rawTabs
        else rawTabs.map { if (it.id == unreadVisibleId) it.copy(unread = false) else it }
    val tabStore = store.getOrCreateTabStoreLocked(effectiveTab.id)
    tabStore.latestTab = effectiveTab
    tabStore.setStatusDetail(effectiveTab.statusDetail)
    if (unreadVisibleId != null && unreadVisibleId != effectiveTab.id) {
        store.tabStores[unreadVisibleId]?.let { it.latestTab = it.latestTab?.copy(unread = false) }
    }
    val prevActiveId = cur.activeTab?.id
    store.mutableChromeState.value =
        store.withUnconfirmedFinishedTabIdsLocked(
            cur.copy(
                tabs = nextTabs,
                closedTabs = cur.closedTabs.filterNot { it.id == tab.id },
                selectedTabId = nextSelected,
            ),
        )
    if (
        store.mutableChromeState.value.activeTab?.id != prevActiveId ||
            store.isActiveTabLocked(tab.id)
    ) {
        store.syncAllActiveAliasesLocked()
    }
    return unreadVisibleId
}

private fun updateChromeForTabUpdatedLocked(
    store: WorkspaceStore,
    cur: WorkspaceChromeState,
    idx: Int,
    effectiveTab: TabRecord,
    unreadOtherId: String?,
) {
    val chromeChanged =
        idx < 0 || !cur.tabs[idx].hasSameChromeAs(effectiveTab) || unreadOtherId != null
    val candidate =
        if (!chromeChanged) {
            cur
        } else {
            val updatedTabs =
                if (idx >= 0) ArrayList(cur.tabs).apply { set(idx, effectiveTab) }
                else cur.tabs + effectiveTab
            val finalTabs =
                if (unreadOtherId != null) {
                    store.tabStores[unreadOtherId]?.let {
                        it.latestTab = it.latestTab?.copy(unread = false)
                    }
                    updatedTabs.map { if (it.id == unreadOtherId) it.copy(unread = false) else it }
                } else {
                    updatedTabs
                }
            cur.copy(tabs = finalTabs)
        }
    val nextChrome = store.withUnconfirmedFinishedTabIdsLocked(candidate)
    if (nextChrome !== cur) {
        store.mutableChromeState.value = nextChrome
    }
}

private fun applyTabUpdatedEventLocked(
    store: WorkspaceStore,
    event: WsServerEvent.TabUpdated,
    clearVisibleUnread: Boolean,
): String? {
    val cur = store.mutableChromeState.value
    val tab = event.tab
    val idx = cur.tabs.indexOfFirst { it.id == tab.id }
    val prevActiveId = cur.activeTab?.id
    val candidateTabs =
        if (idx >= 0) ArrayList(cur.tabs).apply { set(idx, tab) } else cur.tabs + tab
    val visibleActive = activeTabOf(candidateTabs, cur.selectedTabId)
    val unreadVisibleId = visibleActive?.id?.takeIf { clearVisibleUnread && visibleActive.unread }
    val effectiveTab = if (unreadVisibleId == tab.id) tab.copy(unread = false) else tab

    val tabStore = store.getOrCreateTabStoreLocked(effectiveTab.id)
    tabStore.latestTab = effectiveTab
    tabStore.setStatusDetail(effectiveTab.statusDetail)
    tabStore.setPendingOutgoing(
        reconcilePendingOutgoingForTab(
            pending = tabStore.pendingOutgoing.value,
            serverMessages = tabStore.messages.value,
            serverQueued = effectiveTab.queuedMessages,
        ),
    )

    val unreadOtherId = unreadVisibleId?.takeIf { it != tab.id }
    updateChromeForTabUpdatedLocked(store, cur, idx, effectiveTab, unreadOtherId)

    val nextActiveId = store.mutableChromeState.value.activeTab?.id
    if (nextActiveId != prevActiveId) {
        store.syncAllActiveAliasesLocked()
    } else {
        syncActiveSlicesFromTabStoreLocked(store, effectiveTab.id)
    }
    return unreadVisibleId
}

private fun applyTabStatusEventLocked(
    store: WorkspaceStore,
    event: WsServerEvent.TabStatus,
    clearVisibleUnread: Boolean,
): String? {
    val cur = store.mutableChromeState.value
    val idx = cur.tabs.indexOfFirst { it.id == event.tabId }
    if (idx < 0) return null
    val tabStore = store.getOrCreateTabStoreLocked(event.tabId)
    val baseTab = tabStore.latestTab ?: cur.tabs[idx]
    val nextUpdatedAt = if (event.updatedAt > 0L) event.updatedAt else baseTab.updatedAt
    val updatedTab =
        baseTab.copy(
            status = event.status,
            statusDetail = event.statusDetail,
            updatedAt = nextUpdatedAt,
        )
    tabStore.latestTab = updatedTab
    if (tabStore.setStatusDetail(event.statusDetail) && store.isActiveTabLocked(event.tabId)) {
        store.mutableActiveStatusDetail.value = event.statusDetail
    }
    if (cur.tabs[idx].status != event.status) {
        store.mutableChromeState.value =
            store.withUnconfirmedFinishedTabIdsLocked(
                cur.copy(tabs = ArrayList(cur.tabs).apply { set(idx, updatedTab) }),
            )
    }
    if (!clearVisibleUnread) return null
    val visible = store.mutableChromeState.value.activeTab ?: return null
    if (!visible.unread) return null
    store.tabStores[visible.id]?.let { it.latestTab = it.latestTab?.copy(unread = false) }
    val latestChrome = store.mutableChromeState.value
    store.mutableChromeState.value =
        store.withUnconfirmedFinishedTabIdsLocked(
            latestChrome.copy(
                tabs =
                    latestChrome.tabs.map {
                        if (it.id == visible.id) it.copy(unread = false) else it
                    },
            ),
        )
    return visible.id
}

private fun applyDeletedTabLocked(
    store: WorkspaceStore,
    tabId: String,
    archived: TabRecord?,
    prunedTabIds: List<String>,
    clearVisibleUnread: Boolean,
): String? {
    val cur = store.mutableChromeState.value
    val prevActiveId = cur.activeTab?.id
    store.tabStores.remove(tabId)
    if (store.subscribedTabId == tabId) store.subscribedTabId = null
    val remaining = cur.tabs.filterNot { it.id == tabId }
    val nextSelected =
        if (cur.selectedTabId == tabId) remaining.lastOrNull()?.id else cur.selectedTabId
    val nextClosed = computeDeletedClosedTabs(cur.closedTabs, tabId, archived, prunedTabIds)
    val visibleActive = activeTabOf(remaining, nextSelected)
    val unreadVisibleId =
        if (clearVisibleUnread && visibleActive?.unread == true) visibleActive.id else null
    val finalTabs =
        if (unreadVisibleId == null) {
            remaining
        } else {
            store.tabStores[unreadVisibleId]?.let {
                it.latestTab = it.latestTab?.copy(unread = false)
            }
            remaining.map { if (it.id == unreadVisibleId) it.copy(unread = false) else it }
        }
    store.mutableChromeState.value =
        store.withUnconfirmedFinishedTabIdsLocked(
            cur.copy(tabs = finalTabs, closedTabs = nextClosed, selectedTabId = nextSelected),
        )
    if (store.mutableChromeState.value.activeTab?.id != prevActiveId || remaining.isEmpty()) {
        store.syncAllActiveAliasesLocked()
    }
    return unreadVisibleId
}

private fun applyMessageCreatedLocked(store: WorkspaceStore, event: WsServerEvent.MessageCreated) {
    val tabStore = store.getOrCreateTabStoreLocked(event.tabId)
    if (event.seq > tabStore.appliedSeq) {
        tabStore.appliedSeq = event.seq
    }
    val nextMessages = upsertMessage(tabStore.messages.value, event.message)
    val msgsChanged = tabStore.setMessages(nextMessages)
    val nextPinned =
        if (event.message.pinned) {
            reconcilePinnedMessages(tabStore.pinnedMessages.value, event.message)
        } else {
            tabStore.pinnedMessages.value
        }
    val pinnedChanged = tabStore.setPinnedMessages(nextPinned)
    val nextPending =
        reconcilePendingOutgoingForMessage(tabStore.pendingOutgoing.value, event.message)
    val pendingChanged = tabStore.setPendingOutgoing(nextPending)
    if (store.isActiveTabLocked(event.tabId)) {
        if (msgsChanged) store.mutableActiveMessages.value = nextMessages
        if (pinnedChanged) store.mutableActivePinnedMessages.value = nextPinned
        if (pendingChanged) store.mutableActivePendingOutgoing.value = nextPending
    }
    if (msgsChanged || pendingChanged) {
        store.refreshUnconfirmedFinishedTabIdsLocked()
    }
}

private fun applyMessageDeltaLocked(store: WorkspaceStore, event: WsServerEvent.MessageDelta) {
    val tabStore = store.tabStores[event.tabId] ?: return
    val nextMessages =
        applyMessageDelta(
            existing = tabStore.messages.value,
            messageId = event.messageId,
            textDelta = event.textDelta,
            thinkingDelta = event.thinkingDelta,
        )
    if (tabStore.setMessages(nextMessages) && store.isActiveTabLocked(event.tabId)) {
        store.mutableActiveMessages.value = nextMessages
    }
}

private fun applyToolUpdateLocked(store: WorkspaceStore, event: WsServerEvent.ToolUpdate) {
    val tabStore = store.tabStores[event.tabId] ?: return
    val nextMessages =
        applyToolUpdate(
            existing = tabStore.messages.value,
            messageId = event.messageId,
            toolCall = event.toolCall,
        )
    if (tabStore.setMessages(nextMessages) && store.isActiveTabLocked(event.tabId)) {
        store.mutableActiveMessages.value = nextMessages
    }
}

private fun applyMessageUpdatedLocked(store: WorkspaceStore, event: WsServerEvent.MessageUpdated) {
    if (event.seq > 0L) {
        val tabStore = store.getOrCreateTabStoreLocked(event.tabId)
        if (event.seq > tabStore.appliedSeq) {
            tabStore.appliedSeq = event.seq
        }
    }
    applyMessageUpdatedInStoreLocked(store, event.tabId, event.message)
}

private fun pruneTruncatedArtifacts(
    artifacts: List<HtmlArtifact>,
    existingMessages: List<ChatMessage>,
    cutIdx: Int,
): List<HtmlArtifact> {
    if (artifacts.isEmpty() || existingMessages.isEmpty()) return artifacts
    val removed =
        if (cutIdx >= 0) existingMessages.subList(cutIdx, existingMessages.size)
        else existingMessages
    val removedIds = removed.mapTo(HashSet(removed.size)) { it.id }
    return artifacts.filterNot { art -> art.messageId != null && art.messageId in removedIds }
}

private fun applyMessagesTruncatedLocked(
    store: WorkspaceStore,
    event: WsServerEvent.MessagesTruncated,
) {
    val tabStore = store.getOrCreateTabStoreLocked(event.tabId)
    if (event.seq > tabStore.appliedSeq) {
        tabStore.appliedSeq = event.seq
    }
    val existing = tabStore.messages.value
    val cutIdx = existing.indexOfFirst { it.id == event.fromMessageId }
    val nextMessages = if (cutIdx >= 0) existing.subList(0, cutIdx).toList() else emptyList()
    val nextArtifacts = pruneTruncatedArtifacts(tabStore.artifacts.value, existing, cutIdx)
    val msgsChanged = tabStore.setMessages(nextMessages)
    val artifactsChanged = tabStore.setArtifacts(nextArtifacts)
    val pinnedChanged = tabStore.setPinnedMessages(event.pinnedMessages)
    val pendingChanged = tabStore.setPendingOutgoing(emptyList())
    val nextHistory =
        tabStore.history.value.copy(
            hasMoreBefore = event.remainingCount > nextMessages.size,
            historyError = null,
        )
    val historyChanged = tabStore.setHistory(nextHistory)
    if (store.isActiveTabLocked(event.tabId)) {
        if (msgsChanged) store.mutableActiveMessages.value = nextMessages
        if (artifactsChanged) store.mutableActiveArtifacts.value = nextArtifacts
        if (pinnedChanged) store.mutableActivePinnedMessages.value = event.pinnedMessages
        if (pendingChanged) store.mutableActivePendingOutgoing.value = emptyList()
        if (historyChanged) store.mutableActiveHistory.value = nextHistory
    }
    if (msgsChanged || pendingChanged || historyChanged) {
        store.refreshUnconfirmedFinishedTabIdsLocked()
    }
}

private fun applyMessageUpdatedInStoreLocked(
    store: WorkspaceStore,
    tabId: String,
    message: ChatMessage,
) {
    val tabStore = store.getOrCreateTabStoreLocked(tabId)
    val nextMessages =
        applyMessageUpdated(
            existing = tabStore.messages.value,
            msg = message,
            hasMoreBefore = tabStore.history.value.hasMoreBefore,
        )
    val msgsChanged = tabStore.setMessages(nextMessages)
    val nextPinned = reconcilePinnedMessages(tabStore.pinnedMessages.value, message)
    val pinnedChanged = tabStore.setPinnedMessages(nextPinned)
    var artsChanged = false
    var nextArtifacts = tabStore.artifacts.value
    if (message.artifacts.isNotEmpty()) {
        val normalized =
            message.artifacts.map { art ->
                if (art.tabId.isBlank()) art.copy(tabId = tabId) else art
            }
        nextArtifacts = mergeArtifactLists(tabStore.artifacts.value, normalized)
        artsChanged = tabStore.setArtifacts(nextArtifacts)
    }
    if (store.isActiveTabLocked(tabId)) {
        if (msgsChanged) store.mutableActiveMessages.value = nextMessages
        if (pinnedChanged) store.mutableActivePinnedMessages.value = nextPinned
        if (artsChanged) store.mutableActiveArtifacts.value = nextArtifacts
    }
    if (msgsChanged) {
        store.refreshUnconfirmedFinishedTabIdsLocked()
    }
}

private fun applyMessagePinStateInStoreLocked(
    store: WorkspaceStore,
    tabId: String,
    message: ChatMessage,
) {
    val tabStore = store.getOrCreateTabStoreLocked(tabId)
    val existing = tabStore.messages.value
    val idx = existing.indexOfFirst { it.id == message.id }
    val effectiveMsg: ChatMessage
    val nextMessages: List<ChatMessage>
    if (idx >= 0) {
        val cur = existing[idx]
        effectiveMsg = cur.copy(pinned = message.pinned, pinnedAt = message.pinnedAt)
        nextMessages =
            if (effectiveMsg == cur) existing
            else ArrayList(existing).apply { set(idx, effectiveMsg) }
    } else {
        effectiveMsg = message
        nextMessages = existing
    }
    val msgsChanged = tabStore.setMessages(nextMessages)
    val nextPinned = reconcilePinnedMessages(tabStore.pinnedMessages.value, effectiveMsg)
    val pinnedChanged = tabStore.setPinnedMessages(nextPinned)
    if (store.isActiveTabLocked(tabId)) {
        if (msgsChanged) store.mutableActiveMessages.value = nextMessages
        if (pinnedChanged) store.mutableActivePinnedMessages.value = nextPinned
    }
}

private fun applyArtifactEventLocked(
    store: WorkspaceStore,
    eventTabId: String,
    artifact: HtmlArtifact,
) {
    val tabId =
        eventTabId.takeIf { it.isNotBlank() } ?: artifact.tabId.takeIf { it.isNotBlank() } ?: return
    upsertArtifactInStoreLocked(store, tabId, artifact)
}

private fun upsertArtifactInStoreLocked(
    store: WorkspaceStore,
    tabId: String,
    rawArtifact: HtmlArtifact,
) {
    val artifact = if (rawArtifact.tabId.isBlank()) rawArtifact.copy(tabId = tabId) else rawArtifact
    val tabStore = store.getOrCreateTabStoreLocked(tabId)
    val nextArtifacts = mergeArtifactLists(tabStore.artifacts.value, listOf(artifact))
    val artsChanged = tabStore.setArtifacts(nextArtifacts)
    val nextMessages = upsertArtifactIntoMessages(tabStore.messages.value, artifact)
    val msgsChanged = tabStore.setMessages(nextMessages)
    if (store.isActiveTabLocked(tabId)) {
        if (artsChanged) store.mutableActiveArtifacts.value = nextArtifacts
        if (msgsChanged) store.mutableActiveMessages.value = nextMessages
    }
}
