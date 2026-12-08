package com.appevol.agentsterm

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.appevol.agentsterm.connect.SshAuthMethod
import com.appevol.agentsterm.connect.SshBootstrapClient
import com.appevol.agentsterm.connect.SshBootstrapConfig
import com.appevol.agentsterm.connect.UnknownHostKeyException
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.DaemonSelfUpdateInfo
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.WhenBusy
import com.appevol.agentsterm.storage.SettingsStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DaemonUpdateAndRollbackE2ETest {

    @get:Rule(order = 0)
    val windowFocusDiagnostics = AgentsTermE2EHarness.windowFocusDiagnosticsRule()

    @get:Rule(order = 1) val composeRule = createEmptyComposeRule()

    private lateinit var harness: AgentsTermE2EHarness

    @Before
    fun setUp() {
        harness = AgentsTermE2EHarness(composeRule)
        harness.setUp()
    }

    @After
    fun tearDown() {
        harness.tearDown()
    }

    @Test
    fun daemonSelfUpdateDeferCancelForceRestartAndSettingsRollbackEndToEnd() {
        val workingTab =
            TabRecord(
                id = "tab_busy",
                title = "Busy Agent",
                agent = AgentKind.Claude,
                cwd = "/home/ci/projects",
                status = TabStatus.WORKING,
                statusDetail = "Running task...",
            )
        val activeDaemon =
            harness.registerDaemon(
                FakeAgentsTermDaemon(
                        initialTabs = listOf(workingTab),
                        protocolVersion = 0,
                        initialBuildHash = "1111111000000000000000000000000000000001",
                        initialSelfUpdate =
                            DaemonSelfUpdateInfo(
                                supported = true,
                                rollbackAvailable = false,
                                lastError = "Prior test update rolled back",
                            ),
                    )
                    .also { it.start() },
            )

        harness.launchWithPairingUri(activeDaemon)
        harness.waitForText("Busy Agent")

        // 1) Auto-rollback error notice appears and can be dismissed
        harness.waitForTag("daemon_auto_rollback_banner")
        composeRule
            .onNodeWithText("Prior test update rolled back", substring = true)
            .assertIsDisplayed()
        composeRule.onNodeWithTag("banner_dismiss_auto_rollback_button").performClick()
        harness.waitForTagGone("daemon_auto_rollback_banner")

        // 2) Wait-for-tap mismatch banner triggers POST /api/daemon/update (whenBusy="defer")
        harness.waitForTag("outdated_daemon_banner")
        composeRule.onNodeWithTag("banner_update_daemon_button").performClick()

        // 3) Exercise pending_restart cancel + force restart upgrade + Settings rollback
        verifyPendingRestartAndSettingsRollback(activeDaemon)
    }

    private fun verifyPendingRestartAndSettingsRollback(activeDaemon: FakeAgentsTermDaemon) {
        harness.waitForTag("daemon_update_status_banner")
        harness.waitForTag("banner_cancel_update_button")
        assertEquals(WhenBusy.DEFER, activeDaemon.recordedDaemonUpdateRequests.last().whenBusy)
        composeRule.onNodeWithTag("banner_cancel_update_button").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            activeDaemon.daemonUpdateCancelCount.get() >= 1
        }
        harness.waitForTagGone("daemon_update_status_banner")

        harness.waitForTag("outdated_daemon_banner")
        composeRule.onNodeWithTag("banner_update_daemon_button").performClick()
        harness.waitForTag("banner_restart_now_button")
        composeRule.onNodeWithTag("banner_restart_now_button").performClick()
        harness.waitForTag("confirm_force_restart_dialog")
        composeRule.onNodeWithTag("confirm_force_restart_button").performClick()

        composeRule.waitUntil(timeoutMillis = 10_000L) {
            activeDaemon.recordedDaemonUpdateRequests.any { it.whenBusy == WhenBusy.FORCE }
        }
        harness.waitForTagGone("outdated_daemon_banner", timeoutMs = 15_000L)
        harness.waitForTagGone("daemon_update_status_banner", timeoutMs = 15_000L)

        composeRule.onNodeWithTag("overflow_menu_button").performClick()
        composeRule.onNodeWithTag("menu_app_settings").performClick()
        harness.scrollSettingsTo("vm_connection", "settings_revert_daemon_button").performClick()
        harness.waitForTag("confirm_rollback_dialog")
        composeRule.onNodeWithTag("confirm_rollback_button").performClick()

        composeRule.waitUntil(timeoutMillis = 10_000L) {
            activeDaemon.recordedDaemonRollbackRequests.isNotEmpty()
        }
        harness.waitForTagGone("settings_revert_daemon_button", timeoutMs = 15_000L)
    }

    @Test
    fun sshBreakglassRollbackExecutesPrevBinaryCommandOverSsh() {
        val activeDaemon = harness.startDaemon()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fakeSsh =
            harness.registerSshServer(
                FakeSshVmServer(
                        context = context,
                        pairingUri = activeDaemon.pairingUri(),
                        daemonPort = activeDaemon.port,
                    )
                    .also { it.start() },
            )
        val settings = SettingsStore(context)
        val client = SshBootstrapClient(settings)
        val logs = mutableListOf<String>()
        val baseConfig =
            SshBootstrapConfig(
                host = fakeSsh.host,
                sshPort = fakeSsh.port,
                username = "ned",
                authMethod = SshAuthMethod.TAILSCALE_SSH,
                daemonPort = activeDaemon.port,
            )
        // First connect to non-Tailscale 127.0.0.1 must refuse blind TOFU and surface the key
        // fingerprint before running any remote command.
        val unknown =
            try {
                runBlocking {
                    client.rollbackVmDaemon(
                        config = baseConfig,
                        onPhase = {},
                        onHostFingerprint = {},
                        onLog = { logs += it },
                    )
                }
                throw AssertionError(
                    "Expected UnknownHostKeyException on first connect to 127.0.0.1",
                )
            } catch (e: UnknownHostKeyException) {
                e
            }
        assertTrue(fakeSsh.receivedCommands.isEmpty())
        val result = runBlocking {
            client.rollbackVmDaemon(
                config = baseConfig.copy(approvedHostFingerprint = unknown.fingerprint),
                onPhase = {},
                onHostFingerprint = {},
                onLog = { logs += it },
            )
        }
        assertTrue(
            fakeSsh.receivedCommands.any {
                it.contains("agentsterm-daemon.prev") && it.contains("rollback")
            },
        )
        assertEquals(activeDaemon.token, result.connectionConfig.token)
        assertTrue(logs.any { it.contains("Restoring previous AgentsTerm daemon") })
    }
}
