package com.appevol.agentsterm.ui

import android.os.Bundle
import androidx.lifecycle.SAVED_STATE_REGISTRY_OWNER_KEY
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.VIEW_MODEL_STORE_OWNER_KEY
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import com.appevol.agentsterm.connect.BootstrapUiState
import com.appevol.agentsterm.connect.SshBootstrapController
import com.appevol.agentsterm.connect.SshProfile
import com.appevol.agentsterm.connect.SshSetupAutofill
import com.appevol.agentsterm.connect.VmSwitcherController
import com.appevol.agentsterm.connect.parseSshSetupUri
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.CreateTabRequest
import com.appevol.agentsterm.data.FsListResponse
import com.appevol.agentsterm.data.HostHealth
import com.appevol.agentsterm.data.HostHealthDetailsResponse
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.MessageReplyRef
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.PendingOutgoingMessage
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.PinnedMessageSummary
import com.appevol.agentsterm.data.QueuedMessage
import com.appevol.agentsterm.data.ShellMode
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.UpdateTabRequest
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.data.debug.DebugRecorder
import com.appevol.agentsterm.data.isShell
import com.appevol.agentsterm.data.normalizeFsPath
import com.appevol.agentsterm.debug.DebugController
import com.appevol.agentsterm.debug.DebugUiSnapshot
import com.appevol.agentsterm.debug.JankStatsTracker
import com.appevol.agentsterm.di.AppContainer
import com.appevol.agentsterm.reminders.ReminderController
import com.appevol.agentsterm.skills.SkillController
import com.appevol.agentsterm.sync.AgentsTermRepository
import com.appevol.agentsterm.sync.NetworkConnectivityEvent
import com.appevol.agentsterm.sync.NetworkConnectivityMonitor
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

// Top-level screen facade delegating to feature controllers; tracked for :app modularization
// (#450).
@Suppress("TooManyFunctions")
class MainViewModel(
    private val container: AppContainer,
    private val savedStateHandle: SavedStateHandle? = null,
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

    /** Live and 6-hour historical VM CPU/RAM health for the side drawer. */
    val hostHealth: StateFlow<HostHealth?> = repo.hostHealth

    val hostHealthDetailsController: HostHealthDetailsController =
        HostHealthDetailsController(
            repo = repo,
            scope = viewModelScope,
            clockMs = container.clockMs,
        )

    fun setHostHealthSubscribed(subscribed: Boolean) {
        repo.setHostHealthSubscribed(subscribed)
    }

    suspend fun fetchHostHealthDetails(): Result<HostHealthDetailsResponse> =
        hostHealthDetailsController.fetchDetails(forceRefresh = true)

    private val _replyTargetsByTab = MutableStateFlow(restoreReplyTargets(savedStateHandle))

    /** Per-tab active reply quote target shown above the composer before sending. */
    val replyTargetsByTab: StateFlow<Map<String, MessageReplyRef>> =
        _replyTargetsByTab.asStateFlow()

    private val _route =
        MutableStateFlow(
            restoreInitialRoute(
                savedStateHandle = savedStateHandle,
                hasValidConnection = settings.loadConnection().isValid,
            ),
        )

    val route: StateFlow<AppRoute> = _route.asStateFlow()

    private val _isInForeground = MutableStateFlow(true)

    private val _isTestingConnection = MutableStateFlow(false)
    val isTestingConnection: StateFlow<Boolean> = _isTestingConnection.asStateFlow()

    private val _pendingPairingConfig = MutableStateFlow<ConnectionConfig?>(null)
    val pendingPairingConfig: StateFlow<ConnectionConfig?> = _pendingPairingConfig.asStateFlow()

    private val _pendingSshAutofill = MutableStateFlow<SshSetupAutofill?>(null)
    val pendingSshAutofill: StateFlow<SshSetupAutofill?> = _pendingSshAutofill.asStateFlow()

    val vmSwitcherController: VmSwitcherController =
        VmSwitcherController(
            settings = settings,
            repo = repo,
            scope = viewModelScope,
            clockMs = container.clockMs,
            onBeforePersistNewVm = { debugController.revokeRemoteDebugAccessIfVmChanged(it) },
            onSshProfileSynced = { sshBootstrapController.refreshProfile() },
            onSwitchedWorkspace = { notesNav.exitNotes() },
            onOpenConnect = { preferSsh -> openConnectionSettings(preferSsh = preferSsh) },
        )

    val sshBootstrapController: SshBootstrapController =
        SshBootstrapController(
            settings = settings,
            repo = repo,
            sshClient = sshClient,
            debugRecorder = debugRecorder,
            scope = viewModelScope,
            onBeforeConnect = { debugController.revokeRemoteDebugAccessIfVmChanged(it) },
            onBootstrapConnected = {
                vmSwitcherController.refresh()
                notesNav.exitNotes()
                updateRoute { it.closeConnect() }
            },
            onVmBootstrapped = vmSwitcherController::recordBootstrappedVm,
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
            isWorkspaceVisible = workspaceVisibleFlow(_route, _isInForeground, viewModelScope),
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
    val notesNav =
        NotesTabNavController(savedStateHandle = savedStateHandle) {
            setRoute(AppRoute.Workspace)
        }
    internal val chatFeedStore: ChatFeedStore = container.createChatFeedStore(viewModelScope)
    internal val activeChatFeed: StateFlow<ActiveChatFeedState> = chatFeedStore.activeFeed
    val createTabError: StateFlow<String?> = newTabController.error
    val isCreatingTab: StateFlow<Boolean> = newTabController.isCreating

    /** Images of sent messages, for the transcript, and images attached to unsent messages. */
    val attachmentImages =
        container.createAttachmentImageStore(readConfig = { chromeState.value.config })

    /** VM-local images rendered inline inside agent Markdown messages. */
    val vmInlineImages =
        container.createVmInlineImageStore(readConfig = { chromeState.value.config })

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
        repo.phoneNotesProvider = reminders::currentNotes
        repo.reminderHostEventListener = reminders
        repo.initializeAutoConnect()
        ptySessions.observeWorkspace(viewModelScope, repo.chromeState)
        desktop.observeWorkspace(repo.chromeState)
        chatFeedStore.observeWorkspace(
            chromeState = repo.chromeState,
            tabStoreFor = repo::tabStore,
        )
        viewModelScope.launch {
            repo.chromeState
                .map { it.config.host to it.serverInfo?.hostname }
                .distinctUntilChanged()
                .collect { vmSwitcherController.refresh() }
        }
        observeNetworkConnectivity(viewModelScope, container.networkMonitor) { online, changed ->
            ptySessions.onNetworkChanged(isOnline = online, networkChanged = changed)
            desktop.stream.onNetworkChanged(isOnline = online, networkChanged = changed)
        }
        if (container.autoStartSideEffects) {
            appUpdateController.checkIfDue()
            viewModelScope.launch(container.ioDispatcher) {
                container.debugPlatform.recording.cleanupStale()
                attachmentImages.pruneDiskCache()
                vmInlineImages.pruneDiskCache()
            }
        }
    }

    fun onForegroundChanged(inForeground: Boolean) {
        _isInForeground.value = inForeground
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
        repo.phoneNotesProvider = null
        repo.reminderHostEventListener = null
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
            updateRoute { it.openConnect(preferSsh = true) }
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
        updateRoute { it.openConnect(preferSsh = false) }
    }

    fun clearPendingPairingConfig() {
        _pendingPairingConfig.value = null
    }

    fun clearPendingSshAutofill() {
        _pendingSshAutofill.value = null
    }

    fun openConnectionSettings(preferSsh: Boolean = false) {
        debugController.clearCachedScreenshot()
        vmSwitcherController.refresh()
        sshBootstrapController.refreshProfile()
        updateRoute { it.openConnect(preferSsh = preferSsh) }
    }

    fun openDaemonUpdate() = daemonUpdateController.startUpdateForCurrentDaemon()

    fun closeConnectionSettingsIfConfigured() {
        if (chromeState.value.config.isValid) {
            sshBootstrapController.resetIfIdle()
            updateRoute { it.closeConnect() }
        }
    }

    fun openAppSettings(cachedWorkspaceScreenshotBase64: String? = null) {
        debugController.refreshForSettings(
            screenshotBase64 = cachedWorkspaceScreenshotBase64,
            alreadyOnSettings =
                _route.value is AppRoute.Settings || _route.value is AppRoute.Appearance,
        )
        updateRoute { it.openSettings() }
    }

    fun closeAppSettings() {
        debugController.clearCachedScreenshot()
        updateRoute { it.closeSettings() }
    }

    fun openAppearanceSettings() {
        updateRoute { it.openAppearance() }
    }

    fun closeAppearanceSettings() {
        updateRoute { it.closeAppearance() }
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
        val hostChanged =
            chromeState.value.config.host.isNotBlank() &&
                (chromeState.value.config.host != config.host ||
                    chromeState.value.config.port != config.port)
        debugController.revokeRemoteDebugAccessIfVmChanged(config)
        viewModelScope.launch {
            _isTestingConnection.value = true
            val result = repo.testAndConnect(config)
            _isTestingConnection.value = false
            if (result.isSuccess) {
                vmSwitcherController.refresh()
                if (hostChanged) notesNav.exitNotes()
                updateRoute { it.closeConnect() }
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
                attachments.clear(tabId)
                editAttachments.clear(tabId)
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
                    attachments.clear(tabId)
                    editAttachments.clear(tabId)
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
        _replyTargetsByTab.update { current ->
            (current + (tabId to replyTo)).also { persistReplyTargets(savedStateHandle, it) }
        }
    }

    fun clearReplyTarget(tabId: String) {
        _replyTargetsByTab.update { current ->
            if (tabId in current) {
                (current - tabId).also { persistReplyTargets(savedStateHandle, it) }
            } else {
                current
            }
        }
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

    fun prepareEditMessage(tabId: String, message: ChatMessage) =
        editAttachments.seedReady(tabId, message.attachments)

    fun prepareEditQueuedMessage(tabId: String, queuedMessage: QueuedMessage) =
        editAttachments.seedReady(tabId, queuedMessage.attachments)

    fun clearEditAttachments(tabId: String) = editAttachments.clear(tabId)

    suspend fun updateQueuedMessage(
        tabId: String,
        queuedMessage: QueuedMessage,
        editedText: String,
        replyToMessageId: String?,
    ): Result<Unit> =
        submitQueuedMessageEdit(
            chromeState = chromeState.value,
            editAttachments = editAttachments,
            repo = repo,
            tabId = tabId,
            queuedMessage = queuedMessage,
            editedText = editedText,
            replyToMessageId = replyToMessageId,
        )

    suspend fun editMessage(
        tabId: String,
        message: ChatMessage,
        editedText: String,
        replyToMessageId: String?,
    ): Result<Unit> =
        submitMessageEdit(
            chromeState = chromeState.value,
            editAttachments = editAttachments,
            skills = skills,
            repo = repo,
            tabId = tabId,
            message = message,
            editedText = editedText,
            replyToMessageId = replyToMessageId,
            onSuccess = { clearReplyTarget(tabId) },
        )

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

    private fun setRoute(route: AppRoute) {
        _route.value = route
        persistRoute(savedStateHandle, route)
    }

    private inline fun updateRoute(transform: (AppRoute) -> AppRoute) {
        _route.update { current ->
            transform(current).also { next -> persistRoute(savedStateHandle, next) }
        }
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

        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>, extras: CreationExtras): T {
            require(modelClass.isAssignableFrom(MainViewModel::class.java)) {
                "Unsupported ViewModel class: ${modelClass.name}"
            }
            val handle =
                if (
                    extras[SAVED_STATE_REGISTRY_OWNER_KEY] != null &&
                        extras[VIEW_MODEL_STORE_OWNER_KEY] != null
                ) {
                    extras.createSavedStateHandle()
                } else {
                    null
                }
            return MainViewModel(container, handle) as T
        }
    }
}

private const val KEY_ROUTE_KIND = "nav_route_kind"

@Suppress("LongParameterList")
private suspend fun submitMessageEdit(
    chromeState: WorkspaceChromeState,
    editAttachments: com.appevol.agentsterm.attachments.AttachmentController,
    skills: SkillController,
    repo: AgentsTermRepository,
    tabId: String,
    message: ChatMessage,
    editedText: String,
    replyToMessageId: String?,
    onSuccess: () -> Unit,
): Result<Unit> {
    val readyAttachments = editAttachments.readyAttachments(tabId)
    val trimmed = editedText.trim()
    if (trimmed.isEmpty() && readyAttachments.isEmpty()) {
        return Result.failure(IllegalArgumentException("Message text cannot be empty"))
    }
    val resolvedSkills =
        skills.resolveAvailablePayloads(
            message.skills,
            chromeState.serverInfo,
            chromeState.desktopStatus,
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
            onSuccess()
        }
}

@Suppress("LongParameterList")
private suspend fun submitQueuedMessageEdit(
    chromeState: WorkspaceChromeState,
    editAttachments: com.appevol.agentsterm.attachments.AttachmentController,
    repo: AgentsTermRepository,
    tabId: String,
    queuedMessage: QueuedMessage,
    editedText: String,
    replyToMessageId: String?,
): Result<Unit> {
    val isShell = chromeState.tabs.firstOrNull { it.id == tabId }?.agent?.isShell == true
    val readyAttachments = if (isShell) emptyList() else editAttachments.readyAttachments(tabId)
    val trimmed = editedText.trim()
    if (trimmed.isEmpty() && readyAttachments.isEmpty()) {
        return Result.failure(IllegalArgumentException("Message text cannot be empty"))
    }
    return repo
        .updateQueuedMessage(
            tabId = tabId,
            queuedId = queuedMessage.id,
            text = trimmed,
            attachmentIds = readyAttachments.map { it.id },
            replyToMessageId = if (isShell) null else replyToMessageId,
        )
        .map { editAttachments.clear(tabId) }
}

private const val KEY_ROUTE_PREFER_SSH = "nav_route_prefer_ssh"
private const val KEY_ROUTE_RETURN_KIND = "nav_route_return_kind"
private const val KEY_ROUTE_RETURN_PREFER_SSH = "nav_route_return_prefer_ssh"
private const val ROUTE_WORKSPACE = "workspace"
private const val ROUTE_CONNECT = "connect"
private const val ROUTE_SETTINGS = "settings"
private const val ROUTE_APPEARANCE = "appearance"

private const val KEY_REPLY_TARGETS = "reply_targets_by_tab"
private const val KEY_REPLY_MESSAGE_ID = "message_id"
private const val KEY_REPLY_ROLE = "role"
private const val KEY_REPLY_PREVIEW = "preview"

private const val KEY_NOTES_SELECTED = "notes_nav_selected"
private const val KEY_NOTES_FULL_KIND = "notes_nav_full_kind"
private const val KEY_NOTES_FULL_ID = "notes_nav_full_id"
private const val NOTES_FULL_NEW = "new"
private const val NOTES_FULL_EXISTING = "existing"

private fun persistRoute(savedStateHandle: SavedStateHandle?, route: AppRoute) {
    if (savedStateHandle == null) return
    when (route) {
        AppRoute.Workspace -> {
            savedStateHandle[KEY_ROUTE_KIND] = ROUTE_WORKSPACE
            savedStateHandle.remove<Boolean>(KEY_ROUTE_PREFER_SSH)
            savedStateHandle.remove<String>(KEY_ROUTE_RETURN_KIND)
            savedStateHandle.remove<Boolean>(KEY_ROUTE_RETURN_PREFER_SSH)
        }
        is AppRoute.Connect -> {
            savedStateHandle[KEY_ROUTE_KIND] = ROUTE_CONNECT
            savedStateHandle[KEY_ROUTE_PREFER_SSH] = route.preferSsh
            savedStateHandle.remove<String>(KEY_ROUTE_RETURN_KIND)
            savedStateHandle.remove<Boolean>(KEY_ROUTE_RETURN_PREFER_SSH)
        }
        is AppRoute.Settings -> {
            savedStateHandle[KEY_ROUTE_KIND] = ROUTE_SETTINGS
            savedStateHandle.remove<Boolean>(KEY_ROUTE_PREFER_SSH)
            persistSettingsReturnTo(savedStateHandle, route.returnTo)
        }
        is AppRoute.Appearance -> {
            savedStateHandle[KEY_ROUTE_KIND] = ROUTE_APPEARANCE
            savedStateHandle.remove<Boolean>(KEY_ROUTE_PREFER_SSH)
            persistSettingsReturnTo(savedStateHandle, route.returnTo.returnTo)
        }
    }
}

private fun persistSettingsReturnTo(savedStateHandle: SavedStateHandle, returnTo: AppRoute) {
    when (returnTo) {
        is AppRoute.Connect -> {
            savedStateHandle[KEY_ROUTE_RETURN_KIND] = ROUTE_CONNECT
            savedStateHandle[KEY_ROUTE_RETURN_PREFER_SSH] = returnTo.preferSsh
        }
        else -> {
            savedStateHandle[KEY_ROUTE_RETURN_KIND] = ROUTE_WORKSPACE
            savedStateHandle.remove<Boolean>(KEY_ROUTE_RETURN_PREFER_SSH)
        }
    }
}

private fun restoreSettingsReturnTo(
    savedStateHandle: SavedStateHandle,
    defaultRoute: AppRoute,
): AppRoute =
    if (savedStateHandle.get<String>(KEY_ROUTE_RETURN_KIND) == ROUTE_CONNECT) {
        AppRoute.Connect(
            preferSsh = savedStateHandle.get<Boolean>(KEY_ROUTE_RETURN_PREFER_SSH) == true,
        )
    } else {
        defaultRoute
    }

private fun restoreInitialRoute(
    savedStateHandle: SavedStateHandle?,
    hasValidConnection: Boolean,
): AppRoute {
    val defaultRoute = if (hasValidConnection) AppRoute.Workspace else AppRoute.Connect()
    val kind = savedStateHandle?.get<String>(KEY_ROUTE_KIND) ?: return defaultRoute
    return when (kind) {
        ROUTE_WORKSPACE -> defaultRoute
        ROUTE_CONNECT ->
            AppRoute.Connect(
                preferSsh = savedStateHandle.get<Boolean>(KEY_ROUTE_PREFER_SSH) == true,
            )
        ROUTE_SETTINGS ->
            AppRoute.Settings(returnTo = restoreSettingsReturnTo(savedStateHandle, defaultRoute))
        ROUTE_APPEARANCE ->
            AppRoute.Appearance(
                returnTo =
                    AppRoute.Settings(
                        returnTo = restoreSettingsReturnTo(savedStateHandle, defaultRoute),
                    ),
            )
        else -> defaultRoute
    }
}

private fun persistReplyTargets(
    savedStateHandle: SavedStateHandle?,
    targets: Map<String, MessageReplyRef>,
) {
    if (savedStateHandle == null) return
    if (targets.isEmpty()) {
        savedStateHandle.remove<Bundle>(KEY_REPLY_TARGETS)
        return
    }
    val root = Bundle()
    for ((tabId, ref) in targets) {
        val entry =
            Bundle().apply {
                putString(KEY_REPLY_MESSAGE_ID, ref.messageId)
                putString(KEY_REPLY_ROLE, ref.role.wireValue)
                putString(KEY_REPLY_PREVIEW, ref.preview)
            }
        root.putBundle(tabId, entry)
    }
    savedStateHandle[KEY_REPLY_TARGETS] = root
}

private fun restoreReplyTargets(savedStateHandle: SavedStateHandle?): Map<String, MessageReplyRef> {
    val root = savedStateHandle?.get<Bundle>(KEY_REPLY_TARGETS) ?: return emptyMap()
    if (root.isEmpty) return emptyMap()
    val out = LinkedHashMap<String, MessageReplyRef>(root.size())
    for (tabId in root.keySet()) {
        val entry = root.getBundle(tabId) ?: continue
        val messageId =
            entry.getString(KEY_REPLY_MESSAGE_ID)?.takeIf { it.isNotEmpty() } ?: continue
        val role =
            entry.getString(KEY_REPLY_ROLE)?.let(MessageRole::fromWireValue)
                ?: MessageRole.ASSISTANT
        val preview = entry.getString(KEY_REPLY_PREVIEW).orEmpty()
        out[tabId] = MessageReplyRef(messageId = messageId, role = role, preview = preview)
    }
    return out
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

    private val _isRefreshingAgents = MutableStateFlow(false)
    val isRefreshingAgents: StateFlow<Boolean> = _isRefreshingAgents.asStateFlow()

    private val directoryCacheLock = Any()
    private var directoryCacheEndpoint: Pair<String, Int>? = null
    private val directoryCache =
        object : LinkedHashMap<String, FsListResponse>(DIRECTORY_CACHE_MAX_ENTRIES, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, FsListResponse>?,
            ): Boolean = size > DIRECTORY_CACHE_MAX_ENTRIES
        }

    /** Opens a terminal tab that signs in to [tabId]'s agent. */
    fun openSignInTab(tabId: String) {
        scope.launch { repo.openSignInTab(tabId) }
    }

    /** Re-probes installed coding-agent binaries on the VM and updates [ServerInfo]. */
    fun refreshAgents() {
        if (_isRefreshingAgents.value) return
        scope.launch {
            _isRefreshingAgents.value = true
            try {
                repo.refreshServerInfo(refreshAgents = true)
            } finally {
                _isRefreshingAgents.value = false
            }
        }
    }

    /** Opens a terminal tab running the official remote installer for [agent]. */
    fun installAgent(agent: AgentKind, onOpened: () -> Unit = {}) {
        if (_isCreating.value) return
        scope.launch {
            _isCreating.value = true
            _error.value = null
            try {
                repo
                    .openInstallHarnessTab(agent)
                    .onSuccess {
                        _error.value = null
                        onOpened()
                    }
                    .onFailure { err ->
                        _error.value = err.message ?: "Failed to open the installer terminal"
                    }
            } finally {
                _isCreating.value = false
            }
        }
    }

    suspend fun updateTabCwd(tabId: String, cwd: String): Result<TabRecord> =
        repo.updateTab(
            tabId = tabId,
            request = UpdateTabRequest(cwd = cwd.trim()),
            showErrorBanner = false,
        )

    fun clearError() {
        _error.value = null
    }

    fun cachedDirectories(path: String?): FsListResponse? {
        val key = path?.let(::normalizeFsPath)?.takeIf { it.isNotEmpty() } ?: return null
        val endpoint = currentEndpoint()
        synchronized(directoryCacheLock) {
            if (directoryCacheEndpoint != endpoint) {
                directoryCache.clear()
                directoryCacheEndpoint = endpoint
                return null
            }
            return directoryCache[key]
        }
    }

    suspend fun loadInitialDirectories(preferredPath: String?): Result<FsListResponse> {
        val endpoint = currentEndpoint()
        return repo.loadInitialDirectories(preferredPath).onSuccess { listing ->
            recordDirectoryListing(
                endpoint = endpoint,
                requestedPath = preferredPath,
                listing = listing,
            )
        }
    }

    suspend fun loadDirectories(
        path: String?,
        query: String? = null,
        limit: Int? = null,
    ): Result<FsListResponse> {
        val endpoint = currentEndpoint()
        return repo.listDirectories(path, query = query, limit = limit).onSuccess { listing ->
            if (query.isNullOrBlank() && limit == null) {
                recordDirectoryListing(
                    endpoint = endpoint,
                    requestedPath = path,
                    listing = listing,
                )
            }
        }
    }

    private fun currentEndpoint(): Pair<String, Int> {
        val cfg = repo.chromeState.value.config
        return cfg.host.trim() to cfg.port
    }

    private fun recordDirectoryListing(
        endpoint: Pair<String, Int>,
        requestedPath: String?,
        listing: FsListResponse,
    ) {
        val requestedKey = requestedPath?.let(::normalizeFsPath)?.takeIf { it.isNotEmpty() }
        val resolvedKey = normalizeFsPath(listing.path).takeIf { it.isNotEmpty() }
        synchronized(directoryCacheLock) {
            if (currentEndpoint() != endpoint) return
            if (directoryCacheEndpoint != endpoint) {
                directoryCache.clear()
                directoryCacheEndpoint = endpoint
            }
            if (requestedKey != null && requestedKey != resolvedKey) {
                directoryCache.remove(requestedKey)
            }
            if (listing.exists == false) {
                if (resolvedKey != null) {
                    directoryCache.remove(resolvedKey)
                }
                return
            }
            if (resolvedKey != null) {
                directoryCache[resolvedKey] = listing
            }
        }
    }

    private companion object {
        const val DIRECTORY_CACHE_MAX_ENTRIES = 16
    }

    fun createTab(
        agent: AgentKind,
        cwd: String?,
        permissionMode: PermissionMode,
        title: String?,
        model: String? = null,
        systemPrompt: String? = null,
        shellMode: ShellMode? = null,
        attachedNoteIds: List<String> = emptyList(),
        attachedNotes: List<com.appevol.agentsterm.data.ReminderNote> = emptyList(),
        onTabCreated: (com.appevol.agentsterm.data.TabRecord) -> Unit = {},
        onCreated: () -> Unit = {},
    ) {
        if (_isCreating.value) return
        scope.launch {
            _isCreating.value = true
            _error.value = null
            try {
                val effectiveShellMode = if (agent.isShell) shellMode else null
                val effectiveCwd =
                    if (effectiveShellMode == ShellMode.PTY) {
                        null
                    } else {
                        cwd?.takeIf { it.isNotBlank() }
                    }
                val res =
                    repo.createTab(
                        CreateTabRequest(
                            agent = agent,
                            title = title?.takeIf { it.isNotBlank() },
                            cwd = effectiveCwd,
                            permissionMode = permissionMode,
                            model = model?.trim()?.takeIf { it.isNotEmpty() },
                            systemPrompt =
                                if (agent.isShell) null else systemPrompt?.trim().orEmpty(),
                            shellMode = effectiveShellMode,
                            attachedNoteIds =
                                if (agent.isShell || attachedNoteIds.isEmpty()) null
                                else attachedNoteIds,
                            attachedNotes =
                                if (agent.isShell || attachedNotes.isEmpty()) null
                                else attachedNotes,
                        ),
                    )
                res.onSuccess { tab ->
                        _error.value = null
                        onTabCreated(tab)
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
    private val savedStateHandle: SavedStateHandle? = null,
    private val showWorkspace: () -> Unit,
) {
    private val _isNotesSelected =
        MutableStateFlow(savedStateHandle?.get<Boolean>(KEY_NOTES_SELECTED) == true)
    val isNotesSelected: StateFlow<Boolean> = _isNotesSelected.asStateFlow()

    private val _fullModeTarget = MutableStateFlow(restoreFullModeTarget(savedStateHandle))
    val fullModeTarget: StateFlow<NoteFullModeTarget?> = _fullModeTarget.asStateFlow()

    fun selectNotesTab() {
        _isNotesSelected.value = true
        savedStateHandle?.set(KEY_NOTES_SELECTED, true)
        showWorkspace()
    }

    fun openNoteInFullMode(noteId: String) {
        _isNotesSelected.value = true
        val target = NoteFullModeTarget.Existing(noteId)
        _fullModeTarget.value = target
        persistTarget(isSelected = true, target = target)
        showWorkspace()
    }

    fun openNewNoteEditor() {
        _isNotesSelected.value = true
        val target = NoteFullModeTarget.New
        _fullModeTarget.value = target
        persistTarget(isSelected = true, target = target)
        showWorkspace()
    }

    fun closeFullMode() {
        _fullModeTarget.value = null
        persistTarget(isSelected = _isNotesSelected.value, target = null)
    }

    fun exitNotes() {
        _isNotesSelected.value = false
        _fullModeTarget.value = null
        persistTarget(isSelected = false, target = null)
    }

    private fun persistTarget(isSelected: Boolean, target: NoteFullModeTarget?) {
        val handle = savedStateHandle ?: return
        handle[KEY_NOTES_SELECTED] = isSelected
        when (target) {
            null -> {
                handle.remove<String>(KEY_NOTES_FULL_KIND)
                handle.remove<String>(KEY_NOTES_FULL_ID)
            }
            NoteFullModeTarget.New -> {
                handle[KEY_NOTES_FULL_KIND] = NOTES_FULL_NEW
                handle.remove<String>(KEY_NOTES_FULL_ID)
            }
            is NoteFullModeTarget.Existing -> {
                handle[KEY_NOTES_FULL_KIND] = NOTES_FULL_EXISTING
                handle[KEY_NOTES_FULL_ID] = target.noteId
            }
        }
    }

    private companion object {
        fun restoreFullModeTarget(savedStateHandle: SavedStateHandle?): NoteFullModeTarget? {
            if (savedStateHandle == null) return null
            return when (savedStateHandle.get<String>(KEY_NOTES_FULL_KIND)) {
                NOTES_FULL_NEW -> NoteFullModeTarget.New
                NOTES_FULL_EXISTING ->
                    savedStateHandle
                        .get<String>(KEY_NOTES_FULL_ID)
                        ?.takeIf { it.isNotEmpty() }
                        ?.let(NoteFullModeTarget::Existing)
                else -> null
            }
        }
    }
}

/**
 * Caches the latest detailed host health snapshot per `(host, port)` and deduplicates in-flight
 * refreshes so opening `HostHealthDetailsSheet` can prefetch in parallel with drawer close and
 * render warm data on frame 0 without layout jumps.
 */
class HostHealthDetailsController(
    private val repo: AgentsTermRepository,
    private val scope: CoroutineScope,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private var cachedEndpoint: Pair<String, Int>? = null
    private var cachedDetails: HostHealthDetailsResponse? = null
    private var cachedAtMs: Long = Long.MIN_VALUE
    private var inFlightEndpoint: Pair<String, Int>? = null
    private var inFlightDeferred: Deferred<Result<HostHealthDetailsResponse>>? = null

    fun cachedDetails(): HostHealthDetailsResponse? {
        val endpoint = currentEndpoint()
        synchronized(lock) {
            if (cachedEndpoint != endpoint) {
                cachedDetails = null
                cachedAtMs = Long.MIN_VALUE
                cachedEndpoint = endpoint
                return null
            }
            return cachedDetails
        }
    }

    /** True when the sheet should show a loading indicator on initial open. */
    fun needsRefreshForOpen(): Boolean {
        val endpoint = currentEndpoint()
        val now = clockMs()
        synchronized(lock) {
            if (inFlightDeferred?.isActive == true && inFlightEndpoint == endpoint) return true
            if (cachedEndpoint != endpoint || cachedDetails == null) return true
            val age = now - cachedAtMs
            return age < 0L || age >= OPEN_FRESHNESS_WINDOW_MS
        }
    }

    /** Starts a background refresh if one is not already active for the current endpoint. */
    fun prefetch() {
        val endpoint = currentEndpoint()
        if (endpoint.first.isEmpty()) return
        getOrStartFetch(endpoint, forceRefresh = false)
    }

    /**
     * Loads details for an opening sheet: reuses a fresh prefetch/cache hit within
     * [OPEN_FRESHNESS_WINDOW_MS], otherwise joins any active fetch or starts a new one.
     */
    suspend fun loadForOpen(): Result<HostHealthDetailsResponse> =
        fetchDetails(forceRefresh = false)

    /** Joins any active fetch for the current endpoint or starts a fresh one. */
    suspend fun fetchDetails(forceRefresh: Boolean = true): Result<HostHealthDetailsResponse> {
        val endpoint = currentEndpoint()
        if (!forceRefresh) {
            val fresh = freshCachedFor(endpoint)
            if (fresh != null) return Result.success(fresh)
        }
        return getOrStartFetch(endpoint, forceRefresh = forceRefresh).await()
    }

    private fun freshCachedFor(endpoint: Pair<String, Int>): HostHealthDetailsResponse? {
        val now = clockMs()
        synchronized(lock) {
            if (inFlightDeferred?.isActive == true && inFlightEndpoint == endpoint) return null
            if (cachedEndpoint != endpoint) return null
            val details = cachedDetails ?: return null
            val age = now - cachedAtMs
            return if (age in 0L until OPEN_FRESHNESS_WINDOW_MS) details else null
        }
    }

    private fun getOrStartFetch(
        endpoint: Pair<String, Int>,
        forceRefresh: Boolean,
    ): Deferred<Result<HostHealthDetailsResponse>> {
        val toStart: Deferred<Result<HostHealthDetailsResponse>>
        synchronized(lock) {
            val active = inFlightDeferred
            if (active != null && active.isActive && inFlightEndpoint == endpoint) {
                return active
            }
            if (!forceRefresh) {
                val now = clockMs()
                val existing = cachedDetails
                val age = now - cachedAtMs
                if (
                    cachedEndpoint == endpoint &&
                        existing != null &&
                        age in 0L until OPEN_FRESHNESS_WINDOW_MS
                ) {
                    return CompletableDeferred(Result.success(existing))
                }
            }
            var created: Deferred<Result<HostHealthDetailsResponse>>? = null
            val deferred =
                scope.async(start = CoroutineStart.LAZY) {
                    try {
                        val result = repo.fetchHostHealthDetails()
                        result.onSuccess { resp -> recordSuccess(endpoint, resp) }
                        result
                    } finally {
                        synchronized(lock) {
                            if (inFlightDeferred === created) {
                                inFlightDeferred = null
                                inFlightEndpoint = null
                            }
                        }
                    }
                }
            created = deferred
            inFlightEndpoint = endpoint
            inFlightDeferred = deferred
            toStart = deferred
        }
        toStart.start()
        return toStart
    }

    private fun recordSuccess(endpoint: Pair<String, Int>, details: HostHealthDetailsResponse) {
        val now = clockMs()
        synchronized(lock) {
            if (currentEndpoint() != endpoint) return
            cachedEndpoint = endpoint
            cachedDetails = details
            cachedAtMs = now
        }
    }

    private fun currentEndpoint(): Pair<String, Int> {
        val cfg = repo.chromeState.value.config
        return cfg.host.trim() to cfg.port
    }

    companion object {
        internal const val OPEN_FRESHNESS_WINDOW_MS = 1_500L
    }
}

private fun workspaceVisibleFlow(
    route: StateFlow<AppRoute>,
    isInForeground: StateFlow<Boolean>,
    scope: CoroutineScope,
): StateFlow<Boolean> =
    combine(route, isInForeground) { currentRoute, inForeground ->
            currentRoute == AppRoute.Workspace && inForeground
        }
        .stateIn(
            scope = scope,
            started = SharingStarted.Eagerly,
            initialValue = route.value == AppRoute.Workspace && isInForeground.value,
        )

private fun observeNetworkConnectivity(
    scope: CoroutineScope,
    monitor: NetworkConnectivityMonitor,
    onNetworkChanged: (isOnline: Boolean, networkChanged: Boolean) -> Unit,
) {
    if (!monitor.isOnline) {
        onNetworkChanged(false, false)
    }
    scope.launch {
        monitor.events.collect { event ->
            val (isOnline, networkChanged) =
                when (event) {
                    NetworkConnectivityEvent.Lost -> false to false
                    NetworkConnectivityEvent.Available -> true to false
                    NetworkConnectivityEvent.Changed,
                    NetworkConnectivityEvent.VpnChanged -> true to true
                }
            onNetworkChanged(isOnline, networkChanged)
        }
    }
}
