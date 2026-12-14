package com.appevol.agentsterm.chaos

import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.terminal.OkHttpPtySocketClient
import com.appevol.agentsterm.terminal.PtyConnectionState
import com.appevol.agentsterm.terminal.PtyTabSession
import com.appevol.agentsterm.terminal.TerminalThemePalette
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
}
