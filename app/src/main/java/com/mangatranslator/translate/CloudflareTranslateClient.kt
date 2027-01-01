package com.mangatranslator.translate

import android.content.SharedPreferences

/**
 * Cloudflare Workers AI translation client (OpenAI-compatible endpoint).
 * Endpoint: https://api.cloudflare.com/client/v4/accounts/{ACCOUNT_ID}/ai/v1/chat/completions
 *
 * Credentials:
 * - API Token(s) stored in multi-key list, paired with `cf_account_id` in SharedPreferences, OR
 * - Combined format `ACCOUNT_ID:API_TOKEN` per key entry for multi-account rotation.
 *
 * Optimal translation models:
 * - Primary (Speed / Balanced): @cf/google/gemma-4-26b-a4b-it (4B active MoE, 128K ctx, strong JP/CN/EN->VN)
 * - Quality / CJK Specialist:  @cf/qwen/qwen3-30b-a3b-fp8 (3B active MoE, top-tier CJK & Vietnamese)
 * - Fallbacks:                 @cf/meta/llama-3.3-70b-instruct-fp8-fast, @cf/mistralai/mistral-small-3.1-24b-instruct
 */
open class CloudflareTranslateClient(
    initialKeys: List<String>,
    prefs: SharedPreferences
) : OpenAiCompatTranslateClient(initialKeys, prefs) {

    companion object {
        const val PREF_ACCOUNT_ID = "cf_account_id"
        const val PREF_ENDPOINT   = "cf_endpoint"
        const val PREF_MODEL      = "cf_model"

        const val MODEL_GEMMA4    = "@cf/google/gemma-4-26b-a4b-it"
        const val MODEL_QWEN3     = "@cf/qwen/qwen3-30b-a3b-fp8"
        const val MODEL_LLAMA33   = "@cf/meta/llama-3.3-70b-instruct-fp8-fast"
        const val MODEL_MISTRAL   = "@cf/mistralai/mistral-small-3.1-24b-instruct"
        const val MODEL_LLAMA4    = "@cf/meta/llama-4-scout-17b-16e-instruct"

        const val MODEL_SPEED     = MODEL_GEMMA4
        const val MODEL_QUALITY   = MODEL_QWEN3

        val SUGGESTED_MODELS = listOf(
            MODEL_GEMMA4,
            MODEL_QWEN3,
            MODEL_LLAMA33,
            MODEL_MISTRAL,
            MODEL_LLAMA4
        )

        fun buildEndpoint(accountId: String): String =
            "https://api.cloudflare.com/client/v4/accounts/${accountId.trim()}/ai/v1/chat/completions"

        fun parseAccountAndToken(rawKey: String, fallbackAccountId: String?): Pair<String, String> {
            val trimmed = rawKey.trim()
            val sep = trimmed.indexOf(':')
            if (sep > 0 && sep < trimmed.length - 1) {
                return trimmed.substring(0, sep).trim() to trimmed.substring(sep + 1).trim()
            }
            return (fallbackAccountId?.trim().orEmpty()) to trimmed
        }
    }

    override val providerName: String = "Cloudflare AI"
    override val keyIdxPrefKey: String = "keyIdx_cloudflare"
    override val modelPrefKey: String = PREF_MODEL
    override val defaultSpeedModel: String = MODEL_SPEED
    override val defaultQualityModel: String = MODEL_QUALITY
    override val fallbackModels: List<String> = listOf(
        MODEL_GEMMA4,
        MODEL_QWEN3,
        MODEL_LLAMA33,
        MODEL_MISTRAL
    )

    var accountId: String
        get() = prefs.getString(PREF_ACCOUNT_ID, "")?.trim().orEmpty()
        set(value) {
            prefs.edit().putString(PREF_ACCOUNT_ID, value.trim()).apply()
        }

    override fun hasKey(): Boolean {
        val hasCustomEndpoint = !customEndpoint.isNullOrBlank() ||
            !prefs.getString(PREF_ENDPOINT, null).isNullOrBlank()
        val hasGlobalAcct = accountId.isNotBlank()
        return apiKeys.any { key ->
            key.isNotBlank() && (hasCustomEndpoint || hasGlobalAcct || parseAccountAndToken(key, null).first.isNotBlank())
        }
    }

    override fun resolveChatEndpoint(rawKey: String): String {
        customEndpoint?.takeIf { it.isNotBlank() }?.let { return it }
        prefs.getString(PREF_ENDPOINT, null)?.takeIf { it.isNotBlank() }?.let {
            return requireHttpsPrefEndpoint(it)
        }
        val (acct, _) = parseAccountAndToken(rawKey, accountId)
        if (acct.isBlank()) {
            throw TranslationException(
                "Cloudflare AI: Chưa cài Account ID (nhập Account ID hoặc dùng dạng accountId:apiToken)",
                401
            )
        }
        return buildEndpoint(acct)
    }

    override fun resolveModelsEndpoint(rawKey: String): String? =
        customModelsUrl?.takeIf { it.isNotBlank() }

    override fun extractBearerToken(rawKey: String): String =
        parseAccountAndToken(rawKey, accountId).second

    override fun sanitizeModel(model: String?, defaultModel: String): String {
        if (model.isNullOrBlank()) return defaultModel
        val trimmed = model.trim()
        if (trimmed == "@cf/google/gemma-3-12b-it") return MODEL_GEMMA4
        return trimmed
    }
}
