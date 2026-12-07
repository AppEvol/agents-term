package com.appevol.agentsterm.ui

import androidx.activity.compose.ReportDrawnWhen
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.appevol.agentsterm.R
import com.appevol.agentsterm.connect.ConnectScreen
import com.appevol.agentsterm.connect.ConnectScreenActions
import com.appevol.agentsterm.connect.ConnectScreenState
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.DEFAULT_MAX_SKILLS_PER_MESSAGE
import com.appevol.agentsterm.data.ModelSlashCommand
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.attachmentLimitsForTab
import com.appevol.agentsterm.data.formatModelChipLabel
import com.appevol.agentsterm.data.isShell
import com.appevol.agentsterm.data.parseModelSlashCommand
import com.appevol.agentsterm.data.resolveAgentModelCatalog
import com.appevol.agentsterm.data.resolveDefaultSystemPrompt
import com.appevol.agentsterm.data.resolveModelIdFromQuery
import com.appevol.agentsterm.data.resolveTabTaskSummary
import com.appevol.agentsterm.debug.captureWindowScreenshotBase64
import com.appevol.agentsterm.skills.ComposerSkills
import com.appevol.agentsterm.skills.SkillRegistry
import com.appevol.agentsterm.skills.skillsEnabledForTab
import com.appevol.agentsterm.ui.chat.ComposerAttachments
import com.appevol.agentsterm.ui.settings.SettingsDebugActions
import com.appevol.agentsterm.ui.settings.SettingsDebugState
import com.appevol.agentsterm.ui.settings.SettingsScreen
import com.appevol.agentsterm.ui.settings.findActivityOrNull
import com.appevol.agentsterm.ui.terminal.terminalThemePalette
import com.appevol.agentsterm.ui.workspace.WorkspaceActions
import com.appevol.agentsterm.ui.workspace.WorkspaceChatActions
import com.appevol.agentsterm.ui.workspace.WorkspaceChromeUiState
import com.appevol.agentsterm.ui.workspace.WorkspaceModalHost
import com.appevol.agentsterm.ui.workspace.WorkspaceNavigationShell
import com.appevol.agentsterm.ui.workspace.WorkspaceScaffold
import com.appevol.agentsterm.ui.workspace.dismissSoftKeyboard
import com.appevol.agentsterm.ui.workspace.rememberActiveDraft
import com.appevol.agentsterm.updates.DaemonUpdateActions
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgentsTermApp(viewModel: MainViewModel) {
    val state by viewModel.chromeState.collectAsStateWithLifecycle()
    val activeDraft = rememberActiveDraft(state)
    val route by viewModel.route.collectAsStateWithLifecycle()
    val isTesting by viewModel.isTestingConnection.collectAsStateWithLifecycle()
    val pendingPairing by viewModel.pendingPairingConfig.collectAsStateWithLifecycle()
    val pendingSshAutofill by viewModel.pendingSshAutofill.collectAsStateWithLifecycle()
    val sshProfile by viewModel.sshProfile.collectAsStateWithLifecycle()
    val bootstrapState by viewModel.bootstrapState.collectAsStateWithLifecycle()
    val debugSettings by viewModel.debugSettings.collectAsStateWithLifecycle()
    val ptyTheme by viewModel.ptyTheme.collectAsStateWithLifecycle()
    val ptyPalette = terminalThemePalette(ptyTheme)
    LaunchedEffect(ptyPalette) { viewModel.ptySessions.updatePalette(ptyPalette) }
    val appTheme by viewModel.appTheme.collectAsStateWithLifecycle()
    val pendingAttachments by viewModel.attachments.pendingByTab.collectAsStateWithLifecycle()
    val activeSkillIdsByTab by viewModel.skills.activeIdsByTab.collectAsStateWithLifecycle()
    // Null hides Camera/Photos on shell tabs.
    val activeTabId = state.activeTab?.id
    val activeTabAgent = state.activeTab?.agent
    val composerAttachments =
        remember(activeTabId, activeTabAgent, state.serverInfo?.attachments, pendingAttachments) {
            val tab = state.activeTab
            attachmentLimitsForTab(state.serverInfo, tab)?.let { limits ->
                ComposerAttachments(
                    limits = limits,
                    pending = pendingAttachments[tab?.id].orEmpty(),
                    onAttach = { uris ->
                        tab?.let { viewModel.attachments.attach(it.id, uris, limits) }
                    },
                    onRemove = { localId ->
                        tab?.let { viewModel.attachments.remove(it.id, localId) }
                    },
                )
            }
        }
    // Null hides Skills on shell tabs.
    val composerSkills =
        remember(activeTabId, activeTabAgent, state.serverInfo, activeSkillIdsByTab) {
            val tab = state.activeTab
            if (skillsEnabledForTab(tab)) {
                val tabId = requireNotNull(tab).id
                val maxSkills =
                    state.serverInfo?.skills?.maxPerMessage ?: DEFAULT_MAX_SKILLS_PER_MESSAGE
                val active =
                    SkillRegistry.resolveAll(activeSkillIdsByTab[tabId].orEmpty()).filter {
                        it.isAvailable(state.serverInfo)
                    }
                ComposerSkills(
                    allSkills = SkillRegistry.all,
                    active = active,
                    serverInfo = state.serverInfo,
                    onToggle = { skillId ->
                        viewModel.skills.toggle(tabId, skillId, maxPerMessage = maxSkills)
                    },
                    onRemove = { skillId -> viewModel.skills.remove(tabId, skillId) },
                )
            } else {
                null
            }
        }
    val daemonUpdateUiState by
        viewModel.daemonUpdateController.uiState.collectAsStateWithLifecycle()
    val appUpdateState by viewModel.appUpdateController.uiState.collectAsStateWithLifecycle()
    val daemonUpdateActions =
        remember(viewModel) {
            DaemonUpdateActions(
                onStartSelfUpdate = {
                    viewModel.daemonUpdateController.startUpdateForCurrentDaemon()
                },
                onRestartNow = { viewModel.daemonUpdateController.forceRestartForCurrentDaemon() },
                onCancelPendingUpdate = { viewModel.daemonUpdateController.cancelPendingUpdate() },
                onRollbackDaemon = { viewModel.daemonUpdateController.rollbackDaemon() },
                onDismissUpdateError = { viewModel.daemonUpdateController.dismissError() },
                onDismissAutoRollbackError = { key ->
                    viewModel.daemonUpdateController.dismissAutoRollbackNotice(key)
                },
                onOpenSshSetup = { viewModel.openConnectionSettings(preferSsh = true) },
                onStartSshBreakglassRollback = { cfg ->
                    viewModel.daemonUpdateController.startSshBreakglassRollback(cfg)
                },
                onClearSshRollbackState = {
                    viewModel.daemonUpdateController.clearSshRollbackState()
                },
            )
        }
    val connectActions =
        remember(viewModel) {
            ConnectScreenActions(
                onCancel = { viewModel.closeConnectionSettingsIfConfigured() },
                onConnect = { viewModel.connectToVm(it) },
                onStartSshBootstrap = { viewModel.sshBootstrapController.start(it) },
                onCancelSshBootstrap = { viewModel.sshBootstrapController.cancel() },
                onConfirmUnknownHostKey = {
                    viewModel.sshBootstrapController.confirmUnknownHostKeyAndConnect(it)
                },
                onDismissUnknownHostKey = {
                    viewModel.sshBootstrapController.dismissUnknownHostKeyConfirmation()
                },
                onTrustNewHostKeyAndRetry = {
                    viewModel.sshBootstrapController.trustChangedHostKeyAndRetry(it)
                },
                onConsumedPendingPairing = { viewModel.clearPendingPairingConfig() },
                onConsumedPendingSshAutofill = { viewModel.clearPendingSshAutofill() },
                onOpenAppSettings = { viewModel.openAppSettings() },
            )
        }

    val isFirstContentReady =
        when (route) {
            is AppRoute.Connect,
            is AppRoute.Settings -> true

            AppRoute.Workspace -> {
                val active = state.activeTab
                when {
                    active != null -> active.id !in state.loadingTabIds
                    state.connectionState == ConnectionState.CONNECTED -> true
                    state.connectionState == ConnectionState.ERROR ||
                        state.connectionState == ConnectionState.AUTH_ERROR -> true

                    else -> false
                }
            }
        }
    ReportDrawnWhen { isFirstContentReady }

    when (val currentRoute = route) {
        is AppRoute.Settings -> {
            val debugUploadState by viewModel.debugUploadState.collectAsStateWithLifecycle()
            val debugEventCount by viewModel.debugEventCount.collectAsStateWithLifecycle()
            val debugEventRevision by viewModel.debugEventRevision.collectAsStateWithLifecycle()
            val hasLastCrash by viewModel.hasLastCrash.collectAsStateWithLifecycle()
            val cachedSettingsScreenshot by
                viewModel.cachedSettingsScreenshot.collectAsStateWithLifecycle()
            SettingsScreen(
                workspaceState = state,
                sshProfile = sshProfile,
                debugState =
                    SettingsDebugState(
                        settings = debugSettings,
                        uploadState = debugUploadState,
                        eventCount = debugEventCount,
                        eventRevision = debugEventRevision,
                        hasLastCrash = hasLastCrash,
                        cachedWorkspaceScreenshotBase64 = cachedSettingsScreenshot,
                        recentEventsProvider = { viewModel.recentDebugEvents() },
                    ),
                debugActions =
                    SettingsDebugActions(
                        onUpdateSettings = { viewModel.updateDebugSettings(it) },
                        onUploadDumpToVm = { note, shot ->
                            viewModel.uploadDebugDumpToVm(note = note, screenshotBase64 = shot)
                        },
                        onExportOfflineZip = { note, shot ->
                            viewModel.createOfflineDebugZip(note = note, screenshotBase64 = shot)
                        },
                        onClearBuffer = { viewModel.clearDebugLogs() },
                    ),
                appTheme = appTheme,
                ptyTheme = ptyTheme,
                onSelectPtyTheme = viewModel::setPtyTheme,
                onSelectTheme = { viewModel.setAppTheme(it) },
                onBack = { viewModel.closeAppSettings() },
                onOpenVmConnection = { viewModel.openConnectionSettings() },
                onUpdateDaemon = { viewModel.openDaemonUpdate() },
                daemonUpdateUiState = daemonUpdateUiState,
                daemonUpdateActions = daemonUpdateActions,
                appUpdateState = appUpdateState,
                onCheckForAppUpdates = { viewModel.appUpdateController.checkNow() },
            )
            return
        }

        is AppRoute.Connect -> {
            ConnectScreen(
                state =
                    ConnectScreenState(
                        initialConfig = state.config,
                        sshProfile = sshProfile,
                        bootstrapState = bootstrapState,
                        pendingPairing = pendingPairing,
                        pendingSshAutofill = pendingSshAutofill,
                        isTesting = isTesting,
                        errorMessage = state.connectionError,
                        canCancel = state.config.isValid,
                        preferSshMode =
                            currentRoute.preferSsh ||
                                (state.connectionState == ConnectionState.AUTH_ERROR &&
                                    sshProfile.username.isNotBlank()),
                    ),
                actions = connectActions,
            )
            return
        }

        AppRoute.Workspace -> Unit
    }

    val context = LocalContext.current
    val resources = LocalResources.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val view = LocalView.current
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var activeModal by remember { mutableStateOf<WorkspaceModal?>(null) }
    var showOverflowMenu by remember { mutableStateOf(false) }
    val openingAppSettings = remember { mutableStateOf(false) }
    var taskSummaryTabId by remember { mutableStateOf<String?>(null) }
    var taskSummaryAllowEmpty by remember { mutableStateOf(false) }
    val activeTabDefaultSystemPrompt =
        remember(
            state.serverInfo?.defaultSystemPrompt,
            state.serverInfo?.defaultSystemPromptFullAccess,
            state.activeTab?.permissionMode,
        ) {
            resolveDefaultSystemPrompt(
                state.serverInfo,
                permissionMode = state.activeTab?.permissionMode ?: PermissionMode.FULL_ACCESS,
            )
        }

    LaunchedEffect(state.bannerMessage) {
        val msg = state.bannerMessage
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            viewModel.clearBanner()
        }
    }

    val openModelPickerForActiveTab =
        remember(viewModel) {
            {
                val currentState = viewModel.chromeState.value
                val current = currentState.activeTab
                if (current != null && !current.agent.isShell) {
                    activeModal = WorkspaceModal.ModelPicker
                    val serverAgent =
                        currentState.serverInfo?.agents?.firstOrNull { it.type == current.agent }
                    if (serverAgent == null || serverAgent.models.isEmpty()) {
                        viewModel.refreshModelsForAgent(current.agent, forceRefresh = false)
                    }
                }
            }
        }

    val workspaceActions =
        remember(
            viewModel,
            scope,
            snackbarHostState,
            drawerState,
            context,
            resources,
            focusManager,
            keyboardController,
            view,
        ) {
            fun openRecentlyClosedSheet() {
                activeModal = WorkspaceModal.RecentlyClosed
                viewModel.refreshClosedTabs()
            }

            fun isSummaryCurrentlyVisibleFor(tabId: String): Boolean {
                if (taskSummaryTabId != tabId) return false
                val fullState = viewModel.state.value
                val tab = fullState.tabs.firstOrNull { it.id == tabId } ?: return false
                val summary = resolveTabTaskSummary(tab, fullState.messagesByTab[tabId].orEmpty())
                return summary != null || taskSummaryAllowEmpty
            }

            WorkspaceActions(
                onToggleOverflow = { open ->
                    showOverflowMenu = open
                    if (open) viewModel.appUpdateController.checkIfDue()
                },
                onOpenAppUpdate = { activeModal = WorkspaceModal.AppUpdate },
                onOpenDrawer = {
                    dismissSoftKeyboard(focusManager, keyboardController, view)
                    scope.launch { drawerState.open() }
                },
                onNewTab = {
                    viewModel.newTabController.clearError()
                    activeModal = WorkspaceModal.NewTab
                },
                onQuickDebugDump = {
                    scope.launch {
                        val screenshotBase64 =
                            if (viewModel.debugSettings.value.includeScreenshot) {
                                captureWindowScreenshotBase64(context.findActivityOrNull())
                            } else {
                                null
                            }
                        activeModal =
                            WorkspaceModal.QuickDebugDump(screenshotBase64 = screenshotBase64)
                    }
                },
                onSelectTab = { tabId ->
                    val currentId = viewModel.chromeState.value.activeTab?.id
                    if (tabId == currentId) {
                        if (isSummaryCurrentlyVisibleFor(tabId)) {
                            taskSummaryTabId = null
                            taskSummaryAllowEmpty = false
                        } else {
                            dismissSoftKeyboard(focusManager, keyboardController, view)
                            taskSummaryTabId = tabId
                            taskSummaryAllowEmpty = true
                        }
                    } else {
                        dismissSoftKeyboard(focusManager, keyboardController, view)
                        viewModel.selectTab(tabId)
                        taskSummaryTabId = tabId
                        taskSummaryAllowEmpty = false
                    }
                },
                onToggleTaskSummary = {
                    val currentId = viewModel.chromeState.value.activeTab?.id
                    if (currentId != null) {
                        if (isSummaryCurrentlyVisibleFor(currentId)) {
                            taskSummaryTabId = null
                            taskSummaryAllowEmpty = false
                        } else {
                            dismissSoftKeyboard(focusManager, keyboardController, view)
                            taskSummaryTabId = currentId
                            taskSummaryAllowEmpty = true
                        }
                    }
                },
                onDismissTaskSummary = {
                    taskSummaryTabId = null
                    taskSummaryAllowEmpty = false
                },
                onRenameTab = { activeModal = WorkspaceModal.RenameTab },
                onChangePermission = { activeModal = WorkspaceModal.PermissionMode },
                onChangeSystemPrompt = { activeModal = WorkspaceModal.SystemPrompt },
                onChangeModel = openModelPickerForActiveTab,
                onTogglePinTab = { tab, pin ->
                    viewModel.updateTabPinned(tab.id, pin) { updated ->
                        scope.launch {
                            snackbarHostState.currentSnackbarData?.dismiss()
                            snackbarHostState.showSnackbar(
                                resources.getString(
                                    if (pin) {
                                        R.string.snackbar_tab_pinned
                                    } else {
                                        R.string.snackbar_tab_unpinned
                                    },
                                    updated.title,
                                ),
                            )
                        }
                    }
                },
                onToggleTaskDone = { tab, markDone ->
                    val nextStatus = if (markDone) TabStatus.DONE else TabStatus.IDLE
                    viewModel.updateTabStatus(tab.id, nextStatus) {
                        scope.launch {
                            snackbarHostState.showSnackbar(
                                if (markDone) "Tab marked as done" else "Tab marked as active",
                            )
                        }
                    }
                },
                onDeleteTab = { tabId ->
                    viewModel.deleteTab(tabId) { archived ->
                        if (archived != null) {
                            scope.launch {
                                snackbarHostState.currentSnackbarData?.dismiss()
                                val result =
                                    snackbarHostState.showSnackbar(
                                        message =
                                            resources.getString(
                                                R.string.snackbar_tab_closed,
                                                archived.title,
                                            ),
                                        actionLabel = resources.getString(R.string.action_undo),
                                        withDismissAction = true,
                                        duration = SnackbarDuration.Short,
                                    )
                                if (result == SnackbarResult.ActionPerformed) {
                                    viewModel.reviveClosedTab(archived.id)
                                }
                            }
                        }
                    }
                },
                onCloseFinishedTabs = {
                    viewModel.closeFinishedTabs { archived ->
                        scope.launch {
                            snackbarHostState.currentSnackbarData?.dismiss()
                            if (archived.size == 1) {
                                val only = archived.first()
                                val result =
                                    snackbarHostState.showSnackbar(
                                        message =
                                            resources.getString(
                                                R.string.snackbar_tab_closed,
                                                only.title,
                                            ),
                                        actionLabel = resources.getString(R.string.action_undo),
                                        withDismissAction = true,
                                        duration = SnackbarDuration.Short,
                                    )
                                if (result == SnackbarResult.ActionPerformed) {
                                    viewModel.reviveClosedTab(only.id)
                                }
                            } else {
                                val result =
                                    snackbarHostState.showSnackbar(
                                        message =
                                            resources.getQuantityString(
                                                R.plurals.snackbar_tabs_closed_count,
                                                archived.size,
                                                archived.size,
                                            ),
                                        actionLabel =
                                            resources.getString(
                                                R.string.action_recently_closed_tabs,
                                            ),
                                        withDismissAction = true,
                                        duration = SnackbarDuration.Short,
                                    )
                                if (result == SnackbarResult.ActionPerformed) {
                                    openRecentlyClosedSheet()
                                }
                            }
                        }
                    }
                },
                onOpenRecentlyClosed = ::openRecentlyClosedSheet,
                onOpenSettings = { viewModel.openConnectionSettings() },
                onUpdateDaemon = { viewModel.openDaemonUpdate() },
                onOpenAppSettings = {
                    val cfg = viewModel.debugSettings.value
                    if (cfg.enabled && cfg.includeScreenshot) {
                        if (!openingAppSettings.value) {
                            openingAppSettings.value = true
                            scope.launch {
                                try {
                                    val shot =
                                        captureWindowScreenshotBase64(context.findActivityOrNull())
                                    viewModel.openAppSettings(
                                        cachedWorkspaceScreenshotBase64 = shot,
                                    )
                                } finally {
                                    openingAppSettings.value = false
                                }
                            }
                        }
                    } else {
                        viewModel.openAppSettings()
                    }
                },
                onReconnect = { viewModel.reconnectNow() },
                onShowMessage = { msg -> scope.launch { snackbarHostState.showSnackbar(msg) } },
            )
        }

    val workspaceChatActions =
        remember(viewModel, scope, snackbarHostState, openModelPickerForActiveTab) {
            WorkspaceChatActions(
                onSendMessage = { rawText ->
                    val currentState = viewModel.chromeState.value
                    val current = currentState.activeTab
                    val modelCmd =
                        if (current != null && !current.agent.isShell) {
                            parseModelSlashCommand(rawText)
                        } else {
                            null
                        }
                    when (modelCmd) {
                        is ModelSlashCommand.OpenPicker -> openModelPickerForActiveTab()

                        is ModelSlashCommand.ResetToDefault -> {
                            if (current != null) {
                                viewModel.updateTabModel(current.id, null) {
                                    scope.launch {
                                        snackbarHostState.showSnackbar("Model reset to default")
                                    }
                                }
                            }
                        }

                        is ModelSlashCommand.SetModel -> {
                            if (current != null) {
                                val (models, _) =
                                    resolveAgentModelCatalog(
                                        current.agent,
                                        currentState.serverInfo?.agents.orEmpty(),
                                    )
                                val resolvedId =
                                    resolveModelIdFromQuery(modelCmd.modelQuery, models)
                                val label = formatModelChipLabel(resolvedId, models)
                                viewModel.updateTabModel(current.id, resolvedId) {
                                    scope.launch {
                                        snackbarHostState.showSnackbar("Model switched to $label")
                                    }
                                }
                            }
                        }

                        null -> viewModel.sendMessage(rawText)
                    }
                },
                onSendStdin = { data, eof -> viewModel.sendShellStdin(data = data, eof = eof) },
                onInterrupt = { viewModel.interruptActiveTab() },
                onForceInterrupt = { draftText ->
                    viewModel.interruptActiveTab(processQueue = true, text = draftText)
                },
                onRemoveQueuedMessage = { queuedId -> viewModel.removeQueuedMessage(queuedId) },
                onRetryPendingOutgoing = { mutId -> viewModel.retryPendingOutgoing(mutId) },
                onDismissPendingOutgoing = { mutId -> viewModel.dismissPendingOutgoing(mutId) },
                onRetryFullAccess = {
                    viewModel.retryLastUserPrompt(
                        overridePermissionMode = PermissionMode.FULL_ACCESS,
                    )
                },
                onSignIn = {
                    state.activeTab?.let { viewModel.newTabController.openSignInTab(it.id) }
                },
                onRetryLastPrompt = { viewModel.retryLastUserPrompt() },
                onOpenArtifact = { artifact ->
                    activeModal = WorkspaceModal.ArtifactViewer(artifact)
                },
                onShareArtifact = { artifact ->
                    activeModal = WorkspaceModal.ArtifactShare(artifact)
                },
                onRetryHistory = { viewModel.historyController.retryActiveTab() },
                onLoadOlderMessages = { viewModel.historyController.loadOlderForActiveTab() },
                onLoadToolDetails = { messageId, toolCallId, expectedStatus, force ->
                    viewModel.historyController.loadToolDetailsForActiveTab(
                        messageId = messageId,
                        toolCallId = toolCallId,
                        expectedStatus = expectedStatus,
                        force = force,
                    )
                },
                ptySessionProvider = { tabId, palette ->
                    viewModel.ptySessions.getOrCreate(
                        tabId,
                        viewModel.chromeState.value.config,
                        palette,
                    )
                },
            )
        }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isExpanded = maxWidth >= 840.dp
        val showTaskSummary = state.activeTab != null && taskSummaryTabId == state.activeTab?.id
        val scaffoldUiState =
            WorkspaceChromeUiState(
                debugSharingEnabled = debugSettings.enabled,
                showOverflowMenu = showOverflowMenu,
                showTaskSummary = showTaskSummary,
                showTaskSummaryWhenEmpty = taskSummaryAllowEmpty,
                defaultSystemPrompt = activeTabDefaultSystemPrompt,
                appUpdateState = appUpdateState,
                sshProfile = sshProfile,
                daemonUpdateUiState = daemonUpdateUiState,
                ptyPalette = ptyPalette,
            )

        WorkspaceNavigationShell(
            isExpanded = isExpanded,
            drawerState = drawerState,
            state = state,
            debugSharingEnabled = debugSettings.enabled,
            actions = workspaceActions,
        ) {
            WorkspaceScaffold(
                state = state,
                isExpanded = isExpanded,
                snackbarHostState = snackbarHostState,
                uiState = scaffoldUiState,
                actions = workspaceActions,
                chatActions = workspaceChatActions,
                daemonUpdateActions = daemonUpdateActions,
                activeMessagesFlow = viewModel.activeMessages,
                activePendingOutgoingFlow = viewModel.activePendingOutgoing,
                activeArtifactsFlow = viewModel.activeArtifacts,
                activeStatusDetailFlow = viewModel.activeStatusDetail,
                activeTabHistoryFlow = viewModel.historyController.activeTabHistoryState,
                toolCallDetailsFlow = viewModel.historyController.toolCallDetails,
                composerAttachments = composerAttachments,
                composerSkills = composerSkills,
                activeDraft = activeDraft,
            )
        }
    }

    WorkspaceModalHost(
        activeModal = activeModal,
        state = state,
        viewModel = viewModel,
        debugSettings = debugSettings,
        appUpdateState = appUpdateState,
        snackbarHostState = snackbarHostState,
        onDismiss = { activeModal = null },
    )
}
