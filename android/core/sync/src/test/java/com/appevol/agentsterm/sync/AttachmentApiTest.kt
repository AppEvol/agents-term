package com.appevol.agentsterm.sync

import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.AttachmentLimits
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.QueuedMessage
import com.appevol.agentsterm.data.SendMessageRequest
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.attachmentLimitsForTab
import com.appevol.agentsterm.data.decodeAgentsTermJson
import com.appevol.agentsterm.data.encodeAgentsTermJson
import com.appevol.agentsterm.testing.TestIo
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The wire format of image attachments, in both directions and against older daemons. */
class AttachmentApiTest {

    private val server = MockWebServer()
    private val api = AgentsTermApiClient()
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
    fun uploadPostsTheRawImageAndReturnsItsId() = runBlocking {
        server.enqueue(
            MockResponse()
                .setBody(
                    """{"attachment":{"id":"att_1f","name":"att_1f.png","mimeType":"image/png","bytes":4,"path":"/vm/att_1f.png"}}""",
                ),
        )
        val bytes = byteArrayOf(1, 2, 3, 4)

        val attachment = api.uploadAttachment(config, "tab_9", bytes, "image/png")

        assertEquals("att_1f", attachment.id)
        assertEquals("/vm/att_1f.png", attachment.path)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/tabs/tab_9/attachments", request.path)
        assertEquals("Bearer secret-token", request.getHeader("Authorization"))
        assertEquals("image/png", request.getHeader("Content-Type"))
        assertArrayEquals(bytes, request.body.readByteArray())
    }

    @Test
    fun uploadWithFileNameEncodesFilenameQueryParam() = runBlocking {
        server.enqueue(
            MockResponse()
                .setBody(
                    """{"attachment":{"id":"att_pdf1","name":"Q4_Report.pdf","mimeType":"application/pdf","bytes":5,"path":"/vm/att_pdf1_Q4_Report.pdf"}}""",
                ),
        )
        val bytes = "%PDF-".toByteArray()

        val attachment =
            api.uploadAttachment(
                config,
                "tab_9",
                bytes,
                "application/pdf",
                fileName = "Q4 Report.pdf",
            )

        assertEquals("att_pdf1", attachment.id)
        assertEquals("Q4_Report.pdf", attachment.name)
        assertEquals("application/pdf", attachment.mimeType)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/tabs/tab_9/attachments?filename=Q4%20Report.pdf", request.path)
        assertEquals("application/pdf", request.getHeader("Content-Type"))
        assertArrayEquals(bytes, request.body.readByteArray())
    }

    @Test
    fun uploadSurfacesTheDaemonsReasonWhenAnImageIsRefused() {
        server.enqueue(
            MockResponse()
                .setResponseCode(413)
                .setBody("""{"error":"Images can be at most 8 MB"}"""),
        )

        val err =
            assertThrows(IOException::class.java) {
                runBlocking { api.uploadAttachment(config, "tab_9", ByteArray(8), "image/jpeg") }
            }
        assertEquals("Images can be at most 8 MB", err.message)
    }

    @Test
    fun uploadStreamStreamsBytesWithContentLengthAndClosesInputStream() = runBlocking {
        server.enqueue(
            MockResponse()
                .setBody(
                    """{"attachment":{"id":"att_vid1","name":"clip.mp4","mimeType":"video/mp4","bytes":131072,"path":"/vm/att_vid1_clip.mp4"}}""",
                ),
        )
        val payload = ByteArray(128 * 1024) { (it % 251).toByte() }
        val closed = AtomicBoolean(false)
        val stream =
            object : ByteArrayInputStream(payload) {
                override fun close() {
                    closed.set(true)
                    super.close()
                }
            }

        val attachment =
            api.uploadAttachmentStream(
                config = config,
                tabId = "tab_9",
                inputStream = stream,
                contentLength = payload.size.toLong(),
                maxBytes = 500L * 1024 * 1024,
                mimeType = "video/mp4",
                fileName = "clip.mp4",
            )

        assertEquals("att_vid1", attachment.id)
        assertEquals("video/mp4", attachment.mimeType)
        assertTrue("InputStream must be closed after upload", closed.get())
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/tabs/tab_9/attachments?filename=clip.mp4", request.path)
        assertEquals("video/mp4", request.getHeader("Content-Type"))
        assertEquals(payload.size.toString(), request.getHeader("Content-Length"))
        assertArrayEquals(payload, request.body.readByteArray())
    }

    @Test
    fun uploadStreamAbortsWhenUnknownLengthStreamExceedsMaxBytes() {
        val payload = ByteArray(2048) { 0x2A }
        val closed = AtomicBoolean(false)
        val stream =
            object : ByteArrayInputStream(payload) {
                override fun close() {
                    closed.set(true)
                    super.close()
                }
            }

        val err =
            assertThrows(IOException::class.java) {
                runBlocking {
                    api.uploadAttachmentStream(
                        config = config,
                        tabId = "tab_9",
                        inputStream = stream,
                        contentLength = -1L,
                        maxBytes = 1024L,
                        mimeType = "video/mp4",
                        fileName = "oversize.mp4",
                    )
                }
            }

        assertTrue(err.message.orEmpty().contains("too large", ignoreCase = true))
        assertTrue("InputStream must be closed when aborted for size", closed.get())
    }

    @Test
    fun downloadToFileStreamsBytesDirectlyToDisk() = runBlocking {
        val bytes = ByteArray(96 * 1024) { (it % 239).toByte() }
        server.enqueue(
            MockResponse().setHeader("Content-Type", "video/mp4").setBody(Buffer().write(bytes)),
        )
        val target = TestIo.newTempFile("agentsterm_dl_", ".mp4")
        try {
            val written = api.downloadAttachmentToFile(config, "tab_9", "att_vid1", target)
            assertEquals(bytes.size.toLong(), written)
            assertArrayEquals(bytes, target.readBytes())
        } finally {
            target.delete()
        }
    }

    @Test
    fun sendMessageRefersToUploadedImagesById() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"queued":false}"""))
        server.enqueue(MockResponse().setBody("""{"queued":false}"""))

        api.sendMessage(config, "tab_9", "what is this?", attachmentIds = listOf("att_1", "att_2"))
        api.sendMessage(config, "tab_9", "text only")

        val withImages = server.takeRequest()
        assertEquals("/api/tabs/tab_9/messages", withImages.path)
        assertEquals(
            SendMessageRequest(text = "what is this?", attachments = listOf("att_1", "att_2")),
            decodeAgentsTermJson<SendMessageRequest>(withImages.body.readUtf8()),
        )
        val textOnly = server.takeRequest().body.readUtf8()
        assertFalse(
            "A plain message looks exactly as it did before attachments: $textOnly",
            "attachments" in textOnly,
        )
    }

    @Test
    fun interruptCarriesTheImagesOfTheMessageBeingSentNow() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ok":true}"""))

        api.interruptTab(
            config,
            "tab_9",
            processQueue = true,
            text = null,
            attachmentIds = listOf("att_7"),
        )

        val body = server.takeRequest().body.readUtf8()
        assertTrue(body, """"attachments":["att_7"]""" in body)
        assertTrue(body, """"processQueue":true""" in body)
    }

    @Test
    fun downloadReturnsTheImageBytesAndFailsOnAMissingImage() {
        val bytes = ByteArray(2048) { (it % 251).toByte() }
        server.enqueue(
            MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(bytes)),
        )
        server.enqueue(
            MockResponse().setResponseCode(404).setBody("""{"error":"Attachment not found"}"""),
        )

        val downloaded = runBlocking { api.downloadAttachment(config, "tab_9", "att_1") }
        assertArrayEquals(bytes, downloaded)
        val request = server.takeRequest()
        assertEquals("/api/tabs/tab_9/attachments/att_1", request.path)
        assertEquals("Bearer secret-token", request.getHeader("Authorization"))

        assertThrows(IOException::class.java) {
            runBlocking { api.downloadAttachment(config, "tab_9", "att_gone") }
        }
        assertEquals("HTTP 404 is not retried", 2, server.requestCount)
    }

    @Test
    fun downloadRetriesOnceOnStalledOrDroppedConnectionWithFreshSocket() = runBlocking {
        val bytes = ByteArray(1024) { (it % 199).toByte() }
        val fastTimeoutApi = AgentsTermApiClient(attachmentReadTimeoutMs = 200L)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.enqueue(
            MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(bytes)),
        )

        val downloaded = fastTimeoutApi.downloadAttachment(config, "tab_9", "att_retry")

        assertArrayEquals(bytes, downloaded)
        assertEquals(2, server.requestCount)
        val first = server.takeRequest()
        val retry = server.takeRequest()
        assertEquals("/api/tabs/tab_9/attachments/att_retry", first.path)
        assertEquals("/api/tabs/tab_9/attachments/att_retry", retry.path)
        assertEquals("close", retry.getHeader("Connection"))
    }

    @Test
    fun messagesAndQueuedMessagesCarryTheirImages() {
        val message =
            decodeAgentsTermJson<ChatMessage>(
                """{"id":"m1","tabId":"t1","role":"user","text":"","attachments":[{"id":"att_1","mimeType":"image/jpeg","bytes":12}]}""",
            )
        assertEquals(listOf("att_1"), message.attachments.map { it.id })
        assertEquals("image/jpeg", message.attachments.single().mimeType)

        val queued =
            decodeAgentsTermJson<QueuedMessage>(
                """{"id":"q1","text":"","attachments":[{"id":"att_2"}]}""",
            )
        assertEquals("att_2", queued.attachments.single().id)

        // History written before attachments existed still loads.
        val old =
            decodeAgentsTermJson<ChatMessage>(
                """{"id":"m0","tabId":"t1","role":"user","text":"hi"}""",
            )
        assertTrue(old.attachments.isEmpty())
        assertEquals(old, decodeAgentsTermJson<ChatMessage>(encodeAgentsTermJson(old)))
    }

    @Test
    fun attachingIsOfferedOnlyWhenADaemonIsConnectedAndTheTabRunsAnAgent() {
        val agentTab =
            TabRecord(id = "t1", title = "Claude", agent = AgentKind.Claude, cwd = "/home")
        val shellTab = agentTab.copy(id = "t2", agent = AgentKind.Shell)
        val newDaemon =
            decodeAgentsTermJson<ServerInfo>(
                """{"version":"0.3.0","attachments":{"maxBytes":26214400,"maxPerMessage":8,"mimeTypes":["image/png"],"allowAnyFile":true}}""",
            )

        assertEquals(
            AttachmentLimits(
                maxBytes = 26_214_400,
                maxPerMessage = 8,
                mimeTypes = listOf("image/png"),
                allowAnyFile = true,
            ),
            attachmentLimitsForTab(newDaemon, agentTab),
        )
        assertNull(
            "Shell tabs run commands and take no images",
            attachmentLimitsForTab(newDaemon, shellTab),
        )
        assertNull(attachmentLimitsForTab(null, agentTab))
        assertNull(attachmentLimitsForTab(newDaemon, null))
    }

    @Test
    fun downloadTabInlineImageHandlesOkNotModifiedNotFoundAndUnsupportedMedia() = runBlocking {
        val bytes =
            byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "image/png")
                .setHeader("ETag", "\"etag-1\"")
                .setBody(Buffer().write(bytes)),
        )
        server.enqueue(MockResponse().setResponseCode(304).setHeader("ETag", "\"etag-1\""))
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(MockResponse().setResponseCode(415))

        val ok = api.downloadTabInlineImage(config, "tab_9", "screens/shot.png")
        assertTrue(ok is AgentsTermApiClient.InlineImageDownloadResult.Ok)
        ok as AgentsTermApiClient.InlineImageDownloadResult.Ok
        assertArrayEquals(bytes, ok.bytes)
        assertEquals("image/png", ok.mimeType)
        assertEquals("\"etag-1\"", ok.etag)
        val firstReq = server.takeRequest()
        assertEquals("/api/tabs/tab_9/image?path=screens%2Fshot.png", firstReq.path)
        assertEquals("Bearer secret-token", firstReq.getHeader("Authorization"))

        val notMod =
            api.downloadTabInlineImage(
                config,
                "tab_9",
                "screens/shot.png",
                ifNoneMatch = "\"etag-1\"",
            )
        assertEquals(
            AgentsTermApiClient.InlineImageDownloadResult.NotModified("\"etag-1\""),
            notMod,
        )
        assertEquals("\"etag-1\"", server.takeRequest().getHeader("If-None-Match"))

        assertEquals(
            AgentsTermApiClient.InlineImageDownloadResult.NotFound,
            api.downloadTabInlineImage(config, "tab_9", "missing.png"),
        )
        assertEquals(
            AgentsTermApiClient.InlineImageDownloadResult.UnsupportedMedia,
            api.downloadTabInlineImage(config, "tab_9", "secret.txt"),
        )
    }
}
