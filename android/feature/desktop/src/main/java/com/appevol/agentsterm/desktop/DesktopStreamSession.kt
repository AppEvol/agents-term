package com.appevol.agentsterm.desktop

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import androidx.core.graphics.createBitmap
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.trace.REQUEST_ID_HEADER
import com.appevol.agentsterm.trace.generateRequestId
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToLong
import kotlin.random.Random
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

/** Opens the desktop stream. An interface so that tests can stand in for the network. */
fun interface DesktopSocketClient {
    fun openDesktopStream(config: ConnectionConfig, listener: WebSocketListener): WebSocket
}

class OkHttpDesktopSocketClient(private val client: OkHttpClient) : DesktopSocketClient {
    override fun openDesktopStream(
        config: ConnectionConfig,
        listener: WebSocketListener,
    ): WebSocket {
        val request =
            Request.Builder()
                .url(config.desktopStreamWsUrl())
                .header(REQUEST_ID_HEADER, generateRequestId())
        if (config.token.isNotBlank()) {
            request.header("Authorization", "Bearer ${config.token.trim()}")
        }
        return client.newWebSocket(request.build(), listener)
    }

    companion object {
        internal const val PING_INTERVAL_SECONDS = 25L

        /** Shares the connection pool of [baseClient] and never times out an idle stream. */
        fun fromBaseClient(baseClient: OkHttpClient): OkHttpDesktopSocketClient =
            OkHttpDesktopSocketClient(
                baseClient
                    .newBuilder()
                    .readTimeout(0, TimeUnit.SECONDS)
                    .pingInterval(PING_INTERVAL_SECONDS, TimeUnit.SECONDS)
                    .build(),
            )
    }
}

enum class DesktopStreamState {
    /** Nobody is watching, or there is no running desktop to watch. */
    IDLE,
    CONNECTING,
    /** The picture is up to date. */
    LIVE,
    /** The connection dropped. The last picture stays up while it is retried. */
    RECONNECTING,
}

/**
 * The picture of the desktop after one update. [bitmap] is reused between updates, so a new
 * [revision] is what tells the UI to draw again.
 */
class DesktopFrame(val bitmap: Bitmap, val revision: Long)

/**
 * Keeps a live picture of the VM's virtual desktop while somebody is watching it.
 *
 * The stream is open only while all of these hold: a desktop is running on a connected VM
 * ([setSource]), at least one part of the UI shows it ([watch]) and the app is in the foreground.
 * Otherwise the socket is closed, because every update costs the user's bandwidth.
 *
 * Screen contents and the user's input are never written to logs or the debug recorder.
 */
class DesktopStreamSession(
    private val socketClient: DesktopSocketClient,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val presentDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val reconnectBaseDelayMs: Long = DEFAULT_RECONNECT_BASE_MS,
    private val reconnectMaxDelayMs: Long = DEFAULT_RECONNECT_MAX_MS,
    private val connectWatchdogTimeoutMs: Long = DEFAULT_CONNECT_WATCHDOG_TIMEOUT_MS,
    private val randomUnit: () -> Double = { Random.nextDouble() },
    private val clockMs: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val lock = Any()
    private var source: ConnectionConfig? = null
    private var watchers = 0
    private var inForeground = true
    private var isOnline = true
    private var closed = false

    /** Identifies the current socket. Callbacks of an older socket are ignored. */
    private var generation = 0L
    private var socket: WebSocket? = null
    private var initialFrameReceived = false
    private var connectWatchdogJob: Job? = null
    private var watchdogTimeoutAttempts = 0
    private var watchdogLastProgressMs = 0L
    private var reconnectJob: Job? = null
    private var reconnectAttempt = 0
    private var revision = 0L

    /** Serializes updates on [presentDispatcher] in FIFO order and owns queued decoded bitmaps. */
    private val pendingUpdates = ArrayDeque<PendingUpdate>()
    private var presentDrainScheduled = false

    private val mutableState = MutableStateFlow(DesktopStreamState.IDLE)
    private val mutableFrame = MutableStateFlow<DesktopFrame?>(null)
    val state: StateFlow<DesktopStreamState> = mutableState.asStateFlow()
    val frame: StateFlow<DesktopFrame?> = mutableFrame.asStateFlow()

    /**
     * Sets where the running desktop is, or null when there is none to watch. The picture of a
     * desktop that is gone is dropped.
     */
    fun setSource(config: ConnectionConfig?) {
        val toCancel: WebSocket?
        val toRecycle: List<PendingUpdate>
        synchronized(lock) {
            if (source == config) return
            source = config
            val disconnected = disconnectLocked()
            toCancel = disconnected.first
            toRecycle = disconnected.second
            if (config == null) mutableFrame.value = null
            reconcileLocked()
        }
        recycleUpdates(toRecycle)
        toCancel?.cancel()
    }

    /** Keeps the stream open until the returned handle is closed. */
    fun watch(): AutoCloseable {
        val toCancel: WebSocket?
        val toRecycle: List<PendingUpdate>
        synchronized(lock) {
            watchers++
            val result = reconcileLocked()
            toCancel = result.first
            toRecycle = result.second
        }
        recycleUpdates(toRecycle)
        toCancel?.cancel()
        var released = false
        return AutoCloseable {
            val releasedCancel: WebSocket?
            val releasedRecycle: List<PendingUpdate>
            synchronized(lock) {
                if (released) return@AutoCloseable
                released = true
                watchers--
                val result = reconcileLocked()
                releasedCancel = result.first
                releasedRecycle = result.second
            }
            recycleUpdates(releasedRecycle)
            releasedCancel?.cancel()
        }
    }

    fun onForegroundChanged(inForeground: Boolean) {
        val toCancel: WebSocket?
        val toRecycle: List<PendingUpdate>
        synchronized(lock) {
            this.inForeground = inForeground
            val result = reconcileLocked()
            toCancel = result.first
            toRecycle = result.second
        }
        recycleUpdates(toRecycle)
        toCancel?.cancel()
    }

    /**
     * Informs the desktop stream of connectivity changes so retries pause offline (except for
     * loopback hosts), wake immediately when disconnected/reconnecting, and accelerate stalled
     * initial handshakes without tearing down an already-LIVE socket during transparent roaming.
     */
    fun onNetworkChanged(isOnline: Boolean, networkChanged: Boolean) {
        var toCancel: WebSocket? = null
        var toRecycle: List<PendingUpdate> = emptyList()
        synchronized(lock) {
            this.isOnline = isOnline
            if (!isEffectiveOnlineLocked()) {
                cancelTimersLocked()
                return
            }
            if (!wantedIgnoringNetworkLocked()) return
            if (socket == null) {
                reconnectAttempt = 0
                watchdogTimeoutAttempts = 0
                reconnectJob?.cancel()
                reconnectJob = null
                connectLocked()
            } else if (!initialFrameReceived) {
                if (networkChanged) {
                    reconnectAttempt = 0
                    watchdogTimeoutAttempts = 0
                    val dropped = forceReconnectLocked()
                    toCancel = dropped.first
                    toRecycle = dropped.second
                } else if (connectWatchdogJob == null) {
                    armConnectWatchdogLocked(generation)
                }
            }
        }
        recycleUpdates(toRecycle)
        toCancel?.cancel()
    }

    /** Clicks the left mouse button on the pixel ([x], [y]) of the desktop's screen. */
    fun tap(x: Int, y: Int) =
        sendInput(
            listOf(
                desktopPointerMessage(DESKTOP_BUTTON_LEFT, x, y),
                desktopPointerMessage(buttons = 0, x, y),
            ),
        )

    /** Types [text] on the desktop, one key press per character. */
    fun typeText(text: String) =
        sendInput(
            text
                .codePoints()
                .toArray()
                .toList()
                .mapNotNull(::keysymForCodePoint)
                .flatMap(::keyPress),
        )

    fun pressKey(key: DesktopKey) = sendInput(keyPress(key.keysym))

    private fun keyPress(keysym: Int): List<ByteString> =
        listOf(desktopKeyMessage(down = true, keysym), desktopKeyMessage(down = false, keysym))

    /**
     * Sends input to the desktop the picture comes from. Without a connection it is dropped: input
     * that arrived later would act on a screen the user has not seen.
     */
    private fun sendInput(messages: List<ByteString>) {
        val current = synchronized(lock) { socket } ?: return
        messages.forEach(current::send)
    }

    override fun close() {
        val toCancel: WebSocket?
        val toRecycle: List<PendingUpdate>
        synchronized(lock) {
            closed = true
            val disconnected = disconnectLocked()
            toCancel = disconnected.first
            toRecycle = disconnected.second
        }
        recycleUpdates(toRecycle)
        toCancel?.cancel()
        scope.cancel()
    }

    private fun isEffectiveOnlineLocked(): Boolean =
        isOnline || source?.host?.let(::isDesktopLoopbackHost) == true

    private fun wantedIgnoringNetworkLocked(): Boolean =
        !closed && watchers > 0 && inForeground && source != null

    private fun wantedLocked(): Boolean = wantedIgnoringNetworkLocked() && isEffectiveOnlineLocked()

    private fun reconcileLocked(): Pair<WebSocket?, List<PendingUpdate>> =
        when {
            !wantedIgnoringNetworkLocked() -> disconnectLocked()
            !isEffectiveOnlineLocked() -> {
                cancelTimersLocked()
                null to emptyList()
            }
            socket == null && reconnectJob == null -> {
                connectLocked()
                null to emptyList()
            }
            else -> null to emptyList()
        }

    private fun cancelTimersLocked() {
        reconnectJob?.cancel()
        reconnectJob = null
        connectWatchdogJob?.cancel()
        connectWatchdogJob = null
    }

    private fun drainPendingUpdatesLocked(): List<PendingUpdate> {
        if (pendingUpdates.isEmpty()) return emptyList()
        val drained = ArrayList<PendingUpdate>(pendingUpdates.size)
        while (pendingUpdates.isNotEmpty()) {
            drained.add(pendingUpdates.removeFirst())
        }
        return drained
    }

    private fun connectLocked() {
        val config = source ?: return
        val socketGeneration = ++generation
        initialFrameReceived = false
        cancelTimersLocked()
        mutableState.value =
            if (reconnectAttempt == 0 && mutableFrame.value == null) {
                DesktopStreamState.CONNECTING
            } else {
                DesktopStreamState.RECONNECTING
            }
        val socketEnded = AtomicBoolean(false)
        val opened =
            socketClient.openDesktopStream(config, StreamListener(socketGeneration, socketEnded))
        if (socketGeneration == generation && wantedLocked()) {
            if (!socketEnded.get()) {
                socket = opened
                armConnectWatchdogLocked(socketGeneration)
            }
        } else {
            opened.cancel()
        }
    }

    private fun forceReconnectLocked(): Pair<WebSocket?, List<PendingUpdate>> {
        val previous = socket
        socket = null
        val dropped = drainPendingUpdatesLocked()
        connectLocked()
        return previous to dropped
    }

    private fun disconnectLocked(): Pair<WebSocket?, List<PendingUpdate>> {
        generation++
        val previous = socket
        socket = null
        initialFrameReceived = false
        cancelTimersLocked()
        reconnectAttempt = 0
        watchdogTimeoutAttempts = 0
        mutableState.value = DesktopStreamState.IDLE
        return previous to drainPendingUpdatesLocked()
    }

    private fun onConnectWatchdogProgressLocked(socketGeneration: Long) {
        if (socketGeneration == generation && !initialFrameReceived) {
            watchdogLastProgressMs = clockMs()
        }
    }

    private fun armConnectWatchdogLocked(socketGeneration: Long) {
        connectWatchdogJob?.cancel()
        connectWatchdogJob = null
        val timeoutMs =
            computeDesktopWatchdogTimeoutMs(connectWatchdogTimeoutMs, watchdogTimeoutAttempts)
        if (timeoutMs <= 0L || initialFrameReceived || !wantedLocked()) return
        watchdogLastProgressMs = clockMs()
        connectWatchdogJob = scope.launch { runConnectWatchdog(socketGeneration, timeoutMs) }
    }

    private suspend fun runConnectWatchdog(socketGeneration: Long, timeoutMs: Long) {
        while (true) {
            val remainingMs =
                synchronized(lock) {
                    if (socketGeneration != generation || initialFrameReceived || !wantedLocked()) {
                        return
                    }
                    val elapsed = (clockMs() - watchdogLastProgressMs).coerceAtLeast(0L)
                    timeoutMs - elapsed
                }
            if (remainingMs <= 0L) {
                onConnectWatchdogTimeout(socketGeneration)
                return
            }
            delay(remainingMs)
        }
    }

    private fun onConnectWatchdogTimeout(socketGeneration: Long) {
        val stalledSocket: WebSocket?
        val dropped: List<PendingUpdate>
        synchronized(lock) {
            if (socketGeneration != generation || initialFrameReceived || !wantedLocked()) return
            connectWatchdogJob = null
            stalledSocket = socket
            socket = null
            dropped = drainPendingUpdatesLocked()
            watchdogTimeoutAttempts++
            generation++
            mutableState.value = DesktopStreamState.RECONNECTING
            scheduleReconnectLocked(generation)
        }
        recycleUpdates(dropped)
        stalledSocket?.cancel()
    }

    private fun onSocketEnded(socketGeneration: Long) {
        val dropped: List<PendingUpdate>
        synchronized(lock) {
            if (socketGeneration != generation) return
            socket = null
            connectWatchdogJob?.cancel()
            connectWatchdogJob = null
            dropped = drainPendingUpdatesLocked()
            if (!wantedIgnoringNetworkLocked()) {
                mutableState.value = DesktopStreamState.IDLE
                recycleUpdates(dropped)
                return
            }
            mutableState.value = DesktopStreamState.RECONNECTING
            if (!isEffectiveOnlineLocked()) {
                recycleUpdates(dropped)
                return
            }
            scheduleReconnectLocked(socketGeneration)
        }
        recycleUpdates(dropped)
    }

    private fun scheduleReconnectLocked(expectedGeneration: Long) {
        reconnectJob?.cancel()
        val delayMs =
            computeDesktopReconnectDelayMs(
                attempt = reconnectAttempt,
                baseDelayMs = reconnectBaseDelayMs,
                maxDelayMs = reconnectMaxDelayMs,
                randomUnit = randomUnit,
            )
        reconnectAttempt++
        reconnectJob = scope.launch {
            delay(delayMs)
            synchronized(lock) {
                if (expectedGeneration != generation) return@launch
                reconnectJob = null
                reconcileLocked()
            }
        }
    }

    private fun enqueueUpdate(
        socketGeneration: Long,
        webSocket: WebSocket,
        update: List<DecodedTile>,
    ) {
        val accepted =
            synchronized(lock) {
                if (socketGeneration != generation) {
                    false
                } else {
                    onConnectWatchdogProgressLocked(socketGeneration)
                    pendingUpdates.addLast(PendingUpdate(socketGeneration, webSocket, update))
                    if (!presentDrainScheduled) {
                        presentDrainScheduled = true
                        scope.launch(presentDispatcher) { drainPendingUpdates() }
                    }
                    true
                }
            }
        if (!accepted) {
            update.forEach { it.image.recycle() }
        }
    }

    private fun drainPendingUpdates() {
        try {
            while (true) {
                val next =
                    synchronized(lock) {
                        if (pendingUpdates.isEmpty()) {
                            presentDrainScheduled = false
                            return
                        }
                        pendingUpdates.removeFirst()
                    }
                present(next)
            }
        } finally {
            var reschedule = false
            synchronized(lock) {
                if (pendingUpdates.isEmpty()) {
                    presentDrainScheduled = false
                } else if (!closed) {
                    presentDrainScheduled = true
                    reschedule = true
                } else {
                    presentDrainScheduled = false
                }
            }
            if (reschedule) {
                scope.launch(presentDispatcher) { drainPendingUpdates() }
            }
        }
    }

    /** Draws one update into the picture and tells the daemon that it was shown. */
    private fun present(item: PendingUpdate) {
        try {
            val current = synchronized(lock) { item.socketGeneration == generation }
            if (!current) return
            val screen = item.tiles.first().tile
            val previous = mutableFrame.value?.bitmap
            val bitmap =
                previous?.takeIf {
                    it.width == screen.screenWidth && it.height == screen.screenHeight
                } ?: createBitmap(screen.screenWidth, screen.screenHeight)
            val canvas = Canvas(bitmap)
            for (decoded in item.tiles) {
                canvas.drawBitmap(
                    decoded.image,
                    decoded.tile.x.toFloat(),
                    decoded.tile.y.toFloat(),
                    null,
                )
            }
            val stillCurrent =
                synchronized(lock) {
                    // A socket that was dropped while drawing must not bring its picture back.
                    if (item.socketGeneration == generation) {
                        mutableFrame.value = DesktopFrame(bitmap, ++revision)
                        mutableState.value = DesktopStreamState.LIVE
                        if (!initialFrameReceived) {
                            initialFrameReceived = true
                            connectWatchdogJob?.cancel()
                            connectWatchdogJob = null
                        }
                        watchdogTimeoutAttempts = 0
                        reconnectAttempt = 0
                        true
                    } else {
                        false
                    }
                }
            if (stillCurrent) {
                item.webSocket.send(DESKTOP_STREAM_ACK)
            }
        } finally {
            item.tiles.forEach { it.image.recycle() }
        }
    }

    private fun recycleUpdates(updates: List<PendingUpdate>) {
        for (update in updates) {
            update.tiles.forEach { it.image.recycle() }
        }
    }

    private class DecodedTile(val tile: DesktopTile, val image: Bitmap)

    private class PendingUpdate(
        val socketGeneration: Long,
        val webSocket: WebSocket,
        val tiles: List<DecodedTile>,
    )

    private inner class StreamListener(
        private val socketGeneration: Long,
        private val socketEnded: AtomicBoolean,
    ) : WebSocketListener() {
        /** Tiles of the update that is still arriving. Only the socket's reader touches it. */
        private var pending = ArrayList<DecodedTile>()

        private fun clearPending() {
            pending.forEach { it.image.recycle() }
            pending = ArrayList()
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            val isStale = synchronized(lock) { socketGeneration != generation }
            if (isStale) {
                clearPending()
                return
            }
            val tile = parseDesktopTile(bytes)
            if (tile == null) {
                // Message kinds this version does not know are skipped. A tile that does not
                // fit its screen is different: skipping it would leave an update that never
                // ends, so the stream starts over.
                if (bytes.size > 0 && bytes[0] == TILE_MESSAGE) {
                    clearPending()
                    webSocket.cancel()
                }
                return
            }
            val screenChanged =
                pending.firstOrNull()?.tile?.let {
                    it.screenWidth != tile.screenWidth || it.screenHeight != tile.screenHeight
                } ?: false
            val image =
                BitmapFactory.decodeByteArray(
                    bytes.toByteArray(),
                    DESKTOP_TILE_HEADER_BYTES,
                    bytes.size - DESKTOP_TILE_HEADER_BYTES,
                )
            if (image == null || screenChanged || !image.matches(tile)) {
                // The stream cannot be trusted any more. A new connection starts with the
                // whole screen.
                image?.recycle()
                clearPending()
                webSocket.cancel()
                return
            }
            synchronized(lock) { onConnectWatchdogProgressLocked(socketGeneration) }
            pending.add(DecodedTile(tile, image))
            if (tile.isLastOfUpdate) {
                val update = pending
                pending = ArrayList()
                enqueueUpdate(socketGeneration, webSocket, update)
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(NORMAL_CLOSURE, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            clearPending()
            if (socketEnded.compareAndSet(false, true)) {
                onSocketEnded(socketGeneration)
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            clearPending()
            if (socketEnded.compareAndSet(false, true)) {
                onSocketEnded(socketGeneration)
            }
        }
    }

    private companion object {
        const val DEFAULT_RECONNECT_BASE_MS = 300L
        const val DEFAULT_RECONNECT_MAX_MS = 15_000L
        const val DEFAULT_CONNECT_WATCHDOG_TIMEOUT_MS = 10_000L
        const val NORMAL_CLOSURE = 1000

        fun Bitmap.matches(tile: DesktopTile): Boolean =
            width == tile.width && height == tile.height
    }
}

private const val MAX_DESKTOP_BACKOFF_SHIFT = 10
private const val DESKTOP_JITTER_MIN_FACTOR = 0.75
private const val DESKTOP_JITTER_SPAN = 0.50
private const val MAX_DESKTOP_WATCHDOG_TIMEOUT_MS = 30_000L
private const val MAX_DESKTOP_WATCHDOG_MULTIPLIER = 3L
private const val DESKTOP_IPV4_OCTET_COUNT = 4
private const val DESKTOP_IPV4_MAX_OCTET = 255
private const val DESKTOP_IPV4_LOOPBACK_FIRST_OCTET = 127

internal fun isDesktopLoopbackHost(rawHost: String): Boolean {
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
    return isDesktopIpv4Loopback(normalized)
}

private fun isDesktopIpv4Loopback(host: String): Boolean {
    val parts = host.split('.')
    if (parts.size != DESKTOP_IPV4_OCTET_COUNT) return false
    var firstOctet = -1
    for (i in parts.indices) {
        val part = parts[i]
        if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return false
        val value = part.toIntOrNull() ?: return false
        if (value !in 0..DESKTOP_IPV4_MAX_OCTET) return false
        if (i == 0) firstOctet = value
    }
    return firstOctet == DESKTOP_IPV4_LOOPBACK_FIRST_OCTET
}

internal fun computeDesktopWatchdogTimeoutMs(
    baseTimeoutMs: Long,
    consecutiveTimeouts: Int,
): Long {
    if (baseTimeoutMs <= 0L) return 0L
    val multiplier =
        (consecutiveTimeouts.coerceAtLeast(0) + 1)
            .toLong()
            .coerceAtMost(MAX_DESKTOP_WATCHDOG_MULTIPLIER)
    val capMs = maxOf(baseTimeoutMs, MAX_DESKTOP_WATCHDOG_TIMEOUT_MS)
    return if (baseTimeoutMs > capMs / multiplier) capMs else baseTimeoutMs * multiplier
}

internal fun computeDesktopReconnectDelayMs(
    attempt: Int,
    baseDelayMs: Long,
    maxDelayMs: Long,
    randomUnit: () -> Double,
): Long {
    if (baseDelayMs <= 0L || maxDelayMs <= 0L) return 0L
    val clampedAttempt = attempt.coerceIn(0, MAX_DESKTOP_BACKOFF_SHIFT)
    var expDelay = baseDelayMs.coerceAtMost(maxDelayMs)
    repeat(clampedAttempt) {
        if (expDelay >= maxDelayMs) return@repeat
        expDelay = if (expDelay > maxDelayMs / 2L) maxDelayMs else expDelay * 2L
    }
    val jitterFactor =
        DESKTOP_JITTER_MIN_FACTOR + randomUnit().coerceIn(0.0, 1.0) * DESKTOP_JITTER_SPAN
    return (expDelay * jitterFactor).roundToLong().coerceIn(0L, maxDelayMs)
}
