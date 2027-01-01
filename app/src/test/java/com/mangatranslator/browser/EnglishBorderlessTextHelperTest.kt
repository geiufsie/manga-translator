package com.mangatranslator.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EnglishBorderlessTextHelperTest {

    @Test
    fun isLikelyEnglishSpeechLine_keepsEnglishAndRejectsSfxOrNoise() {
        assertTrue(EnglishBorderlessTextHelper.isLikelyEnglishSpeechLine("SHE'S", SimpleBox(10, 10, 120, 42)))
        assertTrue(EnglishBorderlessTextHelper.isLikelyEnglishSpeechLine("HOLDING MY", SimpleBox(10, 45, 160, 75)))
        assertFalse(EnglishBorderlessTextHelper.isLikelyEnglishSpeechLine("!!...", SimpleBox(10, 10, 80, 40)))
        assertFalse(EnglishBorderlessTextHelper.isLikelyEnglishSpeechLine("ぶっぽ", SimpleBox(10, 10, 90, 90)))
        assertFalse(EnglishBorderlessTextHelper.isLikelyEnglishSpeechLine("A", SimpleBox(10, 10, 40, 40)))
        assertFalse(EnglishBorderlessTextHelper.isLikelyEnglishSpeechLine("I1234", SimpleBox(10, 10, 100, 40)))
        // Thin vertical speedline sliver
        assertFalse(EnglishBorderlessTextHelper.isLikelyEnglishSpeechLine("II", SimpleBox(10, 10, 30, 220)))
    }

    @Test
    fun joinDeHyphenated_repairsWrappedMangaHyphens() {
        val joined = EnglishBorderlessTextHelper.joinDeHyphenated(
            listOf("AND IT", "KEEPS", "GETTING", "ROUGH-", "ER...")
        )
        assertEquals("AND IT KEEPS GETTING ROUGHER...", joined)
    }

    @Test
    fun mergeLinesIntoBlocks_mergesWrappedParagraphsAndKeepsSeparateColumnsApart() {
        val leftLines = listOf(
            TextLineEntry(SimpleBox(60, 100, 190, 132), "SHE'S"),
            TextLineEntry(SimpleBox(55, 136, 200, 168), "FORCING"),
            TextLineEntry(SimpleBox(65, 172, 185, 204), "ME...")
        )
        val rightLines = listOf(
            TextLineEntry(SimpleBox(980, 110, 1120, 142), "SHE'S..."),
            TextLineEntry(SimpleBox(965, 146, 1140, 178), "HOLDING"),
            TextLineEntry(SimpleBox(980, 182, 1125, 214), "DOWN!")
        )
        val existing = listOf(SimpleBox(40, 1200, 220, 1360))
        val overlapNoise = listOf(TextLineEntry(SimpleBox(50, 1220, 210, 1300), "ALREADY DONE"))

        val merged = EnglishBorderlessTextHelper.mergeLinesIntoBlocks(
            rawLines = leftLines + rightLines + overlapNoise,
            existingBubbles = existing,
            pageWidth = 1280
        )

        assertEquals(2, merged.size)
        val texts = merged.map { it.text }.toSet()
        assertTrue(texts.contains("SHE'S FORCING ME..."))
        assertTrue(texts.contains("SHE'S... HOLDING DOWN!"))
    }
}
