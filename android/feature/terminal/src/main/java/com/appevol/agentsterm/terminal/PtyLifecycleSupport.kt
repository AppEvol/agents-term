package com.appevol.agentsterm.terminal

import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.sync.isAuthStatusCode
import kotlin.math.roundToLong

private const val MAX_PTY_BACKOFF_SHIFT = 10
private const val JITTER_MIN_FACTOR = 0.75
private const val JITTER_SPAN = 0.50
private const val MAX_WATCHDOG_MULTIPLIER = 3L
private const val HTTP_STATUS_BAD_REQUEST = 400
private const val HTTP_STATUS_NOT_FOUND = 404
private const val IPV4_OCTET_COUNT = 4
private const val IPV4_MAX_OCTET = 255
private const val IPV4_LOOPBACK_FIRST_OCTET = 127

internal const val PTY_CLOSE_CODE_NORMAL = 1000
internal const val PTY_CLOSE_REASON_TAB_HIDDEN = "Tab hidden"
internal const val PTY_CLOSE_REASON_BACKGROUNDED = "App backgrounded"
internal const val MAX_PTY_HANDSHAKE_TIMEOUT_MS = 30_000L

/**
 * Returns `true` for loopback hosts (`127.x.y.z`, `::1`, `[::1]`, `localhost`) that remain
 * reachable when Android reports no active internet-validated network.
 */
internal fun isLoopbackHost(rawHost: String): Boolean {
    val trimmed = rawHost.trim().lowercase()
    if (trimmed.isEmpty()) return false
    val unbracketed =
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            trimmed.substring(1, trimmed.length - 1)
        } else {
            trimmed
        }
    val normalized = unbracketed.removeSuffix(".")
    if (normalized == "localhost" || normalized == "::1" || normalized == "0:0:0:0:0:0:0:1") {
        return true
    }
    return isIpv4Loopback(normalized)
}

private fun isIpv4Loopback(host: String): Boolean {
    val parts = host.split('.')
    if (parts.size != IPV4_OCTET_COUNT) return false
    var firstOctet = -1
    for (i in parts.indices) {
        val part = parts[i]
        if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return false
        val value = part.toIntOrNull() ?: return false
        if (value !in 0..IPV4_MAX_OCTET) return false
        if (i == 0) firstOctet = value
    }
    return firstOctet == IPV4_LOOPBACK_FIRST_OCTET
}

/**
 * Computes exponential reconnect backoff with ±25% jitter, overflow-safe and clamped to `[0,
 * maxDelayMs]`. [randomUnit] returns a value in `[0.0, 1.0]` so tests stay deterministic.
 */
internal fun computePtyReconnectDelayMs(
    attempt: Int,
    baseDelayMs: Long,
    maxDelayMs: Long,
    randomUnit: () -> Double,
): Long {
    if (baseDelayMs <= 0L || maxDelayMs <= 0L) return 0L
    val clampedAttempt = attempt.coerceIn(0, MAX_PTY_BACKOFF_SHIFT)
    var expDelay = baseDelayMs.coerceAtMost(maxDelayMs)
    repeat(clampedAttempt) {
        if (expDelay >= maxDelayMs) return@repeat
        expDelay = if (expDelay > maxDelayMs / 2L) maxDelayMs else expDelay * 2L
    }
    val jitterUnit = randomUnit().coerceIn(0.0, 1.0)
    val jitterFactor = JITTER_MIN_FACTOR + jitterUnit * JITTER_SPAN
    return (expDelay * jitterFactor).roundToLong().coerceIn(0L, maxDelayMs)
}

/**
 * Computes progressive handshake watchdog timeout (`1x -> 2x -> 3x` capped at `max(base, 30s)`),
 * yielding `10s -> 20s -> 30s` for the default 10s base timeout.
 */
internal fun computePtyWatchdogTimeoutMs(baseTimeoutMs: Long, consecutiveTimeouts: Int): Long {
    if (baseTimeoutMs <= 0L) return 0L
    val multiplier =
        (consecutiveTimeouts.coerceAtLeast(0) + 1).toLong().coerceAtMost(MAX_WATCHDOG_MULTIPLIER)
    val capMs = maxOf(baseTimeoutMs, MAX_PTY_HANDSHAKE_TIMEOUT_MS)
    return if (baseTimeoutMs > capMs / multiplier) capMs else baseTimeoutMs * multiplier
}

internal data class PtyWorkspaceSnapshot(
    val config: ConnectionConfig,
    val connected: Boolean,
    val openPtyIds: Set<String>,
    val activeTabId: String?,
    val hasTabsOrSelection: Boolean,
)

internal enum class PtyVisibilityAction {
    NONE,
    CONNECT_NOW,
    FORCE_RECONNECT,
    ARM_HANDSHAKE_WATCHDOG,
}

internal data class PtyCloseDecision(
    val nextState: PtyConnectionState,
    val errorMessage: String?,
    val shouldRetry: Boolean,
)

internal fun resolvePtyCloseOutcome(
    currentState: PtyTabUiState,
    serverErrorReceived: Boolean,
    shouldStayConnected: Boolean,
    isActive: Boolean,
    isOnline: Boolean,
    reason: String?,
    httpStatusCode: Int?,
): PtyCloseDecision {
    val isAuth = isAuthStatusCode(httpStatusCode)
    val isNonRetryableHttp =
        isAuth ||
            httpStatusCode == HTTP_STATUS_BAD_REQUEST ||
            httpStatusCode == HTTP_STATUS_NOT_FOUND
    val exited = currentState.connectionState == PtyConnectionState.EXITED
    val alreadyError =
        serverErrorReceived || currentState.connectionState == PtyConnectionState.ERROR
    val canRetryWhenOnline =
        shouldStayConnected && isActive && !isNonRetryableHttp && !exited && !alreadyError
    val retryNow = canRetryWhenOnline && isOnline
    val nextState =
        when {
            exited -> PtyConnectionState.EXITED
            alreadyError -> PtyConnectionState.ERROR
            !shouldStayConnected -> PtyConnectionState.IDLE
            isNonRetryableHttp -> PtyConnectionState.ERROR
            canRetryWhenOnline -> PtyConnectionState.RECONNECTING
            else -> PtyConnectionState.IDLE
        }
    val errorMessage =
        resolvePtyCloseErrorMessage(
            nextState = nextState,
            alreadyError = alreadyError,
            existingMessage = currentState.errorMessage,
            isAuth = isAuth,
            isOnline = isOnline,
            reason = reason,
        )
    return PtyCloseDecision(
        nextState = nextState,
        errorMessage = errorMessage,
        shouldRetry = retryNow,
    )
}

private fun resolvePtyCloseErrorMessage(
    nextState: PtyConnectionState,
    alreadyError: Boolean,
    existingMessage: String?,
    isAuth: Boolean,
    isOnline: Boolean,
    reason: String?,
): String? =
    when (nextState) {
        PtyConnectionState.ERROR -> {
            if (alreadyError && !existingMessage.isNullOrBlank()) {
                existingMessage
            } else {
                reason ?: if (isAuth) "Authentication failed" else "PTY connection failed"
            }
        }

        PtyConnectionState.RECONNECTING -> reason ?: if (!isOnline) "Waiting for network" else null

        else -> null
    }
