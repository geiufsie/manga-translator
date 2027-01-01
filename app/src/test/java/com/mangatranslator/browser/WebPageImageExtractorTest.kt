package com.mangatranslator.browser

import org.junit.Assert.assertEquals
import org.junit.Test

class WebPageImageExtractorTest {

    @Test
    fun parseAndFilterCandidates_filtersNoiseDedupsAndSortsByOrderY() {
        val raw = """
            [
              {"url": "https://cdn.example/page2.jpg#frag", "width": 800, "height": 1200, "orderY": 1500},
              {"url": "https://cdn.example/icon.png", "width": 64, "height": 64, "orderY": 10},
              {"url": "https://cdn.example/banner.jpg", "width": 1200, "height": 150, "orderY": 50},
              {"url": "https://cdn.example/page1.jpg", "width": 900, "height": 1400, "orderY": 200},
              {"url": "https://cdn.example/page2.jpg", "width": 800, "height": 1200, "orderY": 1520},
              {"url": "https://cdn.example/page3.webp", "width": 800, "height": 1100, "orderY": 2800}
            ]
        """.trimIndent()

        val pages = WebPageImageExtractor.parseAndFilterCandidates(raw)
        assertEquals(3, pages.size)
        assertEquals(0, pages[0].index)
        assertEquals("https://cdn.example/page1.jpg", pages[0].url)
        assertEquals(1, pages[1].index)
        assertEquals("https://cdn.example/page2.jpg#frag", pages[1].url)
        assertEquals(2, pages[2].index)
        assertEquals("https://cdn.example/page3.webp", pages[2].url)
    }

    @Test
    fun normalizeUrlForDedup_handlesHttpAndSpecialSchemes() {
        assertEquals(
            "https://cdn.example/p1.jpg?token=abc",
            WebPageImageExtractor.normalizeUrlForDedup("https://CDN.EXAMPLE/p1.jpg?token=abc#top")
        )
        assertEquals(
            "canvas://0_800x1200",
            WebPageImageExtractor.normalizeUrlForDedup("canvas://0_800x1200")
        )
    }
}
