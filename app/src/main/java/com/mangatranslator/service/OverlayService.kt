package com.mangatranslator.service

import android.annotation.SuppressLint

import android.app.Notification

import android.app.NotificationChannel

import android.app.NotificationManager

import android.app.Service

import android.content.Context

import android.content.Intent

import android.graphics.Bitmap

import android.graphics.Canvas

import android.graphics.Color

import android.graphics.DashPathEffect

import android.graphics.Paint

import android.graphics.PixelFormat

import android.graphics.Rect

import android.media.projection.MediaProjection

import android.media.projection.MediaProjectionManager

import android.os.IBinder

import android.text.StaticLayout

import android.text.TextPaint

import android.util.DisplayMetrics

import android.util.TypedValue

import android.view.Gravity

import android.view.MotionEvent

import android.view.View

import android.view.WindowManager

import android.widget.FrameLayout

import android.widget.TextView

import android.widget.Toast

import com.mangatranslator.App
import com.mangatranslator.model.ErrorCode
import com.mangatranslator.util.safeAddView
import com.mangatranslator.util.safeCrop

import com.mangatranslator.bubble.MangaVisionDetector

import com.mangatranslator.bubble.DetectedBubble

import com.mangatranslator.ocr.HayaiOcrEngine

import com.mangatranslator.ocr.OcrRouter

import com.mangatranslator.ocr.PaddleOcrEngine

import com.mangatranslator.ocr.SourceLanguage

import com.mangatranslator.translate.GeminiTranslateClient

import com.mangatranslator.translate.GoogleTranslateClient

import com.mangatranslator.translate.GroqTranslateClient

import com.mangatranslator.translate.CloudflareTranslateClient

import com.mangatranslator.translate.NvidiaNimTranslateClient

import com.mangatranslator.translate.TranslationEngine

import com.mangatranslator.translate.TranslationRouter

import com.mangatranslator.util.BertOcrCorrector

import com.mangatranslator.util.TextValidator

import com.mangatranslator.util.binarizeForOcr

import com.mangatranslator.util.contrastStretch

import com.mangatranslator.util.invertedBinarizeForOcr

import com.mangatranslator.util.isDark

import com.mangatranslator.util.otsuAdaptiveBinarize

import com.mangatranslator.util.localAdaptiveBinarize

import com.mangatranslator.util.quickHash

import com.mangatranslator.util.loadGeminiKeys

import com.mangatranslator.util.loadGroqKeys

import com.mangatranslator.util.maskApiKey

import com.mangatranslator.util.UiStrings

import com.mangatranslator.util.saveGeminiKeys

import com.mangatranslator.util.saveGroqKeys

import com.mangatranslator.util.sharpenForOcr

import com.mangatranslator.util.smartUpscale

import android.os.Handler

import android.os.Looper

import android.util.Log

import com.mangatranslator.bubble.BubbleType

import kotlinx.coroutines.*

/**

 * Foreground service that manages:

 * - Floating button (draggable, tap to translate)

 * - Settings gear icon

 * - Translation overlay rendering

 * - Dismiss layer for clearing overlays

 *

 * The entire translation pipeline runs here:

 * capture → detect → OCR → validate → translate → render

 */

class OverlayService : Service() {

    companion object {

        @Volatile var isRunning: Boolean = false
            internal set

        private val nativeTeardownLock = Any()

        private const val CHANNEL_ID      = "manga_translator_channel"

        private const val NOTIFICATION_ID = 1

        internal const val PREFS_NAME      = "manga_translator_prefs"

        const val ACTION_SETTINGS                = "com.mangatranslator.ACTION_SETTINGS"

        const val ACTION_STOP                    = "com.mangatranslator.ACTION_STOP"

        const val ACTION_SCAN_ZONE               = "com.mangatranslator.ACTION_SCAN_ZONE"

        const val ACTION_QUICK                   = "com.mangatranslator.ACTION_QUICK"

        const val ACTION_LOAD_FAN_FILE  = "com.mangatranslator.ACTION_LOAD_FAN_FILE"
        const val ACTION_IMPORT_FONT    = "com.mangatranslator.ACTION_IMPORT_FONT"
        const val EXTRA_FONT_PATHS      = "extra_font_paths"
        const val EXTRA_FONT_NAMES      = "extra_font_names"
        const val EXTRA_FONT_TARGET_TYPE = "extra_font_target_type"

        const val ACTION_TOGGLE_BUBBLE = "com.mangatranslator.ACTION_TOGGLE_BUBBLE"
        const val ACTION_TOGGLE_PANEL  = "com.mangatranslator.ACTION_TOGGLE_PANEL"

        const val EXTRA_FILE_URI        = "file_uri"

        const val EXTRA_FAN_SERIES      = "fan_series"

        const val EXTRA_FAN_CHAPTER     = "fan_chapter"

        // Pre-compiled Regex — compiling inline allocates a new Pattern per call.

        // With 12 bubbles × 13 patterns = 156 Pattern.compile() calls per pipeline run.

        private val RE_HYPHEN_BREAK    = Regex("""([A-Za-z])-[ \t]*\n[ \t]*([A-Za-z])""")

        private val RE_MULTI_SPACE     = Regex(""" {2,}""")

        private val RE_0_BETWEEN_UC    = Regex("""([A-Z])0([A-Z])""")

        private val RE_0_START_UC      = Regex("""\b0([A-Z][A-Za-z]+)\b""")

        private val RE_0_START_LC      = Regex("""\b0([a-z]{2,})\b""")

        private val RE_0_END           = Regex("""\b([A-Za-z]{2,})0\b""")

        private val RE_D_MID_DIG       = Regex("""(\d)[D](\d)""")

        private val RE_5_START         = Regex("""\b5([a-z]{2,})\b""")

        private val RE_5_END           = Regex("""\b([A-Za-z]{2,})5\b""")

        private val RE_8_START         = Regex("""\b8([a-z]{2,})\b""")

        private val RE_8_END           = Regex("""\b([A-Za-z]{2,})8\b""")

        private val RE_1_START         = Regex("""\b1([a-z]{3,})\b""")

        private val RE_VV_START        = Regex("""\bvv([a-z])""")

        private val RE_CJK_BLOCK       = Regex("[　-〿぀-ゟ゠-ヿ㐀-䶿一-鿿豈-﫿＀-￯]+")

        private val RE_WHITESPACE      = Regex("""\s+""")

        // Arabic "1" adjacent to any Japanese character → kanji "一" (common OCR confusion)

        private val RE_JP_1_TO_ICHI    = Regex("""(?<=[぀-鿿])1|1(?=[぀-鿿])""")

    }

    internal lateinit var windowManager: WindowManager

    internal lateinit var displayMetrics: DisplayMetrics

    internal val fontManager: FontManager by lazy { FontManager(this) }
    internal var onFontsChanged: (() -> Unit)? = null

    internal val overlayNotifManager: OverlayNotificationManager by lazy {

        OverlayNotificationManager(this, CHANNEL_ID, NOTIFICATION_ID)

    }

    private val ocrPreprocessor: OcrPreprocessor by lazy {

        OcrPreprocessor(

            ocrRouter = ocrRouter,

            hayaiOcrEngine = hayaiOcrEngine,

            paddleOcrEngine = paddleOcrEngine,

            isComicMode = { comicMode },

            isVnEnFusion = { vnEnFusion }

        )

    }

    private val detectZoneController: DetectZoneController by lazy {

        DetectZoneController(

            context = this,

            windowManager = windowManager,

            displayMetrics = displayMetrics,

            prefsName = PREFS_NAME,

            dpToPx = ::dpToPx,

            onDeactivateVnMode = { if (vnMode) deactivateVnMode() },

            onZoneChanged = {
                cachedFrameHash = 0L
                cachedLayouts = null
                clearCachedMasks()
            }

        )

    }

    private val selectionModeController: SelectionModeController by lazy {

        SelectionModeController(

            context = this,

            windowManager = windowManager,

            dpToPx = ::dpToPx,

            onProcessRegion = { rect -> processSelectedRegion(rect) },

            onUpdateButtonColor = ::updateButtonColor,

            onDeactivateVnMode = { if (vnMode) deactivateVnMode() },

            onCancelPipeline = { activeJob?.cancel(); activeJob = null; isProcessing = false },

            onCleanup = ::cleanup,

            isVnMode = { vnMode }

        )

    }

    private val floatingButtonController: FloatingButtonController by lazy {

        FloatingButtonController(

            context = this,

            windowManager = windowManager,

            displayMetrics = displayMetrics,

            dpToPx = ::dpToPx,

            tapHandler = tapHandler,

            prefsName = PREFS_NAME,

            ocrRouter = { if (::ocrRouter.isInitialized) ocrRouter else null },

            getIsProcessing = { isProcessing },

            getIsInitializing = { isInitializing },

            getVnMode = { vnMode },

            getSelectionModeActive = { selectionModeActive },

            onShowQuickPanel = ::showQuickPanel,

            onDeactivateVnMode = { if (vnMode) deactivateVnMode() },

            onStartVnMode = ::startVnMode,

            onToggleSelectionMode = ::toggleSelectionMode,

            onCancelAllModes = ::cancelAllModes,

            onStartTranslationPipeline = ::startTranslationPipeline

        )

    }

    internal val bubbleOverlayRenderer: BubbleOverlayRenderer by lazy {

        BubbleOverlayRenderer(

            context = this,

            windowManager = windowManager,

            displayMetrics = displayMetrics,

            dpToPx = ::dpToPx,

            activeOverlays = activeOverlays,

            activeMaskBitmaps = activeMaskBitmaps,

            getScreenBounds = ::currentScreenBounds,

            getMinTopY = ::statusBarHeightPx

        )

    }

    internal val vnModeController: VnModeController by lazy {

        VnModeController(

            context = this, windowManager = windowManager, displayMetrics = displayMetrics,

            dpToPx = ::dpToPx, prefsName = PREFS_NAME, serviceScope = serviceScope,

            tapHandler = tapHandler, getOverlayTopInset = { overlayTopInset },

            getOcrRouter = { ocrRouter }, getTranslationRouter = { translationRouter },

            getScreenCaptureService = { screenCaptureService }, getBubbleRenderer = { bubbleOverlayRenderer },

            getIsProcessing = { isProcessing }, setIsProcessing = { isProcessing = it },

            getActiveJob = { activeJob }, setActiveJob = { activeJob = it },

            isOcrOnlyMode = { ocrOnlyMode }, getSelectionModeActive = { selectionModeActive },

            setSelectionModeActive = { selectionModeActive = it },

            getDetectZoneEnabled = { detectZoneEnabled }, setDetectZoneEnabled = { detectZoneEnabled = it },

            getFloatingButton = { floatingButton }, getFloatingButtonParams = { floatingButtonParams },

            onCleanup = ::cleanup, onRemoveSelectionTouchOverlay = ::removeSelectionTouchOverlay,

            onUpdateButtonColor = ::updateButtonColor,
            onShowProcessingIndicator = { showProcessingIndicator(deferVisual = true) },
            onRevealProcessingIndicator = ::revealProcessingIndicator,
            onUpdateProgress = ::updatePipelineProgress,
            onHideProcessingIndicator = ::hideProcessingIndicator, onDisableDetectZone = ::disableDetectZone,

            onShowDetectZoneBorder = ::showDetectZoneBorder,

            onShowErrorCode = ::showErrorCode

        ).also { OcrPreprocessorDelegate.delegate = { crop -> ocrPreprocessor.tryVnPreprocessings(crop) } }

    }

    // DetectionSortUtils delegation

    internal fun calculateAHash(bmp: android.graphics.Bitmap): Long = DetectionSortUtils.calculateAHash(bmp)

    internal fun hammingDistance(a: Long, b: Long): Int = DetectionSortUtils.hammingDistance(a, b)

    internal fun sortReadingOrder(results: List<OcrResult>, panelBoxes: List<Rect> = emptyList(), comicMode: Boolean = false): List<OcrResult> = DetectionSortUtils.sortReadingOrder(results, panelBoxes, comicMode)

    // OcrPreprocessor delegation

    internal suspend fun tryAllPreprocessings(crop: android.graphics.Bitmap): String = ocrPreprocessor.tryAllPreprocessings(crop)

    private suspend fun tryVnPreprocessings(crop: android.graphics.Bitmap): String = ocrPreprocessor.tryVnPreprocessings(crop)

    internal fun postProcessJpOcr(text: String): String = ocrPreprocessor.postProcessJpOcr(text)

    internal fun cleanForTranslation(text: String): String = ocrPreprocessor.cleanForTranslation(text)

    private suspend fun fuseEnJpOcr(enText: String, jpText: String): String = ocrPreprocessor.fuseEnJpOcr(enText, jpText)

    // FontManager delegation

    internal fun typefaceFromName(name: String): android.graphics.Typeface = fontManager.typefaceFromName(name)

    // BubbleOverlayRenderer direct-call stubs

    internal fun buildLayouts(rect: Rect, text: String, isDark: Boolean, bubbleType: com.mangatranslator.bubble.BubbleType = com.mangatranslator.bubble.BubbleType.DIALOGUE, maskBitmap: android.graphics.Bitmap? = null, neighborRects: List<Rect> = emptyList(), borderGroupId: Int = -1, inpaintedPatch: android.graphics.Bitmap? = null, neighborMasks: List<Pair<Rect, android.graphics.Bitmap>> = emptyList(), allowMaskShaping: Boolean = true): List<OverlayLayout> = bubbleOverlayRenderer.buildLayouts(rect, text, isDark, bubbleType, maskBitmap, neighborRects, borderGroupId, inpaintedPatch, neighborMasks, allowMaskShaping)

    internal fun computeLayouts(results: List<OcrResult>, translations: List<String>): List<OverlayLayout> = bubbleOverlayRenderer.computeLayouts(results, translations)

    internal fun statusBarHeightPx(): Int {
        if (::windowManager.isInitialized) {
            val top = windowManager.currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(android.view.WindowInsets.Type.statusBars()).top
            if (top > 0) return top
        }
        val resId = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resId > 0) resources.getDimensionPixelSize(resId) else 0
    }

    internal fun classifyOutsideRect(@Suppress("UNUSED_PARAMETER") rect: Rect, @Suppress("UNUSED_PARAMETER") screenWidth: Int): com.mangatranslator.bubble.BubbleType = com.mangatranslator.bubble.BubbleType.OUT

    private fun renderMaskOverlays(results: List<OcrResult>) {

        for (result in results) {

            val mask = result.maskBitmap ?: continue

            val rect = result.rect

            val insetX = (rect.width()  * 0.05f).toInt()

            val insetY = (rect.height() * 0.05f).toInt()

            val view = android.widget.ImageView(this).apply {

                setImageBitmap(mask); scaleType = android.widget.ImageView.ScaleType.FIT_XY

            }

            val params = android.view.WindowManager.LayoutParams(

                rect.width() - insetX * 2, rect.height() - insetY * 2,

                android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,

                android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,

                android.graphics.PixelFormat.TRANSLUCENT

            ).apply { gravity = android.view.Gravity.TOP or android.view.Gravity.START; x = rect.left + insetX; y = rect.top + insetY }

            try { if (windowManager.safeAddView(view, params, this)) activeOverlays.add(view) } catch (_: Exception) {}

        }

    }

    internal fun disableDetectZone() = detectZoneController.disableDetectZone()

    internal fun showDetectZoneBorder() = detectZoneController.showDetectZoneBorder()

    // SelectionMode delegation stubs (correct method names)

    private fun toggleSelectionMode() = selectionModeController.toggle()

    private fun activateSelectionMode() = selectionModeController.activate()

    private fun deactivateSelectionMode() = selectionModeController.deactivate()

    private fun showSelectionTouchOverlay() = selectionModeController.showTouchOverlay()

    private fun removeSelectionTouchOverlay() = selectionModeController.removeTouchOverlay()

    // VnMode realtime stubs

    internal fun startVnRealtimeLoop() = vnModeController.startVnRealtimeLoop()

    internal fun stopVnRealtimeLoop() = vnModeController.stopVnRealtimeLoop()

    internal val vnTouchOverlays: MutableList<android.view.View> get() = vnModeController.getVnTouchOverlays()

    private val vnRegionBorders: MutableList<android.view.View> get() = vnModeController.getVnRegionBorders()

    internal val debugOverlayController: DebugOverlayController by lazy {

        DebugOverlayController(

            context     = this,

            windowManager = windowManager,

            dpToPx      = ::dpToPx,

            activeOverlays = activeOverlays

        )

    }

    internal val pipelineStateController: PipelineStateController by lazy {

        PipelineStateController(

            context              = this,

            windowManager        = windowManager,

            dpToPx               = ::dpToPx,

            getFloatingButton    = { floatingButton },

            getFloatingButtonParams = { floatingButtonParams },

            getAccentColor       = { floatingButtonController.currentAccentColor },

            getActiveJob         = { activeJob },

            setIsProcessing      = { isProcessing = it },

            activeOverlays       = activeOverlays,

            activeMaskBitmaps    = activeMaskBitmaps,

            cachedMaskBitmaps    = cachedMaskBitmaps,

            getFanTranslationMode  = { fanTranslationMode },

            onHideFanChapterNavBar = ::hideFanChapterNavBar,

            onShowFanChapterNavBar = ::showFanChapterNavBar,

            onVnClearOverlay       = { vnModeController.clearOverlayState() }

        )

    }

    // PipelineStateController field delegation

    private var processingIndicator: View? get() = pipelineStateController.processingIndicator; set(v) { pipelineStateController.processingIndicator = v }

    private var cancelTouchOverlay: View?  get() = pipelineStateController.cancelTouchOverlay;  set(v) { pipelineStateController.cancelTouchOverlay = v }

    private var dismissLayer: View?        get() = pipelineStateController.dismissLayer;        set(v) { pipelineStateController.dismissLayer = v }

    private val quickPanelController: QuickPanelController by lazy {

        QuickPanelController(service = this)

    }

    private val translationPipelineController: TranslationPipelineController by lazy {

        TranslationPipelineController(service = this)

    }

    // Pipeline components

    internal lateinit var screenCaptureService: ScreenCaptureService

    /** 2-model detector: Panel + Bubble/Narrative (YOLO26n-seg INT8). */

    internal lateinit var mangaVisionDetector: MangaVisionDetector

    internal lateinit var bubbleInpaintPipeline: com.mangatranslator.inpaint.BubbleInpaintPipeline

    internal lateinit var hayaiOcrEngine: HayaiOcrEngine

    internal lateinit var paddleOcrEngine: PaddleOcrEngine

    internal lateinit var charspotOcrEngine: com.mangatranslator.ocr.CharspotOcrEngine

    internal lateinit var ocrRouter: OcrRouter

    internal lateinit var translationRouter: TranslationRouter

    internal lateinit var fanTranslationManager: com.mangatranslator.translate.FanTranslationManager

    internal val isFanManagerInitialized: Boolean get() = ::fanTranslationManager.isInitialized

    @Volatile internal var fanTranslationMode = false

    @Volatile internal var comicMode = false

    /** true = convert captured frame to grayscale before Detect (YOLO) and OCR. */
    @Volatile internal var preprocessGrayscale = false

    /** true = after all detection, mask detected areas and re-run OCR sweep to catch missed text. */
    @Volatile internal var finalSweepEnabled = false

    /** true = show translations one by one as they stream in; false = wait for all, render at once. */
    @Volatile internal var streamingTranslation = true

    /** true = AI Inpaint for complex bubbles (default); false = Border Fill for complex bubbles (flat bubbles always use TextSegmenter). */
    @Volatile internal var inpaintEnabled = true

    /** Mask dilation radius (px) used when AI Inpaint mode is selected (0..12, default 4). */
    @Volatile internal var inpaintDilatePx = com.mangatranslator.inpaint.BubbleInpaintPipeline.DEFAULT_DILATE_PX

    /** Auto-detect & invert translucent night-mode/dimmer overlays before OCR & inpaint to avoid double-filtering. */
    @Volatile internal var nightFilterFixEnabled = true

    internal lateinit var geminiClient:    GeminiTranslateClient

    internal val isGeminiClientInitialized: Boolean get() = ::geminiClient.isInitialized

    internal lateinit var groqClient:      GroqTranslateClient

    internal val isGroqInitialized: Boolean get() = ::groqClient.isInitialized

    internal lateinit var cloudflareClient: CloudflareTranslateClient

    internal val isCloudflareInitialized: Boolean get() = ::cloudflareClient.isInitialized

    internal lateinit var nvidiaNimClient:  NvidiaNimTranslateClient

    internal val isNvidiaNimInitialized: Boolean get() = ::nvidiaNimClient.isInitialized

    internal lateinit var googleClient:    GoogleTranslateClient

    internal lateinit var localGemmaClient: com.mangatranslator.translate.LocalGemmaTranslateClient

    internal val isLocalGemmaInitialized: Boolean get() = ::localGemmaClient.isInitialized

    internal val localGemmaDownloader: com.mangatranslator.translate.LocalGemmaModelDownloader by lazy {
        com.mangatranslator.translate.LocalGemmaModelDownloader(localGemmaClient, serviceScope)
    }

    internal var mediaProjection: MediaProjection? = null

    private var serviceStarted = false
    private var receiverRegistered = false

    // Cancel pipeline khi screen off — VirtualDisplay dừng gửi frame
    private val screenOffReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: android.content.Intent?) {
            if (intent?.action == android.content.Intent.ACTION_SCREEN_OFF) {
                activeJob?.cancel()
                activeJob = null
                isProcessing = false
            }
        }
    }

    // UI views

    internal var floatingButton: View?

        get() = floatingButtonController.floatingButton

        set(v) { floatingButtonController.floatingButton = v }

    internal var floatingButtonParams: WindowManager.LayoutParams?

        get() = floatingButtonController.floatingButtonParams

        set(v) { floatingButtonController.floatingButtonParams = v }

    private var floatingMenu: View?

        get() = floatingButtonController.floatingMenu

        set(v) { floatingButtonController.floatingMenu = v }

    internal val activeOverlays = mutableListOf<View>()

    internal val activeMaskBitmaps = mutableListOf<Bitmap>()

    internal var cachedFrameHash: Long = 0L

    internal var cachedLayouts: List<OverlayLayout>? = null

    internal val cachedMaskBitmaps = mutableListOf<Bitmap>()

    internal fun clearCachedMasks() {
        cachedMaskBitmaps.forEach { if (!it.isRecycled) it.recycle() }
        cachedMaskBitmaps.clear()
    }

    internal var fanChapterNavBar: View? = null

    // Persistent selection overlay (active during double-tap region mode)

    private var screenTouchOverlay: View? = null

    private var selectionModeActive: Boolean
        get() = selectionModeController.selectionModeActive
        set(value) { selectionModeController.selectionModeActive = value }

    // Coroutine job for the active pipeline — cancelled on single-tap while processing

    internal var activeJob: Job? = null

    // Double-tap detection

    private var lastTapTime = 0L

    private var pendingSingleTap: Runnable? = null

    @Volatile internal var lastAiErrorToastMs = 0L   // throttle: hiện lỗi AI tối đa 1 lần/30s

    private val doubleTapMs = 300L

    // Detection zone — full-width horizontal band, adjustable top/bottom
    // Delegate to detectZoneController so pipeline always reads the latest values.
    internal var detectZoneEnabled: Boolean
        get() = detectZoneController.detectZoneEnabled
        set(value) { detectZoneController.detectZoneEnabled = value }

    internal var detectZoneTopRatio: Float
        get() = detectZoneController.detectZoneTopRatio
        set(value) { detectZoneController.detectZoneTopRatio = value }

    internal var detectZoneBottomRatio: Float
        get() = detectZoneController.detectZoneBottomRatio
        set(value) { detectZoneController.detectZoneBottomRatio = value }

    private var detectZoneWasEnabledBeforeVnMode = false

    // VnTextColor enum — use package-level VnTextColor.kt

    // Visual Novel mode — state owned by VnModeController

    internal var vnMode: Boolean

        get() = vnModeController.vnMode

        set(v) { vnModeController.vnMode = v }

    private val vnTranslationActive: Boolean get() = vnModeController.vnTranslationActive

    internal val vnRegions: MutableList<android.graphics.Rect> get() = vnModeController.vnRegions

    internal var vnTextColor: VnTextColor

        get() = vnModeController.vnTextColor

        set(v) { vnModeController.vnTextColor = v }

    internal var vnFontSizeOverride: Float

        get() = vnModeController.vnFontSizeOverride

        set(v) { vnModeController.vnFontSizeOverride = v }

    internal var vnTextAlign: Int

        get() = vnModeController.vnTextAlign

        set(v) { vnModeController.vnTextAlign = v }

    internal var vnRealtimeEnabled: Boolean

        get() = vnModeController.vnRealtimeEnabled

        set(v) { vnModeController.vnRealtimeEnabled = v }

    internal var vnRealtimeIntervalMs: Long

        get() = vnModeController.vnRealtimeIntervalMs

        set(v) { vnModeController.vnRealtimeIntervalMs = v }

    internal var vnEnFusion: Boolean

        get() = vnModeController.vnEnFusion

        set(v) { vnModeController.vnEnFusion = v }

    internal var vnAutoRetranslate: Boolean

        get() = vnModeController.vnAutoRetranslate

        set(v) { vnModeController.vnAutoRetranslate = v }

    private var vnLastOcrText: String

        get() = vnModeController.vnLastOcrText

        set(v) { vnModeController.vnLastOcrText = v }

    private fun bubbleTypefaceFor(type: com.mangatranslator.bubble.BubbleType) = bubbleOverlayRenderer.bubbleTypefaceFor(type)

    internal fun bubbleFontSizePrefsKey(type: com.mangatranslator.bubble.BubbleType, style: Int = bubbleOverlayRenderer.getBubbleFontStyle(type)) = bubbleOverlayRenderer.bubbleFontSizePrefsKey(type, style)

    internal fun legacyBubbleFontSizePrefsKey(type: com.mangatranslator.bubble.BubbleType) = "bubble_font_size_${type.name.lowercase()}"

    internal fun bubbleFontSizeOverrideFor(type: com.mangatranslator.bubble.BubbleType) = bubbleOverlayRenderer.bubbleFontSizeOverrideFor(type)

    internal fun rebuildTypeface(type: com.mangatranslator.bubble.BubbleType) = bubbleOverlayRenderer.rebuildTypeface(type)

    @Volatile internal var currentTargetLanguage = com.mangatranslator.translate.TargetLanguage.VIETNAMESE

    internal val tapHandler = Handler(Looper.getMainLooper())

    // Top inset (status bar + display cutout) for overlay coordinate correction.

    // On Realme UI (and many OEM ROMs), TYPE_APPLICATION_OVERLAY y=0 starts

    // BELOW the status bar, but VirtualDisplay captures from the physical screen top.

    // We subtract this value from rect.top when rendering overlays.

    // Height of the status bar in pixels.

    // TYPE_APPLICATION_OVERLAY y=0 starts BELOW the status bar;

    // VirtualDisplay screenshot y=0 starts at the PHYSICAL screen top.

    // All conversions: physical_y = overlay_y + overlayTopInset

    // Using the "status_bar_height" resource — more reliable on OEM ROMs (Realme UI)

    // than WindowInsets API which can return 0 on some devices.

    internal val overlayTopInset: Int
        get() {
            if (::windowManager.isInitialized) {
                val inset = windowManager.currentWindowMetrics.windowInsets
                    .getInsetsIgnoringVisibility(android.view.WindowInsets.Type.statusBars()).top
                if (inset > 0) return inset
            }
            val id = resources.getIdentifier("status_bar_height", "dimen", "android")
            return if (id > 0) resources.getDimensionPixelSize(id) else 80  // 80px fallback
        }

    // Height of the system navigation bar (back/home/recents buttons) using WindowMetrics/WindowInsets (minSdk 31).

    internal val overlayBottomInset: Int
        get() {
            if (::windowManager.isInitialized) {
                val inset = windowManager.currentWindowMetrics.windowInsets
                    .getInsetsIgnoringVisibility(android.view.WindowInsets.Type.navigationBars()).bottom
                if (inset > 0) return inset
            }
            val id = resources.getIdentifier("navigation_bar_height", "dimen", "android")
            return if (id > 0) resources.getDimensionPixelSize(id) else 0
        }

    // Coroutine scope tied to service lifecycle

    internal val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // Track pipeline state — @Volatile: written on Default, read on Main

    @Volatile internal var isProcessing = false

    @Volatile internal var isInitializing = false

    @Volatile internal var ocrOnlyMode = false

    @Volatile internal var useCache = true

    private var lastScreenWidth = 0
    private var lastScreenHeight = 0

    private fun currentScreenBounds(): Pair<Int, Int> {
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            val b = windowManager.currentWindowMetrics.bounds
            b.width().coerceAtLeast(1) to b.height().coerceAtLeast(1)
        } else {
            displayMetrics.widthPixels.coerceAtLeast(1) to displayMetrics.heightPixels.coerceAtLeast(1)
        }
    }

    // Service Lifecycle

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {

        // Handle notification quick actions

        when (intent?.action) {

            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }

            ACTION_SETTINGS -> {
                if (!::windowManager.isInitialized) { stopSelf(); return START_NOT_STICKY }
                tapHandler.post { if (!isInitializing) showQuickPanel() }
                return START_NOT_STICKY
            }

            ACTION_SCAN_ZONE -> {
                if (!::windowManager.isInitialized) { stopSelf(); return START_NOT_STICKY }
                tapHandler.post { showDetectZoneSetup() }
                return START_NOT_STICKY
            }

            ACTION_QUICK -> {
                if (!::windowManager.isInitialized) { stopSelf(); return START_NOT_STICKY }
                tapHandler.post { if (!isInitializing) showQuickPanel() }
                return START_NOT_STICKY
            }

            ACTION_TOGGLE_BUBBLE -> {
                if (!::windowManager.isInitialized) { stopSelf(); return START_NOT_STICKY }
                overlayNotifManager.bubbleEnabled = !overlayNotifManager.bubbleEnabled
                overlayNotifManager.refreshNotification()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_PANEL -> {
                if (!::windowManager.isInitialized) { stopSelf(); return START_NOT_STICKY }
                overlayNotifManager.panelEnabled = !overlayNotifManager.panelEnabled
                overlayNotifManager.refreshNotification()
                return START_NOT_STICKY
            }

            ACTION_IMPORT_FONT -> {
                val paths = intent.getStringArrayListExtra(EXTRA_FONT_PATHS) ?: return START_NOT_STICKY
                if (!::windowManager.isInitialized) {
                    paths.forEach { p ->
                        runCatching {
                            val f = java.io.File(p)
                            if (f.exists() && f.parentFile == cacheDir) f.delete()
                        }
                    }
                    stopSelf()
                    return START_NOT_STICKY
                }
                val names = intent.getStringArrayListExtra(EXTRA_FONT_NAMES) ?: return START_NOT_STICKY
                val targetName = intent.getStringExtra(EXTRA_FONT_TARGET_TYPE) ?: ""
                serviceScope.launch(Dispatchers.IO) {
                    val imported = mutableListOf<String>()
                    paths.forEachIndexed { idx, p ->
                        val staged = java.io.File(p)
                        try {
                            if (staged.exists() && staged.isFile) {
                                val orig = names.getOrNull(idx) ?: staged.name
                                fontManager.importFontFile(staged, orig)?.let { imported.add(it) }
                            }
                        } finally {
                            if (staged.exists() && staged.parentFile == cacheDir) staged.delete()
                        }
                    }
                    withContext(Dispatchers.Main) {
                        if (imported.isNotEmpty()) {
                            val firstKey = imported.first()
                            val tf = typefaceFromName(firstKey)
                            val editType = runCatching { com.mangatranslator.bubble.BubbleType.valueOf(targetName) }
                                .getOrDefault(com.mangatranslator.bubble.BubbleType.DIALOGUE)
                            val targets = if (editType == com.mangatranslator.bubble.BubbleType.NARRATIVE) {
                                listOf(com.mangatranslator.bubble.BubbleType.NARRATIVE, com.mangatranslator.bubble.BubbleType.OUT)
                            } else {
                                listOf(editType)
                            }
                            val editor = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                            targets.forEach { t: com.mangatranslator.bubble.BubbleType ->
                                editor.putString("bubble_font_${t.name.lowercase()}", firstKey)
                                bubbleOverlayRenderer.setBubbleFontBase(t, tf)
                                rebuildTypeface(t)
                            }
                            editor.apply()
                            onFontsChanged?.invoke()
                            val msg = if (imported.size == 1) {
                                UiStrings.s(
                                    "Đã thêm font: ${firstKey.substringBeforeLast('.')}",
                                    "Added font: ${firstKey.substringBeforeLast('.')}"
                                )
                            } else {
                                UiStrings.s(
                                    "Đã thêm ${imported.size} font mới",
                                    "Added ${imported.size} new fonts"
                                )
                            }
                            Toast.makeText(this@OverlayService, msg, Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(
                                this@OverlayService,
                                UiStrings.s("File font không hợp lệ (.ttf / .otf)", "Invalid font file (.ttf / .otf)"),
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
                return START_NOT_STICKY
            }

            ACTION_LOAD_FAN_FILE -> {
                val uriStr  = intent.getStringExtra(EXTRA_FILE_URI) ?: return START_NOT_STICKY
                if (!::windowManager.isInitialized) {
                    runCatching {
                        val f = java.io.File(uriStr)
                        if (f.exists() && f.parentFile == cacheDir) f.delete()
                    }
                    stopSelf()
                    return START_NOT_STICKY
                }
                val series  = intent.getStringExtra(EXTRA_FAN_SERIES)  ?: ""
                val chapter = intent.getStringExtra(EXTRA_FAN_CHAPTER) ?: ""
                if (!isFanManagerInitialized) {
                    fanTranslationManager = com.mangatranslator.translate.FanTranslationManager(this)
                }
                if (series.isNotBlank() && chapter.isNotBlank()) {
                    // Filename matched [Series][Chapter] format — import directly
                    serviceScope.launch(Dispatchers.IO) {
                        val stagedFile = java.io.File(uriStr)
                        val result = try {
                            if (stagedFile.exists() && stagedFile.isFile) {
                                fanTranslationManager.importLocalFile(stagedFile, series, chapter)
                            } else {
                                fanTranslationManager.importFile(android.net.Uri.parse(uriStr), series, chapter)
                            }
                        } finally {
                            if (stagedFile.exists() && stagedFile.parentFile == cacheDir) {
                                stagedFile.delete()
                            }
                        }
                        withContext(Dispatchers.Main) {
                            result.fold(
                                onSuccess = { count ->
                                    getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                                        .putString("fan_series", fanTranslationManager.currentSeries)
                                        .putString("fan_chapter", fanTranslationManager.currentChapter)
                                        .apply()
                                    cachedLayouts = null
                                    cachedFrameHash = 0L
                                    if (fanTranslationMode) showFanChapterNavBar()
                                    Toast.makeText(
                                        this@OverlayService,
                                        UiStrings.fanLoaded(series, chapter, count),
                                        Toast.LENGTH_SHORT
                                    ).show()
                                },
                                onFailure = { e ->
                                    Toast.makeText(this@OverlayService, UiStrings.importError(e.message), Toast.LENGTH_LONG).show()
                                }
                            )
                        }
                    }
                } else {
                    // Filename doesn't match — ask user
                    tapHandler.post { showFanImportDialog(uriStr, series, chapter) }
                }
                return START_NOT_STICKY
            }

        }

        // Duplicate-init guard: do not stack duplicate overlays, receivers, or native pipelines.
        val app = application as App
        if (serviceStarted || isInitializing) {
            app.projectionData = null
            Log.w("MangaTranslator", "onStartCommand: already running/initializing, ignoring duplicate start")
            if (::windowManager.isInitialized && floatingButton == null) {
                showFloatingButton()
            }
            overlayNotifManager.refreshNotification()
            return START_NOT_STICKY
        }

        // 1. Validate MediaProjection token BEFORE startForeground(FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        //    (required on Android 14+ to prevent SecurityException when permission token is missing).
        val resultCode = app.projectionResultCode
        val data = app.projectionData
        app.projectionData = null  // clear immediately after use

        if (data == null) {
            showErrorCode(ErrorCode.PROJECTION_STOPPED.code)
            stopSelf()
            return START_NOT_STICKY
        }

        // 2. Start foreground service safely
        createNotificationChannel()
        val notification = buildNotification()

        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID, notification,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Log.e("MangaTranslator", "startForeground failed: ${e.javaClass.simpleName}: ${e.message}", e)
            showErrorCode(ErrorCode.PROJECTION_STOPPED.code)
            stopSelf()
            return START_NOT_STICKY
        }

        // 3. Create MediaProjection safely (null-checked, no !!)
        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = try {
            projectionManager.getMediaProjection(resultCode, data)
        } catch (e: Exception) {
            Log.e("MangaTranslator", "getMediaProjection failed: ${e.javaClass.simpleName}: ${e.message}", e)
            null
        }
        if (proj == null) {
            showErrorCode(ErrorCode.PROJECTION_STOPPED.code)
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
            return START_NOT_STICKY
        }
        mediaProjection = proj

        // 4. Initialize display metrics & mark running
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        displayMetrics = resources.displayMetrics
        val (initW, initH) = currentScreenBounds()
        lastScreenWidth = initW
        lastScreenHeight = initH
        serviceStarted = true
        isRunning = true

        TranslatorTileService.requestUpdate(this)

        // 5. Show floating button immediately, then load models in background
        showFloatingButton()

        // Register screen off receiver once — cancel pipeline khi tắt màn hình
        if (!receiverRegistered) {
            val screenOffFilter = android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_OFF)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenOffReceiver, screenOffFilter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenOffReceiver, screenOffFilter)
            }
            receiverRegistered = true
        }

        // 6. Initialize pipeline off main thread to avoid ANR (38MB ONNX load)
        isInitializing = true

        serviceScope.launch(Dispatchers.Default) {

            try {

                initializePipeline()

                // UI operations (WindowManager) must run on Main thread

                withContext(Dispatchers.Main) {

                    if (detectZoneEnabled) showDetectZoneBorder()

                    if (fanTranslationMode) showFanChapterNavBar()

                }

            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.e("MangaTranslator", "initializePipeline failed: ${e.message}", e)
                withContext(Dispatchers.Main) {
                    showErrorCode(ErrorCode.MODEL_LOADING.code)
                    stopSelf()
                }
            } finally {

                isInitializing = false

            }

        }

        return START_NOT_STICKY

    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {

        super.onConfigurationChanged(newConfig)

        if (!::windowManager.isInitialized) return
        displayMetrics = resources.displayMetrics
        val (newW, newH) = currentScreenBounds()
        val prevW = if (lastScreenWidth > 0) lastScreenWidth else newW
        val prevH = if (lastScreenHeight > 0) lastScreenHeight else newH
        lastScreenWidth = newW
        lastScreenHeight = newH

        // Screen rotated — resize existing VirtualDisplay (Android 14+ compliant)
        if (::screenCaptureService.isInitialized && mediaProjection != null) {
            screenCaptureService.resize(displayMetrics, windowManager)
        }
        bubbleOverlayRenderer.updateDisplayMetrics(displayMetrics)
        vnModeController.updateDisplayMetrics(displayMetrics)

        // Guard against non-rotation config changes (e.g. 180-degree landscape flip, UI mode, keyboard)
        val dimsChanged = (newW != prevW || newH != prevH)
        if (!dimsChanged) return

        // Invalidate frame cache — portrait hash/layouts are wrong for landscape
        cachedFrameHash = 0L
        cachedLayouts = null
        clearCachedMasks()

        // Stale overlays have wrong coordinates → clear them
        cleanup()

        // Rescale Detect Zone, Floating Button, VN Mode (separate Portrait/Landscape slots), and QuickPanel
        detectZoneController.rescaleOnRotation(prevH, newH)
        floatingButtonController.onScreenSizeChanged(prevW, prevH, newW, newH, displayMetrics)
        vnModeController.onScreenSizeChanged(prevW, prevH, newW, newH)
        quickPanelController.onScreenSizeChanged()

        // Redraw zone border at correct position for new orientation
        if (detectZoneEnabled) showDetectZoneBorder()

    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (App.shouldTrimMemory(level)) {
            clearCachedMasks()
            cachedLayouts = null
            cachedFrameHash = 0L
            fontLayoutCache.evictAll()
            releaseInactiveOcrIfTrulyIdle()
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        clearCachedMasks()
        cachedLayouts = null
        cachedFrameHash = 0L
        fontLayoutCache.evictAll()
        releaseInactiveOcrIfTrulyIdle()
    }

    private fun releaseInactiveOcrIfTrulyIdle() {
        if (!isRunning || isProcessing || isInitializing || activeJob?.isActive == true || !::ocrRouter.isInitialized) return
        serviceScope.launch(Dispatchers.Default) {
            synchronized(nativeTeardownLock) {
                if (isRunning && !isProcessing && !isInitializing && activeJob?.isActive != true) {
                    runCatching { ocrRouter.releaseInactiveSessions() }
                }
            }
        }
    }

    override fun onDestroy() {

        isRunning = false
        serviceStarted = false

        TranslatorTileService.requestUpdate(this)

        clearCachedMasks()

        cachedLayouts = null

        cachedFrameHash = 0L

        tapHandler.removeCallbacksAndMessages(null)

        if (::windowManager.isInitialized) {
            cleanup()
            dismissFloatingMenu()
            hideProcessingIndicator()
            hideFanChapterNavBar()
            vnModeController.forceDestroy()
            removeSelectionTouchOverlay()
            detectZoneController.detectZoneBorder?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }
            floatingButton?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }
        }

        if (receiverRegistered) {
            try { unregisterReceiver(screenOffReceiver) } catch (_: Exception) {}
            receiverRegistered = false
        }

        // Cancel active work & wait briefly on a dedicated teardown thread before closing native ONNX/LiteRT sessions
        val jobToCancel = activeJob
        activeJob = null
        jobToCancel?.cancel()
        val scopeJob = serviceScope.coroutineContext[Job]
        serviceScope.cancel()

        val scs = if (::screenCaptureService.isInitialized) screenCaptureService else null
        val det = if (::mangaVisionDetector.isInitialized) mangaVisionDetector else null
        val inp = if (::bubbleInpaintPipeline.isInitialized) bubbleInpaintPipeline else null
        val hayai = if (::hayaiOcrEngine.isInitialized) hayaiOcrEngine else null
        val paddle = if (::paddleOcrEngine.isInitialized) paddleOcrEngine else null
        val charspot = if (::charspotOcrEngine.isInitialized) charspotOcrEngine else null
        val gemma = if (::localGemmaClient.isInitialized) localGemmaClient else null
        val proj = mediaProjection
        mediaProjection = null

        if (scs != null || det != null || inp != null || hayai != null || paddle != null || charspot != null || gemma != null || proj != null) {
            Thread({
                synchronized(nativeTeardownLock) {
                    runCatching {
                        runBlocking {
                            withTimeoutOrNull(2500L) {
                                jobToCancel?.join()
                                scopeJob?.join()
                            }
                        }
                    }
                    runCatching { scs?.stop() }
                    runCatching { det?.close() }
                    runCatching { inp?.close() }
                    runCatching { hayai?.close() }
                    runCatching { paddle?.close() }
                    runCatching { charspot?.close() }
                    runCatching { gemma?.close() }
                    runCatching { proj?.stop() }
                }
            }, "OverlayTeardown").apply { isDaemon = true }.start()
        }

        super.onDestroy()

    }

    // Initialization

    private fun initializePipeline() = initializePipelineExt()

    internal fun loadSettings() = loadSettingsExt()

    // Notification

        private fun createNotificationChannel() = overlayNotifManager.createNotificationChannel()

    private fun buildNotification(): Notification = overlayNotifManager.buildNotification()

    internal fun refreshNotification() = overlayNotifManager.refreshNotification()

    // Floating Button

    // Tap × 1    → dịch toàn trang (hành động phổ biến nhất)

    // Kéo        → di chuyển icon

    // Giữ 400ms  → mini action bar

    /** Sync the main button text + color to the current selectedLanguage. Thread-safe. */
    fun updateLangButton() {
        floatingButtonController.updateLangButton()
        floatingButtonController.updateButtonColor()
    }

    @SuppressLint("ClickableViewAccessibility")

        private fun showFloatingButton() = floatingButtonController.showFloatingButton()

    private fun dismissMiniActionBar() {

        floatingMenu?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }

        floatingMenu = null

    }

        private fun dismissFloatingMenu() = floatingButtonController.dismissFloatingMenu()

    @SuppressLint("ClickableViewAccessibility")

    internal fun showFanImportDialog(uriStr: String, prefillSeries: String, prefillChapter: String) = showFanImportDialogExt(uriStr, prefillSeries, prefillChapter)

    // Translation Pipeline

    internal fun showProcessingIndicator(deferVisual: Boolean = false, initialPercent: Int = 0) =
        pipelineStateController.showProcessingIndicator(deferVisual, initialPercent)

    internal fun revealProcessingIndicator(percent: Int = 10, ceiling: Int = percent) =
        pipelineStateController.revealProcessingIndicator(percent, ceiling)

    internal fun updatePipelineProgress(percent: Int, ceiling: Int = percent) =
        pipelineStateController.updateProgress(percent, ceiling)

    internal fun hideProcessingIndicator() = pipelineStateController.hideProcessingIndicator()

    private fun showCancelTouchOverlay() = pipelineStateController.showCancelTouchOverlay()

    private fun hideCancelTouchOverlay() = pipelineStateController.hideCancelTouchOverlay()

    internal fun hideFanChapterNavBar() = hideFanChapterNavBarExt()

    internal fun showFanChapterNavBar() = showFanChapterNavBarExt()

    private fun startTranslationPipeline() = translationPipelineController.startPipeline()

    /**

     * OCR Test Mode — vẽ TẤT CẢ debug boxes lên 1 custom View duy nhất.

     * onDraw canvas dùng cùng tọa độ với window (FLAG_LAYOUT_IN_SCREEN + TOP|START),

     * khớp hoàn toàn với renderBubbleOverlayAt — không bị lệch.

     */

    internal fun drawDebugOverlays(panelBoxes: List<Rect>, bubbleBoxes: List<com.mangatranslator.bubble.BubbleInfo>, textBoxes: List<Rect>, comicMode: Boolean) = debugOverlayController.drawDebugOverlays(panelBoxes, bubbleBoxes, textBoxes, comicMode)

    /**

     * Vẽ 1 debug box: ImageView kích thước = box, vẽ border + badge bằng Canvas bên trong.

     * Định vị bằng x/y trực tiếp trong LayoutParams — cùng cơ chế với renderMaskOverlays.

     *

     * @param strokeColor màu viền (ARGB fully opaque recommended)

     * @param badgeColor  màu nền badge (thường đậm hơn strokeColor)

     * @param dashed      true = nét đứt, false = nét liền

     */

    internal fun drawDebugBox(box: Rect, strokeColor: Int, badgeColor: Int = strokeColor, label: String, strokeDp: Int, badgeRight: Boolean, dashed: Boolean = false) = debugOverlayController.drawDebugBox(box, strokeColor, badgeColor, label, strokeDp, badgeRight, dashed)

    // Overlay Rendering

    /**

     * Render segmentation mask bitmaps as semi-transparent overlays under the OCR text.

     * OVAL bubbles → red mask, SQUARE/OUT → blue mask.

     * Added to activeOverlays so they're cleaned up with the rest of the overlays.

     */

    /**

     * Classify text blocks that YOLO didn't detect as a bubble.

     * YOLO misses rectangular boxes common in manhwa/webtoon — use rect dimensions as heuristic:

     *   - Wide caption bar (>80% screen width, short) → OUT

     *   - Roughly square or portrait, modest width     → SQUARE (thought/narration box)

     *   - Small/narrow block                           → OVAL (likely small speech bubble)

     */

        internal fun renderBubbleOverlay(rect: Rect, translatedText: String, isDark: Boolean = false, bubbleType: com.mangatranslator.bubble.BubbleType = com.mangatranslator.bubble.BubbleType.DIALOGUE) = bubbleOverlayRenderer.renderBubbleOverlay(rect, translatedText, isDark, bubbleType)

        /** Region selection: render overlay at selection rect, positioned from bottom */
        internal fun renderRegionOverlay(rect: Rect, text: String, isDark: Boolean) {
            val layouts = bubbleOverlayRenderer.buildLayouts(rect, text, isDark, com.mangatranslator.bubble.BubbleType.NARRATIVE)
            layouts.forEach { layout ->
                val forced = layout.copy(x = rect.left, w = rect.width(), h = rect.height())
                val params = WindowManager.LayoutParams(
                    forced.w, forced.h,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    android.graphics.PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = android.view.Gravity.TOP or android.view.Gravity.START
                    x = forced.x; y = rect.top + overlayTopInset
                }
                Log.d("RegionSelect", "renderRegion TOP x=${forced.x} y=${rect.top} w=${forced.w} h=${forced.h} rect=$rect")
                bubbleOverlayRenderer.renderBubbleOverlayAt(forced, overrideParams = params)
            }
        }

    internal fun renderBubbleOverlayAt(
        l: OverlayLayout,
        container: android.widget.FrameLayout? = null,
        containerOffsetY: Int = 0,
        layerContainer: BubbleOverlayRenderer.OverlayLayerContainer? = null
    ): BubbleOverlayRenderer.RenderedBubbleViews =
        bubbleOverlayRenderer.renderBubbleOverlayAt(l, container, containerOffsetY, layerContainer = layerContainer)

        private fun renderVnTextOverlay(rect: Rect, text: String, isDark: Boolean) = vnModeController.renderVnTextOverlay(rect, text, isDark)

    private val fontLayoutCache = android.util.LruCache<String, Pair<Float, Int>>(1000)

    private val fontScalePaint = TextPaint()

    private val maskPaint = android.graphics.Paint().apply { color = 0xFFFFFFFF.toInt() }

    // Dismiss Layer

    @SuppressLint("ClickableViewAccessibility")

    internal fun showDismissLayer() = pipelineStateController.showDismissLayer()

    private var selectionTouchOverlay: View? = null

    private fun cleanup() = pipelineStateController.cleanup()

    private fun showQuickPanel() = quickPanelController.show()

    fun cancelAllModes() {

        activeJob?.cancel(); activeJob = null; isProcessing = false

        vnModeController.clearSetupView()

        selectionModeActive = false

        removeSelectionTouchOverlay()

        if (vnMode) deactivateVnMode()

        updateButtonColor()

        cleanup()

    }

        internal fun updateButtonColor() = floatingButtonController.updateButtonColor()
        internal fun showErrorCode(code: String) {
            val showBlock = {
                if (::windowManager.isInitialized) {
                    floatingButtonController.showErrorCode(code)
                }
                Toast.makeText(applicationContext, code, Toast.LENGTH_SHORT).show()
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                showBlock()
            } else {
                tapHandler.post(showBlock)
            }
        }

        internal fun loadVnRegions() = vnModeController.loadVnRegions()

        internal fun saveVnRegions() = vnModeController.saveVnRegions()

        private fun startVnMode() = vnModeController.startVnMode()

    /** Người dùng điều chỉnh vùng hiển thị thoại VN - hỗ trợ tạo nhiều vùng. */

        internal fun showVnRegionSetup(regionIndex: Int = -1, isSubcall: Boolean = false) = vnModeController.showVnRegionSetup(regionIndex, isSubcall)

        private fun activateVnMode() = vnModeController.activateVnMode()

        internal fun deactivateVnMode() = vnModeController.deactivateVnMode()

        private fun handleVnTap() = vnModeController.handleVnTap()

        internal fun showDetectZoneSetup() = detectZoneController.showDetectZoneSetup()

    /**

     * Try every preprocessing combination until OCR returns non-empty text.

     * Order: fast/likely first, slow/unlikely last.

     * Used for manual region selection where we KNOW text exists.

     */

    private fun processSelectedRegion(rect: Rect) {
        Log.d("RegionSelect", "selection rect=$rect (${rect.width()}x${rect.height()})")
        // Cancel previous pipeline nếu đang chạy
        activeJob?.cancel()
        activeJob = null
        isProcessing = true

        activeJob = serviceScope.launch(Dispatchers.Default) {
            val thisJob = coroutineContext[kotlinx.coroutines.Job]
            var _fullBitmap: android.graphics.Bitmap? = null

            withContext(Dispatchers.Main) { showProcessingIndicator(deferVisual = true) }

            try {
                kotlinx.coroutines.delay(36)
                val fullBitmap = screenCaptureService.captureScreen()
                _fullBitmap = fullBitmap
                revealProcessingIndicator(12, ceiling = 45)
                Log.d("RegionSelect", "bitmap=${fullBitmap.width}x${fullBitmap.height}")

                // Overlay coords (y=0 dưới status bar) → bitmap physical coords (y=0 trên cùng)
                val targetRect = Rect(rect.left, rect.top + overlayTopInset, rect.right, rect.bottom + overlayTopInset)
                val crop = fullBitmap.safeCrop(targetRect)
                fullBitmap.recycle()
                if (crop == null) {
                    withContext(Dispatchers.Main) {
                        showErrorCode(com.mangatranslator.model.ErrorCode.CAPTURE_FAILED.code)
                    }
                    return@launch
                }

                // For manual selection: user confirmed there IS text → try every preprocessing
                // until we get something usable. No TextValidator filter (user chose this region).
                val dark: Boolean
                val ocrText = try {
                    dark = crop.isDark()
                    tryAllPreprocessings(crop)
                } finally {
                    if (!crop.isRecycled) crop.recycle()
                }

                if (ocrText.isBlank()) {
                    withContext(Dispatchers.Main) {
                        showErrorCode(com.mangatranslator.model.ErrorCode.OCR_EMPTY.code)
                    }
                    return@launch
                }

                if (ocrOnlyMode) {
                    updatePipelineProgress(100)
                    // OCR test mode: show raw OCR text without translating
                    withContext(Dispatchers.Main) {
                        renderRegionOverlay(rect, "[OCR] $ocrText", dark)
                        showDismissLayer()
                    }
                } else {
                    updatePipelineProgress(52, ceiling = 92)
                    val translation = translationRouter.translateBatch(listOf(ocrText))
                        .firstOrNull()?.takeIf { it.isNotBlank() }
                    if (translation == null) {
                        withContext(Dispatchers.Main) {
                            val errCode = translationRouter.lastFailureCode
                                ?: com.mangatranslator.model.ErrorCode.TRANSLATION_FAILED.code
                            showErrorCode(errCode)
                        }
                        return@launch
                    }

                    updatePipelineProgress(100)
                    withContext(Dispatchers.Main) {
                        renderRegionOverlay(rect, translation, dark)
                        showDismissLayer()
                    }
                }

            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e("MangaTranslator", "processSelectedRegion failed: ${e.message}", e)
                withContext(Dispatchers.Main) {
                    val errCode = com.mangatranslator.model.ErrorCode.fromThrowable(e).code
                    showErrorCode(errCode)
                }
            } finally {
                // Cleanup bitmap nếu chưa recycle
                _fullBitmap?.let { if (!it.isRecycled) it.recycle() }

                if (activeJob === thisJob) {
                    isProcessing = false; activeJob = null
                }

                withContext(NonCancellable + Dispatchers.Main) { hideProcessingIndicator() }

            }

        }

    }

        internal fun listAvailableFonts(): List<Pair<String, String>> = fontManager.listAvailableFonts()

    /**

     * Gộp các text block gần nhau thành 1 (dành cho chữ Nhật dọc nhiều cột).

     * Union-Find: block nào cách nhau < gapPx pixel đều được gộp chung.

     * Thứ tự đọc: phải → trái (Japanese), trên → dưới.

     */

    internal fun deduplicateBlocks(blocks: List<Pair<Rect, String>>): List<Pair<Rect, String>> {

        val keep = mutableListOf<Pair<Rect, String>>()

        for (b in blocks) {

            val duplicate = keep.find { overlapRatio(b.first, it.first) > 0.5f }

            if (duplicate == null) {

                keep.add(b)

            } else {

                if (b.second.length > duplicate.second.length) {

                    keep.remove(duplicate)

                    keep.add(b)

                }

            }

        }

        return keep

    }

    internal fun mergeNearbyBlocks(

        blocks: List<Pair<Rect, String>>,

        gapPx: Int = 30,

        bubbleRects: List<Rect> = emptyList()

    ): List<Pair<Rect, String>> {

        if (blocks.size <= 1) return blocks

        val n = blocks.size

        val parent = IntArray(n) { it }
        val compRect = Array(n) { Rect(blocks[it].first) }

        fun find(i: Int): Int {

            var x = i

            while (parent[x] != x) { parent[x] = parent[parent[x]]; x = parent[x] }

            return x

        }

        for (i in 0 until n) {

            for (j in i + 1 until n) {

                val a = blocks[i].first; val b = blocks[j].first

                val hGap = maxOf(0, maxOf(a.left, b.left) - minOf(a.right, b.right))

                val vGap = maxOf(0, maxOf(a.top, b.top) - minOf(a.bottom, b.bottom))

                if (hGap < gapPx && vGap < gapPx) {
                    val ri = find(i); val rj = find(j)
                    if (ri != rj && !com.mangatranslator.bubble.NestedBubbleFilter.unionCrossesAnyBubble(compRect[ri], compRect[rj], bubbleRects)) {
                        parent[ri] = rj
                        compRect[rj].union(compRect[ri])
                    }
                }

            }

        }

        val groups = mutableMapOf<Int, MutableList<Int>>()

        for (i in 0 until n) groups.getOrPut(find(i)) { mutableListOf() }.add(i)

        return groups.values.map { indices ->

            val sorted = indices.sortedWith(

                compareByDescending<Int> { blocks[it].first.left }

                    .thenBy { blocks[it].first.top }

            )

            val merged = Rect(

                indices.minOf { blocks[it].first.left },

                indices.minOf { blocks[it].first.top },

                indices.maxOf { blocks[it].first.right },

                indices.maxOf { blocks[it].first.bottom }

            )

            // Join blocks: if previous block ends with "-" it's an OCR line-break hyphen

            // ("wor-" + "king" → "working"), drop the hyphen and join directly.

            val uniqueParts = sorted.map { blocks[it].second.trim() }.filter { it.isNotBlank() }.distinct()

            val joined = uniqueParts.fold("") { acc, part ->

                if (acc.endsWith("-")) acc.dropLast(1) + part.trimStart()

                else acc + part

            }

            Pair(merged, joined)

        }

    }

    /** Tỉ lệ diện tích giao nhau / diện tích rect nhỏ hơn. */

    internal fun overlapRatio(a: Rect, b: Rect): Float {

        val left   = maxOf(a.left, b.left)

        val top    = maxOf(a.top, b.top)

        val right  = minOf(a.right, b.right)

        val bottom = minOf(a.bottom, b.bottom)

        if (right <= left || bottom <= top) return 0f

        val inter = ((right - left) * (bottom - top)).toFloat()

        val aArea = (a.width() * a.height()).toFloat()

        val bArea = (b.width() * b.height()).toFloat()

        val minArea = minOf(aArea, bArea)

        return if (minArea == 0f) 0f else inter / minArea

    }

    /** Returns the floating button rect in VirtualDisplay (screen-capture) coordinates. */

    private fun floatingButtonScreenRect(): Rect? {

        val bp = floatingButtonParams ?: return null

        val x = bp.x

        val y = bp.y + overlayTopInset

        val size = dpToPx(48)

        return Rect(x, y, x + size, y + size)

    }

    /**

     * Paint white over the floating button area in the captured bitmap so OCR never

     * reads "JP" / "EN" as manga text. The button is a persistent overlay visible in

     * every screen capture — without this, the engine text appears as a detected bubble.

     */

    private fun maskFloatingButtonArea(bitmap: android.graphics.Bitmap) {

        val bp = floatingButtonParams ?: return

        if (!bitmap.isMutable) return

        val canvas = android.graphics.Canvas(bitmap)

        val x = bp.x.toFloat().coerceAtLeast(0f)

        val y = (bp.y + overlayTopInset).toFloat().coerceAtLeast(0f)

        val size = dpToPx(48).toFloat()

        canvas.drawRect(x, y, (x + size).coerceAtMost(bitmap.width.toFloat()),

                               (y + size).coerceAtMost(bitmap.height.toFloat()), maskPaint)

    }

    /** Split a sorted list into groups separated by gaps larger than minGap. */

    private fun <T> splitByGaps(

        sorted: List<T>,

        getStart: (T) -> Int,

        getEnd: (T) -> Int,

        minGap: Int

    ): List<List<T>> {

        if (sorted.isEmpty()) return emptyList()

        val groups = mutableListOf<MutableList<T>>()

        var current = mutableListOf(sorted[0])

        for (i in 1 until sorted.size) {

            val gap = getStart(sorted[i]) - current.maxOf { getEnd(it) }

            if (gap > minGap) { groups.add(current); current = mutableListOf() }

            current.add(sorted[i])

        }

        groups.add(current)

        return groups

    }

    /**

     * Normalize OCR text before sending to translation.

     *

     * Fixes applied in order:

     * 1. Line-break hyphens: "wor-\nking" → "working" (must run before newline join).

     * 2. Join newlines (vertical JP OCR may output \n between columns).

     * 3. D↔0 confusion in English: ML Kit confuses the digit 0 with the letter D/O

     *    in stylized manga fonts — fix obvious cases before sending to the AI.

     */

    /** Fan translation with AI fallback: matched entries use fan TL, unmatched go through AI. */

    internal suspend fun fanTranslateMixed(

        valid: List<OcrResult>, labeledTexts: List<String>

    ): List<String> {

        val fanResults = valid.map { fanTranslationManager.findTranslation(cleanForTranslation(it.text)) }

        if (fanResults.all { it != null }) return fanResults.map { it!! }

        val aiIndices = fanResults.indices.filter { fanResults[it] == null }

        val aiTexts = aiIndices.map { labeledTexts[it] }

        val aiResults = translationRouter.translateBatch(aiTexts)

        val mixed = fanResults.toMutableList<String?>()

        aiIndices.forEachIndexed { fi, origIdx -> mixed[origIdx] = aiResults.getOrElse(fi) { "" } }

        return mixed.map { it ?: "" }

    }

    internal fun dpToPx(dp: Int): Int {

        return TypedValue.applyDimension(

            TypedValue.COMPLEX_UNIT_DIP,

            dp.toFloat(),

            displayMetrics

        ).toInt()

    }

}

