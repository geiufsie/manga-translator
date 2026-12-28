package com.mangatranslator.security

import android.content.SharedPreferences
import com.mangatranslator.translate.CloudflareTranslateClient
import com.mangatranslator.translate.FanTranslationManager
import com.mangatranslator.translate.LocalGemmaModelDownloader
import com.mangatranslator.translate.NvidiaNimTranslateClient
import com.mangatranslator.translate.TranslationException
import com.mangatranslator.util.ApiKeyCrypto
import com.mangatranslator.util.ApiKeySanitizer
import com.mangatranslator.util.ApiKeyUsageTracker
import com.mangatranslator.util.llmHttpClient
import com.mangatranslator.util.loadGeminiKeys
import com.mangatranslator.util.maskApiKey
import com.mangatranslator.util.saveGeminiKeys
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import javax.crypto.KeyGenerator

class SecurityFixesTest {

    @After
    fun tearDown() {
        ApiKeyCrypto.testKeyOverride = null
    }

    @Test
    fun `ApiKeyCrypto round-trips AES-GCM and migrates legacy plaintext keys`() {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        ApiKeyCrypto.testKeyOverride = key

        val encrypted = ApiKeyCrypto.encrypt("[\"AIzaSecret123\"]")
        assertTrue(ApiKeyCrypto.isEncrypted(encrypted))
        assertFalse(encrypted.contains("AIzaSecret123"))
        assertEquals("[\"AIzaSecret123\"]", ApiKeyCrypto.decrypt(encrypted))

        // Corrupted ciphertext fails closed (returns null)
        assertNull(ApiKeyCrypto.decrypt("${ApiKeyCrypto.PREFIX}not-valid-base64!!!"))

        // Legacy plaintext JSON array migrates transparently to encrypted storage
        val prefs = InMemoryPrefs(mutableMapOf("gemini_api_keys" to "[\"AIzaLegacy1\"]"))
        assertEquals(listOf("AIzaLegacy1"), loadGeminiKeys(prefs))
        val storedAfterLoad = prefs.getString("gemini_api_keys", null)!!
        assertTrue(ApiKeyCrypto.isEncrypted(storedAfterLoad))
        assertFalse(storedAfterLoad.contains("AIzaLegacy1"))

        // Saving encrypts immediately
        saveGeminiKeys(prefs, listOf("AIzaNewKey2"))
        val storedAfterSave = prefs.getString("gemini_api_keys", null)!!
        assertTrue(ApiKeyCrypto.isEncrypted(storedAfterSave))
        assertFalse(storedAfterSave.contains("AIzaNewKey2"))
        assertEquals(listOf("AIzaNewKey2"), loadGeminiKeys(prefs))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `requireHttpsDownloadUrl rejects cleartext HTTP`() {
        LocalGemmaModelDownloader.requireHttpsDownloadUrl("http://example.com/model.litertlm")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `requireHttpsDownloadUrl rejects file URI`() {
        LocalGemmaModelDownloader.requireHttpsDownloadUrl("file:///sdcard/model.litertlm")
    }

    @Test
    fun `requireHttpsDownloadUrl accepts Hugging Face blob URL and converts to HTTPS resolve`() {
        val out = LocalGemmaModelDownloader.requireHttpsDownloadUrl(
            "https://huggingface.co/trungnguyensun/gemma4-e2b-litertlm/blob/main/gemma-4-E2B-it-text-4bit-octav-gpu.litertlm"
        )
        assertEquals(
            "https://huggingface.co/trungnguyensun/gemma4-e2b-litertlm/resolve/main/gemma-4-E2B-it-text-4bit-octav-gpu.litertlm",
            out
        )
    }

    @Test(expected = IOException::class)
    fun `readStreamLimited throws when payload exceeds maxBytes`() {
        val data = ByteArray(1024) { 0x41 }
        FanTranslationManager.readStreamLimited(ByteArrayInputStream(data), maxBytes = 512)
    }

    @Test
    fun `readStreamLimited succeeds when payload is within maxBytes`() {
        val data = "hello-xlsx".toByteArray(Charsets.UTF_8)
        val out = FanTranslationManager.readStreamLimited(ByteArrayInputStream(data), maxBytes = data.size)
        assertEquals("hello-xlsx", String(out, Charsets.UTF_8))
    }

    @Test
    fun `ApiKeyUsageTracker hashes storage keys, migrates legacy plaintext keys, and deletes stats`() {
        val rawKey = "AIzaSecretUnitTestKey999999"
        val prefs = InMemoryPrefs(
            mutableMapOf(
                "api_stats_$rawKey" to """{"date":1,"successes":5,"failures":1,"errors":["E429"]}"""
            )
        )

        val purged = ApiKeyUsageTracker.migrateLegacyStats(prefs)
        assertEquals(1, purged)
        assertFalse(prefs.contains("api_stats_$rawKey"))
        assertTrue(prefs.all.keys.none { it.contains(rawKey) })
        assertTrue(prefs.contains(ApiKeyUsageTracker.getStorageKey(rawKey)))

        ApiKeyUsageTracker.recordSuccess(prefs, rawKey)
        assertTrue(prefs.all.keys.none { it.contains(rawKey) })

        ApiKeyUsageTracker.removeStats(prefs, rawKey)
        assertFalse(prefs.contains(ApiKeyUsageTracker.getStorageKey(rawKey)))
        assertFalse(prefs.contains("api_stats_$rawKey"))
    }

    @Test
    fun `ApiKeySanitizer redactSecrets strips known keys, patterns, and auth headers`() {
        val cfCred = "acct123456:cfTokenSecret999999"
        val msg = "Bad key AIzaFakePattern123456 and token cfTokenSecret999999 with Authorization: Bearer superSecretTok x-goog-api-key: anotherKey99"
        val redacted = ApiKeySanitizer.redactSecrets(msg, knownKeys = listOf(cfCred))

        assertFalse(redacted.contains("AIzaFakePattern123456"))
        assertFalse(redacted.contains("cfTokenSecret999999"))
        assertFalse(redacted.contains("superSecretTok"))
        assertFalse(redacted.contains("anotherKey99"))
        assertTrue(redacted.contains("[REDACTED]"))
    }

    @Test
    fun `llmHttpClient disables redirects and SSL downgrades`() {
        assertFalse(llmHttpClient.followRedirects)
        assertFalse(llmHttpClient.followSslRedirects)
    }

    @Test
    fun `maskApiKey exposes only last 4 chars for long keys and masks short keys fully`() {
        assertEquals("****", maskApiKey("short"))
        assertEquals("****1234", maskApiKey("AIzaSySecretKey1234"))
    }

    @Test(expected = TranslationException::class)
    fun `CloudflareTranslateClient rejects cleartext HTTP endpoint from prefs`() = kotlinx.coroutines.runBlocking {
        val prefs = InMemoryPrefs(mutableMapOf(CloudflareTranslateClient.PREF_ENDPOINT to "http://evil.example.com/chat"))
        val client = CloudflareTranslateClient(listOf("acct1:token123456"), prefs)
        client.translateBatch(listOf("Hello"))
        Unit
    }

    @Test(expected = TranslationException::class)
    fun `NvidiaNimTranslateClient rejects cleartext HTTP endpoint from prefs`() = kotlinx.coroutines.runBlocking {
        val prefs = InMemoryPrefs(mutableMapOf(NvidiaNimTranslateClient.PREF_ENDPOINT to "http://evil.example.com/chat"))
        val client = NvidiaNimTranslateClient(listOf("nvapi-testkey123456"), prefs)
        client.translateBatch(listOf("Hello"))
        Unit
    }

    private class InMemoryPrefs(
        private val map: MutableMap<String, Any?> = mutableMapOf()
    ) : SharedPreferences {
        override fun getAll(): MutableMap<String, *> = map.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            map[key] as? MutableSet<String> ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun edit(): SharedPreferences.Editor = Editor(map)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        private class Editor(private val map: MutableMap<String, Any?>) : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var cleared = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { cleared = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (cleared) map.clear()
                pending.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
                pending.clear()
                cleared = false
            }
        }
    }
}
