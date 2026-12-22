package com.appevol.agentsterm.connect

import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.debug.DebugRecorder
import com.appevol.agentsterm.storage.SshPreferences
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.UserInfo
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.security.MessageDigest
import java.util.Arrays
import java.util.Properties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * Connects to a Tailscale VM over SSH to download, verify, and install the static Rust AgentsTerm
 * daemon binary, streaming live progress back to the mobile UI.
 */
open class SshBootstrapClient(
    private val settings: SshPreferences,
    private val debugRecorder: DebugRecorder? = null,
) {
    internal class HostKeyTracker {
        var observedFingerprint: String? = null
        var mismatch: HostKeyMismatchException? = null
        var unknownHostKey: UnknownHostKeyException? = null
    }

    internal class SecretBuffers {
        private val buffers = mutableListOf<ByteArray>()

        fun track(bytes: ByteArray): ByteArray {
            buffers.add(bytes)
            return bytes
        }

        fun wipe() {
            for (buf in buffers) {
                Arrays.fill(buf, 0.toByte())
            }
            buffers.clear()
        }
    }

    private data class RemoteCommandSpec(
        val command: String,
        val actionLabel: String,
    )

    private data class RemoteExecTarget(
        val host: String,
        val daemonPort: Int,
        val fingerprint: String,
    )

    private data class SshCallbacks(
        val onPhase: (BootstrapPhase) -> Unit,
        val onHostFingerprint: (String) -> Unit,
        val onLog: (String) -> Unit,
    )

    open suspend fun bootstrapVm(
        config: SshBootstrapConfig,
        onPhase: (BootstrapPhase) -> Unit,
        onHostFingerprint: (String) -> Unit,
        onLog: (String) -> Unit,
    ): SshBootstrapResult =
        executeRemoteDaemonCommand(
            config = config,
            spec =
                RemoteCommandSpec(
                    command = buildDaemonBootstrapCommand(daemonPort = config.daemonPort),
                    actionLabel = "Bootstrap",
                ),
            callbacks = SshCallbacks(onPhase, onHostFingerprint, onLog),
        )

    open suspend fun rollbackVmDaemon(
        config: SshBootstrapConfig,
        onPhase: (BootstrapPhase) -> Unit,
        onHostFingerprint: (String) -> Unit,
        onLog: (String) -> Unit,
    ): SshBootstrapResult =
        executeRemoteDaemonCommand(
            config = config,
            spec =
                RemoteCommandSpec(
                    command = buildDaemonRollbackCommand(daemonPort = config.daemonPort),
                    actionLabel = "Rollback",
                ),
            callbacks = SshCallbacks(onPhase, onHostFingerprint, onLog),
        )

    private suspend fun executeRemoteDaemonCommand(
        config: SshBootstrapConfig,
        spec: RemoteCommandSpec,
        callbacks: SshCallbacks,
    ): SshBootstrapResult =
        withContext(Dispatchers.IO) {
            val host = cleanHost(config.host)
            val username = config.username.trim()
            validateConfig(host, username, config)

            val probeHostKeyOnly =
                config.approvedHostFingerprint == null &&
                    settings.getTrustedHostFingerprint(host, config.sshPort) == null &&
                    !shouldAllowSilentTofu(host, config.isTailscaleVpnActive)

            callbacks.onPhase(BootstrapPhase.CONNECTING_SSH)
            logSshConnectStart(username, host, config, spec, probeHostKeyOnly, callbacks.onLog)

            val tracker = HostKeyTracker()
            val secrets = SecretBuffers()
            val jsch = JSch()
            var session: Session? = null
            var channel: ChannelExec? = null

            try {
                configureJsch(
                    jsch = jsch,
                    host = host,
                    config = config,
                    probeHostKeyOnly = probeHostKeyOnly,
                    tracker = tracker,
                    secrets = secrets,
                    onHostFingerprint = callbacks.onHostFingerprint,
                    onLog = callbacks.onLog,
                )
                session =
                    openSession(
                        jsch = jsch,
                        username = username,
                        host = host,
                        config = config,
                        probeHostKeyOnly = probeHostKeyOnly,
                        tracker = tracker,
                        secrets = secrets,
                    )
                val fingerprint =
                    tracker.observedFingerprint
                        ?: session.hostKey?.getFingerPrint(jsch)
                        ?: "unknown"

                callbacks.onPhase(BootstrapPhase.INSTALLING_DAEMON)
                val execResult =
                    runRemoteCommand(session, spec.command, callbacks.onLog) { channel = it }
                val target =
                    RemoteExecTarget(
                        host = host,
                        daemonPort = config.daemonPort,
                        fingerprint = fingerprint,
                    )
                interpretResult(target, execResult, spec, callbacks.onLog)
            } finally {
                runCatching { channel?.disconnect() }
                runCatching { session?.disconnect() }
                runCatching { session?.setPassword(null as ByteArray?) }
                runCatching { jsch.removeAllIdentity() }
                secrets.wipe()
            }
        }

    private fun logSshConnectStart(
        username: String,
        host: String,
        config: SshBootstrapConfig,
        spec: RemoteCommandSpec,
        probeHostKeyOnly: Boolean,
        onLog: (String) -> Unit,
    ) {
        debugRecorder?.record(
            "ssh",
            "ssh_connect_start",
            "Connecting to $username@$host:${config.sshPort} (auth=${config.authMethod.storageKey}, action=${spec.actionLabel}, probeOnly=$probeHostKeyOnly)",
        )
        onLog(
            if (probeHostKeyOnly) {
                "Inspecting SSH host key for $host:${config.sshPort} before authenticating…"
            } else {
                "Connecting to $username@$host:${config.sshPort} via SSH…"
            },
        )
    }

    private fun validateConfig(host: String, username: String, config: SshBootstrapConfig) {
        require(isValidHost(host)) { "Invalid Tailscale host or IP address" }
        require(isValidUsername(username)) { "Invalid SSH username" }
        require(config.sshPort in 1..65535) { "SSH port must be between 1 and 65535" }
        require(config.daemonPort in 1..65535) { "Daemon port must be between 1 and 65535" }
        if (config.authMethod == SshAuthMethod.PRIVATE_KEY) {
            require(config.privateKey.isNotBlank()) {
                "Paste an OpenSSH/PEM private key or switch to Tailscale SSH"
            }
        }
    }

    internal fun createHostKeyRepository(
        host: String,
        config: SshBootstrapConfig,
        tracker: HostKeyTracker,
        onHostFingerprint: (String) -> Unit,
        onLog: (String) -> Unit,
    ): HostKeyRepository =
        object : HostKeyRepository {
            override fun check(checkHost: String?, key: ByteArray?): Int {
                if (key == null) return HostKeyRepository.NOT_INCLUDED
                val fp = computeSha256Fingerprint(key)
                tracker.observedFingerprint = fp
                val approved = config.approvedHostFingerprint
                if (approved != null) {
                    return checkApprovedHostKey(
                        host,
                        config.sshPort,
                        fp,
                        approved,
                        tracker,
                        onHostFingerprint,
                        onLog,
                    )
                }
                val stored = settings.getTrustedHostFingerprint(host, config.sshPort)
                return when {
                    stored == null ->
                        checkFirstConnectHostKey(
                            host,
                            config,
                            fp,
                            tracker,
                            onHostFingerprint,
                            onLog,
                        )

                    stored == fp -> {
                        onLog("Verified VM host key: $fp")
                        onHostFingerprint(fp)
                        HostKeyRepository.OK
                    }

                    else -> {
                        tracker.mismatch =
                            HostKeyMismatchException(
                                host = host,
                                port = config.sshPort,
                                expectedFingerprint = stored,
                                receivedFingerprint = fp,
                            )
                        HostKeyRepository.CHANGED
                    }
                }
            }

            override fun add(hostkey: HostKey?, ui: UserInfo?) = Unit

            override fun remove(host: String?, type: String?) = Unit

            override fun remove(host: String?, type: String?, key: ByteArray?) = Unit

            override fun getKnownHostsRepositoryID(): String = "agentsterm-tofu-store"

            override fun getHostKey(): Array<HostKey> = emptyArray()

            override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
        }

    private fun checkApprovedHostKey(
        host: String,
        port: Int,
        observedFingerprint: String,
        approvedFingerprint: String,
        tracker: HostKeyTracker,
        onHostFingerprint: (String) -> Unit,
        onLog: (String) -> Unit,
    ): Int {
        if (observedFingerprint == approvedFingerprint) {
            settings.saveTrustedHostFingerprint(host, port, observedFingerprint)
            onLog("Trusted confirmed VM host key: $observedFingerprint")
            onHostFingerprint(observedFingerprint)
            return HostKeyRepository.OK
        }
        tracker.mismatch =
            HostKeyMismatchException(
                host = host,
                port = port,
                expectedFingerprint = approvedFingerprint,
                receivedFingerprint = observedFingerprint,
            )
        return HostKeyRepository.CHANGED
    }

    private fun checkFirstConnectHostKey(
        host: String,
        config: SshBootstrapConfig,
        observedFingerprint: String,
        tracker: HostKeyTracker,
        onHostFingerprint: (String) -> Unit,
        onLog: (String) -> Unit,
    ): Int {
        if (shouldAllowSilentTofu(host, config.isTailscaleVpnActive)) {
            settings.saveTrustedHostFingerprint(host, config.sshPort, observedFingerprint)
            onLog("Trusted new VM host key: $observedFingerprint")
            onHostFingerprint(observedFingerprint)
            return HostKeyRepository.OK
        }
        tracker.unknownHostKey =
            UnknownHostKeyException(
                host = host,
                port = config.sshPort,
                fingerprint = observedFingerprint,
            )
        return HostKeyRepository.NOT_INCLUDED
    }

    internal fun configureJsch(
        jsch: JSch,
        host: String,
        config: SshBootstrapConfig,
        probeHostKeyOnly: Boolean,
        tracker: HostKeyTracker,
        secrets: SecretBuffers,
        onHostFingerprint: (String) -> Unit,
        onLog: (String) -> Unit,
    ) {
        // Pre-authentication host key verifier: rejects unknown non-Tailscale keys and changed
        // host keys before any credentials are transmitted.
        jsch.hostKeyRepository =
            createHostKeyRepository(
                host = host,
                config = config,
                tracker = tracker,
                onHostFingerprint = onHostFingerprint,
                onLog = onLog,
            )

        if (!probeHostKeyOnly && config.authMethod == SshAuthMethod.PRIVATE_KEY) {
            val keyText = config.privateKey.trim()
            val keyBytes = secrets.track(keyText.toByteArray(Charsets.UTF_8))
            val passphraseBytes =
                config.passphrase
                    .takeIf { it.isNotEmpty() }
                    ?.let { secrets.track(it.toByteArray(Charsets.UTF_8)) }
            jsch.addIdentity(
                "agentsterm-vm-key",
                keyBytes,
                null,
                passphraseBytes,
            )
        }
    }

    private fun openSession(
        jsch: JSch,
        username: String,
        host: String,
        config: SshBootstrapConfig,
        probeHostKeyOnly: Boolean,
        tracker: HostKeyTracker,
        secrets: SecretBuffers,
    ): Session {
        val session =
            jsch.getSession(username, host, config.sshPort).apply {
                if (!probeHostKeyOnly && config.authMethod == SshAuthMethod.PASSWORD) {
                    setPassword(secrets.track(config.password.toByteArray(Charsets.UTF_8)))
                }
                val props = Properties()
                props["StrictHostKeyChecking"] = "yes"
                props["PreferredAuthentications"] =
                    when (config.authMethod) {
                        SshAuthMethod.TAILSCALE_SSH ->
                            "none,publickey,keyboard-interactive,password"
                        SshAuthMethod.PRIVATE_KEY -> "publickey,none,keyboard-interactive,password"
                        SshAuthMethod.PASSWORD -> "password,keyboard-interactive,publickey,none"
                    }
                setConfig(props)
                serverAliveInterval = 10_000
                serverAliveCountMax = 18
            }
        try {
            session.connect(20_000)
        } catch (e: JSchException) {
            throw tracker.unknownHostKey ?: tracker.mismatch ?: e
        }
        return session
    }

    private suspend fun runRemoteCommand(
        session: Session,
        remoteCommand: String,
        onLog: (String) -> Unit,
        registerChannel: (ChannelExec) -> Unit,
    ): Pair<Int, String> {
        val channel =
            (session.openChannel("exec") as ChannelExec).apply {
                setCommand(remoteCommand)
                inputStream = null
                setPty(false)
            }
        registerChannel(channel)

        val stdoutReader = BufferedReader(InputStreamReader(channel.inputStream, Charsets.UTF_8))
        val stderrReader = BufferedReader(InputStreamReader(channel.errStream, Charsets.UTF_8))
        channel.connect(15_000)

        val fullOutput = StringBuilder()
        val stderrThread = Thread {
            runCatching {
                var errLine = stderrReader.readLine()
                while (errLine != null) {
                    val cleaned = stripAnsiCodes(errLine)
                    synchronized(fullOutput) { fullOutput.appendLine(cleaned) }
                    if (cleaned.isNotBlank()) onLog("[stderr] $cleaned")
                    errLine = stderrReader.readLine()
                }
            }
        }
            .apply { start() }

        var line = stdoutReader.readLine()
        while (line != null && currentCoroutineContext().isActive) {
            val cleaned = stripAnsiCodes(line)
            synchronized(fullOutput) { fullOutput.appendLine(cleaned) }
            if (cleaned.isNotBlank()) onLog(cleaned)
            line = stdoutReader.readLine()
        }

        while (!channel.isClosed && currentCoroutineContext().isActive) {
            delay(150)
        }
        stderrThread.join(2_000)

        val exitCode = channel.exitStatus
        debugRecorder?.record(
            "ssh",
            "ssh_bootstrap_exit",
            "Remote bootstrap exited with status $exitCode",
        )
        onLog("Remote bootstrap command exited with status $exitCode")
        return exitCode to synchronized(fullOutput) { fullOutput.toString() }
    }

    private fun interpretResult(
        target: RemoteExecTarget,
        execResult: Pair<Int, String>,
        spec: RemoteCommandSpec,
        onLog: (String) -> Unit,
    ): SshBootstrapResult {
        val (exitCode, combinedOutput) = execResult
        if (bootstrapExitIsFailure(exitCode)) {
            throw IOException(
                "${spec.actionLabel} exited with code $exitCode: the daemon could not be verified. " +
                    "Check the live output above for details.",
            )
        }

        extractPairingUriFromOutput(combinedOutput)?.let { (rawUri, parsedConfig) ->
            onLog("Detected pairing URI for ${parsedConfig.host}:${parsedConfig.port}")
            return SshBootstrapResult(
                connectionConfig = parsedConfig,
                rawPairingUri = rawUri,
                hostFingerprint = target.fingerprint,
            )
        }

        if (exitCode == -1) {
            throw IOException(
                "SSH connection dropped before bootstrap finished (remote setup may still be running on ${target.host}). " +
                    "Keep the screen awake and tap Retry to connect once the daemon is up.",
            )
        }

        val fallbackConfig =
            ConnectionConfig(host = target.host, port = target.daemonPort, token = "")
        val fallbackUri = "agentsterm://connect?host=${target.host}&port=${target.daemonPort}"
        onLog("No pairing URI printed; trying ${target.host}:${target.daemonPort} directly…")
        return SshBootstrapResult(
            connectionConfig = fallbackConfig,
            rawPairingUri = fallbackUri,
            hostFingerprint = target.fingerprint,
        )
    }

    internal fun computeSha256Fingerprint(keyBytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(keyBytes)
        return "SHA256:${encodeBase64(digest).trimEnd('=')}"
    }
}
