package com.mangatranslator.translate

import android.content.SharedPreferences
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket

class CloudflareAndNvidiaNimTest {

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

    private inline fun withMockServer(
        crossinline handler: (path: String, auth: String?, body: String) -> Pair<Int, String>,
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
                            val headers = "HTTP/1.1 $code Status\r\n" +
                                "Content-Type: application/json; charset=utf-8\r\n" +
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
    fun testCloudflareAccountAndTokenParsingAndHasKey() {
        val prefs = createMockPrefs()
        val clientNoAcct = CloudflareTranslateClient(listOf("cf_token_only"), prefs)
        assertFalse("Token without accountId should not be ready", clientNoAcct.hasKey())

        clientNoAcct.accountId = "acct123"
        assertTrue(clientNoAcct.hasKey())
        assertEquals(
            "https://api.cloudflare.com/client/v4/accounts/acct123/ai/v1/chat/completions",
            CloudflareTranslateClient.buildEndpoint(clientNoAcct.accountId)
        )

        val prefs2 = createMockPrefs()
        val combinedClient = CloudflareTranslateClient(listOf("acct_abc:secret_tok_999"), prefs2)
        assertTrue(combinedClient.hasKey())
        val (acct, tok) = CloudflareTranslateClient.parseAccountAndToken("acct_abc:secret_tok_999", null)
        assertEquals("acct_abc", acct)
        assertEquals("secret_tok_999", tok)
    }

    @Test
    fun testCloudflareMissingAccountIdThrows401() = runBlocking {
        val prefs = createMockPrefs()
        val client = CloudflareTranslateClient(listOf("cf_token_only"), prefs)
        var code = 0
        try {
            client.translateBatch(listOf("Hello"))
        } catch (e: TranslationException) {
            code = e.httpCode
        }
        assertEquals(401, code)
    }

    @Test
    fun testOptimalModelDefaultsAndQualityToggle() {
        val prefs = createMockPrefs()
        val cf = CloudflareTranslateClient(emptyList(), prefs)
        val nv = NvidiaNimTranslateClient(emptyList(), prefs)

        assertEquals(CloudflareTranslateClient.MODEL_GEMMA4, cf.activeModel)
        assertEquals(NvidiaNimTranslateClient.MODEL_GEMMA4, nv.activeModel)

        prefs.edit().putBoolean("prefer_quality_model", true).apply()
        assertEquals(CloudflareTranslateClient.MODEL_QWEN3, cf.activeModel)
        assertEquals(NvidiaNimTranslateClient.MODEL_QWEN35, nv.activeModel)

        cf.setModel(CloudflareTranslateClient.MODEL_LLAMA33)
        nv.setModel(NvidiaNimTranslateClient.MODEL_DEEPSEEK)
        assertEquals(CloudflareTranslateClient.MODEL_LLAMA33, cf.activeModel)
        assertEquals(NvidiaNimTranslateClient.MODEL_DEEPSEEK, nv.activeModel)
    }

    @Test
    fun testHttp400OptionalParamsFallbackAndThinkTagStripping() = runBlocking {
        var sawOptionalFlagCall = false
        var sawFallbackCall = false
        var capturedAuth: String? = null

        withMockServer({ _, auth, body ->
            capturedAuth = auth
            if (body.contains("chat_template_kwargs") || body.contains("response_format")) {
                sawOptionalFlagCall = true
                400 to """{"error": {"message": "Unrecognized parameter chat_template_kwargs"}}"""
            } else {
                sawFallbackCall = true
                200 to """{"choices": [{"message": {"content": "<think>translating</think>{\"t\": [\"Xin chào\"]}"}}]}"""
            }
        }) { port ->
            val prefs = createMockPrefs()
            val client = CloudflareTranslateClient(listOf("acct_xyz:tok_12345"), prefs)
            client.customEndpoint = "http://127.0.0.1:$port/ai/v1/chat/completions"

            val res = client.translateBatch(listOf("Hello"))
            assertEquals(listOf("Xin chào"), res)
            assertTrue(sawOptionalFlagCall)
            assertTrue(sawFallbackCall)
            assertEquals("Bearer tok_12345", capturedAuth)
        }
    }

    @Test
    fun testNvidiaNimBearerAuthAndThinkingDisabledByDefault() = runBlocking {
        var capturedAuth: String? = null
        var capturedBody = ""
        withMockServer({ _, auth, body ->
            capturedAuth = auth
            capturedBody = body
            200 to """{"choices": [{"message": {"content": "{\"t\": [\"Chào cậu\"]}"}}]}"""
        }) { port ->
            val prefs = createMockPrefs()
            val client = NvidiaNimTranslateClient(listOf("nvapi-test-key"), prefs)
            client.customEndpoint = "http://127.0.0.1:$port/v1/chat/completions"

            val res = client.translateBatch(listOf("やあ"))
            assertEquals(listOf("Chào cậu"), res)
            assertEquals("Bearer nvapi-test-key", capturedAuth)
            assertTrue(capturedBody.contains("\"enable_thinking\":false"))
        }
    }
}
