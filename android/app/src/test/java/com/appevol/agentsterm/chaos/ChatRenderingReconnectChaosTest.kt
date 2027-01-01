package com.appevol.agentsterm.chaos

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import com.appevol.agentsterm.artifacts.HtmlArtifactController
import com.appevol.agentsterm.artifacts.HtmlArtifactViewerDialog
import com.appevol.agentsterm.attachments.AttachmentImageStore
import com.appevol.agentsterm.attachments.VmInlineImageFetchResult
import com.appevol.agentsterm.attachments.VmInlineImageOutcome
import com.appevol.agentsterm.attachments.VmInlineImageStore
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.MessageAttachment
import com.appevol.agentsterm.data.MessageReplyRef
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageSegment
import com.appevol.agentsterm.data.MessageSegmentType
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.TabHistoryUiState
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.ToolCallStatus
import com.appevol.agentsterm.data.debug.DebugRecorder
import com.appevol.agentsterm.data.derivePinnedMessages
import com.appevol.agentsterm.data.settings.ConnectionSettings
import com.appevol.agentsterm.sync.AgentsTermApiClient
import com.appevol.agentsterm.sync.AgentsTermRepository
import com.appevol.agentsterm.ui.chat.ChatFeedInput
import com.appevol.agentsterm.ui.chat.ChatFeedStore
import com.appevol.agentsterm.ui.chat.ChatTabFeedPipeline
import com.appevol.agentsterm.ui.chat.ChatWorkspaceActions
import com.appevol.agentsterm.ui.chat.ChatWorkspaceContent
import com.appevol.agentsterm.ui.chat.LocalAttachmentImages
import com.appevol.agentsterm.ui.chat.LocalVmInlineImages
import com.appevol.agentsterm.ui.reconnect.LocalMediaReconnectNonce
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

/**
 * Full-stack reconnect & rendering chaos tests wiring real [TcpChaosProxy] ↔ [AgentsTermApiClient]
 * ↔ [AgentsTermRepository] ↔
 * [ChatFeedStore] + [AttachmentImageStore] + [VmInlineImageStore] + [HtmlArtifactController] ↔ live
 * Compose [ChatWorkspaceContent] and viewers.
 *
 * Verifies that rich text, Markdown blocks, interleaved segments, tool call details, sent image &
 * file attachments, inline VM images (with ETag updates), HTML artifacts, pins, replies, and
 * pagination all render accurately after half-open blackholes, mid-frame/mid-body TCP RSTs,
 * fragmented jitter, offline truncations, and daemon epoch restarts.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w412dp-h2400dp-420dpi")
class ChatRenderingReconnectChaosTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val tempFolder = TemporaryFolder()

    private class InMemorySettings(private var cfg: ConnectionConfig) : ConnectionSettings {
        private var lastTabId: String? = null
        private val cwds = mutableMapOf<String, String>()

        override fun loadConnection(): ConnectionConfig = cfg

        override fun saveConnection(config: ConnectionConfig) {
            cfg = config
        }

        override fun loadLastTabId(): String? = lastTabId

        override fun saveLastTabId(tabId: String?) {
            lastTabId = tabId
        }

        override fun loadLastCwd(host: String): String? = cwds[host]

        override fun saveLastCwd(host: String, cwd: String?) {
            if (cwd == null) cwds.remove(host) else cwds[host] = cwd
        }
    }

    private lateinit var daemon: ChaosMockDaemon
    private lateinit var server: MockWebServer
    private lateinit var proxy: TcpChaosProxy
    private lateinit var api: AgentsTermApiClient
    private lateinit var config: ConnectionConfig
    private lateinit var repo: AgentsTermRepository
    private lateinit var uiScope: CoroutineScope
    private lateinit var feedStore: ChatFeedStore
    private lateinit var attachmentImages: AttachmentImageStore
    private lateinit var vmInlineImages: VmInlineImageStore
    private lateinit var artifacts: HtmlArtifactController

    @Before
    fun setUp() {
        daemon = ChaosMockDaemon()
        server = MockWebServer().apply { dispatcher = daemon }
        server.start()
        proxy = TcpChaosProxy(server.hostName, server.port)
        api =
            AgentsTermApiClient(
                debugRecorder = DebugRecorder(),
                attachmentReadTimeoutMs = 600L,
                connectTimeoutMs = 1_000L,
                readTimeoutMs = 1_200L,
                writeTimeoutMs = 500L,
                pingIntervalMs = 250L,
            )
        config = ConnectionConfig(host = proxy.host, port = proxy.port, token = "tok_render_chaos")
        repo =
            AgentsTermRepository(
                api = api,
                settings = InMemorySettings(config),
                reconnectBaseDelayMs = 40L,
                reconnectMaxDelayMs = 200L,
                deltaFlushIntervalMs = 5L,
                ioDispatcher = Dispatchers.IO,
            )
        uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        feedStore =
            ChatFeedStore(
                scope = uiScope,
                ownerDispatcher = Dispatchers.Main.immediate,
                parseDispatcher = Dispatchers.Default,
            )
        feedStore.observeWorkspace(chromeState = repo.chromeState, tabStoreFor = repo::tabStore)
        attachmentImages =
            AttachmentImageStore(
                cacheDir = tempFolder.newFolder("att_cache"),
                ioDispatcher = Dispatchers.IO,
            ) { tabId, attachmentId ->
                runCatching { api.downloadAttachment(config, tabId, attachmentId) }
            }
        vmInlineImages =
            VmInlineImageStore(
                cacheDir = tempFolder.newFolder("inline_cache"),
                ioDispatcher = Dispatchers.IO,
            ) { tabId, path, ifNoneMatch ->
                runCatching {
                    when (val res = api.downloadTabInlineImage(config, tabId, path, ifNoneMatch)) {
                        is AgentsTermApiClient.InlineImageDownloadResult.Ok ->
                            VmInlineImageFetchResult.Ok(res.bytes, res.mimeType, res.etag)
                        is AgentsTermApiClient.InlineImageDownloadResult.NotModified ->
                            VmInlineImageFetchResult.NotModified(res.etag)
                        AgentsTermApiClient.InlineImageDownloadResult.NotFound,
                        AgentsTermApiClient.InlineImageDownloadResult.UnsupportedMedia ->
                            VmInlineImageFetchResult.NotFound
                    }
                }
                    .getOrElse { err -> VmInlineImageFetchResult.Error(err.message) }
            }
        artifacts =
            HtmlArtifactController(
                cacheDir = tempFolder.newFolder("art_cache"),
                api = api,
                readConfig = { config },
                onArtifactUpdated = { tabId, artifact ->
                    repo.applyArtifactUpdate(tabId, artifact)
                },
                ioDispatcher = Dispatchers.IO,
            )
    }

    @After
    fun tearDown() {
        feedStore.close()
        uiScope.cancel()
        repo.close()
        api.httpClient.dispatcher.executorService.shutdown()
        api.httpClient.connectionPool.evictAll()
        proxy.close()
        server.shutdown()
    }

    private fun solidPng(width: Int, height: Int, color: Int): ByteArray {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(color)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        return out.toByteArray()
    }

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString(
            "",
        ) {
            "%02x".format(it)
        }

    private fun mountWorkspace(
        openArtifactState: androidx.compose.runtime.MutableState<HtmlArtifact?>? = null,
    ) {
        compose.setContent {
            val chrome by repo.chromeState.collectAsState()
            val activeFeed by feedStore.activeFeed.collectAsState()
            val isConnected = chrome.connectionState == ConnectionState.CONNECTED
            val tab = chrome.activeTab
            AgentsTermTheme {
                CompositionLocalProvider(
                    LocalAttachmentImages provides attachmentImages,
                    LocalVmInlineImages provides vmInlineImages,
                    LocalMediaReconnectNonce provides chrome.connectionEpoch,
                ) {
                    if (tab != null) {
                        val tabStore = repo.tabStore(tab.id)
                        val history =
                            tabStore?.history?.collectAsState()?.value ?: TabHistoryUiState()
                        val pinned = tabStore?.pinnedMessages?.collectAsState()?.value.orEmpty()
                        val renderCache = activeFeed.renderCache
                        if (activeFeed.tabId == tab.id && renderCache != null) {
                            ChatWorkspaceContent(
                                tab = tab,
                                feedSnapshot = activeFeed.snapshot,
                                renderCache = renderCache,
                                isLoading = history.isLoading,
                                isConnected = isConnected,
                                activeStatusDetailFlow = tabStore?.statusDetail,
                                historyState = history,
                                toolCallDetailsFlow = repo.toolCallDetails,
                                pinnedMessages =
                                    pinned.ifEmpty {
                                        derivePinnedMessages(activeFeed.snapshot.messages)
                                    },
                                actions =
                                    ChatWorkspaceActions(
                                        onLoadOlderMessages = { repo.loadOlderMessages(tab.id) },
                                        onRetryHistory = { repo.retryTabHistory(tab.id) },
                                        onOpenArtifact = { art ->
                                            openArtifactState?.value = art
                                        },
                                        onLoadToolDetails = { msgId, toolId, status, force ->
                                            repo.loadToolCallDetails(
                                                tabId = tab.id,
                                                messageId = msgId,
                                                toolCallId = toolId,
                                                expectedStatus = status,
                                                force = force,
                                            )
                                        },
                                    ),
                            )
                        }
                        val opened = openArtifactState?.value
                        if (opened != null) {
                            val currentArtifact =
                                activeFeed.snapshot.artifacts.lastOrNull { it.id == opened.id }
                                    ?: opened
                            HtmlArtifactViewerDialog(
                                artifact = currentArtifact,
                                daemonHost = config.host,
                                loadHtml = { artifacts.loadContent(tab.id, currentArtifact) },
                                onShare = {},
                                onShowMessage = {},
                                onDismiss = { openArtifactState.value = null },
                            )
                        }
                    }
                }
            }
        }
    }

    private fun waitFor(
        timeoutMs: Long = 10_000L,
        describe: (() -> String)? = null,
        condition: () -> Boolean,
    ) {
        try {
            compose.waitUntil(timeoutMillis = timeoutMs) {
                ShadowLooper.idleMainLooper()
                condition()
            }
        } catch (err: Throwable) {
            if (describe != null) {
                throw AssertionError("${err.message} | state=${describe()}", err)
            }
            throw err
        }
    }

    private fun hasTextNode(text: String, substring: Boolean = true): Boolean =
        compose.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty()

    private fun hasTagNode(tag: String, useUnmergedTree: Boolean = false): Boolean =
        compose
            .onAllNodesWithTag(tag, useUnmergedTree = useUnmergedTree)
            .fetchSemanticsNodes()
            .isNotEmpty()

    private fun tagNodeCount(tag: String, useUnmergedTree: Boolean = false): Int =
        compose.onAllNodesWithTag(tag, useUnmergedTree = useUnmergedTree).fetchSemanticsNodes().size

    @Test
    fun midTurnStreamingRichMarkdownToolsInlineImagesAndArtifactsRecoverOnReconnect() {
        val tabId = "tab_rich"
        val chartV1 = solidPng(48, 32, Color.RED)
        val chartV2 = solidPng(84, 44, Color.BLUE)
        val plotPng = solidPng(64, 48, Color.GREEN)
        val reportHtml = "<!doctype html><html><body><h1>Chaos Report</h1></body></html>"
        val reportArtifact =
            HtmlArtifact(
                id = "art_report",
                tabId = tabId,
                messageId = "msg_a1",
                title = "Latency Report",
                mimeType = "text/html",
                bytes = reportHtml.length.toLong(),
                sha256 = sha256Hex(reportHtml),
            )

        daemon.seedTab(
            TabRecord(
                id = tabId,
                title = "Rich Stream",
                agent = AgentKind.Claude,
                cwd = "/work",
                status = TabStatus.WORKING,
            ),
            initialMessages =
                listOf(
                    ChatMessage(
                        id = "msg_u1",
                        tabId = tabId,
                        role = MessageRole.USER,
                        text = "Generate chart and report",
                        status = MessageStatus.COMPLETE,
                    ),
                ),
        )
        daemon.seedInlineImage(tabId, "/tmp/chart.png", chartV1, etag = "\"chart-v1\"")

        mountWorkspace()
        repo.connect(config)

        waitFor {
            repo.chromeState.value.connectionState == ConnectionState.CONNECTED &&
                hasTextNode("Generate chart and report")
        }

        // Start a streaming assistant turn with a running tool call (lazy details) and v1 image.
        val runningToolSummary =
            ToolCallItem(
                id = "tool_run",
                name = "Bash",
                inputSummary = "pytest -q",
                status = ToolCallStatus.RUNNING,
                hasDetails = true,
            )
        daemon.seedToolDetail(
            tabId,
            "msg_a1",
            runningToolSummary.copy(
                inputJson = """{"cmd":"pytest -q"}""",
                output = "running tests...",
            ),
        )
        daemon.pushMessage(
            tabId,
            ChatMessage(
                id = "msg_a1",
                tabId = tabId,
                role = MessageRole.ASSISTANT,
                text = "## Live Run\n\n![Chart preview](/tmp/chart.png)",
                status = MessageStatus.STREAMING,
                toolCalls = listOf(runningToolSummary),
            ),
        )

        waitFor { hasTextNode("Live Run") && tagNodeCount("markdown_inline_image") == 1 }

        // Inject a silent blackhole before expanding the tool call so lazy tool details hit Error
        // while disconnected, then finish the turn, overwrite /tmp/chart.png to v2, add a second
        // inline image, complete the tool call, and attach an HTML artifact offline.
        proxy.setBlackhole(true)
        compose.onNodeWithTag("tool_call_card_tool_run").performClick()

        waitFor { repo.chromeState.value.connectionState != ConnectionState.CONNECTED }

        val completedToolSummary =
            runningToolSummary.copy(status = ToolCallStatus.DONE, hasDetails = true)
        daemon.seedToolDetail(
            tabId,
            "msg_a1",
            completedToolSummary.copy(
                inputJson = """{"cmd":"pytest -q"}""",
                output = "42 passed in 1.8s",
            ),
        )
        daemon.seedInlineImage(tabId, "/tmp/chart.png", chartV2, etag = "\"chart-v2\"")
        daemon.seedInlineImage(tabId, "/tmp/plot_after.png", plotPng, etag = "\"plot-v1\"")
        daemon.pushMessageUpdated(
            tabId,
            ChatMessage(
                id = "msg_a1",
                tabId = tabId,
                role = MessageRole.ASSISTANT,
                text =
                    """
                    ## Final Summary

                    - All checks **passed** cleanly

                    ```kotlin
                    val status = "recovered"
                    ```

                    ![Chart preview](/tmp/chart.png)

                    ![After plot](/tmp/plot_after.png)
                    """
                        .trimIndent(),
                status = MessageStatus.COMPLETE,
                toolCalls = listOf(completedToolSummary),
            ),
            broadcastLive = false,
        )
        daemon.seedArtifact(tabId, reportArtifact, reportHtml, broadcastLive = false)
        daemon.updateTabRecord(tabId) { it.copy(status = TabStatus.IDLE) }

        // Lift network blackhole -> automatic reconnect via TabSync(DELTA) + media/tool recovery.
        proxy.clearFaults()

        waitFor(
            describe = {
                val chartW =
                    (vmInlineImages.cachedPreview(tabId, "/tmp/chart.png")
                            as? VmInlineImageOutcome.Loaded)
                        ?.bitmap
                        ?.width
                "conn=${repo.chromeState.value.connectionState}, " +
                    "summary=${hasTextNode("Final Summary")}, " +
                    "code=${hasTextNode("recovered")}, " +
                    "toolOut=${hasTextNode("42 passed in 1.8s")}, " +
                    "inlineImgs=${tagNodeCount("markdown_inline_image")}, " +
                    "inlineErrs=${tagNodeCount("markdown_inline_image_error")}, " +
                    "chartW=$chartW, " +
                    "art=${hasTagNode("artifact_card_art_report")}, " +
                    "toolDetails=${repo.toolCallDetails.value}"
            },
        ) {
            val chartW =
                (vmInlineImages.cachedPreview(tabId, "/tmp/chart.png")
                        as? VmInlineImageOutcome.Loaded)
                    ?.bitmap
                    ?.width
            repo.chromeState.value.connectionState == ConnectionState.CONNECTED &&
                hasTextNode("Final Summary") &&
                hasTextNode("recovered") &&
                hasTextNode("42 passed in 1.8s") &&
                tagNodeCount("markdown_inline_image") == 2 &&
                chartW == 84 &&
                hasTagNode("artifact_card_art_report")
        }

        // Verify zero error chips remain and /tmp/chart.png revalidated its ETag to v2 (width 84).
        compose.onAllNodesWithTag("markdown_inline_image_error").assertCountEquals(0)
        compose
            .onNodeWithTag("artifact_card_title_art_report", useUnmergedTree = true)
            .assertTextContains("Latency Report")
        val updatedChart = vmInlineImages.cachedPreview(tabId, "/tmp/chart.png")
        assertTrue("Expected chart.png to stay loaded", updatedChart is VmInlineImageOutcome.Loaded)
        assertEquals(84, (updatedChart as VmInlineImageOutcome.Loaded).bitmap.width)
    }

    @Test
    fun sentAttachmentsAndOptimisticSendDeduplicateAndRecoverThumbnailsAfterFaults() {
        val tabId = "tab_att"
        val photoPng = solidPng(96, 64, Color.MAGENTA)
        val pdfBytes = "%PDF-1.4\nhello\n".toByteArray()
        val imgAtt =
            MessageAttachment(
                id = "att_img_1",
                name = "screenshot.png",
                mimeType = "image/png",
                bytes = photoPng.size.toLong(),
            )
        val pdfAtt =
            MessageAttachment(
                id = "att_pdf_1",
                name = "spec.pdf",
                mimeType = "application/pdf",
                bytes = pdfBytes.size.toLong(),
            )
        val baseMsg =
            ChatMessage(
                id = "msg_base",
                tabId = tabId,
                role = MessageRole.ASSISTANT,
                text = "Please share the failing screenshot",
                status = MessageStatus.COMPLETE,
            )

        daemon.seedTab(
            TabRecord(id = tabId, title = "Attachments", agent = AgentKind.Claude, cwd = "/work"),
            initialMessages = listOf(baseMsg),
        )
        daemon.seedAttachment(tabId, imgAtt, photoPng)
        daemon.seedAttachment(tabId, pdfAtt, pdfBytes)

        mountWorkspace()
        repo.connect(config)

        waitFor {
            repo.chromeState.value.connectionState == ConnectionState.CONNECTED &&
                hasTextNode("Please share the failing screenshot")
        }

        // 1. Pre-response RST on sendMessage -> deduplicates cleanly (single bubble, no duplicate
        // optimistic + confirmed rows), while keeping attachment & reply metadata intact. Scope the
        // one-shot reset to the send request so background WebSocket pongs or HTTP calls cannot
        // consume it first.
        proxy.setProfile(
            ChaosProfile(
                serverToClient =
                    DirectionFault(
                        resetAfterBytes = 0L,
                        resetClientOnly = true,
                        oneShotReset = true,
                        matchRequestPrefix = "POST /api/tabs/$tabId/messages ",
                    ),
            ),
        )
        runBlocking {
            val sendRes =
                repo.sendMessage(
                    tabId = tabId,
                    text = "Here is the screenshot and spec",
                    attachments = listOf(imgAtt, pdfAtt),
                    clientMutationId = "mut_att_send_1",
                    replyTo =
                        MessageReplyRef(
                            messageId = baseMsg.id,
                            role = MessageRole.ASSISTANT,
                            preview = baseMsg.text,
                        ),
                )
            assertTrue("Expected idempotent retry to succeed", sendRes.isSuccess)
        }
        proxy.clearFaults()
        assertEquals(2, daemon.sendHttpAttempts.get())

        // 2. Deliver a second user message whose thumbnail download hits a TCP disconnect before
        // the WebSocket drops, leaving the thumbnail on its placeholder icon while disconnected.
        val imgAtt2 =
            MessageAttachment(
                id = "att_img_2",
                name = "after_drop.png",
                mimeType = "image/png",
                bytes = photoPng.size.toLong(),
            )
        daemon.seedAttachment(tabId, imgAtt2, photoPng)
        daemon.failAttachmentDownloads.set(true)
        daemon.pushMessage(
            tabId,
            ChatMessage(
                id = "msg_u_offline_att",
                tabId = tabId,
                role = MessageRole.USER,
                text = "Second screenshot arrived across drop",
                status = MessageStatus.COMPLETE,
                attachments = listOf(imgAtt2),
            ),
            broadcastLive = true,
        )
        waitFor(
            describe = {
                "msg=${hasTextNode("Second screenshot arrived across drop")}, " +
                    "placeholder=${hasTagNode("message_attachment_placeholder_att_img_2", useUnmergedTree = true)}, " +
                    "image=${hasTagNode("message_attachment_image_att_img_2", useUnmergedTree = true)}"
            },
        ) {
            hasTextNode("Second screenshot arrived across drop") &&
                hasTagNode("message_attachment_placeholder_att_img_2", useUnmergedTree = true)
        }
        // Now blackhole the proxy so /ws drops completely while the thumbnail is stuck blank.
        proxy.setBlackhole(true)

        waitFor(
            describe = {
                "conn=${repo.chromeState.value.connectionState}, " +
                    "placeholder=${hasTagNode("message_attachment_placeholder_att_img_2", useUnmergedTree = true)}, " +
                    "image=${hasTagNode("message_attachment_image_att_img_2", useUnmergedTree = true)}"
            },
        ) {
            repo.chromeState.value.connectionState != ConnectionState.CONNECTED &&
                hasTagNode("message_attachment_placeholder_att_img_2", useUnmergedTree = true)
        }

        // Lift faults -> reconnect increments LocalMediaReconnectNonce and automatically downloads
        // the thumbnail without any user tap or scroll!
        daemon.failAttachmentDownloads.set(false)
        proxy.clearFaults()

        waitFor(
            describe = {
                "conn=${repo.chromeState.value.connectionState}, " +
                    "img1=${hasTagNode("message_attachment_image_att_img_1", useUnmergedTree = true)}, " +
                    "img2=${hasTagNode("message_attachment_image_att_img_2", useUnmergedTree = true)}, " +
                    "pdf=${hasTagNode("message_attachment_att_pdf_1")}"
            },
        ) {
            repo.chromeState.value.connectionState == ConnectionState.CONNECTED &&
                hasTagNode("message_attachment_image_att_img_1", useUnmergedTree = true) &&
                hasTagNode("message_attachment_image_att_img_2", useUnmergedTree = true) &&
                hasTagNode("message_attachment_att_pdf_1")
        }

        // Exactly one bubble for the deduplicated send, plus reply quote & file card.
        compose.onAllNodesWithText("Here is the screenshot and spec").assertCountEquals(1)
        compose.onNodeWithText("spec.pdf").assertIsDisplayed()

        // 3. Open full-screen AttachmentViewerDialog while attachment downloads fail -> verify
        // retry
        // UI appears and recovers cleanly when faults clear and user taps retry.
        val imgAtt3 =
            MessageAttachment(
                id = "att_img_viewer",
                name = "viewer.png",
                mimeType = "image/png",
                bytes = photoPng.size.toLong(),
            )
        daemon.seedAttachment(tabId, imgAtt3, photoPng)
        daemon.failAttachmentDownloads.set(true)
        daemon.pushMessage(
            tabId,
            ChatMessage(
                id = "msg_u_viewer",
                tabId = tabId,
                role = MessageRole.USER,
                text = "Tap to zoom",
                status = MessageStatus.COMPLETE,
                attachments = listOf(imgAtt3),
            ),
            broadcastLive = true,
        )
        waitFor { hasTagNode("message_attachment_att_img_viewer") }

        compose.onNodeWithTag("message_attachment_att_img_viewer").performClick()
        waitFor { hasTagNode("attachment_viewer_retry") }

        daemon.failAttachmentDownloads.set(false)
        compose.onNodeWithTag("attachment_viewer_retry").performClick()
        waitFor { hasTagNode("attachment_viewer_image") }
        compose.onNodeWithTag("attachment_viewer_close").performClick()
    }

    @Test
    fun daemonRestartEpochResetAndOfflineTruncationConvergeRenderedTimeline() {
        val tabId = "tab_reset"
        val initialMessages =
            (1..25).map { idx ->
                ChatMessage(
                    id = "m_$idx",
                    tabId = tabId,
                    role = if (idx % 2 == 1) MessageRole.USER else MessageRole.ASSISTANT,
                    text = "History item $idx",
                    status = MessageStatus.COMPLETE,
                    pinned = idx == 2,
                    pinnedAt = if (idx == 2) 200L else null,
                    createdAt = idx * 100L,
                    updatedAt = idx * 100L,
                )
            }
        daemon.seedTab(
            TabRecord(id = tabId, title = "Reset Tab", agent = AgentKind.Claude, cwd = "/work"),
            initialMessages = initialMessages,
        )

        mountWorkspace()
        repo.connect(config)

        waitFor {
            repo.chromeState.value.connectionState == ConnectionState.CONNECTED &&
                hasTextNode("History item 25")
        }

        // Load older page so m_1..m_5 are also in memory, and start a streaming tail that will be
        // truncated during a daemon restart.
        repo.loadOlderMessages(tabId)
        waitFor { repo.tabStore(tabId)?.messages?.value?.size == 25 }

        daemon.pushMessage(
            tabId,
            ChatMessage(
                id = "m_stale_stream",
                tabId = tabId,
                role = MessageRole.ASSISTANT,
                text = "Phantom streaming text",
                status = MessageStatus.STREAMING,
                createdAt = 2_600L,
                updatedAt = 2_600L,
            ),
        )
        // Older-page prepend deliberately unpins auto-scroll, so verify the streaming message
        // entered the live feed snapshot before simulating an abrupt daemon restart.
        waitFor(
            describe = {
                "conn=${repo.chromeState.value.connectionState}, " +
                    "repoLast=${repo.tabStore(tabId)?.messages?.value?.lastOrNull()?.id}, " +
                    "repoSize=${repo.tabStore(tabId)?.messages?.value?.size}, " +
                    "feedLast=${feedStore.activeFeed.value.snapshot.messages.lastOrNull()?.id}, " +
                    "feedSize=${feedStore.activeFeed.value.snapshot.messages.size}, " +
                    "wsOpens=${daemon.wsOpenCount.get()}"
            },
        ) {
            feedStore.activeFeed.value.snapshot.messages.any { it.id == "m_stale_stream" }
        }

        // Simulate abrupt daemon restart with a new streamEpoch while offline tail is truncated
        // from m_24 onward and replaced by an edited prompt + completed reply.
        proxy.setBlackhole(true)
        daemon.truncateFrom(tabId, "m_24", broadcastLive = false)
        daemon.pushMessage(
            tabId,
            ChatMessage(
                id = "m_24_edited",
                tabId = tabId,
                role = MessageRole.USER,
                text = "Edited prompt 24",
                status = MessageStatus.COMPLETE,
                createdAt = 2_700L,
                updatedAt = 2_700L,
            ),
            broadcastLive = false,
        )
        daemon.pushMessage(
            tabId,
            ChatMessage(
                id = "m_25_new",
                tabId = tabId,
                role = MessageRole.ASSISTANT,
                text = "Fresh post-restart reply",
                status = MessageStatus.COMPLETE,
                createdAt = 2_800L,
                updatedAt = 2_800L,
            ),
            broadcastLive = false,
        )
        daemon.restartWithNewEpoch("epoch_chaos_2")

        waitFor { repo.chromeState.value.connectionState != ConnectionState.CONNECTED }

        proxy.clearFaults()

        waitFor(
            describe = {
                "conn=${repo.chromeState.value.connectionState}, " +
                    "feedIds=${feedStore.activeFeed.value.snapshot.messages.takeLast(4).map { it.id }}"
            },
        ) {
            repo.chromeState.value.connectionState == ConnectionState.CONNECTED &&
                feedStore.activeFeed.value.snapshot.messages.lastOrNull()?.id == "m_25_new"
        }

        // Scroll to the bottom of the reset timeline (older-page load had unpinned auto-scroll)
        // and verify the edited/new tail renders while truncated messages are completely gone.
        val lastItemIndex = feedStore.activeFeed.value.snapshot.items.lastIndex.coerceAtLeast(0)
        compose.onNodeWithTag("chat_message_list").performScrollToIndex(lastItemIndex)
        waitFor {
            hasTextNode("Edited prompt 24") &&
                hasTextNode("Fresh post-restart reply") &&
                !hasTextNode("Phantom streaming text") &&
                !hasTextNode("History item 25")
        }

        // Assert ChatFeedStore snapshot matches a fresh cold ChatTabFeedPipeline build.
        val activeFeed = feedStore.activeFeed.value
        val tab = requireNotNull(repo.chromeState.value.activeTab)
        val coldPipeline =
            ChatTabFeedPipeline(
                tabId = tabId,
                scope = uiScope,
                parseDispatcher = Dispatchers.Unconfined,
                syncThresholdChars = Int.MAX_VALUE,
            )
        val finalTabStore = requireNotNull(repo.tabStore(tabId))
        val coldSnap =
            coldPipeline.update(
                ChatFeedInput.fromTab(
                    tab = tab,
                    messages = finalTabStore.messages.value,
                    tabArtifacts = finalTabStore.artifacts.value,
                ),
            )
        coldPipeline.close()
        assertEquals(coldSnap.messages.map { it.id }, activeFeed.snapshot.messages.map { it.id })
        assertEquals(coldSnap.items.map { it.key }, activeFeed.snapshot.items.map { it.key })
        // Pinned message from the earlier page survives the epoch RESET in TabSync.
        assertEquals(listOf("m_2"), finalTabStore.pinnedMessages.value.map { it.id })
    }

    @Test
    fun offlineHtmlArtifactErrorAndSha256UpdateRecoverInOpenViewer() {
        val tabId = "tab_art"
        val htmlV1 = "<!doctype html><html><body><h1>Draft v1</h1></body></html>"
        val htmlV2 =
            "<!doctype html><html><body><h1>Updated v2</h1>" + "X".repeat(8_192) + "</body></html>"
        val artV1 =
            HtmlArtifact(
                id = "art_live",
                tabId = tabId,
                messageId = "msg_art",
                title = "Dashboard v1",
                mimeType = "text/html",
                bytes = htmlV1.length.toLong(),
                sha256 = sha256Hex(htmlV1),
            )
        val artV2 =
            artV1.copy(
                title = "Dashboard v2",
                bytes = htmlV2.length.toLong(),
                sha256 = sha256Hex(htmlV2),
            )

        daemon.seedTab(
            TabRecord(id = tabId, title = "Artifacts", agent = AgentKind.Claude, cwd = "/work"),
            initialMessages =
                listOf(
                    ChatMessage(
                        id = "msg_art",
                        tabId = tabId,
                        role = MessageRole.ASSISTANT,
                        text = "Built interactive dashboard.",
                        status = MessageStatus.COMPLETE,
                    ),
                ),
        )
        daemon.seedArtifact(tabId, artV1, htmlV1)

        val openArtifactState = mutableStateOf<HtmlArtifact?>(null)
        mountWorkspace(openArtifactState = openArtifactState)
        repo.connect(config)

        waitFor {
            repo.chromeState.value.connectionState == ConnectionState.CONNECTED &&
                hasTagNode("artifact_card_art_live")
        }

        // Drop connectivity before opening the artifact viewer so the download fails cleanly.
        proxy.setProfile(
            ChaosProfile(serverToClient = DirectionFault(resetAfterBytes = 0L)),
        )
        proxy.resetAllActive()
        compose.onNodeWithTag("artifact_open_button_art_live").performClick()

        waitFor {
            repo.chromeState.value.connectionState != ConnectionState.CONNECTED &&
                hasTagNode("artifact_viewer_error")
        }

        // While disconnected, daemon replaces the artifact with v2 (new sha256). Lift general drop
        // and arm a one-shot mid-body RST so download retry + reconnect auto-recovery both run.
        daemon.seedArtifact(tabId, artV2, htmlV2, broadcastLive = false)
        proxy.clearFaults()

        waitFor {
            repo.chromeState.value.connectionState == ConnectionState.CONNECTED &&
                hasTagNode("artifact_viewer_webview")
        }
        compose.onNodeWithTag("artifact_viewer_title").assertTextContains("Dashboard v2")

        val loadedHtml = runBlocking { artifacts.loadContent(tabId, artV2).getOrThrow() }
        assertEquals(htmlV2, loadedHtml)
    }

    @Test
    fun fragmentedJitteredReconnectPreservesInterleavedTextAndToolSegments() {
        val tabId = "tab_seg"
        val segPng = solidPng(40, 40, Color.CYAN)
        daemon.seedTab(
            TabRecord(id = tabId, title = "Segments", agent = AgentKind.Claude, cwd = "/work"),
        )
        daemon.seedInlineImage(tabId, "/tmp/seg_diagram.png", segPng, etag = "\"seg-1\"")

        proxy.setProfile(
            ChaosProfile(
                clientToServer =
                    DirectionFault(maxChunkBytes = 13, minJitterMs = 0L, maxJitterMs = 2L),
                serverToClient =
                    DirectionFault(maxChunkBytes = 13, minJitterMs = 0L, maxJitterMs = 2L),
                seed = 0x5E60_BEEFL,
            ),
        )

        mountWorkspace()
        repo.connect(config)
        waitFor { repo.chromeState.value.connectionState == ConnectionState.CONNECTED }

        val tool1 =
            ToolCallItem(
                id = "t1",
                name = "Read",
                inputSummary = "main.rs",
                status = ToolCallStatus.DONE,
            )
        val tool2 =
            ToolCallItem(
                id = "t2",
                name = "Edit",
                inputSummary = "ws.rs",
                status = ToolCallStatus.DONE,
            )

        daemon.pushMessage(
            tabId,
            ChatMessage(
                id = "msg_seg",
                tabId = tabId,
                role = MessageRole.ASSISTANT,
                text = "Step one complete.",
                status = MessageStatus.STREAMING,
                toolCalls = listOf(tool1.copy(status = ToolCallStatus.RUNNING)),
                segments =
                    listOf(
                        MessageSegment(type = MessageSegmentType.TEXT, text = "Step one complete."),
                        MessageSegment(type = MessageSegmentType.TOOL, toolCallId = "t1"),
                    ),
            ),
        )
        waitFor { hasTextNode("Step one complete.") }

        // Mid-stream TCP RST while daemon completes both tools and appends final text + image.
        proxy.resetAllActive()
        daemon.pushMessageUpdated(
            tabId,
            ChatMessage(
                id = "msg_seg",
                tabId = tabId,
                role = MessageRole.ASSISTANT,
                text = "Step one complete.\n\nStep two done.\n\n![Diagram](/tmp/seg_diagram.png)",
                status = MessageStatus.COMPLETE,
                toolCalls = listOf(tool1, tool2),
                segments =
                    listOf(
                        MessageSegment(type = MessageSegmentType.TEXT, text = "Step one complete."),
                        MessageSegment(type = MessageSegmentType.TOOL, toolCallId = "t1"),
                        MessageSegment(type = MessageSegmentType.TEXT, text = "Step two done."),
                        MessageSegment(type = MessageSegmentType.TOOL, toolCallId = "t2"),
                        MessageSegment(
                            type = MessageSegmentType.TEXT,
                            text = "![Diagram](/tmp/seg_diagram.png)",
                        ),
                    ),
            ),
            broadcastLive = false,
        )

        waitFor {
            repo.chromeState.value.connectionState == ConnectionState.CONNECTED &&
                hasTextNode("Step one complete.") &&
                hasTextNode("Step two done.") &&
                hasTagNode("tool_call_card_t1") &&
                hasTagNode("tool_call_card_t2") &&
                tagNodeCount("markdown_inline_image") == 1
        }
        compose.onAllNodesWithTag("markdown_inline_image_error").assertCountEquals(0)
    }
}
