package com.appevol.agentsterm.debug

import com.appevol.agentsterm.connect.cleanHost
import com.appevol.agentsterm.data.AvailableAgentCapability
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.DebugDumpUploadRequest
import com.appevol.agentsterm.data.MessageAttachment
import com.appevol.agentsterm.data.PtySessionTelemetry
import com.appevol.agentsterm.data.SanitizedWorkspaceSnapshot
import com.appevol.agentsterm.data.ServerCapabilitiesSnapshot
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.WorkspaceState
import com.appevol.agentsterm.data.debug.formatIsoUtc
import com.appevol.agentsterm.data.debug.isSecretJsonKeyName
import com.appevol.agentsterm.data.debug.sanitizeDebugText
import com.appevol.agentsterm.data.encodeAgentsTermJson
import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter
import okio.Buffer

data class DebugSharingSettings(
    val enabled: Boolean = false,
    val includeScreenshot: Boolean = true,
    val includeLogcat: Boolean = true,
    val autoUploadOnError: Boolean = false,
    /**
     * Lets agents on the connected VM query live app state (logs, state, screenshots) via the
     * daemon.
     */
    val remoteInspectionEnabled: Boolean = false,
    /**
     * Also lets those agents tap, swipe and type in the app (agents_term_app_cli
     * tap/swipe/type/key).
     */
    val remoteControlEnabled: Boolean = false,
    /** Also lets those agents record a video of the screen (agents_term_app_cli record). */
    val remoteRecordingEnabled: Boolean = false,
) {
    val remoteInspectionActive: Boolean
        get() = enabled && remoteInspectionEnabled

    val remoteControlActive: Boolean
        get() = remoteInspectionActive && remoteControlEnabled

    val remoteRecordingActive: Boolean
        get() = remoteInspectionActive && remoteRecordingEnabled

    /**
     * Settings to use when connecting to a different VM: the grants that let a VM read or drive the
     * app (remote inspection, control, recording) and automatic dump uploads were given to the
     * previous VM, so they are turned off until the user enables them again for the new one.
     */
    fun revokedForNewVm(): DebugSharingSettings =
        copy(
            autoUploadOnError = false,
            remoteInspectionEnabled = false,
            remoteControlEnabled = false,
            remoteRecordingEnabled = false,
        )
}

/** True when [next] points at a different VM host than [previous] (case-insensitive). */
fun isDifferentVmHost(previous: String, next: String): Boolean =
    !cleanHost(previous).equals(cleanHost(next), ignoreCase = true)

data class DebugDumpUploadState(
    val isUploading: Boolean = false,
    val lastDumpId: String? = null,
    val lastRemoteDir: String? = null,
    val lastLatestSymlink: String? = null,
    val lastUploadedAt: Long? = null,
    val lastError: String? = null,
)

private fun sanitizeAttachment(attachment: MessageAttachment): MessageAttachment =
    attachment.copy(
        name = sanitizeDebugText(attachment.name),
        path = attachment.path?.let(::sanitizeDebugText),
    )

private fun sanitizeTabRecord(tab: TabRecord): TabRecord =
    tab.copy(
        title = sanitizeDebugText(tab.title),
        cwd = sanitizeDebugText(tab.cwd),
        systemPrompt = tab.systemPrompt?.let(::sanitizeDebugText),
        statusDetail = tab.statusDetail?.let(::sanitizeDebugText),
        sessionRef = tab.sessionRef?.let { it.copy(value = sanitizeDebugText(it.value)) },
        lastMessagePreview = tab.lastMessagePreview?.let(::sanitizeDebugText),
        taskSummary = tab.taskSummary?.let(::sanitizeDebugText),
        queuedMessages =
            tab.queuedMessages.map { qm ->
                qm.copy(
                    text = sanitizeDebugText(qm.text),
                    attachments = qm.attachments.map(::sanitizeAttachment),
                )
            },
    )

private fun sanitizeChatMessage(msg: ChatMessage): ChatMessage =
    msg.copy(
        text = sanitizeDebugText(msg.text),
        thinking = msg.thinking?.let(::sanitizeDebugText),
        toolCalls =
            msg.toolCalls.map { tc ->
                tc.copy(
                    name = sanitizeDebugText(tc.name),
                    inputSummary = sanitizeDebugText(tc.inputSummary),
                    inputJson = tc.inputJson?.let(::sanitizeDebugText),
                    output = tc.output?.let(::sanitizeDebugText),
                )
            },
        segments = msg.segments.map { seg -> seg.copy(text = seg.text?.let(::sanitizeDebugText)) },
        deniedActions =
            msg.deniedActions.map { action ->
                action.copy(
                    action = sanitizeDebugText(action.action),
                    displayName = sanitizeDebugText(action.displayName),
                    detail = action.detail?.let(::sanitizeDebugText),
                )
            },
        error = msg.error?.let(::sanitizeDebugText),
        attachments = msg.attachments.map(::sanitizeAttachment),
        artifacts =
            msg.artifacts.map { art ->
                art.copy(
                    title = sanitizeDebugText(art.title),
                    gistUrl = art.gistUrl?.let(::sanitizeDebugText),
                )
            },
        signInCommand = msg.signInCommand?.let(::sanitizeDebugText),
    )

/**
 * Walks every string leaf in an encoded JSON document and passes it through [sanitizeDebugText]
 * (also redacting any non-empty string value under a secret-named key) as a final safety net that
 * can never corrupt JSON structure.
 */
internal fun sanitizeJsonStringLeaves(json: String): String {
    val reader = JsonReader.of(Buffer().writeUtf8(json))
    val out = Buffer()
    val writer = JsonWriter.of(out)
    writer.serializeNulls = false
    copySanitizedJsonValue(reader, writer, parentKey = null)
    writer.flush()
    return out.readUtf8()
}

private fun copySanitizedJsonValue(
    reader: JsonReader,
    writer: JsonWriter,
    parentKey: String?,
) {
    when (reader.peek()) {
        JsonReader.Token.BEGIN_OBJECT -> {
            reader.beginObject()
            writer.beginObject()
            while (reader.hasNext()) {
                val rawName = reader.nextName()
                writer.name(sanitizeDebugText(rawName))
                copySanitizedJsonValue(reader, writer, parentKey = rawName)
            }
            reader.endObject()
            writer.endObject()
        }

        JsonReader.Token.BEGIN_ARRAY -> {
            reader.beginArray()
            writer.beginArray()
            while (reader.hasNext()) {
                copySanitizedJsonValue(reader, writer, parentKey = null)
            }
            reader.endArray()
            writer.endArray()
        }

        JsonReader.Token.STRING -> {
            val rawValue = reader.nextString()
            val cleanValue =
                if (parentKey != null && isSecretJsonKeyName(parentKey) && rawValue.isNotEmpty()) {
                    "[REDACTED]"
                } else {
                    sanitizeDebugText(rawValue)
                }
            writer.value(cleanValue)
        }

        JsonReader.Token.NUMBER -> {
            val rawNum = reader.nextString()
            val asLong = rawNum.toLongOrNull()
            if (asLong != null) writer.value(asLong) else writer.value(rawNum.toDouble())
        }

        JsonReader.Token.BOOLEAN -> writer.value(reader.nextBoolean())

        JsonReader.Token.NULL -> {
            reader.nextNull<Unit>()
            writer.nullValue()
        }

        else -> error("Unexpected JSON token: ${reader.peek()}")
    }
}

fun buildServerCapabilitiesSnapshot(serverInfo: ServerInfo?): ServerCapabilitiesSnapshot? {
    val info = serverInfo ?: return null
    return ServerCapabilitiesSnapshot(
        supportsPtyShell = info.pty.version > 0,
        pty = info.pty,
        attachments = info.attachments,
        artifacts = info.artifacts,
        skills = info.skills,
        agents =
            info.agents.map { agent ->
                AvailableAgentCapability(
                    type = agent.type.wireValue,
                    name = sanitizeDebugText(agent.name),
                    available = agent.available,
                )
            },
    )
}

fun buildSanitizedWorkspaceJson(
    state: WorkspaceState,
    ptySessions: Map<String, PtySessionTelemetry> = emptyMap(),
): String {
    val activeMsgs = state.activeMessages.takeLast(50).map(::sanitizeChatMessage)
    val sanitizedTabs = state.tabs.map(::sanitizeTabRecord)
    val snapshot =
        SanitizedWorkspaceSnapshot(
            host = state.config.host,
            port = state.config.port,
            hasToken = state.config.token.isNotBlank(),
            connectionState = state.connectionState.name,
            connectionError = state.connectionError?.let { sanitizeDebugText(it) },
            bannerMessage = state.bannerMessage?.let { sanitizeDebugText(it) },
            serverHostname = state.serverInfo?.hostname,
            serverVersion = state.serverInfo?.version,
            serverProtocolVersion = state.serverInfo?.protocolVersion,
            selectedTabId = state.selectedTabId,
            loadingTabIds = state.loadingTabIds.sorted(),
            syncedTabIds = state.syncedTabIds.sorted(),
            historyErrorsByTab = state.historyErrorByTab.mapValues { sanitizeDebugText(it.value) },
            hasMoreBeforeByTab = state.hasMoreBeforeByTab,
            tabs = sanitizedTabs,
            activeTabMessages = activeMsgs,
            messageCountsByTab = state.messagesByTab.mapValues { it.value.size },
            serverCapabilities = buildServerCapabilitiesSnapshot(state.serverInfo),
            ptySessions = ptySessions.takeIf { it.isNotEmpty() },
        )
    return sanitizeJsonStringLeaves(encodeAgentsTermJson(snapshot))
}

fun buildDebugSummaryMarkdown(request: DebugDumpUploadRequest): String {
    val eventCount = request.eventsNdjson.orEmpty().lineSequence().count { it.isNotBlank() }
    return buildString {
        appendLine("# AgentsTerm Android Debug Dump (${request.dumpId})")
        appendLine()
        appendLine("- **Captured (UTC):** ${formatIsoUtc(request.createdAt ?: 0L)}")
        appendLine("- **App Version:** ${request.appVersion}")
        appendLine("- **Device:** ${request.deviceInfo}")
        appendLine("- **Connection:** ${request.connectionSummary.orEmpty().ifBlank { "n/a" }}")
        appendLine("- **Buffered Events:** $eventCount")
        appendLine(
            "- **Crash Trace Included:** ${if (!request.lastCrash.isNullOrBlank()) "yes (`crash.txt`)" else "no"}",
        )
        appendLine(
            "- **Screenshot Included:** ${if (!request.screenshotPngBase64.isNullOrBlank()) "yes (`screenshot.png`)" else "no"}",
        )
        appendLine(
            "- **Logcat Included:** ${if (!request.logcat.isNullOrBlank()) "yes (`logcat.txt`)" else "no"}",
        )
        val note = request.note
        if (!note.isNullOrBlank()) {
            appendLine()
            appendLine("## User Note")
            appendLine()
            appendLine(note.trim())
        }
    }
}
