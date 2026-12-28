package com.appevol.agentsterm.ui.workspace

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.appevol.agentsterm.connect.ConnectScreen
import com.appevol.agentsterm.connect.ConnectScreenActions
import com.appevol.agentsterm.connect.ConnectScreenState
import com.appevol.agentsterm.connect.SshAuthMethod
import com.appevol.agentsterm.connect.TailscaleStatus
import com.appevol.agentsterm.connect.VmSwitcherController
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.SavedVmHost
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.storage.SettingsStore
import com.appevol.agentsterm.sync.AgentsTermApiClient
import com.appevol.agentsterm.sync.AgentsTermRepository
import com.appevol.agentsterm.ui.FakeSocketHandle
import com.appevol.agentsterm.ui.assertAccessible
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import com.appevol.agentsterm.ui.theme.AppThemeId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import okhttp3.WebSocket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class VmSwitcherAndConnectUiTest {

    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val towerVm =
        SavedVmHost(
            host = "100.89.152.76",
            port = 7501,
            token = "tok-tower",
            hostname = "ned-thinkstation-p360-tower",
            sshHost = "ned-thinkstation-p360-tower.tail1234.ts.net",
            sshUsername = "ned",
            sshPort = 22,
            sshAuthMethodKey = SshAuthMethod.TAILSCALE_SSH.storageKey,
            lastConnectedAtMs = 2_000L,
        )

    private val piVm =
        SavedVmHost(
            host = "100.96.232.23",
            port = 7502,
            token = "tok-pi",
            hostname = "raspberrypi",
            sshHost = "raspberrypi.tail1234.ts.net",
            sshUsername = "pi",
            sshPort = 2222,
            sshAuthMethodKey = SshAuthMethod.PRIVATE_KEY.storageKey,
            lastConnectedAtMs = 1_000L,
        )

    @Test
    fun drawerHeaderOpensVmSwitcherAndMeetsAccessibilityRequirements() {
        var switcherOpened = false
        val state =
            WorkspaceChromeState(
                config = towerVm.toConnectionConfig(),
                connectionState = ConnectionState.CONNECTED,
                serverInfo = ServerInfo(version = "1.0.0", hostname = towerVm.hostname),
            )

        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                TabDrawerContent(
                    state = state,
                    savedVmCount = 2,
                    onOpenVmSwitcher = { switcherOpened = true },
                    onSelectTab = {},
                    onNewTab = {},
                    onDeleteTab = {},
                    onOpenSettings = {},
                    onReconnect = {},
                )
            }
        }

        composeRule.assertAccessible("DrawerWithVmSwitcher")
        composeRule.onNodeWithTag("drawer_vm_switcher_button").assertIsDisplayed().performClick()
        assertTrue(switcherOpened)
    }

    @Test
    fun vmSwitcherContentSupportsSelectRemoveEditErrorAndAccessibility() {
        var selected: SavedVmHost? = null
        var removed: SavedVmHost? = null
        var edited: SavedVmHost? = null
        var addedAnother = false

        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                VmSwitcherContent(
                    uiState =
                        VmSwitcherUiState(
                            savedVms = listOf(towerVm, piVm),
                            activeConfig = towerVm.toConnectionConfig(),
                            connectionState = ConnectionState.CONNECTED,
                            switchingHostKey = null,
                            failedHostKey = piVm.key,
                            errorMessage = "Connection refused",
                        ),
                    actions =
                        VmSwitcherActions(
                            onSelectVm = { selected = it },
                            onEditVm = { edited = it },
                            onRemoveVm = { removed = it },
                            onConnectAnotherVm = { addedAnother = true },
                        ),
                )
            }
        }

        composeRule.assertAccessible("VmSwitcherContent")

        composeRule.onNodeWithTag("vm_switcher_error_banner").assertIsDisplayed()
        composeRule.onNodeWithTag("vm_switcher_item_${piVm.key}").performClick()
        assertEquals(piVm, selected)

        composeRule.onNodeWithTag("vm_switcher_remove_${piVm.key}").performClick()
        assertEquals(piVm, removed)

        composeRule.onNodeWithTag("vm_switcher_edit_failed_button").performClick()
        assertEquals(piVm, edited)

        composeRule.onNodeWithTag("vm_switcher_add_button").performClick()
        assertTrue(addedAnother)
    }

    @Test
    fun connectScreenRecentVmChipsAutofillDirectAndSshFieldsAndAreAccessible() {
        var connectedConfig: ConnectionConfig? = null

        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                ConnectScreen(
                    state =
                        ConnectScreenState(
                            initialConfig = towerVm.toConnectionConfig(),
                            savedVms = listOf(towerVm, piVm),
                            preferSshMode = true,
                        ),
                    actions = ConnectScreenActions(onConnect = { connectedConfig = it }),
                    tailscaleStatus = TailscaleStatus.Active("100.80.14.113"),
                    secureWindowEnabled = false,
                )
            }
        }

        composeRule.assertAccessible("ConnectScreenWithRecentVms")

        // In SSH mode, tapping Pi chip prefills MagicDNS sshHost, username, and ports.
        composeRule.onNodeWithTag("recent_vm_chip_${piVm.key}").performScrollTo().performClick()
        composeRule.onNodeWithTag("ssh_host_input").assertTextContains(piVm.sshHost)
        composeRule.onNodeWithTag("ssh_username_input").assertTextContains("pi")
        composeRule.onNodeWithTag("ssh_port_input").assertTextContains("2222")
        composeRule.onNodeWithTag("ssh_daemon_port_input").assertTextContains("7502")

        // Switch to Direct mode and verify the fields carry the selected VM's endpoint + token.
        composeRule.onNodeWithTag("mode_direct_uri").performScrollTo().performClick()
        composeRule.onNodeWithTag("host_input").performScrollTo().assertTextContains(piVm.host)
        composeRule.onNodeWithTag("port_input").assertTextContains("7502")

        // Tap Tower chip in Direct mode and connect.
        composeRule.onNodeWithTag("recent_vm_chip_${towerVm.key}").performScrollTo().performClick()
        composeRule.onNodeWithTag("connect_button").performScrollTo().performClick()
        assertEquals(towerVm.toConnectionConfig(), connectedConfig)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun vmSwitcherControllerIgnoresStaleSwitchAfterClearOrSupersede() = runTest {
        val gateA = CompletableDeferred<ServerInfo>()
        val fakeApi =
            object : AgentsTermApiClient() {
                override suspend fun getInfo(
                    config: ConnectionConfig,
                    refresh: Boolean,
                ): ServerInfo =
                    if (config.host == towerVm.host) {
                        gateA.await()
                    } else {
                        ServerInfo(version = "1.0.0", hostname = piVm.hostname)
                    }

                override fun openWebSocket(
                    config: ConnectionConfig,
                    onOpen: () -> Unit,
                    onEvent: (WsServerEvent) -> Unit,
                    onClosed: (reason: String?, httpStatusCode: Int?) -> Unit,
                ): WebSocket = FakeSocketHandle(config, onOpen, onEvent, onClosed).socket
            }
        val settings = SettingsStore(ApplicationProvider.getApplicationContext())
        val repo =
            AgentsTermRepository(
                api = fakeApi,
                settings = settings,
                ioDispatcher = Dispatchers.Unconfined,
            )
        val controllerScope = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val controller =
                VmSwitcherController(
                    settings = settings,
                    repo = repo,
                    scope = controllerScope,
                    clockMs = { 5_000L },
                    onBeforePersistNewVm = {},
                    onSshProfileSynced = {},
                    onSwitchedWorkspace = {},
                    onOpenConnect = {},
                )

            var towerSwitched = false
            controller.switchTo(towerVm, onSwitched = { towerSwitched = true })
            assertEquals(towerVm.key, controller.switchState.value.switchingHostKey)

            // Simulate sheet dismissal mid-switch: busy state clears and completion is ignored.
            controller.clearError()
            assertNull(controller.switchState.value.switchingHostKey)
            gateA.complete(ServerInfo(version = "1.0.0", hostname = towerVm.hostname))
            advanceUntilIdle()
            assertFalse(towerSwitched)
            assertNull(controller.switchState.value.switchingHostKey)

            // Superseding switch to Pi must win cleanly.
            var piSwitched = false
            controller.switchTo(piVm, onSwitched = { piSwitched = true })
            advanceUntilIdle()
            assertTrue(piSwitched)
            assertEquals(piVm.host, repo.chromeState.value.config.host)
        } finally {
            controllerScope.cancel()
        }
    }
}
