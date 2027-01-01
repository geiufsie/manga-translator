package com.mangatranslator.translate

import android.content.SharedPreferences
import com.mangatranslator.model.ErrorCode
import com.mangatranslator.ocr.SourceLanguage
import com.mangatranslator.util.ApiKeySanitizer
import com.mangatranslator.util.ApiKeyUsageTracker
import com.mangatranslator.util.executeCancellable
import com.mangatranslator.util.llmHttpClient
import com.mangatranslator.util.rethrowIfCancellation
import com.mangatranslator.util.suspendRunCatching
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

open class GeminiTranslateClient(initialKeys: List<String>, private val prefs: SharedPreferences) {

    private val keysLock = Any()
    @Volatile
    private var apiKeys: List<String> = initialKeys.mapNotNull { ApiKeySanitizer.sanitizeOrNull(it) }.distinct()

    companion object {
        val MODEL_CHAIN_SPEED = listOf(
            "gemini-3.5-flash-lite",   // #1 — Flash-lite siêu tốc, quota cao
            "gemini-3.1-flash-lite"    // #2 — Flash-lite dự phòng
        )

        val MODEL_CHAIN_QUALITY = listOf(
            "gemini-helium",           // #1 — Gemini Helium (tốc độ + chất lượng cao)
            "gemini-4-hydrogen",       // #2 — Gemini 4 Hydrogen
            "gemini-3.8-flash",        // #3 — Flash 3.8
            "gemini-3.6-flash"         // #4 — Flash 3.6
        )

        val MODEL_CHAIN = MODEL_CHAIN_SPEED // For backwards compatibility

        /**
         * Build model-appropriate `thinkingConfig` for Gemini REST API:
         * - Gemini 4 / Hydrogen supports `thinkingLevel` ("low" when off, "medium" when on; does NOT support "minimal").
         * - Gemini Helium & Gemini 3.x support `thinkingLevel` ("minimal" when off, "low" when on).
         * - Gemini 2.5 uses `thinkingBudget` (0 when off to prevent slow hidden thinking, 1024 when on).
         */
        internal fun buildThinkingConfig(model: String, thinkingEnabled: Boolean): JSONObject? {
            val lower = model.lowercase()
            return when {
                lower.startsWith("gemini-4") || lower.contains("hydrogen") -> JSONObject().apply {
                    put("thinkingLevel", if (thinkingEnabled) "medium" else "low")
                }
                lower.contains("helium") || lower.startsWith("gemini-3") -> JSONObject().apply {
                    put("thinkingLevel", if (thinkingEnabled) "low" else "minimal")
                }
                lower.startsWith("gemini-2.5") -> JSONObject().apply {
                    put("thinkingBudget", if (thinkingEnabled) 1024 else 0)
                }
                thinkingEnabled -> JSONObject().apply {
                    put("thinkingBudget", 1024)
                }
                else -> null
            }
        }

        /**
         * Extract non-thought text across all response `parts`.
         * Skips `"thought": true` parts emitted by reasoning/heavy models so JSON parsing never breaks.
         */
        internal fun extractCandidateText(parts: JSONArray?): String {
            if (parts == null || parts.length() == 0) return ""
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                if (part.optBoolean("thought", false)) continue
                val t = part.optString("text", "")
                if (t.isNotEmpty()) sb.append(t)
            }
            return sb.toString()
        }
        /**
         * Detect Gemini API key authentication/expiry errors that Google returns as HTTP 400
         * (e.g. `API_KEY_INVALID`, `API key not valid`, `API key expired`).
         */
        internal fun isApiKeyError(httpCode: Int, message: String?): Boolean {
            if (httpCode == 401 || httpCode == 403) return true
            if (httpCode != 400 || message.isNullOrBlank()) return false
            val lower = message.lowercase()
            return lower.contains("api_key_invalid") ||
                lower.contains("api key not valid") ||
                lower.contains("api key expired") ||
                lower.contains("api key is invalid") ||
                lower.contains("invalid api key") ||
                lower.contains("api_key_service_blocked") ||
                lower.contains("consumer_suspended")
        }

        internal fun isThinkingConfigParamError(errBody: String): Boolean {
            if (errBody.isBlank()) return false
            val lower = errBody.lowercase()
            if (lower.contains("not found") || lower.contains("does not exist")) return false
            return lower.contains("thinkingconfig") ||
                lower.contains("thinkinglevel") ||
                lower.contains("thinkingbudget") ||
                lower.contains("thinking_config") ||
                lower.contains("thinking_level") ||
                lower.contains("thinking_budget") ||
                lower.contains("cannot find field") ||
                lower.contains("unknown name")
        }
    }

    private data class ModelRotationState(
        val index: Int = 0,
        val cooldownAtMs: Long = 0L
    )

    internal var customBaseUrl: String? = null
    internal var modelCooldownDurationMs: Long = 60_000L
    internal var streamCallbackDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Main
    private val notFoundModels = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun baseUrl(): String =
        customBaseUrl?.trimEnd('/') ?: "https://generativelanguage.googleapis.com"

    private fun endpointFor(model: String) =
        "${baseUrl()}/v1beta/models/$model:generateContent"

    private fun streamingEndpointFor(model: String) =
        "${baseUrl()}/v1beta/models/$model:streamGenerateContent"

    internal val currentKeyIdx = AtomicInteger(prefs.getInt("keyIdx_gemini", 0))
    internal var currentKeyIndex: Int
        get() = currentKeyIdx.get()
        set(v) { currentKeyIdx.set(v) }

    private val modelState = AtomicReference(ModelRotationState())

    val preferQuality: Boolean
        get() = prefs.getBoolean("prefer_quality_model", false)

    val activeChain: List<String>
        get() = if (preferQuality) MODEL_CHAIN_QUALITY else MODEL_CHAIN_SPEED

    fun resetModelIndex() {
        modelState.set(ModelRotationState())
        notFoundModels.clear()
    }

    private fun checkModelReset(): Int {
        while (true) {
            val cur = modelState.get()
            if (cur.index <= 0) return 0
            if (System.currentTimeMillis() - cur.cooldownAtMs <= modelCooldownDurationMs) {
                return cur.index
            }
            if (modelState.compareAndSet(cur, ModelRotationState(index = 0, cooldownAtMs = 0L))) {
                return 0
            }
        }
    }

    private fun advanceModelOnError(failedIndex: Int, chainSize: Int, failedModel: String, reason: String) {
        val now = System.currentTimeMillis()
        val maxIdx = (chainSize - 1).coerceAtLeast(0)
        val nextIdx = (failedIndex + 1).coerceAtMost(maxIdx)
        val nextModel = activeChain.getOrElse(nextIdx) { failedModel }
        android.util.Log.w("GeminiTranslate", "Model rotate: $failedModel -> $nextModel ($reason)")
        modelState.updateAndGet { cur ->
            ModelRotationState(
                index = maxOf(cur.index, nextIdx).coerceAtMost(maxIdx),
                cooldownAtMs = now
            )
        }
    }

    private fun isModelOrServerError(httpCode: Int): Boolean =
        httpCode == 400 || httpCode == 404 || httpCode == 500 || httpCode == 502 || httpCode == 503

    val activeModel: String
        get() {
            val idx = checkModelReset()
            val chain = activeChain
            for (i in idx until chain.size) {
                if (chain[i] !in notFoundModels) return chain[i]
            }
            return chain.getOrElse(idx) { chain.first() }
        }

    open fun hasKey(): Boolean = apiKeys.any { it.isNotBlank() }
    fun getKeys(): List<String> = apiKeys
    fun getKeyCount(): Int = apiKeys.size
    fun addKey(key: String) {
        val safe = ApiKeySanitizer.sanitizeOrNull(key) ?: return
        synchronized(keysLock) {
            if (safe !in apiKeys) apiKeys = apiKeys + safe
        }
    }
    fun removeKey(index: Int) {
        synchronized(keysLock) {
            if (index in apiKeys.indices) {
                apiKeys = apiKeys.toMutableList().apply { removeAt(index) }
                if (apiKeys.isEmpty() || currentKeyIdx.get() !in apiKeys.indices) {
                    currentKeyIdx.set(0)
                }
            }
        }
    }
    fun replaceKeys(newKeys: List<String>): Boolean {
        val sanitized = newKeys.mapNotNull { ApiKeySanitizer.sanitizeOrNull(it) }.distinct()
        synchronized(keysLock) {
            if (apiKeys == sanitized) return false
            apiKeys = sanitized
            if (sanitized.isEmpty() || currentKeyIdx.get() !in sanitized.indices) {
                currentKeyIdx.set(0)
            }
            return true
        }
    }

    /** Kiểm tra key hợp lệ bằng cách gọi models list (không tốn quota). */
    suspend fun testKey(key: String): Result<String> = withContext(Dispatchers.IO) {
        val safeKey = ApiKeySanitizer.sanitizeOrNull(key)
            ?: return@withContext Result.failure(Exception("API key chứa ký tự không hợp lệ"))
        suspendRunCatching {
            val request = Request.Builder()
                .url("${baseUrl()}/v1beta/models?pageSize=1")
                .addHeader("x-goog-api-key", safeKey)
                .get().build()
            llmHttpClient.executeCancellable(request) { response ->
                when (response.code) {
                    200  -> {
                        ApiKeyUsageTracker.clearKeyStatus(safeKey)
                        ApiKeyUsageTracker.clearErrors(prefs, safeKey)
                        "Gemini key hợp lệ ✓"
                    }
                    400  -> {
                        val safeBody = ApiKeySanitizer.redactSecrets(
                            response.body?.string().orEmpty(),
                            knownKeys = listOf(safeKey),
                            maxLength = 180
                        )
                        error("Lỗi 400: Bad Request (Có thể do VPN 1.1.1.1 hoặc sai định dạng. Message: $safeBody)")
                    }
                    403  -> error("Key bị từ chối — kiểm tra API enabled (403)")
                    429  -> "Key hợp lệ (đang bị rate limit — 429)"
                    else -> error("Lỗi ${response.code}")
                }
            }
        }
    }

    var characterRelationship: String = ""
    var innerThoughtPronouns: String = ""
    var bubbleDistinctionEnabled: Boolean = true
    var sourceLanguage: SourceLanguage = SourceLanguage.JAPANESE
    var targetLanguage: TargetLanguage = TargetLanguage.VIETNAMESE
    var vnHistory: List<Pair<String, String>> = emptyList()

    // Body builder dùng chung cho batch và streaming

    private fun buildBody(
        texts: List<String>,
        model: String,
        includeThinkingConfig: Boolean = true,
        mangaHistory: Pair<List<String>, List<String>>? = null
    ): JSONObject = JSONObject().apply {
        put("system_instruction", JSONObject().apply {
            put("parts", JSONArray().apply {
                put(JSONObject().apply { put("text", buildSystemInstruction()) })
            })
        })
        put("contents", JSONArray().apply {
            if (vnHistory.isNotEmpty()) {
                vnHistory.forEach { (orig, trans) ->
                    put(JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().apply { put(JSONObject().apply { put("text", buildUserPrompt(listOf(orig))) }) })
                    })
                    put(JSONObject().apply {
                        put("role", "model")
                        put("parts", JSONArray().apply { put(JSONObject().apply { put("text", JSONArray(listOf(trans)).toString()) }) })
                    })
                }
            } else {
                if (mangaHistory != null) {
                    put(JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().apply { put(JSONObject().apply { put("text", buildUserPrompt(mangaHistory.first)) }) })
                    })
                    put(JSONObject().apply {
                        put("role", "model")
                        put("parts", JSONArray().apply { put(JSONObject().apply { put("text", JSONArray(mangaHistory.second).toString()) }) })
                    })
                }
            }
            put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().apply {
                    put(JSONObject().apply { put("text", buildUserPrompt(texts)) })
                })
            })
        })
        put("safetySettings", JSONArray().apply {
            listOf(
                "HARM_CATEGORY_HARASSMENT",
                "HARM_CATEGORY_HATE_SPEECH",
                "HARM_CATEGORY_SEXUALLY_EXPLICIT",
                "HARM_CATEGORY_DANGEROUS_CONTENT"
            ).forEach { cat ->
                put(JSONObject().apply {
                    put("category", cat)
                    put("threshold", "BLOCK_NONE")
                })
            }
        })
        put("generationConfig", JSONObject().apply {
            put("temperature", prefs.getFloat("translate_temperature", 0.3f).toDouble())
            put("maxOutputTokens", 4096)        // đủ cho trang nhiều bóng + tránh cắt cụt JSON ở model nặng
            put("responseMimeType", "application/json")
            put("responseSchema", JSONObject().apply {
                put("type", "array")
                put("minItems", texts.size)
                put("maxItems", texts.size)
                put("items", JSONObject().apply { put("type", "string") })
            })
            if (includeThinkingConfig) {
                val thinkingCfg = buildThinkingConfig(model, prefs.getBoolean("thinking_mode", false))
                if (thinkingCfg != null) {
                    put("thinkingConfig", thinkingCfg)
                }
            }
        })
    }

    // Batch (không streaming)

    open suspend fun translateBatch(
        texts: List<String>,
        mangaHistory: Pair<List<String>, List<String>>? = null
    ): List<String> = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext emptyList()
        val startModelIdx = checkModelReset()
        val validKeys = apiKeys.mapNotNull { ApiKeySanitizer.sanitizeOrNull(it) }
        if (validKeys.isEmpty()) throw TranslationException("Chưa cài Gemini API key", 401)

        val startKeyIndex = currentKeyIdx.get() % validKeys.size
        var lastErr: TranslationException? = null
        val chain = activeChain

        for (modelIndex in startModelIdx until chain.size) {
            val model = chain[modelIndex]
            val isLastModel = (modelIndex == chain.size - 1)
            if (!isLastModel && model in notFoundModels) continue
            try {
                val (result, usedIdx) = tryAllKeysForModel(validKeys, startKeyIndex, texts, model, isLastModel, mangaHistory)
                val nextIdx = (usedIdx + 1) % validKeys.size
                currentKeyIdx.set(nextIdx)
                prefs.edit().putInt("keyIdx_gemini", nextIdx).apply()
                return@withContext result
            } catch (e: TranslationException) {
                lastErr = e
                if (e.httpCode == 404) notFoundModels.add(model)
                // Chuyển sang model tiếp theo trong chain khi gặp 429, 404, 400 (model), 500, 502 hoặc 503
                if (isModelOrServerError(e.httpCode) || e.httpCode == 429) {
                    if (!isLastModel) {
                        advanceModelOnError(modelIndex, chain.size, model, "HTTP ${e.httpCode}")
                        continue
                    }
                    break
                }
                // Nếu gặp lỗi khác (vd: 401/403 tất cả key đều hỏng): advance keyIdx và throw ngay
                val nextIdx = (startKeyIndex + 1) % validKeys.size
                currentKeyIdx.set(nextIdx)
                prefs.edit().putInt("keyIdx_gemini", nextIdx).apply()
                throw e
            }
        }
        val nextIdx = (startKeyIndex + 1) % validKeys.size
        currentKeyIdx.set(nextIdx)
        prefs.edit().putInt("keyIdx_gemini", nextIdx).apply()
        throw lastErr ?: TranslationException("Gemini: Tất cả model và key đều bị rate limit", 429)
    }

    /** Returns (translations, indexOfSuccessfulKey) */
    private suspend fun tryAllKeysForModel(
        keys: List<String>,
        startIdx: Int,
        texts: List<String>,
        model: String,
        isLastModel: Boolean,
        mangaHistory: Pair<List<String>, List<String>>? = null
    ): Pair<List<String>, Int> {
        val endpoint = endpointFor(model)
        val candidates = ApiKeyUsageTracker.getCandidateKeys(keys, startIdx, model = model)
        var lastErr: TranslationException? = null

        for (attempt in candidates.indices) {
            val candidate = candidates[attempt]
            val key = candidate.key
            val keyIdx = candidate.originalIndex
            try {
                val result = doTranslate(key, texts, endpoint, model, mangaHistory = mangaHistory)
                if (result.any { it.isNotBlank() }) {
                    ApiKeyUsageTracker.recordSuccess(prefs, key, model = model)
                    return result to keyIdx
                } else {
                    if (!isLastModel) {
                        throw TranslationException("Gemini: Phản hồi rỗng ($model)", 500)
                    }
                    ApiKeyUsageTracker.recordFailure(prefs, key, ErrorCode.TRANSLATION_FAILED.code, model = model)
                    if (attempt < candidates.size - 1) continue
                    return result to keyIdx
                }
            } catch (e: TranslationException) {
                lastErr = e
                // Lỗi cấp model hoặc server (400 model, 404, 500, 502, 503): KHÔNG phạt key và KHÔNG lặp qua các key khác
                if (isModelOrServerError(e.httpCode)) {
                    if (e.httpCode == 503 && isLastModel) {
                        kotlinx.coroutines.delay(1500)
                        try {
                            val result2 = doTranslate(key, texts, endpoint, model, mangaHistory = mangaHistory)
                            if (result2.any { it.isNotBlank() }) {
                                ApiKeyUsageTracker.recordSuccess(prefs, key, model = model)
                                return result2 to keyIdx
                            }
                        } catch (retryEx: Exception) {
                            retryEx.rethrowIfCancellation()
                            if (retryEx is TranslationException) lastErr = retryEx
                        }
                    }
                    break
                }
                val errCode = ErrorCode.fromHttpCode(e.httpCode, e.message).code
                ApiKeyUsageTracker.recordFailure(prefs, key, errCode, model = model)
                if (attempt < candidates.size - 1) {
                    continue
                }
                throw e
            } catch (e: java.io.IOException) {
                e.rethrowIfCancellation()
                ApiKeyUsageTracker.recordFailure(prefs, key, ErrorCode.fromThrowable(e).code, model = model)
                if (attempt < candidates.size - 1) continue
                throw e
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                ApiKeyUsageTracker.recordFailure(prefs, key, ErrorCode.fromThrowable(e).code, model = model)
                if (attempt < candidates.size - 1) continue
                throw e
            }
        }
        throw lastErr ?: TranslationException("Gemini: Tất cả key bị rate limit ($model)", 429)
    }

    private suspend fun doTranslate(
        apiKey: String,
        texts: List<String>,
        endpoint: String,
        model: String,
        allowThinkingConfig: Boolean = true,
        mangaHistory: Pair<List<String>, List<String>>? = null
    ): List<String> {
        val safeKey = ApiKeySanitizer.sanitizeOrNull(apiKey)
            ?: throw TranslationException("API key chứa ký tự không hợp lệ", 401)
        val body = buildBody(texts, model, includeThinkingConfig = allowThinkingConfig, mangaHistory = mangaHistory)
        val request = Request.Builder()
            .url(endpoint)
            .addHeader("x-goog-api-key", safeKey)
            .addHeader("Content-Type", "application/json")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()

        return llmHttpClient.executeCancellable(request) { response ->
            when (response.code) {
                200  -> {
                    val json = JSONObject(response.body?.string() ?: return@executeCancellable texts.map { "" })
                    val candidates = json.optJSONArray("candidates")
                    val candidate = candidates?.optJSONObject(0) ?: return@executeCancellable texts.map { "" }
                    val finishReason = candidate.optString("finishReason", "STOP")
                    val parts = candidate.optJSONObject("content")?.optJSONArray("parts")
                    val text = extractCandidateText(parts)
                    if (text.isBlank()) {
                        android.util.Log.w("GeminiTranslate", "Empty response from $model finishReason=$finishReason")
                        return@executeCancellable texts.map { "" }
                    }
                    if (finishReason == "MAX_TOKENS") parseWithFallback(text, texts.size)
                    else parseJsonArray(text, texts.size)
                }
                400  -> {
                    val errBody = response.body?.string() ?: ""
                    val safeErr = ApiKeySanitizer.redactSecrets(errBody, listOf(safeKey), maxLength = 240)
                    if (isApiKeyError(400, errBody)) {
                        throw TranslationException("Gemini: API key không hợp lệ (400): ${safeErr.take(180)}", 401)
                    }
                    if (allowThinkingConfig && isThinkingConfigParamError(errBody)) {
                        android.util.Log.w("GeminiTranslate", "$model rejected thinkingConfig (400) — retrying without thinkingConfig")
                        return@executeCancellable doTranslate(apiKey, texts, endpoint, model, allowThinkingConfig = false, mangaHistory = mangaHistory)
                    }
                    throw TranslationException("Gemini 400 Bad Request ($model): $safeErr", 400)
                }
                404  -> {
                    val errBody = ApiKeySanitizer.redactSecrets(response.body?.string() ?: "", listOf(safeKey), maxLength = 240)
                    throw TranslationException("Gemini 404 Model not found ($model): $errBody", 404)
                }
                429  -> throw TranslationException("Gemini: Vượt giới hạn request", 429)
                503  -> throw TranslationException("Gemini: Model overloaded", 503)
                else -> throw TranslationException("Gemini API lỗi (${response.code})", response.code)
            }
        }
    }

    // Streaming (SSE)

    /**
     * Dịch batch với streaming — gọi [onPartialResult] mỗi khi 1 bản dịch hoàn chỉnh
     * được trích xuất từ stream, cho phép render từng bubble ngay lập tức.
     *
     * @param onPartialResult (index, translatedText) — được gọi trên Main thread
     */
    open suspend fun translateBatchStreaming(
        texts: List<String>,
        mangaHistory: Pair<List<String>, List<String>>? = null,
        onPartialResult: suspend (index: Int, translation: String) -> Unit
    ): List<String> = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext emptyList()
        val startModelIdx = checkModelReset()
        val validKeys = apiKeys.mapNotNull { ApiKeySanitizer.sanitizeOrNull(it) }
        if (validKeys.isEmpty()) throw TranslationException("Chưa cài Gemini API key", 401)
        val chain = activeChain
        var lastErr: TranslationException? = null

        for (modelIndex in startModelIdx until chain.size) {
            val model = chain[modelIndex]
            val isLastModel = (modelIndex == chain.size - 1)
            if (!isLastModel && model in notFoundModels) continue
            val endpoint = streamingEndpointFor(model)

            val candidates = ApiKeyUsageTracker.getCandidateKeys(validKeys, currentKeyIdx.get(), model = model)
            var rotateModel = false
            var rotateReason = ""

            for (attempt in candidates.indices) {
                val candidate = candidates[attempt]
                val keyIdx = candidate.originalIndex
                val key = candidate.key
                try {
                    val results = doTranslateStreaming(key, texts, endpoint, model, onPartialResult, mangaHistory = mangaHistory)
                    if (results.any { it.isNotBlank() }) {
                        ApiKeyUsageTracker.recordSuccess(prefs, key, model = model)
                        val nextIdx = (keyIdx + 1) % validKeys.size
                        currentKeyIdx.set(nextIdx)
                        prefs.edit().putInt("keyIdx_gemini", nextIdx).apply()
                        return@withContext results
                    } else if (!isLastModel) {
                        android.util.Log.w("GeminiTranslate", "Streaming empty from $model — rotating to next model")
                        rotateModel = true
                        rotateReason = "empty"
                        break
                    } else {
                        ApiKeyUsageTracker.recordFailure(prefs, key, ErrorCode.TRANSLATION_FAILED.code, model = model)
                        if (attempt < candidates.size - 1) continue
                        return@withContext results
                    }
                } catch (e: java.io.IOException) {
                    e.rethrowIfCancellation()
                    // Lỗi kết nối hoặc SocketTimeout: thử lại 1 lần với kết nối mới
                    kotlinx.coroutines.delay(500)
                    try {
                        val results = doTranslateStreaming(key, texts, endpoint, model, onPartialResult, mangaHistory = mangaHistory)
                        if (results.any { it.isNotBlank() }) {
                            ApiKeyUsageTracker.recordSuccess(prefs, key, model = model)
                            val nextIdx = (keyIdx + 1) % validKeys.size
                            currentKeyIdx.set(nextIdx)
                            prefs.edit().putInt("keyIdx_gemini", nextIdx).apply()
                            return@withContext results
                        } else if (!isLastModel) {
                            android.util.Log.w("GeminiTranslate", "Streaming retry empty from $model — rotating to next model")
                            rotateModel = true
                            rotateReason = "empty-retry"
                            break
                        } else {
                            ApiKeyUsageTracker.recordFailure(prefs, key, ErrorCode.TRANSLATION_FAILED.code, model = model)
                            if (attempt < candidates.size - 1) continue
                            return@withContext results
                        }
                    } catch (e2: Exception) {
                        e2.rethrowIfCancellation()
                        if (e2 is TranslationException && isModelOrServerError(e2.httpCode)) {
                            lastErr = e2
                            if (e2.httpCode == 404) notFoundModels.add(model)
                            rotateModel = true
                            rotateReason = "HTTP ${e2.httpCode}"
                            break
                        }
                        val errCode = ErrorCode.fromThrowable(e2).code
                        ApiKeyUsageTracker.recordFailure(prefs, key, errCode, model = model)
                        if (attempt < candidates.size - 1) continue
                        if (e2 is TranslationException && e2.httpCode == 429) {
                            lastErr = e2
                            rotateModel = true
                            rotateReason = "HTTP 429"
                            break
                        }
                        val nextIdx = (keyIdx + 1) % validKeys.size
                        currentKeyIdx.set(nextIdx)
                        prefs.edit().putInt("keyIdx_gemini", nextIdx).apply()
                        throw e2
                    }
                } catch (e: TranslationException) {
                    lastErr = e
                    if (isModelOrServerError(e.httpCode)) {
                        if (e.httpCode == 404) notFoundModels.add(model)
                        // Lỗi cấp model/server (400 model, 404, 500, 502, 503): KHÔNG phạt key, KHÔNG lặp key khác
                        if (e.httpCode == 503 && isLastModel) {
                            kotlinx.coroutines.delay(1500)
                            try {
                                val results2 = doTranslateStreaming(key, texts, endpoint, model, onPartialResult, mangaHistory = mangaHistory)
                                if (results2.any { it.isNotBlank() }) {
                                    ApiKeyUsageTracker.recordSuccess(prefs, key, model = model)
                                    val nextIdx = (keyIdx + 1) % validKeys.size
                                    currentKeyIdx.set(nextIdx)
                                    prefs.edit().putInt("keyIdx_gemini", nextIdx).apply()
                                    return@withContext results2
                                }
                            } catch (retryEx: Exception) {
                                retryEx.rethrowIfCancellation()
                                if (retryEx is TranslationException) lastErr = retryEx
                            }
                        }
                        rotateModel = true
                        rotateReason = "HTTP ${e.httpCode}"
                        break
                    }
                    val errCode = ErrorCode.fromHttpCode(e.httpCode, e.message).code
                    ApiKeyUsageTracker.recordFailure(prefs, key, errCode, model = model)
                    if (attempt < candidates.size - 1) {
                        continue
                    }
                    if (e.httpCode == 429) {
                        rotateModel = true
                        rotateReason = "HTTP 429"
                        break
                    }
                    val nextIdx = (keyIdx + 1) % validKeys.size
                    currentKeyIdx.set(nextIdx)
                    prefs.edit().putInt("keyIdx_gemini", nextIdx).apply()
                    throw e
                } catch (e: Exception) {
                    e.rethrowIfCancellation()
                    val errCode = ErrorCode.fromThrowable(e).code
                    ApiKeyUsageTracker.recordFailure(prefs, key, errCode, model = model)
                    if (attempt < candidates.size - 1) continue
                    val nextIdx = (keyIdx + 1) % validKeys.size
                    currentKeyIdx.set(nextIdx)
                    prefs.edit().putInt("keyIdx_gemini", nextIdx).apply()
                    throw e
                }
            }
            if (rotateModel) {
                if (!isLastModel) {
                    advanceModelOnError(modelIndex, chain.size, model, rotateReason)
                    continue
                }
            }
            val nextIdx = (currentKeyIdx.get() + 1) % validKeys.size
            currentKeyIdx.set(nextIdx)
            prefs.edit().putInt("keyIdx_gemini", nextIdx).apply()
            throw lastErr ?: TranslationException("Gemini: Tất cả key đều bị rate limit", 429)
        }
        val nextIdx = (currentKeyIdx.get() + 1) % validKeys.size
        currentKeyIdx.set(nextIdx)
        prefs.edit().putInt("keyIdx_gemini", nextIdx).apply()
        throw lastErr ?: TranslationException("Gemini: Tất cả model đều thất bại", 429)
    }

    /**
     * Gọi Gemini streaming endpoint (SSE) và trích xuất từng bản dịch
     * ngay khi chuỗi JSON hoàn chỉnh xuất hiện trong stream tích lũy.
     */
    private suspend fun doTranslateStreaming(
        apiKey: String,
        texts: List<String>,
        endpoint: String,
        model: String,
        onPartialResult: suspend (index: Int, translation: String) -> Unit,
        allowThinkingConfig: Boolean = true,
        mangaHistory: Pair<List<String>, List<String>>? = null
    ): List<String> {
        val safeKey = ApiKeySanitizer.sanitizeOrNull(apiKey)
            ?: throw TranslationException("API key chứa ký tự không hợp lệ", 401)
        val body = buildBody(texts, model, includeThinkingConfig = allowThinkingConfig, mangaHistory = mangaHistory)
        val request = Request.Builder()
            .url("$endpoint?alt=sse")
            .addHeader("x-goog-api-key", safeKey)
            .addHeader("Content-Type", "application/json")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()

        val results = MutableList(texts.size) { "" }
        var accumulated = ""
        var nextIndex = 0
        var lastFinishReason = ""
        // Regex khớp chuỗi JSON: "..." (xử lý cả escaped chars)
        val stringRegex = Regex(""""((?:[^"\\]|\\.)*)"""")

        var retryWithoutThinking = false
        var streamErrorCode = 0
        var streamErrorMsg = ""
        llmHttpClient.executeCancellable(request) { response ->
            when (response.code) {
                400  -> {
                    val errBody = response.body?.string() ?: ""
                    val safeErr = ApiKeySanitizer.redactSecrets(errBody, listOf(safeKey), maxLength = 240)
                    if (isApiKeyError(400, errBody)) {
                        throw TranslationException("Gemini: API key không hợp lệ (400): ${safeErr.take(180)}", 401)
                    }
                    if (allowThinkingConfig && isThinkingConfigParamError(errBody)) {
                        android.util.Log.w("GeminiTranslate", "$model rejected thinkingConfig in streaming (400) — retrying without thinkingConfig")
                        retryWithoutThinking = true
                        return@executeCancellable
                    }
                    throw TranslationException("Gemini streaming lỗi 400 ($model): $safeErr", 400)
                }
                429  -> throw TranslationException("Gemini: Rate limit (streaming)", 429)
                503  -> throw TranslationException("Gemini: Overloaded (streaming)", 503)
                200  -> { /* OK, đọc stream */ }
                else -> {
                    val errBody = ApiKeySanitizer.redactSecrets(response.body?.string() ?: "", listOf(safeKey), maxLength = 240)
                    throw TranslationException("Gemini streaming lỗi ${response.code}: $errBody", response.code)
                }
            }

            val source = response.body?.source() ?: return@executeCancellable

            while (!source.exhausted()) {
                val line = source.readUtf8Line() ?: break
                if (!line.startsWith("data:")) continue
                val chunk = line.removePrefix("data:").trim()
                if (chunk.isEmpty() || chunk == "[DONE]") continue

                val parsedPairs = try {
                    val json = JSONObject(chunk)
                    val errObj = json.optJSONObject("error")
                    if (errObj != null) {
                        streamErrorCode = errObj.optInt("code", 500)
                        streamErrorMsg = ApiKeySanitizer.redactSecrets(
                            errObj.optString("message", errObj.toString()),
                            listOf(safeKey),
                            maxLength = 240
                        )
                        android.util.Log.w("GeminiTranslate", "SSE error chunk ($model): code=$streamErrorCode msg=$streamErrorMsg")
                        continue
                    }
                    val pf = json.optJSONObject("promptFeedback")
                    if (pf != null && pf.optString("blockReason", "").isNotEmpty()) {
                        android.util.Log.w("GeminiTranslate", "SSE promptFeedback ($model): $pf")
                    }
                    val candidates = json.optJSONArray("candidates")
                    if (candidates == null) {
                        android.util.Log.w("GeminiTranslate", "SSE non-candidate chunk ($model): ${chunk.take(240)}")
                        continue
                    }
                    val cand0 = candidates.optJSONObject(0) ?: continue
                    val fr    = cand0.optString("finishReason", "")
                    if (fr.isNotEmpty()) lastFinishReason = fr
                    val content = cand0.optJSONObject("content") ?: continue
                    val parts   = content.optJSONArray("parts") ?: continue
                    val delta   = extractCandidateText(parts)
                    if (delta.isEmpty()) continue
                    accumulated += delta

                    // Trích xuất các bản dịch hoàn chỉnh từ JSON tích lũy
                    val matches = stringRegex.findAll(accumulated).toList()
                    buildList {
                        while (nextIndex < matches.size && nextIndex < texts.size) {
                            val unescaped = matches[nextIndex].groupValues[1]
                                .replace("\\\"", "\"")
                                .replace("\\n",  "\n")
                                .replace("\\\\", "\\")
                                .trim()
                            val t = TranslationPrompts.stripBubbleTags(unescaped)
                            results[nextIndex] = t
                            if (t.isNotBlank()) add(nextIndex to t)
                            nextIndex++
                        }
                    }
                } catch (e: Exception) {
                    e.rethrowIfCancellation()
                    android.util.Log.w("GeminiTranslate", "SSE chunk parse error ($model): ${e.message} | chunk=${chunk.take(200)}")
                    emptyList()
                }

                for ((i, t) in parsedPairs) {
                    withContext(streamCallbackDispatcher) { onPartialResult(i, t) }
                }
            }
        }
        if (retryWithoutThinking) {
            return doTranslateStreaming(apiKey, texts, endpoint, model, onPartialResult, allowThinkingConfig = false, mangaHistory = mangaHistory)
        }

        android.util.Log.d("MangaTranslator", "⚡ stream end ($model, finish=$lastFinishReason): nextIndex=$nextIndex texts=${texts.size} accumulated_len=${accumulated.length}")
        val totalMatches = stringRegex.findAll(accumulated).count()
        android.util.Log.d("MangaTranslator", "⚡ stream regex matches=$totalMatches | last 200 chars: ${accumulated.takeLast(200)}")

        // Fallback 1: parse toàn bộ accumulated cho các item chưa render
        if (nextIndex < texts.size) {
            val parsed = parseJsonArray(accumulated, texts.size)
            for (i in nextIndex until texts.size) {
                val t = parsed.getOrElse(i) { "" }
                android.util.Log.d("MangaTranslator", "⚡ fallback[$i]: \"${t.take(50)}\" blank=${t.isBlank()}")
                if (t.isNotBlank()) {
                    results[i] = t
                    val idx = i
                    withContext(streamCallbackDispatcher) { onPartialResult(idx, t) }
                }
            }
        }

        // Nếu server gửi error chunk trong SSE và không nhận được bóng nào -> throw để retry/xoay model chuẩn
        if (streamErrorCode > 0 && results.all { it.isBlank() }) {
            throw TranslationException("Gemini SSE lỗi ($streamErrorCode): $streamErrorMsg", streamErrorCode)
        }

        // Fallback 2: SSE bị cắt ngang giữa câu (không có finishReason và còn bóng trống) -> gọi non-streaming trên cùng model
        if (lastFinishReason.isEmpty() && results.any { it.isBlank() }) {
            android.util.Log.w(
                "GeminiTranslate",
                "SSE truncated on $model (finish=, got ${results.count { it.isNotBlank() }}/${texts.size}) — retrying non-streaming"
            )
            try {
                val nonStream = doTranslate(apiKey, texts, endpointFor(model), model, allowThinkingConfig = allowThinkingConfig, mangaHistory = mangaHistory)
                for (i in results.indices) {
                    val t = nonStream.getOrElse(i) { "" }
                    if (results[i].isBlank() && t.isNotBlank()) {
                        results[i] = t
                        val idx = i
                        withContext(streamCallbackDispatcher) { onPartialResult(idx, t) }
                    }
                }
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                android.util.Log.w("GeminiTranslate", "Non-streaming fallback on $model failed: ${e.message}")
                if (results.all { it.isBlank() }) throw e
            }
        }

        return results
    }

    // Prompt helpers

    private fun buildSystemInstruction(): String =
        TranslationPrompts.buildSystemPrompt(
            source = sourceLanguage,
            target = targetLanguage,
            relationship = characterRelationship,
            thinkingMode = false,
            requireJsonObject = false,
            bubbleDistinction = bubbleDistinctionEnabled,
            innerPronouns = innerThoughtPronouns
        )

    private fun buildUserPrompt(texts: List<String>): String =
        TranslationPrompts.buildUserPrompt(
            texts = texts,
            target = targetLanguage,
            relationship = characterRelationship,
            innerPronouns = innerThoughtPronouns,
            jsonObjectWrapper = false,
            bubbleDistinction = bubbleDistinctionEnabled
        )

    // JSON parsers

    private fun parseJsonArray(response: String, count: Int): List<String> {
        val clean = response.trim()
            .removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        try {
            val arr = JSONArray(clean)
            val results = List(count) { i ->
                if (i < arr.length()) TranslationPrompts.stripBubbleTags(arr.getString(i).trim()) else ""
            }
            if (results.any { it.isNotBlank() }) return results
        } catch (_: Exception) {}
        return parseWithFallback(clean, count)
    }

    private fun parseWithFallback(response: String, count: Int): List<String> {
        val clean = response.trim()
            .removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val stringRegex = Regex(""""((?:[^"\\]|\\.)*)"""")
        val extracted = stringRegex.findAll(clean)
            .map { TranslationPrompts.stripBubbleTags(it.groupValues[1].replace("\\\"", "\"").replace("\\n", "\n").trim()) }
            .filter { it.isNotBlank() }
            .toList()
        if (extracted.isNotEmpty()) {
            return List(count) { i -> extracted.getOrElse(i) { "" } }
        }
        return TranslationPrompts.parseNumberedLines(response, count)
    }
}
