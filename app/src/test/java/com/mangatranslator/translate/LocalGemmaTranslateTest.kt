package com.mangatranslator.translate

import android.content.SharedPreferences
import com.mangatranslator.model.ErrorCode
import com.mangatranslator.ocr.SourceLanguage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LocalGemmaTranslateTest {

    private class FakeLocalGemmaClient(
        private val ready: Boolean = true,
        private val throwOnCall: Throwable? = null,
        private val batchHandler: (List<String>) -> List<String> = { it.map { t -> "G4:$t" } }
    ) : LocalGemmaTranslateClient() {
        var calls = 0
        var lastTexts: List<String> = emptyList()

        override fun hasModel(): Boolean = ready

        override suspend fun translateBatch(
            texts: List<String>,
            mangaHistory: Pair<List<String>, List<String>>?
        ): List<String> {
            calls++
            lastTexts = texts
            throwOnCall?.let { throw it }
            return batchHandler(texts)
        }

        override suspend fun translateBatchStreaming(
            texts: List<String>,
            mangaHistory: Pair<List<String>, List<String>>?,
            onPartialResult: suspend (index: Int, translation: String) -> Unit
        ): List<String> {
            val res = translateBatch(texts, mangaHistory)
            res.forEachIndexed { i, s -> onPartialResult(i, s) }
            return res
        }
    }

    private fun fakePrefs(): SharedPreferences = object : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = data
        override fun getString(key: String?, defValue: String?) = data[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?) = defValues
        override fun getInt(key: String?, defValue: Int) = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long) = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float) = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean) = data[key] as? Boolean ?: defValue
        override fun contains(key: String?) = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            override fun putString(k: String?, v: String?) = apply { if (k != null) data[k] = v }
            override fun putStringSet(k: String?, v: MutableSet<String>?) = apply {}
            override fun putInt(k: String?, v: Int) = apply { if (k != null) data[k] = v }
            override fun putLong(k: String?, v: Long) = apply { if (k != null) data[k] = v }
            override fun putFloat(k: String?, v: Float) = apply { if (k != null) data[k] = v }
            override fun putBoolean(k: String?, v: Boolean) = apply { if (k != null) data[k] = v }
            override fun remove(k: String?) = apply { data.remove(k) }
            override fun clear() = apply { data.clear() }
            override fun commit() = true
            override fun apply() {}
        }
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }

    private fun makeRouter(
        prefs: SharedPreferences = fakePrefs(),
        gemini: GeminiTranslateClient = GeminiTranslateClient(emptyList(), prefs),
        google: GoogleTranslateClient = object : GoogleTranslateClient() {
            override suspend fun translateBatch(texts: List<String>) = texts.map { "GG:$it" }
        },
        localGemma: LocalGemmaTranslateClient? = null
    ) = TranslationRouter(
        gemini = gemini,
        groq = GroqTranslateClient(emptyList(), prefs),
        cloudflare = CloudflareTranslateClient(emptyList(), prefs),
        nvidiaNim = NvidiaNimTranslateClient(emptyList(), prefs),
        google = google,
        prefs = prefs,
        localGemma = localGemma
    )

    @Test
    fun parseBracketedLines_extractsAndCleansRolePrefixes() {
        val client = LocalGemmaTranslateClient()
        val raw = """
            [1] Khoan đã!
            [2] Dì: Không được... chạm vào chỗ đó!
            [3] Tôi: Chết tiệt... [NỘI TÂM] ướt đẫm rồi
            [4] Slup... Rùng mình!
        """.trimIndent()
        val parsed = client.parseBracketedLines(raw, 4)
        assertEquals(
            listOf(
                "Khoan đã!",
                "Không được... chạm vào chỗ đó!",
                "Chết tiệt... ướt đẫm rồi",
                "Slup... Rùng mình!"
            ),
            parsed
        )
    }

    @Test
    fun resolveModelFile_prefersGpuModelOverNpuModel() {
        val dir = Files.createTempDirectory("litert_test_").toFile()
        try {
            val npu = File(dir, "gemma-4-E2B-it_Qualcomm_SM8635.litertlm").apply { writeText("npu") }
            val gpu = File(dir, "gemma-4-E2B-it-text-4bit-octav-gpu.litertlm").apply { writeText("gpu") }
            val client = LocalGemmaTranslateClient(modelDirOverride = dir)
            assertTrue(client.hasModel())
            val resolved = client.resolveModelFile()
            assertNotNull(resolved)
            assertEquals(gpu.name, resolved?.name)
            assertFalse(resolved?.name == npu.name)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun resolveModelFile_returnsNullWhenEmpty() {
        val dir = Files.createTempDirectory("litert_empty_").toFile()
        try {
            val client = LocalGemmaTranslateClient(modelDirOverride = dir)
            assertFalse(client.hasModel())
            assertNull(client.resolveModelFile())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun router_localGemma4Streaming_deliversPartialAndPostProcesses() = runBlocking {
        val local = FakeLocalGemmaClient(ready = true) { texts ->
            texts.mapIndexed { idx, _ -> "[THOẠI] Shiori-san số $idx" }
        }
        var ggCalled = false
        val google = object : GoogleTranslateClient() {
            override suspend fun translateBatch(texts: List<String>): List<String> {
                ggCalled = true
                return texts.map { "GG:$it" }
            }
        }
        val router = makeRouter(google = google, localGemma = local)
        router.activeEngine = TranslationEngine.LOCAL_GEMMA4

        val streamed = mutableListOf<Pair<Int, String>>()
        val result = router.translateBatchStreaming(listOf("[THOẠI] A", "[NỘI TÂM] B")) { i, s ->
            streamed.add(i to s)
        }

        assertFalse(ggCalled)
        assertEquals(1, local.calls)
        assertEquals(listOf("Shiori -san số 0", "Shiori -san số 1"), result)
        assertEquals(listOf(0 to "Shiori -san số 0", 1 to "Shiori -san số 1"), streamed)
        assertEquals(1, router.statsFor(TranslationEngine.LOCAL_GEMMA4).ok)
    }

    @Test
    fun router_localGemma4MissingModel_reportsModelError() = runBlocking {
        val missing = FakeLocalGemmaClient(ready = false)
        val router = makeRouter(localGemma = missing)
        router.activeEngine = TranslationEngine.LOCAL_GEMMA4

        val res = router.translateBatch(listOf("テスト"))
        assertEquals(listOf(""), res)
        assertEquals(ErrorCode.MODEL_LOADING.code, router.lastFailureCode)
        assertEquals(1, router.statsFor(TranslationEngine.LOCAL_GEMMA4).fail)
        assertEquals(0, missing.calls)
    }

    @Test
    fun router_aiOfflineFallback_prefersGemma4WhenEnabledAndFallsBackToGoogleWhenDisabled() = runBlocking {
        val prefs = fakePrefs()
        val failingGemini = object : GeminiTranslateClient(listOf("AIzaFakeKey1234567890"), prefs) {
            override suspend fun translateBatch(
                texts: List<String>,
                mangaHistory: Pair<List<String>, List<String>>?
            ): List<String> =
                throw java.io.IOException("No network")
        }
        val local = FakeLocalGemmaClient(ready = true) { texts -> texts.map { "G4 Xin chào" } }
        var googleCalls = 0
        val google = object : GoogleTranslateClient() {
            override suspend fun translateBatch(texts: List<String>): List<String> {
                googleCalls++
                return texts.map { "GG Tạm biệt" }
            }
        }

        // Case 1: preferLocalGemmaFallback = true -> Gemma 4 handles offline fallback before Google
        val r1 = makeRouter(prefs = prefs, gemini = failingGemini, google = google, localGemma = local)
        r1.activeEngine = TranslationEngine.GEMINI
        r1.preferLocalGemmaFallback = true
        val res1 = r1.translateBatch(listOf("こんにちは"))
        assertEquals(listOf("G4 Xin chào"), res1)
        assertEquals(1, local.calls)
        assertEquals(0, googleCalls)

        // Case 2: preferLocalGemmaFallback = false -> Google handles offline fallback first
        r1.preferLocalGemmaFallback = false
        val res2 = r1.translateBatch(listOf("さようなら"))
        assertEquals(listOf("GG Tạm biệt"), res2)
        assertEquals(1, googleCalls)
        assertEquals(1, local.calls)
    }

    @Test
    fun formatCompactRelationship_preservesMultiLineCharacterSheetPronouns() {
        val client = LocalGemmaTranslateClient()
        client.characterRelationship = """
            Nhân vật:
              • A (Nozomi) — NỮ — có lồn/vú/tử cung; có thể mang thai/sinh con; KHÔNG có cặc/tinh hoàn
              • B (Yuuki) — NAM — có cặc/tinh hoàn; KHÔNG có lồn/vú/tử cung; KHÔNG thể mang thai

            Cách xưng hô:
              • A (Nozomi) là dì của B (Yuuki): xưng "dì", gọi B (Yuuki) là "cháu"
        """.trimIndent()
        client.innerThoughtPronouns = "tôi - thằng bé"
        val formatted = client.formatCompactRelationship()
        assertTrue(formatted.contains("A (Nozomi)"))
        assertTrue(formatted.contains("B (Yuuki)"))
        assertTrue(formatted.contains("xưng \"dì\""))
        assertTrue(formatted.contains("Nội tâm: tôi - thằng bé"))
    }

    @Test
    fun formatBenchmarkLog_formatsPrefillDecodeTtftAndTotal() {
        val msg = LocalGemmaTranslateClient.formatBenchmarkLog(
            bubbleCount = 12,
            prefillTokens = 320,
            prefillTokPerSec = 412.6,
            decodeTokens = 148,
            decodeTokPerSec = 19.3,
            sdkTtftMs = 820L,
            wallTtftMs = 845L,
            totalMs = 8490L,
            usedClone = true
        )
        assertTrue(msg.contains("bubbles=12"))
        assertTrue(msg.contains("prefill=320tok @ 412.6 tok/s"))
        assertTrue(msg.contains("decode=148tok @ 19.3 tok/s"))
        assertTrue(msg.contains("TTFT=820ms (wall=845ms)"))
        assertTrue(msg.contains("total=8490ms"))
        assertTrue(msg.contains("clone=true"))
    }
}
