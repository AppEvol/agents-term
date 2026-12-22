package com.appevol.agentsterm.ui.chat

import android.app.Activity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.appevol.agentsterm.artifacts.ArtifactPreviewCapture
import com.appevol.agentsterm.artifacts.ArtifactPreviewImage
import com.appevol.agentsterm.artifacts.ArtifactPreviewRenderer
import com.appevol.agentsterm.artifacts.HtmlArtifactController
import com.appevol.agentsterm.attachments.AttachmentController
import com.appevol.agentsterm.attachments.AttachmentImageStore
import com.appevol.agentsterm.connect.SshBootstrapClient
import com.appevol.agentsterm.connect.SshProfile
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.DebugDumpUploadRequest
import com.appevol.agentsterm.data.DebugDumpUploadResponse
import com.appevol.agentsterm.data.DesktopState
import com.appevol.agentsterm.data.DesktopStatus
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.TabSyncMode
import com.appevol.agentsterm.data.WsClientMessage
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.debug.DebugRecorder
import com.appevol.agentsterm.data.decodeAgentsTermJson
import com.appevol.agentsterm.debug.AppUiDriver
import com.appevol.agentsterm.debug.BackOutcome
import com.appevol.agentsterm.debug.CrashLogPlatform
import com.appevol.agentsterm.debug.DebugDumpUploadState
import com.appevol.agentsterm.debug.DebugPlatform
import com.appevol.agentsterm.debug.DebugSharingSettings
import com.appevol.agentsterm.debug.JankStatsTracker
import com.appevol.agentsterm.debug.ScreenRecorder
import com.appevol.agentsterm.debug.ScreenRecording
import com.appevol.agentsterm.debug.ScreenRecordingPlatform
import com.appevol.agentsterm.debug.UiSnapshot
import com.appevol.agentsterm.debug.UiWindow
import com.appevol.agentsterm.desktop.DesktopController
import com.appevol.agentsterm.desktop.DesktopStreamSession
import com.appevol.agentsterm.di.AppContainer
import com.appevol.agentsterm.storage.AppSettings
import com.appevol.agentsterm.storage.CachedAppUpdateState
import com.appevol.agentsterm.sync.AgentsTermApiClient
import com.appevol.agentsterm.sync.AgentsTermRepository
import com.appevol.agentsterm.terminal.PtyConnectRequest
import com.appevol.agentsterm.terminal.PtySessionManager
import com.appevol.agentsterm.terminal.PtySocketClient
import com.appevol.agentsterm.testing.TestIo
import com.appevol.agentsterm.ui.AgentsTermApp
import com.appevol.agentsterm.ui.AppRoute
import com.appevol.agentsterm.ui.MainViewModel
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import com.appevol.agentsterm.ui.theme.AppThemeId
import com.appevol.agentsterm.ui.theme.PtyTheme
import com.appevol.agentsterm.updates.AppReleaseFetcher
import com.appevol.agentsterm.updates.AppReleaseInfo
import java.io.File
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Verifies ViewModel-scoped [ChatFeedStore] survives full [AgentsTermApp] route transitions
 * (Workspace -> Settings -> Workspace, Workspace -> Connect -> Workspace) and tab switches without
 * rebuilding Markdown parses, feed items, inline spans, code chips, table column widths, or losing
 * horizontal scroll offsets, and releases everything on `ViewModel.onCleared()`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h915dp-420dpi")
class ChatRouteCacheSurvivalUiTest {

    @get:Rule val composeRule = createComposeRule()
    @get:Rule val tempFolder = TemporaryFolder()

    private val viewModelStore = ViewModelStore()

    @After
    fun tearDown() {
        viewModelStore.clear()
    }

    @Test
    fun settingsConnectAndTabSwitchesPreserveAllCachesAndHorizontalScrollThroughMainViewModel() {
        val validConfig = ConnectionConfig(host = "dev-vm.ts.net", port = 7501, token = "tok-1")
        val container =
            RouteSurvivalAppContainer(
                initialConfig = validConfig,
                artifactCacheDir = tempFolder.root,
            )
        val viewModel =
            ViewModelProvider(viewModelStore, MainViewModel.Factory(container))[
                MainViewModel::class.java,
            ]

        val tabA =
            TabRecord(
                id = "tab_route_a",
                title = "Route Tab A",
                agent = AgentKind.Claude,
                cwd = "/workspace/app",
                status = TabStatus.IDLE,
            )
        val tabB =
            TabRecord(
                id = "tab_route_b",
                title = "Route Tab B",
                agent = AgentKind.Codex,
                cwd = "/workspace/daemon",
                status = TabStatus.IDLE,
            )
        val markdownA =
            """
            Verify `ChatFeedStore` preserves [docs](https://example.com/feed-store) and `CodeChip` across Settings and Connect routes.

            | Device | Width | Height | Density | Scale | Released | Chipset | Battery |
            | :--- | ---: | ---: | ---: | ---: | ---: | :--- | ---: |
            | Pixel 9a | 412dp | 923dp | 420dpi | 2.625 | 2025 | Tensor G4 | 5100mAh |
            | Galaxy S25 | 360dp | 780dp | 480dpi | 3.0 | 2025 | Snapdragon 8 Elite | 4000mAh |
            """
                .trimIndent()

        val msgA =
            ChatMessage(
                id = "m_route_a1",
                tabId = tabA.id,
                role = MessageRole.ASSISTANT,
                text = markdownA,
                status = MessageStatus.COMPLETE,
            )
        val msgB =
            ChatMessage(
                id = "m_route_b1",
                tabId = tabB.id,
                role = MessageRole.ASSISTANT,
                text = "Secondary Tab B message.",
                status = MessageStatus.COMPLETE,
            )

        val socket = container.fakeApi.latestSocket
        assertNotNull(socket)
        socket!!.registerTabMessages(tabA, listOf(msgA))
        socket.registerTabMessages(tabB, listOf(msgB))
        socket.emitOpen()
        socket.emitEvent(
            WsServerEvent.Snapshot(
                tabs = listOf(tabA, tabB),
                activeTabId = tabA.id,
            ),
        )
        composeRule.runOnUiThread { viewModel.chatFeedStore.syncNow() }

        val openedInitial = mutableListOf<String>()
        val openedAfterSettings = mutableListOf<String>()
        val firstUriHandler =
            object : UriHandler {
                override fun openUri(uri: String) {
                    openedInitial += uri
                }
            }
        val secondUriHandler =
            object : UriHandler {
                override fun openUri(uri: String) {
                    openedAfterSettings += uri
                }
            }
        var activeUriHandler by mutableStateOf<UriHandler>(firstUriHandler)

        composeRule.setContent {
            AgentsTermTheme {
                CompositionLocalProvider(LocalUriHandler provides activeUriHandler) {
                    AgentsTermApp(viewModel = viewModel)
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("ChatFeedStore", substring = true).assertIsDisplayed()
        val entryA = requireNotNull(viewModel.chatFeedStore.existingEntryOrNull(tabA.id))
        val renderCacheA = entryA.renderCache

        // Scroll the wide table horizontally and verify initial link dispatch.
        val initialTableLeft =
            composeRule.onNodeWithText("Pixel 9a").fetchSemanticsNode().boundsInRoot.left
        composeRule.onNodeWithText("Pixel 9a").performTouchInput { swipeLeft() }
        composeRule.waitForIdle()
        val scrolledTableLeft =
            composeRule.onNodeWithText("Pixel 9a").fetchSemanticsNode().boundsInRoot.left
        assertTrue(
            "Expected wide table to scroll left before route switch",
            initialTableLeft - scrolledTableLeft > 20f,
        )

        composeRule.onNodeWithText("docs", substring = true).performFirstLinkClick()
        assertEquals(listOf("https://example.com/feed-store"), openedInitial)

        val baselineFeedBuilds = entryA.pipeline.feedBuildCount
        val baselineInlineBuilds = renderCacheA.inlineTextCache.buildCount
        val baselineChipBuilds = renderCacheA.inlineTextCache.chipBuildCount
        val baselineTableMisses = renderCacheA.tableColumnWidthCache.missCount
        assertTrue(baselineFeedBuilds >= 1)
        assertTrue(baselineInlineBuilds >= 1)
        assertTrue(baselineChipBuilds >= 1)
        assertEquals(1, baselineTableMisses)
        assertTrue(renderCacheA.linkRouter.isAttached)

        // 1. Open Settings (unmounts WorkspaceScreen completely) -> linkRouter detaches, caches
        // stay intact inside MainViewModel.chatFeedStore.
        composeRule.runOnUiThread { viewModel.openAppSettings() }
        composeRule.waitForIdle()
        assertTrue(viewModel.route.value is AppRoute.Settings)
        assertFalse(
            "Opening Settings must detach MarkdownLinkRouter",
            renderCacheA.linkRouter.isAttached,
        )

        // Return to Workspace with a fresh UriHandler.
        activeUriHandler = secondUriHandler
        composeRule.runOnUiThread { viewModel.closeAppSettings() }
        composeRule.waitForIdle()
        assertEquals(AppRoute.Workspace, viewModel.route.value)
        composeRule.onNodeWithText("ChatFeedStore", substring = true).assertIsDisplayed()

        assertSame(entryA, viewModel.chatFeedStore.existingEntryOrNull(tabA.id))
        assertEquals(baselineFeedBuilds, entryA.pipeline.feedBuildCount)
        assertEquals(baselineInlineBuilds, renderCacheA.inlineTextCache.buildCount)
        assertEquals(baselineChipBuilds, renderCacheA.inlineTextCache.chipBuildCount)
        assertEquals(baselineTableMisses, renderCacheA.tableColumnWidthCache.missCount)
        assertEquals(
            "Horizontal table scroll offset must survive Settings round-trip",
            scrolledTableLeft,
            composeRule.onNodeWithText("Pixel 9a").fetchSemanticsNode().boundsInRoot.left,
            2f,
        )
        assertTrue(renderCacheA.linkRouter.isAttached)
        composeRule.onNodeWithText("docs", substring = true).performFirstLinkClick()
        assertEquals(listOf("https://example.com/feed-store"), openedInitial)
        assertEquals(listOf("https://example.com/feed-store"), openedAfterSettings)

        // 2. Open Connect (unmounts WorkspaceScreen again) and return to Workspace.
        composeRule.runOnUiThread { viewModel.openConnectionSettings() }
        composeRule.waitForIdle()
        assertTrue(viewModel.route.value is AppRoute.Connect)
        assertFalse(renderCacheA.linkRouter.isAttached)

        composeRule.runOnUiThread { viewModel.closeConnectionSettingsIfConfigured() }
        composeRule.waitForIdle()
        assertEquals(AppRoute.Workspace, viewModel.route.value)
        assertEquals(baselineFeedBuilds, entryA.pipeline.feedBuildCount)
        assertEquals(baselineInlineBuilds, renderCacheA.inlineTextCache.buildCount)
        assertEquals(baselineChipBuilds, renderCacheA.inlineTextCache.chipBuildCount)
        assertEquals(baselineTableMisses, renderCacheA.tableColumnWidthCache.missCount)
        assertEquals(
            "Horizontal table scroll offset must survive Connect round-trip",
            scrolledTableLeft,
            composeRule.onNodeWithText("Pixel 9a").fetchSemanticsNode().boundsInRoot.left,
            2f,
        )

        // 3. Switch Tab A -> Tab B -> Tab A via MainViewModel.selectTab.
        composeRule.runOnUiThread { viewModel.selectTab(tabB.id) }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Secondary Tab B message.").assertIsDisplayed()

        composeRule.runOnUiThread { viewModel.selectTab(tabA.id) }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("ChatFeedStore", substring = true).assertIsDisplayed()
        assertEquals(baselineFeedBuilds, entryA.pipeline.feedBuildCount)
        assertEquals(baselineInlineBuilds, renderCacheA.inlineTextCache.buildCount)
        assertEquals(baselineChipBuilds, renderCacheA.inlineTextCache.chipBuildCount)
        assertEquals(baselineTableMisses, renderCacheA.tableColumnWidthCache.missCount)
        assertEquals(
            "Horizontal table scroll offset must survive tab switches",
            scrolledTableLeft,
            composeRule.onNodeWithText("Pixel 9a").fetchSemanticsNode().boundsInRoot.left,
            2f,
        )

        // 4. Clearing ViewModel releases all cached pipelines and render caches.
        composeRule.runOnUiThread { viewModelStore.clear() }
        assertEquals(0, viewModel.chatFeedStore.cachedTabCount)
        assertEquals(0, renderCacheA.tableColumnWidthCache.size)
        assertEquals(0, renderCacheA.horizontalScrollStore.entryCount)
        assertFalse(renderCacheA.linkRouter.isAttached)
    }

    /**
     * The desktop through the whole app: the daemon's status alone brings up the pane above the
     * chat, and both ways into the full-screen view work.
     */
    @Test
    fun desktopPaneAndViewerFollowTheDaemonsDesktopThroughMainViewModel() {
        val container =
            RouteSurvivalAppContainer(
                initialConfig = ConnectionConfig(host = "dev-vm.ts.net", port = 7501, token = "t"),
                artifactCacheDir = tempFolder.root,
            )
        val viewModel =
            ViewModelProvider(viewModelStore, MainViewModel.Factory(container))[
                MainViewModel::class.java,
            ]
        val tab =
            TabRecord(
                id = "tab_desktop",
                title = "Desktop Tab",
                agent = AgentKind.Claude,
                cwd = "/workspace/app",
                status = TabStatus.IDLE,
            )
        val running = DesktopStatus(state = DesktopState.RUNNING, width = 1280, height = 720)
        val socket = requireNotNull(container.fakeApi.latestSocket)
        socket.registerTabMessages(tab, emptyList())
        socket.emitOpen()
        socket.emitEvent(WsServerEvent.Snapshot(tabs = listOf(tab), activeTabId = tab.id))
        composeRule.setContent { AgentsTermTheme { AgentsTermApp(viewModel = viewModel) } }
        composeRule.onNodeWithTag("desktop_pane").assertDoesNotExist()
        assertEquals(0, container.desktopStreamsOpened.get())

        // An agent starts the desktop on the VM. The pane appears and the stream opens.
        container.fakeApi.desktop = running
        socket.emitEvent(WsServerEvent.DesktopStatus(desktop = running))
        composeRule.onNodeWithTag("desktop_pane_picture").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_message_list").assertIsDisplayed()
        composeRule.runOnIdle { assertEquals(1, container.desktopStreamsOpened.get()) }

        composeRule.onNodeWithTag("desktop_fullscreen_button").performClick()
        composeRule.onNodeWithTag("desktop_viewer_picture").assertIsDisplayed()
        composeRule.onNodeWithTag("desktop_viewer_close").performClick()
        composeRule.onNodeWithTag("desktop_viewer_dialog").assertDoesNotExist()

        // Once it stops, the menu still leads to the view, which offers to start it again.
        container.fakeApi.desktop = DesktopStatus(state = DesktopState.STOPPED)
        socket.emitEvent(WsServerEvent.DesktopStatus(desktop = container.fakeApi.desktop))
        composeRule.onNodeWithTag("desktop_pane").assertDoesNotExist()
        composeRule.onNodeWithTag("overflow_menu_button").performClick()
        composeRule.onNodeWithTag("menu_desktop").performClick()
        composeRule.onNodeWithTag("desktop_start_button").performClick()
        composeRule.runOnIdle {
            socket.emitEvent(WsServerEvent.DesktopStatus(desktop = container.fakeApi.desktop))
        }
        composeRule.onNodeWithTag("desktop_viewer_picture").assertIsDisplayed()
        composeRule.runOnIdle {
            // Each time the view opens it asks the daemon for the current state.
            assertEquals(listOf("status", "status", "start"), container.fakeApi.desktopCalls)
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private class RouteSurvivalAppContainer(
    initialConfig: ConnectionConfig,
    private val artifactCacheDir: File,
) : AppContainer {
    private val unconfined = UnconfinedTestDispatcher()

    override val settings: AppSettings = RouteSurvivalSettings(initialConfig)
    override val debugRecorder: DebugRecorder = DebugRecorder()
    override val jankStatsTracker: JankStatsTracker =
        JankStatsTracker(debugRecorder = debugRecorder)
    val fakeApi = RouteSurvivalApiClient(debugRecorder)
    override val api: AgentsTermApiClient = fakeApi
    override val sshClient: SshBootstrapClient = SshBootstrapClient(settings, debugRecorder)
    override val ptySocketClient: PtySocketClient =
        object : PtySocketClient {
            override fun openPtySocket(
                request: PtyConnectRequest,
                listener: WebSocketListener,
            ): WebSocket = RouteSurvivalNoOpWebSocket()
        }
    override val appReleaseFetcher: AppReleaseFetcher =
        object : AppReleaseFetcher {
            override suspend fun fetchLatestRelease(): Result<AppReleaseInfo> =
                Result.failure(UnsupportedOperationException("Not used"))
        }
    override val debugPlatform: DebugPlatform = RouteSurvivalDebugPlatform()
    override val ioDispatcher: CoroutineDispatcher = unconfined
    override val defaultDispatcher: CoroutineDispatcher = unconfined
    override val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate
    override val clockMs: () -> Long = { 10_000L }
    override val autoStartSideEffects: Boolean = false
    override val appVersionLabel: String = "test-route-survival"

    override fun createRepository(onOperationalError: (String) -> Unit): AgentsTermRepository =
        AgentsTermRepository(
            api = api,
            settings = settings,
            debugRecorder = debugRecorder,
            onOperationalError = onOperationalError,
            clockMs = clockMs,
            ioDispatcher = ioDispatcher,
        )

    /** Counts the desktop streams the app opens. They go nowhere, as no daemon is listening. */
    val desktopStreamsOpened = AtomicInteger()

    override fun createDesktopController(
        repo: AgentsTermRepository,
        scope: CoroutineScope,
    ): DesktopController =
        DesktopController(
            repo = repo,
            api = api,
            stream =
                DesktopStreamSession(
                    socketClient = { _, _ ->
                        desktopStreamsOpened.incrementAndGet()
                        RouteSurvivalNoOpWebSocket()
                    },
                    ioDispatcher = unconfined,
                    presentDispatcher = unconfined,
                ),
            scope = scope,
        )

    override fun createPtySessionManager(): PtySessionManager =
        PtySessionManager(socketClient = ptySocketClient, debugRecorder = debugRecorder)

    override fun createChatFeedStore(scope: CoroutineScope): ChatFeedStore =
        ChatFeedStore(
            scope = scope,
            ownerDispatcher = Dispatchers.Main,
            parseDispatcher = defaultDispatcher,
            clockMs = clockMs,
        )

    override fun createAttachmentImageStore(
        readConfig: () -> ConnectionConfig,
    ): AttachmentImageStore =
        AttachmentImageStore(
            cacheDir = null,
            ioDispatcher = ioDispatcher,
            clockMs = clockMs,
        ) { _, _ ->
            Result.failure(UnsupportedOperationException("Not used"))
        }

    override fun createAttachmentController(
        scope: CoroutineScope,
        images: AttachmentImageStore,
        showBanner: (String) -> Unit,
        readConfig: () -> ConnectionConfig,
    ): AttachmentController =
        AttachmentController(
            scope = scope,
            open = { _, _ -> { error("Not used") } },
            upload = { _, _, _, _ -> Result.failure(UnsupportedOperationException("Not used")) },
            onError = showBanner,
            workDispatcher = ioDispatcher,
        )

    override fun createArtifactController(
        readConfig: () -> ConnectionConfig,
        onArtifactUpdated: (String, HtmlArtifact) -> Unit,
    ): HtmlArtifactController =
        HtmlArtifactController(
            cacheDir = artifactCacheDir,
            api = api,
            readConfig = readConfig,
            onArtifactUpdated = onArtifactUpdated,
            debugRecorder = debugRecorder,
        )
}

private class RouteSurvivalSocket(
    private val onOpenCb: () -> Unit,
    private val onEventCb: (WsServerEvent) -> Unit,
) : WebSocket {
    private val tabSyncPayloads = HashMap<String, Pair<TabRecord, List<ChatMessage>>>()

    fun registerTabMessages(tab: TabRecord, messages: List<ChatMessage>) {
        tabSyncPayloads[tab.id] = tab to messages
    }

    fun emitOpen() = onOpenCb()

    fun emitEvent(event: WsServerEvent) = onEventCb(event)

    override fun request(): Request = Request.Builder().url("http://127.0.0.1:7501/ws").build()

    override fun queueSize(): Long = 0L

    override fun send(text: String): Boolean {
        val parsed = runCatching { decodeAgentsTermJson<WsClientMessage>(text) }.getOrNull()
        if (parsed is WsClientMessage.TabSubscribe) {
            val payload = tabSyncPayloads[parsed.tabId]
            if (payload != null) {
                onEventCb(
                    WsServerEvent.TabSync(
                        tabId = parsed.tabId,
                        mode = TabSyncMode.RESET,
                        syncId = parsed.syncId,
                        tab = payload.first,
                        messages = payload.second,
                        seq = payload.second.size.toLong(),
                    ),
                )
            }
        }
        return true
    }

    override fun send(bytes: ByteString): Boolean = true

    override fun close(code: Int, reason: String?): Boolean = true

    override fun cancel() = Unit
}

private class RouteSurvivalApiClient(
    debugRecorder: DebugRecorder,
) : AgentsTermApiClient(debugRecorder) {
    var latestSocket: RouteSurvivalSocket? = null
    val desktopCalls = CopyOnWriteArrayList<String>()

    /** The desktop as the daemon would report it. */
    var desktop = DesktopStatus(state = DesktopState.STOPPED)

    override suspend fun markRead(config: ConnectionConfig, tabId: String) = Unit

    override suspend fun getDesktopStatus(config: ConnectionConfig): DesktopStatus {
        desktopCalls += "status"
        return desktop
    }

    override suspend fun startDesktop(config: ConnectionConfig): DesktopStatus {
        desktopCalls += "start"
        desktop = desktop.copy(state = DesktopState.RUNNING, width = 1280, height = 720)
        return desktop
    }

    override fun openWebSocket(
        config: ConnectionConfig,
        onOpen: () -> Unit,
        onEvent: (WsServerEvent) -> Unit,
        onClosed: (reason: String?, httpStatusCode: Int?) -> Unit,
    ): WebSocket = RouteSurvivalSocket(onOpen, onEvent).also { latestSocket = it }
}

private class RouteSurvivalNoOpWebSocket : WebSocket {
    override fun request(): Request = Request.Builder().url("http://127.0.0.1/pty").build()

    override fun queueSize(): Long = 0L

    override fun send(text: String): Boolean = true

    override fun send(bytes: ByteString): Boolean = true

    override fun close(code: Int, reason: String?): Boolean = true

    override fun cancel() = Unit
}

private class RouteSurvivalSettings(
    private var connection: ConnectionConfig,
) : AppSettings {
    private var lastTabId: String? = null
    private var ptyTheme = PtyTheme.FOLLOW_APP
    private var appTheme = AppThemeId.Default
    private var autoContinue = true
    private var debugSettings = DebugSharingSettings()
    private var sshProfile = SshProfile()

    override fun loadConnection(): ConnectionConfig = connection

    override fun saveConnection(config: ConnectionConfig) {
        connection = config
    }

    override fun loadLastTabId(): String? = lastTabId

    override fun saveLastTabId(tabId: String?) {
        lastTabId = tabId
    }

    override fun loadLastCwd(host: String): String? = null

    override fun saveLastCwd(host: String, cwd: String?) = Unit

    override fun loadAppUpdateState(): CachedAppUpdateState = CachedAppUpdateState()

    override fun saveLastAppUpdateCheck(latestTag: String, checkedAtMs: Long) = Unit

    override fun saveDismissedAppUpdateTag(tag: String?) = Unit

    override fun loadSshProfile(): SshProfile = sshProfile

    override fun saveSshProfile(profile: SshProfile) {
        sshProfile = profile
    }

    override fun getTrustedHostFingerprint(host: String, port: Int): String? = null

    override fun saveTrustedHostFingerprint(host: String, port: Int, fingerprint: String) = Unit

    override fun clearTrustedHostFingerprint(host: String, port: Int) = Unit

    override fun isHostBootstrapped(host: String): Boolean = false

    override fun markHostBootstrapped(host: String) = Unit

    override fun loadPtyTheme(): PtyTheme = ptyTheme

    override fun savePtyTheme(theme: PtyTheme) {
        ptyTheme = theme
    }

    override fun loadAppTheme(): AppThemeId = appTheme

    override fun saveAppTheme(theme: AppThemeId) {
        appTheme = theme
    }

    override fun loadAutoContinueInterruptedTabs(): Boolean = autoContinue

    override fun saveAutoContinueInterruptedTabs(enabled: Boolean) {
        autoContinue = enabled
    }

    override fun loadDebugSharingSettings(): DebugSharingSettings = debugSettings

    override fun saveDebugSharingSettings(settings: DebugSharingSettings) {
        debugSettings = settings
    }

    override fun loadLastDebugUpload() = DebugDumpUploadState()

    override fun saveLastDebugUpload(response: DebugDumpUploadResponse, uploadedAt: Long) = Unit
}

private class RouteSurvivalDebugPlatform : DebugPlatform {
    override val crashLog: CrashLogPlatform =
        object : CrashLogPlatform {
            override fun install() = Unit

            override fun hasLastCrash(): Boolean = false

            override fun readLastCrash(): String? = null

            override fun clearLastCrash() = Unit
        }

    override val recording: ScreenRecordingPlatform =
        object : ScreenRecordingPlatform {
            override fun cleanupStale() = Unit

            override fun stopAndDiscard(reason: String) = Unit

            override fun discardFinished() = Unit

            override fun createRecorder(): ScreenRecorder =
                object : ScreenRecorder {
                    override suspend fun start(maxDurationMs: Long, fps: Int): ScreenRecording =
                        error("Not used")

                    override suspend fun stop(): ScreenRecording = error("Not used")

                    override fun current(): ScreenRecording? = null

                    override fun discard(recordingId: String?) = Unit
                }
        }

    override val deviceInfoSummary: String = "TestDevice"

    override fun clearExportedDebugBundles() = Unit

    override suspend fun exportDebugBundleZip(payload: DebugDumpUploadRequest): File =
        TestIo.tempFile("${payload.dumpId}.zip")

    override suspend fun collectLogcat(maxLines: Int): String? = null

    override fun currentActivity(): Activity? = null

    override suspend fun captureScreenshot(activity: Activity): String? = null

    override suspend fun showScreenshotToast(activity: Activity) = Unit

    override fun showControlToast(activity: Activity) = Unit

    override fun encodeBase64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    override fun createUiDriver(): AppUiDriver =
        object : AppUiDriver {
            override suspend fun snapshot(): UiSnapshot = error("Not used")

            override suspend fun stroke(
                x1: Int,
                y1: Int,
                x2: Int,
                y2: Int,
                durationMs: Long,
                holdMs: Long,
            ): UiWindow = error("Not used")

            override suspend fun setText(nodeId: Int, text: String, replace: Boolean) = Unit

            override suspend fun imeAction(nodeId: Int) = Unit

            override suspend fun pressBack(): BackOutcome = error("Not used")
        }

    override fun createArtifactPreviewRenderer(daemonHost: () -> String): ArtifactPreviewRenderer =
        ArtifactPreviewRenderer { _, _ ->
            ArtifactPreviewCapture(
                image = ArtifactPreviewImage(ByteArray(0), 1, 1),
                pageLoaded = true,
                viewport = null,
                console = emptyList(),
                webViewVersion = null,
            )
        }
}
