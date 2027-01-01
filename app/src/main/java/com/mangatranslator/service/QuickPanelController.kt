package com.mangatranslator.service

import android.content.Context
import android.content.SharedPreferences
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Build
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import com.mangatranslator.bubble.BubbleType
import com.mangatranslator.ocr.SourceLanguage
import com.mangatranslator.translate.CloudflareTranslateClient
import com.mangatranslator.translate.EngineStats
import com.mangatranslator.translate.GoogleTranslateClient
import com.mangatranslator.translate.GroqTranslateClient
import com.mangatranslator.translate.LocalGemmaModelDownloader
import com.mangatranslator.translate.LocalGemmaTranslateClient
import com.mangatranslator.translate.NvidiaNimTranslateClient
import com.mangatranslator.translate.TargetLanguage
import com.mangatranslator.translate.TranslationEngine
import com.mangatranslator.translate.WordReplacementRule
import com.mangatranslator.util.UiStrings
import com.mangatranslator.util.safeAddView
import kotlinx.coroutines.CoroutineScope
import kotlin.math.abs

/**
 * Orchestrates the ergonomic Bottom Sheet Quick Panel (Monochrome Dark, zero icons).
 *
 * Tabs (4 fixed thumb-zone tabs):
 *   0 — Dịch (Translate) : QuickPanelEngineTab.kt (+ in-sheet QuickPanelApiManager.kt)
 *   1 — Quét (Scan)      : QuickPanelScanTab.kt
 *   2 — Ngữ cảnh (Context): QuickPanelContextTab.kt (QuickPanelRelTab.kt | QuickPanelFanTab.kt)
 *   3 — Hiển thị (Display): QuickPanelSettingsTab.kt
 */
internal class QuickPanelController(
    internal val service: OverlayService
) : QuickPanelTabHost {
    override val context: Context get() = service
    override val kit: QuickPanelUiKit = QuickPanelUiKit(service, service::dpToPx)
    override val prefs: SharedPreferences
        get() = service.getSharedPreferences(OverlayService.PREFS_NAME, Context.MODE_PRIVATE)
    override val scope: CoroutineScope get() = service.serviceScope
    override val isBrowserMode: Boolean get() = false

    override fun dpToPx(dp: Int): Int = service.dpToPx(dp)

    private var activePanelView: FrameLayout? = null
    private var dismissAnimatedAction: (() -> Unit)? = null
    private var statusRefreshAction: (() -> Unit)? = null
    private var openApiManagerAction: ((() -> Unit) -> Unit)? = null
    private var openWordReplacementManagerAction: ((() -> Unit) -> Unit)? = null
    private var closeSubpageAction: (() -> Boolean)? = null
    internal var dismissPopupAction: (() -> Boolean)? = null

    companion object {
        const val PREF_LAST_TAB = "quick_panel_last_tab"
        const val PREF_CONTEXT_SUBTAB = "quick_panel_context_subtab"
        const val TAG_NO_TAB_SWIPE = "quick_panel_no_tab_swipe"
    }

    /** Immediately remove the Quick Panel (used before opening fullscreen zone/VN setup overlays). */
    internal fun dismissImmediate() {
        val view = activePanelView ?: return
        activePanelView = null
        dismissAnimatedAction = null
        statusRefreshAction = null
        openApiManagerAction = null
        openWordReplacementManagerAction = null
        closeSubpageAction = null
        dismissPopupAction = null
        service.onFontsChanged = null
        try {
            service.windowManager.removeView(view)
        } catch (_: Exception) {
        }
    }

    /** Dismiss with smooth slide-down animation. */
    internal fun dismiss() {
        val action = dismissAnimatedAction
        if (action != null) {
            action()
        } else {
            dismissImmediate()
        }
    }

    /** Rebuild the Quick Panel if currently open when screen rotates Portrait <-> Landscape. */
    internal fun onScreenSizeChanged() {
        if (activePanelView != null) {
            dismissImmediate()
            show()
        }
    }

    /** Refresh the header status line ("JP - VI · Gemini"). */
    internal fun updateStatusSummary() {
        statusRefreshAction?.invoke()
    }

    // --- QuickPanelTabHost Implementation (Overlay Mode) ---

    override var sourceLanguage: SourceLanguage
        get() = service.ocrRouter.selectedLanguage
        set(value) {
            service.ocrRouter.selectedLanguage = value
            service.translationRouter.setSourceLanguage(value)
            val code = when (value) {
                SourceLanguage.JAPANESE -> "JP"
                SourceLanguage.ENGLISH  -> "EN"
                SourceLanguage.CHINESE  -> "CN"
                SourceLanguage.KOREAN   -> "KR"
            }
            prefs.edit().putString("source_language", code).apply()
            service.ocrRouter.releaseInactiveSessions()
            service.cachedLayouts = null
            service.cachedFrameHash = 0L
            service.updateLangButton()
        }

    override var targetLanguage: TargetLanguage
        get() = service.currentTargetLanguage
        set(value) {
            service.currentTargetLanguage = value
            service.translationRouter.setTargetLanguage(value)
            prefs.edit().putString("target_language", value.prefCode).apply()
            service.cachedLayouts = null
            service.cachedFrameHash = 0L
        }

    override var activeEngine: TranslationEngine
        get() = service.translationRouter.activeEngine
        set(value) {
            service.translationRouter.activeEngine = value
            prefs.edit().putString("translation_engine", value.name).apply()
        }

    override fun engineSummaryModel(engine: TranslationEngine): String = when (engine) {
        TranslationEngine.GEMINI ->
            if (service.isGeminiClientInitialized) service.geminiClient.activeModel else "..."
        TranslationEngine.GROQ ->
            if (service.isGroqInitialized) service.groqClient.activeModel else "..."
        TranslationEngine.CLOUDFLARE ->
            if (service.isCloudflareInitialized) service.cloudflareClient.activeModel.substringAfterLast('/') else "..."
        TranslationEngine.NVIDIA_NIM ->
            if (service.isNvidiaNimInitialized) service.nvidiaNimClient.activeModel.substringAfterLast('/') else "..."
        TranslationEngine.GOOGLE -> ""
        TranslationEngine.LOCAL_GEMMA4 ->
            if (service.isLocalGemmaInitialized && service.localGemmaClient.hasModel()) {
                UiStrings.s("Sẵn sàng", "Ready")
            } else {
                UiStrings.s("Chưa có file", "No model")
            }
    }

    override fun engineStats(engine: TranslationEngine): EngineStats =
        service.translationRouter.statsFor(engine)

    override fun keyCount(engine: TranslationEngine): Int = when (engine) {
        TranslationEngine.GEMINI ->
            if (service.isGeminiClientInitialized) service.geminiClient.getKeys().size else 0
        TranslationEngine.GROQ ->
            if (service.isGroqInitialized) service.groqClient.getKeys().size else 0
        TranslationEngine.CLOUDFLARE ->
            if (service.isCloudflareInitialized) service.cloudflareClient.getKeys().size else 0
        TranslationEngine.NVIDIA_NIM ->
            if (service.isNvidiaNimInitialized) service.nvidiaNimClient.getKeys().size else 0
        TranslationEngine.GOOGLE,
        TranslationEngine.LOCAL_GEMMA4 -> 0
    }

    override fun googleClient(): GoogleTranslateClient = service.googleClient

    override fun localGemmaClient(): LocalGemmaTranslateClient? =
        if (service.isLocalGemmaInitialized) service.localGemmaClient else null

    override fun localGemmaDownloader(): LocalGemmaModelDownloader? =
        if (service.isLocalGemmaInitialized) service.localGemmaDownloader else null

    override fun onHeavyModelPreferenceChanged(qualityOn: Boolean) {
        prefs.edit().putBoolean("prefer_quality_model", qualityOn).apply()
        if (service.isGroqInitialized) {
            service.groqClient.setModel(
                if (qualityOn) GroqTranslateClient.MODEL_70B else GroqTranslateClient.MODEL_8B
            )
        }
        if (service.isCloudflareInitialized) {
            service.cloudflareClient.setModel(
                if (qualityOn) CloudflareTranslateClient.MODEL_QUALITY else CloudflareTranslateClient.MODEL_SPEED
            )
        }
        if (service.isNvidiaNimInitialized) {
            service.nvidiaNimClient.setModel(
                if (qualityOn) NvidiaNimTranslateClient.MODEL_QUALITY else NvidiaNimTranslateClient.MODEL_SPEED
            )
        }
        if (service.isGeminiClientInitialized) {
            service.geminiClient.resetModelIndex()
        }
    }

    override var bubbleDistinctionEnabled: Boolean
        get() = service.translationRouter.bubbleDistinctionEnabled
        set(value) {
            service.translationRouter.setBubbleDistinctionEnabled(value)
            service.bubbleOverlayRenderer.setBubbleDistinctionEnabled(value)
            prefs.edit().putBoolean("bubble_distinction_enabled", value).apply()
            service.cachedLayouts = null
            service.cachedFrameHash = 0L
        }

    override var streamingEnabled: Boolean
        get() = service.streamingTranslation
        set(value) {
            service.streamingTranslation = value
            prefs.edit().putBoolean("streaming_translation", value).apply()
        }

    override var useCacheEnabled: Boolean
        get() = service.useCache
        set(value) {
            service.useCache = value
            service.translationRouter.useCache = value
            prefs.edit().putBoolean("use_cache", value).apply()
            if (!value) {
                service.cachedLayouts = null
                service.cachedFrameHash = 0L
                service.translationRouter.clearVnHistory()
                service.translationRouter.clearMangaHistory()
            }
        }

    override var wordReplacementsEnabled: Boolean
        get() = service.translationRouter.wordReplacementsEnabled
        set(value) {
            service.translationRouter.setWordReplacementsEnabled(value)
        }

    override var wordReplacementRules: List<WordReplacementRule>
        get() = service.translationRouter.wordReplacementRules
        set(value) {
            service.translationRouter.setWordReplacementRules(value)
        }

    override fun clearContextHistory() {
        service.translationRouter.clearVnHistory()
        service.translationRouter.clearMangaHistory()
    }

    override fun getFontManager(): FontManager = service.fontManager

    override fun setBubbleFont(type: BubbleType, key: String, tf: Typeface) {
        service.bubbleOverlayRenderer.setBubbleFontBase(type, tf)
        service.rebuildTypeface(type)
    }

    override fun getBubbleFontStyle(type: BubbleType): Int =
        service.bubbleOverlayRenderer.getBubbleFontStyle(type)

    override fun setBubbleFontStyle(type: BubbleType, style: Int) {
        service.bubbleOverlayRenderer.setBubbleFontStyle(type, style)
        service.rebuildTypeface(type)
    }

    override fun getBubbleFontSizeOverride(type: BubbleType): Float =
        service.bubbleFontSizeOverrideFor(type)

    override fun setBubbleFontSizeOverride(type: BubbleType, sizeSp: Float) {
        val sizeKey = service.bubbleFontSizePrefsKey(type)
        service.bubbleOverlayRenderer.setFontSizeOverride(sizeKey, sizeSp)
        prefs.edit().putFloat(sizeKey, sizeSp).apply()
    }

    override var inpaintEnabled: Boolean
        get() = service.inpaintEnabled
        set(value) {
            service.inpaintEnabled = value
        }

    override var inpaintDilatePx: Int
        get() = service.inpaintDilatePx
        set(value) {
            service.inpaintDilatePx = value
        }

    override var nightFilterFixEnabled: Boolean
        get() = service.nightFilterFixEnabled
        set(value) {
            service.nightFilterFixEnabled = value
        }

    override fun setCharacterRelationship(instruction: String, innerThoughts: String) {
        val relChanged = service.translationRouter.characterRelationship != instruction
        val innerChanged = service.translationRouter.innerThoughtPronouns != innerThoughts
        service.translationRouter.setCharacterRelationship(instruction)
        service.translationRouter.setInnerThoughtPronouns(innerThoughts)
        if (relChanged || innerChanged) {
            service.cachedLayouts = null
            service.cachedFrameHash = 0L
        }
    }

    override fun onDisplayOrTranslationChanged(coalesce: Boolean) {
        if (!coalesce) {
            service.cachedLayouts = null
            service.cachedFrameHash = 0L
            service.clearCachedMasks()
        }
    }

    override fun onHeaderNeedsRefresh() {
        updateStatusSummary()
    }

    override fun setDismissPopupAction(action: (() -> Boolean)?) {
        dismissPopupAction = action
    }

    /** Open the API Key Manager inside the current Bottom Sheet. */
    override fun openApiManager(onBackRefresh: () -> Unit) {
        openApiManagerAction?.invoke(onBackRefresh)
    }

    /** Open the Word Replacement Manager inside the current Bottom Sheet. */
    override fun openWordReplacementManager(onBackRefresh: () -> Unit) {
        openWordReplacementManagerAction?.invoke(onBackRefresh)
    }

    override fun launchFontPicker(editType: BubbleType) {
        val pickIntent = android.content.Intent(service, FilePickerActivity::class.java).apply {
            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(FilePickerActivity.EXTRA_MODE, FilePickerActivity.MODE_IMPORT_FONT)
            putExtra(FilePickerActivity.EXTRA_FONT_TARGET_TYPE, editType.name)
        }
        runCatching {
            service.startActivity(pickIntent)
        }.onFailure { e ->
            android.util.Log.w("QuickPanel", "Unable to launch font picker: ${e.message}")
            android.widget.Toast.makeText(
                service,
                UiStrings.s("Không mở được trình chọn file", "Cannot open file picker"),
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
    }

    override fun registerFontsChangedListener(listener: (() -> Unit)?) {
        service.onFontsChanged = listener
    }

    override fun buildFanTabView(): View = buildFanTab()

    private fun currentStatusSummary(): String {
        val src = when (service.ocrRouter.selectedLanguage) {
            SourceLanguage.JAPANESE -> "JP"
            SourceLanguage.ENGLISH  -> "EN"
            SourceLanguage.CHINESE  -> "CN"
            SourceLanguage.KOREAN   -> "KR"
        }
        val tgt = service.currentTargetLanguage.shortCode
        val eng = when (service.translationRouter.activeEngine) {
            TranslationEngine.GEMINI       -> "Gemini"
            TranslationEngine.GROQ         -> "Groq"
            TranslationEngine.CLOUDFLARE   -> "Cloudflare"
            TranslationEngine.NVIDIA_NIM   -> "NVIDIA NIM"
            TranslationEngine.GOOGLE       -> "Google"
            TranslationEngine.LOCAL_GEMMA4 -> "Gemma 4"
        }
        return QuickPanelLayoutHelper.formatStatusSummary(src, tgt, eng)
    }

    fun show() {
        if (service.isInitializing) {
            android.widget.Toast.makeText(
                service,
                UiStrings.loadingModelWait,
                android.widget.Toast.LENGTH_SHORT
            ).show()
            return
        }

        // Toggle closed if already open
        if (activePanelView != null) {
            dismiss()
            return
        }

        val k = kit
        var isDismissing = false

        val panelView = object : FrameLayout(service) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    val closedPopup = dismissPopupAction?.invoke() ?: false
                    if (closedPopup) return true
                    val closedSubpage = closeSubpageAction?.invoke() ?: false
                    if (!closedSubpage) {
                        dismiss()
                    }
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }
        panelView.isFocusableInTouchMode = true

        val panelParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        }

        // Dimmed Scrim (tap outside sheet to dismiss)
        val scrimView = View(service).apply {
            setBackgroundColor(k.SCRIM)
            alpha = 0f
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setOnClickListener { dismiss() }
        }
        panelView.addView(scrimView)

        // Bottom Sheet Container (~75% screen height, thumb-zone anchored)
        val sheetHeightPx = QuickPanelLayoutHelper.computeSheetMaxHeight(
            service.displayMetrics.heightPixels
        )
        val sheetContainer = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            background = k.topRoundBg(k.BG, 18)
            isClickable = true // Prevent touches inside sheet from falling through to scrim
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                sheetHeightPx,
                Gravity.BOTTOM
            )
        }

        // Subtle top border highlight inside rounded top
        val sheetShell = FrameLayout(service).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
        }
        val sheetColumn = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        // Animated Dismiss Helper
        fun performAnimatedDismiss() {
            if (isDismissing) return
            isDismissing = true
            val targetY = sheetContainer.height.takeIf { it > 0 }?.toFloat() ?: sheetHeightPx.toFloat()
            scrimView.animate().alpha(0f).setDuration(150).start()
            sheetContainer.animate()
                .translationY(targetY)
                .setDuration(150)
                .setInterpolator(AccelerateInterpolator())
                .withEndAction { dismissImmediate() }
                .start()
        }
        dismissAnimatedAction = ::performAnimatedDismiss

        // Drag Handle + Compact Status Header
        val headerContainer = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        // Centered drag handle pill (36dp x 4dp)
        val handleStrip = FrameLayout(service).apply {
            setPadding(0, dpToPx(10), 0, dpToPx(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            addView(View(service).apply {
                background = k.roundBg(k.HANDLE, 2)
                layoutParams = FrameLayout.LayoutParams(dpToPx(36), dpToPx(4), Gravity.CENTER)
            })
        }
        headerContainer.addView(handleStrip)

        val statusSummaryView = TextView(service).apply {
            text = currentStatusSummary()
            textSize = 12.5f
            setTextColor(k.CARD_FG)
            setTypeface(null, Typeface.BOLD)
            setSingleLine()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val modeTagsRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dpToPx(8) }
        }
        fun refreshHeaderStatus() {
            statusSummaryView.text = currentStatusSummary()
            modeTagsRow.removeAllViews()
            val tags = QuickPanelLayoutHelper.activeModeTags(
                vnMode = service.vnMode,
                fanMode = service.fanTranslationMode,
                detectZone = service.detectZoneEnabled,
                ocrOnly = service.ocrOnlyMode,
                isEnglish = UiStrings.isEnglish
            )
            tags.forEach { tag ->
                modeTagsRow.addView(TextView(service).apply {
                    text = tag
                    textSize = 10f
                    setTextColor(k.CARD_FG)
                    setTypeface(null, Typeface.BOLD)
                    background = k.borderedBg(k.SECONDARY, k.BORDER, 6)
                    setPadding(dpToPx(6), dpToPx(2), dpToPx(6), dpToPx(2))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dpToPx(4) }
                })
            }
            modeTagsRow.visibility = if (tags.isEmpty()) View.GONE else View.VISIBLE
        }
        statusRefreshAction = ::refreshHeaderStatus
        refreshHeaderStatus()

        val statusLeftGroup = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dpToPx(8)
            }
            addView(statusSummaryView)
            addView(modeTagsRow)
        }

        val uiLangBtn = TextView(service).apply {
            text = UiStrings.langToggle
            textSize = 11f
            setTextColor(k.MUTED_FG)
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = k.rippleBg(k.borderedBg(k.CARD, k.BORDER, 7), 7)
            setPadding(dpToPx(10), dpToPx(5), dpToPx(10), dpToPx(5))
            setOnClickListener {
                UiStrings.isEnglish = !UiStrings.isEnglish
                prefs.edit().putBoolean("ui_english", UiStrings.isEnglish).apply()
                dismissImmediate()
                show()
            }
        }

        val headerRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpToPx(16), dpToPx(2), dpToPx(16), dpToPx(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            addView(statusLeftGroup)
            addView(uiLangBtn)
        }
        headerContainer.addView(headerRow)
        headerContainer.addView(View(service).apply {
            setBackgroundColor(k.BORDER)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1)
        })

        // Swipe-down-to-dismiss touch handler attached to handleStrip + statusSummaryView
        val touchSlop = ViewConfiguration.get(service).scaledTouchSlop
        var dragStartRawY = 0f
        var isDragging = false
        var velocityTracker: VelocityTracker? = null

        val swipeListener = View.OnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartRawY = event.rawY
                    isDragging = false
                    velocityTracker?.recycle()
                    velocityTracker = VelocityTracker.obtain().also { it.addMovement(event) }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    velocityTracker?.addMovement(event)
                    val dy = event.rawY - dragStartRawY
                    if (!isDragging && abs(dy) > touchSlop) {
                        isDragging = true
                    }
                    if (isDragging) {
                        val clampedDy = dy.coerceAtLeast(0f)
                        sheetContainer.translationY = clampedDy
                        val totalH = sheetContainer.height.coerceAtLeast(1).toFloat()
                        scrimView.alpha = (1f - clampedDy / totalH).coerceIn(0f, 1f)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    velocityTracker?.addMovement(event)
                    velocityTracker?.computeCurrentVelocity(1000)
                    val vy = velocityTracker?.yVelocity ?: 0f
                    velocityTracker?.recycle()
                    velocityTracker = null

                    val dy = (event.rawY - dragStartRawY).coerceAtLeast(0f)
                    val h = sheetContainer.height.takeIf { it > 0 } ?: sheetHeightPx
                    if (isDragging && QuickPanelLayoutHelper.shouldDismissOnSwipe(dy, vy, h)) {
                        performAnimatedDismiss()
                    } else {
                        sheetContainer.animate()
                            .translationY(0f)
                            .setDuration(140)
                            .setInterpolator(DecelerateInterpolator())
                            .start()
                        scrimView.animate().alpha(1f).setDuration(140).start()
                    }
                    isDragging = false
                    true
                }
                else -> false
            }
        }
        handleStrip.setOnTouchListener(swipeListener)
        statusLeftGroup.setOnTouchListener(swipeListener)

        sheetColumn.addView(headerContainer)

        // Body Slot (switches between Main Tabs ScrollView and In-Sheet Subpage)
        val bodySlot = FrameLayout(service).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }

        val tabLabels = UiStrings.tabLabels
        val tabItems = mutableListOf<Pair<TextView, View>>()
        var currentTabIdx = QuickPanelLayoutHelper.clampTabIndex(
            prefs.getInt(PREF_LAST_TAB, 0),
            QuickPanelLayoutHelper.TAB_COUNT
        )
        var onHorizontalSwipeTab: ((Int, Int) -> Unit)? = null

        fun isTouchOnHorizontalChild(root: View, view: View, touchX: Float, touchY: Float, rootLoc: IntArray): Boolean {
            if (view.visibility != View.VISIBLE) return false
            val loc = IntArray(2)
            view.getLocationInWindow(loc)
            val left = (loc[0] - rootLoc[0]).toFloat()
            val top = (loc[1] - rootLoc[1]).toFloat()
            if (touchX < left || touchX > left + view.width || touchY < top || touchY > top + view.height) {
                return false
            }
            if (view.tag == TAG_NO_TAB_SWIPE) return true
            if (view is SeekBar) return true
            if (view is HorizontalScrollView) return true
            if (view is ViewGroup) {
                for (i in view.childCount - 1 downTo 0) {
                    if (isTouchOnHorizontalChild(root, view.getChildAt(i), touchX, touchY, rootLoc)) return true
                }
            }
            return false
        }

        val contentArea = object : ScrollView(service) {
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
                ignoreSwipe = isTouchOnHorizontalChild(this, this, ev.x, ev.y, rootLoc)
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
                        // Ensure non-scrollable short tabs & empty background areas still receive
                        // ACTION_MOVE / ACTION_UP for horizontal tab swiping.
                        if (hVelTracker == null) resetSwipeTracker(ev)
                        super.onTouchEvent(ev)
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        hVelTracker?.addMovement(ev)
                        if (!isSwipingH && tryBeginHorizontalSwipe(ev)) {
                            // Cancel any in-progress vertical scroll gesture
                            val cancelEv = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                            super.onTouchEvent(cancelEv)
                            cancelEv.recycle()
                        }
                        if (isSwipingH) {
                            val dx = ev.rawX - downX
                            val atBoundary = (dx > 0f && currentTabIdx <= 0) ||
                                (dx < 0f && currentTabIdx >= QuickPanelLayoutHelper.TAB_COUNT - 1)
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
                                containerWidthPx = width.takeIf { it > 0 } ?: 1080
                            )
                            if (ev.actionMasked == MotionEvent.ACTION_UP && targetIdx != currentTabIdx) {
                                val dir = if (targetIdx > currentTabIdx) 1 else -1
                                onHorizontalSwipeTab?.invoke(targetIdx, dir)
                            } else {
                                getChildAt(0)?.animate()
                                    ?.translationX(0f)
                                    ?.setDuration(130)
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
            setPadding(dpToPx(14), dpToPx(12), dpToPx(14), dpToPx(12))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        bodySlot.addView(contentArea)
        sheetColumn.addView(bodySlot)

        // Bottom 4-Tab Thumb Bar
        val bottomBarWrapper = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(k.BG)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        bottomBarWrapper.addView(View(service).apply {
            setBackgroundColor(k.BORDER)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1)
        })

        val bottomTabRow = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpToPx(8), dpToPx(6), dpToPx(8), dpToPx(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        bottomBarWrapper.addView(bottomTabRow)

        // Respect both gesture nav bar AND soft keyboard (IME) on Android 11+
        // so both the 4-tab bar and in-sheet API Manager / EditText inputs stay unobstructed.
        sheetContainer.setOnApplyWindowInsetsListener { v, insets ->
            val bottomInset = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sysBottom = insets.getInsets(WindowInsets.Type.systemBars()).bottom
                val imeBottom = insets.getInsets(WindowInsets.Type.ime()).bottom
                maxOf(sysBottom, imeBottom)
            } else {
                @Suppress("DEPRECATION")
                insets.systemWindowInsetBottom
            }
            v.setPadding(0, 0, 0, bottomInset)
            insets
        }

        fun styleTabs(activeIdx: Int) {
            tabItems.forEachIndexed { idx, (labelView, indicator) ->
                val active = idx == activeIdx
                labelView.setTextColor(if (active) k.CARD_FG else k.MUTED_FG)
                labelView.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
                indicator.visibility = if (active) View.VISIBLE else View.INVISIBLE
            }
        }

        fun selectTab(idx: Int, slideDir: Int = 0) {
            dismissPopupAction?.invoke()
            dismissPopupAction = null
            val safeIdx = QuickPanelLayoutHelper.clampTabIndex(idx, QuickPanelLayoutHelper.TAB_COUNT)
            currentTabIdx = safeIdx
            prefs.edit().putInt(PREF_LAST_TAB, safeIdx).apply()

            contentArea.removeAllViews()
            contentArea.scrollTo(0, 0)

            val tabView = when (safeIdx) {
                0 -> buildEngineTab(this@QuickPanelController, panelView)
                1 -> buildScanTab()
                2 -> buildContextTab(this@QuickPanelController, panelView)
                3 -> buildSettingsTab(this@QuickPanelController, panelView)
                else -> buildEngineTab(this@QuickPanelController, panelView)
            }
            val wrapper = LinearLayout(service).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                addView(tabView)
            }
            contentArea.addView(wrapper)
            if (slideDir != 0) {
                wrapper.translationX = (slideDir * dpToPx(36)).toFloat()
                wrapper.alpha = 0.5f
                wrapper.animate()
                    .translationX(0f)
                    .alpha(1f)
                    .setDuration(160)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            }
            styleTabs(safeIdx)
        }
        onHorizontalSwipeTab = { targetIdx, dir -> selectTab(targetIdx, dir) }

        for (i in 0 until QuickPanelLayoutHelper.TAB_COUNT) {
            val labelText = tabLabels.getOrElse(i) {
                when (i) {
                    0 -> "Dịch"
                    1 -> "Quét"
                    2 -> "Ngữ cảnh"
                    else -> "Hiển thị"
                }
            }
            val tabCell = LinearLayout(service).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                minimumHeight = dpToPx(44)
                background = k.rippleBg(null, 8)
                setPadding(dpToPx(4), dpToPx(6), dpToPx(4), dpToPx(4))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    if (currentTabIdx != i) selectTab(i)
                }
            }
            val indicator = View(service).apply {
                background = k.roundBg(k.PRIMARY, 2)
                layoutParams = LinearLayout.LayoutParams(dpToPx(20), dpToPx(2)).apply {
                    bottomMargin = dpToPx(6)
                }
            }
            val labelView = TextView(service).apply {
                text = labelText
                textSize = 12.5f
                gravity = Gravity.CENTER
                maxLines = 1
            }
            tabCell.addView(indicator)
            tabCell.addView(labelView)
            tabItems.add(labelView to indicator)
            bottomTabRow.addView(tabCell)
        }

        sheetColumn.addView(bottomBarWrapper)
        sheetShell.addView(sheetColumn)
        sheetContainer.addView(sheetShell)
        panelView.addView(sheetContainer)

        // In-Sheet Subpage (API Manager)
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
            updateStatusSummary()
            return true
        }
        closeSubpageAction = ::closeSubpage

        openApiManagerAction = { onBackRefresh ->
            if (activeSubpageView == null) {
                subpageBackCallback = onBackRefresh
                val apiView = buildApiManager(onBack = { closeSubpage() })
                activeSubpageView = apiView
                contentArea.visibility = View.GONE
                bottomBarWrapper.visibility = View.GONE
                headerRow.visibility = View.GONE
                bodySlot.addView(apiView)
            }
        }

        openWordReplacementManagerAction = { onBackRefresh ->
            if (activeSubpageView == null) {
                subpageBackCallback = onBackRefresh
                val repView = buildWordReplacementManager(this, onBack = { closeSubpage() })
                activeSubpageView = repView
                contentArea.visibility = View.GONE
                bottomBarWrapper.visibility = View.GONE
                headerRow.visibility = View.GONE
                bodySlot.addView(repView)
            }
        }

        // Load initial remembered tab
        selectTab(currentTabIdx)

        if (!service.windowManager.safeAddView(panelView, panelParams, service)) {
            dismissImmediate()
            return
        }
        activePanelView = panelView

        // Slide-up entrance animation
        sheetContainer.translationY = sheetHeightPx.toFloat()
        panelView.post {
            panelView.requestFocus()
            panelView.requestApplyInsets()
            scrimView.animate().alpha(1f).setDuration(180).start()
            sheetContainer.animate()
                .translationY(0f)
                .setDuration(200)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
    }
}
