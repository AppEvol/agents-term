package com.appevol.agentsterm.ui

import androidx.activity.compose.ReportDrawnWhen
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.appevol.agentsterm.connect.ConnectScreen
import com.appevol.agentsterm.connect.ConnectScreenActions
import com.appevol.agentsterm.connect.ConnectScreenState
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.TabHistoryUiState
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.ui.reconnect.LocalMediaReconnectNonce
import com.appevol.agentsterm.ui.settings.AppearanceScreen
import com.appevol.agentsterm.ui.settings.SettingsDebugActions
import com.appevol.agentsterm.ui.settings.SettingsDebugState
import com.appevol.agentsterm.ui.settings.SettingsScreen
import com.appevol.agentsterm.ui.terminal.terminalThemePalette
import com.appevol.agentsterm.ui.workspace.WorkspaceScreen
import com.appevol.agentsterm.ui.workspace.rememberTabDrafts
import com.appevol.agentsterm.updates.DaemonUpdateActions
import kotlinx.coroutines.flow.StateFlow

@Composable
fun AgentsTermApp(viewModel: MainViewModel) {
    val state by viewModel.chromeState.collectAsStateWithLifecycle()
    // Keep per-tab drafts composed above route transitions so opening Settings preserves them.
    val tabDrafts = rememberTabDrafts(state)
    val route by viewModel.route.collectAsStateWithLifecycle()
    val isTesting by viewModel.isTestingConnection.collectAsStateWithLifecycle()
    val pendingPairing by viewModel.pendingPairingConfig.collectAsStateWithLifecycle()
    val pendingSshAutofill by viewModel.pendingSshAutofill.collectAsStateWithLifecycle()
    val pendingSavedVm by
        viewModel.vmSwitcherController.pendingSavedVm.collectAsStateWithLifecycle()
    val savedVms by viewModel.vmSwitcherController.savedVmHosts.collectAsStateWithLifecycle()
    val sshProfile by viewModel.sshProfile.collectAsStateWithLifecycle()
    val bootstrapState by viewModel.bootstrapState.collectAsStateWithLifecycle()
    val debugSettings by viewModel.debugController.debugSettings.collectAsStateWithLifecycle()
    val ptyTheme by viewModel.ptyTheme.collectAsStateWithLifecycle()
    val ptyPalette = terminalThemePalette(ptyTheme)
    LaunchedEffect(ptyPalette) { viewModel.ptySessions.updatePalette(ptyPalette) }
    val appTheme by viewModel.appTheme.collectAsStateWithLifecycle()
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
                onConsumedPendingSavedVm = { viewModel.vmSwitcherController.clearPendingSavedVm() },
                onOpenAppSettings = { viewModel.openAppSettings() },
            )
        }

    WorkspaceDrawnReporter(
        route = route,
        state = state,
        activeHistoryFlow = viewModel.historyController.activeTabHistoryState,
    )

    CompositionLocalProvider(LocalMediaReconnectNonce provides state.connectionEpoch) {
        when (val currentRoute = route) {
            is AppRoute.Settings -> {
                val debugUploadState by
                    viewModel.debugController.debugUploadState.collectAsStateWithLifecycle()
                val debugEventCount by
                    viewModel.debugController.debugEventCount.collectAsStateWithLifecycle()
                val debugEventRevision by
                    viewModel.debugController.debugEventRevision.collectAsStateWithLifecycle()
                val hasLastCrash by
                    viewModel.debugController.hasLastCrash.collectAsStateWithLifecycle()
                val cachedSettingsScreenshot by
                    viewModel.debugController.cachedSettingsScreenshot.collectAsStateWithLifecycle()
                val interruptedTabsUiState by
                    viewModel.interruptedTabsController.uiState.collectAsStateWithLifecycle()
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
                            recentEventsProvider = {
                                viewModel.debugController.recentDebugEvents()
                            },
                        ),
                    debugActions =
                        SettingsDebugActions(
                            onUpdateSettings = {
                                viewModel.debugController.updateDebugSettings(it)
                            },
                            onUploadDumpToVm = { note, shot ->
                                viewModel.debugController.uploadDebugDumpToVm(
                                    note = note,
                                    screenshotBase64 = shot,
                                )
                            },
                            onExportOfflineZip = { note, shot ->
                                viewModel.debugController.createOfflineDebugZip(
                                    note = note,
                                    screenshotBase64 = shot,
                                )
                            },
                            onClearBuffer = { viewModel.debugController.clearDebugLogs() },
                        ),
                    appTheme = appTheme,
                    ptyTheme = ptyTheme,
                    onOpenAppearance = { viewModel.openAppearanceSettings() },
                    onBack = { viewModel.closeAppSettings() },
                    onOpenVmConnection = { viewModel.openConnectionSettings() },
                    onUpdateDaemon = { viewModel.openDaemonUpdate() },
                    daemonUpdateUiState = daemonUpdateUiState,
                    daemonUpdateActions = daemonUpdateActions,
                    autoContinueInterruptedTabs = interruptedTabsUiState.isAutoContinueEnabled,
                    onSetAutoContinueInterruptedTabs = viewModel::setAutoContinueInterruptedTabs,
                    appUpdateState = appUpdateState,
                    onCheckForAppUpdates = { viewModel.appUpdateController.checkNow() },
                )
            }

            is AppRoute.Appearance -> {
                AppearanceScreen(
                    appTheme = appTheme,
                    onSelectTheme = viewModel::setAppTheme,
                    ptyTheme = ptyTheme,
                    onSelectPtyTheme = viewModel::setPtyTheme,
                    onBack = { viewModel.closeAppearanceSettings() },
                )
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
                            pendingSavedVm = pendingSavedVm,
                            savedVms = savedVms,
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
            }

            AppRoute.Workspace ->
                WorkspaceScreen(
                    viewModel = viewModel,
                    state = state,
                    debugSettings = debugSettings,
                    ptyPalette = ptyPalette,
                    appUpdateState = appUpdateState,
                    sshProfile = sshProfile,
                    daemonUpdateUiState = daemonUpdateUiState,
                    daemonUpdateActions = daemonUpdateActions,
                    tabDrafts = tabDrafts,
                )
        }
    }
}

/**
 * Isolated leaf composable collecting [activeHistoryFlow] for [ReportDrawnWhen] so history/loading
 * transitions never recompose [AgentsTermApp] or the workspace shell.
 */
@Composable
private fun WorkspaceDrawnReporter(
    route: AppRoute,
    state: WorkspaceChromeState,
    activeHistoryFlow: StateFlow<TabHistoryUiState>,
) {
    val activeHistory by activeHistoryFlow.collectAsStateWithLifecycle()
    val isFirstContentReady =
        when (route) {
            is AppRoute.Connect,
            is AppRoute.Settings,
            is AppRoute.Appearance -> true

            AppRoute.Workspace -> {
                val active = state.activeTab
                when {
                    active != null -> !activeHistory.isLoading
                    state.connectionState == ConnectionState.CONNECTED -> true
                    state.connectionState == ConnectionState.ERROR ||
                        state.connectionState == ConnectionState.AUTH_ERROR -> true

                    else -> false
                }
            }
        }
    ReportDrawnWhen { isFirstContentReady }
}
