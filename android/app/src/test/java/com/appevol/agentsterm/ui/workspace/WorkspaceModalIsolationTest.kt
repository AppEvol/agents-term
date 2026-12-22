package com.appevol.agentsterm.ui.workspace

import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.appevol.agentsterm.connect.SshProfile
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.AvailableAgentInfo
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.FsDirectoryEntry
import com.appevol.agentsterm.data.FsListResponse
import com.appevol.agentsterm.data.HostHealth
import com.appevol.agentsterm.data.HostHealthDetailsResponse
import com.appevol.agentsterm.data.HostHealthLevel
import com.appevol.agentsterm.data.HostProcessInfo
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.debug.DebugSharingSettings
import com.appevol.agentsterm.terminal.model.TerminalThemePalette
import com.appevol.agentsterm.ui.MainViewModel
import com.appevol.agentsterm.ui.TestAppContainer
import com.appevol.agentsterm.ui.WorkspaceModal
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import com.appevol.agentsterm.updates.AppUpdateUiState
import com.appevol.agentsterm.updates.DaemonUpdateActions
import com.appevol.agentsterm.updates.DaemonUpdateUiState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp")
class WorkspaceModalIsolationTest {

    @get:Rule val composeRule = createComposeRule()
    @get:Rule val tempFolder = TemporaryFolder()

    private val openStores = mutableListOf<ViewModelStore>()

    @After
    fun tearDown() {
        for (store in openStores) {
            store.clear()
        }
        openStores.clear()
    }

    @Test
    fun togglingNewTabModalDoesNotRecomposeParentWorkspaceScopeAndCachesAcrossReopens() {
        val config = ConnectionConfig(host = "vm.ts.net", port = 7501, token = "tok-1")
        val container =
            TestAppContainer(
                dispatcher = Dispatchers.Unconfined,
                artifactCacheDir = tempFolder.root,
                initialConfig = config,
            )
        val cachedListing =
            FsListResponse(
                exists = true,
                path = "/home/ned/work",
                parent = "/home/ned",
                directories =
                    listOf(
                        FsDirectoryEntry("android", "/home/ned/work/android"),
                        FsDirectoryEntry("daemon", "/home/ned/work/daemon"),
                    ),
                totalCount = 2,
            )
        var listCalls = 0
        val secondOpenRefreshGate = CompletableDeferred<FsListResponse>()
        container.fakeApi.onListDirectories = { _, _, _, _ ->
            listCalls += 1
            if (listCalls == 1) {
                cachedListing
            } else {
                secondOpenRefreshGate.await()
            }
        }

        val store = ViewModelStore()
        openStores += store
        val viewModel =
            ViewModelProvider(store, MainViewModel.Factory(container))[MainViewModel::class.java]

        val chromeState =
            WorkspaceChromeState(
                config = config,
                connectionState = ConnectionState.CONNECTED,
                lastCwd = "/home/ned/work",
                serverInfo =
                    ServerInfo(
                        version = "1.0.0",
                        hostname = "vm.ts.net",
                        defaultCwd = "/home/ned",
                        agents =
                            listOf(
                                AvailableAgentInfo(
                                    type = AgentKind.Claude,
                                    name = "Claude",
                                    label = "Claude",
                                    binary = "claude",
                                    available = true,
                                ),
                            ),
                    ),
            )
        val activeModalState = mutableStateOf<WorkspaceModal?>(null)
        var parentRecompositions = 0

        composeRule.setContent {
            SideEffect { parentRecompositions += 1 }
            val snackbarHostState = remember { SnackbarHostState() }
            val dismissModal = remember { { activeModalState.value = null } }
            AgentsTermTheme {
                Text("Workspace Body", modifier = Modifier.testTag("workspace_sibling"))
                WorkspaceModalHost(
                    activeModalState = activeModalState,
                    state = chromeState,
                    viewModel = viewModel,
                    debugSettings = DebugSharingSettings(),
                    appUpdateState = AppUpdateUiState(),
                    snackbarHostState = snackbarHostState,
                    onDismiss = dismissModal,
                )
            }
        }

        composeRule.waitForIdle()
        val initialRecompositions = parentRecompositions
        assertEquals(1, initialRecompositions)

        // Opening NewTab modal must not recompose the sibling/parent workspace scope.
        composeRule.runOnIdle { activeModalState.value = WorkspaceModal.NewTab }
        composeRule.waitForIdle()
        assertEquals(
            "Opening NewTab modal must not invalidate the parent workspace scope",
            initialRecompositions,
            parentRecompositions,
        )
        composeRule.onNodeWithTag("new_tab_sheet").assertIsDisplayed()
        composeRule.onNodeWithTag("new_tab_dir_chip_android").assertIsDisplayed()

        // Creating a tab animates sheet dismissal and clears activeModalState without recomposing
        // the parent scope.
        composeRule.onNodeWithTag("create_tab_button").performClick()
        composeRule.waitForIdle()
        assertNull(activeModalState.value)
        composeRule.onNodeWithTag("new_tab_sheet").assertDoesNotExist()
        assertEquals(
            "Closing NewTab modal must not invalidate the parent workspace scope",
            initialRecompositions,
            parentRecompositions,
        )

        // Reopening NewTab renders cached directory chips immediately while refresh is pending.
        composeRule.runOnIdle { activeModalState.value = WorkspaceModal.NewTab }
        composeRule.waitForIdle()
        assertEquals(initialRecompositions, parentRecompositions)
        composeRule.onNodeWithTag("new_tab_dir_loading").assertDoesNotExist()
        composeRule.onNodeWithTag("new_tab_dir_chip_android").assertIsDisplayed()
        composeRule.onNodeWithTag("parent_folder_button").assertIsDisplayed()

        secondOpenRefreshGate.complete(cachedListing)
        composeRule.waitForIdle()
    }

    @Test
    fun hostHealthDetailsModalIsolatesBackgroundChromeUpdatesAndReusesWarmCache() {
        val config = ConnectionConfig(host = "vm.ts.net", port = 7501, token = "tok-1")
        val container =
            TestAppContainer(
                dispatcher = Dispatchers.Unconfined,
                artifactCacheDir = tempFolder.root,
                initialConfig = config,
            )
        val health =
            HostHealth(
                cpuPercent = 35.0,
                cpuCores = 16,
                loadAvg1m = 2.4,
                cpuLevel = HostHealthLevel.NORMAL,
                cpuLevelSince = 1_000L,
                memoryUsedBytes = 12L * 1024 * 1024 * 1024,
                memoryTotalBytes = 64L * 1024 * 1024 * 1024,
                memoryPercent = 18.8,
                memoryLevel = HostHealthLevel.NORMAL,
                memoryLevelSince = 1_000L,
                historyIntervalSecs = 180,
                historyWindowSecs = 21_600,
                sampledAt = 10_000L,
            )
        val cachedDetails =
            HostHealthDetailsResponse(
                health = health,
                swapUsedBytes = 0L,
                swapTotalBytes = 8L * 1024 * 1024 * 1024,
                diskUsedBytes = 100L * 1024 * 1024 * 1024,
                diskAvailableBytes = 900L * 1024 * 1024 * 1024,
                diskTotalBytes = 1_000L * 1024 * 1024 * 1024,
                uptimeSecs = 7_200L,
                topCpuProcesses =
                    listOf(
                        HostProcessInfo(
                            pid = 101,
                            name = "cargo",
                            command = "cargo test",
                            cpuPercent = 80.0,
                            memoryBytes = 1024L * 1024 * 1024,
                            memoryPercent = 1.6,
                        ),
                    ),
                topMemoryProcesses = emptyList(),
            )
        var detailsCalls = 0
        val reopenRefreshGate = CompletableDeferred<HostHealthDetailsResponse>()
        container.fakeApi.onGetHostHealthDetails = {
            detailsCalls += 1
            if (detailsCalls == 1) cachedDetails else reopenRefreshGate.await()
        }

        val store = ViewModelStore()
        openStores += store
        val viewModel =
            ViewModelProvider(store, MainViewModel.Factory(container))[MainViewModel::class.java]

        val chromeState =
            mutableStateOf(
                WorkspaceChromeState(
                    config = config,
                    connectionState = ConnectionState.CONNECTED,
                    serverInfo = ServerInfo(version = "1.0.0", hostname = "vm.ts.net"),
                ),
            )
        val activeModalState = mutableStateOf<WorkspaceModal?>(null)
        var parentRecompositions = 0

        composeRule.setContent {
            SideEffect { parentRecompositions += 1 }
            val snackbarHostState = remember { SnackbarHostState() }
            val dismissModal = remember { { activeModalState.value = null } }
            AgentsTermTheme {
                Text("Workspace Body", modifier = Modifier.testTag("workspace_sibling"))
                WorkspaceModalHost(
                    activeModalState = activeModalState,
                    state = chromeState.value,
                    viewModel = viewModel,
                    debugSettings = DebugSharingSettings(),
                    appUpdateState = AppUpdateUiState(),
                    snackbarHostState = snackbarHostState,
                    onDismiss = dismissModal,
                )
            }
        }

        composeRule.waitForIdle()
        val initialRecompositions = parentRecompositions

        // Opening HostHealthDetails modal must not recompose the parent workspace scope.
        composeRule.runOnIdle { activeModalState.value = WorkspaceModal.HostHealthDetails }
        composeRule.waitForIdle()
        assertEquals(initialRecompositions, parentRecompositions)
        composeRule.onNodeWithTag("host_health_details_sheet").assertIsDisplayed()
        composeRule.onNodeWithTag("host_health_tile_cpu_queue").assertIsDisplayed()
        assertEquals(1, detailsCalls)

        // Closing and reopening after freshness expires renders cached tiles on frame 0 while
        // the background refresh is still pending.
        composeRule.runOnIdle { activeModalState.value = null }
        composeRule.waitForIdle()
        container.nowMs += 5_000L
        composeRule.runOnIdle { activeModalState.value = WorkspaceModal.HostHealthDetails }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("host_health_details_loading").assertDoesNotExist()
        composeRule.onNodeWithTag("host_health_tile_cpu_queue").assertIsDisplayed()
        composeRule.onNodeWithTag("host_health_details_refresh_spinner").assertIsDisplayed()

        reopenRefreshGate.complete(cachedDetails)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("host_health_details_refresh_spinner").assertDoesNotExist()
        assertEquals(2, detailsCalls)
    }

    @Test
    fun appUpdateAndTabNotesPickerModalsSelfDismissWhenBackingDataIsMissing() {
        val config = ConnectionConfig(host = "vm.ts.net", port = 7501, token = "tok-1")
        val container =
            TestAppContainer(
                dispatcher = Dispatchers.Unconfined,
                artifactCacheDir = tempFolder.root,
                initialConfig = config,
            )
        val store = ViewModelStore()
        openStores += store
        val viewModel =
            ViewModelProvider(store, MainViewModel.Factory(container))[MainViewModel::class.java]
        val shellTab =
            TabRecord(
                id = "shell_1",
                title = "Shell",
                agent = AgentKind.Shell,
                cwd = "/home/ned",
            )
        val chromeState =
            WorkspaceChromeState(
                config = config,
                connectionState = ConnectionState.CONNECTED,
                tabs = listOf(shellTab),
                serverInfo = ServerInfo(version = "1.0.0", hostname = "vm.ts.net"),
            )
        val activeModalState = mutableStateOf<WorkspaceModal?>(null)

        composeRule.setContent {
            val snackbarHostState = remember { SnackbarHostState() }
            val dismissModal = remember { { activeModalState.value = null } }
            AgentsTermTheme {
                WorkspaceModalHost(
                    activeModalState = activeModalState,
                    state = chromeState,
                    viewModel = viewModel,
                    debugSettings = DebugSharingSettings(),
                    appUpdateState = AppUpdateUiState(latestRelease = null),
                    snackbarHostState = snackbarHostState,
                    onDismiss = dismissModal,
                )
            }
        }

        composeRule.runOnIdle { activeModalState.value = WorkspaceModal.AppUpdate }
        composeRule.waitForIdle()
        assertNull(activeModalState.value)

        composeRule.runOnIdle {
            activeModalState.value = WorkspaceModal.TabNotesPicker("missing_tab")
        }
        composeRule.waitForIdle()
        assertNull(activeModalState.value)

        composeRule.runOnIdle {
            activeModalState.value = WorkspaceModal.TabNotesPicker(shellTab.id)
        }
        composeRule.waitForIdle()
        assertNull(activeModalState.value)

        composeRule.runOnIdle {
            activeModalState.value = WorkspaceModal.ConfirmCloseWorkingTab("missing_tab")
        }
        composeRule.waitForIdle()
        assertNull(activeModalState.value)
    }

    @Test
    @Config(sdk = [36], qualifiers = "w900dp-h800dp")
    fun closingWorkingAgentTabPromptsBeforeDeletingWhileIdleAndShellTabsCloseImmediately() {
        val config = ConnectionConfig(host = "vm.ts.net", port = 7501, token = "tok-1")
        val container =
            TestAppContainer(
                dispatcher = Dispatchers.Unconfined,
                artifactCacheDir = tempFolder.root,
                initialConfig = config,
            )
        val store = ViewModelStore()
        openStores += store
        val viewModel =
            ViewModelProvider(store, MainViewModel.Factory(container))[MainViewModel::class.java]

        val workingAgentTab =
            TabRecord(
                id = "tab_working_agent",
                title = "Claude · swarm",
                agent = AgentKind.Claude,
                cwd = "/home/ned/repo",
                status = TabStatus.WORKING,
                statusDetail = "Running Bash: ./gradlew test",
            )
        val idleAgentTab =
            TabRecord(
                id = "tab_idle_agent",
                title = "Claude · idle",
                agent = AgentKind.Claude,
                cwd = "/home/ned/repo",
                status = TabStatus.IDLE,
            )
        val workingShellTab =
            TabRecord(
                id = "tab_working_shell",
                title = "Shell · build",
                agent = AgentKind.Shell,
                cwd = "/home/ned/repo",
                status = TabStatus.WORKING,
            )
        val socket = container.fakeApi.openedSockets.single()
        socket.deliverOpen()
        socket.deliverEvent(
            WsServerEvent.Snapshot(
                tabs = listOf(workingAgentTab, idleAgentTab, workingShellTab),
                activeTabId = workingAgentTab.id,
            ),
        )

        composeRule.setContent {
            val chromeState = viewModel.chromeState.collectAsStateWithLifecycle().value
            val tabDrafts = rememberTabDrafts(chromeState)
            AgentsTermTheme {
                WorkspaceScreen(
                    viewModel = viewModel,
                    state = chromeState,
                    debugSettings = DebugSharingSettings(),
                    ptyPalette = TerminalThemePalette.Dark,
                    appUpdateState = AppUpdateUiState(),
                    sshProfile = SshProfile(),
                    daemonUpdateUiState = DaemonUpdateUiState(),
                    daemonUpdateActions = DaemonUpdateActions(),
                    tabDrafts = tabDrafts,
                )
            }
        }
        composeRule.waitForIdle()

        // 1) Closing a WORKING agent tab from the drawer prompts and does not delete on cancel.
        composeRule.onNodeWithTag("delete_tab_${workingAgentTab.id}").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("confirm_close_working_tab_dialog").assertIsDisplayed()
        assertTrue(container.fakeApi.deletedTabIds.isEmpty())

        composeRule.onNodeWithTag("confirm_close_working_tab_cancel_button").performClick()
        composeRule.waitForIdle()
        assertTrue(
            composeRule
                .onAllNodesWithTag("confirm_close_working_tab_dialog")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        assertTrue(container.fakeApi.deletedTabIds.isEmpty())

        // 2) Closing an IDLE agent tab deletes immediately with no confirmation dialog.
        composeRule.onNodeWithTag("delete_tab_${idleAgentTab.id}").performClick()
        composeRule.waitForIdle()
        assertTrue(
            composeRule
                .onAllNodesWithTag("confirm_close_working_tab_dialog")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        assertEquals(listOf(idleAgentTab.id), container.fakeApi.deletedTabIds)

        // 3) Closing a WORKING shell tab deletes immediately with no confirmation dialog.
        composeRule.onNodeWithTag("delete_tab_${workingShellTab.id}").performClick()
        composeRule.waitForIdle()
        assertTrue(
            composeRule
                .onAllNodesWithTag("confirm_close_working_tab_dialog")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        assertEquals(
            listOf(idleAgentTab.id, workingShellTab.id),
            container.fakeApi.deletedTabIds,
        )

        // 4) Closing the WORKING agent tab from TabOptionsSheet transitions to the confirmation
        // dialog and deletes once confirmed.
        composeRule
            .onNodeWithTag("drawer_tab_${workingAgentTab.id}")
            .performSemanticsAction(SemanticsActions.OnLongClick)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("tab_option_close").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("confirm_close_working_tab_dialog").assertIsDisplayed()
        assertEquals(
            listOf(idleAgentTab.id, workingShellTab.id),
            container.fakeApi.deletedTabIds,
        )

        composeRule.onNodeWithTag("confirm_close_working_tab_confirm_button").performClick()
        composeRule.waitForIdle()
        assertTrue(
            composeRule
                .onAllNodesWithTag("confirm_close_working_tab_dialog")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        assertEquals(
            listOf(idleAgentTab.id, workingShellTab.id, workingAgentTab.id),
            container.fakeApi.deletedTabIds,
        )
    }
}
