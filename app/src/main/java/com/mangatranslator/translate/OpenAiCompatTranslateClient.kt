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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

/**
 * Base client for OpenAI-compatible translation providers (Cloudflare Workers AI, NVIDIA NIM).
 * Centralizes key rotation, model fallback, HTTP 400/404/5xx recovery, and prompt/JSON handling.
 */
abstract class OpenAiCompatTranslateClient(
    initialKeys: List<String>,
    protected val prefs: SharedPreferences
) {
    private val keysLock = Any()
    @Volatile
    protected var apiKeys: List<String> = initialKeys.mapNotNull { ApiKeySanitizer.sanitizeOrNull(it) }.distinct()

    internal var customEndpoint: String? = null
    internal var customModelsUrl: String? = null

    protected abstract val providerName: String
    protected abstract val keyIdxPrefKey: String
    protected abstract val modelPrefKey: String
    abstract val defaultSpeedModel: String
    abstract val defaultQualityModel: String
    protected abstract val fallbackModels: List<String>

    protected abstract fun resolveChatEndpoint(rawKey: String): String
    protected abstract fun resolveModelsEndpoint(rawKey: String): String?
    protected open fun extractBearerToken(rawKey: String): String = rawKey

    /** Reject non-HTTPS or malformed endpoints loaded from SharedPreferences so bearer tokens cannot leak over HTTP. */
    protected fun requireHttpsPrefEndpoint(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        val parsed = trimmed.toHttpUrlOrNull()
            ?: throw TranslationException("$providerName: Endpoint không hợp lệ", 400)
        if (!parsed.isHttps || parsed.host.isBlank()) {
            throw TranslationException("$providerName: Endpoint phải sử dụng HTTPS", 400)
        }
        return parsed.toString()
    }
    protected open fun sanitizeModel(model: String?, defaultModel: String): String =
        model?.trim()?.takeIf { it.isNotBlank() } ?: defaultModel

    protected open fun supportsChatTemplateThinkingFlag(model: String): Boolean {
        val lower = model.lowercase()
        return lower.contains("gemma-4") ||
            lower.contains("qwen3") ||
            lower.contains("deepseek-v3") ||
            lower.contains("deepseek-r1")
    }

    protected val currentKeyIdx: AtomicInteger by lazy {
        AtomicInteger(prefs.getInt(keyIdxPrefKey, 0))
    }

    internal var currentKeyIndex: Int
        get() = currentKeyIdx.get()
        set(v) { currentKeyIdx.set(v) }

    val preferQuality: Boolean
        get() = prefs.getBoolean("prefer_quality_model", false)

    val activeModel: String
        get() {
            val raw = prefs.getString(modelPrefKey, null)
            val defaultTarget = if (preferQuality) defaultQualityModel else defaultSpeedModel
            val sanitized = sanitizeModel(raw, defaultTarget)
            if (raw != null && raw != sanitized) {
                prefs.edit().putString(modelPrefKey, sanitized).apply()
            }
            return sanitized
        }

    fun setModel(model: String) {
        if (model.isNotBlank()) {
            val defaultTarget = if (preferQuality) defaultQualityModel else defaultSpeedModel
            prefs.edit().putString(modelPrefKey, sanitizeModel(model, defaultTarget)).apply()
        }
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

    suspend fun testKey(key: String): Result<String> = withContext(Dispatchers.IO) {
        val trimmed = ApiKeySanitizer.sanitizeOrNull(key)
            ?: return@withContext Result.failure(Exception("API key trống hoặc chứa ký tự không hợp lệ"))
        suspendRunCatching {
            val modelsEndpoint = resolveModelsEndpoint(trimmed)
            if (modelsEndpoint == null) {
                return@suspendRunCatching testKeyWithCompletion(trimmed)
            }
            val token = extractBearerToken(trimmed)
            val request = Request.Builder()
                .url(modelsEndpoint)
                .addHeader("Authorization", "Bearer $token")
                .get()
                .build()
            llmHttpClient.executeCancellable(request) { response ->
                when (response.code) {
                    200 -> {
                        ApiKeyUsageTracker.clearKeyStatus(trimmed)
                        ApiKeyUsageTracker.clearErrors(prefs, trimmed)
                        "$providerName key hợp lệ ✓ ($activeModel)"
                    }
                    401, 403 -> error("Key không hợp lệ (${response.code})")
                    429 -> "Key hợp lệ (đang bị rate limit — 429)"
                    404, 405 -> testKeyWithCompletion(trimmed)
                    else -> error("Lỗi ${response.code}")
                }
            }
        }
    }

    private fun testKeyWithCompletion(rawKey: String): String {
        val safeKey = ApiKeySanitizer.sanitizeOrNull(rawKey)
            ?: error("API key chứa ký tự không hợp lệ")
        val chatUrl = resolveChatEndpoint(safeKey)
        val token = extractBearerToken(safeKey)
        val model = activeModel
        val testBody = JSONObject().apply {
            put("model", model)
            put("messages", JSONArray().apply {
                put(JSONObject().apply { put("role", "user"); put("content", "ping") })
            })
            put("max_tokens", 16)
            if (supportsChatTemplateThinkingFlag(model)) {
                put("chat_template_kwargs", JSONObject().apply { put("enable_thinking", false) })
            }
        }
        val request = Request.Builder()
            .url(chatUrl)
            .addHeader("Content-Type", "application/json")
            .addHeader("Authorization", "Bearer $token")
            .post(testBody.toString().toRequestBody("application/json".toMediaType()))
            .build()
        llmHttpClient.newCall(request).execute().use { resp ->
            return when (resp.code) {
                200 -> {
                    ApiKeyUsageTracker.clearKeyStatus(safeKey)
                    ApiKeyUsageTracker.clearErrors(prefs, safeKey)
                    "$providerName key hợp lệ ✓ ($model)"
                }
                401, 403 -> error("Key không hợp lệ (${resp.code})")
                429 -> "Key hợp lệ (đang bị rate limit — 429)"
                else -> {
                    val detail = runCatching { resp.body?.string() }.getOrNull().orEmpty()
                    val msg = ApiKeySanitizer.redactSecrets(
                        extractErrorMessage(detail) ?: detail,
                        knownKeys = listOf(safeKey, token),
                        maxLength = 160
                    )
                    error(if (msg.isNotBlank()) "Lỗi ${resp.code}: $msg" else "Lỗi ${resp.code}")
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

    private fun isModelOrServerError(httpCode: Int): Boolean =
        httpCode == 400 || httpCode == 404 || httpCode == 500 || httpCode == 502 || httpCode == 503

    open suspend fun translateBatch(
        texts: List<String>,
        mangaHistory: Pair<List<String>, List<String>>? = null
    ): List<String> = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext emptyList()
        val validKeys = apiKeys.mapNotNull { ApiKeySanitizer.sanitizeOrNull(it) }.distinct()
        if (validKeys.isEmpty()) throw TranslationException("Chưa cài $providerName API key", 401)

        val defaultPreferred = if (preferQuality) defaultQualityModel else defaultSpeedModel
        val secondaryPreferred = if (preferQuality) defaultSpeedModel else defaultQualityModel
        val models = linkedSetOf<String>().apply {
            add(activeModel)
            add(defaultPreferred)
            add(secondaryPreferred)
            addAll(fallbackModels)
        }.filter { it.isNotBlank() }

        var lastErr: TranslationException? = null

        for (modelIdx in models.indices) {
            val model = models[modelIdx]
            val isLastModel = (modelIdx == models.size - 1)
            val candidates = ApiKeyUsageTracker.getCandidateKeys(validKeys, currentKeyIdx.get(), model = model)
            for (attempt in candidates.indices) {
                val candidate = candidates[attempt]
                val keyIdx = candidate.originalIndex
                val key = candidate.key
                try {
                    val result = doTranslate(key, model, texts, mangaHistory = mangaHistory)
                    if (result.any { it.isNotBlank() }) {
                        val nextIdx = (keyIdx + 1) % validKeys.size
                        currentKeyIdx.set(nextIdx)
                        prefs.edit().putInt(keyIdxPrefKey, nextIdx).apply()
                        ApiKeyUsageTracker.recordSuccess(prefs, key, model = model)
                        return@withContext result
                    } else {
                        if (!isLastModel) break
                        ApiKeyUsageTracker.recordFailure(prefs, key, ErrorCode.TRANSLATION_FAILED.code, model = model)
                        if (attempt < candidates.size - 1) continue
                        return@withContext result
                    }
                } catch (e: TranslationException) {
                    lastErr = e
                    if (isModelOrServerError(e.httpCode)) {
                        if (e.httpCode == 503 && isLastModel) {
                            kotlinx.coroutines.delay(1000)
                            try {
                                val retryRes = doTranslate(key, model, texts, mangaHistory = mangaHistory)
                                if (retryRes.any { it.isNotBlank() }) {
                                    val nextIdx = (keyIdx + 1) % validKeys.size
                                    currentKeyIdx.set(nextIdx)
                                    prefs.edit().putInt(keyIdxPrefKey, nextIdx).apply()
                                    ApiKeyUsageTracker.recordSuccess(prefs, key, model = model)
                                    return@withContext retryRes
                                }
                            } catch (retryEx: Exception) {
                                retryEx.rethrowIfCancellation()
                                if (retryEx is TranslationException) lastErr = retryEx
                            }
                        }
                        break
                    }
                    ApiKeyUsageTracker.recordFailure(prefs, key, ErrorCode.fromHttpCode(e.httpCode, e.message).code, model = model)
                    if (attempt < candidates.size - 1) continue
                    if (e.httpCode == 429) break
                    val nextIdx = (keyIdx + 1) % validKeys.size
                    currentKeyIdx.set(nextIdx)
                    prefs.edit().putInt(keyIdxPrefKey, nextIdx).apply()
                    throw e
                } catch (e: Exception) {
                    e.rethrowIfCancellation()
                    ApiKeyUsageTracker.recordFailure(prefs, key, ErrorCode.fromThrowable(e).code, model = model)
                    if (attempt < candidates.size - 1) continue
                    val nextIdx = (keyIdx + 1) % validKeys.size
                    currentKeyIdx.set(nextIdx)
                    prefs.edit().putInt(keyIdxPrefKey, nextIdx).apply()
                    throw e
                }
            }
        }
        val nextIdx = (currentKeyIdx.get() + 1) % validKeys.size
        currentKeyIdx.set(nextIdx)
        prefs.edit().putInt(keyIdxPrefKey, nextIdx).apply()
        throw lastErr ?: TranslationException("$providerName: Tất cả key đều bị rate limit", 429)
    }

    internal suspend fun doTranslate(
        apiKey: String,
        model: String,
        texts: List<String>,
        allowOptionalFlags: Boolean = true,
        mangaHistory: Pair<List<String>, List<String>>? = null
    ): List<String> {
        val safeKey = ApiKeySanitizer.sanitizeOrNull(apiKey)
            ?: throw TranslationException("$providerName: API key chứa ký tự không hợp lệ", 401)
        val chatUrl = resolveChatEndpoint(safeKey)
        val token = extractBearerToken(safeKey)
        val thinkingEnabled = prefs.getBoolean("thinking_mode", false)
        val hasThinkingFlag = supportsChatTemplateThinkingFlag(model)
        val maxTokens = if (thinkingEnabled && hasThinkingFlag) {
            (texts.sumOf { it.length } * 4 + 2048).coerceIn(2048, 4096)
        } else {
            (texts.sumOf { it.length } * 4 + 1024).coerceIn(1024, 4096)
        }

        val body = JSONObject().apply {
            put("model", model)
            put("messages", JSONArray().apply {
                put(JSONObject().apply { put("role", "system"); put("content", buildSystemPrompt()) })
                if (vnHistory.isNotEmpty()) {
                    vnHistory.forEach { (orig, trans) ->
                        put(JSONObject().apply { put("role", "user"); put("content", buildUserPrompt(listOf(orig))) })
                        put(JSONObject().apply {
                            put("role", "assistant")
                            put("content", JSONObject().apply { put("t", JSONArray(listOf(trans))) }.toString())
                        })
                    }
                } else {
                    if (mangaHistory != null) {
                        put(JSONObject().apply { put("role", "user"); put("content", buildUserPrompt(mangaHistory.first)) })
                        put(JSONObject().apply {
                            put("role", "assistant")
                            put("content", JSONObject().apply { put("t", JSONArray(mangaHistory.second)) }.toString())
                        })
                    }
                }
                put(JSONObject().apply { put("role", "user"); put("content", buildUserPrompt(texts)) })
            })
            put("temperature", prefs.getFloat("translate_temperature", 0.3f).toDouble())
            put("max_tokens", maxTokens)
            if (allowOptionalFlags) {
                put("response_format", JSONObject().apply { put("type", "json_object") })
                if (hasThinkingFlag) {
                    put("chat_template_kwargs", JSONObject().apply {
                        put("enable_thinking", thinkingEnabled)
                    })
                }
            }
        }

        val request = Request.Builder()
            .url(chatUrl)
            .addHeader("Content-Type", "application/json")
            .addHeader("Authorization", "Bearer $token")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()

        return llmHttpClient.executeCancellable(request) { response ->
            when (response.code) {
                200 -> {
                    val rawBody = response.body?.string() ?: return@executeCancellable texts.map { "" }
                    val msgObj = JSONObject(rawBody).getJSONArray("choices")
                        .getJSONObject(0)
                        .getJSONObject("message")
                    val content = msgObj.optString("content", "")
                    parseJsonResponse(stripThinkingTags(content), texts.size)
                }
                401, 403 -> throw TranslationException("$providerName: API key không hợp lệ", response.code)
                400 -> {
                    val errDetail = runCatching { response.body?.string() }.getOrNull().orEmpty()
                    val rawMsg = extractErrorMessage(errDetail) ?: errDetail
                    val lower = rawMsg.lowercase()
                    val isModelUnavailable = lower.contains("does not exist") ||
                        lower.contains("not found") ||
                        lower.contains("decommissioned") ||
                        lower.contains("deprecated") ||
                        lower.contains("access") ||
                        lower.contains("permission") ||
                        lower.contains("no such model")
                    // Retry without response_format / chat_template_kwargs if the endpoint rejected optional params
                    if (!isModelUnavailable && allowOptionalFlags) {
                        return@executeCancellable doTranslate(apiKey, model, texts, allowOptionalFlags = false, mangaHistory = mangaHistory)
                    }
                    val safeMsg = ApiKeySanitizer.redactSecrets(rawMsg, listOf(safeKey, token), maxLength = 240)
                    throw TranslationException("$providerName: Model '$model' lỗi (400): $safeMsg", 400)
                }
                429 -> throw TranslationException("$providerName: Vượt giới hạn request (rate limit)", 429)
                else -> {
                    val errDetail = runCatching { response.body?.string() }.getOrNull().orEmpty()
                    val msg = extractErrorMessage(errDetail)?.let {
                        ApiKeySanitizer.redactSecrets(it, listOf(safeKey, token), maxLength = 240)
                    }
                    val suffix = if (!msg.isNullOrBlank()) ": $msg" else ""
                    throw TranslationException("$providerName API lỗi (${response.code})$suffix", response.code)
                }
            }
        }
    }

    private fun extractErrorMessage(errBody: String): String? {
        if (errBody.isBlank()) return null
        return runCatching {
            val obj = JSONObject(errBody)
            when {
                obj.has("error") -> obj.optJSONObject("error")?.optString("message")
                    ?.takeIf { it.isNotBlank() } ?: obj.optString("error").takeIf { it.isNotBlank() }
                obj.has("errors") -> obj.optJSONArray("errors")?.optJSONObject(0)?.optString("message")
                    ?.takeIf { it.isNotBlank() }
                obj.has("detail") -> obj.optString("detail").takeIf { it.isNotBlank() }
                obj.has("message") -> obj.optString("message").takeIf { it.isNotBlank() }
                else -> null
            }
        }.getOrNull()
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

    internal fun stripThinkingTags(content: String): String =
        TranslationPrompts.stripThinkingTags(content)

    private fun parseJsonResponse(content: String, count: Int): List<String> =
        TranslationPrompts.parseJsonResponse(content, count)
}
