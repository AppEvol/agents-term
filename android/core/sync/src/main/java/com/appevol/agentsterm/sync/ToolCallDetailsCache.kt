package com.appevol.agentsterm.sync

import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ToolCallStatus
import com.appevol.agentsterm.data.WorkspaceState
import com.appevol.agentsterm.data.debug.DebugRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

private const val MAX_CACHED_TOOL_DETAILS = 120

data class ToolCallDetailKey(
    val tabId: String,
    val messageId: String,
    val toolCallId: String,
)

sealed interface ToolCallDetailState {
    data object Loading : ToolCallDetailState

    data class Loaded(
        val inputJson: String?,
        val output: String?,
        val status: ToolCallStatus,
    ) : ToolCallDetailState

    data class Error(val message: String) : ToolCallDetailState
}

/**
 * On-demand cache for full tool call `inputJson`/`output` payloads. Kept outside [WorkspaceState]
 * and [ChatMessage] so expanding a tool call never invalidates Markdown caches or triggers chat
 * auto-scroll, and subsequent stripped WebSocket updates never wipe loaded details.
 */
internal class ToolCallDetailsCache(
    private val scope: CoroutineScope,
    private val api: AgentsTermApiClient,
    private val configProvider: () -> ConnectionConfig,
    private val debugRecorder: DebugRecorder?,
) {
    private val lock = Any()
    private val entries = LinkedHashMap<ToolCallDetailKey, ToolCallDetailState>(32, 0.75f, true)
    private val inFlightJobs = mutableMapOf<ToolCallDetailKey, Job>()
    private val _details = MutableStateFlow<Map<ToolCallDetailKey, ToolCallDetailState>>(emptyMap())

    val details: StateFlow<Map<ToolCallDetailKey, ToolCallDetailState>> = _details.asStateFlow()

    fun load(
        tabId: String,
        messageId: String,
        toolCallId: String,
        expectedStatus: ToolCallStatus? = null,
        force: Boolean = false,
    ) {
        val cfg = configProvider()
        if (!cfg.isValid) return
        val key = ToolCallDetailKey(tabId = tabId, messageId = messageId, toolCallId = toolCallId)
        synchronized(lock) {
            val current = entries[key]
            if (!force) {
                if (current is ToolCallDetailState.Loading && inFlightJobs[key]?.isActive == true) {
                    return
                }
                if (
                    current is ToolCallDetailState.Loaded &&
                        (expectedStatus == null || current.status == expectedStatus)
                ) {
                    return
                }
            }
            inFlightJobs.remove(key)?.cancel()
            entries[key] = ToolCallDetailState.Loading
            publishLocked()
            var jobRef: Job? = null
            val job =
                scope.launch(start = CoroutineStart.LAZY) {
                    val result = runCatching {
                        api.getToolCallDetails(cfg, tabId, messageId, toolCallId)
                    }
                        .onFailure { err -> if (err is CancellationException) throw err }
                    synchronized(lock) {
                        if (inFlightJobs[key] !== jobRef) return@synchronized
                        inFlightJobs.remove(key)
                        result
                            .onSuccess { tc ->
                                entries[key] =
                                    ToolCallDetailState.Loaded(
                                        inputJson = tc.inputJson,
                                        output = tc.output,
                                        status = tc.status,
                                    )
                                evictOverflowLocked()
                            }
                            .onFailure { err ->
                                val msg = err.message ?: "Failed to load tool details"
                                debugRecorder?.record(
                                    "error",
                                    "load_tool_details_failed",
                                    "Failed to load tool $toolCallId for tab $tabId: $msg",
                                )
                                entries[key] = ToolCallDetailState.Error(msg)
                                evictOverflowLocked()
                            }
                        publishLocked()
                    }
                }
            jobRef = job
            inFlightJobs[key] = job
            job.start()
        }
    }

    fun clearTab(tabId: String) {
        synchronized(lock) {
            var changed = false
            val jobIter = inFlightJobs.entries.iterator()
            while (jobIter.hasNext()) {
                val (key, job) = jobIter.next()
                if (key.tabId == tabId) {
                    jobIter.remove()
                    job.cancel()
                }
            }
            val entryIter = entries.entries.iterator()
            while (entryIter.hasNext()) {
                if (entryIter.next().key.tabId == tabId) {
                    entryIter.remove()
                    changed = true
                }
            }
            if (changed) publishLocked()
        }
    }

    /**
     * Retains loaded details for tabs still present in a fresh `Snapshot`, while cancelling and
     * dropping failed or in-flight requests from the previous connection so expanded (or later
     * scrolled-into-view) tool rows re-fetch cleanly on the live connection.
     */
    fun retainTabs(activeTabIds: Set<String>) {
        synchronized(lock) {
            var changed = false
            val jobIter = inFlightJobs.entries.iterator()
            while (jobIter.hasNext()) {
                val (_, job) = jobIter.next()
                jobIter.remove()
                job.cancel()
            }
            val entryIter = entries.entries.iterator()
            while (entryIter.hasNext()) {
                val (key, value) = entryIter.next()
                val shouldDrop =
                    key.tabId !in activeTabIds ||
                        value is ToolCallDetailState.Error ||
                        value is ToolCallDetailState.Loading
                if (shouldDrop) {
                    entryIter.remove()
                    changed = true
                }
            }
            if (changed) publishLocked()
        }
    }

    fun clearAll() {
        synchronized(lock) {
            inFlightJobs.values.forEach { it.cancel() }
            inFlightJobs.clear()
            if (entries.isNotEmpty()) {
                entries.clear()
                publishLocked()
            }
        }
    }

    private fun evictOverflowLocked() {
        val iter = entries.entries.iterator()
        while (entries.size > MAX_CACHED_TOOL_DETAILS && iter.hasNext()) {
            val entry = iter.next()
            if (entry.value !is ToolCallDetailState.Loading) {
                iter.remove()
            }
        }
    }

    private fun publishLocked() {
        _details.value = LinkedHashMap(entries)
    }
}
