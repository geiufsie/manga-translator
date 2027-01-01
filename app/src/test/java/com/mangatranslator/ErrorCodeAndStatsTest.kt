package com.mangatranslator

import android.content.SharedPreferences
import com.mangatranslator.model.ErrorCode
import com.mangatranslator.translate.*
import com.mangatranslator.util.ApiKeyUsageTracker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.SocketTimeoutException

class ErrorCodeAndStatsTest {

    @Test
    fun testErrorCodeFromHttpCode() {
        assertEquals(ErrorCode.BAD_REQUEST, ErrorCode.fromHttpCode(400))
        assertEquals(ErrorCode.NO_API_KEY, ErrorCode.fromHttpCode(401, "Chưa cài đặt API key"))
        assertEquals(ErrorCode.AUTH_FAILED, ErrorCode.fromHttpCode(401, "Unauthorized"))
        assertEquals(ErrorCode.AUTH_FAILED, ErrorCode.fromHttpCode(403))
        assertEquals(ErrorCode.QUOTA_EXCEEDED, ErrorCode.fromHttpCode(429))
        assertEquals(ErrorCode.QUOTA_EXCEEDED, ErrorCode.fromHttpCode(456))
        assertEquals(ErrorCode.SERVER_ERROR, ErrorCode.fromHttpCode(500))
        assertEquals(ErrorCode.SERVER_ERROR, ErrorCode.fromHttpCode(503))
        assertEquals(ErrorCode.NETWORK_TIMEOUT, ErrorCode.fromHttpCode(504))
        assertEquals(ErrorCode.BAD_REQUEST, ErrorCode.fromHttpCode(404))
        assertEquals(ErrorCode.BAD_REQUEST, ErrorCode.fromHttpCode(404, "Groq: Model 'llama-3.1-70b-versatile' không tồn tại (404)"))
        assertEquals(ErrorCode.BAD_REQUEST, ErrorCode.fromHttpCode(404, "The model does not exist (not found)"))
        assertEquals(ErrorCode.BAD_REQUEST, ErrorCode.fromHttpCode(404, "404 Not Found"))
        assertEquals(ErrorCode.BAD_REQUEST, ErrorCode.fromHttpCode(404, null))
        assertEquals(ErrorCode.SERVER_ERROR, ErrorCode.fromHttpCode(502))
    }

    @Test
    fun testErrorCodeFromThrowable() {
        assertEquals(ErrorCode.QUOTA_EXCEEDED, ErrorCode.fromThrowable(QuotaExceededException("Quota exceeded")))
        assertEquals(ErrorCode.BAD_REQUEST, ErrorCode.fromThrowable(TranslationException("Bad request", 400)))
        assertEquals(ErrorCode.QUOTA_EXCEEDED, ErrorCode.fromThrowable(TranslationException("Rate limit", 429)))
        assertEquals(ErrorCode.NETWORK_TIMEOUT, ErrorCode.fromThrowable(SocketTimeoutException("timeout")))
        assertEquals(ErrorCode.NETWORK_TIMEOUT, ErrorCode.fromThrowable(ConnectException("Failed to connect")))
        assertEquals(ErrorCode.PARSE_ERROR, ErrorCode.fromThrowable(JSONException("Invalid json")))
        
        // Unwrapped cause
        val wrapped = RuntimeException("Wrapper", SocketTimeoutException("timeout"))
        assertEquals(ErrorCode.NETWORK_TIMEOUT, ErrorCode.fromThrowable(wrapped))

        // Text pattern matching
        assertEquals(ErrorCode.CAPTURE_FAILED, ErrorCode.fromThrowable(Exception("VirtualDisplay capture failed")))
        assertEquals(ErrorCode.PROJECTION_STOPPED, ErrorCode.fromThrowable(Exception("projection data null")))
        assertEquals(ErrorCode.DETECTOR_FAILED, ErrorCode.fromThrowable(Exception("yolo detector crash")))
        assertEquals(ErrorCode.OCR_FAILED, ErrorCode.fromThrowable(Exception("tess/ocr engine failed")))
        assertEquals(ErrorCode.AUTH_FAILED, ErrorCode.fromThrowable(Exception("API key không hợp lệ")))
        assertEquals(ErrorCode.NO_API_KEY, ErrorCode.fromThrowable(Exception("no api key found")))
        assertEquals(ErrorCode.BAD_REQUEST, ErrorCode.fromThrowable(TranslationException("Groq: Model 'llama-3.1-70b-versatile' không tồn tại (404)", 404)))
        assertEquals(ErrorCode.BAD_REQUEST, ErrorCode.fromThrowable(Exception("HTTP 404 model not found")))
        assertEquals(ErrorCode.SERVER_ERROR, ErrorCode.fromThrowable(Exception("HTTP 500 Internal Server Error")))
        assertEquals(ErrorCode.SERVER_ERROR, ErrorCode.fromThrowable(Exception("502 Bad Gateway")))
        assertEquals(ErrorCode.SERVER_ERROR, ErrorCode.fromThrowable(IllegalArgumentException("HTTP 503 Service Unavailable")))
        assertEquals(ErrorCode.AUTH_FAILED, ErrorCode.fromThrowable(IllegalArgumentException("Unexpected char 0x200b at 5 in Authorization value")))
        assertEquals(ErrorCode.UNKNOWN, ErrorCode.fromThrowable(IllegalArgumentException("Invalid table header row")))
        assertEquals(ErrorCode.CAPTURE_FAILED, ErrorCode.fromThrowable(IllegalStateException("Can't compress a recycled bitmap")))
        assertEquals(ErrorCode.NETWORK_TIMEOUT, ErrorCode.fromThrowable(IllegalStateException("Read timed out")))
        assertEquals(ErrorCode.CAPTURE_FAILED, ErrorCode.fromThrowable(IllegalArgumentException("width and height must be > 0")))
        assertEquals(ErrorCode.CAPTURE_FAILED, ErrorCode.fromThrowable(IllegalArgumentException("Cannot coerce value to an empty range")))
        assertEquals(ErrorCode.UNKNOWN, ErrorCode.fromThrowable(null))
    }

    @Test
    fun testApiKeyUsageTrackerWithMockPrefs() {
        val mockPrefs = createMockSharedPreferences()
        val key = "test_api_key_123"

        // Initial stats
        val initial = ApiKeyUsageTracker.getStats(mockPrefs, key)
        assertEquals(0, initial.successes)
        assertEquals(0, initial.failures)
        assertTrue(initial.errors.isEmpty())

        // Record success
        ApiKeyUsageTracker.recordSuccess(mockPrefs, key)
        ApiKeyUsageTracker.recordSuccess(mockPrefs, key)
        val s2 = ApiKeyUsageTracker.getStats(mockPrefs, key)
        assertEquals(2, s2.successes)
        assertEquals(0, s2.failures)

        // Record failure
        ApiKeyUsageTracker.recordFailure(mockPrefs, key, "E429")
        val f1 = ApiKeyUsageTracker.getStats(mockPrefs, key)
        assertEquals(2, f1.successes)
        assertEquals(1, f1.failures)
        assertEquals(listOf("E429"), f1.errors)

        // Record failure with raw exception string
        ApiKeyUsageTracker.recordFailure(mockPrefs, key, "Rate limit exceeded 429")
        val f2 = ApiKeyUsageTracker.getStats(mockPrefs, key)
        assertEquals(2, f2.successes)
        assertEquals(2, f2.failures)
        // Clean error code should be prepended
        assertEquals("E429", f2.errors[0])

        // Clear errors
        ApiKeyUsageTracker.clearErrors(mockPrefs, key)
        val cleared = ApiKeyUsageTracker.getStats(mockPrefs, key)
        assertEquals(2, cleared.successes)
        assertEquals(2, cleared.failures)
        assertTrue(cleared.errors.isEmpty())

        // Blank key handling
        ApiKeyUsageTracker.recordSuccess(mockPrefs, "")
        ApiKeyUsageTracker.recordFailure(mockPrefs, "   ", "E500")
        val blankStats = ApiKeyUsageTracker.getStats(mockPrefs, "")
        assertEquals(0, blankStats.successes)
    }

    @Test
    fun testDailyResetStats() {
        val mockPrefs = createMockSharedPreferences()
        val key = "daily_test_key"

        // Simulate yesterday's record
        val yesterday = java.time.LocalDate.now().toEpochDay() - 1
        val yesterdayJson = org.json.JSONObject().apply {
            put("date", yesterday)
            put("successes", 42)
            put("failures", 7)
            put("errors", org.json.JSONArray(listOf("E429")))
        }
        mockPrefs.edit().putString(ApiKeyUsageTracker.getStorageKey(key), yesterdayJson.toString()).apply()

        // Reading stats for a new day should reset successes & failures to 0
        val statsToday = ApiKeyUsageTracker.getStats(mockPrefs, key)
        assertEquals(0, statsToday.successes)
        assertEquals(0, statsToday.failures)
        assertTrue(statsToday.errors.isEmpty())

        // Recording a success today starts from 1
        ApiKeyUsageTracker.recordSuccess(mockPrefs, key)
        val afterSuccess = ApiKeyUsageTracker.getStats(mockPrefs, key)
        assertEquals(1, afterSuccess.successes)
        assertEquals(0, afterSuccess.failures)
    }

    @Test
    fun testCooldownAndInvalidTracking() {
        val key429 = "key_test_429"
        val key401 = "key_test_401"
        val keyOk = "key_test_ok"
        val mockPrefs = createMockSharedPreferences()

        // Initially all available
        assertFalse(ApiKeyUsageTracker.isKeyInCooldown(key429))
        assertFalse(ApiKeyUsageTracker.isKeyInvalid(key401))

        // Record E429 -> cooldown
        ApiKeyUsageTracker.recordFailure(mockPrefs, key429, "E429")
        assertTrue(ApiKeyUsageTracker.isKeyInCooldown(key429))
        assertFalse(ApiKeyUsageTracker.isKeyInvalid(key429))

        // Record E401 -> invalid
        ApiKeyUsageTracker.recordFailure(mockPrefs, key401, "E401")
        assertTrue(ApiKeyUsageTracker.isKeyInvalid(key401))

        // Success clears cooldown and invalid
        ApiKeyUsageTracker.recordSuccess(mockPrefs, key429)
        assertFalse(ApiKeyUsageTracker.isKeyInCooldown(key429))

        ApiKeyUsageTracker.clearKeyStatus(key401)
        assertFalse(ApiKeyUsageTracker.isKeyInvalid(key401))
    }

    @Test
    fun testGetCandidateKeysOrdering() {
        val k0 = "key_0_rate_limited"
        val k1 = "key_1_healthy"
        val k2 = "key_2_healthy"
        val k3 = "key_3_invalid"
        val keys = listOf(k0, k1, k2, k3)

        // Clear any previous state
        keys.forEach { ApiKeyUsageTracker.clearKeyStatus(it) }

        // Mark k0 in cooldown (e.g. 429)
        ApiKeyUsageTracker.markCooldown(k0, 60_000L)
        // Mark k3 invalid (e.g. 401)
        ApiKeyUsageTracker.markInvalid(k3)

        // Rotation starting from index 0:
        // Healthy keys (k1, k2) must come first!
        // Cooldown key (k0) comes next
        // Invalid key (k3) comes last
        val candidates = ApiKeyUsageTracker.getCandidateKeys(keys, startIndex = 0)
        assertEquals(4, candidates.size)
        assertEquals(k1, candidates[0].key)
        assertEquals(1, candidates[0].originalIndex)
        assertEquals(k2, candidates[1].key)
        assertEquals(2, candidates[1].originalIndex)
        assertEquals(k0, candidates[2].key)
        assertEquals(0, candidates[2].originalIndex)
        assertEquals(k3, candidates[3].key)
        assertEquals(3, candidates[3].originalIndex)

        // Clean up
        keys.forEach { ApiKeyUsageTracker.clearKeyStatus(it) }
    }

    private fun createMockSharedPreferences(): SharedPreferences {
        val map = mutableMapOf<String, Any?>()
        return object : SharedPreferences {
            override fun getAll(): MutableMap<String, *> = map
            override fun getString(key: String?, defValue: String?): String? = (map[key] as? String) ?: defValue
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
                (map[key] as? Set<*>)?.filterIsInstance<String>()?.toMutableSet() ?: defValues
            override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue
            override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue
            override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue
            override fun getBoolean(key: String?, defValue: Boolean): Boolean = (map[key] as? Boolean) ?: defValue
            override fun contains(key: String?): Boolean = map.containsKey(key)
            override fun edit(): SharedPreferences.Editor = createEditor(map)
            override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
            override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        }
    }

    private fun createEditor(map: MutableMap<String, Any?>): SharedPreferences.Editor {
        val temp = mutableMapOf<String, Any?>()
        val toRemove = mutableSetOf<String>()
        var clear = false
        return object : SharedPreferences.Editor {
            override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                if (key != null) temp[key] = value
                return this
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor {
                if (key != null) temp[key] = values
                return this
            }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor {
                if (key != null) temp[key] = value
                return this
            }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor {
                if (key != null) temp[key] = value
                return this
            }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor {
                if (key != null) temp[key] = value
                return this
            }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor {
                if (key != null) temp[key] = value
                return this
            }
            override fun remove(key: String?): SharedPreferences.Editor {
                if (key != null) toRemove.add(key)
                return this
            }
            override fun clear(): SharedPreferences.Editor {
                clear = true
                return this
            }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clear) map.clear()
                for (r in toRemove) map.remove(r)
                map.putAll(temp)
            }
        }
    }

    private class FakeGeminiClient(
        prefs: SharedPreferences,
        private val hasKeyVal: Boolean = true,
        private val streamImpl: (suspend (List<String>, suspend (Int, String) -> Unit) -> List<String>)? = null,
        private val impl: suspend (List<String>) -> List<String> = { it }
    ) : GeminiTranslateClient(emptyList(), prefs) {
        override fun hasKey(): Boolean = hasKeyVal
        override suspend fun translateBatch(
            texts: List<String>,
            mangaHistory: Pair<List<String>, List<String>>?
        ): List<String> = impl(texts)
        override suspend fun translateBatchStreaming(
            texts: List<String>,
            mangaHistory: Pair<List<String>, List<String>>?,
            onPartialResult: suspend (index: Int, translation: String) -> Unit
        ): List<String> = streamImpl?.invoke(texts, onPartialResult) ?: super.translateBatchStreaming(texts, mangaHistory, onPartialResult)
    }

    private class FakeGroqClient(
        prefs: SharedPreferences,
        private val hasKeyVal: Boolean = false,
        private val impl: suspend (List<String>) -> List<String> = { it }
    ) : GroqTranslateClient(emptyList(), prefs) {
        override fun hasKey(): Boolean = hasKeyVal
        override suspend fun translateBatch(
            texts: List<String>,
            mangaHistory: Pair<List<String>, List<String>>?
        ): List<String> = impl(texts)
    }

    private class FakeCloudflareClient(
        prefs: SharedPreferences,
        private val hasKeyVal: Boolean = false,
        private val impl: suspend (List<String>) -> List<String> = { it }
    ) : CloudflareTranslateClient(emptyList(), prefs) {
        override fun hasKey(): Boolean = hasKeyVal
        override suspend fun translateBatch(
            texts: List<String>,
            mangaHistory: Pair<List<String>, List<String>>?
        ): List<String> = impl(texts)
    }

    private class FakeNvidiaNimClient(
        prefs: SharedPreferences,
        private val hasKeyVal: Boolean = false,
        private val impl: suspend (List<String>) -> List<String> = { it }
    ) : NvidiaNimTranslateClient(emptyList(), prefs) {
        override fun hasKey(): Boolean = hasKeyVal
        override suspend fun translateBatch(
            texts: List<String>,
            mangaHistory: Pair<List<String>, List<String>>?
        ): List<String> = impl(texts)
    }

    private class FakeGoogleClient(
        private val impl: suspend (List<String>) -> List<String>
    ) : GoogleTranslateClient() {
        override suspend fun translateBatch(texts: List<String>): List<String> = impl(texts)
    }

    @Test
    fun testFallbackToGoogleOnAiQuotaExceeded() = runBlocking {
        val prefs = createMockSharedPreferences()
        val gemini = FakeGeminiClient(prefs) {
            throw QuotaExceededException("Rate limit 429")
        }
        val groq = FakeGroqClient(prefs, hasKeyVal = false)
        val cf = FakeCloudflareClient(prefs)
        val nv = FakeNvidiaNimClient(prefs)
        val google = FakeGoogleClient { texts ->
            texts.map { "Google: Xin chào" }
        }

        val router = TranslationRouter(gemini, groq, cf, nv, google, prefs)
        router.activeEngine = TranslationEngine.GEMINI
        router.useCache = false

        val result = router.translateBatch(listOf("こんにちは"))
        assertEquals(listOf("Google: Xin chào"), result)

        val geminiStats = router.statsFor(TranslationEngine.GEMINI)
        assertEquals(1, geminiStats.total)
        assertEquals(0, geminiStats.ok)
        assertEquals(1, geminiStats.fail)
        assertEquals("E429", geminiStats.lastErrorCode)

        val googleStats = router.statsFor(TranslationEngine.GOOGLE)
        assertEquals(1, googleStats.total)
        assertEquals(1, googleStats.ok)
        assertEquals(0, googleStats.fail)
    }

    @Test
    fun testFallbackToGoogleOnAiTimeout() = runBlocking {
        val prefs = createMockSharedPreferences()
        val gemini = FakeGeminiClient(prefs) {
            throw SocketTimeoutException("Read timed out")
        }
        val groq = FakeGroqClient(prefs, hasKeyVal = false)
        val cf = FakeCloudflareClient(prefs)
        val nv = FakeNvidiaNimClient(prefs)
        val google = FakeGoogleClient { texts ->
            texts.map { "Google: $it" }
        }

        val router = TranslationRouter(gemini, groq, cf, nv, google, prefs)
        router.activeEngine = TranslationEngine.GEMINI
        router.useCache = false

        val result = router.translateBatch(listOf("Hello"))
        assertEquals(listOf("Google: Hello"), result)

        val geminiStats = router.statsFor(TranslationEngine.GEMINI)
        assertEquals(1, geminiStats.total)
        assertEquals(0, geminiStats.ok)
        assertEquals(1, geminiStats.fail)
        assertEquals("E504", geminiStats.lastErrorCode)

        val googleStats = router.statsFor(TranslationEngine.GOOGLE)
        assertEquals(1, googleStats.total)
        assertEquals(1, googleStats.ok)
        assertEquals(0, googleStats.fail)
    }

    @Test
    fun testFallbackToGoogleOnAiBlankResult() = runBlocking {
        val prefs = createMockSharedPreferences()
        val gemini = FakeGeminiClient(prefs) {
            listOf("")
        }
        val groq = FakeGroqClient(prefs, hasKeyVal = false)
        val cf = FakeCloudflareClient(prefs)
        val nv = FakeNvidiaNimClient(prefs)
        val google = FakeGoogleClient { texts ->
            texts.map { "Google translated" }
        }

        val router = TranslationRouter(gemini, groq, cf, nv, google, prefs)
        router.activeEngine = TranslationEngine.GEMINI
        router.useCache = false

        val result = router.translateBatch(listOf("text1"))
        assertEquals(listOf("Google translated"), result)

        val geminiStats = router.statsFor(TranslationEngine.GEMINI)
        assertEquals(1, geminiStats.total)
        assertEquals(0, geminiStats.ok)
        assertEquals(1, geminiStats.fail)
        assertEquals("E500", geminiStats.lastErrorCode)

        val googleStats = router.statsFor(TranslationEngine.GOOGLE)
        assertEquals(1, googleStats.total)
        assertEquals(1, googleStats.ok)
        assertEquals(0, googleStats.fail)
    }

    @Test
    fun testFallbackToGoogleOnAiUntranslatedJapanese() = runBlocking {
        val prefs = createMockSharedPreferences()
        val gemini = FakeGeminiClient(prefs) {
            listOf("こんにちは") // returned Japanese without translating
        }
        val groq = FakeGroqClient(prefs, hasKeyVal = false)
        val cf = FakeCloudflareClient(prefs)
        val nv = FakeNvidiaNimClient(prefs)
        val google = FakeGoogleClient {
            listOf("Xin chào")
        }

        val router = TranslationRouter(gemini, groq, cf, nv, google, prefs)
        router.activeEngine = TranslationEngine.GEMINI
        router.useCache = false

        val result = router.translateBatch(listOf("こんにちは"))
        assertEquals(listOf("Xin chào"), result)

        val geminiStats = router.statsFor(TranslationEngine.GEMINI)
        assertEquals(1, geminiStats.total)
        assertEquals(0, geminiStats.ok)
        assertEquals(1, geminiStats.fail)
        assertEquals("E500", geminiStats.lastErrorCode)

        val googleStats = router.statsFor(TranslationEngine.GOOGLE)
        assertEquals(1, googleStats.total)
        assertEquals(1, googleStats.ok)
        assertEquals(0, googleStats.fail)
    }

    @Test
    fun testFallbackToGoogleOnPartialAiResult() = runBlocking {
        val prefs = createMockSharedPreferences()
        val gemini = FakeGeminiClient(prefs) {
            listOf("Xin chào", "") // 2nd text missing
        }
        val groq = FakeGroqClient(prefs, hasKeyVal = false)
        val cf = FakeCloudflareClient(prefs)
        val nv = FakeNvidiaNimClient(prefs)
        val google = FakeGoogleClient { texts ->
            texts.map { "Google: $it" }
        }

        val router = TranslationRouter(gemini, groq, cf, nv, google, prefs)
        router.activeEngine = TranslationEngine.GEMINI
        router.useCache = false

        val result = router.translateBatch(listOf("t1", "t2"))
        assertEquals(listOf("Xin chào", "Google: t2"), result)

        val geminiStats = router.statsFor(TranslationEngine.GEMINI)
        assertEquals(1, geminiStats.total)
        assertEquals(0, geminiStats.ok)
        assertEquals(1, geminiStats.fail)

        val googleStats = router.statsFor(TranslationEngine.GOOGLE)
        assertEquals(1, googleStats.total)
        assertEquals(1, googleStats.ok)
        assertEquals(0, googleStats.fail)
    }

    @Test
    fun testBothAiAndGoogleFail() = runBlocking {
        val prefs = createMockSharedPreferences()
        val gemini = FakeGeminiClient(prefs) {
            throw TranslationException("Server down", 500)
        }
        val groq = FakeGroqClient(prefs, hasKeyVal = false)
        val cf = FakeCloudflareClient(prefs)
        val nv = FakeNvidiaNimClient(prefs)
        val google = FakeGoogleClient {
            throw RuntimeException("Network unreachable")
        }

        val router = TranslationRouter(gemini, groq, cf, nv, google, prefs)
        router.activeEngine = TranslationEngine.GEMINI
        router.useCache = false

        val result = router.translateBatch(listOf("t1"))
        assertEquals(listOf(""), result)

        val geminiStats = router.statsFor(TranslationEngine.GEMINI)
        assertEquals(1, geminiStats.total)
        assertEquals(0, geminiStats.ok)
        assertEquals(1, geminiStats.fail)
        assertEquals("E503", geminiStats.lastErrorCode)

        val googleStats = router.statsFor(TranslationEngine.GOOGLE)
        assertEquals(1, googleStats.total)
        assertEquals(0, googleStats.ok)
        assertEquals(1, googleStats.fail)
    }

    @Test
    fun testAiSuccessDoesNotInvokeGoogle() = runBlocking {
        val prefs = createMockSharedPreferences()
        val gemini = FakeGeminiClient(prefs) {
            listOf("Xin chào")
        }
        val groq = FakeGroqClient(prefs, hasKeyVal = false)
        val cf = FakeCloudflareClient(prefs)
        val nv = FakeNvidiaNimClient(prefs)
        var googleCalled = false
        val google = FakeGoogleClient {
            googleCalled = true
            listOf("Google")
        }

        val router = TranslationRouter(gemini, groq, cf, nv, google, prefs)
        router.activeEngine = TranslationEngine.GEMINI
        router.useCache = false

        val result = router.translateBatch(listOf("Hello"))
        assertEquals(listOf("Xin chào"), result)
        assertFalse(googleCalled)

        val geminiStats = router.statsFor(TranslationEngine.GEMINI)
        assertEquals(1, geminiStats.total)
        assertEquals(1, geminiStats.ok)
        assertEquals(0, geminiStats.fail)

        val googleStats = router.statsFor(TranslationEngine.GOOGLE)
        assertEquals(0, googleStats.total)
        assertEquals(0, googleStats.ok)
        assertEquals(0, googleStats.fail)
    }

    @Test
    fun testAiFallbackChainToGroqMarksOriginalFailedAndFallbackOk() = runBlocking {
        val prefs = createMockSharedPreferences()
        val gemini = FakeGeminiClient(prefs) {
            throw QuotaExceededException("Gemini quota 429")
        }
        val groq = FakeGroqClient(prefs, hasKeyVal = true) {
            listOf("Groq: Xin chào")
        }
        val cf = FakeCloudflareClient(prefs)
        val nv = FakeNvidiaNimClient(prefs)
        var googleCalled = false
        val google = FakeGoogleClient {
            googleCalled = true
            listOf("Google")
        }

        val router = TranslationRouter(gemini, groq, cf, nv, google, prefs)
        router.activeEngine = TranslationEngine.GEMINI
        router.useCache = false

        val result = router.translateBatch(listOf("Hello"))
        assertEquals(listOf("Groq: Xin chào"), result)
        assertFalse(googleCalled)

        val geminiStats = router.statsFor(TranslationEngine.GEMINI)
        assertEquals(1, geminiStats.total)
        assertEquals(0, geminiStats.ok)
        assertEquals(1, geminiStats.fail)
        assertEquals("E429", geminiStats.lastErrorCode)

        val groqStats = router.statsFor(TranslationEngine.GROQ)
        assertEquals(1, groqStats.total)
        assertEquals(1, groqStats.ok)
        assertEquals(0, groqStats.fail)

        val googleStats = router.statsFor(TranslationEngine.GOOGLE)
        assertEquals(0, googleStats.total)
        assertEquals(0, googleStats.ok)
        assertEquals(0, googleStats.fail)

        // Gemini had 429 -> router switches active engine to Groq
        assertEquals(TranslationEngine.GROQ, router.activeEngine)
    }

    @Test
    fun testConsecutiveSuccessThenFailureFallbackMaintainsAccurateStats() = runBlocking {
        val prefs = createMockSharedPreferences()
        var failGemini = false
        val gemini = FakeGeminiClient(prefs) { texts ->
            if (failGemini) {
                throw QuotaExceededException("Gemini quota 429")
            } else {
                texts.map { "Gemini: $it" }
            }
        }
        val groq = FakeGroqClient(prefs, hasKeyVal = false)
        val cf = FakeCloudflareClient(prefs)
        val nv = FakeNvidiaNimClient(prefs)
        val google = FakeGoogleClient { texts ->
            texts.map { "Google: $it" }
        }

        val router = TranslationRouter(gemini, groq, cf, nv, google, prefs)
        router.activeEngine = TranslationEngine.GEMINI
        router.useCache = false

        // 1. First request: Gemini succeeds
        failGemini = false
        val res1 = router.translateBatch(listOf("hello"))
        assertEquals(listOf("Gemini: hello"), res1)
        val g1 = router.statsFor(TranslationEngine.GEMINI)
        assertEquals(1, g1.total)
        assertEquals(1, g1.ok)
        assertEquals(0, g1.fail)

        // 2. Second request: Gemini fails, falls back to Google
        failGemini = true
        val res2 = router.translateBatch(listOf("world"))
        assertEquals(listOf("Google: world"), res2)

        val g2 = router.statsFor(TranslationEngine.GEMINI)
        assertEquals("Gemini total requests after 1 success + 1 failure", 2, g2.total)
        assertEquals("Gemini ok count should remain 1 from the first successful request", 1, g2.ok)
        assertEquals("Gemini fail count should be exactly 1 for the second failed request", 1, g2.fail)
        assertEquals("E429", g2.lastErrorCode)

        val gg2 = router.statsFor(TranslationEngine.GOOGLE)
        assertEquals("Google total requests", 1, gg2.total)
        assertEquals("Google ok count", 1, gg2.ok)
        assertEquals("Google fail count", 0, gg2.fail)
    }

    @Test
    fun testGeminiStreamingPartialResultFallsBackToGoogleAndRecordsStats() = runBlocking {
        val prefs = createMockSharedPreferences()
        val gemini = FakeGeminiClient(
            prefs = prefs,
            streamImpl = { texts, onPartial ->
                onPartial(0, "Xin chào")
                listOf("Xin chào", "") // 2nd text dropped/empty
            }
        )
        val groq = FakeGroqClient(prefs, hasKeyVal = false)
        val cf = FakeCloudflareClient(prefs)
        val nv = FakeNvidiaNimClient(prefs)
        val google = FakeGoogleClient { texts ->
            texts.map { "Google: $it" }
        }

        val router = TranslationRouter(gemini, groq, cf, nv, google, prefs)
        router.activeEngine = TranslationEngine.GEMINI
        router.useCache = false

        val streamDelivered = mutableMapOf<Int, String>()
        val result = router.translateBatchStreaming(listOf("hello", "world")) { idx, trans ->
            streamDelivered[idx] = trans
        }

        assertEquals(listOf("Xin chào", "Google: world"), result)
        assertEquals("Xin chào", streamDelivered[0])
        assertEquals("Google: world", streamDelivered[1])

        val geminiStats = router.statsFor(TranslationEngine.GEMINI)
        assertEquals(1, geminiStats.total)
        assertEquals(0, geminiStats.ok)
        assertEquals(1, geminiStats.fail)
        assertEquals("E500", geminiStats.lastErrorCode)

        val googleStats = router.statsFor(TranslationEngine.GOOGLE)
        assertEquals(1, googleStats.total)
        assertEquals(1, googleStats.ok)
        assertEquals(0, googleStats.fail)
    }

    @Test
    fun testGeminiStreamingDisconnectExceptionFallsBackToGoogleAndRecordsStats() = runBlocking {
        val prefs = createMockSharedPreferences()
        val gemini = FakeGeminiClient(
            prefs = prefs,
            streamImpl = { _, _ ->
                throw SocketTimeoutException("Stream connection dropped unexpectedly")
            }
        )
        val groq = FakeGroqClient(prefs, hasKeyVal = false)
        val cf = FakeCloudflareClient(prefs)
        val nv = FakeNvidiaNimClient(prefs)
        val google = FakeGoogleClient { texts ->
            texts.map { "Google: $it" }
        }

        val router = TranslationRouter(gemini, groq, cf, nv, google, prefs)
        router.activeEngine = TranslationEngine.GEMINI
        router.useCache = false

        val streamDelivered = mutableMapOf<Int, String>()
        val result = router.translateBatchStreaming(listOf("stream1", "stream2")) { idx, trans ->
            streamDelivered[idx] = trans
        }

        assertEquals(listOf("Google: stream1", "Google: stream2"), result)
        assertEquals("Google: stream1", streamDelivered[0])
        assertEquals("Google: stream2", streamDelivered[1])

        val geminiStats = router.statsFor(TranslationEngine.GEMINI)
        assertEquals(1, geminiStats.total)
        assertEquals(0, geminiStats.ok)
        assertEquals(1, geminiStats.fail)
        assertEquals("E504", geminiStats.lastErrorCode)

        val googleStats = router.statsFor(TranslationEngine.GOOGLE)
        assertEquals(1, googleStats.total)
        assertEquals(1, googleStats.ok)
        assertEquals(0, googleStats.fail)
    }

    @Test
    fun testIntermediateAiGroqPartialFailureFallsBackToGoogle() = runBlocking {
        val prefs = createMockSharedPreferences()
        val gemini = FakeGeminiClient(prefs) {
            throw QuotaExceededException("Gemini quota 429")
        }
        val groq = FakeGroqClient(prefs, hasKeyVal = true) { texts ->
            listOf("Groq: " + texts[0], "") // only first translated
        }
        val cf = FakeCloudflareClient(prefs)
        val nv = FakeNvidiaNimClient(prefs)
        val google = FakeGoogleClient { texts ->
            texts.map { "Google: $it" }
        }

        val router = TranslationRouter(gemini, groq, cf, nv, google, prefs)
        router.activeEngine = TranslationEngine.GEMINI
        router.useCache = false

        val result = router.translateBatch(listOf("text1", "text2"))
        assertEquals(listOf("Groq: text1", "Google: text2"), result)

        val geminiStats = router.statsFor(TranslationEngine.GEMINI)
        assertEquals(1, geminiStats.total)
        assertEquals(0, geminiStats.ok)
        assertEquals(1, geminiStats.fail)
        assertEquals("E429", geminiStats.lastErrorCode)

        val groqStats = router.statsFor(TranslationEngine.GROQ)
        assertEquals(1, groqStats.total)
        assertEquals(0, groqStats.ok)
        assertEquals(1, groqStats.fail)

        val googleStats = router.statsFor(TranslationEngine.GOOGLE)
        assertEquals(1, googleStats.total)
        assertEquals(1, googleStats.ok)
        assertEquals(0, googleStats.fail)
    }

    @Test
    fun testChineseSourceUntranslatedIdeographsFallsBackToGoogle() = runBlocking {
        val prefs = createMockSharedPreferences()
        val gemini = FakeGeminiClient(prefs) {
            listOf("你好世界") // Returned Chinese ideographs unchanged
        }
        val groq = FakeGroqClient(prefs, hasKeyVal = false)
        val cf = FakeCloudflareClient(prefs)
        val nv = FakeNvidiaNimClient(prefs)
        val google = FakeGoogleClient {
            listOf("Chào thế giới")
        }

        val router = TranslationRouter(gemini, groq, cf, nv, google, prefs)
        router.setSourceLanguage(com.mangatranslator.ocr.SourceLanguage.CHINESE)
        router.activeEngine = TranslationEngine.GEMINI
        router.useCache = false

        val result = router.translateBatch(listOf("你好世界"))
        assertEquals(listOf("Chào thế giới"), result)

        val geminiStats = router.statsFor(TranslationEngine.GEMINI)
        assertEquals(1, geminiStats.total)
        assertEquals(0, geminiStats.ok)
        assertEquals(1, geminiStats.fail)
        assertEquals("E500", geminiStats.lastErrorCode)

        val googleStats = router.statsFor(TranslationEngine.GOOGLE)
        assertEquals(1, googleStats.total)
        assertEquals(1, googleStats.ok)
        assertEquals(0, googleStats.fail)
    }

    @Test
    fun testMultipleAlternatingSuccessAndFailureSessions() = runBlocking {
        val prefs = createMockSharedPreferences()
        var geminiFails = false
        var googleFails = false

        val gemini = FakeGeminiClient(prefs) { texts ->
            if (geminiFails) throw QuotaExceededException("429")
            else texts.map { "Gemini: $it" }
        }
        val groq = FakeGroqClient(prefs, hasKeyVal = false)
        val cf = FakeCloudflareClient(prefs)
        val nv = FakeNvidiaNimClient(prefs)
        val google = FakeGoogleClient { texts ->
            if (googleFails) throw RuntimeException("Google unreachable")
            else texts.map { "Google: $it" }
        }

        val router = TranslationRouter(gemini, groq, cf, nv, google, prefs)
        router.activeEngine = TranslationEngine.GEMINI
        router.useCache = false

        // Request 1: Gemini succeeds
        geminiFails = false
        val r1 = router.translateBatch(listOf("req1"))
        assertEquals(listOf("Gemini: req1"), r1)
        assertEquals(1, router.statsFor(TranslationEngine.GEMINI).total)
        assertEquals(1, router.statsFor(TranslationEngine.GEMINI).ok)
        assertEquals(0, router.statsFor(TranslationEngine.GEMINI).fail)
        assertEquals(0, router.statsFor(TranslationEngine.GOOGLE).total)

        // Request 2: Gemini fails -> Google succeeds
        geminiFails = true
        googleFails = false
        val r2 = router.translateBatch(listOf("req2"))
        assertEquals(listOf("Google: req2"), r2)
        assertEquals(2, router.statsFor(TranslationEngine.GEMINI).total)
        assertEquals(1, router.statsFor(TranslationEngine.GEMINI).ok)
        assertEquals(1, router.statsFor(TranslationEngine.GEMINI).fail)
        assertEquals(1, router.statsFor(TranslationEngine.GOOGLE).total)
        assertEquals(1, router.statsFor(TranslationEngine.GOOGLE).ok)
        assertEquals(0, router.statsFor(TranslationEngine.GOOGLE).fail)

        // Request 3: Gemini succeeds
        geminiFails = false
        val r3 = router.translateBatch(listOf("req3"))
        assertEquals(listOf("Gemini: req3"), r3)
        assertEquals(3, router.statsFor(TranslationEngine.GEMINI).total)
        assertEquals(2, router.statsFor(TranslationEngine.GEMINI).ok)
        assertEquals(1, router.statsFor(TranslationEngine.GEMINI).fail)
        assertEquals(1, router.statsFor(TranslationEngine.GOOGLE).total)
        assertEquals(1, router.statsFor(TranslationEngine.GOOGLE).ok)
        assertEquals(0, router.statsFor(TranslationEngine.GOOGLE).fail)

        // Request 4: Gemini fails -> Google fails
        geminiFails = true
        googleFails = true
        val r4 = router.translateBatch(listOf("req4"))
        assertEquals(listOf(""), r4)
        assertEquals(4, router.statsFor(TranslationEngine.GEMINI).total)
        assertEquals(2, router.statsFor(TranslationEngine.GEMINI).ok)
        assertEquals(2, router.statsFor(TranslationEngine.GEMINI).fail)
        assertEquals(2, router.statsFor(TranslationEngine.GOOGLE).total)
        assertEquals(1, router.statsFor(TranslationEngine.GOOGLE).ok)
        assertEquals(1, router.statsFor(TranslationEngine.GOOGLE).fail)

        // Request 5: Gemini succeeds
        geminiFails = false
        val r5 = router.translateBatch(listOf("req5"))
        assertEquals(listOf("Gemini: req5"), r5)
        assertEquals(5, router.statsFor(TranslationEngine.GEMINI).total)
        assertEquals(3, router.statsFor(TranslationEngine.GEMINI).ok)
        assertEquals(2, router.statsFor(TranslationEngine.GEMINI).fail)
        assertEquals(2, router.statsFor(TranslationEngine.GOOGLE).total)
        assertEquals(1, router.statsFor(TranslationEngine.GOOGLE).ok)
        assertEquals(1, router.statsFor(TranslationEngine.GOOGLE).fail)
    }

    @Test
    fun testE503DoesNotPenalizeKeyCooldownAndShorterCooldownDoesNotOverrideLonger() {
        val prefs = createMockSharedPreferences()
        val key503 = "key_e503_no_cooldown"
        val key429 = "key_e429_long_cooldown"
        ApiKeyUsageTracker.clearKeyStatus(key503)
        ApiKeyUsageTracker.clearKeyStatus(key429)

        ApiKeyUsageTracker.recordFailure(prefs, key503, "E503")
        assertFalse(ApiKeyUsageTracker.isKeyInCooldown(key503))

        ApiKeyUsageTracker.markCooldown(key429, 60_000L)
        val longExpiry = ApiKeyUsageTracker.getCooldownExpiry(key429)
        ApiKeyUsageTracker.markCooldown(key429, 5_000L)
        assertEquals(longExpiry, ApiKeyUsageTracker.getCooldownExpiry(key429))

        ApiKeyUsageTracker.clearKeyStatus(key503)
        ApiKeyUsageTracker.clearKeyStatus(key429)
    }

    @Test
    fun testDeferredOnAiErrorOnlyFiresWhenFallbackFails() = runBlocking {
        val prefs = createMockSharedPreferences()
        val errors = mutableListOf<String>()
        val gemini = FakeGeminiClient(prefs) {
            throw TranslationException("Gemini overloaded", 503)
        }
        val groq = FakeGroqClient(prefs, hasKeyVal = true) {
            listOf("Groq: Thành công")
        }
        val cf = FakeCloudflareClient(prefs)
        val nv = FakeNvidiaNimClient(prefs)
        val google = FakeGoogleClient { listOf("") }

        val router = TranslationRouter(gemini, groq, cf, nv, google, prefs)
        router.activeEngine = TranslationEngine.GEMINI
        router.useCache = false
        router.onAiError = { errors.add(it) }

        val resOk = router.translateBatch(listOf("Hello"))
        assertEquals(listOf("Groq: Thành công"), resOk)
        assertTrue("onAiError should not fire when fallback succeeds", errors.isEmpty())
        assertEquals("E503", router.statsFor(TranslationEngine.GEMINI).lastErrorCode)

        // Now all fail -> onAiError fires
        val groqFail = FakeGroqClient(prefs, hasKeyVal = false)
        val routerFail = TranslationRouter(gemini, groqFail, cf, nv, google, prefs)
        routerFail.activeEngine = TranslationEngine.GEMINI
        routerFail.useCache = false
        routerFail.onAiError = { errors.add(it) }

        val resFail = routerFail.translateBatch(listOf("Hello2"))
        assertEquals(listOf(""), resFail)
        assertEquals(1, errors.size)
    }

    @Test
    fun testE503AutoSwitchRequiresTwoConsecutiveServerErrors() = runBlocking {
        val prefs = createMockSharedPreferences()
        var shouldFail503 = true
        val switches = mutableListOf<TranslationEngine>()
        val gemini = FakeGeminiClient(prefs) { texts ->
            if (shouldFail503) throw TranslationException("Server overloaded", 503)
            texts.map { "Gemini: $it" }
        }
        val groq = FakeGroqClient(prefs, hasKeyVal = true) { texts ->
            texts.map { "Groq: $it" }
        }
        val cf = FakeCloudflareClient(prefs)
        val nv = FakeNvidiaNimClient(prefs)
        val google = FakeGoogleClient { texts -> texts }

        val router = TranslationRouter(gemini, groq, cf, nv, google, prefs)
        router.activeEngine = TranslationEngine.GEMINI
        router.useCache = false
        router.onEngineSwitch = { switches.add(it) }

        // 1st E503: should fallback to Groq, but NOT permanently switch activeEngine
        router.translateBatch(listOf("One"))
        assertEquals(TranslationEngine.GEMINI, router.activeEngine)
        assertTrue(switches.isEmpty())

        // Success resets consecutive counter
        shouldFail503 = false
        router.translateBatch(listOf("Two"))
        assertEquals(TranslationEngine.GEMINI, router.activeEngine)

        // Two consecutive E503s -> switch activeEngine to GROQ
        shouldFail503 = true
        router.translateBatch(listOf("Three"))
        assertEquals(TranslationEngine.GEMINI, router.activeEngine)
        router.translateBatch(listOf("Four"))
        assertEquals(TranslationEngine.GROQ, router.activeEngine)
        assertEquals(listOf(TranslationEngine.GROQ), switches)
    }

    @Test
    fun testCancellationPropagatesWithoutRecordingE999() = runBlocking {
        val prefs = createMockSharedPreferences()
        val errors = mutableListOf<String>()
        var googleCalled = false
        val gemini = FakeGeminiClient(prefs) {
            delay(5_000L)
            listOf("Done")
        }
        val groq = FakeGroqClient(prefs, hasKeyVal = false)
        val cf = FakeCloudflareClient(prefs)
        val nv = FakeNvidiaNimClient(prefs)
        val google = FakeGoogleClient {
            googleCalled = true
            listOf("Google")
        }

        val router = TranslationRouter(gemini, groq, cf, nv, google, prefs)
        router.activeEngine = TranslationEngine.GEMINI
        router.useCache = false
        router.onAiError = { errors.add(it) }

        val deferred = async { router.translateBatch(listOf("Slow")) }
        delay(50L)
        deferred.cancel()

        var caughtCancel = false
        try {
            deferred.await()
        } catch (_: CancellationException) {
            caughtCancel = true
        }
        assertTrue(caughtCancel)
        assertFalse(googleCalled)
        assertTrue(errors.isEmpty())
        assertEquals(0, router.statsFor(TranslationEngine.GEMINI).fail)
        assertEquals("", router.statsFor(TranslationEngine.GEMINI).lastErrorCode)
    }
}
