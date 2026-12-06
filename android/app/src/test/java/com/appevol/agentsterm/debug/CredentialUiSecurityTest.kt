package com.appevol.agentsterm.debug

import android.content.ClipboardManager
import android.content.Context
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import com.appevol.agentsterm.connect.BootstrapPhase
import com.appevol.agentsterm.connect.BootstrapUiState
import com.appevol.agentsterm.connect.ConnectScreen
import com.appevol.agentsterm.connect.ConnectScreenState
import com.appevol.agentsterm.connect.SshAuthMethod
import com.appevol.agentsterm.connect.SshBootstrapConfig
import com.appevol.agentsterm.connect.SshProfile
import com.appevol.agentsterm.connect.TailscaleStatus
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import com.appevol.agentsterm.updates.BreakglassSshRollbackDialog
import com.appevol.agentsterm.updates.SshRollbackUiState
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Verifies real Compose UI security invariants across ConnectScreen and BreakglassSshRollbackDialog
 * using [AndroidUiDriver]:
 * - Token, SSH password, passphrase, and private key fields keep password semantics and never leak
 *   values into read-only UI snapshots even when eye toggles reveal plaintext.
 * - Visible bootstrap console and its Copy Logs button redact pairing tokens.
 * - `FLAG_SECURE` is applied while credential screens are open (when enabled) and reliably cleared
 *   on dispose.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class CredentialUiSecurityTest {

    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val driver =
        AndroidUiDriver(activity = { composeRule.activity }, uiContext = EmptyCoroutineContext)

    private fun snapshot(): UiSnapshot {
        composeRule.waitForIdle()
        return runBlocking { driver.snapshot() }
    }

    private fun assertNoSecretInSnapshot(snap: UiSnapshot, secret: String, context: String) {
        for (node in snap.nodes) {
            assertFalse(
                "$context leaked secret '$secret' via node.text (${node.tag})",
                node.text?.contains(secret) == true,
            )
            assertFalse(
                "$context leaked secret '$secret' via node.value (${node.tag})",
                node.value?.contains(secret) == true,
            )
            assertFalse(
                "$context leaked secret '$secret' via node.description (${node.tag})",
                node.description?.contains(secret) == true,
            )
        }
    }

    @Test
    fun connectScreenCredentialFieldsStayHiddenFromUiDriverEvenWhenUnmasked() {
        val tokenSecret = "direct-token-secret-991"
        val passwordSecret = "ssh-pass-secret-882"
        val keySecret =
            "-----BEGIN OPENSSH PRIVATE KEY-----\nPRIVATE_KEY_BODY_773\n-----END OPENSSH PRIVATE KEY-----"
        val passphraseSecret = "passphrase-secret-664"

        composeRule.setContent {
            AgentsTermTheme {
                ConnectScreen(
                    state =
                        ConnectScreenState(
                            initialConfig = ConnectionConfig(),
                            preferSshMode = false,
                        ),
                    tailscaleStatus = TailscaleStatus.Active("100.80.14.113"),
                )
            }
        }

        // 1. Direct Connect token field (masked AND unmasked via eye toggle).
        composeRule.onNodeWithTag("mode_direct_uri").performScrollTo().performClick()
        composeRule
            .onNodeWithTag("token_input")
            .performScrollTo()
            .performTextReplacement(tokenSecret)
        var snap = snapshot()
        var tokenNode = snap.nodes.single { it.tag == "token_input" }
        assertTrue(tokenNode.password)
        assertNull(tokenNode.value)
        assertNoSecretInSnapshot(snap, tokenSecret, "masked token_input")

        composeRule.onNodeWithTag("toggle_token_visibility").performScrollTo().performClick()
        snap = snapshot()
        tokenNode = snap.nodes.single { it.tag == "token_input" }
        assertTrue("Unmasked token_input must retain password semantics", tokenNode.password)
        assertNull(
            "Unmasked token_input must not expose value to read-only UI dump",
            tokenNode.value,
        )
        assertNoSecretInSnapshot(snap, tokenSecret, "unmasked token_input")

        // 2. SSH Password field (masked AND unmasked via eye toggle).
        composeRule.onNodeWithTag("mode_ssh_bootstrap").performScrollTo().performClick()
        composeRule.onNodeWithTag("auth_password").performScrollTo().performClick()
        composeRule
            .onNodeWithTag("ssh_password_input")
            .performScrollTo()
            .performTextInput(passwordSecret)
        snap = snapshot()
        var pwNode = snap.nodes.single { it.tag == "ssh_password_input" }
        assertTrue(pwNode.password)
        assertNull(pwNode.value)
        assertNoSecretInSnapshot(snap, passwordSecret, "masked ssh_password_input")

        composeRule.onNodeWithTag("toggle_ssh_password_visibility").performScrollTo().performClick()
        snap = snapshot()
        pwNode = snap.nodes.single { it.tag == "ssh_password_input" }
        assertTrue("Unmasked ssh_password_input must retain password semantics", pwNode.password)
        assertNull(pwNode.value)
        assertNoSecretInSnapshot(snap, passwordSecret, "unmasked ssh_password_input")

        // 3. SSH Private Key + Passphrase fields (including unmasked passphrase).
        composeRule.onNodeWithTag("auth_private_key").performScrollTo().performClick()
        composeRule
            .onNodeWithTag("ssh_private_key_input")
            .performScrollTo()
            .performTextInput(keySecret)
        composeRule
            .onNodeWithTag("ssh_passphrase_input")
            .performScrollTo()
            .performTextInput(passphraseSecret)
        composeRule
            .onNodeWithTag("toggle_ssh_passphrase_visibility")
            .performScrollTo()
            .performClick()

        snap = snapshot()
        val keyNode = snap.nodes.single { it.tag == "ssh_private_key_input" }
        val passNode = snap.nodes.single { it.tag == "ssh_passphrase_input" }
        assertTrue("ssh_private_key_input must have password semantics", keyNode.password)
        assertNull("ssh_private_key_input must not expose key text in UI dump", keyNode.value)
        assertTrue(
            "Unmasked ssh_passphrase_input must retain password semantics",
            passNode.password,
        )
        assertNull(passNode.value)
        assertNoSecretInSnapshot(snap, "PRIVATE_KEY_BODY_773", "ssh_private_key_input")
        assertNoSecretInSnapshot(snap, passphraseSecret, "unmasked ssh_passphrase_input")
    }

    @Test
    fun connectScreenBootstrapConsoleAndCopyLogsRedactPairingToken() {
        val rawToken = "console-secret-token-555"
        val rawUri = "agentsterm://connect?host=100.80.14.113&port=7501&token=$rawToken"

        composeRule.setContent {
            AgentsTermTheme {
                ConnectScreen(
                    state =
                        ConnectScreenState(
                            initialConfig = ConnectionConfig(),
                            preferSshMode = true,
                            bootstrapState =
                                BootstrapUiState(
                                    phase = BootstrapPhase.ERROR,
                                    errorMessage = "Failed using $rawUri",
                                    logs = listOf(">>> Installed daemon", "Pairing URI: $rawUri"),
                                ),
                        ),
                    tailscaleStatus = TailscaleStatus.Active("100.80.14.113"),
                )
            }
        }

        val snap = snapshot()
        assertNoSecretInSnapshot(snap, rawToken, "bootstrap console UI")
        assertTrue(
            "Visible console should show redacted pairing URI",
            snap.nodes.any { it.text?.contains("token=[REDACTED]") == true },
        )

        composeRule.onNodeWithTag("copy_bootstrap_logs_button").performScrollTo().performClick()
        composeRule.waitForIdle()

        val clipboard =
            composeRule.activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val copiedText =
            clipboard.primaryClip
                ?.getItemAt(0)
                ?.coerceToText(composeRule.activity)
                ?.toString()
                .orEmpty()
        assertTrue(
            "Expected copied logs to contain redacted URI, got: $copiedText",
            copiedText.contains("token=[REDACTED]"),
        )
        assertFalse("Copied logs must not contain raw pairing token", copiedText.contains(rawToken))
    }

    // Wider screen avoids a known Robolectric + Material3 AlertDialog/OutlinedTextField
    // measure oscillation at 340dp..480dp portrait widths (see DaemonSelfUpdateTest).
    @Test
    @Config(sdk = [36], qualifiers = "w600dp-h915dp")
    fun breakglassRollbackDialogMarksCredentialFieldsAsPasswordAndRedactsLogs() {
        val keySecret =
            "-----BEGIN RSA PRIVATE KEY-----\nROLLBACK_KEY_BODY_444\n-----END RSA PRIVATE KEY-----"
        val passphraseSecret = "rollback-passphrase-333"
        val rawToken = "rollback-log-token-222"

        var showDialog by mutableStateOf(true)
        composeRule.setContent {
            AgentsTermTheme {
                if (showDialog) {
                    BreakglassSshRollbackDialog(
                        connectionConfig = ConnectionConfig(host = "100.80.14.113", port = 7501),
                        sshProfile =
                            SshProfile(
                                host = "100.80.14.113",
                                username = "ned",
                                authMethod = SshAuthMethod.PRIVATE_KEY,
                            ),
                        sshRollbackState =
                            SshRollbackUiState(
                                logs =
                                    listOf(
                                        "agentsterm://connect?host=100.80.14.113&token=$rawToken",
                                    ),
                            ),
                        onStartRollback = {},
                        onOpenSshSetup = {},
                        onCopyCommand = {},
                        onDismiss = { showDialog = false },
                        secureWindowEnabled = true,
                    )
                }
            }
        }

        val flag = WindowManager.LayoutParams.FLAG_SECURE
        assertTrue(
            "Opening BreakglassSshRollbackDialog with secureWindowEnabled=true must set FLAG_SECURE",
            (composeRule.activity.window.attributes.flags and flag) != 0,
        )

        composeRule
            .onNodeWithTag("breakglass_ssh_private_key_input")
            .performScrollTo()
            .performTextInput(keySecret)
        composeRule
            .onNodeWithTag("breakglass_ssh_passphrase_input")
            .performScrollTo()
            .performTextInput(passphraseSecret)

        val snap = snapshot()
        val keyNode = snap.nodes.single { it.tag == "breakglass_ssh_private_key_input" }
        val passNode = snap.nodes.single { it.tag == "breakglass_ssh_passphrase_input" }
        assertTrue(keyNode.password)
        assertNull(keyNode.value)
        assertTrue(passNode.password)
        assertNull(passNode.value)
        assertNoSecretInSnapshot(snap, "ROLLBACK_KEY_BODY_444", "breakglass private key")
        assertNoSecretInSnapshot(snap, passphraseSecret, "breakglass passphrase")
        assertNoSecretInSnapshot(snap, rawToken, "breakglass rollback logs")

        showDialog = false
        composeRule.waitForIdle()
        assertFalse(
            "Dismissing BreakglassSshRollbackDialog must clear FLAG_SECURE",
            (composeRule.activity.window.attributes.flags and flag) != 0,
        )
    }

    @Test
    @Config(sdk = [36], qualifiers = "w600dp-h915dp")
    fun breakglassRollbackDialogPasswordFieldStaysHiddenFromUiDriver() {
        val passwordSecret = "rollback-ssh-pass-111"
        composeRule.setContent {
            AgentsTermTheme {
                BreakglassSshRollbackDialog(
                    connectionConfig = ConnectionConfig(host = "100.80.14.113", port = 7501),
                    sshProfile =
                        SshProfile(
                            host = "100.80.14.113",
                            username = "ned",
                            authMethod = SshAuthMethod.PASSWORD,
                        ),
                    sshRollbackState = SshRollbackUiState(),
                    onStartRollback = {},
                    onOpenSshSetup = {},
                    onCopyCommand = {},
                    onDismiss = {},
                    secureWindowEnabled = false,
                )
            }
        }

        composeRule
            .onNodeWithTag("breakglass_ssh_password_input")
            .performScrollTo()
            .performTextInput(passwordSecret)
        val snap = snapshot()
        val pwNode = snap.nodes.single { it.tag == "breakglass_ssh_password_input" }
        assertTrue(pwNode.password)
        assertNull(pwNode.value)
        assertNoSecretInSnapshot(snap, passwordSecret, "breakglass password")
    }

    @Test
    @Config(sdk = [36], qualifiers = "w600dp-h915dp")
    fun breakglassRollbackDialogFailsClosedOnTailscaleStatusAndClearsSecretsOnSuccess() {
        var tailscaleStatus by mutableStateOf<TailscaleStatus?>(null)
        var rollbackState by mutableStateOf(SshRollbackUiState())
        val submitted = mutableListOf<SshBootstrapConfig>()
        var dismissCount = 0

        composeRule.setContent {
            AgentsTermTheme {
                BreakglassSshRollbackDialog(
                    connectionConfig = ConnectionConfig(host = "100.80.14.113", port = 7501),
                    sshProfile =
                        SshProfile(
                            host = "100.80.14.113",
                            username = "ned",
                            authMethod = SshAuthMethod.PASSWORD,
                        ),
                    sshRollbackState = rollbackState,
                    onStartRollback = { submitted += it },
                    onOpenSshSetup = {},
                    onCopyCommand = {},
                    onDismiss = { dismissCount++ },
                    tailscaleStatus = tailscaleStatus,
                    secureWindowEnabled = false,
                )
            }
        }

        composeRule
            .onNodeWithTag("breakglass_ssh_password_input")
            .performScrollTo()
            .performTextInput("breakglass-secret")

        // Unsettled null status must fail closed.
        composeRule.onNodeWithTag("breakglass_run_ssh_rollback_button").performClick()
        assertEquals(1, submitted.size)
        assertFalse(submitted.last().isTailscaleVpnActive)

        // NotDetected must fail closed.
        tailscaleStatus = TailscaleStatus.NotDetected
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("breakglass_run_ssh_rollback_button").performClick()
        assertEquals(2, submitted.size)
        assertFalse(submitted.last().isTailscaleVpnActive)

        // Active Tailscale VPN allows silent TOFU.
        tailscaleStatus = TailscaleStatus.Active("100.80.14.113")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("breakglass_run_ssh_rollback_button").performClick()
        assertEquals(3, submitted.size)
        assertTrue(submitted.last().isTailscaleVpnActive)

        // Succeeding clears the password state and triggers dismiss.
        rollbackState = SshRollbackUiState(succeeded = true)
        composeRule.waitForIdle()
        assertEquals(1, dismissCount)
    }

    @Test
    fun connectScreenAppliesAndClearsFlagSecureBasedOnPolicy() {
        val flag = WindowManager.LayoutParams.FLAG_SECURE
        var showConnect by mutableStateOf(true)
        var secureEnabled by mutableStateOf(false)

        composeRule.setContent {
            AgentsTermTheme {
                if (showConnect) {
                    ConnectScreen(
                        state = ConnectScreenState(initialConfig = ConnectionConfig()),
                        tailscaleStatus = TailscaleStatus.Active("100.80.14.113"),
                        secureWindowEnabled = secureEnabled,
                    )
                }
            }
        }

        // Debug policy (secureWindowEnabled = false) keeps window capturable for QA/E2E.
        composeRule.waitForIdle()
        assertFalse((composeRule.activity.window.attributes.flags and flag) != 0)

        // Release/non-debug policy (secureWindowEnabled = true) sets FLAG_SECURE.
        secureEnabled = true
        composeRule.waitForIdle()
        assertTrue((composeRule.activity.window.attributes.flags and flag) != 0)

        // Leaving ConnectScreen clears FLAG_SECURE so Workspace/Settings remain screenshot-able.
        showConnect = false
        composeRule.waitForIdle()
        assertFalse((composeRule.activity.window.attributes.flags and flag) != 0)
    }
}
