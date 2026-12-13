package com.appevol.agentsterm.desktop

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import androidx.core.graphics.createBitmap
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.trace.REQUEST_ID_HEADER
import com.appevol.agentsterm.trace.generateRequestId
import java.util.concurrent.TimeUnit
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
        /** Shares the connection pool of [baseClient] and never times out an idle stream. */
        fun fromBaseClient(baseClient: OkHttpClient): OkHttpDesktopSocketClient =
            OkHttpDesktopSocketClient(
                baseClient
                    .newBuilder()
                    .readTimeout(0, TimeUnit.SECONDS)
                    .pingInterval(20, TimeUnit.SECONDS)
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
    private val reconnectBaseDelayMs: Long = 1_000L,
    private val reconnectMaxDelayMs: Long = 15_000L,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val lock = Any()
    private var source: ConnectionConfig? = null
    private var watchers = 0
    private var inForeground = true
    private var closed = false

    /** Identifies the current socket. Callbacks of an older socket are ignored. */
    private var generation = 0L
    private var socket: WebSocket? = null
    private var reconnectJob: Job? = null
    private var reconnectAttempt = 0
    private var revision = 0L

    private val mutableState = MutableStateFlow(DesktopStreamState.IDLE)
    private val mutableFrame = MutableStateFlow<DesktopFrame?>(null)
    val state: StateFlow<DesktopStreamState> = mutableState.asStateFlow()
    val frame: StateFlow<DesktopFrame?> = mutableFrame.asStateFlow()

    /**
     * Sets where the running desktop is, or null when there is none to watch. The picture of a
     * desktop that is gone is dropped.
     */
    fun setSource(config: ConnectionConfig?) {
        synchronized(lock) {
            if (source == config) return
            source = config
            disconnectLocked()
            if (config == null) mutableFrame.value = null
            reconcileLocked()
        }
    }

    /** Keeps the stream open until the returned handle is closed. */
    fun watch(): AutoCloseable {
        synchronized(lock) {
            watchers++
            reconcileLocked()
        }
        var released = false
        return AutoCloseable {
            synchronized(lock) {
                if (released) return@AutoCloseable
                released = true
                watchers--
                reconcileLocked()
            }
        }
    }

    fun onForegroundChanged(inForeground: Boolean) {
        synchronized(lock) {
            this.inForeground = inForeground
            reconcileLocked()
        }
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
        synchronized(lock) {
            closed = true
            disconnectLocked()
        }
        scope.cancel()
    }

    private fun wantedLocked(): Boolean = !closed && watchers > 0 && inForeground && source != null

    private fun reconcileLocked() {
        if (!wantedLocked()) {
            disconnectLocked()
        } else if (socket == null && reconnectJob == null) {
            connectLocked()
        }
    }

    private fun connectLocked() {
        val config = source ?: return
        val socketGeneration = ++generation
        mutableState.value =
            if (reconnectAttempt == 0) DesktopStreamState.CONNECTING
            else DesktopStreamState.RECONNECTING
        socket = socketClient.openDesktopStream(config, StreamListener(socketGeneration))
    }

    private fun disconnectLocked() {
        generation++
        socket?.cancel()
        socket = null
        reconnectJob?.cancel()
        reconnectJob = null
        reconnectAttempt = 0
        mutableState.value = DesktopStreamState.IDLE
    }

    private fun onSocketEnded(socketGeneration: Long) {
        synchronized(lock) {
            if (socketGeneration != generation) return
            socket = null
            if (!wantedLocked()) {
                mutableState.value = DesktopStreamState.IDLE
                return
            }
            mutableState.value = DesktopStreamState.RECONNECTING
            val delayMs =
                (reconnectBaseDelayMs shl reconnectAttempt.coerceAtMost(MAX_BACKOFF_SHIFT))
                    .coerceAtMost(reconnectMaxDelayMs)
            reconnectAttempt++
            reconnectJob = scope.launch {
                delay(delayMs)
                synchronized(lock) {
                    if (socketGeneration != generation) return@launch
                    reconnectJob = null
                    reconcileLocked()
                }
            }
        }
    }

    /** Draws one update into the picture and tells the daemon that it was shown. */
    private fun present(socketGeneration: Long, webSocket: WebSocket, update: List<DecodedTile>) {
        val current = synchronized(lock) { socketGeneration == generation }
        if (current) {
            val screen = update.first().tile
            val previous = mutableFrame.value?.bitmap
            val bitmap =
                previous?.takeIf {
                    it.width == screen.screenWidth && it.height == screen.screenHeight
                } ?: createBitmap(screen.screenWidth, screen.screenHeight)
            val canvas = Canvas(bitmap)
            for (decoded in update) {
                canvas.drawBitmap(
                    decoded.image,
                    decoded.tile.x.toFloat(),
                    decoded.tile.y.toFloat(),
                    null,
                )
            }
            synchronized(lock) {
                // A socket that was dropped while drawing must not bring its picture back.
                if (socketGeneration == generation) {
                    mutableFrame.value = DesktopFrame(bitmap, ++revision)
                    mutableState.value = DesktopStreamState.LIVE
                    reconnectAttempt = 0
                }
            }
            webSocket.send(DESKTOP_STREAM_ACK)
        }
        update.forEach { it.image.recycle() }
    }

    private class DecodedTile(val tile: DesktopTile, val image: Bitmap)

    private inner class StreamListener(private val socketGeneration: Long) : WebSocketListener() {
        /** Tiles of the update that is still arriving. Only the socket's reader touches it. */
        private var pending = ArrayList<DecodedTile>()

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            val tile = parseDesktopTile(bytes)
            if (tile == null) {
                // Message kinds this version does not know are skipped. A tile that does not
                // fit its screen is different: skipping it would leave an update that never
                // ends, so the stream starts over.
                if (bytes.size > 0 && bytes[0] == TILE_MESSAGE) webSocket.cancel()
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
                webSocket.cancel()
                return
            }
            pending.add(DecodedTile(tile, image))
            if (tile.isLastOfUpdate) {
                val update = pending
                pending = ArrayList()
                scope.launch(presentDispatcher) { present(socketGeneration, webSocket, update) }
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(NORMAL_CLOSURE, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            onSocketEnded(socketGeneration)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            onSocketEnded(socketGeneration)
        }
    }

    private companion object {
        const val MAX_BACKOFF_SHIFT = 4
        const val NORMAL_CLOSURE = 1000

        fun Bitmap.matches(tile: DesktopTile): Boolean =
            width == tile.width && height == tile.height
    }
}
