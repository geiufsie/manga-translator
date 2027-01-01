package com.mangatranslator.service

import com.mangatranslator.ocr.SourceLanguage
import com.mangatranslator.translate.TargetLanguage
import com.mangatranslator.translate.TranslationEngine
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure, framework-independent layout and state helpers for the Bottom Sheet Quick Panel.
 */
object QuickPanelLayoutHelper {

    const val TAB_COUNT = 4
    const val BROWSER_TAB_COUNT = 5
    const val DEFAULT_HEIGHT_FRACTION = 0.75f
    const val MIN_SHEET_HEIGHT_PX = 360
    const val SWIPE_DISMISS_FRACTION = 0.25f
    const val SWIPE_DISMISS_VELOCITY_PX_PER_SEC = 900f
    const val TAB_SWIPE_MIN_DISTANCE_FRACTION = 0.16f
    const val TAB_SWIPE_MIN_VELOCITY_PX_PER_SEC = 550f

    /** Which translation option controls actually apply to a given [TranslationEngine]. */
    data class EngineOptionVisibility(
        val showHeavyModel: Boolean,
        val showThinkingMode: Boolean,
        val showTemperature: Boolean,
        val showClearContext: Boolean,
        val showApiKeyManager: Boolean
    )

    fun optionsForEngine(engine: TranslationEngine): EngineOptionVisibility = when (engine) {
        TranslationEngine.GEMINI -> EngineOptionVisibility(
            showHeavyModel = true,
            showThinkingMode = true,
            showTemperature = true,
            showClearContext = true,
            showApiKeyManager = true
        )
        TranslationEngine.GROQ,
        TranslationEngine.CLOUDFLARE,
        TranslationEngine.NVIDIA_NIM -> EngineOptionVisibility(
            showHeavyModel = true,
            showThinkingMode = false,
            showTemperature = true,
            showClearContext = true,
            showApiKeyManager = true
        )
        TranslationEngine.LOCAL_GEMMA4 -> EngineOptionVisibility(
            showHeavyModel = false,
            showThinkingMode = false,
            showTemperature = true,
            showClearContext = true,
            showApiKeyManager = false
        )
        TranslationEngine.GOOGLE -> EngineOptionVisibility(
            showHeavyModel = false,
            showThinkingMode = false,
            showTemperature = false,
            showClearContext = false,
            showApiKeyManager = false
        )
    }

    /** Compact status label for the collapsible Advanced Scan card header. */
    fun advancedScanSummary(
        preprocessGrayscale: Boolean,
        finalSweepEnabled: Boolean,
        ocrOnlyMode: Boolean,
        isEnglish: Boolean
    ): String {
        if (ocrOnlyMode) return "OCR Test"
        var nonDefault = 0
        if (preprocessGrayscale) nonDefault++
        if (finalSweepEnabled) nonDefault++
        return if (nonDefault == 0) {
            if (isEnglish) "Default" else "Mặc định"
        } else {
            if (isEnglish) "$nonDefault custom" else "$nonDefault tùy chỉnh"
        }
    }

    fun computeSheetMaxHeight(
        screenHeightPx: Int,
        heightFraction: Float = DEFAULT_HEIGHT_FRACTION
    ): Int {
        if (screenHeightPx <= 0) return MIN_SHEET_HEIGHT_PX
        val clampedFraction = heightFraction.coerceIn(0.45f, 0.90f)
        val computed = (screenHeightPx * clampedFraction).roundToInt()
        return computed.coerceAtMost(screenHeightPx).coerceAtLeast(
            minOf(MIN_SHEET_HEIGHT_PX, screenHeightPx)
        )
    }

    fun shouldDismissOnSwipe(
        deltaYPx: Float,
        velocityYPxPerSec: Float,
        sheetHeightPx: Int
    ): Boolean {
        if (deltaYPx <= 0f) return false
        val safeHeight = sheetHeightPx.coerceAtLeast(1)
        val distanceThreshold = safeHeight * SWIPE_DISMISS_FRACTION
        return deltaYPx >= distanceThreshold ||
            (deltaYPx > 24f && velocityYPxPerSec >= SWIPE_DISMISS_VELOCITY_PX_PER_SEC)
    }

    fun formatStatusSummary(
        sourceLangCode: String,
        targetLangCode: String,
        engineShortName: String
    ): String {
        val src = sourceLangCode.trim().uppercase().ifEmpty { "JP" }
        val tgt = targetLangCode.trim().uppercase().let { if (it == "VN") "VI" else it }.ifEmpty { "VI" }
        val eng = engineShortName.trim().ifEmpty { "Gemini" }
        return "$src - $tgt · $eng"
    }

    /** Active special-mode pills shown in the Quick Panel header for instant visibility. */
    fun activeModeTags(
        vnMode: Boolean,
        fanMode: Boolean,
        detectZone: Boolean,
        ocrOnly: Boolean,
        isEnglish: Boolean
    ): List<String> {
        val tags = mutableListOf<String>()
        if (vnMode) tags += "VN"
        if (fanMode) tags += "Fan"
        if (detectZone && !vnMode) tags += if (isEnglish) "Zone" else "Vùng"
        if (ocrOnly) tags += "OCR Test"
        return tags
    }

    /** Compact summary shown on the collapsed AI Tuning accordion in Tab 0. */
    fun aiTuningSummary(temperature: Float): String {
        val clamped = temperature.coerceIn(0f, 1f)
        return "Temp %.2f".format(java.util.Locale.US, clamped)
    }

    /** Compact summary shown when Visual Novel detail options are collapsed. */
    val FONT_SIZES = floatArrayOf(
        0f, 5f, 6f, 7f, 8f, 9f, 10f, 12f, 14f, 16f, 18f, 20f, 22f, 24f
    )

    fun fontLabel(f: Float): String = if (f <= 0f) "Auto" else "${f.toInt()}sp"

    fun vnDetailSummary(
        fontSizeSp: Float,
        realtimeEnabled: Boolean,
        intervalMs: Long,
        isEnglish: Boolean
    ): String {
        val sizeStr = fontLabel(fontSizeSp)
        if (!realtimeEnabled) return sizeStr
        val sec = when (intervalMs) {
            500L -> "0.5s"
            1000L -> "1s"
            2000L -> "2s"
            3000L -> "3s"
            else -> "${intervalMs}ms"
        }
        val rt = if (isEnglish) "Auto $sec" else "Tự quét $sec"
        return "$sizeStr · $rt"
    }

    fun clampTabIndex(savedIdx: Int, tabCount: Int = TAB_COUNT): Int {
        if (tabCount <= 0) return 0
        return if (savedIdx in 0 until tabCount) savedIdx else 0
    }

    /**
     * Resolve target tab index after a horizontal swipe gesture on the Quick Panel body.
     * Swipe left (deltaXPx < 0) advances to next tab (+1); swipe right (deltaXPx > 0) goes back (-1).
     */
    fun resolveTabSwipeTarget(
        currentTabIdx: Int,
        deltaXPx: Float,
        velocityXPxPerSec: Float,
        containerWidthPx: Int,
        tabCount: Int = TAB_COUNT
    ): Int {
        if (tabCount <= 1) return 0
        val safeCur = clampTabIndex(currentTabIdx, tabCount)
        val safeWidth = containerWidthPx.coerceAtLeast(1)
        val distThreshold = safeWidth * TAB_SWIPE_MIN_DISTANCE_FRACTION
        val triggered = abs(deltaXPx) >= distThreshold ||
            (abs(deltaXPx) > 24f && abs(velocityXPxPerSec) >= TAB_SWIPE_MIN_VELOCITY_PX_PER_SEC)
        if (!triggered) return safeCur
        val step = if (deltaXPx < 0f) 1 else -1
        return (safeCur + step).coerceIn(0, tabCount - 1)
    }

    /**
     * Resolve updated character genders when the user taps gender on [toggledIndex].
     * For the standard 2-character Nam x Nữ pair, tapping either button cleanly swaps M <-> F
     * so accidental Nam x Nam pairs cannot happen. For 3+ characters, cycles M -> F -> ? -> M.
     */
    fun resolveGenderPairAfterToggle(currentGenders: List<String>, toggledIndex: Int): List<String> {
        if (toggledIndex !in currentGenders.indices) return currentGenders
        val result = currentGenders.toMutableList()
        if (result.size == 2) {
            val otherIdx = 1 - toggledIndex
            val cur = result[toggledIndex]
            val next = if (cur == "M") "F" else "M"
            result[toggledIndex] = next
            result[otherIdx] = if (next == "M") "F" else "M"
            return result
        }
        result[toggledIndex] = when (result[toggledIndex]) {
            "M" -> "F"
            "F" -> "?"
            else -> "M"
        }
        return result
    }

    /** Default gender for a newly added character, favoring opposite gender (Nam x Nữ). */
    fun nextDefaultGender(existingGenders: List<String>): String = when (existingGenders.lastOrNull()) {
        "M" -> "F"
        "F" -> "M"
        else -> "M"
    }

    /** Whether inner-thought pronouns should be cleared after deleting a relationship row. */
    fun shouldClearInnerThoughts(remainingRels: List<String>): Boolean =
        remainingRels.isEmpty() || remainingRels.all { it.isBlank() }

    /** English always uses I/you, so the Vietnamese Relationships & Pronouns sub-tab is hidden. */
    fun shouldShowRelationships(targetLanguage: TargetLanguage): Boolean =
        targetLanguage == TargetLanguage.VIETNAMESE

    /** Charspot vs Hayai ONNX selector only applies to Japanese OCR; EN/CN always use PP-OCRv5. */
    fun shouldShowOcrBackendSelector(sourceLanguage: SourceLanguage): Boolean =
        sourceLanguage == SourceLanguage.JAPANESE

    /** Fan Translation sub-tab only operates inside OverlayService, never in Browser mode. */
    fun shouldShowFanTab(isBrowserMode: Boolean): Boolean = !isBrowserMode

    /** Font size stepper only applies to OverlayService; OffscreenBubbleRenderer auto-sizes text. */
    fun shouldShowFontSizeStepper(isBrowserMode: Boolean): Boolean = !isBrowserMode

    /** Custom font file picker requires OverlayService; hidden inside Browser Settings. */
    fun shouldShowFontImportAction(isBrowserMode: Boolean): Boolean = !isBrowserMode

    /** Night-filter screen-capture inversion only applies to OverlayService, never Browser mode. */
    fun shouldShowNightFilterFix(isBrowserMode: Boolean): Boolean = !isBrowserMode
}
