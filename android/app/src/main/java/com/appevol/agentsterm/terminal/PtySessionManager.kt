package com.appevol.agentsterm.terminal

import androidx.compose.runtime.Immutable
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.data.decodeAgentsTermJson
import com.appevol.agentsterm.data.encodeAgentsTermJson
import com.appevol.agentsterm.debug.DebugRecorder
import com.appevol.agentsterm.sync.isAuthStatusCode
import com.squareup.moshi.JsonClass
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

enum class PtyConnectionState {
    IDLE,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    EXITED,
    ERROR,
}

sealed interface PtyPasteOutcome {
    data object Sent : PtyPasteOutcome

    data class NeedsConfirmation(val text: String) : PtyPasteOutcome

    data object Empty : PtyPasteOutcome
}

@Immutable
data class PtyTabUiState(
    val connectionState: PtyConnectionState = PtyConnectionState.IDLE,
    val frame: TerminalFrame? = null,
    val title: String? = null,
    val exitCode: Int? = null,
    val exitSignal: Int? = null,
    val errorMessage: String? = null,
    val isReplaying: Boolean = false,
    val appliedSeq: Long = 0L,
    val sessionId: String? = null,
)

/**
 * Low-frequency UI chrome snapshot for a PTY tab, separated from high-frequency [TerminalFrame]
 * ticks so 60Hz terminal output only invalidates `Canvas` draw without recomposing banners,
 * overlays, or the extra-keys toolbar.
 */
@Immutable
data class PtyTabChromeState(
    val connectionState: PtyConnectionState = PtyConnectionState.IDLE,
    val title: String? = null,
    val exitCode: Int? = null,
    val exitSignal: Int? = null,
    val errorMessage: String? = null,
    val isReplaying: Boolean = false,
    val sessionId: String? = null,
    val defaultBgArgb: Int? = null,
    val hasSelection: Boolean = false,
    val showScrollToBottom: Boolean = false,
    val isPasswordInput: Boolean = false,
)

fun PtyTabUiState.toChromeState(): PtyTabChromeState {
    val f = frame
    return PtyTabChromeState(
        connectionState = connectionState,
        title = title,
        exitCode = exitCode,
        exitSignal = exitSignal,
        errorMessage = errorMessage,
        isReplaying = isReplaying,
        sessionId = sessionId,
        defaultBgArgb = f?.defaultBgArgb,
        hasSelection = f?.selection != null,
        showScrollToBottom = f != null && !f.isAlternateScreen && !f.scrollbar.isAtBottom,
        isPasswordInput = f?.cursor?.passwordInput == true,
    )
}

@JsonClass(generateAdapter = true)
internal data class PtyServerControlMessage(
    val type: String,
    val sessionId: String? = null,
    val cols: Int? = null,
    val rows: Int? = null,
    val baseSeq: Long? = null,
    val nextSeq: Long? = null,
    val replayFrom: Long? = null,
    val truncated: Boolean = false,
    val running: Boolean = true,
    val exitCode: Int? = null,
    val signal: Int? = null,
    val seq: Long? = null,
    val error: String? = null,
)

@JsonClass(generateAdapter = true)
internal data class PtyResizePayload(
    val type: String = "resize",
    val cols: Int,
    val rows: Int,
)

@JsonClass(generateAdapter = true)
internal data class PtyRestartPayload(
    val type: String = "restart",
    val cols: Int,
    val rows: Int,
)

data class PtyConnectRequest(
    val config: ConnectionConfig,
    val tabId: String,
    val afterSeq: Long,
    val sessionId: String?,
    val cols: Int,
    val rows: Int,
)

/** Abstraction over OkHttp WebSocket for deterministic unit testing. */
interface PtySocketClient {
    fun openPtySocket(request: PtyConnectRequest, listener: WebSocketListener): WebSocket
}

class OkHttpPtySocketClient(
    internal val client: OkHttpClient = defaultClient(),
) : PtySocketClient {
    override fun openPtySocket(request: PtyConnectRequest, listener: WebSocketListener): WebSocket {
        val url =
            request.config.ptyWsUrl(
                tabId = request.tabId,
                afterSeq = request.afterSeq,
                sessionId = request.sessionId,
                cols = request.cols,
                rows = request.rows,
            )
        val reqBuilder = Request.Builder().url(url)
        if (request.config.token.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${request.config.token.trim()}")
        }
        return client.newWebSocket(reqBuilder.build(), listener)
    }

    companion object {
        fun defaultClient(baseClient: OkHttpClient? = null): OkHttpClient =
            (baseClient?.newBuilder() ?: OkHttpClient.Builder())
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .build()

        fun fromBaseClient(baseClient: OkHttpClient): OkHttpPtySocketClient =
            OkHttpPtySocketClient(client = defaultClient(baseClient))
    }
}

/**
 * Owns one interactive PTY tab's `libghostty-vt` terminal model and WebSocket stream.
 *
 * Raw user input and PTY output bytes are intentionally never written to `DebugRecorder`, Android
 * logcat, or chat history.
 */
class PtyTabSession(
    val tabId: String,
    initialConfig: ConnectionConfig,
    initialPalette: TerminalThemePalette,
    private val socketClient: PtySocketClient,
    private val debugRecorder: DebugRecorder? = null,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val frameFlushIntervalMs: Long = DEFAULT_FRAME_FLUSH_MS,
    private val reconnectBaseDelayMs: Long = DEFAULT_RECONNECT_BASE_MS,
    private val reconnectMaxDelayMs: Long = DEFAULT_RECONNECT_MAX_MS,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val commandScope = CoroutineScope(SupervisorJob() + ioDispatcher.limitedParallelism(1))
    private val stateLock = Any()
    private val vtWriteLock = Any()

    private var config: ConnectionConfig = initialConfig
    private var palette: TerminalThemePalette = initialPalette
    @Volatile private var activeEngine: GhosttyTerminalEngine? = null
    @Volatile private var activeWebSocket: WebSocket? = null
    @Volatile private var isClosed = false

    private var desiredCols = DEFAULT_COLS
    private var desiredRows = DEFAULT_ROWS
    private var desiredCellWidthPx = DEFAULT_CELL_WIDTH_PX
    private var desiredCellHeightPx = DEFAULT_CELL_HEIGHT_PX
    private var daemonCols = DEFAULT_COLS
    private var daemonRows = DEFAULT_ROWS
    private var engineCols = DEFAULT_COLS
    private var engineRows = DEFAULT_ROWS

    private var socketGeneration = 0L
    private var reconnectJob: Job? = null
    private var flushJob: Job? = null
    private var reconnectAttempt = 0
    private var shouldStayConnected = false
    private var isInForeground = true
    private var pendingRestart = false
    private var serverErrorReceived = false

    private var currentSessionId: String? = null
    private var appliedSeq = 0L
    private var isReplaying = false

    private val statePublisher = PtyStatePublisher()
    val uiState: StateFlow<PtyTabUiState> = statePublisher.uiState
    val frameState: StateFlow<TerminalFrame?> = statePublisher.frameState
    val chromeState: StateFlow<PtyTabChromeState> = statePublisher.chromeState

    private val inputHandler =
        PtyUserInputHandler(
            commandScope = commandScope,
            isClosed = { isClosed },
            webSocketProvider = { activeWebSocket },
            engineProvider = { activeEngine },
            ensureEngine = {
                synchronized(stateLock) { if (isClosed) null else ensureEngineLocked() }
            },
            statePublisher = statePublisher,
            onScrollToBottom = ::scrollToBottom,
        )

    private val scrollRunner =
        CoalescedScrollRunner(
            scope = commandScope,
            isClosed = { isClosed },
            engineProvider = { activeEngine },
            onCaptured = { eng -> captureAndPublishFrame(eng, forceFull = false) },
        )

    private fun ensureEngineLocked(): GhosttyTerminalEngine {
        activeEngine?.let {
            return it
        }
        val created =
            GhosttyTerminalEngine(
                initialCols = desiredCols,
                initialRows = desiredRows,
            )
        created.setThemeColors(palette)
        activeEngine = created
        engineCols = desiredCols
        engineRows = desiredRows
        return created
    }

    fun updateConfig(newConfig: ConnectionConfig) {
        val shouldReconnect =
            synchronized(stateLock) {
                if (isClosed || config == newConfig) {
                    false
                } else {
                    config = newConfig
                    shouldStayConnected && newConfig.isValid
                }
            }
        if (shouldReconnect) {
            connect()
        }
    }

    fun updatePalette(newPalette: TerminalThemePalette) {
        val eng =
            synchronized(stateLock) {
                if (isClosed || palette == newPalette) return
                palette = newPalette
                activeEngine ?: return
            }
        commandScope.launch {
            if (isClosed) return@launch
            eng.setThemeColors(newPalette)
            captureAndPublishFrame(eng, forceFull = true)
        }
    }

    fun ensureConnected() {
        val shouldOpen =
            synchronized(stateLock) {
                if (isClosed || !config.isValid) return
                shouldStayConnected = true
                activeWebSocket == null &&
                    uiState.value.connectionState != PtyConnectionState.CONNECTING
            }
        if (shouldOpen) {
            connect()
        }
    }

    fun connect() {
        val params = prepareConnectParams() ?: return
        params.previousSocket?.cancel()

        debugRecorder?.record(
            category = "pty",
            event = "pty_connecting",
            detail =
                "tab=$tabId afterSeq=${params.afterSeq} cols=${params.cols} rows=${params.rows} " +
                    "hasSession=${params.sessionId != null}",
        )

        val socketClosed = AtomicBoolean(false)
        val listener = buildSocketListener(params.generation, socketClosed)
        val opened =
            socketClient.openPtySocket(
                request =
                    PtyConnectRequest(
                        config = params.config,
                        tabId = tabId,
                        afterSeq = params.afterSeq,
                        sessionId = params.sessionId,
                        cols = params.cols,
                        rows = params.rows,
                    ),
                listener = listener,
            )

        val superseded =
            synchronized(stateLock) {
                if (isClosed || params.generation != socketGeneration || !shouldStayConnected) {
                    true
                } else {
                    if (!socketClosed.get()) {
                        activeWebSocket = opened
                    }
                    false
                }
            }
        if (superseded) {
            opened.cancel()
        }
    }

    private fun prepareConnectParams(): PtyConnectParams? =
        synchronized(stateLock) {
            if (isClosed || !config.isValid) return null
            shouldStayConnected = true
            isReplaying = false
            serverErrorReceived = false
            ensureEngineLocked()
            reconnectJob?.cancel()
            reconnectJob = null
            val previous = activeWebSocket
            activeWebSocket = null
            val nextGen = ++socketGeneration
            statePublisher.update { cur ->
                cur.copy(
                    connectionState =
                        if (cur.sessionId != null) {
                            PtyConnectionState.RECONNECTING
                        } else {
                            PtyConnectionState.CONNECTING
                        },
                    isReplaying = false,
                    errorMessage = null,
                )
            }
            PtyConnectParams(
                config = config,
                generation = nextGen,
                afterSeq = appliedSeq,
                sessionId = currentSessionId,
                cols = desiredCols,
                rows = desiredRows,
                previousSocket = previous,
            )
        }

    private fun buildSocketListener(gen: Long, socketClosed: AtomicBoolean): WebSocketListener =
        createPtySocketListener(
            socketClosed = socketClosed,
            onOpen = { ws -> handleSocketOpen(gen, ws) },
            onText = { ws, text -> handleTextFrame(gen, ws, text) },
            onBinary = { ws, bytes -> handleBinaryFrame(gen, ws, bytes) },
            onClosed = { reason, code -> handleSocketClosed(gen, reason, code) },
        )

    private fun handleSocketOpen(gen: Long, webSocket: WebSocket) {
        val restartPayload =
            synchronized(stateLock) {
                if (isClosed || gen != socketGeneration || !shouldStayConnected) return
                activeWebSocket = webSocket
                reconnectAttempt = 0
                if (pendingRestart) {
                    pendingRestart = false
                    PtyRestartPayload(cols = desiredCols, rows = desiredRows)
                } else {
                    null
                }
            }
        if (restartPayload != null) {
            webSocket.send(encodeAgentsTermJson(restartPayload))
        }
    }

    private fun handleTextFrame(generation: Long, socket: WebSocket, raw: String) {
        val msg =
            runCatching { decodeAgentsTermJson<PtyServerControlMessage>(raw) }.getOrNull() ?: return
        when (msg.type) {
            "ready" -> handleReady(generation, socket, msg)
            "replay_end" -> handleReplayEnd(generation, socket, msg)
            "exit" -> handleExit(generation, socket, msg)
            "error" -> handleError(generation, socket, msg)
        }
    }

    private fun handleReady(generation: Long, socket: WebSocket, msg: PtyServerControlMessage) {
        synchronized(vtWriteLock) {
            val action =
                synchronized(stateLock) {
                    prepareReadyActionLocked(generation, socket, msg) ?: return
                }
            completeReadyAction(tabId, action, msg, debugRecorder, statePublisher)
        }
    }

    private fun prepareReadyActionLocked(
        generation: Long,
        socket: WebSocket,
        msg: PtyServerControlMessage,
    ): ReadyEngineAction? {
        if (isClosed || generation != socketGeneration) return null
        if (activeWebSocket == null) activeWebSocket = socket
        val eng = ensureEngineLocked()
        val serverCols = (msg.cols ?: desiredCols).coerceIn(MIN_COLS, MAX_COLS)
        val serverRows = (msg.rows ?: desiredRows).coerceIn(MIN_ROWS, MAX_ROWS)
        val replayFrom = msg.replayFrom ?: 0L
        val sessionChanged = msg.sessionId != null && msg.sessionId != currentSessionId
        val isColdReset = msg.truncated || currentSessionId == null || sessionChanged
        currentSessionId = msg.sessionId
        daemonCols = serverCols
        daemonRows = serverRows
        isReplaying = true
        val needsResize = isColdReset || engineCols != serverCols || engineRows != serverRows
        if (isColdReset) appliedSeq = replayFrom
        if (needsResize) {
            engineCols = serverCols
            engineRows = serverRows
        }
        return ReadyEngineAction(
            engine = eng,
            isColdReset = isColdReset,
            needsResize = needsResize,
            palette = palette,
            geometry =
                TerminalGridGeometry(
                    cols = serverCols,
                    rows = serverRows,
                    cellW = desiredCellWidthPx,
                    cellH = desiredCellHeightPx,
                ),
            replayFrom = replayFrom,
            seqSnapshot = appliedSeq,
            sessionId = currentSessionId,
        )
    }

    private fun handleReplayEnd(generation: Long, socket: WebSocket, msg: PtyServerControlMessage) {
        val action =
            synchronized(stateLock) {
                if (isClosed || generation != socketGeneration) return
                if (activeWebSocket == null) activeWebSocket = socket
                val eng = ensureEngineLocked()
                isReplaying = false
                msg.seq?.let { if (it > appliedSeq) appliedSeq = it }
                val resizeTarget =
                    if (desiredCols != daemonCols || desiredRows != daemonRows) {
                        engineCols = desiredCols
                        engineRows = desiredRows
                        daemonCols = desiredCols
                        daemonRows = desiredRows
                        desiredCols to desiredRows
                    } else {
                        null
                    }
                ReplayEndAction(
                    engine = eng,
                    resizeTarget = resizeTarget,
                    cellW = desiredCellWidthPx,
                    cellH = desiredCellHeightPx,
                    seqSnapshot = appliedSeq,
                )
            }

        completeReplayEndAction(action, socket, statePublisher)
    }

    private fun handleExit(generation: Long, socket: WebSocket, msg: PtyServerControlMessage) {
        val eng =
            synchronized(stateLock) {
                if (isClosed || generation != socketGeneration) return
                if (activeWebSocket == null) activeWebSocket = socket
                ensureEngineLocked()
            }
        completeExitAction(tabId, eng, msg, debugRecorder, statePublisher)
    }

    private fun handleError(generation: Long, socket: WebSocket, msg: PtyServerControlMessage) {
        synchronized(stateLock) {
            if (isClosed || generation != socketGeneration) return
            if (activeWebSocket == null) activeWebSocket = socket
            serverErrorReceived = true
        }
        completeErrorAction(tabId, msg, debugRecorder, statePublisher)
    }

    private fun handleBinaryFrame(generation: Long, socket: WebSocket, bytes: ByteString) {
        if (bytes.size <= SEQ_HEADER_BYTES) return
        val raw = bytes.toByteArray()
        val startSeq = ByteBuffer.wrap(raw, 0, SEQ_HEADER_BYTES).order(ByteOrder.BIG_ENDIAN).long
        val payloadLen = raw.size - SEQ_HEADER_BYTES
        val endSeq = startSeq + payloadLen

        var repliesToSend: List<ByteArray>? = null
        var scheduleFlush = false
        synchronized(vtWriteLock) {
            val writePlan =
                synchronized(stateLock) {
                    prepareBinaryWriteLocked(generation, socket, startSeq, payloadLen, endSeq)
                        ?: return
                }
            val replies =
                writeVtChunked(
                    engine = writePlan.engine,
                    data = raw,
                    offset = writePlan.offset,
                    length = writePlan.count,
                    suppressReplies = writePlan.replaying,
                )
            synchronized(stateLock) {
                if (isClosed || generation != socketGeneration) return
                if (endSeq > appliedSeq) appliedSeq = endSeq
                if (!writePlan.replaying) {
                    repliesToSend = replies
                    scheduleFlush = true
                }
            }
        }

        repliesToSend?.forEach { reply -> socket.send(reply.toByteString()) }
        if (scheduleFlush) {
            scheduleFrameFlush()
        }
    }

    private fun prepareBinaryWriteLocked(
        generation: Long,
        socket: WebSocket,
        startSeq: Long,
        payloadLen: Int,
        endSeq: Long,
    ): BinaryWritePlan? {
        if (isClosed || generation != socketGeneration || endSeq <= appliedSeq) return null
        if (activeWebSocket == null) activeWebSocket = socket
        val skip = if (startSeq < appliedSeq) (appliedSeq - startSeq).toInt() else 0
        val count = payloadLen - skip
        if (count <= 0) return null
        return BinaryWritePlan(
            engine = ensureEngineLocked(),
            offset = SEQ_HEADER_BYTES + skip,
            count = count,
            replaying = isReplaying,
        )
    }

    /** Feeds synthetic VT output directly into Ghostty for the offline `benchmark` harness. */
    internal fun injectOfflineVtOutput(bytes: ByteArray, flushImmediately: Boolean = false) {
        if (bytes.isEmpty()) return
        val eng =
            synchronized(stateLock) {
                if (isClosed) return
                ensureEngineLocked()
            }
        val seqSnapshot =
            synchronized(vtWriteLock) {
                if (isClosed) return
                writeVtChunked(
                    engine = eng,
                    data = bytes,
                    offset = 0,
                    length = bytes.size,
                    suppressReplies = true,
                )
                synchronized(stateLock) {
                    appliedSeq += bytes.size
                    appliedSeq
                }
            }
        statePublisher.update { it.asOfflineConnected() }
        if (flushImmediately) {
            captureAndPublishFrame(eng, forceFull = true, seqSnapshot = seqSnapshot)
        } else {
            scheduleFrameFlush()
        }
    }

    private fun scheduleFrameFlush() {
        synchronized(stateLock) {
            if (isClosed || flushJob?.isActive == true) return
            flushJob = scope.launch {
                if (frameFlushIntervalMs > 0L) {
                    delay(frameFlushIntervalMs)
                }
                flushFrameNow()
            }
        }
    }

    private fun captureAndPublishFrame(
        eng: GhosttyTerminalEngine,
        forceFull: Boolean,
        seqSnapshot: Long? = null,
    ) {
        val frame = captureWithLinks(eng, forceFull = forceFull) ?: return
        statePublisher.publishFrame(frame, seqSnapshot = seqSnapshot)
    }

    private fun flushFrameNow() {
        val (eng, seqSnapshot) =
            synchronized(stateLock) {
                if (isClosed) return
                flushJob = null
                val currentEngine = activeEngine ?: return
                currentEngine to appliedSeq
            }
        captureAndPublishFrame(eng, forceFull = false, seqSnapshot = seqSnapshot)
    }

    private fun handleSocketClosed(generation: Long, reason: String?, httpStatusCode: Int?) {
        val shouldRetry =
            synchronized(stateLock) {
                if (isClosed || generation != socketGeneration) return
                activeWebSocket = null
                isReplaying = false
                recordSocketCloseLocked(reason, httpStatusCode)
            }
        if (shouldRetry) {
            scheduleReconnect(generation)
        }
    }

    private fun recordSocketCloseLocked(reason: String?, httpStatusCode: Int?): Boolean {
        val outcome =
            resolveSocketCloseOutcome(
                PtySocketCloseInput(
                    currentState = uiState.value,
                    serverErrorReceived = serverErrorReceived,
                    shouldStayConnected = shouldStayConnected,
                    isInForeground = isInForeground,
                    reason = reason,
                    httpStatusCode = httpStatusCode,
                ),
            )
        completeSocketCloseOutcome(tabId, outcome, httpStatusCode, debugRecorder, statePublisher)
        return outcome.shouldRetry
    }

    private fun canReconnectLocked(expectedGeneration: Long): Boolean {
        val active = !isClosed && expectedGeneration == socketGeneration
        return active && shouldStayConnected && isInForeground
    }

    private fun scheduleReconnect(expectedGeneration: Long) {
        synchronized(stateLock) {
            if (!canReconnectLocked(expectedGeneration)) return
            reconnectJob?.cancel()
            val delayMs =
                (reconnectBaseDelayMs * (1 shl reconnectAttempt.coerceAtMost(4))).coerceAtMost(
                    reconnectMaxDelayMs,
                )
            reconnectAttempt++
            reconnectJob = scope.launch {
                delay(delayMs)
                val stillValid = synchronized(stateLock) { canReconnectLocked(expectedGeneration) }
                if (stillValid) {
                    connect()
                }
            }
        }
    }

    fun onForegroundChanged(inForeground: Boolean) {
        val shouldReconnect =
            synchronized(stateLock) {
                if (isClosed) return
                isInForeground = inForeground
                if (!inForeground) {
                    reconnectJob?.cancel()
                    reconnectJob = null
                    false
                } else {
                    val activeConn = uiState.value.connectionState
                    val needsSocket = shouldStayConnected && activeWebSocket == null
                    needsSocket &&
                        activeConn != PtyConnectionState.EXITED &&
                        activeConn != PtyConnectionState.CONNECTING &&
                        activeConn != PtyConnectionState.ERROR
                }
            }
        if (shouldReconnect) {
            connect()
        }
    }

    fun resize(
        cols: Int,
        rows: Int,
        cellWidthPx: Int = DEFAULT_CELL_WIDTH_PX,
        cellHeightPx: Int = DEFAULT_CELL_HEIGHT_PX,
    ) {
        val clampedCols = cols.coerceIn(MIN_COLS, MAX_COLS)
        val clampedRows = rows.coerceIn(MIN_ROWS, MAX_ROWS)
        val clampedCellW = cellWidthPx.coerceAtLeast(1)
        val clampedCellH = cellHeightPx.coerceAtLeast(1)
        val shouldDispatch =
            synchronized(stateLock) {
                if (isClosed) return
                desiredCellWidthPx = clampedCellW
                desiredCellHeightPx = clampedCellH
                if (desiredCols == clampedCols && desiredRows == clampedRows) {
                    return
                }
                desiredCols = clampedCols
                desiredRows = clampedRows
                activeEngine != null && !isReplaying
            }
        if (shouldDispatch) {
            commandScope.launch { applyPendingResizeOnBackground() }
        }
    }

    private fun applyPendingResizeOnBackground() {
        val action =
            synchronized(stateLock) {
                if (isClosed || isReplaying) return
                val eng = activeEngine ?: return
                val cols = desiredCols
                val rows = desiredRows
                val cellW = desiredCellWidthPx
                val cellH = desiredCellHeightPx
                val needsEngineResize = cols != engineCols || rows != engineRows
                val needsDaemonResize = cols != daemonCols || rows != daemonRows
                if (!needsEngineResize && !needsDaemonResize) return
                engineCols = cols
                engineRows = rows
                daemonCols = cols
                daemonRows = rows
                ResizeEngineAction(
                    engine = eng,
                    cols = cols,
                    rows = rows,
                    cellW = cellW,
                    cellH = cellH,
                    sendToDaemon = activeWebSocket != null,
                )
            }
        action.engine.resize(action.cols, action.rows, action.cellW, action.cellH)
        captureAndPublishFrame(action.engine, forceFull = true)
        if (action.sendToDaemon) {
            activeWebSocket?.send(
                encodeAgentsTermJson(PtyResizePayload(cols = action.cols, rows = action.rows)),
            )
        }
    }

    fun restart() {
        val (ws, cols, rows) =
            synchronized(stateLock) {
                if (isClosed) return
                val currentWs = activeWebSocket
                if (currentWs != null) {
                    pendingRestart = false
                    Triple(currentWs, desiredCols, desiredRows)
                } else {
                    pendingRestart = true
                    currentSessionId = null
                    appliedSeq = 0L
                    Triple(null, desiredCols, desiredRows)
                }
            }
        if (ws != null) {
            ws.send(encodeAgentsTermJson(PtyRestartPayload(cols = cols, rows = rows)))
        } else {
            connect()
        }
    }

    /** Sends raw bytes to the PTY; never logged or persisted. */
    fun sendRawBytes(bytes: ByteArray, snapToBottom: Boolean = true) =
        inputHandler.sendRawBytes(bytes, snapToBottom)

    /** Sends committed UTF-8 text from the IME (applying latched Ctrl/Alt if provided). */
    fun sendText(text: String, latchedMods: Int = GhosttyMods.NONE) =
        inputHandler.sendText(text, latchedMods)

    /** Encodes a physical key using Ghostty's mode-synchronized key encoder and writes to PTY. */
    fun sendKey(
        key: Int,
        mods: Int = GhosttyMods.NONE,
        utf8: String? = null,
        unshiftedCodepoint: Int = 0,
    ) = inputHandler.sendKey(key, mods, utf8, unshiftedCodepoint)

    /** Pastes clipboard text via Ghostty's paste API (bracketed paste + unsafe newline safety). */
    fun pasteText(text: String, allowUnsafe: Boolean = false): PtyPasteOutcome =
        inputHandler.pasteText(text, allowUnsafe)

    fun scrollLines(deltaLines: Int) {
        if (deltaLines == 0 || isClosed || activeEngine == null) return
        scrollRunner.enqueue(deltaLines)
    }

    fun scrollToBottom() {
        if (isClosed || activeEngine == null) return
        scrollRunner.scrollToBottom()
    }

    private inline fun mutateSelection(action: (GhosttyTerminalEngine) -> Boolean): Boolean {
        if (isClosed) return false
        val eng = activeEngine ?: return false
        val changed = action(eng)
        if (changed) {
            captureAndPublishFrame(eng, forceFull = false)
        }
        return changed
    }

    fun selectWord(col: Int, row: Int): Boolean = mutateSelection { it.selectWord(col, row) }

    fun selectLine(col: Int, row: Int): Boolean = mutateSelection { it.selectLine(col, row) }

    fun selectAll(): Boolean = mutateSelection { it.selectAll() }

    fun beginSelectionHandleDrag(isStartHandle: Boolean): Boolean =
        !isClosed && activeEngine?.beginSelectionHandleDrag(isStartHandle) == true

    fun extendSelection(col: Int, row: Int): Boolean = mutateSelection {
        it.extendSelection(col, row)
    }

    fun clearSelection() {
        mutateSelection { eng ->
            eng.clearSelection()
            true
        }
    }

    fun getSelectionText(): String? = if (isClosed) null else activeEngine?.getSelectionText()

    fun getViewportPlainText(): String =
        if (isClosed) {
            ""
        } else {
            activeEngine?.getViewportPlainText() ?: frameState.value?.toPlainText().orEmpty()
        }

    /**
     * Resolves a clickable `http://` or `https://` URL at viewport cell ([col], [row]), using a
     * lock-free fast path against the latest [TerminalFrame] when the cell has no OSC 8 hyperlink
     * and its logical line does not wrap off-screen, and falling back to native Ghostty inspection
     * otherwise.
     */
    fun resolveLinkAt(col: Int, row: Int): String? =
        if (isClosed) null else resolveTerminalLink(frameState.value, activeEngine, col, row)

    override fun close() {
        val socketToClose: WebSocket?
        val engineToClose: GhosttyTerminalEngine?
        synchronized(stateLock) {
            if (isClosed) return
            isClosed = true
            shouldStayConnected = false
            pendingRestart = false
            isReplaying = false
            socketGeneration++
            reconnectJob?.cancel()
            reconnectJob = null
            flushJob?.cancel()
            flushJob = null
            socketToClose = activeWebSocket
            activeWebSocket = null
            engineToClose = activeEngine
            activeEngine = null
        }
        scope.cancel()
        commandScope.cancel()
        engineToClose?.close()
        socketToClose?.close(1000, "Tab closed")
    }

    companion object {
        const val SEQ_HEADER_BYTES = 8
        const val DEFAULT_COLS = 80
        const val DEFAULT_ROWS = 24
        const val MIN_COLS = 10
        const val MAX_COLS = 512
        const val MIN_ROWS = 4
        const val MAX_ROWS = 256
        private const val DEFAULT_CELL_WIDTH_PX = 10
        private const val DEFAULT_CELL_HEIGHT_PX = 20
        private const val DEFAULT_FRAME_FLUSH_MS = 16L
        private const val DEFAULT_RECONNECT_BASE_MS = 1_500L
        private const val DEFAULT_RECONNECT_MAX_MS = 15_000L
    }
}

private const val HTTP_BAD_REQUEST = 400
private const val HTTP_NOT_FOUND = 404
private const val VT_WRITE_CHUNK_BYTES = 16 * 1024

private class PtyUserInputHandler(
    private val commandScope: CoroutineScope,
    private val isClosed: () -> Boolean,
    private val webSocketProvider: () -> WebSocket?,
    private val engineProvider: () -> GhosttyTerminalEngine?,
    private val ensureEngine: () -> GhosttyTerminalEngine?,
    private val statePublisher: PtyStatePublisher,
    private val onScrollToBottom: () -> Unit,
) {
    fun sendRawBytes(bytes: ByteArray, snapToBottom: Boolean) {
        if (bytes.isEmpty() || isClosed()) return
        webSocketProvider()?.send(bytes.toByteString())
        if (!snapToBottom) return
        val curFrame = statePublisher.frameState.value ?: return
        if (curFrame.selection == null && curFrame.scrollbar.isAtBottom) return
        if (curFrame.selection != null) {
            engineProvider()?.clearSelection()
            statePublisher.clearSelection(curFrame)
        }
        if (!curFrame.scrollbar.isAtBottom) {
            onScrollToBottom()
        }
    }

    fun sendText(text: String, latchedMods: Int) {
        if (text.isEmpty() || isClosed()) return
        if (latchedMods != GhosttyMods.NONE && text.length == 1) {
            val ch = text[0]
            val key = GhosttyKey.fromAsciiChar(ch)
            if (key != GhosttyKey.UNIDENTIFIED) {
                sendKey(
                    key = key,
                    mods = latchedMods,
                    utf8 = text,
                    unshiftedCodepoint = ch.lowercaseChar().code,
                )
                return
            }
        }
        sendRawBytes(text.encodeToByteArray(), snapToBottom = true)
    }

    fun sendKey(key: Int, mods: Int, utf8: String?, unshiftedCodepoint: Int) {
        if (isClosed()) return
        val curFrame = statePublisher.frameState.value
        if (curFrame?.selection != null) {
            engineProvider()?.clearSelection()
            statePublisher.clearSelection(curFrame)
        }
        commandScope.launch {
            if (isClosed()) return@launch
            val eng = ensureEngine() ?: return@launch
            val encoded =
                eng.encodeKey(
                    key = key,
                    mods = mods,
                    action = GhosttyKeyAction.PRESS,
                    utf8 = utf8,
                    unshiftedCodepoint = unshiftedCodepoint,
                )
            if (encoded != null && encoded.isNotEmpty()) {
                sendRawBytes(encoded, snapToBottom = true)
            }
        }
    }

    fun pasteText(text: String, allowUnsafe: Boolean): PtyPasteOutcome {
        if (text.isEmpty() || isClosed()) return PtyPasteOutcome.Empty
        val eng = engineProvider() ?: ensureEngine() ?: return PtyPasteOutcome.Empty
        val encoded = eng.encodePaste(text, allowUnsafe = allowUnsafe)
        if (encoded == null) {
            return if (!allowUnsafe) PtyPasteOutcome.NeedsConfirmation(text)
            else PtyPasteOutcome.Empty
        }
        sendRawBytes(encoded, snapToBottom = true)
        return PtyPasteOutcome.Sent
    }
}

private class PtyStatePublisher {
    private val _uiState = MutableStateFlow(PtyTabUiState())
    val uiState: StateFlow<PtyTabUiState> = _uiState.asStateFlow()

    private val _frameState = MutableStateFlow<TerminalFrame?>(null)
    val frameState: StateFlow<TerminalFrame?> = _frameState.asStateFlow()

    private val _chromeState = MutableStateFlow(PtyTabChromeState())
    val chromeState: StateFlow<PtyTabChromeState> = _chromeState.asStateFlow()

    fun update(transform: (PtyTabUiState) -> PtyTabUiState) {
        var nextState = _uiState.value
        _uiState.update { cur ->
            val updated = transform(cur)
            nextState = updated
            updated
        }
        updatedChromeIfChanged(_chromeState.value, nextState)?.let { _chromeState.value = it }
    }

    fun publishFrameOnly(frame: TerminalFrame) {
        val prev = _frameState.value
        if (prev == null || frame.revision >= prev.revision) {
            _frameState.value = frame
        }
    }

    fun publishFrame(frame: TerminalFrame, seqSnapshot: Long? = null) {
        publishFrameOnly(frame)
        update { cur -> cur.withFrameIfNewer(frame, seqSnapshot) }
    }

    fun clearSelection(curFrame: TerminalFrame) {
        _frameState.value = curFrame.copy(selection = null)
        update { cur ->
            if (cur.frame?.selection != null) {
                cur.copy(frame = cur.frame.copy(selection = null))
            } else {
                cur
            }
        }
    }
}

private fun createPtySocketListener(
    socketClosed: AtomicBoolean,
    onOpen: (WebSocket) -> Unit,
    onText: (WebSocket, String) -> Unit,
    onBinary: (WebSocket, ByteString) -> Unit,
    onClosed: (reason: String?, httpStatusCode: Int?) -> Unit,
): WebSocketListener =
    object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            onOpen(webSocket)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            onText(webSocket, text)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            onBinary(webSocket, bytes)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            if (socketClosed.compareAndSet(false, true)) {
                onClosed(reason.ifBlank { null }, null)
            }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (socketClosed.compareAndSet(false, true)) {
                onClosed(reason.ifBlank { null }, null)
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (socketClosed.compareAndSet(false, true)) {
                val reason =
                    response?.let { "HTTP ${it.code}: ${it.message}" }
                        ?: t.message
                        ?: "Terminal connection lost"
                onClosed(reason, response?.code)
            }
        }
    }

private class CoalescedScrollRunner(
    private val scope: CoroutineScope,
    private val isClosed: () -> Boolean,
    private val engineProvider: () -> GhosttyTerminalEngine?,
    private val onCaptured: (GhosttyTerminalEngine) -> Unit,
) {
    private val pendingDelta = AtomicInteger(0)
    private val drainScheduled = AtomicBoolean(false)

    fun enqueue(deltaLines: Int) {
        pendingDelta.addAndGet(deltaLines)
        if (drainScheduled.compareAndSet(false, true)) {
            scope.launch { drain() }
        }
    }

    fun scrollToBottom() {
        pendingDelta.set(0)
        scope.launch {
            if (isClosed()) return@launch
            val eng = engineProvider() ?: return@launch
            eng.scrollViewportBottom()
            onCaptured(eng)
        }
    }

    private fun drain() {
        try {
            while (!isClosed()) {
                val delta = pendingDelta.getAndSet(0)
                if (delta == 0) break
                val eng = engineProvider() ?: break
                eng.scrollViewportDelta(delta)
                onCaptured(eng)
            }
        } finally {
            drainScheduled.set(false)
            if (
                !isClosed() && pendingDelta.get() != 0 && drainScheduled.compareAndSet(false, true)
            ) {
                scope.launch { drain() }
            }
        }
    }
}

private fun resolveTerminalLink(
    frame: TerminalFrame?,
    engine: GhosttyTerminalEngine?,
    col: Int,
    row: Int,
): String? {
    if (frame != null && row in frame.grid.indices) {
        val rowObj = frame.grid[row]
        val hasOsc8 = col in 0 until rowObj.cellCount && rowObj.hasHyperlinkAt(col)
        if (!hasOsc8 && !TerminalLinkDetector.logicalLineWrapsOffscreen(frame.grid, row)) {
            val links = frame.detectedLinks ?: TerminalLinkDetector.detectLinks(frame)
            return TerminalLinkDetector.findLinkAt(links, col, row)?.url
        }
    }
    val eng = engine ?: return null
    val osc8 = eng.getHyperlinkUri(col, row)
    if (osc8 != null && TerminalLinkDetector.isSafeTerminalLinkUrl(osc8)) return osc8
    val line = eng.getLogicalLineAtViewport(col, row) ?: return null
    return TerminalLinkDetector.extractUrlAtCharOffset(line.text, line.charOffset)
}

private fun captureWithLinks(
    eng: GhosttyTerminalEngine,
    forceFull: Boolean,
): TerminalFrame? {
    val frame = eng.captureFrame(forceFull = forceFull) ?: return null
    val links = TerminalLinkDetector.detectLinks(frame)
    return frame.copy(detectedLinks = links)
}

private fun writeVtChunked(
    engine: GhosttyTerminalEngine,
    data: ByteArray,
    offset: Int,
    length: Int,
    suppressReplies: Boolean,
): List<ByteArray>? {
    var remaining = length
    var cursor = offset
    var replies: ArrayList<ByteArray>? = null
    while (remaining > 0) {
        val slice = remaining.coerceAtMost(VT_WRITE_CHUNK_BYTES)
        val reply = engine.writeVt(data, cursor, slice, suppressReplies = suppressReplies)
        if (reply != null && reply.isNotEmpty()) {
            (replies ?: ArrayList<ByteArray>(1).also { replies = it }).add(reply)
        }
        cursor += slice
        remaining -= slice
    }
    return replies
}

private fun completeReadyAction(
    tabId: String,
    action: ReadyEngineAction,
    msg: PtyServerControlMessage,
    debugRecorder: DebugRecorder?,
    statePublisher: PtyStatePublisher,
) {
    if (action.isColdReset) {
        action.engine.reset()
        action.engine.setThemeColors(action.palette)
    }
    if (action.needsResize) {
        val g = action.geometry
        action.engine.resize(g.cols, g.rows, g.cellW, g.cellH)
    }
    debugRecorder?.record(
        category = "pty",
        event = "pty_ready",
        detail =
            "tab=$tabId cols=${action.geometry.cols} rows=${action.geometry.rows} " +
                "replayFrom=${action.replayFrom} truncated=${msg.truncated} running=${msg.running}",
    )
    val nextConnState = if (msg.running) PtyConnectionState.CONNECTED else PtyConnectionState.EXITED
    statePublisher.update {
        it.copy(
            connectionState = nextConnState,
            isReplaying = true,
            exitCode = if (msg.running) null else msg.exitCode,
            exitSignal = if (msg.running) null else msg.signal,
            errorMessage = null,
            appliedSeq = action.seqSnapshot,
            sessionId = action.sessionId,
        )
    }
}

private fun completeReplayEndAction(
    action: ReplayEndAction,
    socket: WebSocket,
    statePublisher: PtyStatePublisher,
) {
    action.resizeTarget?.let { (c, r) ->
        action.engine.resize(c, r, action.cellW, action.cellH)
    }
    val fullFrame = captureWithLinks(action.engine, forceFull = true)
    if (fullFrame != null) {
        statePublisher.publishFrameOnly(fullFrame)
    }
    statePublisher.update { cur ->
        cur.withFrameIfNewer(fullFrame)
            .copy(
                isReplaying = false,
                appliedSeq = action.seqSnapshot,
            )
    }
    action.resizeTarget?.let { (c, r) ->
        socket.send(encodeAgentsTermJson(PtyResizePayload(cols = c, rows = r)))
    }
}

private fun completeExitAction(
    tabId: String,
    eng: GhosttyTerminalEngine,
    msg: PtyServerControlMessage,
    debugRecorder: DebugRecorder?,
    statePublisher: PtyStatePublisher,
) {
    val frame = captureWithLinks(eng, forceFull = false)
    if (frame != null) {
        statePublisher.publishFrameOnly(frame)
    }
    debugRecorder?.record(
        category = "pty",
        event = "pty_exit",
        detail = "tab=$tabId exitCode=${msg.exitCode} signal=${msg.signal}",
    )
    statePublisher.update { cur ->
        cur.withFrameIfNewer(frame)
            .copy(
                connectionState = PtyConnectionState.EXITED,
                exitCode = msg.exitCode,
                exitSignal = msg.signal,
            )
    }
}

private fun completeErrorAction(
    tabId: String,
    msg: PtyServerControlMessage,
    debugRecorder: DebugRecorder?,
    statePublisher: PtyStatePublisher,
) {
    val errText = msg.error ?: "PTY error"
    debugRecorder?.record(
        category = "error",
        event = "pty_error",
        detail = "tab=$tabId $errText",
    )
    statePublisher.update {
        it.copy(
            connectionState = PtyConnectionState.ERROR,
            errorMessage = errText,
        )
    }
}

private fun completeSocketCloseOutcome(
    tabId: String,
    outcome: PtySocketCloseOutcome,
    httpStatusCode: Int?,
    debugRecorder: DebugRecorder?,
    statePublisher: PtyStatePublisher,
) {
    statePublisher.update { cur ->
        cur.copy(
            connectionState = outcome.nextState,
            isReplaying = false,
            errorMessage = outcome.errorMessage,
        )
    }
    debugRecorder?.record(
        category = "pty",
        event = "pty_closed",
        detail = "tab=$tabId retry=${outcome.shouldRetry} status=${httpStatusCode ?: 0}",
    )
}

private fun updatedChromeIfChanged(
    cur: PtyTabChromeState,
    state: PtyTabUiState,
): PtyTabChromeState? {
    val f = state.frame
    val nextBg = f?.defaultBgArgb
    val nextHasSel = f?.selection != null
    val nextShowScroll = f != null && !f.isAlternateScreen && !f.scrollbar.isAtBottom
    val nextPassword = f?.cursor?.passwordInput == true
    val unchanged =
        cur.connectionState == state.connectionState &&
            cur.title == state.title &&
            cur.exitCode == state.exitCode &&
            cur.exitSignal == state.exitSignal &&
            cur.errorMessage == state.errorMessage &&
            cur.isReplaying == state.isReplaying &&
            cur.sessionId == state.sessionId &&
            cur.defaultBgArgb == nextBg &&
            cur.hasSelection == nextHasSel &&
            cur.showScrollToBottom == nextShowScroll &&
            cur.isPasswordInput == nextPassword
    if (unchanged) return null
    return PtyTabChromeState(
        connectionState = state.connectionState,
        title = state.title,
        exitCode = state.exitCode,
        exitSignal = state.exitSignal,
        errorMessage = state.errorMessage,
        isReplaying = state.isReplaying,
        sessionId = state.sessionId,
        defaultBgArgb = nextBg,
        hasSelection = nextHasSel,
        showScrollToBottom = nextShowScroll,
        isPasswordInput = nextPassword,
    )
}

private data class PtyConnectParams(
    val config: ConnectionConfig,
    val generation: Long,
    val afterSeq: Long,
    val sessionId: String?,
    val cols: Int,
    val rows: Int,
    val previousSocket: WebSocket?,
)

private class TerminalGridGeometry(
    val cols: Int,
    val rows: Int,
    val cellW: Int,
    val cellH: Int,
)

private class ReadyEngineAction(
    val engine: GhosttyTerminalEngine,
    val isColdReset: Boolean,
    val needsResize: Boolean,
    val palette: TerminalThemePalette,
    val geometry: TerminalGridGeometry,
    val replayFrom: Long,
    val seqSnapshot: Long,
    val sessionId: String?,
)

private class ReplayEndAction(
    val engine: GhosttyTerminalEngine,
    val resizeTarget: Pair<Int, Int>?,
    val cellW: Int,
    val cellH: Int,
    val seqSnapshot: Long,
)

private class BinaryWritePlan(
    val engine: GhosttyTerminalEngine,
    val offset: Int,
    val count: Int,
    val replaying: Boolean,
)

private class ResizeEngineAction(
    val engine: GhosttyTerminalEngine,
    val cols: Int,
    val rows: Int,
    val cellW: Int,
    val cellH: Int,
    val sendToDaemon: Boolean,
)

private data class PtySocketCloseInput(
    val currentState: PtyTabUiState,
    val serverErrorReceived: Boolean,
    val shouldStayConnected: Boolean,
    val isInForeground: Boolean,
    val reason: String?,
    val httpStatusCode: Int?,
)

private data class PtySocketCloseOutcome(
    val nextState: PtyConnectionState,
    val errorMessage: String?,
    val shouldRetry: Boolean,
)

private fun PtyTabUiState.asOfflineConnected(): PtyTabUiState =
    if (connectionState == PtyConnectionState.CONNECTED && !isReplaying && errorMessage == null) {
        this
    } else {
        copy(
            connectionState = PtyConnectionState.CONNECTED,
            isReplaying = false,
            errorMessage = null,
        )
    }

private fun PtyTabUiState.withFrameIfNewer(
    nextFrame: TerminalFrame?,
    seqSnapshot: Long? = null,
): PtyTabUiState {
    if (nextFrame == null) return this
    if (frame != null && nextFrame.revision < frame.revision) return this
    return copy(
        frame = nextFrame,
        title = nextFrame.title ?: title,
        appliedSeq = seqSnapshot ?: appliedSeq,
    )
}

private fun resolveSocketCloseOutcome(input: PtySocketCloseInput): PtySocketCloseOutcome {
    val isAuth = isAuthStatusCode(input.httpStatusCode)
    val isNonRetryableHttp =
        isAuth || input.httpStatusCode == HTTP_BAD_REQUEST || input.httpStatusCode == HTTP_NOT_FOUND
    val exited = input.currentState.connectionState == PtyConnectionState.EXITED
    val alreadyError =
        input.serverErrorReceived || input.currentState.connectionState == PtyConnectionState.ERROR
    val retry =
        input.shouldStayConnected &&
            input.isInForeground &&
            !isNonRetryableHttp &&
            !exited &&
            !alreadyError
    val nextState =
        when {
            exited -> PtyConnectionState.EXITED
            alreadyError -> PtyConnectionState.ERROR
            !input.shouldStayConnected -> PtyConnectionState.IDLE
            isNonRetryableHttp -> PtyConnectionState.ERROR
            retry -> PtyConnectionState.RECONNECTING
            else -> PtyConnectionState.IDLE
        }
    val errorMessage =
        resolveSocketCloseErrorMessage(
            nextState = nextState,
            alreadyError = alreadyError,
            existingMessage = input.currentState.errorMessage,
            isAuth = isAuth,
            reason = input.reason,
        )
    return PtySocketCloseOutcome(
        nextState = nextState,
        errorMessage = errorMessage,
        shouldRetry = retry,
    )
}

private fun resolveSocketCloseErrorMessage(
    nextState: PtyConnectionState,
    alreadyError: Boolean,
    existingMessage: String?,
    isAuth: Boolean,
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

        PtyConnectionState.RECONNECTING -> reason

        else -> null
    }

/** Manages live [PtyTabSession] instances across tab switches and configuration changes. */
class PtySessionManager(
    private val socketClient: PtySocketClient = OkHttpPtySocketClient(),
    private val debugRecorder: DebugRecorder? = null,
) {
    private val lock = Any()
    private val sessions = LinkedHashMap<String, PtyTabSession>()
    private var inForeground = true
    private var lastEndpoint: Pair<String, Int>? = null

    private fun endpointOf(config: ConnectionConfig): Pair<String, Int>? =
        config.host.trim().takeIf { it.isNotEmpty() }?.let { it to config.port }

    fun observeWorkspace(scope: CoroutineScope, chromeState: StateFlow<WorkspaceChromeState>) {
        scope.launch {
            chromeState
                .map { ws ->
                    Triple(
                        ws.config,
                        ws.connectionState == ConnectionState.CONNECTED,
                        ws.tabs.filter { it.isPtyShell }.map { it.id }.toSet(),
                    )
                }
                .distinctUntilChanged()
                .collect { (cfg, connected, openPtyIds) ->
                    updateConfig(cfg)
                    if (connected) {
                        pruneClosedTabs(openPtyIds)
                    }
                }
        }
    }

    fun getOrCreate(
        tabId: String,
        config: ConnectionConfig,
        palette: TerminalThemePalette,
    ): PtyTabSession {
        val nextEndpoint = endpointOf(config)
        var toClose: List<PtyTabSession> = emptyList()
        val session =
            synchronized(lock) {
                val prev = lastEndpoint
                if (prev != null && nextEndpoint != null && prev != nextEndpoint) {
                    lastEndpoint = nextEndpoint
                    toClose = sessions.values.toList()
                    sessions.clear()
                } else if (nextEndpoint != null) {
                    lastEndpoint = nextEndpoint
                }
                val existing = sessions[tabId]
                if (existing != null) {
                    existing.updateConfig(config)
                    existing.updatePalette(palette)
                    existing
                } else {
                    val created =
                        PtyTabSession(
                            tabId = tabId,
                            initialConfig = config,
                            initialPalette = palette,
                            socketClient = socketClient,
                            debugRecorder = debugRecorder,
                        )
                    created.onForegroundChanged(inForeground)
                    sessions[tabId] = created
                    created
                }
            }
        for (stale in toClose) {
            stale.close()
        }
        return session
    }

    fun updateConfig(config: ConnectionConfig) {
        val nextEndpoint = endpointOf(config)
        val toClose: List<PtyTabSession>
        val toUpdate: List<PtyTabSession>
        synchronized(lock) {
            val prev = lastEndpoint
            if (prev != null && nextEndpoint != null && prev != nextEndpoint) {
                lastEndpoint = nextEndpoint
                toClose = sessions.values.toList()
                sessions.clear()
                toUpdate = emptyList()
            } else {
                if (nextEndpoint != null) {
                    lastEndpoint = nextEndpoint
                }
                toClose = emptyList()
                toUpdate = sessions.values.toList()
            }
        }
        for (session in toClose) {
            session.close()
        }
        for (session in toUpdate) {
            session.updateConfig(config)
        }
    }

    fun updatePalette(palette: TerminalThemePalette) {
        val list = synchronized(lock) { sessions.values.toList() }
        for (session in list) {
            session.updatePalette(palette)
        }
    }

    fun onForegroundChanged(isForeground: Boolean) {
        val list =
            synchronized(lock) {
                inForeground = isForeground
                sessions.values.toList()
            }
        for (session in list) {
            session.onForegroundChanged(isForeground)
        }
    }

    fun remove(tabId: String) {
        val removed = synchronized(lock) { sessions.remove(tabId) }
        removed?.close()
    }

    fun pruneClosedTabs(openPtyTabIds: Set<String>) {
        val stale =
            synchronized(lock) {
                val ids = sessions.keys.filter { it !in openPtyTabIds }
                ids.mapNotNull { sessions.remove(it) }
            }
        for (session in stale) {
            session.close()
        }
    }

    internal val sessionCount: Int
        get() = synchronized(lock) { sessions.size }

    fun closeAll() {
        val all =
            synchronized(lock) {
                lastEndpoint = null
                val copy = sessions.values.toList()
                sessions.clear()
                copy
            }
        for (session in all) {
            session.close()
        }
    }
}
