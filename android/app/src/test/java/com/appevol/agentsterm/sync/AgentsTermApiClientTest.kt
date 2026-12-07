package com.appevol.agentsterm.sync

import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.CreateTabRequest
import com.appevol.agentsterm.data.InterruptTabRequest
import com.appevol.agentsterm.data.SendMessageRequest
import com.appevol.agentsterm.data.UpdateTabRequest
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.decodeAgentsTermJson
import com.appevol.agentsterm.data.encodeAgentsTermJson
import com.appevol.agentsterm.debug.DebugRecorder
import com.appevol.agentsterm.terminal.OkHttpPtySocketClient
import com.appevol.agentsterm.updates.GitHubAppReleaseFetcher
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AgentsTermApiClientTest {

    private val server = MockWebServer()
    private lateinit var config: ConnectionConfig

    @Before
    fun setUp() {
        server.start()
        config =
            ConnectionConfig(host = server.hostName, port = server.port, token = "secret-token")
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun derivedHttpClientsShareDispatcherAndConnectionPool() {
        val api = AgentsTermApiClient()
        val ptyClient = OkHttpPtySocketClient.fromBaseClient(api.httpClient)
        val releaseClient = GitHubAppReleaseFetcher.defaultClient(api.httpClient)

        assertSame(api.httpClient.dispatcher, ptyClient.client.dispatcher)
        assertSame(api.httpClient.connectionPool, ptyClient.client.connectionPool)
        assertEquals(0, ptyClient.client.readTimeoutMillis)
        assertEquals(20_000, ptyClient.client.pingIntervalMillis)

        assertSame(api.httpClient.dispatcher, releaseClient.dispatcher)
        assertSame(api.httpClient.connectionPool, releaseClient.connectionPool)
        assertFalse(releaseClient.followRedirects)
        assertFalse(releaseClient.followSslRedirects)
        assertEquals(0, releaseClient.pingIntervalMillis)
    }

    @Test
    fun executeRawJsonCancelsInFlightRequestWithoutLoggingHttpException() = runBlocking {
        val recorder = DebugRecorder()
        val api = AgentsTermApiClient(debugRecorder = recorder)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))

        var caughtCancellation = false
        withTimeout(3_000L) {
            val job =
                launch(Dispatchers.IO) {
                    try {
                        api.getInfo(config)
                    } catch (err: CancellationException) {
                        caughtCancellation = true
                        throw err
                    }
                }
            // Wait until the server actually receives the request before cancelling.
            val req = server.takeRequest(2, TimeUnit.SECONDS)
            assertEquals("/api/info", req?.path)
            job.cancel()
            job.join()
        }

        // Allow any late OkHttp callback to settle.
        delay(100L)
        assertTrue("Expected coroutine CancellationException", caughtCancellation)
        val events = recorder.snapshot()
        assertTrue(
            "Cancelled HTTP calls should not log http_exception: $events",
            events.none { it.event == "http_exception" },
        )
    }

    @Test
    fun releaseFetcherCancelsInFlightRequestWithoutLoggingFailure() = runBlocking {
        val recorder = DebugRecorder()
        val fetcher =
            GitHubAppReleaseFetcher(
                latestReleaseUrl = server.url("/releases/latest").toString(),
                debugRecorder = recorder,
            )
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))

        var caughtCancellation = false
        withTimeout(3_000L) {
            val job =
                launch(Dispatchers.IO) {
                    try {
                        fetcher.fetchLatestRelease()
                    } catch (err: CancellationException) {
                        caughtCancellation = true
                        throw err
                    }
                }
            val req = server.takeRequest(2, TimeUnit.SECONDS)
            assertEquals("/releases/latest", req?.path)
            job.cancel()
            job.join()
        }

        delay(100L)
        assertTrue("Expected coroutine CancellationException", caughtCancellation)
        val events = recorder.snapshot()
        assertTrue(
            "Cancelled release checks should not log failure: $events",
            events.none { it.event == "app_release_check_failed" },
        )
    }

    @Test
    fun endpointPathSegmentsArePercentEncoded() = runBlocking {
        val api = AgentsTermApiClient()
        server.enqueue(MockResponse().setBody("""{"agent":"a","models":[]}"""))
        server.enqueue(MockResponse().setBody("""{"agent":"a"}"""))
        server.enqueue(
            MockResponse()
                .setBody(
                    """{"tab":{"id":"t","title":"T","agent":"claude","cwd":"/"},"messages":[]}""",
                ),
        )
        server.enqueue(MockResponse().setBody("""{"ok":true}"""))
        server.enqueue(MockResponse().setBody(Buffer().write(byteArrayOf(1, 2, 3))))

        api.getAgentModels(config, AgentKind.fromWireValue("agent/with space?x#y"), refresh = true)
        api.getAgentUsage(config, AgentKind.fromWireValue("agent/with space"))
        api.getTabMessages(config, "tab/1?a=b#frag")
        api.removeQueuedMessage(config, "tab/1", "q/2?z#3")
        api.downloadAttachment(config, "tab/1", "att/9?raw=1#h")

        assertEquals(
            "/api/agents/agent%2Fwith%20space%3Fx%23y/models?refresh=1",
            server.takeRequest().path,
        )
        assertEquals(
            "/api/agents/agent%2Fwith%20space/usage",
            server.takeRequest().path,
        )
        assertEquals(
            "/api/tabs/tab%2F1%3Fa=b%23frag/messages",
            server.takeRequest().path,
        )
        assertEquals(
            "/api/tabs/tab%2F1/queue/q%2F2%3Fz%233",
            server.takeRequest().path,
        )
        assertEquals(
            "/api/tabs/tab%2F1/attachments/att%2F9%3Fraw=1%23h",
            server.takeRequest().path,
        )
    }

    @Test
    fun ptyWsUrlEncodesPathSegmentWithPercent20() {
        val cfg = ConnectionConfig(host = "100.71.219.26", port = 7501)
        val url =
            cfg.ptyWsUrl(
                tabId = "tab/1 with space?x#y",
                afterSeq = 42L,
                sessionId = "sess/a b",
                cols = 120,
                rows = 40,
            )
        assertEquals(
            "ws://100.71.219.26:7501/api/tabs/tab%2F1%20with%20space%3Fx%23y/pty?afterSeq=42&cols=120&rows=40&sessionId=sess%2Fa%20b",
            url,
        )
    }

    @Test
    fun markReadRecordsTelemetryAndSurfacesHttpErrors() = runBlocking {
        val recorder = DebugRecorder()
        val api = AgentsTermApiClient(debugRecorder = recorder)
        server.enqueue(MockResponse().setBody("""{"ok":true}"""))
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":"Tab not found"}"""))

        api.markRead(config, "tab_1")
        assertEquals("/api/tabs/tab_1/read", server.takeRequest().path)
        assertTrue(
            recorder.snapshot().any {
                it.event == "http_ok" && it.detail.contains("/api/tabs/tab_1/read")
            },
        )

        val err =
            assertThrows(HttpStatusException::class.java) {
                runBlocking { api.markRead(config, "tab_missing") }
            }
        assertEquals(404, err.statusCode)
        assertEquals("Tab not found", err.message)
        assertTrue(
            recorder.snapshot().any {
                it.event == "http_error" && it.detail.contains("/api/tabs/tab_missing/read")
            },
        )
    }

    @Test
    fun deleteTabParsesValidJsonAndSurfacesMalformedResponses() = runBlocking {
        val api = AgentsTermApiClient()
        server.enqueue(MockResponse().setBody("""{"ok":true,"prunedTabIds":[]}"""))
        server.enqueue(MockResponse().setBody("not-json"))

        val parsed = api.deleteTab(config, "tab_1")
        assertTrue(parsed.ok)
        assertEquals(emptyList<Any>(), parsed.prunedTabIds)

        assertThrows(Exception::class.java) {
            runBlocking { api.deleteTab(config, "tab_bad") }
        }
        Unit
    }

    @Test
    fun getTabMessagesQueryParamsAndToolCallDetailsUrlEncodeCleanly() = runBlocking {
        val api = AgentsTermApiClient()
        val msgResp =
            """{"tab":{"id":"t1","title":"T","agent":"claude","cwd":"/","messageCount":25,"lastMessageId":"m25","seq":40},"messages":[],"hasMore":true,"totalCount":25,"incremental":true,"seq":40,"streamEpoch":"ep_1"}"""
        server.enqueue(MockResponse().setBody(msgResp))
        server.enqueue(MockResponse().setBody(msgResp))
        server.enqueue(
            MockResponse()
                .setBody(
                    """{"toolCall":{"id":"tc/1","name":"Bash","inputSummary":"ls","inputJson":"{\"command\":\"ls\"}","output":"ok","status":"done","hasDetails":true}}""",
                ),
        )

        val delta = api.getTabMessages(config, "t1", afterSeq = 20L, limit = 20)
        assertTrue(delta.incremental)
        assertEquals(25, delta.totalCount)
        assertEquals(40L, delta.seq)
        assertEquals("ep_1", delta.streamEpoch)
        assertEquals("/api/tabs/t1/messages?afterSeq=20&limit=20", server.takeRequest().path)

        val older = api.getTabMessages(config, "t1", before = "m6", limit = 20)
        assertTrue(older.hasMore)
        assertEquals("/api/tabs/t1/messages?before=m6&limit=20", server.takeRequest().path)

        val tc = api.getToolCallDetails(config, "t1", "m/25", "tc/1")
        assertEquals("ok", tc.output)
        assertEquals("""{"command":"ls"}""", tc.inputJson)
        assertTrue(tc.hasDetails)
        assertEquals("/api/tabs/t1/messages/m%2F25/tools/tc%2F1", server.takeRequest().path)
    }

    @Test
    fun openWebSocketUsesAuthorizationHeaderOnlyWithoutQueryToken() {
        val api = AgentsTermApiClient()
        val specialTokenConfig = config.copy(token = "tok&with#special=chars")
        val opened = CountDownLatch(1)
        server.enqueue(
            MockResponse()
                .withWebSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            webSocket.close(1000, "done")
                        }
                    },
                ),
        )

        val ws =
            api.openWebSocket(
                config = specialTokenConfig,
                onOpen = { opened.countDown() },
                onEvent = {},
                onClosed = { _, _ -> },
            )
        try {
            assertTrue("WebSocket should open", opened.await(3, TimeUnit.SECONDS))
            val req = server.takeRequest(2, TimeUnit.SECONDS)
            assertEquals("/ws", req?.path)
            assertNull(
                "WebSocket URL must not include ?token=",
                req?.requestUrl?.queryParameter("token"),
            )
            assertEquals("Bearer tok&with#special=chars", req?.getHeader("Authorization"))
            assertNull("Native client must not send browser Origin", req?.getHeader("Origin"))
        } finally {
            ws.cancel()
        }
    }

    @Test
    fun openWebSocketNegotiatesPermessageDeflateAndDecodesCompressedFrames() {
        val recorder = DebugRecorder()
        val api = AgentsTermApiClient(debugRecorder = recorder)
        val opened = CountDownLatch(1)
        val received = CountDownLatch(1)
        var decoded: WsServerEvent? = null
        val largeDelta = buildString {
            repeat(40) { idx ->
                append("### Section $idx: compressed WebSocket Markdown delta payload.\n")
            }
        }
        val expectedEnvelope =
            WsServerEvent.MessageDelta(
                tabId = "tab_1",
                seq = 7L,
                messageId = "msg_1",
                textDelta = largeDelta,
            )
        val negotiatedHeader = "permessage-deflate; client_no_context_takeover"
        server.enqueue(
            MockResponse()
                .setHeader("Sec-WebSocket-Extensions", negotiatedHeader)
                .withWebSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            webSocket.send(encodeAgentsTermJson(expectedEnvelope))
                            webSocket.close(1000, "done")
                        }
                    },
                ),
        )

        val ws =
            api.openWebSocket(
                config = config,
                onOpen = { opened.countDown() },
                onEvent = { env ->
                    decoded = env
                    received.countDown()
                },
                onClosed = { _, _ -> },
            )
        try {
            assertTrue("WebSocket should open", opened.await(3, TimeUnit.SECONDS))
            assertTrue("Compressed WS envelope should decode", received.await(3, TimeUnit.SECONDS))
            val req = server.takeRequest(2, TimeUnit.SECONDS)
            assertTrue(
                "OkHttp should advertise permessage-deflate",
                req?.getHeader("Sec-WebSocket-Extensions")?.contains("permessage-deflate") == true,
            )
            assertTrue(decoded is WsServerEvent.MessageDelta)
            val delta = decoded as WsServerEvent.MessageDelta
            assertEquals("tab_1", delta.tabId)
            assertEquals(7L, delta.seq)
            assertEquals(largeDelta, delta.textDelta)
            val openEvent = recorder.snapshot().firstOrNull { it.event == "ws_open" }
            assertTrue(
                "ws_open should record negotiated extension: ${openEvent?.detail}",
                openEvent?.detail?.contains("ext=$negotiatedHeader") == true,
            )
        } finally {
            ws.cancel()
        }
    }

    @Test
    fun jsonPostAndPatchRequestsSendJsonContentTypeAndNoOrigin() = runBlocking {
        val api = AgentsTermApiClient()
        val tabJson = """{"tab":{"id":"t1","title":"Shell","agent":"shell","cwd":"/tmp"}}"""
        server.enqueue(MockResponse().setBody(tabJson))
        server.enqueue(MockResponse().setBody(tabJson))

        api.createTab(config, CreateTabRequest(agent = AgentKind.Shell, title = "Shell"))
        api.updateTab(config, "t1", UpdateTabRequest(title = "Renamed"))

        val postReq = server.takeRequest(2, TimeUnit.SECONDS)
        assertEquals("POST", postReq?.method)
        assertEquals("application/json; charset=utf-8", postReq?.getHeader("Content-Type"))
        assertEquals("Bearer secret-token", postReq?.getHeader("Authorization"))
        assertNull(postReq?.getHeader("Origin"))

        val patchReq = server.takeRequest(2, TimeUnit.SECONDS)
        assertEquals("PATCH", patchReq?.method)
        assertEquals("application/json; charset=utf-8", patchReq?.getHeader("Content-Type"))
        assertEquals("Bearer secret-token", patchReq?.getHeader("Authorization"))
        assertNull(patchReq?.getHeader("Origin"))
    }

    @Test
    fun sendMessageAndInterruptRetryOnceWithSameClientMutationIdOnTransientIoFailure() =
        runBlocking {
            val api = AgentsTermApiClient()
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
            server.enqueue(
                MockResponse()
                    .setBody(
                        """{"userMessage":{"id":"m1","tabId":"t1","role":"user","text":"hello","clientMutationId":"mut-1"},"assistantMessage":{"id":"m2","tabId":"t1","role":"assistant","text":"","status":"streaming"}}""",
                    ),
            )

            val resp = api.sendMessage(config, "t1", "hello", clientMutationId = "mut-1")
            assertEquals("m1", resp.userMessage?.id)
            assertEquals("mut-1", resp.userMessage?.clientMutationId)

            val firstReq = server.takeRequest(2, TimeUnit.SECONDS)!!
            val retryReq = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals(
                "mut-1",
                decodeAgentsTermJson<SendMessageRequest>(firstReq.body.readUtf8()).clientMutationId,
            )
            assertEquals(
                "mut-1",
                decodeAgentsTermJson<SendMessageRequest>(retryReq.body.readUtf8()).clientMutationId,
            )
            assertEquals("close", retryReq.getHeader("Connection"))

            // Interrupt with clientMutationId also retries once on transient IO failure with same
            // ID.
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
            server.enqueue(
                MockResponse()
                    .setBody(
                        """{"ok":true,"tab":{"id":"t1","title":"T","agent":"claude","cwd":"/"}}""",
                    ),
            )
            val tab =
                api.interruptTab(
                    config,
                    "t1",
                    processQueue = true,
                    text = "steer",
                    clientMutationId = "mut-int-1",
                )
            assertEquals("t1", tab?.id)
            val intFirst = server.takeRequest(2, TimeUnit.SECONDS)!!
            val intRetry = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals(
                "mut-int-1",
                decodeAgentsTermJson<InterruptTabRequest>(intFirst.body.readUtf8())
                    .clientMutationId,
            )
            assertEquals(
                "mut-int-1",
                decodeAgentsTermJson<InterruptTabRequest>(intRetry.body.readUtf8())
                    .clientMutationId,
            )
            assertEquals("close", intRetry.getHeader("Connection"))

            // HTTP 4xx errors must NOT be retried automatically.
            server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"bad"}"""))
            val err = runCatching {
                api.sendMessage(config, "t1", "bad", clientMutationId = "mut-400")
            }
                .exceptionOrNull()
            assertTrue(err is HttpStatusException)
            assertEquals(400, (err as HttpStatusException).statusCode)
            assertEquals(5, server.requestCount)
        }
}
