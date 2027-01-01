package com.mangatranslator.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebPageTextProtocolTest {

    @Test
    fun defaults_areAutoDetectToVietnamese() {
        assertEquals("auto", WebPageTextProtocol.DEFAULT_SOURCE_LANG)
        assertEquals("vi", WebPageTextProtocol.DEFAULT_TARGET_LANG)
    }

    @Test
    fun isTranslatableText_filtersNoiseAndAllowsNaturalLanguages() {
        assertTrue(WebPageTextProtocol.isTranslatableText("Next Page"))
        assertTrue(WebPageTextProtocol.isTranslatableText("こんにちは"))
        assertTrue(WebPageTextProtocol.isTranslatableText("안녕하세요"))
        assertTrue(WebPageTextProtocol.isTranslatableText("中文"))
        assertFalse(WebPageTextProtocol.isTranslatableText(""))
        assertFalse(WebPageTextProtocol.isTranslatableText("   "))
        assertFalse(WebPageTextProtocol.isTranslatableText("a"))
        assertFalse(WebPageTextProtocol.isTranslatableText("12 / 379"))
        assertFalse(WebPageTextProtocol.isTranslatableText("...---!!!"))
        assertFalse(WebPageTextProtocol.isTranslatableText("https://example.com/page/1"))
        assertFalse(WebPageTextProtocol.isTranslatableText("user@example.com"))
    }

    @Test
    fun chunkItems_respectsMaxCharsAndMaxItems() {
        val items = (1..7).map { WebTextItem(it, "hello world $it") }
        val byCount = WebPageTextProtocol.chunkItems(items, maxChars = 1000, maxItems = 3)
        assertEquals(listOf(3, 3, 1), byCount.map { it.size })

        val byChars = WebPageTextProtocol.chunkItems(items, maxChars = 30, maxItems = 10)
        assertTrue(byChars.all { batch -> batch.sumOf { it.text.length + 1 } <= 30 || batch.size == 1 })
        assertEquals(7, byChars.sumOf { it.size })
    }

    @Test
    fun parseGoogleResponse_concatenatesSegmentsAndHandlesMalformedInput() {
        val body = """[[["Xin chào ","Hello ",null,null,1],["thế giới","world",null,null,1]],null,"en"]"""
        assertEquals("Xin chào thế giới", WebPageTextProtocol.parseGoogleResponse(body))
        assertNull(WebPageTextProtocol.parseGoogleResponse(""))
        assertNull(WebPageTextProtocol.parseGoogleResponse("{bad-json"))
        assertNull(WebPageTextProtocol.parseGoogleResponse("[]"))
    }

    @Test
    fun parseExtractedItemsJson_validatesFiltersAndNormalizesNewlines() {
        val raw = """
            [
              {"id": -1, "text": "Gallery\nTitle"},
              {"id": 0, "text": "12345"},
              {"id": 1, "text": "  Next\r\nPage  "},
              {"id": -5, "text": "Bad ID"}
            ]
        """.trimIndent()
        val items = WebPageTextProtocol.parseExtractedItemsJson(raw)
        assertEquals(2, items.size)
        assertEquals(WebTextItem(-1, "Gallery Title"), items[0])
        assertEquals(WebTextItem(1, "Next Page"), items[1])
    }

    @Test
    fun buildApplyTranslationsJs_jsonEscapesQuotesAndScriptTags() {
        val js = WebPageTextProtocol.buildApplyTranslationsJs(
            listOf(
                -1 to "Tiêu đề \"mới\"",
                2 to "Test</script><script>alert(1)"
            )
        )
        assertTrue(js.contains("""Tiêu đề \"mới\""""))
        assertTrue(js.contains("document.title"))
        assertTrue(js.contains("window.__mtPageTrNodes"))
    }
}
