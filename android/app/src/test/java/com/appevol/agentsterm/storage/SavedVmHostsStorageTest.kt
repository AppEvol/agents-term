package com.appevol.agentsterm.storage

import android.content.Context
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import com.appevol.agentsterm.connect.SshAuthMethod
import com.appevol.agentsterm.connect.SshProfile
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.MAX_SAVED_VM_HOSTS
import com.appevol.agentsterm.data.SavedVmHost
import java.security.ProviderException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SavedVmHostsStorageTest {

    private lateinit var context: Context

    private class TestKeyProvider(
        var key: SecretKey? = newAes256Key(),
        var transientException: RuntimeException? = null,
    ) : SecretKeyProvider {
        override fun getKey(createIfMissing: Boolean): SecretKey? {
            transientException?.let { throw it }
            return key ?: if (createIfMissing) newAes256Key().also { key = it } else null
        }

        override fun deleteKey() {
            key = null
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
    fun savedVmTokensAreEncryptedInLocalPrefsAndNeverWrittenToBackupPrefs() {
        val cipher = AesGcmTokenCipher(TestKeyProvider())
        val store = SettingsStore(context, tokenCipher = cipher)
        val backedUpPrefs =
            context.getSharedPreferences(SettingsStore.PREFS_NAME, Context.MODE_PRIVATE)
        val localPrefs =
            context.getSharedPreferences(SettingsStore.LOCAL_PREFS_NAME, Context.MODE_PRIVATE)

        assertTrue(
            store.saveVmHost(
                SavedVmHost(
                    host = "100.89.152.76",
                    port = 7501,
                    token = "thinktower-secret-token",
                    hostname = "ned-thinkstation-p360-tower",
                    sshHost = "ned-thinkstation-p360-tower.tail1234.ts.net",
                    sshUsername = "ned",
                    sshPort = 22,
                    sshAuthMethodKey = SshAuthMethod.TAILSCALE_SSH.storageKey,
                    lastConnectedAtMs = 1_000L,
                ),
            ),
        )

        val backupJson = backedUpPrefs.getString("saved_vm_hosts", null)
        assertNotNull(backupJson)
        assertFalse(
            "Backed-up prefs must never contain bearer tokens",
            backupJson!!.contains("thinktower-secret-token"),
        )
        val encryptedLocalToken = localPrefs.getString("saved_vm_token_100.89.152.76:7501", null)
        assertNotNull(encryptedLocalToken)
        assertTrue(encryptedLocalToken!!.startsWith(AesGcmTokenCipher.PREFIX_V1))
        assertFalse(encryptedLocalToken.contains("thinktower-secret-token"))

        val loaded = store.loadSavedVmHosts()
        assertEquals(1, loaded.size)
        val item = loaded.single()
        assertEquals("100.89.152.76", item.host)
        assertEquals(7501, item.port)
        assertEquals("thinktower-secret-token", item.token)
        assertEquals("ned-thinkstation-p360-tower", item.hostname)
        assertEquals("ned-thinkstation-p360-tower.tail1234.ts.net", item.sshHost)
        assertEquals("ned", item.sshUsername)
    }

    @Test
    fun legacySingleVmInstallationSeedsAndPreservesFirstHostWhenSecondVmIsAdded() {
        val cipher = AesGcmTokenCipher(TestKeyProvider())
        val store = SettingsStore(context, tokenCipher = cipher)

        // Simulate a user upgrading from a single-VM build.
        store.saveConnection(
            ConnectionConfig(host = "100.89.152.76", port = 7501, token = "tok-tower"),
        )
        store.saveSshProfile(
            SshProfile(
                host = "100.89.152.76",
                username = "ned",
                authMethod = SshAuthMethod.TAILSCALE_SSH,
            ),
        )

        val seeded = store.loadSavedVmHosts()
        assertEquals(1, seeded.size)
        assertEquals("100.89.152.76", seeded[0].host)
        assertEquals("tok-tower", seeded[0].token)
        assertEquals("ned", seeded[0].sshUsername)

        // Connecting to a second VM must keep the first VM and its encrypted token.
        store.saveVmHost(
            SavedVmHost(
                host = "100.96.232.23",
                port = 7501,
                token = "tok-pi",
                hostname = "raspberrypi",
                lastConnectedAtMs = 5_000L,
            ),
        )

        val hosts = store.loadSavedVmHosts()
        assertEquals(2, hosts.size)
        assertEquals("100.96.232.23", hosts[0].host)
        assertEquals("tok-pi", hosts[0].token)
        assertEquals("100.89.152.76", hosts[1].host)
        assertEquals("tok-tower", hosts[1].token)
    }

    @Test
    fun upsertMergesMetadataCaseInsensitivelyAndEvictionCleansOldEncryptedTokens() {
        val cipher = AesGcmTokenCipher(TestKeyProvider())
        val store = SettingsStore(context, tokenCipher = cipher)
        val localPrefs =
            context.getSharedPreferences(SettingsStore.LOCAL_PREFS_NAME, Context.MODE_PRIVATE)

        // Save MAX_SAVED_VM_HOSTS + 2 VMs; oldest 2 must be evicted along with their local tokens.
        for (i in 1..(MAX_SAVED_VM_HOSTS + 2)) {
            store.saveVmHost(
                SavedVmHost(
                    host = "vm-$i.tail1234.ts.net",
                    port = 7501,
                    token = "tok-$i",
                    hostname = "vm-$i",
                    sshUsername = "user$i",
                    lastConnectedAtMs = i * 1_000L,
                ),
            )
        }

        val hosts = store.loadSavedVmHosts()
        assertEquals(MAX_SAVED_VM_HOSTS, hosts.size)
        assertEquals("vm-${MAX_SAVED_VM_HOSTS + 2}.tail1234.ts.net", hosts.first().host)
        assertFalse(localPrefs.contains("saved_vm_token_vm-1.tail1234.ts.net:7501"))
        assertFalse(localPrefs.contains("saved_vm_token_vm-2.tail1234.ts.net:7501"))
        assertTrue(localPrefs.contains("saved_vm_token_vm-3.tail1234.ts.net:7501"))

        // Metadata-only update with uppercase host deduplicates and preserves token + SSH fields.
        store.saveVmHost(
            SavedVmHost(
                host = "VM-3.TAIL1234.TS.NET",
                port = 7501,
                token = "",
                hostname = "vm-3-renamed",
                lastConnectedAtMs = 999_000L,
            ),
        )
        val updated = store.loadSavedVmHosts()
        assertEquals(MAX_SAVED_VM_HOSTS, updated.size)
        assertEquals("vm-3-renamed", updated.first().hostname)
        assertEquals("tok-3", updated.first().token)
        assertEquals("user3", updated.first().sshUsername)
    }

    @Test
    fun removeSavedVmHostDeletesMetadataAndLocalTokenWithoutReseeding() {
        val cipher = AesGcmTokenCipher(TestKeyProvider())
        val store = SettingsStore(context, tokenCipher = cipher)
        val localPrefs =
            context.getSharedPreferences(SettingsStore.LOCAL_PREFS_NAME, Context.MODE_PRIVATE)

        store.saveConnection(ConnectionConfig(host = "100.96.232.23", port = 7501, token = "tok"))
        store.removeSavedVmHost("100.96.232.23", 7501)

        assertTrue(store.loadSavedVmHosts().isEmpty())
        assertFalse(localPrefs.contains("saved_vm_token_100.96.232.23:7501"))
    }

    @Test
    fun transientKeystoreErrorPreservesSavedVmTokenAndPermanentFailureFailsClosed() {
        val provider = TestKeyProvider()
        val cipher = AesGcmTokenCipher(provider)
        val store = SettingsStore(context, tokenCipher = cipher)
        val localPrefs =
            context.getSharedPreferences(SettingsStore.LOCAL_PREFS_NAME, Context.MODE_PRIVATE)

        store.saveVmHost(
            SavedVmHost(
                host = "raspberrypi",
                port = 7501,
                token = "pi-secret",
                hostname = "raspberrypi",
                lastConnectedAtMs = 1_000L,
            ),
        )
        val savedCiphertext = localPrefs.getString("saved_vm_token_raspberrypi:7501", null)
        assertNotNull(savedCiphertext)

        provider.transientException = ProviderException("busy")
        assertEquals("", store.loadSavedVmHosts().single().token)
        assertEquals(savedCiphertext, localPrefs.getString("saved_vm_token_raspberrypi:7501", null))

        provider.transientException = null
        assertEquals("pi-secret", store.loadSavedVmHosts().single().token)

        // Permanent encryption failure returns false and never writes plaintext.
        val failingCipher =
            object : TokenCipher {
                override fun encrypt(plaintext: String): String? = null

                override fun decrypt(ciphertext: String): String? = null

                override fun isEncrypted(stored: String): Boolean =
                    stored.startsWith(AesGcmTokenCipher.PREFIX_V1)
            }
        val failingStore = SettingsStore(context, tokenCipher = failingCipher)
        assertFalse(
            failingStore.saveVmHost(
                SavedVmHost(
                    host = "new-vm",
                    port = 7501,
                    token = "plain-nope",
                    lastConnectedAtMs = 2_000L,
                ),
            ),
        )
        assertFalse(localPrefs.contains("saved_vm_token_new-vm:7501"))
    }

    @Test
    fun lastTabIdIsScopedPerVmWithLegacyFallbackForActiveHost() {
        val store = SettingsStore(context, tokenCipher = AesGcmTokenCipher(TestKeyProvider()))
        store.saveConnection(ConnectionConfig(host = "thinktower", port = 7501, token = "tok"))
        store.saveLastTabId("legacy-tab-1")

        // Active host falls back to legacy tab ID; another host does not inherit it.
        assertEquals("legacy-tab-1", store.loadLastTabId("thinktower", 7501))
        assertNull(store.loadLastTabId("raspberrypi", 7501))

        store.saveLastTabId("thinktower", 7501, "tab-tower")
        store.saveLastTabId("raspberrypi", 7501, "tab-pi")
        assertEquals("tab-tower", store.loadLastTabId("thinktower", 7501))
        assertEquals("tab-pi", store.loadLastTabId("raspberrypi", 7501))
    }
}
