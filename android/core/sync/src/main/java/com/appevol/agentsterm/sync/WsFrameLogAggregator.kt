package com.appevol.agentsterm.sync

import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.ToolCallStatus
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.debug.DebugRecorder

/**
 * Keeps WebSocket telemetry from flooding the [DebugRecorder] ring buffer (#33, #188).
 *
 * Routine high-frequency frames are only counted and written as one `ws_frame_batch` summary per
 * window, without payload:
 * - `message_delta` streaming text,
 * - `tab_updated` that does not change the tab's status (progress text, `updatedAt`, unread),
 * - `tool_update` for a tool that is running or finished normally,
 * - `model_throughput` and `app_state_request` (the debug CLI command is logged separately as
 *   `app_state_command`).
 *
 * Every other frame (tab created/deleted, messages created/updated, tab status changes, failed
 * tools, unknown types) is still recorded as its own `ws_event` with a short payload.
 */
class WsFrameLogAggregator(
    private val debugRecorder: DebugRecorder?,
    private val flushIntervalMs: Long = DEFAULT_FLUSH_INTERVAL_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private var frames = 0
    private var deltas = 0
    private var textChars = 0
    private var thinkingChars = 0
    private var tabUpdates = 0
    private var toolUpdates = 0
    private var throughput = 0
    private var appStateRequests = 0
    private val tabIds = LinkedHashSet<String>()
    private var windowStartMs = 0L
    private val lastTabStatus = HashMap<String, TabStatus>()

    fun onFrame(event: WsServerEvent, rawText: String) {
        if (debugRecorder == null) return
        if (isRoutine(event)) {
            countRoutine(event)
        } else {
            debugRecorder.record(
                category = "ws",
                event = "ws_event",
                detail = describe(event),
                payload = rawText,
                payloadLimit = EVENT_PAYLOAD_CHARS,
            )
        }
    }

    fun flush() {
        if (debugRecorder == null) return
        val summary: String
        val ts: Long
        synchronized(lock) {
            if (frames == 0) return
            ts = clockMs()
            summary = drainSummaryLocked(ts)
        }
        debugRecorder.record(category = "ws", event = BATCH_EVENT, detail = summary, ts = ts)
    }

    private fun isRoutine(event: WsServerEvent): Boolean =
        when (event) {
            is WsServerEvent.MessageDelta,
            is WsServerEvent.ModelThroughput,
            is WsServerEvent.HostHealth,
            is WsServerEvent.AppStateRequest,
            is WsServerEvent.PhoneNotesRequest -> true

            is WsServerEvent.ToolUpdate -> event.toolCall.status in ROUTINE_TOOL_STATUSES

            is WsServerEvent.TabUpdated ->
                synchronized(lock) {
                    lastTabStatus.put(event.tab.id, event.tab.status) == event.tab.status
                }

            is WsServerEvent.TabStatus ->
                if (event.tabId.isBlank()) {
                    false
                } else {
                    synchronized(lock) {
                        lastTabStatus.put(event.tabId, event.status) == event.status
                    }
                }

            is WsServerEvent.Snapshot,
            is WsServerEvent.TabCreated,
            is WsServerEvent.TabDeleted,
            is WsServerEvent.TabSync,
            is WsServerEvent.MessageCreated,
            is WsServerEvent.MessageUpdated,
            is WsServerEvent.MessagesTruncated,
            is WsServerEvent.ArtifactCreated,
            is WsServerEvent.ArtifactUpdated,
            is WsServerEvent.DaemonUpdateStatus,
            is WsServerEvent.DesktopStatus,
            is WsServerEvent.ReminderCreated,
            is WsServerEvent.ReminderUpdated,
            is WsServerEvent.ReminderDeleted,
            is WsServerEvent.Unknown -> false
        }

    private fun countRoutine(event: WsServerEvent) {
        val summary: String?
        val ts: Long
        synchronized(lock) {
            val now = clockMs()
            if (frames == 0) windowStartMs = now
            frames++
            val tabId =
                when (event) {
                    is WsServerEvent.MessageDelta -> {
                        deltas++
                        textChars += event.textDelta?.length ?: 0
                        thinkingChars += event.thinkingDelta?.length ?: 0
                        event.tabId
                    }

                    is WsServerEvent.TabUpdated -> {
                        tabUpdates++
                        event.tab.id
                    }

                    is WsServerEvent.TabStatus -> {
                        tabUpdates++
                        event.tabId
                    }

                    is WsServerEvent.ToolUpdate -> {
                        toolUpdates++
                        event.tabId
                    }

                    is WsServerEvent.ModelThroughput -> {
                        throughput++
                        null
                    }

                    is WsServerEvent.AppStateRequest -> {
                        appStateRequests++
                        null
                    }

                    else -> null
                }
            tabId?.takeIf { it.isNotBlank() }?.let { tabIds.add(it) }
            if (now - windowStartMs >= flushIntervalMs) {
                summary = drainSummaryLocked(now)
                ts = now
            } else {
                summary = null
                ts = 0L
            }
        }
        if (summary != null) {
            debugRecorder?.record(category = "ws", event = BATCH_EVENT, detail = summary, ts = ts)
        }
    }

    private fun drainSummaryLocked(nowMs: Long): String {
        val elapsedMs = (nowMs - windowStartMs).coerceAtLeast(0L)
        val detail = buildString {
            append("frames=").append(frames)
            if (deltas > 0)
                append(" deltas=").append(deltas).append(" textChars=").append(textChars)
            if (thinkingChars > 0) append(" thinkingChars=").append(thinkingChars)
            if (tabUpdates > 0) append(" tabUpdates=").append(tabUpdates)
            if (toolUpdates > 0) append(" toolUpdates=").append(toolUpdates)
            if (throughput > 0) append(" throughput=").append(throughput)
            if (appStateRequests > 0) append(" appStateRequests=").append(appStateRequests)
            append(" tabs=").append(tabIds.size)
            append(" windowMs=").append(elapsedMs)
        }
        frames = 0
        deltas = 0
        textChars = 0
        thinkingChars = 0
        tabUpdates = 0
        toolUpdates = 0
        throughput = 0
        appStateRequests = 0
        tabIds.clear()
        windowStartMs = nowMs
        return detail
    }

    private fun describe(event: WsServerEvent): String =
        when (event) {
            is WsServerEvent.Snapshot -> "type=snapshot"
            is WsServerEvent.TabCreated -> formatDetail("tab_created", tabStatus = event.tab.status)
            is WsServerEvent.TabUpdated -> formatDetail("tab_updated", tabStatus = event.tab.status)
            is WsServerEvent.TabStatus ->
                formatDetail("tab_status", tabId = event.tabId, tabStatus = event.status)
            is WsServerEvent.TabDeleted -> formatDetail("tab_deleted", tabId = event.tabId)
            is WsServerEvent.TabSync ->
                formatDetail("tab_sync", tabId = event.tabId, tabStatus = event.tab.status)
            is WsServerEvent.MessageCreated ->
                formatDetail(
                    "message_created",
                    tabId = event.tabId,
                    messageId = event.message.id,
                    messageStatus = event.message.status,
                )
            is WsServerEvent.MessageDelta ->
                formatDetail("message_delta", tabId = event.tabId, messageId = event.messageId)
            is WsServerEvent.ToolUpdate ->
                formatDetail(
                    "tool_update",
                    tabId = event.tabId,
                    messageId = event.messageId,
                    tool = event.toolCall,
                )
            is WsServerEvent.MessageUpdated ->
                formatDetail(
                    "message_updated",
                    tabId = event.tabId,
                    messageId = event.message.id,
                    messageStatus = event.message.status,
                )
            is WsServerEvent.MessagesTruncated ->
                formatDetail(
                    "messages_truncated",
                    tabId = event.tabId,
                    messageId = event.fromMessageId,
                )
            is WsServerEvent.ArtifactCreated ->
                formatDetail("artifact_created", tabId = event.tabId)
            is WsServerEvent.ArtifactUpdated ->
                formatDetail("artifact_updated", tabId = event.tabId)
            is WsServerEvent.ModelThroughput -> "type=model_throughput"
            is WsServerEvent.DaemonUpdateStatus -> "type=daemon_update_status"
            is WsServerEvent.DesktopStatus ->
                "type=desktop_status state=${event.desktop.state.wireValue}"
            is WsServerEvent.HostHealth -> "type=host_health"
            is WsServerEvent.ReminderCreated -> "type=reminder_created id=${event.reminder.id}"
            is WsServerEvent.ReminderUpdated -> "type=reminder_updated id=${event.reminder.id}"
            is WsServerEvent.ReminderDeleted -> "type=reminder_deleted id=${event.reminderId}"
            is WsServerEvent.AppStateRequest -> "type=app_state_request"
            is WsServerEvent.PhoneNotesRequest -> "type=phone_notes_request"
            is WsServerEvent.Unknown -> "type=${event.type}"
        }

    private fun formatDetail(
        type: String,
        tabId: String? = null,
        messageId: String? = null,
        tabStatus: TabStatus? = null,
        messageStatus: MessageStatus? = null,
        tool: ToolCallItem? = null,
    ): String = buildString {
        append("type=").append(type)
        tabId?.takeIf { it.isNotBlank() }?.let { append(" tab=").append(it) }
        messageId?.takeIf { it.isNotBlank() }?.let { append(" msg=").append(it) }
        tabStatus?.let { append(" tabStatus=").append(it.wireValue) }
        messageStatus?.let { append(" msgStatus=").append(it.wireValue) }
        tool?.let { append(" tool=").append(it.name).append(':').append(it.status.wireValue) }
    }

    companion object {
        const val BATCH_EVENT = "ws_frame_batch"
        private const val DEFAULT_FLUSH_INTERVAL_MS = 10_000L
        private const val EVENT_PAYLOAD_CHARS = 512
        private val ROUTINE_TOOL_STATUSES = setOf(ToolCallStatus.RUNNING, ToolCallStatus.DONE)
    }
}
