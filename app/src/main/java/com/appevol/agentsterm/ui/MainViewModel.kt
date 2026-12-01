package com.appevol.agentsterm.ui

import android.app.Application
import android.util.Base64
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.appevol.agentsterm.BuildConfig
import com.appevol.agentsterm.R
import com.appevol.agentsterm.data.AgentsTermApiClient
import com.appevol.agentsterm.data.AgentsTermRepository
import com.appevol.agentsterm.data.AndroidArtifactPreviewRenderer
import com.appevol.agentsterm.data.AndroidScreenRecorder
import com.appevol.agentsterm.data.AndroidUiDriver
import com.appevol.agentsterm.data.AppStateCommandException
import com.appevol.agentsterm.data.AppStateReporter
import com.appevol.agentsterm.data.AppStateSources
import com.appevol.agentsterm.data.AppThemeId
import com.appevol.agentsterm.data.AppUiController
import com.appevol.agentsterm.data.ArtifactPreviewCommands
import com.appevol.agentsterm.data.AttachmentImageStore
import com.appevol.agentsterm.data.BootstrapPhase
import com.appevol.agentsterm.data.BootstrapUiState
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.CrashLogStore
import com.appevol.agentsterm.data.CreateTabRequest
import com.appevol.agentsterm.data.DebugDumpUploadRequest
import com.appevol.agentsterm.data.DebugDumpUploadResponse
import com.appevol.agentsterm.data.DebugDumpUploadState
import com.appevol.agentsterm.data.DebugEvent
import com.appevol.agentsterm.data.DebugRecorder
import com.appevol.agentsterm.data.DebugSharingSettings
import com.appevol.agentsterm.data.ForegroundActivityTracker
import com.appevol.agentsterm.data.FsListResponse
import com.appevol.agentsterm.data.GitHubAppReleaseFetcher
import com.appevol.agentsterm.data.HostKeyMismatchException
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.HtmlArtifactController
import com.appevol.agentsterm.data.JankStatsTracker
import com.appevol.agentsterm.data.PtyTheme
import com.appevol.agentsterm.data.ScreenRecordingCommands
import com.appevol.agentsterm.data.ScreenRecordingService
import com.appevol.agentsterm.data.SettingsStore
import com.appevol.agentsterm.data.SshBootstrapClient
import com.appevol.agentsterm.data.SshBootstrapConfig
import com.appevol.agentsterm.data.SshProfile
import com.appevol.agentsterm.data.SshSetupAutofill
import com.appevol.agentsterm.data.UpdateTabRequest
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.data.WorkspaceState
import com.appevol.agentsterm.data.buildDeviceInfoSummary
import com.appevol.agentsterm.data.buildSanitizedWorkspaceJson
import com.appevol.agentsterm.data.captureWindowScreenshotBase64
import com.appevol.agentsterm.data.cleanHost
import com.appevol.agentsterm.data.collectAppLogcat
import com.appevol.agentsterm.data.exportDebugBundleZip
import com.appevol.agentsterm.data.generateDebugDumpId
import com.appevol.agentsterm.data.isDifferentVmHost
import com.appevol.agentsterm.data.parseSshSetupUri
import com.appevol.agentsterm.data.sanitizeDebugText
import com.appevol.agentsterm.data.toJsonText
import com.appevol.agentsterm.skills.SkillController
import com.appevol.agentsterm.terminal.OkHttpPtySocketClient
import com.appevol.agentsterm.terminal.PtySessionManager
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val settings = SettingsStore(application)
    val debugRecorder = DebugRecorder()
    val jankStatsTracker = JankStatsTracker(debugRecorder = debugRecorder)

    private val lastAutoUploadMs = AtomicLong(0L)
    private val lastControlNoticeMs = AtomicLong(0L)

    private val api = AgentsTermApiClient(debugRecorder)
    internal val repo =
        AgentsTermRepository(
            api = api,
            settings = settings,
            debugRecorder = debugRecorder,
            onOperationalError = { reason -> maybeTriggerAutoUpload(reason) },
        )
    private val sshClient = SshBootstrapClient(settings, debugRecorder)

    val state: StateFlow<WorkspaceState> = repo.state

    /**
     * Workspace chrome state (tabs, connection, banners, finished flags) without `messagesByTab`,
     * so streaming text deltas do not recompose the top bar, quick tab strip, or drawer.
     */
    val chromeState: StateFlow<WorkspaceChromeState> =
        repo.state
            .map { it.toChromeState() }
            .distinctUntilChanged()
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.Eagerly,
                initialValue = repo.state.value.toChromeState(),
            )

    /** Messages for the currently selected tab only; background-tab updates do not emit here. */
    val activeMessages: StateFlow<List<ChatMessage>> =
        repo.state
            .map { it.activeMessages }
            .distinctUntilChanged()
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.Eagerly,
                initialValue = repo.state.value.activeMessages,
            )

    /**
     * HTML artifacts for the currently selected tab only (including any not linked to a message).
     */
    val activeArtifacts: StateFlow<List<HtmlArtifact>> =
        repo.state
            .map { it.activeArtifacts }
            .distinctUntilChanged()
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.Eagerly,
                initialValue = repo.state.value.activeArtifacts,
            )

    private val _route =
        MutableStateFlow<AppRoute>(
            if (settings.loadConnection().isValid) AppRoute.Workspace else AppRoute.Connect(),
        )
    internal val mutableRoute: MutableStateFlow<AppRoute>
        get() = _route

    val route: StateFlow<AppRoute> = _route.asStateFlow()

    private val _isTestingConnection = MutableStateFlow(false)
    val isTestingConnection: StateFlow<Boolean> = _isTestingConnection.asStateFlow()

    private val _pendingPairingConfig = MutableStateFlow<ConnectionConfig?>(null)
    val pendingPairingConfig: StateFlow<ConnectionConfig?> = _pendingPairingConfig.asStateFlow()

    private val _pendingSshAutofill = MutableStateFlow<SshSetupAutofill?>(null)
    val pendingSshAutofill: StateFlow<SshSetupAutofill?> = _pendingSshAutofill.asStateFlow()

    private val _sshProfile = MutableStateFlow(settings.loadSshProfile())
    val sshProfile: StateFlow<SshProfile> = _sshProfile.asStateFlow()

    private val _bootstrapState = MutableStateFlow(BootstrapUiState())
    val bootstrapState: StateFlow<BootstrapUiState> = _bootstrapState.asStateFlow()

    private val _debugSettings = MutableStateFlow(settings.loadDebugSharingSettings())
    val debugSettings: StateFlow<DebugSharingSettings> = _debugSettings.asStateFlow()

    private val _ptyTheme = MutableStateFlow(settings.loadPtyTheme())
    val ptyTheme = _ptyTheme.asStateFlow()

    private val _appTheme = MutableStateFlow(settings.loadAppTheme())
    val appTheme: StateFlow<AppThemeId> = _appTheme.asStateFlow()

    private val _debugUploadState = MutableStateFlow(settings.loadLastDebugUpload())
    val debugUploadState: StateFlow<DebugDumpUploadState> = _debugUploadState.asStateFlow()

    private val _debugEventCount = MutableStateFlow(0)
    val debugEventCount: StateFlow<Int> = _debugEventCount.asStateFlow()

    private val _hasLastCrash = MutableStateFlow(false)
    val hasLastCrash: StateFlow<Boolean> = _hasLastCrash.asStateFlow()

    private val _isRefreshingModels = MutableStateFlow(false)
    val isRefreshingModels: StateFlow<Boolean> = _isRefreshingModels.asStateFlow()

    val usageController = AgentUsageController(repo = repo, scope = viewModelScope)
    val newTabController = NewTabController(repo = repo, scope = viewModelScope)
    val daemonUpdateController =
        DaemonUpdateController(api, repo, sshClient, debugRecorder, viewModelScope)
    val appUpdateController =
        AppUpdateController(
            fetcher =
                GitHubAppReleaseFetcher(
                    client = GitHubAppReleaseFetcher.defaultClient(api.httpClient),
                    debugRecorder = debugRecorder,
                ),
            prefs = settings,
            scope = viewModelScope,
        )
    val ptySessions =
        PtySessionManager(
            socketClient = OkHttpPtySocketClient.fromBaseClient(api.httpClient),
            debugRecorder = debugRecorder,
        )
    val createTabError: StateFlow<String?> = newTabController.error
    val isCreatingTab: StateFlow<Boolean> = newTabController.isCreating

    /** Images of sent messages, for the transcript, and images attached to unsent messages. */
    val attachmentImages =
        AttachmentImageStore(application.cacheDir) { tabId, attachmentId ->
            runCatching { api.downloadAttachment(state.value.config, tabId, attachmentId) }
        }

    /** Cached HTML artifact payloads and Secret Gist publishing for in-app preview & sharing. */
    val artifacts =
        HtmlArtifactController(
            cacheDir = application.cacheDir,
            api = api,
            readConfig = { state.value.config },
            onArtifactUpdated = { tabId, artifact -> repo.applyArtifactUpdate(tabId, artifact) },
            debugRecorder = debugRecorder,
        )
    val attachments =
        attachmentControllerFor(application, viewModelScope, attachmentImages, repo::showBanner) {
            tabId,
            bytes,
            mimeType ->
            runCatching { api.uploadAttachment(state.value.config, tabId, bytes, mimeType) }
        }
    val skills =
        SkillController(
            onLimitReached = { max -> repo.showBanner("A message can have at most $max skills") },
        )
    private val _isRefreshingClosedTabs = MutableStateFlow(false)
    val isRefreshingClosedTabs: StateFlow<Boolean> = _isRefreshingClosedTabs.asStateFlow()

    private val _revivingTabId = MutableStateFlow<String?>(null)
    val revivingTabId: StateFlow<String?> = _revivingTabId.asStateFlow()

    private var bootstrapJob: Job? = null

    private val appVersionLabel =
        "${BuildConfig.VERSION_NAME} (code=${BuildConfig.VERSION_CODE}, debug=${BuildConfig.DEBUG})"

    private val appStateReporter =
        AppStateReporter(
            recorder = debugRecorder,
            sources =
                ViewModelAppStateSources(
                    app = application,
                    repo = repo,
                    readDebugSettings = { _debugSettings.value },
                    readUiState = { buildAppStateUiMap() },
                    uploadDump = { note, shot ->
                        performDebugDumpUpload(note = note, screenshotBase64 = shot)
                    },
                ),
            isEnabled = { _debugSettings.value.remoteInspectionActive },
            appVersion = appVersionLabel,
            device = buildDeviceInfoSummary(),
            ui =
                AppUiController(
                    driver = AndroidUiDriver(activity = { ForegroundActivityTracker.current() }),
                    onControl = { notifyRemoteControl() },
                ),
            isControlEnabled = { _debugSettings.value.remoteControlActive },
            recording =
                ScreenRecordingCommands(
                    recorder =
                        AndroidScreenRecorder(
                            context = application,
                            activity = { ForegroundActivityTracker.current() },
                        ),
                    encodeBase64 = { Base64.encodeToString(it, Base64.NO_WRAP) },
                ),
            isRecordingEnabled = { _debugSettings.value.remoteRecordingActive },
            artifactPreview =
                ArtifactPreviewCommands(
                    renderer =
                        AndroidArtifactPreviewRenderer(
                            activity = { ForegroundActivityTracker.current() },
                            daemonHost = { repo.state.value.config.host },
                        ),
                    encodeBase64 = { Base64.encodeToString(it, Base64.NO_WRAP) },
                ),
        )

    init {
        repo.appStateHandler = appStateReporter
        latestDebugRecorder = debugRecorder
        CrashLogStore.install(application)
        _hasLastCrash.value = CrashLogStore.hasLastCrash(application)
        debugRecorder.setCountListener { count -> _debugEventCount.value = count }
        debugRecorder.record(
            category = "lifecycle",
            event = "app_init",
            detail =
                "AgentsTerm ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) started; crashLog=${_hasLastCrash.value}",
        )
        repo.initializeAutoConnect()
        ptySessions.observeWorkspace(viewModelScope, repo.state)
        appUpdateController.checkIfDue()
    }

    fun onForegroundChanged(inForeground: Boolean) {
        ptySessions.onForegroundChanged(inForeground)
        if (inForeground) {
            debugRecorder.record("lifecycle", "on_foreground", "App resumed to foreground")
            repo.ensureConnectedOnForeground()
            appUpdateController.checkIfDue()
        } else {
            debugRecorder.record("lifecycle", "on_background", "App moved to background")
            repo.onBackground()
        }
    }

    override fun onCleared() {
        ptySessions.closeAll()
        repo.disconnect()
        super.onCleared()
    }

    fun handleIncomingPairingUri(uri: String) {
        val sshAutofill = parseSshSetupUri(uri)
        if (sshAutofill != null) {
            debugRecorder.record(
                category = "ui",
                event = "ssh_setup_uri_received",
                detail =
                    "Parsed SSH setup URI for ${sshAutofill.username ?: "(no-user)"}@${sshAutofill.host}",
            )
            _pendingSshAutofill.value = sshAutofill
            _route.update { it.openConnect(preferSsh = true) }
            return
        }
        val parsed = ConnectionConfig.parsePairingUri(uri) ?: return
        debugRecorder.record(
            "ui",
            "pairing_uri_received",
            "Parsed pairing URI for ${parsed.host}:${parsed.port}",
        )
        // Links can come from any web page, QR code or app, so only pre-fill the Connect screen:
        // nothing is saved and no connection is made until the user taps Connect.
        _pendingPairingConfig.value = parsed
        _route.update { it.openConnect(preferSsh = false) }
    }

    fun clearPendingPairingConfig() {
        _pendingPairingConfig.value = null
    }

    fun clearPendingSshAutofill() {
        _pendingSshAutofill.value = null
    }

    fun openConnectionSettings(preferSsh: Boolean = false) {
        _sshProfile.value = settings.loadSshProfile()
        _route.update { it.openConnect(preferSsh = preferSsh) }
    }

    fun openDaemonUpdate() = daemonUpdateController.startUpdateForCurrentDaemon()

    fun closeConnectionSettingsIfConfigured() {
        if (state.value.config.isValid) {
            _route.update { it.closeConnect() }
        }
    }

    fun openAppSettings() {
        _hasLastCrash.value = CrashLogStore.hasLastCrash(getApplication())
        _debugEventCount.value = debugRecorder.count
        _route.update { it.openSettings() }
    }

    fun closeAppSettings() {
        _route.update { it.closeSettings() }
    }

    fun setPtyTheme(theme: PtyTheme) {
        settings.savePtyTheme(theme)
        _ptyTheme.value = theme
    }

    fun setAppTheme(theme: AppThemeId) {
        if (_appTheme.value == theme) return
        _appTheme.value = theme
        settings.saveAppTheme(theme)
        debugRecorder.record(
            category = "ui",
            event = "app_theme_changed",
            detail = theme.storageKey,
        )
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
                "enabled=${updated.enabled} screenshot=${updated.includeScreenshot} logcat=${updated.includeLogcat} " +
                    "autoUpload=${updated.autoUploadOnError} remoteInspection=${updated.remoteInspectionEnabled} " +
                    "remoteControl=${updated.remoteControlEnabled} remoteRecording=${updated.remoteRecordingEnabled}",
        )
        if (
            previous.remoteInspectionActive != updated.remoteInspectionActive ||
                previous.remoteControlActive != updated.remoteControlActive ||
                previous.remoteRecordingActive != updated.remoteRecordingActive
        ) {
            repo.sendAppHello()
        }
        if (!updated.remoteRecordingActive) ScreenRecordingService.stopRunning("recording_disabled")
    }

    /**
     * Debug sharing grants are stored for the app, not per VM. Turn them off before connecting to a
     * different host so they are never announced to a VM the user did not grant them to.
     */
    private fun revokeRemoteDebugAccessIfVmChanged(next: ConnectionConfig) {
        if (!isDifferentVmHost(settings.loadConnection().host, next.host)) return
        if (_debugSettings.value == _debugSettings.value.revokedForNewVm()) return
        updateDebugSettings { it.revokedForNewVm() }
    }

    fun clearDebugLogs() {
        debugRecorder.clear()
        CrashLogStore.clearLastCrash(getApplication())
        _hasLastCrash.value = false
    }

    fun recentDebugEvents(limit: Int = 30): List<DebugEvent> =
        debugRecorder.snapshot().takeLast(limit).reversed()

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
            app = getApplication(),
            cfg = _debugSettings.value,
            wsState = repo.snapshotStateWithPendingDeltas(),
            debugRecorder = debugRecorder,
            appVersionLabel = appVersionLabel,
            note = note,
            screenshotBase64 = screenshotBase64,
        )
    }

    fun uploadDebugDumpToVm(
        note: String? = null,
        screenshotBase64: String? = null,
        onComplete: ((Result<DebugDumpUploadResponse>) -> Unit)? = null,
    ) {
        if (_debugUploadState.value.isUploading) return
        viewModelScope.launch {
            val result = performDebugDumpUpload(note = note, screenshotBase64 = screenshotBase64)
            onComplete?.invoke(result)
        }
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
                val now = System.currentTimeMillis()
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
        val now = System.currentTimeMillis()
        val prev = lastControlNoticeMs.get()
        if (
            now - prev < CONTROL_NOTICE_INTERVAL_MS || !lastControlNoticeMs.compareAndSet(prev, now)
        )
            return
        val activity = ForegroundActivityTracker.current() ?: return
        viewModelScope.launch(Dispatchers.Main) {
            Toast.makeText(activity, R.string.app_state_control_toast, Toast.LENGTH_SHORT).show()
        }
    }

    private fun buildAppStateUiMap(): Map<String, Any?> =
        formatAppStateUiMap(
            screen = _route.value.screenName,
            themeKey = _appTheme.value.storageKey,
            isTestingConnection = _isTestingConnection.value,
            hasPendingPairing = _pendingPairingConfig.value != null,
            bootstrap = _bootstrapState.value,
            debug = _debugSettings.value,
            debugEventCount = debugRecorder.count,
            hasLastCrash = CrashLogStore.hasLastCrash(getApplication()),
            upload = _debugUploadState.value,
        ) + ("jankStats" to jankStatsTracker.snapshot().toMap())

    suspend fun createOfflineDebugZip(
        note: String? = null,
        screenshotBase64: String? = null,
    ): Result<File> = runCatching {
        val payload = buildDebugDumpRequest(note = note, screenshotBase64 = screenshotBase64)
        exportDebugBundleZip(getApplication(), payload)
    }

    private fun maybeTriggerAutoUpload(reason: String) {
        val cfg = _debugSettings.value
        if (!cfg.enabled || !cfg.autoUploadOnError) return
        if (state.value.connectionState != ConnectionState.CONNECTED) return
        val now = System.currentTimeMillis()
        val prev = lastAutoUploadMs.get()
        if (now - prev < AUTO_UPLOAD_COOLDOWN_MS) return
        if (!lastAutoUploadMs.compareAndSet(prev, now)) return
        uploadDebugDumpToVm(note = "Auto-captured on error: $reason", screenshotBase64 = null)
    }

    fun connectToVm(config: ConnectionConfig) {
        revokeRemoteDebugAccessIfVmChanged(config)
        viewModelScope.launch {
            _isTestingConnection.value = true
            val result = repo.testAndConnect(config)
            _isTestingConnection.value = false
            if (result.isSuccess) {
                _route.update { it.closeConnect() }
            }
        }
    }

    fun startSshBootstrap(config: SshBootstrapConfig) {
        bootstrapJob?.cancel()
        val nonSecretProfile =
            SshProfile(
                host = config.host.trim(),
                sshPort = config.sshPort,
                username = config.username.trim(),
                authMethod = config.authMethod,
                daemonPort = config.daemonPort,
                isBootstrapped = settings.isHostBootstrapped(config.host),
            )
        settings.saveSshProfile(nonSecretProfile)
        _sshProfile.value = nonSecretProfile

        _bootstrapState.value =
            BootstrapUiState(
                phase = BootstrapPhase.CONNECTING_SSH,
                logs = emptyList(),
            )

        bootstrapJob = viewModelScope.launch {
            try {
                val result =
                    sshClient.bootstrapVm(
                        config = config,
                        onPhase = { phase ->
                            _bootstrapState.update { it.copy(phase = phase) }
                        },
                        onHostFingerprint = { fp ->
                            _bootstrapState.update { it.copy(hostFingerprint = fp) }
                        },
                        onLog = { line ->
                            appendBootstrapLog(line)
                        },
                    )

                _bootstrapState.update {
                    it.copy(
                        phase = BootstrapPhase.VERIFYING_DAEMON,
                        detectedPairingUri = result.rawPairingUri,
                    )
                }

                // Retry connecting up to 3 times to give a newly started daemon a moment to bind
                var connected = false
                var lastErr: String? = null
                revokeRemoteDebugAccessIfVmChanged(result.connectionConfig)
                for (attempt in 1..3) {
                    val connRes = repo.testAndConnect(result.connectionConfig)
                    if (connRes.isSuccess) {
                        connected = true
                        break
                    }
                    lastErr = connRes.exceptionOrNull()?.message
                    if (attempt < 3) {
                        appendBootstrapLog(
                            "Waiting for daemon on ${result.connectionConfig.host}:${result.connectionConfig.port} (attempt $attempt/3)…",
                        )
                        delay(1500)
                    }
                }

                if (connected) {
                    settings.markHostBootstrapped(config.host)
                    _sshProfile.value = settings.loadSshProfile()
                    _bootstrapState.update {
                        it.copy(
                            phase = BootstrapPhase.SUCCEEDED,
                            errorMessage = null,
                        )
                    }
                    _route.update { it.closeConnect() }
                } else {
                    _bootstrapState.update {
                        it.copy(
                            phase = BootstrapPhase.ERROR,
                            errorMessage =
                                "VM bootstrap finished, but could not reach ${result.connectionConfig.httpBaseUrl()}: ${lastErr ?: "connection refused"}. Verify Tailscale is active on your phone.",
                        )
                    }
                }
            } catch (_: CancellationException) {
                appendBootstrapLog("Bootstrap cancelled.")
                _bootstrapState.update {
                    it.copy(
                        phase = BootstrapPhase.IDLE,
                        errorMessage = null,
                    )
                }
            } catch (mismatch: HostKeyMismatchException) {
                _bootstrapState.update {
                    it.copy(
                        phase = BootstrapPhase.ERROR,
                        errorMessage = mismatch.message,
                        isHostKeyMismatch = true,
                    )
                }
            } catch (err: Throwable) {
                _bootstrapState.update {
                    it.copy(
                        phase = BootstrapPhase.ERROR,
                        errorMessage = err.message ?: "SSH bootstrap failed",
                        isHostKeyMismatch = false,
                    )
                }
            }
        }
    }

    fun cancelSshBootstrap() {
        bootstrapJob?.cancel()
        bootstrapJob = null
    }

    fun trustChangedHostKeyAndRetry(config: SshBootstrapConfig) {
        settings.clearTrustedHostFingerprint(cleanHost(config.host), config.sshPort)
        startSshBootstrap(config)
    }

    private fun appendBootstrapLog(line: String) {
        debugRecorder.record("ssh", "bootstrap_log", line)
        _bootstrapState.update { cur ->
            cur.copy(logs = (cur.logs + line).takeLast(MAX_BOOTSTRAP_LOG_LINES))
        }
    }

    fun reconnectNow() {
        debugRecorder.record("ui", "reconnect_now", "User tapped Reconnect")
        repo.connect()
    }

    fun selectTab(tabId: String) = repo.selectTab(tabId)

    fun renameTab(tabId: String, newTitle: String) {
        viewModelScope.launch { repo.updateTab(tabId, UpdateTabRequest(title = newTitle)) }
    }

    fun updatePermissionMode(tabId: String, mode: String) {
        viewModelScope.launch { repo.updateTab(tabId, UpdateTabRequest(permissionMode = mode)) }
    }

    fun updateTabModel(
        tabId: String,
        model: String?,
        onUpdated: ((com.appevol.agentsterm.data.TabRecord) -> Unit)? = null,
    ) {
        viewModelScope.launch {
            repo.updateTabModel(tabId, model).onSuccess { onUpdated?.invoke(it) }
        }
    }

    fun updateTabSystemPrompt(
        tabId: String,
        systemPrompt: String?,
        onUpdated: ((com.appevol.agentsterm.data.TabRecord) -> Unit)? = null,
    ) {
        viewModelScope.launch {
            repo.updateTabSystemPrompt(tabId, systemPrompt).onSuccess { onUpdated?.invoke(it) }
        }
    }

    fun refreshModelsForAgent(agent: String, forceRefresh: Boolean = false) {
        if (agent == "shell") return
        viewModelScope.launch {
            _isRefreshingModels.value = true
            try {
                repo.refreshAgentModels(agent, forceRefresh = forceRefresh)
            } finally {
                _isRefreshingModels.value = false
            }
        }
    }

    fun deleteTab(
        tabId: String,
        onDeleted: ((com.appevol.agentsterm.data.TabRecord?) -> Unit)? = null,
    ) {
        viewModelScope.launch {
            repo.deleteTab(tabId).onSuccess { archived ->
                ptySessions.remove(tabId)
                skills.clear(tabId)
                onDeleted?.invoke(archived)
            }
        }
    }

    fun refreshClosedTabs() {
        viewModelScope.launch {
            _isRefreshingClosedTabs.value = true
            try {
                repo.refreshClosedTabs()
            } finally {
                _isRefreshingClosedTabs.value = false
            }
        }
    }

    fun reviveClosedTab(
        tabId: String,
        onRevived: ((com.appevol.agentsterm.data.TabRecord) -> Unit)? = null,
    ) {
        if (_revivingTabId.value != null) return
        viewModelScope.launch {
            _revivingTabId.value = tabId
            try {
                repo.reviveClosedTab(tabId).onSuccess { onRevived?.invoke(it) }
            } finally {
                _revivingTabId.value = null
            }
        }
    }

    fun updateTabStatus(
        tabId: String,
        status: String,
        onUpdated: ((com.appevol.agentsterm.data.TabRecord) -> Unit)? = null,
    ) {
        viewModelScope.launch {
            repo.updateTabStatus(tabId, status).onSuccess { onUpdated?.invoke(it) }
        }
    }

    fun closeFinishedTabs(
        onClosed: ((List<com.appevol.agentsterm.data.TabRecord>) -> Unit)? = null,
    ) {
        val finishedIds = state.value.finishedTabIds.toList()
        if (finishedIds.isEmpty()) return
        viewModelScope.launch {
            val archived = mutableListOf<com.appevol.agentsterm.data.TabRecord>()
            for (tabId in finishedIds) {
                repo.deleteTab(tabId).onSuccess { closedTab ->
                    if (closedTab != null) {
                        archived += closedTab
                    }
                }
            }
            if (archived.isNotEmpty()) {
                onClosed?.invoke(archived)
            }
        }
    }

    fun sendMessage(text: String, overridePermissionMode: String? = null) {
        val currentState = state.value
        val tabId = currentState.activeTab?.id ?: return
        val attachmentIds = attachments.takeReady(tabId).map { it.id }
        if (text.isBlank() && attachmentIds.isEmpty()) return
        val activeSkills = skills.takeActivePayloads(tabId, currentState.serverInfo)
        viewModelScope.launch {
            repo.sendMessage(tabId, text, overridePermissionMode, attachmentIds, activeSkills)
        }
    }

    fun sendShellStdin(data: String? = null, eof: Boolean = false) {
        val tab = state.value.activeTab ?: return
        if (tab.agent != "shell") return
        viewModelScope.launch { repo.sendStdin(tab.id, data = data, eof = eof) }
    }

    /** Sends the active tab's last prompt again, optionally with a different permission mode. */
    fun retryLastUserPrompt(overridePermissionMode: String? = null) {
        val currentState = state.value
        val activeTab = currentState.activeTab ?: return
        val lastUser = currentState.activeMessages.lastOrNull { it.role == "user" } ?: return
        val retrySkills = skills.resolveAvailablePayloads(lastUser.skills, currentState.serverInfo)
        viewModelScope.launch {
            repo.sendMessage(
                activeTab.id,
                lastUser.text,
                overridePermissionMode = overridePermissionMode,
                attachmentIds = lastUser.attachments.map { it.id },
                skills = retrySkills,
            )
        }
    }

    fun interruptActiveTab(processQueue: Boolean = false, text: String? = null) {
        val currentState = state.value
        val tabId = currentState.activeTab?.id ?: return
        val attachmentIds =
            if (processQueue) attachments.takeReady(tabId).map { it.id } else emptyList()
        val hasMessage = processQueue && (!text.isNullOrBlank() || attachmentIds.isNotEmpty())
        val activeSkills =
            if (hasMessage) skills.takeActivePayloads(tabId, currentState.serverInfo)
            else emptyList()
        viewModelScope.launch {
            repo.interruptTab(
                tabId,
                processQueue,
                text,
                attachmentIds = attachmentIds,
                skills = activeSkills,
            )
        }
    }

    fun removeQueuedMessage(queuedId: String) {
        val tabId = state.value.activeTab?.id ?: return
        viewModelScope.launch {
            repo.removeQueuedMessage(tabId, queuedId)
        }
    }

    fun clearBanner() {
        repo.clearBanner()
    }

    companion object {
        private const val MAX_BOOTSTRAP_LOG_LINES = 400
        private const val AUTO_UPLOAD_COOLDOWN_MS = 60_000L
        private const val CONTROL_NOTICE_INTERVAL_MS = 30_000L

        @Volatile internal var latestDebugRecorder: DebugRecorder? = null
    }
}

/**
 * Coordinates directory browsing and tab creation state (including inline errors) for NewTabSheet.
 */
class NewTabController(
    private val repo: AgentsTermRepository,
    private val scope: CoroutineScope,
) {
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _isCreating = MutableStateFlow(false)
    val isCreating: StateFlow<Boolean> = _isCreating.asStateFlow()

    /** Opens a terminal tab that signs in to [tabId]'s agent. */
    fun openSignInTab(tabId: String) {
        scope.launch { repo.openSignInTab(tabId) }
    }

    fun clearError() {
        _error.value = null
    }

    suspend fun loadInitialDirectories(preferredPath: String?): Result<FsListResponse> =
        repo.loadInitialDirectories(preferredPath)

    suspend fun loadDirectories(path: String?): Result<FsListResponse> = repo.listDirectories(path)

    fun createTab(
        agent: String,
        cwd: String?,
        permissionMode: String,
        title: String?,
        model: String? = null,
        systemPrompt: String? = null,
        shellMode: String? = null,
        onCreated: () -> Unit = {},
    ) {
        if (_isCreating.value) return
        scope.launch {
            _isCreating.value = true
            _error.value = null
            try {
                val res =
                    repo.createTab(
                        CreateTabRequest(
                            agent = agent,
                            title = title?.takeIf { it.isNotBlank() },
                            cwd = cwd?.takeIf { it.isNotBlank() },
                            permissionMode = permissionMode,
                            model = model?.trim()?.takeIf { it.isNotEmpty() },
                            systemPrompt =
                                if (agent == "shell") null else systemPrompt?.trim().orEmpty(),
                            shellMode =
                                if (agent == "shell") shellMode?.trim()?.takeIf { it.isNotEmpty() }
                                else null,
                        ),
                    )
                res.onSuccess {
                        _error.value = null
                        onCreated()
                    }
                    .onFailure { err ->
                        _error.value = err.message ?: "Failed to create tab"
                    }
            } finally {
                _isCreating.value = false
            }
        }
    }
}

private suspend fun buildDebugDumpPayload(
    app: Application,
    cfg: DebugSharingSettings,
    wsState: WorkspaceState,
    debugRecorder: DebugRecorder,
    appVersionLabel: String,
    note: String? = null,
    screenshotBase64: String? = null,
): DebugDumpUploadRequest {
    val logcat = if (cfg.includeLogcat) collectAppLogcat(maxLines = 400) else null
    val lastCrash = CrashLogStore.readLastCrash(app)
    val connectionSummary =
        if (wsState.config.isValid) {
            "${wsState.config.host}:${wsState.config.port} (${wsState.connectionState.name})"
        } else {
            "unconfigured (${wsState.connectionState.name})"
        }
    return DebugDumpUploadRequest(
        dumpId = generateDebugDumpId(),
        createdAt = System.currentTimeMillis(),
        note = note?.trim()?.takeIf { it.isNotEmpty() },
        appVersion = appVersionLabel,
        deviceInfo = buildDeviceInfoSummary(),
        connectionSummary = connectionSummary,
        workspaceStateJson = buildSanitizedWorkspaceJson(wsState),
        eventsNdjson = debugRecorder.toNdjson(),
        logcat = logcat,
        lastCrash = lastCrash,
        screenshotPngBase64 = if (cfg.includeScreenshot) screenshotBase64 else null,
    )
}

private fun formatAppStateUiMap(
    screen: String = "workspace",
    themeKey: String = "",
    isTestingConnection: Boolean = false,
    hasPendingPairing: Boolean = false,
    bootstrap: BootstrapUiState = BootstrapUiState(),
    debug: DebugSharingSettings = DebugSharingSettings(),
    debugEventCount: Int = 0,
    hasLastCrash: Boolean = false,
    upload: DebugDumpUploadState = DebugDumpUploadState(),
): Map<String, Any?> =
    mapOf(
        "screen" to screen,
        "theme" to themeKey,
        "appInForeground" to (ForegroundActivityTracker.current() != null),
        "isTestingConnection" to isTestingConnection,
        "hasPendingPairing" to hasPendingPairing,
        "bootstrap" to
            mapOf(
                "phase" to bootstrap.phase.name,
                "isRunning" to bootstrap.isRunning,
                "errorMessage" to bootstrap.errorMessage?.let { sanitizeDebugText(it) },
                "isHostKeyMismatch" to bootstrap.isHostKeyMismatch,
                "recentLogs" to bootstrap.logs.takeLast(20).map { sanitizeDebugText(it) },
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

/** Android-backed data for [AppStateReporter]; respects the user's debug sharing toggles. */
private class ViewModelAppStateSources(
    private val app: Application,
    private val repo: AgentsTermRepository,
    private val readDebugSettings: () -> DebugSharingSettings,
    private val readUiState: () -> Map<String, Any?>,
    private val uploadDump:
        suspend (note: String?, screenshotBase64: String?) -> Result<DebugDumpUploadResponse>,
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
        return collectAppLogcat(maxLines = lines)
            ?: throw AppStateCommandException("Logcat is unavailable on this device.")
    }

    override fun lastCrash(): String? = CrashLogStore.readLastCrash(app)

    override suspend fun screenshotPngBase64(): String {
        if (!readDebugSettings().includeScreenshot) {
            throw AppStateCommandException(
                "Screenshot sharing is turned off in the app (Settings > Debug sharing).",
            )
        }
        val activity =
            ForegroundActivityTracker.current()
                ?: throw AppStateCommandException(
                    "The app is in the background; screenshots need it on screen.",
                )
        val shot =
            captureWindowScreenshotBase64(activity)
                ?: throw AppStateCommandException("Screenshot capture failed.")
        withContext(Dispatchers.Main) {
            Toast.makeText(activity, R.string.app_state_screenshot_toast, Toast.LENGTH_SHORT).show()
        }
        return shot
    }

    override suspend fun uploadDump(note: String?, includeScreenshot: Boolean): Map<String, Any?> {
        val shot =
            if (includeScreenshot && readDebugSettings().includeScreenshot) {
                ForegroundActivityTracker.current()?.let { captureWindowScreenshotBase64(it) }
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
