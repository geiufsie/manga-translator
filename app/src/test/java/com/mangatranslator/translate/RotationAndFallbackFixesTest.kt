package com.mangatranslator.translate

import android.content.SharedPreferences
import com.mangatranslator.ocr.SourceLanguage
import com.mangatranslator.util.ApiKeyUsageTracker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger

class RotationAndFallbackFixesTest {

    private fun createMockPrefs(initial: Map<String, Any?> = emptyMap()): SharedPreferences {
        val map: MutableMap<String, Any?> = initial.toMutableMap()
        return object : SharedPreferences {
            override fun getAll(): MutableMap<String, *> = map
            override fun getString(key: String?, defValue: String?): String? = (map[key] as? String) ?: defValue
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
            override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue
            override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue
            override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue
            override fun getBoolean(key: String?, defValue: Boolean): Boolean = (map[key] as? Boolean) ?: defValue
            override fun contains(key: String?): Boolean = map.containsKey(key)
            override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
                val temp = mutableMapOf<String, Any?>()
                val toRemove = mutableSetOf<String>()
                var clear = false
                override fun putString(key: String?, value: String?) = apply { if (key != null) temp[key] = value }
                override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) temp[key] = values }
                override fun putInt(key: String?, value: Int) = apply { if (key != null) temp[key] = value }
                override fun putLong(key: String?, value: Long) = apply { if (key != null) temp[key] = value }
                override fun putFloat(key: String?, value: Float) = apply { if (key != null) temp[key] = value }
                override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) temp[key] = value }
                override fun remove(key: String?) = apply { if (key != null) toRemove.add(key) }
                override fun clear() = apply { clear = true }
                override fun commit(): Boolean { apply(); return true }
                override fun apply() {
                    if (clear) map.clear()
                    toRemove.forEach { map.remove(it) }
                    map.putAll(temp)
                }
            }
            override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
            override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        }
    }

    private data class MockResponse(
        val code: Int,
        val body: String,
        val headers: Map<String, String> = emptyMap()
    )

    private inline fun withMockServer(
        noinline handler: (path: String, headers: Map<String, String>, body: String) -> MockResponse,
        block: (port: Int) -> Unit
    ) {
        val serverSocket = ServerSocket(0)
        val port = serverSocket.localPort
        val thread = Thread {
            try {
                while (!serverSocket.isClosed) {
                    val socket = try { serverSocket.accept() } catch (_: Exception) { break }
                    Thread {
                        try {
                            val inStream = socket.getInputStream()
                            val headerBytes = ByteArrayOutputStream()
                            var matched = 0
                            while (true) {
                                val b = inStream.read()
                                if (b < 0) break
                                headerBytes.write(b)
                                if ((matched == 0 || matched == 2) && b == '\r'.code) matched++
                                else if ((matched == 1 || matched == 3) && b == '\n'.code) matched++
                                else matched = if (b == '\r'.code) 1 else 0
                                if (matched == 4) break
                            }
                            val lines = headerBytes.toString("UTF-8").lines()
                            val path = lines.firstOrNull()?.split(" ")?.getOrNull(1) ?: "/"
                            val reqHeaders = mutableMapOf<String, String>()
                            var contentLength = 0
                            for (line in lines.drop(1)) {
                                val idx = line.indexOf(':')
                                if (idx > 0) {
                                    val k = line.substring(0, idx).trim().lowercase()
                                    val v = line.substring(idx + 1).trim()
                                    reqHeaders[k] = v
                                    if (k == "content-length") contentLength = v.toIntOrNull() ?: 0
                                }
                            }
                            val reqBody = if (contentLength > 0) {
                                val buf = ByteArray(contentLength)
                                var total = 0
                                while (total < contentLength) {
                                    val r = inStream.read(buf, total, contentLength - total)
                                    if (r <= 0) break
                                    total += r
                                }
                                String(buf, 0, total, Charsets.UTF_8)
                            } else ""
                            val resp = handler(path, reqHeaders, reqBody)
                            val bytes = resp.body.toByteArray(Charsets.UTF_8)
                            val contentType = if (path.contains("alt=sse")) "text/event-stream; charset=utf-8" else "application/json; charset=utf-8"
                            val extra = resp.headers.entries.joinToString("") { "${it.key}: ${it.value}\r\n" }
                            val head = "HTTP/1.1 ${resp.code} Status\r\n" +
                                "Content-Type: $contentType\r\n" +
                                extra +
                                "Content-Length: ${bytes.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            val out = socket.getOutputStream()
                            out.write(head.toByteArray(Charsets.UTF_8))
                            out.write(bytes)
                            out.flush()
                        } catch (_: Exception) {
                        } finally {
                            runCatching { socket.close() }
                        }
                    }.start()
                }
            } catch (_: Exception) {}
        }.apply { isDaemon = true; start() }
        try {
            block(port)
        } finally {
            runCatching { serverSocket.close() }
            thread.interrupt()
        }
    }

    @Test
    fun gemini400ApiKeyInvalid_rotatesKeyWithoutDowngradingModel() = runBlocking {
        val badKey = "AIza_bad_key_400_test"
        val goodKey = "AIza_good_key_400_test"
        ApiKeyUsageTracker.clearKeyStatus(badKey)
        ApiKeyUsageTracker.clearKeyStatus(goodKey)
        val requestedPaths = mutableListOf<String>()

        withMockServer({ path, headers, _ ->
            requestedPaths.add(path)
            val key = headers["x-goog-api-key"]
            if (key == badKey) {
                MockResponse(
                    400,
                    """{"error":{"code":400,"message":"API key not valid. Please pass a valid API key.","status":"INVALID_ARGUMENT","details":[{"reason":"API_KEY_INVALID"}]}}"""
                )
            } else if (path.contains("alt=sse")) {
                MockResponse(200, "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"[\\\"Thành công\\\"]\"}]}}]}\n\n")
            } else {
                MockResponse(200, """{"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"[\"Thành công\"]"}]}}]}""")
            }
        }) { port ->
            val prefs = createMockPrefs()
            val client = GeminiTranslateClient(listOf(badKey, goodKey), prefs).apply {
                customBaseUrl = "http://127.0.0.1:$port"
                streamCallbackDispatcher = Dispatchers.Unconfined
            }

            // Batch call
            val resBatch = client.translateBatch(listOf("Hello"))
            assertEquals(listOf("Thành công"), resBatch)
            assertEquals("Must stay on primary model, not cascade to 2.5-flash", "gemini-3.5-flash-lite", client.activeModel)
            assertTrue("Dead 400 API_KEY_INVALID key must be marked invalid", ApiKeyUsageTracker.isKeyInvalid(badKey))
            assertTrue(requestedPaths.all { it.contains("gemini-3.5-flash-lite") })

            // Streaming call with fresh status on badKey
            ApiKeyUsageTracker.clearKeyStatus(badKey)
            client.currentKeyIndex = 0
            requestedPaths.clear()

            val resStream = client.translateBatchStreaming(listOf("World")) { _, _ -> }
            assertEquals(listOf("Thành công"), resStream)
            assertEquals("gemini-3.5-flash-lite", client.activeModel)
            assertTrue(ApiKeyUsageTracker.isKeyInvalid(badKey))
            assertTrue(requestedPaths.all { it.contains("gemini-3.5-flash-lite") })
        }

        ApiKeyUsageTracker.clearKeyStatus(badKey)
        ApiKeyUsageTracker.clearKeyStatus(goodKey)
    }

    @Test
    fun gemini400ThinkingConfigRejected_retriesSameModelWithoutThinkingConfig() = runBlocking {
        val key = "AIza_thinking_400_test"
        ApiKeyUsageTracker.clearKeyStatus(key)
        val bodies = mutableListOf<String>()

        withMockServer({ _, _, body ->
            bodies.add(body)
            if (body.contains("thinkingConfig")) {
                MockResponse(400, """{"error":{"code":400,"message":"Invalid JSON payload received. Unknown name \"thinkingLevel\" at 'generation_config.thinking_config'"}}""")
            } else {
                MockResponse(200, """{"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"[\"Ổn rồi\"]"}]}}]}""")
            }
        }) { port ->
            val prefs = createMockPrefs()
            val client = GeminiTranslateClient(listOf(key), prefs).apply {
                customBaseUrl = "http://127.0.0.1:$port"
            }
            val res = client.translateBatch(listOf("Hello"))
            assertEquals(listOf("Ổn rồi"), res)
            assertEquals(2, bodies.size)
            assertTrue(bodies[0].contains("thinkingConfig"))
            assertFalse(bodies[1].contains("thinkingConfig"))
            assertEquals("gemini-3.5-flash-lite", client.activeModel)
        }
        ApiKeyUsageTracker.clearKeyStatus(key)
    }

    @Test
    fun gemini404NotFoundModel_staysSkippedAfterCooldownExpires() = runBlocking {
        val key = "AIza_404_skip_test"
        ApiKeyUsageTracker.clearKeyStatus(key)
        val requestedPaths = mutableListOf<String>()

        withMockServer({ path, _, _ ->
            requestedPaths.add(path)
            if (path.contains("gemini-3.5-flash-lite")) {
                MockResponse(404, """{"error":{"code":404,"message":"models/gemini-3.5-flash-lite is not found"}}""")
            } else {
                MockResponse(200, """{"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"[\"OK\"]"}]}}]}""")
            }
        }) { port ->
            val prefs = createMockPrefs()
            val client = GeminiTranslateClient(listOf(key), prefs).apply {
                customBaseUrl = "http://127.0.0.1:$port"
                modelCooldownDurationMs = 1L
            }
            assertEquals(listOf("OK"), client.translateBatch(listOf("Hi")))
            assertEquals("gemini-3.1-flash-lite", client.activeModel)
            Thread.sleep(15)
            requestedPaths.clear()

            assertEquals(listOf("OK"), client.translateBatch(listOf("Hi 2")))
            assertEquals("Known-404 model should not be re-hit after cooldown reset", 0, requestedPaths.count { it.contains("gemini-3.5-flash-lite") })
            assertEquals("gemini-3.1-flash-lite", client.activeModel)
        }
        ApiKeyUsageTracker.clearKeyStatus(key)
    }

    @Test
    fun apiKeyUsageTracker_perModelCooldownIsolatedAcrossModels() {
        val prefs = createMockPrefs()
        val k1 = "AIza_per_model_k1"
        val k2 = "AIza_per_model_k2"
        ApiKeyUsageTracker.clearKeyStatus(k1)
        ApiKeyUsageTracker.clearKeyStatus(k2)

        ApiKeyUsageTracker.recordFailure(prefs, k1, "E429", model = "model-A")
        assertTrue(ApiKeyUsageTracker.isKeyInCooldown(k1, model = "model-A"))
        assertFalse("Cooldown on model-A must not block model-B", ApiKeyUsageTracker.isKeyInCooldown(k1, model = "model-B"))

        // On model-A, k2 must come before k1
        assertEquals(k2, ApiKeyUsageTracker.getCandidateKeys(listOf(k1, k2), 0, model = "model-A").first().key)
        // On model-B, k1 still comes first (round-robin startIndex = 0)
        assertEquals(k1, ApiKeyUsageTracker.getCandidateKeys(listOf(k1, k2), 0, model = "model-B").first().key)

        // Success on model-B must NOT erase model-A cooldown
        ApiKeyUsageTracker.recordSuccess(prefs, k1, model = "model-B")
        assertTrue(ApiKeyUsageTracker.isKeyInCooldown(k1, model = "model-A"))

        ApiKeyUsageTracker.clearKeyStatus(k1)
        ApiKeyUsageTracker.clearKeyStatus(k2)
    }

    @Test
    fun groq429ShortRetry_returnsHttp200ResultAndHonorsUserSelectedModel() = runBlocking {
        val key = "gsk_retry_429_test"
        ApiKeyUsageTracker.clearKeyStatus(key)
        val calls = AtomicInteger(0)
        val requestedModels = mutableListOf<String>()

        withMockServer({ _, _, body ->
            val n = calls.incrementAndGet()
            val model = org.json.JSONObject(body).optString("model")
            requestedModels.add(model)
            if (n == 1) {
                MockResponse(
                    429,
                    """{"error":{"message":"Rate limit reached, please try again in 1s"}}""",
                    headers = mapOf("Retry-After" to "1")
                )
            } else {
                MockResponse(200, """{"choices":[{"message":{"content":"{\"t\":[\"Thành công sau retry\"]}"}}]}""")
            }
        }) { port ->
            val prefs = createMockPrefs(mapOf("groq_model" to "openai/gpt-oss-120b"))
            val client = GroqTranslateClient(listOf(key), prefs).apply {
                customChatEndpoint = "http://127.0.0.1:$port/chat/completions"
            }

            val res = client.translateBatch(listOf("Hello"))
            assertEquals(listOf("Thành công sau retry"), res)
            assertEquals(2, calls.get())
            assertEquals(listOf("openai/gpt-oss-120b", "openai/gpt-oss-120b"), requestedModels)
            assertEquals("openai/gpt-oss-120b", client.activeModel)
        }
        ApiKeyUsageTracker.clearKeyStatus(key)
    }

    @Test
    fun groqTransient503_doesNotOverwriteUserSelectedModel() = runBlocking {
        val key = "gsk_503_keep_model"
        ApiKeyUsageTracker.clearKeyStatus(key)

        withMockServer({ _, _, body ->
            val model = org.json.JSONObject(body).optString("model")
            if (model == "openai/gpt-oss-120b") {
                MockResponse(503, """{"error":{"message":"Overloaded"}}""")
            } else {
                MockResponse(200, """{"choices":[{"message":{"content":"{\"t\":[\"Fallback OK\"]}"}}]}""")
            }
        }) { port ->
            val prefs = createMockPrefs(mapOf("groq_model" to "openai/gpt-oss-120b"))
            val client = GroqTranslateClient(listOf(key), prefs).apply {
                customChatEndpoint = "http://127.0.0.1:$port/chat/completions"
            }

            val res = client.translateBatch(listOf("Hello"))
            assertEquals(listOf("Fallback OK"), res)
            assertEquals("Transient 503 must not overwrite user's saved model", "openai/gpt-oss-120b", client.activeModel)
        }
        ApiKeyUsageTracker.clearKeyStatus(key)
    }

    @Test
    fun openAiCompat_refreshesKeyPriorityPerModelAndRotatesOnBlankResponse() = runBlocking {
        val deadKey = "cf_dead_key_401"
        val goodKey = "cf_good_key_200"
        ApiKeyUsageTracker.clearKeyStatus(deadKey)
        ApiKeyUsageTracker.clearKeyStatus(goodKey)
        val secondaryAuths = mutableListOf<String>()

        withMockServer({ _, headers, body ->
            val auth = headers["authorization"].orEmpty()
            val model = org.json.JSONObject(body).optString("model")
            if (model == CloudflareTranslateClient.MODEL_GEMMA4) {
                if (auth.contains(deadKey)) {
                    MockResponse(401, """{"error":"unauthorized"}""")
                } else {
                    // Valid key returns empty translation -> should rotate to next model
                    MockResponse(200, """{"choices":[{"message":{"content":"{\"t\":[\"\"]}"}}]}""")
                }
            } else {
                secondaryAuths.add(auth)
                MockResponse(200, """{"choices":[{"message":{"content":"{\"t\":[\"Dịch từ model 2\"]}"}}]}""")
            }
        }) { port ->
            val prefs = createMockPrefs()
            val client = CloudflareTranslateClient(listOf(deadKey, goodKey), prefs).apply {
                customEndpoint = "http://127.0.0.1:$port/chat/completions"
            }

            val res = client.translateBatch(listOf("Hello"))
            assertEquals(listOf("Dịch từ model 2"), res)
            assertEquals(1, secondaryAuths.size)
            assertTrue("Fallback model must try goodKey first, not deadKey", secondaryAuths[0].contains(goodKey))
        }
        ApiKeyUsageTracker.clearKeyStatus(deadKey)
        ApiKeyUsageTracker.clearKeyStatus(goodKey)
    }

    @Test
    fun routerGeminiStreaming_usesCacheUpdatesHistoryAndPostProcessesFallback() = runBlocking {
        val prefs = createMockPrefs()
        val streamCalls = AtomicInteger(0)
        val gemini = object : GeminiTranslateClient(listOf("AIza_stream_cache_test"), prefs) {
            override suspend fun translateBatchStreaming(
                texts: List<String>,
                mangaHistory: Pair<List<String>, List<String>>?,
                onPartialResult: suspend (index: Int, translation: String) -> Unit
            ): List<String> {
                val call = streamCalls.incrementAndGet()
                if (call == 1) {
                    onPartialResult(0, "Xin chào")
                    return listOf("Xin chào", "") // 2nd item missing -> fallback Groq
                }
                error("Should have hit cache on 2nd call")
            }
        }
        val groq = object : GroqTranslateClient(listOf("gsk_fallback_postprocess"), prefs) {
            override suspend fun translateBatch(
                texts: List<String>,
                mangaHistory: Pair<List<String>, List<String>>?
            ): List<String> =
                listOf("Tạm biệtっ！") // contains trailing CJK kana + fullwidth punct
        }
        val router = TranslationRouter(
            gemini = gemini,
            groq = groq,
            cloudflare = CloudflareTranslateClient(emptyList(), prefs),
            nvidiaNim = NvidiaNimTranslateClient(emptyList(), prefs),
            google = GoogleTranslateClient(),
            prefs = prefs
        ).apply {
            activeEngine = TranslationEngine.GEMINI
            setSourceLanguage(SourceLanguage.JAPANESE)
            setTargetLanguage(TargetLanguage.VIETNAMESE)
            useCache = true
        }

        val partials1 = mutableMapOf<Int, String>()
        val res1 = router.translateBatchStreaming(listOf("おはよう", "さようなら")) { i, t -> partials1[i] = t }
        assertEquals(listOf("Xin chào", "Tạm biệt!"), res1)
        assertEquals("Tạm biệt!", partials1[1])
        assertEquals(1, streamCalls.get())

        // Second call with same texts must serve directly from cache without calling Gemini again
        val partials2 = mutableMapOf<Int, String>()
        val res2 = router.translateBatchStreaming(listOf("おはよう", "さようなら")) { i, t -> partials2[i] = t }
        assertEquals(listOf("Xin chào", "Tạm biệt!"), res2)
        assertEquals(mapOf(0 to "Xin chào", 1 to "Tạm biệt!"), partials2)
        assertEquals(1, streamCalls.get())
    }

    @Test
    fun geminiStreaming_truncatedSseWithoutFinishReason_fallsBackToNonStreamingAndIncludesSafetyBlockNone() = runBlocking {
        val key = "AIza_sse_trunc_test"
        ApiKeyUsageTracker.clearKeyStatus(key)
        val paths = mutableListOf<String>()
        var capturedBody = ""

        withMockServer({ path, _, body ->
            paths.add(path)
            if (capturedBody.isEmpty()) capturedBody = body
            if (path.contains("streamGenerateContent")) {
                // Simulate premature SSE EOF mid-sentence with no finishReason
                val partialSse = "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"[\\\"Bóng 1\\\", \\\"Bóng 2 bị cắt\"}]}}]}\n\n"
                MockResponse(200, partialSse)
            } else {
                // Non-streaming fallback on the SAME model returns full translation
                MockResponse(
                    200,
                    """{"candidates":[{"finishReason":"STOP","content":{"parts":[{"text":"[\"Bóng 1\", \"Bóng 2 đầy đủ\"]"}]}}]}"""
                )
            }
        }) { port ->
            val prefs = createMockPrefs()
            val client = GeminiTranslateClient(listOf(key), prefs).apply {
                customBaseUrl = "http://127.0.0.1:$port"
                streamCallbackDispatcher = Dispatchers.Unconfined
            }

            val partials = mutableMapOf<Int, String>()
            val res = client.translateBatchStreaming(listOf("One", "Two")) { i, t -> partials[i] = t }

            assertEquals(listOf("Bóng 1", "Bóng 2 đầy đủ"), res)
            assertEquals(mapOf(0 to "Bóng 1", 1 to "Bóng 2 đầy đủ"), partials)
            assertEquals("Must stay on gemini-3.5-flash-lite after non-streaming recovery", "gemini-3.5-flash-lite", client.activeModel)
            assertEquals(2, paths.size)
            assertTrue(paths[0].contains("gemini-3.5-flash-lite:streamGenerateContent"))
            assertTrue(paths[1].contains("gemini-3.5-flash-lite:generateContent"))

            // Verify safetySettings BLOCK_NONE is included in request body
            val safety = org.json.JSONObject(capturedBody).optJSONArray("safetySettings")
            assertTrue("Expected safetySettings array with 4 categories", safety != null && safety.length() == 4)
            for (i in 0 until safety!!.length()) {
                assertEquals("BLOCK_NONE", safety.getJSONObject(i).getString("threshold"))
            }
        }
        ApiKeyUsageTracker.clearKeyStatus(key)
    }
}
