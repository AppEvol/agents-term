package com.appevol.agentsterm

import android.content.Intent
import android.net.Uri
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ConnectAndBootstrapE2ETest {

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
    fun connectScreenSupportsModeSwitchingAndSshAuthControls() {
        harness.launchMainActivity()

        // Default unconfigured screen opens in SSH + agy Setup mode
        harness.waitForTag("ssh_host_input")
        composeRule.onNodeWithText("Connect to your VM").assertIsDisplayed()
        composeRule.onNodeWithTag("ssh_username_input").performScrollTo().assertIsDisplayed()

        // Switching auth method reveals matching credential inputs
        composeRule.onNodeWithTag("auth_password").performScrollTo().performClick()
        composeRule.onNodeWithTag("ssh_password_input").performScrollTo().assertIsDisplayed()

        composeRule.onNodeWithTag("auth_private_key").performScrollTo().performClick()
        composeRule.onNodeWithTag("ssh_private_key_input").performScrollTo().assertIsDisplayed()

        // Switch to Direct / URI mode
        composeRule.onNodeWithTag("mode_direct_uri").performScrollTo().performClick()
        composeRule.onNodeWithTag("host_input").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("paste_uri_button").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun invalidTokenShowsErrorThenValidConnectionOpensWorkspace() {
        val activeDaemon = harness.startDaemon()
        harness.launchMainActivity()

        // First attempt with wrong bearer token should display daemon error and stay on
        // ConnectScreen
        harness.connectDirectlyThroughUi(activeDaemon, token = "wrong-token")
        harness.waitForText("Invalid bearer token")
        composeRule.onNodeWithText("Invalid bearer token").assertIsDisplayed()

        // Correcting the token succeeds and opens the connected empty workspace
        composeRule
            .onNodeWithTag("token_input")
            .performScrollTo()
            .performTextReplacement(activeDaemon.token)
        harness.closeSoftKeyboard()
        composeRule
            .onNodeWithTag("connect_button")
            .performScrollTo()
            .performSemanticsAction(SemanticsActions.OnClick)

        harness.waitForText("Connected to ci-test-vm")
        composeRule.onNodeWithTag("empty_new_tab_button").assertIsDisplayed().assertIsEnabled()
    }

    @Test
    fun sshBootstrapWithFakeVmStreamsAgyAndConnectsToAgentWorkspace() {
        val activeDaemon = harness.startDaemon()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fakeSsh =
            harness.registerSshServer(
                FakeSshVmServer(
                        context = context,
                        expectedUsername = "ned",
                        allowNoneAuth = true,
                        pairingUri = activeDaemon.pairingUri(),
                        daemonPort = activeDaemon.port,
                    )
                    .also { it.start() },
            )

        harness.launchMainActivity()

        // Default unconfigured screen opens in SSH + agy Setup mode (Tailscale SSH / none auth)
        harness.waitForTag("ssh_host_input")
        composeRule
            .onNodeWithTag("ssh_host_input")
            .performScrollTo()
            .performTextReplacement(fakeSsh.host)
        composeRule
            .onNodeWithTag("ssh_username_input")
            .performScrollTo()
            .performTextReplacement("ned")
        composeRule
            .onNodeWithTag("ssh_port_input")
            .performScrollTo()
            .performTextReplacement(fakeSsh.port.toString())
        composeRule
            .onNodeWithTag("ssh_daemon_port_input")
            .performScrollTo()
            .performTextReplacement(activeDaemon.port.toString())
        harness.closeSoftKeyboard()

        // Start SSH bootstrap against the in-process fake VM SSH server (non-Tailscale 127.0.0.1)
        composeRule
            .onNodeWithTag("ssh_bootstrap_button")
            .performScrollTo()
            .performSemanticsAction(SemanticsActions.OnClick)

        // First connect outside Tailscale prompts for explicit SHA-256 host-key confirmation
        // before sending credentials.
        harness.waitForTag("ssh_confirm_host_key_button")
        composeRule.onNodeWithTag("ssh_host_key_dialog_fingerprint").assertIsDisplayed()
        composeRule.onNodeWithTag("ssh_confirm_host_key_button").performClick()

        // App connects over real JSch, parses streamed agy JSON, extracts pairing URI,
        // verifies /api/info on FakeAgentsTermDaemon, and opens the workspace automatically.
        harness.waitForText("Connected to ci-test-vm", timeoutMs = 20_000L)
        assertTrue(fakeSsh.receivedCommands.isNotEmpty())

        // Create an Antigravity (agy) agent tab and verify full agent streaming workflow
        composeRule.onNodeWithTag("empty_new_tab_button").performClick()
        harness.waitForText("New Persistent Agent Tab")
        composeRule.onNodeWithTag("agent_option_agy").performScrollTo().performClick()
        harness.scrollNewTabTo("tab_name", "new_tab_name_input").performTextInput("SSH Agy Tab")
        harness.submitNewTab("SSH Agy Tab")
        harness.waitForTag("composer_input")
        harness.sendComposerMessage("Diagnose phone glitch")

        harness.waitForText("Diagnose phone glitch")
        harness.waitForText("Repository is clean on main branch.")
    }

    @Test
    fun sshSetupDeepLinkAndSmartPasteAutofillConnectScreen() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sshDeepLink =
            Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse(
                        "agentsterm://ssh?host=100.71.219.26&user=ned&sshPort=2222&daemonPort=7502&auth=password",
                    ),
                )
                .apply {
                    setClass(context, MainActivity::class.java)
                }
        harness.launchMainActivity(sshDeepLink)

        // Deep link opens ConnectScreen in SSH mode with every field autofilled
        harness.waitForTag("ssh_host_input")
        composeRule
            .onNodeWithTag("ssh_autofill_clipboard_button")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule
            .onNodeWithTag("ssh_host_input")
            .performScrollTo()
            .assertTextContains("100.71.219.26")
        composeRule.onNodeWithTag("ssh_username_input").performScrollTo().assertTextContains("ned")
        composeRule.onNodeWithTag("ssh_port_input").performScrollTo().assertTextContains("2222")
        composeRule
            .onNodeWithTag("ssh_daemon_port_input")
            .performScrollTo()
            .assertTextContains("7502")
        composeRule.onNodeWithTag("ssh_password_input").performScrollTo().assertIsDisplayed()

        // Pasting an ssh CLI target directly into the host field splits and autofills host, user,
        // and port
        composeRule
            .onNodeWithTag("ssh_host_input")
            .performScrollTo()
            .performTextReplacement("ssh -p 2200 alice@dev-vm.ts.net")

        composeRule
            .onNodeWithTag("ssh_host_input")
            .performScrollTo()
            .assertTextContains("dev-vm.ts.net")
        composeRule
            .onNodeWithTag("ssh_username_input")
            .performScrollTo()
            .assertTextContains("alice")
        composeRule.onNodeWithTag("ssh_port_input").performScrollTo().assertTextContains("2200")
    }

    @Test
    fun reconnectOnForegroundAfterSocketDropStabilizesWithoutReconnectStorm() {
        val seedTab =
            TabRecord(
                id = "tab_reconnect",
                title = "Antigravity · stable",
                agent = AgentKind.Agy,
                cwd = "/home/ci/projects/agents-term",
                permissionMode = PermissionMode.FULL_ACCESS,
                status = TabStatus.IDLE,
            )
        val activeDaemon = harness.startDaemon(initialTabs = listOf(seedTab))
        harness.launchWithPairingUri(activeDaemon)
        harness.waitForText("Antigravity · stable")
        harness.waitForTag("composer_input")

        val initialUpgrades = activeDaemon.webSocketUpgradeCount.get()
        assertTrue("Expected at least 1 initial WS connection", initialUpgrades >= 1)

        // Drop the active socket, wait for the disconnect banner (which schedules the 1.5s
        // backoff reconnect), then resume to foreground to trigger an overlapping reconnect.
        activeDaemon.dropAllWebSockets()
        harness.waitForTag("banner_reconnect_button")
        harness.scenario?.moveToState(Lifecycle.State.STARTED)
        harness.scenario?.moveToState(Lifecycle.State.RESUMED)

        // Wait for reconnection to succeed and the whole banner to clear. The retry button alone
        // is not enough: it is hidden while still connecting, when the composer cannot send yet.
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            activeDaemon.webSocketUpgradeCount.get() > initialUpgrades &&
                composeRule.onAllNodesWithTag("connection_banner").fetchSemanticsNodes().isEmpty()
        }

        // Send a prompt to confirm the recovered socket is healthy
        harness.sendComposerMessage("Verify reconnect stability")
        harness.waitForText("Repository is clean on main branch.")

        // Wait longer than 2x the 1.5s reconnect interval and assert no further reconnects occur
        val stableUpgrades = activeDaemon.webSocketUpgradeCount.get()
        Thread.sleep(3_500L)
        assertEquals(
            "WebSocket entered a reconnect loop after foreground recovery",
            stableUpgrades,
            activeDaemon.webSocketUpgradeCount.get(),
        )
    }
}
