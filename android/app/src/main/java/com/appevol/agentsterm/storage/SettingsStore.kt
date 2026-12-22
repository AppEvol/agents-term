package com.appevol.agentsterm.storage

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import com.appevol.agentsterm.connect.SshAuthMethod
import com.appevol.agentsterm.connect.SshProfile
import com.appevol.agentsterm.connect.cleanHost
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.DebugDumpUploadResponse
import com.appevol.agentsterm.data.normalizeVmHost
import com.appevol.agentsterm.data.savedVmHostKey
import com.appevol.agentsterm.data.settings.ConnectionSettings
import com.appevol.agentsterm.data.settings.SavedVmSettings
import com.appevol.agentsterm.debug.DebugDumpUploadState
import com.appevol.agentsterm.debug.DebugSharingSettings
import com.appevol.agentsterm.ui.theme.AppThemeId
import com.appevol.agentsterm.ui.theme.PtyTheme
import java.util.Locale

data class CachedAppUpdateState(
    val latestTag: String? = null,
    val lastSuccessCheckMs: Long = 0L,
    val dismissedTag: String? = null,
)

interface AppUpdatePreferences {
    fun loadAppUpdateState(): CachedAppUpdateState

    fun saveLastAppUpdateCheck(latestTag: String, checkedAtMs: Long)

    fun saveDismissedAppUpdateTag(tag: String?)
}

interface SshPreferences {
    fun loadSshProfile(): SshProfile

    fun saveSshProfile(profile: SshProfile)

    fun getTrustedHostFingerprint(host: String, port: Int): String?

    fun saveTrustedHostFingerprint(host: String, port: Int, fingerprint: String)

    fun clearTrustedHostFingerprint(host: String, port: Int)

    fun isHostBootstrapped(host: String): Boolean

    fun markHostBootstrapped(host: String)
}

interface ThemePreferences {
    fun loadPtyTheme(): PtyTheme

    fun savePtyTheme(theme: PtyTheme)

    fun loadAppTheme(): AppThemeId

    fun saveAppTheme(theme: AppThemeId)
}

interface DebugPreferences {
    fun loadDebugSharingSettings(): DebugSharingSettings

    fun saveDebugSharingSettings(settings: DebugSharingSettings)

    fun loadLastDebugUpload(): DebugDumpUploadState

    fun saveLastDebugUpload(response: DebugDumpUploadResponse, uploadedAt: Long)
}

interface InterruptedTabsPreferences {
    fun loadAutoContinueInterruptedTabs(): Boolean = true

    fun saveAutoContinueInterruptedTabs(enabled: Boolean) {}
}

interface AppSettings :
    ConnectionSettings,
    AppUpdatePreferences,
    SshPreferences,
    ThemePreferences,
    DebugPreferences,
    InterruptedTabsPreferences

class SettingsStore
private constructor(
    /** Non-secret preferences eligible for Android Auto Backup across reinstalls. */
    private val prefs: SharedPreferences,
    /**
     * Device-local pairing credentials and debug-sharing permissions excluded from Android Auto
     * Backup and device transfers.
     */
    private val localPrefs: SharedPreferences,
    private val tokenCipher: TokenCipher,
    private val savedVmStore: SavedVmStore,
) : AppSettings, SavedVmSettings by savedVmStore {
    constructor(
        context: Context,
        tokenCipher: TokenCipher = AesGcmTokenCipher.default(),
    ) : this(
        prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        localPrefs = context.getSharedPreferences(LOCAL_PREFS_NAME, Context.MODE_PRIVATE),
        tokenCipher = tokenCipher,
    )

    private constructor(
        prefs: SharedPreferences,
        localPrefs: SharedPreferences,
        tokenCipher: TokenCipher,
    ) : this(
        prefs = prefs,
        localPrefs = localPrefs,
        tokenCipher = tokenCipher,
        savedVmStore =
            SavedVmStore(
                prefs = prefs,
                localPrefs = localPrefs,
                tokenCipher = tokenCipher,
                loadLegacySeed = {
                    val active =
                        ConnectionConfig(
                            host = localPrefs.getString(KEY_HOST, "").orEmpty(),
                            port = localPrefs.getInt(KEY_PORT, DEFAULT_DAEMON_PORT),
                            token =
                                decryptTokenFromLocalPrefs(
                                    localPrefs = localPrefs,
                                    tokenCipher = tokenCipher,
                                    prefKey = KEY_TOKEN,
                                    allowLegacyPlaintextMigration = true,
                                ),
                        )
                    val sshHost =
                        prefs.getString(KEY_SSH_HOST, null)?.takeIf { it.isNotBlank() }
                            ?: localPrefs.getString(KEY_HOST, "").orEmpty()
                    SavedVmStore.seedFromLegacy(
                        active = active,
                        sshHost = sshHost,
                        sshUsername = prefs.getString(KEY_SSH_USERNAME, "").orEmpty(),
                        sshPort = prefs.getInt(KEY_SSH_PORT, DEFAULT_SSH_PORT),
                        sshAuthMethodKey =
                            SshAuthMethod.fromStorageKey(
                                    prefs.getString(KEY_SSH_AUTH_METHOD, null),
                                )
                                .storageKey,
                    )
                },
            ),
    )

    /**
     * True when the most recent [saveConnection] / [saveConnectionChecked] call had a non-empty
     * token that [tokenCipher] failed to encrypt.
     */
    @Volatile
    var lastTokenSaveFailed: Boolean = false
        private set

    override fun loadConnection(): ConnectionConfig =
        ConnectionConfig(
            host = localPrefs.getString(KEY_HOST, "").orEmpty(),
            port = localPrefs.getInt(KEY_PORT, DEFAULT_DAEMON_PORT),
            token =
                decryptTokenFromLocalPrefs(
                    localPrefs = localPrefs,
                    tokenCipher = tokenCipher,
                    prefKey = KEY_TOKEN,
                    allowLegacyPlaintextMigration = true,
                ),
        )

    override fun saveConnection(config: ConnectionConfig) {
        saveConnectionChecked(config)
    }

    override fun saveConnectionChecked(config: ConnectionConfig): Boolean {
        val trimmedToken = config.token.trim()
        val storedToken = if (trimmedToken.isEmpty()) null else tokenCipher.encrypt(trimmedToken)
        val encryptFailed = trimmedToken.isNotEmpty() && storedToken == null
        lastTokenSaveFailed = encryptFailed
        if (encryptFailed) {
            Log.w(
                TAG,
                "Failed to encrypt VM token via AndroidKeyStore; token was not persisted.",
            )
        }
        localPrefs.edit {
            putString(KEY_HOST, config.host.trim())
            putInt(KEY_PORT, config.port)
            if (storedToken == null) {
                remove(KEY_TOKEN)
            } else {
                putString(KEY_TOKEN, storedToken)
            }
        }
        return !encryptFailed
    }

    override fun loadLastTabId(): String? = prefs.getString(KEY_LAST_TAB, null)

    override fun saveLastTabId(tabId: String?) {
        prefs.edit { putString(KEY_LAST_TAB, tabId) }
    }

    override fun loadLastTabId(host: String, port: Int): String? {
        if (normalizeVmHost(host).isBlank()) return loadLastTabId()
        val scoped = prefs.getString(lastTabIdPrefKey(host, port), null)
        if (scoped != null) return scoped
        val activeHost = localPrefs.getString(KEY_HOST, "").orEmpty()
        val activePort = localPrefs.getInt(KEY_PORT, DEFAULT_DAEMON_PORT)
        return if (
            activeHost.isNotBlank() &&
                savedVmHostKey(activeHost, activePort) == savedVmHostKey(host, port)
        ) {
            loadLastTabId()
        } else {
            null
        }
    }

    override fun saveLastTabId(host: String, port: Int, tabId: String?) {
        if (normalizeVmHost(host).isBlank()) {
            saveLastTabId(tabId)
            return
        }
        val scopedKey = lastTabIdPrefKey(host, port)
        prefs.edit {
            putString(KEY_LAST_TAB, tabId)
            if (tabId == null) {
                remove(scopedKey)
            } else {
                putString(scopedKey, tabId)
            }
        }
    }

    override fun loadLastCwd(host: String): String? {
        val normalizedHost = cleanHost(host)
        if (normalizedHost.isBlank()) return null
        return prefs.getString(lastCwdPrefKey(normalizedHost), null)?.trim()?.takeIf {
            it.isNotEmpty()
        }
    }

    override fun saveLastCwd(host: String, cwd: String?) {
        val normalizedHost = cleanHost(host)
        if (normalizedHost.isBlank()) return
        val key = lastCwdPrefKey(normalizedHost)
        val cleanedCwd = cwd?.trim()?.takeIf { it.isNotEmpty() }
        prefs.edit {
            if (cleanedCwd == null) {
                remove(key)
            } else {
                putString(key, cleanedCwd)
            }
        }
    }

    /**
     * Loads non-secret SSH fields (host, port, username, auth mode, daemon port). Passwords and
     * private keys are intentionally never stored on disk.
     */
    override fun loadSshProfile(): SshProfile {
        val host =
            prefs.getString(KEY_SSH_HOST, null)?.takeIf { it.isNotBlank() }
                ?: localPrefs.getString(KEY_HOST, "").orEmpty()
        val normalizedHost = cleanHost(host)
        return SshProfile(
            host = host,
            sshPort = prefs.getInt(KEY_SSH_PORT, 22),
            username = prefs.getString(KEY_SSH_USERNAME, "").orEmpty(),
            authMethod = SshAuthMethod.fromStorageKey(prefs.getString(KEY_SSH_AUTH_METHOD, null)),
            daemonPort = prefs.getInt(KEY_SSH_DAEMON_PORT, DEFAULT_DAEMON_PORT),
            isBootstrapped = normalizedHost.isNotBlank() && isHostBootstrapped(normalizedHost),
        )
    }

    override fun saveSshProfile(profile: SshProfile) {
        prefs.edit {
            putString(KEY_SSH_HOST, profile.host.trim())
            putInt(KEY_SSH_PORT, profile.sshPort)
            putString(KEY_SSH_USERNAME, profile.username.trim())
            putString(KEY_SSH_AUTH_METHOD, profile.authMethod.storageKey)
            putInt(KEY_SSH_DAEMON_PORT, profile.daemonPort)
        }
    }

    override fun getTrustedHostFingerprint(host: String, port: Int): String? {
        val canonicalKey = hostKeyPrefKey(host, port)
        prefs.getString(canonicalKey, null)?.let {
            return it
        }

        val rawLegacyKey = rawHostKeyPrefKey(host, port)
        val matchedLegacyKey =
            if (rawLegacyKey != canonicalKey && prefs.contains(rawLegacyKey)) {
                rawLegacyKey
            } else {
                findLegacyHostKeys(canonicalKey).minOrNull()
            } ?: return null

        val legacyFingerprint = prefs.getString(matchedLegacyKey, null) ?: return null
        prefs.edit {
            putString(canonicalKey, legacyFingerprint)
            remove(matchedLegacyKey)
        }
        return legacyFingerprint
    }

    override fun saveTrustedHostFingerprint(host: String, port: Int, fingerprint: String) {
        val canonicalKey = hostKeyPrefKey(host, port)
        val legacyKeys = findLegacyHostKeys(canonicalKey)
        prefs.edit {
            putString(canonicalKey, fingerprint)
            for (legacyKey in legacyKeys) {
                remove(legacyKey)
            }
        }
    }

    override fun clearTrustedHostFingerprint(host: String, port: Int) {
        val canonicalKey = hostKeyPrefKey(host, port)
        val legacyKeys = findLegacyHostKeys(canonicalKey)
        prefs.edit {
            remove(canonicalKey)
            for (legacyKey in legacyKeys) {
                remove(legacyKey)
            }
        }
    }

    override fun isHostBootstrapped(host: String): Boolean {
        val normalized = cleanHost(host)
        if (normalized.isBlank()) return false
        val set = prefs.getStringSet(KEY_BOOTSTRAPPED_HOSTS, emptySet()).orEmpty()
        return normalized in set
    }

    override fun markHostBootstrapped(host: String) {
        val normalized = cleanHost(host)
        if (normalized.isBlank()) return
        val updated = prefs.getStringSet(KEY_BOOTSTRAPPED_HOSTS, emptySet()).orEmpty() + normalized
        prefs.edit { putStringSet(KEY_BOOTSTRAPPED_HOSTS, updated) }
    }

    override fun loadPtyTheme(): PtyTheme =
        PtyTheme.fromStorageKey(prefs.getString(KEY_PTY_THEME, null))

    override fun savePtyTheme(theme: PtyTheme) {
        prefs.edit { putString(KEY_PTY_THEME, theme.storageKey) }
    }

    override fun loadAppTheme(): AppThemeId =
        AppThemeId.fromStorageKey(prefs.getString(KEY_APP_THEME, null))

    override fun saveAppTheme(theme: AppThemeId) {
        prefs.edit { putString(KEY_APP_THEME, theme.storageKey) }
    }

    override fun loadAutoContinueInterruptedTabs(): Boolean =
        prefs.getBoolean(KEY_AUTO_CONTINUE_INTERRUPTED, true)

    override fun saveAutoContinueInterruptedTabs(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_AUTO_CONTINUE_INTERRUPTED, enabled) }
    }

    override fun loadDebugSharingSettings(): DebugSharingSettings {
        migrateLegacyDebugSharingPrefs()
        return DebugSharingSettings(
            enabled = localPrefs.getBoolean(KEY_DEBUG_SHARING_ENABLED, false),
            includeScreenshot = localPrefs.getBoolean(KEY_DEBUG_INCLUDE_SCREENSHOT, true),
            includeLogcat = localPrefs.getBoolean(KEY_DEBUG_INCLUDE_LOGCAT, true),
            autoUploadOnError = localPrefs.getBoolean(KEY_DEBUG_AUTO_UPLOAD_ERRORS, false),
            remoteInspectionEnabled = localPrefs.getBoolean(KEY_DEBUG_REMOTE_INSPECTION, false),
            remoteControlEnabled = localPrefs.getBoolean(KEY_DEBUG_REMOTE_CONTROL, false),
            remoteRecordingEnabled = localPrefs.getBoolean(KEY_DEBUG_REMOTE_RECORDING, false),
        )
    }

    override fun saveDebugSharingSettings(settings: DebugSharingSettings) {
        localPrefs.edit {
            putBoolean(KEY_DEBUG_SHARING_ENABLED, settings.enabled)
            putBoolean(KEY_DEBUG_INCLUDE_SCREENSHOT, settings.includeScreenshot)
            putBoolean(KEY_DEBUG_INCLUDE_LOGCAT, settings.includeLogcat)
            putBoolean(KEY_DEBUG_AUTO_UPLOAD_ERRORS, settings.autoUploadOnError)
            putBoolean(KEY_DEBUG_REMOTE_INSPECTION, settings.remoteInspectionEnabled)
            putBoolean(KEY_DEBUG_REMOTE_CONTROL, settings.remoteControlEnabled)
            putBoolean(KEY_DEBUG_REMOTE_RECORDING, settings.remoteRecordingEnabled)
        }
        clearLegacyKeysFromBackupPrefs(DEBUG_SHARING_KEYS)
    }

    override fun loadLastDebugUpload(): DebugDumpUploadState {
        migrateLegacyDebugUploadPrefs()
        val remoteDir = localPrefs.getString(KEY_DEBUG_LAST_REMOTE_DIR, null)
        val dumpId = localPrefs.getString(KEY_DEBUG_LAST_DUMP_ID, null)
        val latestSymlink = localPrefs.getString(KEY_DEBUG_LAST_SYMLINK, null)
        val uploadedAt = localPrefs.getLong(KEY_DEBUG_LAST_UPLOADED_AT, 0L).takeIf { it > 0L }
        return DebugDumpUploadState(
            lastDumpId = dumpId,
            lastRemoteDir = remoteDir,
            lastLatestSymlink = latestSymlink,
            lastUploadedAt = uploadedAt,
        )
    }

    override fun saveLastDebugUpload(response: DebugDumpUploadResponse, uploadedAt: Long) {
        localPrefs.edit {
            putString(KEY_DEBUG_LAST_DUMP_ID, response.dumpId)
            putString(KEY_DEBUG_LAST_REMOTE_DIR, response.remoteDir)
            putString(KEY_DEBUG_LAST_SYMLINK, response.latestSymlink)
            putLong(KEY_DEBUG_LAST_UPLOADED_AT, uploadedAt)
        }
        clearLegacyKeysFromBackupPrefs(DEBUG_UPLOAD_KEYS)
    }

    private fun migrateLegacyDebugSharingPrefs() {
        val legacyPresent = DEBUG_SHARING_KEYS.filter { prefs.contains(it) }
        if (legacyPresent.isEmpty()) return
        localPrefs.edit {
            for (key in legacyPresent) {
                if (!localPrefs.contains(key)) {
                    putBoolean(key, prefs.getBoolean(key, false))
                }
            }
        }
        clearLegacyKeysFromBackupPrefs(legacyPresent)
    }

    private fun migrateLegacyDebugUploadPrefs() {
        val legacyPresent = DEBUG_UPLOAD_KEYS.filter { prefs.contains(it) }
        if (legacyPresent.isEmpty()) return
        localPrefs.edit {
            for (key in legacyPresent) {
                if (!localPrefs.contains(key)) {
                    if (key == KEY_DEBUG_LAST_UPLOADED_AT) {
                        putLong(key, prefs.getLong(key, 0L))
                    } else {
                        putString(key, prefs.getString(key, null))
                    }
                }
            }
        }
        clearLegacyKeysFromBackupPrefs(legacyPresent)
    }

    private fun clearLegacyKeysFromBackupPrefs(keys: List<String>) {
        if (keys.none { prefs.contains(it) }) return
        prefs.edit {
            for (key in keys) {
                remove(key)
            }
        }
    }

    override fun loadAppUpdateState(): CachedAppUpdateState =
        CachedAppUpdateState(
            latestTag =
                localPrefs.getString(KEY_APP_UPDATE_LATEST_TAG, null)?.trim()?.takeIf {
                    it.isNotEmpty()
                },
            lastSuccessCheckMs = localPrefs.getLong(KEY_APP_UPDATE_LAST_CHECK_MS, 0L),
            dismissedTag =
                localPrefs.getString(KEY_APP_UPDATE_DISMISSED_TAG, null)?.trim()?.takeIf {
                    it.isNotEmpty()
                },
        )

    override fun saveLastAppUpdateCheck(latestTag: String, checkedAtMs: Long) {
        localPrefs.edit {
            putString(KEY_APP_UPDATE_LATEST_TAG, latestTag.trim())
            putLong(KEY_APP_UPDATE_LAST_CHECK_MS, checkedAtMs)
        }
    }

    override fun saveDismissedAppUpdateTag(tag: String?) {
        localPrefs.edit {
            val clean = tag?.trim()?.takeIf { it.isNotEmpty() }
            if (clean == null) {
                remove(KEY_APP_UPDATE_DISMISSED_TAG)
            } else {
                putString(KEY_APP_UPDATE_DISMISSED_TAG, clean)
            }
        }
    }

    private fun findLegacyHostKeys(canonicalKey: String): List<String> =
        prefs.all.keys.filter { key ->
            key.startsWith(KEY_HOST_KEY_PREFIX) &&
                key != canonicalKey &&
                key.lowercase(Locale.ROOT) == canonicalKey
        }

    companion object {
        private const val TAG = "SettingsStore"
        const val PREFS_NAME = "agentsterm_prefs"
        const val LOCAL_PREFS_NAME = "agentsterm_local_prefs"
        private const val DEFAULT_DAEMON_PORT = 7501
        private const val DEFAULT_SSH_PORT = 22
        private const val KEY_HOST = "vm_host"
        private const val KEY_PORT = "vm_port"
        private const val KEY_TOKEN = "vm_token"
        private const val KEY_LAST_TAB = "last_tab_id"
        private const val KEY_SSH_HOST = "ssh_host"
        private const val KEY_SSH_PORT = "ssh_port"
        private const val KEY_SSH_USERNAME = "ssh_username"
        private const val KEY_SSH_AUTH_METHOD = "ssh_auth_method"
        private const val KEY_SSH_DAEMON_PORT = "ssh_daemon_port"
        private const val KEY_HOST_KEY_PREFIX = "ssh_host_fp_"
        private const val KEY_BOOTSTRAPPED_HOSTS = "bootstrapped_hosts"
        private const val KEY_PTY_THEME = "pty_theme"
        private const val KEY_APP_THEME = "app_theme"
        private const val KEY_AUTO_CONTINUE_INTERRUPTED = "auto_continue_interrupted_tabs"
        private const val KEY_DEBUG_SHARING_ENABLED = "debug_sharing_enabled"
        private const val KEY_DEBUG_INCLUDE_SCREENSHOT = "debug_include_screenshot"
        private const val KEY_DEBUG_INCLUDE_LOGCAT = "debug_include_logcat"
        private const val KEY_DEBUG_AUTO_UPLOAD_ERRORS = "debug_auto_upload_errors"
        private const val KEY_DEBUG_REMOTE_INSPECTION = "debug_remote_inspection"
        private const val KEY_DEBUG_REMOTE_CONTROL = "debug_remote_control"
        private const val KEY_DEBUG_REMOTE_RECORDING = "debug_remote_recording"
        private const val KEY_DEBUG_LAST_DUMP_ID = "debug_last_dump_id"
        private const val KEY_DEBUG_LAST_REMOTE_DIR = "debug_last_remote_dir"
        private const val KEY_DEBUG_LAST_SYMLINK = "debug_last_symlink"
        private const val KEY_DEBUG_LAST_UPLOADED_AT = "debug_last_uploaded_at"
        private val DEBUG_SHARING_KEYS =
            listOf(
                KEY_DEBUG_SHARING_ENABLED,
                KEY_DEBUG_INCLUDE_SCREENSHOT,
                KEY_DEBUG_INCLUDE_LOGCAT,
                KEY_DEBUG_AUTO_UPLOAD_ERRORS,
                KEY_DEBUG_REMOTE_INSPECTION,
                KEY_DEBUG_REMOTE_CONTROL,
                KEY_DEBUG_REMOTE_RECORDING,
            )
        private val DEBUG_UPLOAD_KEYS =
            listOf(
                KEY_DEBUG_LAST_DUMP_ID,
                KEY_DEBUG_LAST_REMOTE_DIR,
                KEY_DEBUG_LAST_SYMLINK,
                KEY_DEBUG_LAST_UPLOADED_AT,
            )
        private const val KEY_APP_UPDATE_LATEST_TAG = "app_update_latest_tag"
        private const val KEY_APP_UPDATE_LAST_CHECK_MS = "app_update_last_check_ms"
        private const val KEY_APP_UPDATE_DISMISSED_TAG = "app_update_dismissed_tag"
    }
}

private fun hostKeyPrefKey(host: String, port: Int): String =
    "ssh_host_fp_${cleanHost(host).lowercase(Locale.ROOT)}:$port"

private fun rawHostKeyPrefKey(host: String, port: Int): String =
    "ssh_host_fp_${cleanHost(host)}:$port"

private fun lastCwdPrefKey(normalizedHost: String): String = "last_cwd_$normalizedHost"

private fun lastTabIdPrefKey(host: String, port: Int): String =
    "last_tab_id_${savedVmHostKey(host, port)}"

internal fun decryptTokenFromLocalPrefs(
    localPrefs: SharedPreferences,
    tokenCipher: TokenCipher,
    prefKey: String,
    allowLegacyPlaintextMigration: Boolean,
): String {
    val raw = localPrefs.getString(prefKey, null) ?: return ""
    if (raw.isEmpty()) {
        localPrefs.edit { remove(prefKey) }
        return ""
    }
    if (tokenCipher.isEncrypted(raw)) {
        return when (val result = tokenCipher.decryptResult(raw)) {
            is TokenDecryptResult.Success -> result.plaintext

            TokenDecryptResult.PermanentlyInvalid -> {
                // Keystore was invalidated or the ciphertext is corrupted: clear unreadable
                // token so the app prompts to re-pair instead of crashing.
                Log.w(
                    "SettingsStore",
                    "Stored VM token ($prefKey) is permanently unreadable; clearing.",
                )
                localPrefs.edit { remove(prefKey) }
                ""
            }

            TokenDecryptResult.TransientFailure -> {
                // Transient Keystore failure (e.g. ProviderException / IPC hiccup): fail closed
                // for this load without permanently wiping the encrypted token.
                Log.w(
                    "SettingsStore",
                    "Transient AndroidKeyStore error decrypting VM token ($prefKey); preserving ciphertext.",
                )
                ""
            }
        }
    }
    if (!allowLegacyPlaintextMigration) {
        Log.w("SettingsStore", "Unexpected unencrypted token under $prefKey; clearing.")
        localPrefs.edit { remove(prefKey) }
        return ""
    }
    // Legacy plaintext token from an older build: migrate to encrypted storage on load.
    val plain = raw.trim()
    if (plain.isEmpty()) {
        localPrefs.edit { remove(prefKey) }
        return ""
    }
    val migrated = tokenCipher.encrypt(plain)
    if (migrated != null) {
        localPrefs.edit { putString(prefKey, migrated) }
    } else {
        Log.w(
            "SettingsStore",
            "Failed to migrate legacy plaintext VM token to encrypted storage; retrying on next load.",
        )
    }
    return plain
}
