package com.mangatranslator.translate

import com.mangatranslator.ocr.SourceLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationPostProcessTest {

    @Test
    fun `stripNonVietnameseScripts removes trailing Japanese kana kanji and CJK punctuation`() {
        assertEquals("Không thể nào!", TranslationRouter.stripNonVietnameseScripts("Không thể nàoっ!"))
        assertEquals("Dừng lại", TranslationRouter.stripNonVietnameseScripts("Dừng lạiつ"))
        assertEquals("Ááá!!", TranslationRouter.stripNonVietnameseScripts("Áááー!!"))
        assertEquals("Chuyện đó...", TranslationRouter.stripNonVietnameseScripts("Chuyện đó... つ"))
        assertEquals("Anh đang làm gì thế?", TranslationRouter.stripNonVietnameseScripts("Anh đang làm gì thế? なにしてるの"))
        assertEquals("Chuyện đó...", TranslationRouter.stripNonVietnameseScripts("Chuyện đó... (そうか)"))
        assertEquals("Mình hiểu rồi", TranslationRouter.stripNonVietnameseScripts("Mình hiểu rồi。なるほど"))
        assertEquals("Hả?!", TranslationRouter.stripNonVietnameseScripts("Hả？！"))
    }

    @Test
    fun `stripNonVietnameseScripts preserves Vietnamese and Latin names or terms`() {
        assertEquals(
            "Sakura-san, OK chưa? Boss mạnh quá!",
            TranslationRouter.stripNonVietnameseScripts("Sakura-san, OK chưa? Boss mạnh quá!")
        )
        assertEquals("", TranslationRouter.stripNonVietnameseScripts("何だこれっ！"))
    }

    @Test
    fun `stripResidualScripts preserves Chinese Japanese and Korean targets and strips CJK for all other 56 targets`() {
        assertEquals("你好，世界！", TranslationRouter.stripResidualScripts("你好，世界！", TargetLanguage.CHINESE))
        assertEquals("こんにちは、世界！", TranslationRouter.stripResidualScripts("こんにちは、世界！", TargetLanguage.JAPANESE))
        assertEquals("안녕하세요, 세계!", TranslationRouter.stripResidualScripts("안녕하세요, 세계!", TargetLanguage.KOREAN))

        val samples = mapOf(
            TargetLanguage.VIETNAMESE to "Xin chào",
            TargetLanguage.ENGLISH to "Hello",
            TargetLanguage.UKRAINIAN to "Привіт",
            TargetLanguage.RUSSIAN to "Привет",
            TargetLanguage.ARABIC to "مرحبا",
            TargetLanguage.HEBREW to "שלום",
            TargetLanguage.PERSIAN to "سلام",
            TargetLanguage.URDU to "ہیلو",
            TargetLanguage.HINDI to "नमस्ते",
            TargetLanguage.BENGALI to "হ্যালো",
            TargetLanguage.GUJARATI to "નમસ્તે",
            TargetLanguage.KANNADA to "ನಮಸ್ಕಾರ",
            TargetLanguage.TAMIL to "வணக்கம்",
            TargetLanguage.TELUGU to "నమస్కారం",
            TargetLanguage.THAI to "สวัสดี",
            TargetLanguage.GREEK to "Γεια σου",
            TargetLanguage.GEORGIAN to "გამარჯობა",
            TargetLanguage.TURKISH to "Merhaba",
            TargetLanguage.FRENCH to "Bonjour",
            TargetLanguage.GERMAN to "Hallo",
            TargetLanguage.WELSH to "Helo"
        )
        for ((lang, sample) in samples) {
            assertEquals("Failed for $lang", sample, TranslationRouter.stripResidualScripts("${sample}っ", lang))
        }
        val nonCjk = TargetLanguage.entries.filterNot {
            it == TargetLanguage.CHINESE || it == TargetLanguage.JAPANESE || it == TargetLanguage.KOREAN
        }
        assertEquals(56, nonCjk.size)
        for (lang in nonCjk) {
            assertEquals("Residual CJK not stripped for $lang", "Test!", TranslationRouter.stripResidualScripts("Testっ！", lang))
        }
    }

    @Test
    fun `isUntranslated handles all 59 target languages across JP EN and CN sources`() {
        assertEquals(59, TargetLanguage.entries.size)
        for (target in TargetLanguage.entries) {
            assertTrue("Blank must be untranslated for $target", TranslationRouter.isUntranslated("   ", SourceLanguage.ENGLISH, target))
            assertTrue("Blank must be untranslated for $target", TranslationRouter.isUntranslated("", SourceLanguage.JAPANESE, target))
            assertTrue("Blank must be untranslated for $target", TranslationRouter.isUntranslated("", SourceLanguage.CHINESE, target))
            assertFalse(
                "EN->$target must accept proper nouns/URLs/non-blank output without diacritic check",
                TranslationRouter.isUntranslated("HTTP://EXAMPLE.COM UMA MUSUME", SourceLanguage.ENGLISH, target)
            )
            if (target != TargetLanguage.CHINESE && target != TargetLanguage.JAPANESE) {
                assertTrue(
                    "JP->$target must reject untranslated Japanese",
                    TranslationRouter.isUntranslated("こんにちは世界", SourceLanguage.JAPANESE, target)
                )
                assertTrue(
                    "CN->$target must reject untranslated Chinese",
                    TranslationRouter.isUntranslated("你好世界今天", SourceLanguage.CHINESE, target)
                )
            }
        }
        assertFalse(TranslationRouter.isUntranslated("你好世界", SourceLanguage.JAPANESE, TargetLanguage.CHINESE))
        assertTrue(TranslationRouter.isUntranslated("こんにちは世界", SourceLanguage.JAPANESE, TargetLanguage.CHINESE))
        assertFalse(TranslationRouter.isUntranslated("こんにちは世界", SourceLanguage.CHINESE, TargetLanguage.JAPANESE))
        assertFalse(TranslationRouter.isUntranslated("你好世界", SourceLanguage.CHINESE, TargetLanguage.CHINESE))
        assertFalse(TranslationRouter.isUntranslated("こんにちは世界", SourceLanguage.JAPANESE, TargetLanguage.JAPANESE))
        assertFalse(TranslationRouter.isUntranslated("안녕하세요 세계", SourceLanguage.JAPANESE, TargetLanguage.KOREAN))
        assertFalse(TranslationRouter.isUntranslated("안녕하세요 세계", SourceLanguage.CHINESE, TargetLanguage.KOREAN))
    }
}
