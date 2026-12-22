package com.appevol.agentsterm.data.debug

import com.appevol.agentsterm.data.DebugEvent
import com.appevol.agentsterm.data.encodeAgentsTermJson
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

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

fun isSecretJsonKeyName(key: String): Boolean = secretJsonKeyNameRegex.matches(key)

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
        requestId: String? = null,
    ) {
        // Truncate before sanitizing so large frames are never scanned in full (#121).
        val cleanDetail = sanitizeDebugText(detail.take(MAX_DETAIL_CHARS))
        val cleanRequestId = requestId?.trim()?.takeIf { it.isNotEmpty() }?.take(64)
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
                requestId = cleanRequestId,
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
