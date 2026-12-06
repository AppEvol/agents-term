package com.appevol.agentsterm.pbt

import android.content.Context
import android.util.Base64
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import com.appevol.agentsterm.connect.SshAuthMethod
import com.appevol.agentsterm.connect.SshProfile
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.DebugDumpUploadResponse
import com.appevol.agentsterm.debug.DebugSharingSettings
import com.appevol.agentsterm.storage.AesGcmTokenCipher
import com.appevol.agentsterm.storage.SecretKeyProvider
import com.appevol.agentsterm.storage.SettingsStore
import com.appevol.agentsterm.ui.theme.AppThemeId
import com.appevol.agentsterm.ui.theme.PtyTheme
import java.security.ProviderException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Property-based security tests for [AesGcmTokenCipher] encryption/tamper resistance,
 * [SettingsStore] fail-closed credential clearing under Keystore faults, and the Android Auto
 * Backup exclusion invariant (#218, #224, #346 Track 1).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StorageSecurityPbtTest {

    private lateinit var context: Context

    private class FaultyKeyProvider : SecretKeyProvider {
        var key: SecretKey? = generateKey()
        var failNextLookups: Int = 0
        var permanentOutage: Boolean = false
        var deleteCount: Int = 0

        override fun getKey(createIfMissing: Boolean): SecretKey? {
            if (permanentOutage) return null
            if (failNextLookups > 0) {
                failNextLookups--
                throw ProviderException("Transient Keystore IPC error")
            }
            key?.let {
                return it
            }
            if (!createIfMissing) return null
            return generateKey().also { key = it }
        }

        override fun deleteKey() {
            deleteCount++
            key = null
        }

        fun rotateKey() {
            key = generateKey()
        }

        companion object {
            fun generateKey(): SecretKey =
                KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        }
    }

    private sealed interface CipherCorruption {
        data class BitFlip(val byteIdx: Int, val bitMask: Int) : CipherCorruption

        data class Truncate(val newLength: Int) : CipherCorruption

        data class AppendBytes(val extra: ByteArray) : CipherCorruption

        data class ReplaceRaw(val value: String) : CipherCorruption

        data object RotateKey : CipherCorruption
    }

    private sealed interface StorageAction {
        data class SaveConnection(val host: String, val port: Int, val token: String) :
            StorageAction

        data object LoadConnection : StorageAction

        data class CorruptToken(val corruption: CipherCorruption) : StorageAction

        data class InjectLegacyPlaintextToken(val token: String) : StorageAction

        data object TransientKeystoreFailure : StorageAction

        data object RotateKeystoreKey : StorageAction

        data class TogglePermanentOutage(val outage: Boolean) : StorageAction
    }

    private sealed interface BackupAction {
        data class SaveConnection(val host: String, val port: Int, val token: String) : BackupAction

        data class SaveDebugSharing(val settings: DebugSharingSettings) : BackupAction

        data object LoadDebugSharing : BackupAction

        data class SaveDebugUpload(val dumpId: String, val remoteDir: String, val ts: Long) :
            BackupAction

        data object LoadDebugUpload : BackupAction

        data class SeedLegacyBackupDebugKeys(val enabled: Boolean, val dumpId: String) :
            BackupAction

        data class SaveNonSecretProfile(
            val host: String,
            val user: String,
            val auth: SshAuthMethod,
            val theme: AppThemeId,
            val ptyTheme: PtyTheme,
            val tabId: String?,
            val cwd: String?,
        ) : BackupAction

        data class SaveAppUpdate(val tag: String, val ts: Long, val dismissed: String?) :
            BackupAction

        data object SimulateBackupOnlyReinstall : BackupAction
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
    fun tokenCipherRoundTripsArbitraryTokensAndRejectsAllTamperedCiphertexts() {
        forAll(
            name = "token_cipher_roundtrip_and_tamper_rejection",
            config = PropertyConfig(iterations = 200, baseSeed = 0x544F_4B45_4E01L),
            generate = { rng ->
                generateArbitraryToken(rng) to generateCipherCorruption(rng)
            },
            check = { (plaintext, corruption) ->
                val provider = FaultyKeyProvider()
                val cipher = AesGcmTokenCipher(provider)

                val ct1 = cipher.encrypt(plaintext)
                val ct2 = cipher.encrypt(plaintext)
                assertNotNull("Healthy cipher must encrypt token", ct1)
                assertNotNull("Healthy cipher must encrypt token on second call", ct2)
                assertTrue(cipher.isEncrypted(ct1!!))
                assertTrue(cipher.isEncrypted(ct2!!))
                assertNotEquals("Fresh random IV must produce distinct ciphertexts", ct1, ct2)
                if (plaintext.length >= 6) {
                    assertFalse(
                        "Ciphertext must not contain plaintext token",
                        ct1.contains(plaintext),
                    )
                }

                // Exact round-trip for both ciphertexts.
                assertEquals(plaintext, cipher.decrypt(ct1))
                assertEquals(plaintext, cipher.decrypt(ct2))

                // Apply tamper/corruption and assert fail-closed null return without exceptions.
                val tampered = applyCorruption(ct1, corruption, provider)
                val decryptedTampered = cipher.decrypt(tampered)
                assertNull(
                    "Tampered/corrupted ciphertext MUST fail authentication: corruption=$corruption",
                    decryptedTampered,
                )
            },
        )
    }

    @Test
    fun settingsStoreFailClosedUnderCorruptCiphertextsAndKeystoreFaults() {
        forAll(
            name = "settings_store_fail_closed_storage_pbt",
            config = PropertyConfig(iterations = 120, baseSeed = 0x544F_4B45_4E02L),
            generate = ::generateStorageActions,
            shrink = { actions, isFailing ->
                shrinkList(actions, maxSteps = 200, isFailing = isFailing)
            },
            check = ::verifyStorageActions,
        )
    }

    @Test
    fun backupExclusionInvariantHoldsAcrossArbitrarySettingsMutationsAndReinstalls() {
        forAll(
            name = "settings_backup_exclusion_invariant",
            config = PropertyConfig(iterations = 120, baseSeed = 0x544F_4B45_4E03L),
            generate = ::generateBackupActions,
            shrink = { actions, isFailing ->
                shrinkList(actions, maxSteps = 200, isFailing = isFailing)
            },
            check = ::verifyBackupExclusionActions,
        )
    }

    private class StorageModel(
        val provider: FaultyKeyProvider,
        val cipher: AesGcmTokenCipher,
        val store: SettingsStore,
        val localPrefs: android.content.SharedPreferences,
        var expectedHost: String = "",
        var expectedPort: Int = 7501,
        var expectedToken: String = "",
        var storedIsCorruptOrInvalidated: Boolean = false,
        var storedIsLegacyPlaintext: Boolean = false,
    )

    private fun verifyStorageActions(actions: List<StorageAction>) {
        clearAllPrefs()
        val provider = FaultyKeyProvider()
        val cipher = AesGcmTokenCipher(provider)
        val store = SettingsStore(context, tokenCipher = cipher)
        val localPrefs =
            context.getSharedPreferences(SettingsStore.LOCAL_PREFS_NAME, Context.MODE_PRIVATE)
        val backupPrefs =
            context.getSharedPreferences(SettingsStore.PREFS_NAME, Context.MODE_PRIVATE)
        val model = StorageModel(provider, cipher, store, localPrefs)

        for (action in actions) {
            applyStorageAction(model, action)
            assertFalse(backupPrefs.contains("vm_token"))
            assertFalse(backupPrefs.contains("vm_host"))
            assertFalse(backupPrefs.contains("vm_port"))
        }
    }

    private fun applyStorageAction(model: StorageModel, action: StorageAction) {
        when (action) {
            is StorageAction.SaveConnection -> applySaveConnection(model, action)
            StorageAction.LoadConnection -> applyLoadConnection(model)
            is StorageAction.CorruptToken -> applyCorruptToken(model, action)
            is StorageAction.InjectLegacyPlaintextToken -> applyInjectLegacyPlaintext(model, action)
            StorageAction.TransientKeystoreFailure -> model.provider.failNextLookups = 1
            StorageAction.RotateKeystoreKey -> {
                model.provider.rotateKey()
                if (model.localPrefs.contains("vm_token") && !model.storedIsLegacyPlaintext) {
                    model.storedIsCorruptOrInvalidated = true
                }
            }
            is StorageAction.TogglePermanentOutage -> model.provider.permanentOutage = action.outage
        }
    }

    private fun applySaveConnection(model: StorageModel, action: StorageAction.SaveConnection) {
        model.store.saveConnection(
            ConnectionConfig(host = action.host, port = action.port, token = action.token),
        )
        model.expectedHost = action.host.trim()
        model.expectedPort = action.port
        val trimmed = action.token.trim()
        if (trimmed.isEmpty() || model.provider.permanentOutage) {
            assertFalse(
                "vm_token must be absent when blank or during Keystore outage",
                model.localPrefs.contains("vm_token"),
            )
            model.expectedToken = ""
        } else {
            val rawStored = model.localPrefs.getString("vm_token", null)
            assertNotNull("Expected encrypted token after save", rawStored)
            assertTrue(
                "Stored vm_token must carry enc:v1: prefix",
                rawStored!!.startsWith(AesGcmTokenCipher.PREFIX_V1),
            )
            if (trimmed.length >= 6) {
                assertFalse(
                    "Stored vm_token must never contain raw plaintext",
                    rawStored.contains(trimmed),
                )
            }
            model.expectedToken = trimmed
        }
        model.storedIsCorruptOrInvalidated = false
        model.storedIsLegacyPlaintext = false
    }

    private fun applyLoadConnection(model: StorageModel) {
        val permanentKeyOutage = model.provider.permanentOutage
        val transientKeyHiccup = !permanentKeyOutage && model.provider.failNextLookups > 0
        val rawBeforeLoad = model.localPrefs.getString("vm_token", null)
        val loaded = model.store.loadConnection()
        assertEquals(model.expectedHost, loaded.host)
        assertEquals(model.expectedPort, loaded.port)
        when {
            model.storedIsLegacyPlaintext -> verifyLegacyLoad(model, loaded.token)

            transientKeyHiccup && rawBeforeLoad != null && !model.storedIsCorruptOrInvalidated -> {
                assertEquals("", loaded.token)
                assertEquals(
                    "Transient Keystore hiccup must preserve stored encrypted vm_token",
                    rawBeforeLoad,
                    model.localPrefs.getString("vm_token", null),
                )
            }

            transientKeyHiccup && model.storedIsCorruptOrInvalidated -> {
                assertEquals("", loaded.token)
                // Structurally malformed ciphertexts fail before key lookup and are cleared
                // immediately; syntactically valid ciphertexts hit the transient key error and
                // stay preserved until the next healthy load clears them via AEADBadTagException.
                if (!model.localPrefs.contains("vm_token")) {
                    model.expectedToken = ""
                    model.storedIsCorruptOrInvalidated = false
                }
            }

            model.storedIsCorruptOrInvalidated ||
                (model.expectedToken.isNotEmpty() && permanentKeyOutage) -> {
                assertEquals("", loaded.token)
                assertFalse(
                    "Unreadable vm_token must be removed on load",
                    model.localPrefs.contains("vm_token"),
                )
                model.expectedToken = ""
                model.storedIsCorruptOrInvalidated = false
            }

            else -> assertEquals(model.expectedToken, loaded.token)
        }
    }

    private fun verifyLegacyLoad(model: StorageModel, loadedToken: String) {
        assertEquals(model.expectedToken, loadedToken)
        if (model.expectedToken.isEmpty()) {
            assertFalse(model.localPrefs.contains("vm_token"))
        } else if (!model.provider.permanentOutage) {
            val migrated = model.localPrefs.getString("vm_token", null)
            assertNotNull(migrated)
            assertTrue(
                "Legacy plaintext token must migrate to encrypted storage",
                migrated!!.startsWith(AesGcmTokenCipher.PREFIX_V1),
            )
            model.storedIsLegacyPlaintext = false
        }
    }

    private fun applyCorruptToken(model: StorageModel, action: StorageAction.CorruptToken) {
        val currentRaw = model.localPrefs.getString("vm_token", null)
        val baseCt =
            if (currentRaw != null && model.cipher.isEncrypted(currentRaw)) {
                currentRaw
            } else {
                AesGcmTokenCipher.PREFIX_V1 + "AAAA"
            }
        val tampered = applyCorruption(baseCt, action.corruption, model.provider)
        model.localPrefs.edit(commit = true) { putString("vm_token", tampered) }
        model.storedIsCorruptOrInvalidated = true
        model.storedIsLegacyPlaintext = false
    }

    private fun applyInjectLegacyPlaintext(
        model: StorageModel,
        action: StorageAction.InjectLegacyPlaintextToken,
    ) {
        val raw = action.token
        val legacy = if (raw.startsWith(AesGcmTokenCipher.PREFIX_V1)) "leg-$raw" else raw
        model.localPrefs.edit(commit = true) { putString("vm_token", legacy) }
        model.expectedToken = legacy.trim()
        model.storedIsLegacyPlaintext = true
        model.storedIsCorruptOrInvalidated = false
    }

    private fun verifyBackupExclusionActions(actions: List<BackupAction>) {
        clearAllPrefs()
        val provider = FaultyKeyProvider()
        val store = SettingsStore(context, tokenCipher = AesGcmTokenCipher(provider))
        val backupPrefs =
            context.getSharedPreferences(SettingsStore.PREFS_NAME, Context.MODE_PRIVATE)
        val localPrefs =
            context.getSharedPreferences(SettingsStore.LOCAL_PREFS_NAME, Context.MODE_PRIVATE)
        val secretsUsed = mutableSetOf<String>()

        for (action in actions) {
            var legacyUnmigratedSeeded = false
            when (action) {
                is BackupAction.SaveConnection -> {
                    if (action.token.trim().length >= 8) secretsUsed += action.token.trim()
                    store.saveConnection(ConnectionConfig(action.host, action.port, action.token))
                }

                is BackupAction.SaveDebugSharing -> store.saveDebugSharingSettings(action.settings)

                BackupAction.LoadDebugSharing -> store.loadDebugSharingSettings()

                is BackupAction.SaveDebugUpload ->
                    store.saveLastDebugUpload(
                        DebugDumpUploadResponse(
                            ok = true,
                            dumpId = action.dumpId,
                            remoteDir = action.remoteDir,
                            latestSymlink = "${action.remoteDir}/latest",
                            files = emptyList(),
                        ),
                        uploadedAt = action.ts,
                    )

                BackupAction.LoadDebugUpload -> store.loadLastDebugUpload()

                is BackupAction.SeedLegacyBackupDebugKeys -> {
                    // Simulate legacy app version keys in backup prefs, then immediately trigger
                    // load/save migration and verify every legacy key is stripped from backup.
                    backupPrefs.edit(commit = true) {
                        putBoolean("debug_sharing_enabled", action.enabled)
                        putBoolean("debug_remote_inspection", action.enabled)
                        putBoolean("debug_remote_control", action.enabled)
                        putBoolean("debug_remote_recording", action.enabled)
                        putString("debug_last_dump_id", action.dumpId)
                        putLong("debug_last_uploaded_at", 42_000L)
                    }
                    store.loadDebugSharingSettings()
                    store.loadLastDebugUpload()
                    legacyUnmigratedSeeded = false
                }

                is BackupAction.SaveNonSecretProfile -> {
                    store.saveSshProfile(
                        SshProfile(
                            host = action.host,
                            username = action.user,
                            authMethod = action.auth,
                        ),
                    )
                    store.saveAppTheme(action.theme)
                    store.savePtyTheme(action.ptyTheme)
                    store.saveLastTabId(action.tabId)
                    store.saveLastCwd(action.host, action.cwd)
                }

                is BackupAction.SaveAppUpdate -> {
                    store.saveLastAppUpdateCheck(action.tag, action.ts)
                    store.saveDismissedAppUpdateTag(action.dismissed)
                }

                BackupAction.SimulateBackupOnlyReinstall -> {
                    // Mimic Android Auto Backup restoring ONLY agentsterm_prefs.xml on a fresh
                    // device (agentsterm_local_prefs.xml is excluded from backup).
                    localPrefs.edit(commit = true) { clear() }
                    val restoredStore =
                        SettingsStore(context, tokenCipher = AesGcmTokenCipher(FaultyKeyProvider()))
                    val conn = restoredStore.loadConnection()
                    val debug = restoredStore.loadDebugSharingSettings()
                    val upload = restoredStore.loadLastDebugUpload()

                    assertEquals("Reinstall must not restore bearer token", "", conn.token)
                    assertFalse("Reinstall must start with debug sharing off", debug.enabled)
                    assertFalse(
                        "Reinstall must start with remote inspection off",
                        debug.remoteInspectionEnabled,
                    )
                    assertFalse(
                        "Reinstall must start with remote control off",
                        debug.remoteControlEnabled,
                    )
                    assertFalse(
                        "Reinstall must start with remote recording off",
                        debug.remoteRecordingEnabled,
                    )
                    assertNull(
                        "Reinstall must not restore debug upload metadata",
                        upload.lastDumpId,
                    )
                }
            }

            if (!legacyUnmigratedSeeded) {
                assertBackupPrefsContainZeroSecretsOrRemoteKeys(backupPrefs.all, secretsUsed)
            }
        }
    }

    private fun assertBackupPrefsContainZeroSecretsOrRemoteKeys(
        allBackupEntries: Map<String, *>,
        secretsUsed: Set<String>,
    ) {
        for (forbiddenKey in FORBIDDEN_BACKUP_KEYS) {
            assertFalse(
                "Forbidden local/secret key '$forbiddenKey' appeared in backed-up agentsterm_prefs!",
                allBackupEntries.containsKey(forbiddenKey),
            )
        }
        for ((key, value) in allBackupEntries) {
            val lowerKey = key.lowercase()
            assertFalse(
                "Suspicious secret key '$key' appeared in backed-up agentsterm_prefs",
                FORBIDDEN_KEY_SUBSTRINGS.any { lowerKey.contains(it) },
            )
            val strVal = value?.toString().orEmpty()
            for (secret in secretsUsed) {
                assertFalse(
                    "Bearer token secret leaked into backed-up pref '$key'",
                    strVal.contains(secret),
                )
            }
        }
    }

    private fun applyCorruption(
        validCiphertext: String,
        corruption: CipherCorruption,
        provider: FaultyKeyProvider,
    ): String {
        val rawEncoded = validCiphertext.removePrefix(AesGcmTokenCipher.PREFIX_V1)
        val rawBytes = runCatching {
            Base64.decode(rawEncoded, Base64.NO_WRAP)
        }
            .getOrElse { ByteArray(0) }
        return when (corruption) {
            is CipherCorruption.BitFlip -> {
                if (rawBytes.isEmpty()) return validCiphertext
                val copy = rawBytes.copyOf()
                val idx = corruption.byteIdx.floorMod(copy.size)
                copy[idx] = (copy[idx].toInt() xor corruption.bitMask).toByte()
                AesGcmTokenCipher.PREFIX_V1 + Base64.encodeToString(copy, Base64.NO_WRAP)
            }

            is CipherCorruption.Truncate -> {
                val targetLen =
                    if (rawBytes.isEmpty()) 0 else corruption.newLength.floorMod(rawBytes.size)
                val truncated = rawBytes.copyOf(targetLen)
                AesGcmTokenCipher.PREFIX_V1 + Base64.encodeToString(truncated, Base64.NO_WRAP)
            }

            is CipherCorruption.AppendBytes -> {
                val extended = rawBytes + corruption.extra
                AesGcmTokenCipher.PREFIX_V1 + Base64.encodeToString(extended, Base64.NO_WRAP)
            }

            is CipherCorruption.ReplaceRaw -> corruption.value

            CipherCorruption.RotateKey -> {
                provider.rotateKey()
                validCiphertext
            }
        }
    }

    private fun generateArbitraryToken(rng: PbtRng): String =
        when (rng.nextInt(6)) {
            0 -> ""
            1 -> "tok_${rng.nextAsciiWord(6, 24)}"
            2 -> "${AesGcmTokenCipher.PREFIX_V1}${rng.nextAsciiWord(4, 16)}"
            3 -> "unicode-🔑-${rng.nextAsciiWord(4, 12)}-漢字"
            4 -> "x".repeat(rng.nextInt(64, 512))
            else ->
                buildString {
                    repeat(rng.nextInt(1, 40)) {
                        append(TOKEN_CHAR_POOL[rng.nextInt(TOKEN_CHAR_POOL.length)])
                    }
                }
        }

    private fun generateCipherCorruption(rng: PbtRng): CipherCorruption =
        when (rng.nextInt(5)) {
            0 -> CipherCorruption.BitFlip(rng.nextInt(0, 128), 1 shl rng.nextInt(0, 8))
            1 -> CipherCorruption.Truncate(rng.nextInt(0, 64))
            2 ->
                CipherCorruption.AppendBytes(
                    ByteArray(rng.nextInt(1, 16)) { rng.nextInt(0, 256).toByte() },
                )
            3 ->
                CipherCorruption.ReplaceRaw(
                    rng.pick(
                        listOf(
                            AesGcmTokenCipher.PREFIX_V1,
                            "${AesGcmTokenCipher.PREFIX_V1}!!!invalid-base64!!!",
                            "${AesGcmTokenCipher.PREFIX_V1}AA==",
                            "plaintext-without-prefix",
                            "enc:v2:AAAA",
                            "",
                        ),
                    ),
                )
            else -> CipherCorruption.RotateKey
        }

    private fun generateEncryptedCipherCorruption(rng: PbtRng): CipherCorruption =
        when (rng.nextInt(5)) {
            0 -> CipherCorruption.BitFlip(rng.nextInt(0, 128), 1 shl rng.nextInt(0, 8))
            1 -> CipherCorruption.Truncate(rng.nextInt(0, 64))
            2 ->
                CipherCorruption.AppendBytes(
                    ByteArray(rng.nextInt(1, 16)) { rng.nextInt(0, 256).toByte() },
                )
            3 ->
                CipherCorruption.ReplaceRaw(
                    rng.pick(
                        listOf(
                            AesGcmTokenCipher.PREFIX_V1,
                            "${AesGcmTokenCipher.PREFIX_V1}!!!invalid-base64!!!",
                            "${AesGcmTokenCipher.PREFIX_V1}AA==",
                            "${AesGcmTokenCipher.PREFIX_V1}" +
                                Base64.encodeToString(byteArrayOf(12, 1, 2, 3), Base64.NO_WRAP),
                            "${AesGcmTokenCipher.PREFIX_V1}" +
                                Base64.encodeToString(ByteArray(40) { 0x5A }, Base64.NO_WRAP),
                        ),
                    ),
                )
            else -> CipherCorruption.RotateKey
        }

    private fun generateStorageActions(rng: PbtRng): List<StorageAction> {
        val count = rng.nextInt(5, 22)
        return List(count) {
            rng.weighted(
                listOf(
                    28 to
                        {
                            StorageAction.SaveConnection(
                                host = rng.pick(listOf("100.71.219.26", "dev-vm.tail1234.ts.net")),
                                port = rng.pick(listOf(7501, 7502)),
                                token =
                                    if (rng.chance(1, 5)) "   " else generateArbitraryToken(rng),
                            )
                        },
                    24 to { StorageAction.LoadConnection },
                    16 to { StorageAction.CorruptToken(generateEncryptedCipherCorruption(rng)) },
                    10 to
                        {
                            StorageAction.InjectLegacyPlaintextToken(
                                if (rng.chance(1, 4)) "  "
                                else "legacy-${rng.nextAsciiWord(6, 16)}",
                            )
                        },
                    8 to { StorageAction.TransientKeystoreFailure },
                    7 to { StorageAction.RotateKeystoreKey },
                    7 to { StorageAction.TogglePermanentOutage(rng.nextBoolean()) },
                ),
            )
        }
    }

    private fun generateBackupActions(rng: PbtRng): List<BackupAction> {
        val count = rng.nextInt(6, 24)
        return List(count) {
            rng.weighted(
                listOf(
                    20 to
                        {
                            BackupAction.SaveConnection(
                                host = "100.64.${rng.nextInt(10)}.${rng.nextInt(250)}",
                                port = 7501,
                                token = "secret-bearer-${rng.nextAsciiWord(8, 20)}",
                            )
                        },
                    18 to
                        {
                            BackupAction.SaveDebugSharing(
                                DebugSharingSettings(
                                    enabled = rng.nextBoolean(),
                                    includeScreenshot = rng.nextBoolean(),
                                    includeLogcat = rng.nextBoolean(),
                                    autoUploadOnError = rng.nextBoolean(),
                                    remoteInspectionEnabled = rng.nextBoolean(),
                                    remoteControlEnabled = rng.nextBoolean(),
                                    remoteRecordingEnabled = rng.nextBoolean(),
                                ),
                            )
                        },
                    10 to { BackupAction.LoadDebugSharing },
                    12 to
                        {
                            BackupAction.SaveDebugUpload(
                                dumpId = "dump-${rng.nextAsciiWord(4, 10)}",
                                remoteDir =
                                    "/home/user/.agents-term/debug/${rng.nextAsciiWord(4, 8)}",
                                ts = rng.nextInt(1, 1_000_000).toLong(),
                            )
                        },
                    6 to { BackupAction.LoadDebugUpload },
                    10 to
                        {
                            BackupAction.SeedLegacyBackupDebugKeys(
                                enabled = rng.nextBoolean(),
                                dumpId = "legacy-${rng.nextAsciiWord(4, 8)}",
                            )
                        },
                    10 to
                        {
                            BackupAction.SaveNonSecretProfile(
                                host = "dev-vm.tail1234.ts.net",
                                user = "ned",
                                auth = rng.pick(SshAuthMethod.entries),
                                theme = rng.pick(AppThemeId.entries),
                                ptyTheme = rng.pick(PtyTheme.entries),
                                tabId =
                                    if (rng.nextBoolean()) "tab-${rng.nextAsciiWord()}" else null,
                                cwd = if (rng.nextBoolean()) "/home/ned/proj" else null,
                            )
                        },
                    6 to
                        {
                            BackupAction.SaveAppUpdate(
                                tag = "v0.4.${rng.nextInt(1, 999)}",
                                ts = rng.nextInt(1, 1_000_000).toLong(),
                                dismissed = if (rng.nextBoolean()) "v0.4.1" else null,
                            )
                        },
                    8 to { BackupAction.SimulateBackupOnlyReinstall },
                ),
            )
        }
    }

    private fun Int.floorMod(mod: Int): Int = ((this % mod) + mod) % mod

    private companion object {
        const val TOKEN_CHAR_POOL =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_.:/+=\n\t\u0000"

        val FORBIDDEN_BACKUP_KEYS =
            setOf(
                "vm_host",
                "vm_port",
                "vm_token",
                "debug_sharing_enabled",
                "debug_include_screenshot",
                "debug_include_logcat",
                "debug_auto_upload_errors",
                "debug_remote_inspection",
                "debug_remote_control",
                "debug_remote_recording",
                "debug_last_dump_id",
                "debug_last_remote_dir",
                "debug_last_symlink",
                "debug_last_uploaded_at",
                "app_update_latest_tag",
                "app_update_last_check_ms",
                "app_update_dismissed_tag",
            )

        val FORBIDDEN_KEY_SUBSTRINGS =
            listOf("token", "password", "passphrase", "private_key", "secret")
    }
}
