package com.appevol.agentsterm.ui.workspace

import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.AvailableAgentInfo
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.FsDirectoryEntry
import com.appevol.agentsterm.data.FsListResponse
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.debug.DebugSharingSettings
import com.appevol.agentsterm.ui.MainViewModel
import com.appevol.agentsterm.ui.TestAppContainer
import com.appevol.agentsterm.ui.WorkspaceModal
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import com.appevol.agentsterm.updates.AppUpdateUiState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
