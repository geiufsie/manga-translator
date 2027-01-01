package com.mangatranslator.service

import com.mangatranslator.translate.TargetLanguage
import com.mangatranslator.translate.TranslationEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickPanelLayoutHelperTest {

    @Test
    fun `computeSheetMaxHeight targets 75 percent of portrait screen`() {
        // Redmi peridot 1220x2712 -> 75% = 2034
        assertEquals(2034, QuickPanelLayoutHelper.computeSheetMaxHeight(2712))
        // Standard 1080x2400 -> 75% = 1800
        assertEquals(1800, QuickPanelLayoutHelper.computeSheetMaxHeight(2400))
    }

    @Test
    fun `computeSheetMaxHeight respects bounds for small or invalid screens`() {
        assertEquals(
            QuickPanelLayoutHelper.MIN_SHEET_HEIGHT_PX,
            QuickPanelLayoutHelper.computeSheetMaxHeight(0)
        )
        // Very small screen (e.g. split-screen 300px) should not exceed screen height
        assertEquals(300, QuickPanelLayoutHelper.computeSheetMaxHeight(300))
        // Fraction clamped within [0.45, 0.90]
        assertEquals(900, QuickPanelLayoutHelper.computeSheetMaxHeight(1000, 1.5f))
        assertEquals(450, QuickPanelLayoutHelper.computeSheetMaxHeight(1000, 0.1f))
    }

    @Test
    fun `shouldDismissOnSwipe triggers on distance threshold or fast downward flick`() {
        val sheetH = 2000 // 25% threshold = 500px
        assertTrue(QuickPanelLayoutHelper.shouldDismissOnSwipe(500f, 0f, sheetH))
        assertTrue(QuickPanelLayoutHelper.shouldDismissOnSwipe(650f, 100f, sheetH))
        assertTrue(QuickPanelLayoutHelper.shouldDismissOnSwipe(60f, 1100f, sheetH))

        // Small accidental drag or upward drag must not dismiss
        assertFalse(QuickPanelLayoutHelper.shouldDismissOnSwipe(120f, 100f, sheetH))
        assertFalse(QuickPanelLayoutHelper.shouldDismissOnSwipe(0f, 1200f, sheetH))
        assertFalse(QuickPanelLayoutHelper.shouldDismissOnSwipe(-200f, 1500f, sheetH))
    }

    @Test
    fun `formatStatusSummary normalizes VN to VI and contains no arrow or icon glyphs`() {
        val summary = QuickPanelLayoutHelper.formatStatusSummary("jp", "VN", "Gemini")
        assertEquals("JP - VI · Gemini", summary)
        assertFalse(summary.contains("→"))
        assertFalse(summary.contains("↔"))
        assertFalse(summary.contains("←"))

        assertEquals(
            "EN - EN · Cloudflare",
            QuickPanelLayoutHelper.formatStatusSummary("EN", "EN", "Cloudflare")
        )
        assertEquals(
            "JP - VI · Gemini",
            QuickPanelLayoutHelper.formatStatusSummary("", "", "")
        )
    }

    @Test
    fun `clampTabIndex safely migrates out-of-range legacy 6-tab indices to 0`() {
        assertEquals(0, QuickPanelLayoutHelper.clampTabIndex(0))
        assertEquals(1, QuickPanelLayoutHelper.clampTabIndex(1))
        assertEquals(2, QuickPanelLayoutHelper.clampTabIndex(2))
        assertEquals(3, QuickPanelLayoutHelper.clampTabIndex(3))
        // Legacy tab indices 4 and 5 from older 6-tab panel must clamp safely
        assertEquals(0, QuickPanelLayoutHelper.clampTabIndex(4))
        assertEquals(0, QuickPanelLayoutHelper.clampTabIndex(5))
        assertEquals(0, QuickPanelLayoutHelper.clampTabIndex(-1))
    }

    @Test
    fun `optionsForEngine exposes only controls applicable to each engine`() {
        val gemini = QuickPanelLayoutHelper.optionsForEngine(TranslationEngine.GEMINI)
        assertTrue(gemini.showHeavyModel)
        assertTrue(gemini.showThinkingMode)
        assertTrue(gemini.showTemperature)
        assertTrue(gemini.showClearContext)
        assertTrue(gemini.showApiKeyManager)

        listOf(
            TranslationEngine.GROQ,
            TranslationEngine.CLOUDFLARE,
            TranslationEngine.NVIDIA_NIM
        ).forEach { engine ->
            val vis = QuickPanelLayoutHelper.optionsForEngine(engine)
            assertTrue(vis.showHeavyModel)
            assertFalse(vis.showThinkingMode)
            assertTrue(vis.showTemperature)
            assertTrue(vis.showClearContext)
            assertTrue(vis.showApiKeyManager)
        }

        val gemma = QuickPanelLayoutHelper.optionsForEngine(TranslationEngine.LOCAL_GEMMA4)
        assertFalse(gemma.showHeavyModel)
        assertFalse(gemma.showThinkingMode)
        assertTrue(gemma.showTemperature)
        assertTrue(gemma.showClearContext)
        assertFalse(gemma.showApiKeyManager)

        val google = QuickPanelLayoutHelper.optionsForEngine(TranslationEngine.GOOGLE)
        assertFalse(google.showHeavyModel)
        assertFalse(google.showThinkingMode)
        assertFalse(google.showTemperature)
        assertFalse(google.showClearContext)
        assertFalse(google.showApiKeyManager)
    }

    @Test
    fun `advancedScanSummary reports default, custom count, and OCR Test priority`() {
        assertEquals(
            "Mặc định",
            QuickPanelLayoutHelper.advancedScanSummary(
                preprocessGrayscale = false,
                finalSweepEnabled = false,
                ocrOnlyMode = false,
                isEnglish = false
            )
        )
        assertEquals(
            "Default",
            QuickPanelLayoutHelper.advancedScanSummary(
                preprocessGrayscale = false,
                finalSweepEnabled = false,
                ocrOnlyMode = false,
                isEnglish = true
            )
        )
        assertEquals(
            "2 tùy chỉnh",
            QuickPanelLayoutHelper.advancedScanSummary(
                preprocessGrayscale = true,
                finalSweepEnabled = true,
                ocrOnlyMode = false,
                isEnglish = false
            )
        )
        assertEquals(
            "OCR Test",
            QuickPanelLayoutHelper.advancedScanSummary(
                preprocessGrayscale = true,
                finalSweepEnabled = true,
                ocrOnlyMode = true,
                isEnglish = false
            )
        )
    }

    @Test
    fun `resolveGenderPairAfterToggle prevents accidental Nam x Nam on 2-character pairs`() {
        assertEquals(listOf("F", "M"), QuickPanelLayoutHelper.resolveGenderPairAfterToggle(listOf("M", "F"), 0))
        assertEquals(listOf("F", "M"), QuickPanelLayoutHelper.resolveGenderPairAfterToggle(listOf("M", "F"), 1))
        assertEquals(listOf("M", "F"), QuickPanelLayoutHelper.resolveGenderPairAfterToggle(listOf("F", "M"), 0))
        assertEquals(listOf("M", "F"), QuickPanelLayoutHelper.resolveGenderPairAfterToggle(listOf("?", "?"), 0))
        assertEquals(listOf("F", "M"), QuickPanelLayoutHelper.resolveGenderPairAfterToggle(listOf("M", "M"), 0))
        assertEquals(listOf("M", "F"), QuickPanelLayoutHelper.resolveGenderPairAfterToggle(listOf("M", "M"), 1))

        // 3+ characters cycle independently
        assertEquals(listOf("F", "M", "?"), QuickPanelLayoutHelper.resolveGenderPairAfterToggle(listOf("M", "M", "?"), 0))
        assertEquals(listOf("M", "M", "M"), QuickPanelLayoutHelper.resolveGenderPairAfterToggle(listOf("M", "M", "?"), 2))
    }

    @Test
    fun `nextDefaultGender alternates opposite gender and presets never produce Nam x Nam`() {
        assertEquals("M", QuickPanelLayoutHelper.nextDefaultGender(emptyList()))
        assertEquals("F", QuickPanelLayoutHelper.nextDefaultGender(listOf("M")))
        assertEquals("M", QuickPanelLayoutHelper.nextDefaultGender(listOf("M", "F")))

        com.mangatranslator.util.UiStrings.presets.forEach { (label, data) ->
            val (gA, gB, _) = data
            assertTrue("Preset '$label' must be opposite-gender M/F pair, got ($gA, $gB)",
                (gA == "M" && gB == "F") || (gA == "F" && gB == "M")
            )
        }
    }

    @Test
    fun `shouldClearInnerThoughts returns true when no non-blank relationships remain`() {
        assertTrue(QuickPanelLayoutHelper.shouldClearInnerThoughts(emptyList()))
        assertTrue(QuickPanelLayoutHelper.shouldClearInnerThoughts(listOf("", "   ")))
        assertFalse(QuickPanelLayoutHelper.shouldClearInnerThoughts(listOf("mẹ")))
        assertFalse(QuickPanelLayoutHelper.shouldClearInnerThoughts(listOf("", "anh")))
    }

    @Test
    fun `resolveTabSwipeTarget switches tabs on distance or velocity and clamps at edges`() {
        // Container width = 1000 -> 16% threshold = 160px
        assertEquals(1, QuickPanelLayoutHelper.resolveTabSwipeTarget(0, -180f, 0f, 1000))
        assertEquals(0, QuickPanelLayoutHelper.resolveTabSwipeTarget(1, 180f, 0f, 1000))
        // Fast flick triggers even below distance threshold
        assertEquals(2, QuickPanelLayoutHelper.resolveTabSwipeTarget(1, -50f, -700f, 1000))
        // Small accidental drag stays on current tab
        assertEquals(1, QuickPanelLayoutHelper.resolveTabSwipeTarget(1, -80f, -100f, 1000))
        // Boundaries clamp safely
        assertEquals(0, QuickPanelLayoutHelper.resolveTabSwipeTarget(0, 300f, 900f, 1000))
        assertEquals(3, QuickPanelLayoutHelper.resolveTabSwipeTarget(3, -300f, -900f, 1000))
    }

    @Test
    fun `shouldShowRelationships hides Vietnamese pronoun tab when target is English`() {
        assertTrue(QuickPanelLayoutHelper.shouldShowRelationships(TargetLanguage.VIETNAMESE))
        assertFalse(QuickPanelLayoutHelper.shouldShowRelationships(TargetLanguage.ENGLISH))
    }

    @Test
    fun `english prompts ignore Vietnamese relationship and inner thought pronouns`() {
        val sysPrompt = com.mangatranslator.translate.TranslationPrompts.buildSystemPrompt(
            source = com.mangatranslator.ocr.SourceLanguage.JAPANESE,
            target = TargetLanguage.ENGLISH,
            relationship = "mẹ-con"
        )
        assertFalse(sysPrompt.contains("mẹ-con"))
        assertFalse(sysPrompt.contains("CHARACTER RELATIONSHIP"))
        assertTrue(sysPrompt.contains("I / you"))

        val userPrompt = com.mangatranslator.translate.TranslationPrompts.buildUserPrompt(
            texts = listOf("[THOẠI] こんにちは", "[NỘI TÂM] どうしよう"),
            target = TargetLanguage.ENGLISH,
            relationship = "mẹ-con",
            innerPronouns = "tôi - bà ấy"
        )
        assertFalse(userPrompt.contains("XƯNG HÔ"))
        assertFalse(userPrompt.contains("tôi - bà ấy"))
        assertTrue(userPrompt.contains("[THOẠI] こんにちは"))
        assertTrue(userPrompt.contains("[NỘI TÂM] どうしよう"))
    }

    @Test
    fun `shouldShowOcrBackendSelector is only true for Japanese`() {
        assertTrue(QuickPanelLayoutHelper.shouldShowOcrBackendSelector(com.mangatranslator.ocr.SourceLanguage.JAPANESE))
        assertFalse(QuickPanelLayoutHelper.shouldShowOcrBackendSelector(com.mangatranslator.ocr.SourceLanguage.ENGLISH))
        assertFalse(QuickPanelLayoutHelper.shouldShowOcrBackendSelector(com.mangatranslator.ocr.SourceLanguage.CHINESE))
    }

    @Test
    fun `activeModeTags reports active special modes and suppresses Zone when VN is active`() {
        assertEquals(
            emptyList<String>(),
            QuickPanelLayoutHelper.activeModeTags(
                vnMode = false, fanMode = false, detectZone = false, ocrOnly = false, isEnglish = false
            )
        )
        assertEquals(
            listOf("VN", "Fan", "OCR Test"),
            QuickPanelLayoutHelper.activeModeTags(
                vnMode = true, fanMode = true, detectZone = true, ocrOnly = true, isEnglish = false
            )
        )
        assertEquals(
            listOf("Vùng"),
            QuickPanelLayoutHelper.activeModeTags(
                vnMode = false, fanMode = false, detectZone = true, ocrOnly = false, isEnglish = false
            )
        )
        assertEquals(
            listOf("Zone"),
            QuickPanelLayoutHelper.activeModeTags(
                vnMode = false, fanMode = false, detectZone = true, ocrOnly = false, isEnglish = true
            )
        )
    }

    @Test
    fun `aiTuningSummary and vnDetailSummary format compact header previews`() {
        assertEquals("Temp 0.30", QuickPanelLayoutHelper.aiTuningSummary(0.3f))
        assertEquals("Temp 0.00", QuickPanelLayoutHelper.aiTuningSummary(-0.5f))
        assertEquals("Temp 1.00", QuickPanelLayoutHelper.aiTuningSummary(2.0f))

        assertEquals("Auto", QuickPanelLayoutHelper.vnDetailSummary(0f, false, 1000L, false))
        assertEquals("14sp · Tự quét 1s", QuickPanelLayoutHelper.vnDetailSummary(14f, true, 1000L, false))
        assertEquals("Auto · Auto 0.5s", QuickPanelLayoutHelper.vnDetailSummary(0f, true, 500L, true))
    }

    @Test
    fun `clampTabIndex supports 5-tab browser settings and clamps out-of-range indices`() {
        assertEquals(5, QuickPanelLayoutHelper.BROWSER_TAB_COUNT)
        for (i in 0 until QuickPanelLayoutHelper.BROWSER_TAB_COUNT) {
            assertEquals(i, QuickPanelLayoutHelper.clampTabIndex(i, QuickPanelLayoutHelper.BROWSER_TAB_COUNT))
        }
        assertEquals(0, QuickPanelLayoutHelper.clampTabIndex(-1, QuickPanelLayoutHelper.BROWSER_TAB_COUNT))
        assertEquals(0, QuickPanelLayoutHelper.clampTabIndex(5, QuickPanelLayoutHelper.BROWSER_TAB_COUNT))
        assertEquals(0, QuickPanelLayoutHelper.clampTabIndex(99, QuickPanelLayoutHelper.BROWSER_TAB_COUNT))
    }

    @Test
    fun `resolveTabSwipeTarget respects custom 5-tab count boundaries`() {
        assertEquals(4, QuickPanelLayoutHelper.resolveTabSwipeTarget(3, -200f, 0f, 1000, QuickPanelLayoutHelper.BROWSER_TAB_COUNT))
        assertEquals(4, QuickPanelLayoutHelper.resolveTabSwipeTarget(4, -200f, -900f, 1000, QuickPanelLayoutHelper.BROWSER_TAB_COUNT))
        assertEquals(3, QuickPanelLayoutHelper.resolveTabSwipeTarget(4, 200f, 0f, 1000, QuickPanelLayoutHelper.BROWSER_TAB_COUNT))
    }

    @Test
    fun `browser mode hides overlay-only fan tab, font size stepper, font import, and night filter fix`() {
        assertTrue(QuickPanelLayoutHelper.shouldShowFanTab(isBrowserMode = false))
        assertFalse(QuickPanelLayoutHelper.shouldShowFanTab(isBrowserMode = true))

        assertTrue(QuickPanelLayoutHelper.shouldShowFontSizeStepper(isBrowserMode = false))
        assertFalse(QuickPanelLayoutHelper.shouldShowFontSizeStepper(isBrowserMode = true))

        assertTrue(QuickPanelLayoutHelper.shouldShowFontImportAction(isBrowserMode = false))
        assertFalse(QuickPanelLayoutHelper.shouldShowFontImportAction(isBrowserMode = true))

        assertTrue(QuickPanelLayoutHelper.shouldShowNightFilterFix(isBrowserMode = false))
        assertFalse(QuickPanelLayoutHelper.shouldShowNightFilterFix(isBrowserMode = true))
    }
}
