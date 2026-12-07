package com.appevol.agentsterm.ui.workspace

import android.content.Context
import android.view.View
import android.view.inputmethod.InputMethodManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.appevol.agentsterm.R
import com.appevol.agentsterm.connect.SshProfile
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.PendingOutgoingMessage
import com.appevol.agentsterm.data.TabHistoryUiState
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.ToolCallStatus
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.data.agentLabel
import com.appevol.agentsterm.data.folderName
import com.appevol.agentsterm.data.formatModelChipLabel
import com.appevol.agentsterm.data.isActiveOverlay
import com.appevol.agentsterm.data.isPtyShell
import com.appevol.agentsterm.data.isRestarting
import com.appevol.agentsterm.data.isShell
import com.appevol.agentsterm.data.resolveAgentModelCatalog
import com.appevol.agentsterm.data.resolveTabLatestDetail
import com.appevol.agentsterm.data.resolveTabTaskSummary
import com.appevol.agentsterm.skills.ComposerSkills
import com.appevol.agentsterm.sync.ToolCallDetailKey
import com.appevol.agentsterm.sync.ToolCallDetailState
import com.appevol.agentsterm.terminal.PtyTabSession
import com.appevol.agentsterm.terminal.TerminalThemePalette
import com.appevol.agentsterm.ui.TabStatusDot
import com.appevol.agentsterm.ui.chat.ChatWorkspace
import com.appevol.agentsterm.ui.chat.ChatWorkspaceActions
import com.appevol.agentsterm.ui.chat.ComposerAttachments
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.markdown.ChatMarkdownCacheStore
import com.appevol.agentsterm.ui.markdown.LocalChatMarkdownCacheStore
import com.appevol.agentsterm.ui.markdown.LocalMarkdownLinkHandler
import com.appevol.agentsterm.ui.markdown.LocalMarkdownParseDispatcher
import com.appevol.agentsterm.ui.markdown.LocalMarkdownSyncParseThreshold
import com.appevol.agentsterm.ui.markdown.rememberMarkdownLinkHandler
import com.appevol.agentsterm.ui.terminal.PtyTerminalWorkspace
import com.appevol.agentsterm.ui.terminal.terminalThemePalette
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.MonoFontFamily
import com.appevol.agentsterm.ui.theme.ThemedButton
import com.appevol.agentsterm.ui.theme.ThemedOutlinedButton
import com.appevol.agentsterm.ui.theme.ThemedTextButton
import com.appevol.agentsterm.ui.theme.TitleBarBackground
import com.appevol.agentsterm.ui.theme.TitleBarIconButton
import com.appevol.agentsterm.ui.theme.inkBorder
import com.appevol.agentsterm.ui.theme.isGlassPanels
import com.appevol.agentsterm.ui.theme.isInkedControls
import com.appevol.agentsterm.ui.theme.panelEdges
import com.appevol.agentsterm.ui.theme.screenBackdrop
import com.appevol.agentsterm.ui.theme.solid
import com.appevol.agentsterm.ui.theme.statusColor
import com.appevol.agentsterm.ui.theme.statusLabel
import com.appevol.agentsterm.ui.theme.themedCorner
import com.appevol.agentsterm.ui.theme.titleBarColors
import com.appevol.agentsterm.ui.theme.titleBarTitleStyle
import com.appevol.agentsterm.updates.AppUpdateUiState
import com.appevol.agentsterm.updates.DaemonAutoRollbackBanner
import com.appevol.agentsterm.updates.DaemonBreakglassRecoveryBanner
import com.appevol.agentsterm.updates.DaemonCompatibilityInfo
import com.appevol.agentsterm.updates.DaemonUpdateActions
import com.appevol.agentsterm.updates.DaemonUpdateDialog
import com.appevol.agentsterm.updates.DaemonUpdateDialogs
import com.appevol.agentsterm.updates.DaemonUpdateStatusBanner
import com.appevol.agentsterm.updates.DaemonUpdateUiState
import com.appevol.agentsterm.updates.daemonIdentityKey
import com.appevol.agentsterm.updates.evaluateDaemonCompatibility
import com.appevol.agentsterm.updates.triggerBreakglassSshRevert
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

@Immutable
internal data class WorkspaceChromeUiState(
    val debugSharingEnabled: Boolean = false,
    val showOverflowMenu: Boolean = false,
    val showTaskSummary: Boolean = false,
    val showTaskSummaryWhenEmpty: Boolean = false,
    val defaultSystemPrompt: String = "",
    val appUpdateState: AppUpdateUiState = AppUpdateUiState(),
    val sshProfile: SshProfile = SshProfile(),
    val daemonUpdateUiState: DaemonUpdateUiState = DaemonUpdateUiState(),
    val daemonCompatibilityOverride: DaemonCompatibilityInfo? = null,
    val ptyPalette: TerminalThemePalette? = null,
    val imeVisibleOverride: Boolean? = null,
)

internal fun dismissSoftKeyboard(
    focusManager: FocusManager,
    keyboardController: SoftwareKeyboardController?,
    view: View,
) {
    focusManager.clearFocus(force = true)
    keyboardController?.hide()
    val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
    imm?.hideSoftInputFromWindow(view.windowToken, 0)
}

@Immutable
internal data class WorkspaceActions(
    val onToggleOverflow: (Boolean) -> Unit = {},
    val onOpenAppUpdate: () -> Unit = {},
    val onOpenDrawer: () -> Unit = {},
    val onNewTab: () -> Unit = {},
    val onQuickDebugDump: () -> Unit = {},
    val onSelectTab: (String) -> Unit = {},
    val onToggleTaskSummary: () -> Unit = {},
    val onDismissTaskSummary: () -> Unit = {},
    val onRenameTab: () -> Unit = {},
    val onChangePermission: () -> Unit = {},
    val onChangeSystemPrompt: () -> Unit = {},
    val onChangeModel: () -> Unit = {},
    val onTogglePinTab: (TabRecord, Boolean) -> Unit = { _, _ -> },
    val onToggleTaskDone: (TabRecord, Boolean) -> Unit = { _, _ -> },
    val onDeleteTab: (String) -> Unit = {},
    val onCloseFinishedTabs: () -> Unit = {},
    val onOpenRecentlyClosed: () -> Unit = {},
    val onOpenSettings: () -> Unit = {},
    val onUpdateDaemon: (() -> Unit)? = null,
    val onOpenAppSettings: () -> Unit = {},
    val onReconnect: () -> Unit = {},
    val onShowMessage: (String) -> Unit = {},
)

@Immutable
internal data class WorkspaceChatActions(
    val onSendMessage: (String) -> Unit = {},
    val onSendStdin: ((data: String?, eof: Boolean) -> Unit)? = null,
    val onInterrupt: () -> Unit = {},
    val onForceInterrupt: (String?) -> Unit = {},
    val onRemoveQueuedMessage: (String) -> Unit = {},
    val onRetryPendingOutgoing: (String) -> Unit = {},
    val onDismissPendingOutgoing: (String) -> Unit = {},
    val onRetryFullAccess: () -> Unit = {},
    val onSignIn: () -> Unit = {},
    val onRetryLastPrompt: () -> Unit = {},
    val onOpenArtifact: (HtmlArtifact) -> Unit = {},
    val onShareArtifact: (HtmlArtifact) -> Unit = {},
    val onRetryHistory: () -> Unit = {},
    val onLoadOlderMessages: () -> Unit = {},
    val onLoadToolDetails:
        ((
            messageId: String,
            toolCallId: String,
            expectedStatus: ToolCallStatus?,
            force: Boolean,
        ) -> Unit)? =
        null,
    val ptySessionProvider: ((tabId: String, palette: TerminalThemePalette) -> PtyTabSession)? =
        null,
)

// Keep the editors composed while their tabs are open, including while Settings covers the
// workspace.
@Composable
internal fun rememberActiveDraft(state: WorkspaceChromeState): TextFieldState? {
    var activeDraft: TextFieldState? = null
    val selectedId = state.activeTab?.id
    for (tab in state.tabs) {
        val draft = key(state.config.host, state.config.port, tab.id) { rememberTextFieldState() }
        if (tab.id == selectedId) activeDraft = draft
    }
    return activeDraft
}

@Composable
internal fun WorkspaceNavigationShell(
    isExpanded: Boolean,
    drawerState: DrawerState,
    state: WorkspaceChromeState,
    debugSharingEnabled: Boolean,
    actions: WorkspaceActions = WorkspaceActions(),
    content: @Composable () -> Unit,
) {
    if (isExpanded) {
        Row(modifier = Modifier.fillMaxSize()) {
            Surface(
                color = sidebarColor,
                modifier = Modifier.width(304.dp).fillMaxHeight(),
            ) {
                TabSidebarBody(
                    state = state,
                    debugSharingEnabled = debugSharingEnabled,
                    onSelectTab = actions.onSelectTab,
                    onNewTab = actions.onNewTab,
                    onDeleteTab = actions.onDeleteTab,
                    onTogglePinTab = actions.onTogglePinTab,
                    onCloseFinishedTabs = actions.onCloseFinishedTabs,
                    onOpenRecentlyClosed = actions.onOpenRecentlyClosed,
                    onOpenSettings = actions.onOpenSettings,
                    onOpenAppSettings = actions.onOpenAppSettings,
                    onReconnect = actions.onReconnect,
                )
            }
            VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Box(modifier = Modifier.weight(1f)) {
                content()
            }
        }
    } else {
        val scope = rememberCoroutineScope()
        val focusManager = LocalFocusManager.current
        val keyboardController = LocalSoftwareKeyboardController.current
        val view = LocalView.current
        val drawerVisible = drawerState.isOpen || drawerState.targetValue == DrawerValue.Open
        LaunchedEffect(drawerVisible) {
            if (drawerVisible) dismissSoftKeyboard(focusManager, keyboardController, view)
        }
        BackHandler(enabled = drawerVisible) {
            scope.launch { drawerState.close() }
        }
        ModalNavigationDrawer(
            drawerState = drawerState,
            drawerContent = {
                TabDrawerContent(
                    state = state,
                    debugSharingEnabled = debugSharingEnabled,
                    onSelectTab = { id ->
                        actions.onSelectTab(id)
                        scope.launch { drawerState.close() }
                    },
                    onNewTab = {
                        scope.launch { drawerState.close() }
                        actions.onNewTab()
                    },
                    onDeleteTab = actions.onDeleteTab,
                    onTogglePinTab = actions.onTogglePinTab,
                    onCloseFinishedTabs = actions.onCloseFinishedTabs,
                    onOpenRecentlyClosed = {
                        scope.launch { drawerState.close() }
                        actions.onOpenRecentlyClosed()
                    },
                    onOpenSettings = {
                        scope.launch { drawerState.close() }
                        actions.onOpenSettings()
                    },
                    onOpenAppSettings = {
                        scope.launch { drawerState.close() }
                        actions.onOpenAppSettings()
                    },
                    onReconnect = actions.onReconnect,
                )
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
    activeMessagesFlow: StateFlow<List<ChatMessage>>? = null,
    activeMessages: List<ChatMessage> = emptyList(),
    activePendingOutgoingFlow: StateFlow<List<PendingOutgoingMessage>>? = null,
    activePendingOutgoing: List<PendingOutgoingMessage> = emptyList(),
    activeArtifactsFlow: StateFlow<List<HtmlArtifact>>? = null,
    activeArtifacts: List<HtmlArtifact> = emptyList(),
    activeStatusDetailFlow: StateFlow<String?>? = null,
    activeTabHistoryFlow: StateFlow<TabHistoryUiState>? = null,
    toolCallDetailsFlow: StateFlow<Map<ToolCallDetailKey, ToolCallDetailState>>? = null,
    composerAttachments: ComposerAttachments? = null,
    composerSkills: ComposerSkills? = null,
    activeDraft: TextFieldState? = rememberActiveDraft(state),
) {
    val activeTab = state.activeTab
    val finishedTabIds = state.finishedTabIds
    val activeTabFinished = activeTab != null && activeTab.id in finishedTabIds
    val daemonCompat =
        uiState.daemonCompatibilityOverride
            ?: remember(state.serverInfo) { evaluateDaemonCompatibility(state.serverInfo) }
    val daemonIdentity =
        remember(state.serverInfo, state.config.host, state.config.port) {
            state.serverInfo?.daemonIdentityKey(state.config.host, state.config.port)
        }
    var dismissedOutdatedDaemonKey by remember { mutableStateOf<String?>(null) }
    var activeDaemonDialog by remember { mutableStateOf<DaemonUpdateDialog?>(null) }
    val clipboard = LocalClipboardManager.current
    val copiedRollbackMsg = stringResource(R.string.snackbar_rollback_command_copied)
    val updateDaemonAction = actions.onUpdateDaemon ?: actions.onOpenSettings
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
    val markdownCacheScope = rememberCoroutineScope()
    val parseDispatcher = LocalMarkdownParseDispatcher.current
    val syncParseThreshold = LocalMarkdownSyncParseThreshold.current
    val markdownCacheStore =
        remember(markdownCacheScope, parseDispatcher, syncParseThreshold) {
            ChatMarkdownCacheStore(
                scope = markdownCacheScope,
                parseDispatcher = parseDispatcher,
                syncThresholdChars = syncParseThreshold,
            )
        }
    val markdownLinkHandler = rememberMarkdownLinkHandler()
    DisposableEffect(markdownCacheStore) {
        onDispose { markdownCacheStore.cancelAll() }
    }
    val tabIds = remember(state.tabs) { state.tabs.mapTo(HashSet(state.tabs.size)) { it.id } }
    LaunchedEffect(markdownCacheStore, tabIds) {
        markdownCacheStore.retainTabs(tabIds)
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
    val isImeVisible = uiState.imeVisibleOverride ?: WindowInsets.isImeVisible
    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        modifier = Modifier.screenBackdrop(),
        containerColor = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onBackground,
        topBar = {
            Column {
                val titleBar = AppTheme.chrome.titleBar
                TitleBarBackground {
                    TopAppBar(
                        colors = titleBarColors(),
                        navigationIcon = {
                            if (!isExpanded) {
                                TitleBarIconButton(
                                    onClick = actions.onOpenDrawer,
                                    modifier = Modifier.testTag("open_drawer_button"),
                                ) {
                                    BadgedBox(
                                        badge = {
                                            if (state.attentionCount > 0) {
                                                Badge { Text(state.attentionCount.toString()) }
                                            }
                                        },
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Menu,
                                            contentDescription =
                                                stringResource(R.string.action_tabs),
                                        )
                                    }
                                }
                            }
                        },
                        title = {
                            Column {
                                Text(
                                    text = activeTab?.title ?: stringResource(R.string.app_name),
                                    style =
                                        titleBarTitleStyle(MaterialTheme.typography.titleMedium),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier =
                                        Modifier.fillMaxWidth()
                                            .clip(themedCorner(6.dp))
                                            .clickable(
                                                enabled = activeTab != null,
                                                onClickLabel =
                                                    stringResource(
                                                        R.string.action_toggle_task_summary,
                                                    ),
                                                onClick = actions.onToggleTaskSummary,
                                            )
                                            .testTag("top_bar_tab_title"),
                                )
                                if (activeTab != null) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        if (activeTab.pinned) {
                                            Icon(
                                                imageVector = AppIcons.PushPin,
                                                contentDescription =
                                                    stringResource(R.string.tab_pinned_indicator),
                                                tint = titleBar.content.copy(alpha = 0.85f),
                                                modifier =
                                                    Modifier.size(12.dp)
                                                        .testTag("topbar_pinned_icon"),
                                            )
                                        }
                                        if (activeTabFinished) {
                                            Icon(
                                                imageVector = Icons.Rounded.CheckCircle,
                                                contentDescription = null,
                                                tint = titleBar.semantic.success,
                                                modifier =
                                                    Modifier.size(13.dp)
                                                        .testTag("topbar_done_icon"),
                                            )
                                        } else {
                                            TabStatusDot(
                                                status = activeTab.status,
                                                dotSize = 7.dp,
                                                colors = titleBar.semantic,
                                                modifier = Modifier.testTag("top_bar_status_dot"),
                                            )
                                        }
                                        Text(
                                            text =
                                                "${activeTab.agentLabel(state.serverInfo)} · ${activeTab.folderName}",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontFamily = MonoFontFamily,
                                            color = titleBar.mutedContent,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier =
                                                Modifier.weight(1f, fill = false)
                                                    .clickable(
                                                        onClick = actions.onToggleTaskSummary,
                                                    ),
                                        )
                                        if (activeTabFinished) {
                                            Surface(
                                                shape = themedCorner(6.dp),
                                                color =
                                                    titleBar.semantic.success.copy(alpha = 0.18f),
                                                modifier = Modifier.testTag("topbar_done_badge"),
                                            ) {
                                                Text(
                                                    text = statusLabel(TabStatus.DONE),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = titleBar.semantic.success,
                                                    modifier =
                                                        Modifier.padding(
                                                            horizontal = 5.dp,
                                                            vertical = 1.dp,
                                                        ),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        },
                        actions = {
                            if (uiState.debugSharingEnabled) {
                                TitleBarIconButton(
                                    onClick = actions.onQuickDebugDump,
                                    modifier = Modifier.testTag("top_debug_dump_button"),
                                ) {
                                    Icon(
                                        imageVector = AppIcons.BugReport,
                                        contentDescription =
                                            stringResource(R.string.action_quick_debug_dump),
                                        tint = titleBar.semantic.success,
                                    )
                                }
                            }
                            TitleBarIconButton(
                                onClick = actions.onNewTab,
                                enabled = state.canCreateTab,
                                modifier = Modifier.testTag("top_new_tab_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Add,
                                    contentDescription = newTabButtonLabel(state.canCreateTab),
                                )
                            }
                            Box {
                                TitleBarIconButton(
                                    onClick = { actions.onToggleOverflow(true) },
                                    modifier = Modifier.testTag("overflow_menu_button"),
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            imageVector = Icons.Rounded.MoreVert,
                                            contentDescription =
                                                stringResource(R.string.action_more),
                                        )
                                        if (uiState.appUpdateState.showOverflowBadge) {
                                            Box(
                                                modifier =
                                                    Modifier.align(Alignment.TopEnd)
                                                        .size(8.dp)
                                                        .clip(CircleShape)
                                                        .background(titleBar.semantic.warning)
                                                        .testTag("overflow_update_badge"),
                                            )
                                        }
                                    }
                                }
                                // The comic look prints the menu on an inked panel.
                                val comicMenu = isInkedControls
                                DropdownMenu(
                                    expanded = uiState.showOverflowMenu,
                                    onDismissRequest = { actions.onToggleOverflow(false) },
                                    shape =
                                        if (comicMenu) themedCorner(12.dp) else MenuDefaults.shape,
                                    containerColor =
                                        if (comicMenu) AppTheme.inks.panel
                                        else MenuDefaults.containerColor.solid(),
                                    border = if (comicMenu) inkBorder() else null,
                                ) {
                                    val availableRelease = uiState.appUpdateState.latestRelease
                                    if (
                                        uiState.appUpdateState.updateAvailable &&
                                            availableRelease != null
                                    ) {
                                        DropdownMenuItem(
                                            leadingIcon = {
                                                Icon(
                                                    imageVector = AppIcons.SystemUpdate,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.size(18.dp),
                                                )
                                            },
                                            text = {
                                                Column {
                                                    Text(
                                                        text =
                                                            stringResource(
                                                                R.string.menu_app_update_title,
                                                            ),
                                                        style = MaterialTheme.typography.bodyMedium,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = MaterialTheme.colorScheme.primary,
                                                    )
                                                    Text(
                                                        text =
                                                            stringResource(
                                                                R.string.menu_app_update_subtitle,
                                                                availableRelease.version.shortLabel,
                                                            ),
                                                        style = MaterialTheme.typography.labelSmall,
                                                        fontFamily = MonoFontFamily,
                                                        color =
                                                            MaterialTheme.colorScheme
                                                                .onSurfaceVariant,
                                                    )
                                                }
                                            },
                                            onClick = {
                                                actions.onToggleOverflow(false)
                                                actions.onOpenAppUpdate()
                                            },
                                            modifier = Modifier.testTag("menu_app_update"),
                                        )
                                        HorizontalDivider(
                                            color = MaterialTheme.colorScheme.outlineVariant,
                                        )
                                    }
                                    if (activeTab != null) {
                                        DropdownMenuItem(
                                            text = {
                                                Text(stringResource(R.string.action_rename_tab))
                                            },
                                            onClick = {
                                                actions.onToggleOverflow(false)
                                                actions.onRenameTab()
                                            },
                                        )
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    stringResource(
                                                        if (activeTab.pinned) {
                                                            R.string.action_unpin_tab
                                                        } else {
                                                            R.string.action_pin_tab
                                                        },
                                                    ),
                                                )
                                            },
                                            onClick = {
                                                actions.onToggleOverflow(false)
                                                actions.onTogglePinTab(
                                                    activeTab,
                                                    !activeTab.pinned,
                                                )
                                            },
                                            modifier = Modifier.testTag("menu_toggle_pin_tab"),
                                        )
                                        if (!activeTab.agent.isShell) {
                                            DropdownMenuItem(
                                                text = {
                                                    Text("Model (${activeModelInfo ?: "Default"})")
                                                },
                                                onClick = {
                                                    actions.onToggleOverflow(false)
                                                    actions.onChangeModel()
                                                },
                                                modifier = Modifier.testTag("menu_change_model"),
                                            )
                                            DropdownMenuItem(
                                                text = {
                                                    Text(
                                                        "Permission mode (${activeTab.permissionMode.wireValue})",
                                                    )
                                                },
                                                onClick = {
                                                    actions.onToggleOverflow(false)
                                                    actions.onChangePermission()
                                                },
                                            )
                                            val activeSystemPrompt = activeTab.systemPrompt
                                            val systemPromptStatus =
                                                when {
                                                    activeSystemPrompt.isNullOrBlank() -> "Empty"
                                                    activeSystemPrompt.trim() ==
                                                        uiState.defaultSystemPrompt.trim() ->
                                                        "Default"
                                                    else -> "Custom"
                                                }
                                            DropdownMenuItem(
                                                text = {
                                                    Text("System prompt ($systemPromptStatus)")
                                                },
                                                onClick = {
                                                    actions.onToggleOverflow(false)
                                                    actions.onChangeSystemPrompt()
                                                },
                                                modifier = Modifier.testTag("menu_system_prompt"),
                                            )
                                            if (activeTab.status != TabStatus.WORKING) {
                                                DropdownMenuItem(
                                                    text = {
                                                        Text(
                                                            stringResource(
                                                                if (activeTabFinished) {
                                                                    R.string.action_mark_tab_active
                                                                } else {
                                                                    R.string.action_mark_task_done
                                                                },
                                                            ),
                                                        )
                                                    },
                                                    onClick = {
                                                        actions.onToggleOverflow(false)
                                                        actions.onToggleTaskDone(
                                                            activeTab,
                                                            !activeTabFinished,
                                                        )
                                                    },
                                                    modifier =
                                                        Modifier.testTag("menu_toggle_task_done"),
                                                )
                                            }
                                        }
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    text =
                                                        stringResource(R.string.action_close_tab),
                                                    color = AppTheme.colors.danger,
                                                )
                                            },
                                            onClick = {
                                                actions.onToggleOverflow(false)
                                                actions.onDeleteTab(activeTab.id)
                                            },
                                        )
                                    }
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                if (state.closedTabs.isNotEmpty()) {
                                                    stringResource(
                                                        R.string.action_recently_closed_tabs_count,
                                                        state.closedTabs.size,
                                                    )
                                                } else {
                                                    stringResource(
                                                        R.string.action_recently_closed_tabs,
                                                    )
                                                },
                                            )
                                        },
                                        onClick = {
                                            actions.onToggleOverflow(false)
                                            actions.onOpenRecentlyClosed()
                                        },
                                        modifier = Modifier.testTag("menu_recently_closed_tabs"),
                                    )
                                    DropdownMenuItem(
                                        text = {
                                            Text(stringResource(R.string.action_app_settings))
                                        },
                                        onClick = {
                                            actions.onToggleOverflow(false)
                                            actions.onOpenAppSettings()
                                        },
                                        modifier = Modifier.testTag("menu_app_settings"),
                                    )
                                    DropdownMenuItem(
                                        text = {
                                            Text(stringResource(R.string.action_vm_settings))
                                        },
                                        onClick = {
                                            actions.onToggleOverflow(false)
                                            actions.onOpenSettings()
                                        },
                                    )
                                }
                            }
                        },
                    )
                }

                // Connection warning strip when offline, auth-rejected, or reconnecting
                if (state.connectionState != ConnectionState.CONNECTED) {
                    val isAuthError = state.connectionState == ConnectionState.AUTH_ERROR
                    Surface(
                        color =
                            when (state.connectionState) {
                                ConnectionState.CONNECTING ->
                                    MaterialTheme.colorScheme.primaryContainer
                                ConnectionState.AUTH_ERROR ->
                                    MaterialTheme.colorScheme.errorContainer
                                else -> AppTheme.colors.warning.copy(alpha = 0.2f)
                            },
                        modifier = Modifier.fillMaxWidth().testTag("connection_banner"),
                    ) {
                        Row(
                            modifier =
                                Modifier.fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector =
                                    if (isAuthError) Icons.Rounded.Lock else AppIcons.WifiOff,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text =
                                    when {
                                        uiState.daemonUpdateUiState.awaitingReconnectAfterRestart &&
                                            !uiState.daemonUpdateUiState
                                                .reconnectTimedOutAfterUpdate ->
                                            stringResource(R.string.status_daemon_update_restarting)

                                        state.connectionState == ConnectionState.CONNECTING ->
                                            stringResource(
                                                R.string.status_connecting_to,
                                                state.config.host,
                                            )

                                        state.connectionState == ConnectionState.AUTH_ERROR ->
                                            stringResource(R.string.status_auth_error)

                                        else ->
                                            state.connectionError
                                                ?: stringResource(
                                                    R.string.status_disconnected_default,
                                                )
                                    },
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (isAuthError) {
                                ThemedTextButton(
                                    onClick = actions.onOpenSettings,
                                    modifier = Modifier.testTag("banner_repair_button"),
                                ) {
                                    Text(stringResource(R.string.action_repair_connection))
                                }
                            } else if (state.connectionState != ConnectionState.CONNECTING) {
                                IconButton(
                                    onClick = actions.onReconnect,
                                    modifier = Modifier.testTag("banner_reconnect_button"),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Refresh,
                                        contentDescription = stringResource(R.string.action_retry),
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        }
                    }

                    if (uiState.daemonUpdateUiState.reconnectTimedOutAfterUpdate) {
                        DaemonBreakglassRecoveryBanner(
                            daemonPort = state.config.port,
                            onOpenRevertViaSsh = {
                                triggerBreakglassSshRevert(
                                    sshProfile = uiState.sshProfile,
                                    connectionConfig = state.config,
                                    daemonUpdateActions = daemonUpdateActions,
                                    onOpenDialog = {
                                        activeDaemonDialog =
                                            DaemonUpdateDialog.BREAKGLASS_SSH_ROLLBACK
                                    },
                                )
                            },
                            onCopyCommand = { cmd ->
                                clipboard.setText(AnnotatedString(cmd))
                                actions.onShowMessage(copiedRollbackMsg)
                            },
                        )
                    }
                }

                // Live daemon self-update progress, deferred restart, or error strip
                val hideTimedOutRestart =
                    uiState.daemonUpdateUiState.reconnectTimedOutAfterUpdate &&
                        state.daemonUpdateStatus?.isRestarting == true
                val hasActiveStatus =
                    state.daemonUpdateStatus?.isActiveOverlay == true && !hideTimedOutRestart
                val hasActiveUpdateOverlay =
                    hasActiveStatus ||
                        uiState.daemonUpdateUiState.isSubmitting ||
                        !uiState.daemonUpdateUiState.localError.isNullOrBlank()
                if (hasActiveUpdateOverlay) {
                    DaemonUpdateStatusBanner(
                        status = state.daemonUpdateStatus,
                        localError = uiState.daemonUpdateUiState.localError,
                        isSubmitting = uiState.daemonUpdateUiState.isSubmitting,
                        onRequestForceRestart = {
                            activeDaemonDialog = DaemonUpdateDialog.FORCE_RESTART
                        },
                        onCancelPending = daemonUpdateActions.onCancelPendingUpdate,
                        onRetry = daemonUpdateActions.onStartSelfUpdate,
                        onOpenSshSetup = daemonUpdateActions.onOpenSshSetup,
                        onDismissError = daemonUpdateActions.onDismissUpdateError,
                    )
                }

                // Auto-rollback notice from previous failed daemon update
                val autoRollbackError = daemonCompat.lastAutoRollbackError
                val autoRollbackKey =
                    remember(daemonIdentity, autoRollbackError) {
                        if (autoRollbackError != null)
                            "${daemonIdentity.orEmpty()}|$autoRollbackError"
                        else null
                    }
                val canShowConnectedBanner =
                    state.connectionState == ConnectionState.CONNECTED && !hasActiveUpdateOverlay
                val isAutoRollbackVisible =
                    autoRollbackError != null &&
                        autoRollbackKey != null &&
                        uiState.daemonUpdateUiState.dismissedAutoRollbackErrorKey != autoRollbackKey
                if (canShowConnectedBanner && isAutoRollbackVisible) {
                    DaemonAutoRollbackBanner(
                        errorText = autoRollbackError,
                        onRetry = daemonUpdateActions.onStartSelfUpdate,
                        onDismiss = {
                            daemonUpdateActions.onDismissAutoRollbackError(autoRollbackKey)
                        },
                    )
                }

                // Outdated / mismatched VM daemon banner (wait-for-tap)
                val isOutdatedUndismissed =
                    daemonCompat.isOutdated &&
                        daemonIdentity != null &&
                        dismissedOutdatedDaemonKey != daemonIdentity
                if (canShowConnectedBanner && isOutdatedUndismissed) {
                    OutdatedDaemonBanner(
                        daemonCompat = daemonCompat,
                        onUpdate = updateDaemonAction,
                        onDismiss = { dismissedOutdatedDaemonKey = daemonIdentity },
                    )
                }

                // Quick horizontal tab strip on compact screens when multiple tabs exist
                if (!isExpanded && state.tabs.size > 1) {
                    QuickTabStrip(
                        tabs = state.orderedTabs,
                        activeTabId = activeTab?.id,
                        finishedTabIds = finishedTabIds,
                        onSelect = actions.onSelectTab,
                    )
                }

                // Task summary card shown when tapping a tab or toggling the tab header
                ActiveTabSummaryBanner(
                    activeTab = activeTab,
                    showTaskSummary = uiState.showTaskSummary,
                    showTaskSummaryWhenEmpty = uiState.showTaskSummaryWhenEmpty,
                    imeVisible = isImeVisible,
                    activeTabFinished = activeTabFinished,
                    activeMessagesFlow = activeMessagesFlow,
                    fallbackMessages = activeMessages,
                    activeStatusDetailFlow = activeStatusDetailFlow,
                    onDismiss = actions.onDismissTaskSummary,
                )
            }
        },
    ) { innerPadding ->
        if (activeTab == null) {
            NoTabsPlaceholder(
                connectionState = state.connectionState,
                hostname =
                    state.serverInfo?.hostname?.ifBlank { state.config.host } ?: state.config.host,
                closedTabCount = state.closedTabs.size,
                onCreateTab = actions.onNewTab,
                onOpenRecentlyClosed = actions.onOpenRecentlyClosed,
                onOpenSettings = actions.onOpenSettings,
                modifier = Modifier.padding(innerPadding),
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
                    modifier = Modifier.padding(innerPadding).consumeWindowInsets(innerPadding),
                )
            }
        } else {
            CompositionLocalProvider(
                LocalChatMarkdownCacheStore provides markdownCacheStore,
                LocalMarkdownLinkHandler provides markdownLinkHandler,
            ) {
                ActiveTabChatContent(
                    bindings =
                        ActiveTabChatBindings(
                            throughput =
                                rememberThroughputLabels(state.throughput, activeTab.agent),
                            tab = activeTab,
                            agentLabel = activeTab.agentLabel(state.serverInfo),
                            draft = requireNotNull(activeDraft),
                            activeMessagesFlow = activeMessagesFlow,
                            fallbackMessages = activeMessages,
                            activePendingOutgoingFlow = activePendingOutgoingFlow,
                            fallbackPendingOutgoing = activePendingOutgoing,
                            activeArtifactsFlow = activeArtifactsFlow,
                            fallbackArtifacts = activeArtifacts,
                            activeStatusDetailFlow = activeStatusDetailFlow,
                            activeTabHistoryFlow = activeTabHistoryFlow,
                            toolCallDetailsFlow = toolCallDetailsFlow,
                            isLoading = activeTab.id in state.loadingTabIds,
                            isConnected = state.connectionState == ConnectionState.CONNECTED,
                            modelLabel = activeModelInfo,
                            hasCustomModel = !activeTab.model.isNullOrBlank(),
                            onOpenModelPicker =
                                if (!activeTab.agent.isShell) actions.onChangeModel else null,
                        ),
                    chatActions = chatActions,
                    attachments = composerAttachments,
                    skills = composerSkills,
                    modifier = Modifier.padding(innerPadding),
                )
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
private fun OutdatedDaemonBanner(
    daemonCompat: DaemonCompatibilityInfo,
    onUpdate: () -> Unit,
    onDismiss: () -> Unit,
) {
    Surface(
        color = AppTheme.colors.warning.copy(alpha = 0.2f),
        modifier = Modifier.fillMaxWidth().testTag("outdated_daemon_banner"),
    ) {
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Warning,
                contentDescription = null,
                tint = AppTheme.colors.warning,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text =
                    if (daemonCompat.isBuildMismatch) {
                        stringResource(
                            R.string.status_daemon_build_mismatch,
                            daemonCompat.daemonVersionLabel,
                            daemonCompat.expectedReleaseTag.ifBlank {
                                daemonCompat.appVersionLabel
                            },
                        )
                    } else {
                        stringResource(
                            R.string.status_daemon_outdated,
                            daemonCompat.daemonVersionLabel,
                        )
                    },
                style = MaterialTheme.typography.labelSmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            ThemedTextButton(
                onClick = onUpdate,
                modifier = Modifier.testTag("banner_update_daemon_button"),
            ) {
                Text(stringResource(R.string.action_update_daemon))
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.size(32.dp).testTag("banner_dismiss_outdated_daemon_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.action_dismiss_daemon_warning),
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
private fun ActiveTabSummaryBanner(
    activeTab: TabRecord?,
    showTaskSummary: Boolean,
    showTaskSummaryWhenEmpty: Boolean,
    imeVisible: Boolean,
    activeTabFinished: Boolean,
    activeMessagesFlow: StateFlow<List<ChatMessage>>?,
    fallbackMessages: List<ChatMessage>,
    activeStatusDetailFlow: StateFlow<String?>? = null,
    onDismiss: () -> Unit,
) {
    // Only subscribe to active messages when the banner is requested and the tab has no server
    // summary.
    val needsMessageFallback =
        showTaskSummary && !imeVisible && activeTab != null && activeTab.taskSummary.isNullOrBlank()
    val messages =
        if (needsMessageFallback && activeMessagesFlow != null) {
            activeMessagesFlow.collectAsStateWithLifecycle().value
        } else {
            fallbackMessages
        }
    val activeTaskSummary =
        remember(activeTab, messages) {
            activeTab?.let { resolveTabTaskSummary(it, messages) }
        }
    val shouldDisplayTaskSummary =
        activeTab != null &&
            showTaskSummary &&
            !imeVisible &&
            (activeTaskSummary != null || showTaskSummaryWhenEmpty)
    AnimatedVisibility(
        visible = shouldDisplayTaskSummary,
        enter = expandVertically() + fadeIn(),
        exit = shrinkVertically() + fadeOut(),
    ) {
        if (activeTab != null) {
            val liveStatusDetail =
                if (activeStatusDetailFlow != null) {
                    activeStatusDetailFlow.collectAsStateWithLifecycle().value
                } else {
                    activeTab.statusDetail
                }
            val displayTab =
                if (liveStatusDetail == activeTab.statusDetail) {
                    activeTab
                } else {
                    activeTab.copy(statusDetail = liveStatusDetail)
                }
            TabTaskSummaryCard(
                tab = displayTab,
                taskSummary = activeTaskSummary,
                isTaskFinished = activeTabFinished,
                onDismiss = onDismiss,
            )
        }
    }
}

private data class ActiveTabChatBindings(
    val throughput: Map<String, String>,
    val tab: TabRecord,
    val agentLabel: String,
    val draft: TextFieldState,
    val activeMessagesFlow: StateFlow<List<ChatMessage>>?,
    val fallbackMessages: List<ChatMessage>,
    val activePendingOutgoingFlow: StateFlow<List<PendingOutgoingMessage>>?,
    val fallbackPendingOutgoing: List<PendingOutgoingMessage>,
    val activeArtifactsFlow: StateFlow<List<HtmlArtifact>>?,
    val fallbackArtifacts: List<HtmlArtifact>,
    val activeStatusDetailFlow: StateFlow<String?>?,
    val activeTabHistoryFlow: StateFlow<TabHistoryUiState>?,
    val toolCallDetailsFlow: StateFlow<Map<ToolCallDetailKey, ToolCallDetailState>>?,
    val isLoading: Boolean,
    val isConnected: Boolean,
    val modelLabel: String?,
    val hasCustomModel: Boolean,
    val onOpenModelPicker: (() -> Unit)?,
)

@Composable
private fun ActiveTabChatContent(
    bindings: ActiveTabChatBindings,
    chatActions: WorkspaceChatActions,
    modifier: Modifier = Modifier,
    attachments: ComposerAttachments? = null,
    skills: ComposerSkills? = null,
) {
    val messages =
        if (bindings.activeMessagesFlow != null) {
            bindings.activeMessagesFlow.collectAsStateWithLifecycle().value
        } else {
            bindings.fallbackMessages
        }
    val pendingOutgoing =
        if (bindings.activePendingOutgoingFlow != null) {
            bindings.activePendingOutgoingFlow.collectAsStateWithLifecycle().value
        } else {
            bindings.fallbackPendingOutgoing
        }
    val artifacts =
        if (bindings.activeArtifactsFlow != null) {
            bindings.activeArtifactsFlow.collectAsStateWithLifecycle().value
        } else {
            bindings.fallbackArtifacts
        }
    val historyState =
        if (bindings.activeTabHistoryFlow != null) {
            bindings.activeTabHistoryFlow.collectAsStateWithLifecycle().value
        } else {
            TabHistoryUiState(isLoading = bindings.isLoading)
        }
    val workspaceChatActions =
        remember(bindings.tab.agent, bindings.onOpenModelPicker, chatActions) {
            ChatWorkspaceActions(
                onOpenModelPicker = bindings.onOpenModelPicker,
                onSendMessage = chatActions.onSendMessage,
                onSendStdin = if (bindings.tab.agent.isShell) chatActions.onSendStdin else null,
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
                onLoadToolDetails = chatActions.onLoadToolDetails,
            )
        }
    ChatWorkspace(
        throughput = bindings.throughput,
        tab = bindings.tab,
        agentLabel = bindings.agentLabel,
        draft = bindings.draft,
        messages = messages,
        pendingOutgoing = pendingOutgoing,
        artifacts = artifacts,
        activeStatusDetailFlow = bindings.activeStatusDetailFlow,
        isLoading = historyState.isLoading,
        historyState = historyState,
        toolCallDetailsFlow = bindings.toolCallDetailsFlow,
        isConnected = bindings.isConnected,
        modifier = modifier,
        actions = workspaceChatActions,
        modelLabel = bindings.modelLabel,
        hasCustomModel = bindings.hasCustomModel,
        attachments = attachments,
        skills = skills,
    )
}

@Composable
private fun TabTaskSummaryCard(
    tab: TabRecord,
    taskSummary: String?,
    isTaskFinished: Boolean = false,
    onDismiss: () -> Unit,
) {
    var expanded by remember(tab.id, taskSummary) { mutableStateOf(false) }
    var isOverflowing by remember(tab.id, taskSummary) { mutableStateOf(false) }
    val latestDetail =
        remember(tab.status, tab.statusDetail, tab.lastMessagePreview, taskSummary) {
            resolveTabLatestDetail(tab, taskSummary)
        }
    val badgeColor =
        if (isTaskFinished) AppTheme.colors.success else statusColor(tab.status, AppTheme.colors)
    val badgeLabel = statusLabel(if (isTaskFinished) TabStatus.DONE else tab.status)

    val comic = isInkedControls
    Surface(
        color =
            if (comic || isGlassPanels) Color.Transparent else MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Surface(
            shape = themedCorner(14.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            // The comic look outlines it in ink and shades its corners.
            border =
                if (comic) inkBorder()
                else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier =
                Modifier.fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp)
                    .then(
                        if (comic) {
                            Modifier.clip(themedCorner(14.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainer)
                                .panelEdges(AppTheme.inks.actionDeep.copy(alpha = 0.4f))
                        } else {
                            Modifier
                        },
                    )
                    .testTag("tab_task_summary_card"),
        ) {
            Column(
                modifier = Modifier.padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = AppIcons.AutoAwesome,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(14.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.task_summary_label).uppercase(),
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = if (comic) null else MonoFontFamily,
                        fontWeight = if (comic) FontWeight.Bold else FontWeight.SemiBold,
                        fontStyle = if (comic) FontStyle.Italic else null,
                        color = if (comic) AppTheme.inks.ink else MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(8.dp))
                    Surface(
                        shape = themedCorner(6.dp),
                        color = badgeColor.copy(alpha = 0.16f),
                    ) {
                        Text(
                            text = badgeLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = badgeColor,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(28.dp).testTag("dismiss_task_summary_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription =
                                stringResource(R.string.action_dismiss_task_summary),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }

                if (taskSummary != null) {
                    Text(
                        text = taskSummary,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = if (expanded) 8 else 3,
                        overflow = TextOverflow.Ellipsis,
                        onTextLayout = { layout ->
                            if (!expanded) {
                                isOverflowing = layout.hasVisualOverflow
                            }
                        },
                        modifier =
                            Modifier.fillMaxWidth()
                                .padding(end = 6.dp)
                                .clickable(enabled = isOverflowing || expanded) {
                                    expanded = !expanded
                                }
                                .testTag("tab_task_summary_text"),
                    )
                    if (isOverflowing || expanded) {
                        Text(
                            text =
                                stringResource(
                                    if (expanded) R.string.task_summary_show_less
                                    else R.string.task_summary_show_more,
                                ),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier =
                                Modifier.clickable { expanded = !expanded }
                                    .testTag("toggle_task_summary_expand"),
                        )
                    }
                } else {
                    Text(
                        text = stringResource(R.string.task_summary_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(end = 6.dp).testTag("tab_task_summary_empty"),
                    )
                }

                if (latestDetail != null) {
                    val latestText =
                        if (tab.status == TabStatus.IDLE) {
                            stringResource(R.string.task_summary_latest_prefix, latestDetail)
                        } else {
                            latestDetail
                        }
                    Text(
                        text = latestText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(end = 6.dp).testTag("tab_task_summary_latest"),
                    )
                }
            }
        }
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
                Icon(
                    AppIcons.History,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.action_recently_closed_tabs_count, closedTabCount))
            }
        }
    }
}
