package com.appevol.agentsterm.debug

import com.appevol.agentsterm.connect.cleanHost
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.DebugDumpUploadRequest
import com.appevol.agentsterm.data.DebugEvent
import com.appevol.agentsterm.data.MessageAttachment
import com.appevol.agentsterm.data.SanitizedWorkspaceSnapshot
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.WorkspaceState
import com.appevol.agentsterm.data.encodeAgentsTermJson
import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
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

private const val SECRET_KEY_PATTERN =
    """\w*(?:token|password|passphrase|private_?key|api_?key|secret)"""

private val secretJsonKeyNameRegex = Regex("""(?i)^$SECRET_KEY_PATTERN$""")
private val bearerTokenRegex = Regex("""(?i)\bBearer[ \t]+(?!\[REDACTED\])[^\s"'`<>)\]},\\]+""")
private val querySecretRegex =
    Regex(
        """(?i)((?:[?&]|\b(?:[a-z0-9_-]*_)?)(?:token|api_?key|secret|password|passphrase)=)(?!\[REDACTED\])[^&\s"'`<>)\]},\\]+""",
    )
private val labelSecretRegex =
    Regex(
        """(?i)(\b(?:[a-z0-9_-]*_)?(?:token|password|passphrase|api_?key|secret)[ \t]*:[ \t]*)(?!\[REDACTED\])[^\s"',;})>\]\\]+""",
    )
private val jsonSecretRegex = Regex("""(?i)("$SECRET_KEY_PATTERN"\s*:\s*")((?:\\.|[^"\\])*)(")""")
private val escapedJsonSecretRegex =
    Regex("""(?i)((\\+)"$SECRET_KEY_PATTERN\2"\s*:\s*\2")(?:\\\\\\"|\\\\.|(?!\2"|").)*(\2")""")
private val privateKeyBlockRegex =
    Regex(
        """(?i)-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----""",
    )
private val urlCredentialsRegex =
    Regex("""([a-zA-Z][a-zA-Z0-9+.-]*://)([^\s/@"'`<>\\]+):([^\s/@"'`<>\\]+)@""")
private val apiKeyPrefixRegex =
    Regex(
        """(?<![A-Za-z0-9_-])(?:sk-(?:ant-|proj-|svcacct-|admin-)?[A-Za-z0-9_-]{20,}|(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|AIza[0-9A-Za-z_-]{30,}|(?:AKIA|ASIA)[0-9A-Z]{16}(?![A-Za-z0-9])|xox[baprs]-[0-9A-Za-z-]{10,}|glpat-[A-Za-z0-9_-]{20,})""",
    )

// Text is truncated before it is sanitized, so a secret can be cut off before its closing
// delimiter. These patterns redact such an unterminated secret through the end of the text.
private val unterminatedPrivateKeyRegex =
    Regex("""(?i)-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*$""")
private val unterminatedJsonSecretRegex =
    Regex("""(?i)("$SECRET_KEY_PATTERN"\s*:\s*")(?:\\.|[^"\\])*$""")
private val unterminatedEscapedJsonSecretRegex =
    Regex("""(?i)((\\+)"$SECRET_KEY_PATTERN\2"\s*:\s*\2")(?:\\\\\\"|\\\\.|(?!\2"|").)*(?="|$)""")

private val UTC_TIME_ZONE: TimeZone = TimeZone.getTimeZone("UTC")
private val isoUtcFormat: ThreadLocal<SimpleDateFormat> =
    object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
                timeZone = UTC_TIME_ZONE
            }
    }

private val CASE_INSENSITIVE_SECRET_MARKERS =
    arrayOf(
        "token",
        "bearer",
        "private key",
        "password",
        "passphrase",
        "secret",
        "api_key",
        "apikey",
        "private_key",
        "privatekey",
    )

private val CASE_SENSITIVE_SECRET_MARKERS =
    arrayOf(
        "sk-",
        "ghp_",
        "gho_",
        "ghu_",
        "ghs_",
        "ghr_",
        "github_pat_",
        "AIza",
        "AKIA",
        "ASIA",
        "xox",
        "glpat-",
    )

private fun mightContainDebugSecret(raw: String): Boolean {
    if (raw.isEmpty()) return false
    if (raw.contains("://") && raw.contains('@')) return true
    for (marker in CASE_INSENSITIVE_SECRET_MARKERS) {
        if (raw.contains(marker, ignoreCase = true)) return true
    }
    for (marker in CASE_SENSITIVE_SECRET_MARKERS) {
        if (raw.contains(marker)) return true
    }
    return false
}

/**
 * Strips bearer tokens, query/label/JSON secrets (including JSON-escaped tokens), URL credentials,
 * common API key prefixes, and PEM private keys before storing or uploading telemetry.
 */
fun sanitizeDebugText(raw: String): String {
    if (!mightContainDebugSecret(raw)) {
        return raw
    }
    var result = privateKeyBlockRegex.replace(raw, "[REDACTED_PRIVATE_KEY]")
    result = unterminatedPrivateKeyRegex.replace(result, "[REDACTED_PRIVATE_KEY]")
    result = bearerTokenRegex.replace(result, "Bearer [REDACTED]")
    result = urlCredentialsRegex.replace(result, "$1[REDACTED]@")
    result = querySecretRegex.replace(result, "$1[REDACTED]")
    result = labelSecretRegex.replace(result, "$1[REDACTED]")
    result = jsonSecretRegex.replace(result, "$1[REDACTED]$3")
    result = unterminatedJsonSecretRegex.replace(result, "$1[REDACTED]")
    result = escapedJsonSecretRegex.replace(result, "$1[REDACTED]$3")
    result = unterminatedEscapedJsonSecretRegex.replace(result, "$1[REDACTED]")
    result = apiKeyPrefixRegex.replace(result, "[REDACTED_API_KEY]")
    return result
}

fun formatIsoUtc(epochMs: Long): String {
    val fmt = requireNotNull(isoUtcFormat.get())
    return fmt.format(Date(epochMs))
}

fun generateDebugDumpId(): String = UUID.randomUUID().toString().substring(0, 8)

/**
 * Thread-safe bounded ring buffer capturing sanitized HTTP, WebSocket, SSH, and UI events for rapid
 * debugging of mobile issues directly on the connected VM.
 *
 * The [maxEvents] slots are split between two classes so that a flood of network traffic cannot
 * evict the rare events that explain a bug. Network traffic (`ws` and `http`) gets [trafficBudget]
 * slots and everything else (errors, lifecycle, UI, SSH, PTY, app state) gets the rest. A class may
 * borrow the other class's unused slots; once the buffer is full, the oldest event of whichever
 * class is over its budget is evicted.
 */
class DebugRecorder(
    private val maxEvents: Int = 600,
    private val maxPayloadChars: Int = 2048,
    trafficBudget: Int = maxEvents * 2 / 3,
) {
    private val trafficBudget = trafficBudget.coerceIn(0, maxEvents)
    private val lock = Any()
    private val traffic = ArrayDeque<Sequenced>()
    private val essential = ArrayDeque<Sequenced>()
    private var nextSeq = 0L
    private var _revision = 0L

    @Volatile private var onChanged: ((count: Int, revision: Long) -> Unit)? = null

    @Volatile private var pendingFlush: (() -> Unit)? = null

    fun setChangeListener(listener: ((count: Int, revision: Long) -> Unit)?) {
        onChanged = listener
    }

    /**
     * Registers a source of buffered summaries (the live WebSocket's frame aggregator) that is
     * flushed by [toNdjson], so an uploaded dump includes the summary for the current window.
     * [snapshot] does not flush, so that polling (`logs -f`, the Recent Events viewer) does not cut
     * the summary windows short.
     */
    fun setPendingFlush(flush: (() -> Unit)?) {
        pendingFlush = flush
    }

    val count: Int
        get() = synchronized(lock) { traffic.size + essential.size }

    /**
     * Monotonically incremented on every [record] and [clear], even when the ring buffer is full.
     */
    val revision: Long
        get() = synchronized(lock) { _revision }

    fun record(
        category: String,
        event: String,
        detail: String,
        payload: String? = null,
        ts: Long = System.currentTimeMillis(),
        payloadLimit: Int = maxPayloadChars,
    ) {
        // Truncate before sanitizing so large frames are never scanned in full (#121).
        val cleanDetail = sanitizeDebugText(detail.take(MAX_DETAIL_CHARS))
        val cleanPayload =
            payload
                ?.takeIf { it.isNotBlank() }
                ?.let { raw ->
                    if (raw.length > payloadLimit) {
                        sanitizeDebugText(raw.take(payloadLimit)) +
                            "…[truncated ${raw.length} chars]"
                    } else {
                        sanitizeDebugText(raw)
                    }
                }
        val entry =
            DebugEvent(
                ts = ts,
                isoTime = formatIsoUtc(ts),
                category = category,
                event = event,
                detail = cleanDetail,
                payload = cleanPayload,
            )
        val isTraffic = category in TRAFFIC_CATEGORIES
        val (newSize, newRevision) =
            synchronized(lock) {
                val own = if (isTraffic) traffic else essential
                val other = if (isTraffic) essential else traffic
                val ownBudget = if (isTraffic) trafficBudget else maxEvents - trafficBudget
                if (traffic.size + essential.size >= maxEvents) {
                    // When full, at least one class is at or over its budget: evict from the
                    // incoming class if it is, otherwise from the other class.
                    if (own.size >= ownBudget || other.isEmpty()) own.removeFirstOrNull()
                    else other.removeFirst()
                }
                if (maxEvents > 0) own.addLast(Sequenced(nextSeq++, entry))
                _revision++
                (traffic.size + essential.size) to _revision
            }
        onChanged?.invoke(newSize, newRevision)
    }

    fun snapshot(): List<DebugEvent> =
        synchronized(lock) {
            val merged = ArrayList<DebugEvent>(traffic.size + essential.size)
            var i = 0
            var j = 0
            while (i < traffic.size || j < essential.size) {
                val takeTraffic =
                    j >= essential.size || (i < traffic.size && traffic[i].seq < essential[j].seq)
                merged += if (takeTraffic) traffic[i++].event else essential[j++].event
            }
            merged
        }

    fun toNdjson(): String {
        pendingFlush?.invoke()
        val list = snapshot()
        if (list.isEmpty()) return ""
        return buildString {
            for (item in list) {
                appendLine(encodeAgentsTermJson(item))
            }
        }
    }

    fun clear() {
        val newRevision =
            synchronized(lock) {
                traffic.clear()
                essential.clear()
                ++_revision
            }
        onChanged?.invoke(0, newRevision)
    }

    private class Sequenced(val seq: Long, val event: DebugEvent)

    private companion object {
        const val MAX_DETAIL_CHARS = 1000
        val TRAFFIC_CATEGORIES = setOf("ws", "http")
    }
}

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
                if (
                    parentKey != null &&
                        secretJsonKeyNameRegex.matches(parentKey) &&
                        rawValue.isNotEmpty()
                ) {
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

fun buildSanitizedWorkspaceJson(state: WorkspaceState): String {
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
