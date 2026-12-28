package com.mangatranslator.ocr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CharspotOcrEngineTest {

    @Test
    fun `OcrBackend fromPref parses CHARSPOT, migrates legacy MLKIT, and defaults to ONNX`() {
        assertEquals(OcrBackend.CHARSPOT, OcrBackend.fromPref("CHARSPOT"))
        assertEquals(OcrBackend.CHARSPOT, OcrBackend.fromPref("charspot"))
        assertEquals(OcrBackend.CHARSPOT, OcrBackend.fromPref("MLKIT"))
        assertEquals(OcrBackend.CHARSPOT, OcrBackend.fromPref("mlkit"))
        assertEquals(OcrBackend.ONNX, OcrBackend.fromPref("ONNX"))
        assertEquals(OcrBackend.ONNX, OcrBackend.fromPref(null))
        assertEquals(OcrBackend.ONNX, OcrBackend.fromPref("unknown"))
    }

    @Test
    fun `padGrid stays within 256 cell budget for vertical, horizontal, and tiny crops`() {
        for ((h, w) in listOf(422 to 171, 100 to 600, 1200 to 1200, 1 to 1)) {
            val (scale, gh, gw) = CharspotOcrEngine.padGrid(h, w)
            assertTrue("scale should be positive for ${w}x$h", scale > 0.0)
            assertTrue("gh*gw (${gh * gw}) must be <= 256 for ${w}x$h", gh * gw <= CharspotOcrEngine.BUDGET)
            assertTrue("gh and gw must be >= 1", gh >= 1 && gw >= 1)
        }
    }

    @Test
    fun `buildVocabTable pads to nCls and appends 12 tate-chu-yoko punctuation combos`() {
        val table = CharspotOcrEngine.buildVocabTable(listOf("あ", "い", "う"), nCls = 10)
        assertEquals(22, table.size)
        assertEquals("あ", table[0])
        assertEquals("", table[9])
        assertEquals("!!", table[10])
        assertEquals("!?", table[11])
        assertEquals("?!", table[12])
        assertEquals("??", table[13])
        assertEquals("!!!", table[14])
        assertEquals("???", table[21])
    }

    @Test
    fun `medianByte computes exact median for odd and even arrays`() {
        assertEquals(20f, CharspotOcrEngine.medianByte(intArrayOf(50, 10, 20), 3), 0.01f)
        assertEquals(25f, CharspotOcrEngine.medianByte(intArrayOf(10, 40, 20, 30), 4), 0.01f)
        assertEquals(255f, CharspotOcrEngine.medianByte(intArrayOf(), 0), 0.01f)
    }

    @Test
    fun `decodeOutput follows reading order and ignores invalid indices`() {
        val table = listOf("え", "っ", "!?")
        val ids = longArrayOf(2L, 0L, 1L)
        val order = longArrayOf(1L, 2L, 0L)
        assertEquals("えっ!?", CharspotOcrEngine.decodeOutput(order, ids, table))
        assertEquals("", CharspotOcrEngine.decodeOutput(longArrayOf(), ids, table))
    }
}
