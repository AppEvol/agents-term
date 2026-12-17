package com.appevol.agentsterm.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Buffers high-frequency `message_delta` chunks per `(tabId, messageId)` in mutable
 * [StringBuilder]s so streaming avoids O(N^2) immutable string allocations and background-tab
 * updates do not emit [WorkspaceState] copies until flushed.
 *
 * Callers must hold their synchronization lock (for example `AgentsTermRepository.socketLock`) when
 * invoking methods on this buffer.
 */
class PendingDeltaBuffer(
    private val scope: CoroutineScope,
    private val flushIntervalMs: Long,
    private val clockMs: () -> Long,
    private val onTabFlushed: ((tabId: String, maxSeq: Long) -> Unit)? = null,
) {
    private data class Key(val tabId: String, val messageId: String)

    private class Entry(
        val text: StringBuilder = StringBuilder(),
        val thinking: StringBuilder = StringBuilder(),
        var hasText: Boolean = false,
        var hasThinking: Boolean = false,
        var maxSeq: Long = 0L,
    ) {
        fun append(textDelta: String?, thinkingDelta: String?, seq: Long? = null) {
            if (textDelta != null) {
                text.append(textDelta)
                hasText = true
            }
            if (thinkingDelta != null) {
                thinking.append(thinkingDelta)
                hasThinking = true
            }
            if (seq != null && seq > maxSeq) {
                maxSeq = seq
            }
        }

        fun applyTo(msg: ChatMessage): ChatMessage? {
            if (!hasText && !hasThinking) return null
            val updated =
                applyDeltaToMessage(
                    msg = msg,
                    textDelta = if (hasText) text else null,
                    thinkingDelta = if (hasThinking) thinking else null,
                )
            return if (updated !== msg) updated else null
        }
    }

    private val entries = LinkedHashMap<Key, Entry>()
    private var flushJob: Job? = null
    private var hasFlushedActive = false
    private var lastActiveFlushMs = 0L

    /**
     * Records a `message_delta` frame. Active-tab deltas use leading+trailing throttling via
     * [flushIntervalMs]; background-tab deltas stay buffered without emitting state.
     */
    fun recordDelta(
        event: WsServerEvent.MessageDelta,
        activeTabId: String?,
        flushNow: (tabId: String) -> Unit,
        onScheduledFlush: () -> Unit,
    ) {
        val tabId = event.tabId
        val messageId = event.messageId
        if (event.textDelta == null && event.thinkingDelta == null) return
        entries
            .getOrPut(Key(tabId, messageId)) { Entry() }
            .append(event.textDelta, event.thinkingDelta, event.seq.takeIf { it > 0L })
        if (tabId != activeTabId) return
        val now = clockMs()
        val elapsed = now - lastActiveFlushMs
        if (flushIntervalMs <= 0L || !hasFlushedActive || elapsed >= flushIntervalMs) {
            cancelScheduledFlush()
            flushNow(tabId)
            markActiveFlushed(now)
        } else if (flushJob?.isActive != true) {
            val delayMs = (flushIntervalMs - elapsed).coerceAtLeast(1L)
            flushJob = scope.launch {
                delay(delayMs)
                onScheduledFlush()
            }
        }
    }

    fun onScheduledFlushEntered() {
        flushJob = null
    }

    fun markActiveFlushed(nowMs: Long = clockMs()) {
        hasFlushedActive = true
        lastActiveFlushMs = nowMs
    }

    fun cancelScheduledFlush() {
        flushJob?.cancel()
        flushJob = null
    }

    fun maxSeqForTab(tabId: String): Long? {
        var best = 0L
        for ((key, entry) in entries) {
            if (key.tabId == tabId && entry.maxSeq > best) {
                best = entry.maxSeq
            }
        }
        return best.takeIf { it > 0L }
    }

    fun clear(tabId: String? = null) {
        if (tabId == null) {
            entries.clear()
            cancelScheduledFlush()
            hasFlushedActive = false
            return
        }
        val iter = entries.keys.iterator()
        while (iter.hasNext()) {
            if (iter.next().tabId == tabId) iter.remove()
        }
        if (entries.isEmpty()) {
            cancelScheduledFlush()
        }
    }

    fun prepareStoreForEvent(store: WorkspaceStore, event: WsServerEvent) {
        when (event) {
            is WsServerEvent.Snapshot -> clear()
            is WsServerEvent.TabDeleted -> clear(tabId = event.tabId)
            is WsServerEvent.MessagesTruncated -> clear(tabId = event.tabId)
            is WsServerEvent.ToolUpdate -> applyToStore(store, tabId = event.tabId, consume = true)
            is WsServerEvent.MessageUpdated ->
                applyToStore(store, tabId = event.tabId, consume = true)
            is WsServerEvent.MessageCreated ->
                applyToStore(store, tabId = event.tabId, consume = true)
            is WsServerEvent.TabUpdated ->
                if (event.tab.status != TabStatus.WORKING) {
                    applyToStore(store, tabId = event.tab.id, consume = true)
                }
            is WsServerEvent.TabStatus ->
                if (event.status != TabStatus.WORKING) {
                    applyToStore(store, tabId = event.tabId, consume = true)
                }
            is WsServerEvent.TabCreated,
            is WsServerEvent.TabSync,
            is WsServerEvent.MessageDelta,
            is WsServerEvent.ArtifactCreated,
            is WsServerEvent.ArtifactUpdated,
            is WsServerEvent.ModelThroughput,
            is WsServerEvent.DaemonUpdateStatus,
            is WsServerEvent.DesktopStatus,
            is WsServerEvent.HostHealth,
            is WsServerEvent.ReminderCreated,
            is WsServerEvent.ReminderUpdated,
            is WsServerEvent.ReminderDeleted,
            is WsServerEvent.AppStateRequest,
            is WsServerEvent.PhoneNotesRequest,
            is WsServerEvent.Unknown -> Unit
        }
    }

    /**
     * Applies buffered deltas directly into [store]'s per-tab [TabStore] flows without copying any
     * workspace-wide map. Returns `true` when at least one tab's messages changed.
     */
    fun applyToStore(
        store: WorkspaceStore,
        tabId: String? = null,
        consume: Boolean = true,
    ): Boolean {
        if (entries.isEmpty()) return false
        val matched = collectMatching(tabId, consume)
        if (matched.isEmpty()) return false
        if (matched.size == 1) {
            val (key, entry) = matched[0]
            val changed =
                store.updateTabMessages(key.tabId) { existing ->
                    applySingleDeltaToMessages(existing, key.messageId, entry) ?: existing
                }
            if (changed && consume && entry.maxSeq > 0L) {
                onTabFlushed?.invoke(key.tabId, entry.maxSeq)
            }
            return changed
        }
        val byTab = matched.groupBy({ it.first.tabId }, { it.first.messageId to it.second })
        var anyChanged = false
        for ((targetTabId, msgDeltas) in byTab) {
            val changed =
                store.updateTabMessages(targetTabId) { existing ->
                    applyTabDeltas(existing, msgDeltas) ?: existing
                }
            if (changed) {
                anyChanged = true
                if (consume) notifyTabFlushed(targetTabId, msgDeltas)
            }
        }
        return anyChanged
    }

    fun prepareStateForEvent(current: WorkspaceState, event: WsServerEvent): WorkspaceState =
        when (event) {
            is WsServerEvent.Snapshot -> {
                clear()
                current
            }

            is WsServerEvent.TabDeleted -> {
                clear(tabId = event.tabId)
                current
            }

            is WsServerEvent.MessagesTruncated -> {
                clear(tabId = event.tabId)
                current
            }

            is WsServerEvent.ToolUpdate -> applyTo(current, tabId = event.tabId, consume = true)

            is WsServerEvent.MessageUpdated -> applyTo(current, tabId = event.tabId, consume = true)

            is WsServerEvent.MessageCreated -> applyTo(current, tabId = event.tabId, consume = true)

            is WsServerEvent.TabUpdated ->
                if (event.tab.status != TabStatus.WORKING) {
                    applyTo(current, tabId = event.tab.id, consume = true)
                } else {
                    current
                }

            is WsServerEvent.TabStatus ->
                if (event.status != TabStatus.WORKING) {
                    applyTo(current, tabId = event.tabId, consume = true)
                } else {
                    current
                }

            is WsServerEvent.TabCreated,
            is WsServerEvent.TabSync,
            is WsServerEvent.MessageDelta,
            is WsServerEvent.ArtifactCreated,
            is WsServerEvent.ArtifactUpdated,
            is WsServerEvent.ModelThroughput,
            is WsServerEvent.DaemonUpdateStatus,
            is WsServerEvent.DesktopStatus,
            is WsServerEvent.HostHealth,
            is WsServerEvent.ReminderCreated,
            is WsServerEvent.ReminderUpdated,
            is WsServerEvent.ReminderDeleted,
            is WsServerEvent.AppStateRequest,
            is WsServerEvent.PhoneNotesRequest,
            is WsServerEvent.Unknown -> current
        }

    fun applyTo(
        state: WorkspaceState,
        tabId: String? = null,
        consume: Boolean = true,
    ): WorkspaceState {
        if (entries.isEmpty()) return state
        val matched = collectMatching(tabId, consume)
        if (matched.isEmpty()) return state
        return applyEntriesToState(state, matched, notifyFlushed = consume)
    }

    private fun collectMatching(tabId: String?, consume: Boolean): List<Pair<Key, Entry>> {
        val matched = mutableListOf<Pair<Key, Entry>>()
        val iter = entries.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (tabId == null || entry.key.tabId == tabId) {
                matched.add(entry.key to entry.value)
                if (consume) iter.remove()
            }
        }
        return matched
    }

    private fun notifyTabFlushed(tabId: String, msgDeltas: List<Pair<String, Entry>>) {
        val cb = onTabFlushed ?: return
        val tabMaxSeq = msgDeltas.maxOfOrNull { it.second.maxSeq } ?: 0L
        if (tabMaxSeq > 0L) cb(tabId, tabMaxSeq)
    }

    private fun applyEntriesToState(
        state: WorkspaceState,
        matched: List<Pair<Key, Entry>>,
        notifyFlushed: Boolean,
    ): WorkspaceState {
        if (matched.size == 1) {
            return applySingleMatchedEntry(state, matched[0], notifyFlushed)
        }
        val byTab = matched.groupBy({ it.first.tabId }, { it.first.messageId to it.second })
        var updatedMap: MutableMap<String, List<ChatMessage>>? = null
        for ((targetTabId, msgDeltas) in byTab) {
            val existing = state.messagesByTab[targetTabId] ?: continue
            val updated = applyTabDeltas(existing, msgDeltas) ?: continue
            if (notifyFlushed) notifyTabFlushed(targetTabId, msgDeltas)
            val map = updatedMap ?: state.messagesByTab.toMutableMap().also { updatedMap = it }
            map[targetTabId] = updated
        }
        return updatedMap?.let { state.copy(messagesByTab = it) } ?: state
    }

    private fun applySingleMatchedEntry(
        state: WorkspaceState,
        matchedEntry: Pair<Key, Entry>,
        notifyFlushed: Boolean,
    ): WorkspaceState {
        val (key, entry) = matchedEntry
        val existing = state.messagesByTab[key.tabId] ?: return state
        val updated = applySingleDeltaToMessages(existing, key.messageId, entry) ?: return state
        if (notifyFlushed && entry.maxSeq > 0L) {
            onTabFlushed?.invoke(key.tabId, entry.maxSeq)
        }
        return state.copy(messagesByTab = state.messagesByTab + (key.tabId to updated))
    }

    private fun applyTabDeltas(
        existing: List<ChatMessage>,
        msgDeltas: List<Pair<String, Entry>>,
    ): List<ChatMessage>? =
        if (msgDeltas.size == 1) {
            applySingleDeltaToMessages(existing, msgDeltas[0].first, msgDeltas[0].second)
        } else {
            applyDeltasToMessages(existing, msgDeltas.toMap())
        }

    private fun applySingleDeltaToMessages(
        existing: List<ChatMessage>,
        messageId: String,
        entry: Entry,
    ): List<ChatMessage>? {
        for (idx in existing.lastIndex downTo 0) {
            val msg = existing[idx]
            if (msg.id == messageId) {
                val applied = entry.applyTo(msg) ?: return null
                return ArrayList(existing).apply { set(idx, applied) }
            }
        }
        return null
    }

    private fun applyDeltasToMessages(
        existing: List<ChatMessage>,
        deltaByMsg: Map<String, Entry>,
    ): List<ChatMessage>? {
        if (deltaByMsg.size == 1) {
            val (messageId, entry) = deltaByMsg.entries.first()
            return applySingleDeltaToMessages(existing, messageId, entry)
        }
        var updated: ArrayList<ChatMessage>? = null
        for (idx in existing.indices) {
            val msg = existing[idx]
            val applied = deltaByMsg[msg.id]?.applyTo(msg)
            if (applied != null) {
                val copy = updated ?: ArrayList(existing).also { updated = it }
                copy[idx] = applied
            }
        }
        return updated
    }
}
