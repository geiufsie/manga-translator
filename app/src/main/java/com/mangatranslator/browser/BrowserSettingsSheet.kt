package com.mangatranslator.browser

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.mangatranslator.bubble.BubbleType
import com.mangatranslator.inpaint.BubbleInpaintPipeline
import com.mangatranslator.ocr.SourceLanguage
import com.mangatranslator.service.FontManager
import com.mangatranslator.service.QuickPanelController
import com.mangatranslator.service.QuickPanelLayoutHelper
import com.mangatranslator.service.QuickPanelTabHost
import com.mangatranslator.service.QuickPanelUiKit
import com.mangatranslator.service.buildContextTab
import com.mangatranslator.service.buildEngineTab
import com.mangatranslator.service.buildSettingsTab
import com.mangatranslator.service.buildWordReplacementManager
import com.mangatranslator.translate.CloudflareTranslateClient
import com.mangatranslator.translate.EngineStats
import com.mangatranslator.translate.GeminiTranslateClient
import com.mangatranslator.translate.GoogleTranslateClient
import com.mangatranslator.translate.GroqTranslateClient
import com.mangatranslator.translate.LocalGemmaModelDownloader
import com.mangatranslator.translate.LocalGemmaTranslateClient
import com.mangatranslator.translate.NvidiaNimTranslateClient
import com.mangatranslator.translate.TargetLanguage
import com.mangatranslator.translate.TranslationEngine
import com.mangatranslator.translate.WordReplacementManager
import com.mangatranslator.translate.WordReplacementRule
import com.mangatranslator.util.UiStrings
import com.mangatranslator.util.loadCloudflareKeys
import com.mangatranslator.util.loadGeminiKeys
import com.mangatranslator.util.loadGroqKeys
import com.mangatranslator.util.loadNvidiaKeys
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDate
import kotlin.math.abs

/**
 * Monochrome dark 5-tab settings bottom sheet for [BrowserActivity] (and [ReaderActivity]).
 * Reuses Quick Panel's `"Dịch"`, `"Ngữ cảnh"`, `"Hiển thị"`, and `"Từ điển thay thế"` UI via
 * [QuickPanelTabHost] (`isBrowserMode = true`), paired with browser-specific `"Mạng"` and
 * `"Trình duyệt"` tabs.
 */
object BrowserSettingsSheet {

    const val TAB_TRANSLATE = 0
    const val TAB_CONTEXT = 1
    const val TAB_DISPLAY = 2
    const val TAB_NETWORK = 3
    const val TAB_BROWSER = 4
    const val PRETRANSLATE_LABEL = "Dịch trước 5 trang"
    val TAB_LABELS = listOf("Dịch", "Ngữ cảnh", "Hiển thị", "Mạng", "Trình duyệt")

    private val gemmaInitLock = Any()
    private val gemmaDownloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var sharedGemmaClient: LocalGemmaTranslateClient? = null

    @Volatile
    private var sharedGemmaDownloader: LocalGemmaModelDownloader? = null

    private fun ensureGemmaHolder(appContext: Context): Pair<LocalGemmaTranslateClient, LocalGemmaModelDownloader> {
        val existingClient = sharedGemmaClient
        val existingDownloader = sharedGemmaDownloader
        if (existingClient != null && existingDownloader != null) {
            return existingClient to existingDownloader
        }
        synchronized(gemmaInitLock) {
            val prefs = appContext.getSharedPreferences(BrowserStorage.PREFS_NAME, Context.MODE_PRIVATE)
            val client = sharedGemmaClient ?: LocalGemmaTranslateClient(appContext, prefs).also {
                sharedGemmaClient = it
            }
            val downloader = sharedGemmaDownloader ?: LocalGemmaModelDownloader(client, gemmaDownloadScope).also {
                sharedGemmaDownloader = it
            }
            return client to downloader
        }
    }

    fun show(
        activity: Activity,
        scope: CoroutineScope,
        onNetworkChanged: (NetworkSettings) -> Unit = {},
        onTranslationSettingsChanged: () -> Unit = {},
        onInlineTranslateChanged: (Boolean) -> Unit = {},
        onPretranslateChanged: (Boolean) -> Unit = {},
        onAdBlockChanged: (Boolean) -> Unit = {},
        onClearSiteData: (() -> Unit)? = null,
        onLaunchOverlay: (() -> Unit)? = null,
        expandNetwork: Boolean = false
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val appContext = activity.applicationContext
        val prefs = appContext.getSharedPreferences(BrowserStorage.PREFS_NAME, Context.MODE_PRIVATE)
        val density = activity.resources.displayMetrics.density
        val dp = { v: Int -> (v * density).toInt() }
        val pxFn = dp
        val kit = QuickPanelUiKit(activity, dp)
        val fontManager = FontManager(activity)
        val cache = ReaderTranslationCache(File(activity.cacheDir, "reader_translated"))
        val (gemmaClient, gemmaDownloader) = ensureGemmaHolder(appContext)

        var pendingTranslationConfigRefresh = false
        var dismissPopupAction: (() -> Boolean)? = null
        var closeSubpageAction: (() -> Boolean)? = null
        var openWordReplacementManagerAction: ((() -> Unit) -> Unit)? = null
        var headerRefreshAction: (() -> Unit)? = null
        var isDismissing = false

        fun flushPendingConfigRefresh() {
            if (pendingTranslationConfigRefresh) {
                pendingTranslationConfigRefresh = false
                onTranslationSettingsChanged()
            }
        }

        val googleClientInstance = GoogleTranslateClient().apply {
            forceOffline = prefs.getBoolean("google_force_offline", false)
            sourceLanguage = when (prefs.getString("source_language", "JP")) {
                "EN" -> SourceLanguage.ENGLISH
                "CN" -> SourceLanguage.CHINESE
                "KR" -> SourceLanguage.KOREAN
                else -> SourceLanguage.JAPANESE
            }
            targetLanguage = TargetLanguage.fromPref(prefs.getString("target_language", "VN"))
        }

        val host = object : QuickPanelTabHost {
            override val context: Context get() = activity
            override val prefs: SharedPreferences get() = prefs
            override val kit: QuickPanelUiKit get() = kit
            override val scope: CoroutineScope get() = scope
            override val isBrowserMode: Boolean get() = true

            override fun dpToPx(dp: Int): Int = pxFn(dp)

            override var sourceLanguage: SourceLanguage
                get() = when (prefs.getString("source_language", "JP")) {
                    "EN" -> SourceLanguage.ENGLISH
                    "CN" -> SourceLanguage.CHINESE
                    "KR" -> SourceLanguage.KOREAN
                    else -> SourceLanguage.JAPANESE
                }
                set(value) {
                    val code = when (value) {
                        SourceLanguage.JAPANESE -> "JP"
                        SourceLanguage.ENGLISH -> "EN"
                        SourceLanguage.CHINESE -> "CN"
                        SourceLanguage.KOREAN -> "KR"
                    }
                    prefs.edit().putString("source_language", code).apply()
                    googleClientInstance.sourceLanguage = value
                }

            override var targetLanguage: TargetLanguage
                get() = TargetLanguage.fromPref(prefs.getString("target_language", "VN"))
                set(value) {
                    prefs.edit().putString("target_language", value.prefCode).apply()
                    googleClientInstance.targetLanguage = value
                }

            override var activeEngine: TranslationEngine
                get() = when (prefs.getString("translation_engine", "GEMINI")) {
                    "GROQ" -> TranslationEngine.GROQ
                    "CLOUDFLARE" -> TranslationEngine.CLOUDFLARE
                    "NVIDIA_NIM" -> TranslationEngine.NVIDIA_NIM
                    "GOOGLE" -> TranslationEngine.GOOGLE
                    "LOCAL_GEMMA4" -> TranslationEngine.LOCAL_GEMMA4
                    else -> TranslationEngine.GEMINI
                }
                set(value) {
                    prefs.edit().putString("translation_engine", value.name).apply()
                }

            override fun engineSummaryModel(engine: TranslationEngine): String {
                val preferQuality = prefs.getBoolean("prefer_quality_model", false)
                return when (engine) {
                    TranslationEngine.GEMINI ->
                        if (preferQuality) GeminiTranslateClient.MODEL_CHAIN_QUALITY.first()
                        else GeminiTranslateClient.MODEL_CHAIN_SPEED.first()
                    TranslationEngine.GROQ -> {
                        val raw = prefs.getString("groq_model", null)
                        val def = if (preferQuality) GroqTranslateClient.MODEL_70B else GroqTranslateClient.MODEL_8B
                        GroqTranslateClient.sanitizeGroqModel(raw, def)
                    }
                    TranslationEngine.CLOUDFLARE -> {
                        val raw = prefs.getString(CloudflareTranslateClient.PREF_MODEL, null)?.trim()
                        val model = if (!raw.isNullOrBlank()) raw
                        else if (preferQuality) CloudflareTranslateClient.MODEL_QUALITY
                        else CloudflareTranslateClient.MODEL_SPEED
                        model.substringAfterLast('/')
                    }
                    TranslationEngine.NVIDIA_NIM -> {
                        val raw = prefs.getString(NvidiaNimTranslateClient.PREF_MODEL, null)?.trim()
                        val model = if (!raw.isNullOrBlank()) raw
                        else if (preferQuality) NvidiaNimTranslateClient.MODEL_QUALITY
                        else NvidiaNimTranslateClient.MODEL_SPEED
                        model.substringAfterLast('/')
                    }
                    TranslationEngine.GOOGLE -> ""
                    TranslationEngine.LOCAL_GEMMA4 ->
                        if (gemmaClient.hasModel()) UiStrings.s("Sẵn sàng", "Ready")
                        else UiStrings.s("Chưa có file", "No model")
                }
            }

            override fun engineStats(engine: TranslationEngine): EngineStats {
                val stats = EngineStats()
                val today = LocalDate.now().toEpochDay()
                val savedDay = prefs.getLong("stats_day", -1L)
                if (savedDay == today) {
                    stats.ok = prefs.getInt("stats_${engine.name}_ok", 0)
                    stats.fail = prefs.getInt("stats_${engine.name}_fail", 0)
                    stats.total = prefs.getInt("stats_${engine.name}_total", 0)
                    stats.lastError = prefs.getInt("stats_${engine.name}_lerr", 0)
                    stats.lastErrorCode = prefs.getString("stats_${engine.name}_lcode", "") ?: ""
                }
                return stats
            }

            override fun keyCount(engine: TranslationEngine): Int = when (engine) {
                TranslationEngine.GEMINI -> loadGeminiKeys(prefs).size
                TranslationEngine.GROQ -> loadGroqKeys(prefs).size
                TranslationEngine.CLOUDFLARE -> loadCloudflareKeys(prefs).size
                TranslationEngine.NVIDIA_NIM -> loadNvidiaKeys(prefs).size
                TranslationEngine.GOOGLE,
                TranslationEngine.LOCAL_GEMMA4 -> 0
            }

            override fun googleClient(): GoogleTranslateClient = googleClientInstance

            override fun localGemmaClient(): LocalGemmaTranslateClient = gemmaClient

            override fun localGemmaDownloader(): LocalGemmaModelDownloader = gemmaDownloader

            override fun onHeavyModelPreferenceChanged(qualityOn: Boolean) {
                prefs.edit()
                    .putBoolean("prefer_quality_model", qualityOn)
                    .putString(
                        "groq_model",
                        if (qualityOn) GroqTranslateClient.MODEL_70B else GroqTranslateClient.MODEL_8B
                    )
                    .putString(
                        CloudflareTranslateClient.PREF_MODEL,
                        if (qualityOn) CloudflareTranslateClient.MODEL_QUALITY else CloudflareTranslateClient.MODEL_SPEED
                    )
                    .putString(
                        NvidiaNimTranslateClient.PREF_MODEL,
                        if (qualityOn) NvidiaNimTranslateClient.MODEL_QUALITY else NvidiaNimTranslateClient.MODEL_SPEED
                    )
                    .apply()
            }

            override var bubbleDistinctionEnabled: Boolean
                get() = prefs.getBoolean("bubble_distinction_enabled", true)
                set(value) {
                    prefs.edit().putBoolean("bubble_distinction_enabled", value).apply()
                }

            override var streamingEnabled: Boolean
                get() = prefs.getBoolean("streaming_translation", true)
                set(value) {
                    prefs.edit().putBoolean("streaming_translation", value).apply()
                }

            override var useCacheEnabled: Boolean
                get() = prefs.getBoolean("use_cache", true)
                set(value) {
                    prefs.edit().putBoolean("use_cache", value).apply()
                    if (!value) {
                        SharedPageTranslationEngine.clearMangaHistory()
                    }
                }

            override var wordReplacementsEnabled: Boolean
                get() = WordReplacementManager.isEnabled(prefs)
                set(value) {
                    WordReplacementManager.setEnabled(prefs, value)
                }

            override var wordReplacementRules: List<WordReplacementRule>
                get() = WordReplacementManager.loadOrMigrate(prefs)
                set(value) {
                    WordReplacementManager.saveRules(prefs, value)
                }

            override fun clearContextHistory() {
                SharedPageTranslationEngine.clearMangaHistory()
            }

            override fun getFontManager(): FontManager = fontManager

            override fun setBubbleFont(type: BubbleType, key: String, tf: Typeface) {
                if (type == BubbleType.DIALOGUE) {
                    prefs.edit().putString("bubble_font", key).apply()
                }
            }

            override fun getBubbleFontStyle(type: BubbleType): Int =
                prefs.getInt(
                    "bubble_font_style_${type.name.lowercase()}",
                    prefs.getInt("bubble_font_style", Typeface.NORMAL)
                )

            override fun setBubbleFontStyle(type: BubbleType, style: Int) {
                prefs.edit().putInt("bubble_font_style_${type.name.lowercase()}", style).apply()
            }

            override fun getBubbleFontSizeOverride(type: BubbleType): Float = 0f

            override fun setBubbleFontSizeOverride(type: BubbleType, sizeSp: Float) {}

            override var inpaintEnabled: Boolean
                get() = (prefs.getString("bubble_clean_mode", "INPAINT") ?: "INPAINT") == "INPAINT"
                set(value) {
                    prefs.edit().putString("bubble_clean_mode", if (value) "INPAINT" else "BORDER").apply()
                }

            override var inpaintDilatePx: Int
                get() = prefs.getInt("inpaint_dilate_px", BubbleInpaintPipeline.DEFAULT_DILATE_PX)
                    .coerceIn(BubbleInpaintPipeline.MIN_DILATE_PX, BubbleInpaintPipeline.MAX_DILATE_PX)
                set(value) {
                    prefs.edit().putInt(
                        "inpaint_dilate_px",
                        value.coerceIn(BubbleInpaintPipeline.MIN_DILATE_PX, BubbleInpaintPipeline.MAX_DILATE_PX)
                    ).apply()
                }

            override var nightFilterFixEnabled: Boolean
                get() = prefs.getBoolean("night_filter_fix", false)
                set(value) {
                    prefs.edit().putBoolean("night_filter_fix", value).apply()
                }

            override fun setCharacterRelationship(instruction: String, innerThoughts: String) {
                // QuickPanelRelTab already persists character_relationship* & inner_thought_pronouns to prefs.
            }

            override fun onDisplayOrTranslationChanged(coalesce: Boolean) {
                if (coalesce) {
                    pendingTranslationConfigRefresh = true
                } else {
                    pendingTranslationConfigRefresh = false
                    onTranslationSettingsChanged()
                }
            }

            override fun onHeaderNeedsRefresh() {
                headerRefreshAction?.invoke()
            }

            override fun setDismissPopupAction(action: (() -> Boolean)?) {
                dismissPopupAction = action
            }

            override fun openApiManager(onBackRefresh: () -> Unit) {
                BrowserApiKeySheet.show(activity, scope, prefs) {
                    onBackRefresh()
                    onHeaderNeedsRefresh()
                    pendingTranslationConfigRefresh = false
                    onTranslationSettingsChanged()
                }
            }

            override fun openWordReplacementManager(onBackRefresh: () -> Unit) {
                openWordReplacementManagerAction?.invoke(onBackRefresh)
            }
        }

        val dialog = ComponentDialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window?.setDimAmount(0f)
        }

        val hostRoot = FrameLayout(activity).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        var currentSheetMaxH = QuickPanelLayoutHelper.computeSheetMaxHeight(
            activity.resources.displayMetrics.heightPixels
        )

        val scrimView = View(activity).apply {
            setBackgroundColor(kit.SCRIM)
            alpha = 0f
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val sheetContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = kit.topRoundBg(kit.BG, 18)
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                currentSheetMaxH,
                Gravity.BOTTOM
            )
        }

        fun dismissSheet() {
            if (isDismissing) return
            isDismissing = true
            dismissPopupAction?.invoke()
            dismissPopupAction = null
            flushPendingConfigRefresh()
            val targetY = sheetContainer.height.takeIf { it > 0 }?.toFloat() ?: currentSheetMaxH.toFloat()
            scrimView.animate().alpha(0f).setDuration(150L).start()
            sheetContainer.animate()
                .translationY(targetY)
                .setDuration(150L)
                .setInterpolator(AccelerateInterpolator())
                .withEndAction {
                    runCatching {
                        if (dialog.isShowing) dialog.dismiss()
                    }
                }
                .start()
        }

        scrimView.setOnClickListener { dismissSheet() }
        hostRoot.addView(scrimView)

        // Header (Drag handle + title/status summary + close)
        val headerContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val handleStrip = FrameLayout(activity).apply {
            setPadding(0, dp(10), 0, dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            addView(View(activity).apply {
                background = kit.roundBg(kit.HANDLE, 2)
                layoutParams = FrameLayout.LayoutParams(dp(36), dp(4), Gravity.CENTER)
            })
        }
        headerContainer.addView(handleStrip)

        fun currentStatusSummary(): String {
            val src = when (host.sourceLanguage) {
                SourceLanguage.JAPANESE -> "JP"
                SourceLanguage.ENGLISH -> "EN"
                SourceLanguage.CHINESE -> "CN"
                SourceLanguage.KOREAN -> "KR"
            }
            val tgt = host.targetLanguage.shortCode
            val eng = when (host.activeEngine) {
                TranslationEngine.GEMINI -> "Gemini"
                TranslationEngine.GROQ -> "Groq"
                TranslationEngine.CLOUDFLARE -> "Cloudflare"
                TranslationEngine.NVIDIA_NIM -> "NVIDIA NIM"
                TranslationEngine.GOOGLE -> "Google"
                TranslationEngine.LOCAL_GEMMA4 -> "Gemma 4"
            }
            return QuickPanelLayoutHelper.formatStatusSummary(src, tgt, eng)
        }

        val statusSummaryView = TextView(activity).apply {
            text = currentStatusSummary()
            textSize = 11.5f
            setTextColor(kit.MUTED_FG)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) }
        }
        headerRefreshAction = { statusSummaryView.text = currentStatusSummary() }

        val headerLeftGroup = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
            addView(TextView(activity).apply {
                text = "Cài đặt"
                setTextColor(kit.CARD_FG)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                typeface = Typeface.DEFAULT_BOLD
            })
            addView(statusSummaryView)
        }

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(2), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            addView(headerLeftGroup)
            addView(TextView(activity).apply {
                text = "Đóng"
                setTextColor(kit.MUTED_FG)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                background = kit.rippleBg(null, 8)
                setPadding(dp(12), dp(6), dp(4), dp(6))
                setOnClickListener { dismissSheet() }
            })
        }
        headerContainer.addView(headerRow)
        headerContainer.addView(View(activity).apply {
            setBackgroundColor(kit.BORDER)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1)
        })

        // Swipe-down-to-dismiss on drag handle & header left group
        val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop
        var dragStartRawY = 0f
        var isDraggingSheet = false
        var sheetVelTracker: VelocityTracker? = null

        val swipeDownListener = View.OnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartRawY = event.rawY
                    isDraggingSheet = false
                    sheetVelTracker?.recycle()
                    sheetVelTracker = VelocityTracker.obtain().also { it.addMovement(event) }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    sheetVelTracker?.addMovement(event)
                    val dy = event.rawY - dragStartRawY
                    if (!isDraggingSheet && abs(dy) > touchSlop) {
                        isDraggingSheet = true
                    }
                    if (isDraggingSheet) {
                        val clampedDy = dy.coerceAtLeast(0f)
                        sheetContainer.translationY = clampedDy
                        val totalH = sheetContainer.height.coerceAtLeast(1).toFloat()
                        scrimView.alpha = (1f - clampedDy / totalH).coerceIn(0f, 1f)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    sheetVelTracker?.addMovement(event)
                    sheetVelTracker?.computeCurrentVelocity(1000)
                    val vy = sheetVelTracker?.yVelocity ?: 0f
                    sheetVelTracker?.recycle()
                    sheetVelTracker = null

                    val dy = (event.rawY - dragStartRawY).coerceAtLeast(0f)
                    val h = sheetContainer.height.takeIf { it > 0 } ?: currentSheetMaxH
                    if (isDraggingSheet && QuickPanelLayoutHelper.shouldDismissOnSwipe(dy, vy, h)) {
                        dismissSheet()
                    } else {
                        sheetContainer.animate()
                            .translationY(0f)
                            .setDuration(140L)
                            .setInterpolator(DecelerateInterpolator())
                            .start()
                        scrimView.animate().alpha(1f).setDuration(140L).start()
                    }
                    isDraggingSheet = false
                    true
                }
                else -> false
            }
        }
        handleStrip.setOnTouchListener(swipeDownListener)
        headerLeftGroup.setOnTouchListener(swipeDownListener)

        sheetContainer.addView(headerContainer)

        // Body Slot (switches between Main Tabs ScrollView and In-Sheet Word Replacement subpage)
        val bodySlot = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }

        val savedTab = BrowserStorage.getBrowserSettingsTab(prefs)
        var currentTabIdx = if (expandNetwork) {
            TAB_NETWORK
        } else {
            QuickPanelLayoutHelper.clampTabIndex(savedTab, QuickPanelLayoutHelper.BROWSER_TAB_COUNT)
        }
        var onHorizontalSwipeTab: ((Int, Int) -> Unit)? = null

        fun isTouchOnHorizontalChild(view: View, touchX: Float, touchY: Float, rootLoc: IntArray): Boolean {
            if (view.visibility != View.VISIBLE) return false
            val loc = IntArray(2)
            view.getLocationInWindow(loc)
            val left = (loc[0] - rootLoc[0]).toFloat()
            val top = (loc[1] - rootLoc[1]).toFloat()
            if (touchX < left || touchX > left + view.width || touchY < top || touchY > top + view.height) {
                return false
            }
            if (view.tag == QuickPanelController.TAG_NO_TAB_SWIPE) return true
            if (view is SeekBar) return true
            if (view is HorizontalScrollView) return true
            if (view is ViewGroup) {
                for (i in view.childCount - 1 downTo 0) {
                    if (isTouchOnHorizontalChild(view.getChildAt(i), touchX, touchY, rootLoc)) return true
                }
            }
            return false
        }

        val contentArea = object : ScrollView(activity) {
            private var downX = 0f
            private var downY = 0f
            private var isSwipingH = false
            private var ignoreSwipe = false
            private var hVelTracker: VelocityTracker? = null

            private fun resetSwipeTracker(ev: MotionEvent) {
                downX = ev.rawX
                downY = ev.rawY
                isSwipingH = false
                val rootLoc = IntArray(2)
                getLocationInWindow(rootLoc)
                ignoreSwipe = isTouchOnHorizontalChild(this, ev.x, ev.y, rootLoc)
                hVelTracker?.recycle()
                hVelTracker = VelocityTracker.obtain().also { it.addMovement(ev) }
            }

            private fun tryBeginHorizontalSwipe(ev: MotionEvent): Boolean {
                if (ignoreSwipe || isSwipingH) return isSwipingH
                val dx = ev.rawX - downX
                val dy = ev.rawY - downY
                if (abs(dx) > touchSlop && abs(dx) > abs(dy) * 1.35f) {
                    isSwipingH = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                return false
            }

            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> resetSwipeTracker(ev)
                    MotionEvent.ACTION_MOVE -> {
                        hVelTracker?.addMovement(ev)
                        if (tryBeginHorizontalSwipe(ev)) return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        isSwipingH = false
                        hVelTracker?.recycle()
                        hVelTracker = null
                    }
                }
                return super.onInterceptTouchEvent(ev)
            }

            override fun onTouchEvent(ev: MotionEvent): Boolean {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        if (hVelTracker == null) resetSwipeTracker(ev)
                        super.onTouchEvent(ev)
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        hVelTracker?.addMovement(ev)
                        if (!isSwipingH && tryBeginHorizontalSwipe(ev)) {
                            val cancelEv = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                            super.onTouchEvent(cancelEv)
                            cancelEv.recycle()
                        }
                        if (isSwipingH) {
                            val dx = ev.rawX - downX
                            val atBoundary = (dx > 0f && currentTabIdx <= 0) ||
                                (dx < 0f && currentTabIdx >= QuickPanelLayoutHelper.BROWSER_TAB_COUNT - 1)
                            val visualDx = if (atBoundary) dx * 0.22f else dx * 0.55f
                            getChildAt(0)?.translationX = visualDx
                            return true
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (isSwipingH) {
                            hVelTracker?.addMovement(ev)
                            hVelTracker?.computeCurrentVelocity(1000)
                            val vx = hVelTracker?.xVelocity ?: 0f
                            hVelTracker?.recycle()
                            hVelTracker = null
                            isSwipingH = false

                            val dx = ev.rawX - downX
                            val targetIdx = QuickPanelLayoutHelper.resolveTabSwipeTarget(
                                currentTabIdx = currentTabIdx,
                                deltaXPx = dx,
                                velocityXPxPerSec = vx,
                                containerWidthPx = width.takeIf { it > 0 } ?: 1080,
                                tabCount = QuickPanelLayoutHelper.BROWSER_TAB_COUNT
                            )
                            if (ev.actionMasked == MotionEvent.ACTION_UP && targetIdx != currentTabIdx) {
                                val dir = if (targetIdx > currentTabIdx) 1 else -1
                                onHorizontalSwipeTab?.invoke(targetIdx, dir)
                            } else {
                                getChildAt(0)?.animate()
                                    ?.translationX(0f)
                                    ?.setDuration(130L)
                                    ?.setInterpolator(DecelerateInterpolator())
                                    ?.start()
                            }
                            return true
                        }
                        hVelTracker?.recycle()
                        hVelTracker = null
                    }
                }
                return super.onTouchEvent(ev)
            }
        }.apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        bodySlot.addView(contentArea)
        sheetContainer.addView(bodySlot)

        // Bottom 5-Tab Thumb Bar
        val bottomBarWrapper = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(kit.BG)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        bottomBarWrapper.addView(View(activity).apply {
            setBackgroundColor(kit.BORDER)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1)
        })

        val bottomTabRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        bottomBarWrapper.addView(bottomTabRow)

        val tabItems = mutableListOf<Pair<TextView, View>>()
        fun styleTabs(activeIdx: Int) {
            tabItems.forEachIndexed { idx, (labelView, indicator) ->
                val active = idx == activeIdx
                labelView.setTextColor(if (active) kit.CARD_FG else kit.MUTED_FG)
                labelView.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
                indicator.visibility = if (active) View.VISIBLE else View.INVISIBLE
            }
        }

        fun selectTab(idx: Int, slideDir: Int = 0, persist: Boolean = true) {
            dismissPopupAction?.invoke()
            dismissPopupAction = null
            flushPendingConfigRefresh()

            val safeIdx = QuickPanelLayoutHelper.clampTabIndex(idx, QuickPanelLayoutHelper.BROWSER_TAB_COUNT)
            currentTabIdx = safeIdx
            if (persist) {
                BrowserStorage.setBrowserSettingsTab(prefs, safeIdx)
            }

            contentArea.removeAllViews()
            contentArea.scrollTo(0, 0)

            val tabView = when (safeIdx) {
                TAB_TRANSLATE -> buildEngineTab(host, hostRoot)
                TAB_CONTEXT -> buildContextTab(host, hostRoot)
                TAB_DISPLAY -> buildSettingsTab(host, hostRoot)
                TAB_NETWORK -> buildNetworkTab(
                    activity = activity,
                    scope = scope,
                    prefs = prefs,
                    kit = kit,
                    onNetworkChanged = onNetworkChanged,
                    onAdBlockChanged = onAdBlockChanged
                )
                TAB_BROWSER -> buildBrowserTab(
                    activity = activity,
                    scope = scope,
                    prefs = prefs,
                    kit = kit,
                    cache = cache,
                    onInlineTranslateChanged = onInlineTranslateChanged,
                    onPretranslateChanged = onPretranslateChanged,
                    onTranslationSettingsChanged = {
                        pendingTranslationConfigRefresh = false
                        onTranslationSettingsChanged()
                    },
                    onClearSiteData = onClearSiteData,
                    onLaunchOverlay = if (onLaunchOverlay != null) {
                        {
                            dismissSheet()
                            onLaunchOverlay()
                        }
                    } else null
                )
                else -> buildEngineTab(host, hostRoot)
            }
            val wrapper = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                addView(tabView)
            }
            contentArea.addView(wrapper)
            if (slideDir != 0) {
                wrapper.translationX = (slideDir * dp(36)).toFloat()
                wrapper.alpha = 0.5f
                wrapper.animate()
                    .translationX(0f)
                    .alpha(1f)
                    .setDuration(160L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            }
            styleTabs(safeIdx)
        }
        onHorizontalSwipeTab = { targetIdx, dir -> selectTab(targetIdx, dir, persist = true) }

        TAB_LABELS.forEachIndexed { idx, labelText ->
            val tabCell = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                minimumHeight = dp(44)
                background = kit.rippleBg(null, 8)
                setPadding(dp(2), dp(6), dp(2), dp(4))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    if (currentTabIdx != idx) selectTab(idx, persist = true)
                }
            }
            val indicator = View(activity).apply {
                background = kit.roundBg(kit.PRIMARY, 2)
                layoutParams = LinearLayout.LayoutParams(dp(18), dp(2)).apply {
                    bottomMargin = dp(5)
                }
            }
            val labelView = TextView(activity).apply {
                text = labelText
                textSize = 11.5f
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            tabCell.addView(indicator)
            tabCell.addView(labelView)
            tabItems.add(labelView to indicator)
            bottomTabRow.addView(tabCell)
        }

        sheetContainer.addView(bottomBarWrapper)
        hostRoot.addView(sheetContainer)

        // In-Sheet Subpage (Word Replacement Manager)
        var activeSubpageView: View? = null
        var subpageBackCallback: (() -> Unit)? = null

        fun closeSubpage(): Boolean {
            val sub = activeSubpageView ?: return false
            bodySlot.removeView(sub)
            activeSubpageView = null
            contentArea.visibility = View.VISIBLE
            bottomBarWrapper.visibility = View.VISIBLE
            headerRow.visibility = View.VISIBLE
            val cb = subpageBackCallback
            subpageBackCallback = null
            cb?.invoke()
            flushPendingConfigRefresh()
            headerRefreshAction?.invoke()
            return true
        }
        closeSubpageAction = ::closeSubpage

        openWordReplacementManagerAction = { onBackRefresh ->
            if (activeSubpageView == null) {
                dismissPopupAction?.invoke()
                dismissPopupAction = null
                subpageBackCallback = onBackRefresh
                val repView = buildWordReplacementManager(host, onBack = { closeSubpage() })
                activeSubpageView = repView
                contentArea.visibility = View.GONE
                bottomBarWrapper.visibility = View.GONE
                headerRow.visibility = View.GONE
                bodySlot.addView(repView)
            }
        }

        selectTab(currentTabIdx, persist = !expandNetwork)

        dialog.setContentView(hostRoot)
        dialog.window?.apply {
            WindowCompat.setDecorFitsSystemWindows(this, false)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }

        ViewCompat.setOnApplyWindowInsetsListener(sheetContainer) { v, insets ->
            val currentScreenH = activity.resources.displayMetrics.heightPixels
            val baseSheetH = QuickPanelLayoutHelper.computeSheetMaxHeight(currentScreenH)
            currentSheetMaxH = baseSheetH
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val bottomInset = maxOf(bars.bottom, ime.bottom)
            v.setPadding(bars.left, 0, bars.right, bottomInset)
            val desiredH = if (ime.bottom > bars.bottom) {
                (currentScreenH - bars.top - dp(24)).coerceAtLeast(baseSheetH)
            } else {
                baseSheetH
            }
            val lp = v.layoutParams
            if (lp != null && lp.height != desiredH) {
                lp.height = desiredH
                v.layoutParams = lp
            }
            insets
        }

        fun handleBackAction() {
            val closedPopup = dismissPopupAction?.invoke() ?: false
            if (closedPopup) return
            val closedSubpage = closeSubpageAction?.invoke() ?: false
            if (closedSubpage) return
            dismissSheet()
        }

        dialog.onBackPressedDispatcher.addCallback(
            dialog,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    handleBackAction()
                }
            }
        )

        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                handleBackAction()
                return@setOnKeyListener true
            }
            false
        }

        dialog.setOnCancelListener {
            dismissPopupAction?.invoke()
            dismissPopupAction = null
            flushPendingConfigRefresh()
        }

        hostRoot.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) {
                dismissPopupAction?.invoke()
                dismissPopupAction = null
                flushPendingConfigRefresh()
            }
        })

        BrowserUi.trackDialog(activity, dialog)
        dialog.show()

        sheetContainer.translationY = currentSheetMaxH.toFloat()
        hostRoot.post {
            ViewCompat.requestApplyInsets(sheetContainer)
            scrimView.animate().alpha(1f).setDuration(180L).start()
            sheetContainer.animate()
                .translationY(0f)
                .setDuration(200L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
    }

    private fun buildNetworkTab(
        activity: Activity,
        scope: CoroutineScope,
        prefs: SharedPreferences,
        kit: QuickPanelUiKit,
        onNetworkChanged: (NetworkSettings) -> Unit,
        onAdBlockChanged: (Boolean) -> Unit
    ): View {
        val dp = kit.dpToPx
        val col = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        var netSettings = BrowserNetworkConfig.load(prefs)

        col.addView(kit.section("KẾT NỐI MẠNG") { card ->
            if (BrowserNetworkManager.isSystemVpnActive()) {
                card.addView(TextView(activity).apply {
                    text = "Đang dùng VPN hệ thống"
                    setTextColor(kit.CARD_FG)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    background = kit.borderedBg(kit.SEC_50, kit.BORDER, 8, 1)
                    setPadding(dp(10), dp(7), dp(10), dp(7))
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(6)
                })
            }

            lateinit var dohVal: TextView
            dohVal = addValueRow(activity, kit, card, "DNS bảo mật (DoH)", shortDohLabel(netSettings.dohProvider)) {
                val providers = DohProvider.values()
                BrowserUi.showActionSheet(
                    activity = activity,
                    kit = kit,
                    title = "DNS bảo mật (DoH)",
                    items = providers.map { picked ->
                        BrowserUi.SheetItem(
                            label = shortDohLabel(picked),
                            selected = picked == netSettings.dohProvider
                        ) {
                            if (picked == DohProvider.CUSTOM) {
                                val input = BrowserUi.styledInput(
                                    context = activity,
                                    kit = kit,
                                    hint = "https://dns.example.com/dns-query",
                                    initialText = netSettings.customDohUrl,
                                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                                )
                                BrowserUi.showCardDialog(
                                    activity = activity,
                                    kit = kit,
                                    title = "URL DoH tùy chỉnh",
                                    body = input,
                                    primaryLabel = "Lưu"
                                ) {
                                    val url = input.text.toString().trim()
                                    if (!BrowserNetworkConfig.isValidDohUrl(url)) {
                                        Toast.makeText(activity, "URL phải bắt đầu bằng https://", Toast.LENGTH_SHORT).show()
                                        false
                                    } else {
                                        netSettings = netSettings.copy(dohProvider = DohProvider.CUSTOM, customDohUrl = url)
                                        BrowserNetworkConfig.save(prefs, netSettings)
                                        dohVal.text = shortDohLabel(DohProvider.CUSTOM)
                                        onNetworkChanged(netSettings)
                                        true
                                    }
                                }
                            } else {
                                netSettings = netSettings.copy(dohProvider = picked)
                                BrowserNetworkConfig.save(prefs, netSettings)
                                dohVal.text = shortDohLabel(picked)
                                onNetworkChanged(netSettings)
                            }
                        }
                    }
                )
            }
            card.addView(kit.hairlineDivider())

            val proxyLabel = BrowserNetworkConfig.buildProxyRule(netSettings.proxy) ?: "Tắt"
            lateinit var proxyVal: TextView
            proxyVal = addValueRow(activity, kit, card, "Proxy", proxyLabel) {
                showProxyDialog(activity, kit, netSettings.proxy) { newProxy ->
                    netSettings = netSettings.copy(proxy = newProxy)
                    BrowserNetworkConfig.save(prefs, netSettings)
                    proxyVal.text = BrowserNetworkConfig.buildProxyRule(newProxy) ?: "Tắt"
                    onNetworkChanged(netSettings)
                }
            }
            card.addView(kit.hairlineDivider())

            addValueRow(activity, kit, card, "Kiểm tra kết nối", "Thử") {
                Toast.makeText(activity, "Đang kiểm tra…", Toast.LENGTH_SHORT).show()
                scope.launch {
                    BrowserNetworkManager.refreshVpnState(activity)
                    BrowserNetworkManager.applySettings(netSettings, activity.mainExecutor)
                    val (ok, msg) = withContext(Dispatchers.IO) {
                        BrowserNetworkManager.testConnectivity()
                    }
                    val msPart = Regex("\\(\\d+ms\\)").find(msg)?.value?.let { " $it" }.orEmpty()
                    val uiMsg = if (ok) "Kết nối tốt$msPart" else "Không kết nối được$msPart"
                    Toast.makeText(activity, uiMsg, Toast.LENGTH_SHORT).show()
                }
            }
            card.addView(kit.hairlineDivider())

            card.addView(kit.navButton("Cài đặt mạng máy", "Mở") {
                runCatching {
                    activity.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS))
                }.onFailure {
                    Toast.makeText(activity, "Không mở được cài đặt mạng", Toast.LENGTH_SHORT).show()
                }
            })
        })

        col.addView(kit.section("RIÊNG TƯ") { card ->
            val adBlockOn = BrowserStorage.isAdBlockEnabled(prefs)
            card.addView(kit.toggleRow("Chặn quảng cáo", checked = adBlockOn) { enabled ->
                BrowserStorage.setAdBlockEnabled(prefs, enabled)
                onAdBlockChanged(enabled)
            })
            val pageBlocked = BrowserAdBlocker.getPageBlockedCount()
            val totalBlocked = BrowserAdBlocker.getTotalBlockedCount()
            if (totalBlocked > 0) {
                card.addView(kit.hairlineDivider())
                val statText = if (pageBlocked > 0) "$pageBlocked trang này · $totalBlocked tổng" else "$totalBlocked tổng"
                val statRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(38)
                    setPadding(0, dp(5), 0, dp(5))
                }
                statRow.addView(TextView(activity).apply {
                    text = "Đã chặn"
                    textSize = 13f
                    setTextColor(kit.MUTED_FG)
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                statRow.addView(TextView(activity).apply {
                    text = statText
                    textSize = 12f
                    setTextColor(kit.CARD_FG)
                })
                card.addView(statRow)
            }
        })

        return col
    }

    private fun buildBrowserTab(
        activity: Activity,
        scope: CoroutineScope,
        prefs: SharedPreferences,
        kit: QuickPanelUiKit,
        cache: ReaderTranslationCache,
        onInlineTranslateChanged: (Boolean) -> Unit,
        onPretranslateChanged: (Boolean) -> Unit,
        onTranslationSettingsChanged: () -> Unit,
        onClearSiteData: (() -> Unit)?,
        onLaunchOverlay: (() -> Unit)?
    ): View {
        val col = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

        col.addView(kit.section("DỊCH TRỰC TIẾP TRÊN WEB") { card ->
            card.addView(kit.toggleRow("Tự dịch trên web", checked = BrowserStorage.isInlineAutoTranslate(prefs)) {
                BrowserStorage.setInlineAutoTranslate(prefs, it)
                onInlineTranslateChanged(it)
            })
            card.addView(kit.hairlineDivider())

            card.addView(kit.toggleRow(PRETRANSLATE_LABEL, checked = BrowserStorage.isAutoPretranslate(prefs)) {
                BrowserStorage.setAutoPretranslate(prefs, it)
                onPretranslateChanged(it)
            })
            card.addView(kit.hairlineDivider())

            card.addView(
                kit.inlineSegmentRow(
                    label = "Chiều đọc",
                    options = listOf(
                        BrowserStorage.MODE_MANGA to "Manga",
                        BrowserStorage.MODE_COMIC to "Comic",
                        BrowserStorage.MODE_WEBTOON to "Webtoon"
                    ),
                    selected = BrowserStorage.getReadingOrderMode(prefs)
                ) { mode ->
                    BrowserStorage.setReadingOrderMode(prefs, mode)
                    onTranslationSettingsChanged()
                }
            )
        })

        col.addView(kit.section("DỮ LIỆU & CHẾ ĐỘ") { card ->
            var cachedBytes = -1L
            lateinit var cacheVal: TextView
            cacheVal = addValueRow(activity, kit, card, "Bộ nhớ đệm ảnh", "…") {
                scope.launch {
                    val bytes = withContext(Dispatchers.IO) { cache.totalBytes() }
                    cachedBytes = bytes
                    cacheVal.text = "${"%.1f".format(bytes / (1024f * 1024f))} MB"
                    if (bytes <= 0L) {
                        Toast.makeText(activity, "Bộ nhớ đệm đang trống", Toast.LENGTH_SHORT).show()
                        return@launch
                    }
                    BrowserUi.showConfirmDialog(
                        activity = activity,
                        kit = kit,
                        title = "Xóa bộ nhớ đệm?",
                        message = "Ảnh đã dịch sẽ được tải và dịch lại khi mở trang.",
                        confirmLabel = "Xóa",
                        destructive = true
                    ) {
                        scope.launch {
                            val removed = withContext(Dispatchers.IO) { cache.clear() }
                            cachedBytes = 0L
                            cacheVal.text = "0.0 MB"
                            Toast.makeText(activity, "Đã xóa $removed ảnh", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            scope.launch {
                val bytes = withContext(Dispatchers.IO) { cache.totalBytes() }
                if (cachedBytes < 0L) {
                    cachedBytes = bytes
                    cacheVal.text = "${"%.1f".format(bytes / (1024f * 1024f))} MB"
                }
            }
            card.addView(kit.hairlineDivider())
            addValueRow(activity, kit, card, "Xóa Cookie & dữ liệu web", "Xóa") {
                BrowserUi.showConfirmDialog(
                    activity = activity,
                    kit = kit,
                    title = "Xóa Cookie & dữ liệu web?",
                    message = "Toàn bộ cookie, phiên đăng nhập và bộ nhớ tạm web sẽ bị xóa. Trang đã lưu vẫn giữ nguyên.",
                    confirmLabel = "Xóa",
                    destructive = true
                ) {
                    if (onClearSiteData != null) {
                        onClearSiteData()
                    } else {
                        val cm = android.webkit.CookieManager.getInstance()
                        cm.removeAllCookies { runCatching { cm.flush() } }
                        android.webkit.WebStorage.getInstance().deleteAllData()
                        Toast.makeText(activity, "Đã xóa Cookie & dữ liệu web", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            if (onLaunchOverlay != null) {
                card.addView(kit.hairlineDivider())
                card.addView(kit.navButton("Dịch trên ứng dụng khác", "Overlay") {
                    onLaunchOverlay()
                })
            }
        })

        return col
    }

    private fun addValueRow(
        activity: Activity,
        kit: QuickPanelUiKit,
        parent: LinearLayout,
        label: String,
        valueText: String,
        onClick: () -> Unit
    ): TextView {
        val dp = kit.dpToPx
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(44)
            background = kit.rippleBg(null, 8)
            setPadding(0, dp(7), 0, dp(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { onClick() }
        }
        row.addView(TextView(activity).apply {
            text = label
            textSize = 13f
            setTextColor(kit.CARD_FG)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(10)
        })
        val badge = TextView(activity).apply {
            text = valueText
            textSize = 12f
            setTextColor(kit.MUTED_FG)
            background = kit.borderedBg(kit.SECONDARY, kit.BORDER, 7)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            maxLines = 1
        }
        row.addView(badge)
        parent.addView(row)
        return badge
    }

    private fun shortDohLabel(provider: DohProvider): String = when (provider) {
        DohProvider.OFF -> "Tắt"
        DohProvider.CLOUDFLARE -> "Cloudflare"
        DohProvider.GOOGLE -> "Google"
        DohProvider.ADGUARD -> "AdGuard"
        DohProvider.CUSTOM -> "Tùy chỉnh"
    }

    private fun showProxyDialog(
        activity: Activity,
        kit: QuickPanelUiKit,
        current: ProxyConfig,
        onSave: (ProxyConfig) -> Unit
    ) {
        val dp = kit.dpToPx
        var selectedScheme = current.scheme
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        box.addView(
            kit.segmentedControl(
                options = listOf(ProxyScheme.HTTP to "HTTP", ProxyScheme.SOCKS5 to "SOCKS5"),
                selected = selectedScheme,
                compact = true
            ) { selectedScheme = it },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            }
        )

        val hostEt = BrowserUi.styledInput(
            context = activity,
            kit = kit,
            hint = "Host / IP (vd: 127.0.0.1)",
            initialText = current.host
        ).apply {
            imeOptions = EditorInfo.IME_ACTION_NEXT
        }
        val portEt = BrowserUi.styledInput(
            context = activity,
            kit = kit,
            hint = "Port (vd: 1080)",
            initialText = if (current.port > 0) current.port.toString() else "",
            inputType = InputType.TYPE_CLASS_NUMBER
        ).apply {
            imeOptions = EditorInfo.IME_ACTION_DONE
        }
        box.addView(hostEt, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        })
        box.addView(portEt, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        BrowserUi.showCardDialog(
            activity = activity,
            kit = kit,
            title = "Cấu hình Proxy",
            body = box,
            primaryLabel = "Lưu",
            neutralLabel = if (current.enabled) "Tắt" else null,
            neutralDestructive = true,
            onNeutral = if (current.enabled) {
                { onSave(current.copy(enabled = false)) }
            } else null,
            onPrimary = {
                val cfg = ProxyConfig(
                    enabled = true,
                    scheme = selectedScheme,
                    host = hostEt.text.toString().trim(),
                    port = portEt.text.toString().trim().toIntOrNull() ?: 0
                )
                if (!BrowserNetworkConfig.isValidProxy(cfg)) {
                    Toast.makeText(activity, "Host hoặc port không hợp lệ", Toast.LENGTH_SHORT).show()
                    false
                } else {
                    onSave(cfg)
                    true
                }
            }
        )
    }
}
