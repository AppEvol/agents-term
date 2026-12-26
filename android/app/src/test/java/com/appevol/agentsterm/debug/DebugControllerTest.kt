package com.appevol.agentsterm.debug

import android.app.Activity
import android.content.ContextWrapper
import com.appevol.agentsterm.artifacts.ArtifactPreviewCapture
import com.appevol.agentsterm.artifacts.ArtifactPreviewImage
import com.appevol.agentsterm.artifacts.ArtifactPreviewRenderer
import com.appevol.agentsterm.connect.BootstrapUiState
import com.appevol.agentsterm.connect.SshProfile
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ArtifactCapabilities
import com.appevol.agentsterm.data.AttachmentLimits
import com.appevol.agentsterm.data.AvailableAgentInfo
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.DebugDumpUploadRequest
import com.appevol.agentsterm.data.DebugDumpUploadResponse
import com.appevol.agentsterm.data.PtyCapabilities
import com.appevol.agentsterm.data.PtyScrollbarTelemetry
import com.appevol.agentsterm.data.PtySessionTelemetry
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.SkillsCapabilities
import com.appevol.agentsterm.data.WorkspaceState
import com.appevol.agentsterm.data.debug.DebugRecorder
import com.appevol.agentsterm.storage.AppSettings
import com.appevol.agentsterm.storage.CachedAppUpdateState
import com.appevol.agentsterm.sync.AgentsTermApiClient
import com.appevol.agentsterm.sync.AgentsTermRepository
import com.appevol.agentsterm.testing.TestIo
import com.appevol.agentsterm.testing.TestSandbox
import com.appevol.agentsterm.ui.theme.AppThemeId
import com.appevol.agentsterm.ui.theme.PtyTheme
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class DebugControllerTest {
    private lateinit var mainExecutor: ExecutorService
    private lateinit var ioExecutor: ExecutorService
    private lateinit var defaultExecutor: ExecutorService
    private lateinit var mainDispatcher: ExecutorCoroutineDispatcher
    private lateinit var ioDispatcher: ExecutorCoroutineDispatcher
    private lateinit var defaultDispatcher: ExecutorCoroutineDispatcher
    private lateinit var mainThread: Thread
    private lateinit var ioThread: Thread
    private lateinit var defaultThread: Thread

    private val activeScopes = mutableListOf<CoroutineScope>()
    private val activeRepos = mutableListOf<AgentsTermRepository>()

    @Before
    fun setUp() {
        mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "debug-test-main") }
        ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "debug-test-io") }
        defaultExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "debug-test-default") }
        mainDispatcher = mainExecutor.asCoroutineDispatcher()
        ioDispatcher = ioExecutor.asCoroutineDispatcher()
        defaultDispatcher = defaultExecutor.asCoroutineDispatcher()
        mainThread = mainExecutor.submit<Thread> { Thread.currentThread() }.get(5, TimeUnit.SECONDS)
        ioThread = ioExecutor.submit<Thread> { Thread.currentThread() }.get(5, TimeUnit.SECONDS)
        defaultThread =
            defaultExecutor.submit<Thread> { Thread.currentThread() }.get(5, TimeUnit.SECONDS)
    }

    @After
    fun tearDown() {
        for (scope in activeScopes) {
            scope.cancel()
        }
        activeScopes.clear()
        for (repo in activeRepos) {
            repo.close()
        }
        activeRepos.clear()
        mainDispatcher.close()
        ioDispatcher.close()
        defaultDispatcher.close()
        mainExecutor.shutdownNow()
        ioExecutor.shutdownNow()
        defaultExecutor.shutdownNow()
    }

    @Test
    fun uploadDebugDumpToVmRunsCollectorsOnIoAssemblyOnDefaultAndCallbackOnMain() = runBlocking {
        val harness = createHarness()
        harness.platform.logcatResult = "01-01 00:00:00.000 D/AgentsTerm: sample logcat"
        harness.platform.lastCrashResult = "Fatal crash Bearer crash-secret-token-999"
        harness.jankStatsTracker.recordFrame(
            durationMs = 42.0,
            isJank = true,
            states = mapOf(JankStatsTracker.STATE_KEY_SCREEN to "workspace"),
        )
        harness.debugRecorder.record("ui", "tap", "tapped upload")

        val pendingFlushThread = AtomicReference<Thread?>()
        harness.debugRecorder.setPendingFlush {
            pendingFlushThread.set(Thread.currentThread())
            harness.debugRecorder.record("ws", "flushed_summary", "summary window")
        }

        val onCompleteThread = AtomicReference<Thread?>()
        val done = CompletableDeferred<Result<DebugDumpUploadResponse>>()

        withContext(mainDispatcher) {
            harness.controller.uploadDebugDumpToVm(
                note = "User note Bearer note-secret-123",
                screenshotBase64 = "cG5n",
                onComplete = { result ->
                    onCompleteThread.set(Thread.currentThread())
                    done.complete(result)
                },
            )
        }

        val result = withTimeout(5_000L) { done.await() }
        assertTrue("Expected upload success, got: $result", result.isSuccess)

        assertNotSame(mainThread, harness.platform.readLastCrashThread.get())
        assertSame(ioThread, harness.platform.readLastCrashThread.get())
        assertNotSame(mainThread, harness.platform.collectLogcatThread.get())
        assertSame(ioThread, harness.platform.collectLogcatThread.get())
        assertNotSame(mainThread, harness.api.uploadThread.get())
        assertSame(ioThread, harness.api.uploadThread.get())
        assertNotSame(mainThread, pendingFlushThread.get())
        assertSame(defaultThread, pendingFlushThread.get())
        assertSame(mainThread, onCompleteThread.get())

        val payload = harness.api.uploadedDumps.single()
        val workspaceJson = requireNotNull(payload.workspaceStateJson)
        assertTrue(workspaceJson.contains("dev-vm.ts.net"))
        assertTrue(workspaceJson.contains("\"hasToken\":true"))
        assertFalse(workspaceJson.contains("super-secret-pairing-token-12345"))

        val eventsNdjson = requireNotNull(payload.eventsNdjson)
        assertTrue(eventsNdjson.contains("\"event\":\"jank_summary\""))
        assertTrue(eventsNdjson.contains("tapped upload"))
        assertTrue(eventsNdjson.contains("flushed_summary"))

        assertEquals("Fatal crash Bearer [REDACTED]", payload.lastCrash)
        assertEquals("User note Bearer [REDACTED]", payload.note)
        assertEquals("01-01 00:00:00.000 D/AgentsTerm: sample logcat", payload.logcat)
        assertEquals("cG5n", payload.screenshotPngBase64)

        val state = harness.controller.debugUploadState.value
        assertFalse(state.isUploading)
        assertEquals(payload.dumpId, state.lastDumpId)
        assertNull(state.lastError)
    }

    @Test
    fun createOfflineDebugZipRunsCollectorsAndExportOnIoAndAssemblyOnDefault() = runBlocking {
        val harness = createHarness()
        harness.platform.logcatResult = "offline logcat line"
        harness.platform.lastCrashResult = "Crash with api_key=sk-ant-1234567890123456789012345"
        harness.jankStatsTracker.recordFrame(
            durationMs = 60.0,
            isJank = true,
            states = mapOf(JankStatsTracker.STATE_KEY_SCREEN to "settings"),
        )
        harness.debugRecorder.record("ui", "export_tap", "offline zip requested")

        val pendingFlushThread = AtomicReference<Thread?>()
        harness.debugRecorder.setPendingFlush {
            pendingFlushThread.set(Thread.currentThread())
        }

        val result =
            withTimeout(5_000L) {
                withContext(mainDispatcher) {
                    harness.controller.createOfflineDebugZip(
                        note = "Offline note password=hunter2",
                        screenshotBase64 = "c2hvdA==",
                    )
                }
            }

        assertTrue("Expected offline zip success, got: $result", result.isSuccess)
        assertNotNull(result.getOrNull())

        assertNotSame(mainThread, harness.platform.readLastCrashThread.get())
        assertSame(ioThread, harness.platform.readLastCrashThread.get())
        assertNotSame(mainThread, harness.platform.collectLogcatThread.get())
        assertSame(ioThread, harness.platform.collectLogcatThread.get())
        assertNotSame(mainThread, harness.platform.exportZipThread.get())
        assertSame(ioThread, harness.platform.exportZipThread.get())
        assertNotSame(mainThread, pendingFlushThread.get())
        assertSame(defaultThread, pendingFlushThread.get())

        val payload = requireNotNull(harness.platform.lastExportedPayload.get())
        assertTrue(requireNotNull(payload.workspaceStateJson).contains("dev-vm.ts.net"))
        assertFalse(
            requireNotNull(payload.workspaceStateJson).contains("super-secret-pairing-token-12345"),
        )
        assertTrue(requireNotNull(payload.eventsNdjson).contains("\"event\":\"jank_summary\""))
        assertTrue(requireNotNull(payload.eventsNdjson).contains("offline zip requested"))
        assertEquals("Crash with api_key=[REDACTED]", payload.lastCrash)
        assertEquals("Offline note password=[REDACTED]", payload.note)
        assertEquals("offline logcat line", payload.logcat)
        assertEquals("c2hvdA==", payload.screenshotPngBase64)
    }

    @Test
    fun uploadDeduplicatesConcurrentCallsAndCancellationResetsUploadingState() = runBlocking {
        val harness = createHarness()
        val uploadStarted = CompletableDeferred<Unit>()
        val uploadGate = CompletableDeferred<DebugDumpUploadResponse>()
        harness.api.onUploadDebugDump = { _ ->
            uploadStarted.complete(Unit)
            uploadGate.await()
        }

        withContext(mainDispatcher) {
            harness.controller.uploadDebugDumpToVm(note = "first")
            assertTrue(harness.controller.debugUploadState.value.isUploading)
            harness.controller.uploadDebugDumpToVm(note = "duplicate-sync")
        }

        withTimeout(5_000L) { uploadStarted.await() }
        withContext(mainDispatcher) {
            harness.controller.uploadDebugDumpToVm(note = "duplicate-in-flight")
        }

        assertEquals(1, harness.api.uploadedDumps.size)
        assertEquals("first", harness.api.uploadedDumps.single().note)

        harness.scope.cancel()
        withTimeout(5_000L) { requireNotNull(harness.scope.coroutineContext[Job]).join() }

        assertFalse(harness.controller.debugUploadState.value.isUploading)
    }

    @Test
    fun createOfflineDebugZipRethrowsCancellationException() = runBlocking {
        val harness = createHarness()
        val exportStarted = CompletableDeferred<Unit>()
        val exportGate = CompletableDeferred<File>()
        harness.platform.onExportDebugBundleZip = { _ ->
            exportStarted.complete(Unit)
            exportGate.await()
        }

        var returnedResult = false
        var caughtCancellation = false
        val job =
            harness.scope.launch {
                try {
                    harness.controller.createOfflineDebugZip(note = "cancel me")
                    returnedResult = true
                } catch (_: CancellationException) {
                    caughtCancellation = true
                    throw CancellationException("propagated")
                }
            }

        withTimeout(5_000L) { exportStarted.await() }
        job.cancel()
        withTimeout(5_000L) { job.join() }

        assertFalse("CancellationException must not be swallowed in Result", returnedResult)
        assertTrue(caughtCancellation)
    }

    @Test
    fun initializeRefreshForSettingsAndClearDebugLogsRunDiskOpsOnIoThread() = runBlocking {
        val harness = createHarness()
        harness.platform.hasLastCrashResult = true
        val initCrashChecked = CompletableDeferred<Unit>()
        harness.platform.onHasLastCrash = { initCrashChecked.complete(Unit) }

        withContext(mainDispatcher) { harness.controller.initialize() }

        assertSame(mainThread, harness.platform.installThread.get())
        withTimeout(5_000L) { initCrashChecked.await() }
        drainExecutor(ioExecutor)

        assertNotSame(mainThread, harness.platform.hasLastCrashThread.get())
        assertSame(ioThread, harness.platform.hasLastCrashThread.get())
        assertTrue(harness.controller.hasLastCrash.value)
        assertTrue(
            harness.debugRecorder.snapshot().any {
                it.event == "app_init" && it.detail.contains("crashLog=true")
            },
        )

        // refreshForSettings checks crash log on ioThread and caches screenshot immediately.
        harness.platform.hasLastCrashResult = false
        harness.platform.hasLastCrashThread.set(null)
        val refreshCrashChecked = CompletableDeferred<Unit>()
        harness.platform.onHasLastCrash = { refreshCrashChecked.complete(Unit) }

        withContext(mainDispatcher) {
            harness.controller.refreshForSettings(
                screenshotBase64 = "c2hvdA==",
                alreadyOnSettings = false,
            )
            assertEquals("c2hvdA==", harness.controller.cachedSettingsScreenshot.value)
        }

        withTimeout(5_000L) { refreshCrashChecked.await() }
        drainExecutor(ioExecutor)

        assertNotSame(mainThread, harness.platform.hasLastCrashThread.get())
        assertSame(ioThread, harness.platform.hasLastCrashThread.get())
        assertFalse(harness.controller.hasLastCrash.value)

        // Seed crash flag + events, then verify clearDebugLogs clears memory state immediately
        // while disk deletions run on ioThread.
        harness.platform.hasLastCrashResult = true
        val seedChecked = CompletableDeferred<Unit>()
        harness.platform.onHasLastCrash = { seedChecked.complete(Unit) }
        harness.controller.refreshForSettings(screenshotBase64 = null, alreadyOnSettings = true)
        withTimeout(5_000L) { seedChecked.await() }
        drainExecutor(ioExecutor)
        assertTrue(harness.controller.hasLastCrash.value)

        harness.debugRecorder.record("ui", "seed", "event before clear")
        assertTrue(harness.debugRecorder.count > 0)

        val clearGate = CountDownLatch(1)
        val clearBundlesDone = CompletableDeferred<Unit>()
        harness.platform.onClearLastCrash = { clearGate.await(5, TimeUnit.SECONDS) }
        harness.platform.onClearExportedDebugBundles = { clearBundlesDone.complete(Unit) }

        withContext(mainDispatcher) {
            harness.controller.clearDebugLogs()
            assertEquals(0, harness.debugRecorder.count)
            assertFalse(harness.controller.hasLastCrash.value)
        }

        clearGate.countDown()
        withTimeout(5_000L) { clearBundlesDone.await() }
        drainExecutor(ioExecutor)

        assertNotSame(mainThread, harness.platform.clearLastCrashThread.get())
        assertSame(ioThread, harness.platform.clearLastCrashThread.get())
        assertNotSame(mainThread, harness.platform.clearBundlesThread.get())
        assertSame(ioThread, harness.platform.clearBundlesThread.get())
    }

    @Test
    fun dumpPayloadToleratesIoCollectorErrors() = runBlocking {
        val harness = createHarness()
        harness.platform.onCollectLogcat = { throw IOException("logcat unavailable") }
        harness.platform.onReadLastCrash = { throw IOException("crash file unreadable") }

        val result =
            withTimeout(5_000L) {
                withContext(mainDispatcher) {
                    harness.controller.createOfflineDebugZip(note = "still works")
                }
            }

        assertTrue(result.isSuccess)
        val payload = requireNotNull(harness.platform.lastExportedPayload.get())
        assertNull(payload.logcat)
        assertNull(payload.lastCrash)
        assertEquals("still works", payload.note)
    }

    @Test
    fun crashLogStoreDoesNotCreateDebugDirOnReadCheckOrClearAndSupportsRealCrashFile() {
        TestSandbox.create("crash-log-store-test").use { sandbox ->
            val tempDir = sandbox.root
            val baseContext = RuntimeEnvironment.getApplication()
            val isolatedContext =
                object : ContextWrapper(baseContext) {
                    override fun getFilesDir(): File = tempDir
                }
            val debugDir = sandbox.file("debug")
            assertFalse(debugDir.exists())

            assertFalse(CrashLogStore.hasLastCrash(isolatedContext))
            assertFalse(debugDir.exists())

            assertNull(CrashLogStore.readLastCrash(isolatedContext))
            assertFalse(debugDir.exists())

            CrashLogStore.clearLastCrash(isolatedContext)
            assertFalse(debugDir.exists())

            // Writing a real crash file can be detected, read, and cleared.
            assertTrue(debugDir.mkdirs())
            val crashFile = sandbox.file("debug/last_crash.txt")
            val crashContent = "Timestamp: 2026-01-01T00:00:00.000Z\nRuntimeException: boom"
            crashFile.writeText(crashContent, Charsets.UTF_8)

            assertTrue(CrashLogStore.hasLastCrash(isolatedContext))
            assertEquals(crashContent, CrashLogStore.readLastCrash(isolatedContext))

            CrashLogStore.clearLastCrash(isolatedContext)
            assertFalse(CrashLogStore.hasLastCrash(isolatedContext))
            assertNull(CrashLogStore.readLastCrash(isolatedContext))
        }
    }

    @Test
    fun sanitizedWorkspaceIncludesServerCapabilitiesAndMetadataOnlyPtyTelemetry() {
        val state =
            WorkspaceState(
                config = ConnectionConfig(host = "dev-vm.ts.net", port = 7501, token = "secret"),
                serverInfo =
                    ServerInfo(
                        version = "1.2.3",
                        protocolVersion = 5,
                        hostname = "dev-vm",
                        pty =
                            PtyCapabilities(
                                version = 1,
                                maxCols = 300,
                                maxRows = 120,
                                bufferBytes = 65536,
                            ),
                        attachments = AttachmentLimits(maxBytes = 10_000_000L, maxPerMessage = 8),
                        artifacts =
                            ArtifactCapabilities(
                                maxBytes = 2_000_000L,
                                maxPerTab = 10,
                                gistPublishAvailable = true,
                            ),
                        skills =
                            SkillsCapabilities(maxPerMessage = 5, maxInstructionBytes = 32_768),
                        agents =
                            listOf(
                                AvailableAgentInfo(
                                    type = AgentKind.Codex,
                                    name = "Codex",
                                    available = true,
                                ),
                                AvailableAgentInfo(
                                    type = AgentKind.Shell,
                                    name = "Shell",
                                    available = true,
                                ),
                            ),
                    ),
            )
        val pty =
            mapOf(
                "tab_pty_1" to
                    PtySessionTelemetry(
                        connectionState = "CONNECTED",
                        cols = 120,
                        rows = 40,
                        isAlternateScreen = false,
                        isReplaying = false,
                        exitCode = null,
                        exitSignal = null,
                        isPasswordInput = true,
                        scrollbar = PtyScrollbarTelemetry(offset = 10, len = 40, total = 200),
                        appliedSeq = 42L,
                    ),
            )
        val json = buildSanitizedWorkspaceJson(state, ptySessions = pty)
        assertTrue(json.contains("\"supportsPtyShell\":true"))
        assertTrue(json.contains("\"maxCols\":300"))
        assertTrue(json.contains("\"gistPublishAvailable\":true"))
        assertTrue(json.contains("\"type\":\"codex\""))
        assertTrue(json.contains("\"tab_pty_1\""))
        assertTrue(json.contains("\"isPasswordInput\":true"))
        assertTrue(json.contains("\"appliedSeq\":42"))
        assertTrue(json.contains("\"total\":200"))
        assertFalse(json.contains("secret"))
    }

    @Test
    fun stateCommandReportsModalDrawerImeFocusedNodeAndCapabilities() = runBlocking {
        val harness =
            createHarness(
                debugSettings =
                    DebugSharingSettings(
                        enabled = true,
                        remoteInspectionEnabled = true,
                    ),
                uiSnapshot =
                    DebugUiSnapshot(
                        screen = "workspace",
                        themeKey = "default",
                        isTestingConnection = false,
                        hasPendingPairing = false,
                        bootstrap = BootstrapUiState(),
                        activeModal = "new_tab",
                        drawerOpen = true,
                    ),
                ptyTelemetry =
                    mapOf(
                        "tab_1" to
                            PtySessionTelemetry(
                                connectionState = "CONNECTED",
                                cols = 80,
                                rows = 24,
                                appliedSeq = 7L,
                            ),
                    ),
            )
        withContext(mainDispatcher) { harness.controller.initialize() }
        val handler = requireNotNull(harness.repo.appStateHandler)
        val resp = handler.handleRequest("req-state", "state", emptyMap())
        assertTrue(resp.contains("\"activeModal\":\"new_tab\""))
        assertTrue(resp.contains("\"drawerOpen\":true"))
        assertTrue(resp.contains("\"imeVisible\":false"))
        assertTrue(resp.contains("\"imeHeightPx\":0"))
        assertTrue(resp.contains("\"tab_1\""))
    }

    @Test
    fun unsupportedScreenRecordingOmitsRecordingCommandsAndCapabilities() = runBlocking {
        val harness =
            createHarness(
                debugSettings =
                    DebugSharingSettings(
                        enabled = true,
                        remoteInspectionEnabled = true,
                        remoteRecordingEnabled = true,
                    ),
                screenRecordingSupported = false,
            )
        withContext(mainDispatcher) { harness.controller.initialize() }
        val handler = requireNotNull(harness.repo.appStateHandler)
        val hello = handler.helloJson()
        assertTrue(hello.contains("\"recordingEnabled\":false"))
        assertFalse(hello.contains("\"record_start\""))
        assertFalse(hello.contains("\"record_stop\""))
        assertFalse(hello.contains("\"record_status\""))
        assertFalse(hello.contains("\"record_read\""))

        val resp = handler.handleRequest("req-rec", "record_start", emptyMap())
        assertTrue(resp.contains("\"ok\":false"))
        assertTrue(resp.contains("Unknown command 'record_start'"))
    }

    private fun drainExecutor(executor: ExecutorService) {
        executor.submit {}.get(5, TimeUnit.SECONDS)
    }

    private fun createHarness(
        connection: ConnectionConfig =
            ConnectionConfig(
                host = "dev-vm.ts.net",
                port = 7501,
                token = "super-secret-pairing-token-12345",
            ),
        debugSettings: DebugSharingSettings =
            DebugSharingSettings(
                enabled = true,
                includeScreenshot = true,
                includeLogcat = true,
            ),
        uiSnapshot: DebugUiSnapshot =
            DebugUiSnapshot(
                screen = "workspace",
                themeKey = "default",
                isTestingConnection = false,
                hasPendingPairing = false,
                bootstrap = BootstrapUiState(),
            ),
        ptyTelemetry: Map<String, PtySessionTelemetry> = emptyMap(),
        screenRecordingSupported: Boolean = true,
    ): TestHarness {
        val settings = FakeAppSettings(connection = connection, debugSettings = debugSettings)
        val debugRecorder = DebugRecorder()
        val jankStatsTracker = JankStatsTracker(debugRecorder = debugRecorder)
        val api = FakeDebugApiClient(debugRecorder)
        val repo =
            AgentsTermRepository(
                api = api,
                settings = settings,
                debugRecorder = debugRecorder,
                ioDispatcher = ioDispatcher,
            )
        activeRepos += repo
        val platform = RecordingDebugPlatform()
        val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
        activeScopes += scope
        val controller =
            DebugController(
                settings = settings,
                repo = repo,
                debugRecorder = debugRecorder,
                jankStatsTracker = jankStatsTracker,
                platform = platform,
                scope = scope,
                appVersionLabel = "test-1.0.0",
                readUiSnapshot = { uiSnapshot },
                readPtyTelemetry = { ptyTelemetry },
                mainDispatcher = mainDispatcher,
                ioDispatcher = ioDispatcher,
                defaultDispatcher = defaultDispatcher,
                clockMs = { 123_456L },
                screenRecordingSupported = screenRecordingSupported,
            )
        return TestHarness(
            controller = controller,
            repo = repo,
            debugRecorder = debugRecorder,
            jankStatsTracker = jankStatsTracker,
            platform = platform,
            api = api,
            scope = scope,
        )
    }

    private data class TestHarness(
        val controller: DebugController,
        val repo: AgentsTermRepository,
        val debugRecorder: DebugRecorder,
        val jankStatsTracker: JankStatsTracker,
        val platform: RecordingDebugPlatform,
        val api: FakeDebugApiClient,
        val scope: CoroutineScope,
    )
}

private class RecordingDebugPlatform : DebugPlatform {
    @Volatile var hasLastCrashResult: Boolean = false
    @Volatile var lastCrashResult: String? = null
    @Volatile var logcatResult: String? = null

    @Volatile var onHasLastCrash: (() -> Unit)? = null
    @Volatile var onReadLastCrash: (() -> Unit)? = null
    @Volatile var onClearLastCrash: (() -> Unit)? = null
    @Volatile var onClearExportedDebugBundles: (() -> Unit)? = null
    @Volatile var onCollectLogcat: (() -> Unit)? = null
    @Volatile var onExportDebugBundleZip: (suspend (DebugDumpUploadRequest) -> File)? = null

    val installThread = AtomicReference<Thread?>()
    val hasLastCrashThread = AtomicReference<Thread?>()
    val readLastCrashThread = AtomicReference<Thread?>()
    val clearLastCrashThread = AtomicReference<Thread?>()
    val clearBundlesThread = AtomicReference<Thread?>()
    val collectLogcatThread = AtomicReference<Thread?>()
    val exportZipThread = AtomicReference<Thread?>()
    val lastExportedPayload = AtomicReference<DebugDumpUploadRequest?>()

    override val crashLog: CrashLogPlatform =
        object : CrashLogPlatform {
            override fun install() {
                installThread.set(Thread.currentThread())
            }

            override fun hasLastCrash(): Boolean {
                hasLastCrashThread.set(Thread.currentThread())
                onHasLastCrash?.invoke()
                return hasLastCrashResult
            }

            override fun readLastCrash(): String? {
                readLastCrashThread.set(Thread.currentThread())
                onReadLastCrash?.invoke()
                return lastCrashResult
            }

            override fun clearLastCrash() {
                clearLastCrashThread.set(Thread.currentThread())
                onClearLastCrash?.invoke()
            }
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

    override val deviceInfoSummary: String = "TestDevice (Android 15)"

    override fun clearExportedDebugBundles() {
        clearBundlesThread.set(Thread.currentThread())
        onClearExportedDebugBundles?.invoke()
    }

    override suspend fun exportDebugBundleZip(payload: DebugDumpUploadRequest): File {
        exportZipThread.set(Thread.currentThread())
        lastExportedPayload.set(payload)
        onExportDebugBundleZip?.let {
            return it(payload)
        }
        return TestIo.tempFile("${payload.dumpId}.zip")
    }

    override suspend fun collectLogcat(maxLines: Int): String? {
        collectLogcatThread.set(Thread.currentThread())
        onCollectLogcat?.invoke()
        return logcatResult
    }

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

private class FakeDebugApiClient(
    debugRecorder: DebugRecorder,
) : AgentsTermApiClient(debugRecorder) {
    val uploadedDumps = CopyOnWriteArrayList<DebugDumpUploadRequest>()
    val uploadThread = AtomicReference<Thread?>()
    @Volatile
    var onUploadDebugDump: (suspend (DebugDumpUploadRequest) -> DebugDumpUploadResponse)? = null

    override suspend fun uploadDebugDump(
        config: ConnectionConfig,
        body: DebugDumpUploadRequest,
    ): DebugDumpUploadResponse {
        uploadThread.set(Thread.currentThread())
        uploadedDumps += body
        onUploadDebugDump?.let {
            return it(body)
        }
        val dumpId = body.dumpId ?: "dump-test"
        return DebugDumpUploadResponse(
            ok = true,
            dumpId = dumpId,
            remoteDir = "/tmp/$dumpId",
            files = listOf("events.ndjson"),
        )
    }
}

private class FakeAppSettings(
    private var connection: ConnectionConfig = ConnectionConfig(),
    private var debugSettings: DebugSharingSettings = DebugSharingSettings(),
) : AppSettings {
    private var lastTabId: String? = null
    private val lastCwds = mutableMapOf<String, String>()
    private var appUpdateState = CachedAppUpdateState()
    private var sshProfile = SshProfile()
    private val hostFingerprints = mutableMapOf<String, String>()
    private val bootstrappedHosts = mutableSetOf<String>()
    private var ptyTheme = PtyTheme.FOLLOW_APP
    private var appTheme = AppThemeId.Default
    private var autoContinueInterruptedTabs = true
    private var lastDebugUpload = DebugDumpUploadState()

    override fun loadConnection(): ConnectionConfig = connection

    override fun saveConnection(config: ConnectionConfig) {
        connection = config
    }

    override fun loadLastTabId(): String? = lastTabId

    override fun saveLastTabId(tabId: String?) {
        lastTabId = tabId
    }

    override fun loadLastCwd(host: String): String? = lastCwds[host]

    override fun saveLastCwd(host: String, cwd: String?) {
        if (cwd == null) lastCwds.remove(host) else lastCwds[host] = cwd
    }

    override fun loadAppUpdateState(): CachedAppUpdateState = appUpdateState

    override fun saveLastAppUpdateCheck(latestTag: String, checkedAtMs: Long) {
        appUpdateState =
            appUpdateState.copy(latestTag = latestTag, lastSuccessCheckMs = checkedAtMs)
    }

    override fun saveDismissedAppUpdateTag(tag: String?) {
        appUpdateState = appUpdateState.copy(dismissedTag = tag)
    }

    override fun loadSshProfile(): SshProfile = sshProfile

    override fun saveSshProfile(profile: SshProfile) {
        sshProfile = profile
    }

    override fun getTrustedHostFingerprint(host: String, port: Int): String? =
        hostFingerprints["$host:$port"]

    override fun saveTrustedHostFingerprint(host: String, port: Int, fingerprint: String) {
        hostFingerprints["$host:$port"] = fingerprint
    }

    override fun clearTrustedHostFingerprint(host: String, port: Int) {
        hostFingerprints.remove("$host:$port")
    }

    override fun isHostBootstrapped(host: String): Boolean = host in bootstrappedHosts

    override fun markHostBootstrapped(host: String) {
        bootstrappedHosts += host
    }

    override fun loadPtyTheme(): PtyTheme = ptyTheme

    override fun savePtyTheme(theme: PtyTheme) {
        ptyTheme = theme
    }

    override fun loadAppTheme(): AppThemeId = appTheme

    override fun saveAppTheme(theme: AppThemeId) {
        appTheme = theme
    }

    override fun loadAutoContinueInterruptedTabs(): Boolean = autoContinueInterruptedTabs

    override fun saveAutoContinueInterruptedTabs(enabled: Boolean) {
        autoContinueInterruptedTabs = enabled
    }

    override fun loadDebugSharingSettings(): DebugSharingSettings = debugSettings

    override fun saveDebugSharingSettings(settings: DebugSharingSettings) {
        debugSettings = settings
    }

    override fun loadLastDebugUpload(): DebugDumpUploadState = lastDebugUpload

    override fun saveLastDebugUpload(response: DebugDumpUploadResponse, uploadedAt: Long) {
        lastDebugUpload =
            DebugDumpUploadState(
                lastDumpId = response.dumpId,
                lastRemoteDir = response.remoteDir,
                lastLatestSymlink = response.latestSymlink,
                lastUploadedAt = uploadedAt,
            )
    }
}
