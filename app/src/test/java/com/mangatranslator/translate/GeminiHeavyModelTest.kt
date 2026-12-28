package com.mangatranslator.translate

import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import kotlin.concurrent.thread

class GeminiHeavyModelTest {

    private fun createMockPrefs(initial: Map<String, Any> = emptyMap()): SharedPreferences {
        val map = initial.toMutableMap()
        return object : SharedPreferences {
            override fun getAll(): MutableMap<String, *> = map
            override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
            override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
            override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
            override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
            override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
            override fun contains(key: String?): Boolean = map.containsKey(key)
            override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
                override fun putString(key: String?, value: String?) = apply { if (key != null && value != null) map[key] = value }
                override fun putStringSet(key: String?, values: MutableSet<String>?) = this
                override fun putInt(key: String?, value: Int) = apply { if (key != null) map[key] = value }
                override fun putLong(key: String?, value: Long) = apply { if (key != null) map[key] = value }
                override fun putFloat(key: String?, value: Float) = apply { if (key != null) map[key] = value }
                override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) map[key] = value }
                override fun remove(key: String?) = apply { if (key != null) map.remove(key) }
                override fun clear() = apply { map.clear() }
                override fun commit(): Boolean = true
                override fun apply() {}
            }
            override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
            override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        }
    }

    private suspend fun withMockServer(
        handler: (path: String, body: String) -> Pair<Int, String>,
        block: suspend (port: Int) -> Unit
    ) {
        val server = ServerSocket(0)
        val port = server.localPort
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val t = thread(isDaemon = true) {
            while (running.get()) {
                try {
                    val sock = server.accept()
                    sock.use { s ->
                        val input = s.getInputStream()
                        val headerBuf = java.io.ByteArrayOutputStream()
                        var prev3 = 0; var prev2 = 0; var prev1 = 0
                        while (true) {
                            val b = input.read()
                            if (b < 0) break
                            headerBuf.write(b)
                            if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) break
                            prev3 = prev2; prev2 = prev1; prev1 = b
                        }
                        val headerText = headerBuf.toString(Charsets.UTF_8.name())
                        val lines = headerText.split("\r\n")
                        val path = lines.firstOrNull()?.split(" ")?.getOrElse(1) { "/" } ?: "/"
                        val contentLen = lines.firstOrNull { it.lowercase().startsWith("content-length:") }
                            ?.substringAfter(":")?.trim()?.toIntOrNull() ?: 0
                        val bodyBytes = ByteArray(contentLen)
                        var read = 0
                        while (read < contentLen) {
                            val r = input.read(bodyBytes, read, contentLen - read)
                            if (r <= 0) break
                            read += r
                        }
                        val (code, respBody) = handler(path, String(bodyBytes, 0, read, Charsets.UTF_8))
                        val bytes = respBody.toByteArray(Charsets.UTF_8)
                        val out = s.getOutputStream()
                        val header = "HTTP/1.1 $code OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                        out.write(header.toByteArray(Charsets.UTF_8))
                        out.write(bytes)
                        out.flush()
                    }
                } catch (_: Exception) {
                    if (!running.get()) break
                }
            }
        }
        try {
            block(port)
        } finally {
            running.set(false)
            runCatching { server.close() }
            t.join(1000)
        }
    }

    @Test
    fun buildThinkingConfig_usesThinkingLevelForGemini3AndBudgetForGemini25() {
        val g3Off = GeminiTranslateClient.buildThinkingConfig("gemini-3-flash", false)
        assertNotNull(g3Off)
        assertEquals("minimal", g3Off!!.optString("thinkingLevel"))
        assertTrue(!g3Off.has("thinkingBudget"))

        val g3On = GeminiTranslateClient.buildThinkingConfig("gemini-3.8-flash", true)
        assertNotNull(g3On)
        assertEquals("low", g3On!!.optString("thinkingLevel"))

        val heliumOff = GeminiTranslateClient.buildThinkingConfig("gemini-helium", false)
        assertNotNull(heliumOff)
        assertEquals("minimal", heliumOff!!.optString("thinkingLevel"))
        assertTrue(!heliumOff.has("thinkingBudget"))

        val heliumOn = GeminiTranslateClient.buildThinkingConfig("gemini-helium", true)
        assertNotNull(heliumOn)
        assertEquals("low", heliumOn!!.optString("thinkingLevel"))

        val hydroOff = GeminiTranslateClient.buildThinkingConfig("gemini-4-hydrogen", false)
        assertNotNull(hydroOff)
        assertEquals("low", hydroOff!!.optString("thinkingLevel"))
        assertTrue(!hydroOff.has("thinkingBudget"))

        val hydroOn = GeminiTranslateClient.buildThinkingConfig("gemini-4-hydrogen", true)
        assertNotNull(hydroOn)
        assertEquals("medium", hydroOn!!.optString("thinkingLevel"))

        val g25Off = GeminiTranslateClient.buildThinkingConfig("gemini-2.5-flash", false)
        assertNotNull(g25Off)
        assertEquals(0, g25Off!!.optInt("thinkingBudget", -1))
        assertTrue(!g25Off.has("thinkingLevel"))

        val g25On = GeminiTranslateClient.buildThinkingConfig("gemini-2.5-flash", true)
        assertNotNull(g25On)
        assertEquals(1024, g25On!!.optInt("thinkingBudget", -1))

        assertNull(GeminiTranslateClient.buildThinkingConfig("gemini-2.0-flash", false))
    }

    @Test
    fun extractCandidateText_skipsThoughtPartsAndConcatenatesTextParts() {
        val parts = JSONArray().apply {
            put(JSONObject().put("thought", true).put("text", "Thinking about \"quotes\"..."))
            put(JSONObject().put("text", "[\"Xin chào\", "))
            put(JSONObject().put("text", "\"Thế giới\"]"))
        }
        assertEquals("[\"Xin chào\", \"Thế giới\"]", GeminiTranslateClient.extractCandidateText(parts))
    }

    @Test
    fun streaming_skipsThoughtPartsAndSendsModelSpecificThinkingConfig() = runBlocking {
        var capturedBody = ""
        withMockServer({ _, body ->
            capturedBody = body
            val sse = buildString {
                append("data: {\"candidates\":[{\"content\":{\"parts\":[{\"thought\":true,\"text\":\"Let me think about \\\"Hello\\\"\"}]}}]}\n\n")
                append("data: {\"candidates\":[{\"finishReason\":\"STOP\",\"content\":{\"parts\":[{\"text\":\"[\\\"Xin chào\\\"]\"}]}}]}\n\n")
            }
            200 to sse
        }) { port ->
            val prefs = createMockPrefs(mapOf("prefer_quality_model" to true, "thinking_mode" to false))
            val client = GeminiTranslateClient(listOf("AIzaTestHeavyModelKey123456"), prefs)
            client.customBaseUrl = "http://127.0.0.1:$port"
            client.streamCallbackDispatcher = Dispatchers.Unconfined

            val partials = mutableListOf<Pair<Int, String>>()
            val result = client.translateBatchStreaming(listOf("Hello")) { i, t -> partials.add(i to t) }

            assertEquals(listOf("Xin chào"), result)
            assertEquals(listOf(0 to "Xin chào"), partials)

            val genCfg = JSONObject(capturedBody).getJSONObject("generationConfig")
            assertEquals(4096, genCfg.getInt("maxOutputTokens"))
            assertEquals("minimal", genCfg.getJSONObject("thinkingConfig").getString("thinkingLevel"))
        }
    }

    @Test
    fun streaming_emptyResponseFromHeavyModelRotatesToNextModel() = runBlocking {
        val requestedPaths = mutableListOf<String>()
        withMockServer({ path, _ ->
            requestedPaths.add(path)
            if (path.contains("gemini-helium")) {
                // Only thought part, no actual output
                200 to "data: {\"candidates\":[{\"finishReason\":\"MAX_TOKENS\",\"content\":{\"parts\":[{\"thought\":true,\"text\":\"thinking...\"}]}}]}\n\n"
            } else {
                200 to "data: {\"candidates\":[{\"finishReason\":\"STOP\",\"content\":{\"parts\":[{\"text\":\"[\\\"Đã dịch\\\"]\"}]}}]}\n\n"
            }
        }) { port ->
            val prefs = createMockPrefs(mapOf("prefer_quality_model" to true))
            val client = GeminiTranslateClient(listOf("AIzaKeyOne12345", "AIzaKeyTwo67890"), prefs)
            client.customBaseUrl = "http://127.0.0.1:$port"
            client.streamCallbackDispatcher = Dispatchers.Unconfined

            val res = client.translateBatchStreaming(listOf("Test")) { _, _ -> }
            assertEquals(listOf("Đã dịch"), res)
            assertEquals("Should only call broken heavy model once before rotating", 1, requestedPaths.count { it.contains("gemini-helium") })
            assertEquals("gemini-4-hydrogen", client.activeModel)
        }
    }
}
