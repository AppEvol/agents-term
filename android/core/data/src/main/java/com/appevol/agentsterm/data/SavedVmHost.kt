package com.appevol.agentsterm.data

import java.util.Locale

/** Maximum number of recently connected VMs kept on-device for 1-tap switching and autofill. */
const val MAX_SAVED_VM_HOSTS = 8

/**
 * A previously connected VM remembered on this device for quick switching and ConnectScreen
 * autofill.
 *
 * [token] is hydrated from device-local encrypted storage at load time and is never persisted
 * alongside non-secret metadata in backed-up preferences.
 */
data class SavedVmHost(
    val host: String,
    val port: Int = 7501,
    val token: String = "",
    val hostname: String = "",
    val sshHost: String = "",
    val sshUsername: String = "",
    val sshPort: Int = 22,
    val sshAuthMethodKey: String? = null,
    val lastConnectedAtMs: Long = 0L,
) {
    /** Canonical case-insensitive deduplication key (`<normalizedHost>:<port>`). */
    val key: String
        get() = savedVmHostKey(host, port)

    /** Best human-readable label (daemon hostname when known, else SSH host or host). */
    val displayName: String
        get() = hostname.trim().ifBlank { sshHost.trim().ifBlank { host.trim() } }

    /** Best address to prefill into SSH Bootstrap (keeps MagicDNS name if bootstrapped via one). */
    val preferredSshHost: String
        get() = sshHost.trim().ifBlank { host.trim() }

    val hasToken: Boolean
        get() = token.isNotBlank()

    fun toConnectionConfig(): ConnectionConfig =
        ConnectionConfig(host = host.trim(), port = port, token = token.trim())

    fun matchesConfig(config: ConnectionConfig): Boolean =
        config.isValid && savedVmHostKey(config.host, config.port) == key
}

/** Normalizes a host/IP/MagicDNS address for case-insensitive deduplication and storage keys. */
fun normalizeVmHost(raw: String): String =
    raw.trim().removePrefix("http://").removePrefix("https://").trimEnd('/').lowercase(Locale.ROOT)

/** Canonical key combining normalized host and daemon port. */
fun savedVmHostKey(host: String, port: Int): String = "${normalizeVmHost(host)}:$port"
