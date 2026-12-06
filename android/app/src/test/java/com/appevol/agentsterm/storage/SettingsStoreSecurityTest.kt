package com.appevol.agentsterm.storage

import android.content.Context
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.util.Base64
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.DebugDumpUploadResponse
import com.appevol.agentsterm.debug.DebugSharingSettings
import java.security.InvalidKeyException
import java.security.ProviderException
import javax.crypto.AEADBadTagException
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingsStoreSecurityTest {

    private lateinit var context: Context

    private class TestKeyProvider(
        var key: SecretKey? = newAes256Key(),
        var failFirstKeyLookup: Boolean = false,
        var transientException: RuntimeException? = null,
    ) : SecretKeyProvider {
        var deleteCount: Int = 0

        override fun getKey(createIfMissing: Boolean): SecretKey? {
            transientException?.let { throw it }
            if (failFirstKeyLookup) {
                failFirstKeyLookup = false
                return null
            }
            key?.let {
                return it
            }
            if (!createIfMissing) return null
            return newAes256Key().also { key = it }
        }

        override fun deleteKey() {
            deleteCount++
            key = null
        }

        fun rotateKey() {
            key = newAes256Key()
        }

        companion object {
            fun newAes256Key(): SecretKey =
                KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        }
    }

    @Before
    fun clearPrefs() {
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
    }

    @Test
    fun aesGcmTokenCipherEncryptsWithRandomIvAndRoundTrips() {
        val provider = TestKeyProvider()
        val cipher = AesGcmTokenCipher(provider)
        val store = SettingsStore(context, tokenCipher = cipher)

        val config = ConnectionConfig(host = "100.71.219.26", port = 7501, token = "bearer-secret")
        store.saveConnection(config)

        val localPrefs =
            context.getSharedPreferences(SettingsStore.LOCAL_PREFS_NAME, Context.MODE_PRIVATE)
        val firstRaw = localPrefs.getString("vm_token", null)
        assertNotNull(firstRaw)
        assertTrue(firstRaw!!.startsWith(AesGcmTokenCipher.PREFIX_V1))
        assertFalse(firstRaw.contains("bearer-secret"))
        assertEquals(config, store.loadConnection())

        // Re-saving the same token produces a different ciphertext because each encryption uses a
        // fresh random IV.
        store.saveConnection(config)
        val secondRaw = localPrefs.getString("vm_token", null)
        assertNotNull(secondRaw)
        assertNotEquals(firstRaw, secondRaw)
        assertEquals(config, store.loadConnection())
    }

    @Test
    fun legacyPlaintextTokenMigratesToEncryptedStorageOnLoad() {
        val localPrefs =
            context.getSharedPreferences(SettingsStore.LOCAL_PREFS_NAME, Context.MODE_PRIVATE)
        localPrefs.edit(commit = true) {
            putString("vm_host", "100.80.1.2")
            putInt("vm_port", 7501)
            putString("vm_token", "legacy-plain-token")
        }

        val store = SettingsStore(context, tokenCipher = AesGcmTokenCipher(TestKeyProvider()))
        val loaded = store.loadConnection()
        assertEquals("legacy-plain-token", loaded.token)
        assertEquals("100.80.1.2", loaded.host)

        val migrated = localPrefs.getString("vm_token", null)
        assertNotNull(migrated)
        assertTrue(migrated!!.startsWith(AesGcmTokenCipher.PREFIX_V1))
        assertFalse(migrated.contains("legacy-plain-token"))
        // Subsequent loads continue to decrypt the migrated token cleanly.
        assertEquals("legacy-plain-token", store.loadConnection().token)
    }

    @Test
    fun corruptedCiphertextFailsSafelyAndClearsUnreadableToken() {
        val provider = TestKeyProvider()
        val cipher = AesGcmTokenCipher(provider)
        val store = SettingsStore(context, tokenCipher = cipher)
        val localPrefs =
            context.getSharedPreferences(SettingsStore.LOCAL_PREFS_NAME, Context.MODE_PRIVATE)

        val validEncrypted = requireNotNull(cipher.encrypt("secret-token"))
        val rawBytes =
            Base64.decode(validEncrypted.removePrefix(AesGcmTokenCipher.PREFIX_V1), Base64.NO_WRAP)
        rawBytes[rawBytes.lastIndex] = (rawBytes[rawBytes.lastIndex].toInt() xor 0xFF).toByte()
        val tampered = AesGcmTokenCipher.PREFIX_V1 + Base64.encodeToString(rawBytes, Base64.NO_WRAP)

        val corruptedCases =
            listOf(
                AesGcmTokenCipher.PREFIX_V1,
                AesGcmTokenCipher.PREFIX_V1 + "!!!not-base64!!!",
                AesGcmTokenCipher.PREFIX_V1 +
                    Base64.encodeToString(byteArrayOf(12, 1, 2), Base64.NO_WRAP),
                tampered,
            )

        for (badValue in corruptedCases) {
            localPrefs.edit(commit = true) {
                putString("vm_host", "100.80.1.2")
                putInt("vm_port", 7501)
                putString("vm_token", badValue)
            }
            val loaded = store.loadConnection()
            assertEquals("Corrupted token must return empty string", "", loaded.token)
            assertEquals("100.80.1.2", loaded.host)
            assertFalse(
                "Corrupted token must be removed from localPrefs",
                localPrefs.contains("vm_token"),
            )
        }
    }

    @Test
    fun keystoreInvalidationClearsTokenAndAllowsCleanRecoveryOnNextSave() {
        val provider = TestKeyProvider()
        val cipher = AesGcmTokenCipher(provider)
        val store = SettingsStore(context, tokenCipher = cipher)
        val localPrefs =
            context.getSharedPreferences(SettingsStore.LOCAL_PREFS_NAME, Context.MODE_PRIVATE)

        store.saveConnection(ConnectionConfig(host = "100.80.1.2", port = 7501, token = "tok-1"))
        assertEquals("tok-1", store.loadConnection().token)

        // Simulate Keystore reset / key rotation.
        provider.rotateKey()
        assertEquals("", store.loadConnection().token)
        assertFalse(localPrefs.contains("vm_token"))

        // Re-pairing with a new token works cleanly.
        store.saveConnection(ConnectionConfig(host = "100.80.1.2", port = 7501, token = "tok-2"))
        assertEquals("tok-2", store.loadConnection().token)

        // Simulate key lookup failure on first encrypt attempt (recovers via deleteKey + retry).
        provider.failFirstKeyLookup = true
        store.saveConnection(ConnectionConfig(host = "100.80.1.2", port = 7501, token = "tok-3"))
        assertEquals(1, provider.deleteCount)
        assertEquals("tok-3", store.loadConnection().token)
    }

    @Test
    fun permanentEncryptionFailureNeverFallsBackToPlaintext() {
        val failingCipher =
            object : TokenCipher {
                override fun encrypt(plaintext: String): String? = null

                override fun decrypt(ciphertext: String): String? = null

                override fun isEncrypted(stored: String): Boolean =
                    stored.startsWith(AesGcmTokenCipher.PREFIX_V1)
            }
        val store = SettingsStore(context, tokenCipher = failingCipher)
        val localPrefs =
            context.getSharedPreferences(SettingsStore.LOCAL_PREFS_NAME, Context.MODE_PRIVATE)

        store.saveConnection(ConnectionConfig(host = "100.80.1.2", port = 7501, token = "secret"))
        assertTrue(store.lastTokenSaveFailed)
        assertFalse(
            store.saveConnectionChecked(
                ConnectionConfig(host = "100.80.1.2", port = 7501, token = "secret"),
            ),
        )
        assertTrue(store.lastTokenSaveFailed)
        assertFalse(localPrefs.contains("vm_token"))
        assertEquals("", store.loadConnection().token)
    }

    @Test
    fun transientKeystoreErrorsPreserveStoredTokenAndRecoverOnNextLoad() {
        val provider = TestKeyProvider()
        var injectedDecryptError: Throwable? = null
        val cipher =
            AesGcmTokenCipher(provider) { key, iv, encryptedBytes ->
                injectedDecryptError?.let { throw it }
                val jca = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
                jca.init(
                    javax.crypto.Cipher.DECRYPT_MODE,
                    key,
                    javax.crypto.spec.GCMParameterSpec(128, iv),
                )
                jca.updateAAD("agentsterm:vm_token:v1".toByteArray(Charsets.UTF_8))
                jca.doFinal(encryptedBytes)
            }
        val store = SettingsStore(context, tokenCipher = cipher)
        val localPrefs =
            context.getSharedPreferences(SettingsStore.LOCAL_PREFS_NAME, Context.MODE_PRIVATE)

        assertTrue(
            store.saveConnectionChecked(
                ConnectionConfig(host = "100.80.1.2", port = 7501, token = "survives-hiccup"),
            ),
        )
        assertFalse(store.lastTokenSaveFailed)
        val savedCiphertext = requireNotNull(localPrefs.getString("vm_token", null))

        // 1. Transient ProviderException during key lookup preserves stored ciphertext.
        provider.transientException = ProviderException("Keystore backend temporarily busy")
        assertEquals("", store.loadConnection().token)
        assertEquals(savedCiphertext, localPrefs.getString("vm_token", null))
        assertEquals(0, provider.deleteCount)

        // Recovers cleanly once Keystore is healthy again.
        provider.transientException = null
        assertEquals("survives-hiccup", store.loadConnection().token)

        // 2. Transient ProviderException / RuntimeException during Cipher decryption preserves
        // stored ciphertext and does not delete the key.
        for (transientErr in
            listOf(
                ProviderException("Keymaster IPC timeout"),
                IllegalStateException("Binder transaction failed"),
            )) {
            injectedDecryptError = transientErr
            assertEquals("", store.loadConnection().token)
            assertEquals(savedCiphertext, localPrefs.getString("vm_token", null))
            assertEquals(0, provider.deleteCount)
        }

        // Recovers cleanly once Cipher errors stop.
        injectedDecryptError = null
        assertEquals("survives-hiccup", store.loadConnection().token)
    }

    @Test
    fun permanentKeyAndCiphertextInvalidationExceptionsClearStoredToken() {
        val localPrefs =
            context.getSharedPreferences(SettingsStore.LOCAL_PREFS_NAME, Context.MODE_PRIVATE)

        val permanentCases =
            listOf(
                Triple("AEADBadTagException", AEADBadTagException("tag mismatch"), false),
                Triple(
                    "KeyPermanentlyInvalidatedException",
                    KeyPermanentlyInvalidatedException(),
                    true,
                ),
                Triple("InvalidKeyException", InvalidKeyException("bad key"), true),
                Triple("IllegalArgumentException", IllegalArgumentException("bad input"), false),
            )

        for ((label, failure, expectsKeyDelete) in permanentCases) {
            val provider = TestKeyProvider()
            val seedCipher = AesGcmTokenCipher(provider)
            val encrypted = requireNotNull(seedCipher.encrypt("tok-$label"))
            localPrefs.edit(commit = true) {
                putString("vm_host", "100.80.1.2")
                putInt("vm_port", 7501)
                putString("vm_token", encrypted)
            }

            val failingCipher = AesGcmTokenCipher(provider) { _, _, _ -> throw failure }
            val store = SettingsStore(context, tokenCipher = failingCipher)
            assertEquals("$label must fail closed", "", store.loadConnection().token)
            assertFalse(
                "$label must permanently clear vm_token",
                localPrefs.contains("vm_token"),
            )
            assertEquals(
                "$label deleteKey expectation mismatch",
                if (expectsKeyDelete) 1 else 0,
                provider.deleteCount,
            )
        }
    }

    @Test
    fun blankTokenRemovesStoredCredential() {
        val store = SettingsStore(context, tokenCipher = AesGcmTokenCipher(TestKeyProvider()))
        val localPrefs =
            context.getSharedPreferences(SettingsStore.LOCAL_PREFS_NAME, Context.MODE_PRIVATE)

        store.saveConnection(ConnectionConfig(host = "100.80.1.2", port = 7501, token = "tok"))
        assertTrue(localPrefs.contains("vm_token"))

        store.saveConnection(ConnectionConfig(host = "100.80.1.2", port = 7501, token = "   "))
        assertFalse(localPrefs.contains("vm_token"))
        assertEquals("", store.loadConnection().token)
    }

    @Test
    fun debugSharingTogglesLiveOnlyInLocalPrefsAndMigrateOutOfBackupPrefs() {
        val backedUpPrefs =
            context.getSharedPreferences(SettingsStore.PREFS_NAME, Context.MODE_PRIVATE)
        val localPrefs =
            context.getSharedPreferences(SettingsStore.LOCAL_PREFS_NAME, Context.MODE_PRIVATE)

        // Simulate legacy installation that previously wrote debug toggles into backed-up prefs.
        backedUpPrefs.edit(commit = true) {
            putBoolean("debug_sharing_enabled", true)
            putBoolean("debug_include_screenshot", false)
            putBoolean("debug_include_logcat", true)
            putBoolean("debug_auto_upload_errors", true)
            putBoolean("debug_remote_inspection", true)
            putBoolean("debug_remote_control", true)
            putBoolean("debug_remote_recording", true)
            putString("debug_last_dump_id", "dump-1")
            putString("debug_last_remote_dir", "/home/ned/.agents-term/debug/dump-1")
            putString("debug_last_symlink", "/home/ned/.agents-term/debug/latest")
            putLong("debug_last_uploaded_at", 12345L)
        }

        val store = SettingsStore(context, tokenCipher = AesGcmTokenCipher(TestKeyProvider()))
        val migrated = store.loadDebugSharingSettings()
        assertEquals(
            DebugSharingSettings(
                enabled = true,
                includeScreenshot = false,
                includeLogcat = true,
                autoUploadOnError = true,
                remoteInspectionEnabled = true,
                remoteControlEnabled = true,
                remoteRecordingEnabled = true,
            ),
            migrated,
        )

        val migratedUpload = store.loadLastDebugUpload()
        assertEquals("dump-1", migratedUpload.lastDumpId)
        assertEquals(12345L, migratedUpload.lastUploadedAt)

        // All debug keys must have been stripped from backed-up prefs and moved to localPrefs.
        for (key in
            listOf(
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
            )) {
            assertFalse("Key $key must not remain in backed-up prefs", backedUpPrefs.contains(key))
            assertTrue("Key $key must be stored in localPrefs", localPrefs.contains(key))
        }

        // Subsequent saves continue to write only to localPrefs.
        store.saveDebugSharingSettings(
            DebugSharingSettings(enabled = true, remoteControlEnabled = false),
        )
        store.saveLastDebugUpload(
            DebugDumpUploadResponse(
                ok = true,
                dumpId = "dump-2",
                remoteDir = "/tmp/d2",
                latestSymlink = "/tmp/latest",
                files = emptyList(),
            ),
            uploadedAt = 67890L,
        )
        assertFalse(backedUpPrefs.contains("debug_remote_control"))
        assertFalse(backedUpPrefs.contains("debug_last_dump_id"))
        assertEquals("dump-2", store.loadLastDebugUpload().lastDumpId)
    }

    @Test
    fun freshReinstallWithRestoredBackupPrefsStartsWithRemoteDebugTogglesDisabled() {
        val backedUpPrefs =
            context.getSharedPreferences(SettingsStore.PREFS_NAME, Context.MODE_PRIVATE)
        backedUpPrefs.edit(commit = true) { putString("ssh_host", "dev-vm") }

        val store = SettingsStore(context, tokenCipher = AesGcmTokenCipher(TestKeyProvider()))
        val debug = store.loadDebugSharingSettings()
        assertFalse(debug.enabled)
        assertFalse(debug.remoteInspectionEnabled)
        assertFalse(debug.remoteControlEnabled)
        assertFalse(debug.remoteRecordingEnabled)
        assertNull(store.loadLastDebugUpload().lastDumpId)
    }
}
