package com.appevol.agentsterm.pbt

import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.terminal.PtyConnectRequest
import com.appevol.agentsterm.terminal.PtyConnectionState
import com.appevol.agentsterm.terminal.PtySessionManager
import com.appevol.agentsterm.terminal.PtySocketClient
import com.appevol.agentsterm.terminal.model.TerminalThemePalette
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Stateful property-based test driving [PtySessionManager] + [GhosttyTerminalEngine] under
 * randomized visibility, foreground/background, network roaming/loss, virtual time, server output,
 * ring truncation, delayed handshakes, and socket drops with deterministic ddmin shrinking.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PtySessionLifecyclePbtTest {
    private sealed interface Action {
        data class Foreground(val inForeground: Boolean) : Action

        data class TabVisible(val tabIdx: Int, val visible: Boolean) : Action

        data class Network(val isOnline: Boolean, val networkChanged: Boolean) : Action

        data class AdvanceTime(val ms: Long) : Action

        data class ServerOutput(val tabIdx: Int, val token: String) : Action

        data class RingTruncate(val tabIdx: Int) : Action

        data class SocketDrop(val tabIdx: Int, val code: Int) : Action

        data class CompleteHandshake(val tabIdx: Int) : Action
    }

    private data class Scenario(val tabCount: Int, val actions: List<Action>)

    private class FakeTabServer(val tabId: String) {
        val sessionId = "sess_$tabId"
        var baseSeq = 0L
        var nextSeq = 0L
        var buffer = ""
        var expectedClientText = ""
        var clientLineCount = 0
        private val lines = ArrayDeque<String>()

        fun appendLine(token: String): String {
            val chunk = if (lines.isEmpty()) token else "\r\n$token"
            lines.addLast(token)
            buffer += chunk
            expectedClientText += chunk
            clientLineCount++
            nextSeq += chunk.encodeToByteArray().size.toLong()
            return chunk
        }

        fun canAppendLine(): Boolean =
            lines.size < MAX_NON_TRUNCATED_LINES && clientLineCount < MAX_NON_TRUNCATED_LINES

        fun truncatePrefix() {
            if (lines.size <= 1) return
            val dropCount = (lines.size / 2).coerceAtLeast(1)
            var droppedBytes = 0L
            repeat(dropCount) {
                droppedBytes += (lines.removeFirst() + "\r\n").encodeToByteArray().size.toLong()
            }
            baseSeq += droppedBytes
            buffer = lines.joinToString("\r\n")
        }

        companion object {
            const val MAX_NON_TRUNCATED_LINES = 16
        }
    }

    private class FakeWs(
        val request: PtyConnectRequest,
        val listener: WebSocketListener,
        private val onTerminated: (FakeWs) -> Unit,
    ) : WebSocket {
        var closedOrCanceled = false
        var readySent = false
        var replayDone = false
        var sentUpToSeq = 0L

        override fun request(): Request =
            Request.Builder()
                .url(
                    request.config.ptyWsUrl(
                        tabId = request.tabId,
                        afterSeq = request.afterSeq,
                        sessionId = request.sessionId,
                        cols = request.cols,
                        rows = request.rows,
                    ),
                )
                .build()

        override fun queueSize(): Long = 0L

        override fun send(text: String): Boolean = !closedOrCanceled

        override fun send(bytes: ByteString): Boolean = !closedOrCanceled

        override fun close(code: Int, reason: String?): Boolean {
            if (closedOrCanceled) return false
            closedOrCanceled = true
            onTerminated(this)
            listener.onClosed(this, code, reason.orEmpty())
            return true
        }

        override fun cancel() {
            if (closedOrCanceled) return
            closedOrCanceled = true
            onTerminated(this)
            listener.onFailure(this, IOException("canceled"), null)
        }

        fun dropFromServer(code: Int) {
            if (closedOrCanceled) return
            closedOrCanceled = true
            onTerminated(this)
            listener.onClosed(this, code, "server_drop")
        }

        fun sendControl(json: String) {
            if (!closedOrCanceled) listener.onMessage(this, json)
        }

        fun sendOutput(startSeq: Long, text: String) {
            if (closedOrCanceled) return
            val payload = text.encodeToByteArray()
            val buf = ByteBuffer.allocate(8 + payload.size).order(ByteOrder.BIG_ENDIAN)
            buf.putLong(startSeq)
            buf.put(payload)
            listener.onMessage(this, buf.array().toByteString())
        }
    }

    private class ModelSocketBroker(private val servers: Map<String, FakeTabServer>) :
        PtySocketClient {
        private val liveByTab = HashMap<String, MutableList<FakeWs>>()

        override fun openPtySocket(
            request: PtyConnectRequest,
            listener: WebSocketListener,
        ): WebSocket {
            val ws =
                FakeWs(request, listener) { terminated ->
                    liveByTab[request.tabId]?.remove(terminated)
                }
            liveByTab.getOrPut(request.tabId) { mutableListOf() }.add(ws)
            return ws
        }

        fun liveSockets(tabId: String): List<FakeWs> = liveByTab[tabId].orEmpty().toList()

        fun completeHandshake(tabId: String) {
            val server = servers.getValue(tabId)
            val ws = liveSockets(tabId).lastOrNull() ?: return
            if (ws.closedOrCanceled || ws.replayDone) return
            if (!ws.readySent) {
                val truncated =
                    ws.request.sessionId != server.sessionId || ws.request.afterSeq < server.baseSeq
                val replayFrom =
                    if (truncated) {
                        server.baseSeq
                    } else {
                        ws.request.afterSeq.coerceIn(server.baseSeq, server.nextSeq)
                    }
                if (truncated) {
                    server.expectedClientText = server.buffer
                    server.clientLineCount =
                        if (server.buffer.isEmpty()) 0 else server.buffer.split("\r\n").size
                }
                ws.readySent = true
                ws.sentUpToSeq = replayFrom
                ws.sendControl(
                    """{"type":"ready","sessionId":"${server.sessionId}","cols":80,"rows":24,""" +
                        """"baseSeq":${server.baseSeq},"nextSeq":${server.nextSeq},""" +
                        """"replayFrom":$replayFrom,"truncated":$truncated,"running":true}""",
                )
            }
            val missing = sliceBufferFrom(server, ws.sentUpToSeq)
            if (missing.isNotEmpty()) {
                ws.sendOutput(ws.sentUpToSeq, missing)
                ws.sentUpToSeq = server.nextSeq
            }
            ws.replayDone = true
            ws.sendControl("""{"type":"replay_end","seq":${server.nextSeq}}""")
        }

        fun deliverLiveOutput(tabId: String, startSeq: Long, chunk: String) {
            val ws = liveSockets(tabId).lastOrNull() ?: return
            if (!ws.closedOrCanceled && ws.replayDone) {
                ws.sendOutput(startSeq, chunk)
                ws.sentUpToSeq = startSeq + chunk.encodeToByteArray().size.toLong()
            }
        }

        private fun sliceBufferFrom(server: FakeTabServer, fromSeq: Long): String {
            val bytes = server.buffer.encodeToByteArray()
            val offset = (fromSeq - server.baseSeq).toInt().coerceIn(0, bytes.size)
            return bytes.copyOfRange(offset, bytes.size).decodeToString()
        }
    }

    @Test
    fun ptySessionLifecycleSatisfiesSocketAndConvergenceInvariants() {
        forAll(
            name = "PtySessionLifecyclePbtTest",
            config = PropertyConfig(iterations = 120, baseSeed = 0x5EED_9701_2026L),
            generate = ::generateScenario,
            shrink = { scenario, fails ->
                val shrunkActions =
                    shrinkList(scenario.actions, maxSteps = 200) { candidate ->
                        fails(scenario.copy(actions = candidate))
                    }
                scenario.copy(actions = shrunkActions)
            },
            check = { scenario -> runTest { executeAndVerify(this, scenario) } },
        )
    }

    private fun generateScenario(rng: PbtRng): Scenario {
        val tabCount = rng.nextInt(1, 3)
        val actionCount = rng.nextInt(10, 40)
        val actions = ArrayList<Action>(actionCount)
        var tokenId = 0
        repeat(actionCount) {
            val tabIdx = rng.nextInt(tabCount)
            val action =
                rng.weighted(
                    listOf(
                        12 to { Action.Foreground(rng.nextBoolean()) },
                        14 to { Action.TabVisible(tabIdx, rng.nextBoolean()) },
                        14 to
                            {
                                val online = rng.chance(7, 10)
                                Action.Network(online, networkChanged = rng.chance(4, 10))
                            },
                        16 to
                            {
                                Action.AdvanceTime(
                                    rng.pick(
                                        listOf(
                                            100L,
                                            500L,
                                            5_000L,
                                            10_000L,
                                            29_999L,
                                            30_000L,
                                            60_000L,
                                        ),
                                    ),
                                )
                            },
                        18 to
                            {
                                val tok = "T${tabIdx}_${tokenId++}"
                                Action.ServerOutput(tabIdx, tok)
                            },
                        6 to { Action.RingTruncate(tabIdx) },
                        10 to { Action.SocketDrop(tabIdx, rng.pick(listOf(1006, 1011, 1012))) },
                        14 to { Action.CompleteHandshake(tabIdx) },
                    ),
                )
            actions.add(action)
        }
        return Scenario(tabCount = tabCount, actions = actions)
    }

    private inner class ScenarioRunner(
        testScope: TestScope,
        scenario: Scenario,
    ) {
        private val scheduler = testScope.testScheduler
        private val dispatcher = StandardTestDispatcher(scheduler)
        private val config = ConnectionConfig(host = "vm.example.com", port = 7501, token = "tok")
        private val tabIds = List(scenario.tabCount) { idx -> "pty_$idx" }
        private val servers = tabIds.associateWith { FakeTabServer(it) }
        private val broker = ModelSocketBroker(servers)
        private val manager =
            PtySessionManager(
                socketClient = broker,
                ioDispatcher = dispatcher,
                inactiveDisconnectDelayMs = INACTIVE_GRACE_MS,
                backgroundDisconnectDelayMs = BACKGROUND_GRACE_MS,
                handshakeTimeoutMs = HANDSHAKE_TIMEOUT_MS,
                randomUnit = { 0.5 },
                clockMs = { scheduler.currentTime },
            )
        private val sessions = tabIds.associateWith { tabId ->
            manager.getOrCreate(tabId, config, TerminalThemePalette.Dark)
        }
        private val graceDeadlineByTab = HashMap<String, Long?>()
        private val graceReasonByTab = HashMap<String, String?>()
        private var inForeground = true
        private var activeTabId: String? = tabIds.first()

        fun run(actions: List<Action>) {
            try {
                manager.setActiveTab(activeTabId)
                sessions.values.forEach { it.ensureConnected() }
                scheduler.runCurrent()
                broker.completeHandshake(activeTabId!!)
                scheduler.runCurrent()
                updateGraceModel()
                assertStepInvariants("init")

                for ((idx, action) in actions.withIndex()) {
                    applyAction(action)
                    scheduler.runCurrent()
                    updateGraceModel()
                    assertStepInvariants("step#$idx:$action")
                }

                quiesceAndVerify()
            } finally {
                manager.closeAll()
            }
        }

        private fun applyAction(action: Action) {
            when (action) {
                is Action.Foreground -> {
                    inForeground = action.inForeground
                    manager.onForegroundChanged(action.inForeground)
                }
                is Action.TabVisible -> updateTabVisibility(action.tabIdx, action.visible)
                is Action.Network ->
                    manager.onNetworkChanged(
                        isOnline = action.isOnline,
                        networkChanged = action.networkChanged,
                    )
                is Action.AdvanceTime -> scheduler.advanceTimeBy(action.ms)
                is Action.ServerOutput -> emitServerOutput(action.tabIdx, action.token)
                is Action.RingTruncate -> truncateServerRing(action.tabIdx)
                is Action.SocketDrop ->
                    broker
                        .liveSockets(tabIds[action.tabIdx])
                        .lastOrNull()
                        ?.dropFromServer(action.code)
                is Action.CompleteHandshake -> broker.completeHandshake(tabIds[action.tabIdx])
            }
        }

        private fun updateTabVisibility(tabIdx: Int, visible: Boolean) {
            val target = tabIds[tabIdx]
            activeTabId =
                when {
                    visible -> target
                    activeTabId == target -> null
                    else -> activeTabId
                }
            manager.setActiveTab(activeTabId)
        }

        private fun emitServerOutput(tabIdx: Int, token: String) {
            val tabId = tabIds[tabIdx]
            val server = servers.getValue(tabId)
            if (!server.canAppendLine()) return
            val startSeq = server.nextSeq
            val chunk = server.appendLine(token)
            broker.deliverLiveOutput(tabId, startSeq, chunk)
        }

        private fun truncateServerRing(tabIdx: Int) {
            val tabId = tabIds[tabIdx]
            val server = servers.getValue(tabId)
            val oldBase = server.baseSeq
            server.truncatePrefix()
            if (server.baseSeq > oldBase) {
                broker.liveSockets(tabId).lastOrNull()?.dropFromServer(1012)
            }
        }

        private fun updateGraceModel() {
            val now = scheduler.currentTime
            for (tabId in tabIds) {
                updateGraceModelForTab(tabId, now)
            }
        }

        private fun updateGraceModelForTab(tabId: String, now: Long) {
            val visible = tabId == activeTabId
            if ((inForeground && visible) || broker.liveSockets(tabId).isEmpty()) {
                graceDeadlineByTab[tabId] = null
                graceReasonByTab[tabId] = null
                return
            }
            val nextReason = if (!inForeground) "bg" else "hidden"
            val nextDelay = if (!inForeground) BACKGROUND_GRACE_MS else INACTIVE_GRACE_MS
            if (graceReasonByTab[tabId] != nextReason) {
                graceReasonByTab[tabId] = nextReason
                graceDeadlineByTab[tabId] = now + nextDelay
            }
        }

        private fun assertStepInvariants(stepLabel: String) {
            val now = scheduler.currentTime
            for (tabId in tabIds) {
                val live = broker.liveSockets(tabId)
                assertTrue(
                    "Invariant 1 violated at $stepLabel: $tabId has ${live.size} live sockets",
                    live.size <= 1,
                )
                val deadline = graceDeadlineByTab[tabId]
                if (deadline != null && now >= deadline) {
                    assertTrue(
                        "Invariant 2 violated at $stepLabel: $tabId still has ${live.size} " +
                            "live sockets after grace expired (now=$now, deadline=$deadline)",
                        live.isEmpty(),
                    )
                }
            }
        }

        private fun quiesceAndVerify() {
            val targetTab = tabIds.first()
            inForeground = true
            activeTabId = targetTab
            manager.onForegroundChanged(true)
            manager.setActiveTab(targetTab)
            manager.onNetworkChanged(isOnline = true, networkChanged = false)
            scheduler.runCurrent()
            var settleAttempts = 0
            while (broker.liveSockets(targetTab).isEmpty() && settleAttempts < 5) {
                scheduler.advanceTimeBy(CONVERGENCE_ADVANCE_MS)
                scheduler.runCurrent()
                settleAttempts++
            }
            broker.completeHandshake(targetTab)
            scheduler.advanceTimeBy(FRAME_FLUSH_SETTLE_MS)
            scheduler.runCurrent()
            updateGraceModel()
            assertStepInvariants("quiesced")

            val targetSession = sessions.getValue(targetTab)
            val targetServer = servers.getValue(targetTab)
            assertEquals(
                "Active foreground tab must converge to CONNECTED",
                PtyConnectionState.CONNECTED,
                targetSession.uiState.value.connectionState,
            )
            assertTrue(
                "Active foreground tab must finish replay",
                !targetSession.uiState.value.isReplaying,
            )
            assertEquals(
                "Active foreground tab appliedSeq must match server nextSeq",
                targetServer.nextSeq,
                targetSession.uiState.value.appliedSeq,
            )
            val expectedLines = normalizeLines(targetServer.expectedClientText)
            val actualLines =
                normalizeLines(targetSession.uiState.value.frame?.toPlainText().orEmpty())
            assertEquals(
                "Active foreground tab viewport must match canonical server output",
                expectedLines,
                actualLines,
            )
        }
    }

    private fun executeAndVerify(testScope: TestScope, scenario: Scenario) {
        ScenarioRunner(testScope, scenario).run(scenario.actions)
    }

    private fun normalizeLines(text: String): List<String> =
        text.replace("\r\n", "\n").split('\n').map { it.trimEnd() }.dropLastWhile { it.isEmpty() }

    private companion object {
        const val INACTIVE_GRACE_MS = 60_000L
        const val BACKGROUND_GRACE_MS = 30_000L
        const val HANDSHAKE_TIMEOUT_MS = 10_000L
        const val CONVERGENCE_ADVANCE_MS = 60_000L
        const val FRAME_FLUSH_SETTLE_MS = 50L
    }
}
