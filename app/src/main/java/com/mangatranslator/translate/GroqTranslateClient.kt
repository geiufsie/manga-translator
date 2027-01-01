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

open class GroqTranslateClient(initialKeys: List<String>, private val prefs: SharedPreferences) {

    private val keysLock = Any()
    @Volatile
    private var apiKeys: List<String> = initialKeys.mapNotNull { ApiKeySanitizer.sanitizeOrNull(it) }.distinct()

    companion object {
        const val ENDPOINT        = "https://api.groq.com/openai/v1/chat/completions"
        const val MODELS_ENDPOINT = "https://api.groq.com/openai/v1/models"
        const val MODEL_70B       = "llama-3.3-70b-versatile"
        const val MODEL_8B        = "llama-3.1-8b-instant"
        const val MODEL_PRIMARY   = MODEL_70B
        const val MODEL_FALLBACK  = MODEL_8B

        val SUGGESTED_MODELS = listOf(
            MODEL_8B,
            MODEL_70B,
            "deepseek-r1-distill-llama-70b",
            "openai/gpt-oss-120b",
            "openai/gpt-oss-20b"
        )

        val DECOMMISSIONED_MODELS = setOf(
            "llama-3.1-70b-versatile",
            "llama-3.1-70b",
            "llama-3.1-8b",
            "llama-3.3-70b",
            "llama3-70b-8192",
            "llama3-8b-8192",
            "llama3-70b",
            "llama3-8b",
            "mixtral-8x7b-32768",
            "mixtral-8x7b",
            "llama-3.2-1b-preview",
            "llama-3.2-3b-preview",
            "llama-3.2-1b",
            "llama-3.2-3b",
            "llama-3.2-11b-vision-preview",
            "llama-3.2-90b-vision-preview",
            "llama-3.2-11b-text-preview",
            "llama-3.2-90b-text-preview",
            "gemma-7b-it",
            "gemma-7b",
            "gemma2-9b-it",
            "llama2-70b-4096",
            "llama-guard-3-8b",
            "llama-guard-2-8b"
        )

        fun cleanApiKey(key: String): String = ApiKeySanitizer.sanitize(key)

        fun sanitizeGroqModel(model: String?, defaultModel: String = MODEL_PRIMARY): String {
            if (model.isNullOrBlank()) return defaultModel
            val trimmed = model.trim()
            if (trimmed in SUGGESTED_MODELS) return trimmed

            val lower = trimmed.lowercase()
            if (trimmed in DECOMMISSIONED_MODELS || lower in DECOMMISSIONED_MODELS) {
                return if (lower.contains("8b") || lower.contains("1b") || lower.contains("3b") || lower.contains("gemma")) {
                    MODEL_8B
                } else {
                    MODEL_70B
                }
            }

            if (lower.contains("gpt-oss-120b")) return "openai/gpt-oss-120b"
            if (lower.contains("gpt-oss-20b")) return "openai/gpt-oss-20b"
            if (lower.contains("deepseek") || lower.contains("r1")) return "deepseek-r1-distill-llama-70b"

            if (lower.contains("8b") || lower.contains("1b") || lower.contains("3b") || lower.contains("instant") || lower.contains("gemma")) {
                return MODEL_8B
            }
            if (lower.contains("70b") || lower.contains("versatile") || lower.contains("llama") || lower.contains("mixtral")) {
                return MODEL_70B
            }

            return defaultModel
        }

        fun parseModelIds(jsonStr: String): List<String> {
            if (jsonStr.isBlank()) return emptyList()
            return runCatching {
                val root = JSONObject(jsonStr)
                val data = root.optJSONArray("data") ?: return emptyList()
                val list = mutableListOf<String>()
                for (i in 0 until data.length()) {
                    val item = data.optJSONObject(i) ?: continue
                    val id = item.optString("id").trim()
                    val active = item.optBoolean("active", true)
                    if (id.isNotEmpty() && active) {
                        list.add(id)
                    }
                }
                list
            }.getOrDefault(emptyList())
        }

        fun selectBestModel(
            availableModels: List<String>,
            currentPreference: String?,
            excludeModel: String? = null,
            preferQuality: Boolean = false
        ): String {
            val excluded = excludeModel?.trim().orEmpty()
            val trimmedPref = currentPreference?.trim().orEmpty()
            // 0. If current preference is active, available, and not excluded, keep it
            if (trimmedPref.isNotBlank() && trimmedPref != excluded && trimmedPref in availableModels && trimmedPref !in DECOMMISSIONED_MODELS) {
                return trimmedPref
            }

            val primary = if (preferQuality) MODEL_70B else MODEL_8B
            val fallback = if (preferQuality) MODEL_8B else MODEL_70B

            val prefSanitized = sanitizeGroqModel(currentPreference, if (currentPreference.isNullOrBlank()) MODEL_PRIMARY else primary)
            if (availableModels.isEmpty()) {
                return if (prefSanitized != excluded) prefSanitized else fallback
            }
            // 1. If currently configured model is active and available, keep it
            if (prefSanitized in availableModels && prefSanitized != excluded && prefSanitized !in DECOMMISSIONED_MODELS) {
                return prefSanitized
            }
            // 2. Prefer primary if available
            val preferredFirst = if (trimmedPref.isBlank()) MODEL_PRIMARY else primary
            if (preferredFirst in availableModels && preferredFirst != excluded && preferredFirst !in DECOMMISSIONED_MODELS) {
                return preferredFirst
            }
            // 3. Fallback to fallback if available
            if (fallback in availableModels && fallback != excluded && fallback !in DECOMMISSIONED_MODELS) {
                return fallback
            }
            // 4. Try any suggested models in preference order
            for (suggested in SUGGESTED_MODELS) {
                if (suggested in availableModels && suggested != excluded && suggested !in DECOMMISSIONED_MODELS) {
                    return suggested
                }
            }
            // 5. Look for any active LLM model (avoiding guard, whisper, vision, and embed models)
            val candidate = availableModels.firstOrNull { modelId ->
                val lower = modelId.lowercase()
                modelId != excluded &&
                    modelId !in DECOMMISSIONED_MODELS &&
                    !lower.contains("guard") &&
                    !lower.contains("whisper") &&
                    !lower.contains("vision") &&
                    !lower.contains("embed") &&
                    (lower.contains("llama") || lower.contains("mixtral") || lower.contains("gpt") || lower.contains("qwen") || lower.contains("deepseek"))
            }
            if (candidate != null) return candidate

            val anyUsable = availableModels.firstOrNull { modelId ->
                val lower = modelId.lowercase()
                modelId != excluded &&
                    modelId !in DECOMMISSIONED_MODELS &&
                    !lower.contains("guard") &&
                    !lower.contains("whisper") &&
                    !lower.contains("vision") &&
                    !lower.contains("embed")
            }
            if (anyUsable != null) return anyUsable

            // Do NOT fall back to audio (whisper) or guard models
            return if (prefSanitized != excluded && prefSanitized !in DECOMMISSIONED_MODELS) prefSanitized else fallback
        }
    }

    val preferQuality: Boolean
        get() = prefs.getBoolean("prefer_quality_model", false)

    val activeModel: String
        get() {
            val raw = prefs.getString("groq_model", null)
            val defaultTarget = if (preferQuality) MODEL_70B else MODEL_8B
            val sanitized = sanitizeGroqModel(raw, defaultTarget)
            if (raw != sanitized) {
                prefs.edit().putString("groq_model", sanitized).apply()
            }
            return sanitized
        }

    fun setModel(model: String) {
        if (model.isNotBlank()) {
            prefs.edit().putString("groq_model", sanitizeGroqModel(model)).apply()
        }
    }

    internal val currentKeyIdx = AtomicInteger(prefs.getInt("keyIdx_groq", 0))
    internal var currentKeyIndex: Int
        get() = currentKeyIdx.get()
        set(v) { currentKeyIdx.set(v) }

    internal var customModelsEndpoint: String? = null
    internal var customChatEndpoint: String? = null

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

    /** Kiểm tra key hợp lệ bằng cách gọi /models (nhanh, 0-token, không tốn quota rate limit). */
    suspend fun testKey(key: String): Result<String> = withContext(Dispatchers.IO) {
        val cleaned = ApiKeySanitizer.sanitize(key)
        if (cleaned.isBlank()) return@withContext Result.failure(Exception("Chưa có key"))
        if (!ApiKeySanitizer.isValidAsciiKey(cleaned)) {
            return@withContext Result.failure(Exception("API key chứa ký tự không hợp lệ"))
        }
        val trimmedKey = cleaned
        suspendRunCatching {
            val url = customModelsEndpoint ?: MODELS_ENDPOINT
            val modelsReq = Request.Builder()
                .url(url)
                .addHeader("Authorization", "Bearer $trimmedKey")
                .get()
                .build()

            var responseCode = 0
            var responseBody = ""
            var errorDetail = ""

            try {
                llmHttpClient.newCall(modelsReq).execute().use { resp ->
                    responseCode = resp.code
                    if (resp.isSuccessful) {
                        responseBody = resp.body?.string().orEmpty()
                    } else {
                        errorDetail = runCatching { resp.body?.string() }.getOrNull().orEmpty()
                    }
                }
            } catch (e: java.io.IOException) {
                error("Không thể kết nối Groq: ${e.message ?: "Lỗi kết nối mạng"}")
            }

            when (responseCode) {
                200 -> {
                    ApiKeyUsageTracker.clearKeyStatus(trimmedKey)
                    ApiKeyUsageTracker.clearErrors(prefs, trimmedKey)
                    val availableModels = parseModelIds(responseBody)
                    val chosen = selectBestModel(availableModels, activeModel, preferQuality = preferQuality)
                    if (chosen.isNotBlank() && chosen != activeModel) {
                        setModel(chosen)
                    }
                    val current = if (chosen.isNotBlank()) chosen else activeModel
                    "Groq key hợp lệ ✓ ($current)"
                }
                401 -> error("Key không hợp lệ (401)")
                429 -> "Key hợp lệ (đang bị rate limit — 429)"
                404, 405 -> {
                    // Endpoint /models không hỗ trợ trên custom proxy -> fallback completions
                    testKeyWithCompletions(trimmedKey, fallbackError = "HTTP $responseCode")
                }
                else -> {
                    val rawMsg = runCatching {
                        JSONObject(errorDetail).getJSONObject("error").getString("message")
                    }.getOrNull() ?: errorDetail
                    val msg = ApiKeySanitizer.redactSecrets(rawMsg, listOf(trimmedKey), maxLength = 200)
                    error("Lỗi $responseCode: $msg")
                }
            }
        }
    }

    private suspend fun testKeyWithCompletions(key: String, fallbackError: String?): String {
        val currentActive = activeModel
        val primary = if (preferQuality) MODEL_70B else MODEL_8B
        val fallback = if (preferQuality) MODEL_8B else MODEL_70B
        val testModels = linkedSetOf(currentActive, primary, fallback).toList()
        var lastErr = fallbackError ?: ""
        val chatUrl = customChatEndpoint ?: ENDPOINT

        for (model in testModels) {
            val testBody = JSONObject().apply {
                put("model", model)
                put("messages", JSONArray().apply {
                    put(JSONObject().apply { put("role", "user"); put("content", "ping") })
                })
                put("max_completion_tokens", 16)
            }
            val request = Request.Builder()
                .url(chatUrl)
                .addHeader("Content-Type", "application/json")
                .addHeader("Authorization", "Bearer $key")
                .post(testBody.toString().toRequestBody("application/json".toMediaType()))
                .build()

            try {
                val okMsg = llmHttpClient.executeCancellable(request) { response ->
                    when (response.code) {
                        200 -> {
                            ApiKeyUsageTracker.clearKeyStatus(key)
                            ApiKeyUsageTracker.clearErrors(prefs, key)
                            if (model != currentActive) {
                                setModel(model)
                            }
                            "Groq key hợp lệ ✓ ($model)"
                        }
                        401 -> error("Key không hợp lệ (401)")
                        429 -> "Key hợp lệ (đang bị rate limit — 429)"
                        else -> {
                            val detail = runCatching { response.body?.string() }.getOrNull().orEmpty()
                            lastErr = detail
                            null
                        }
                    }
                }
                if (okMsg != null) return okMsg
            } catch (e: IllegalStateException) {
                // Key không hợp lệ (401): dừng ngay lập tức, không lặp model khác
                throw e
            } catch (e: java.io.IOException) {
                // Lỗi mạng hoặc timeout: dừng ngay lập tức
                error("Không thể kết nối Groq: ${e.message ?: "Lỗi kết nối mạng"}")
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                lastErr = e.message.orEmpty()
            }
        }
        val rawMsg = runCatching { JSONObject(lastErr).getJSONObject("error").getString("message") }.getOrNull() ?: lastErr
        val msg = ApiKeySanitizer.redactSecrets(rawMsg, listOf(key), maxLength = 200)
        error("Không thể kết nối Groq: $msg")
    }

    var characterRelationship: String = ""
    var innerThoughtPronouns: String = ""
    var bubbleDistinctionEnabled: Boolean = true
    var sourceLanguage: SourceLanguage = SourceLanguage.JAPANESE
    var targetLanguage: TargetLanguage = TargetLanguage.VIETNAMESE
    var vnHistory: List<Pair<String, String>> = emptyList()

    internal fun getAvailableModels(key: String): List<String> {
        val trimmedKey = ApiKeySanitizer.sanitizeOrNull(key) ?: return emptyList()
        return runCatching {
            val url = customModelsEndpoint ?: MODELS_ENDPOINT
            val req = Request.Builder()
                .url(url)
                .addHeader("Authorization", "Bearer $trimmedKey")
                .get()
                .build()
            llmHttpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = resp.body?.string().orEmpty()
                    parseModelIds(body)
                } else emptyList()
            }
        }.getOrDefault(emptyList())
    }

    private fun isServerError(httpCode: Int): Boolean =
        httpCode == 500 || httpCode == 502 || httpCode == 503

    open suspend fun translateBatch(
        texts: List<String>,
        mangaHistory: Pair<List<String>, List<String>>? = null
    ): List<String> = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext emptyList()
        val validKeys = apiKeys.mapNotNull { ApiKeySanitizer.sanitizeOrNull(it) }.distinct()
        if (validKeys.isEmpty()) throw TranslationException("Chưa cài Groq API key", 401)

        val currentActive = activeModel
        val primary = if (preferQuality) MODEL_70B else MODEL_8B
        val fallback = if (preferQuality) MODEL_8B else MODEL_70B
        val modelsToTry = linkedSetOf(
            currentActive,
            primary,
            fallback,
            "openai/gpt-oss-120b",
            "openai/gpt-oss-20b"
        ).filter { it.isNotBlank() }.toMutableList()

        var lastErr: TranslationException? = null
        var triedAutoDiscover = false
        var activeModelUnavailable = false

        var modelIdx = 0
        while (modelIdx < modelsToTry.size) {
            val model = modelsToTry[modelIdx]
            val isLastModel = (modelIdx == modelsToTry.size - 1)
            val candidates = ApiKeyUsageTracker.getCandidateKeys(validKeys, currentKeyIdx.get(), model = model)
            for (attempt in candidates.indices) {
                val candidate = candidates[attempt]
                val keyIdx = candidate.originalIndex
                val key = candidate.key
                try {
                    val result = doTranslate(key, model, texts, mangaHistory = mangaHistory)
                    if (result.any { it.isNotBlank() }) {
                        ApiKeyUsageTracker.recordSuccess(prefs, key, model = model)
                        val nextIdx = (keyIdx + 1) % validKeys.size
                        currentKeyIdx.set(nextIdx)
                        prefs.edit().putInt("keyIdx_groq", nextIdx).apply()
                        if (model != currentActive && activeModelUnavailable) {
                            setModel(model)
                        }
                        return@withContext result
                    } else {
                        if (!isLastModel) break
                        ApiKeyUsageTracker.recordFailure(prefs, key, ErrorCode.TRANSLATION_FAILED.code, model = model)
                        if (attempt < candidates.size - 1) continue
                        return@withContext result
                    }
                } catch (e: TranslationException) {
                    lastErr = e
                    // 1) Lỗi model không tồn tại/decommissioned (400/404): KHÔNG phạt key, thử auto-discover model rồi break sang model tiếp theo
                    if (e.httpCode == 404 || e.httpCode == 400) {
                        if (model == currentActive) activeModelUnavailable = true
                        if (!triedAutoDiscover) {
                            triedAutoDiscover = true
                            val available = getAvailableModels(key)
                            val discoveredBest = selectBestModel(available, currentActive, excludeModel = model, preferQuality = preferQuality)
                            if (discoveredBest.isNotBlank() && discoveredBest !in modelsToTry) {
                                modelsToTry.add(discoveredBest)
                            }
                        }
                        break
                    }
                    // 2) Lỗi hạ tầng / server quá tải (500/502/503): KHÔNG gọi /models, KHÔNG phạt key, break ngay để thử model tiếp theo
                    if (isServerError(e.httpCode)) {
                        if (e.httpCode == 503 && modelIdx == modelsToTry.size - 1) {
                            kotlinx.coroutines.delay(1000)
                            try {
                                val retryRes = doTranslate(key, model, texts, mangaHistory = mangaHistory)
                                if (retryRes.any { it.isNotBlank() }) {
                                    ApiKeyUsageTracker.recordSuccess(prefs, key, model = model)
                                    val nextIdx = (keyIdx + 1) % validKeys.size
                                    currentKeyIdx.set(nextIdx)
                                    prefs.edit().putInt("keyIdx_groq", nextIdx).apply()
                                    if (model != currentActive && activeModelUnavailable) setModel(model)
                                    return@withContext retryRes
                                }
                            } catch (retryEx: Exception) {
                                retryEx.rethrowIfCancellation()
                                if (retryEx is TranslationException) lastErr = retryEx
                            }
                        }
                        break
                    }
                    // 3) Lỗi cấp key / quota (401/403/429/...): ghi nhận vào ApiKeyUsageTracker
                    val errCode = ErrorCode.fromHttpCode(e.httpCode, e.message).code
                    ApiKeyUsageTracker.recordFailure(prefs, key, errCode, model = model)
                    if (attempt < candidates.size - 1) continue
                    if (e.httpCode == 429) break  // thử model tiếp theo nếu tất cả key bị rate limit
                    val nextIdx = (keyIdx + 1) % validKeys.size
                    currentKeyIdx.set(nextIdx)
                    prefs.edit().putInt("keyIdx_groq", nextIdx).apply()
                    throw e
                } catch (e: Exception) {
                    e.rethrowIfCancellation()
                    val errCode = ErrorCode.fromThrowable(e).code
                    ApiKeyUsageTracker.recordFailure(prefs, key, errCode, model = model)
                    if (attempt < candidates.size - 1) continue
                    val nextIdx = (keyIdx + 1) % validKeys.size
                    currentKeyIdx.set(nextIdx)
                    prefs.edit().putInt("keyIdx_groq", nextIdx).apply()
                    throw e
                }
            }
            modelIdx++
        }
        val nextIdx = (currentKeyIdx.get() + 1) % validKeys.size
        currentKeyIdx.set(nextIdx)
        prefs.edit().putInt("keyIdx_groq", nextIdx).apply()
        throw lastErr ?: TranslationException("Groq: Tất cả key và model đều thất bại hoặc bị rate limit", 429)
    }

    internal suspend fun doTranslate(
        apiKey: String,
        model: String,
        texts: List<String>,
        allowRetryWithoutJsonMode: Boolean = true,
        useMaxCompletionTokens: Boolean = true,
        mangaHistory: Pair<List<String>, List<String>>? = null
    ): List<String> {
        val isReasoningModel = model.contains("gpt-oss") || model.contains("deepseek") || model.contains("r1") || model.contains("qwen")
        // Token budget: reasoning models require headroom for chain-of-thought tokens before final answer
        val estimatedOutput = if (isReasoningModel) {
            (texts.sumOf { it.length } * 4 + 2048).coerceIn(2048, 4096)
        } else {
            (texts.sumOf { it.length } * 4 + 512).coerceIn(512, 2048)
        }

        val body = JSONObject().apply {
            put("model", model)
            put("messages", JSONArray().apply {
                put(JSONObject().apply { put("role", "system"); put("content", buildSystemPrompt()) })
                // Prepend VN conversation history (single or multi-region VN mode)
                if (vnHistory.isNotEmpty()) {
                    vnHistory.forEach { (orig, trans) ->
                        put(JSONObject().apply { put("role", "user");      put("content", buildUserPrompt(listOf(orig))) })
                        put(JSONObject().apply { put("role", "assistant"); put("content", JSONObject().apply { put("t", JSONArray(listOf(trans))) }.toString()) })
                    }
                } else {
                    // Manga page context: inject previous page snapshot as conversation turn
                    if (mangaHistory != null) {
                        put(JSONObject().apply { put("role", "user");      put("content", buildUserPrompt(mangaHistory.first)) })
                        put(JSONObject().apply { put("role", "assistant"); put("content", JSONObject().apply { put("t", org.json.JSONArray(mangaHistory.second)) }.toString()) })
                    }
                }
                put(JSONObject().apply { put("role", "user"); put("content", buildUserPrompt(texts)) })
            })
            put("temperature", prefs.getFloat("translate_temperature", 0.3f).toDouble())
            // Use modern max_completion_tokens (preferred by Groq and required by OpenAI gpt-oss models)
            val tokenKey = if (useMaxCompletionTokens) "max_completion_tokens" else "max_tokens"
            put(tokenKey, estimatedOutput)
            if (allowRetryWithoutJsonMode) {
                put("response_format", JSONObject().apply { put("type", "json_object") })
                // Thêm reasoning_format cho reasoning model để tránh lỗi 400 trên Groq khi dùng JSON mode
                if (isReasoningModel) {
                    put("reasoning_format", "hidden")
                }
            }
        }

        val safeKey = ApiKeySanitizer.sanitizeOrNull(apiKey)
            ?: throw TranslationException("Groq: API key chứa ký tự không hợp lệ", 401)
        val chatUrl = customChatEndpoint ?: ENDPOINT
        val request = Request.Builder()
            .url(chatUrl)
            .addHeader("Content-Type", "application/json")
            .addHeader("Authorization", "Bearer $safeKey")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()

        return llmHttpClient.executeCancellable(request) { response ->
            when (response.code) {
                200  -> {
                    val json = JSONObject(response.body?.string() ?: return@executeCancellable texts.map { "" })
                    val content = json.getJSONArray("choices")
                        .getJSONObject(0)
                        .getJSONObject("message")
                        .getString("content")
                    parseJsonResponse(content, texts.size)
                }
                401  -> throw TranslationException("Groq: API key không hợp lệ", 401)
                404  -> {
                    val errDetail = runCatching { response.body?.string() }.getOrNull() ?: ""
                    val rawMsg = runCatching { JSONObject(errDetail).getJSONObject("error").getString("message") }.getOrNull() ?: errDetail
                    val msg = ApiKeySanitizer.redactSecrets(rawMsg, listOf(safeKey), maxLength = 240)
                    throw TranslationException("Groq: Model '$model' không tồn tại hoặc endpoint không hợp lệ (404): $msg", 404)
                }
                400  -> {
                    val errDetail = runCatching { response.body?.string() }.getOrNull() ?: ""
                    val rawMsg = runCatching { JSONObject(errDetail).getJSONObject("error").getString("message") }.getOrNull() ?: errDetail
                    val lower = rawMsg.lowercase()
                    val isModelUnavailable = lower.contains("does not exist") ||
                        lower.contains("decommissioned") ||
                        lower.contains("not found") ||
                        lower.contains("access") ||
                        lower.contains("permission")

                    // Parameter error recovery: if request failed with 400 and it's not a missing model,
                    // retry cleanly without JSON mode / reasoning_format and adapt token parameter if needed
                    if (!isModelUnavailable && allowRetryWithoutJsonMode) {
                        val fallbackTokenParam = if (lower.contains("max_completion_tokens")) false else if (lower.contains("max_tokens")) true else useMaxCompletionTokens
                        return@executeCancellable doTranslate(
                            apiKey = apiKey,
                            model = model,
                            texts = texts,
                            allowRetryWithoutJsonMode = false,
                            useMaxCompletionTokens = fallbackTokenParam,
                            mangaHistory = mangaHistory
                        )
                    }
                    val msg = ApiKeySanitizer.redactSecrets(rawMsg, listOf(safeKey), maxLength = 240)
                    throw TranslationException("Groq: Model '$model' không hợp lệ hoặc đã decommissioned (400): $msg", 400)
                }
                429  -> {
                    val errDetail = runCatching { response.body?.string() }.getOrNull() ?: ""
                    val rawMsg = runCatching { JSONObject(errDetail).getJSONObject("error").getString("message") }.getOrNull() ?: "Vượt giới hạn request (429)"
                    val msg = ApiKeySanitizer.redactSecrets(rawMsg, listOf(safeKey), maxLength = 240)
                    // Tự động chờ và thử lại 1 lần nếu Groq chỉ bắt đợi ngắn (1-3s do TPM burst)
                    val retrySec = response.header("retry-after")?.toLongOrNull()
                        ?: Regex("""in (\d+(?:\.\d+)?)s""").find(rawMsg)?.groupValues?.get(1)?.toDoubleOrNull()?.toLong()
                    if (retrySec != null && retrySec in 1..3) {
                        val retryResult = try {
                            kotlinx.coroutines.delay((retrySec * 1000L) + 500L)
                            llmHttpClient.executeCancellable(request) { retryResp ->
                                if (retryResp.code == 200) {
                                    val json = JSONObject(retryResp.body?.string() ?: return@executeCancellable texts.map { "" })
                                    val content = json.getJSONArray("choices")
                                        .getJSONObject(0)
                                        .getJSONObject("message")
                                        .getString("content")
                                    parseJsonResponse(content, texts.size)
                                } else {
                                    null
                                }
                            }
                        } catch (ex: Exception) {
                            ex.rethrowIfCancellation()
                            null
                        }
                        if (retryResult != null) return@executeCancellable retryResult
                    }
                    throw TranslationException("Groq: $msg", 429)
                }
                else -> {
                    val errDetail = ApiKeySanitizer.redactSecrets(
                        runCatching { response.body?.string() }.getOrNull() ?: "",
                        listOf(safeKey),
                        maxLength = 240
                    )
                    throw TranslationException("Groq API lỗi (${response.code}): $errDetail", response.code)
                }
            }
        }
    }

    private fun buildSystemPrompt(): String =
        TranslationPrompts.buildSystemPrompt(
            source = sourceLanguage,
            target = targetLanguage,
            relationship = characterRelationship,
            thinkingMode = prefs.getBoolean("thinking_mode", false),
            requireJsonObject = true,
            bubbleDistinction = bubbleDistinctionEnabled,
            innerPronouns = innerThoughtPronouns
        )

    private fun buildUserPrompt(texts: List<String>): String =
        TranslationPrompts.buildUserPrompt(
            texts = texts,
            target = targetLanguage,
            relationship = characterRelationship,
            innerPronouns = innerThoughtPronouns,
            jsonObjectWrapper = true,
            bubbleDistinction = bubbleDistinctionEnabled
        )

    private fun parseJsonResponse(content: String, count: Int): List<String> =
        TranslationPrompts.parseJsonResponse(content, count)
}
