package com.appevol.agentsterm.ui.workspace

import android.content.Context
import android.content.res.Resources
import android.net.Uri
import android.view.View
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.appevol.agentsterm.R
import com.appevol.agentsterm.attachments.AttachmentController
import com.appevol.agentsterm.connect.SshProfile
import com.appevol.agentsterm.data.AckReminderRequest
import com.appevol.agentsterm.data.AlertConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.DEFAULT_MAX_SKILLS_PER_MESSAGE
import com.appevol.agentsterm.data.ModelSlashCommand
import com.appevol.agentsterm.data.NoteStatus
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.ReminderAckAction
import com.appevol.agentsterm.data.ReminderNote
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.data.attachmentLimitsForTab
import com.appevol.agentsterm.data.formatModelChipLabel
import com.appevol.agentsterm.data.isPtyShell
import com.appevol.agentsterm.data.isShell
import com.appevol.agentsterm.data.parseModelSlashCommand
import com.appevol.agentsterm.data.resolveAgentModelCatalog
import com.appevol.agentsterm.data.resolveModelIdFromQuery
import com.appevol.agentsterm.data.resolveTabTaskSummary
import com.appevol.agentsterm.debug.DebugSharingSettings
import com.appevol.agentsterm.debug.captureWindowScreenshotBase64
import com.appevol.agentsterm.desktop.DesktopController
import com.appevol.agentsterm.reminders.alarm.ReminderPermissions
import com.appevol.agentsterm.reminders.ui.NoteFullModeCallbacks
import com.appevol.agentsterm.reminders.ui.NoteFullModeScreen
import com.appevol.agentsterm.reminders.ui.NoteFullModeState
import com.appevol.agentsterm.reminders.ui.NotesTabCallbacks
import com.appevol.agentsterm.reminders.ui.NotesTabScreen
import com.appevol.agentsterm.reminders.ui.NotesTabState
import com.appevol.agentsterm.reminders.ui.countDueOrSnoozedNotes
import com.appevol.agentsterm.skills.ComposerSkills
import com.appevol.agentsterm.skills.SkillRegistry
import com.appevol.agentsterm.skills.skillsEnabledForTab
import com.appevol.agentsterm.terminal.model.TerminalThemePalette
import com.appevol.agentsterm.ui.MainViewModel
import com.appevol.agentsterm.ui.NoteFullModeTarget
import com.appevol.agentsterm.ui.WorkspaceModal
import com.appevol.agentsterm.ui.chat.ComposerAttachments
import com.appevol.agentsterm.ui.desktop.DesktopUiSource
import com.appevol.agentsterm.ui.settings.findActivityOrNull
import com.appevol.agentsterm.updates.AppUpdateUiState
import com.appevol.agentsterm.updates.DaemonUpdateActions
import com.appevol.agentsterm.updates.DaemonUpdateUiState
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private class WorkspaceTransientUiState(
    val activeModal: MutableState<WorkspaceModal?>,
    val showOverflowMenu: MutableState<Boolean>,
    val openingAppSettings: MutableState<Boolean>,
    val taskSummaryTabId: MutableState<String?>,
    val taskSummaryAllowEmpty: MutableState<Boolean>,
    val searchTabId: MutableState<String?>,
    val searchFocusNonce: MutableIntState,
)

private class WorkspaceHostEnv(
    val scope: CoroutineScope,
    val snackbarHostState: SnackbarHostState,
    val drawerState: DrawerState,
    val context: Context,
    val resources: Resources,
    val focusManager: FocusManager,
    val keyboardController: SoftwareKeyboardController?,
    val view: View,
) {
    fun dismissKeyboard() = dismissSoftKeyboard(focusManager, keyboardController, view)
}

@Composable
internal fun WorkspaceScreen(
    viewModel: MainViewModel,
    state: WorkspaceChromeState,
    debugSettings: DebugSharingSettings,
    ptyPalette: TerminalThemePalette,
    appUpdateState: AppUpdateUiState,
    sshProfile: SshProfile,
    daemonUpdateUiState: DaemonUpdateUiState,
    daemonUpdateActions: DaemonUpdateActions,
    tabDrafts: TabDraftRegistry,
) {
    val composerAttachments = rememberComposerAttachments(viewModel.attachments, state)
    val editMessageAttachments = rememberComposerAttachments(viewModel.editAttachments, state)
    val composerSkills = rememberComposerSkills(viewModel, state)
    val tabContent =
        remember(viewModel) {
            TabContentSource(
                messages = viewModel.activeMessages,
                pendingOutgoing = viewModel.activePendingOutgoing,
                artifacts = viewModel.activeArtifacts,
                pinnedMessages = viewModel.activePinnedMessages,
                replyTargetsByTab = viewModel.replyTargetsByTab,
                statusDetail = viewModel.activeStatusDetail,
                history = viewModel.historyController.activeTabHistoryState,
                toolCallDetails = viewModel.historyController.toolCallDetails,
                activeChatFeed = viewModel.activeChatFeed,
            )
        }

    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val transientUi = rememberWorkspaceTransientUiState()
    val interruptedTabsUiState by
        viewModel.interruptedTabsController.uiState.collectAsStateWithLifecycle()
    val revivingClosedTabId by
        viewModel.closedTabsController.revivingTabId.collectAsStateWithLifecycle()
    val notes by viewModel.reminders.notes.collectAsStateWithLifecycle()
    val isNotesSelected by viewModel.notesNav.isNotesSelected.collectAsStateWithLifecycle()
    val noteFullModeTarget by viewModel.notesNav.fullModeTarget.collectAsStateWithLifecycle()
    val notesBadgeCount =
        remember(notes) { countDueOrSnoozedNotes(notes, System.currentTimeMillis()) }

    LaunchedEffect(state.bannerMessage) {
        val msg = state.bannerMessage
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            viewModel.clearBanner()
        }
    }

    LaunchedEffect(viewModel, drawerState, transientUi) {
        snapshotFlow { transientUi.activeModal.value?.debugName to drawerState.isOpen }
            .distinctUntilChanged()
            .collect { (modalName, drawerOpen) ->
                viewModel.updateOverlayState(activeModal = modalName, drawerOpen = drawerOpen)
            }
    }

    DisposableEffect(viewModel) {
        onDispose { viewModel.updateOverlayState(activeModal = null, drawerOpen = false) }
    }

    val openModelPickerForActiveTab =
        remember(viewModel, transientUi) {
            {
                val currentState = viewModel.chromeState.value
                val current = currentState.activeTab
                if (current != null && !current.agent.isShell) {
                    transientUi.activeModal.value = WorkspaceModal.ModelPicker(current.id)
                    val serverAgent =
                        currentState.serverInfo?.agents?.firstOrNull { it.type == current.agent }
                    if (serverAgent == null || serverAgent.models.isEmpty()) {
                        viewModel.refreshModelsForAgent(current.agent, forceRefresh = false)
                    }
                }
            }
        }

    val workspaceActions =
        rememberWorkspaceActions(
            viewModel = viewModel,
            scope = scope,
            snackbarHostState = snackbarHostState,
            drawerState = drawerState,
            transientUi = transientUi,
            openModelPickerForActiveTab = openModelPickerForActiveTab,
        )

    val workspaceChatActions =
        rememberWorkspaceChatActions(
            viewModel = viewModel,
            scope = scope,
            snackbarHostState = snackbarHostState,
            activeModalState = transientUi.activeModal,
            openModelPickerForActiveTab = openModelPickerForActiveTab,
            tabDrafts = tabDrafts,
            editAttachments = editMessageAttachments,
        )

    LaunchedEffect(state.tabs, isNotesSelected) {
        val searchingId = transientUi.searchTabId.value
        if (searchingId != null) {
            val targetRemoved = state.tabs.none { it.id == searchingId }
            if (isNotesSelected || targetRemoved) {
                transientUi.searchTabId.value = null
            }
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isExpanded = maxWidth >= 840.dp
        val currentActiveTab = state.activeTab
        val showTaskSummary =
            currentActiveTab != null && transientUi.taskSummaryTabId.value == currentActiveTab.id
        val searchOpenForActiveTab =
            !isNotesSelected &&
                currentActiveTab != null &&
                !currentActiveTab.isPtyShell &&
                transientUi.searchTabId.value == currentActiveTab.id
        val scaffoldUiState =
            WorkspaceChromeUiState(
                debugSharingEnabled = debugSettings.enabled,
                showOverflowMenu = transientUi.showOverflowMenu.value,
                showTaskSummary = showTaskSummary,
                showTaskSummaryWhenEmpty = transientUi.taskSummaryAllowEmpty.value,
                searchOpenForActiveTab = searchOpenForActiveTab,
                searchFocusNonce = transientUi.searchFocusNonce.intValue,
                appUpdateState = appUpdateState,
                sshProfile = sshProfile,
                daemonUpdateUiState = daemonUpdateUiState,
                interruptedTabsUiState = interruptedTabsUiState,
                ptyPalette = ptyPalette,
                isNotesSelected = isNotesSelected,
                notesBadgeCount = notesBadgeCount,
                notes = notes,
            )

        val savedVmHosts by
            viewModel.vmSwitcherController.savedVmHosts.collectAsStateWithLifecycle()
        WorkspaceNavigationShell(
            isExpanded = isExpanded,
            drawerState = drawerState,
            state = state,
            debugSharingEnabled = debugSettings.enabled,
            revivingClosedTabId = revivingClosedTabId,
            isNotesSelected = isNotesSelected,
            notesBadgeCount = notesBadgeCount,
            savedVmCount = savedVmHosts.size,
            actions = workspaceActions,
            hostHealthFlow = viewModel.hostHealth,
            onHostHealthSubscribed = viewModel::setHostHealthSubscribed,
        ) {
            WorkspaceScaffold(
                state = state,
                isExpanded = isExpanded,
                snackbarHostState = snackbarHostState,
                uiState = scaffoldUiState,
                actions = workspaceActions,
                chatActions = workspaceChatActions,
                daemonUpdateActions = daemonUpdateActions,
                tabContent = tabContent,
                composerAttachments = composerAttachments,
                composerSkills = composerSkills,
                activeDraft = tabDrafts.activeDraft,
                notesContent = { contentModifier ->
                    WorkspaceNotesHost(
                        viewModel = viewModel,
                        state = state,
                        notes = notes,
                        fullModeTarget = noteFullModeTarget,
                        snackbarHostState = snackbarHostState,
                        activeModalState = transientUi.activeModal,
                        modifier = contentModifier,
                    )
                },
            )
        }
    }

    val dismissModal = remember(transientUi) { { transientUi.activeModal.value = null } }
    WorkspaceModalHost(
        activeModalState = transientUi.activeModal,
        state = state,
        viewModel = viewModel,
        debugSettings = debugSettings,
        appUpdateState = appUpdateState,
        snackbarHostState = snackbarHostState,
        actions = workspaceActions,
        onDismiss = dismissModal,
    )
}

@Composable
private fun rememberWorkspaceTransientUiState(): WorkspaceTransientUiState {
    val activeModal = remember { mutableStateOf<WorkspaceModal?>(null) }
    val showOverflowMenu = remember { mutableStateOf(false) }
    val openingAppSettings = remember { mutableStateOf(false) }
    val taskSummaryTabId = remember { mutableStateOf<String?>(null) }
    val taskSummaryAllowEmpty = remember { mutableStateOf(false) }
    val searchTabId = remember { mutableStateOf<String?>(null) }
    val searchFocusNonce = remember { mutableIntStateOf(0) }
    return remember {
        WorkspaceTransientUiState(
            activeModal = activeModal,
            showOverflowMenu = showOverflowMenu,
            openingAppSettings = openingAppSettings,
            taskSummaryTabId = taskSummaryTabId,
            taskSummaryAllowEmpty = taskSummaryAllowEmpty,
            searchTabId = searchTabId,
            searchFocusNonce = searchFocusNonce,
        )
    }
}

@Composable
private fun rememberComposerAttachments(
    controller: AttachmentController,
    state: WorkspaceChromeState,
): ComposerAttachments? {
    val pendingAttachments by controller.pendingByTab.collectAsStateWithLifecycle()
    val activeTabId = state.activeTab?.id
    val activeTabAgent = state.activeTab?.agent
    // Null hides Camera/Photos on shell tabs.
    return remember(
        controller,
        activeTabId,
        activeTabAgent,
        state.serverInfo?.attachments,
        pendingAttachments,
    ) {
        val tab = state.activeTab
        attachmentLimitsForTab(state.serverInfo, tab)?.let { limits ->
            ComposerAttachments(
                limits = limits,
                pending = pendingAttachments[tab?.id].orEmpty(),
                onAttach = { uris -> tab?.let { controller.attach(it.id, uris, limits) } },
                onAttachFiles = { uris ->
                    tab?.let { controller.attachFiles(it.id, uris, limits) }
                },
                onRemove = { localId -> tab?.let { controller.remove(it.id, localId) } },
            )
        }
    }
}

@Composable
private fun rememberComposerSkills(
    viewModel: MainViewModel,
    state: WorkspaceChromeState,
): ComposerSkills? {
    val activeSkillIdsByTab by viewModel.skills.activeIdsByTab.collectAsStateWithLifecycle()
    val activeTabId = state.activeTab?.id
    val activeTabAgent = state.activeTab?.agent
    // Null hides Skills on shell tabs.
    return remember(
        activeTabId,
        activeTabAgent,
        state.serverInfo,
        state.desktopStatus,
        activeSkillIdsByTab,
    ) {
        val tab = state.activeTab
        if (skillsEnabledForTab(tab)) {
            val tabId = requireNotNull(tab).id
            val maxSkills =
                state.serverInfo?.skills?.maxPerMessage ?: DEFAULT_MAX_SKILLS_PER_MESSAGE
            val active =
                SkillRegistry.resolveAll(activeSkillIdsByTab[tabId].orEmpty()).filter {
                    it.isAvailable(state.serverInfo, state.desktopStatus)
                }
            ComposerSkills(
                allSkills = SkillRegistry.all,
                active = active,
                serverInfo = state.serverInfo,
                desktopStatus = state.desktopStatus,
                onToggle = { skillId ->
                    viewModel.skills.toggle(tabId, skillId, maxPerMessage = maxSkills)
                },
                onRemove = { skillId -> viewModel.skills.remove(tabId, skillId) },
            )
        } else {
            null
        }
    }
}

@Composable
private fun rememberWorkspaceActions(
    viewModel: MainViewModel,
    scope: CoroutineScope,
    snackbarHostState: SnackbarHostState,
    drawerState: DrawerState,
    transientUi: WorkspaceTransientUiState,
    openModelPickerForActiveTab: () -> Unit,
): WorkspaceActions {
    val context = LocalContext.current
    val resources = LocalResources.current
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val view = LocalView.current
    val env =
        remember(
            scope,
            snackbarHostState,
            drawerState,
            context,
            resources,
            focusManager,
            keyboardController,
            view,
        ) {
            WorkspaceHostEnv(
                scope = scope,
                snackbarHostState = snackbarHostState,
                drawerState = drawerState,
                context = context,
                resources = resources,
                focusManager = focusManager,
                keyboardController = keyboardController,
                view = view,
            )
        }
    return remember(viewModel, env, transientUi, openModelPickerForActiveTab) {
        buildWorkspaceActions(viewModel, env, transientUi, openModelPickerForActiveTab)
    }
}

private fun isTaskSummaryVisibleFor(
    viewModel: MainViewModel,
    transientUi: WorkspaceTransientUiState,
    tabId: String,
): Boolean {
    if (transientUi.taskSummaryTabId.value != tabId) return false
    val tab = viewModel.chromeState.value.tabs.firstOrNull { it.id == tabId } ?: return false
    return resolveTabTaskSummary(tab) != null || transientUi.taskSummaryAllowEmpty.value
}

private fun buildWorkspaceActions(
    viewModel: MainViewModel,
    env: WorkspaceHostEnv,
    transientUi: WorkspaceTransientUiState,
    openModelPickerForActiveTab: () -> Unit,
): WorkspaceActions {
    fun openRecentlyClosed() = handleOpenRecentlyClosed(viewModel, transientUi)
    val modal = transientUi.activeModal
    return WorkspaceActions(
        onToggleOverflow = { open -> handleToggleOverflow(viewModel, transientUi, open) },
        onOpenAppUpdate = { modal.value = WorkspaceModal.AppUpdate },
        onOpenDrawer = { handleOpenDrawer(env) },
        onNewTab = { handleOpenNewTab(viewModel, transientUi) },
        onQuickDebugDump = { handleQuickDebugDump(viewModel, env, transientUi) },
        onSelectTab = { tabId -> handleSelectTab(viewModel, env, transientUi, tabId) },
        onOpenTabOptions = { tabId -> handleOpenTabOptions(env, transientUi, tabId) },
        onFindInTab = { tabId -> handleFindInTab(viewModel, transientUi, tabId) },
        onDismissSearch = {
            transientUi.searchTabId.value = null
            env.dismissKeyboard()
        },
        onToggleTaskSummary = { handleToggleTaskSummary(viewModel, env, transientUi) },
        onDismissTaskSummary = { handleDismissTaskSummary(transientUi) },
        onRenameTab = { tabId -> modal.value = WorkspaceModal.RenameTab(tabId) },
        onChangeFolder = { tabId -> modal.value = WorkspaceModal.ChangeTabFolder(tabId) },
        onChangePermission = { tabId -> modal.value = WorkspaceModal.PermissionMode(tabId) },
        onChangeModel = openModelPickerForActiveTab,
        onTogglePinTab = { tab, pin -> handleTogglePinTab(viewModel, env, tab, pin) },
        onToggleTaskDone = { tab, markDone -> handleToggleTaskDone(viewModel, env, tab, markDone) },
        onDeleteTab = { tabId -> handleRequestDeleteTab(viewModel, env, transientUi, tabId) },
        onConfirmDeleteTab = { tabId -> handleDeleteTab(viewModel, env, tabId) },
        onCloseFinishedTabs = { handleCloseFinishedTabs(viewModel, env, ::openRecentlyClosed) },
        onOpenRecentlyClosed = ::openRecentlyClosed,
        onReviveClosedTab = { tabId -> handleReviveClosedTab(viewModel, env, tabId) },
        onOpenDesktop = { modal.value = WorkspaceModal.DesktopViewer },
        onOpenSettings = { viewModel.openConnectionSettings() },
        onOpenVmSwitcher = { handleOpenVmSwitcher(viewModel, transientUi) },
        onPrefetchHostHealthDetails = { viewModel.hostHealthDetailsController.prefetch() },
        onOpenHostHealthDetails = {
            viewModel.hostHealthDetailsController.prefetch()
            transientUi.activeModal.value = WorkspaceModal.HostHealthDetails
        },
        onUpdateDaemon = { viewModel.openDaemonUpdate() },
        onContinueInterruptedTabs = { viewModel.interruptedTabsController.continueAllNow() },
        onCancelAutoContinueInterruptedTabs = {
            viewModel.interruptedTabsController.cancelAutoContinue()
        },
        onDismissInterruptedTabs = {
            viewModel.interruptedTabsController.dismissInterruptedTabs()
        },
        onOpenAppSettings = { handleOpenAppSettings(viewModel, env, transientUi) },
        onReconnect = { viewModel.reconnectNow() },
        onShowMessage = { msg -> env.scope.launch { env.snackbarHostState.showSnackbar(msg) } },
        onSelectNotes = { handleSelectNotes(viewModel, env, transientUi) },
        onOpenNote = { noteId -> handleOpenNote(viewModel, env, noteId) },
        onDetachNoteFromActiveTab = { noteId ->
            handleDetachNoteFromActiveTab(viewModel, env, noteId)
        },
        onOpenActiveTabNotesPicker = {
            handleOpenActiveTabNotesPicker(viewModel, transientUi)
        },
    )
}

private fun handleOpenRecentlyClosed(
    viewModel: MainViewModel,
    transientUi: WorkspaceTransientUiState,
) {
    transientUi.activeModal.value = WorkspaceModal.RecentlyClosed
    viewModel.closedTabsController.refresh()
}

private fun handleToggleOverflow(
    viewModel: MainViewModel,
    transientUi: WorkspaceTransientUiState,
    open: Boolean,
) {
    transientUi.showOverflowMenu.value = open
    if (open) viewModel.appUpdateController.checkIfDue()
}

private fun handleOpenDrawer(env: WorkspaceHostEnv) {
    env.dismissKeyboard()
    env.scope.launch { env.drawerState.open() }
}

private fun handleOpenNewTab(
    viewModel: MainViewModel,
    transientUi: WorkspaceTransientUiState,
) {
    viewModel.newTabController.clearError()
    transientUi.activeModal.value = WorkspaceModal.NewTab
}

private fun handleOpenTabOptions(
    env: WorkspaceHostEnv,
    transientUi: WorkspaceTransientUiState,
    tabId: String,
) {
    env.dismissKeyboard()
    transientUi.activeModal.value = WorkspaceModal.TabOptions(tabId)
}

private fun handleFindInTab(
    viewModel: MainViewModel,
    transientUi: WorkspaceTransientUiState,
    tabId: String,
) {
    val tab = viewModel.chromeState.value.tabs.firstOrNull { it.id == tabId } ?: return
    if (tab.isPtyShell) return
    val needsTabSwitch =
        viewModel.notesNav.isNotesSelected.value ||
            viewModel.chromeState.value.activeTab?.id != tabId
    if (needsTabSwitch) {
        viewModel.selectTab(tabId)
    }
    transientUi.taskSummaryTabId.value = null
    transientUi.taskSummaryAllowEmpty.value = false
    transientUi.searchTabId.value = tabId
    transientUi.searchFocusNonce.intValue += 1
}

private fun handleDismissTaskSummary(transientUi: WorkspaceTransientUiState) {
    transientUi.taskSummaryTabId.value = null
    transientUi.taskSummaryAllowEmpty.value = false
}

private fun handleSelectNotes(
    viewModel: MainViewModel,
    env: WorkspaceHostEnv,
    transientUi: WorkspaceTransientUiState,
) {
    env.dismissKeyboard()
    transientUi.searchTabId.value = null
    viewModel.notesNav.selectNotesTab()
}

private fun handleOpenNote(viewModel: MainViewModel, env: WorkspaceHostEnv, noteId: String) {
    env.dismissKeyboard()
    viewModel.notesNav.openNoteInFullMode(noteId)
}

private fun handleOpenVmSwitcher(
    viewModel: MainViewModel,
    transientUi: WorkspaceTransientUiState,
) {
    viewModel.vmSwitcherController.refresh()
    viewModel.vmSwitcherController.clearError()
    transientUi.activeModal.value = WorkspaceModal.VmSwitcher
}

private fun handleDetachNoteFromActiveTab(
    viewModel: MainViewModel,
    env: WorkspaceHostEnv,
    noteId: String,
) {
    val tabId = viewModel.chromeState.value.activeTab?.id ?: return
    env.scope.launch {
        viewModel.reminders.detachNoteFromTab(tabId, noteId).onFailure { err ->
            env.snackbarHostState.showSnackbar(err.message ?: "Failed to detach note")
        }
    }
}

private fun handleOpenActiveTabNotesPicker(
    viewModel: MainViewModel,
    transientUi: WorkspaceTransientUiState,
) {
    val active = viewModel.chromeState.value.activeTab
    if (active != null && !active.agent.isShell) {
        transientUi.activeModal.value = WorkspaceModal.TabNotesPicker(active.id)
    }
}

private fun handleQuickDebugDump(
    viewModel: MainViewModel,
    env: WorkspaceHostEnv,
    transientUi: WorkspaceTransientUiState,
) {
    env.scope.launch {
        val screenshotBase64 =
            if (viewModel.debugController.debugSettings.value.includeScreenshot) {
                captureWindowScreenshotBase64(env.context.findActivityOrNull())
            } else {
                null
            }
        transientUi.activeModal.value =
            WorkspaceModal.QuickDebugDump(screenshotBase64 = screenshotBase64)
    }
}

private fun handleReviveClosedTab(
    viewModel: MainViewModel,
    env: WorkspaceHostEnv,
    tabId: String,
) {
    viewModel.closedTabsController.revive(tabId) { revived ->
        env.dismissKeyboard()
        env.scope.launch {
            if (env.drawerState.isOpen) env.drawerState.close()
            env.snackbarHostState.currentSnackbarData?.dismiss()
            env.snackbarHostState.showSnackbar(
                env.resources.getString(R.string.snackbar_tab_revived, revived.title),
            )
        }
    }
}

private fun handleSelectTab(
    viewModel: MainViewModel,
    env: WorkspaceHostEnv,
    transientUi: WorkspaceTransientUiState,
    tabId: String,
) {
    val wasOnNotes = viewModel.notesNav.isNotesSelected.value
    val currentId = viewModel.chromeState.value.activeTab?.id
    if (!wasOnNotes && tabId == currentId) {
        if (isTaskSummaryVisibleFor(viewModel, transientUi, tabId)) {
            transientUi.taskSummaryTabId.value = null
            transientUi.taskSummaryAllowEmpty.value = false
        } else {
            env.dismissKeyboard()
            transientUi.taskSummaryTabId.value = tabId
            transientUi.taskSummaryAllowEmpty.value = true
        }
    } else {
        env.dismissKeyboard()
        if (transientUi.searchTabId.value != tabId) {
            transientUi.searchTabId.value = null
        }
        viewModel.selectTab(tabId)
        transientUi.taskSummaryTabId.value = tabId
        transientUi.taskSummaryAllowEmpty.value = false
    }
}

private fun handleToggleTaskSummary(
    viewModel: MainViewModel,
    env: WorkspaceHostEnv,
    transientUi: WorkspaceTransientUiState,
) {
    val currentId = viewModel.chromeState.value.activeTab?.id ?: return
    if (isTaskSummaryVisibleFor(viewModel, transientUi, currentId)) {
        transientUi.taskSummaryTabId.value = null
        transientUi.taskSummaryAllowEmpty.value = false
    } else {
        env.dismissKeyboard()
        transientUi.taskSummaryTabId.value = currentId
        transientUi.taskSummaryAllowEmpty.value = true
    }
}

private fun handleTogglePinTab(
    viewModel: MainViewModel,
    env: WorkspaceHostEnv,
    tab: TabRecord,
    pin: Boolean,
) {
    viewModel.updateTabPinned(tab.id, pin) { updated ->
        env.scope.launch {
            env.snackbarHostState.currentSnackbarData?.dismiss()
            env.snackbarHostState.showSnackbar(
                env.resources.getString(
                    if (pin) R.string.snackbar_tab_pinned else R.string.snackbar_tab_unpinned,
                    updated.title,
                ),
            )
        }
    }
}

private fun handleToggleTaskDone(
    viewModel: MainViewModel,
    env: WorkspaceHostEnv,
    tab: TabRecord,
    markDone: Boolean,
) {
    val nextStatus = if (markDone) TabStatus.DONE else TabStatus.IDLE
    viewModel.updateTabStatus(tab.id, nextStatus) {
        env.scope.launch {
            env.snackbarHostState.showSnackbar(
                if (markDone) "Tab marked as done" else "Tab marked as active",
            )
        }
    }
}

internal fun shouldConfirmCloseTab(tab: TabRecord): Boolean =
    !tab.agent.isShell && tab.status == TabStatus.WORKING

private fun handleRequestDeleteTab(
    viewModel: MainViewModel,
    env: WorkspaceHostEnv,
    transientUi: WorkspaceTransientUiState,
    tabId: String,
) {
    val tab = viewModel.chromeState.value.tabs.firstOrNull { it.id == tabId }
    if (tab != null && shouldConfirmCloseTab(tab)) {
        env.dismissKeyboard()
        transientUi.activeModal.value = WorkspaceModal.ConfirmCloseWorkingTab(tab.id)
    } else {
        handleDeleteTab(viewModel, env, tabId)
    }
}

private fun handleDeleteTab(
    viewModel: MainViewModel,
    env: WorkspaceHostEnv,
    tabId: String,
) {
    viewModel.deleteTab(tabId) { archived ->
        if (archived != null) {
            env.scope.launch {
                env.snackbarHostState.currentSnackbarData?.dismiss()
                val result =
                    env.snackbarHostState.showSnackbar(
                        message =
                            env.resources.getString(R.string.snackbar_tab_closed, archived.title),
                        actionLabel = env.resources.getString(R.string.action_undo),
                        withDismissAction = true,
                        duration = SnackbarDuration.Short,
                    )
                if (result == SnackbarResult.ActionPerformed) {
                    viewModel.closedTabsController.revive(archived.id)
                }
            }
        }
    }
}

private fun handleCloseFinishedTabs(
    viewModel: MainViewModel,
    env: WorkspaceHostEnv,
    openRecentlyClosedSheet: () -> Unit,
) {
    viewModel.closeFinishedTabs { archived ->
        env.scope.launch {
            env.snackbarHostState.currentSnackbarData?.dismiss()
            if (archived.size == 1) {
                val only = archived.first()
                val result =
                    env.snackbarHostState.showSnackbar(
                        message = env.resources.getString(R.string.snackbar_tab_closed, only.title),
                        actionLabel = env.resources.getString(R.string.action_undo),
                        withDismissAction = true,
                        duration = SnackbarDuration.Short,
                    )
                if (result == SnackbarResult.ActionPerformed) {
                    viewModel.closedTabsController.revive(only.id)
                }
            } else {
                val result =
                    env.snackbarHostState.showSnackbar(
                        message =
                            env.resources.getQuantityString(
                                R.plurals.snackbar_tabs_closed_count,
                                archived.size,
                                archived.size,
                            ),
                        actionLabel = env.resources.getString(R.string.action_recently_closed_tabs),
                        withDismissAction = true,
                        duration = SnackbarDuration.Short,
                    )
                if (result == SnackbarResult.ActionPerformed) {
                    openRecentlyClosedSheet()
                }
            }
        }
    }
}

private fun handleOpenAppSettings(
    viewModel: MainViewModel,
    env: WorkspaceHostEnv,
    transientUi: WorkspaceTransientUiState,
) {
    val cfg = viewModel.debugController.debugSettings.value
    if (cfg.enabled && cfg.includeScreenshot) {
        if (!transientUi.openingAppSettings.value) {
            transientUi.openingAppSettings.value = true
            env.scope.launch {
                try {
                    val shot = captureWindowScreenshotBase64(env.context.findActivityOrNull())
                    viewModel.openAppSettings(cachedWorkspaceScreenshotBase64 = shot)
                } finally {
                    transientUi.openingAppSettings.value = false
                }
            }
        }
    } else {
        viewModel.openAppSettings()
    }
}

@Composable
private fun rememberWorkspaceChatActions(
    viewModel: MainViewModel,
    scope: CoroutineScope,
    snackbarHostState: SnackbarHostState,
    activeModalState: MutableState<WorkspaceModal?>,
    openModelPickerForActiveTab: () -> Unit,
    tabDrafts: TabDraftRegistry,
    editAttachments: ComposerAttachments?,
): WorkspaceChatActions {
    val resources = LocalResources.current
    return remember(
        viewModel,
        scope,
        snackbarHostState,
        activeModalState,
        openModelPickerForActiveTab,
        tabDrafts,
        editAttachments,
        resources,
    ) {
        WorkspaceChatActions(
            onSendMessage = { rawText ->
                handleChatSendMessage(
                    viewModel = viewModel,
                    scope = scope,
                    snackbarHostState = snackbarHostState,
                    openModelPickerForActiveTab = openModelPickerForActiveTab,
                    rawText = rawText,
                )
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
                viewModel.retryLastUserPrompt(overridePermissionMode = PermissionMode.FULL_ACCESS)
            },
            onSignIn = {
                viewModel.chromeState.value.activeTab?.let {
                    viewModel.newTabController.openSignInTab(it.id)
                }
            },
            onRetryLastPrompt = { viewModel.retryLastUserPrompt() },
            onOpenArtifact = { artifact ->
                activeModalState.value = WorkspaceModal.ArtifactViewer(artifact)
            },
            onShareArtifact = { artifact ->
                activeModalState.value = WorkspaceModal.ArtifactShare(artifact)
            },
            onRetryHistory = { viewModel.historyController.retryActiveTab() },
            onLoadOlderMessages = { viewModel.historyController.loadOlderForActiveTab() },
            onSetReplyTarget = { replyTo ->
                viewModel.chromeState.value.activeTab?.let { tab ->
                    viewModel.setReplyTarget(tab.id, replyTo)
                }
            },
            onClearReplyTarget = {
                viewModel.chromeState.value.activeTab?.let { tab ->
                    viewModel.clearReplyTarget(tab.id)
                }
            },
            onTogglePinMessage = { message, pin ->
                val tabId =
                    message.tabId.takeIf { it.isNotBlank() }
                        ?: viewModel.chromeState.value.activeTab?.id
                if (tabId != null) {
                    viewModel.setMessagePinned(tabId, message.id, pin) {
                        scope.launch {
                            snackbarHostState.currentSnackbarData?.dismiss()
                            snackbarHostState.showSnackbar(
                                resources.getString(
                                    if (pin) R.string.snackbar_message_pinned
                                    else R.string.snackbar_message_unpinned,
                                ),
                            )
                        }
                    }
                }
            },
            onPrepareEditMessage = { message ->
                val tabId =
                    message.tabId.takeIf { it.isNotBlank() }
                        ?: viewModel.chromeState.value.activeTab?.id
                if (tabId != null) {
                    viewModel.prepareEditMessage(tabId, message)
                }
            },
            onPrepareEditQueuedMessage = { queuedMessage ->
                viewModel.chromeState.value.activeTab?.id?.let { tabId ->
                    viewModel.prepareEditQueuedMessage(tabId, queuedMessage)
                }
            },
            onCancelEditMessage = {
                viewModel.chromeState.value.activeTab?.id?.let { tabId ->
                    viewModel.clearEditAttachments(tabId)
                }
            },
            onEditMessage = { message, editedText, replyToMessageId ->
                val tabId =
                    message.tabId.takeIf { it.isNotBlank() }
                        ?: viewModel.chromeState.value.activeTab?.id
                if (tabId == null) {
                    Result.failure(IllegalStateException("No active tab"))
                } else {
                    viewModel.editMessage(
                        tabId = tabId,
                        message = message,
                        editedText = editedText,
                        replyToMessageId = replyToMessageId,
                    )
                }
            },
            onEditQueuedMessage = { queuedMessage, editedText, replyToMessageId ->
                val tabId = viewModel.chromeState.value.activeTab?.id
                if (tabId == null) {
                    Result.failure(IllegalStateException("No active tab"))
                } else {
                    viewModel.updateQueuedMessage(
                        tabId = tabId,
                        queuedMessage = queuedMessage,
                        editedText = editedText,
                        replyToMessageId = replyToMessageId,
                    )
                }
            },
            editAttachments = editAttachments,
            onForwardToTab = { targetTabId, text ->
                if (tabDrafts.prefillDraft(targetTabId, text)) {
                    val currentState = viewModel.chromeState.value
                    if (currentState.activeTab?.id != targetTabId) {
                        viewModel.selectTab(targetTabId)
                    }
                    val targetTitle =
                        currentState.tabs
                            .firstOrNull { it.id == targetTabId }
                            ?.title
                            ?.takeIf { it.isNotBlank() } ?: targetTabId
                    scope.launch {
                        snackbarHostState.currentSnackbarData?.dismiss()
                        snackbarHostState.showSnackbar(
                            resources.getString(R.string.snackbar_forwarded_to_tab, targetTitle),
                        )
                    }
                }
            },
            onShowMessage = { msg ->
                scope.launch {
                    snackbarHostState.currentSnackbarData?.dismiss()
                    snackbarHostState.showSnackbar(msg)
                }
            },
            onLoadToolDetails = { messageId, toolCallId, expectedStatus, force ->
                viewModel.historyController.loadToolDetailsForActiveTab(
                    messageId = messageId,
                    toolCallId = toolCallId,
                    expectedStatus = expectedStatus,
                    force = force,
                )
            },
            onChangeFolder = {
                viewModel.chromeState.value.activeTab?.let { tab ->
                    activeModalState.value = WorkspaceModal.ChangeTabFolder(tab.id)
                }
            },
            ptySessionProvider = { tabId, palette ->
                viewModel.ptySessions.getOrCreate(
                    tabId,
                    viewModel.chromeState.value.config,
                    palette,
                )
            },
            desktop =
                desktopUiSource(viewModel.desktop) {
                    activeModalState.value = WorkspaceModal.DesktopViewer
                },
        )
    }
}

internal fun desktopUiSource(desktop: DesktopController, onOpenViewer: () -> Unit) =
    DesktopUiSource(
        frame = desktop.stream.frame,
        streamState = desktop.stream.state,
        isPaneExpanded = desktop.isPaneExpanded,
        isBusy = desktop.isBusy,
        watch = desktop.stream::watch,
        onSetPaneExpanded = desktop::setPaneExpanded,
        onOpenViewer = onOpenViewer,
        onStart = desktop::start,
        onStop = desktop::stop,
        onRefresh = desktop::refresh,
        onTap = desktop.stream::tap,
        onTypeText = desktop.stream::typeText,
        onPressKey = desktop.stream::pressKey,
    )

private fun handleChatSendMessage(
    viewModel: MainViewModel,
    scope: CoroutineScope,
    snackbarHostState: SnackbarHostState,
    openModelPickerForActiveTab: () -> Unit,
    rawText: String,
) {
    val currentState = viewModel.chromeState.value
    val current = currentState.activeTab
    val modelCmd =
        if (current != null && !current.agent.isShell) parseModelSlashCommand(rawText) else null
    when (modelCmd) {
        is ModelSlashCommand.OpenPicker -> openModelPickerForActiveTab()

        is ModelSlashCommand.ResetToDefault -> {
            if (current != null) {
                viewModel.updateTabModel(current.id, null) {
                    scope.launch { snackbarHostState.showSnackbar("Model reset to default") }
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
                val resolvedId = resolveModelIdFromQuery(modelCmd.modelQuery, models)
                val label = formatModelChipLabel(resolvedId, models)
                viewModel.updateTabModel(current.id, resolvedId) {
                    scope.launch { snackbarHostState.showSnackbar("Model switched to $label") }
                }
            }
        }

        null -> viewModel.sendMessage(rawText)
    }
}

@Composable
internal fun WorkspaceNotesHost(
    viewModel: MainViewModel,
    state: WorkspaceChromeState,
    notes: List<ReminderNote>,
    fullModeTarget: NoteFullModeTarget?,
    snackbarHostState: SnackbarHostState,
    activeModalState: MutableState<WorkspaceModal?>,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val isConnected = state.connectionState == ConnectionState.CONNECTED
    val tabTitlesById = remember(state.tabs) { state.tabs.associate { it.id to it.title } }
    var permissionStatus by remember { mutableStateOf(ReminderPermissions.check(context)) }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                permissionStatus = ReminderPermissions.check(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    BackHandler(enabled = fullModeTarget != null) { viewModel.notesNav.closeFullMode() }

    if (fullModeTarget != null) {
        val existingNote =
            when (fullModeTarget) {
                NoteFullModeTarget.New -> null
                is NoteFullModeTarget.Existing ->
                    notes.firstOrNull { it.id == fullModeTarget.noteId }
            }
        var activeNoteId by
            remember(fullModeTarget) {
                mutableStateOf(
                    existingNote?.id ?: (fullModeTarget as? NoteFullModeTarget.Existing)?.noteId,
                )
            }
        if (existingNote != null && activeNoteId != existingNote.id) {
            activeNoteId = existingNote.id
        } else if (
            fullModeTarget is NoteFullModeTarget.New && existingNote == null && activeNoteId != null
        ) {
            activeNoteId = null
        }
        var errorMessage by remember(fullModeTarget) { mutableStateOf<String?>(null) }

        NoteFullModeScreen(
            state =
                NoteFullModeState(
                    note = existingNote,
                    isNewNote = fullModeTarget is NoteFullModeTarget.New,
                    lockedByTabTitle = existingNote?.lockedByTabId?.let { tabTitlesById[it] ?: it },
                    isConnected = isConnected,
                    errorMessage = errorMessage,
                ),
            callbacks =
                NoteFullModeCallbacks(
                    onBack = { viewModel.notesNav.closeFullMode() },
                    onSave = { draft ->
                        errorMessage = null
                        val currentId = activeNoteId ?: existingNote?.id
                        val currentNote =
                            currentId?.let { id -> notes.firstOrNull { it.id == id } }
                                ?: existingNote
                        val keepComplex =
                            currentNote?.schedule != null &&
                                draft.schedule == currentNote.schedule &&
                                draft.alert == currentNote.alert
                        val saved =
                            viewModel.reminders.saveDraftLocal(
                                existingNoteId = currentId,
                                title = draft.title,
                                body = draft.body,
                                schedule = draft.schedule,
                                alert = draft.alert,
                                keepComplexSchedule = keepComplex,
                            )
                        if (saved != null) {
                            activeNoteId = saved.id
                            if (fullModeTarget is NoteFullModeTarget.New) {
                                viewModel.notesNav.openNoteInFullMode(saved.id)
                            }
                        } else {
                            errorMessage = "Failed to save note"
                        }
                    },
                    onDelete = {
                        val id = activeNoteId ?: existingNote?.id ?: return@NoteFullModeCallbacks
                        if (viewModel.reminders.deleteNoteLocal(id)) {
                            viewModel.notesNav.closeFullMode()
                            scope.launch { snackbarHostState.showSnackbar("Note deleted") }
                        } else {
                            errorMessage = "Failed to delete note"
                        }
                    },
                    onComplete = {
                        val id = activeNoteId ?: existingNote?.id ?: return@NoteFullModeCallbacks
                        scope.launch {
                            viewModel.reminders
                                .ackNote(id, AckReminderRequest(ReminderAckAction.COMPLETE))
                                .onFailure { err ->
                                    errorMessage = err.message ?: "Failed to complete note"
                                }
                        }
                    },
                    onArchive = {
                        val id = activeNoteId ?: existingNote?.id ?: return@NoteFullModeCallbacks
                        if (viewModel.reminders.setStatusLocal(id, NoteStatus.ARCHIVED) == null) {
                            errorMessage = "Failed to archive note"
                        }
                    },
                    onReopen = {
                        val id = activeNoteId ?: existingNote?.id ?: return@NoteFullModeCallbacks
                        if (viewModel.reminders.setStatusLocal(id, NoteStatus.ACTIVE) == null) {
                            errorMessage = "Failed to reopen note"
                        }
                    },
                    onForkAgent = {
                        val id = activeNoteId ?: existingNote?.id ?: return@NoteFullModeCallbacks
                        viewModel.newTabController.clearError()
                        activeModalState.value =
                            WorkspaceModal.ForkTabWithNotes(preselectedNoteIds = listOf(id))
                    },
                    onJumpToLockedTab = { tabId -> viewModel.selectTab(tabId) },
                    onDetachFromTab = { tabId ->
                        val id = activeNoteId ?: existingNote?.id ?: return@NoteFullModeCallbacks
                        scope.launch {
                            viewModel.reminders.detachNoteFromTab(tabId, id).onFailure { err ->
                                errorMessage = err.message ?: "Failed to detach note"
                            }
                        }
                    },
                    onAttachPhoto = { uri ->
                        scope.launch {
                            val maxImageBytes =
                                state.serverInfo
                                    ?.reminders
                                    ?.maxImageBytes
                                    ?.takeIf { it > 0L }
                                    ?.coerceAtMost(Int.MAX_VALUE.toLong())
                                    ?.toInt() ?: DEFAULT_MAX_NOTE_IMAGE_BYTES
                            val payload =
                                when (val read = readImageUriPayload(context, uri, maxImageBytes)) {
                                    is NoteImageReadResult.Ok -> read
                                    NoteImageReadResult.TooLarge -> {
                                        errorMessage =
                                            "Selected image exceeds the " +
                                                formatNoteImageLimit(maxImageBytes) +
                                                " limit"
                                        return@launch
                                    }
                                    NoteImageReadResult.Failed -> {
                                        errorMessage = "Could not read selected image"
                                        return@launch
                                    }
                                }
                            val targetId =
                                activeNoteId
                                    ?: existingNote?.id
                                    ?: viewModel.reminders
                                        .saveDraftLocal(
                                            existingNoteId = null,
                                            title = "Photo note",
                                            body = "",
                                            schedule = null,
                                            alert = AlertConfig(),
                                        )
                                        ?.also { created ->
                                            activeNoteId = created.id
                                            viewModel.notesNav.openNoteInFullMode(created.id)
                                        }
                                        ?.id
                                    ?: return@launch
                            val attached =
                                viewModel.reminders.attachPhotoLocal(
                                    noteId = targetId,
                                    bytes = payload.bytes,
                                    mimeType = payload.mimeType,
                                )
                            if (attached == null) {
                                errorMessage = "Failed to attach image"
                            }
                        }
                    },
                    onDeleteMedia = { mediaId ->
                        val id = activeNoteId ?: existingNote?.id ?: return@NoteFullModeCallbacks
                        if (viewModel.reminders.deleteMediaLocal(id, mediaId) == null) {
                            errorMessage = "Failed to remove attachment"
                        }
                    },
                    onOpenHtmlMedia = { media ->
                        val id = activeNoteId ?: existingNote?.id ?: return@NoteFullModeCallbacks
                        activeModalState.value = WorkspaceModal.NoteHtmlViewer(id, media)
                    },
                    onLoadMediaBytes = { noteId, mediaId ->
                        viewModel.reminders.loadMediaBytes(noteId, mediaId).getOrNull()
                    },
                    onResolveMediaFile = viewModel.reminders::cachedMediaFile,
                ),
            modifier = modifier,
        )
    } else {
        @Suppress("DEPRECATION") val clipboard = LocalClipboardManager.current
        val markedDoneMsg = resources.getString(R.string.notes_snackbar_marked_done)
        val archivedMsg = resources.getString(R.string.notes_snackbar_archived)
        val undoLabel = resources.getString(R.string.notes_snackbar_undo)
        val copiedMsg = resources.getString(R.string.notes_snackbar_copied)
        NotesTabScreen(
            state =
                NotesTabState(
                    notes = notes,
                    tabTitlesById = tabTitlesById,
                    isConnected = isConnected,
                    permissionStatus = permissionStatus,
                ),
            callbacks =
                NotesTabCallbacks(
                    onOpenFullMode = { noteId -> viewModel.notesNav.openNoteInFullMode(noteId) },
                    onCreateNote = { viewModel.notesNav.openNewNoteEditor() },
                    onForkAgent = { noteIds ->
                        viewModel.newTabController.clearError()
                        activeModalState.value =
                            WorkspaceModal.ForkTabWithNotes(preselectedNoteIds = noteIds)
                    },
                    onJumpToTab = { tabId -> viewModel.selectTab(tabId) },
                    onCompleteNote = { note ->
                        scope.launch {
                            viewModel.reminders
                                .ackNote(note.id, AckReminderRequest(ReminderAckAction.COMPLETE))
                                .onSuccess {
                                    val result =
                                        snackbarHostState.showSnackbar(
                                            message = markedDoneMsg,
                                            actionLabel = undoLabel,
                                            duration = SnackbarDuration.Short,
                                        )
                                    if (result == SnackbarResult.ActionPerformed) {
                                        viewModel.reminders.setStatusLocal(note.id, note.status)
                                    }
                                }
                                .onFailure { err ->
                                    snackbarHostState.showSnackbar(
                                        err.message ?: "Failed to complete note",
                                    )
                                }
                        }
                    },
                    onArchiveNote = { note ->
                        if (
                            viewModel.reminders.setStatusLocal(note.id, NoteStatus.ARCHIVED) != null
                        ) {
                            scope.launch {
                                val result =
                                    snackbarHostState.showSnackbar(
                                        message = archivedMsg,
                                        actionLabel = undoLabel,
                                        duration = SnackbarDuration.Short,
                                    )
                                if (result == SnackbarResult.ActionPerformed) {
                                    viewModel.reminders.setStatusLocal(note.id, note.status)
                                }
                            }
                        }
                    },
                    onReopenNote = { note ->
                        viewModel.reminders.setStatusLocal(note.id, NoteStatus.ACTIVE)
                    },
                    onTogglePinNote = { note, pinned ->
                        viewModel.reminders.setPinnedLocal(note.id, pinned)
                    },
                    onCopyNote = { note ->
                        val text =
                            listOf(note.title.trim(), note.body.trim())
                                .filter { it.isNotEmpty() }
                                .joinToString("\n\n")
                        clipboard.setText(AnnotatedString(text))
                        scope.launch {
                            snackbarHostState.showSnackbar(
                                message = copiedMsg,
                                duration = SnackbarDuration.Short,
                            )
                        }
                    },
                    onOpenHtmlMedia = { note, media ->
                        activeModalState.value = WorkspaceModal.NoteHtmlViewer(note.id, media)
                    },
                    onLoadMediaBytes = { noteId, mediaId ->
                        viewModel.reminders.loadMediaBytes(noteId, mediaId).getOrNull()
                    },
                    onResolveMediaFile = viewModel.reminders::cachedMediaFile,
                    onOpenPermissionSettings = {
                        val intent =
                            when {
                                !permissionStatus.notificationsGranted ->
                                    ReminderPermissions.notificationSettingsIntent(context)
                                !permissionStatus.exactAlarmsGranted ->
                                    ReminderPermissions.exactAlarmSettingsIntent(context)
                                else -> ReminderPermissions.fullScreenIntentSettingsIntent(context)
                            }
                        runCatching { context.startActivity(intent) }
                    },
                ),
            modifier = modifier,
        )
    }
}

internal const val DEFAULT_MAX_NOTE_IMAGE_BYTES = 8 * 1024 * 1024
private const val IMAGE_READ_CHUNK_BYTES = 8 * 1024
private const val BYTES_PER_MIB = 1024 * 1024

internal sealed interface NoteImageReadResult {
    data class Ok(val bytes: ByteArray, val mimeType: String) : NoteImageReadResult

    data object TooLarge : NoteImageReadResult

    data object Failed : NoteImageReadResult
}

internal fun readStreamBounded(input: InputStream, maxBytes: Int): ByteArray? {
    require(maxBytes >= 0) { "maxBytes must be non-negative" }
    val out = ByteArrayOutputStream(minOf(maxBytes, IMAGE_READ_CHUNK_BYTES))
    val buffer = ByteArray(IMAGE_READ_CHUNK_BYTES)
    var total = 0
    while (true) {
        val remaining = maxBytes - total
        val toRead = if (remaining > 0) minOf(buffer.size, remaining) else 1
        val read = input.read(buffer, 0, toRead)
        if (read == -1) return out.toByteArray()
        if (remaining <= 0) return null
        out.write(buffer, 0, read)
        total += read
    }
}

private fun formatNoteImageLimit(maxBytes: Int): String =
    if (maxBytes >= BYTES_PER_MIB && maxBytes % BYTES_PER_MIB == 0) {
        "${maxBytes / BYTES_PER_MIB} MB"
    } else {
        "$maxBytes bytes"
    }

private suspend fun readImageUriPayload(
    context: Context,
    uri: Uri,
    maxBytes: Int = DEFAULT_MAX_NOTE_IMAGE_BYTES,
): NoteImageReadResult =
    withContext(Dispatchers.IO) {
        runCatching {
                val resolver = context.contentResolver
                val mime = resolver.getType(uri)?.takeIf { it.startsWith("image/") } ?: "image/jpeg"
                val stream =
                    resolver.openInputStream(uri) ?: return@runCatching NoteImageReadResult.Failed
                val bytes =
                    stream.use { readStreamBounded(it, maxBytes) }
                        ?: return@runCatching NoteImageReadResult.TooLarge
                NoteImageReadResult.Ok(bytes = bytes, mimeType = mime)
            }
            .getOrDefault(NoteImageReadResult.Failed)
    }
