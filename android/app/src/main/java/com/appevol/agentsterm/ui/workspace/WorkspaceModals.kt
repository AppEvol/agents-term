package com.appevol.agentsterm.ui.workspace

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.appevol.agentsterm.R
import com.appevol.agentsterm.artifacts.HtmlArtifactShareSheet
import com.appevol.agentsterm.artifacts.HtmlArtifactViewerDialog
import com.appevol.agentsterm.core.ui.R as CoreUiR
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.AgentUsageUiState
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.FsListResponse
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.ShellMode
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.data.agentLabel
import com.appevol.agentsterm.data.canChangeFolder
import com.appevol.agentsterm.data.folderName
import com.appevol.agentsterm.data.formatModelChipLabel
import com.appevol.agentsterm.data.isShell
import com.appevol.agentsterm.data.resolveAgentModelCatalog
import com.appevol.agentsterm.data.resolveDefaultSystemPrompt
import com.appevol.agentsterm.data.resolvePreferredNewTabCwd
import com.appevol.agentsterm.data.supportsGistPublish
import com.appevol.agentsterm.debug.DebugSharingSettings
import com.appevol.agentsterm.debug.shareDebugBundleFile
import com.appevol.agentsterm.reminders.ui.NotePickerSheet
import com.appevol.agentsterm.ui.MainViewModel
import com.appevol.agentsterm.ui.WorkspaceModal
import com.appevol.agentsterm.ui.desktop.DesktopViewerDialog
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.MonoFontFamily
import com.appevol.agentsterm.ui.theme.ThemedAlertDialog
import com.appevol.agentsterm.ui.theme.ThemedTextButton
import com.appevol.agentsterm.ui.theme.ThemedTextField
import com.appevol.agentsterm.ui.theme.themedCorner
import com.appevol.agentsterm.updates.AppUpdateDialog
import com.appevol.agentsterm.updates.AppUpdateUiState
import com.appevol.agentsterm.updates.openExternalUrl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@Composable
internal fun WorkspaceModalHost(
    activeModalState: State<WorkspaceModal?>,
    state: WorkspaceChromeState,
    viewModel: MainViewModel,
    debugSettings: DebugSharingSettings,
    appUpdateState: AppUpdateUiState,
    snackbarHostState: SnackbarHostState,
    actions: WorkspaceActions = WorkspaceActions(),
    onDismiss: () -> Unit,
) {
    val activeModal = activeModalState.value
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()

    LaunchedEffect(activeModal) {
        val isNewTabModal =
            activeModal == WorkspaceModal.NewTab || activeModal is WorkspaceModal.ForkTabWithNotes
        if (!isNewTabModal && viewModel.createTabError.value != null) {
            viewModel.newTabController.clearError()
        }
    }

    when (val modal = activeModal) {
        null -> Unit

        WorkspaceModal.RecentlyClosed -> {
            val isRefreshingClosedTabs by
                viewModel.closedTabsController.isRefreshing.collectAsStateWithLifecycle()
            val revivingTabId by
                viewModel.closedTabsController.revivingTabId.collectAsStateWithLifecycle()
            RecentlyClosedTabsSheet(
                closedTabs = state.closedTabs,
                canReviveTab = state.canCreateTab,
                isRefreshing = isRefreshingClosedTabs,
                revivingTabId = revivingTabId,
                onRefresh = { viewModel.closedTabsController.refresh() },
                onRevive = { tabId ->
                    viewModel.closedTabsController.revive(tabId) { revived ->
                        onDismiss()
                        scope.launch {
                            snackbarHostState.currentSnackbarData?.dismiss()
                            snackbarHostState.showSnackbar(
                                resources.getString(R.string.snackbar_tab_revived, revived.title),
                            )
                        }
                    }
                },
                onDismiss = onDismiss,
                availableAgents = state.serverInfo?.agents.orEmpty(),
            )
        }

        WorkspaceModal.NewTab,
        is WorkspaceModal.ForkTabWithNotes -> {
            val preselectedNoteIds =
                (modal as? WorkspaceModal.ForkTabWithNotes)?.preselectedNoteIds.orEmpty()
            val createTabError by viewModel.createTabError.collectAsStateWithLifecycle()
            val isCreatingTab by viewModel.isCreatingTab.collectAsStateWithLifecycle()
            val isRefreshingAgents by
                viewModel.newTabController.isRefreshingAgents.collectAsStateWithLifecycle()
            val notes by viewModel.reminders.notes.collectAsStateWithLifecycle()
            LaunchedEffect(modal) { viewModel.newTabController.refreshAgents() }
            val tabTitlesById = remember(state.tabs) { state.tabs.associate { it.id to it.title } }
            val defaultCwd =
                resolvePreferredNewTabCwd(
                    lastCwd = state.lastCwd,
                    activeTabCwd = state.activeTab?.cwd,
                    homeCwd = state.serverInfo?.defaultCwd,
                )
            val initialFsListing =
                remember(viewModel, defaultCwd) {
                    viewModel.newTabController.cachedDirectories(defaultCwd)
                }
            val dismissRequestedState = remember(modal) { mutableStateOf(false) }
            val serverInfo = state.serverInfo
            val defaultSystemPromptForMode =
                remember(serverInfo) {
                    { mode: PermissionMode ->
                        resolveDefaultSystemPrompt(serverInfo, permissionMode = mode)
                    }
                }
            val onLoadInitialDirectories =
                remember(viewModel) {
                    val controller = viewModel.newTabController
                    val loader: suspend (String?) -> Result<FsListResponse> = { path ->
                        controller.loadInitialDirectories(path)
                    }
                    loader
                }
            val onLoadDirectories =
                remember(viewModel) {
                    val controller = viewModel.newTabController
                    val loader: suspend (String?) -> Result<FsListResponse> = { path ->
                        controller.loadDirectories(path)
                    }
                    loader
                }
            val onFilterDirectories =
                remember(viewModel) {
                    val controller = viewModel.newTabController
                    val loader: suspend (String?, String?) -> Result<FsListResponse> =
                        { path, query ->
                            controller.loadDirectories(path, query = query)
                        }
                    loader
                }
            val onDismissNewTab =
                remember(viewModel, onDismiss, activeModalState, modal) {
                    {
                        viewModel.newTabController.clearError()
                        if (activeModalState.value == modal) {
                            onDismiss()
                        }
                    }
                }
            val onCreate =
                remember(viewModel, dismissRequestedState) {
                    {
                        agent: AgentKind,
                        cwd: String,
                        permMode: PermissionMode,
                        title: String,
                        model: String?,
                        systemPrompt: String?,
                        shellMode: ShellMode? ->
                        viewModel.newTabController.createTab(
                            agent = agent,
                            cwd = cwd,
                            permissionMode = permMode,
                            title = title,
                            model = model,
                            systemPrompt = systemPrompt,
                            shellMode = shellMode,
                            onCreated = {
                                viewModel.notesNav.exitNotes()
                                viewModel.newTabController.clearError()
                                dismissRequestedState.value = true
                            },
                        )
                    }
                }
            val onCreateWithNotes =
                remember(viewModel, dismissRequestedState) {
                    {
                        agent: AgentKind,
                        cwd: String,
                        permMode: PermissionMode,
                        title: String,
                        model: String?,
                        systemPrompt: String?,
                        shellMode: ShellMode?,
                        attachedNoteIds: List<String> ->
                        val checkoutNotes = viewModel.reminders.notesForCheckout(attachedNoteIds)
                        viewModel.newTabController.createTab(
                            agent = agent,
                            cwd = cwd,
                            permissionMode = permMode,
                            title = title,
                            model = model,
                            systemPrompt = systemPrompt,
                            shellMode = shellMode,
                            attachedNoteIds = attachedNoteIds,
                            attachedNotes = checkoutNotes,
                            onTabCreated = { createdTab ->
                                viewModel.reminders.onNotesCheckedOutToTab(
                                    createdTab.id,
                                    checkoutNotes,
                                )
                            },
                            onCreated = {
                                viewModel.notesNav.exitNotes()
                                viewModel.newTabController.clearError()
                                dismissRequestedState.value = true
                            },
                        )
                    }
                }
            val onInstallAgent =
                remember(viewModel, dismissRequestedState) {
                    { agent: AgentKind ->
                        viewModel.newTabController.installAgent(
                            agent = agent,
                            onOpened = {
                                viewModel.notesNav.exitNotes()
                                viewModel.newTabController.clearError()
                                dismissRequestedState.value = true
                            },
                        )
                    }
                }
            val onRecheckAgents =
                remember(viewModel) { { viewModel.newTabController.refreshAgents() } }
            NewTabSheet(
                throughput = state.throughput,
                agents = state.serverInfo?.agents.orEmpty(),
                canCreateTab = state.canCreateTab,
                initialFsListing = initialFsListing,
                createError = createTabError,
                isCreating = isCreatingTab,
                isRefreshingAgents = isRefreshingAgents,
                dismissRequested = dismissRequestedState.value,
                availableNotes = notes,
                tabTitlesById = tabTitlesById,
                preselectedNoteIds = preselectedNoteIds,
                defaultCwd = defaultCwd,
                defaultSystemPromptForMode = defaultSystemPromptForMode,
                onLoadInitialDirectories = onLoadInitialDirectories,
                onLoadDirectories = onLoadDirectories,
                onFilterDirectories = onFilterDirectories,
                onDismiss = onDismissNewTab,
                onCreate = onCreate,
                onCreateWithNotes = onCreateWithNotes,
                onInstallAgent = onInstallAgent,
                onRecheckAgents = onRecheckAgents,
            )
        }

        is WorkspaceModal.TabOptions -> {
            val targetTab = state.tabs.firstOrNull { it.id == modal.tabId }
            if (targetTab == null) {
                LaunchedEffect(modal) { onDismiss() }
            } else {
                val isFinished = targetTab.id in state.finishedTabIds
                TabOptionsSheet(
                    uiState =
                        TabOptionsUiState(
                            tab = targetTab,
                            agentLabel = targetTab.agentLabel(state.serverInfo),
                            isFinished = isFinished,
                        ),
                    actions =
                        TabOptionsActions(
                            onRename = { actions.onRenameTab(targetTab.id) },
                            onChangeFolder = { actions.onChangeFolder(targetTab.id) },
                            onTogglePin = {
                                onDismiss()
                                actions.onTogglePinTab(targetTab, !targetTab.pinned)
                            },
                            onToggleTaskDone = {
                                onDismiss()
                                actions.onToggleTaskDone(targetTab, !isFinished)
                            },
                            onClose = {
                                onDismiss()
                                actions.onDeleteTab(targetTab.id)
                            },
                            onChangePermission = { actions.onChangePermission(targetTab.id) },
                            onFindInTab = {
                                onDismiss()
                                actions.onFindInTab(targetTab.id)
                            },
                            onShowMessage = actions.onShowMessage,
                            onDismiss = onDismiss,
                        ),
                )
            }
        }

        is WorkspaceModal.ModelPicker -> {
            val current = state.tabs.firstOrNull { it.id == modal.tabId }
            if (current == null || current.agent.isShell) {
                LaunchedEffect(modal) { onDismiss() }
            } else {
                val isRefreshingModels by viewModel.isRefreshingModels.collectAsStateWithLifecycle()
                val usageByAgent by
                    viewModel.usageController.usageByAgent.collectAsStateWithLifecycle()
                val (models, defaultModel) =
                    remember(current.agent, state.serverInfo?.agents) {
                        resolveAgentModelCatalog(current.agent, state.serverInfo?.agents.orEmpty())
                    }
                ModelPickerSheet(
                    throughput = rememberThroughputLabels(state.throughput, current.agent),
                    agentLabel = current.agentLabel(state.serverInfo),
                    currentModel = current.model,
                    defaultModel = defaultModel,
                    models = models,
                    isRefreshing = isRefreshingModels,
                    usageState = usageByAgent[current.agent] ?: AgentUsageUiState(),
                    onCheckUsage = { viewModel.usageController.checkUsage(current.agent) },
                    onUpdateDaemon = {
                        onDismiss()
                        viewModel.openDaemonUpdate()
                    },
                    onRefresh = {
                        viewModel.refreshModelsForAgent(current.agent, forceRefresh = true)
                    },
                    onSelectModel = { chosenModel ->
                        onDismiss()
                        viewModel.updateTabModel(current.id, chosenModel) {
                            val label = formatModelChipLabel(chosenModel, models, defaultModel)
                            scope.launch {
                                snackbarHostState.showSnackbar("Model: $label")
                            }
                        }
                    },
                    onDismiss = onDismiss,
                )
            }
        }

        is WorkspaceModal.RenameTab -> {
            val current = state.tabs.firstOrNull { it.id == modal.tabId }
            if (current == null) {
                LaunchedEffect(modal) { onDismiss() }
            } else {
                RenameTabDialog(
                    tab = current,
                    onSave = { newTitle ->
                        viewModel.renameTab(current.id, newTitle)
                        onDismiss()
                    },
                    onDismiss = onDismiss,
                )
            }
        }

        is WorkspaceModal.ChangeTabFolder -> {
            val current = state.tabs.firstOrNull { it.id == modal.tabId }
            if (current == null || !current.canChangeFolder) {
                LaunchedEffect(modal) { onDismiss() }
            } else {
                val initialFsListing =
                    remember(viewModel, current.cwd) {
                        viewModel.newTabController.cachedDirectories(current.cwd)
                    }
                var isSaving by remember(modal) { mutableStateOf(false) }
                var saveError by remember(modal) { mutableStateOf<String?>(null) }
                var dismissRequested by remember(modal) { mutableStateOf(false) }
                val onLoadInitialDirectories =
                    remember(viewModel) {
                        val controller = viewModel.newTabController
                        val loader: suspend (String?) -> Result<FsListResponse> = { path ->
                            controller.loadInitialDirectories(path)
                        }
                        loader
                    }
                val onLoadDirectories =
                    remember(viewModel) {
                        val controller = viewModel.newTabController
                        val loader: suspend (String?) -> Result<FsListResponse> = { path ->
                            controller.loadDirectories(path)
                        }
                        loader
                    }
                val onFilterDirectories =
                    remember(viewModel) {
                        val controller = viewModel.newTabController
                        val loader: suspend (String?, String?) -> Result<FsListResponse> =
                            { path, query ->
                                controller.loadDirectories(path, query = query)
                            }
                        loader
                    }
                ChangeFolderSheet(
                    tabTitle = current.title,
                    currentCwd = current.cwd,
                    initialFsListing = initialFsListing,
                    saveError = saveError,
                    isSaving = isSaving,
                    dismissRequested = dismissRequested,
                    onLoadInitialDirectories = onLoadInitialDirectories,
                    onLoadDirectories = onLoadDirectories,
                    onFilterDirectories = onFilterDirectories,
                    onSave = { newCwd ->
                        if (isSaving) return@ChangeFolderSheet
                        scope.launch {
                            isSaving = true
                            saveError = null
                            viewModel.newTabController
                                .updateTabCwd(current.id, newCwd)
                                .onSuccess { updated ->
                                    saveError = null
                                    dismissRequested = true
                                    val folderName = updated.folderName.ifBlank { updated.cwd }
                                    scope.launch {
                                        snackbarHostState.currentSnackbarData?.dismiss()
                                        snackbarHostState.showSnackbar(
                                            resources.getString(
                                                R.string.snackbar_folder_changed,
                                                folderName,
                                            ),
                                        )
                                    }
                                }
                                .onFailure { err ->
                                    saveError = err.message ?: "Failed to update folder"
                                }
                            isSaving = false
                        }
                    },
                    onDismiss = {
                        if (activeModalState.value == modal) {
                            onDismiss()
                        }
                    },
                )
            }
        }

        is WorkspaceModal.ConfirmCloseWorkingTab -> {
            val current = state.tabs.firstOrNull { it.id == modal.tabId }
            if (current == null) {
                LaunchedEffect(modal) { onDismiss() }
            } else {
                ConfirmCloseWorkingTabDialog(
                    tab = current,
                    onConfirmClose = {
                        onDismiss()
                        actions.onConfirmDeleteTab(current.id)
                    },
                    onDismiss = onDismiss,
                )
            }
        }

        is WorkspaceModal.PermissionMode -> {
            val current = state.tabs.firstOrNull { it.id == modal.tabId }
            if (current == null) {
                LaunchedEffect(modal) { onDismiss() }
            } else {
                PermissionModeDialog(
                    currentMode = current.permissionMode,
                    onSelectMode = { mode ->
                        viewModel.updatePermissionMode(current.id, mode)
                        onDismiss()
                    },
                    onDismiss = onDismiss,
                )
            }
        }

        is WorkspaceModal.QuickDebugDump -> {
            QuickDebugDumpDialog(
                screenshotBase64 = modal.screenshotBase64,
                state = state,
                viewModel = viewModel,
                debugSettings = debugSettings,
                snackbarHostState = snackbarHostState,
                scope = scope,
                onDismiss = onDismiss,
            )
        }

        WorkspaceModal.AppUpdate -> {
            val latestAppRelease = appUpdateState.latestRelease
            if (!appUpdateState.isPlayStoreManaged && latestAppRelease != null) {
                val openUrlError = stringResource(R.string.app_update_open_url_error)
                AppUpdateDialog(
                    currentVersionLabel = appUpdateState.currentVersionLabel,
                    release = latestAppRelease,
                    onDownloadApk = { url ->
                        onDismiss()
                        if (!openExternalUrl(context, url)) {
                            scope.launch { snackbarHostState.showSnackbar(openUrlError) }
                        }
                    },
                    onViewRelease = { url ->
                        onDismiss()
                        if (!openExternalUrl(context, url)) {
                            scope.launch { snackbarHostState.showSnackbar(openUrlError) }
                        }
                    },
                    onLater = {
                        onDismiss()
                        viewModel.appUpdateController.dismissBadgeForCurrentUpdate()
                    },
                )
            } else {
                LaunchedEffect(modal) { onDismiss() }
            }
        }

        is WorkspaceModal.ArtifactViewer -> {
            val activeArtifacts by viewModel.activeArtifacts.collectAsStateWithLifecycle()
            val latestArtifact =
                activeArtifacts.firstOrNull { it.id == modal.artifact.id } ?: modal.artifact
            val resolvedTabId = latestArtifact.tabId.ifBlank { state.activeTab?.id.orEmpty() }
            var showShareSheet by remember(modal.artifact.id) { mutableStateOf(false) }

            HtmlArtifactViewerDialog(
                artifact = latestArtifact,
                daemonHost = state.config.host,
                loadHtml = { viewModel.artifacts.loadContent(resolvedTabId, latestArtifact) },
                onShare = { showShareSheet = true },
                onShowMessage = { msg -> scope.launch { snackbarHostState.showSnackbar(msg) } },
                onDismiss = onDismiss,
            )

            if (showShareSheet) {
                HtmlArtifactShareSheet(
                    artifact = latestArtifact,
                    gistPublishAvailable = state.serverInfo?.supportsGistPublish == true,
                    loadHtml = { viewModel.artifacts.loadContent(resolvedTabId, latestArtifact) },
                    onPublishGist = {
                        viewModel.artifacts.publishGist(resolvedTabId, latestArtifact.id)
                    },
                    onShowMessage = { msg -> scope.launch { snackbarHostState.showSnackbar(msg) } },
                    onDismiss = { showShareSheet = false },
                )
            }
        }

        WorkspaceModal.DesktopViewer -> {
            val source =
                remember(viewModel) { desktopUiSource(viewModel.desktop, onOpenViewer = {}) }
            DesktopViewerDialog(
                status = state.desktopStatus,
                source = source,
                onDismiss = onDismiss,
            )
        }

        is WorkspaceModal.ArtifactShare -> {
            val activeArtifacts by viewModel.activeArtifacts.collectAsStateWithLifecycle()
            val latestArtifact =
                activeArtifacts.firstOrNull { it.id == modal.artifact.id } ?: modal.artifact
            val resolvedTabId = latestArtifact.tabId.ifBlank { state.activeTab?.id.orEmpty() }

            HtmlArtifactShareSheet(
                artifact = latestArtifact,
                gistPublishAvailable = state.serverInfo?.supportsGistPublish == true,
                loadHtml = { viewModel.artifacts.loadContent(resolvedTabId, latestArtifact) },
                onPublishGist = {
                    viewModel.artifacts.publishGist(resolvedTabId, latestArtifact.id)
                },
                onShowMessage = { msg -> scope.launch { snackbarHostState.showSnackbar(msg) } },
                onDismiss = onDismiss,
            )
        }

        is WorkspaceModal.TabNotesPicker -> {
            val targetTab = state.tabs.firstOrNull { it.id == modal.tabId }
            if (targetTab != null && !targetTab.agent.isShell) {
                val notes by viewModel.reminders.notes.collectAsStateWithLifecycle()
                val tabTitlesById =
                    remember(state.tabs) { state.tabs.associate { it.id to it.title } }
                val currentAttached =
                    remember(targetTab.attachedNoteIds) { targetTab.attachedNoteIds.toSet() }
                NotePickerSheet(
                    notes = notes,
                    initialSelectedIds = currentAttached,
                    currentTabId = targetTab.id,
                    tabTitlesById = tabTitlesById,
                    onConfirm = { pickedIds ->
                        onDismiss()
                        val pickedSet = pickedIds.toSet()
                        val toAttach = pickedIds.filterNot { it in currentAttached }
                        val toDetach = currentAttached.filterNot { it in pickedSet }
                        scope.launch {
                            if (toAttach.isNotEmpty()) {
                                viewModel.reminders
                                    .attachNotesToTab(targetTab.id, toAttach)
                                    .onFailure { err ->
                                        snackbarHostState.showSnackbar(
                                            err.message ?: "Failed to attach notes",
                                        )
                                    }
                            }
                            for (noteId in toDetach) {
                                viewModel.reminders
                                    .detachNoteFromTab(targetTab.id, noteId)
                                    .onFailure { err ->
                                        snackbarHostState.showSnackbar(
                                            err.message ?: "Failed to detach note",
                                        )
                                    }
                            }
                        }
                    },
                    onDismiss = onDismiss,
                )
            } else {
                LaunchedEffect(modal) { onDismiss() }
            }
        }

        WorkspaceModal.VmSwitcher -> {
            val savedVms by
                viewModel.vmSwitcherController.savedVmHosts.collectAsStateWithLifecycle()
            val switchState by
                viewModel.vmSwitcherController.switchState.collectAsStateWithLifecycle()
            VmSwitcherSheet(
                uiState =
                    VmSwitcherUiState(
                        savedVms = savedVms,
                        activeConfig = state.config,
                        connectionState = state.connectionState,
                        switchingHostKey = switchState.switchingHostKey,
                        failedHostKey = switchState.failedHostKey,
                        errorMessage = switchState.errorMessage,
                    ),
                actions =
                    VmSwitcherActions(
                        onSelectVm = { vm ->
                            viewModel.vmSwitcherController.switchTo(
                                vm,
                                onSwitched = {
                                    if (activeModalState.value == modal) {
                                        onDismiss()
                                    }
                                },
                            )
                        },
                        onEditVm = { vm ->
                            onDismiss()
                            viewModel.vmSwitcherController.openConnectionFor(vm)
                        },
                        onRemoveVm = { vm -> viewModel.vmSwitcherController.remove(vm) },
                        onConnectAnotherVm = {
                            viewModel.vmSwitcherController.clearError()
                            onDismiss()
                            viewModel.openConnectionSettings()
                        },
                        onDismiss = {
                            viewModel.vmSwitcherController.clearError()
                            onDismiss()
                        },
                    ),
            )
        }

        WorkspaceModal.HostHealthDetails -> {
            val hostname =
                state.serverInfo?.hostname?.ifBlank { state.config.host } ?: state.config.host
            HostHealthDetailsModalHost(
                hostname = hostname,
                viewModel = viewModel,
                onDismiss = onDismiss,
            )
        }

        is WorkspaceModal.NoteHtmlViewer -> {
            val artifact =
                remember(modal.media) {
                    HtmlArtifact(
                        id = modal.media.id,
                        tabId = "",
                        title = modal.media.title?.takeIf { it.isNotBlank() } ?: modal.media.name,
                        mimeType = modal.media.mimeType.ifBlank { "text/html" },
                        bytes = modal.media.bytes,
                        sha256 = modal.media.sha256,
                        createdAt = modal.media.createdAt,
                    )
                }
            var showShareSheet by remember(modal.media.id) { mutableStateOf(false) }
            val loadHtml: suspend () -> Result<String> = {
                viewModel.reminders.loadMediaBytes(modal.noteId, modal.media.id).map {
                    it.toString(Charsets.UTF_8)
                }
            }
            HtmlArtifactViewerDialog(
                artifact = artifact,
                daemonHost = state.config.host,
                loadHtml = loadHtml,
                onShare = { showShareSheet = true },
                onShowMessage = { msg -> scope.launch { snackbarHostState.showSnackbar(msg) } },
                onDismiss = onDismiss,
            )
            if (showShareSheet) {
                HtmlArtifactShareSheet(
                    artifact = artifact,
                    gistPublishAvailable = false,
                    loadHtml = loadHtml,
                    onPublishGist = {
                        Result.failure(UnsupportedOperationException("Not supported"))
                    },
                    onShowMessage = { msg -> scope.launch { snackbarHostState.showSnackbar(msg) } },
                    onDismiss = { showShareSheet = false },
                )
            }
        }
    }
}

@Composable
internal fun RenameTabDialog(
    tab: TabRecord,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var titleInput by remember(tab.id) { mutableStateOf(tab.title) }
    val trimmedTitle = titleInput.trim()
    val canSave = trimmedTitle.isNotEmpty()
    val submitIfValid = {
        if (canSave) {
            onSave(trimmedTitle)
        }
    }
    ThemedAlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("rename_tab_dialog"),
        title = { Text(stringResource(R.string.dialog_rename_title)) },
        text = {
            ThemedTextField(
                value = titleInput,
                onValueChange = { titleInput = it },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submitIfValid() }),
                label = { Text(stringResource(R.string.dialog_rename_label)) },
                modifier = Modifier.testTag("rename_tab_input"),
            )
        },
        confirmButton = {
            ThemedTextButton(
                enabled = canSave,
                onClick = submitIfValid,
                modifier = Modifier.testTag("rename_tab_save_button"),
            ) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = {
            ThemedTextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("rename_tab_cancel_button"),
            ) {
                Text(stringResource(CoreUiR.string.action_cancel))
            }
        },
    )
}

@Composable
internal fun ConfirmCloseWorkingTabDialog(
    tab: TabRecord,
    onConfirmClose: () -> Unit,
    onDismiss: () -> Unit,
) {
    val isStillWorking = shouldConfirmCloseTab(tab)
    val statusDetail =
        if (isStillWorking) {
            tab.statusDetail?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
    ThemedAlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("confirm_close_working_tab_dialog"),
        title = { Text(stringResource(R.string.dialog_close_working_tab_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text =
                        stringResource(
                            if (isStillWorking) {
                                R.string.dialog_close_working_tab_body
                            } else {
                                R.string.dialog_close_working_tab_finished_body
                            },
                            tab.title,
                        ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (statusDetail != null) {
                    Surface(
                        shape = themedCorner(8.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = statusDetail,
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = MonoFontFamily,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier =
                                Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                                    .testTag("confirm_close_working_tab_status_detail"),
                        )
                    }
                }
            }
        },
        confirmButton = {
            ThemedTextButton(
                onClick = onConfirmClose,
                modifier = Modifier.testTag("confirm_close_working_tab_confirm_button"),
            ) {
                Text(
                    text =
                        stringResource(
                            if (isStillWorking) {
                                R.string.action_stop_and_close_tab
                            } else {
                                R.string.action_close_tab
                            },
                        ),
                    color = AppTheme.colors.danger,
                )
            }
        },
        dismissButton = {
            ThemedTextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("confirm_close_working_tab_cancel_button"),
            ) {
                Text(stringResource(R.string.action_keep_tab_open))
            }
        },
    )
}

@Composable
internal fun PermissionModeDialog(
    currentMode: PermissionMode,
    onSelectMode: (PermissionMode) -> Unit,
    onDismiss: () -> Unit,
) {
    ThemedAlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("permission_mode_dialog"),
        title = { Text(stringResource(R.string.dialog_permission_title)) },
        text = {
            Column(
                modifier = Modifier.selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (mode in ORDERED_PERMISSION_MODES) {
                    val selected = currentMode == mode
                    Surface(
                        shape = themedCorner(10.dp),
                        color =
                            if (selected) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainer
                            },
                        border =
                            if (selected) {
                                BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
                            } else {
                                BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                            },
                        modifier =
                            Modifier.fillMaxWidth()
                                .clip(themedCorner(10.dp))
                                .selectable(
                                    selected = selected,
                                    role = Role.RadioButton,
                                    onClick = { onSelectMode(mode) },
                                )
                                .testTag("permission_option_${mode.wireValue}"),
                    ) {
                        Row(
                            modifier =
                                Modifier.fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = mode.displayLabel(),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight =
                                        if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    color =
                                        if (selected) {
                                            MaterialTheme.colorScheme.onPrimaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                )
                                Text(
                                    text = mode.displayDescription(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color =
                                        if (selected) {
                                            MaterialTheme.colorScheme.onPrimaryContainer.copy(
                                                alpha = 0.8f,
                                            )
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                )
                            }
                            if (selected) {
                                Icon(
                                    imageVector = Icons.Rounded.Check,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier =
                                        Modifier.size(20.dp)
                                            .testTag(
                                                "permission_option_selected_${mode.wireValue}",
                                            ),
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            ThemedTextButton(onClick = onDismiss) {
                Text(stringResource(CoreUiR.string.action_close))
            }
        },
    )
}

@Composable
private fun QuickDebugDumpDialog(
    screenshotBase64: String?,
    state: WorkspaceChromeState,
    viewModel: MainViewModel,
    debugSettings: DebugSharingSettings,
    snackbarHostState: SnackbarHostState,
    scope: CoroutineScope,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val debugUploadState by viewModel.debugController.debugUploadState.collectAsStateWithLifecycle()
    val debugEventCount by viewModel.debugController.debugEventCount.collectAsStateWithLifecycle()
    val hasLastCrash by viewModel.debugController.hasLastCrash.collectAsStateWithLifecycle()
    var noteInput by remember { mutableStateOf("") }
    val isConnected = state.connectionState == ConnectionState.CONNECTED && state.config.isValid
    ThemedAlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("quick_debug_dump_dialog"),
        title = { Text(stringResource(R.string.dialog_debug_dump_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(R.string.dialog_debug_dump_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val summaryParts = buildList {
                    add("$debugEventCount events")
                    if (screenshotBase64 != null) add("screenshot")
                    if (debugSettings.includeLogcat) add("logcat")
                    if (hasLastCrash) add("crash trace")
                }
                    .joinToString(" · ")
                Text(
                    text = "Included: $summaryParts",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = MonoFontFamily,
                    color = AppTheme.colors.success,
                )
                ThemedTextField(
                    value = noteInput,
                    onValueChange = { noteInput = it },
                    minLines = 2,
                    maxLines = 4,
                    label = { Text(stringResource(R.string.settings_debug_note_label)) },
                    placeholder = {
                        Text(stringResource(R.string.settings_debug_note_placeholder))
                    },
                    modifier = Modifier.fillMaxWidth().testTag("quick_debug_note_input"),
                )
            }
        },
        confirmButton = {
            ThemedTextButton(
                enabled = isConnected && !debugUploadState.isUploading,
                onClick = {
                    val note = noteInput.trim().ifBlank { null }
                    onDismiss()
                    viewModel.debugController.uploadDebugDumpToVm(
                        note = note,
                        screenshotBase64 = screenshotBase64,
                    ) { res ->
                        scope.launch {
                            res.onSuccess { uploaded ->
                                    snackbarHostState.showSnackbar(
                                        "Uploaded debug dump to ${uploaded.remoteDir}",
                                    )
                                }
                                .onFailure { err ->
                                    snackbarHostState.showSnackbar(
                                        err.message ?: "Debug upload failed",
                                    )
                                }
                        }
                    }
                },
                modifier = Modifier.testTag("quick_debug_upload_confirm"),
            ) {
                Text(stringResource(R.string.dialog_debug_dump_upload))
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                ThemedTextButton(
                    onClick = {
                        val note = noteInput.trim().ifBlank { null }
                        onDismiss()
                        scope.launch {
                            viewModel.debugController
                                .createOfflineDebugZip(
                                    note = note,
                                    screenshotBase64 = screenshotBase64,
                                )
                                .onSuccess { file ->
                                    runCatching { shareDebugBundleFile(context, file) }
                                }
                                .onFailure { err ->
                                    snackbarHostState.showSnackbar(err.message ?: "Export failed")
                                }
                        }
                    },
                ) {
                    Text(stringResource(R.string.dialog_debug_dump_share))
                }
                ThemedTextButton(onClick = onDismiss) {
                    Text(stringResource(CoreUiR.string.action_cancel))
                }
            }
        },
    )
}

@Composable
private fun HostHealthDetailsModalHost(
    hostname: String,
    viewModel: MainViewModel,
    onDismiss: () -> Unit,
) {
    val controller = viewModel.hostHealthDetailsController
    var details by remember(controller) { mutableStateOf(controller.cachedDetails()) }
    var isLoading by remember(controller) { mutableStateOf(controller.needsRefreshForOpen()) }
    var errorMessage by remember(controller) { mutableStateOf<String?>(null) }
    var refreshKey by remember(controller) { mutableIntStateOf(0) }

    val fallbackHealth =
        if (details == null) {
            viewModel.hostHealth.collectAsStateWithLifecycle().value
        } else {
            null
        }

    LaunchedEffect(controller, refreshKey) {
        val forceRefresh = refreshKey > 0
        if (!forceRefresh && !controller.needsRefreshForOpen()) {
            controller.cachedDetails()?.let { cached ->
                details = cached
                errorMessage = null
                isLoading = false
                return@LaunchedEffect
            }
        }
        isLoading = true
        errorMessage = null
        val result =
            if (forceRefresh) {
                controller.fetchDetails(forceRefresh = true)
            } else {
                controller.loadForOpen()
            }
        result
            .onSuccess { resp ->
                details = resp
                errorMessage = null
                isLoading = false
            }
            .onFailure { err ->
                errorMessage = err.message
                isLoading = false
            }
    }

    val onRefresh = remember(controller) { { refreshKey += 1 } }
    HostHealthDetailsSheet(
        uiState =
            HostHealthDetailsUiState(
                hostname = hostname,
                fallbackHealth = fallbackHealth,
                details = details,
                isLoading = isLoading,
                errorMessage = errorMessage,
            ),
        onRefresh = onRefresh,
        onDismiss = onDismiss,
    )
}
