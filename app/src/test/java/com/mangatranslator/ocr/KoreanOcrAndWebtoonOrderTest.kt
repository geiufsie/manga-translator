package com.mangatranslator.ocr

import com.mangatranslator.service.DetectionSortUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KoreanOcrAndWebtoonOrderTest {

    @Test
    fun filterByLanguage_korean_keepsHangulAndRejectsNoise() {
        val sample = """
            안녕하세요!
            12345
            !!...
            OKAY
            잠깐만 어디 가는 거야?
        """.trimIndent()
        val filtered = PaddleOcrUtils.filterByLanguage(sample, SourceLanguage.KOREAN)
        assertTrue(filtered.contains("안녕하세요!"))
        assertTrue(filtered.contains("잠깐만 어디 가는 거야?"))
        assertTrue(filtered.contains("OKAY"))
        assertEquals(false, filtered.contains("12345"))
        assertEquals(false, filtered.contains("!!..."))
    }

    @Test
    fun sortWebtoonIndices_readsStrictlyTopToBottomThenLeftToRight() {
        // Staggered vertical webtoon strip:
        //  [0] top-right (y=100..180, x=500..760)
        //  [1] top-left  (y=110..190, x=80..320) -> same horizontal band as [0], comes BEFORE [0] (LTR)!
        //  [2] mid       (y=420..520, x=400..700)
        //  [3] bottom    (y=800..900, x=120..360)
        val boxes = listOf(
            floatArrayOf(500f, 100f, 760f, 180f),
            floatArrayOf(80f, 110f, 320f, 190f),
            floatArrayOf(400f, 420f, 700f, 520f),
            floatArrayOf(120f, 800f, 360f, 900f)
        )
        assertEquals(listOf(1, 0, 2, 3), DetectionSortUtils.sortWebtoonIndices(boxes))
    }

    @Test
    fun sortLineBoxes_koreanHorizontalAlwaysTopToBottomLeftToRight() {
        val boxes = listOf(
            PaddleOcrUtils.TextBox(300, 100, 420, 140),
            PaddleOcrUtils.TextBox(40, 102, 180, 142),
            PaddleOcrUtils.TextBox(50, 160, 220, 200)
        )
        val sorted = PaddleOcrUtils.sortLineBoxes(boxes, isChinese = false)
        assertEquals(listOf(40, 300, 50), sorted.map { it.left })
    }
}
