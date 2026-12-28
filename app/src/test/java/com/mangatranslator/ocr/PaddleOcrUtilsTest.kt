package com.mangatranslator.ocr

import com.mangatranslator.ocr.PaddleOcrUtils.TextBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PaddleOcrUtilsTest {

    @Test
    fun ctcGreedyDecode_collapsesRepeatsAndRespectsBlanks() {
        // index 0 = blank, 1 = H, 2 = E, 3 = L, 4 = O, 5 = ' '
        val vocab = listOf("", "H", "E", "L", "O", " ")
        val vocabSize = vocab.size
        // Sequence: H, H, 0, E, L, L, 0, L, O, 0, 5(space), H, 0, I(out of bounds skipped)
        // Expected: "HELLO H"
        val steps = listOf(1, 1, 0, 2, 3, 3, 0, 3, 4, 0, 5, 1)
        val logits = FloatArray(steps.size * vocabSize) { -5f }
        steps.forEachIndexed { t, id ->
            logits[t * vocabSize + id] = 10f
        }

        val decoded = PaddleOcrUtils.ctcGreedyDecode(logits, steps.size, vocabSize, vocab)
        assertEquals("HELLO H", decoded)
    }

    @Test
    fun ctcGreedyDecode_handlesEmptyAndInvalidInputs() {
        assertEquals("", PaddleOcrUtils.ctcGreedyDecode(FloatArray(0), 0, 6, listOf("", "A")))
        assertEquals("", PaddleOcrUtils.ctcGreedyDecode(FloatArray(4), 2, 6, listOf("", "A")))
    }

    @Test
    fun extractDbBoxes_detectsTwoLinesAndFiltersLowScoreNoise() {
        val mapW = 64
        val mapH = 64
        val origW = 128
        val origH = 128
        val prob = FloatArray(mapW * mapH)

        // Line 1: x in 10..40, y in 10..18, high confidence 0.9
        for (y in 10..18) {
            for (x in 10..40) prob[y * mapW + x] = 0.9f
        }
        // Line 2: x in 12..45, y in 36..44, high confidence 0.85
        for (y in 36..44) {
            for (x in 12..45) prob[y * mapW + x] = 0.85f
        }
        // Faint noise patch: confidence 0.35 (< boxThresh 0.5)
        for (y in 52..58) {
            for (x in 10..20) prob[y * mapW + x] = 0.35f
        }

        val boxes = PaddleOcrUtils.extractDbBoxes(
            probMap = prob,
            mapW = mapW,
            mapH = mapH,
            origW = origW,
            origH = origH,
            thresh = 0.3f,
            boxThresh = 0.5f,
            unclipRatio = 1.5f
        )

        assertEquals(2, boxes.size)
        val sorted = PaddleOcrUtils.sortLineBoxes(boxes, isChinese = false)
        assertTrue(sorted[0].top < sorted[1].top)
        // Scaled 2x from 64->128 and unclipped around original lines
        assertTrue(sorted[0].left < 20 && sorted[0].right > 80)
        assertTrue(sorted[1].left < 24 && sorted[1].right > 90)
    }

    @Test
    fun sortLineBoxes_horizontalGroupsSameRowLeftToRight() {
        val boxes = listOf(
            TextBox(120, 10, 220, 40), // row 1 right
            TextBox(20, 60, 180, 90),  // row 2
            TextBox(10, 12, 100, 42)   // row 1 left
        )
        val sorted = PaddleOcrUtils.sortLineBoxes(boxes, isChinese = false)
        assertEquals(TextBox(10, 12, 100, 42), sorted[0])
        assertEquals(TextBox(120, 10, 220, 40), sorted[1])
        assertEquals(TextBox(20, 60, 180, 90), sorted[2])
    }

    @Test
    fun sortLineBoxes_chineseVerticalColumnsRightToLeft() {
        val boxes = listOf(
            TextBox(20, 10, 50, 160),   // left column
            TextBox(110, 120, 140, 240), // right column bottom
            TextBox(112, 10, 142, 100)  // right column top
        )
        val sorted = PaddleOcrUtils.sortLineBoxes(boxes, isChinese = true)
        assertEquals(TextBox(112, 10, 142, 100), sorted[0])
        assertEquals(TextBox(110, 120, 140, 240), sorted[1])
        assertEquals(TextBox(20, 10, 50, 160), sorted[2])
    }

    @Test
    fun filterByLanguage_bilingualSubtitlesKeepOnlySelectedLanguage() {
        val bilingual = "你现在多大？\nhow old are you now"

        assertEquals(
            "how old are you now",
            PaddleOcrUtils.filterByLanguage(bilingual, SourceLanguage.ENGLISH)
        )
        assertEquals(
            "你现在多大？",
            PaddleOcrUtils.filterByLanguage(bilingual, SourceLanguage.CHINESE)
        )
    }

    @Test
    fun filterByLanguage_handlesMixedLineNumbersAndPunctuation() {
        val mixed = "你现在多大？ how old are you now\nI'm 25!\n12345\n!!!"
        assertEquals(
            "how old are you now\nI'm 25!",
            PaddleOcrUtils.filterByLanguage(mixed, SourceLanguage.ENGLISH)
        )

        val multiBilingual = "第一行中文。\nFirst English line.\n第二行中文！\nSecond English line?"
        assertEquals(
            "First English line.\nSecond English line?",
            PaddleOcrUtils.filterByLanguage(multiBilingual, SourceLanguage.ENGLISH)
        )
        assertEquals(
            "第一行中文。\n第二行中文！",
            PaddleOcrUtils.filterByLanguage(multiBilingual, SourceLanguage.CHINESE)
        )

        val chineseWithAcronym = "今天我们去 AI Lab 测试\nSee you tomorrow!"
        assertEquals(
            "今天我们去 AI Lab 测试",
            PaddleOcrUtils.filterByLanguage(chineseWithAcronym, SourceLanguage.CHINESE)
        )
    }
}
