package com.appevol.agentsterm.pbt

import android.content.Context
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import com.appevol.agentsterm.connect.BootstrapPhase
import com.appevol.agentsterm.connect.SshAuthMethod
import com.appevol.agentsterm.connect.SshBootstrapClient
import com.appevol.agentsterm.connect.SshBootstrapConfig
import com.appevol.agentsterm.connect.SshBootstrapController
import com.appevol.agentsterm.connect.SshBootstrapResult
import com.appevol.agentsterm.connect.cleanHost
import com.appevol.agentsterm.connect.isTailscaleHost
import com.appevol.agentsterm.connect.shouldAllowSilentTofu
import com.appevol.agentsterm.data.debug.DebugRecorder
import com.appevol.agentsterm.storage.SettingsStore
import com.appevol.agentsterm.sync.AgentsTermApiClient
import com.appevol.agentsterm.sync.AgentsTermRepository
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Stateful model-based property tests for SSH host-key verification, Tailscale host classification,
 * TOCTOU-resistant fingerprint pinning, and secret hygiene (#215, #346 Track 1).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SshSecurityPbtTest {

    private lateinit var context: Context

    private data class HostSpec(
        val canonicalHost: String,
        val isTailscale: Boolean,
        val variants: List<String>,
    )

    private sealed interface HostKeyAction {
        data class Connect(
            val hostIdx: Int,
            val variantIdx: Int,
            val port: Int,
            val presentedKeyIdx: Int,
            val vpnActive: Boolean,
        ) : HostKeyAction

        data class ConnectApproved(
            val hostIdx: Int,
            val variantIdx: Int,
            val port: Int,
            val approvedKeyIdx: Int,
            val presentedKeyIdx: Int,
            val vpnActive: Boolean,
        ) : HostKeyAction

        data class SeedLegacyMixedCase(
            val hostIdx: Int,
            val variantIdx: Int,
            val port: Int,
            val keyIdx: Int,
        ) : HostKeyAction

        data class ClearHost(
            val hostIdx: Int,
            val variantIdx: Int,
            val port: Int,
        ) : HostKeyAction
    }

    private sealed interface ControllerAction {
        data class StartConnect(
            val hostIdx: Int,
            val variantIdx: Int,
            val port: Int,
            val serverKeyIdx: Int,
            val vpnActive: Boolean,
        ) : ControllerAction

        data class ConfirmUnknown(
            val hostIdx: Int,
            val variantIdx: Int,
            val port: Int,
            val retryServerKeyIdx: Int,
            val vpnActive: Boolean,
        ) : ControllerAction

        data class TrustMismatchAndRetry(
            val hostIdx: Int,
            val variantIdx: Int,
            val port: Int,
            val retryServerKeyIdx: Int,
            val vpnActive: Boolean,
        ) : ControllerAction

        data object DismissPending : ControllerAction
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        clearAllPrefs()
    }

    private fun clearAllPrefs() {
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
    }

    @Test
    fun sshHostKeyStateMachineEnforcesTofuPinningAndCaseInsensitiveKnownHosts() {
        val keyMaterial = List(6) { idx -> "ssh-ed25519-key-material-$idx".toByteArray() }
        val tmpClient = SshBootstrapClient(SettingsStore(context))
        val fingerprints = keyMaterial.map { tmpClient.computeSha256Fingerprint(it) }
        val pemPrivateKey = generateTestPemKey()

        forAll(
            name = "ssh_host_key_state_machine",
            config = PropertyConfig(iterations = 120, baseSeed = 0x5353_4850_4201L),
            generate = ::generateHostKeyActions,
            shrink = { actions, isFailing ->
                shrinkList(actions, maxSteps = 200, isFailing = isFailing)
            },
            check = { actions ->
                verifyHostKeyStateMachine(actions, keyMaterial, fingerprints, pemPrivateKey)
            },
        )
    }

    @Test
    fun tailscaleHostClassificationMatchesExactRfcRangesAndRejectsLookalikes() {
        forAll(
            name = "tailscale_host_classification",
            config = PropertyConfig(iterations = 400, baseSeed = 0x5353_4850_4202L),
            generate = ::generateTailscaleClassificationCase,
            check = { (host, expectedTailscale, vpnActive) ->
                assertEquals(
                    "isTailscaleHost('$host') mismatch",
                    expectedTailscale,
                    isTailscaleHost(host),
                )
                assertEquals(
                    "shouldAllowSilentTofu('$host', vpn=$vpnActive) mismatch",
                    expectedTailscale && vpnActive,
                    shouldAllowSilentTofu(host, vpnActive),
                )
            },
        )
    }

    @Test
    fun sshBootstrapControllerNeverCrossAppliesFingerprintsOrClobbersStoredKeys() = runTest {
        val keyMaterial = List(5) { idx -> "controller-key-$idx".toByteArray() }
        val tmpClient = SshBootstrapClient(SettingsStore(context))
        val fingerprints = keyMaterial.map { tmpClient.computeSha256Fingerprint(it) }

        forAllSuspend(
            name = "ssh_bootstrap_controller_pinning_state_machine",
            config = PropertyConfig(iterations = 80, baseSeed = 0x5353_4850_4203L),
            generate = ::generateControllerActions,
            shrink = { actions, isFailing ->
                shrinkListSuspend(actions, maxSteps = 150, isFailing = isFailing)
            },
            check = { actions -> verifyControllerSequence(actions, keyMaterial, fingerprints) },
        )
    }

    @Test
    fun sshSecretsNeverLeakInToStringPrefsOrAfterBufferWipe() {
        forAll(
            name = "ssh_secret_hygiene",
            config = PropertyConfig(iterations = 150, baseSeed = 0x5353_4850_4204L),
            generate = { rng ->
                Triple(
                    "pw-${rng.nextAsciiWord(6, 16)}",
                    "-----BEGIN OPENSSH PRIVATE KEY-----\n${rng.nextAsciiWord(16, 32)}\n-----END OPENSSH PRIVATE KEY-----",
                    "pass-${rng.nextAsciiWord(6, 16)}",
                )
            },
            check = { (password, privateKey, passphrase) ->
                val cfg =
                    SshBootstrapConfig(
                        host = "192.168.1.50",
                        username = "ubuntu",
                        authMethod = SshAuthMethod.PRIVATE_KEY,
                        password = password,
                        privateKey = privateKey,
                        passphrase = passphrase,
                    )
                val rendered = cfg.toString()
                assertFalse("toString leaked password", rendered.contains(password))
                assertFalse("toString leaked privateKey", rendered.contains(privateKey))
                assertFalse("toString leaked passphrase", rendered.contains(passphrase))

                val secrets = SshBootstrapClient.SecretBuffers()
                val pwBuf = secrets.track(password.toByteArray(Charsets.UTF_8))
                val keyBuf = secrets.track(privateKey.toByteArray(Charsets.UTF_8))
                val passBuf = secrets.track(passphrase.toByteArray(Charsets.UTF_8))
                secrets.wipe()
                assertTrue(pwBuf.all { it == 0.toByte() })
                assertTrue(keyBuf.all { it == 0.toByte() })
                assertTrue(passBuf.all { it == 0.toByte() })
            },
        )
    }

    private class HostKeyModelEnv(
        val settings: SettingsStore,
        val client: SshBootstrapClient,
        val prefs: android.content.SharedPreferences,
        val keyMaterial: List<ByteArray>,
        val fingerprints: List<String>,
        val pemPrivateKey: String,
        val model: LinkedHashMap<Pair<String, Int>, String> = LinkedHashMap(),
    )

    private class ControllerModelEnv(
        val settings: SettingsStore,
        val controller: SshBootstrapController,
        val testScope: TestScope,
        val fingerprints: List<String>,
        val recordedApprovedFps: MutableList<Pair<String, String?>>,
        var nextServerKeyIdx: Int = 0,
    )

    private fun verifyHostKeyStateMachine(
        actions: List<HostKeyAction>,
        keyMaterial: List<ByteArray>,
        fingerprints: List<String>,
        pemPrivateKey: String,
    ) {
        clearAllPrefs()
        val settings = SettingsStore(context)
        val env =
            HostKeyModelEnv(
                settings = settings,
                client = SshBootstrapClient(settings),
                prefs =
                    context.getSharedPreferences(SettingsStore.PREFS_NAME, Context.MODE_PRIVATE),
                keyMaterial = keyMaterial,
                fingerprints = fingerprints,
                pemPrivateKey = pemPrivateKey,
            )

        for (action in actions) {
            applyHostKeyAction(env, action)
            assertKnownHostsMatchesModel(env.settings, env.model)
        }
    }

    private fun applyHostKeyAction(env: HostKeyModelEnv, action: HostKeyAction) {
        when (action) {
            is HostKeyAction.Connect -> applyHostKeyConnect(env, action)
            is HostKeyAction.ConnectApproved -> applyHostKeyConnectApproved(env, action)
            is HostKeyAction.SeedLegacyMixedCase -> applySeedLegacyMixedCase(env, action)
            is HostKeyAction.ClearHost -> {
                val spec = HOST_POOL[action.hostIdx]
                val rawHost = spec.variants[action.variantIdx % spec.variants.size]
                env.settings.clearTrustedHostFingerprint(rawHost, action.port)
                env.model.remove(spec.canonicalHost to action.port)
            }
        }
    }

    private fun applyHostKeyConnect(env: HostKeyModelEnv, action: HostKeyAction.Connect) {
        val spec = HOST_POOL[action.hostIdx]
        val rawHost = spec.variants[action.variantIdx % spec.variants.size]
        val cleanedHost = cleanHost(rawHost)
        val canonicalKey = spec.canonicalHost to action.port
        val expectedStored = env.model[canonicalKey]
        val presentedFp = env.fingerprints[action.presentedKeyIdx]

        val config =
            SshBootstrapConfig(
                host = rawHost,
                sshPort = action.port,
                username = "tester",
                authMethod = SshAuthMethod.PRIVATE_KEY,
                privateKey = env.pemPrivateKey,
                isTailscaleVpnActive = action.vpnActive,
            )
        val probeHostKeyOnly =
            config.approvedHostFingerprint == null &&
                env.settings.getTrustedHostFingerprint(cleanedHost, config.sshPort) == null &&
                !shouldAllowSilentTofu(cleanedHost, config.isTailscaleVpnActive)

        val jsch = JSch()
        val tracker = SshBootstrapClient.HostKeyTracker()
        val secrets = SshBootstrapClient.SecretBuffers()
        env.client.configureJsch(
            jsch = jsch,
            host = cleanedHost,
            config = config,
            probeHostKeyOnly = probeHostKeyOnly,
            tracker = tracker,
            secrets = secrets,
            onHostFingerprint = {},
            onLog = {},
        )

        if (expectedStored == null && !(spec.isTailscale && action.vpnActive)) {
            assertTrue(
                "Unknown non-Tailscale or VPN-off connect must probe only without credentials",
                probeHostKeyOnly,
            )
            assertTrue(
                "Probe-only connect must NOT load SSH private key into JSch",
                jsch.identityNames.isEmpty(),
            )
        }

        val rc = jsch.hostKeyRepository.check(cleanedHost, env.keyMaterial[action.presentedKeyIdx])
        secrets.wipe()
        jsch.removeAllIdentity()

        verifyConnectOutcome(
            rc = rc,
            tracker = tracker,
            expectedStored = expectedStored,
            presentedFp = presentedFp,
            allowSilentTofu = spec.isTailscale && action.vpnActive,
            canonicalKey = canonicalKey,
            model = env.model,
        )
    }

    private fun verifyConnectOutcome(
        rc: Int,
        tracker: SshBootstrapClient.HostKeyTracker,
        expectedStored: String?,
        presentedFp: String,
        allowSilentTofu: Boolean,
        canonicalKey: Pair<String, Int>,
        model: MutableMap<Pair<String, Int>, String>,
    ) {
        when {
            expectedStored == null && allowSilentTofu -> {
                assertEquals(HostKeyRepository.OK, rc)
                assertNull(tracker.unknownHostKey)
                assertNull(tracker.mismatch)
                model[canonicalKey] = presentedFp
            }
            expectedStored == null -> {
                assertEquals(HostKeyRepository.NOT_INCLUDED, rc)
                assertNotNull(tracker.unknownHostKey)
                assertEquals(presentedFp, tracker.unknownHostKey!!.fingerprint)
                assertNull(tracker.mismatch)
            }
            expectedStored == presentedFp -> {
                assertEquals(HostKeyRepository.OK, rc)
                assertNull(tracker.unknownHostKey)
                assertNull(tracker.mismatch)
            }
            else -> {
                assertEquals(HostKeyRepository.CHANGED, rc)
                assertNotNull(tracker.mismatch)
                assertEquals(expectedStored, tracker.mismatch!!.expectedFingerprint)
                assertEquals(presentedFp, tracker.mismatch!!.receivedFingerprint)
            }
        }
    }

    private fun applyHostKeyConnectApproved(
        env: HostKeyModelEnv,
        action: HostKeyAction.ConnectApproved,
    ) {
        val spec = HOST_POOL[action.hostIdx]
        val rawHost = spec.variants[action.variantIdx % spec.variants.size]
        val cleanedHost = cleanHost(rawHost)
        val canonicalKey = spec.canonicalHost to action.port
        val approvedFp = env.fingerprints[action.approvedKeyIdx]
        val presentedFp = env.fingerprints[action.presentedKeyIdx]

        val config =
            SshBootstrapConfig(
                host = rawHost,
                sshPort = action.port,
                username = "tester",
                approvedHostFingerprint = approvedFp,
                isTailscaleVpnActive = action.vpnActive,
            )
        val tracker = SshBootstrapClient.HostKeyTracker()
        val repo =
            env.client.createHostKeyRepository(
                host = cleanedHost,
                config = config,
                tracker = tracker,
                onHostFingerprint = {},
                onLog = {},
            )
        val rc = repo.check(cleanedHost, env.keyMaterial[action.presentedKeyIdx])
        if (presentedFp == approvedFp) {
            assertEquals(HostKeyRepository.OK, rc)
            assertNull(tracker.mismatch)
            assertNull(tracker.unknownHostKey)
            env.model[canonicalKey] = approvedFp
        } else {
            assertEquals(HostKeyRepository.CHANGED, rc)
            assertNotNull(tracker.mismatch)
            assertEquals(approvedFp, tracker.mismatch!!.expectedFingerprint)
            assertEquals(presentedFp, tracker.mismatch!!.receivedFingerprint)
        }
    }

    private fun applySeedLegacyMixedCase(
        env: HostKeyModelEnv,
        action: HostKeyAction.SeedLegacyMixedCase,
    ) {
        val spec = HOST_POOL[action.hostIdx]
        val canonicalKey = spec.canonicalHost to action.port
        if (canonicalKey in env.model) return
        val legacyHost = spec.variants[action.variantIdx % spec.variants.size]
        val fp = env.fingerprints[action.keyIdx]
        env.prefs.edit(commit = true) {
            putString("ssh_host_fp_${cleanHost(legacyHost)}:${action.port}", fp)
        }
        env.model[canonicalKey] = fp
    }

    private fun assertKnownHostsMatchesModel(
        settings: SettingsStore,
        model: Map<Pair<String, Int>, String>,
    ) {
        for (spec in HOST_POOL) {
            for (port in PORT_POOL) {
                val expected = model[spec.canonicalHost to port]
                for (variant in spec.variants) {
                    assertEquals(
                        "Known-hosts mismatch for variant='$variant' port=$port",
                        expected,
                        settings.getTrustedHostFingerprint(variant, port),
                    )
                }
            }
        }
    }

    private suspend fun verifyControllerSequence(
        actions: List<ControllerAction>,
        keyMaterial: List<ByteArray>,
        fingerprints: List<String>,
    ) {
        clearAllPrefs()
        val settings = SettingsStore(context)
        val dispatcher = StandardTestDispatcher()
        val testScope = TestScope(dispatcher)
        val repo = AgentsTermRepository(AgentsTermApiClient(), settings, ioDispatcher = dispatcher)
        val recordedApprovedFps = mutableListOf<Pair<String, String?>>()
        lateinit var env: ControllerModelEnv

        val fakeClient =
            object : SshBootstrapClient(settings) {
                override suspend fun bootstrapVm(
                    config: SshBootstrapConfig,
                    onPhase: (BootstrapPhase) -> Unit,
                    onHostFingerprint: (String) -> Unit,
                    onLog: (String) -> Unit,
                ): SshBootstrapResult {
                    val cleanedHost = cleanHost(config.host)
                    recordedApprovedFps += cleanedHost to config.approvedHostFingerprint
                    val tracker = HostKeyTracker()
                    val hkRepo =
                        createHostKeyRepository(
                            host = cleanedHost,
                            config = config,
                            tracker = tracker,
                            onHostFingerprint = onHostFingerprint,
                            onLog = onLog,
                        )
                    val rc = hkRepo.check(cleanedHost, keyMaterial[env.nextServerKeyIdx])
                    if (rc != HostKeyRepository.OK) {
                        throw tracker.unknownHostKey
                            ?: tracker.mismatch
                            ?: IOException("Rejected with code $rc")
                    }
                    throw IOException("post-auth-simulated-stop")
                }
            }

        val controller =
            SshBootstrapController(
                settings = settings,
                repo = repo,
                sshClient = fakeClient,
                debugRecorder = DebugRecorder(),
                scope = testScope,
                onBeforeConnect = {},
                onBootstrapConnected = {},
            )
        env =
            ControllerModelEnv(
                settings = settings,
                controller = controller,
                testScope = testScope,
                fingerprints = fingerprints,
                recordedApprovedFps = recordedApprovedFps,
            )

        for (action in actions) {
            applyControllerAction(env, action)
            assertNoSshPasswordPersisted()
        }
    }

    private fun applyControllerAction(env: ControllerModelEnv, action: ControllerAction) {
        when (action) {
            is ControllerAction.StartConnect -> applyControllerStart(env, action)
            is ControllerAction.ConfirmUnknown -> applyControllerConfirmUnknown(env, action)
            is ControllerAction.TrustMismatchAndRetry -> applyControllerTrustMismatch(env, action)
            ControllerAction.DismissPending -> {
                env.controller.dismissUnknownHostKeyConfirmation()
                assertNull(env.controller.bootstrapState.value.pendingHostKeyConfirmation)
            }
        }
    }

    private fun applyControllerStart(
        env: ControllerModelEnv,
        action: ControllerAction.StartConnect,
    ) {
        val spec = HOST_POOL[action.hostIdx]
        val rawHost = spec.variants[action.variantIdx % spec.variants.size]
        env.nextServerKeyIdx = action.serverKeyIdx
        env.controller.start(
            SshBootstrapConfig(
                host = rawHost,
                sshPort = action.port,
                username = "tester",
                authMethod = SshAuthMethod.PASSWORD,
                password = "secret-password-never-saved",
                isTailscaleVpnActive = action.vpnActive,
            ),
        )
        env.testScope.advanceUntilIdle()
    }

    private fun applyControllerConfirmUnknown(
        env: ControllerModelEnv,
        action: ControllerAction.ConfirmUnknown,
    ) {
        val pendingBefore = env.controller.bootstrapState.value.pendingHostKeyConfirmation
        val spec = HOST_POOL[action.hostIdx]
        val rawHost = spec.variants[action.variantIdx % spec.variants.size]
        val cleaned = cleanHost(rawHost)
        val storedBefore = env.settings.getTrustedHostFingerprint(cleaned, action.port)
        val shouldPin =
            pendingBefore != null &&
                cleanHost(pendingBefore.host).equals(cleaned, ignoreCase = true) &&
                pendingBefore.port == action.port

        env.nextServerKeyIdx = action.retryServerKeyIdx
        val prevCount = env.recordedApprovedFps.size
        env.controller.confirmUnknownHostKeyAndConnect(
            SshBootstrapConfig(
                host = rawHost,
                sshPort = action.port,
                username = "tester",
                authMethod = SshAuthMethod.PASSWORD,
                password = "secret-password-never-saved",
                isTailscaleVpnActive = action.vpnActive,
            ),
        )
        env.testScope.advanceUntilIdle()
        assertEquals(prevCount + 1, env.recordedApprovedFps.size)
        val passedApproved = env.recordedApprovedFps.last().second
        if (!shouldPin) {
            assertNull(
                "Pending fingerprint must not cross-apply to a different host/port",
                passedApproved,
            )
            return
        }
        assertEquals(pendingBefore.fingerprint, passedApproved)
        assertPinnedRetryOutcome(
            env = env,
            cleanedHost = cleaned,
            port = action.port,
            expectedApprovedFp = pendingBefore.fingerprint,
            retryServerKeyIdx = action.retryServerKeyIdx,
            storedBefore = storedBefore,
        )
    }

    private fun applyControllerTrustMismatch(
        env: ControllerModelEnv,
        action: ControllerAction.TrustMismatchAndRetry,
    ) {
        val mismatchBefore = env.controller.bootstrapState.value.hostKeyMismatch
        val spec = HOST_POOL[action.hostIdx]
        val rawHost = spec.variants[action.variantIdx % spec.variants.size]
        val cleaned = cleanHost(rawHost)
        val storedBefore = env.settings.getTrustedHostFingerprint(cleaned, action.port)
        val shouldPin =
            mismatchBefore != null &&
                cleanHost(mismatchBefore.host).equals(cleaned, ignoreCase = true) &&
                mismatchBefore.port == action.port

        env.nextServerKeyIdx = action.retryServerKeyIdx
        val prevCount = env.recordedApprovedFps.size
        env.controller.trustChangedHostKeyAndRetry(
            SshBootstrapConfig(
                host = rawHost,
                sshPort = action.port,
                username = "tester",
                isTailscaleVpnActive = action.vpnActive,
            ),
        )
        env.testScope.advanceUntilIdle()
        assertEquals(prevCount + 1, env.recordedApprovedFps.size)
        val passedApproved = env.recordedApprovedFps.last().second
        if (!shouldPin) {
            assertNull(
                "Mismatch fingerprint must not cross-apply to a different host/port",
                passedApproved,
            )
            return
        }
        assertEquals(mismatchBefore.receivedFingerprint, passedApproved)
        assertPinnedRetryOutcome(
            env = env,
            cleanedHost = cleaned,
            port = action.port,
            expectedApprovedFp = mismatchBefore.receivedFingerprint,
            retryServerKeyIdx = action.retryServerKeyIdx,
            storedBefore = storedBefore,
        )
    }

    private fun assertPinnedRetryOutcome(
        env: ControllerModelEnv,
        cleanedHost: String,
        port: Int,
        expectedApprovedFp: String,
        retryServerKeyIdx: Int,
        storedBefore: String?,
    ) {
        if (env.fingerprints[retryServerKeyIdx] != expectedApprovedFp) {
            assertEquals(BootstrapPhase.ERROR, env.controller.bootstrapState.value.phase)
            assertTrue(env.controller.bootstrapState.value.isHostKeyMismatch)
            assertEquals(storedBefore, env.settings.getTrustedHostFingerprint(cleanedHost, port))
        } else {
            assertEquals(
                expectedApprovedFp,
                env.settings.getTrustedHostFingerprint(cleanedHost, port),
            )
        }
    }

    private fun assertNoSshPasswordPersisted() {
        for (prefsName in listOf(SettingsStore.PREFS_NAME, SettingsStore.LOCAL_PREFS_NAME)) {
            val allValues = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).all.values
            assertFalse(
                "SSH password leaked into $prefsName",
                allValues.any { it.toString().contains("secret-password-never-saved") },
            )
        }
    }

    private fun generateHostKeyActions(rng: PbtRng): List<HostKeyAction> {
        val count = rng.nextInt(5, 25)
        return List(count) {
            rng.weighted(
                listOf(
                    45 to
                        {
                            HostKeyAction.Connect(
                                hostIdx = rng.nextInt(HOST_POOL.size),
                                variantIdx = rng.nextInt(8),
                                port = rng.pick(PORT_POOL),
                                presentedKeyIdx = rng.nextInt(6),
                                vpnActive = rng.nextBoolean(),
                            )
                        },
                    30 to
                        {
                            HostKeyAction.ConnectApproved(
                                hostIdx = rng.nextInt(HOST_POOL.size),
                                variantIdx = rng.nextInt(8),
                                port = rng.pick(PORT_POOL),
                                approvedKeyIdx = rng.nextInt(6),
                                presentedKeyIdx = rng.nextInt(6),
                                vpnActive = rng.nextBoolean(),
                            )
                        },
                    12 to
                        {
                            HostKeyAction.SeedLegacyMixedCase(
                                hostIdx = rng.nextInt(HOST_POOL.size),
                                variantIdx = rng.nextInt(8),
                                port = rng.pick(PORT_POOL),
                                keyIdx = rng.nextInt(6),
                            )
                        },
                    13 to
                        {
                            HostKeyAction.ClearHost(
                                hostIdx = rng.nextInt(HOST_POOL.size),
                                variantIdx = rng.nextInt(8),
                                port = rng.pick(PORT_POOL),
                            )
                        },
                ),
            )
        }
    }

    private fun generateControllerActions(rng: PbtRng): List<ControllerAction> {
        val count = rng.nextInt(4, 16)
        return List(count) {
            rng.weighted(
                listOf(
                    40 to
                        {
                            ControllerAction.StartConnect(
                                hostIdx = rng.nextInt(HOST_POOL.size),
                                variantIdx = rng.nextInt(8),
                                port = rng.pick(PORT_POOL),
                                serverKeyIdx = rng.nextInt(5),
                                vpnActive = rng.nextBoolean(),
                            )
                        },
                    25 to
                        {
                            ControllerAction.ConfirmUnknown(
                                hostIdx = rng.nextInt(HOST_POOL.size),
                                variantIdx = rng.nextInt(8),
                                port = rng.pick(PORT_POOL),
                                retryServerKeyIdx = rng.nextInt(5),
                                vpnActive = rng.nextBoolean(),
                            )
                        },
                    25 to
                        {
                            ControllerAction.TrustMismatchAndRetry(
                                hostIdx = rng.nextInt(HOST_POOL.size),
                                variantIdx = rng.nextInt(8),
                                port = rng.pick(PORT_POOL),
                                retryServerKeyIdx = rng.nextInt(5),
                                vpnActive = rng.nextBoolean(),
                            )
                        },
                    10 to { ControllerAction.DismissPending },
                ),
            )
        }
    }

    private fun generateTailscaleClassificationCase(rng: PbtRng): Triple<String, Boolean, Boolean> {
        val vpnActive = rng.nextBoolean()
        return when (rng.nextInt(8)) {
            // Tailscale CGNAT 100.64.0.0/10
            0 -> {
                val b = rng.nextInt(64, 128)
                val host = "100.$b.${rng.nextInt(256)}.${rng.nextInt(256)}"
                Triple(host, true, vpnActive)
            }
            // Non-Tailscale 100.x.y.z (outside 64..127)
            1 -> {
                val b = if (rng.nextBoolean()) rng.nextInt(0, 64) else rng.nextInt(128, 256)
                val host = "100.$b.${rng.nextInt(256)}.${rng.nextInt(256)}"
                Triple(host, false, vpnActive)
            }
            // Tailscale IPv6 fd7a:115c:a1e0::/48
            2 -> {
                val tail = rng.nextInt(1, 0xFFFF).toString(16)
                val raw =
                    if (rng.nextBoolean()) "[FD7A:115C:A1E0::$tail]" else "fd7a:115c:a1e0::$tail"
                Triple(raw, true, vpnActive)
            }
            // Non-Tailscale IPv6
            3 -> {
                val raw =
                    rng.pick(
                        listOf(
                            "fd7a:115c:a1e1::1",
                            "fd7a:115c:a1df::1",
                            "fc00::1",
                            "fe80::1",
                            "::1",
                            "2001:db8::1",
                        ),
                    )
                Triple(raw, false, vpnActive)
            }
            // Valid MagicDNS *.ts.net with mixed case, whitespace, optional trailing dot
            4 -> {
                val label = "vm${rng.nextAsciiWord(1, 6).replace('_', '-')}0"
                val tailnet = "tail${rng.nextInt(1000, 9999)}"
                val suffix = if (rng.nextBoolean()) ".TS.NET." else ".ts.net"
                val host = "  $label.$tailnet$suffix  "
                Triple(host, true, vpnActive)
            }
            // Adversarial MagicDNS lookalikes (must be rejected!)
            5 -> {
                val host =
                    rng.pick(
                        listOf(
                            "ts.net",
                            ".ts.net",
                            "..ts.net",
                            "vm..ts.net",
                            "evil-ts.net",
                            "evil.ts.net.attacker.com",
                            "192.168.1.1:22.ts.net",
                            "user@vm.ts.net",
                            "vm/path.ts.net",
                            "vm host.ts.net",
                            "-bad.ts.net",
                            "bad-.ts.net",
                        ),
                    )
                Triple(host, false, vpnActive)
            }
            // Public / LAN / loopback IPv4
            6 -> {
                val a = rng.pick(listOf(10, 127, 172, 192, 8, 1))
                val host = "$a.${rng.nextInt(256)}.${rng.nextInt(256)}.${rng.nextInt(256)}"
                Triple(host, false, vpnActive)
            }
            // Non-canonical octal / empty / plain hostname
            else -> {
                val host =
                    rng.pick(
                        listOf(
                            "",
                            "   ",
                            "0100.64.0.1",
                            "100.064.0.1",
                            "100.64.0.1.",
                            "localhost",
                            "dev-vm",
                            "example.com",
                        ),
                    )
                Triple(host, false, vpnActive)
            }
        }
    }

    private fun generateTestPemKey(): String {
        val keyPair = KeyPair.genKeyPair(JSch(), KeyPair.RSA, 2048)
        val out = ByteArrayOutputStream()
        keyPair.writePrivateKey(out)
        keyPair.dispose()
        return out.toString(Charsets.UTF_8.name())
    }

    private companion object {
        val PORT_POOL = listOf(22, 2222)

        val HOST_POOL =
            listOf(
                HostSpec(
                    canonicalHost = "dev-vm.tail1234.ts.net",
                    isTailscale = true,
                    variants =
                        listOf(
                            "dev-vm.tail1234.ts.net",
                            "DEV-VM.TAIL1234.TS.NET",
                            "  Dev-VM.Tail1234.ts.net  ",
                            "http://Dev-VM.Tail1234.TS.NET/",
                            "HTTPS://Dev-VM.Tail1234.TS.NET/",
                        ),
                ),
                HostSpec(
                    canonicalHost = "100.71.219.26",
                    isTailscale = true,
                    variants =
                        listOf(
                            "100.71.219.26",
                            "  100.71.219.26  ",
                            "http://100.71.219.26/",
                        ),
                ),
                HostSpec(
                    canonicalHost = "fd7a:115c:a1e0::1a2b",
                    isTailscale = true,
                    variants =
                        listOf(
                            "fd7a:115c:a1e0::1a2b",
                            "FD7A:115C:A1E0::1A2B",
                            "  Fd7a:115c:a1e0::1A2b ",
                        ),
                ),
                HostSpec(
                    canonicalHost = "192.168.1.50",
                    isTailscale = false,
                    variants =
                        listOf(
                            "192.168.1.50",
                            "  192.168.1.50  ",
                            "http://192.168.1.50/",
                        ),
                ),
                HostSpec(
                    canonicalHost = "bastion.example.com",
                    isTailscale = false,
                    variants =
                        listOf(
                            "bastion.example.com",
                            "BASTION.EXAMPLE.COM",
                            "  Bastion.Example.Com ",
                            "https://Bastion.Example.Com/",
                        ),
                ),
            )
    }
}
