package com.mangatranslator.translate

import android.content.SharedPreferences

/**
 * NVIDIA NIM translation client (OpenAI-compatible API).
 * Default endpoint: https://integrate.api.nvidia.com/v1/chat/completions
 *
 * Optimal translation models:
 * - Primary (Speed / Balanced): google/gemma-4-31b-it (strong JP/CN/EN->VN naturalness & low latency)
 * - Quality / CJK Specialist:  qwen/qwen3.5-122b-a10b (122B MoE with 10B active, top-tier CJK/VN)
 * - Fallbacks:                 deepseek-ai/deepseek-v3.2, meta/llama-3.3-70b-instruct
 */
open class NvidiaNimTranslateClient(
    initialKeys: List<String>,
    prefs: SharedPreferences
) : OpenAiCompatTranslateClient(initialKeys, prefs) {

    companion object {
        const val DEFAULT_ENDPOINT   = "https://integrate.api.nvidia.com/v1/chat/completions"
        const val DEFAULT_MODELS_URL = "https://integrate.api.nvidia.com/v1/models"
        const val PREF_ENDPOINT      = "nvidia_endpoint"
        const val PREF_MODELS_URL    = "nvidia_models_url"
        const val PREF_MODEL         = "nvidia_model"

        const val MODEL_GEMMA4       = "google/gemma-4-31b-it"
        const val MODEL_QWEN35       = "qwen/qwen3.5-122b-a10b"
        const val MODEL_DEEPSEEK     = "deepseek-ai/deepseek-v3.2"
        const val MODEL_LLAMA33      = "meta/llama-3.3-70b-instruct"
        const val MODEL_QWEN35_MAX   = "qwen/qwen3.5-397b-a17b"

        const val MODEL_SPEED        = MODEL_GEMMA4
        const val MODEL_QUALITY      = MODEL_QWEN35

        val SUGGESTED_MODELS = listOf(
            MODEL_GEMMA4,
            MODEL_QWEN35,
            MODEL_DEEPSEEK,
            MODEL_LLAMA33,
            MODEL_QWEN35_MAX
        )
    }

    override val providerName: String = "NVIDIA NIM"
    override val keyIdxPrefKey: String = "keyIdx_nvidia"
    override val modelPrefKey: String = PREF_MODEL
    override val defaultSpeedModel: String = MODEL_SPEED
    override val defaultQualityModel: String = MODEL_QUALITY
    override val fallbackModels: List<String> = listOf(
        MODEL_GEMMA4,
        MODEL_QWEN35,
        MODEL_DEEPSEEK,
        MODEL_LLAMA33
    )

    override fun resolveChatEndpoint(rawKey: String): String =
        customEndpoint
            ?: prefs.getString(PREF_ENDPOINT, null)?.takeIf { it.isNotBlank() }?.let { requireHttpsPrefEndpoint(it) }
            ?: DEFAULT_ENDPOINT

    override fun resolveModelsEndpoint(rawKey: String): String =
        customModelsUrl
            ?: prefs.getString(PREF_MODELS_URL, null)?.takeIf { it.isNotBlank() }?.let { requireHttpsPrefEndpoint(it) }
            ?: DEFAULT_MODELS_URL
}
