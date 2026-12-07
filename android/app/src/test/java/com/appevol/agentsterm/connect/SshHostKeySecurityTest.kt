package com.appevol.agentsterm.connect

import android.app.Application
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.di.DefaultAppContainer
import com.appevol.agentsterm.storage.SettingsStore
import com.appevol.agentsterm.ui.MainViewModel
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class SshHostKeySecurityTest {

    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var context: Context
    private lateinit var settings: SettingsStore

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(SettingsStore.PREFS_NAME, Context.MODE_PRIVATE).edit(
            commit = true,
        ) {
            clear()
        }
        context.getSharedPreferences(SettingsStore.LOCAL_PREFS_NAME, Context.MODE_PRIVATE).edit(
            commit = true,
        ) {
            clear()
        }
        settings = SettingsStore(context)
    }

    @Test
    fun knownHostsStorageNormalizesCaseAndIsolatesPorts() {
        settings.saveTrustedHostFingerprint("My-VM.Tail1234.TS.NET", 22, "SHA256:fp-port-22")
        settings.saveTrustedHostFingerprint("my-vm.tail1234.ts.net", 2222, "SHA256:fp-port-2222")

        assertEquals(
            "SHA256:fp-port-22",
            settings.getTrustedHostFingerprint("my-vm.tail1234.ts.net", 22),
        )
        assertEquals(
            "SHA256:fp-port-22",
            settings.getTrustedHostFingerprint("MY-VM.TAIL1234.TS.NET", 22),
        )
        assertEquals(
            "SHA256:fp-port-22",
            settings.getTrustedHostFingerprint("http://My-VM.Tail1234.TS.NET/", 22),
        )
        assertEquals(
            "SHA256:fp-port-2222",
            settings.getTrustedHostFingerprint("MY-VM.tail1234.ts.net", 2222),
        )

        val prefs = context.getSharedPreferences(SettingsStore.PREFS_NAME, Context.MODE_PRIVATE)
        assertTrue(prefs.contains("ssh_host_fp_my-vm.tail1234.ts.net:22"))
        assertFalse(prefs.contains("ssh_host_fp_My-VM.Tail1234.TS.NET:22"))

        // IPv6 hex casing also normalizes to canonical lowercase.
        settings.saveTrustedHostFingerprint("FD7A:115C:A1E0::1A2B", 22, "SHA256:fp-v6")
        assertEquals("SHA256:fp-v6", settings.getTrustedHostFingerprint("fd7a:115c:a1e0::1a2b", 22))
    }

    @Test
    fun knownHostsReadsAndMigratesLegacyMixedCaseEntries() {
        val prefs = context.getSharedPreferences(SettingsStore.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit(commit = true) {
            putString("ssh_host_fp_Legacy-VM:22", "SHA256:legacy-fp")
            putString("ssh_host_fp_Other-VM:22", "SHA256:other-fp")
        }

        assertEquals("SHA256:legacy-fp", settings.getTrustedHostFingerprint("legacy-vm", 22))
        assertTrue(prefs.contains("ssh_host_fp_legacy-vm:22"))
        assertFalse(prefs.contains("ssh_host_fp_Legacy-VM:22"))
        assertEquals("SHA256:other-fp", prefs.getString("ssh_host_fp_Other-VM:22", null))

        // Saving a new fingerprint cleans up any remaining legacy mixed-case keys.
        prefs.edit(commit = true) { putString("ssh_host_fp_LEGACY-VM:22", "SHA256:stale-dup") }
        settings.saveTrustedHostFingerprint("Legacy-VM", 22, "SHA256:updated-fp")
        assertEquals("SHA256:updated-fp", settings.getTrustedHostFingerprint("LEGACY-VM", 22))
        assertFalse(prefs.contains("ssh_host_fp_LEGACY-VM:22"))

        // Clearing removes both canonical and any legacy mixed-case keys.
        prefs.edit(commit = true) { putString("ssh_host_fp_Other-VM:22", "SHA256:other-fp") }
        settings.clearTrustedHostFingerprint("other-vm", 22)
        assertNull(settings.getTrustedHostFingerprint("Other-VM", 22))
        assertFalse(prefs.contains("ssh_host_fp_Other-VM:22"))
    }

    @Test
    fun tailscaleHostClassificationMatchesOnlyTailscaleRangesAndMagicDns() {
        // Tailscale IPv4 CGNAT 100.64.0.0/10
        assertTrue(isTailscaleHost("100.64.0.0"))
        assertTrue(isTailscaleHost("100.64.0.1"))
        assertTrue(isTailscaleHost("100.71.219.26"))
        assertTrue(isTailscaleHost("100.127.255.255"))

        // Tailscale IPv6 ULA fd7a:115c:a1e0::/48
        assertTrue(isTailscaleHost("fd7a:115c:a1e0::1"))
        assertTrue(isTailscaleHost("FD7A:115C:A1E0::1234"))
        assertTrue(isTailscaleHost("[fd7a:115c:a1e0::1]"))

        // Tailscale MagicDNS *.ts.net
        assertTrue(isTailscaleHost("dev-vm.tail1234.ts.net"))
        assertTrue(isTailscaleHost("My-VM.Tail1234.TS.NET"))
        assertTrue(isTailscaleHost("dev-vm.tail1234.ts.net."))

        // Non-Tailscale hosts must all return false.
        val nonTailscale =
            listOf(
                "",
                "   ",
                "100.63.255.255",
                "100.128.0.0",
                "0100.64.0.1",
                "127.0.0.1",
                "10.0.0.2",
                "192.168.1.50",
                "8.8.8.8",
                "fd7a:115c:a1e1::1",
                "fe80::1",
                "::1",
                "2001:db8::1",
                "ts.net",
                ".ts.net",
                "..ts.net",
                "vm..ts.net",
                "evil-ts.net",
                "dev-vm",
                "localhost",
                "example.com",
            )
        for (host in nonTailscale) {
            assertFalse("Expected non-Tailscale host: '$host'", isTailscaleHost(host))
        }

        // Silent TOFU requires both a Tailscale host AND an active Tailscale VPN, and fails closed
        // by default.
        assertFalse(shouldAllowSilentTofu("100.71.219.26"))
        assertFalse(
            SshBootstrapConfig(host = "100.71.219.26", username = "ned").isTailscaleVpnActive,
        )
        assertTrue(shouldAllowSilentTofu("100.71.219.26", isTailscaleVpnActive = true))
        assertTrue(shouldAllowSilentTofu("dev-vm.tail1234.ts.net", isTailscaleVpnActive = true))
        assertFalse(shouldAllowSilentTofu("100.71.219.26", isTailscaleVpnActive = false))
        assertFalse(shouldAllowSilentTofu("dev-vm.tail1234.ts.net", isTailscaleVpnActive = false))
        assertFalse(shouldAllowSilentTofu("192.168.1.50", isTailscaleVpnActive = true))
    }

    @Test
    fun hostKeyRepositoryAllowsSilentTofuOnlyForTailscaleHosts() {
        val client = SshBootstrapClient(settings)
        val keyBytes = "ssh-ed25519-test-host-key-bytes".toByteArray()
        val expectedFp = client.computeSha256Fingerprint(keyBytes)

        // 1. Tailscale host -> silent TOFU allowed & persisted.
        val tsTracker = SshBootstrapClient.HostKeyTracker()
        val tsRepo =
            client.createHostKeyRepository(
                host = "My-VM.Tail1234.TS.NET",
                config =
                    SshBootstrapConfig(
                        host = "My-VM.Tail1234.TS.NET",
                        username = "ned",
                        isTailscaleVpnActive = true,
                    ),
                tracker = tsTracker,
                onHostFingerprint = {},
                onLog = {},
            )
        assertEquals(HostKeyRepository.OK, tsRepo.check("My-VM.Tail1234.TS.NET", keyBytes))
        assertEquals(expectedFp, settings.getTrustedHostFingerprint("my-vm.tail1234.ts.net", 22))
        assertNull(tsTracker.unknownHostKey)
        assertNull(tsTracker.mismatch)

        // 2. Non-Tailscale host on first connect -> rejected before auth, NOT persisted.
        val lanTracker = SshBootstrapClient.HostKeyTracker()
        val lanRepo =
            client.createHostKeyRepository(
                host = "192.168.1.50",
                config =
                    SshBootstrapConfig(
                        host = "192.168.1.50",
                        username = "ubuntu",
                        authMethod = SshAuthMethod.PASSWORD,
                        password = "secret",
                        isTailscaleVpnActive = true,
                    ),
                tracker = lanTracker,
                onHostFingerprint = {},
                onLog = {},
            )
        assertEquals(HostKeyRepository.NOT_INCLUDED, lanRepo.check("192.168.1.50", keyBytes))
        assertNull(settings.getTrustedHostFingerprint("192.168.1.50", 22))
        assertNotNull(lanTracker.unknownHostKey)
        assertEquals("192.168.1.50", lanTracker.unknownHostKey!!.host)
        assertEquals(expectedFp, lanTracker.unknownHostKey!!.fingerprint)

        // 3. Tailscale IP when Tailscale VPN is inactive -> rejected before auth, NOT persisted.
        val inactiveVpnTracker = SshBootstrapClient.HostKeyTracker()
        val inactiveVpnRepo =
            client.createHostKeyRepository(
                host = "100.71.219.26",
                config =
                    SshBootstrapConfig(
                        host = "100.71.219.26",
                        username = "ned",
                        isTailscaleVpnActive = false,
                    ),
                tracker = inactiveVpnTracker,
                onHostFingerprint = {},
                onLog = {},
            )
        assertEquals(
            HostKeyRepository.NOT_INCLUDED,
            inactiveVpnRepo.check("100.71.219.26", keyBytes),
        )
        assertNull(settings.getTrustedHostFingerprint("100.71.219.26", 22))
        assertNotNull(inactiveVpnTracker.unknownHostKey)

        // 4. Default SshBootstrapConfig (without explicit isTailscaleVpnActive) fails closed.
        val defaultConfigTracker = SshBootstrapClient.HostKeyTracker()
        val defaultConfigRepo =
            client.createHostKeyRepository(
                host = "100.71.219.26",
                config = SshBootstrapConfig(host = "100.71.219.26", username = "ned"),
                tracker = defaultConfigTracker,
                onHostFingerprint = {},
                onLog = {},
            )
        assertEquals(
            HostKeyRepository.NOT_INCLUDED,
            defaultConfigRepo.check("100.71.219.26", keyBytes),
        )
        assertNull(settings.getTrustedHostFingerprint("100.71.219.26", 22))
        assertNotNull(defaultConfigTracker.unknownHostKey)
    }

    @Test
    fun hostKeyRepositoryPinsApprovedFingerprintAndRejectsSwappedKeyWithoutClobberingOldKey() {
        val client = SshBootstrapClient(settings)
        val oldKey = "old-host-key".toByteArray()
        val reviewedNewKey = "reviewed-new-host-key".toByteArray()
        val attackerSwappedKey = "attacker-swapped-host-key".toByteArray()
        val oldFp = client.computeSha256Fingerprint(oldKey)
        val reviewedNewFp = client.computeSha256Fingerprint(reviewedNewKey)
        val attackerFp = client.computeSha256Fingerprint(attackerSwappedKey)

        settings.saveTrustedHostFingerprint("dev-vm.tail1234.ts.net", 22, oldFp)

        // Mixed-case lookup detects mismatch against stored lowercase entry and preserves old key.
        val mismatchTracker = SshBootstrapClient.HostKeyTracker()
        val mismatchRepo =
            client.createHostKeyRepository(
                host = "Dev-VM.Tail1234.TS.NET",
                config = SshBootstrapConfig(host = "Dev-VM.Tail1234.TS.NET", username = "ned"),
                tracker = mismatchTracker,
                onHostFingerprint = {},
                onLog = {},
            )
        assertEquals(
            HostKeyRepository.CHANGED,
            mismatchRepo.check("Dev-VM.Tail1234.TS.NET", reviewedNewKey),
        )
        assertEquals(oldFp, mismatchTracker.mismatch!!.expectedFingerprint)
        assertEquals(reviewedNewFp, mismatchTracker.mismatch!!.receivedFingerprint)
        assertEquals(oldFp, settings.getTrustedHostFingerprint("dev-vm.tail1234.ts.net", 22))

        // Retry with approvedHostFingerprint = reviewedNewFp: attacker swaps key -> REJECTED!
        // Original stored key MUST stay intact.
        val swappedTracker = SshBootstrapClient.HostKeyTracker()
        val swappedRepo =
            client.createHostKeyRepository(
                host = "dev-vm.tail1234.ts.net",
                config =
                    SshBootstrapConfig(
                        host = "dev-vm.tail1234.ts.net",
                        username = "ned",
                        approvedHostFingerprint = reviewedNewFp,
                    ),
                tracker = swappedTracker,
                onHostFingerprint = {},
                onLog = {},
            )
        assertEquals(
            HostKeyRepository.CHANGED,
            swappedRepo.check("dev-vm.tail1234.ts.net", attackerSwappedKey),
        )
        assertEquals(reviewedNewFp, swappedTracker.mismatch!!.expectedFingerprint)
        assertEquals(attackerFp, swappedTracker.mismatch!!.receivedFingerprint)
        assertEquals(oldFp, settings.getTrustedHostFingerprint("dev-vm.tail1234.ts.net", 22))

        // Retry with approvedHostFingerprint = reviewedNewFp: server presents exact reviewed key ->
        // ACCEPTED and persisted!
        val acceptTracker = SshBootstrapClient.HostKeyTracker()
        val acceptRepo =
            client.createHostKeyRepository(
                host = "dev-vm.tail1234.ts.net",
                config =
                    SshBootstrapConfig(
                        host = "dev-vm.tail1234.ts.net",
                        username = "ned",
                        approvedHostFingerprint = reviewedNewFp,
                    ),
                tracker = acceptTracker,
                onHostFingerprint = {},
                onLog = {},
            )
        assertEquals(
            HostKeyRepository.OK,
            acceptRepo.check("dev-vm.tail1234.ts.net", reviewedNewKey),
        )
        assertNull(acceptTracker.mismatch)
        assertEquals(
            reviewedNewFp,
            settings.getTrustedHostFingerprint("dev-vm.tail1234.ts.net", 22),
        )
    }

    @Test
    fun configureJschSkipsCredentialsOnProbeAndWipesSecretsAndIdentities() {
        val client = SshBootstrapClient(settings)
        val genJsch = JSch()
        val keyPair = KeyPair.genKeyPair(genJsch, KeyPair.RSA, 2048)
        val keyOut = ByteArrayOutputStream()
        keyPair.writePrivateKey(keyOut, "test-passphrase".toByteArray(Charsets.UTF_8))
        val pemPrivateKey = keyOut.toString(Charsets.UTF_8.name())
        keyPair.dispose()

        val config =
            SshBootstrapConfig(
                host = "192.168.1.50",
                username = "ubuntu",
                authMethod = SshAuthMethod.PRIVATE_KEY,
                privateKey = pemPrivateKey,
                passphrase = "test-passphrase",
                password = "unused-password",
            )

        // toString() must never leak credentials.
        val configString = config.toString()
        assertFalse(configString.contains("test-passphrase"))
        assertFalse(configString.contains("unused-password"))
        assertFalse(configString.contains("BEGIN"))

        // 1. Probe-only connection must not load JSch identities or track secret bytes.
        val probeJsch = JSch()
        val probeSecrets = SshBootstrapClient.SecretBuffers()
        client.configureJsch(
            jsch = probeJsch,
            host = "192.168.1.50",
            config = config,
            probeHostKeyOnly = true,
            tracker = SshBootstrapClient.HostKeyTracker(),
            secrets = probeSecrets,
            onHostFingerprint = {},
            onLog = {},
        )
        assertTrue(probeJsch.identityNames.isEmpty())

        // 2. Authenticated connection loads identity, and cleanup wipes byte buffers & identities.
        val authJsch = JSch()
        val authSecrets = SshBootstrapClient.SecretBuffers()
        val trackedExtra = authSecrets.track("super-secret-password".toByteArray(Charsets.UTF_8))
        client.configureJsch(
            jsch = authJsch,
            host = "192.168.1.50",
            config = config,
            probeHostKeyOnly = false,
            tracker = SshBootstrapClient.HostKeyTracker(),
            secrets = authSecrets,
            onHostFingerprint = {},
            onLog = {},
        )
        assertTrue(authJsch.identityNames.contains("agentsterm-vm-key"))

        authJsch.removeAllIdentity()
        authSecrets.wipe()

        assertTrue(authJsch.identityNames.isEmpty())
        assertTrue(trackedExtra.all { it == 0.toByte() })
    }

    @Test
    fun mainViewModelPinsExactFingerprintForUnknownAndMismatchFlowsWithoutClearingStoredKey() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = MainViewModel(DefaultAppContainer(app))
        val receivedConfigs = mutableListOf<SshBootstrapConfig>()
        var nextThrowable: Throwable? = null

        vm.sshBootstrapController.sshClient =
            object : SshBootstrapClient(settings) {
                override suspend fun bootstrapVm(
                    config: SshBootstrapConfig,
                    onPhase: (BootstrapPhase) -> Unit,
                    onHostFingerprint: (String) -> Unit,
                    onLog: (String) -> Unit,
                ): SshBootstrapResult {
                    receivedConfigs += config
                    nextThrowable?.let { throw it }
                    return SshBootstrapResult(
                        connectionConfig = ConnectionConfig(config.host, config.daemonPort, "tok"),
                        rawPairingUri =
                            "agentsterm://connect?host=${config.host}&port=${config.daemonPort}&token=tok",
                        hostFingerprint = config.approvedHostFingerprint ?: "SHA256:ok",
                    )
                }
            }

        // 1. Unknown host key flow -> sets pendingHostKeyConfirmation, then confirm pins exact fp.
        nextThrowable = UnknownHostKeyException("192.168.1.50", 22, "SHA256:first-connect-fp")
        val lanConfig =
            SshBootstrapConfig(
                host = "192.168.1.50",
                sshPort = 22,
                username = "ubuntu",
                authMethod = SshAuthMethod.PASSWORD,
                password = "pw",
            )
        vm.sshBootstrapController.start(lanConfig)
        waitUntil { vm.bootstrapState.value.pendingHostKeyConfirmation != null }

        val pending = vm.bootstrapState.value.pendingHostKeyConfirmation!!
        assertEquals("192.168.1.50", pending.host)
        assertEquals(22, pending.port)
        assertEquals("SHA256:first-connect-fp", pending.fingerprint)
        assertEquals(BootstrapPhase.IDLE, vm.bootstrapState.value.phase)
        assertNull(vm.bootstrapState.value.errorMessage)

        // Confirming for a DIFFERENT host must NOT reuse the pending fingerprint.
        nextThrowable = UnknownHostKeyException("192.168.1.99", 22, "SHA256:other-host-fp")
        vm.sshBootstrapController.confirmUnknownHostKeyAndConnect(
            lanConfig.copy(host = "192.168.1.99"),
        )
        waitUntil { receivedConfigs.size == 2 }
        assertNull(receivedConfigs.last().approvedHostFingerprint)

        // Confirming for the matching host pins the exact SHA-256 fingerprint.
        nextThrowable = UnknownHostKeyException("192.168.1.99", 22, "SHA256:other-host-fp")
        waitUntil { vm.bootstrapState.value.pendingHostKeyConfirmation?.host == "192.168.1.99" }
        vm.sshBootstrapController.confirmUnknownHostKeyAndConnect(
            lanConfig.copy(host = "192.168.1.99"),
        )
        waitUntil { receivedConfigs.size == 3 }
        assertEquals("SHA256:other-host-fp", receivedConfigs.last().approvedHostFingerprint)

        // Dismiss clears the pending confirmation.
        vm.sshBootstrapController.dismissUnknownHostKeyConfirmation()
        assertNull(vm.bootstrapState.value.pendingHostKeyConfirmation)

        // 2. Host-key mismatch flow -> does NOT delete stored key; retry pins reviewed fingerprint.
        settings.saveTrustedHostFingerprint("dev-vm.tail1234.ts.net", 22, "SHA256:original-trusted")
        nextThrowable =
            HostKeyMismatchException(
                host = "dev-vm.tail1234.ts.net",
                port = 22,
                expectedFingerprint = "SHA256:original-trusted",
                receivedFingerprint = "SHA256:reviewed-replacement",
            )
        val tsConfig = SshBootstrapConfig(host = "Dev-VM.Tail1234.TS.NET", username = "ned")
        vm.sshBootstrapController.start(tsConfig)
        waitUntil { vm.bootstrapState.value.isHostKeyMismatch }

        vm.sshBootstrapController.trustChangedHostKeyAndRetry(tsConfig)
        waitUntil { receivedConfigs.size == 5 }
        assertEquals("SHA256:reviewed-replacement", receivedConfigs.last().approvedHostFingerprint)
        // Stored original key was NOT deleted prior to reconnect!
        assertEquals(
            "SHA256:original-trusted",
            settings.getTrustedHostFingerprint("dev-vm.tail1234.ts.net", 22),
        )
    }

    @Test
    fun connectScreenShowsHostKeyVerificationDialogAndClearsSecretsOnSuccess() {
        var bootstrapState by mutableStateOf(BootstrapUiState())
        var confirmedConfig: SshBootstrapConfig? = null
        var dismissedCount = 0

        composeRule.setContent {
            AgentsTermTheme {
                ConnectScreen(
                    state =
                        ConnectScreenState(
                            initialConfig = ConnectionConfig("", 7501, ""),
                            sshProfile =
                                SshProfile(
                                    host = "192.168.1.50",
                                    username = "ubuntu",
                                    authMethod = SshAuthMethod.PASSWORD,
                                ),
                            bootstrapState = bootstrapState,
                        ),
                    actions =
                        ConnectScreenActions(
                            onConfirmUnknownHostKey = { confirmedConfig = it },
                            onDismissUnknownHostKey = { dismissedCount++ },
                        ),
                    tailscaleStatus = TailscaleStatus.NotDetected,
                )
            }
        }

        // Enter password.
        composeRule
            .onNodeWithTag("ssh_password_input")
            .performScrollTo()
            .performTextInput("hunter2-secret")
        assertEquals("hunter2-secret".length, editableTextOf("ssh_password_input").length)
        composeRule.onNodeWithTag("ssh_bootstrap_button").assertIsEnabled()

        // Show first-connect non-Tailscale verification dialog.
        bootstrapState =
            BootstrapUiState(
                phase = BootstrapPhase.IDLE,
                pendingHostKeyConfirmation =
                    PendingHostKeyConfirmation(
                        host = "192.168.1.50",
                        port = 22,
                        fingerprint = "SHA256:AbCdEf123456",
                    ),
            )
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Verify SSH Host Key").assertIsDisplayed()
        composeRule.onNodeWithTag("ssh_host_key_dialog_fingerprint").assertIsDisplayed()
        composeRule.onNodeWithText("SHA256:AbCdEf123456").assertIsDisplayed()

        // Confirm passes the config (including isTailscaleVpnActive=false from NotDetected).
        composeRule.onNodeWithTag("ssh_confirm_host_key_button").performClick()
        val confirmed = confirmedConfig
        assertNotNull(confirmed)
        assertEquals("192.168.1.50", confirmed!!.host)
        assertEquals("hunter2-secret", confirmed.password)
        assertFalse(confirmed.isTailscaleVpnActive)

        // Cancel invokes dismiss callback.
        composeRule.onNodeWithTag("ssh_cancel_host_key_button").performClick()
        assertEquals(1, dismissedCount)

        // Transitioning to SUCCEEDED clears the password field from UI state and disables CTA.
        bootstrapState = BootstrapUiState(phase = BootstrapPhase.SUCCEEDED)
        composeRule.waitForIdle()
        assertEquals("", editableTextOf("ssh_password_input"))
        composeRule.onNodeWithTag("ssh_bootstrap_button").assertIsNotEnabled()

        // Switch to Private Key, enter key + passphrase, then verify SUCCEEDED clears both.
        bootstrapState = BootstrapUiState(phase = BootstrapPhase.IDLE)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("auth_private_key").performScrollTo().performClick()
        composeRule
            .onNodeWithTag("ssh_private_key_input")
            .performScrollTo()
            .performTextInput("-----BEGIN OPENSSH PRIVATE KEY-----\nabc")
        composeRule
            .onNodeWithTag("ssh_passphrase_input")
            .performScrollTo()
            .performTextInput("my-key-pass")
        assertTrue(editableTextOf("ssh_private_key_input").contains("OPENSSH"))
        assertEquals("my-key-pass".length, editableTextOf("ssh_passphrase_input").length)
        composeRule.onNodeWithTag("ssh_bootstrap_button").assertIsEnabled()

        bootstrapState = BootstrapUiState(phase = BootstrapPhase.SUCCEEDED)
        composeRule.waitForIdle()
        assertEquals("", editableTextOf("ssh_private_key_input"))
        assertEquals("", editableTextOf("ssh_passphrase_input"))
        composeRule.onNodeWithTag("ssh_bootstrap_button").assertIsNotEnabled()

        // Switching auth method away from Password clears the typed password.
        bootstrapState = BootstrapUiState(phase = BootstrapPhase.IDLE)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("auth_password").performScrollTo().performClick()
        composeRule
            .onNodeWithTag("ssh_password_input")
            .performScrollTo()
            .performTextInput("temporary-secret")
        assertEquals("temporary-secret".length, editableTextOf("ssh_password_input").length)
        composeRule.onNodeWithTag("auth_tailscale_ssh").performScrollTo().performClick()
        composeRule.onNodeWithTag("auth_password").performScrollTo().performClick()
        assertEquals("", editableTextOf("ssh_password_input"))
    }

    @Test
    fun connectScreenFailsClosedWhenTailscaleStatusIsNullDuringSettleWindow() {
        var tailscaleStatus by mutableStateOf<TailscaleStatus?>(null)
        val startedConfigs = mutableListOf<SshBootstrapConfig>()

        composeRule.setContent {
            AgentsTermTheme {
                ConnectScreen(
                    state =
                        ConnectScreenState(
                            initialConfig = ConnectionConfig("", 7501, ""),
                            sshProfile =
                                SshProfile(
                                    host = "100.71.219.26",
                                    username = "ned",
                                    authMethod = SshAuthMethod.TAILSCALE_SSH,
                                ),
                        ),
                    actions =
                        ConnectScreenActions(
                            onStartSshBootstrap = { startedConfigs += it },
                        ),
                    tailscaleStatus = tailscaleStatus,
                )
            }
        }

        // Before Tailscale detection settles (null), silent TOFU must fail closed.
        composeRule.onNodeWithTag("ssh_bootstrap_button").performScrollTo().performClick()
        assertEquals(1, startedConfigs.size)
        assertFalse(
            "Unsettled null TailscaleStatus must set isTailscaleVpnActive=false",
            startedConfigs.last().isTailscaleVpnActive,
        )

        // Once TailscaleStatus.Active is confirmed, isTailscaleVpnActive becomes true.
        tailscaleStatus = TailscaleStatus.Active("100.80.14.113")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ssh_bootstrap_button").performScrollTo().performClick()
        assertEquals(2, startedConfigs.size)
        assertTrue(startedConfigs.last().isTailscaleVpnActive)
    }

    private fun editableTextOf(tag: String): String =
        composeRule
            .onNodeWithTag(tag)
            .fetchSemanticsNode()
            .config
            .getOrNull(SemanticsProperties.EditableText)
            ?.text
            .orEmpty()

    private fun waitUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            composeRule.waitForIdle()
            if (condition()) return
            Thread.sleep(20)
        }
        assertTrue("Condition not met within ${timeoutMs}ms", condition())
    }
}
