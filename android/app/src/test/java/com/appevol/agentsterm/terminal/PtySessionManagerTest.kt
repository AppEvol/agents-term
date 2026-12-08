package com.appevol.agentsterm.terminal

import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.debug.DebugRecorder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
        server.enqueue(
            MockResponse()
                .withWebSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            webSocket.send("""{"type":"error","error":"PTY spawn failed"}""")
                            webSocket.close(1000, "spawn error")
                            opened.countDown()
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
}
