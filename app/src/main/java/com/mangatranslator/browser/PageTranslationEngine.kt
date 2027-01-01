package com.mangatranslator.browser

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.mangatranslator.bubble.BubbleBorderMergeHelper
import com.mangatranslator.bubble.BubbleInfo
import com.mangatranslator.bubble.BubbleType
import com.mangatranslator.bubble.DetectedBubble
import com.mangatranslator.bubble.MangaVisionDetector
import com.mangatranslator.bubble.NestedBubbleFilter
import com.mangatranslator.inpaint.BubbleInpaintInput
import com.mangatranslator.inpaint.BubbleInpaintPipeline
import com.mangatranslator.inpaint.BubbleInpaintResult
import com.mangatranslator.ocr.CharspotOcrEngine
import com.mangatranslator.ocr.HayaiOcrEngine
import com.mangatranslator.ocr.OcrBackend
import com.mangatranslator.ocr.OcrRouter
import com.mangatranslator.ocr.PaddleOcrEngine
import com.mangatranslator.ocr.SourceLanguage
import com.mangatranslator.service.DetectionSortUtils
import com.mangatranslator.service.FontManager
import com.mangatranslator.service.OcrPreprocessor
import com.mangatranslator.service.OcrResult
import com.mangatranslator.translate.CloudflareTranslateClient
import com.mangatranslator.translate.GeminiTranslateClient
import com.mangatranslator.translate.GoogleTranslateClient
import com.mangatranslator.translate.GroqTranslateClient
import com.mangatranslator.translate.LocalGemmaTranslateClient
import com.mangatranslator.translate.NvidiaNimTranslateClient
import com.mangatranslator.translate.TargetLanguage
import com.mangatranslator.translate.TranslationEngine
import com.mangatranslator.translate.TranslationPrompts
import com.mangatranslator.translate.TranslationRouter
import com.mangatranslator.translate.WordReplacementManager
import com.mangatranslator.util.ApiKeyUsageTracker
import com.mangatranslator.util.BertOcrCorrector
import com.mangatranslator.util.TextValidator
import com.mangatranslator.util.loadCloudflareKeys
import com.mangatranslator.util.loadGeminiKeys
import com.mangatranslator.util.loadGroqKeys
import com.mangatranslator.util.loadNvidiaKeys
import com.mangatranslator.util.safeCrop
import com.mangatranslator.util.toGrayscale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Self-contained AI translation pipeline for [ReaderActivity].
 * Reuses the exact ONNX models, OCR router, inpainting pipeline, translation router, and font
 * manager used by `OverlayService` — without requiring `SYSTEM_ALERT_WINDOW` or `MediaProjection`.
 */
class PageTranslationEngine(private val context: Context) {

    companion object {
        const val TAG = "MTEngine"
        internal const val ENGLISH_BUBBLE_CONF_THRESHOLD = 0.20f
        internal const val ENGLISH_SWEEP_MAX_EXISTING_BUBBLES = 6
        internal const val ENGLISH_SWEEP_MIN_AREA = 260
    }

    private val prefs = context.getSharedPreferences(BrowserStorage.PREFS_NAME, Context.MODE_PRIVATE)
    private val initMutex = Mutex()
    private val fontManager = FontManager(context)

    @Volatile private var initialized = false
    private lateinit var visionDetector: MangaVisionDetector
    private lateinit var inpaintPipeline: BubbleInpaintPipeline
    private lateinit var hayaiOcr: HayaiOcrEngine
    private lateinit var charspotOcr: CharspotOcrEngine
    private lateinit var paddleOcr: PaddleOcrEngine
    private lateinit var ocrRouter: OcrRouter
    private lateinit var ocrPreprocessor: OcrPreprocessor
    private lateinit var geminiClient: GeminiTranslateClient
    private lateinit var groqClient: GroqTranslateClient
    private lateinit var cloudflareClient: CloudflareTranslateClient
    private lateinit var nvidiaClient: NvidiaNimTranslateClient
    private lateinit var localGemmaClient: LocalGemmaTranslateClient
    private lateinit var translationRouter: TranslationRouter

    @Volatile private var pendingOcrSessionRelease = false

    @Volatile private var comicMode = false
    @Volatile private var webtoonMode = false
    @Volatile private var readingOrderMode = BrowserStorage.MODE_MANGA
    @Volatile private var inpaintEnabled = true
    @Volatile private var inpaintDilatePx = BubbleInpaintPipeline.DEFAULT_DILATE_PX
    @Volatile private var grayscale = false
    @Volatile private var bubbleDistinction = true
    @Volatile private var speechFontKey = "DEFAULT"
    @Volatile private var thoughtFontKey = "DEFAULT"
    @Volatile private var outFontKey = "DEFAULT"
    @Volatile private var speechFontStyle = android.graphics.Typeface.NORMAL
    @Volatile private var thoughtFontStyle = android.graphics.Typeface.NORMAL
    @Volatile private var outFontStyle = android.graphics.Typeface.NORMAL
    @Volatile private var fontSizeOverrides: Map<String, Float> = emptyMap()
    @Volatile private var activeEngine = TranslationEngine.GEMINI
    @Volatile private var sourceLanguage = SourceLanguage.JAPANESE
    @Volatile private var targetLanguage = TargetLanguage.VIETNAMESE

    data class ConfigSignature(
        val srcLang: String,
        val tgtLang: String,
        val engine: String,
        val inpaintEnabled: Boolean,
        val dilatePx: Int,
        val speechFont: String,
        val thoughtFont: String,
        val bubbleDistinction: Boolean
    )

    fun currentConfigSignature(): ConfigSignature {
        reloadPrefsOnly()
        return ConfigSignature(
            srcLang = sourceLanguage.name,
            tgtLang = targetLanguage.mlKitCode,
            engine = activeEngine.name,
            inpaintEnabled = inpaintEnabled,
            dilatePx = inpaintDilatePx,
            speechFont = speechFontKey,
            thoughtFont = thoughtFontKey,
            bubbleDistinction = bubbleDistinction
        )
    }

    private fun reloadPrefsOnly() {
        sourceLanguage = when (prefs.getString("source_language", "JP")) {
            "EN" -> SourceLanguage.ENGLISH
            "CN" -> SourceLanguage.CHINESE
            "KR" -> SourceLanguage.KOREAN
            else -> SourceLanguage.JAPANESE
        }
        targetLanguage = TargetLanguage.fromPref(prefs.getString("target_language", "VN"))
        activeEngine = when (prefs.getString("translation_engine", "GEMINI")) {
            "GROQ" -> TranslationEngine.GROQ
            "CLOUDFLARE" -> TranslationEngine.CLOUDFLARE
            "NVIDIA_NIM" -> TranslationEngine.NVIDIA_NIM
            "GOOGLE" -> TranslationEngine.GOOGLE
            "LOCAL_GEMMA4" -> TranslationEngine.LOCAL_GEMMA4
            else -> TranslationEngine.GEMINI
        }
        val explicitMode = BrowserStorage.hasExplicitReadingOrderMode(prefs)
        readingOrderMode = BrowserStorage.getReadingOrderMode(prefs)
        webtoonMode = (readingOrderMode == BrowserStorage.MODE_WEBTOON) ||
            (sourceLanguage == SourceLanguage.KOREAN && !explicitMode)
        comicMode = !webtoonMode && (readingOrderMode == BrowserStorage.MODE_COMIC)
        grayscale = prefs.getBoolean("preprocess_grayscale", false)
        inpaintEnabled = (prefs.getString("bubble_clean_mode", "INPAINT") ?: "INPAINT") == "INPAINT"
        inpaintDilatePx = prefs.getInt("inpaint_dilate_px", BubbleInpaintPipeline.DEFAULT_DILATE_PX)
            .coerceIn(BubbleInpaintPipeline.MIN_DILATE_PX, BubbleInpaintPipeline.MAX_DILATE_PX)
        bubbleDistinction = prefs.getBoolean("bubble_distinction_enabled", true)
        val stylesForSize = intArrayOf(
            android.graphics.Typeface.NORMAL,
            android.graphics.Typeface.BOLD,
            android.graphics.Typeface.ITALIC,
            android.graphics.Typeface.BOLD_ITALIC
        )
        val overrides = HashMap<String, Float>()
        for (type in BubbleType.values()) {
            // Mirror OverlayServiceInit: OUT shares canonical font/style/size config with NARRATIVE
            val canonicalType = if (type == BubbleType.OUT) BubbleType.NARRATIVE else type
            val fontKey = "bubble_font_${canonicalType.name.lowercase()}"
            val styleKey = "bubble_font_style_${canonicalType.name.lowercase()}"
            val legacySizeKey = "bubble_font_size_${canonicalType.name.lowercase()}"
            val resolvedFont = fontManager.resolveFontKey(
                prefs.getString(fontKey, null)
                    ?: prefs.getString("bubble_font_${type.name.lowercase()}", null)
                    ?: prefs.getString("bubble_font", null)
            )
            val resolvedStyle = prefs.getInt(
                styleKey,
                prefs.getInt(
                    "bubble_font_style_${type.name.lowercase()}",
                    prefs.getInt("bubble_font_style", android.graphics.Typeface.NORMAL)
                )
            )
            when (type) {
                BubbleType.DIALOGUE -> { speechFontKey = resolvedFont; speechFontStyle = resolvedStyle }
                BubbleType.NARRATIVE -> { thoughtFontKey = resolvedFont; thoughtFontStyle = resolvedStyle }
                BubbleType.OUT -> { outFontKey = resolvedFont; outFontStyle = resolvedStyle }
            }
            val legacySize = prefs.getFloat(legacySizeKey, prefs.getFloat("bubble_font_size", 0f))
            for (style in stylesForSize) {
                val canonicalSizeKey = "bubble_font_size_${canonicalType.name.lowercase()}_$style"
                val targetSizeKey = "bubble_font_size_${type.name.lowercase()}_$style"
                val v = prefs.getFloat(canonicalSizeKey, prefs.getFloat(targetSizeKey, legacySize))
                if (v > 0f) overrides[targetSizeKey] = v
            }
        }
        fontSizeOverrides = overrides
    }

    suspend fun ensureInitialized() {
        if (initialized) return
        initMutex.withLock {
            if (initialized) return
            withContext(Dispatchers.Default) {
                val t0 = SystemClock.uptimeMillis()
                Log.i(TAG, "Initializing Reader AI pipeline...")
                ApiKeyUsageTracker.migrateLegacyStats(prefs)
                reloadPrefsOnly()

                visionDetector = MangaVisionDetector(context)
                inpaintPipeline = BubbleInpaintPipeline(context)
                hayaiOcr = HayaiOcrEngine(context)
                charspotOcr = CharspotOcrEngine(context)
                paddleOcr = PaddleOcrEngine(context)
                val backend = OcrBackend.fromPref(prefs.getString("ocr_backend", "ONNX"))
                ocrRouter = OcrRouter(hayaiOcr, paddleOcr, charspotOcr, sourceLanguage, backend)
                ocrPreprocessor = OcrPreprocessor(
                    ocrRouter = ocrRouter,
                    hayaiOcrEngine = hayaiOcr,
                    paddleOcrEngine = paddleOcr,
                    isComicMode = { comicMode },
                    isVnEnFusion = { false }
                )
                BertOcrCorrector.init(context)

                geminiClient = GeminiTranslateClient(loadGeminiKeys(prefs).toMutableList(), prefs)
                groqClient = GroqTranslateClient(loadGroqKeys(prefs).toMutableList(), prefs)
                cloudflareClient = CloudflareTranslateClient(loadCloudflareKeys(prefs).toMutableList(), prefs)
                nvidiaClient = NvidiaNimTranslateClient(loadNvidiaKeys(prefs).toMutableList(), prefs)
                val google = GoogleTranslateClient().apply {
                    forceOffline = prefs.getBoolean("google_force_offline", false)
                }
                localGemmaClient = LocalGemmaTranslateClient(context, prefs)
                translationRouter = TranslationRouter(geminiClient, groqClient, cloudflareClient, nvidiaClient, google, prefs, localGemmaClient)

                applySettingsToRouter()
                initialized = true
                Log.i(TAG, "Reader AI pipeline ready in ${SystemClock.uptimeMillis() - t0}ms")
            }
        }
    }

    @Volatile private var lastAppliedConfigKey: String = ""

    fun supportsTrueStreaming(): Boolean =
        activeEngine == TranslationEngine.LOCAL_GEMMA4 || activeEngine == TranslationEngine.GEMINI

    fun isLocalGemma(): Boolean = activeEngine == TranslationEngine.LOCAL_GEMMA4

    fun reloadConfig() {
        reloadPrefsOnly()
        if (!initialized) return
        val key = "${sourceLanguage.name}|${targetLanguage.name}|${activeEngine.name}|" +
            "$inpaintEnabled|$inpaintDilatePx|$bubbleDistinction|$readingOrderMode|$webtoonMode|$comicMode|$grayscale|" +
            "${prefs.getString("ocr_backend", "ONNX")}|${prefs.getString("character_relationship", "")}|" +
            "${prefs.getString("inner_thought_pronouns", "")}|${WordReplacementManager.isEnabled(prefs)}|" +
            "${prefs.getBoolean("use_cache", true)}"
        applySettingsToRouter()
        if (key != lastAppliedConfigKey) {
            lastAppliedConfigKey = key
            Log.i(TAG, "Reloaded config: src=$sourceLanguage tgt=$targetLanguage engine=$activeEngine inpaint=$inpaintEnabled d=${inpaintDilatePx}px")
        }
    }

    private fun applySettingsToRouter() {
        val prevLang = ocrRouter.selectedLanguage
        val nextBackend = OcrBackend.fromPref(prefs.getString("ocr_backend", "ONNX"))
        val prevBackend = ocrRouter.backend
        ocrRouter.selectedLanguage = sourceLanguage
        ocrRouter.backend = nextBackend
        if (prevLang != sourceLanguage || prevBackend != nextBackend) {
            pendingOcrSessionRelease = true
        }

        translationRouter.setSourceLanguage(sourceLanguage)
        translationRouter.setTargetLanguage(targetLanguage)
        translationRouter.activeEngine = activeEngine
        translationRouter.setBubbleDistinctionEnabled(bubbleDistinction)
        translationRouter.setCharacterRelationship(prefs.getString("character_relationship", "") ?: "")
        translationRouter.setInnerThoughtPronouns(prefs.getString("inner_thought_pronouns", "") ?: "")
        translationRouter.setWordReplacementsEnabled(WordReplacementManager.isEnabled(prefs))
        translationRouter.setWordReplacementRules(WordReplacementManager.loadOrMigrate(prefs))
        translationRouter.useCache = prefs.getBoolean("use_cache", true)
        syncApiKeysFromPrefs()
    }

    /**
     * Keeps live client key lists synced with edits made in [BrowserApiKeySheet] without resetting
     * active round-robin rotation during normal page-by-page translation.
     */
    private fun syncApiKeysFromPrefs() {
        val gChanged = geminiClient.replaceKeys(loadGeminiKeys(prefs))
        val qChanged = groqClient.replaceKeys(loadGroqKeys(prefs))
        val cChanged = cloudflareClient.replaceKeys(loadCloudflareKeys(prefs))
        val nChanged = nvidiaClient.replaceKeys(loadNvidiaKeys(prefs))

        if (gChanged || qChanged || cChanged || nChanged) {
            Log.i(
                TAG,
                "Synced API keys (rotation preserved): gemini=${geminiClient.getKeyCount()} " +
                    "groq=${groqClient.getKeyCount()} cf=${cloudflareClient.getKeyCount()} nvidia=${nvidiaClient.getKeyCount()}"
            )
        }
    }

    /**
     * Intermediate result produced by Stage 1 ([preparePage]): holds detected/OCR'd/inpainted
     * bubbles ready for Stage 2 network translation ([translateTexts]) and rendering ([finishPage]).
     * Always call [releaseResources] in a `finally` block when not passed to [finishPage].
     */
    class PreparedPage(
        val pageIndex: Int,
        val srcBitmap: Bitmap,
        val sorted: List<OcrResult>,
        val promptInputs: List<String>,
        val bubbleInfos: List<BubbleInfo>,
        val inpaintResults: List<BubbleInpaintResult>,
        val detMs: Long,
        val ocrMs: Long,
        val inpaintMs: Long,
        val tStartMs: Long,
        val engineName: String
    ) {
        private var released = false
        fun releaseResources() {
            if (released) return
            released = true
            inpaintResults.forEach { it.patch?.let { p -> if (!p.isRecycled) p.recycle() } }
            bubbleInfos.forEach { it.maskBitmap?.let { m -> if (!m.isRecycled) m.recycle() } }
        }
    }

    /**
     * Stage 1 (ONNX CPU/GPU): Detect -> OCR -> Sort -> Inpaint.
     * Runs strictly under the single-flight ONNX semaphore so Stage 2 network translation
     * for page `i` can overlap directly with Stage 1 ONNX for page `i+1` (rolling pipeline).
     * Returns `null` when the page has no bubbles or no valid OCR texts.
     */
    suspend fun preparePage(
        srcBitmap: Bitmap,
        pageIndex: Int,
        onStageProgress: ((Float) -> Unit)? = null
    ): PreparedPage? = withContext(Dispatchers.Default) {
        ensureInitialized()
        reloadConfig()
        if (pendingOcrSessionRelease) {
            pendingOcrSessionRelease = false
            runCatching { ocrRouter.releaseInactiveSessions() }
        }

        val tStart = SystemClock.uptimeMillis()
        val ocrSrc = if (grayscale) srcBitmap.toGrayscale() else srcBitmap
        var bubbleInfos: List<BubbleInfo> = emptyList()
        var inpaintResults: List<BubbleInpaintResult> = emptyList()
        var handedOff = false

        try {
            val prepared = coroutineScope {
                val tDet0 = SystemClock.uptimeMillis()
                val isJp = sourceLanguage == SourceLanguage.JAPANESE
                val isEn = sourceLanguage == SourceLanguage.ENGLISH
                val useVerticalTiling = webtoonMode && VerticalTileSlicer.shouldTile(ocrSrc.width, ocrSrc.height)
                val staged = if (useVerticalTiling) {
                    val tiles = VerticalTileSlicer.computeTileRanges(ocrSrc.width, ocrSrc.height)
                    val combined = ArrayList<BubbleInfo>()
                    val combinedStats = mutableMapOf<String, Long>()
                    for (tile in tiles) {
                        val tileCrop = android.graphics.Bitmap.createBitmap(
                            ocrSrc, 0, tile.top, ocrSrc.width, tile.height
                        )
                        try {
                            val tileRes = visionDetector.detectBubblesFirst(
                                bitmap = tileCrop,
                                scope = this,
                                returnDebugBitmap = false,
                                enableBubble = true,
                                enablePanel = false,
                                bubbleConfThreshold = if (isEn) ENGLISH_BUBBLE_CONF_THRESHOLD else 0.25f
                            )
                            tileRes.panelsDeferred.cancel()
                            for (b in tileRes.bubbleBoxes) {
                                combined.add(
                                    BubbleInfo(
                                        rect = android.graphics.Rect(
                                            b.rect.left,
                                            b.rect.top + tile.top,
                                            b.rect.right,
                                            b.rect.bottom + tile.top
                                        ),
                                        bubbleType = b.bubbleType,
                                        maskBitmap = b.maskBitmap
                                    )
                                )
                            }
                            for ((k, v) in tileRes.stats) {
                                combinedStats[k] = (combinedStats[k] ?: 0L) + v
                            }
                        } finally {
                            if (tileCrop !== ocrSrc && !tileCrop.isRecycled) tileCrop.recycle()
                        }
                    }
                    val keepIdx = VerticalTileSlicer.deduplicateTiledBoxIndices(
                        combined.map { SimpleBox(it.rect.left, it.rect.top, it.rect.right, it.rect.bottom) }
                    ).toHashSet()
                    val deduped = ArrayList<BubbleInfo>(keepIdx.size)
                    combined.forEachIndexed { idx, info ->
                        if (idx in keepIdx) {
                            deduped.add(info)
                        } else {
                            info.maskBitmap?.let { if (!it.isRecycled) it.recycle() }
                        }
                    }
                    Log.i(TAG, "Page[$pageIndex] Webtoon tiled ${ocrSrc.width}x${ocrSrc.height} -> ${tiles.size} tiles, ${combined.size} -> ${deduped.size} bubbles")
                    com.mangatranslator.bubble.StagedVisionResult(
                        bubbleBoxes = deduped,
                        panelsDeferred = kotlinx.coroutines.CompletableDeferred(emptyList()),
                        stats = combinedStats,
                        debugBitmap = null
                    )
                } else {
                    visionDetector.detectBubblesFirst(
                        bitmap = ocrSrc,
                        scope = this,
                        returnDebugBitmap = false,
                        enableBubble = true,
                        enablePanel = !webtoonMode,
                        bubbleConfThreshold = if (isEn) ENGLISH_BUBBLE_CONF_THRESHOLD else 0.25f
                    )
                }
                bubbleInfos = staged.bubbleBoxes
                val detMs = SystemClock.uptimeMillis() - tDet0
                onStageProgress?.invoke(InlineWebProtocol.PROGRESS_DETECT_DONE)

                if (bubbleInfos.isEmpty() && !isEn) {
                    staged.panelsDeferred.cancel()
                    Log.i(TAG, "Page[$pageIndex] no bubbles detected (${detMs}ms)")
                    return@coroutineScope null
                }

                // Match OverlayService: filter nested/duplicate bubbles before OCR & typesetting
                val rawBubbles = staged.bubbleBoxes.mapNotNull { info ->
                    val crop = ocrSrc.safeCrop(info.rect) ?: return@mapNotNull null
                    DetectedBubble(info.rect, crop, info.bubbleType, info.maskBitmap)
                }
                val (filteredBubbles, removedIndices) = NestedBubbleFilter.filterDetectedBubbles(rawBubbles)
                if (removedIndices.isNotEmpty()) {
                    Log.d(TAG, "Page[$pageIndex] NestedBubbleFilter: ${rawBubbles.size} -> ${filteredBubbles.size}")
                    rawBubbles.forEachIndexed { idx, b ->
                        if (idx in removedIndices) {
                            if (!b.croppedBitmap.isRecycled) b.croppedBitmap.recycle()
                            b.maskBitmap?.let { if (!it.isRecycled) it.recycle() }
                        }
                    }
                }
                bubbleInfos = filteredBubbles.map { BubbleInfo(it.rect, it.bubbleType, it.maskBitmap) }

                if (filteredBubbles.isEmpty() && !isEn) {
                    staged.panelsDeferred.cancel()
                    Log.i(TAG, "Page[$pageIndex] 0 bubbles left after NestedBubbleFilter (${detMs}ms)")
                    return@coroutineScope null
                }

                // OCR each detected bubble (matches Overlay JP batch + postProcessJpOcr / EN-CN preprocessing)
                val tOcr0 = SystemClock.uptimeMillis()
                val ocrItems = ArrayList<OcrResult>(filteredBubbles.size)
                val totalBubblesForOcr = filteredBubbles.size
                if (isJp) {
                    val allCrops = filteredBubbles.map { it.croppedBitmap }
                    val texts = try {
                        val onOcrProg: (Int, Int) -> Unit = { done, total ->
                            onStageProgress?.invoke(
                                InlineWebProtocol.computeItemProgress(
                                    stageBase = InlineWebProtocol.PROGRESS_DETECT_DONE,
                                    completedBubbles = done,
                                    totalBubbles = total,
                                    stageEnd = InlineWebProtocol.PROGRESS_OCR_DONE
                                )
                            )
                        }
                        if (ocrRouter.backend == OcrBackend.CHARSPOT) {
                            charspotOcr.recognizeBatch(allCrops, onProgress = onOcrProg)
                        } else {
                            hayaiOcr.recognizeBatch(allCrops, maxNewTokens = 64, onProgress = onOcrProg)
                        }
                    } finally {
                        filteredBubbles.forEach { if (it.croppedBitmap !== ocrSrc && it.croppedBitmap !== srcBitmap && !it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
                    }
                    for (idx in filteredBubbles.indices) {
                        val b = filteredBubbles[idx]
                        val processed = ocrPreprocessor.postProcessJpOcr(texts.getOrElse(idx) { "" })
                        if (!TextValidator.isValidForJapanese(processed)) {
                            Log.d(TAG, "Page[$pageIndex] skipped invalid JP OCR: len=${processed.length} type=${b.bubbleType}")
                        } else {
                            ocrItems.add(
                                OcrResult(
                                    rect = b.rect,
                                    text = processed,
                                    bubbleType = b.bubbleType,
                                    maskBitmap = b.maskBitmap,
                                    borderGroupId = BubbleBorderMergeHelper.groupIdFor(b.bubbleType, false)
                                )
                            )
                        }
                    }
                } else {
                    try {
                        for ((idx, b) in filteredBubbles.withIndex()) {
                            val raw = ocrPreprocessor.tryAllPreprocessings(b.croppedBitmap).trim()
                            val cleaned = raw.replace("\n", " ").trim()
                            if (!TextValidator.isValid(cleaned)) {
                                Log.d(TAG, "Page[$pageIndex] skipped invalid OCR: len=${cleaned.length} type=${b.bubbleType}")
                            } else {
                                ocrItems.add(
                                    OcrResult(
                                        rect = b.rect,
                                        text = cleaned,
                                        bubbleType = b.bubbleType,
                                        maskBitmap = b.maskBitmap,
                                        borderGroupId = BubbleBorderMergeHelper.groupIdFor(b.bubbleType, false)
                                    )
                                )
                            }
                            onStageProgress?.invoke(
                                InlineWebProtocol.computeItemProgress(
                                    stageBase = InlineWebProtocol.PROGRESS_DETECT_DONE,
                                    completedBubbles = idx + 1,
                                    totalBubbles = totalBubblesForOcr,
                                    stageEnd = InlineWebProtocol.PROGRESS_OCR_DONE
                                )
                            )
                        }
                    } finally {
                        filteredBubbles.forEach { if (it.croppedBitmap !== ocrSrc && it.croppedBitmap !== srcBitmap && !it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
                    }
                }

                // English-only borderless text sweep: catches floating English lines on speedlines
                // or busy artwork missed by the speech-bubble detector (Japanese mode is untouched).
                if (isEn && ocrItems.size <= ENGLISH_SWEEP_MAX_EXISTING_BUBBLES) {
                    val existingRects = ocrItems.map { it.rect }
                    val sweepAdded = runEnglishBorderlessSweep(ocrSrc, existingRects, pageIndex)
                    if (sweepAdded.isNotEmpty()) {
                        ocrItems.addAll(sweepAdded)
                        Log.i(TAG, "Page[$pageIndex] EN borderless sweep added ${sweepAdded.size} block(s)")
                    }
                }
                val ocrMs = SystemClock.uptimeMillis() - tOcr0
                onStageProgress?.invoke(InlineWebProtocol.PROGRESS_OCR_DONE)

                if (ocrItems.isEmpty()) {
                    staged.panelsDeferred.cancel()
                    Log.i(TAG, "Page[$pageIndex] ${filteredBubbles.size} bubbles but 0 valid OCR texts (det=${detMs}ms ocr=${ocrMs}ms)")
                    return@coroutineScope null
                }

                val panels = runCatching { staged.panelsDeferred.await() }.getOrDefault(emptyList())
                val sorted = DetectionSortUtils.sortReadingOrder(
                    results = ocrItems,
                    panelBoxes = panels,
                    comicMode = comicMode,
                    webtoonMode = webtoonMode
                )

                val tInp0 = SystemClock.uptimeMillis()
                val inputs = sorted.map { BubbleInpaintInput(it.rect, it.bubbleType, it.maskBitmap) }
                // Match OverlayService: always run processBubbles so Border Fill mode still flat-fills
                // simple bubbles and detects dark bubble backgrounds (isDark = true).
                inpaintResults = inpaintPipeline.processBubbles(
                    fullBitmap = srcBitmap,
                    bubbles = inputs,
                    useHayaiForComplex = inpaintEnabled,
                    dilatePx = inpaintDilatePx
                )
                val inpaintMs = SystemClock.uptimeMillis() - tInp0
                onStageProgress?.invoke(InlineWebProtocol.PROGRESS_INPAINT_DONE)

                // Match OverlayService formatBubbleInput: run cleanForTranslation (includes BertOcrCorrector v2 for EN)
                val promptInputs = sorted.map { item ->
                    val cleanedForTr = ocrPreprocessor.cleanForTranslation(item.text)
                    val label = TranslationPrompts.formatBubbleLabel(
                        bubbleType = item.bubbleType,
                        text = item.text,
                        relationship = translationRouter.characterRelationship,
                        innerPronouns = translationRouter.innerThoughtPronouns,
                        bubbleDistinction = bubbleDistinction
                    )
                    if (label.isNotEmpty()) "$label $cleanedForTr" else cleanedForTr
                }

                PreparedPage(
                    pageIndex = pageIndex,
                    srcBitmap = srcBitmap,
                    sorted = sorted,
                    promptInputs = promptInputs,
                    bubbleInfos = bubbleInfos,
                    inpaintResults = inpaintResults,
                    detMs = detMs,
                    ocrMs = ocrMs,
                    inpaintMs = inpaintMs,
                    tStartMs = tStart,
                    engineName = activeEngine.name
                )
            }
            if (prepared != null) handedOff = true
            prepared
        } catch (e: CancellationException) {
            Log.d(TAG, "Page[$pageIndex] prepare cancelled")
            throw e
        } finally {
            withContext(NonCancellable) {
                if (!handedOff) {
                    inpaintResults.forEach { it.patch?.let { p -> if (!p.isRecycled) p.recycle() } }
                    bubbleInfos.forEach { it.maskBitmap?.let { m -> if (!m.isRecycled) m.recycle() } }
                }
                if (ocrSrc !== srcBitmap && !ocrSrc.isRecycled) ocrSrc.recycle()
            }
        }
    }

    /** Stage 2 (network / LLM): runs completely outside the ONNX semaphore. */
    suspend fun translateTexts(promptInputs: List<String>): List<String> = withContext(Dispatchers.IO) {
        ensureInitialized()
        translationRouter.translateBatch(promptInputs)
    }

    /**
     * Stage 2 (streaming): invokes [onPartialResult] as soon as each translated bubble completes
     * (true streaming for [TranslationEngine.LOCAL_GEMMA4] and [TranslationEngine.GEMINI]).
     */
    suspend fun translateTextsStreaming(
        promptInputs: List<String>,
        onPartialResult: suspend (index: Int, translation: String) -> Unit
    ): List<String> = withContext(Dispatchers.IO) {
        ensureInitialized()
        translationRouter.translateBatchStreaming(promptInputs, onPartialResult)
    }

    /**
     * Renders only bubbles whose translation is already non-blank so untranslated bubbles stay
     * legible in the original image while streaming progresses. Does NOT release [prepared].
     */
    fun renderPartialPage(prepared: PreparedPage, partialTranslations: List<String>): Bitmap? {
        val filteredResults = ArrayList<OcrResult>(prepared.sorted.size)
        val filteredTranslations = ArrayList<String>(prepared.sorted.size)
        for (i in prepared.sorted.indices) {
            val t = partialTranslations.getOrNull(i)?.trim().orEmpty()
            if (t.isEmpty()) continue
            val item = prepared.sorted[i]
            val ir = prepared.inpaintResults.getOrNull(i) ?: BubbleInpaintResult()
            filteredResults.add(
                item.copy(
                    isDark = ir.isDark,
                    inpaintedPatch = ir.patch,
                    borderGroupId = BubbleBorderMergeHelper.groupIdFor(item.bubbleType, ir.isDark)
                )
            )
            filteredTranslations.add(t)
        }
        if (filteredResults.isEmpty()) return null
        val fontCfg = currentFontConfig()
        return OffscreenBubbleRenderer.render(context, prepared.srcBitmap, filteredResults, filteredTranslations, fontCfg)
    }

    private fun currentFontConfig(): OffscreenBubbleRenderer.FontConfig {
        return OffscreenBubbleRenderer.FontConfig(
            speechTypeface = fontManager.typefaceFromName(speechFontKey),
            thoughtTypeface = fontManager.typefaceFromName(thoughtFontKey),
            outTypeface = fontManager.typefaceFromName(outFontKey),
            speechStyle = speechFontStyle,
            thoughtStyle = thoughtFontStyle,
            outStyle = outFontStyle,
            bubbleDistinction = bubbleDistinction,
            fontSizeOverrides = fontSizeOverrides
        )
    }

    /** Stage 3 (fast offscreen render): composites inpaint patches + translated text and releases Stage 1 resources. */
    fun finishPage(prepared: PreparedPage, translations: List<String>, trMs: Long): Bitmap {
        try {
            val merged = prepared.sorted.mapIndexed { idx, item ->
                val ir = prepared.inpaintResults.getOrNull(idx) ?: BubbleInpaintResult()
                item.copy(
                    isDark = ir.isDark,
                    inpaintedPatch = ir.patch,
                    borderGroupId = BubbleBorderMergeHelper.groupIdFor(item.bubbleType, ir.isDark)
                )
            }
            val tRender0 = SystemClock.uptimeMillis()
            val rendered = OffscreenBubbleRenderer.render(context, prepared.srcBitmap, merged, translations, currentFontConfig())
            val renderMs = SystemClock.uptimeMillis() - tRender0
            val totalMs = SystemClock.uptimeMillis() - prepared.tStartMs
            Log.i(
                TAG,
                "Page[${prepared.pageIndex}] translated ${merged.size} bubbles | total=${totalMs}ms " +
                    "(det=${prepared.detMs}ms ocr=${prepared.ocrMs}ms inp=${prepared.inpaintMs}ms tr=${trMs}ms render=${renderMs}ms) engine=${prepared.engineName}"
            )
            return rendered
        } finally {
            prepared.releaseResources()
        }
    }

    /** Convenience wrapper for single-page callers ([ReaderActivity]). */
    suspend fun translatePage(srcBitmap: Bitmap, pageIndex: Int): Bitmap = withContext(Dispatchers.Default) {
        val prepared = preparePage(srcBitmap, pageIndex)
            ?: return@withContext srcBitmap.copy(Bitmap.Config.ARGB_8888, false)
        try {
            val tTr0 = SystemClock.uptimeMillis()
            val translations = translateTexts(prepared.promptInputs)
            val trMs = SystemClock.uptimeMillis() - tTr0
            finishPage(prepared, translations, trMs)
        } finally {
            prepared.releaseResources()
        }
    }

    fun requestOcrSessionRelease() {
        pendingOcrSessionRelease = true
    }

    fun releaseInactiveOcrSessions() {
        if (!initialized) return
        pendingOcrSessionRelease = false
        runCatching { ocrRouter.releaseInactiveSessions() }
    }

    fun clearMangaHistoryIfInitialized() {
        if (initialized && ::translationRouter.isInitialized) {
            translationRouter.clearMangaHistory()
        }
    }

    private suspend fun runEnglishBorderlessSweep(
        ocrSrc: Bitmap,
        existingRects: List<android.graphics.Rect>,
        pageIndex: Int
    ): List<OcrResult> {
        if (ocrSrc.isRecycled || ocrSrc.width <= 0 || ocrSrc.height <= 0) return emptyList()
        val masked = ocrSrc.copy(Bitmap.Config.ARGB_8888, true) ?: return emptyList()
        return try {
            val canvas = android.graphics.Canvas(masked)
            val paint = android.graphics.Paint().apply {
                color = android.graphics.Color.WHITE
                style = android.graphics.Paint.Style.FILL
            }
            val expand = 6
            for (r in existingRects) {
                canvas.drawRect(
                    (r.left - expand).coerceAtLeast(0).toFloat(),
                    (r.top - expand).coerceAtLeast(0).toFloat(),
                    (r.right + expand).coerceAtMost(masked.width).toFloat(),
                    (r.bottom + expand).coerceAtMost(masked.height).toFloat(),
                    paint
                )
            }
            val useTiling = webtoonMode && VerticalTileSlicer.shouldTile(masked.width, masked.height)
            val rawDet = if (useTiling) {
                val tiles = VerticalTileSlicer.computeTileRanges(masked.width, masked.height)
                val gathered = ArrayList<Pair<android.graphics.Rect, String>>()
                for (tile in tiles) {
                    val crop = android.graphics.Bitmap.createBitmap(masked, 0, tile.top, masked.width, tile.height)
                    try {
                        val part = paddleOcr.detectFullPage(crop, minArea = ENGLISH_SWEEP_MIN_AREA)
                        for ((r, t) in part) {
                            gathered.add(
                                android.graphics.Rect(r.left, r.top + tile.top, r.right, r.bottom + tile.top) to t
                            )
                        }
                    } finally {
                        if (crop !== masked && !crop.isRecycled) crop.recycle()
                    }
                }
                val keepIdx = VerticalTileSlicer.deduplicateTiledBoxIndices(
                    gathered.map { (r, _) -> SimpleBox(r.left, r.top, r.right, r.bottom) }
                )
                keepIdx.map { gathered[it] }
            } else {
                paddleOcr.detectFullPage(masked, minArea = ENGLISH_SWEEP_MIN_AREA)
            }
            if (rawDet.isEmpty()) return emptyList()
            val lines = rawDet.mapNotNull { (rect, rawText) ->
                val filtered = com.mangatranslator.ocr.PaddleOcrUtils
                    .filterByLanguage(rawText, SourceLanguage.ENGLISH)
                    .replace("\n", " ")
                    .trim()
                if (filtered.isEmpty()) return@mapNotNull null
                TextLineEntry(SimpleBox(rect.left, rect.top, rect.right, rect.bottom), filtered)
            }
            val existingSimple = existingRects.map { SimpleBox(it.left, it.top, it.right, it.bottom) }
            val mergedBlocks = EnglishBorderlessTextHelper.mergeLinesIntoBlocks(
                rawLines = lines,
                existingBubbles = existingSimple,
                pageWidth = ocrSrc.width
            )
            Log.d(TAG, "Page[$pageIndex] EN sweep: ${rawDet.size} raw -> ${lines.size} EN lines -> ${mergedBlocks.size} block(s)")
            mergedBlocks.map { block ->
                val pad = 4
                val rect = android.graphics.Rect(
                    (block.box.left - pad).coerceAtLeast(0),
                    (block.box.top - pad).coerceAtLeast(0),
                    (block.box.right + pad).coerceAtMost(ocrSrc.width),
                    (block.box.bottom + pad).coerceAtMost(ocrSrc.height)
                )
                OcrResult(
                    rect = rect,
                    text = block.text,
                    bubbleType = BubbleType.NARRATIVE,
                    maskBitmap = null,
                    borderGroupId = BubbleBorderMergeHelper.groupIdFor(BubbleType.NARRATIVE, false)
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w(TAG, "Page[$pageIndex] EN borderless sweep failed: ${e.javaClass.simpleName}: ${e.message}")
            emptyList()
        } finally {
            if (!masked.isRecycled) masked.recycle()
        }
    }

    fun close() {
        if (!initialized) return
        Log.i(TAG, "Releasing Reader AI pipeline ONNX sessions")
        runCatching { visionDetector.close() }
        runCatching { inpaintPipeline.close() }
        runCatching { hayaiOcr.close() }
        runCatching { charspotOcr.close() }
        runCatching { paddleOcr.close() }
        if (::localGemmaClient.isInitialized) {
            runCatching { localGemmaClient.close() }
        }
        initialized = false
    }
}

/**
 * Pure-JVM reference-counting & in-flight guard ensuring ONNX sessions are never closed while
 * an inference call is executing, even if an Activity is destroyed mid-translation.
 */
class SharedEngineLifecycle {
    private var activeClients = 0
    private var inFlightOps = 0
    private var pendingClose = false

    fun onAcquire() {
        activeClients++
        pendingClose = false
    }

    /** Returns `true` if caller should close the engine immediately. */
    fun onRelease(closeWhenIdle: Boolean): Boolean {
        if (activeClients > 0) activeClients--
        if ((closeWhenIdle || pendingClose) && activeClients == 0) {
            if (inFlightOps == 0) {
                pendingClose = false
                return true
            }
            pendingClose = true
        }
        return false
    }

    /**
     * Marks the engine to close as soon as all active clients and in-flight ops finish.
     * Returns `true` if caller should close the engine immediately.
     */
    fun onRequestCloseWhenIdle(): Boolean {
        if (activeClients == 0 && inFlightOps == 0) {
            pendingClose = false
            return true
        }
        pendingClose = true
        return false
    }

    /** Returns `true` if caller should close the engine immediately. */
    fun onCloseIfIdle(): Boolean {
        if (activeClients == 0) {
            if (inFlightOps == 0) {
                pendingClose = false
                return true
            }
            pendingClose = true
        }
        return false
    }

    fun onOpStart() {
        inFlightOps++
    }

    /** Returns `true` if caller should close the engine now that the last in-flight op finished. */
    fun onOpFinish(): Boolean {
        if (inFlightOps > 0) inFlightOps--
        if (pendingClose && activeClients == 0 && inFlightOps == 0) {
            pendingClose = false
            return true
        }
        return false
    }
}

/**
 * Process-scoped holder sharing a single [PageTranslationEngine] and single-flight [Semaphore]
 * between [BrowserActivity] (inline webpage translation) and [ReaderActivity] so heavy ONNX
 * models are never loaded twice in memory simultaneously.
 */
object SharedPageTranslationEngine {
    private val aiSemaphore = Semaphore(1)
    private val lifecycle = SharedEngineLifecycle()
    @Volatile private var engine: PageTranslationEngine? = null

    @Synchronized
    fun acquire(context: Context): PageTranslationEngine {
        lifecycle.onAcquire()
        val existing = engine
        if (existing != null) return existing
        val created = PageTranslationEngine(context.applicationContext)
        engine = created
        return created
    }

    @Synchronized
    fun release(closeWhenIdle: Boolean = true) {
        if (lifecycle.onRelease(closeWhenIdle)) {
            engine?.close()
            engine = null
        }
    }

    @Synchronized
    fun closeIfIdle() {
        if (lifecycle.onCloseIfIdle()) {
            engine?.close()
            engine = null
        }
    }

    @Synchronized
    fun requestCloseWhenIdle() {
        if (lifecycle.onRequestCloseWhenIdle()) {
            engine?.close()
            engine = null
        }
    }

    @Synchronized
    fun clearMangaHistory() {
        val eng = engine ?: return
        eng.clearMangaHistoryIfInitialized()
    }

    @Synchronized
    fun releaseInactiveOcrIfIdle() {
        if (lifecycle.onCloseIfIdle()) {
            engine?.close()
            engine = null
        } else {
            engine?.requestOcrSessionRelease()
        }
    }

    suspend fun <T> withPermit(block: suspend () -> T): T = aiSemaphore.withPermit {
        synchronized(this) { lifecycle.onOpStart() }
        try {
            block()
        } finally {
            synchronized(this) {
                if (lifecycle.onOpFinish()) {
                    engine?.close()
                    engine = null
                }
            }
        }
    }

    /**
     * Tracks a non-ONNX in-flight op (e.g. network translation overlapping with the next page's
     * ONNX pass) without blocking [aiSemaphore], while still preventing premature engine teardown.
     */
    suspend fun <T> withNetworkOp(block: suspend () -> T): T {
        synchronized(this) { lifecycle.onOpStart() }
        try {
            return block()
        } finally {
            synchronized(this) {
                if (lifecycle.onOpFinish()) {
                    engine?.close()
                    engine = null
                }
            }
        }
    }
}
