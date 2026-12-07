package com.appevol.agentsterm.debug

import android.app.Activity
import com.appevol.agentsterm.artifacts.ArtifactPreviewCommands
import com.appevol.agentsterm.connect.BootstrapUiState
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.DebugDumpUploadRequest
import com.appevol.agentsterm.data.DebugDumpUploadResponse
import com.appevol.agentsterm.data.DebugEvent
import com.appevol.agentsterm.data.WorkspaceState
import com.appevol.agentsterm.storage.AppSettings
import com.appevol.agentsterm.sync.AgentsTermRepository
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Point-in-time UI/navigation metadata exposed to remote `state` inspection commands. */
data class DebugUiSnapshot(
    val screen: String,
    val themeKey: String,
    val isTestingConnection: Boolean,
    val hasPendingPairing: Boolean,
    val bootstrap: BootstrapUiState,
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
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lastAutoUploadMs = AtomicLong(NEVER_MS)
    private val lastControlNoticeMs = AtomicLong(NEVER_MS)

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

    private val appStateReporter =
        AppStateReporter(
            recorder = debugRecorder,
            sources =
                ViewModelAppStateSources(
                    platform = platform,
                    repo = repo,
                    readDebugSettings = { _debugSettings.value },
                    readUiState = { buildAppStateUiMap() },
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
                    driver = platform.createUiDriver(),
                    onControl = { notifyRemoteControl() },
                ),
            isControlEnabled = { _debugSettings.value.remoteControlActive },
            recording =
                ScreenRecordingCommands(
                    recorder = platform.recording.createRecorder(),
                    encodeBase64 = platform::encodeBase64,
                ),
            isRecordingEnabled = { _debugSettings.value.remoteRecordingActive },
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
        _hasLastCrash.value = platform.crashLog.hasLastCrash()
        debugRecorder.setChangeListener { count, revision ->
            _debugEventCount.value = count
            _debugEventRevision.update { current -> maxOf(current, revision) }
        }
        debugRecorder.record(
            category = "lifecycle",
            event = "app_init",
            detail = "AgentsTerm $appVersionLabel started; crashLog=${_hasLastCrash.value}",
        )
    }

    fun refreshForSettings(screenshotBase64: String?, alreadyOnSettings: Boolean) {
        _hasLastCrash.value = platform.crashLog.hasLastCrash()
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
        if (!updated.remoteRecordingActive) {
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
        debugRecorder.clear()
        platform.crashLog.clearLastCrash()
        platform.clearExportedDebugBundles()
        _hasLastCrash.value = false
    }

    fun recentDebugEvents(limit: Int = 30): List<DebugEvent> =
        debugRecorder.snapshot().takeLast(limit).reversed()

    fun uploadDebugDumpToVm(
        note: String? = null,
        screenshotBase64: String? = null,
        onComplete: ((Result<DebugDumpUploadResponse>) -> Unit)? = null,
    ) {
        if (_debugUploadState.value.isUploading) return
        scope.launch {
            val result = performDebugDumpUpload(note = note, screenshotBase64 = screenshotBase64)
            onComplete?.invoke(result)
        }
    }

    suspend fun createOfflineDebugZip(
        note: String? = null,
        screenshotBase64: String? = null,
    ): Result<File> = runCatching {
        val payload = buildDebugDumpRequest(note = note, screenshotBase64 = screenshotBase64)
        platform.exportDebugBundleZip(payload)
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
        platform.recording.discardFinished()
    }

    private suspend fun buildDebugDumpRequest(
        note: String?,
        screenshotBase64: String?,
    ): DebugDumpUploadRequest {
        val jankSnapshot = jankStatsTracker.snapshot()
        if (jankSnapshot.totalFrames > 0L) {
            debugRecorder.record(
                category = "perf",
                event = "jank_summary",
                detail = jankSnapshot.summaryLine(),
                payload = toJsonText(jankSnapshot.toMap()),
            )
        }
        return buildDebugDumpPayload(
            platform = platform,
            cfg = _debugSettings.value,
            wsState = repo.snapshotStateWithPendingDeltas(),
            debugRecorder = debugRecorder,
            appVersionLabel = appVersionLabel,
            createdAtMs = clockMs(),
            note = note,
            screenshotBase64 = screenshotBase64,
        )
    }

    /**
     * Builds and uploads a dump, updating [debugUploadState]. Shared by the UI and app state
     * reporter.
     */
    private suspend fun performDebugDumpUpload(
        note: String?,
        screenshotBase64: String?,
    ): Result<DebugDumpUploadResponse> {
        _debugUploadState.update { it.copy(isUploading = true, lastError = null) }
        val result = runCatching {
            val payload = buildDebugDumpRequest(note = note, screenshotBase64 = screenshotBase64)
            repo.uploadDebugDump(payload).getOrThrow()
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
        return result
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

    companion object {
        const val AUTO_UPLOAD_COOLDOWN_MS = 60_000L
        private const val CONTROL_NOTICE_INTERVAL_MS = 30_000L
        private const val NEVER_MS = Long.MIN_VALUE
    }
}

private suspend fun buildDebugDumpPayload(
    platform: DebugPlatform,
    cfg: DebugSharingSettings,
    wsState: WorkspaceState,
    debugRecorder: DebugRecorder,
    appVersionLabel: String,
    createdAtMs: Long,
    note: String? = null,
    screenshotBase64: String? = null,
): DebugDumpUploadRequest {
    val logcat = if (cfg.includeLogcat) platform.collectLogcat(maxLines = 400) else null
    val lastCrash = platform.crashLog.readLastCrash()?.let(::sanitizeDebugText)
    val connectionSummary =
        if (wsState.config.isValid) {
            "${wsState.config.host}:${wsState.config.port} (${wsState.connectionState.name})"
        } else {
            "unconfigured (${wsState.connectionState.name})"
        }
    return DebugDumpUploadRequest(
        dumpId = generateDebugDumpId(),
        createdAt = createdAtMs,
        note = note?.trim()?.takeIf { it.isNotEmpty() }?.let(::sanitizeDebugText),
        appVersion = appVersionLabel,
        deviceInfo = platform.deviceInfoSummary,
        connectionSummary = connectionSummary,
        workspaceStateJson = buildSanitizedWorkspaceJson(wsState),
        eventsNdjson = debugRecorder.toNdjson(),
        logcat = logcat,
        lastCrash = lastCrash,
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
    private val currentActivity: () -> Activity? = { platform.currentActivity() },
    private val captureScreenshot: suspend (Activity) -> String? = {
        platform.captureScreenshot(it)
    },
    private val showScreenshotToast: suspend (Activity) -> Unit = {
        platform.showScreenshotToast(it)
    },
) : AppStateSources {
    override fun uiState(): Map<String, Any?> = readUiState()

    override fun workspaceJson(): String =
        buildSanitizedWorkspaceJson(repo.snapshotStateWithPendingDeltas())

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
