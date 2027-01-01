package com.mangatranslator.service

import android.content.Context
import android.util.Log
import android.view.Gravity
import android.widget.Toast
import com.mangatranslator.bubble.MangaVisionDetector
import com.mangatranslator.ocr.HayaiOcrEngine
import com.mangatranslator.ocr.OcrRouter
import com.mangatranslator.ocr.PaddleOcrEngine
import com.mangatranslator.ocr.SourceLanguage
import com.mangatranslator.translate.*
import com.mangatranslator.util.ApiKeyUsageTracker
import com.mangatranslator.util.BertOcrCorrector
import com.mangatranslator.util.UiStrings
import com.mangatranslator.util.loadGeminiKeys
import com.mangatranslator.util.loadGroqKeys

import com.mangatranslator.util.loadCloudflareKeys
import com.mangatranslator.util.loadNvidiaKeys
import com.mangatranslator.translate.CloudflareTranslateClient
import com.mangatranslator.translate.NvidiaNimTranslateClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Extension functions for OverlayService initialization and settings loading.
 */

private fun sourceLanguageFromPref(code: String?): SourceLanguage = when (code) {
    "EN" -> SourceLanguage.ENGLISH
    "CN" -> SourceLanguage.CHINESE
    "KR" -> SourceLanguage.KOREAN
    else -> SourceLanguage.JAPANESE
}

internal fun OverlayService.initializePipelineExt() {

    Log.i("MangaTranslator", "initializePipeline: start")

    Log.i("MangaTranslator", "initializePipeline: creating ScreenCaptureService")
    val projection = mediaProjection
        ?: throw IllegalStateException("MediaProjection is null")
    screenCaptureService = ScreenCaptureService(
        mediaProjection = projection,
        displayMetrics = displayMetrics,
        windowManager = windowManager,
        onProjectionStopped = {
            Log.w("MangaTranslator", "MediaProjection stopped by system — shutting down OverlayService")
            tapHandler.post {
                showErrorCode(com.mangatranslator.model.ErrorCode.PROJECTION_STOPPED.code)
                stopSelf()
            }
        }
    )

    Log.i("MangaTranslator", "initializePipeline: loading MangaVisionDetector (Panel+Bubble)")
    mangaVisionDetector = try {
        MangaVisionDetector(this)
    } catch (e: Exception) {
        Log.e("MangaTranslator", "MangaVisionDetector load failed", e)
        throw RuntimeException("MangaVisionDetector: ${e.message}", e)
    }
    // Lazy ONNX sessions — models are only loaded when the user enables inpaint in Settings.
    bubbleInpaintPipeline = com.mangatranslator.inpaint.BubbleInpaintPipeline(this)

    Log.i("MangaTranslator", "initializePipeline: loading Hayai OCR v2.7 (INT8)")
    hayaiOcrEngine = try {
        HayaiOcrEngine(this)
    } catch (e: Exception) {
        Log.e("MangaTranslator", "OCR load failed", e)
        throw RuntimeException("OCR: ${e.message}", e)
    }

    Log.i("MangaTranslator", "initializePipeline: init PaddleOCR (PP-OCRv5)")
    val prefs = getSharedPreferences(OverlayService.PREFS_NAME, Context.MODE_PRIVATE)
    ApiKeyUsageTracker.migrateLegacyStats(prefs)
    val langStr = prefs.getString("source_language", "JP")
    val initialSrcLang = sourceLanguageFromPref(langStr)
    paddleOcrEngine = try {
        PaddleOcrEngine(this)
    } catch (e: Exception) {
        Log.e("MangaTranslator", "PaddleOCR load failed", e)
        throw RuntimeException("PaddleOCR: ${e.message}", e)
    }
    val initialOcrBackend = com.mangatranslator.ocr.OcrBackend.fromPref(
        prefs.getString("ocr_backend", "ONNX")
    )
    charspotOcrEngine = com.mangatranslator.ocr.CharspotOcrEngine(this)
    ocrRouter = OcrRouter(hayaiOcrEngine, paddleOcrEngine, charspotOcrEngine, initialSrcLang, initialOcrBackend)
    BertOcrCorrector.init(this)
    Log.i("MangaTranslator", "initializePipeline: models loaded OK")

    // Translation engines
    geminiClient     = GeminiTranslateClient(loadGeminiKeys(prefs).toMutableList(), prefs)
    groqClient       = GroqTranslateClient(loadGroqKeys(prefs).toMutableList(), prefs)
    cloudflareClient = CloudflareTranslateClient(loadCloudflareKeys(prefs).toMutableList(), prefs)
    nvidiaNimClient  = NvidiaNimTranslateClient(loadNvidiaKeys(prefs).toMutableList(), prefs)
    googleClient = GoogleTranslateClient()
    googleClient.forceOffline = prefs.getBoolean("google_force_offline", false)
    localGemmaClient = LocalGemmaTranslateClient(this, prefs)

    translationRouter = TranslationRouter(
        geminiClient, groqClient,
        cloudflareClient, nvidiaNimClient,
        googleClient, prefs, localGemmaClient
    )

    useCache = prefs.getBoolean("use_cache", true)
    translationRouter.useCache = useCache

    translationRouter.onEngineSwitch = { newEngine ->
        serviceScope.launch(Dispatchers.Main) {
            val msg = when (newEngine) {
                TranslationEngine.GEMINI       -> UiStrings.switchedTo("Gemini")
                TranslationEngine.GROQ         -> UiStrings.switchedTo("Groq")
                TranslationEngine.CLOUDFLARE   -> UiStrings.switchedTo("Cloudflare Workers AI")
                TranslationEngine.NVIDIA_NIM   -> UiStrings.switchedTo("NVIDIA NIM")
                TranslationEngine.GOOGLE       -> UiStrings.switchedTo("Google Translate")
                TranslationEngine.LOCAL_GEMMA4 -> UiStrings.switchedTo("Gemma 4 Offline")
            }
            Toast.makeText(this@initializePipelineExt, msg, Toast.LENGTH_LONG).show()
            getSharedPreferences(OverlayService.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putString("translation_engine", newEngine.name).apply()
        }
    }

    // Thông báo khi AI engine thất bại → Google đang được dùng thay thế.
    // Throttle 30s để tránh spam toast mỗi bubble.
    translationRouter.onAiError = { errCode ->
        val now = System.currentTimeMillis()
        if (now - lastAiErrorToastMs > 30_000L) {
            lastAiErrorToastMs = now
            serviceScope.launch(Dispatchers.Main) {
                showErrorCode(errCode)
            }
        }
    }

    // Fan translation
    fanTranslationManager = FanTranslationManager(this)

    // Load saved settings
    loadSettings()
}

internal fun OverlayService.loadSettingsExt() {

    val prefs = getSharedPreferences(OverlayService.PREFS_NAME, Context.MODE_PRIVATE)
    UiStrings.isEnglish = prefs.getString("ui_language", "VI") == "EN"

    // Source language
    val langStr = prefs.getString("source_language", "JP")
    val srcLang = sourceLanguageFromPref(langStr)
    ocrRouter.selectedLanguage = srcLang
    ocrRouter.backend = com.mangatranslator.ocr.OcrBackend.fromPref(prefs.getString("ocr_backend", "ONNX"))
    ocrRouter.releaseInactiveSessions()
    translationRouter.setSourceLanguage(srcLang)

    // Translation engine
    val engineStr = prefs.getString("translation_engine", "GEMINI") ?: "GEMINI"
    translationRouter.activeEngine = when (engineStr) {
        "GROQ"         -> TranslationEngine.GROQ
        "CLOUDFLARE"   -> TranslationEngine.CLOUDFLARE
        "NVIDIA_NIM"   -> TranslationEngine.NVIDIA_NIM
        "GOOGLE"       -> TranslationEngine.GOOGLE
        "LOCAL_GEMMA4" -> TranslationEngine.LOCAL_GEMMA4
        else           -> TranslationEngine.GEMINI
    }
    if (translationRouter.activeEngine == TranslationEngine.LOCAL_GEMMA4 && isLocalGemmaInitialized && localGemmaClient.hasModel()) {
        serviceScope.launch(Dispatchers.IO) { runCatching { localGemmaClient.warmup() } }
    }

    val rel = prefs.getString("character_relationship", "") ?: ""
    translationRouter.setCharacterRelationship(rel)

    val innerThoughts = prefs.getString("inner_thought_pronouns", "") ?: ""
    translationRouter.setInnerThoughtPronouns(innerThoughts)

    val bubbleDistinction = prefs.getBoolean("bubble_distinction_enabled", true)
    translationRouter.setBubbleDistinctionEnabled(bubbleDistinction)
    bubbleOverlayRenderer.setBubbleDistinctionEnabled(bubbleDistinction)

    detectZoneEnabled      = prefs.getBoolean("detect_zone", false)
    detectZoneTopRatio    = prefs.getFloat("detect_zone_top", 0.0f)
    detectZoneBottomRatio = prefs.getFloat("detect_zone_bot", 1.0f)
    // NOTE: showDetectZoneBorder() must run on UI thread — called after initializePipeline()

    vnTextColor = when (prefs.getString("vn_text_color", "WHITE")) {
        "BLACK"         -> VnTextColor.BLACK
        "WHITE_OUTLINE" -> VnTextColor.WHITE_OUTLINE
        "BLACK_OUTLINE" -> VnTextColor.BLACK_OUTLINE
        else            -> VnTextColor.WHITE
    }
    vnFontSizeOverride   = prefs.getFloat("vn_font_size", 0f)
    vnTextAlign          = when (prefs.getString("vn_text_align", "CENTER")) {
        "LEFT"  -> Gravity.START
        "RIGHT" -> Gravity.END
        else    -> Gravity.CENTER_HORIZONTAL
    }
    vnRealtimeEnabled    = prefs.getBoolean("vn_realtime", false)
    vnRealtimeIntervalMs = prefs.getLong("vn_realtime_interval", 1000L)
    vnEnFusion           = prefs.getBoolean("vn_en_fusion", true)
    vnAutoRetranslate    = prefs.getBoolean("vn_auto_retranslate", false)

    for (type in com.mangatranslator.bubble.BubbleType.values()) {
        // OUT shares the exact same font/style/size configuration as NARRATIVE ("Suy nghĩ")
        val canonicalType = if (type == com.mangatranslator.bubble.BubbleType.OUT) {
            com.mangatranslator.bubble.BubbleType.NARRATIVE
        } else {
            type
        }
        val fontKey  = "bubble_font_${canonicalType.name.lowercase()}"
        val styleKey = "bubble_font_style_${canonicalType.name.lowercase()}"
        val legacySizeKey = legacyBubbleFontSizePrefsKey(canonicalType)
        val rawFontName = prefs.getString(fontKey, null)
            ?: prefs.getString("bubble_font_${type.name.lowercase()}", null)
            ?: prefs.getString("bubble_font", null)
        val fontName = fontManager.resolveFontKey(rawFontName)
        bubbleOverlayRenderer.setBubbleFontBase(type, typefaceFromName(fontName))
        bubbleOverlayRenderer.setBubbleFontStyle(type, prefs.getInt(styleKey,
            prefs.getInt("bubble_font_style_${type.name.lowercase()}",
                prefs.getInt("bubble_font_style", android.graphics.Typeface.NORMAL))))
        val legacySize = prefs.getFloat(legacySizeKey, prefs.getFloat("bubble_font_size", 0f))
        for (style in bubbleOverlayRenderer.bubbleFontStylesForSize) {
            val canonicalSizeKey = bubbleFontSizePrefsKey(canonicalType, style)
            val targetSizeKey = bubbleFontSizePrefsKey(type, style)
            bubbleOverlayRenderer.setFontSizeOverride(
                targetSizeKey,
                prefs.getFloat(canonicalSizeKey, prefs.getFloat(targetSizeKey, legacySize))
            )
        }
        rebuildTypeface(type)
    }

    val targetLang = com.mangatranslator.translate.TargetLanguage.fromPref(
        prefs.getString("target_language", "VN")
    )
    translationRouter.setTargetLanguage(targetLang)
    currentTargetLanguage = targetLang

    val fanSeries  = prefs.getString("fan_series", "")  ?: ""
    val fanChapter = prefs.getString("fan_chapter", "") ?: ""
    fanTranslationMode = prefs.getBoolean("fan_translation_mode", false)
        && fanTranslationManager.restoreLastChapter(fanSeries, fanChapter)

    comicMode              = prefs.getBoolean("comic_mode", false)
    preprocessGrayscale    = prefs.getBoolean("preprocess_grayscale", false)
    finalSweepEnabled      = prefs.getBoolean("final_sweep", false)
    streamingTranslation   = prefs.getBoolean("streaming_translation", true)
    inpaintEnabled         = (prefs.getString("bubble_clean_mode", "INPAINT") ?: "INPAINT") == "INPAINT"
    inpaintDilatePx        = prefs.getInt("inpaint_dilate_px", com.mangatranslator.inpaint.BubbleInpaintPipeline.DEFAULT_DILATE_PX)
        .coerceIn(com.mangatranslator.inpaint.BubbleInpaintPipeline.MIN_DILATE_PX, com.mangatranslator.inpaint.BubbleInpaintPipeline.MAX_DILATE_PX)
    nightFilterFixEnabled  = prefs.getBoolean("night_filter_fix", true)

    // Sync lang badge now that ocrRouter is initialized
    updateLangButton()

    // Background warm-up cho YOLO (Bubble + Panel) để tránh cold-start ở lần dịch đầu tiên
    serviceScope.launch(kotlinx.coroutines.Dispatchers.Default) {
        mangaVisionDetector.warmUp()
    }
}
