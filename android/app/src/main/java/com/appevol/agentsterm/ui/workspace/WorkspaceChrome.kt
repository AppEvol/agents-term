package com.appevol.agentsterm.ui.workspace

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.appevol.agentsterm.R
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.HostHealth
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.data.agentLabel
import com.appevol.agentsterm.data.formatModelChipLabel
import com.appevol.agentsterm.data.isPtyShell
import com.appevol.agentsterm.data.isShell
import com.appevol.agentsterm.data.resolveAgentModelCatalog
import com.appevol.agentsterm.reminders.ui.AttachedNoteChipsBar
import com.appevol.agentsterm.skills.ComposerSkills
import com.appevol.agentsterm.ui.chat.ChatSearchControl
import com.appevol.agentsterm.ui.chat.ChatWorkspace
import com.appevol.agentsterm.ui.chat.ChatWorkspaceActions
import com.appevol.agentsterm.ui.chat.ChatWorkspaceContent
import com.appevol.agentsterm.ui.chat.ComposerAttachments
import com.appevol.agentsterm.ui.chat.ComposerNotes
import com.appevol.agentsterm.ui.chat.LocalComposerNotes
import com.appevol.agentsterm.ui.desktop.DesktopPane
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.terminal.PtyTerminalWorkspace
import com.appevol.agentsterm.ui.terminal.terminalThemePalette
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.LocalBackdropAnimationsEnabled
import com.appevol.agentsterm.ui.theme.ThemedButton
import com.appevol.agentsterm.ui.theme.ThemedOutlinedButton
import com.appevol.agentsterm.ui.theme.screenBackdrop
import com.appevol.agentsterm.ui.theme.themedCorner
import com.appevol.agentsterm.updates.DaemonUpdateActions
import com.appevol.agentsterm.updates.DaemonUpdateDialog
import com.appevol.agentsterm.updates.DaemonUpdateDialogs
import com.appevol.agentsterm.updates.daemonIdentityKey
import com.appevol.agentsterm.updates.evaluateDaemonCompatibility
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

@Composable
internal fun WorkspaceNavigationShell(
    isExpanded: Boolean,
    drawerState: DrawerState,
    state: WorkspaceChromeState,
    debugSharingEnabled: Boolean,
    revivingClosedTabId: String? = null,
    isNotesSelected: Boolean = false,
    notesBadgeCount: Int = 0,
    savedVmCount: Int = 0,
    actions: WorkspaceActions = WorkspaceActions(),
    hostHealthFlow: StateFlow<HostHealth?>? = null,
    onHostHealthSubscribed: (Boolean) -> Unit = {},
    content: @Composable () -> Unit,
) {
    if (isExpanded) {
        DisposableEffect(Unit) {
            onHostHealthSubscribed(true)
            onDispose { onHostHealthSubscribed(false) }
        }
        Row(modifier = Modifier.fillMaxSize()) {
            Surface(
                color = AppTheme.surfaces.sidebarContainer,
                modifier = Modifier.width(304.dp).fillMaxHeight(),
            ) {
                TabSidebarBody(
                    state = state,
                    debugSharingEnabled = debugSharingEnabled,
                    revivingClosedTabId = revivingClosedTabId,
                    isNotesSelected = isNotesSelected,
                    notesBadgeCount = notesBadgeCount,
                    onSelectNotes = actions.onSelectNotes,
                    onSelectTab = actions.onSelectTab,
                    onNewTab = actions.onNewTab,
                    onDeleteTab = actions.onDeleteTab,
                    onTogglePinTab = actions.onTogglePinTab,
                    onOpenTabOptions = actions.onOpenTabOptions,
                    onCloseFinishedTabs = actions.onCloseFinishedTabs,
                    onOpenRecentlyClosed = actions.onOpenRecentlyClosed,
                    onReviveClosedTab = actions.onReviveClosedTab,
                    onOpenSettings = actions.onOpenSettings,
                    onOpenAppSettings = actions.onOpenAppSettings,
                    onReconnect = actions.onReconnect,
                    savedVmCount = savedVmCount,
                    onOpenVmSwitcher = actions.onOpenVmSwitcher,
                    hostHealthFlow = hostHealthFlow,
                    onOpenHostHealthDetails = actions.onOpenHostHealthDetails,
                )
            }
            VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Box(modifier = Modifier.weight(1f)) { content() }
        }
    } else {
        val scope = rememberCoroutineScope()
        val focusManager = LocalFocusManager.current
        val keyboardController = LocalSoftwareKeyboardController.current
        val view = LocalView.current
        val drawerVisible = drawerState.isOpen || drawerState.targetValue == DrawerValue.Open
        var wasDrawerVisible by remember { mutableStateOf(false) }
        var drawerSearchResetKey by remember { mutableIntStateOf(0) }
        LaunchedEffect(drawerVisible) {
            onHostHealthSubscribed(drawerVisible)
            if (drawerVisible) {
                dismissSoftKeyboard(focusManager, keyboardController, view)
            } else if (wasDrawerVisible) {
                dismissSoftKeyboard(focusManager, keyboardController, view)
                drawerSearchResetKey += 1
            }
            wasDrawerVisible = drawerVisible
        }
        DisposableEffect(Unit) {
            onDispose { onHostHealthSubscribed(false) }
        }
        BackHandler(enabled = drawerVisible) { scope.launch { drawerState.close() } }
        ModalNavigationDrawer(
            drawerState = drawerState,
            drawerContent = {
                CompositionLocalProvider(LocalBackdropAnimationsEnabled provides drawerVisible) {
                    TabDrawerContent(
                        state = state,
                        debugSharingEnabled = debugSharingEnabled,
                        revivingClosedTabId = revivingClosedTabId,
                        resetSearchKey = drawerSearchResetKey,
                        isNotesSelected = isNotesSelected,
                        notesBadgeCount = notesBadgeCount,
                        onSelectNotes = {
                            actions.onSelectNotes()
                            scope.launch { drawerState.close() }
                        },
                        onSelectTab = { id ->
                            actions.onSelectTab(id)
                            scope.launch { drawerState.close() }
                        },
                        onNewTab = {
                            scope.launch {
                                drawerState.close()
                                actions.onNewTab()
                            }
                        },
                        onDeleteTab = actions.onDeleteTab,
                        onTogglePinTab = actions.onTogglePinTab,
                        onOpenTabOptions = { tabId ->
                            scope.launch { drawerState.close() }
                            actions.onOpenTabOptions(tabId)
                        },
                        onCloseFinishedTabs = actions.onCloseFinishedTabs,
                        onOpenRecentlyClosed = {
                            scope.launch { drawerState.close() }
                            actions.onOpenRecentlyClosed()
                        },
                        onReviveClosedTab = actions.onReviveClosedTab,
                        onOpenSettings = {
                            scope.launch { drawerState.close() }
                            actions.onOpenSettings()
                        },
                        onOpenAppSettings = {
                            scope.launch { drawerState.close() }
                            actions.onOpenAppSettings()
                        },
                        onReconnect = actions.onReconnect,
                        savedVmCount = savedVmCount,
                        onOpenVmSwitcher = {
                            scope.launch { drawerState.close() }
                            actions.onOpenVmSwitcher()
                        },
                        hostHealthFlow = hostHealthFlow,
                        onOpenHostHealthDetails = {
                            actions.onPrefetchHostHealthDetails()
                            scope.launch {
                                drawerState.close()
                                actions.onOpenHostHealthDetails()
                            }
                        },
                    )
                }
            },
            content = {
                Box(if (drawerVisible) Modifier.clearAndSetSemantics {} else Modifier) {
                    content()
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun WorkspaceScaffold(
    state: WorkspaceChromeState,
    isExpanded: Boolean,
    snackbarHostState: SnackbarHostState,
    uiState: WorkspaceChromeUiState = WorkspaceChromeUiState(),
    actions: WorkspaceActions = WorkspaceActions(),
    chatActions: WorkspaceChatActions = WorkspaceChatActions(),
    daemonUpdateActions: DaemonUpdateActions =
        DaemonUpdateActions(
            onStartSelfUpdate = actions.onUpdateDaemon ?: actions.onOpenSettings,
            onOpenSshSetup = actions.onOpenSettings,
        ),
    tabContent: TabContentSource = TabContentSource.Empty,
    composerAttachments: ComposerAttachments? = null,
    composerSkills: ComposerSkills? = null,
    activeDraft: TextFieldState? = rememberActiveDraft(state),
    notesContent: (@Composable (Modifier) -> Unit)? = null,
) {
    val activeTab = state.activeTab
    val finishedTabIds = state.finishedTabIds
    val activeTabFinished = activeTab != null && activeTab.id in finishedTabIds
    val daemonCompat = remember(state.serverInfo) { evaluateDaemonCompatibility(state.serverInfo) }
    val daemonIdentity =
        remember(state.serverInfo, state.config.host, state.config.port) {
            state.serverInfo?.daemonIdentityKey(state.config.host, state.config.port)
        }
    var activeDaemonDialog by remember { mutableStateOf<DaemonUpdateDialog?>(null) }
    val clipboard = LocalClipboardManager.current
    val copiedRollbackMsg = stringResource(R.string.snackbar_rollback_command_copied)
    val resolvedPtyPalette = uiState.ptyPalette ?: terminalThemePalette()
    val activeModelInfo =
        remember(activeTab?.agent, activeTab?.model, state.serverInfo?.agents) {
            if (activeTab == null || activeTab.agent.isShell) {
                null
            } else {
                val (models, defaultModel) =
                    resolveAgentModelCatalog(
                        activeTab.agent,
                        state.serverInfo?.agents.orEmpty(),
                    )
                formatModelChipLabel(activeTab.model, models, defaultModel)
            }
        }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val view = LocalView.current
    var previousActiveTabId by remember { mutableStateOf(activeTab?.id) }
    LaunchedEffect(activeTab?.id) {
        val currentId = activeTab?.id
        if (previousActiveTabId != null && currentId != previousActiveTabId) {
            dismissSoftKeyboard(focusManager, keyboardController, view)
        }
        previousActiveTabId = currentId
    }
    val isImeVisible = WindowInsets.isImeVisible
    val showBottomTabStrip = !isExpanded && !isImeVisible
    var scrollToTopNonce by remember(activeTab?.id) { mutableIntStateOf(0) }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        modifier = Modifier.screenBackdrop(),
        containerColor = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onBackground,
        topBar = {
            Column {
                WorkspaceTopBar(
                    state = state,
                    activeTab = activeTab,
                    activeModelInfo = activeModelInfo,
                    isExpanded = isExpanded,
                    uiState = uiState,
                    actions = actions,
                )
                WorkspaceStatusBanners(
                    state = state,
                    uiState = uiState,
                    daemonCompat = daemonCompat,
                    daemonIdentity = daemonIdentity,
                    onOpenDaemonDialog = { activeDaemonDialog = it },
                    onCopyRollbackCommand = { cmd ->
                        clipboard.setText(AnnotatedString(cmd))
                        actions.onShowMessage(copiedRollbackMsg)
                    },
                    actions = actions,
                    daemonUpdateActions = daemonUpdateActions,
                )
                if (!uiState.isNotesSelected) {
                    ActiveTabSummaryBanner(
                        activeTab = activeTab,
                        showTaskSummary = uiState.showTaskSummary,
                        showTaskSummaryWhenEmpty = uiState.showTaskSummaryWhenEmpty,
                        imeVisible = isImeVisible,
                        activeTabFinished = activeTabFinished,
                        activeStatusDetailFlow = tabContent.liveStatusDetailFlow,
                        activeTabHistoryFlow = tabContent.history,
                        onClick = { scrollToTopNonce++ },
                        onDismiss = actions.onDismissTaskSummary,
                    )
                    if (
                        activeTab != null &&
                            !activeTab.agent.isShell &&
                            activeTab.attachedNoteIds.isNotEmpty()
                    ) {
                        val attachedNotes =
                            remember(activeTab.attachedNoteIds, uiState.notes) {
                                val byId = uiState.notes.associateBy { it.id }
                                activeTab.attachedNoteIds.mapNotNull { byId[it] }
                            }
                        AttachedNoteChipsBar(
                            attachedNotes = attachedNotes,
                            onOpenNote = actions.onOpenNote,
                            onDetachNote = actions.onDetachNoteFromActiveTab,
                        )
                    }
                }
            }
        },
        bottomBar = {
            if (showBottomTabStrip) {
                QuickTabStrip(
                    tabs = state.orderedTabs,
                    activeTabId = activeTab?.id,
                    finishedTabIds = finishedTabIds,
                    isNotesSelected = uiState.isNotesSelected,
                    notesBadgeCount = uiState.notesBadgeCount,
                    canCreateTab = state.canCreateTab,
                    onSelectNotes = actions.onSelectNotes,
                    onSelect = actions.onSelectTab,
                    onLongPressTab = actions.onOpenTabOptions,
                    onNewTab = actions.onNewTab,
                )
            }
        },
    ) { innerPadding ->
        val contentPaddingModifier =
            Modifier.padding(innerPadding).consumeWindowInsets(innerPadding)
        if (uiState.isNotesSelected && notesContent != null) {
            notesContent(contentPaddingModifier)
        } else if (activeTab == null) {
            NoTabsPlaceholder(
                connectionState = state.connectionState,
                hostname =
                    state.serverInfo?.hostname?.ifBlank { state.config.host } ?: state.config.host,
                closedTabCount = state.closedTabs.size,
                onCreateTab = actions.onNewTab,
                onOpenRecentlyClosed = actions.onOpenRecentlyClosed,
                onOpenSettings = actions.onOpenSettings,
                modifier = contentPaddingModifier,
            )
        } else if (activeTab.isPtyShell && chatActions.ptySessionProvider != null) {
            val sessionProvider = chatActions.ptySessionProvider
            key(activeTab.id) {
                val ptySession =
                    remember(activeTab.id, state.config) {
                        sessionProvider(activeTab.id, resolvedPtyPalette)
                    }
                PtyTerminalWorkspace(
                    tab = activeTab,
                    session = ptySession,
                    palette = resolvedPtyPalette,
                    onShowMessage = actions.onShowMessage,
                    modifier = contentPaddingModifier,
                    scrollToTopNonce = scrollToTopNonce,
                )
            }
        } else {
            Column(modifier = contentPaddingModifier) {
                val desktop = chatActions.desktop
                if (desktop != null && !activeTab.agent.isShell) {
                    DesktopPane(status = state.desktopStatus, source = desktop)
                }
                val composerNotes =
                    remember(
                        activeTab.agent,
                        activeTab.attachedNoteIds.size,
                        actions.onOpenActiveTabNotesPicker,
                    ) {
                        if (activeTab.agent.isShell) {
                            null
                        } else {
                            ComposerNotes(
                                attachedCount = activeTab.attachedNoteIds.size,
                                onOpenNotesPicker = actions.onOpenActiveTabNotesPicker,
                            )
                        }
                    }
                val searchControl =
                    remember(
                        uiState.searchOpenForActiveTab,
                        uiState.searchFocusNonce,
                        actions.onDismissSearch,
                    ) {
                        ChatSearchControl(
                            isOpen = uiState.searchOpenForActiveTab,
                            focusNonce = uiState.searchFocusNonce,
                            onDismiss = actions.onDismissSearch,
                        )
                    }
                CompositionLocalProvider(LocalComposerNotes provides composerNotes) {
                    ActiveTabChatContent(
                        tab = activeTab,
                        state = state,
                        draft = requireNotNull(activeDraft),
                        tabContent = tabContent,
                        chatActions = chatActions,
                        attachments = composerAttachments,
                        skills = composerSkills,
                        searchControl = searchControl,
                        scrollToTopNonce = scrollToTopNonce,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }

    DaemonUpdateDialogs(
        activeDialog = activeDaemonDialog,
        workspaceState = state,
        daemonCompat = daemonCompat,
        sshProfile = uiState.sshProfile,
        daemonUpdateUiState = uiState.daemonUpdateUiState,
        daemonUpdateActions = daemonUpdateActions,
        onCopyCommand = { cmd ->
            clipboard.setText(AnnotatedString(cmd))
            actions.onShowMessage(copiedRollbackMsg)
        },
        onDismiss = { activeDaemonDialog = null },
    )
}

@Composable
private fun ActiveTabChatContent(
    tab: TabRecord,
    state: WorkspaceChromeState,
    draft: TextFieldState,
    tabContent: TabContentSource,
    chatActions: WorkspaceChatActions,
    modifier: Modifier = Modifier,
    attachments: ComposerAttachments? = null,
    skills: ComposerSkills? = null,
    searchControl: ChatSearchControl = ChatSearchControl(),
    scrollToTopNonce: Int = 0,
) {
    val workspaceChatActions =
        remember(tab.agent, chatActions) {
            ChatWorkspaceActions(
                onSendMessage = chatActions.onSendMessage,
                onSendStdin = if (tab.agent.isShell) chatActions.onSendStdin else null,
                onInterrupt = chatActions.onInterrupt,
                onForceInterrupt = chatActions.onForceInterrupt,
                onRemoveQueuedMessage = chatActions.onRemoveQueuedMessage,
                onRetryPendingOutgoing = chatActions.onRetryPendingOutgoing,
                onDismissPendingOutgoing = chatActions.onDismissPendingOutgoing,
                onRetryFullAccess = chatActions.onRetryFullAccess,
                onSignIn = chatActions.onSignIn,
                onRetryLastPrompt = chatActions.onRetryLastPrompt,
                onOpenArtifact = chatActions.onOpenArtifact,
                onShareArtifact = chatActions.onShareArtifact,
                onRetryHistory = chatActions.onRetryHistory,
                onLoadOlderMessages = chatActions.onLoadOlderMessages,
                onSetReplyTarget = chatActions.onSetReplyTarget,
                onClearReplyTarget = chatActions.onClearReplyTarget,
                onTogglePinMessage = chatActions.onTogglePinMessage,
                onPrepareEditMessage = chatActions.onPrepareEditMessage,
                onPrepareEditQueuedMessage = chatActions.onPrepareEditQueuedMessage,
                onCancelEditMessage = chatActions.onCancelEditMessage,
                onEditMessage = chatActions.onEditMessage,
                onEditQueuedMessage = chatActions.onEditQueuedMessage,
                editAttachments = chatActions.editAttachments,
                onForwardToTab = chatActions.onForwardToTab,
                onShareText = chatActions.onShareText,
                onShowMessage = chatActions.onShowMessage,
                onLoadToolDetails = chatActions.onLoadToolDetails,
                onChangeFolder = chatActions.onChangeFolder,
            )
        }
    val pinnedMessages by tabContent.pinnedMessages.collectAsStateWithLifecycle()
    val replyTargetsByTab by tabContent.replyTargetsByTab.collectAsStateWithLifecycle()
    val replyTarget = if (tab.agent.isShell) null else replyTargetsByTab[tab.id]
    val forwardableTabs =
        remember(state.orderedTabs) { state.orderedTabs.filterNot { it.isPtyShell } }
    val activeFeedFlow = tabContent.activeChatFeed
    if (activeFeedFlow != null) {
        val activeFeed by activeFeedFlow.collectAsStateWithLifecycle()
        val historyState by tabContent.history.collectAsStateWithLifecycle()
        val renderCache = activeFeed.renderCache
        if (activeFeed.tabId != tab.id || renderCache == null) {
            Box(modifier = modifier.fillMaxSize())
            return
        }
        ChatWorkspaceContent(
            tab = tab,
            feedSnapshot = activeFeed.snapshot,
            renderCache = renderCache,
            isLoading = historyState.isLoading,
            isConnected = state.connectionState == ConnectionState.CONNECTED,
            modifier = modifier,
            agentLabel = tab.agentLabel(state.serverInfo),
            actions = workspaceChatActions,
            activeStatusDetailFlow = tabContent.liveStatusDetailFlow,
            historyState = historyState,
            toolCallDetailsFlow = tabContent.toolCallDetails,
            attachments = attachments,
            skills = skills,
            draft = draft,
            selectionBlocksLookup = activeFeed.selectionBlocksLookup,
            pinnedMessages = pinnedMessages,
            replyTarget = replyTarget,
            forwardableTabs = forwardableTabs,
            searchControl = searchControl,
            scrollToTopNonce = scrollToTopNonce,
        )
    } else {
        val messages by tabContent.messages.collectAsStateWithLifecycle()
        val pendingOutgoing by tabContent.pendingOutgoing.collectAsStateWithLifecycle()
        val artifacts by tabContent.artifacts.collectAsStateWithLifecycle()
        val historyState by tabContent.history.collectAsStateWithLifecycle()
        val throughput = rememberThroughputLabels(state.throughput, tab.agent)
        ChatWorkspace(
            throughput = throughput,
            tab = tab,
            agentLabel = tab.agentLabel(state.serverInfo),
            draft = draft,
            messages = messages,
            pendingOutgoing = pendingOutgoing,
            artifacts = artifacts,
            activeStatusDetailFlow = tabContent.liveStatusDetailFlow,
            isLoading = historyState.isLoading,
            historyState = historyState,
            toolCallDetailsFlow = tabContent.toolCallDetails,
            isConnected = state.connectionState == ConnectionState.CONNECTED,
            modifier = modifier,
            actions = workspaceChatActions,
            attachments = attachments,
            skills = skills,
            pinnedMessages = pinnedMessages,
            replyTarget = replyTarget,
            forwardableTabs = forwardableTabs,
            searchControl = searchControl,
            scrollToTopNonce = scrollToTopNonce,
        )
    }
}

@Composable
private fun NoTabsPlaceholder(
    connectionState: ConnectionState,
    hostname: String,
    onCreateTab: () -> Unit,
    modifier: Modifier = Modifier,
    closedTabCount: Int = 0,
    onOpenRecentlyClosed: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
) {
    val connected = connectionState == ConnectionState.CONNECTED
    val isAuthError = connectionState == ConnectionState.AUTH_ERROR
    Column(
        modifier = modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Surface(
            shape = themedCorner(18.dp),
            color =
                if (isAuthError) {
                    MaterialTheme.colorScheme.errorContainer
                } else {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f)
                },
            modifier = Modifier.size(64.dp),
        ) {
            Icon(
                imageVector = if (isAuthError) Icons.Rounded.Lock else AppIcons.Hub,
                contentDescription = null,
                tint =
                    if (isAuthError) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                modifier = Modifier.padding(16.dp),
            )
        }
        Spacer(Modifier.height(16.dp))
        Text(
            text =
                when (connectionState) {
                    ConnectionState.CONNECTED ->
                        stringResource(R.string.status_connected_to, hostname)
                    ConnectionState.AUTH_ERROR ->
                        stringResource(R.string.status_auth_required_title, hostname)
                    else -> stringResource(R.string.status_connecting_to, hostname)
                },
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text =
                if (isAuthError) {
                    stringResource(R.string.empty_workspace_auth_error_description)
                } else {
                    stringResource(R.string.empty_workspace_description)
                },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(22.dp))
        if (isAuthError) {
            ThemedButton(
                onClick = onOpenSettings,
                shape = themedCorner(14.dp),
                modifier = Modifier.height(50.dp).testTag("empty_repair_button"),
            ) {
                Icon(Icons.Rounded.Lock, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.action_repair_vm))
            }
        } else {
            ThemedButton(
                onClick = onCreateTab,
                enabled = connected,
                shape = themedCorner(14.dp),
                modifier = Modifier.height(50.dp).testTag("empty_new_tab_button"),
            ) {
                Icon(Icons.Rounded.Add, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.action_new_tab))
            }
        }
        if (closedTabCount > 0) {
            Spacer(Modifier.height(10.dp))
            ThemedOutlinedButton(
                onClick = onOpenRecentlyClosed,
                enabled = connected,
                shape = themedCorner(14.dp),
                modifier = Modifier.height(46.dp).testTag("empty_recently_closed_button"),
            ) {
                Icon(AppIcons.History, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.action_recently_closed_tabs_count, closedTabCount))
            }
        }
    }
}
