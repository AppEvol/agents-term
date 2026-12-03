package com.appevol.agentsterm.ui

import com.appevol.agentsterm.data.AgentsTermRepository
import com.appevol.agentsterm.data.BootstrapPhase
import com.appevol.agentsterm.data.BootstrapUiState
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.DebugRecorder
import com.appevol.agentsterm.data.HostKeyMismatchException
import com.appevol.agentsterm.data.PendingHostKeyConfirmation
import com.appevol.agentsterm.data.PendingHostKeyMismatch
import com.appevol.agentsterm.data.SettingsStore
import com.appevol.agentsterm.data.SshBootstrapClient
import com.appevol.agentsterm.data.SshBootstrapConfig
import com.appevol.agentsterm.data.SshBootstrapResult
import com.appevol.agentsterm.data.SshProfile
import com.appevol.agentsterm.data.UnknownHostKeyException
import com.appevol.agentsterm.data.cleanHost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Coordinates SSH VM bootstrap, host-key verification prompts, pinned fingerprint retries, and
 * post-bootstrap daemon pairing. Never persists or retains SSH passwords or private keys.
 */
class SshBootstrapController(
    private val settings: SettingsStore,
    private val repo: AgentsTermRepository,
    internal var sshClient: SshBootstrapClient,
    private val debugRecorder: DebugRecorder,
    private val scope: CoroutineScope,
    private val onBeforeConnect: (ConnectionConfig) -> Unit,
    private val onBootstrapConnected: () -> Unit,
) {
    private val _sshProfile = MutableStateFlow(settings.loadSshProfile())
    val sshProfile: StateFlow<SshProfile> = _sshProfile.asStateFlow()

    private val _bootstrapState = MutableStateFlow(BootstrapUiState())
    val bootstrapState: StateFlow<BootstrapUiState> = _bootstrapState.asStateFlow()

    private var bootstrapJob: Job? = null

    fun refreshProfile() {
        _sshProfile.value = settings.loadSshProfile()
        if (!_bootstrapState.value.isRunning) {
            _bootstrapState.value = BootstrapUiState()
        }
    }

    fun resetIfIdle() {
        cancel()
        _bootstrapState.value = BootstrapUiState()
    }

    fun start(config: SshBootstrapConfig) {
        bootstrapJob?.cancel()
        val nonSecretProfile =
            SshProfile(
                host = config.host.trim(),
                sshPort = config.sshPort,
                username = config.username.trim(),
                authMethod = config.authMethod,
                daemonPort = config.daemonPort,
                isBootstrapped = settings.isHostBootstrapped(config.host),
            )
        settings.saveSshProfile(nonSecretProfile)
        _sshProfile.value = nonSecretProfile

        _bootstrapState.value =
            BootstrapUiState(
                phase = BootstrapPhase.CONNECTING_SSH,
                logs = emptyList(),
            )

        bootstrapJob = scope.launch { runBootstrap(config) }
    }

    fun cancel() {
        bootstrapJob?.cancel()
        bootstrapJob = null
        _bootstrapState.update {
            it.copy(
                phase = BootstrapPhase.IDLE,
                pendingHostKeyConfirmation = null,
            )
        }
    }

    fun confirmUnknownHostKeyAndConnect(config: SshBootstrapConfig) {
        val pending = _bootstrapState.value.pendingHostKeyConfirmation
        val approved = pending?.takeIf { matchesHostAndPort(it.host, it.port, config) }?.fingerprint
        start(if (approved != null) config.copy(approvedHostFingerprint = approved) else config)
    }

    fun dismissUnknownHostKeyConfirmation() {
        _bootstrapState.update {
            it.copy(
                phase = BootstrapPhase.IDLE,
                pendingHostKeyConfirmation = null,
            )
        }
    }

    fun trustChangedHostKeyAndRetry(config: SshBootstrapConfig) {
        val mismatch = _bootstrapState.value.hostKeyMismatch
        val approved =
            mismatch?.takeIf { matchesHostAndPort(it.host, it.port, config) }?.receivedFingerprint
        // Do not delete the existing stored key before reconnecting: pin the exact reviewed
        // fingerprint so a swapped key during retry is rejected and the prior key stays intact.
        start(if (approved != null) config.copy(approvedHostFingerprint = approved) else config)
    }

    private suspend fun runBootstrap(config: SshBootstrapConfig) {
        val result = runCatching {
            val sshResult =
                sshClient.bootstrapVm(
                    config = config,
                    onPhase = { phase -> _bootstrapState.update { it.copy(phase = phase) } },
                    onHostFingerprint = { fp ->
                        _bootstrapState.update { it.copy(hostFingerprint = fp) }
                    },
                    onLog = { line -> appendLog(line) },
                )
            verifyAndConnectDaemon(config.host, sshResult)
        }
        result.onFailure { err -> handleBootstrapFailure(err) }
    }

    private fun handleBootstrapFailure(err: Throwable) {
        when (err) {
            is CancellationException -> {
                appendLog("Bootstrap cancelled.")
                _bootstrapState.update {
                    it.copy(
                        phase = BootstrapPhase.IDLE,
                        errorMessage = null,
                        pendingHostKeyConfirmation = null,
                    )
                }
            }

            is UnknownHostKeyException -> {
                appendLog(
                    "Waiting to verify SSH host key for ${err.host}:${err.port}: ${err.fingerprint}",
                )
                _bootstrapState.update {
                    it.copy(
                        phase = BootstrapPhase.IDLE,
                        errorMessage = null,
                        isHostKeyMismatch = false,
                        hostKeyMismatch = null,
                        pendingHostKeyConfirmation =
                            PendingHostKeyConfirmation(
                                host = err.host,
                                port = err.port,
                                fingerprint = err.fingerprint,
                            ),
                    )
                }
            }

            is HostKeyMismatchException -> {
                _bootstrapState.update {
                    it.copy(
                        phase = BootstrapPhase.ERROR,
                        errorMessage = err.message,
                        isHostKeyMismatch = true,
                        hostKeyMismatch =
                            PendingHostKeyMismatch(
                                host = err.host,
                                port = err.port,
                                expectedFingerprint = err.expectedFingerprint,
                                receivedFingerprint = err.receivedFingerprint,
                            ),
                        pendingHostKeyConfirmation = null,
                    )
                }
            }

            else -> {
                _bootstrapState.update {
                    it.copy(
                        phase = BootstrapPhase.ERROR,
                        errorMessage = err.message ?: "SSH bootstrap failed",
                        isHostKeyMismatch = false,
                        hostKeyMismatch = null,
                        pendingHostKeyConfirmation = null,
                    )
                }
            }
        }
    }

    private suspend fun verifyAndConnectDaemon(host: String, result: SshBootstrapResult) {
        _bootstrapState.update {
            it.copy(
                phase = BootstrapPhase.VERIFYING_DAEMON,
                detectedPairingUri = result.rawPairingUri,
            )
        }

        // Retry connecting up to 3 times to give a newly started daemon a moment to bind.
        var connected = false
        var lastErr: String? = null
        onBeforeConnect(result.connectionConfig)
        for (attempt in 1..CONNECT_RETRY_ATTEMPTS) {
            val connRes = repo.testAndConnect(result.connectionConfig)
            if (connRes.isSuccess) {
                connected = true
                break
            }
            lastErr = connRes.exceptionOrNull()?.message
            if (attempt < CONNECT_RETRY_ATTEMPTS) {
                appendLog(
                    "Waiting for daemon on ${result.connectionConfig.host}:${result.connectionConfig.port} " +
                        "(attempt $attempt/$CONNECT_RETRY_ATTEMPTS)…",
                )
                delay(CONNECT_RETRY_DELAY_MS)
            }
        }

        if (connected) {
            settings.markHostBootstrapped(host)
            _sshProfile.value = settings.loadSshProfile()
            _bootstrapState.update {
                it.copy(
                    phase = BootstrapPhase.SUCCEEDED,
                    errorMessage = null,
                    isHostKeyMismatch = false,
                    hostKeyMismatch = null,
                    pendingHostKeyConfirmation = null,
                )
            }
            onBootstrapConnected()
        } else {
            _bootstrapState.update {
                it.copy(
                    phase = BootstrapPhase.ERROR,
                    errorMessage =
                        "VM bootstrap finished, but could not reach ${result.connectionConfig.httpBaseUrl()}: " +
                            "${lastErr ?: "connection refused"}. Verify Tailscale is active on your phone.",
                    isHostKeyMismatch = false,
                    hostKeyMismatch = null,
                    pendingHostKeyConfirmation = null,
                )
            }
        }
    }

    private fun appendLog(line: String) {
        debugRecorder.record("ssh", "bootstrap_log", line)
        _bootstrapState.update { cur ->
            cur.copy(logs = (cur.logs + line).takeLast(MAX_BOOTSTRAP_LOG_LINES))
        }
    }

    private fun matchesHostAndPort(host: String, port: Int, config: SshBootstrapConfig): Boolean =
        cleanHost(host).equals(cleanHost(config.host), ignoreCase = true) && port == config.sshPort

    companion object {
        private const val MAX_BOOTSTRAP_LOG_LINES = 400
        private const val CONNECT_RETRY_ATTEMPTS = 3
        private const val CONNECT_RETRY_DELAY_MS = 1_500L
    }
}
