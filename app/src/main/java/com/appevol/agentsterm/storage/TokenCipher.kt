package com.appevol.agentsterm.storage

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.Security
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts and decrypts device-local secrets (such as the VM pairing bearer token) before they are
 * persisted in SharedPreferences.
 */
interface TokenCipher {
    /**
     * Encrypts [plaintext] into a versioned string payload, or returns null if encryption fails.
     */
    fun encrypt(plaintext: String): String?

    /** Decrypts [ciphertext] produced by [encrypt], or returns null if corrupt or invalidated. */
    fun decrypt(ciphertext: String): String?

    /** Returns true when [stored] carries the encrypted payload prefix produced by this cipher. */
    fun isEncrypted(stored: String): Boolean
}

/** Supplies the symmetric AES-256 key used by [AesGcmTokenCipher]. */
interface SecretKeyProvider {
    /** Returns the existing key, creating one when [createIfMissing] is true. */
    fun getKey(createIfMissing: Boolean): SecretKey?

    /** Deletes the key so a subsequent save can generate a fresh one after invalidation. */
    fun deleteKey()
}

/**
 * Direct `AndroidKeyStore` key provider backed by an AES-256-GCM key (`minSdk = 24`).
 *
 * Avoids the deprecated `androidx.security:security-crypto` / `EncryptedSharedPreferences` library.
 */
class AndroidKeyStoreKeyProvider(
    private val alias: String = DEFAULT_KEY_ALIAS,
) : SecretKeyProvider {
    @Synchronized
    override fun getKey(createIfMissing: Boolean): SecretKey? {
        val keyStore = loadKeyStore() ?: return null
        val existing = runCatching { keyStore.getKey(alias, null) as? SecretKey }.getOrNull()
        if (existing != null) return existing
        if (!createIfMissing) return null

        return runCatching {
            val generator =
                KeyGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_AES,
                    ANDROID_KEYSTORE_PROVIDER,
                )
            val spec =
                KeyGenParameterSpec.Builder(
                        alias,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                    )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(KEY_SIZE_BITS)
                    .build()
            generator.init(spec)
            generator.generateKey()
        }
            .getOrNull()
    }

    @Synchronized
    override fun deleteKey() {
        runCatching {
            val keyStore = loadKeyStore() ?: return
            if (keyStore.containsAlias(alias)) {
                keyStore.deleteEntry(alias)
            }
        }
    }

    private fun loadKeyStore(): KeyStore? = runCatching {
        KeyStore.getInstance(ANDROID_KEYSTORE_PROVIDER).apply { load(null) }
    }
        .getOrNull()

    companion object {
        const val ANDROID_KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val DEFAULT_KEY_ALIAS = "agentsterm_vm_token_aes_gcm_v1"
        private const val KEY_SIZE_BITS = 256
    }
}

/**
 * Process-scoped in-memory AES-256 key provider used only in Robolectric JVM unit tests where the
 * AndroidKeyStore JCA provider is not installed. Never used on real Android devices or emulators.
 */
internal class InMemorySecretKeyProvider : SecretKeyProvider {
    @Volatile private var key: SecretKey? = null

    @Synchronized
    override fun getKey(createIfMissing: Boolean): SecretKey? {
        key?.let {
            return it
        }
        if (!createIfMissing) return null
        val generator = KeyGenerator.getInstance("AES").apply { init(256) }
        return generator.generateKey().also { key = it }
    }

    @Synchronized
    override fun deleteKey() {
        key = null
    }
}

/**
 * AES/GCM/NoPadding implementation of [TokenCipher].
 *
 * Payload format: `enc:v1:<base64([ivLen:1][iv:ivLen][ciphertext+gcmTag])>`.
 */
class AesGcmTokenCipher(
    private val keyProvider: SecretKeyProvider,
) : TokenCipher {

    override fun isEncrypted(stored: String): Boolean = stored.startsWith(PREFIX_V1)

    override fun encrypt(plaintext: String): String? {
        encryptOnce(plaintext)?.let {
            return it
        }
        // Recover cleanly from lock-screen or OEM Keystore invalidation by rotating the key once.
        keyProvider.deleteKey()
        return encryptOnce(plaintext)
    }

    override fun decrypt(ciphertext: String): String? {
        if (!isEncrypted(ciphertext)) return null
        val encoded = ciphertext.removePrefix(PREFIX_V1)
        if (encoded.isEmpty()) return null

        val payload =
            try {
                Base64.decode(encoded, Base64.NO_WRAP)
            } catch (_: IllegalArgumentException) {
                return null
            }
        if (payload.size < 1 + MIN_IV_BYTES + GCM_TAG_BYTES) return null

        val ivLen = payload[0].toInt() and 0xFF
        if (ivLen !in MIN_IV_BYTES..MAX_IV_BYTES) return null
        val cipherOffset = 1 + ivLen
        if (payload.size < cipherOffset + GCM_TAG_BYTES) return null

        val iv = payload.copyOfRange(1, cipherOffset)
        val encryptedBytes = payload.copyOfRange(cipherOffset, payload.size)

        val key = keyProvider.getKey(createIfMissing = false) ?: return null
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(AAD_BYTES)
            String(cipher.doFinal(encryptedBytes), Charsets.UTF_8)
        } catch (e: GeneralSecurityException) {
            if (isKeyInvalidated(e)) {
                keyProvider.deleteKey()
            }
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun encryptOnce(plaintext: String): String? {
        val key = keyProvider.getKey(createIfMissing = true) ?: return null
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            // Let the provider (AndroidKeyStore / SunJCE) generate a fresh random IV.
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            if (iv == null || iv.size !in MIN_IV_BYTES..MAX_IV_BYTES) return null
            cipher.updateAAD(AAD_BYTES)
            val encryptedBytes = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            val payload = ByteArray(1 + iv.size + encryptedBytes.size)
            payload[0] = iv.size.toByte()
            System.arraycopy(iv, 0, payload, 1, iv.size)
            System.arraycopy(encryptedBytes, 0, payload, 1 + iv.size, encryptedBytes.size)
            PREFIX_V1 + Base64.encodeToString(payload, Base64.NO_WRAP)
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun isKeyInvalidated(error: GeneralSecurityException): Boolean =
        error is KeyPermanentlyInvalidatedException || error is UnrecoverableKeyException

    companion object {
        const val PREFIX_V1 = "enc:v1:"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
        private const val MIN_IV_BYTES = 12
        private const val MAX_IV_BYTES = 16
        private val AAD_BYTES = "agentsterm:vm_token:v1".toByteArray(Charsets.UTF_8)

        private val robolectricKeyProvider by lazy { InMemorySecretKeyProvider() }

        fun default(): TokenCipher {
            val provider: SecretKeyProvider =
                if (
                    Security.getProvider(AndroidKeyStoreKeyProvider.ANDROID_KEYSTORE_PROVIDER) ==
                        null && Build.FINGERPRINT == "robolectric"
                ) {
                    robolectricKeyProvider
                } else {
                    AndroidKeyStoreKeyProvider()
                }
            return AesGcmTokenCipher(provider)
        }
    }
}
