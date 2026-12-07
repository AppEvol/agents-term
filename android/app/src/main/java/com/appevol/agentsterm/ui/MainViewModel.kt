package com.appevol.agentsterm.ui

import android.app.Activity
import android.app.Application
import android.util.Base64
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.appevol.agentsterm.BuildConfig
import com.appevol.agentsterm.R
import com.appevol.agentsterm.artifacts.AndroidArtifactPreviewRenderer
import com.appevol.agentsterm.artifacts.ArtifactPreviewCommands
import com.appevol.agentsterm.artifacts.HtmlArtifactController
import com.appevol.agentsterm.attachments.AttachmentImageStore
import com.appevol.agentsterm.attachments.attachmentControllerFor
import com.appevol.agentsterm.connect.BootstrapUiState
import com.appevol.agentsterm.connect.SshBootstrapClient
import com.appevol.agentsterm.connect.SshBootstrapController
import com.appevol.agentsterm.connect.SshProfile
import com.appevol.agentsterm.connect.SshSetupAutofill
import com.appevol.agentsterm.connect.parseSshSetupUri
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.CreateTabRequest
import com.appevol.agentsterm.data.DebugDumpUploadRequest
import com.appevol.agentsterm.data.DebugDumpUploadResponse
import com.appevol.agentsterm.data.DebugEvent
import com.appevol.agentsterm.data.FsListResponse
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.PendingOutgoingMessage
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.ShellMode
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.UpdateTabRequest
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.data.WorkspaceState
import com.appevol.agentsterm.data.isShell
import com.appevol.agentsterm.debug.AndroidScreenRecorder
import com.appevol.agentsterm.debug.AndroidUiDriver
import com.appevol.agentsterm.debug.AppStateCommandException
import com.appevol.agentsterm.debug.AppStateReporter
import com.appevol.agentsterm.debug.AppStateSources
import com.appevol.agentsterm.debug.AppUiController
import com.appevol.agentsterm.debug.CrashLogStore
import com.appevol.agentsterm.debug.DebugDumpUploadState
import com.appevol.agentsterm.debug.DebugRecorder
import com.appevol.agentsterm.debug.DebugSharingSettings
import com.appevol.agentsterm.debug.ForegroundActivityTracker
import com.appevol.agentsterm.debug.JankStatsTracker
import com.appevol.agentsterm.debug.ScreenRecordingCommands
import com.appevol.agentsterm.debug.ScreenRecordingService
import com.appevol.agentsterm.debug.buildDeviceInfoSummary
import com.appevol.agentsterm.debug.buildSanitizedWorkspaceJson
import com.appevol.agentsterm.debug.captureWindowScreenshotBase64
import com.appevol.agentsterm.debug.clearExportedDebugBundles
import com.appevol.agentsterm.debug.collectAppLogcat
import com.appevol.agentsterm.debug.exportDebugBundleZip
import com.appevol.agentsterm.debug.generateDebugDumpId
import com.appevol.agentsterm.debug.isDifferentVmHost
import com.appevol.agentsterm.debug.sanitizeDebugText
import com.appevol.agentsterm.debug.toJsonText
import com.appevol.agentsterm.skills.SkillController
import com.appevol.agentsterm.storage.SettingsStore
import com.appevol.agentsterm.sync.AgentsTermApiClient
import com.appevol.agentsterm.sync.AgentsTermRepository
import com.appevol.agentsterm.sync.TabHistoryController
import com.appevol.agentsterm.terminal.OkHttpPtySocketClient
import com.appevol.agentsterm.terminal.PtySessionManager
import com.appevol.agentsterm.ui.theme.AppThemeId
import com.appevol.agentsterm.ui.theme.PtyTheme
import com.appevol.agentsterm.ui.workspace.AgentUsageController
import com.appevol.agentsterm.updates.AppUpdateController
import com.appevol.agentsterm.updates.DaemonUpdateController
import com.appevol.agentsterm.updates.GitHubAppReleaseFetcher
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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

    /**
     * Workspace chrome state (tabs, connection, banners, finished flags) without `messagesByTab`,
     * so streaming text deltas do not recompose the top bar, quick tab strip, or drawer.
     */
    val chromeState: StateFlow<WorkspaceChromeState> = repo.chromeState

    /** Ephemeral progress detail for the active tab only; background updates never emit here. */
    val activeStatusDetail: StateFlow<String?> = repo.activeStatusDetail

    /** Messages for the currently selected tab only; background-tab updates do not emit here. */
    val activeMessages: StateFlow<List<ChatMessage>> = repo.activeMessages

    /** Optimistic in-flight or failed prompts for the currently selected tab only. */
    val activePendingOutgoing: StateFlow<List<PendingOutgoingMessage>> = repo.activePendingOutgoing

    /**
     * HTML artifacts for the currently selected tab only (including any not linked to a message).
     */
    val activeArtifacts: StateFlow<List<HtmlArtifact>> = repo.activeArtifacts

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

    val sshBootstrapController =
        SshBootstrapController(
            settings = settings,
            repo = repo,
            sshClient = sshClient,
            debugRecorder = debugRecorder,
            scope = viewModelScope,
            onBeforeConnect = { revokeRemoteDebugAccessIfVmChanged(it) },
            onBootstrapConnected = { _route.update { it.closeConnect() } },
        )

    val sshProfile: StateFlow<SshProfile>
        get() = sshBootstrapController.sshProfile

    val bootstrapState: StateFlow<BootstrapUiState>
        get() = sshBootstrapController.bootstrapState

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

    private val _debugEventRevision = MutableStateFlow(0L)
    val debugEventRevision: StateFlow<Long> = _debugEventRevision.asStateFlow()

    private val _cachedSettingsScreenshot = MutableStateFlow<String?>(null)
    val cachedSettingsScreenshot: StateFlow<String?> = _cachedSettingsScreenshot.asStateFlow()

    private val _hasLastCrash = MutableStateFlow(false)
    val hasLastCrash: StateFlow<Boolean> = _hasLastCrash.asStateFlow()

    private val _isRefreshingModels = MutableStateFlow(false)
    val isRefreshingModels: StateFlow<Boolean> = _isRefreshingModels.asStateFlow()

    val usageController = AgentUsageController(repo = repo, scope = viewModelScope)
    val newTabController = NewTabController(repo = repo, scope = viewModelScope)
    val historyController = TabHistoryController(repo = repo)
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
            runCatching { api.downloadAttachment(chromeState.value.config, tabId, attachmentId) }
        }

    /** Cached HTML artifact payloads and Secret Gist publishing for in-app preview & sharing. */
    val artifacts =
        HtmlArtifactController(
            cacheDir = application.cacheDir,
            api = api,
            readConfig = { chromeState.value.config },
            onArtifactUpdated = { tabId, artifact -> repo.applyArtifactUpdate(tabId, artifact) },
            debugRecorder = debugRecorder,
        )
    val attachments =
        attachmentControllerFor(application, viewModelScope, attachmentImages, repo::showBanner) {
            tabId,
            bytes,
            mimeType ->
            runCatching { api.uploadAttachment(chromeState.value.config, tabId, bytes, mimeType) }
        }
    val skills =
        SkillController(
            onLimitReached = { max -> repo.showBanner("A message can have at most $max skills") },
        )
    private val _isRefreshingClosedTabs = MutableStateFlow(false)
    val isRefreshingClosedTabs: StateFlow<Boolean> = _isRefreshingClosedTabs.asStateFlow()

    private val _revivingTabId = MutableStateFlow<String?>(null)
    val revivingTabId: StateFlow<String?> = _revivingTabId.asStateFlow()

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
                            daemonHost = { repo.chromeState.value.config.host },
                        ),
                    encodeBase64 = { Base64.encodeToString(it, Base64.NO_WRAP) },
                ),
        )

    init {
        repo.appStateHandler = appStateReporter
        latestDebugRecorder = debugRecorder
        CrashLogStore.install(application)
        _hasLastCrash.value = CrashLogStore.hasLastCrash(application)
        debugRecorder.setChangeListener { count, revision ->
            _debugEventCount.value = count
            _debugEventRevision.update { current -> maxOf(current, revision) }
        }
        debugRecorder.record(
            category = "lifecycle",
            event = "app_init",
            detail =
                "AgentsTerm ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) started; crashLog=${_hasLastCrash.value}",
        )
        repo.initializeAutoConnect()
        ptySessions.observeWorkspace(viewModelScope, repo.chromeState)
        appUpdateController.checkIfDue()
        viewModelScope.launch(Dispatchers.IO) {
            ScreenRecordingService.cleanupStaleRecordings(application)
            attachmentImages.pruneDiskCache()
        }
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
        _cachedSettingsScreenshot.value = null
        ScreenRecordingService.discardFinished(getApplication())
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
            _cachedSettingsScreenshot.value = null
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
        _cachedSettingsScreenshot.value = null
        _route.update { it.openConnect(preferSsh = false) }
    }

    fun clearPendingPairingConfig() {
        _pendingPairingConfig.value = null
    }

    fun clearPendingSshAutofill() {
        _pendingSshAutofill.value = null
    }

    fun openConnectionSettings(preferSsh: Boolean = false) {
        _cachedSettingsScreenshot.value = null
        sshBootstrapController.refreshProfile()
        _route.update { it.openConnect(preferSsh = preferSsh) }
    }

    fun openDaemonUpdate() = daemonUpdateController.startUpdateForCurrentDaemon()

    fun closeConnectionSettingsIfConfigured() {
        if (chromeState.value.config.isValid) {
            sshBootstrapController.resetIfIdle()
            _route.update { it.closeConnect() }
        }
    }

    fun openAppSettings(cachedWorkspaceScreenshotBase64: String? = null) {
        _hasLastCrash.value = CrashLogStore.hasLastCrash(getApplication())
        _debugEventCount.value = debugRecorder.count
        _debugEventRevision.value = debugRecorder.revision
        if (_route.value !is AppRoute.Settings) {
            _cachedSettingsScreenshot.value = cachedWorkspaceScreenshotBase64
        }
        _route.update { it.openSettings() }
    }

    fun closeAppSettings() {
        _cachedSettingsScreenshot.value = null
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
        if (!updated.remoteRecordingActive) {
            ScreenRecordingService.stopAndDiscard(getApplication(), "recording_disabled")
        }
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
        clearExportedDebugBundles(getApplication())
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
            bootstrap = bootstrapState.value,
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
        if (chromeState.value.connectionState != ConnectionState.CONNECTED) return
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

    fun reconnectNow() {
        debugRecorder.record("ui", "reconnect_now", "User tapped Reconnect")
        repo.connect()
    }

    fun selectTab(tabId: String) = repo.selectTab(tabId)

    fun renameTab(tabId: String, newTitle: String) {
        viewModelScope.launch { repo.updateTab(tabId, UpdateTabRequest(title = newTitle)) }
    }

    fun updatePermissionMode(tabId: String, mode: PermissionMode) {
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

    fun refreshModelsForAgent(agent: AgentKind, forceRefresh: Boolean = false) {
        if (agent.isShell) return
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
        status: TabStatus,
        onUpdated: ((com.appevol.agentsterm.data.TabRecord) -> Unit)? = null,
    ) {
        viewModelScope.launch {
            repo.updateTabStatus(tabId, status).onSuccess { onUpdated?.invoke(it) }
        }
    }

    fun updateTabPinned(
        tabId: String,
        pinned: Boolean,
        onUpdated: ((com.appevol.agentsterm.data.TabRecord) -> Unit)? = null,
    ) {
        debugRecorder.record("ui", "update_tab_pinned", "Updating tab=$tabId pinned=$pinned")
        viewModelScope.launch {
            repo.updateTab(tabId, UpdateTabRequest(pinned = pinned)).onSuccess {
                onUpdated?.invoke(it)
            }
        }
    }

    fun closeFinishedTabs(
        onClosed: ((List<com.appevol.agentsterm.data.TabRecord>) -> Unit)? = null,
    ) {
        val finishedIds = chromeState.value.closableFinishedTabIds.toList()
        if (finishedIds.isEmpty()) return
        viewModelScope.launch {
            val archived = mutableListOf<com.appevol.agentsterm.data.TabRecord>()
            for (tabId in finishedIds) {
                repo.deleteTab(tabId).onSuccess { closedTab ->
                    ptySessions.remove(tabId)
                    skills.clear(tabId)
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

    fun sendMessage(text: String, overridePermissionMode: PermissionMode? = null) {
        val currentState = chromeState.value
        val tabId = currentState.activeTab?.id ?: return
        val readyAttachments = attachments.takeReady(tabId)
        if (text.isBlank() && readyAttachments.isEmpty()) return
        val activeSkills = skills.takeActivePayloads(tabId, currentState.serverInfo)
        viewModelScope.launch {
            repo.sendMessage(
                tabId = tabId,
                text = text,
                overridePermissionMode = overridePermissionMode,
                skills = activeSkills,
                attachments = readyAttachments,
            )
        }
    }

    fun sendShellStdin(data: String? = null, eof: Boolean = false) {
        val tab = chromeState.value.activeTab ?: return
        if (!tab.agent.isShell) return
        viewModelScope.launch { repo.sendStdin(tab.id, data = data, eof = eof) }
    }

    /** Sends the active tab's last prompt again, optionally with a different permission mode. */
    fun retryLastUserPrompt(overridePermissionMode: PermissionMode? = null) {
        val currentState = chromeState.value
        val activeTab = currentState.activeTab ?: return
        val lastUser =
            repo.activeMessages.value.lastOrNull { it.role == MessageRole.USER } ?: return
        val retrySkills = skills.resolveAvailablePayloads(lastUser.skills, currentState.serverInfo)
        viewModelScope.launch {
            repo.sendMessage(
                tabId = activeTab.id,
                text = lastUser.text,
                overridePermissionMode = overridePermissionMode,
                skills = retrySkills,
                attachments = lastUser.attachments,
            )
        }
    }

    fun interruptActiveTab(processQueue: Boolean = false, text: String? = null) {
        val currentState = chromeState.value
        val tabId = currentState.activeTab?.id ?: return
        val readyAttachments = if (processQueue) attachments.takeReady(tabId) else emptyList()
        val hasMessage = processQueue && (!text.isNullOrBlank() || readyAttachments.isNotEmpty())
        val activeSkills =
            if (hasMessage) skills.takeActivePayloads(tabId, currentState.serverInfo)
            else emptyList()
        viewModelScope.launch {
            repo.interruptTab(
                tabId = tabId,
                processQueue = processQueue,
                text = text,
                skills = activeSkills,
                attachments = readyAttachments,
            )
        }
    }

    fun retryPendingOutgoing(clientMutationId: String) {
        val tabId = chromeState.value.activeTab?.id ?: return
        viewModelScope.launch { repo.outgoingPrompts.retry(tabId, clientMutationId) }
    }

    fun dismissPendingOutgoing(clientMutationId: String) {
        val tabId = chromeState.value.activeTab?.id ?: return
        repo.outgoingPrompts.dismiss(tabId, clientMutationId)
    }

    fun removeQueuedMessage(queuedId: String) {
        val tabId = chromeState.value.activeTab?.id ?: return
        viewModelScope.launch {
            repo.removeQueuedMessage(tabId, queuedId)
        }
    }

    fun clearBanner() {
        repo.clearBanner()
    }

    companion object {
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
        agent: AgentKind,
        cwd: String?,
        permissionMode: PermissionMode,
        title: String?,
        model: String? = null,
        systemPrompt: String? = null,
        shellMode: ShellMode? = null,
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
                                if (agent.isShell) null else systemPrompt?.trim().orEmpty(),
                            shellMode = if (agent.isShell) shellMode else null,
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
    val lastCrash = CrashLogStore.readLastCrash(app)?.let(::sanitizeDebugText)
    val connectionSummary =
        if (wsState.config.isValid) {
            "${wsState.config.host}:${wsState.config.port} (${wsState.connectionState.name})"
        } else {
            "unconfigured (${wsState.connectionState.name})"
        }
    return DebugDumpUploadRequest(
        dumpId = generateDebugDumpId(),
        createdAt = System.currentTimeMillis(),
        note = note?.trim()?.takeIf { it.isNotEmpty() }?.let(::sanitizeDebugText),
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
                "hasPendingHostKeyConfirmation" to (bootstrap.pendingHostKeyConfirmation != null),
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
internal class ViewModelAppStateSources(
    private val app: Application,
    private val repo: AgentsTermRepository,
    private val readDebugSettings: () -> DebugSharingSettings,
    private val readUiState: () -> Map<String, Any?>,
    private val uploadDump:
        suspend (note: String?, screenshotBase64: String?) -> Result<DebugDumpUploadResponse>,
    private val currentActivity: () -> Activity? = { ForegroundActivityTracker.current() },
    private val captureScreenshot: suspend (Activity) -> String? = ::captureWindowScreenshotBase64,
    private val showScreenshotToast: suspend (Activity) -> Unit = { activity ->
        withContext(Dispatchers.Main) {
            Toast.makeText(activity, R.string.app_state_screenshot_toast, Toast.LENGTH_SHORT).show()
        }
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
        return collectAppLogcat(maxLines = lines)
            ?: throw AppStateCommandException("Logcat is unavailable on this device.")
    }

    override fun lastCrash(): String? = CrashLogStore.readLastCrash(app)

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
