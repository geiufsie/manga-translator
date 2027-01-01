package com.mangatranslator.service

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Typeface
import android.view.View
import com.mangatranslator.bubble.BubbleType
import com.mangatranslator.ocr.SourceLanguage
import com.mangatranslator.translate.EngineStats
import com.mangatranslator.translate.GoogleTranslateClient
import com.mangatranslator.translate.LocalGemmaModelDownloader
import com.mangatranslator.translate.LocalGemmaTranslateClient
import com.mangatranslator.translate.TargetLanguage
import com.mangatranslator.translate.TranslationEngine
import com.mangatranslator.translate.WordReplacementRule
import kotlinx.coroutines.CoroutineScope

/**
 * Host abstraction shared by Quick Panel ([QuickPanelController], `isBrowserMode = false`)
 * and Browser Settings ([com.mangatranslator.browser.BrowserSettingsSheet], `isBrowserMode = true`)
 * so both surfaces reuse the exact same `"Dịch"`, `"Ngữ cảnh"`, `"Hiển thị"`, and
 * `"Từ điển thay thế"` UI without duplicating logic or breaking Overlay-only features.
 */
interface QuickPanelTabHost {
    val context: Context
    val prefs: SharedPreferences
    val kit: QuickPanelUiKit
    val scope: CoroutineScope
    val isBrowserMode: Boolean

    fun dpToPx(dp: Int): Int

    var sourceLanguage: SourceLanguage
    var targetLanguage: TargetLanguage
    var activeEngine: TranslationEngine

    fun engineSummaryModel(engine: TranslationEngine): String
    fun engineStats(engine: TranslationEngine): EngineStats
    fun keyCount(engine: TranslationEngine): Int

    fun googleClient(): GoogleTranslateClient
    fun localGemmaClient(): LocalGemmaTranslateClient?
    fun localGemmaDownloader(): LocalGemmaModelDownloader?
    fun onHeavyModelPreferenceChanged(qualityOn: Boolean)

    var bubbleDistinctionEnabled: Boolean
    var streamingEnabled: Boolean
    var useCacheEnabled: Boolean
    var wordReplacementsEnabled: Boolean
    var wordReplacementRules: List<WordReplacementRule>
    fun clearContextHistory()

    fun getFontManager(): FontManager
    fun setBubbleFont(type: BubbleType, key: String, tf: Typeface)
    fun getBubbleFontStyle(type: BubbleType): Int
    fun setBubbleFontStyle(type: BubbleType, style: Int)
    fun getBubbleFontSizeOverride(type: BubbleType): Float
    fun setBubbleFontSizeOverride(type: BubbleType, sizeSp: Float)

    var inpaintEnabled: Boolean
    var inpaintDilatePx: Int
    var nightFilterFixEnabled: Boolean

    fun setCharacterRelationship(instruction: String, innerThoughts: String)

    /**
     * Notify host that a translation or display setting changed.
     *
     * @param coalesce `true` for continuous edits (e.g. temperature slider drag ticks or
     *                 relationship text watcher keystrokes) so Browser mode can defer
     *                 [com.mangatranslator.browser.InlineWebTranslator] teardown until tab
     *                 leave or sheet dismiss; `false` for discrete selections/toggles.
     */
    fun onDisplayOrTranslationChanged(coalesce: Boolean = false)

    fun onHeaderNeedsRefresh()
    fun setDismissPopupAction(action: (() -> Boolean)?)
    fun openApiManager(onBackRefresh: () -> Unit)
    fun openWordReplacementManager(onBackRefresh: () -> Unit)

    fun launchFontPicker(editType: BubbleType) {}
    fun registerFontsChangedListener(listener: (() -> Unit)?) {}

    /** Overlay-only Fan Translation sub-tab content; returns `null` in browser mode. */
    fun buildFanTabView(): View? = null
}
