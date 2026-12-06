package com.appevol.agentsterm.storage

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.UserNotAuthenticatedException
import android.util.Base64
import java.security.GeneralSecurityException
import java.security.InvalidAlgorithmParameterException
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.Security
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.IllegalBlockSizeException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Outcome of decrypting a stored device-local secret. */
sealed interface TokenDecryptResult {
    data class Success(val plaintext: String) : TokenDecryptResult

    /**
     * Ciphertext is malformed/tampered or the Keystore key was permanently invalidated or deleted.
     * The stored ciphertext can never be decrypted and should be cleared.
     */
    data object PermanentlyInvalid : TokenDecryptResult

    /**
     * Keystore or crypto provider failed transiently (e.g. `ProviderException` / IPC hiccup).
     * Callers must fail closed for this load without permanently deleting the stored ciphertext.
     */
    data object TransientFailure : TokenDecryptResult
}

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

    /**
     * Decrypts [ciphertext], distinguishing permanent ciphertext/key invalidation from transient
     * Keystore failures.
     */
    fun decryptResult(ciphertext: String): TokenDecryptResult =
        decrypt(ciphertext)?.let { TokenDecryptResult.Success(it) }
            ?: TokenDecryptResult.PermanentlyInvalid

    /** Returns true when [stored] carries the encrypted payload prefix produced by this cipher. */
    fun isEncrypted(stored: String): Boolean
}

/** Outcome of retrieving a symmetric key from [SecretKeyProvider]. */
sealed interface KeyLookupResult {
    data class Found(val key: SecretKey) : KeyLookupResult

    data object Missing : KeyLookupResult

    data object PermanentlyInvalidated : KeyLookupResult

    data object TransientFailure : KeyLookupResult
}

/** Supplies the symmetric AES-256 key used by [AesGcmTokenCipher]. */
interface SecretKeyProvider {
    /** Returns the existing key, creating one when [createIfMissing] is true. */
    fun getKey(createIfMissing: Boolean): SecretKey?

    /**
     * Retrieves the key while distinguishing a missing/permanently invalidated key from a transient
     * Keystore failure (e.g. `ProviderException` / Binder IPC hiccup).
     */
    fun lookupKey(createIfMissing: Boolean): KeyLookupResult =
        try {
            val key = getKey(createIfMissing)
            if (key != null) KeyLookupResult.Found(key) else KeyLookupResult.Missing
        } catch (e: GeneralSecurityException) {
            if (isPermanentKeyInvalidation(e)) {
                KeyLookupResult.PermanentlyInvalidated
            } else {
                KeyLookupResult.TransientFailure
            }
        } catch (_: RuntimeException) {
            KeyLookupResult.TransientFailure
        }

    /** Deletes the key so a subsequent save can generate a fresh one after invalidation. */
    fun deleteKey()
}

private fun isPermanentKeyInvalidation(error: GeneralSecurityException): Boolean {
    if (error is UserNotAuthenticatedException) return false
    return error is KeyPermanentlyInvalidatedException ||
        error is UnrecoverableKeyException ||
        error is InvalidKeyException
}

private fun isPermanentCiphertextError(error: GeneralSecurityException): Boolean =
    error is AEADBadTagException ||
        error is BadPaddingException ||
        error is IllegalBlockSizeException ||
        error is InvalidAlgorithmParameterException

/**
 * Direct `AndroidKeyStore` key provider backed by an AES-256-GCM key (`minSdk = 24`).
 *
 * Avoids the deprecated `androidx.security:security-crypto` / `EncryptedSharedPreferences` library.
 */
class AndroidKeyStoreKeyProvider(
    private val alias: String = DEFAULT_KEY_ALIAS,
) : SecretKeyProvider {
    @Synchronized
    override fun lookupKey(createIfMissing: Boolean): KeyLookupResult {
        val keyStore = loadKeyStore() ?: return KeyLookupResult.TransientFailure
        val existingResult = fetchExistingKey(keyStore)
        if (existingResult != KeyLookupResult.Missing || !createIfMissing) {
            return existingResult
        }
        return generateKey()
    }

    @Synchronized
    override fun getKey(createIfMissing: Boolean): SecretKey? =
        (lookupKey(createIfMissing) as? KeyLookupResult.Found)?.key

    @Synchronized
    override fun deleteKey() {
        runCatching {
            val keyStore = loadKeyStore() ?: return
            if (keyStore.containsAlias(alias)) {
                keyStore.deleteEntry(alias)
            }
        }
    }

    private fun fetchExistingKey(keyStore: KeyStore): KeyLookupResult =
        try {
            val key = keyStore.getKey(alias, null) as? SecretKey
            if (key != null) KeyLookupResult.Found(key) else KeyLookupResult.Missing
        } catch (e: GeneralSecurityException) {
            if (isPermanentKeyInvalidation(e)) {
                KeyLookupResult.PermanentlyInvalidated
            } else {
                KeyLookupResult.TransientFailure
            }
        } catch (_: RuntimeException) {
            KeyLookupResult.TransientFailure
        }

    private fun generateKey(): KeyLookupResult = runCatching {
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
        KeyLookupResult.Found(generator.generateKey())
    }
        .getOrDefault(KeyLookupResult.TransientFailure)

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
class AesGcmTokenCipher
internal constructor(
    private val keyProvider: SecretKeyProvider,
    private val decryptBytes: (SecretKey, ByteArray, ByteArray) -> ByteArray,
) : TokenCipher {

    constructor(keyProvider: SecretKeyProvider) : this(keyProvider, ::defaultDecryptBytes)

    private class ParsedPayload(val iv: ByteArray, val ciphertext: ByteArray)

    private sealed interface EncryptAttempt {
        data class Success(val ciphertext: String) : EncryptAttempt

        data object KeyInvalidated : EncryptAttempt

        data object TransientFailure : EncryptAttempt
    }

    override fun isEncrypted(stored: String): Boolean = stored.startsWith(PREFIX_V1)

    override fun encrypt(plaintext: String): String? =
        when (val first = encryptOnce(plaintext)) {
            is EncryptAttempt.Success -> first.ciphertext

            EncryptAttempt.KeyInvalidated -> {
                // Recover cleanly from lock-screen or OEM Keystore invalidation by rotating the
                // key once.
                keyProvider.deleteKey()
                (encryptOnce(plaintext) as? EncryptAttempt.Success)?.ciphertext
            }

            EncryptAttempt.TransientFailure -> {
                // Retry once without deleting a healthy Keystore key on a transient IPC hiccup.
                (encryptOnce(plaintext) as? EncryptAttempt.Success)?.ciphertext
            }
        }

    override fun decrypt(ciphertext: String): String? =
        (decryptResult(ciphertext) as? TokenDecryptResult.Success)?.plaintext

    override fun decryptResult(ciphertext: String): TokenDecryptResult {
        val parsed =
            parseEncryptedPayload(ciphertext) ?: return TokenDecryptResult.PermanentlyInvalid
        val key =
            when (val lookup = keyProvider.lookupKey(createIfMissing = false)) {
                is KeyLookupResult.Found -> lookup.key

                KeyLookupResult.Missing -> return TokenDecryptResult.PermanentlyInvalid

                KeyLookupResult.PermanentlyInvalidated -> {
                    keyProvider.deleteKey()
                    return TokenDecryptResult.PermanentlyInvalid
                }

                KeyLookupResult.TransientFailure -> return TokenDecryptResult.TransientFailure
            }
        return decryptWithKey(key, parsed.iv, parsed.ciphertext)
    }

    private fun parseEncryptedPayload(ciphertext: String): ParsedPayload? {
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

        return ParsedPayload(
            iv = payload.copyOfRange(1, cipherOffset),
            ciphertext = payload.copyOfRange(cipherOffset, payload.size),
        )
    }

    private fun decryptWithKey(
        key: SecretKey,
        iv: ByteArray,
        encryptedBytes: ByteArray,
    ): TokenDecryptResult =
        try {
            TokenDecryptResult.Success(
                String(decryptBytes(key, iv, encryptedBytes), Charsets.UTF_8),
            )
        } catch (e: GeneralSecurityException) {
            when {
                isPermanentKeyInvalidation(e) -> {
                    keyProvider.deleteKey()
                    TokenDecryptResult.PermanentlyInvalid
                }
                isPermanentCiphertextError(e) -> TokenDecryptResult.PermanentlyInvalid
                else -> TokenDecryptResult.TransientFailure
            }
        } catch (_: IllegalArgumentException) {
            TokenDecryptResult.PermanentlyInvalid
        } catch (_: RuntimeException) {
            TokenDecryptResult.TransientFailure
        }

    private fun encryptOnce(plaintext: String): EncryptAttempt {
        val key =
            when (val lookup = keyProvider.lookupKey(createIfMissing = true)) {
                is KeyLookupResult.Found -> lookup.key

                KeyLookupResult.Missing,
                KeyLookupResult.PermanentlyInvalidated -> return EncryptAttempt.KeyInvalidated

                KeyLookupResult.TransientFailure -> return EncryptAttempt.TransientFailure
            }
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            // Let the provider (AndroidKeyStore / SunJCE) generate a fresh random IV.
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            if (iv == null || iv.size !in MIN_IV_BYTES..MAX_IV_BYTES) {
                return EncryptAttempt.TransientFailure
            }
            cipher.updateAAD(AAD_BYTES)
            val encryptedBytes = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
            val payload = ByteArray(1 + iv.size + encryptedBytes.size)
            payload[0] = iv.size.toByte()
            System.arraycopy(iv, 0, payload, 1, iv.size)
            System.arraycopy(encryptedBytes, 0, payload, 1 + iv.size, encryptedBytes.size)
            EncryptAttempt.Success(PREFIX_V1 + Base64.encodeToString(payload, Base64.NO_WRAP))
        } catch (e: GeneralSecurityException) {
            if (isPermanentKeyInvalidation(e)) {
                EncryptAttempt.KeyInvalidated
            } else {
                EncryptAttempt.TransientFailure
            }
        } catch (_: RuntimeException) {
            EncryptAttempt.TransientFailure
        }
    }

    companion object {
        const val PREFIX_V1 = "enc:v1:"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
        private const val MIN_IV_BYTES = 12
        private const val MAX_IV_BYTES = 16
        private val AAD_BYTES = "agentsterm:vm_token:v1".toByteArray(Charsets.UTF_8)

        private val robolectricKeyProvider by lazy { InMemorySecretKeyProvider() }

        private fun defaultDecryptBytes(
            key: SecretKey,
            iv: ByteArray,
            encryptedBytes: ByteArray,
        ): ByteArray {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(AAD_BYTES)
            return cipher.doFinal(encryptedBytes)
        }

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
