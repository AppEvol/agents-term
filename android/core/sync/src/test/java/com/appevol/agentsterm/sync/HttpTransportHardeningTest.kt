package com.appevol.agentsterm.sync

import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.CreateReminderRequest
import com.appevol.agentsterm.data.CreateTabRequest
import com.appevol.agentsterm.data.DebugDumpUploadRequest
import com.appevol.agentsterm.data.WsServerEvent
import com.squareup.moshi.JsonEncodingException
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import okio.GzipSource
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private const val SAMPLE_INFO_JSON =
    """{"version":"1.0","protocolVersion":1,"hostname":"vm","agents":[]}"""
private const val SAMPLE_TABS_JSON = """{"tabs":[]}"""
private const val SAMPLE_HOST_HEALTH_JSON =
    """{"health":{"cpuPercent":24.5,"cpuCores":8,"loadAvg1m":1.42,"cpuLevel":"normal","cpuLevelSince":1699992000000,"memoryUsedBytes":20401094656,"memoryTotalBytes":34359738368,"memoryPercent":59.4,"memoryLevel":"normal","memoryLevelSince":1699985000000,"historyIntervalSecs":180,"historyWindowSecs":21600,"sampledAt":1700000025000,"history":[]},"swapUsedBytes":0,"swapTotalBytes":0,"diskUsedBytes":0,"diskTotalBytes":0,"diskAvailableBytes":0,"uptimeSecs":100,"topCpuProcesses":[],"topMemoryProcesses":[]}"""

class HttpTransportHardeningTest {

    private lateinit var server: MockWebServer
    private lateinit var config: ConnectionConfig

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        config = ConnectionConfig(host = server.hostName, port = server.port, token = "tok-test")
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun restAndWsClientsAreStrictlySplitAndEvictLeavesLiveWsOpen() {
        val api = AgentsTermApiClient()
        assertEquals(0, api.httpClient.pingIntervalMillis)
        assertEquals(25_000, api.wsClient.pingIntervalMillis)
        assertEquals(0, api.wsClient.readTimeoutMillis)
        assertNotSame(api.httpClient.connectionPool, api.wsClient.connectionPool)

        val opened = CountDownLatch(1)
        val clientReceived = CountDownLatch(1)
        val serverReceivedAfterEvict = CountDownLatch(1)
        val clientClosed = CountDownLatch(1)
        val serverClosed = CountDownLatch(1)
        val serverSocket = AtomicReference<WebSocket?>(null)
        server.enqueue(
            MockResponse()
                .withWebSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            serverSocket.set(webSocket)
                            webSocket.send("""{"type":"model_throughput","throughput":[]}""")
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            if (text.contains("tab_unsubscribe")) {
                                serverReceivedAfterEvict.countDown()
                            }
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
        val ws =
            api.openWebSocket(
                config = config,
                onOpen = { opened.countDown() },
                onEvent = { event ->
                    if (event is WsServerEvent.ModelThroughput) {
                        clientReceived.countDown()
                    }
                },
                onClosed = { _, _ -> clientClosed.countDown() },
            )
        try {
            assertTrue("WebSocket did not open", opened.await(3, TimeUnit.SECONDS))
            assertTrue(
                "Client did not receive initial WS frame",
                clientReceived.await(3, TimeUnit.SECONDS),
            )
            api.evictIdleConnections()
            assertEquals("evictIdleConnections must not close live WS", 1L, clientClosed.count)
            assertEquals("evictIdleConnections must not close server WS", 1L, serverClosed.count)
            assertTrue(
                "Live WS must still accept frames",
                ws.send("""{"type":"tab_unsubscribe","tabId":"t1"}"""),
            )
            assertTrue(
                "Server did not receive post-evict WS frame",
                serverReceivedAfterEvict.await(3, TimeUnit.SECONDS),
            )
        } finally {
            ws.close(1000, "done")
            val clientDone = clientClosed.await(2, TimeUnit.SECONDS)
            val serverDone = serverClosed.await(2, TimeUnit.SECONDS)
            if (!clientDone || !serverDone) {
                ws.cancel()
                serverSocket.get()?.cancel()
                clientClosed.await(1, TimeUnit.SECONDS)
                serverClosed.await(1, TimeUnit.SECONDS)
            }
            api.httpClient.dispatcher.executorService.shutdown()
            api.wsClient.dispatcher.executorService.shutdown()
            api.httpClient.connectionPool.evictAll()
            api.wsClient.connectionPool.evictAll()
        }
    }

    @Test
    fun safeGetAndIdempotentPostRetryOnceWithConnectionClose() = runBlocking {
        val api = AgentsTermApiClient()

        // Safe GET recovers from stale pooled socket disconnect with Connection: close on attempt
        // 2.
        val getCases: List<Pair<String, suspend () -> Unit>> =
            listOf(
                "getInfo" to { api.getInfo(config) },
                "listTabs" to { api.listTabs(config) },
                "getHostHealthDetails" to { api.getHostHealthDetails(config) },
            )
        val bodies = listOf(SAMPLE_INFO_JSON, SAMPLE_TABS_JSON, SAMPLE_HOST_HEALTH_JSON)
        for ((index, case) in getCases.withIndex()) {
            val (name, call) = case
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "application/json")
                    .setBody(bodies[index]),
            )
            call()
            val req1 = server.takeRequest(2, TimeUnit.SECONDS)!!
            val req2 = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertNull("$name attempt 1 should not force close", req1.getHeader("Connection"))
            assertEquals("$name attempt 2 must force close", "close", req2.getHeader("Connection"))
        }

        // Idempotent POST with clientMutationId retries once on IOException.
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"queued":false}"""),
        )
        api.sendMessage(
            config = config,
            tabId = "tab_1",
            text = "hello",
            clientMutationId = "mut_retry_1",
        )
        val post1 = server.takeRequest(2, TimeUnit.SECONDS)!!
        val post2 = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertNull(post1.getHeader("Connection"))
        assertEquals("close", post2.getHeader("Connection"))

        // Idempotent editMessage with clientMutationId retries once.
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"queued":false}"""),
        )
        api.editMessage(
            config = config,
            tabId = "tab_1",
            messageId = "m1",
            text = "edited",
            clientMutationId = "mut_edit_1",
        )
        server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("close", server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("Connection"))

        // Idempotent interruptTab with clientMutationId retries once.
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"ok":true}"""),
        )
        api.interruptTab(
            config = config,
            tabId = "tab_1",
            text = "stop",
            clientMutationId = "mut_int_1",
        )
        server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("close", server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("Connection"))
    }

    @Test
    fun neverRetriesHttpStatusJsonEncodingNonIdempotentPostsOrCancellation() = runBlocking {
        val api = AgentsTermApiClient()

        // 1. HttpStatusException (even 500) is never retried.
        val countBefore500 = server.requestCount
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":"boom"}"""))
        val statusErr = runCatching { api.getInfo(config) }.exceptionOrNull()
        assertTrue(statusErr is HttpStatusException)
        assertEquals(500, (statusErr as HttpStatusException).statusCode)
        assertEquals(countBefore500 + 1, server.requestCount)
        server.takeRequest(2, TimeUnit.SECONDS)

        // 2. Moshi JsonEncodingException (extends IOException!) is never retried.
        val countBeforeBadJson = server.requestCount
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("{not valid json"),
        )
        val jsonErr = runCatching { api.getInfo(config) }.exceptionOrNull()
        assertTrue(
            "Expected JsonEncodingException, got $jsonErr",
            jsonErr is JsonEncodingException,
        )
        assertEquals(countBeforeBadJson + 1, server.requestCount)
        server.takeRequest(2, TimeUnit.SECONDS)

        // 3. Non-idempotent POSTs are never retried on IOException.
        val nonIdempotentCases: List<Pair<String, suspend () -> Unit>> =
            listOf(
                "createTab" to
                    {
                        api.createTab(config, CreateTabRequest(agent = AgentKind.Claude))
                    },
                "interruptWithoutMutation" to { api.interruptTab(config, tabId = "tab_1") },
                "createReminder" to
                    {
                        api.createReminder(config, CreateReminderRequest(title = "Hi"))
                    },
            )
        for ((name, call) in nonIdempotentCases) {
            val before = server.requestCount
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
            val err = runCatching { call() }.exceptionOrNull()
            assertTrue("$name should throw IOException, got $err", err is IOException)
            assertEquals("$name must not retry", before + 1, server.requestCount)
            server.takeRequest(2, TimeUnit.SECONDS)
        }

        // 4. Coroutine cancellation never triggers a retry.
        val beforeCancel = server.requestCount
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeadersDelay(5, TimeUnit.SECONDS)
                .setBody(SAMPLE_INFO_JSON),
        )
        var cancelled = false
        val job = launch {
            try {
                api.getInfo(config)
            } catch (_: CancellationException) {
                cancelled = true
            }
        }
        delay(80L)
        job.cancel()
        withTimeout(2_000L) { job.join() }
        assertTrue(cancelled)
        assertEquals(beforeCancel + 1, server.requestCount)
    }

    @Test
    fun uploadDebugDumpSendsGzipByDefaultAndFallsBackOn415Or400() = runBlocking {
        val api = AgentsTermApiClient()
        val dumpReq = DebugDumpUploadRequest(note = "A".repeat(4_096))

        // Case 1: Daemon accepts gzip.
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody(
                    """{"ok":true,"dumpId":"d1","remoteDir":"/tmp/d1","files":["dump.json"]}""",
                ),
        )
        val okResp = api.uploadDebugDump(config, dumpReq)
        assertEquals("/tmp/d1", okResp.remoteDir)
        val gzipRecorded = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("gzip", gzipRecorded.getHeader("Content-Encoding"))
        val compressedBytes = gzipRecorded.body.readByteArray()
        val inflated = GzipSource(Buffer().write(compressedBytes)).buffer().use { it.readUtf8() }
        assertTrue(inflated.contains("A".repeat(4_096)))
        assertTrue(
            "Expected gzip payload to shrink significantly",
            compressedBytes.size < inflated.length / 4,
        )

        // Case 2: Older daemon returns 415 -> transparent fallback to uncompressed JSON.
        server.enqueue(MockResponse().setResponseCode(415).setBody("""{"error":"unsupported"}"""))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody(
                    """{"ok":true,"dumpId":"d2","remoteDir":"/tmp/d2","files":["dump.json"]}""",
                ),
        )
        val fallbackResp = api.uploadDebugDump(config, dumpReq)
        assertEquals("/tmp/d2", fallbackResp.remoteDir)
        val attempt1 = server.takeRequest(2, TimeUnit.SECONDS)!!
        val attempt2 = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("gzip", attempt1.getHeader("Content-Encoding"))
        assertNull(attempt2.getHeader("Content-Encoding"))
        val plainBody = attempt2.body.readUtf8()
        assertFalse(plainBody.isEmpty())
        assertTrue(plainBody.contains("A".repeat(4_096)))

        // Case 3: Older daemon without gzip middleware returns 400 Invalid JSON -> fallback too.
        server.enqueue(
            MockResponse().setResponseCode(400).setBody("""{"error":"Invalid JSON body"}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody(
                    """{"ok":true,"dumpId":"d3","remoteDir":"/tmp/d3","files":["dump.json"]}""",
                ),
        )
        val fallback400Resp = api.uploadDebugDump(config, dumpReq)
        assertEquals("/tmp/d3", fallback400Resp.remoteDir)
        val badReqAttempt1 = server.takeRequest(2, TimeUnit.SECONDS)!!
        val badReqAttempt2 = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("gzip", badReqAttempt1.getHeader("Content-Encoding"))
        assertNull(badReqAttempt2.getHeader("Content-Encoding"))
        val plain400Body = badReqAttempt2.body.readUtf8()
        assertFalse(plain400Body.isEmpty())
        assertTrue(plain400Body.contains("A".repeat(4_096)))
    }

    @Test
    fun okHttp412AcceptsServerMaxWindowBits12AndInflatesMultiFrameStreamWithContextTakeover() {
        val messages =
            listOf(
                "frame-1: repeated terminal output payload ".repeat(12),
                "frame-2: repeated terminal output payload ".repeat(12) + "tail-2",
                "frame-3: repeated terminal output payload ".repeat(12) + "tail-3",
            )
        val rawServer = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val received = mutableListOf<String>()
        val negotiatedHeader = arrayOfNulls<String>(1)
        val failureRef = AtomicReference<Throwable?>(null)
        val allReceived = CountDownLatch(messages.size)
        val serverDone = CountDownLatch(1)

        val serverThread =
            thread(isDaemon = true) {
                try {
                    rawServer.accept().use { socket ->
                        val input = socket.getInputStream()
                        val output = socket.getOutputStream()
                        val reqLines = readHttpHeaders(input)
                        val wsKey =
                            reqLines
                                .first { it.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }
                                .substringAfter(':')
                                .trim()
                        val accept = computeWsAccept(wsKey)
                        val handshake =
                            "HTTP/1.1 101 Switching Protocols\r\n" +
                                "Upgrade: websocket\r\n" +
                                "Connection: Upgrade\r\n" +
                                "Sec-WebSocket-Accept: $accept\r\n" +
                                "Sec-WebSocket-Extensions: permessage-deflate; server_max_window_bits=12; client_no_context_takeover\r\n" +
                                "\r\n"
                        output.write(handshake.toByteArray(Charsets.US_ASCII))
                        output.flush()

                        // Reuse one Deflater across messages to verify server context takeover.
                        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, /* nowrap= */ true)
                        try {
                            for (msg in messages) {
                                val compressed =
                                    deflateSyncFlushStripTrailer(deflater, msg.toByteArray())
                                writeServerCompressedTextFrame(output, compressed)
                            }
                            output.flush()
                            assertTrue(allReceived.await(3, TimeUnit.SECONDS))
                            output.write(byteArrayOf(0x88.toByte(), 0x02, 0x03, 0xE8.toByte()))
                            output.flush()
                        } finally {
                            deflater.end()
                        }
                    }
                } finally {
                    serverDone.countDown()
                    rawServer.close()
                }
            }

        val api = AgentsTermApiClient()
        val req = okhttp3.Request.Builder().url("ws://127.0.0.1:${rawServer.localPort}/ws").build()
        val ws =
            api.wsClient.newWebSocket(
                req,
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        negotiatedHeader[0] = response.header("Sec-WebSocket-Extensions")
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        synchronized(received) { received.add(text) }
                        allReceived.countDown()
                    }

                    override fun onFailure(
                        webSocket: WebSocket,
                        t: Throwable,
                        response: Response?,
                    ) {
                        failureRef.set(t)
                        repeat(messages.size) { allReceived.countDown() }
                    }
                },
            )
        try {
            assertTrue(
                "Did not receive all deflated frames",
                allReceived.await(5, TimeUnit.SECONDS),
            )
            assertNull("Unexpected WebSocket failure: ${failureRef.get()}", failureRef.get())
            assertTrue(serverDone.await(5, TimeUnit.SECONDS))
            assertEquals(messages, received)
            assertTrue(
                "Expected permessage-deflate negotiation, got ${negotiatedHeader[0]}",
                negotiatedHeader[0]?.contains("permessage-deflate") == true,
            )
            assertTrue(
                "Expected server_max_window_bits=12, got ${negotiatedHeader[0]}",
                negotiatedHeader[0]?.contains("server_max_window_bits=12") == true,
            )
        } finally {
            ws.close(1000, "done")
            serverThread.join(2_000L)
            api.httpClient.dispatcher.executorService.shutdown()
            api.wsClient.dispatcher.executorService.shutdown()
            api.httpClient.connectionPool.evictAll()
            api.wsClient.connectionPool.evictAll()
        }
    }

    private fun readHttpHeaders(input: java.io.InputStream): List<String> {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) break
            sb.append(b.toChar())
            if (sb.endsWith("\r\n\r\n")) break
        }
        return sb.toString().split("\r\n").filter { it.isNotEmpty() }
    }

    private fun computeWsAccept(key: String): String {
        val sha1 = MessageDigest.getInstance("SHA-1")
        val digest = sha1.digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray())
        return Base64.getEncoder().encodeToString(digest)
    }

    private fun deflateSyncFlushStripTrailer(deflater: Deflater, data: ByteArray): ByteArray {
        deflater.setInput(data)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (true) {
            val count = deflater.deflate(buf, 0, buf.size, Deflater.SYNC_FLUSH)
            if (count <= 0) break
            out.write(buf, 0, count)
            if (count < buf.size) break
        }
        val bytes = out.toByteArray()
        val trailer = byteArrayOf(0x00, 0x00, 0xFF.toByte(), 0xFF.toByte())
        return if (
            bytes.size >= trailer.size &&
                bytes.copyOfRange(bytes.size - trailer.size, bytes.size).contentEquals(trailer)
        ) {
            bytes.copyOf(bytes.size - trailer.size)
        } else {
            bytes
        }
    }

    private fun writeServerCompressedTextFrame(
        output: java.io.OutputStream,
        payload: ByteArray,
    ) {
        output.write(0xC1) // FIN=1, RSV1=1, opcode=text
        when {
            payload.size <= 125 -> output.write(payload.size)
            payload.size <= 65_535 -> {
                output.write(126)
                output.write((payload.size ushr 8) and 0xFF)
                output.write(payload.size and 0xFF)
            }
            else -> error("Unexpectedly large test frame")
        }
        output.write(payload)
    }
}
