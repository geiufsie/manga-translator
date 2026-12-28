package com.mangatranslator.translate

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GroqTranslateClientTest {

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
            override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
                val temp = mutableMapOf<String, Any?>()
                val toRemove = mutableSetOf<String>()
                var clear = false
                override fun putString(key: String?, value: String?): SharedPreferences.Editor { if (key != null) temp[key] = value; return this }
                override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor { if (key != null) temp[key] = values; return this }
                override fun putInt(key: String?, value: Int): SharedPreferences.Editor { if (key != null) temp[key] = value; return this }
                override fun putLong(key: String?, value: Long): SharedPreferences.Editor { if (key != null) temp[key] = value; return this }
                override fun putFloat(key: String?, value: Float): SharedPreferences.Editor { if (key != null) temp[key] = value; return this }
                override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor { if (key != null) temp[key] = value; return this }
                override fun remove(key: String?): SharedPreferences.Editor { if (key != null) toRemove.add(key); return this }
                override fun clear(): SharedPreferences.Editor { clear = true; return this }
                override fun commit(): Boolean { apply(); return true }
                override fun apply() {
                    if (clear) map.clear()
                    for (r in toRemove) map.remove(r)
                    map.putAll(temp)
                }
            }
            override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
            override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        }
    }

    @Test
    fun testEndpointsAndModelConstants() {
        assertEquals("https://api.groq.com/openai/v1/chat/completions", GroqTranslateClient.ENDPOINT)
        assertEquals("https://api.groq.com/openai/v1/models", GroqTranslateClient.MODELS_ENDPOINT)
        assertEquals("llama-3.3-70b-versatile", GroqTranslateClient.MODEL_PRIMARY)
        assertEquals("llama-3.1-8b-instant", GroqTranslateClient.MODEL_FALLBACK)
        assertTrue(GroqTranslateClient.SUGGESTED_MODELS.contains("llama-3.3-70b-versatile"))
        assertTrue(GroqTranslateClient.SUGGESTED_MODELS.contains("llama-3.1-8b-instant"))
    }

    @Test
    fun testSanitizeGroqModel() {
        // Null or blank defaults to MODEL_PRIMARY
        assertEquals(GroqTranslateClient.MODEL_PRIMARY, GroqTranslateClient.sanitizeGroqModel(null))
        assertEquals(GroqTranslateClient.MODEL_PRIMARY, GroqTranslateClient.sanitizeGroqModel(""))
        assertEquals(GroqTranslateClient.MODEL_PRIMARY, GroqTranslateClient.sanitizeGroqModel("   "))

        // Decommissioned models automatically migrate
        assertEquals(GroqTranslateClient.MODEL_PRIMARY, GroqTranslateClient.sanitizeGroqModel("llama-3.1-70b-versatile"))
        assertEquals(GroqTranslateClient.MODEL_PRIMARY, GroqTranslateClient.sanitizeGroqModel("llama-3.1-70b"))
        assertEquals(GroqTranslateClient.MODEL_PRIMARY, GroqTranslateClient.sanitizeGroqModel("llama3-70b-8192"))
        assertEquals(GroqTranslateClient.MODEL_PRIMARY, GroqTranslateClient.sanitizeGroqModel("mixtral-8x7b-32768"))
        assertEquals(GroqTranslateClient.MODEL_FALLBACK, GroqTranslateClient.sanitizeGroqModel("llama-3.2-1b-preview"))
        assertEquals(GroqTranslateClient.MODEL_FALLBACK, GroqTranslateClient.sanitizeGroqModel("llama-3.2-3b-preview"))
        assertEquals(GroqTranslateClient.MODEL_FALLBACK, GroqTranslateClient.sanitizeGroqModel("llama3-8b-8192"))

        // Active models remain unchanged
        assertEquals("llama-3.3-70b-versatile", GroqTranslateClient.sanitizeGroqModel("llama-3.3-70b-versatile"))
        assertEquals("llama-3.1-8b-instant", GroqTranslateClient.sanitizeGroqModel("llama-3.1-8b-instant"))
        assertEquals("openai/gpt-oss-120b", GroqTranslateClient.sanitizeGroqModel("openai/gpt-oss-120b"))
    }

    @Test
    fun testAddKeyAndTrimming() {
        val prefs = createMockSharedPreferences()
        val client = GroqTranslateClient(mutableListOf(), prefs)

        assertFalse(client.hasKey())
        assertEquals(0, client.getKeyCount())

        // Add key with whitespace
        client.addKey("  gsk_test_key_1  \n")
        assertTrue(client.hasKey())
        assertEquals(1, client.getKeyCount())
        assertEquals("gsk_test_key_1", client.getKeys()[0])

        // Add duplicate (even with whitespace)
        client.addKey("gsk_test_key_1")
        client.addKey("  gsk_test_key_1  ")
        assertEquals(1, client.getKeyCount())

        // Add blank
        client.addKey("   ")
        assertEquals(1, client.getKeyCount())

        // Add second key
        client.addKey("gsk_test_key_2")
        assertEquals(2, client.getKeyCount())
        assertEquals(listOf("gsk_test_key_1", "gsk_test_key_2"), client.getKeys())

        // Remove key
        client.removeKey(0)
        assertEquals(1, client.getKeyCount())
        assertEquals("gsk_test_key_2", client.getKeys()[0])
    }

    @Test
    fun testActiveModelAndSetModel() {
        val prefs = createMockSharedPreferences()
        prefs.edit().putBoolean("prefer_quality_model", true).apply()
        val client = GroqTranslateClient(mutableListOf(), prefs)

        // Default
        assertEquals(GroqTranslateClient.MODEL_PRIMARY, client.activeModel)

        // Set to custom active model
        client.setModel("llama-3.1-8b-instant")
        assertEquals("llama-3.1-8b-instant", client.activeModel)
        assertEquals("llama-3.1-8b-instant", prefs.getString("groq_model", null))

        // Set decommissioned model should automatically sanitize
        client.setModel("llama-3.1-70b-versatile")
        assertEquals(GroqTranslateClient.MODEL_PRIMARY, client.activeModel)
        assertEquals(GroqTranslateClient.MODEL_PRIMARY, prefs.getString("groq_model", null))

        // Reading activeModel when prefs contains a legacy decommissioned model automatically updates prefs
        prefs.edit().putString("groq_model", "llama-3.1-70b-versatile").apply()
        assertEquals("llama-3.1-70b-versatile", prefs.getString("groq_model", null))
        val healedModel = client.activeModel
        assertEquals(GroqTranslateClient.MODEL_PRIMARY, healedModel)
        assertEquals(GroqTranslateClient.MODEL_PRIMARY, prefs.getString("groq_model", null))

        // Same for 8b decommissioned model
        prefs.edit().putString("groq_model", "llama3-8b-8192").apply()
        assertEquals(GroqTranslateClient.MODEL_FALLBACK, client.activeModel)
        assertEquals(GroqTranslateClient.MODEL_FALLBACK, prefs.getString("groq_model", null))
    }

    @Test
    fun testSanitizeAdditionalModels() {
        assertEquals("llama-3.1-8b-instant", GroqTranslateClient.sanitizeGroqModel("llama-3.1-8b"))
        assertEquals("llama-3.3-70b-versatile", GroqTranslateClient.sanitizeGroqModel("llama-3.3-70b"))
        assertEquals("llama-3.1-8b-instant", GroqTranslateClient.sanitizeGroqModel("llama3-8b"))
        assertEquals("llama-3.3-70b-versatile", GroqTranslateClient.sanitizeGroqModel("llama3-70b"))
        assertEquals("openai/gpt-oss-120b", GroqTranslateClient.sanitizeGroqModel("gpt-oss-120b"))
        assertEquals("openai/gpt-oss-20b", GroqTranslateClient.sanitizeGroqModel("gpt-oss-20b"))
        assertEquals("deepseek-r1-distill-llama-70b", GroqTranslateClient.sanitizeGroqModel("deepseek-r1-70b"))
        assertEquals("llama-3.1-8b-instant", GroqTranslateClient.sanitizeGroqModel("gemma2-9b-it"))
        assertEquals("llama-3.3-70b-versatile", GroqTranslateClient.sanitizeGroqModel("llama2-70b-4096"))
        assertEquals(GroqTranslateClient.MODEL_PRIMARY, GroqTranslateClient.sanitizeGroqModel("totally-unknown-model"))
    }

    @Test
    fun testParseModelIds() {
        val sampleJson = """
            {
                "object": "list",
                "data": [
                    {"id": "llama-3.3-70b-versatile", "active": true},
                    {"id": "llama-3.1-8b-instant", "active": true},
                    {"id": "deprecated-model", "active": false},
                    {"id": "whisper-large-v3"}
                ]
            }
        """.trimIndent()

        val parsed = GroqTranslateClient.parseModelIds(sampleJson)
        assertEquals(listOf("llama-3.3-70b-versatile", "llama-3.1-8b-instant", "whisper-large-v3"), parsed)

        // Empty & invalid JSON
        assertTrue(GroqTranslateClient.parseModelIds("").isEmpty())
        assertTrue(GroqTranslateClient.parseModelIds("not json").isEmpty())
        assertTrue(GroqTranslateClient.parseModelIds("{}").isEmpty())
    }

    @Test
    fun testSelectBestModel() {
        // Case 1: Active model is present in available models -> keeps it
        val available = listOf("llama-3.3-70b-versatile", "llama-3.1-8b-instant", "whisper-large-v3")
        assertEquals(
            "llama-3.3-70b-versatile",
            GroqTranslateClient.selectBestModel(available, "llama-3.3-70b-versatile")
        )
        assertEquals(
            "llama-3.1-8b-instant",
            GroqTranslateClient.selectBestModel(available, "llama-3.1-8b-instant")
        )

        // Case 2: User had decommissioned model -> heals to MODEL_PRIMARY if available
        assertEquals(
            "llama-3.3-70b-versatile",
            GroqTranslateClient.selectBestModel(available, "llama-3.1-70b-versatile")
        )

        // Case 3: MODEL_PRIMARY not available in account, only fallback 8b available -> picks fallback
        val only8b = listOf("llama-3.1-8b-instant", "whisper-large-v3")
        assertEquals(
            "llama-3.1-8b-instant",
            GroqTranslateClient.selectBestModel(only8b, "llama-3.3-70b-versatile")
        )

        // Case 4: Neither primary nor fallback available, pick suggested model
        val suggestedOnly = listOf("openai/gpt-oss-120b", "whisper-large-v3")
        assertEquals(
            "openai/gpt-oss-120b",
            GroqTranslateClient.selectBestModel(suggestedOnly, "llama-3.3-70b-versatile")
        )

        // Case 5: Empty available list -> returns sanitized preference
        assertEquals(
            GroqTranslateClient.MODEL_PRIMARY,
            GroqTranslateClient.selectBestModel(emptyList(), "llama-3.1-70b-versatile")
        )
        assertEquals(
            "llama-3.1-8b-instant",
            GroqTranslateClient.selectBestModel(emptyList(), "llama-3.1-8b-instant")
        )

        // Case 6: Ignores guard and whisper models, picks suitable LLM
        val miscModels = listOf("llama-guard-3-8b", "whisper-large-v3", "meta-llama-custom-70b")
        assertEquals(
            "meta-llama-custom-70b",
            GroqTranslateClient.selectBestModel(miscModels, null)
        )
    }

    @Test
    fun testCleanApiKey() {
        assertEquals("gsk_12345", GroqTranslateClient.cleanApiKey("gsk_12345"))
        assertEquals("gsk_12345", GroqTranslateClient.cleanApiKey("  gsk_12345  \n\t"))
        assertEquals("gsk_12345", GroqTranslateClient.cleanApiKey("Bearer gsk_12345"))
        assertEquals("gsk_12345", GroqTranslateClient.cleanApiKey("bearer   gsk_12345  "))
        assertEquals("gsk_12345", GroqTranslateClient.cleanApiKey("\"gsk_12345\""))
        assertEquals("gsk_12345", GroqTranslateClient.cleanApiKey("'gsk_12345'"))
        assertEquals("", GroqTranslateClient.cleanApiKey(""))
        assertEquals("", GroqTranslateClient.cleanApiKey("Bearer"))
        assertEquals("", GroqTranslateClient.cleanApiKey("Bearer "))
    }

    @Test
    fun testSelectBestModelEdgeCases() {
        // Edge Case 1: Audio/guard models only -> must NOT select whisper or guard, fallback to MODEL_PRIMARY
        val audioOnly = listOf("whisper-large-v3", "llama-guard-3-8b")
        val chosen = GroqTranslateClient.selectBestModel(audioOnly, null)
        assertEquals(GroqTranslateClient.MODEL_PRIMARY, chosen)

        // Edge Case 2: Custom active model in availableModels is preserved
        val customAvailable = listOf("qwen-2.5-32b", "llama-3.3-70b-versatile")
        assertEquals(
            "qwen-2.5-32b",
            GroqTranslateClient.selectBestModel(customAvailable, "qwen-2.5-32b")
        )

        // Edge Case 3: Decommissioned model present in availableModels is skipped
        val withDecommissioned = listOf("llama3-70b-8192", "llama-3.1-8b-instant")
        assertEquals(
            "llama-3.1-8b-instant",
            GroqTranslateClient.selectBestModel(withDecommissioned, "llama3-70b-8192")
        )
    }

    @Test
    fun testTestKeyBlank() = kotlinx.coroutines.runBlocking {
        val prefs = createMockSharedPreferences()
        val client = GroqTranslateClient(mutableListOf(), prefs)

        val resBlank = client.testKey("")
        assertTrue(resBlank.isFailure)
        assertEquals("Chưa có key", resBlank.exceptionOrNull()?.message)

        val resSpaces = client.testKey("   ")
        assertTrue(resSpaces.isFailure)
        assertEquals("Chưa có key", resSpaces.exceptionOrNull()?.message)

        val resBearerBlank = client.testKey("Bearer   ")
        assertTrue(resBearerBlank.isFailure)
        assertEquals("Chưa có key", resBearerBlank.exceptionOrNull()?.message)
    }

    private fun withMockServer(
        handler: (path: String, auth: String?) -> Pair<Int, String>,
        block: (port: Int) -> Unit
    ) {
        val serverSocket = java.net.ServerSocket(0)
        val port = serverSocket.localPort
        val serverThread = Thread {
            try {
                while (!serverSocket.isClosed) {
                    val socket = try {
                        serverSocket.accept()
                    } catch (_: Exception) {
                        break
                    }
                    Thread {
                        try {
                            val reader = socket.getInputStream().bufferedReader()
                            val firstLine = reader.readLine() ?: return@Thread
                            val path = firstLine.split(" ").getOrNull(1) ?: "/"
                            var authHeader: String? = null
                            var line = reader.readLine()
                            while (!line.isNullOrBlank()) {
                                if (line.startsWith("Authorization:", ignoreCase = true)) {
                                    authHeader = line.substringAfter(":").trim()
                                }
                                line = reader.readLine()
                            }
                            val (code, body) = handler(path, authHeader)
                            val statusText = when (code) {
                                200 -> "OK"
                                401 -> "Unauthorized"
                                429 -> "Too Many Requests"
                                404 -> "Not Found"
                                else -> "Error"
                            }
                            val bytes = body.toByteArray(Charsets.UTF_8)
                            val out = socket.getOutputStream()
                            val header = "HTTP/1.1 $code $statusText\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: ${bytes.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            out.write(header.toByteArray(Charsets.UTF_8))
                            out.write(bytes)
                            out.flush()
                            socket.close()
                        } catch (_: Exception) {}
                    }.start()
                }
            } catch (_: Exception) {}
        }
        serverThread.start()
        try {
            block(port)
        } finally {
            serverSocket.close()
            serverThread.interrupt()
        }
    }

    @Test
    fun testTestKeyHttp200SuccessAndAutoHeal() = kotlinx.coroutines.runBlocking {
        withMockServer({ path, auth ->
            if (auth == "Bearer gsk_valid_key") {
                val json = """
                    {
                        "object": "list",
                        "data": [
                            {"id": "llama-3.3-70b-versatile", "active": true},
                            {"id": "llama-3.1-8b-instant", "active": true}
                        ]
                    }
                """.trimIndent()
                200 to json
            } else {
                401 to """{"error": {"message": "Invalid API key"}}"""
            }
        }) { port ->
            val prefs = createMockSharedPreferences()
            prefs.edit().putBoolean("prefer_quality_model", true).apply()
            // Set decommissioned model in prefs to test auto-healing
            prefs.edit().putString("groq_model", "llama3-70b-8192").apply()

            val client = GroqTranslateClient(mutableListOf(), prefs)
            client.customModelsEndpoint = "http://127.0.0.1:$port/models"

            val result = kotlinx.coroutines.runBlocking { client.testKey("Bearer gsk_valid_key") }
            assertTrue("Expected success: ${result.exceptionOrNull()?.message}", result.isSuccess)
            val msg = result.getOrNull() ?: ""
            assertTrue(msg.contains("Groq key hợp lệ ✓"))
            assertTrue(msg.contains("llama-3.3-70b-versatile"))

            // Verify auto-healed in prefs
            assertEquals("llama-3.3-70b-versatile", prefs.getString("groq_model", null))
        }
    }

    @Test
    fun testTestKeyHttp401Unauthorized() = kotlinx.coroutines.runBlocking {
        withMockServer({ _, _ ->
            401 to """{"error": {"message": "Invalid API Key"}}"""
        }) { port ->
            val prefs = createMockSharedPreferences()
            val client = GroqTranslateClient(mutableListOf(), prefs)
            client.customModelsEndpoint = "http://127.0.0.1:$port/models"

            val result = kotlinx.coroutines.runBlocking { client.testKey("gsk_invalid_key") }
            assertTrue(result.isFailure)
            val msg = result.exceptionOrNull()?.message ?: ""
            assertTrue(msg.contains("Key không hợp lệ (401)"))
        }
    }

    @Test
    fun testTestKeyHttp429RateLimit() = kotlinx.coroutines.runBlocking {
        withMockServer({ _, _ ->
            429 to """{"error": {"message": "Rate limit reached"}}"""
        }) { port ->
            val prefs = createMockSharedPreferences()
            val client = GroqTranslateClient(mutableListOf(), prefs)
            client.customModelsEndpoint = "http://127.0.0.1:$port/models"

            val result = kotlinx.coroutines.runBlocking { client.testKey("gsk_ratelimited_key") }
            assertTrue(result.isSuccess)
            val msg = result.getOrNull() ?: ""
            assertTrue(msg.contains("429"))
        }
    }

    @Test
    fun testTestKeyHttp404FallbackToCompletions() = kotlinx.coroutines.runBlocking {
        withMockServer({ path, _ ->
            if (path == "/models") {
                404 to """{"error": {"message": "Not found"}}"""
            } else {
                200 to """{"choices": [{"message": {"content": "pong"}}]}"""
            }
        }) { port ->
            val prefs = createMockSharedPreferences()
            val client = GroqTranslateClient(mutableListOf(), prefs)
            client.customModelsEndpoint = "http://127.0.0.1:$port/models"
            client.customChatEndpoint = "http://127.0.0.1:$port/chat/completions"

            val result = kotlinx.coroutines.runBlocking { client.testKey("gsk_test_key") }
            assertTrue("Expected success fallback: ${result.exceptionOrNull()?.message}", result.isSuccess)
            val msg = result.getOrNull() ?: ""
            assertTrue(msg.contains("Groq key hợp lệ ✓"))
        }
    }

    @Test
    fun testTestKeyNetworkErrorFastFails() = kotlinx.coroutines.runBlocking {
        val prefs = createMockSharedPreferences()
        val client = GroqTranslateClient(mutableListOf(), prefs)
        // Point to an unopen port on localhost
        client.customModelsEndpoint = "http://127.0.0.1:1/models"

        val result = client.testKey("gsk_test_key")
        assertTrue(result.isFailure)
        val msg = result.exceptionOrNull()?.message ?: ""
        assertTrue(msg.contains("Không thể kết nối Groq"))
    }

    @Test
    fun testGetAvailableModels() = kotlinx.coroutines.runBlocking {
        withMockServer({ path, auth ->
            if (path == "/models" && auth == "Bearer gsk_valid") {
                val json = """
                    {
                        "object": "list",
                        "data": [
                            {"id": "openai/gpt-oss-120b", "active": true},
                            {"id": "openai/gpt-oss-20b", "active": true}
                        ]
                    }
                """.trimIndent()
                200 to json
            } else {
                401 to """{"error": {"message": "Unauthorized"}}"""
            }
        }) { port ->
            val prefs = createMockSharedPreferences()
            val client = GroqTranslateClient(mutableListOf(), prefs)
            client.customModelsEndpoint = "http://127.0.0.1:$port/models"

            val models = client.getAvailableModels("gsk_valid")
            assertEquals(listOf("openai/gpt-oss-120b", "openai/gpt-oss-20b"), models)

            // Blank key returns empty immediately
            assertTrue(client.getAvailableModels("").isEmpty())
        }
    }

    @Test
    fun testSelectBestModelWithExclude() {
        val available = listOf("llama-3.3-70b-versatile", "llama-3.1-8b-instant", "openai/gpt-oss-120b")
        // If llama-3.3-70b-versatile is excluded, must select llama-3.1-8b-instant
        val chosen = GroqTranslateClient.selectBestModel(
            availableModels = available,
            currentPreference = "llama-3.3-70b-versatile",
            excludeModel = "llama-3.3-70b-versatile"
        )
        assertEquals("llama-3.1-8b-instant", chosen)

        // If both 70b and 8b are excluded, select gpt-oss-120b
        val chosen2 = GroqTranslateClient.selectBestModel(
            availableModels = listOf("llama-3.3-70b-versatile", "openai/gpt-oss-120b"),
            currentPreference = "llama-3.3-70b-versatile",
            excludeModel = "llama-3.3-70b-versatile"
        )
        assertEquals("openai/gpt-oss-120b", chosen2)
    }

    private fun withMockServerAdvanced(
        handler: (path: String, auth: String?, body: String) -> Pair<Int, String>,
        block: (port: Int) -> Unit
    ) {
        val serverSocket = java.net.ServerSocket(0)
        val port = serverSocket.localPort
        val serverThread = Thread {
            try {
                while (!serverSocket.isClosed) {
                    val socket = try {
                        serverSocket.accept()
                    } catch (_: Exception) {
                        break
                    }
                    Thread {
                        try {
                            val inStream = socket.getInputStream()
                            val headerBytes = java.io.ByteArrayOutputStream()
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
                            val headerStr = headerBytes.toString("UTF-8")
                            val lines = headerStr.lines()
                            val firstLine = lines.firstOrNull() ?: return@Thread
                            val path = firstLine.split(" ").getOrNull(1) ?: "/"
                            var authHeader: String? = null
                            var contentLength = 0
                            for (line in lines) {
                                if (line.startsWith("Authorization:", ignoreCase = true)) {
                                    authHeader = line.substringAfter(":").trim()
                                }
                                if (line.startsWith("Content-Length:", ignoreCase = true)) {
                                    contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                                }
                            }
                            val reqBody = if (contentLength > 0) {
                                val buf = ByteArray(contentLength)
                                var total = 0
                                while (total < contentLength) {
                                    val r = inStream.read(buf, total, contentLength - total)
                                    if (r < 0) break
                                    total += r
                                }
                                String(buf, 0, total, Charsets.UTF_8)
                            } else ""
                            val (code, body) = handler(path, authHeader, reqBody)
                            val statusText = when (code) {
                                200 -> "OK"
                                401 -> "Unauthorized"
                                429 -> "Too Many Requests"
                                404 -> "Not Found"
                                400 -> "Bad Request"
                                else -> "Error"
                            }
                            val bytes = body.toByteArray(Charsets.UTF_8)
                            val out = socket.getOutputStream()
                            val header = "HTTP/1.1 $code $statusText\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: ${bytes.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            out.write(header.toByteArray(Charsets.UTF_8))
                            out.write(bytes)
                            out.flush()
                            socket.close()
                        } catch (_: Exception) {}
                    }.start()
                }
            } catch (_: Exception) {}
        }
        serverThread.start()
        try {
            block(port)
        } finally {
            serverSocket.close()
            serverThread.interrupt()
        }
    }

    @Test
    fun testDoTranslateRecoversFromHttp400ParameterError() = kotlinx.coroutines.runBlocking {
        var callCount = 0
        withMockServerAdvanced({ path, _, body ->
            callCount++
            if (callCount == 1) {
                // First call: reject with 400 on response_format / JSON mode
                400 to """{"error": {"message": "'response_format' json_object cannot be used"}}"""
            } else {
                // Second call (retry without JSON mode): return successful completion
                val responseJson = """
                    {
                        "choices": [
                            {"message": {"content": "1. Xin chào\n2. Thế giới"}}
                        ]
                    }
                """.trimIndent()
                200 to responseJson
            }
        }) { port ->
            val prefs = createMockSharedPreferences()
            val client = GroqTranslateClient(mutableListOf("gsk_key"), prefs)
            client.customChatEndpoint = "http://127.0.0.1:$port/chat/completions"

            val result = kotlinx.coroutines.runBlocking {
                client.doTranslate("gsk_key", "llama-3.3-70b-versatile", listOf("Hello", "World"))
            }
            assertEquals(2, callCount)
            assertEquals(listOf("Xin chào", "Thế giới"), result)
        }
    }

    @Test
    fun testDoTranslateRecoversFromMaxCompletionTokensError() = kotlinx.coroutines.runBlocking {
        var callCount = 0
        var secondCallBody = ""
        withMockServerAdvanced({ path, _, body ->
            callCount++
            if (callCount == 1) {
                400 to """{"error": {"message": "Unsupported parameter: 'max_completion_tokens' is not supported with this model. Use 'max_tokens' instead."}}"""
            } else {
                secondCallBody = body
                val responseJson = """
                    {
                        "choices": [
                            {"message": {"content": "{\"t\": [\"Xin chào\"]}"}}
                        ]
                    }
                """.trimIndent()
                200 to responseJson
            }
        }) { port ->
            val prefs = createMockSharedPreferences()
            val client = GroqTranslateClient(mutableListOf("gsk_key"), prefs)
            client.customChatEndpoint = "http://127.0.0.1:$port/chat/completions"

            val result = kotlinx.coroutines.runBlocking {
                client.doTranslate("gsk_key", "llama-3.1-8b-instant", listOf("Hello"))
            }
            assertEquals(2, callCount)
            assertEquals(listOf("Xin chào"), result)
            // Second call should have switched to max_tokens
            assertTrue("Expected max_tokens in retry payload: $secondCallBody", secondCallBody.contains("\"max_tokens\""))
            assertFalse("Did not expect max_completion_tokens in retry payload: $secondCallBody", secondCallBody.contains("\"max_completion_tokens\""))
        }
    }

    @Test
    fun testDoTranslateThrowsOnMissingModelError() = kotlinx.coroutines.runBlocking {
        var callCount = 0
        withMockServerAdvanced({ _, _, _ ->
            callCount++
            400 to """{"error": {"message": "The model llama-3.3-70b-versatile does not exist or you do not have access to it"}}"""
        }) { port ->
            val prefs = createMockSharedPreferences()
            val client = GroqTranslateClient(mutableListOf("gsk_key"), prefs)
            client.customChatEndpoint = "http://127.0.0.1:$port/chat/completions"

            var threw = false
            try {
                kotlinx.coroutines.runBlocking {
                    client.doTranslate("gsk_key", "llama-3.3-70b-versatile", listOf("Hello"))
                }
            } catch (e: TranslationException) {
                threw = true
                assertEquals(400, e.httpCode)
                assertTrue(e.message?.contains("llama-3.3-70b-versatile") == true)
            }
            assertTrue(threw)
            // Should not waste a retry when the model itself does not exist
            assertEquals(1, callCount)
        }
    }

    @Test
    fun testTranslateBatchFallbackOn400MissingModel() = kotlinx.coroutines.runBlocking {
        var tried70b = false
        var tried8b = false
        withMockServerAdvanced({ path, _, body ->
            if (path == "/models") {
                val modelsJson = """
                    {
                        "object": "list",
                        "data": [
                            {"id": "llama-3.1-8b-instant", "active": true}
                        ]
                    }
                """.trimIndent()
                200 to modelsJson
            } else {
                if (body.contains("llama-3.3-70b-versatile")) {
                    tried70b = true
                    400 to """{"error": {"message": "The model llama-3.3-70b-versatile does not exist or you do not have access to it"}}"""
                } else if (body.contains("llama-3.1-8b-instant")) {
                    tried8b = true
                    200 to """{"choices": [{"message": {"content": "{\"t\": [\"Xin chào\"]}"}}]}"""
                } else {
                    404 to """{"error": {"message": "Model not found"}}"""
                }
            }
        }) { port ->
            val prefs = createMockSharedPreferences()
            prefs.edit().putBoolean("prefer_quality_model", true).apply()
            prefs.edit().putString("groq_model", "llama-3.3-70b-versatile").apply()
            val client = GroqTranslateClient(mutableListOf("gsk_valid_key"), prefs)
            client.customModelsEndpoint = "http://127.0.0.1:$port/models"
            client.customChatEndpoint = "http://127.0.0.1:$port/chat/completions"

            val result = kotlinx.coroutines.runBlocking { client.translateBatch(listOf("Hello")) }
            assertTrue(tried70b)
            assertTrue(tried8b)
            assertEquals(listOf("Xin chào"), result)
            // Active model should have auto-migrated to the working fallback model
            assertEquals("llama-3.1-8b-instant", client.activeModel)
        }
    }

    @Test
    fun testPreferQualityModeToggle() {
        // Speed mode (prefer_quality_model = false)
        val speedPrefs = createMockSharedPreferences()
        speedPrefs.edit().putBoolean("prefer_quality_model", false).apply()
        val speedClient = GroqTranslateClient(mutableListOf(), speedPrefs)
        assertEquals("llama-3.1-8b-instant", speedClient.activeModel)

        // Quality mode (prefer_quality_model = true)
        val qualityPrefs = createMockSharedPreferences()
        qualityPrefs.edit().putBoolean("prefer_quality_model", true).apply()
        val qualityClient = GroqTranslateClient(mutableListOf(), qualityPrefs)
        assertEquals("llama-3.3-70b-versatile", qualityClient.activeModel)
    }

    @Test
    fun testGeminiModelChains() {
        val prefs = createMockSharedPreferences()
        val geminiClient = GeminiTranslateClient(mutableListOf(), prefs)

        // Default: Speed mode -> 3.5 & 3.1 flash-lite only
        assertFalse(geminiClient.preferQuality)
        assertEquals("gemini-3.5-flash-lite", geminiClient.activeModel)
        assertEquals(listOf("gemini-3.5-flash-lite", "gemini-3.1-flash-lite"), geminiClient.activeChain)

        // Quality mode -> helium, 4-hydrogen, 3.8-flash, 3.6-flash
        prefs.edit().putBoolean("prefer_quality_model", true).apply()
        geminiClient.resetModelIndex()
        assertTrue(geminiClient.preferQuality)
        assertEquals("gemini-helium", geminiClient.activeModel)
        assertEquals(
            listOf("gemini-helium", "gemini-4-hydrogen", "gemini-3.8-flash", "gemini-3.6-flash"),
            geminiClient.activeChain
        )
    }

    @Test
    fun testTranslateBatchFallbackOn503WithoutKeyCooldownOrModelDiscovery() = kotlinx.coroutines.runBlocking {
        var primaryCalls = 0
        var modelsCalls = 0
        var fallbackCalls = 0
        withMockServerAdvanced({ path, _, body ->
            if (path == "/models") {
                modelsCalls++
                200 to """{"data": []}"""
            } else if (body.contains("llama-3.1-8b-instant")) {
                primaryCalls++
                503 to """{"error": {"message": "Service unavailable"}}"""
            } else {
                fallbackCalls++
                200 to """{"choices": [{"message": {"content": "{\"t\": [\"Xin chào\"]}"}}]}"""
            }
        }) { port ->
            val prefs = createMockSharedPreferences()
            val k1 = "gsk_503_key_1"
            val k2 = "gsk_503_key_2"
            com.mangatranslator.util.ApiKeyUsageTracker.clearKeyStatus(k1)
            com.mangatranslator.util.ApiKeyUsageTracker.clearKeyStatus(k2)
            val client = GroqTranslateClient(mutableListOf(k1, k2), prefs)
            client.customModelsEndpoint = "http://127.0.0.1:$port/models"
            client.customChatEndpoint = "http://127.0.0.1:$port/chat/completions"

            val res = kotlinx.coroutines.runBlocking { client.translateBatch(listOf("Hello")) }
            assertEquals(listOf("Xin chào"), res)
            assertEquals("503 should break key loop immediately after 1 call", 1, primaryCalls)
            assertEquals("503 must not call /models auto-discover", 0, modelsCalls)
            assertEquals(1, fallbackCalls)
            assertFalse(com.mangatranslator.util.ApiKeyUsageTracker.isKeyInCooldown(k1))
            assertFalse(com.mangatranslator.util.ApiKeyUsageTracker.isKeyInCooldown(k2))
        }
    }

    @Test
    fun testTranslateBatchFallbackOn500And502() = kotlinx.coroutines.runBlocking {
        var calls = 0
        withMockServerAdvanced({ _, _, body ->
            calls++
            when {
                body.contains("llama-3.1-8b-instant") -> 500 to """{"error": {"message": "Internal error"}}"""
                body.contains("llama-3.3-70b-versatile") -> 502 to """{"error": {"message": "Bad gateway"}}"""
                else -> 200 to """{"choices": [{"message": {"content": "{\"t\": [\"Ổn rồi\"]}"}}]}"""
            }
        }) { port ->
            val prefs = createMockSharedPreferences()
            val client = GroqTranslateClient(mutableListOf("gsk_test_500"), prefs)
            client.customChatEndpoint = "http://127.0.0.1:$port/chat/completions"

            val res = kotlinx.coroutines.runBlocking { client.translateBatch(listOf("Hello")) }
            assertEquals(listOf("Ổn rồi"), res)
            assertEquals(3, calls)
        }
    }
}
