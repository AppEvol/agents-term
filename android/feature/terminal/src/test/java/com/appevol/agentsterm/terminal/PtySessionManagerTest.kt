package com.appevol.agentsterm.terminal

import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.ShellMode
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.data.debug.DebugRecorder
import com.appevol.agentsterm.terminal.model.GhosttyMods
import com.appevol.agentsterm.terminal.model.TerminalThemePalette
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * End-to-end JVM tests for [PtyTabSession] over a real [MockWebServer] WebSocket: sequenced replay,
 * outbound reply suppression during replay, live DSR replies, reconnect resume, post-replay resize,
 * and privacy (raw input never enters DebugRecorder).
 */
class PtySessionManagerTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun packOutput(startSeq: Long, text: String): ByteString {
        val payload = text.encodeToByteArray()
        val buf = ByteBuffer.allocate(8 + payload.size).order(ByteOrder.BIG_ENDIAN)
        buf.putLong(startSeq)
        buf.put(payload)
        return buf.array().toByteString()
    }

    private fun waitUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        assertTrue("Condition timed out after ${timeoutMs}ms", condition())
    }

    @Test
    fun replaySuppressesRepliesLiveRepliesForwardAndRawInputNeverEntersDebugLogs() {
        val receivedBinaries = CopyOnWriteArrayList<String>()
        val receivedTexts = CopyOnWriteArrayList<String>()
        val serverOpened = CountDownLatch(1)
        var serverSocket: WebSocket? = null

        server.enqueue(
            MockResponse()
                .withWebSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            serverSocket = webSocket
                            // Daemon reports 50x12 while Android view later wants 80x24.
                            val replayText = "REPLAY:\u001b[6nOK\r\n"
                            val replayLen = replayText.encodeToByteArray().size.toLong()
                            webSocket.send(
                                """{"type":"ready","sessionId":"sess_1","cols":50,"rows":12,""" +
                                    """"baseSeq":0,"nextSeq":$replayLen,"replayFrom":0,"truncated":false,"running":true}""",
                            )
                            // Replayed output includes a DSR query (\x1b[6n) which MUST NOT trigger
                            // a reply!
                            webSocket.send(packOutput(0L, replayText))
                            webSocket.send("""{"type":"replay_end","seq":$replayLen}""")
                            serverOpened.countDown()
                        }

                        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                            receivedBinaries.add(bytes.utf8())
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            receivedTexts.add(text)
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(1000, null)
                        }
                    },
                ),
        )

        val recorder = DebugRecorder()
        val config =
            ConnectionConfig(host = server.hostName, port = server.port, token = "tok_test")
        val session =
            PtyTabSession(
                tabId = "tab_pty_1",
                initialConfig = config,
                initialPalette = TerminalThemePalette.Dark,
                socketClient = OkHttpPtySocketClient(),
                debugRecorder = recorder,
                frameFlushIntervalMs = 5L,
            )

        try {
            session.resize(cols = 80, rows = 24)
            session.connect()
            assertTrue("WebSocket did not open", serverOpened.await(5, TimeUnit.SECONDS))

            waitUntil {
                session.uiState.value.connectionState == PtyConnectionState.CONNECTED &&
                    !session.uiState.value.isReplaying &&
                    session.uiState.value.frame?.toPlainText()?.contains("REPLAY:OK") == true
            }

            // Replay DSR must NOT have produced any binary reply, while post-replay resize WAS
            // sent.
            assertTrue(
                "Expected no WRITE_PTY reply during replay, got $receivedBinaries",
                receivedBinaries.isEmpty(),
            )
            waitUntil {
                receivedTexts.any {
                    it.contains("\"type\":\"resize\"") && it.contains("\"cols\":80")
                }
            }

            // Now send a live DSR query after replay_end -> MUST reply with CSI row;col R.
            serverSocket!!.send(packOutput(15L, "\u001b[6n"))
            waitUntil { receivedBinaries.any { it.startsWith("\u001b[") && it.endsWith("R") } }

            // Send a disposable secret as raw user input; verify server receives it and
            // DebugRecorder NEVER records it.
            val secret = "s3cr3t-p4ss-141"
            session.sendText("$secret\n")
            waitUntil { receivedBinaries.any { it.contains(secret) } }

            val allDebugText = recorder.toNdjson()
            assertFalse(
                "Raw PTY input must never appear in debug logs",
                allDebugText.contains(secret),
            )
            assertFalse(
                "Bearer token must never appear in debug logs",
                allDebugText.contains("tok_test"),
            )
        } finally {
            session.close()
            serverSocket?.close(1000, null)
        }
    }

    @Test
    fun reconnectPassesLastAppliedSeqAndSessionId() {
        val firstOpened = CountDownLatch(1)
        val secondOpened = CountDownLatch(1)
        var firstSocket: WebSocket? = null
        var secondSocket: WebSocket? = null

        server.enqueue(
            MockResponse()
                .withWebSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            firstSocket = webSocket
                            webSocket.send(
                                """{"type":"ready","sessionId":"sess_abc","cols":80,"rows":24,""" +
                                    """"baseSeq":0,"nextSeq":5,"replayFrom":0,"truncated":false,"running":true}""",
                            )
                            webSocket.send(packOutput(0L, "HELLO"))
                            webSocket.send("""{"type":"replay_end","seq":5}""")
                            firstOpened.countDown()
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(1000, null)
                        }
                    },
                ),
        )
        server.enqueue(
            MockResponse()
                .withWebSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            secondSocket = webSocket
                            webSocket.send(
                                """{"type":"ready","sessionId":"sess_abc","cols":80,"rows":24,""" +
                                    """"baseSeq":0,"nextSeq":11,"replayFrom":5,"truncated":false,"running":true}""",
                            )
                            webSocket.send(packOutput(5L, " WORLD"))
                            webSocket.send("""{"type":"replay_end","seq":11}""")
                            secondOpened.countDown()
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(1000, null)
                        }
                    },
                ),
        )

        val config =
            ConnectionConfig(host = server.hostName, port = server.port, token = "tok_test")
        val session =
            PtyTabSession(
                tabId = "tab_pty_2",
                initialConfig = config,
                initialPalette = TerminalThemePalette.Dark,
                socketClient = OkHttpPtySocketClient(),
                frameFlushIntervalMs = 5L,
                reconnectBaseDelayMs = 50L,
                reconnectMaxDelayMs = 100L,
            )

        try {
            session.connect()
            assertTrue(firstOpened.await(5, TimeUnit.SECONDS))
            waitUntil { session.uiState.value.frame?.toPlainText()?.contains("HELLO") == true }
            val req1 = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertTrue(req1.path!!.contains("afterSeq=0"))
            assertEquals("Bearer tok_test", req1.getHeader("Authorization"))

            // Drop the first socket to force automatic reconnect.
            firstSocket!!.close(1011, "network blip")
            assertTrue("Expected automatic reconnect", secondOpened.await(5, TimeUnit.SECONDS))
            val req2 = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertTrue(
                "Expected afterSeq=5 on reconnect, got ${req2.path}",
                req2.path!!.contains("afterSeq=5"),
            )
            assertTrue(
                "Expected sessionId=sess_abc on reconnect, got ${req2.path}",
                req2.path!!.contains("sessionId=sess_abc"),
            )

            waitUntil {
                session.uiState.value.frame?.toPlainText()?.contains("HELLO WORLD") == true
            }
            assertEquals(11L, session.uiState.value.appliedSeq)
        } finally {
            session.close()
            secondSocket?.close(1000, null)
        }
    }

    @Test
    fun serverErrorFramePreservesErrorWithoutReconnectLoop() {
        val opened = CountDownLatch(1)
        val serverClosed = CountDownLatch(1)
        server.enqueue(
            MockResponse()
                .withWebSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            webSocket.send("""{"type":"error","error":"PTY spawn failed"}""")
                            webSocket.close(1000, "spawn error")
                            opened.countDown()
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, null)
                        }

                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                            serverClosed.countDown()
                        }

                        override fun onFailure(
                            webSocket: WebSocket,
                            t: Throwable,
                            response: Response?,
                        ) {
                            serverClosed.countDown()
                        }
                    },
                ),
        )

        val config =
            ConnectionConfig(host = server.hostName, port = server.port, token = "tok_test")
        val session =
            PtyTabSession(
                tabId = "tab_pty_err",
                initialConfig = config,
                initialPalette = TerminalThemePalette.Dark,
                socketClient = OkHttpPtySocketClient(),
                frameFlushIntervalMs = 5L,
                reconnectBaseDelayMs = 30L,
                reconnectMaxDelayMs = 60L,
            )

        try {
            session.connect()
            assertTrue(opened.await(5, TimeUnit.SECONDS))
            waitUntil {
                session.uiState.value.connectionState == PtyConnectionState.ERROR &&
                    session.uiState.value.errorMessage == "PTY spawn failed"
            }
            // Wait well past reconnectBaseDelayMs to verify no reconnect attempt fires.
            Thread.sleep(200)
            assertEquals(PtyConnectionState.ERROR, session.uiState.value.connectionState)
            assertEquals("PTY spawn failed", session.uiState.value.errorMessage)
            assertEquals(1, server.requestCount)
            assertTrue(serverClosed.await(5, TimeUnit.SECONDS))
        } finally {
            session.close()
        }
    }

    @Test
    fun httpNotFoundUpgradeIsNonRetryableError() {
        server.enqueue(MockResponse().setResponseCode(404).setBody("Not Found"))

        val config =
            ConnectionConfig(host = server.hostName, port = server.port, token = "tok_test")
        val session =
            PtyTabSession(
                tabId = "tab_pty_404",
                initialConfig = config,
                initialPalette = TerminalThemePalette.Dark,
                socketClient = OkHttpPtySocketClient(),
                reconnectBaseDelayMs = 30L,
                reconnectMaxDelayMs = 60L,
            )

        try {
            session.connect()
            waitUntil { session.uiState.value.connectionState == PtyConnectionState.ERROR }
            Thread.sleep(150)
            assertEquals(PtyConnectionState.ERROR, session.uiState.value.connectionState)
            assertEquals(1, server.requestCount)
        } finally {
            session.close()
        }
    }

    @Test
    fun restartWhileDisconnectedSendsRestartPayloadAndSpawnsFreshSession() {
        val firstClosed = CountDownLatch(1)
        val secondRestartReceived = CountDownLatch(1)
        var secondSocket: WebSocket? = null
        val secondTexts = CopyOnWriteArrayList<String>()

        server.enqueue(
            MockResponse()
                .withWebSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            webSocket.send(
                                """{"type":"ready","sessionId":"sess_dead","cols":80,"rows":24,""" +
                                    """"baseSeq":0,"nextSeq":0,"replayFrom":0,"truncated":false,"running":false,"exitCode":0}""",
                            )
                            webSocket.send("""{"type":"replay_end","seq":0}""")
                            webSocket.close(1000, "idle exit")
                        }

                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                            firstClosed.countDown()
                        }
                    },
                ),
        )
        server.enqueue(
            MockResponse()
                .withWebSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            secondSocket = webSocket
                            // Daemon initially reattaches to the old exited session before reading
                            // client restart.
                            webSocket.send(
                                """{"type":"ready","sessionId":"sess_dead","cols":80,"rows":24,""" +
                                    """"baseSeq":0,"nextSeq":0,"replayFrom":0,"truncated":false,"running":false,"exitCode":0}""",
                            )
                            webSocket.send("""{"type":"replay_end","seq":0}""")
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            secondTexts.add(text)
                            if (text.contains("\"type\":\"restart\"")) {
                                webSocket.send(
                                    """{"type":"ready","sessionId":"sess_fresh","cols":80,"rows":24,""" +
                                        """"baseSeq":0,"nextSeq":5,"replayFrom":0,"truncated":true,"running":true}""",
                                )
                                webSocket.send(packOutput(0L, "FRESH"))
                                webSocket.send("""{"type":"replay_end","seq":5}""")
                                secondRestartReceived.countDown()
                            }
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(1000, null)
                        }
                    },
                ),
        )

        val config =
            ConnectionConfig(host = server.hostName, port = server.port, token = "tok_test")
        val session =
            PtyTabSession(
                tabId = "tab_pty_restart",
                initialConfig = config,
                initialPalette = TerminalThemePalette.Dark,
                socketClient = OkHttpPtySocketClient(),
                frameFlushIntervalMs = 5L,
            )

        try {
            session.connect()
            assertTrue(firstClosed.await(5, TimeUnit.SECONDS))
            waitUntil { session.uiState.value.connectionState == PtyConnectionState.EXITED }
            // Ensure client observed the close before calling restart().
            Thread.sleep(60)

            session.restart()
            assertTrue(
                "Expected restart payload on reconnect",
                secondRestartReceived.await(5, TimeUnit.SECONDS),
            )
            assertTrue(secondTexts.any { it.contains("\"type\":\"restart\"") })
            waitUntil {
                session.uiState.value.connectionState == PtyConnectionState.CONNECTED &&
                    session.uiState.value.sessionId == "sess_fresh" &&
                    session.uiState.value.frame?.toPlainText()?.contains("FRESH") == true
            }
        } finally {
            session.close()
            secondSocket?.close(1000, null)
        }
    }

    @Test
    fun serverSwitchClosesOldSessionsAndDoesNotReconnectToNewHost() {
        val opened = CountDownLatch(1)
        val closed = CountDownLatch(1)
        server.enqueue(
            MockResponse()
                .withWebSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            webSocket.send(
                                """{"type":"ready","sessionId":"sess_old","cols":80,"rows":24,""" +
                                    """"baseSeq":0,"nextSeq":0,"replayFrom":0,"truncated":false,"running":true}""",
                            )
                            webSocket.send("""{"type":"replay_end","seq":0}""")
                            opened.countDown()
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(1000, null)
                            closed.countDown()
                        }
                    },
                ),
        )

        val manager = PtySessionManager(socketClient = OkHttpPtySocketClient())
        val cfgA = ConnectionConfig(host = server.hostName, port = server.port, token = "tok_a")
        val cfgB = ConnectionConfig(host = "127.0.0.1", port = server.port + 1, token = "tok_b")

        try {
            val oldSession = manager.getOrCreate("tab_switch", cfgA, TerminalThemePalette.Dark)
            oldSession.ensureConnected()
            assertTrue(opened.await(5, TimeUnit.SECONDS))

            // Switching server host/port closes the old session instead of reconnecting it.
            manager.updateConfig(cfgB)
            assertTrue(
                "Expected old PTY WebSocket to close on server switch",
                closed.await(5, TimeUnit.SECONDS),
            )

            val newSession = manager.getOrCreate("tab_switch", cfgB, TerminalThemePalette.Dark)
            assertNotSame(oldSession, newSession)
        } finally {
            manager.closeAll()
        }
    }

    @Test
    fun sendTextWithLatchedCtrlEncodesPunctuationAndGuardsClosedSession() {
        val receivedBytes = CopyOnWriteArrayList<ByteArray>()
        val opened = CountDownLatch(1)
        var serverSocket: WebSocket? = null

        server.enqueue(
            MockResponse()
                .withWebSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            serverSocket = webSocket
                            webSocket.send(
                                """{"type":"ready","sessionId":"sess_ctrl","cols":80,"rows":24,""" +
                                    """"baseSeq":0,"nextSeq":0,"replayFrom":0,"truncated":false,"running":true}""",
                            )
                            webSocket.send("""{"type":"replay_end","seq":0}""")
                            opened.countDown()
                        }

                        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                            receivedBytes.add(bytes.toByteArray())
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(1000, null)
                        }
                    },
                ),
        )

        val config =
            ConnectionConfig(host = server.hostName, port = server.port, token = "tok_test")
        val session =
            PtyTabSession(
                tabId = "tab_pty_ctrl",
                initialConfig = config,
                initialPalette = TerminalThemePalette.Dark,
                socketClient = OkHttpPtySocketClient(),
            )

        try {
            session.connect()
            assertTrue(opened.await(5, TimeUnit.SECONDS))
            waitUntil { session.uiState.value.connectionState == PtyConnectionState.CONNECTED }

            session.sendText("@", latchedMods = GhosttyMods.CTRL)
            session.sendText("^", latchedMods = GhosttyMods.CTRL)
            session.sendText("_", latchedMods = GhosttyMods.CTRL)

            waitUntil { receivedBytes.size >= 3 }
            assertArrayEquals(byteArrayOf(0x00), receivedBytes[0])
            assertArrayEquals(byteArrayOf(0x1E), receivedBytes[1])
            assertArrayEquals(byteArrayOf(0x1F), receivedBytes[2])

            // Calling sendText with latched modifier after close() must be a safe no-op.
            session.close()
            session.sendText("c", latchedMods = GhosttyMods.CTRL)
        } finally {
            session.close()
            serverSocket?.close(1000, null)
        }
    }

    @Test
    fun selectionAndLinkResolutionWorkEndToEndAndTypingClearsSelection() {
        val opened = CountDownLatch(1)
        var serverSocket: WebSocket? = null
        val wrappedLoginUrl = "https://login.example.com/device?user_code=ABCD-1234"
        val oscUrl = "https://docs.example.com/auth"
        val replayText =
            "Sign in: $wrappedLoginUrl\r\n" +
                "\u001b]8;;$oscUrl\u001b\\Docs Link\u001b]8;;\u001b\\\r\n" +
                "hello terminal copy\r\n"
        val replayLen = replayText.encodeToByteArray().size.toLong()

        server.enqueue(
            MockResponse()
                .withWebSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            serverSocket = webSocket
                            webSocket.send(
                                """{"type":"ready","sessionId":"sess_sel","cols":32,"rows":8,""" +
                                    """"baseSeq":0,"nextSeq":$replayLen,"replayFrom":0,""" +
                                    """"truncated":false,"running":true}""",
                            )
                            webSocket.send(packOutput(0L, replayText))
                            webSocket.send("""{"type":"replay_end","seq":$replayLen}""")
                            opened.countDown()
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(1000, null)
                        }
                    },
                ),
        )

        val config =
            ConnectionConfig(host = server.hostName, port = server.port, token = "tok_test")
        val session =
            PtyTabSession(
                tabId = "tab_pty_sel",
                initialConfig = config,
                initialPalette = TerminalThemePalette.Dark,
                socketClient = OkHttpPtySocketClient(),
            )

        try {
            session.resize(cols = 32, rows = 8)
            session.connect()
            assertTrue(opened.await(5, TimeUnit.SECONDS))
            waitUntil {
                session.uiState.value.frame?.toPlainText()?.contains("hello terminal copy") == true
            }

            // Resolve wrapped plain-text login URL from its wrapped continuation on row 1.
            assertEquals(wrappedLoginUrl, session.resolveLinkAt(col = 5, row = 1))
            // Resolve OSC 8 hyperlink on row 2.
            assertEquals(oscUrl, session.resolveLinkAt(col = 2, row = 2))
            // Non-link text returns null.
            assertEquals(null, session.resolveLinkAt(col = 1, row = 3))

            // Word selection and drag extension on row 3 ("hello terminal copy").
            assertTrue(session.selectWord(col = 7, row = 3))
            assertEquals("terminal", session.getSelectionText())
            assertTrue(session.uiState.value.frame?.selection != null)

            assertTrue(session.extendSelection(col = 18, row = 3))
            assertEquals("terminal copy", session.getSelectionText())

            // Sending user input automatically clears active selection.
            session.sendText("ls\n")
            assertEquals(null, session.uiState.value.frame?.selection)
            assertEquals(null, session.getSelectionText())
        } finally {
            session.close()
            serverSocket?.close(1000, null)
        }
    }

    @Test
    fun pasteTextEnforcesSafetyBracketsAndClearsSelectionAndBlankCellSelectionIsEmpty() {
        val receivedBinaries = CopyOnWriteArrayList<String>()
        val opened = CountDownLatch(1)
        var serverSocket: WebSocket? = null
        val prompt = "user@vm:~$ "
        val promptLen = prompt.encodeToByteArray().size.toLong()

        server.enqueue(
            MockResponse()
                .withWebSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            serverSocket = webSocket
                            webSocket.send(
                                """{"type":"ready","sessionId":"sess_paste","cols":40,"rows":8,""" +
                                    """"baseSeq":0,"nextSeq":$promptLen,"replayFrom":0,""" +
                                    """"truncated":false,"running":true}""",
                            )
                            webSocket.send(packOutput(0L, prompt))
                            webSocket.send("""{"type":"replay_end","seq":$promptLen}""")
                            opened.countDown()
                        }

                        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                            receivedBinaries.add(bytes.utf8())
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(1000, null)
                        }
                    },
                ),
        )

        val config =
            ConnectionConfig(host = server.hostName, port = server.port, token = "tok_test")
        val session =
            PtyTabSession(
                tabId = "tab_pty_paste",
                initialConfig = config,
                initialPalette = TerminalThemePalette.Dark,
                socketClient = OkHttpPtySocketClient(),
                frameFlushIntervalMs = 5L,
            )

        try {
            session.resize(cols = 40, rows = 8)
            session.connect()
            assertTrue(opened.await(5, TimeUnit.SECONDS))
            waitUntil {
                session.uiState.value.frame?.toPlainText()?.contains("user@vm:~$") == true
            }

            // Selecting an empty cell below the prompt yields blank text so UI shows Paste menu.
            assertTrue(session.selectWord(col = 5, row = 4))
            assertTrue(session.getSelectionText().isNullOrBlank())

            // Safe single-line paste sends immediately and clears active selection.
            assertEquals(PtyPasteOutcome.Sent, session.pasteText("echo ok", allowUnsafe = false))
            assertEquals(null, session.uiState.value.frame?.selection)
            waitUntil { receivedBinaries.contains("echo ok") }

            // Multiline paste without bracketed paste requires confirmation first.
            val unsafeOutcome = session.pasteText("echo 1\necho 2", allowUnsafe = false)
            assertEquals(PtyPasteOutcome.NeedsConfirmation("echo 1\necho 2"), unsafeOutcome)
            assertEquals(1, receivedBinaries.size)

            // Confirming unsafe paste sends the payload.
            assertEquals(
                PtyPasteOutcome.Sent,
                session.pasteText("echo 1\necho 2", allowUnsafe = true),
            )
            waitUntil { receivedBinaries.size >= 2 }

            // Enabling bracketed paste mode allows multiline paste wrapped in ESC[200~..ESC[201~.
            serverSocket!!.send(packOutput(promptLen, "\u001b[?2004h "))
            waitUntil { session.uiState.value.appliedSeq > promptLen }
            assertEquals(
                PtyPasteOutcome.Sent,
                session.pasteText("line1\nline2", allowUnsafe = false),
            )
            waitUntil { receivedBinaries.contains("\u001b[200~line1\nline2\u001b[201~") }
        } finally {
            session.close()
            serverSocket?.close(1000, null)
        }
    }

    @Test
    fun concurrentVtFloodWithUiInputScrollAndLinkResolveCompletesWithoutDeadlock() {
        val receivedBinaries = CopyOnWriteArrayList<ByteArray>()
        val opened = CountDownLatch(1)
        var serverSocket: WebSocket? = null

        server.enqueue(
            MockResponse()
                .withWebSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            serverSocket = webSocket
                            webSocket.send(
                                """{"type":"ready","sessionId":"sess_conc","cols":80,"rows":24,""" +
                                    """"baseSeq":0,"nextSeq":0,"replayFrom":0,"truncated":false,"running":true}""",
                            )
                            webSocket.send("""{"type":"replay_end","seq":0}""")
                            opened.countDown()
                        }

                        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                            receivedBinaries.add(bytes.toByteArray())
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(1000, null)
                        }
                    },
                ),
        )

        val config =
            ConnectionConfig(host = server.hostName, port = server.port, token = "tok_test")
        val session =
            PtyTabSession(
                tabId = "tab_pty_conc",
                initialConfig = config,
                initialPalette = TerminalThemePalette.Dark,
                socketClient = OkHttpPtySocketClient(),
                frameFlushIntervalMs = 2L,
            )

        try {
            session.connect()
            assertTrue(opened.await(5, TimeUnit.SECONDS))
            waitUntil { session.chromeState.value.connectionState == PtyConnectionState.CONNECTED }

            val chunk =
                "Compiling mod (src/a.rs:10:2) https://example.com/build/123 ok\r\n"
                    .repeat(30)
                    .encodeToByteArray()
            val producerDone = CountDownLatch(1)
            val producer = Thread {
                try {
                    var nextSeq = 0L
                    repeat(40) {
                        val framed = ByteArray(8 + chunk.size)
                        java.nio.ByteBuffer.wrap(framed, 0, 8)
                            .order(java.nio.ByteOrder.BIG_ENDIAN)
                            .putLong(nextSeq)
                        chunk.copyInto(framed, destinationOffset = 8)
                        nextSeq += chunk.size
                        serverSocket?.send(framed.toByteString())
                    }
                } finally {
                    producerDone.countDown()
                }
            }
            producer.start()

            repeat(40) { i ->
                session.sendText("x")
                session.scrollLines(if (i % 2 == 0) -1 else 1)
                session.resolveLinkAt(col = 5, row = 5)
            }
            session.scrollToBottom()

            assertTrue("VT producer thread stalled", producerDone.await(10, TimeUnit.SECONDS))
            waitUntil { receivedBinaries.size >= 40 }
            waitUntil { session.frameState.value?.detectedLinks != null }
            val latestFrame = session.frameState.value
            assertTrue(
                "Expected frames with precomputed detectedLinks",
                latestFrame?.detectedLinks != null,
            )
        } finally {
            session.close()
            serverSocket?.close(1000, null)
        }
    }

    @Test
    fun scrollToTopJumpsViewportToTopOfScrollbackAndScrollToBottomReturns() {
        val opened = CountDownLatch(1)
        var serverSocket: WebSocket? = null

        server.enqueue(
            MockResponse()
                .withWebSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            serverSocket = webSocket
                            val lines =
                                (1..40).joinToString(separator = "\r\n", postfix = "\r\n") { i ->
                                    "SCROLL_LINE_$i"
                                }
                            val len = lines.encodeToByteArray().size.toLong()
                            webSocket.send(
                                """{"type":"ready","sessionId":"sess_scroll","cols":40,"rows":10,""" +
                                    """"baseSeq":0,"nextSeq":$len,"replayFrom":0,"truncated":false,"running":true}""",
                            )
                            webSocket.send(packOutput(0L, lines))
                            webSocket.send("""{"type":"replay_end","seq":$len}""")
                            opened.countDown()
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(1000, null)
                        }
                    },
                ),
        )

        val config = ConnectionConfig(host = server.hostName, port = server.port, token = "tok")
        val session =
            PtyTabSession(
                tabId = "tab_pty_scroll_top",
                initialConfig = config,
                initialPalette = TerminalThemePalette.Dark,
                socketClient = OkHttpPtySocketClient(),
                frameFlushIntervalMs = 2L,
            )

        try {
            session.connect()
            assertTrue(opened.await(5, TimeUnit.SECONDS))
            waitUntil {
                val frame = session.frameState.value
                frame != null &&
                    frame.scrollbar.total > frame.scrollbar.len &&
                    frame.scrollbar.isAtBottom
            }

            session.scrollToTop()
            waitUntil {
                val frame = session.frameState.value
                frame != null &&
                    frame.scrollbar.offset == 0 &&
                    !frame.scrollbar.isAtBottom &&
                    session.chromeState.value.showScrollToBottom
            }
            val topRowText =
                session.frameState.value!!.grid.first().cells.joinToString("") { it.text }.trim()
            assertEquals("SCROLL_LINE_1", topRowText)

            session.scrollToBottom()
            waitUntil {
                val frame = session.frameState.value
                frame != null &&
                    frame.scrollbar.isAtBottom &&
                    !session.chromeState.value.showScrollToBottom
            }
        } finally {
            session.close()
            serverSocket?.close(1000, null)
        }
    }

    @Test
    fun unknownServerControlFrameIsIgnoredCleanly() {
        val opened = CountDownLatch(1)
        var serverSocket: WebSocket? = null

        server.enqueue(
            MockResponse()
                .withWebSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            serverSocket = webSocket
                            webSocket.send(
                                """{"type":"ready","sessionId":"sess_unknown","cols":80,"rows":24,""" +
                                    """"baseSeq":0,"nextSeq":2,"replayFrom":0,"truncated":false,"running":true}""",
                            )
                            webSocket.send(
                                """{"nested":{"items":[1,2]},"type":"future_control","flag":true}""",
                            )
                            webSocket.send(packOutput(0L, "OK"))
                            webSocket.send("""{"type":"replay_end","seq":2}""")
                            opened.countDown()
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(1000, null)
                        }
                    },
                ),
        )

        val config =
            ConnectionConfig(host = server.hostName, port = server.port, token = "tok_test")
        val session =
            PtyTabSession(
                tabId = "tab_pty_unknown_ctrl",
                initialConfig = config,
                initialPalette = TerminalThemePalette.Dark,
                socketClient = OkHttpPtySocketClient(),
                frameFlushIntervalMs = 5L,
            )

        try {
            session.connect()
            assertTrue(opened.await(5, TimeUnit.SECONDS))
            waitUntil {
                session.uiState.value.connectionState == PtyConnectionState.CONNECTED &&
                    !session.uiState.value.isReplaying &&
                    session.uiState.value.frame?.toPlainText()?.contains("OK") == true
            }
            // Send another unknown control frame while live and ensure subsequent output renders.
            val liveSocket = requireNotNull(serverSocket)
            liveSocket.send("""{"type":"another_future_event","value":42}""")
            liveSocket.send(packOutput(2L, " STILL_LIVE"))
            waitUntil {
                session.uiState.value.frame?.toPlainText()?.contains("OK STILL_LIVE") == true
            }
            assertEquals(PtyConnectionState.CONNECTED, session.uiState.value.connectionState)
        } finally {
            session.close()
            serverSocket?.close(1000, null)
        }
    }

    private class FakePtyWebSocket(
        val request: PtyConnectRequest,
        val listener: WebSocketListener,
    ) : WebSocket {
        val cancelCount = AtomicInteger(0)
        val closeEvents = CopyOnWriteArrayList<Pair<Int, String?>>()
        @Volatile var isClosedOrCanceled = false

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

        override fun send(text: String): Boolean = !isClosedOrCanceled

        override fun send(bytes: ByteString): Boolean = !isClosedOrCanceled

        override fun close(code: Int, reason: String?): Boolean {
            if (isClosedOrCanceled) return false
            isClosedOrCanceled = true
            closeEvents.add(code to reason)
            listener.onClosed(this, code, reason.orEmpty())
            return true
        }

        override fun cancel() {
            cancelCount.incrementAndGet()
            if (isClosedOrCanceled) return
            isClosedOrCanceled = true
            listener.onFailure(this, java.io.IOException("canceled"), null)
        }

        fun sendReady(
            sessionId: String,
            replayFrom: Long,
            nextSeq: Long,
            truncated: Boolean = false,
            running: Boolean = true,
        ) {
            listener.onMessage(
                this,
                """{"type":"ready","sessionId":"$sessionId","cols":80,"rows":24,""" +
                    """"baseSeq":0,"nextSeq":$nextSeq,"replayFrom":$replayFrom,""" +
                    """"truncated":$truncated,"running":$running}""",
            )
        }

        fun sendOutput(startSeq: Long, text: String) {
            val payload = text.encodeToByteArray()
            val buf = ByteBuffer.allocate(8 + payload.size).order(ByteOrder.BIG_ENDIAN)
            buf.putLong(startSeq)
            buf.put(payload)
            listener.onMessage(this, buf.array().toByteString())
        }

        fun sendReplayEnd(seq: Long) {
            listener.onMessage(this, """{"type":"replay_end","seq":$seq}""")
        }

        fun dropFromServer(code: Int = 1011, reason: String = "dropped") {
            if (isClosedOrCanceled) return
            isClosedOrCanceled = true
            listener.onClosed(this, code, reason)
        }
    }

    private class FakePtySocketClient : PtySocketClient {
        val sockets = CopyOnWriteArrayList<FakePtyWebSocket>()

        override fun openPtySocket(
            request: PtyConnectRequest,
            listener: WebSocketListener,
        ): WebSocket = FakePtyWebSocket(request, listener).also { sockets.add(it) }
    }

    @Test
    fun okHttpPtySocketClientDefaultsAlignPingTo25SecondsAndZeroReadTimeout() {
        val client = OkHttpPtySocketClient.defaultClient()
        assertEquals(25_000, client.pingIntervalMillis)
        assertEquals(0, client.readTimeoutMillis)
    }

    @Test
    fun loopbackHostDetectionAcceptsValidLoopbackAndRejectsNonLoopback() {
        assertTrue(isLoopbackHost("127.0.0.1"))
        assertTrue(isLoopbackHost("127.0.1.1"))
        assertTrue(isLoopbackHost("127.255.255.254"))
        assertTrue(isLoopbackHost("::1"))
        assertTrue(isLoopbackHost("[::1]"))
        assertTrue(isLoopbackHost("0:0:0:0:0:0:0:1"))
        assertTrue(isLoopbackHost("localhost"))
        assertTrue(isLoopbackHost(" LOCALHOST. "))

        assertFalse(isLoopbackHost("100.64.0.10"))
        assertFalse(isLoopbackHost("128.0.0.1"))
        assertFalse(isLoopbackHost("127.0.0.999"))
        assertFalse(isLoopbackHost("127.example.com"))
        assertFalse(isLoopbackHost("localhost.evil.com"))
        assertFalse(isLoopbackHost(""))
    }

    @Test
    fun jitteredBackoffAndWatchdogBackoffBoundsAndCaps() {
        assertEquals(225L, computePtyReconnectDelayMs(0, 300L, 15_000L) { 0.0 })
        assertEquals(300L, computePtyReconnectDelayMs(0, 300L, 15_000L) { 0.5 })
        assertEquals(375L, computePtyReconnectDelayMs(0, 300L, 15_000L) { 1.0 })
        assertEquals(1_200L, computePtyReconnectDelayMs(2, 300L, 15_000L) { 0.5 })
        assertEquals(11_250L, computePtyReconnectDelayMs(10, 300L, 15_000L) { 0.0 })
        assertEquals(15_000L, computePtyReconnectDelayMs(10, 300L, 15_000L) { 1.0 })
        assertEquals(15_000L, computePtyReconnectDelayMs(20, Long.MAX_VALUE / 2, 15_000L) { 1.0 })
        assertEquals(0L, computePtyReconnectDelayMs(0, 0L, 15_000L) { 0.5 })

        assertEquals(10_000L, computePtyWatchdogTimeoutMs(10_000L, 0))
        assertEquals(20_000L, computePtyWatchdogTimeoutMs(10_000L, 1))
        assertEquals(30_000L, computePtyWatchdogTimeoutMs(10_000L, 2))
        assertEquals(30_000L, computePtyWatchdogTimeoutMs(10_000L, 5))
        assertEquals(0L, computePtyWatchdogTimeoutMs(0L, 2))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun hiddenTabGrace60sCancelsOnReturnAndResumesIncrementallyAfterExpiry() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fakeClient = FakePtySocketClient()
        val remoteConfig = ConnectionConfig(host = "vm.example.com", port = 7501, token = "tok")
        val manager =
            PtySessionManager(
                socketClient = fakeClient,
                ioDispatcher = dispatcher,
                randomUnit = { 0.5 },
                clockMs = { testScheduler.currentTime },
            )
        try {
            val session = manager.getOrCreate("tab_hide", remoteConfig, TerminalThemePalette.Dark)
            manager.setActiveTab("tab_hide")
            session.ensureConnected()
            runCurrent()
            val ws1 = fakeClient.sockets[0]
            ws1.sendReady("sess_hide", replayFrom = 0L, nextSeq = 5L)
            ws1.sendOutput(0L, "FIRST")
            ws1.sendReplayEnd(5L)
            runCurrent()
            assertEquals(PtyConnectionState.CONNECTED, session.uiState.value.connectionState)
            assertEquals(5L, session.uiState.value.appliedSeq)

            // Hidden for 59_999ms (<60s) then shown again -> zero disconnects.
            manager.setActiveTab("tab_chat")
            testScheduler.advanceTimeBy(59_999L)
            runCurrent()
            assertTrue(ws1.closeEvents.isEmpty())
            assertEquals(0, ws1.cancelCount.get())
            manager.setActiveTab("tab_hide")
            testScheduler.advanceTimeBy(60_000L)
            runCurrent()
            assertEquals(1, fakeClient.sockets.size)
            assertTrue(ws1.closeEvents.isEmpty())
            assertEquals(PtyConnectionState.CONNECTED, session.uiState.value.connectionState)

            // Hidden for full 60_000ms -> graceful 1000 close preserving state.
            manager.setActiveTab("tab_chat")
            testScheduler.advanceTimeBy(59_999L)
            runCurrent()
            assertTrue(ws1.closeEvents.isEmpty())
            testScheduler.advanceTimeBy(1L)
            runCurrent()
            assertEquals(listOf(1000 to "Tab hidden"), ws1.closeEvents.toList())
            assertEquals(PtyConnectionState.IDLE, session.uiState.value.connectionState)
            assertEquals("sess_hide", session.uiState.value.sessionId)
            assertEquals(5L, session.uiState.value.appliedSeq)
            assertTrue(session.uiState.value.frame?.toPlainText()?.contains("FIRST") == true)

            // Returning resumes incrementally with sessionId + afterSeq.
            manager.setActiveTab("tab_hide")
            runCurrent()
            assertEquals(2, fakeClient.sockets.size)
            val ws2 = fakeClient.sockets[1]
            assertEquals("sess_hide", ws2.request.sessionId)
            assertEquals(5L, ws2.request.afterSeq)
            ws2.sendReady("sess_hide", replayFrom = 5L, nextSeq = 12L)
            ws2.sendOutput(5L, " SECOND")
            ws2.sendReplayEnd(12L)
            runCurrent()
            assertEquals(12L, session.uiState.value.appliedSeq)
            assertTrue(session.uiState.value.frame?.toPlainText()?.contains("FIRST SECOND") == true)
        } finally {
            manager.closeAll()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun backgroundGrace30sCancelsOnReturnAndResumesIncrementallyAfterExpiry() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fakeClient = FakePtySocketClient()
        val remoteConfig = ConnectionConfig(host = "vm.example.com", port = 7501, token = "tok")
        val session =
            PtyTabSession(
                tabId = "tab_bg",
                initialConfig = remoteConfig,
                initialPalette = TerminalThemePalette.Dark,
                socketClient = fakeClient,
                ioDispatcher = dispatcher,
                randomUnit = { 0.5 },
                clockMs = { testScheduler.currentTime },
            )
        try {
            session.connect()
            runCurrent()
            val ws1 = fakeClient.sockets[0]
            ws1.sendReady("sess_bg", replayFrom = 0L, nextSeq = 4L)
            ws1.sendOutput(0L, "BASE")
            ws1.sendReplayEnd(4L)
            runCurrent()

            // Background for 29_999ms -> canceled on foreground return with zero disconnects.
            session.onForegroundChanged(false)
            testScheduler.advanceTimeBy(29_999L)
            runCurrent()
            assertTrue(ws1.closeEvents.isEmpty())
            session.onForegroundChanged(true)
            testScheduler.advanceTimeBy(30_000L)
            runCurrent()
            assertEquals(1, fakeClient.sockets.size)
            assertTrue(ws1.closeEvents.isEmpty())

            // Background for full 30_000ms -> graceful 1000 close preserving state.
            session.onForegroundChanged(false)
            testScheduler.advanceTimeBy(30_000L)
            runCurrent()
            assertEquals(listOf(1000 to "App backgrounded"), ws1.closeEvents.toList())
            assertEquals(PtyConnectionState.IDLE, session.uiState.value.connectionState)
            assertEquals("sess_bg", session.uiState.value.sessionId)
            assertEquals(4L, session.uiState.value.appliedSeq)

            // Foreground resumes incrementally via afterSeq.
            session.onForegroundChanged(true)
            runCurrent()
            val ws2 = fakeClient.sockets[1]
            assertEquals("sess_bg", ws2.request.sessionId)
            assertEquals(4L, ws2.request.afterSeq)
            ws2.sendReady("sess_bg", replayFrom = 4L, nextSeq = 10L)
            ws2.sendOutput(4L, " AFTER")
            ws2.sendReplayEnd(10L)
            runCurrent()
            assertTrue(session.uiState.value.frame?.toPlainText()?.contains("BASE AFTER") == true)
        } finally {
            session.close()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun observeWorkspaceTracksActiveTabWhilePreservingStandaloneEnsureConnected() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fakeClient = FakePtySocketClient()
        val remoteConfig = ConnectionConfig(host = "vm.example.com", port = 7501, token = "tok")
        val ptyTab =
            TabRecord(
                id = "pty-1",
                title = "Shell",
                agent = AgentKind.Shell,
                shellMode = ShellMode.PTY,
                cwd = "/tmp",
            )
        val chatTab =
            TabRecord(
                id = "chat-1",
                title = "Chat",
                agent = AgentKind.Claude,
                cwd = "/tmp",
            )
        val chrome =
            MutableStateFlow(
                WorkspaceChromeState(
                    config = remoteConfig,
                    connectionState = ConnectionState.CONNECTED,
                    tabs = listOf(ptyTab, chatTab),
                    selectedTabId = null,
                ),
            )
        val manager =
            PtySessionManager(
                socketClient = fakeClient,
                ioDispatcher = dispatcher,
                clockMs = { testScheduler.currentTime },
            )
        val observeScope = kotlinx.coroutines.CoroutineScope(dispatcher)
        try {
            manager.observeWorkspace(observeScope, chrome)
            runCurrent()
            val session = manager.getOrCreate("pty-1", remoteConfig, TerminalThemePalette.Dark)
            session.ensureConnected()
            runCurrent()
            assertEquals(1, fakeClient.sockets.size)
            val ws1 = fakeClient.sockets[0]
            ws1.sendReady("sess_obs", replayFrom = 0L, nextSeq = 2L)
            ws1.sendOutput(0L, "HI")
            ws1.sendReplayEnd(2L)
            runCurrent()

            chrome.value = chrome.value.copy(selectedTabId = "chat-1")
            runCurrent()
            testScheduler.advanceTimeBy(60_000L)
            runCurrent()
            assertEquals(listOf(1000 to "Tab hidden"), ws1.closeEvents.toList())

            chrome.value = chrome.value.copy(selectedTabId = "pty-1")
            runCurrent()
            assertEquals(2, fakeClient.sockets.size)
        } finally {
            observeScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            manager.closeAll()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun networkRoamingPreservesConnectedSocketAcceleratesConnectingAndReconnecting() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fakeClient = FakePtySocketClient()
        val remoteConfig = ConnectionConfig(host = "100.64.0.10", port = 7501, token = "tok")
        val session =
            PtyTabSession(
                tabId = "tab_roam",
                initialConfig = remoteConfig,
                initialPalette = TerminalThemePalette.Dark,
                socketClient = fakeClient,
                ioDispatcher = dispatcher,
                reconnectBaseDelayMs = 300L,
                reconnectMaxDelayMs = 15_000L,
                randomUnit = { 0.5 },
                clockMs = { testScheduler.currentTime },
            )
        try {
            session.connect()
            runCurrent()
            val ws1 = fakeClient.sockets[0]

            // While CONNECTING (pre-Ready), networkChanged accelerates replacement.
            session.onNetworkChanged(isOnline = true, networkChanged = true)
            runCurrent()
            assertEquals(1, ws1.cancelCount.get())
            assertEquals(2, fakeClient.sockets.size)
            val ws2 = fakeClient.sockets[1]

            // Once Ready arrives (even during replay), networkChanged causes ZERO cancels.
            ws2.sendReady("sess_roam", replayFrom = 0L, nextSeq = 4L)
            runCurrent()
            session.onNetworkChanged(isOnline = true, networkChanged = true)
            runCurrent()
            assertEquals(0, ws2.cancelCount.get())
            assertEquals(2, fakeClient.sockets.size)

            ws2.sendOutput(0L, "LIVE")
            ws2.sendReplayEnd(4L)
            runCurrent()
            session.onNetworkChanged(isOnline = true, networkChanged = true)
            session.onNetworkChanged(isOnline = false, networkChanged = false)
            session.onNetworkChanged(isOnline = true, networkChanged = true)
            runCurrent()
            assertEquals(0, ws2.cancelCount.get())
            assertEquals(2, fakeClient.sockets.size)
            assertEquals(PtyConnectionState.CONNECTED, session.uiState.value.connectionState)

            // Offline pauses retries when socket drops.
            session.onNetworkChanged(isOnline = false, networkChanged = false)
            ws2.dropFromServer()
            testScheduler.advanceTimeBy(30_000L)
            runCurrent()
            assertEquals(2, fakeClient.sockets.size)
            assertEquals(PtyConnectionState.RECONNECTING, session.uiState.value.connectionState)

            // Back online wakes immediately.
            session.onNetworkChanged(isOnline = true, networkChanged = false)
            runCurrent()
            assertEquals(3, fakeClient.sockets.size)
            val ws3 = fakeClient.sockets[2]

            // Drop twice to build backoff, then networkChanged cancels backoff immediately.
            ws3.dropFromServer()
            runCurrent()
            testScheduler.advanceTimeBy(300L)
            runCurrent()
            assertEquals(4, fakeClient.sockets.size)
            fakeClient.sockets[3].dropFromServer()
            runCurrent()
            // Next retry would normally wait 600ms; networkChanged wakes at t+0.
            session.onNetworkChanged(isOnline = true, networkChanged = true)
            runCurrent()
            assertEquals(5, fakeClient.sockets.size)
        } finally {
            session.close()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun offlineDoesNotPauseRetriesForLoopbackHosts() = runTest {
        val hosts = listOf("127.0.0.1", "127.0.1.1", "::1", "[::1]", "localhost")
        for (host in hosts) {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val fakeClient = FakePtySocketClient()
            val cfg = ConnectionConfig(host = host, port = 7501, token = "tok")
            val session =
                PtyTabSession(
                    tabId = "tab_lb_$host",
                    initialConfig = cfg,
                    initialPalette = TerminalThemePalette.Dark,
                    socketClient = fakeClient,
                    ioDispatcher = dispatcher,
                    reconnectBaseDelayMs = 300L,
                    randomUnit = { 0.5 },
                    clockMs = { testScheduler.currentTime },
                )
            try {
                session.connect()
                runCurrent()
                session.onNetworkChanged(isOnline = false, networkChanged = false)
                fakeClient.sockets[0].dropFromServer()
                testScheduler.advanceTimeBy(300L)
                runCurrent()
                assertEquals("Expected loopback $host to keep retrying", 2, fakeClient.sockets.size)
            } finally {
                session.close()
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun handshakeWatchdogResetsOnProgressBacksOff10s20s30sAndResetsAfterReplayEnd() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fakeClient = FakePtySocketClient()
        val cfg = ConnectionConfig(host = "vm.example.com", port = 7501, token = "tok")
        val session =
            PtyTabSession(
                tabId = "tab_wd",
                initialConfig = cfg,
                initialPalette = TerminalThemePalette.Dark,
                socketClient = fakeClient,
                ioDispatcher = dispatcher,
                reconnectBaseDelayMs = 300L,
                reconnectMaxDelayMs = 15_000L,
                handshakeTimeoutMs = 10_000L,
                randomUnit = { 0.5 },
                clockMs = { testScheduler.currentTime },
            )
        try {
            session.connect()
            runCurrent()
            val ws0 = fakeClient.sockets[0]
            // Progress at 6s, 12s, 18s keeps watchdog alive past 10s & 20s; ReplayEnd at 24s ends
            // it.
            testScheduler.advanceTimeBy(6_000L)
            runCurrent()
            ws0.sendReady("sess_wd", replayFrom = 0L, nextSeq = 4L)
            testScheduler.advanceTimeBy(6_000L)
            runCurrent()
            ws0.sendOutput(0L, "A")
            testScheduler.advanceTimeBy(6_000L)
            runCurrent()
            ws0.sendOutput(1L, "B")
            testScheduler.advanceTimeBy(6_000L)
            runCurrent()
            assertEquals(0, ws0.cancelCount.get())
            ws0.sendOutput(2L, "CD")
            ws0.sendReplayEnd(4L)
            runCurrent()
            testScheduler.advanceTimeBy(60_000L)
            runCurrent()
            assertEquals(0, ws0.cancelCount.get())
            assertEquals(1, fakeClient.sockets.size)

            // Drop to start consecutive stalled handshakes: 10s -> 20s -> 30s -> 30s cap.
            ws0.dropFromServer()
            runCurrent()
            testScheduler.advanceTimeBy(300L)
            runCurrent()
            val ws1 = fakeClient.sockets[1]
            testScheduler.advanceTimeBy(9_999L)
            runCurrent()
            assertEquals(0, ws1.cancelCount.get())
            testScheduler.advanceTimeBy(1L)
            runCurrent()
            assertEquals("1st timeout should fire at 10s", 1, ws1.cancelCount.get())

            // Reconnect delay (attempt 1 -> 600ms) then 2nd timeout at 20s.
            testScheduler.advanceTimeBy(600L)
            runCurrent()
            val ws2 = fakeClient.sockets[2]
            testScheduler.advanceTimeBy(19_999L)
            runCurrent()
            assertEquals(0, ws2.cancelCount.get())
            testScheduler.advanceTimeBy(1L)
            runCurrent()
            assertEquals("2nd timeout should fire at 20s", 1, ws2.cancelCount.get())

            // Reconnect delay (attempt 2 -> 1200ms) then 3rd timeout capped at 30s.
            testScheduler.advanceTimeBy(1_200L)
            runCurrent()
            val ws3 = fakeClient.sockets[3]
            testScheduler.advanceTimeBy(29_999L)
            runCurrent()
            assertEquals(0, ws3.cancelCount.get())
            testScheduler.advanceTimeBy(1L)
            runCurrent()
            assertEquals("3rd timeout should cap at 30s", 1, ws3.cancelCount.get())

            // Reconnect delay (attempt 3 -> 2400ms) then 4th timeout still capped at 30s.
            testScheduler.advanceTimeBy(2_400L)
            runCurrent()
            val ws4 = fakeClient.sockets[4]
            testScheduler.advanceTimeBy(29_999L)
            runCurrent()
            assertEquals(0, ws4.cancelCount.get())
            testScheduler.advanceTimeBy(1L)
            runCurrent()
            assertEquals("4th timeout should stay capped at 30s", 1, ws4.cancelCount.get())

            // Reconnect succeeds with ReplayEnd -> resets watchdog timeout back to 10s.
            testScheduler.advanceTimeBy(4_800L)
            runCurrent()
            val ws5 = fakeClient.sockets[5]
            ws5.sendReady("sess_wd", replayFrom = 4L, nextSeq = 4L)
            ws5.sendReplayEnd(4L)
            runCurrent()
            ws5.dropFromServer()
            runCurrent()
            testScheduler.advanceTimeBy(300L)
            runCurrent()
            val ws6 = fakeClient.sockets[6]
            testScheduler.advanceTimeBy(9_999L)
            runCurrent()
            assertEquals(0, ws6.cancelCount.get())
            testScheduler.advanceTimeBy(1L)
            runCurrent()
            assertEquals(
                "Watchdog must reset back to 10s after ReplayEnd",
                1,
                ws6.cancelCount.get(),
            )

            // ws6 timed out (attempt 0 -> 1), so ws7 uses a 20s watchdog. A frame arriving at t+6s
            // shifts stall expiration precisely to t+26s (6s + 20s) without resetting backoff.
            // ws5.dropFromServer() used attempt 0 and incremented reconnectAttempt to 1, so after
            // ws6 times out its reconnect waits 600ms before opening ws7.
            testScheduler.advanceTimeBy(600L)
            runCurrent()
            val ws7 = fakeClient.sockets[7]
            testScheduler.advanceTimeBy(6_000L)
            runCurrent()
            ws7.sendReady("sess_wd", replayFrom = 4L, nextSeq = 5L)
            testScheduler.advanceTimeBy(19_999L)
            runCurrent()
            assertEquals(0, ws7.cancelCount.get())
            testScheduler.advanceTimeBy(1L)
            runCurrent()
            assertEquals(1, ws7.cancelCount.get())
        } finally {
            session.close()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun handshakeWatchdogDisabledWhenZeroAndStaleGenerationIsNoOp() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fakeClient = FakePtySocketClient()
        val cfg = ConnectionConfig(host = "vm.example.com", port = 7501, token = "tok")
        val disabled =
            PtyTabSession(
                tabId = "tab_wd_off",
                initialConfig = cfg,
                initialPalette = TerminalThemePalette.Dark,
                socketClient = fakeClient,
                ioDispatcher = dispatcher,
                handshakeTimeoutMs = 0L,
                clockMs = { testScheduler.currentTime },
            )
        try {
            disabled.connect()
            runCurrent()
            testScheduler.advanceTimeBy(120_000L)
            runCurrent()
            assertEquals(0, fakeClient.sockets[0].cancelCount.get())
        } finally {
            disabled.close()
        }

        val staleClient = FakePtySocketClient()
        val active =
            PtyTabSession(
                tabId = "tab_wd_stale",
                initialConfig = cfg,
                initialPalette = TerminalThemePalette.Dark,
                socketClient = staleClient,
                ioDispatcher = dispatcher,
                handshakeTimeoutMs = 10_000L,
                clockMs = { testScheduler.currentTime },
            )
        try {
            active.connect()
            runCurrent()
            testScheduler.advanceTimeBy(5_000L)
            active.connect() // Replaces generation 1 before its 10s timer fires.
            runCurrent()
            testScheduler.advanceTimeBy(5_000L)
            runCurrent()
            assertEquals(0, staleClient.sockets[1].cancelCount.get())
            active.close()
            testScheduler.advanceTimeBy(30_000L)
            runCurrent()
            assertEquals(2, staleClient.sockets.size)
        } finally {
            active.close()
        }
    }

    @Test
    fun okHttpAcceptsServerMaxWindowBits12AndInflatesMultiFrameBinaryPtyBursts() {
        val clientExtensions = AtomicReference<String>("")
        val serverError = AtomicReference<Throwable?>(null)
        val burst1 = "BURST_1:" + "ABCDEFGHIJ0123456789".repeat(20) + "\r\n"
        val burst2 = "BURST_2:" + "ABCDEFGHIJ0123456789".repeat(20) + "\r\n"
        val burst3 = "BURST_3:" + "KLMNOPQRST9876543210".repeat(20) + "\r\n"
        val len1 = burst1.encodeToByteArray().size.toLong()
        val len2 = burst2.encodeToByteArray().size.toLong()
        val totalLen = len1 + len2 + burst3.encodeToByteArray().size.toLong()
        val deflateServer = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val serverThread =
            Thread(
                {
                    try {
                        deflateServer.accept().use { socket ->
                            socket.soTimeout = 5_000
                            val input = BufferedInputStream(socket.getInputStream())
                            val output = socket.getOutputStream()
                            val reqHeaders = readHttpHeaders(input)
                            val wsKey =
                                reqHeaders["sec-websocket-key"]
                                    ?: error("Missing Sec-WebSocket-Key")
                            clientExtensions.set(reqHeaders["sec-websocket-extensions"].orEmpty())
                            val accept = computeWsAccept(wsKey)
                            val response = buildString {
                                append("HTTP/1.1 101 Switching Protocols\r\n")
                                append("Upgrade: websocket\r\n")
                                append("Connection: Upgrade\r\n")
                                append("Sec-WebSocket-Accept: ").append(accept).append("\r\n")
                                append(
                                    "Sec-WebSocket-Extensions: permessage-deflate; " +
                                        "server_max_window_bits=12; client_no_context_takeover\r\n",
                                )
                                append("\r\n")
                            }
                            output.write(response.toByteArray(Charsets.US_ASCII))
                            output.flush()

                            val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
                            try {
                                val ready =
                                    """{"type":"ready","sessionId":"sess_deflate","cols":80,"rows":24,""" +
                                        """"baseSeq":0,"nextSeq":$totalLen,"replayFrom":0,""" +
                                        """"truncated":false,"running":true}"""
                                writeWsFrame(
                                    output,
                                    opcode = 0x1,
                                    payload = ready.toByteArray(Charsets.UTF_8),
                                    compressed = false,
                                )
                                writeWsFrame(
                                    output,
                                    opcode = 0x2,
                                    payload =
                                        deflateSync(deflater, packOutput(0L, burst1).toByteArray()),
                                    compressed = true,
                                )
                                writeWsFrame(
                                    output,
                                    opcode = 0x2,
                                    payload =
                                        deflateSync(
                                            deflater,
                                            packOutput(len1, burst2).toByteArray(),
                                        ),
                                    compressed = true,
                                )
                                writeWsFrame(
                                    output,
                                    opcode = 0x2,
                                    payload =
                                        deflateSync(
                                            deflater,
                                            packOutput(len1 + len2, burst3).toByteArray(),
                                        ),
                                    compressed = true,
                                )
                                val end = """{"type":"replay_end","seq":$totalLen}"""
                                writeWsFrame(
                                    output,
                                    opcode = 0x1,
                                    payload = end.toByteArray(Charsets.UTF_8),
                                    compressed = false,
                                )
                                output.flush()
                                // Keep socket alive briefly until client closes gracefully.
                                val ignored = runCatching { input.read() }
                                assertTrue(ignored.isSuccess || ignored.isFailure)
                            } finally {
                                deflater.end()
                            }
                        }
                    } catch (t: Throwable) {
                        serverError.set(t)
                    }
                },
                "pty-deflate-interop-server",
            )
        serverThread.isDaemon = true
        serverThread.start()

        val config =
            ConnectionConfig(
                host = "127.0.0.1",
                port = deflateServer.localPort,
                token = "tok_deflate",
            )
        val session =
            PtyTabSession(
                tabId = "tab_pty_deflate_interop",
                initialConfig = config,
                initialPalette = TerminalThemePalette.Dark,
                socketClient = OkHttpPtySocketClient(),
                frameFlushIntervalMs = 5L,
            )
        try {
            session.connect()
            waitUntil(timeoutMs = 5_000L) {
                session.uiState.value.connectionState == PtyConnectionState.CONNECTED &&
                    !session.uiState.value.isReplaying &&
                    session.uiState.value.appliedSeq == totalLen
            }
            val offered = clientExtensions.get()
            assertTrue(
                "Expected permessage-deflate offer, got '$offered'",
                offered.contains("permessage-deflate", ignoreCase = true),
            )
            assertFalse(
                "OkHttp must not send client_max_window_bits, got '$offered'",
                offered.contains("client_max_window_bits", ignoreCase = true),
            )
            val plain = session.uiState.value.frame?.toPlainText().orEmpty()
            assertTrue("Missing BURST_1 in '$plain'", plain.contains("BURST_1:"))
            assertTrue("Missing BURST_2 in '$plain'", plain.contains("BURST_2:"))
            assertTrue("Missing BURST_3 in '$plain'", plain.contains("BURST_3:"))
            assertTrue("Missing burst3 tail in '$plain'", plain.contains("KLMNOPQRST9876543210"))
            assertEquals(null, serverError.get())
        } finally {
            session.close()
            deflateServer.close()
            serverThread.join(2_000L)
        }
    }

    private fun readHttpHeaders(input: BufferedInputStream): Map<String, String> {
        val headers = HashMap<String, String>()
        val buf = StringBuilder()
        var lineIndex = 0
        while (true) {
            buf.clear()
            while (true) {
                val b = input.read()
                if (b < 0 || b == '\n'.code) break
                if (b != '\r'.code) buf.append(b.toChar())
            }
            val line = buf.toString()
            if (line.isEmpty()) break
            if (lineIndex > 0) {
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] =
                        line.substring(colon + 1).trim()
                }
            }
            lineIndex++
        }
        return headers
    }

    private fun computeWsAccept(key: String): String {
        val magic = key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        val digest = MessageDigest.getInstance("SHA-1").digest(magic.toByteArray(Charsets.US_ASCII))
        return Base64.getEncoder().encodeToString(digest)
    }

    private fun deflateSync(deflater: Deflater, input: ByteArray): ByteArray {
        deflater.setInput(input)
        val out = ByteArrayOutputStream()
        val scratch = ByteArray(1024)
        while (true) {
            val n = deflater.deflate(scratch, 0, scratch.size, Deflater.SYNC_FLUSH)
            if (n > 0) {
                out.write(scratch, 0, n)
            } else {
                break
            }
        }
        val bytes = out.toByteArray()
        check(
            bytes.size >= 4 &&
                bytes[bytes.size - 4] == 0x00.toByte() &&
                bytes[bytes.size - 3] == 0x00.toByte() &&
                bytes[bytes.size - 2] == 0xFF.toByte() &&
                bytes[bytes.size - 1] == 0xFF.toByte(),
        ) {
            "Deflated block did not end with RFC 7692 sync-flush marker"
        }
        return bytes.copyOf(bytes.size - 4)
    }

    private fun writeWsFrame(
        output: OutputStream,
        opcode: Int,
        payload: ByteArray,
        compressed: Boolean,
    ) {
        val firstByte = 0x80 or (if (compressed) 0x40 else 0x00) or (opcode and 0x0F)
        output.write(firstByte)
        val len = payload.size
        when {
            len <= 125 -> output.write(len)
            len <= 65_535 -> {
                output.write(126)
                output.write((len ushr 8) and 0xFF)
                output.write(len and 0xFF)
            }
            else -> error("Unexpected test frame size $len")
        }
        output.write(payload)
    }
}
