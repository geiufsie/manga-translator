package com.mangatranslator.util

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.security.KeyStore
import java.security.Security
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AES-256-GCM encryption helper backed by Android Keystore for API keys stored in SharedPreferences.
 *
 * Ciphertext format: `"enc_v1:" + Base64(iv[12] || ciphertext_and_128bit_tag)`.
 * On pure JVM unit tests (no `AndroidKeyStore` provider), callers can supply [testKeyOverride]
 * to verify real AES-GCM round-trips; without it, plaintext is passed through so existing JVM
 * tests remain functional.
 */
internal object ApiKeyCrypto {
    private const val TAG = "ApiKeyCrypto"
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "manga_translator_api_keys_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_IV_LEN = 12
    private const val GCM_TAG_BITS = 128
    internal const val PREFIX = "enc_v1:"

    private val lock = Any()

    @Volatile
    internal var testKeyOverride: SecretKey? = null

    fun isEncrypted(value: String): Boolean = value.startsWith(PREFIX)

    fun canEncrypt(): Boolean = testKeyOverride != null || hasAndroidKeyStore()

    fun encrypt(plaintext: String): String {
        val key = resolveKey(createIfMissing = true) ?: return plaintext
        return synchronized(lock) {
            try {
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.ENCRYPT_MODE, key)
                val iv = cipher.iv
                val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
                val combined = ByteArray(iv.size + ciphertext.size)
                System.arraycopy(iv, 0, combined, 0, iv.size)
                System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
                PREFIX + Base64.getEncoder().encodeToString(combined)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to encrypt API keys", e)
                throw e
            }
        }
    }

    fun decrypt(stored: String): String? {
        if (!isEncrypted(stored)) return stored
        val key = resolveKey(createIfMissing = false) ?: return null
        return synchronized(lock) {
            try {
                val encoded = stored.substring(PREFIX.length)
                val combined = Base64.getDecoder().decode(encoded)
                if (combined.size <= GCM_IV_LEN) return null
                val iv = combined.copyOfRange(0, GCM_IV_LEN)
                val ciphertext = combined.copyOfRange(GCM_IV_LEN, combined.size)
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
                String(cipher.doFinal(ciphertext), Charsets.UTF_8)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to decrypt stored API keys", e)
                null
            }
        }
    }

    private fun hasAndroidKeyStore(): Boolean = Security.getProvider(KEYSTORE_PROVIDER) != null

    private fun resolveKey(createIfMissing: Boolean): SecretKey? {
        testKeyOverride?.let { return it }
        if (!hasAndroidKeyStore()) return null
        return synchronized(lock) {
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
            val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) return@synchronized existing
            if (!createIfMissing) return@synchronized null

            val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            keyGen.init(spec)
            keyGen.generateKey()
        }
    }
}
