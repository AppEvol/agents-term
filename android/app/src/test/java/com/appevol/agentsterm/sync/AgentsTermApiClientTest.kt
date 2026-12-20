package com.appevol.agentsterm.sync

import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.CreateTabRequest
import com.appevol.agentsterm.data.DebugDumpUploadRequest
import com.appevol.agentsterm.data.InterruptTabRequest
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageSkillInput
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.SendMessageRequest
import com.appevol.agentsterm.data.SendStdinRequest
import com.appevol.agentsterm.data.UpdateTabRequest
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.decodeAgentsTermJson
import com.appevol.agentsterm.data.encodeAgentsTermJson
import com.appevol.agentsterm.debug.DebugRecorder
import com.appevol.agentsterm.desktop.OkHttpDesktopSocketClient
import com.appevol.agentsterm.terminal.OkHttpPtySocketClient
import com.appevol.agentsterm.updates.GitHubAppReleaseFetcher
import com.squareup.moshi.JsonEncodingException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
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
        val ptyClient = OkHttpPtySocketClient.fromBaseClient(api.wsClient)
        val desktopWrapper = OkHttpDesktopSocketClient.fromBaseClient(api.wsClient)
        val desktopClientField =
            OkHttpDesktopSocketClient::class.java.getDeclaredField("client").apply {
                isAccessible = true
            }
        val desktopClient = desktopClientField.get(desktopWrapper) as OkHttpClient
        val releaseClient = GitHubAppReleaseFetcher.defaultClient(api.httpClient)

        assertEquals(0, api.httpClient.pingIntervalMillis)
        assertEquals(25_000, api.wsClient.pingIntervalMillis)
        assertSame(api.httpClient.dispatcher, api.wsClient.dispatcher)
        assertNotSame(api.httpClient.connectionPool, api.wsClient.connectionPool)

        assertSame(api.wsClient.dispatcher, ptyClient.client.dispatcher)
        assertSame(api.wsClient.connectionPool, ptyClient.client.connectionPool)
        assertEquals(0, ptyClient.client.readTimeoutMillis)
        assertEquals(25_000, ptyClient.client.pingIntervalMillis)

        assertSame(api.wsClient.dispatcher, desktopClient.dispatcher)
        assertSame(api.wsClient.connectionPool, desktopClient.connectionPool)
        assertEquals(0, desktopClient.readTimeoutMillis)
        assertEquals(25_000, desktopClient.pingIntervalMillis)

        assertSame(api.httpClient.dispatcher, releaseClient.dispatcher)
        assertSame(api.httpClient.connectionPool, releaseClient.connectionPool)
        assertFalse(releaseClient.followRedirects)
        assertFalse(releaseClient.followSslRedirects)
        assertEquals(0, releaseClient.pingIntervalMillis)
        assertTrue(releaseClient.interceptors.isEmpty())
    }

    @Test
    fun httpRequestsPropagateAndRecordCorrelationId() = runBlocking {
        val recorder = DebugRecorder()
        val api = AgentsTermApiClient(debugRecorder = recorder)
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .addHeader("X-Request-Id", "req_echoed999")
                .setBody("""{"version":"1.0","protocolVersion":1,"hostname":"vm","agents":[]}"""),
        )

        api.getInfo(config)

        val recordedReq = server.takeRequest(2, TimeUnit.SECONDS)
        val sentId = recordedReq?.getHeader("X-Request-Id")
        assertTrue(
            "Expected req_* X-Request-Id header, got $sentId",
            sentId?.startsWith("req_") == true,
        )

        val evt = recorder.snapshot().lastOrNull { it.event == "http_ok" }
        assertEquals("req_echoed999", evt?.requestId)
        assertTrue(
            "Expected detail to include echoed req ID: ${evt?.detail}",
            evt?.detail?.contains("req=req_echoed999") == true,
        )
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
    fun updateQueuedMessageSendsPatchWithEscapedPathAndBody() = runBlocking {
        val api = AgentsTermApiClient()
        server.enqueue(
            MockResponse()
                .setBody(
                    """{"ok":true,"tab":{"id":"tab/1","title":"T","agent":"claude","cwd":"/","queuedMessages":[{"id":"q/2?z#3","text":"Edited queued"}]}}""",
                ),
        )

        val updated =
            api.updateQueuedMessage(
                config = config,
                tabId = "tab/1",
                queuedId = "q/2?z#3",
                text = "Edited queued",
                attachmentIds = listOf("att_0123456789abcdef"),
                replyToMessageId = "msg_a0",
            )

        val req = server.takeRequest()
        assertEquals("PATCH", req.method)
        assertEquals("/api/tabs/tab%2F1/queue/q%2F2%3Fz%233", req.path)
        val body = req.body.readUtf8()
        assertTrue(body.contains("\"text\":\"Edited queued\""))
        assertTrue(body.contains("\"attachments\":[\"att_0123456789abcdef\"]"))
        assertTrue(body.contains("\"replyToMessageId\":\"msg_a0\""))
        assertEquals("Edited queued", updated?.queuedMessages?.single()?.text)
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

    @Test
    fun responseDecodingRunsOffCallerDispatcherWithoutBlockingCaller() = runBlocking {
        // 1. reviveClosedTab with a multi-message payload
        val revivePayload =
            """{
                "tab":{"id":"tab_revived","title":"Revived","agent":"claude","cwd":"/work","messageCount":3,"lastMessageId":"m3","seq":120},
                "messages":[
                    {"id":"m1","tabId":"tab_revived","role":"user","text":"Explain perf issue","status":"complete"},
                    {"id":"m2","tabId":"tab_revived","role":"assistant","text":"JSON decode ran on Main.","thinking":"Checking dispatchers","status":"complete"},
                    {"id":"m3","tabId":"tab_revived","role":"user","text":"Fix it off main","status":"complete"}
                ],
                "hasMore":true,
                "totalCount":42,
                "seq":120,
                "streamEpoch":"ep_revive"
            }"""
        assertOffCallerResponseDecode(
            response = MockResponse().setBody(revivePayload),
            call = { api -> api.reviveClosedTab(config, "tab_revived") },
        ) { revived ->
            assertEquals("tab_revived", revived.tab.id)
            assertEquals("Revived", revived.tab.title)
            assertEquals(3, revived.messages.size)
            assertEquals(MessageRole.USER, revived.messages[0].role)
            assertEquals("JSON decode ran on Main.", revived.messages[1].text)
            assertEquals("Checking dispatchers", revived.messages[1].thinking)
            assertEquals("m3", revived.messages[2].id)
            assertTrue(revived.hasMore)
            assertEquals(42, revived.totalCount)
            assertEquals(120L, revived.seq)
            assertEquals("ep_revive", revived.streamEpoch)
        }
        assertEquals(
            "/api/tabs/closed/tab_revived/revive",
            server.takeRequest(2, TimeUnit.SECONDS)?.path,
        )

        // 2. listClosedTabs
        val closedTabsPayload =
            """{
                "closedTabs":[
                    {"id":"c1","title":"Older Chat","agent":"claude","cwd":"/repo","model":"claude-sonnet-4-6","lastMessagePreview":"Done","closedAt":1700000100},
                    {"id":"c2","title":"Shell","agent":"shell","cwd":"/tmp","closedAt":1700000200}
                ]
            }"""
        assertOffCallerResponseDecode(
            response = MockResponse().setBody(closedTabsPayload),
            call = { api -> api.listClosedTabs(config) },
        ) { closed ->
            assertEquals(2, closed.closedTabs.size)
            assertEquals("c1", closed.closedTabs[0].id)
            assertEquals("claude-sonnet-4-6", closed.closedTabs[0].model)
            assertEquals("c2", closed.closedTabs[1].id)
            assertEquals(AgentKind.Shell, closed.closedTabs[1].agent)
        }
        assertEquals("/api/tabs/closed", server.takeRequest(2, TimeUnit.SECONDS)?.path)

        // 3. getAgentModels
        val modelsPayload =
            """{
                "agent":"claude",
                "defaultModel":"claude-sonnet-4-6",
                "models":[
                    {"id":"claude-sonnet-4-6","name":"Claude Sonnet 4.6","description":"Fast","isDefault":true},
                    {"id":"claude-opus-4-6","name":"Claude Opus 4.6","description":"Deep","isDefault":false}
                ]
            }"""
        assertOffCallerResponseDecode(
            response = MockResponse().setBody(modelsPayload),
            call = { api -> api.getAgentModels(config, AgentKind.Claude, refresh = true) },
        ) { models ->
            assertEquals(AgentKind.Claude, models.agent)
            assertEquals("claude-sonnet-4-6", models.defaultModel)
            assertEquals(2, models.models.size)
            assertTrue(models.models[0].isDefault)
            assertEquals("claude-opus-4-6", models.models[1].id)
        }
        assertEquals(
            "/api/agents/claude/models?refresh=1",
            server.takeRequest(2, TimeUnit.SECONDS)?.path,
        )

        // 4. downloadArtifactContent (multi-KB UTF-8 HTML)
        val htmlBody = buildString {
            append("<!doctype html><html><body><h1>Perf Report — UTF-8 ✓</h1>")
            repeat(512) { idx ->
                append("<p>Row $idx: rendered off-main without blocking UI thread.</p>")
            }
            append("</body></html>")
        }
        assertOffCallerResponseDecode(
            response = MockResponse().setBody(htmlBody),
            call = { api -> api.downloadArtifactContent(config, "t1", "art_1") },
        ) { decodedHtml ->
            assertEquals(htmlBody, decodedHtml)
        }
        assertEquals(
            "/api/tabs/t1/artifacts/art_1/content",
            server.takeRequest(2, TimeUnit.SECONDS)?.path,
        )
    }

    @Test
    fun requestEncodingRunsOffCallerDispatcherBeforeSendingHttpRequest() = runBlocking {
        // 1. uploadDebugDump with large Base64 screenshot + logcat + events
        val largeEvents = buildString {
            repeat(300) { idx ->
                append("""{"ts":${1700000000L + idx},"event":"http_ok","detail":"row-$idx"}""")
                append('\n')
            }
        }
        val largeLogcat = buildString {
            repeat(300) { idx ->
                append("12-08 06:00:00.000 I/AgentsTerm: log line $idx with diagnostic details\n")
            }
        }
        val largeScreenshotBase64 = "A".repeat(128 * 1024)
        val dumpRequest =
            DebugDumpUploadRequest(
                dumpId = "dump-330",
                createdAt = 1_700_000_000_000L,
                note = "Off-main encode verification",
                appVersion = "1.0.0-test",
                deviceInfo = "TestDevice",
                connectionSummary = "127.0.0.1",
                workspaceStateJson = """{"tabs":3}""",
                eventsNdjson = largeEvents,
                logcat = largeLogcat,
                screenshotPngBase64 = largeScreenshotBase64,
            )
        server.enqueue(
            MockResponse()
                .setBody(
                    """{"ok":true,"dumpId":"dump-330","remoteDir":"/tmp/dumps/dump-330","files":["screenshot.png","events.ndjson","logcat.txt"]}""",
                ),
        )
        withDedicatedDispatchers(gateOnDispatchNumber = 1) { callerDispatcher, jsonDispatcher ->
            val api = AgentsTermApiClient(jsonDispatcher = jsonDispatcher)
            withTimeout(5_000L) {
                coroutineScope {
                    val deferred =
                        async(callerDispatcher) { api.uploadDebugDump(config, dumpRequest) }
                    assertTrue(
                        "Expected jsonDispatcher entry gate to be hit",
                        jsonDispatcher.gateEntered.await(3, TimeUnit.SECONDS),
                    )
                    val callerThread = withContext(callerDispatcher) { Thread.currentThread().name }
                    assertTrue(
                        "Expected callerDispatcher thread, got $callerThread",
                        callerThread.startsWith("test-api-caller"),
                    )
                    assertNull(
                        "Server must not receive request before jsonDispatcher encode gate opens",
                        server.takeRequest(100, TimeUnit.MILLISECONDS),
                    )
                    assertEquals(0, server.requestCount)
                    assertFalse(deferred.isCompleted)

                    jsonDispatcher.gateRelease.countDown()
                    val response = deferred.await()
                    assertTrue(response.ok)
                    assertEquals("dump-330", response.dumpId)
                    assertEquals("/tmp/dumps/dump-330", response.remoteDir)
                    assertEquals(
                        listOf("screenshot.png", "events.ndjson", "logcat.txt"),
                        response.files,
                    )
                }
            }
            val recordedReq = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("POST", recordedReq.method)
            assertEquals("/api/debug/dumps", recordedReq.path)
            assertEquals("application/json; charset=utf-8", recordedReq.getHeader("Content-Type"))
            assertEquals("gzip", recordedReq.getHeader("Content-Encoding"))
            val decodedJson =
                GzipSource(recordedReq.body).buffer().use { source -> source.readUtf8() }
            val decodedBody = decodeAgentsTermJson<DebugDumpUploadRequest>(decodedJson)
            assertEquals(dumpRequest, decodedBody)
            assertEquals(2, jsonDispatcher.dispatchCount)
            assertTrue(jsonDispatcher.executedThreadNames.all { it.startsWith("test-api-json") })
        }

        // 2. sendMessage
        val skill = MessageSkillInput(id = "sk_1", name = "perf", instructions = "Stay off Main")
        server.enqueue(
            MockResponse()
                .setBody(
                    """{"userMessage":{"id":"m10","tabId":"t1","role":"user","text":"hello off-main","clientMutationId":"mut-encode-1"},"assistantMessage":{"id":"m11","tabId":"t1","role":"assistant","text":"","status":"streaming"}}""",
                ),
        )
        withDedicatedDispatchers(gateOnDispatchNumber = 1) { callerDispatcher, jsonDispatcher ->
            val api = AgentsTermApiClient(jsonDispatcher = jsonDispatcher)
            withTimeout(5_000L) {
                coroutineScope {
                    val deferred =
                        async(callerDispatcher) {
                            api.sendMessage(
                                config = config,
                                tabId = "t1",
                                text = "hello off-main",
                                overridePermissionMode = PermissionMode.PLAN,
                                attachmentIds = listOf("att_1", "att_2"),
                                skills = listOf(skill),
                                clientMutationId = "  mut-encode-1  ",
                            )
                        }
                    assertTrue(
                        "Expected jsonDispatcher entry gate to be hit",
                        jsonDispatcher.gateEntered.await(3, TimeUnit.SECONDS),
                    )
                    val callerThread = withContext(callerDispatcher) { Thread.currentThread().name }
                    assertTrue(
                        "Expected callerDispatcher thread, got $callerThread",
                        callerThread.startsWith("test-api-caller"),
                    )
                    assertNull(
                        "Server must not receive sendMessage before encode gate opens",
                        server.takeRequest(100, TimeUnit.MILLISECONDS),
                    )
                    assertEquals(1, server.requestCount)
                    assertFalse(deferred.isCompleted)

                    jsonDispatcher.gateRelease.countDown()
                    val resp = deferred.await()
                    assertEquals("m10", resp.userMessage?.id)
                    assertEquals("mut-encode-1", resp.userMessage?.clientMutationId)
                    assertEquals("m11", resp.assistantMessage?.id)
                }
            }
            val recordedReq = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("POST", recordedReq.method)
            assertEquals("/api/tabs/t1/messages", recordedReq.path)
            val decodedReq = decodeAgentsTermJson<SendMessageRequest>(recordedReq.body.readUtf8())
            assertEquals(
                SendMessageRequest(
                    text = "hello off-main",
                    overridePermissionMode = PermissionMode.PLAN,
                    attachments = listOf("att_1", "att_2"),
                    skills = listOf(skill),
                    clientMutationId = "mut-encode-1",
                ),
                decodedReq,
            )
            assertEquals(2, jsonDispatcher.dispatchCount)
            assertTrue(jsonDispatcher.executedThreadNames.all { it.startsWith("test-api-json") })
        }

        // 3. sendStdin
        server.enqueue(MockResponse().setBody("""{"ok":true}"""))
        withDedicatedDispatchers(gateOnDispatchNumber = 1) { callerDispatcher, jsonDispatcher ->
            val api = AgentsTermApiClient(jsonDispatcher = jsonDispatcher)
            withTimeout(5_000L) {
                coroutineScope {
                    val job =
                        launch(callerDispatcher) {
                            api.sendStdin(config, "t1", data = "y\n", eof = true)
                        }
                    assertTrue(jsonDispatcher.gateEntered.await(3, TimeUnit.SECONDS))
                    val callerThread = withContext(callerDispatcher) { Thread.currentThread().name }
                    assertTrue(
                        "Expected callerDispatcher thread, got $callerThread",
                        callerThread.startsWith("test-api-caller"),
                    )
                    assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
                    jsonDispatcher.gateRelease.countDown()
                    job.join()
                }
            }
            val recordedReq = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("/api/tabs/t1/stdin", recordedReq.path)
            assertEquals(
                SendStdinRequest(data = "y\n", eof = true),
                decodeAgentsTermJson<SendStdinRequest>(recordedReq.body.readUtf8()),
            )
            assertTrue(jsonDispatcher.executedThreadNames.all { it.startsWith("test-api-json") })
        }
    }

    @Test
    fun cancellationDuringEncodeAndDecodeThrowsCancellationWithoutLoggingHttpException() =
        runBlocking {
            // 1. Cancel during request encode (gated before encoding/sending)
            val encodeRecorder = DebugRecorder()
            withDedicatedDispatchers(gateOnDispatchNumber = 1) { callerDispatcher, jsonDispatcher ->
                val api =
                    AgentsTermApiClient(
                        debugRecorder = encodeRecorder,
                        jsonDispatcher = jsonDispatcher,
                    )
                var caughtCancellation = false
                withTimeout(5_000L) {
                    val job =
                        launch(callerDispatcher) {
                            try {
                                api.uploadDebugDump(
                                    config,
                                    DebugDumpUploadRequest(dumpId = "cancel-1"),
                                )
                            } catch (err: CancellationException) {
                                caughtCancellation = true
                                throw err
                            }
                        }
                    assertTrue(jsonDispatcher.gateEntered.await(3, TimeUnit.SECONDS))
                    job.cancel()
                    jsonDispatcher.gateRelease.countDown()
                    job.join()
                }
                delay(50L)
                assertTrue("Expected CancellationException during encode", caughtCancellation)
                assertEquals(0, server.requestCount)
                assertTrue(
                    "Encode cancellation must not log http_exception",
                    encodeRecorder.snapshot().none { it.event == "http_exception" },
                )
            }

            // 2. Cancel during response decode (gated after HTTP response before decode)
            val decodeRecorder = DebugRecorder()
            server.enqueue(
                MockResponse()
                    .setBody(
                        """{"tab":{"id":"t1","title":"T","agent":"claude","cwd":"/"},"messages":[]}""",
                    ),
            )
            withDedicatedDispatchers(gateOnDispatchNumber = 2) { callerDispatcher, jsonDispatcher ->
                val api =
                    AgentsTermApiClient(
                        debugRecorder = decodeRecorder,
                        jsonDispatcher = jsonDispatcher,
                    )
                var caughtCancellation = false
                withTimeout(5_000L) {
                    val job =
                        launch(callerDispatcher) {
                            try {
                                api.reviveClosedTab(config, "t1")
                            } catch (err: CancellationException) {
                                caughtCancellation = true
                                throw err
                            }
                        }
                    assertTrue(jsonDispatcher.gateEntered.await(3, TimeUnit.SECONDS))
                    job.cancel()
                    jsonDispatcher.gateRelease.countDown()
                    job.join()
                }
                delay(50L)
                assertTrue("Expected CancellationException during decode", caughtCancellation)
                assertEquals(1, server.requestCount)
                assertTrue(
                    "Decode cancellation must not log http_exception",
                    decodeRecorder.snapshot().none { it.event == "http_exception" },
                )
            }
        }

    @Test
    fun malformedJsonPropagatesDecodeErrorsAndIdempotentRetriesStayOffCaller() = runBlocking {
        val recorder = DebugRecorder()
        withDedicatedDispatchers { callerDispatcher, jsonDispatcher ->
            val api = AgentsTermApiClient(debugRecorder = recorder, jsonDispatcher = jsonDispatcher)

            // Malformed JSON from GET endpoint propagates Moshi decode error cleanly.
            server.enqueue(MockResponse().setBody("""{"agent": }"""))
            val getErr = runCatching {
                withContext(callerDispatcher) {
                    api.getAgentModels(config, AgentKind.Claude)
                }
            }
                .exceptionOrNull()
            assertTrue(
                "Expected JsonEncodingException, got $getErr",
                getErr is JsonEncodingException,
            )
            assertEquals(1, server.requestCount)

            // Malformed 200 JSON on idempotent sendMessage must NOT retry; propagates cleanly.
            server.enqueue(MockResponse().setBody("""{"userMessage": }"""))
            val postErr = runCatching {
                withContext(callerDispatcher) {
                    api.sendMessage(config, "t1", "hi", clientMutationId = "mut-malformed")
                }
            }
                .exceptionOrNull()
            assertTrue(
                "Expected JsonEncodingException, got $postErr",
                postErr is JsonEncodingException,
            )
            assertEquals(2, server.requestCount)
            assertTrue(recorder.snapshot().none { it.event == "http_exception" })
            assertTrue(jsonDispatcher.executedThreadNames.all { it.startsWith("test-api-json") })
        }

        // Idempotent retry on transient IO failure encodes once and decodes off-caller.
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(
            MockResponse()
                .setBody(
                    """{"userMessage":{"id":"m99","tabId":"t1","role":"user","text":"retry me","clientMutationId":"mut-off-main"},"assistantMessage":{"id":"m100","tabId":"t1","role":"assistant","text":"","status":"streaming"}}""",
                ),
        )
        // Dispatch #1 = encode + attempt 1, #2 = IOException catch + attempt 2, #3 = decode attempt
        // 2 response.
        withDedicatedDispatchers(gateOnDispatchNumber = 3) { callerDispatcher, jsonDispatcher ->
            val api = AgentsTermApiClient(jsonDispatcher = jsonDispatcher)
            withTimeout(5_000L) {
                coroutineScope {
                    val deferred =
                        async(callerDispatcher) {
                            api.sendMessage(
                                config,
                                "t1",
                                "retry me",
                                clientMutationId = "mut-off-main",
                            )
                        }
                    assertTrue(jsonDispatcher.gateEntered.await(3, TimeUnit.SECONDS))
                    val callerThread = withContext(callerDispatcher) { Thread.currentThread().name }
                    assertTrue(
                        "Expected callerDispatcher thread, got $callerThread",
                        callerThread.startsWith("test-api-caller"),
                    )
                    assertFalse(deferred.isCompleted)

                    jsonDispatcher.gateRelease.countDown()
                    val resp = deferred.await()
                    assertEquals("m99", resp.userMessage?.id)
                    assertEquals("mut-off-main", resp.userMessage?.clientMutationId)
                }
            }
            // Drain the two earlier malformed-JSON requests first.
            server.takeRequest(2, TimeUnit.SECONDS)
            server.takeRequest(2, TimeUnit.SECONDS)
            val attempt1 = server.takeRequest(2, TimeUnit.SECONDS)!!
            val attempt2 = server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals(
                "mut-off-main",
                decodeAgentsTermJson<SendMessageRequest>(attempt1.body.readUtf8()).clientMutationId,
            )
            assertEquals(
                "mut-off-main",
                decodeAgentsTermJson<SendMessageRequest>(attempt2.body.readUtf8()).clientMutationId,
            )
            assertEquals("close", attempt2.getHeader("Connection"))
            assertEquals(3, jsonDispatcher.dispatchCount)
            assertTrue(jsonDispatcher.executedThreadNames.all { it.startsWith("test-api-json") })
        }
    }

    @Test
    fun listDirectoriesSendsQueryAndLimitAndDecodesTruncationMetadata() = runBlocking {
        val api = AgentsTermApiClient()
        server.enqueue(
            MockResponse()
                .setBody(
                    """{"path":"/tmp","parent":"/","directories":[{"name":"proj-a","path":"/tmp/proj-a"}],"exists":true,"truncated":true,"totalCount":2072}""",
                ),
        )
        val res = api.listDirectories(config, path = "/tmp", query = "  proj ", limit = 25)
        assertEquals("/tmp", res.path)
        assertEquals("/", res.parent)
        assertTrue(res.exists)
        assertTrue(res.truncated)
        assertEquals(2072, res.totalCount)
        assertEquals(listOf("proj-a"), res.directories.map { it.name })

        val req = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("GET", req.method)
        assertEquals("/api/fs", req.requestUrl?.encodedPath)
        assertEquals("/tmp", req.requestUrl?.queryParameter("path"))
        assertEquals("proj", req.requestUrl?.queryParameter("q"))
        assertEquals("25", req.requestUrl?.queryParameter("limit"))
    }

    private suspend fun <T> assertOffCallerResponseDecode(
        response: MockResponse,
        call: suspend (AgentsTermApiClient) -> T,
        verify: (T) -> Unit,
    ) {
        server.enqueue(response)
        withDedicatedDispatchers(gateOnDispatchNumber = 2) { callerDispatcher, jsonDispatcher ->
            val api = AgentsTermApiClient(jsonDispatcher = jsonDispatcher)
            withTimeout(5_000L) {
                coroutineScope {
                    val deferred = async(callerDispatcher) { call(api) }
                    assertTrue(
                        "Expected post-response resume on jsonDispatcher",
                        jsonDispatcher.gateEntered.await(3, TimeUnit.SECONDS),
                    )
                    assertFalse(
                        "Call should not finish while decode is gated on jsonDispatcher",
                        deferred.isCompleted,
                    )
                    val callerThread = withContext(callerDispatcher) { Thread.currentThread().name }
                    assertTrue(
                        "Expected callerDispatcher thread, got $callerThread",
                        callerThread.startsWith("test-api-caller"),
                    )
                    assertFalse(
                        "Caller thread stayed unblocked while decode remained gated",
                        deferred.isCompleted,
                    )

                    jsonDispatcher.gateRelease.countDown()
                    val result = deferred.await()
                    verify(result)
                }
            }
            assertEquals(2, jsonDispatcher.dispatchCount)
            assertTrue(jsonDispatcher.executedThreadNames.all { it.startsWith("test-api-json") })
        }
    }

    private suspend fun withDedicatedDispatchers(
        gateOnDispatchNumber: Int? = null,
        block:
            suspend (
                callerDispatcher: CoroutineDispatcher,
                jsonDispatcher: GatedRecordingDispatcher,
            ) -> Unit,
    ) {
        val callerExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "test-api-caller").apply { isDaemon = true }
        }
        val jsonExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "test-api-json").apply { isDaemon = true }
        }
        val callerDispatcher = callerExecutor.asCoroutineDispatcher()
        val jsonDelegate = jsonExecutor.asCoroutineDispatcher()
        val jsonDispatcher = GatedRecordingDispatcher(jsonDelegate, gateOnDispatchNumber)
        try {
            block(callerDispatcher, jsonDispatcher)
        } finally {
            jsonDispatcher.gateRelease.countDown()
            callerDispatcher.close()
            jsonDelegate.close()
        }
    }

    private class GatedRecordingDispatcher(
        private val delegate: CoroutineDispatcher,
        private val gateOnDispatchNumber: Int? = null,
    ) : CoroutineDispatcher() {
        private val dispatchCounter = AtomicInteger(0)
        val executedThreadNames: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val gateEntered = CountDownLatch(1)
        val gateRelease = CountDownLatch(1)

        val dispatchCount: Int
            get() = dispatchCounter.get()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            val dispatchNumber = dispatchCounter.incrementAndGet()
            delegate.dispatch(context) {
                executedThreadNames.add(Thread.currentThread().name)
                if (dispatchNumber == gateOnDispatchNumber) {
                    gateEntered.countDown()
                    gateRelease.await(5, TimeUnit.SECONDS)
                }
                block.run()
            }
        }
    }
}
