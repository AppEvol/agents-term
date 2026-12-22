package com.appevol.agentsterm.terminal

import androidx.compose.runtime.Immutable
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.PtyClientCommand
import com.appevol.agentsterm.data.PtyScrollbarTelemetry
import com.appevol.agentsterm.data.PtyServerControl
import com.appevol.agentsterm.data.PtySessionTelemetry
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.data.debug.DebugRecorder
import com.appevol.agentsterm.data.decodePtyServerControl
import com.appevol.agentsterm.data.encodeAgentsTermJson
import com.appevol.agentsterm.data.isPtyShell
import com.appevol.agentsterm.terminal.model.GhosttyMods
import com.appevol.agentsterm.terminal.model.TerminalFrame
import com.appevol.agentsterm.terminal.model.TerminalThemePalette
import com.appevol.agentsterm.trace.REQUEST_ID_HEADER
import com.appevol.agentsterm.trace.generateRequestId
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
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
    val client: OkHttpClient = defaultClient(),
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
        val reqBuilder = Request.Builder().url(url).header(REQUEST_ID_HEADER, generateRequestId())
        if (request.config.token.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${request.config.token.trim()}")
        }
        return client.newWebSocket(reqBuilder.build(), listener)
    }

    companion object {
        internal const val PING_INTERVAL_SECONDS = 25L

        fun defaultClient(baseClient: OkHttpClient? = null): OkHttpClient =
            (baseClient?.newBuilder() ?: OkHttpClient.Builder())
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .pingInterval(PING_INTERVAL_SECONDS, TimeUnit.SECONDS)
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
// Existing stateful PTY session manager tracked for :app modularization (#450).
@Suppress("LargeClass")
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
    private val inactiveDisconnectDelayMs: Long = DEFAULT_INACTIVE_DISCONNECT_DELAY_MS,
    private val backgroundDisconnectDelayMs: Long = DEFAULT_BACKGROUND_DISCONNECT_DELAY_MS,
    private val handshakeTimeoutMs: Long = DEFAULT_HANDSHAKE_TIMEOUT_MS,
    private val randomUnit: () -> Double = { Random.nextDouble() },
    private val clockMs: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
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
    private var graceDisconnectJob: Job? = null
    private var graceDisconnectReason: String? = null
    private var handshakeWatchdogJob: Job? = null
    private var flushJob: Job? = null
    private var reconnectAttempt = 0
    private var shouldStayConnected = false
    private var isInForeground = true
    private var isTabVisible = true
    private var isOnline = true
    private var readyReceived = false
    private var handshakeComplete = false
    private var handshakeTimeoutAttempts = 0
    private var handshakeLastProgressMs = 0L
    private var pendingRestart = false
    private var serverErrorReceived = false

    private var currentSessionId: String? = null
    private var appliedSeq = 0L
    private var isReplaying = false

    private val statePublisher = PtyStatePublisher()
    val uiState: StateFlow<PtyTabUiState> = statePublisher.uiState
    val frameState: StateFlow<TerminalFrame?> = statePublisher.frameState
    val chromeState: StateFlow<PtyTabChromeState> = statePublisher.chromeState

    /** Returns strictly metadata-only session telemetry (zero terminal grid text or raw bytes). */
    fun snapshotTelemetry(): PtySessionTelemetry {
        val state = uiState.value
        val frame = state.frame
        return PtySessionTelemetry(
            connectionState = state.connectionState.name,
            cols = frame?.cols ?: 0,
            rows = frame?.rows ?: 0,
            isAlternateScreen = frame?.isAlternateScreen == true,
            isReplaying = state.isReplaying,
            exitCode = state.exitCode,
            exitSignal = state.exitSignal,
            isPasswordInput = frame?.cursor?.passwordInput == true,
            scrollbar =
                frame?.scrollbar?.let {
                    PtyScrollbarTelemetry(offset = it.offset, len = it.len, total = it.total)
                },
            appliedSeq = state.appliedSeq,
        )
    }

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
                    newConfig.isValid && canAutoConnectLocked()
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
                    uiState.value.connectionState != PtyConnectionState.CONNECTING &&
                    canAutoConnectLocked()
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
                        armHandshakeWatchdogLocked(params.generation)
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
            readyReceived = false
            handshakeComplete = false
            serverErrorReceived = false
            ensureEngineLocked()
            cancelLifecycleTimersLocked()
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
                if (pendingRestart) {
                    pendingRestart = false
                    PtyClientCommand.Restart(cols = desiredCols, rows = desiredRows)
                } else {
                    null
                }
            }
        if (restartPayload != null) {
            webSocket.send(encodeAgentsTermJson(restartPayload))
        }
    }

    private fun handleTextFrame(generation: Long, socket: WebSocket, raw: String) {
        val msg = runCatching { decodePtyServerControl(raw) }.getOrNull() ?: return
        when (msg) {
            is PtyServerControl.Ready -> handleReady(generation, socket, msg)
            is PtyServerControl.ReplayEnd -> handleReplayEnd(generation, socket, msg)
            is PtyServerControl.Exit -> handleExit(generation, socket, msg)
            is PtyServerControl.Error -> handleError(generation, socket, msg)
            is PtyServerControl.Unknown -> Unit
        }
    }

    private fun handleReady(generation: Long, socket: WebSocket, msg: PtyServerControl.Ready) {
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
        msg: PtyServerControl.Ready,
    ): ReadyEngineAction? {
        if (isClosed || generation != socketGeneration) return null
        if (activeWebSocket == null) activeWebSocket = socket
        readyReceived = true
        reconnectAttempt = 0
        onHandshakeProgressLocked(generation)
        val eng = ensureEngineLocked()
        val serverCols = msg.cols.coerceIn(MIN_COLS, MAX_COLS)
        val serverRows = msg.rows.coerceIn(MIN_ROWS, MAX_ROWS)
        val replayFrom = msg.replayFrom
        val sessionChanged = msg.sessionId != currentSessionId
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

    private fun handleReplayEnd(
        generation: Long,
        socket: WebSocket,
        msg: PtyServerControl.ReplayEnd,
    ) {
        val action =
            synchronized(stateLock) {
                if (isClosed || generation != socketGeneration) return
                if (activeWebSocket == null) activeWebSocket = socket
                val eng = ensureEngineLocked()
                isReplaying = false
                handshakeComplete = true
                handshakeTimeoutAttempts = 0
                cancelHandshakeWatchdogLocked()
                if (msg.seq > appliedSeq) appliedSeq = msg.seq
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

    private fun handleExit(generation: Long, socket: WebSocket, msg: PtyServerControl.Exit) {
        val eng =
            synchronized(stateLock) {
                if (isClosed || generation != socketGeneration) return
                if (activeWebSocket == null) activeWebSocket = socket
                readyReceived = true
                handshakeComplete = true
                handshakeTimeoutAttempts = 0
                cancelHandshakeWatchdogLocked()
                ensureEngineLocked()
            }
        completeExitAction(tabId, eng, msg, debugRecorder, statePublisher)
    }

    private fun handleError(generation: Long, socket: WebSocket, msg: PtyServerControl.Error) {
        synchronized(stateLock) {
            if (isClosed || generation != socketGeneration) return
            if (activeWebSocket == null) activeWebSocket = socket
            handshakeComplete = true
            handshakeTimeoutAttempts = 0
            cancelHandshakeWatchdogLocked()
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
        if (isClosed || generation != socketGeneration) return null
        if (activeWebSocket == null) activeWebSocket = socket
        onHandshakeProgressLocked(generation)
        if (endSeq <= appliedSeq) return null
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
                readyReceived = false
                handshakeComplete = false
                cancelHandshakeWatchdogLocked()
                cancelGraceDisconnectLocked()
                recordSocketCloseLocked(reason, httpStatusCode)
            }
        if (shouldRetry) {
            scheduleReconnect(generation)
        }
    }

    private fun recordSocketCloseLocked(reason: String?, httpStatusCode: Int?): Boolean {
        val outcome =
            resolvePtyCloseOutcome(
                currentState = uiState.value,
                serverErrorReceived = serverErrorReceived,
                shouldStayConnected = shouldStayConnected,
                isActive = isInForeground && isTabVisible,
                isOnline = isEffectiveOnlineLocked(),
                reason = reason,
                httpStatusCode = httpStatusCode,
            )
        completeSocketCloseOutcome(tabId, outcome, httpStatusCode, debugRecorder, statePublisher)
        return outcome.shouldRetry
    }

    private fun isEffectiveOnlineLocked(): Boolean = isOnline || isLoopbackHost(config.host)

    private fun isWantedActiveLocked(): Boolean =
        !isClosed &&
            shouldStayConnected &&
            isInForeground &&
            isTabVisible &&
            isEffectiveOnlineLocked()

    private fun canAutoConnectLocked(): Boolean {
        val conn = uiState.value.connectionState
        return isWantedActiveLocked() &&
            conn != PtyConnectionState.EXITED &&
            conn != PtyConnectionState.ERROR
    }

    private fun canReconnectLocked(expectedGeneration: Long): Boolean =
        expectedGeneration == socketGeneration && isWantedActiveLocked()

    private fun cancelHandshakeWatchdogLocked() {
        handshakeWatchdogJob?.cancel()
        handshakeWatchdogJob = null
    }

    private fun cancelGraceDisconnectLocked() {
        graceDisconnectJob?.cancel()
        graceDisconnectJob = null
        graceDisconnectReason = null
    }

    private fun cancelLifecycleTimersLocked() {
        reconnectJob?.cancel()
        reconnectJob = null
        cancelHandshakeWatchdogLocked()
        cancelGraceDisconnectLocked()
    }

    private fun onHandshakeProgressLocked(expectedGeneration: Long) {
        if (expectedGeneration == socketGeneration && !handshakeComplete) {
            handshakeLastProgressMs = clockMs()
        }
    }

    private fun armHandshakeWatchdogLocked(expectedGeneration: Long) {
        cancelHandshakeWatchdogLocked()
        val timeoutMs = computePtyWatchdogTimeoutMs(handshakeTimeoutMs, handshakeTimeoutAttempts)
        if (timeoutMs <= 0L || handshakeComplete || !isWantedActiveLocked()) return
        handshakeLastProgressMs = clockMs()
        handshakeWatchdogJob = scope.launch { runHandshakeWatchdog(expectedGeneration, timeoutMs) }
    }

    private suspend fun runHandshakeWatchdog(expectedGeneration: Long, timeoutMs: Long) {
        while (true) {
            val remainingMs =
                synchronized(stateLock) {
                    if (
                        expectedGeneration != socketGeneration ||
                            handshakeComplete ||
                            !isWantedActiveLocked()
                    ) {
                        return
                    }
                    val elapsed = (clockMs() - handshakeLastProgressMs).coerceAtLeast(0L)
                    timeoutMs - elapsed
                }
            if (remainingMs <= 0L) {
                onHandshakeTimeout(expectedGeneration, timeoutMs)
                return
            }
            delay(remainingMs)
        }
    }

    private fun onHandshakeTimeout(expectedGeneration: Long, timeoutMs: Long) {
        val stalledSocket: WebSocket?
        val shouldRetry: Boolean
        synchronized(stateLock) {
            if (
                expectedGeneration != socketGeneration ||
                    handshakeComplete ||
                    !isWantedActiveLocked()
            ) {
                return
            }
            handshakeWatchdogJob = null
            stalledSocket = activeWebSocket
            activeWebSocket = null
            isReplaying = false
            readyReceived = false
            handshakeComplete = false
            handshakeTimeoutAttempts++
            socketGeneration++
            val retryGen = socketGeneration
            val conn = uiState.value.connectionState
            shouldRetry = conn != PtyConnectionState.EXITED && conn != PtyConnectionState.ERROR
            if (shouldRetry) {
                statePublisher.update { cur ->
                    cur.copy(
                        connectionState = PtyConnectionState.RECONNECTING,
                        isReplaying = false,
                        errorMessage = "Terminal handshake timed out",
                    )
                }
                scheduleReconnectLocked(retryGen)
            }
        }
        debugRecorder?.record(
            category = "pty",
            event = "pty_handshake_timeout",
            detail = "tab=$tabId timeoutMs=$timeoutMs retry=$shouldRetry",
        )
        stalledSocket?.cancel()
    }

    private fun scheduleReconnect(expectedGeneration: Long) {
        synchronized(stateLock) {
            scheduleReconnectLocked(expectedGeneration)
        }
    }

    private fun scheduleReconnectLocked(expectedGeneration: Long) {
        if (!canReconnectLocked(expectedGeneration)) return
        reconnectJob?.cancel()
        val delayMs =
            computePtyReconnectDelayMs(
                attempt = reconnectAttempt,
                baseDelayMs = reconnectBaseDelayMs,
                maxDelayMs = reconnectMaxDelayMs,
                randomUnit = randomUnit,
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

    private fun disconnectGracefullyLocked(reason: String): WebSocket? {
        val socketToClose = activeWebSocket
        activeWebSocket = null
        isReplaying = false
        readyReceived = false
        handshakeComplete = false
        handshakeTimeoutAttempts = 0
        reconnectAttempt = 0
        socketGeneration++
        cancelLifecycleTimersLocked()
        statePublisher.update { cur ->
            val nextState =
                if (
                    cur.connectionState == PtyConnectionState.EXITED ||
                        cur.connectionState == PtyConnectionState.ERROR
                ) {
                    cur.connectionState
                } else {
                    PtyConnectionState.IDLE
                }
            cur.copy(
                connectionState = nextState,
                isReplaying = false,
                errorMessage =
                    if (nextState == PtyConnectionState.ERROR) cur.errorMessage else null,
            )
        }
        return socketToClose.also {
            if (it != null) {
                debugRecorder?.record(
                    category = "pty",
                    event = "pty_paused",
                    detail = "tab=$tabId reason=$reason",
                )
            }
        }
    }

    private fun scheduleGraceDisconnectLocked(delayMs: Long, reason: String): WebSocket? {
        reconnectJob?.cancel()
        reconnectJob = null
        cancelHandshakeWatchdogLocked()
        val currentSocket = activeWebSocket
        if (currentSocket == null) {
            cancelGraceDisconnectLocked()
            resetPausedStateIfReconnectingLocked()
            return null
        }
        if (delayMs <= 0L) {
            return disconnectGracefullyLocked(reason)
        }
        if (graceDisconnectJob?.isActive == true && graceDisconnectReason == reason) {
            return null
        }
        cancelGraceDisconnectLocked()
        val expectedGen = socketGeneration
        graceDisconnectReason = reason
        graceDisconnectJob = scope.launch {
            delay(delayMs)
            onGraceDisconnectTimeout(expectedGen, reason)
        }
        return null
    }

    private fun resetPausedStateIfReconnectingLocked() {
        val conn = uiState.value.connectionState
        if (conn == PtyConnectionState.RECONNECTING || conn == PtyConnectionState.CONNECTING) {
            statePublisher.update {
                it.copy(
                    connectionState = PtyConnectionState.IDLE,
                    isReplaying = false,
                    errorMessage = null,
                )
            }
        }
    }

    private fun onGraceDisconnectTimeout(expectedGeneration: Long, reason: String) {
        val socketToClose =
            synchronized(stateLock) {
                val activeNow = isInForeground && isTabVisible
                val stale = isClosed || expectedGeneration != socketGeneration || activeNow
                if (stale || activeWebSocket == null) {
                    return
                }
                disconnectGracefullyLocked(reason)
            }
        socketToClose?.close(PTY_CLOSE_CODE_NORMAL, reason)
    }

    private fun resolveActiveResumeActionLocked(): PtyVisibilityAction {
        cancelGraceDisconnectLocked()
        val currentSocket = activeWebSocket
        if (currentSocket != null) {
            if (!handshakeComplete && isWantedActiveLocked() && handshakeWatchdogJob == null) {
                return PtyVisibilityAction.ARM_HANDSHAKE_WATCHDOG
            }
            return PtyVisibilityAction.NONE
        }
        return if (canAutoConnectLocked()) {
            reconnectAttempt = 0
            handshakeTimeoutAttempts = 0
            PtyVisibilityAction.CONNECT_NOW
        } else {
            PtyVisibilityAction.NONE
        }
    }

    private fun applyVisibilityAction(action: PtyVisibilityAction) {
        when (action) {
            PtyVisibilityAction.CONNECT_NOW,
            PtyVisibilityAction.FORCE_RECONNECT -> connect()
            PtyVisibilityAction.ARM_HANDSHAKE_WATCHDOG ->
                synchronized(stateLock) { armHandshakeWatchdogLocked(socketGeneration) }
            PtyVisibilityAction.NONE -> Unit
        }
    }

    /**
     * Updates whether this tab is currently visible in the UI. When hidden, the WebSocket is closed
     * gracefully after [inactiveDisconnectDelayMs] while keeping the local terminal buffer,
     * `sessionId`, and `appliedSeq` intact for instant incremental resume on return.
     */
    fun setTabVisible(visible: Boolean) {
        var socketToClose: WebSocket? = null
        var closeReason = PTY_CLOSE_REASON_TAB_HIDDEN
        val action =
            synchronized(stateLock) {
                if (isClosed) return
                isTabVisible = visible
                if (!visible) {
                    if (isInForeground) {
                        socketToClose =
                            scheduleGraceDisconnectLocked(
                                inactiveDisconnectDelayMs,
                                PTY_CLOSE_REASON_TAB_HIDDEN,
                            )
                    } else if (activeWebSocket != null && graceDisconnectJob == null) {
                        closeReason = PTY_CLOSE_REASON_BACKGROUNDED
                        socketToClose =
                            scheduleGraceDisconnectLocked(
                                backgroundDisconnectDelayMs,
                                PTY_CLOSE_REASON_BACKGROUNDED,
                            )
                    }
                    PtyVisibilityAction.NONE
                } else if (isInForeground) {
                    resolveActiveResumeActionLocked()
                } else {
                    PtyVisibilityAction.NONE
                }
            }
        socketToClose?.close(PTY_CLOSE_CODE_NORMAL, closeReason)
        applyVisibilityAction(action)
    }

    fun onForegroundChanged(inForeground: Boolean) {
        var socketToClose: WebSocket? = null
        var closeReason = PTY_CLOSE_REASON_BACKGROUNDED
        val action =
            synchronized(stateLock) {
                if (isClosed) return
                isInForeground = inForeground
                if (!inForeground) {
                    socketToClose =
                        scheduleGraceDisconnectLocked(
                            backgroundDisconnectDelayMs,
                            PTY_CLOSE_REASON_BACKGROUNDED,
                        )
                    PtyVisibilityAction.NONE
                } else if (isTabVisible) {
                    resolveActiveResumeActionLocked()
                } else {
                    closeReason = PTY_CLOSE_REASON_TAB_HIDDEN
                    socketToClose =
                        scheduleGraceDisconnectLocked(
                            inactiveDisconnectDelayMs,
                            PTY_CLOSE_REASON_TAB_HIDDEN,
                        )
                    PtyVisibilityAction.NONE
                }
            }
        socketToClose?.close(PTY_CLOSE_CODE_NORMAL, closeReason)
        applyVisibilityAction(action)
    }

    /**
     * Informs the PTY session of connectivity changes so retries pause offline (except for loopback
     * hosts), wake immediately when disconnected/reconnecting, and accelerate stalled pre-`Ready`
     * handshakes without tearing down an already-CONNECTED socket during transparent roaming.
     */
    fun onNetworkChanged(isOnline: Boolean, networkChanged: Boolean) {
        val action =
            synchronized(stateLock) {
                if (isClosed) return
                this.isOnline = isOnline
                if (!isEffectiveOnlineLocked()) {
                    reconnectJob?.cancel()
                    reconnectJob = null
                    cancelHandshakeWatchdogLocked()
                    return
                }
                if (!isInForeground || !isTabVisible) {
                    return
                }
                resolveActiveNetworkActionLocked(networkChanged)
            }
        applyVisibilityAction(action)
    }

    private fun resolveActiveNetworkActionLocked(networkChanged: Boolean): PtyVisibilityAction {
        if (!canAutoConnectLocked()) return PtyVisibilityAction.NONE
        val currentSocket = activeWebSocket
        return when {
            currentSocket == null -> {
                reconnectAttempt = 0
                handshakeTimeoutAttempts = 0
                PtyVisibilityAction.CONNECT_NOW
            }
            !readyReceived && networkChanged -> {
                reconnectAttempt = 0
                handshakeTimeoutAttempts = 0
                PtyVisibilityAction.FORCE_RECONNECT
            }
            !handshakeComplete && handshakeWatchdogJob == null ->
                PtyVisibilityAction.ARM_HANDSHAKE_WATCHDOG
            else -> PtyVisibilityAction.NONE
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
                encodeAgentsTermJson(
                    PtyClientCommand.Resize(cols = action.cols, rows = action.rows),
                ),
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
            ws.send(
                encodeAgentsTermJson(PtyClientCommand.Restart(cols = cols, rows = rows)),
            )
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

    fun scrollToTop() {
        if (isClosed || activeEngine == null) return
        scrollRunner.scrollToTop()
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
            cancelLifecycleTimersLocked()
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
        private const val DEFAULT_RECONNECT_BASE_MS = 300L
        private const val DEFAULT_RECONNECT_MAX_MS = 15_000L
        internal const val DEFAULT_INACTIVE_DISCONNECT_DELAY_MS = 60_000L
        internal const val DEFAULT_BACKGROUND_DISCONNECT_DELAY_MS = 30_000L
        internal const val DEFAULT_HANDSHAKE_TIMEOUT_MS = 10_000L
    }
}

/** Manages live [PtyTabSession] instances across tab switches and configuration changes. */
class PtySessionManager(
    private val socketClient: PtySocketClient = OkHttpPtySocketClient(),
    private val debugRecorder: DebugRecorder? = null,
    private val inactiveDisconnectDelayMs: Long =
        PtyTabSession.DEFAULT_INACTIVE_DISCONNECT_DELAY_MS,
    private val backgroundDisconnectDelayMs: Long =
        PtyTabSession.DEFAULT_BACKGROUND_DISCONNECT_DELAY_MS,
    private val handshakeTimeoutMs: Long = PtyTabSession.DEFAULT_HANDSHAKE_TIMEOUT_MS,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val randomUnit: () -> Double = { Random.nextDouble() },
    private val clockMs: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
) {
    private val lock = Any()
    private val sessions = LinkedHashMap<String, PtyTabSession>()
    private var inForeground = true
    private var isOnline = true
    private var activeTabId: String? = null
    private var hasActiveTabSelection = false
    private var lastEndpoint: Pair<String, Int>? = null

    private fun endpointOf(config: ConnectionConfig): Pair<String, Int>? =
        config.host.trim().takeIf { it.isNotEmpty() }?.let { it to config.port }

    fun observeWorkspace(scope: CoroutineScope, chromeState: StateFlow<WorkspaceChromeState>) {
        scope.launch {
            chromeState
                .map { ws ->
                    PtyWorkspaceSnapshot(
                        config = ws.config,
                        connected = ws.connectionState == ConnectionState.CONNECTED,
                        openPtyIds = ws.tabs.filter { it.isPtyShell }.map { it.id }.toSet(),
                        activeTabId = ws.activeTab?.id,
                        hasTabsOrSelection = ws.tabs.isNotEmpty() || ws.selectedTabId != null,
                    )
                }
                .distinctUntilChanged()
                .collect { snapshot ->
                    updateConfig(snapshot.config)
                    if (snapshot.connected) {
                        pruneClosedTabs(snapshot.openPtyIds)
                    }
                    if (snapshot.hasTabsOrSelection) {
                        setActiveTab(snapshot.activeTabId)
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
                            ioDispatcher = ioDispatcher,
                            inactiveDisconnectDelayMs = inactiveDisconnectDelayMs,
                            backgroundDisconnectDelayMs = backgroundDisconnectDelayMs,
                            handshakeTimeoutMs = handshakeTimeoutMs,
                            randomUnit = randomUnit,
                            clockMs = clockMs,
                        )
                    created.onNetworkChanged(isOnline = isOnline, networkChanged = false)
                    created.onForegroundChanged(inForeground)
                    if (hasActiveTabSelection) {
                        created.setTabVisible(tabId == activeTabId)
                    }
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

    fun setActiveTab(tabId: String?) {
        val entries =
            synchronized(lock) {
                hasActiveTabSelection = true
                activeTabId = tabId
                sessions.entries.map { it.key to it.value }
            }
        for ((id, session) in entries) {
            session.setTabVisible(id == tabId)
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

    fun onNetworkChanged(isOnline: Boolean, networkChanged: Boolean) {
        val list =
            synchronized(lock) {
                this.isOnline = isOnline
                sessions.values.toList()
            }
        for (session in list) {
            session.onNetworkChanged(isOnline = isOnline, networkChanged = networkChanged)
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

    val sessionCount: Int
        get() = synchronized(lock) { sessions.size }

    /** Returns metadata-only telemetry for every open PTY tab (zero terminal text or raw bytes). */
    fun snapshotTelemetry(): Map<String, PtySessionTelemetry> {
        val entries = synchronized(lock) { sessions.entries.map { it.key to it.value } }
        if (entries.isEmpty()) return emptyMap()
        return buildMap(entries.size) {
            for ((tabId, session) in entries) {
                put(tabId, session.snapshotTelemetry())
            }
        }
    }

    fun closeAll() {
        val all =
            synchronized(lock) {
                lastEndpoint = null
                activeTabId = null
                hasActiveTabSelection = false
                val copy = sessions.values.toList()
                sessions.clear()
                copy
            }
        for (session in all) {
            session.close()
        }
    }
}
