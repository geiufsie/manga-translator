package com.mangatranslator.translate

import android.content.SharedPreferences
import com.mangatranslator.ocr.SourceLanguage
import com.mangatranslator.util.executeCancellable
import com.mangatranslator.util.llmHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger

class TranslationTimeoutAndCancelTest {

    private fun mockPrefs(): SharedPreferences {
        val map = mutableMapOf<String, Any?>()
        return object : SharedPreferences {
            override fun getAll(): MutableMap<String, *> = map
            override fun getString(key: String?, defValue: String?): String? = (map[key] as? String) ?: defValue
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = null
            override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue
            override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue
            override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue
            override fun getBoolean(key: String?, defValue: Boolean): Boolean = (map[key] as? Boolean) ?: defValue
            override fun contains(key: String?): Boolean = map.containsKey(key)
            override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
                override fun putString(key: String?, value: String?) = this
                override fun putStringSet(key: String?, values: MutableSet<String>?) = this
                override fun putInt(key: String?, value: Int) = this
                override fun putLong(key: String?, value: Long) = this
                override fun putFloat(key: String?, value: Float) = this
                override fun putBoolean(key: String?, value: Boolean) = this
                override fun remove(key: String?) = this
                override fun clear() = this
                override fun commit() = true
                override fun apply() {}
            }
            override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
            override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        }
    }

    @Test
    fun executeCancellable_abortsHangingHttpSocketImmediatelyOnTimeout() = runBlocking {
        val serverSocket = ServerSocket(0)
        val port = serverSocket.localPort
        val serverThread = Thread {
            try {
                val sock = serverSocket.accept()
                // Read headers and sleep 5s without sending HTTP response
                Thread.sleep(5000)
                sock.close()
            } catch (_: Exception) {}
        }.apply { isDaemon = true; start() }

        try {
            val t0 = System.currentTimeMillis()
            val res = withContext(Dispatchers.IO) {
                withTimeoutOrNull(200L) {
                    val req = Request.Builder().url("http://127.0.0.1:$port/slow").get().build()
                    llmHttpClient.executeCancellable(req) { it.body?.string() }
                }
            }
            val elapsed = System.currentTimeMillis() - t0
            assertNull("Expected timeout to return null", res)
            assertTrue("executeCancellable took ${elapsed}ms instead of aborting promptly", elapsed < 1500L)
        } finally {
            runCatching { serverSocket.close() }
            serverThread.interrupt()
        }
    }

    @Test
    fun translateBatchStreaming_preservesPartialStreamResultsOnFailureAndFillsMissingOnly() = runBlocking {
        val prefs = mockPrefs()
        val gemini = object : GeminiTranslateClient(listOf("AIzaFakeKey123456"), prefs) {
            override suspend fun translateBatchStreaming(
                texts: List<String>,
                mangaHistory: Pair<List<String>, List<String>>?,
                onPartialResult: suspend (index: Int, translation: String) -> Unit
            ): List<String> {
                onPartialResult(0, "Xin chào")
                throw TranslationException("Stream aborted mid-way", 503)
            }
        }
        val fallbackCalls = AtomicInteger(0)
        val fallbackBatchSizes = mutableListOf<Int>()
        val groq = object : GroqTranslateClient(listOf("gsk_FakeKey123456"), prefs) {
            override suspend fun translateBatch(
                texts: List<String>,
                mangaHistory: Pair<List<String>, List<String>>?
            ): List<String> {
                fallbackCalls.incrementAndGet()
                fallbackBatchSizes.add(texts.size)
                return texts.map { "Tạm biệt" }
            }
        }
        val cf = CloudflareTranslateClient(emptyList(), prefs)
        val nim = NvidiaNimTranslateClient(emptyList(), prefs)
        val google = GoogleTranslateClient()

        val router = TranslationRouter(gemini, groq, cf, nim, google, prefs)
        router.activeEngine = TranslationEngine.GEMINI

        val partialIndices = mutableListOf<Int>()
        val finalResult = router.translateBatchStreaming(listOf("おはよう", "さようなら")) { idx, _ ->
            partialIndices.add(idx)
        }

        assertEquals(listOf("Xin chào", "Tạm biệt"), finalResult)
        assertEquals(1, fallbackCalls.get())
        // Fallback must only translate the 1 missing item, not re-translate index 0!
        assertEquals(listOf(1), fallbackBatchSizes)
        assertEquals(listOf(0, 1), partialIndices)
    }

    @Test
    fun translateBatch_englishToUkrainian_doesNotTriggerFallbackOrError() = runBlocking {
        val prefs = mockPrefs()
        val gemini = object : GeminiTranslateClient(listOf("AIzaFakeKey123456"), prefs) {
            override suspend fun translateBatch(
                texts: List<String>,
                mangaHistory: Pair<List<String>, List<String>>?
            ): List<String> =
                listOf("Привіт, світе!", "Як справи сьогодні?")
        }
        val fallbackCalls = AtomicInteger(0)
        val groq = object : GroqTranslateClient(listOf("gsk_FakeKey123456"), prefs) {
            override suspend fun translateBatch(
                texts: List<String>,
                mangaHistory: Pair<List<String>, List<String>>?
            ): List<String> {
                fallbackCalls.incrementAndGet()
                return texts.map { "FALLBACK" }
            }
        }
        val cf = CloudflareTranslateClient(emptyList(), prefs)
        val nim = NvidiaNimTranslateClient(emptyList(), prefs)
        val google = GoogleTranslateClient()

        val errors = mutableListOf<String>()
        val router = TranslationRouter(gemini, groq, cf, nim, google, prefs)
        router.activeEngine = TranslationEngine.GEMINI
        router.setSourceLanguage(SourceLanguage.ENGLISH)
        router.setTargetLanguage(TargetLanguage.UKRAINIAN)
        router.onAiError = { errors.add(it) }

        val result = router.translateBatch(listOf("Hello, world!", "How are you today?"))

        assertEquals(listOf("Привіт, світе!", "Як справи сьогодні?"), result)
        assertEquals(0, fallbackCalls.get())
        assertTrue("Expected no error notification, got $errors", errors.isEmpty())
        assertNull(router.lastFailureCode)
    }

    @Test
    fun translateBatch_japaneseToChineseAndKorean_preservesTargetScriptsWithoutFallback() = runBlocking {
        val prefs = mockPrefs()
        val fallbackCalls = AtomicInteger(0)
        val groq = object : GroqTranslateClient(listOf("gsk_FakeKey123456"), prefs) {
            override suspend fun translateBatch(
                texts: List<String>,
                mangaHistory: Pair<List<String>, List<String>>?
            ): List<String> {
                fallbackCalls.incrementAndGet()
                return texts.map { "FALLBACK" }
            }
        }
        val cf = CloudflareTranslateClient(emptyList(), prefs)
        val nim = NvidiaNimTranslateClient(emptyList(), prefs)
        val google = GoogleTranslateClient()

        val zhGemini = object : GeminiTranslateClient(listOf("AIzaFakeKey123456"), prefs) {
            override suspend fun translateBatch(
                texts: List<String>,
                mangaHistory: Pair<List<String>, List<String>>?
            ): List<String> =
                listOf("你好，世界！")
        }
        val zhErrors = mutableListOf<String>()
        val zhRouter = TranslationRouter(zhGemini, groq, cf, nim, google, prefs).apply {
            activeEngine = TranslationEngine.GEMINI
            setSourceLanguage(SourceLanguage.JAPANESE)
            setTargetLanguage(TargetLanguage.CHINESE)
            onAiError = { zhErrors.add(it) }
        }
        assertEquals(listOf("你好，世界！"), zhRouter.translateBatch(listOf("こんにちは、世界！")))
        assertTrue("Expected no error for JP->ZH, got $zhErrors", zhErrors.isEmpty())

        val koGemini = object : GeminiTranslateClient(listOf("AIzaFakeKey123456"), prefs) {
            override suspend fun translateBatch(
                texts: List<String>,
                mangaHistory: Pair<List<String>, List<String>>?
            ): List<String> =
                listOf("안녕하세요, 세계!")
        }
        val koErrors = mutableListOf<String>()
        val koRouter = TranslationRouter(koGemini, groq, cf, nim, google, prefs).apply {
            activeEngine = TranslationEngine.GEMINI
            setSourceLanguage(SourceLanguage.JAPANESE)
            setTargetLanguage(TargetLanguage.KOREAN)
            onAiError = { koErrors.add(it) }
        }
        assertEquals(listOf("안녕하세요, 세계!"), koRouter.translateBatch(listOf("こんにちは、世界！")))
        assertTrue("Expected no error for JP->KO, got $koErrors", koErrors.isEmpty())
        assertEquals(0, fallbackCalls.get())
    }

    @Test
    fun translateBatch_overlappingConcurrentCallsPreserveStatsAndHistoryIntegrity() = runBlocking {
        val prefs = mockPrefs()
        val seenHistories = java.util.concurrent.CopyOnWriteArrayList<Pair<List<String>, List<String>>?>()
        val gemini = object : GeminiTranslateClient(listOf("AIzaFakeKey123456"), prefs) {
            override suspend fun translateBatch(
                texts: List<String>,
                mangaHistory: Pair<List<String>, List<String>>?
            ): List<String> {
                val snapBefore = mangaHistory?.let { it.first.toList() to it.second.toList() }
                seenHistories.add(snapBefore)
                kotlinx.coroutines.delay(5)
                // Parameter snapshot must never mutate while the request is in flight
                assertEquals(snapBefore, mangaHistory)
                if (mangaHistory != null) {
                    assertEquals(mangaHistory.first.size, mangaHistory.second.size)
                    for (k in mangaHistory.first.indices) {
                        assertEquals("DỊCH:${mangaHistory.first[k]}", mangaHistory.second[k])
                    }
                }
                return texts.map { "DỊCH:$it" }
            }
        }
        val groq = GroqTranslateClient(emptyList(), prefs)
        val cf = CloudflareTranslateClient(emptyList(), prefs)
        val nim = NvidiaNimTranslateClient(emptyList(), prefs)
        val google = GoogleTranslateClient()
        val router = TranslationRouter(gemini, groq, cf, nim, google, prefs).apply {
            activeEngine = TranslationEngine.GEMINI
            setSourceLanguage(SourceLanguage.ENGLISH)
            setTargetLanguage(TargetLanguage.VIETNAMESE)
            useCache = false
        }

        // Prime mangaHistory with 2 sequential pages so concurrent calls all observe non-null snapshots
        router.translateBatch(listOf("Seed A 0", "Seed B 0"))
        router.translateBatch(listOf("Seed A 1", "Seed B 1"))

        val pageCount = 40
        val results = kotlinx.coroutines.coroutineScope {
            (0 until pageCount).map { i ->
                async(Dispatchers.Default) {
                    router.translateBatch(listOf("Line A $i", "Line B $i"))
                }
            }.map { it.await() }
        }
        for (i in 0 until pageCount) {
            assertEquals(listOf("DỊCH:Line A $i", "DỊCH:Line B $i"), results[i])
        }
        val stats = router.statsFor(TranslationEngine.GEMINI)
        assertEquals(pageCount + 2, stats.total)
        assertEquals(pageCount + 2, stats.ok)
        assertEquals(0, stats.fail)
        assertEquals(pageCount + 2, seenHistories.size)
        // All 40 concurrent calls must have received non-null immutable snapshots
        assertTrue("Expected all concurrent calls to receive non-null history snapshots", seenHistories.drop(2).all { it != null })
    }
}
