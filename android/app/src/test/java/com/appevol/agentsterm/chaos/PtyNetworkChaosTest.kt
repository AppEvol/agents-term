package com.appevol.agentsterm.chaos

import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.terminal.OkHttpPtySocketClient
import com.appevol.agentsterm.terminal.PtyConnectionState
import com.appevol.agentsterm.terminal.PtyTabSession
import com.appevol.agentsterm.terminal.model.TerminalThemePalette
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PtyNetworkChaosTest {
    private lateinit var server: MockWebServer
    private lateinit var proxy: TcpChaosProxy
    private lateinit var okHttpClient: OkHttpClient
    private lateinit var config: ConnectionConfig

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        proxy = TcpChaosProxy(server.hostName, server.port)
        okHttpClient =
            OkHttpClient.Builder()
                .connectTimeout(1, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.SECONDS)
                .writeTimeout(1, TimeUnit.SECONDS)
                .pingInterval(250, TimeUnit.MILLISECONDS)
                .build()
        config = ConnectionConfig(host = proxy.host, port = proxy.port, token = "tok_pty_chaos")
    }

    @After
    fun tearDown() {
        okHttpClient.dispatcher.executorService.shutdown()
        okHttpClient.connectionPool.evictAll()
        proxy.close()
        server.shutdown()
    }

    private fun packOutput(startSeq: Long, text: String): ByteString {
        val payload = text.encodeToByteArray()
        val buf = ByteBuffer.allocate(8 + payload.size).order(ByteOrder.BIG_ENDIAN)
        buf.putLong(startSeq)
        buf.put(payload)
        return buf.array().toByteString()
    }

    private fun waitUntil(timeoutMs: Long = 6_000L, what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20L)
        }
        assertTrue("Timed out after ${timeoutMs}ms waiting for: $what", condition())
    }

    @Test
    fun ptySilentBlackholeTriggersPingTimeoutBackoffAndSeqReplay() {
        val line1 = "LINE1\r\n"
        val line2 = "LINE2\r\n"
        val line1Len = line1.encodeToByteArray().size.toLong()
        val totalLen = line1Len + line2.encodeToByteArray().size.toLong()
        val connectPaths = CopyOnWriteArrayList<String>()
        val attempt = AtomicInteger(0)

        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    connectPaths.add(request.path.orEmpty())
                    val cur = attempt.incrementAndGet()
                    return MockResponse()
                        .withWebSocketUpgrade(
                            object : WebSocketListener() {
                                override fun onOpen(webSocket: WebSocket, response: Response) {
                                    if (cur == 1) {
                                        webSocket.send(
                                            """{"type":"ready","sessionId":"sess_chaos","cols":80,"rows":24,""" +
                                                """"baseSeq":0,"nextSeq":$line1Len,"replayFrom":0,"truncated":false,"running":true}""",
                                        )
                                        webSocket.send(packOutput(0L, line1))
                                        webSocket.send("""{"type":"replay_end","seq":$line1Len}""")
                                    } else {
                                        webSocket.send(
                                            """{"type":"ready","sessionId":"sess_chaos","cols":80,"rows":24,""" +
                                                """"baseSeq":0,"nextSeq":$totalLen,"replayFrom":$line1Len,"truncated":false,"running":true}""",
                                        )
                                        webSocket.send(packOutput(line1Len, line2))
                                        webSocket.send("""{"type":"replay_end","seq":$totalLen}""")
                                    }
                                }

                                override fun onClosing(
                                    webSocket: WebSocket,
                                    code: Int,
                                    reason: String,
                                ) {
                                    webSocket.close(1000, null)
                                }
                            },
                        )
                }
            }

        val session =
            PtyTabSession(
                tabId = "tab_pty_chaos",
                initialConfig = config,
                initialPalette = TerminalThemePalette.Dark,
                socketClient = OkHttpPtySocketClient(okHttpClient),
                frameFlushIntervalMs = 5L,
                reconnectBaseDelayMs = 40L,
                reconnectMaxDelayMs = 320L,
            )

        try {
            session.connect()
            waitUntil(what = "initial PTY replay") {
                session.uiState.value.connectionState == PtyConnectionState.CONNECTED &&
                    !session.uiState.value.isReplaying &&
                    session.uiState.value.frame?.toPlainText()?.contains("LINE1") == true
            }
            assertEquals(line1Len, session.uiState.value.appliedSeq)

            // Silent blackhole -> OkHttp ping timeout moves session to RECONNECTING.
            proxy.setBlackhole(true)
            waitUntil(what = "PTY ping timeout to enter RECONNECTING") {
                session.uiState.value.connectionState == PtyConnectionState.RECONNECTING
            }

            // Lift blackhole -> reconnect sends sessionId + afterSeq and replays LINE2 seamlessly.
            proxy.clearFaults()
            waitUntil(what = "PTY reconnect replay") {
                session.uiState.value.connectionState == PtyConnectionState.CONNECTED &&
                    session.uiState.value.frame?.toPlainText()?.contains("LINE2") == true
            }
            val plain = session.uiState.value.frame?.toPlainText().orEmpty()
            assertTrue("Expected LINE1 preserved, got: $plain", plain.contains("LINE1"))
            assertTrue("Expected LINE2 replayed, got: $plain", plain.contains("LINE2"))
            assertEquals(totalLen, session.uiState.value.appliedSeq)

            val reconnectPath = connectPaths.last()
            assertTrue(
                "Expected sessionId=sess_chaos in $reconnectPath",
                reconnectPath.contains("sessionId=sess_chaos"),
            )
            assertTrue(
                "Expected afterSeq=$line1Len in $reconnectPath",
                reconnectPath.contains("afterSeq=$line1Len"),
            )
        } finally {
            session.close()
        }
    }

    @Test
    fun ptyFragmentedJitterAndMidFrameResetRecoverWithoutCorruption() {
        val partA = "ALPHA_FRAME\r\n"
        val partB = "BETA_FRAME\r\n"
        val lenA = partA.encodeToByteArray().size.toLong()
        val totalLen = lenA + partB.encodeToByteArray().size.toLong()
        val attempt = AtomicInteger(0)

        proxy.setProfile(
            ChaosProfile(
                clientToServer =
                    DirectionFault(maxChunkBytes = 9, minJitterMs = 0L, maxJitterMs = 2L),
                serverToClient =
                    DirectionFault(maxChunkBytes = 9, minJitterMs = 0L, maxJitterMs = 2L),
                seed = 0x9988_7766L,
            ),
        )

        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val cur = attempt.incrementAndGet()
                    return MockResponse()
                        .withWebSocketUpgrade(
                            object : WebSocketListener() {
                                override fun onOpen(webSocket: WebSocket, response: Response) {
                                    if (cur == 1) {
                                        webSocket.send(
                                            """{"type":"ready","sessionId":"sess_frag","cols":80,"rows":24,""" +
                                                """"baseSeq":0,"nextSeq":$lenA,"replayFrom":0,"truncated":false,"running":true}""",
                                        )
                                        webSocket.send(packOutput(0L, partA))
                                        webSocket.send("""{"type":"replay_end","seq":$lenA}""")
                                    } else {
                                        webSocket.send(
                                            """{"type":"ready","sessionId":"sess_frag","cols":80,"rows":24,""" +
                                                """"baseSeq":0,"nextSeq":$totalLen,"replayFrom":$lenA,"truncated":false,"running":true}""",
                                        )
                                        webSocket.send(packOutput(lenA, partB))
                                        webSocket.send("""{"type":"replay_end","seq":$totalLen}""")
                                    }
                                }

                                override fun onClosing(
                                    webSocket: WebSocket,
                                    code: Int,
                                    reason: String,
                                ) {
                                    webSocket.close(1000, null)
                                }
                            },
                        )
                }
            }

        val session =
            PtyTabSession(
                tabId = "tab_pty_frag",
                initialConfig = config,
                initialPalette = TerminalThemePalette.Dark,
                socketClient = OkHttpPtySocketClient(okHttpClient),
                frameFlushIntervalMs = 5L,
                reconnectBaseDelayMs = 40L,
                reconnectMaxDelayMs = 200L,
            )

        try {
            session.connect()
            waitUntil(what = "fragmented ALPHA_FRAME rendered") {
                session.uiState.value.connectionState == PtyConnectionState.CONNECTED &&
                    session.uiState.value.frame?.toPlainText()?.contains("ALPHA_FRAME") == true
            }

            proxy.resetAllActive()
            waitUntil(what = "reconnect and BETA_FRAME rendered") {
                session.uiState.value.connectionState == PtyConnectionState.CONNECTED &&
                    session.uiState.value.frame?.toPlainText()?.contains("BETA_FRAME") == true
            }

            val plain = session.uiState.value.frame?.toPlainText().orEmpty()
            assertEquals(1, Regex("ALPHA_FRAME").findAll(plain).count())
            assertEquals(1, Regex("BETA_FRAME").findAll(plain).count())
            assertEquals(totalLen, session.uiState.value.appliedSeq)
        } finally {
            session.close()
        }
    }

    @Test
    fun ptyBlackholeHandshakeRecoversViaWatchdog() {
        val attempt = AtomicInteger(0)
        val okClient =
            OkHttpClient.Builder()
                .connectTimeout(1, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.SECONDS)
                .writeTimeout(1, TimeUnit.SECONDS)
                .pingInterval(60, TimeUnit.SECONDS)
                .build()
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val cur = attempt.incrementAndGet()
                    return MockResponse()
                        .withWebSocketUpgrade(
                            object : WebSocketListener() {
                                override fun onOpen(webSocket: WebSocket, response: Response) {
                                    if (cur >= 2) {
                                        webSocket.send(
                                            """{"type":"ready","sessionId":"sess_wd","cols":80,"rows":24,""" +
                                                """"baseSeq":0,"nextSeq":7,"replayFrom":0,"truncated":false,"running":true}""",
                                        )
                                        webSocket.send(packOutput(0L, "WD_OK\r\n"))
                                        webSocket.send("""{"type":"replay_end","seq":7}""")
                                    }
                                }

                                override fun onClosing(
                                    webSocket: WebSocket,
                                    code: Int,
                                    reason: String,
                                ) {
                                    webSocket.close(1000, null)
                                }
                            },
                        )
                }
            }
        val session =
            PtyTabSession(
                tabId = "tab_pty_wd_chaos",
                initialConfig = config,
                initialPalette = TerminalThemePalette.Dark,
                socketClient = OkHttpPtySocketClient(okClient),
                frameFlushIntervalMs = 5L,
                reconnectBaseDelayMs = 40L,
                reconnectMaxDelayMs = 200L,
                handshakeTimeoutMs = 150L,
            )
        try {
            session.connect()
            waitUntil(timeoutMs = 3_000L, what = "PTY handshake watchdog recovery") {
                session.uiState.value.connectionState == PtyConnectionState.CONNECTED &&
                    session.uiState.value.frame?.toPlainText()?.contains("WD_OK") == true
            }
            assertTrue("Expected retry attempt >= 2", attempt.get() >= 2)
        } finally {
            session.close()
            okClient.dispatcher.executorService.shutdown()
            okClient.connectionPool.evictAll()
        }
    }

    @Test
    fun ptySlowLinkReplayLongerThanWatchdogCompletesWithoutFalseTeardown() {
        val chunkCount = 11
        val chunks =
            List(chunkCount) { i ->
                // Each line is <= 156 chars (<= 2 wrapped rows on 80 cols) so all 11 chunks fit in
                // the 24-row viewport while totaling ~1.7 KB (~850ms+ at 2 KB/s).
                "SLOW_${i}_" + "x".repeat(145) + "\r\n"
            }
        val totalLen = chunks.sumOf { it.encodeToByteArray().size.toLong() }
        val attempt = AtomicInteger(0)
        val longPingClient =
            OkHttpClient.Builder()
                .connectTimeout(1, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.SECONDS)
                .writeTimeout(5, TimeUnit.SECONDS)
                .pingInterval(60, TimeUnit.SECONDS)
                .build()

        proxy.setProfile(
            ChaosProfile(
                serverToClient = DirectionFault(bytesPerSec = 2_000L, maxChunkBytes = 256),
                seed = 0x1234_5678L,
            ),
        )
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    attempt.incrementAndGet()
                    return MockResponse()
                        .withWebSocketUpgrade(
                            object : WebSocketListener() {
                                override fun onOpen(webSocket: WebSocket, response: Response) {
                                    webSocket.send(
                                        """{"type":"ready","sessionId":"sess_slow","cols":80,"rows":24,""" +
                                            """"baseSeq":0,"nextSeq":$totalLen,"replayFrom":0,"truncated":false,"running":true}""",
                                    )
                                    var offset = 0L
                                    for (chunk in chunks) {
                                        webSocket.send(packOutput(offset, chunk))
                                        offset += chunk.encodeToByteArray().size.toLong()
                                    }
                                    webSocket.send("""{"type":"replay_end","seq":$totalLen}""")
                                }

                                override fun onClosing(
                                    webSocket: WebSocket,
                                    code: Int,
                                    reason: String,
                                ) {
                                    webSocket.close(1000, null)
                                }
                            },
                        )
                }
            }

        val session =
            PtyTabSession(
                tabId = "tab_pty_slow",
                initialConfig = config,
                initialPalette = TerminalThemePalette.Dark,
                socketClient = OkHttpPtySocketClient(longPingClient),
                frameFlushIntervalMs = 5L,
                reconnectBaseDelayMs = 40L,
                reconnectMaxDelayMs = 200L,
                // Total transfer at 2 KB/s is ~900ms, ~2x longer than this 450ms watchdog.
                handshakeTimeoutMs = 450L,
            )
        val startNs = System.nanoTime()
        try {
            session.connect()
            waitUntil(timeoutMs = 8_000L, what = "slow 2KB/s replay completes") {
                session.uiState.value.connectionState == PtyConnectionState.CONNECTED &&
                    !session.uiState.value.isReplaying &&
                    session.uiState.value.appliedSeq == totalLen
            }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
            assertTrue(
                "Expected replay slower than watchdog (got ${elapsedMs}ms)",
                elapsedMs > 450L,
            )
            assertEquals("Slow replay must not trigger teardown/reconnect", 1, attempt.get())
            val plain = session.uiState.value.frame?.toPlainText().orEmpty()
            assertTrue("Expected first chunk marker in frame", plain.contains("SLOW_0_"))
            assertTrue("Expected last chunk marker in frame", plain.contains("SLOW_10_"))
        } finally {
            session.close()
            longPingClient.dispatcher.executorService.shutdown()
            longPingClient.connectionPool.evictAll()
        }
    }

    @Test
    fun ptyNetworkHandoffPreservesConnectedSocketAndAcceleratesReconnecting() {
        val part1 = "ROAM_A\r\n"
        val part2 = "ROAM_B\r\n"
        val part3 = "ROAM_C\r\n"
        val len1 = part1.encodeToByteArray().size.toLong()
        val len2 = len1 + part2.encodeToByteArray().size.toLong()
        val totalLen = len2 + part3.encodeToByteArray().size.toLong()
        val connectPaths = CopyOnWriteArrayList<String>()
        val sockets = CopyOnWriteArrayList<WebSocket>()
        val attempt = AtomicInteger(0)
        val longPingClient =
            OkHttpClient.Builder()
                .connectTimeout(1, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.SECONDS)
                .writeTimeout(1, TimeUnit.SECONDS)
                .pingInterval(60, TimeUnit.SECONDS)
                .build()

        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    connectPaths.add(request.path.orEmpty())
                    val cur = attempt.incrementAndGet()
                    return MockResponse()
                        .withWebSocketUpgrade(
                            object : WebSocketListener() {
                                override fun onOpen(webSocket: WebSocket, response: Response) {
                                    sockets.add(webSocket)
                                    if (cur == 1) {
                                        webSocket.send(
                                            """{"type":"ready","sessionId":"sess_roam","cols":80,"rows":24,""" +
                                                """"baseSeq":0,"nextSeq":$len1,"replayFrom":0,"truncated":false,"running":true}""",
                                        )
                                        webSocket.send(packOutput(0L, part1))
                                        webSocket.send("""{"type":"replay_end","seq":$len1}""")
                                    } else {
                                        webSocket.send(
                                            """{"type":"ready","sessionId":"sess_roam","cols":80,"rows":24,""" +
                                                """"baseSeq":0,"nextSeq":$totalLen,"replayFrom":$len2,"truncated":false,"running":true}""",
                                        )
                                        webSocket.send(packOutput(len2, part3))
                                        webSocket.send("""{"type":"replay_end","seq":$totalLen}""")
                                    }
                                }

                                override fun onClosing(
                                    webSocket: WebSocket,
                                    code: Int,
                                    reason: String,
                                ) {
                                    webSocket.close(1000, null)
                                }
                            },
                        )
                }
            }

        val session =
            PtyTabSession(
                tabId = "tab_pty_roam_chaos",
                initialConfig = config,
                initialPalette = TerminalThemePalette.Dark,
                socketClient = OkHttpPtySocketClient(longPingClient),
                frameFlushIntervalMs = 5L,
                reconnectBaseDelayMs = 10_000L,
                reconnectMaxDelayMs = 15_000L,
            )
        try {
            session.connect()
            waitUntil(what = "initial ROAM_A rendered") {
                session.uiState.value.connectionState == PtyConnectionState.CONNECTED &&
                    session.uiState.value.frame?.toPlainText()?.contains("ROAM_A") == true
            }

            // Network swap while CONNECTED must NOT tear down the healthy socket.
            session.onNetworkChanged(isOnline = true, networkChanged = true)
            sockets[0].send(packOutput(len1, part2))
            waitUntil(what = "ROAM_B delivered on original socket") {
                session.uiState.value.frame?.toPlainText()?.contains("ROAM_B") == true
            }
            assertEquals("CONNECTED socket must stay open on roam", 1, attempt.get())

            // Drop socket into 10s backoff, then trigger networkChanged to wake immediately.
            proxy.resetAllActive()
            waitUntil(what = "enters RECONNECTING after RST") {
                session.uiState.value.connectionState == PtyConnectionState.RECONNECTING
            }
            session.onNetworkChanged(isOnline = true, networkChanged = true)
            waitUntil(timeoutMs = 2_000L, what = "immediate wakeup after network change") {
                session.uiState.value.connectionState == PtyConnectionState.CONNECTED &&
                    session.uiState.value.frame?.toPlainText()?.contains("ROAM_C") == true
            }
            assertEquals(2, attempt.get())
            assertTrue(connectPaths.last().contains("sessionId=sess_roam"))
            assertTrue(connectPaths.last().contains("afterSeq=$len2"))
            assertEquals(totalLen, session.uiState.value.appliedSeq)
        } finally {
            session.close()
            longPingClient.dispatcher.executorService.shutdown()
            longPingClient.connectionPool.evictAll()
        }
    }
}
