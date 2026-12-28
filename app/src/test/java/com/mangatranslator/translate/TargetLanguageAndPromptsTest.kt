package com.mangatranslator.translate

import com.mangatranslator.ocr.SourceLanguage
import com.mangatranslator.service.QuickPanelLayoutHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TargetLanguageAndPromptsTest {

    @Test
    fun all59MlKitLanguagesPresentUniqueAndAlphabetical() {
        val entries = TargetLanguage.entries
        assertEquals(59, entries.size)
        assertEquals(59, entries.map { it.mlKitCode }.toSet().size)
        assertEquals(59, entries.map { it.prefCode }.toSet().size)

        // Verify strict alphabetical order by displayName
        val names = entries.map { it.displayName }
        assertEquals(names.sortedBy { it.lowercase() }, names)
    }

    @Test
    fun fromPref_preservesLegacyVnEnAndParsesNewLanguages() {
        assertEquals(TargetLanguage.VIETNAMESE, TargetLanguage.fromPref("VN"))
        assertEquals(TargetLanguage.VIETNAMESE, TargetLanguage.fromPref("VI"))
        assertEquals(TargetLanguage.VIETNAMESE, TargetLanguage.fromPref(null))
        assertEquals(TargetLanguage.VIETNAMESE, TargetLanguage.fromPref("UNKNOWN_XYZ"))
        assertEquals(TargetLanguage.ENGLISH, TargetLanguage.fromPref("EN"))
        assertEquals(TargetLanguage.CHINESE, TargetLanguage.fromPref("ZH"))
        assertEquals(TargetLanguage.KOREAN, TargetLanguage.fromPref("ko"))
        assertEquals(TargetLanguage.SPANISH, TargetLanguage.fromPref("SPANISH"))
    }

    @Test
    fun matchesQuery_findsByEnglishNativeAndCode() {
        assertTrue(TargetLanguage.VIETNAMESE.matchesQuery("việt"))
        assertTrue(TargetLanguage.VIETNAMESE.matchesQuery("vietnamese"))
        assertTrue(TargetLanguage.VIETNAMESE.matchesQuery("vi"))
        assertTrue(TargetLanguage.CHINESE.matchesQuery("中文"))
        assertTrue(TargetLanguage.KOREAN.matchesQuery("한국"))
        assertFalse(TargetLanguage.JAPANESE.matchesQuery("spanish"))
    }

    @Test
    fun prompts_parameterizeCorrectlyForNonVietnameseTargets() {
        // JP -> Spanish uses JP->EN template adapted to Spanish
        val jpEs = TranslationPrompts.selectPrompt(SourceLanguage.JAPANESE, TargetLanguage.SPANISH)
        assertTrue(jpEs.contains("JP→ES"))
        assertTrue(jpEs.contains("1. OUTPUT: Spanish only."))
        assertTrue(jpEs.contains("Natural manga Spanish"))

        // CN -> Korean uses CN->EN template adapted to Korean
        val cnKo = TranslationPrompts.selectPrompt(SourceLanguage.CHINESE, TargetLanguage.KOREAN)
        assertTrue(cnKo.contains("CN→KO"))
        assertTrue(cnKo.contains("1. OUTPUT: Korean only."))

        // EN -> Chinese uses EN->TARGET template adapted to Chinese (Simplified)
        val enZh = TranslationPrompts.selectPrompt(SourceLanguage.ENGLISH, TargetLanguage.CHINESE)
        assertTrue(enZh.contains("EN→ZH"))
        assertTrue(enZh.contains("1. OUTPUT: Chinese (Simplified) only."))

        // English remains exact legacy JP->EN prompt
        val jpEn = TranslationPrompts.selectPrompt(SourceLanguage.JAPANESE, TargetLanguage.ENGLISH)
        assertEquals(TranslationPrompts.SYSTEM_PROMPT_JP_EN, jpEn)

        // Batch instruction uses target promptName
        val batchFr = TranslationPrompts.batchInstruction(5, TargetLanguage.FRENCH)
        assertTrue(batchFr.contains("Translate 5 items to French."))
    }

    @Test
    fun relationships_enabledOnlyForVietnamese() {
        assertTrue(QuickPanelLayoutHelper.shouldShowRelationships(TargetLanguage.VIETNAMESE))
        for (lang in TargetLanguage.entries) {
            if (lang != TargetLanguage.VIETNAMESE) {
                assertFalse("Expected relationships hidden for $lang", QuickPanelLayoutHelper.shouldShowRelationships(lang))
            }
        }
    }

    @Test
    fun prompts_enforcePreservingJapaneseHonorificSuffixesOnNames() {
        val jpVn = TranslationPrompts.selectPrompt(SourceLanguage.JAPANESE, TargetLanguage.VIETNAMESE)
        assertTrue(jpVn.contains("-san, -chan, -kun, -sama"))
        assertTrue(jpVn.contains("BẮT BUỘC giữ nguyên hậu tố"))
        assertTrue(jpVn.contains("khi đứng một mình không kèm tên"))

        val enVn = TranslationPrompts.selectPrompt(SourceLanguage.ENGLISH, TargetLanguage.VIETNAMESE)
        assertTrue(enVn.contains("-san, -chan, -kun, -sama"))
        assertTrue(enVn.contains("BẮT BUỘC giữ nguyên hậu tố"))

        val gemmaClient = LocalGemmaTranslateClient().apply {
            sourceLanguage = SourceLanguage.JAPANESE
            targetLanguage = TargetLanguage.VIETNAMESE
        }
        val gemmaVn = gemmaClient.buildCompactSystemPrompt()
        assertTrue(gemmaVn.contains("-san, -chan, -kun, -sama"))
        assertTrue(gemmaVn.contains("BẮT BUỘC giữ nguyên hậu tố"))
    }
}
