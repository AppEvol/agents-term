package com.appevol.agentsterm.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.appevol.agentsterm.connect.BootstrapUiState
import com.appevol.agentsterm.connect.SshBootstrapController
import com.appevol.agentsterm.connect.SshProfile
import com.appevol.agentsterm.connect.SshSetupAutofill
import com.appevol.agentsterm.connect.parseSshSetupUri
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.CreateTabRequest
import com.appevol.agentsterm.data.FsListResponse
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.MessageReplyRef
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.PendingOutgoingMessage
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.PinnedMessageSummary
import com.appevol.agentsterm.data.ShellMode
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.UpdateTabRequest
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.data.isShell
import com.appevol.agentsterm.debug.DebugController
import com.appevol.agentsterm.debug.DebugRecorder
import com.appevol.agentsterm.debug.DebugUiSnapshot
import com.appevol.agentsterm.debug.JankStatsTracker
import com.appevol.agentsterm.di.AppContainer
import com.appevol.agentsterm.reminders.ReminderController
import com.appevol.agentsterm.skills.SkillController
import com.appevol.agentsterm.sync.AgentsTermRepository
import com.appevol.agentsterm.sync.TabHistoryController
import com.appevol.agentsterm.ui.chat.ActiveChatFeedState
import com.appevol.agentsterm.ui.chat.ChatFeedStore
import com.appevol.agentsterm.ui.theme.AppThemeId
import com.appevol.agentsterm.ui.theme.PtyTheme
import com.appevol.agentsterm.ui.workspace.AgentUsageController
import com.appevol.agentsterm.ui.workspace.ClosedTabsController
import com.appevol.agentsterm.ui.workspace.InterruptedTabsController
import com.appevol.agentsterm.updates.AppUpdateController
import com.appevol.agentsterm.updates.DaemonUpdateController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

// Top-level screen facade delegating to feature controllers; tracked for :app modularization
// (#450).
@Suppress("TooManyFunctions")
class MainViewModel(
    private val container: AppContainer,
) : ViewModel() {
    private val settings = container.settings
    val debugRecorder: DebugRecorder = container.debugRecorder
    val jankStatsTracker: JankStatsTracker = container.jankStatsTracker

    private val api = container.api
    internal val repo: AgentsTermRepository =
        container.createRepository(
            onOperationalError = { reason -> debugController.maybeTriggerAutoUpload(reason) },
        )
    private val sshClient = container.sshClient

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

    /** Pinned message summaries for the currently selected tab only (newest pinned first). */
    val activePinnedMessages: StateFlow<List<PinnedMessageSummary>> = repo.activePinnedMessages

    private val _replyTargetsByTab = MutableStateFlow<Map<String, MessageReplyRef>>(emptyMap())

    /** Per-tab active reply quote target shown above the composer before sending. */
    val replyTargetsByTab: StateFlow<Map<String, MessageReplyRef>> =
        _replyTargetsByTab.asStateFlow()

    private val _route =
        MutableStateFlow<AppRoute>(
            if (settings.loadConnection().isValid) AppRoute.Workspace else AppRoute.Connect(),
        )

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
            onBeforeConnect = { debugController.revokeRemoteDebugAccessIfVmChanged(it) },
            onBootstrapConnected = { _route.update { it.closeConnect() } },
        )

    val sshProfile: StateFlow<SshProfile>
        get() = sshBootstrapController.sshProfile

    val bootstrapState: StateFlow<BootstrapUiState>
        get() = sshBootstrapController.bootstrapState

    private val _ptyTheme = MutableStateFlow(settings.loadPtyTheme())
    val ptyTheme = _ptyTheme.asStateFlow()

    private val _appTheme = MutableStateFlow(settings.loadAppTheme())
    val appTheme: StateFlow<AppThemeId> = _appTheme.asStateFlow()

    private val _isRefreshingModels = MutableStateFlow(false)
    val isRefreshingModels: StateFlow<Boolean> = _isRefreshingModels.asStateFlow()

    @Volatile private var activeModalName: String? = null
    @Volatile private var isDrawerOpen: Boolean = false

    val ptySessions = container.createPtySessionManager()

    val debugController =
        DebugController(
            settings = settings,
            repo = repo,
            debugRecorder = debugRecorder,
            jankStatsTracker = jankStatsTracker,
            platform = container.debugPlatform,
            scope = viewModelScope,
            appVersionLabel = container.appVersionLabel,
            readUiSnapshot = {
                DebugUiSnapshot(
                    screen = _route.value.screenName,
                    themeKey = _appTheme.value.storageKey,
                    isTestingConnection = _isTestingConnection.value,
                    hasPendingPairing = _pendingPairingConfig.value != null,
                    bootstrap = bootstrapState.value,
                    activeModal = activeModalName,
                    drawerOpen = isDrawerOpen,
                )
            },
            readPtyTelemetry = { ptySessions.snapshotTelemetry() },
            mainDispatcher = container.mainDispatcher,
            ioDispatcher = container.ioDispatcher,
            defaultDispatcher = container.defaultDispatcher,
            clockMs = container.clockMs,
        )

    val closedTabsController = ClosedTabsController(repo = repo, scope = viewModelScope)
    val usageController = AgentUsageController(repo = repo, scope = viewModelScope)
    val newTabController = NewTabController(repo = repo, scope = viewModelScope)
    val historyController = TabHistoryController(repo = repo)
    val interruptedTabsController =
        InterruptedTabsController(
            repo = repo,
            loadAutoContinueEnabled = settings::loadAutoContinueInterruptedTabs,
            saveAutoContinueEnabled = settings::saveAutoContinueInterruptedTabs,
            debugRecorder = debugRecorder,
            scope = viewModelScope,
            isWorkspaceVisible =
                _route
                    .map { it == AppRoute.Workspace }
                    .stateIn(
                        scope = viewModelScope,
                        started = SharingStarted.Eagerly,
                        initialValue = _route.value == AppRoute.Workspace,
                    ),
        )
    val daemonUpdateController =
        DaemonUpdateController(api, repo, sshClient, debugRecorder, viewModelScope)
    val appUpdateController =
        AppUpdateController(
            fetcher = container.appReleaseFetcher,
            prefs = settings,
            scope = viewModelScope,
            clockMs = container.clockMs,
        )
    val desktop = container.createDesktopController(repo = repo, scope = viewModelScope)
    val reminders: ReminderController =
        container.createReminderController(repo = repo, scope = viewModelScope)
    val notesNav = NotesTabNavController { _route.value = AppRoute.Workspace }
    internal val chatFeedStore: ChatFeedStore = container.createChatFeedStore(viewModelScope)
    internal val activeChatFeed: StateFlow<ActiveChatFeedState> = chatFeedStore.activeFeed
    val createTabError: StateFlow<String?> = newTabController.error
    val isCreatingTab: StateFlow<Boolean> = newTabController.isCreating

    /** Images of sent messages, for the transcript, and images attached to unsent messages. */
    val attachmentImages =
        container.createAttachmentImageStore(readConfig = { chromeState.value.config })

    /** Cached HTML artifact payloads and Secret Gist publishing for in-app preview & sharing. */
    val artifacts =
        container.createArtifactController(
            readConfig = { chromeState.value.config },
            onArtifactUpdated = { tabId, artifact -> repo.applyArtifactUpdate(tabId, artifact) },
        )
    val attachments =
        container.createAttachmentController(
            scope = viewModelScope,
            images = attachmentImages,
            showBanner = repo::showBanner,
            readConfig = { chromeState.value.config },
        )
    val editAttachments =
        container.createAttachmentController(
            scope = viewModelScope,
            images = attachmentImages,
            showBanner = repo::showBanner,
            readConfig = { chromeState.value.config },
        )
    val skills =
        SkillController(
            onLimitReached = { max -> repo.showBanner("A message can have at most $max skills") },
        )

    init {
        debugController.initialize()
        repo.initializeAutoConnect()
        ptySessions.observeWorkspace(viewModelScope, repo.chromeState)
        desktop.observeWorkspace(repo.chromeState)
        chatFeedStore.observeWorkspace(
            chromeState = repo.chromeState,
            tabStoreFor = repo::tabStore,
        )
        viewModelScope.launch {
            repo.chromeState
                .filter { it.connectionState == ConnectionState.CONNECTED }
                .map { it.reminders }
                .distinctUntilChanged()
                .collect { reminders.onRemoteNotesSynced(it) }
        }
        if (container.autoStartSideEffects) {
            appUpdateController.checkIfDue()
            viewModelScope.launch(container.ioDispatcher) {
                container.debugPlatform.recording.cleanupStale()
                attachmentImages.pruneDiskCache()
            }
        }
    }

    fun onForegroundChanged(inForeground: Boolean) {
        ptySessions.onForegroundChanged(inForeground)
        desktop.stream.onForegroundChanged(inForeground)
        if (inForeground) {
            debugRecorder.record("lifecycle", "on_foreground", "App resumed to foreground")
            reminders.reloadFromMirror()
            repo.ensureConnectedOnForeground()
            appUpdateController.checkIfDue()
        } else {
            debugRecorder.record("lifecycle", "on_background", "App moved to background")
            repo.onBackground()
        }
    }

    override fun onCleared() {
        debugController.onCleared()
        chatFeedStore.close()
        ptySessions.closeAll()
        desktop.close()
        repo.close()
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
            debugController.clearCachedScreenshot()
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
        debugController.clearCachedScreenshot()
        _route.update { it.openConnect(preferSsh = false) }
    }

    fun clearPendingPairingConfig() {
        _pendingPairingConfig.value = null
    }

    fun clearPendingSshAutofill() {
        _pendingSshAutofill.value = null
    }

    fun openConnectionSettings(preferSsh: Boolean = false) {
        debugController.clearCachedScreenshot()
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
        debugController.refreshForSettings(
            screenshotBase64 = cachedWorkspaceScreenshotBase64,
            alreadyOnSettings = _route.value is AppRoute.Settings,
        )
        _route.update { it.openSettings() }
    }

    fun closeAppSettings() {
        debugController.clearCachedScreenshot()
        _route.update { it.closeSettings() }
    }

    fun setPtyTheme(theme: PtyTheme) {
        settings.savePtyTheme(theme)
        _ptyTheme.value = theme
    }

    fun setAutoContinueInterruptedTabs(enabled: Boolean) {
        interruptedTabsController.setAutoContinueEnabled(enabled)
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

    fun connectToVm(config: ConnectionConfig) {
        debugController.revokeRemoteDebugAccessIfVmChanged(config)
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

    fun selectTab(tabId: String) {
        notesNav.exitNotes()
        repo.selectTab(tabId)
        chatFeedStore.syncNow()
    }

    fun renameTab(tabId: String, newTitle: String) {
        viewModelScope.launch { repo.updateTab(tabId, UpdateTabRequest(title = newTitle)) }
    }

    fun updatePermissionMode(tabId: String, mode: PermissionMode) {
        viewModelScope.launch { repo.updateTab(tabId, UpdateTabRequest(permissionMode = mode)) }
    }

    fun updateTabModel(
        tabId: String,
        model: String?,
        onUpdated: ((TabRecord) -> Unit)? = null,
    ) {
        viewModelScope.launch {
            repo.updateTabModel(tabId, model).onSuccess { onUpdated?.invoke(it) }
        }
    }

    fun updateTabSystemPrompt(
        tabId: String,
        systemPrompt: String?,
        onUpdated: ((TabRecord) -> Unit)? = null,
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
        onDeleted: ((TabRecord?) -> Unit)? = null,
    ) {
        viewModelScope.launch {
            repo.deleteTab(tabId).onSuccess { archived ->
                ptySessions.remove(tabId)
                chatFeedStore.removeTab(tabId)
                skills.clear(tabId)
                clearReplyTarget(tabId)
                chatFeedStore.syncNow()
                onDeleted?.invoke(archived)
            }
        }
    }

    fun updateTabStatus(
        tabId: String,
        status: TabStatus,
        onUpdated: ((TabRecord) -> Unit)? = null,
    ) {
        viewModelScope.launch {
            repo.updateTabStatus(tabId, status).onSuccess { onUpdated?.invoke(it) }
        }
    }

    fun updateTabPinned(
        tabId: String,
        pinned: Boolean,
        onUpdated: ((TabRecord) -> Unit)? = null,
    ) {
        debugRecorder.record("ui", "update_tab_pinned", "Updating tab=$tabId pinned=$pinned")
        viewModelScope.launch {
            repo.updateTab(tabId, UpdateTabRequest(pinned = pinned)).onSuccess {
                onUpdated?.invoke(it)
            }
        }
    }

    fun closeFinishedTabs(
        onClosed: ((List<TabRecord>) -> Unit)? = null,
    ) {
        val finishedIds = chromeState.value.closableFinishedTabIds.toList()
        if (finishedIds.isEmpty()) return
        viewModelScope.launch {
            val archived = mutableListOf<TabRecord>()
            for (tabId in finishedIds) {
                repo.deleteTab(tabId).onSuccess { closedTab ->
                    ptySessions.remove(tabId)
                    chatFeedStore.removeTab(tabId)
                    skills.clear(tabId)
                    clearReplyTarget(tabId)
                    if (closedTab != null) {
                        archived += closedTab
                    }
                }
            }
            chatFeedStore.syncNow()
            if (archived.isNotEmpty()) {
                onClosed?.invoke(archived)
            }
        }
    }

    fun setReplyTarget(tabId: String, replyTo: MessageReplyRef) {
        _replyTargetsByTab.update { it + (tabId to replyTo) }
    }

    fun clearReplyTarget(tabId: String) {
        _replyTargetsByTab.update { if (tabId in it) it - tabId else it }
    }

    fun setMessagePinned(
        tabId: String,
        messageId: String,
        pinned: Boolean,
        onUpdated: ((ChatMessage) -> Unit)? = null,
    ) {
        viewModelScope.launch {
            repo.setMessagePinned(tabId, messageId, pinned).onSuccess { onUpdated?.invoke(it) }
        }
    }

    fun prepareEditMessage(tabId: String, message: ChatMessage) {
        editAttachments.seedReady(tabId, message.attachments)
    }

    fun clearEditAttachments(tabId: String) {
        editAttachments.clear(tabId)
    }

    suspend fun editMessage(
        tabId: String,
        message: ChatMessage,
        editedText: String,
        replyToMessageId: String?,
    ): Result<Unit> {
        val currentState = chromeState.value
        val readyAttachments = editAttachments.readyAttachments(tabId)
        val trimmed = editedText.trim()
        if (trimmed.isEmpty() && readyAttachments.isEmpty()) {
            return Result.failure(IllegalArgumentException("Message text cannot be empty"))
        }
        val resolvedSkills =
            skills.resolveAvailablePayloads(
                message.skills,
                currentState.serverInfo,
                currentState.desktopStatus,
            )
        return repo
            .editMessage(
                tabId = tabId,
                messageId = message.id,
                text = trimmed,
                attachmentIds = readyAttachments.map { it.id },
                skills = resolvedSkills,
                replyToMessageId = replyToMessageId,
            )
            .map {
                editAttachments.clear(tabId)
                clearReplyTarget(tabId)
            }
    }

    fun sendMessage(text: String, overridePermissionMode: PermissionMode? = null) {
        val currentState = chromeState.value
        val activeTab = currentState.activeTab ?: return
        val tabId = activeTab.id
        val readyAttachments = attachments.takeReady(tabId)
        if (text.isBlank() && readyAttachments.isEmpty()) return
        val activeSkills =
            skills.takeActivePayloads(tabId, currentState.serverInfo, currentState.desktopStatus)
        val replyTo = if (activeTab.agent.isShell) null else consumeReplyTarget(tabId)
        viewModelScope.launch {
            repo.sendMessage(
                tabId = tabId,
                text = text,
                overridePermissionMode = overridePermissionMode,
                skills = activeSkills,
                attachments = readyAttachments,
                replyTo = replyTo,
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
        val retrySkills =
            skills.resolveAvailablePayloads(
                lastUser.skills,
                currentState.serverInfo,
                currentState.desktopStatus,
            )
        viewModelScope.launch {
            repo.sendMessage(
                tabId = activeTab.id,
                text = lastUser.text,
                overridePermissionMode = overridePermissionMode,
                skills = retrySkills,
                attachments = lastUser.attachments,
                replyTo = if (activeTab.agent.isShell) null else lastUser.replyTo,
            )
        }
    }

    fun interruptActiveTab(processQueue: Boolean = false, text: String? = null) {
        val currentState = chromeState.value
        val activeTab = currentState.activeTab ?: return
        val tabId = activeTab.id
        val readyAttachments = if (processQueue) attachments.takeReady(tabId) else emptyList()
        val hasMessage = processQueue && (!text.isNullOrBlank() || readyAttachments.isNotEmpty())
        val activeSkills =
            if (hasMessage) {
                skills.takeActivePayloads(
                    tabId,
                    currentState.serverInfo,
                    currentState.desktopStatus,
                )
            } else {
                emptyList()
            }
        val replyTo =
            if (hasMessage && !activeTab.agent.isShell) consumeReplyTarget(tabId) else null
        viewModelScope.launch {
            repo.interruptTab(
                tabId = tabId,
                processQueue = processQueue,
                text = text,
                skills = activeSkills,
                attachments = readyAttachments,
                replyTo = replyTo,
            )
        }
    }

    private fun consumeReplyTarget(tabId: String): MessageReplyRef? {
        val current = _replyTargetsByTab.value[tabId] ?: return null
        clearReplyTarget(tabId)
        return current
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
        viewModelScope.launch { repo.removeQueuedMessage(tabId, queuedId) }
    }

    fun clearBanner() {
        repo.clearBanner()
    }

    fun updateOverlayState(activeModal: String?, drawerOpen: Boolean) {
        activeModalName = activeModal
        isDrawerOpen = drawerOpen
    }

    class Factory(
        private val container: AppContainer,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(MainViewModel::class.java)) {
                "Unsupported ViewModel class: ${modelClass.name}"
            }
            return MainViewModel(container) as T
        }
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

    suspend fun loadDirectories(
        path: String?,
        query: String? = null,
        limit: Int? = null,
    ): Result<FsListResponse> = repo.listDirectories(path, query = query, limit = limit)

    fun createTab(
        agent: AgentKind,
        cwd: String?,
        permissionMode: PermissionMode,
        title: String?,
        model: String? = null,
        systemPrompt: String? = null,
        shellMode: ShellMode? = null,
        attachedNoteIds: List<String> = emptyList(),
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
                            attachedNoteIds =
                                if (agent.isShell || attachedNoteIds.isEmpty()) null
                                else attachedNoteIds,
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

/** Coordinates navigation state for the persistent Notes tab and Full Mode editor. */
class NotesTabNavController(
    private val showWorkspace: () -> Unit,
) {
    private val _isNotesSelected = MutableStateFlow(false)
    val isNotesSelected: StateFlow<Boolean> = _isNotesSelected.asStateFlow()

    private val _fullModeTarget = MutableStateFlow<NoteFullModeTarget?>(null)
    val fullModeTarget: StateFlow<NoteFullModeTarget?> = _fullModeTarget.asStateFlow()

    fun selectNotesTab() {
        _isNotesSelected.value = true
        showWorkspace()
    }

    fun openNoteInFullMode(noteId: String) {
        _isNotesSelected.value = true
        _fullModeTarget.value = NoteFullModeTarget.Existing(noteId)
        showWorkspace()
    }

    fun openNewNoteEditor() {
        _isNotesSelected.value = true
        _fullModeTarget.value = NoteFullModeTarget.New
        showWorkspace()
    }

    fun closeFullMode() {
        _fullModeTarget.value = null
    }

    fun exitNotes() {
        _isNotesSelected.value = false
        _fullModeTarget.value = null
    }
}
