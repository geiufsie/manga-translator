package com.mangatranslator

import android.content.SharedPreferences
import com.mangatranslator.translate.CloudflareTranslateClient
import com.mangatranslator.translate.GeminiTranslateClient
import com.mangatranslator.translate.NvidiaNimTranslateClient
import com.mangatranslator.translate.TranslationException
import com.mangatranslator.util.ApiKeySanitizer
import com.mangatranslator.util.ApiKeyUsageTracker
import com.mangatranslator.util.CropBounds
import com.mangatranslator.util.computeSafeCropBounds
import com.mangatranslator.util.loadCloudflareKeys
import com.mangatranslator.util.loadGeminiKeys
import com.mangatranslator.util.loadGroqKeys
import com.mangatranslator.util.loadNvidiaKeys
import com.mangatranslator.util.suspendRunCatching
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class E503AndE999FixesTest {

    private fun createMockPrefs(): SharedPreferences {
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

    private inline fun withMockHttpServer(
        noinline handler: (path: String, auth: String?, body: String) -> Pair<Int, String>,
        block: (port: Int) -> Unit
    ) {
        val serverSocket = java.net.ServerSocket(0)
        val port = serverSocket.localPort
        val thread = Thread {
            try {
                while (!serverSocket.isClosed) {
                    val socket = try { serverSocket.accept() } catch (_: Exception) { break }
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
                            val lines = headerBytes.toString("UTF-8").lines()
                            val path = lines.firstOrNull()?.split(" ")?.getOrNull(1) ?: "/"
                            var auth: String? = null
                            var contentLength = 0
                            for (line in lines) {
                                if (line.startsWith("Authorization:", ignoreCase = true)) {
                                    auth = line.substringAfter(":").trim()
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
                            val (code, respBody) = handler(path, auth, reqBody)
                            val bytes = respBody.toByteArray(Charsets.UTF_8)
                            val out = socket.getOutputStream()
                            val contentType = if (path.contains("alt=sse")) "text/event-stream; charset=utf-8" else "application/json; charset=utf-8"
                            val headers = "HTTP/1.1 $code Status\r\n" +
                                "Content-Type: $contentType\r\n" +
                                "Content-Length: ${bytes.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            out.write(headers.toByteArray(Charsets.UTF_8))
                            out.write(bytes)
                            out.flush()
                        } catch (_: Exception) {
                        } finally {
                            try { socket.close() } catch (_: Exception) {}
                        }
                    }.start()
                }
            } catch (_: Exception) {}
        }
        thread.isDaemon = true
        thread.start()
        try {
            block(port)
        } finally {
            try { serverSocket.close() } catch (_: Exception) {}
        }
    }

    @Test
    fun testComputeSafeCropBoundsBoundaryCases() {
        assertNull(computeSafeCropBounds(0, 0, 10, 10, 0, 100))
        assertNull(computeSafeCropBounds(0, 0, 10, 10, 100, 0))
        assertNull(computeSafeCropBounds(20, 10, 10, 30, 100, 100))
        assertNull(computeSafeCropBounds(120, 10, 150, 30, 100, 100))
        assertNull(computeSafeCropBounds(-50, -50, -10, -10, 100, 100))

        // Clamp negative and overflowing bounds
        assertEquals(CropBounds(0, 0, 50, 60), computeSafeCropBounds(-20, -10, 50, 60, 100, 100))
        assertEquals(CropBounds(80, 90, 20, 10), computeSafeCropBounds(80, 90, 150, 120, 100, 100))

        // With padding
        assertEquals(CropBounds(0, 0, 55, 65), computeSafeCropBounds(10, 10, 40, 50, 100, 100, pad = 15))
        assertNull(computeSafeCropBounds(120, 10, 140, 30, 100, 100, pad = 15))
    }

    @Test
    fun testApiKeySanitizerAndLegacyPrefsCleanup() {
        assertEquals("AIzaSyTest123", ApiKeySanitizer.sanitize(" \u200B\uFEFF\u00A0“Bearer AIzaSyTest123”\r\n "))
        assertEquals("bearer_my_actual_key", ApiKeySanitizer.sanitize("bearer_my_actual_key"))
        assertNull(ApiKeySanitizer.sanitizeOrNull("Bearer "))
        assertNull(ApiKeySanitizer.sanitizeOrNull("gsk_tiếng_việt"))
        assertNull(ApiKeySanitizer.sanitizeOrNull("key with space"))
        assertEquals("gsk_abc_123", ApiKeySanitizer.sanitizeOrNull("\u00A0Bearer \"gsk_abc_123\"\u200B"))

        val prefs = createMockPrefs()
        prefs.edit()
            .putString("gemini_api_keys", org.json.JSONArray(listOf(" \u200BAIzaKey1\u00A0", "bad key tiếng việt")).toString())
            .putString("groq_api_keys", org.json.JSONArray(listOf("Bearer \"gsk_1\"")).toString())
            .putString("cloudflare_api_keys", org.json.JSONArray(listOf("\uFEFFcf_key_1\r\n")).toString())
            .putString("nvidia_api_keys", org.json.JSONArray(listOf("\uFEFFnvapi-key_1\r\n")).toString())
            .apply()

        assertEquals(listOf("AIzaKey1"), loadGeminiKeys(prefs))
        assertEquals(listOf("gsk_1"), loadGroqKeys(prefs))
        assertEquals(listOf("cf_key_1"), loadCloudflareKeys(prefs))
        assertEquals(listOf("nvapi-key_1"), loadNvidiaKeys(prefs))
    }

    @Test
    fun testSuspendRunCatchingPropagatesCancellation() = runBlocking {
        val job = async {
            suspendRunCatching {
                delay(5_000L)
                "OK"
            }
        }
        delay(30L)
        job.cancel()
        var cancelled = false
        try {
            job.await()
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }

    @Test
    fun testGeminiBatch503RotatesModelWithoutKeyLoopOrKeyCooldownAndRetainsModel() = runBlocking {
        val requestedPaths = mutableListOf<String>()
        withMockHttpServer({ path, _, _ ->
            requestedPaths.add(path)
            if (path.contains("gemini-3.5-flash-lite")) {
                503 to """{"error": {"message": "Overloaded"}}"""
            } else {
                200 to """{"candidates": [{"finishReason": "STOP", "content": {"parts": [{"text": "[\"Xin chào\"]"}]}}]}"""
            }
        }) { port ->
            val prefs = createMockPrefs()
            val k1 = "AIza_503_key_1"
            val k2 = "AIza_503_key_2"
            ApiKeyUsageTracker.clearKeyStatus(k1)
            ApiKeyUsageTracker.clearKeyStatus(k2)

            val client = GeminiTranslateClient(listOf(k1, k2), prefs)
            client.customBaseUrl = "http://127.0.0.1:$port"
            client.streamCallbackDispatcher = kotlinx.coroutines.Dispatchers.Unconfined

            val res1 = client.translateBatch(listOf("Hello"))
            assertEquals(listOf("Xin chào"), res1)
            assertEquals("Model #1 should only be hit once despite 2 keys", 1, requestedPaths.count { it.contains("gemini-3.5-flash-lite") })
            assertEquals("gemini-3.1-flash-lite", client.activeModel)
            assertFalse(ApiKeyUsageTracker.isKeyInCooldown(k1))
            assertFalse(ApiKeyUsageTracker.isKeyInCooldown(k2))

            // Second request within cooldown must NOT snap back to model #1
            requestedPaths.clear()
            val res2 = client.translateBatch(listOf("World"))
            assertEquals(listOf("Xin chào"), res2)
            assertEquals(0, requestedPaths.count { it.contains("gemini-3.5-flash-lite") })
            assertEquals("gemini-3.1-flash-lite", client.activeModel)
        }
    }

    @Test
    fun testGeminiStreaming503RotatesAndRetainsModelAcrossRequests() = runBlocking {
        val requestedPaths = mutableListOf<String>()
        withMockHttpServer({ path, _, _ ->
            requestedPaths.add(path)
            if (path.contains("gemini-3.5-flash-lite")) {
                503 to """{"error": {"message": "Overloaded"}}"""
            } else {
                val ssePayload = "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"[\\\"Chào bạn\\\"]\"}]}}]}\n\n"
                200 to ssePayload
            }
        }) { port ->
            val prefs = createMockPrefs()
            val k1 = "AIza_stream_503_1"
            val k2 = "AIza_stream_503_2"
            ApiKeyUsageTracker.clearKeyStatus(k1)
            ApiKeyUsageTracker.clearKeyStatus(k2)

            val client = GeminiTranslateClient(listOf(k1, k2), prefs)
            client.customBaseUrl = "http://127.0.0.1:$port"
            client.streamCallbackDispatcher = kotlinx.coroutines.Dispatchers.Unconfined

            val res1 = client.translateBatchStreaming(listOf("Hi")) { _, _ -> }
            assertEquals(listOf("Chào bạn"), res1)
            assertEquals(1, requestedPaths.count { it.contains("gemini-3.5-flash-lite") })
            assertEquals("gemini-3.1-flash-lite", client.activeModel)
            assertFalse(ApiKeyUsageTracker.isKeyInCooldown(k1))

            // Next streaming call must remain on gemini-3.1-flash-lite
            requestedPaths.clear()
            val res2 = client.translateBatchStreaming(listOf("Hi 2")) { _, _ -> }
            assertEquals(listOf("Chào bạn"), res2)
            assertEquals(0, requestedPaths.count { it.contains("gemini-3.5-flash-lite") })
        }
    }

    @Test
    fun testCloudflareAndNvidia503FallBackToSecondaryModelWithoutKeyCooldown() = runBlocking {
        var cfPrimaryCalls = 0
        var cfFallbackCalls = 0
        withMockHttpServer({ _, _, body ->
            if (body.contains(CloudflareTranslateClient.MODEL_GEMMA4)) {
                cfPrimaryCalls++
                503 to """{"error": "overloaded"}"""
            } else {
                cfFallbackCalls++
                200 to """{"choices": [{"message": {"content": "{\"t\": [\"Chào\"]}"}}]}"""
            }
        }) { port ->
            val prefs = createMockPrefs()
            val k1 = "cf_key_503_1"
            val k2 = "cf_key_503_2"
            ApiKeyUsageTracker.clearKeyStatus(k1)
            ApiKeyUsageTracker.clearKeyStatus(k2)

            val client = CloudflareTranslateClient(listOf(k1, k2), prefs)
            client.customEndpoint = "http://127.0.0.1:$port/ai/v1/chat/completions"

            val res = client.translateBatch(listOf("Hi"))
            assertEquals(listOf("Chào"), res)
            assertEquals(1, cfPrimaryCalls)
            assertEquals(1, cfFallbackCalls)
            assertFalse(ApiKeyUsageTracker.isKeyInCooldown(k1))
            assertFalse(ApiKeyUsageTracker.isKeyInCooldown(k2))
        }

        var nvPrimaryCalls = 0
        var nvFallbackCalls = 0
        withMockHttpServer({ _, _, body ->
            if (body.contains(NvidiaNimTranslateClient.MODEL_GEMMA4)) {
                nvPrimaryCalls++
                503 to """{"error": "overloaded"}"""
            } else {
                nvFallbackCalls++
                200 to """{"choices": [{"message": {"content": "{\"t\": [\"Chào NIM\"]}"}}]}"""
            }
        }) { port ->
            val prefs = createMockPrefs()
            val k1 = "nvapi_503_1"
            val k2 = "nvapi_503_2"
            ApiKeyUsageTracker.clearKeyStatus(k1)
            ApiKeyUsageTracker.clearKeyStatus(k2)

            val client = NvidiaNimTranslateClient(listOf(k1, k2), prefs)
            client.customEndpoint = "http://127.0.0.1:$port/v1/chat/completions"

            val res = client.translateBatch(listOf("Hi"))
            assertEquals(listOf("Chào NIM"), res)
            assertEquals(1, nvPrimaryCalls)
            assertEquals(1, nvFallbackCalls)
            assertFalse(ApiKeyUsageTracker.isKeyInCooldown(k1))
            assertFalse(ApiKeyUsageTracker.isKeyInCooldown(k2))
        }
    }

    @Test
    fun testGeminiInvalidAsciiKeyThrowsTranslationException401NotOkHttpIllegalArgument() = runBlocking {
        val prefs = createMockPrefs()
        val client = GeminiTranslateClient(listOf("bad_key_tiếng_việt"), prefs)
        var code = 0
        try {
            client.translateBatch(listOf("Hello"))
        } catch (e: TranslationException) {
            code = e.httpCode
        }
        assertEquals(401, code)
    }
}
