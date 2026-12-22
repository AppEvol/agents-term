package com.appevol.agentsterm.storage

import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.MAX_SAVED_VM_HOSTS
import com.appevol.agentsterm.data.SavedVmHost
import com.appevol.agentsterm.data.normalizeVmHost
import com.appevol.agentsterm.data.savedVmHostKey
import com.appevol.agentsterm.data.settings.SavedVmSettings
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Persists bounded recent VM metadata in backed-up [prefs] and per-host encrypted bearer tokens in
 * device-local [localPrefs].
 */
internal class SavedVmStore(
    private val prefs: SharedPreferences,
    private val localPrefs: SharedPreferences,
    private val tokenCipher: TokenCipher,
    private val loadLegacySeed: () -> SavedVmHost?,
) : SavedVmSettings {
    override fun loadSavedVmHosts(): List<SavedVmHost> {
        if (!prefs.contains(KEY_SAVED_VM_HOSTS)) {
            return loadLegacySeed()?.let(::listOf).orEmpty()
        }
        return parseMetadata(prefs.getString(KEY_SAVED_VM_HOSTS, null)).map { meta ->
            meta.copy(
                token =
                    decryptTokenFromLocalPrefs(
                        localPrefs = localPrefs,
                        tokenCipher = tokenCipher,
                        prefKey = tokenPrefKey(meta.host, meta.port),
                        allowLegacyPlaintextMigration = false,
                    ),
            )
        }
    }

    override fun saveVmHost(entry: SavedVmHost): Boolean {
        val cleanedHost = cleanHostAddress(entry.host)
        if (cleanedHost.isBlank() || entry.port !in 1..MAX_PORT) return true

        val existingList = loadMetadataForMutation()
        val targetKey = savedVmHostKey(cleanedHost, entry.port)
        val existing = existingList.firstOrNull { it.key == targetKey }
        val merged = mergeMetadata(existing, entry.copy(host = cleanedHost))

        var tokenEncryptOk = true
        val trimmedToken = entry.token.trim()
        if (trimmedToken.isNotEmpty()) {
            val encrypted = tokenCipher.encrypt(trimmedToken)
            if (encrypted == null) {
                tokenEncryptOk = false
                Log.w(
                    TAG,
                    "Failed to encrypt saved VM token via AndroidKeyStore; token was not persisted.",
                )
            } else {
                localPrefs.edit { putString(tokenPrefKey(cleanedHost, entry.port), encrypted) }
            }
        }

        val combined =
            (listOf(merged) + existingList.filterNot { it.key == targetKey }).sortedByDescending {
                it.lastConnectedAtMs
            }
        val kept = combined.take(MAX_SAVED_VM_HOSTS)
        val evicted = combined.drop(MAX_SAVED_VM_HOSTS)
        if (evicted.isNotEmpty()) {
            localPrefs.edit {
                for (old in evicted) {
                    remove(tokenPrefKey(old.host, old.port))
                }
            }
        }
        prefs.edit { putString(KEY_SAVED_VM_HOSTS, encodeMetadata(kept)) }
        return tokenEncryptOk
    }

    override fun removeSavedVmHost(host: String, port: Int) {
        if (normalizeVmHost(host).isBlank()) return
        val targetKey = savedVmHostKey(host, port)
        val remaining = loadMetadataForMutation().filterNot { it.key == targetKey }
        prefs.edit { putString(KEY_SAVED_VM_HOSTS, encodeMetadata(remaining)) }
        localPrefs.edit { remove(tokenPrefKey(host, port)) }
    }

    private fun loadMetadataForMutation(): List<SavedVmHost> {
        if (prefs.contains(KEY_SAVED_VM_HOSTS)) {
            return parseMetadata(prefs.getString(KEY_SAVED_VM_HOSTS, null))
        }
        val legacy = loadLegacySeed() ?: return emptyList()
        if (legacy.token.isNotBlank()) {
            val encrypted = tokenCipher.encrypt(legacy.token)
            if (encrypted != null) {
                localPrefs.edit { putString(tokenPrefKey(legacy.host, legacy.port), encrypted) }
            }
        }
        return listOf(legacy.copy(token = ""))
    }

    private fun mergeMetadata(existing: SavedVmHost?, incoming: SavedVmHost): SavedVmHost {
        val cleanedSshHost = cleanHostAddress(incoming.sshHost)
        val incomingHasSsh = incoming.sshUsername.isNotBlank() || cleanedSshHost.isNotBlank()
        val resolvedSshPort =
            if (incomingHasSsh && incoming.sshPort in 1..MAX_PORT) {
                incoming.sshPort
            } else {
                existing?.sshPort?.takeIf { it in 1..MAX_PORT }
                    ?: incoming.sshPort.takeIf { it in 1..MAX_PORT }
                    ?: DEFAULT_SSH_PORT
            }
        val resolvedTimestamp =
            when {
                incoming.lastConnectedAtMs > 0L -> incoming.lastConnectedAtMs
                existing != null && existing.lastConnectedAtMs > 0L -> existing.lastConnectedAtMs
                else -> System.currentTimeMillis()
            }
        return SavedVmHost(
            host = incoming.host,
            port = incoming.port,
            token = "",
            hostname = incoming.hostname.trim().ifBlank { existing?.hostname.orEmpty() },
            sshHost = cleanedSshHost.ifBlank { existing?.sshHost.orEmpty() },
            sshUsername = incoming.sshUsername.trim().ifBlank { existing?.sshUsername.orEmpty() },
            sshPort = resolvedSshPort,
            sshAuthMethodKey =
                incoming.sshAuthMethodKey?.trim()?.takeIf { it.isNotEmpty() }
                    ?: existing?.sshAuthMethodKey,
            lastConnectedAtMs = resolvedTimestamp,
        )
    }

    private fun parseMetadata(rawJson: String?): List<SavedVmHost> {
        if (rawJson.isNullOrBlank()) return emptyList()
        return try {
            val arr = JSONArray(rawJson)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val host = cleanHostAddress(obj.optString("host", ""))
                    val port = obj.optInt("port", DEFAULT_DAEMON_PORT)
                    if (host.isBlank() || port !in 1..MAX_PORT) continue
                    add(
                        SavedVmHost(
                            host = host,
                            port = port,
                            token = "",
                            hostname = obj.optString("hostname", "").trim(),
                            sshHost = cleanHostAddress(obj.optString("sshHost", "")),
                            sshUsername = obj.optString("sshUsername", "").trim(),
                            sshPort =
                                obj.optInt("sshPort", DEFAULT_SSH_PORT).takeIf {
                                    it in 1..MAX_PORT
                                } ?: DEFAULT_SSH_PORT,
                            sshAuthMethodKey =
                                obj.optString("sshAuthMethodKey", "").trim().takeIf {
                                    it.isNotEmpty()
                                },
                            lastConnectedAtMs = obj.optLong("lastConnectedAtMs", 0L),
                        ),
                    )
                }
            }
        } catch (e: JSONException) {
            Log.w(TAG, "Ignoring malformed saved_vm_hosts preference: ${e.message}")
            emptyList()
        }
    }

    private fun encodeMetadata(entries: List<SavedVmHost>): String {
        val arr = JSONArray()
        for (entry in entries) {
            // Never serialize bearer tokens into backed-up preferences.
            val obj =
                JSONObject()
                    .put("host", entry.host)
                    .put("port", entry.port)
                    .put("hostname", entry.hostname)
                    .put("sshHost", entry.sshHost)
                    .put("sshUsername", entry.sshUsername)
                    .put("sshPort", entry.sshPort)
                    .put("lastConnectedAtMs", entry.lastConnectedAtMs)
            entry.sshAuthMethodKey?.let { obj.put("sshAuthMethodKey", it) }
            arr.put(obj)
        }
        return arr.toString()
    }

    private fun tokenPrefKey(host: String, port: Int): String =
        "${KEY_SAVED_VM_TOKEN_PREFIX}${savedVmHostKey(host, port)}"

    private fun cleanHostAddress(raw: String): String =
        raw.trim().removePrefix("http://").removePrefix("https://").trimEnd('/')

    companion object {
        private const val TAG = "SavedVmStore"
        private const val DEFAULT_DAEMON_PORT = 7501
        private const val DEFAULT_SSH_PORT = 22
        private const val MAX_PORT = 65535
        private const val KEY_SAVED_VM_HOSTS = "saved_vm_hosts"
        private const val KEY_SAVED_VM_TOKEN_PREFIX = "saved_vm_token_"

        fun seedFromLegacy(
            active: ConnectionConfig,
            sshHost: String,
            sshUsername: String,
            sshPort: Int,
            sshAuthMethodKey: String?,
        ): SavedVmHost? {
            if (!active.isValid) return null
            val cleanedActiveHost =
                active.host.trim().removePrefix("http://").removePrefix("https://").trimEnd('/')
            val cleanedSshHost =
                sshHost.trim().removePrefix("http://").removePrefix("https://").trimEnd('/')
            val sshMatches =
                cleanedSshHost.isBlank() ||
                    normalizeVmHost(cleanedSshHost) == normalizeVmHost(cleanedActiveHost)
            return SavedVmHost(
                host = cleanedActiveHost,
                port = active.port,
                token = active.token,
                sshHost = if (sshMatches) cleanedSshHost else "",
                sshUsername = if (sshMatches) sshUsername.trim() else "",
                sshPort = if (sshMatches) sshPort else DEFAULT_SSH_PORT,
                sshAuthMethodKey = if (sshMatches) sshAuthMethodKey else null,
                lastConnectedAtMs = 0L,
            )
        }
    }
}
