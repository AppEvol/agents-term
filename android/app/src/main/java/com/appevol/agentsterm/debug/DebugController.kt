package com.appevol.agentsterm.debug

import android.app.Activity
import com.appevol.agentsterm.BuildConfig
import com.appevol.agentsterm.artifacts.ArtifactPreviewCommands
import com.appevol.agentsterm.connect.BootstrapUiState
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.DebugDumpUploadRequest
import com.appevol.agentsterm.data.DebugDumpUploadResponse
import com.appevol.agentsterm.data.DebugEvent
import com.appevol.agentsterm.data.PtySessionTelemetry
import com.appevol.agentsterm.data.debug.DebugRecorder
import com.appevol.agentsterm.data.debug.generateDebugDumpId
import com.appevol.agentsterm.data.debug.sanitizeDebugText
import com.appevol.agentsterm.storage.AppSettings
import com.appevol.agentsterm.sync.AgentsTermRepository
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Point-in-time UI/navigation metadata exposed to remote `state` inspection commands. */
data class DebugUiSnapshot(
    val screen: String,
    val themeKey: String,
    val isTestingConnection: Boolean,
    val hasPendingPairing: Boolean,
    val bootstrap: BootstrapUiState,
    val activeModal: String? = null,
    val drawerOpen: Boolean = false,
)

/**
 * Owns debug sharing preferences, VM debug-dump uploads, offline ZIP export, auto-upload cooldown,
 * cross-VM remote-grant revocation, and the [AppStateReporter] wired into [AgentsTermRepository].
 */
class DebugController(
    private val settings: AppSettings,
    private val repo: AgentsTermRepository,
    private val debugRecorder: DebugRecorder,
    private val jankStatsTracker: JankStatsTracker,
    private val platform: DebugPlatform,
    private val scope: CoroutineScope,
    private val appVersionLabel: String,
    private val readUiSnapshot: () -> DebugUiSnapshot,
    private val readPtyTelemetry: () -> Map<String, PtySessionTelemetry> = { emptyMap() },
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val screenRecordingSupported: Boolean = !BuildConfig.OFFICIAL_RELEASE_BUILD,
) {
    private val lastAutoUploadMs = AtomicLong(NEVER_MS)
    private val lastControlNoticeMs = AtomicLong(NEVER_MS)
    private val crashStateGeneration = AtomicLong(0L)

    private val _debugSettings = MutableStateFlow(settings.loadDebugSharingSettings())
    val debugSettings: StateFlow<DebugSharingSettings> = _debugSettings.asStateFlow()

    private val _debugUploadState = MutableStateFlow(settings.loadLastDebugUpload())
    val debugUploadState: StateFlow<DebugDumpUploadState> = _debugUploadState.asStateFlow()

    private val _debugEventCount = MutableStateFlow(0)
    val debugEventCount: StateFlow<Int> = _debugEventCount.asStateFlow()

    private val _debugEventRevision = MutableStateFlow(0L)
    val debugEventRevision: StateFlow<Long> = _debugEventRevision.asStateFlow()

    private val _cachedSettingsScreenshot = MutableStateFlow<String?>(null)
    val cachedSettingsScreenshot: StateFlow<String?> = _cachedSettingsScreenshot.asStateFlow()

    private val _hasLastCrash = MutableStateFlow(false)
    val hasLastCrash: StateFlow<Boolean> = _hasLastCrash.asStateFlow()

    private val uiDriver: AppUiDriver =
        if (platform is AndroidDebugPlatform) {
            platform.createUiDriverWithHeader(readHeader = { buildUiHeaderMetadata() })
        } else {
            platform.createUiDriver()
        }

    private val appStateReporter =
        AppStateReporter(
            recorder = debugRecorder,
            sources =
                ViewModelAppStateSources(
                    platform = platform,
                    repo = repo,
                    readDebugSettings = { _debugSettings.value },
                    readUiState = { buildAppStateUiMap() },
                    readUiStateLive = { buildLiveAppStateUiMap() },
                    readPtyTelemetry = readPtyTelemetry,
                    uploadDump = { note, shot ->
                        performDebugDumpUpload(note = note, screenshotBase64 = shot)
                    },
                ),
            isEnabled = { _debugSettings.value.remoteInspectionActive },
            appVersion = appVersionLabel,
            device = platform.deviceInfoSummary,
            clockMs = clockMs,
            ui =
                AppUiController(
                    driver = uiDriver,
                    onControl = { notifyRemoteControl() },
                ),
            isControlEnabled = { _debugSettings.value.remoteControlActive },
            recording =
                if (screenRecordingSupported) {
                    ScreenRecordingCommands(
                        recorder = platform.recording.createRecorder(),
                        encodeBase64 = platform::encodeBase64,
                    )
                } else {
                    null
                },
            isRecordingEnabled = {
                screenRecordingSupported && _debugSettings.value.remoteRecordingActive
            },
            artifactPreview =
                ArtifactPreviewCommands(
                    renderer =
                        platform.createArtifactPreviewRenderer(
                            daemonHost = { repo.chromeState.value.config.host },
                        ),
                    encodeBase64 = platform::encodeBase64,
                    clockMs = clockMs,
                ),
        )

    fun initialize() {
        repo.appStateHandler = appStateReporter
        platform.crashLog.install()
        debugRecorder.setChangeListener { count, revision ->
            _debugEventCount.value = count
            _debugEventRevision.update { current -> maxOf(current, revision) }
        }
        val generation = crashStateGeneration.get()
        scope.launch(ioDispatcher) {
            val hasCrash = runCatchingCancellable {
                platform.crashLog.hasLastCrash()
            }
                .getOrDefault(false)
            if (crashStateGeneration.get() == generation) {
                _hasLastCrash.value = hasCrash
            }
            debugRecorder.record(
                category = "lifecycle",
                event = "app_init",
                detail = "AgentsTerm $appVersionLabel started; crashLog=$hasCrash",
            )
        }
    }

    fun refreshForSettings(screenshotBase64: String?, alreadyOnSettings: Boolean) {
        val generation = crashStateGeneration.get()
        scope.launch(ioDispatcher) {
            val hasCrash = runCatchingCancellable {
                platform.crashLog.hasLastCrash()
            }
                .getOrDefault(false)
            if (crashStateGeneration.get() == generation) {
                _hasLastCrash.value = hasCrash
            }
        }
        _debugEventCount.value = debugRecorder.count
        _debugEventRevision.value = debugRecorder.revision
        if (!alreadyOnSettings) {
            _cachedSettingsScreenshot.value = screenshotBase64
        }
    }

    fun clearCachedScreenshot() {
        _cachedSettingsScreenshot.value = null
    }

    fun updateDebugSettings(transform: (DebugSharingSettings) -> DebugSharingSettings) {
        val previous = _debugSettings.value
        val updated = transform(previous)
        _debugSettings.value = updated
        settings.saveDebugSharingSettings(updated)
        debugRecorder.record(
            category = "ui",
            event = "debug_settings_updated",
            detail =
                "enabled=${updated.enabled} screenshot=${updated.includeScreenshot} " +
                    "logcat=${updated.includeLogcat} autoUpload=${updated.autoUploadOnError} " +
                    "remoteInspection=${updated.remoteInspectionEnabled} " +
                    "remoteControl=${updated.remoteControlEnabled} " +
                    "remoteRecording=${updated.remoteRecordingEnabled}",
        )
        if (
            previous.remoteInspectionActive != updated.remoteInspectionActive ||
                previous.remoteControlActive != updated.remoteControlActive ||
                previous.remoteRecordingActive != updated.remoteRecordingActive
        ) {
            repo.sendAppHello()
        }
        if (screenRecordingSupported && !updated.remoteRecordingActive) {
            platform.recording.stopAndDiscard("recording_disabled")
        }
    }

    /**
     * Debug sharing grants are stored for the app, not per VM. Turn them off before connecting to a
     * different host so they are never announced to a VM the user did not grant them to.
     */
    fun revokeRemoteDebugAccessIfVmChanged(next: ConnectionConfig) {
        if (!isDifferentVmHost(settings.loadConnection().host, next.host)) return
        if (_debugSettings.value == _debugSettings.value.revokedForNewVm()) return
        updateDebugSettings { it.revokedForNewVm() }
    }

    fun clearDebugLogs() {
        crashStateGeneration.incrementAndGet()
        debugRecorder.clear()
        _hasLastCrash.value = false
        scope.launch(ioDispatcher) {
            runCatchingCancellable { platform.crashLog.clearLastCrash() }
            runCatchingCancellable { platform.clearExportedDebugBundles() }
        }
    }

    fun recentDebugEvents(limit: Int = 30): List<DebugEvent> =
        debugRecorder.snapshot().takeLast(limit).reversed()

    fun uploadDebugDumpToVm(
        note: String? = null,
        screenshotBase64: String? = null,
        onComplete: ((Result<DebugDumpUploadResponse>) -> Unit)? = null,
    ) {
        if (!tryBeginUpload()) return
        val started = AtomicBoolean(false)
        val job = scope.launch {
            started.set(true)
            val result =
                performDebugDumpUpload(
                    note = note,
                    screenshotBase64 = screenshotBase64,
                    alreadyMarkedUploading = true,
                )
            onComplete?.invoke(result)
        }
        job.invokeOnCompletion { cause ->
            if (cause != null && !started.get()) {
                _debugUploadState.update { it.copy(isUploading = false) }
            }
        }
    }

    suspend fun createOfflineDebugZip(
        note: String? = null,
        screenshotBase64: String? = null,
    ): Result<File> = runCatchingCancellable {
        val payload = buildDebugDumpRequest(note = note, screenshotBase64 = screenshotBase64)
        withContext(ioDispatcher) { platform.exportDebugBundleZip(payload) }
    }

    fun maybeTriggerAutoUpload(reason: String) {
        val cfg = _debugSettings.value
        if (!cfg.enabled || !cfg.autoUploadOnError) return
        if (repo.chromeState.value.connectionState != ConnectionState.CONNECTED) return
        val now = clockMs()
        val prev = lastAutoUploadMs.get()
        if (prev != NEVER_MS && now - prev < AUTO_UPLOAD_COOLDOWN_MS) return
        if (!lastAutoUploadMs.compareAndSet(prev, now)) return
        uploadDebugDumpToVm(note = "Auto-captured on error: $reason", screenshotBase64 = null)
    }

    fun onCleared() {
        debugRecorder.setChangeListener(null)
        _cachedSettingsScreenshot.value = null
        if (screenRecordingSupported) {
            platform.recording.discardFinished()
        }
    }

    private fun tryBeginUpload(): Boolean {
        while (true) {
            val current = _debugUploadState.value
            if (current.isUploading) return false
            val next = current.copy(isUploading = true, lastError = null)
            if (_debugUploadState.compareAndSet(current, next)) return true
        }
    }

    private suspend fun buildDebugDumpRequest(
        note: String?,
        screenshotBase64: String?,
    ): DebugDumpUploadRequest =
        buildDebugDumpPayload(
            platform = platform,
            cfg = _debugSettings.value,
            repo = repo,
            debugRecorder = debugRecorder,
            jankStatsTracker = jankStatsTracker,
            appVersionLabel = appVersionLabel,
            createdAtMs = clockMs(),
            note = note,
            screenshotBase64 = screenshotBase64,
            readPtyTelemetry = readPtyTelemetry,
            ioDispatcher = ioDispatcher,
            defaultDispatcher = defaultDispatcher,
        )

    /**
     * Builds and uploads a dump, updating [debugUploadState]. Shared by the UI and app state
     * reporter.
     */
    private suspend fun performDebugDumpUpload(
        note: String?,
        screenshotBase64: String?,
        alreadyMarkedUploading: Boolean = false,
    ): Result<DebugDumpUploadResponse> {
        if (!alreadyMarkedUploading) {
            _debugUploadState.update { it.copy(isUploading = true, lastError = null) }
        }
        var completedNormally = false
        try {
            val result = runCatchingCancellable {
                val payload =
                    buildDebugDumpRequest(note = note, screenshotBase64 = screenshotBase64)
                withContext(ioDispatcher) { repo.uploadDebugDump(payload).getOrThrow() }
            }
            result
                .onSuccess { resp ->
                    val now = clockMs()
                    settings.saveLastDebugUpload(resp, now)
                    _debugUploadState.value =
                        DebugDumpUploadState(
                            isUploading = false,
                            lastDumpId = resp.dumpId,
                            lastRemoteDir = resp.remoteDir,
                            lastLatestSymlink = resp.latestSymlink,
                            lastUploadedAt = now,
                            lastError = null,
                        )
                    debugRecorder.record(
                        category = "ui",
                        event = "debug_dump_uploaded",
                        detail = "Uploaded dump ${resp.dumpId} to ${resp.remoteDir}",
                    )
                }
                .onFailure { err ->
                    val msg = err.message ?: "Failed to upload debug dump to VM"
                    _debugUploadState.update { it.copy(isUploading = false, lastError = msg) }
                    debugRecorder.record(
                        category = "error",
                        event = "debug_dump_upload_failed",
                        detail = msg,
                    )
                }
            completedNormally = true
            return result
        } finally {
            if (!completedNormally) {
                _debugUploadState.update { it.copy(isUploading = false) }
            }
        }
    }

    /**
     * Tells the user an agent is driving the app: a toast, at most one per
     * [CONTROL_NOTICE_INTERVAL_MS].
     */
    private fun notifyRemoteControl() {
        val now = clockMs()
        val prev = lastControlNoticeMs.get()
        if (
            (prev != NEVER_MS && now - prev < CONTROL_NOTICE_INTERVAL_MS) ||
                !lastControlNoticeMs.compareAndSet(prev, now)
        ) {
            return
        }
        val activity = platform.currentActivity() ?: return
        scope.launch(mainDispatcher) { platform.showControlToast(activity) }
    }

    private fun buildUiHeaderMetadata(): UiHeaderMetadata {
        val uiSnap = readUiSnapshot()
        val chrome = repo.chromeState.value
        return UiHeaderMetadata(
            screen = uiSnap.screen,
            activeModal = uiSnap.activeModal,
            drawerOpen = uiSnap.drawerOpen,
            selectedTabId = chrome.selectedTabId,
            connectionState = chrome.connectionState.name,
        )
    }

    private fun buildAppStateUiMap(): Map<String, Any?> {
        val snapshot = readUiSnapshot()
        return formatAppStateUiMap(
            snapshot = snapshot,
            appInForeground = platform.currentActivity() != null,
            debug = _debugSettings.value,
            debugEventCount = debugRecorder.count,
            hasLastCrash = platform.crashLog.hasLastCrash(),
            upload = _debugUploadState.value,
        ) + ("jankStats" to jankStatsTracker.snapshot().toMap())
    }

    private suspend fun buildLiveAppStateUiMap(): Map<String, Any?> {
        val base = buildAppStateUiMap()
        if (platform.currentActivity() == null) {
            return base +
                mapOf(
                    "imeVisible" to false,
                    "imeHeightPx" to 0,
                    "focusedNode" to null,
                )
        }
        val uiSnap = runCatchingCancellable { uiDriver.snapshot() }.getOrNull()
        val focused = uiSnap?.allNodes(allWindows = false)?.firstOrNull { it.focused }
        val focusedSummary = focused?.let { node ->
            buildMap<String, Any?> {
                put("id", node.id)
                node.tag?.let { put("tag", it) }
                node.kind?.let { put("kind", it) }
            }
        }
        return base +
            mapOf(
                "imeVisible" to (uiSnap?.header?.ime?.visible ?: false),
                "imeHeightPx" to (uiSnap?.header?.ime?.heightPx ?: 0),
                "focusedNode" to focusedSummary,
            )
    }

    companion object {
        const val AUTO_UPLOAD_COOLDOWN_MS = 60_000L
        private const val CONTROL_NOTICE_INTERVAL_MS = 30_000L
        private const val NEVER_MS = Long.MIN_VALUE
    }
}

private inline fun <T> runCatchingCancellable(block: () -> T): Result<T> =
    runCatching(block).onFailure { err -> if (err is CancellationException) throw err }

private data class CpuDebugDumpParts(
    val dumpId: String,
    val connectionSummary: String,
    val workspaceStateJson: String,
    val eventsNdjson: String,
    val note: String?,
)

private suspend fun buildDebugDumpPayload(
    platform: DebugPlatform,
    cfg: DebugSharingSettings,
    repo: AgentsTermRepository,
    debugRecorder: DebugRecorder,
    jankStatsTracker: JankStatsTracker,
    appVersionLabel: String,
    createdAtMs: Long,
    note: String? = null,
    screenshotBase64: String? = null,
    readPtyTelemetry: () -> Map<String, PtySessionTelemetry> = { emptyMap() },
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
): DebugDumpUploadRequest = coroutineScope {
    val logcatDeferred =
        if (cfg.includeLogcat) {
            async(ioDispatcher) {
                runCatchingCancellable { platform.collectLogcat(maxLines = 400) }.getOrNull()
            }
        } else {
            null
        }
    val rawCrashDeferred =
        async(ioDispatcher) {
            runCatchingCancellable { platform.crashLog.readLastCrash() }.getOrNull()
        }
    val cpuPartsDeferred =
        async(defaultDispatcher) {
            val jankSnapshot = jankStatsTracker.snapshot()
            if (jankSnapshot.totalFrames > 0L) {
                debugRecorder.record(
                    category = "perf",
                    event = "jank_summary",
                    detail = jankSnapshot.summaryLine(),
                    payload = toJsonText(jankSnapshot.toMap()),
                )
            }
            val wsState = repo.snapshotStateWithPendingDeltas()
            val connectionSummary =
                if (wsState.config.isValid) {
                    "${wsState.config.host}:${wsState.config.port} (${wsState.connectionState.name})"
                } else {
                    "unconfigured (${wsState.connectionState.name})"
                }
            CpuDebugDumpParts(
                dumpId = generateDebugDumpId(),
                connectionSummary = connectionSummary,
                workspaceStateJson =
                    buildSanitizedWorkspaceJson(wsState, ptySessions = readPtyTelemetry()),
                eventsNdjson = debugRecorder.toNdjson(),
                note = note?.trim()?.takeIf { it.isNotEmpty() }?.let(::sanitizeDebugText),
            )
        }
    val lastCrashDeferred =
        async(defaultDispatcher) { rawCrashDeferred.await()?.let(::sanitizeDebugText) }

    val cpuParts = cpuPartsDeferred.await()
    DebugDumpUploadRequest(
        dumpId = cpuParts.dumpId,
        createdAt = createdAtMs,
        note = cpuParts.note,
        appVersion = appVersionLabel,
        deviceInfo = platform.deviceInfoSummary,
        connectionSummary = cpuParts.connectionSummary,
        workspaceStateJson = cpuParts.workspaceStateJson,
        eventsNdjson = cpuParts.eventsNdjson,
        logcat = logcatDeferred?.await(),
        lastCrash = lastCrashDeferred.await(),
        screenshotPngBase64 = if (cfg.includeScreenshot) screenshotBase64 else null,
    )
}

private fun formatAppStateUiMap(
    snapshot: DebugUiSnapshot,
    appInForeground: Boolean,
    debug: DebugSharingSettings,
    debugEventCount: Int,
    hasLastCrash: Boolean,
    upload: DebugDumpUploadState,
): Map<String, Any?> =
    mapOf(
        "screen" to snapshot.screen,
        "activeModal" to snapshot.activeModal,
        "drawerOpen" to snapshot.drawerOpen,
        "theme" to snapshot.themeKey,
        "appInForeground" to appInForeground,
        "isTestingConnection" to snapshot.isTestingConnection,
        "hasPendingPairing" to snapshot.hasPendingPairing,
        "bootstrap" to
            mapOf(
                "phase" to snapshot.bootstrap.phase.name,
                "isRunning" to snapshot.bootstrap.isRunning,
                "errorMessage" to snapshot.bootstrap.errorMessage?.let { sanitizeDebugText(it) },
                "isHostKeyMismatch" to snapshot.bootstrap.isHostKeyMismatch,
                "hasPendingHostKeyConfirmation" to
                    (snapshot.bootstrap.pendingHostKeyConfirmation != null),
                "recentLogs" to snapshot.bootstrap.logs.takeLast(20).map { sanitizeDebugText(it) },
            ),
        "debugSettings" to
            mapOf(
                "enabled" to debug.enabled,
                "includeScreenshot" to debug.includeScreenshot,
                "includeLogcat" to debug.includeLogcat,
                "autoUploadOnError" to debug.autoUploadOnError,
                "remoteInspectionEnabled" to debug.remoteInspectionEnabled,
                "remoteControlEnabled" to debug.remoteControlEnabled,
                "remoteRecordingEnabled" to debug.remoteRecordingEnabled,
            ),
        "debugEventCount" to debugEventCount,
        "hasLastCrash" to hasLastCrash,
        "lastDebugUpload" to
            mapOf(
                "isUploading" to upload.isUploading,
                "lastDumpId" to upload.lastDumpId,
                "lastRemoteDir" to upload.lastRemoteDir,
                "lastUploadedAt" to upload.lastUploadedAt,
                "lastError" to upload.lastError?.let { e -> sanitizeDebugText(e) },
            ),
    )

/** Platform-backed data for [AppStateReporter]; respects the user's debug sharing toggles. */
internal class ViewModelAppStateSources(
    private val platform: DebugPlatform,
    private val repo: AgentsTermRepository,
    private val readDebugSettings: () -> DebugSharingSettings,
    private val readUiState: () -> Map<String, Any?>,
    private val uploadDump:
        suspend (note: String?, screenshotBase64: String?) -> Result<DebugDumpUploadResponse>,
    private val readUiStateLive: suspend () -> Map<String, Any?> = { readUiState() },
    private val readPtyTelemetry: () -> Map<String, PtySessionTelemetry> = { emptyMap() },
    private val currentActivity: () -> Activity? = { platform.currentActivity() },
    private val captureScreenshot: suspend (Activity) -> String? = {
        platform.captureScreenshot(it)
    },
    private val showScreenshotToast: suspend (Activity) -> Unit = {
        platform.showScreenshotToast(it)
    },
) : AppStateSources {
    override fun uiState(): Map<String, Any?> = readUiState()

    override suspend fun uiStateLive(): Map<String, Any?> = readUiStateLive()

    override fun workspaceJson(): String =
        buildSanitizedWorkspaceJson(
            repo.snapshotStateWithPendingDeltas(),
            ptySessions = readPtyTelemetry(),
        )

    override suspend fun logcat(lines: Int): String {
        if (!readDebugSettings().includeLogcat) {
            throw AppStateCommandException(
                "Logcat sharing is turned off in the app (Settings > Debug sharing).",
            )
        }
        return platform.collectLogcat(maxLines = lines)
            ?: throw AppStateCommandException("Logcat is unavailable on this device.")
    }

    override fun lastCrash(): String? = platform.crashLog.readLastCrash()

    private suspend fun captureForegroundScreenshotAndNotify(activity: Activity): String? {
        val shot = captureScreenshot(activity) ?: return null
        showScreenshotToast(activity)
        return shot
    }

    override suspend fun screenshotPngBase64(): String {
        if (!readDebugSettings().includeScreenshot) {
            throw AppStateCommandException(
                "Screenshot sharing is turned off in the app (Settings > Debug sharing).",
            )
        }
        val activity =
            currentActivity()
                ?: throw AppStateCommandException(
                    "The app is in the background; screenshots need it on screen.",
                )
        return captureForegroundScreenshotAndNotify(activity)
            ?: throw AppStateCommandException("Screenshot capture failed.")
    }

    override suspend fun uploadDump(note: String?, includeScreenshot: Boolean): Map<String, Any?> {
        val shot =
            if (includeScreenshot && readDebugSettings().includeScreenshot) {
                currentActivity()?.let { captureForegroundScreenshotAndNotify(it) }
            } else {
                null
            }
        val resp =
            uploadDump(
                    note?.trim()?.takeIf { it.isNotEmpty() }
                        ?: "Requested by a VM agent (agents_term_app_cli dump)",
                    shot,
                )
                .getOrElse { err ->
                    throw AppStateCommandException(
                        "Dump upload failed: ${err.message ?: err::class.java.simpleName}",
                    )
                }
        return mapOf(
            "dumpId" to resp.dumpId,
            "remoteDir" to resp.remoteDir,
            "latestSymlink" to resp.latestSymlink,
            "files" to resp.files,
            "includedScreenshot" to (shot != null),
        )
    }
}
