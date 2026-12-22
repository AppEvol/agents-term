package com.appevol.agentsterm.terminal

import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.PtyClientCommand
import com.appevol.agentsterm.data.PtyServerControl
import com.appevol.agentsterm.data.debug.DebugRecorder
import com.appevol.agentsterm.data.encodeAgentsTermJson
import com.appevol.agentsterm.terminal.model.GhosttyKey
import com.appevol.agentsterm.terminal.model.GhosttyKeyAction
import com.appevol.agentsterm.terminal.model.GhosttyMods
import com.appevol.agentsterm.terminal.model.TerminalFrame
import com.appevol.agentsterm.terminal.model.TerminalLinkDetector
import com.appevol.agentsterm.terminal.model.TerminalThemePalette
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

private const val VT_WRITE_CHUNK_BYTES = 16 * 1024

internal class PtyUserInputHandler(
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

internal class PtyStatePublisher {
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

internal fun createPtySocketListener(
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

internal class CoalescedScrollRunner(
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

    fun scrollToTop() {
        pendingDelta.set(0)
        scope.launch {
            if (isClosed()) return@launch
            val eng = engineProvider() ?: return@launch
            eng.scrollViewportTop()
            onCaptured(eng)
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

internal fun resolveTerminalLink(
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

internal fun captureWithLinks(
    eng: GhosttyTerminalEngine,
    forceFull: Boolean,
): TerminalFrame? {
    val frame = eng.captureFrame(forceFull = forceFull) ?: return null
    val links = TerminalLinkDetector.detectLinks(frame)
    return frame.copy(detectedLinks = links)
}

internal fun writeVtChunked(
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

internal fun completeReadyAction(
    tabId: String,
    action: ReadyEngineAction,
    msg: PtyServerControl.Ready,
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
    val running = msg.running
    val nextConnState = if (running) PtyConnectionState.CONNECTED else PtyConnectionState.EXITED
    statePublisher.update {
        it.copy(
            connectionState = nextConnState,
            isReplaying = true,
            exitCode = if (running) null else msg.exitCode,
            exitSignal = if (running) null else msg.signal,
            errorMessage = null,
            appliedSeq = action.seqSnapshot,
            sessionId = action.sessionId,
        )
    }
}

internal fun completeReplayEndAction(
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
        socket.send(encodeAgentsTermJson(PtyClientCommand.Resize(cols = c, rows = r)))
    }
}

internal fun completeExitAction(
    tabId: String,
    eng: GhosttyTerminalEngine,
    msg: PtyServerControl.Exit,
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

internal fun completeErrorAction(
    tabId: String,
    msg: PtyServerControl.Error,
    debugRecorder: DebugRecorder?,
    statePublisher: PtyStatePublisher,
) {
    val errText = msg.error.ifBlank { "PTY error" }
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

internal fun completeSocketCloseOutcome(
    tabId: String,
    outcome: PtyCloseDecision,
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

internal fun updatedChromeIfChanged(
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

internal data class PtyConnectParams(
    val config: ConnectionConfig,
    val generation: Long,
    val afterSeq: Long,
    val sessionId: String?,
    val cols: Int,
    val rows: Int,
    val previousSocket: WebSocket?,
)

internal class TerminalGridGeometry(
    val cols: Int,
    val rows: Int,
    val cellW: Int,
    val cellH: Int,
)

internal class ReadyEngineAction(
    val engine: GhosttyTerminalEngine,
    val isColdReset: Boolean,
    val needsResize: Boolean,
    val palette: TerminalThemePalette,
    val geometry: TerminalGridGeometry,
    val replayFrom: Long,
    val seqSnapshot: Long,
    val sessionId: String?,
)

internal class ReplayEndAction(
    val engine: GhosttyTerminalEngine,
    val resizeTarget: Pair<Int, Int>?,
    val cellW: Int,
    val cellH: Int,
    val seqSnapshot: Long,
)

internal class BinaryWritePlan(
    val engine: GhosttyTerminalEngine,
    val offset: Int,
    val count: Int,
    val replaying: Boolean,
)

internal class ResizeEngineAction(
    val engine: GhosttyTerminalEngine,
    val cols: Int,
    val rows: Int,
    val cellW: Int,
    val cellH: Int,
    val sendToDaemon: Boolean,
)

internal fun PtyTabUiState.withFrameIfNewer(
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
