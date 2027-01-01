package com.mangatranslator.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VerticalTileSlicerTest {

    @Test
    fun shouldTile_onlyTriggersForUltraTallWebtoonStrips() {
        assertFalse(VerticalTileSlicer.shouldTile(1280, 1808)) // normal manga page
        assertFalse(VerticalTileSlicer.shouldTile(800, 1600))  // 2.0x tall page
        assertTrue(VerticalTileSlicer.shouldTile(800, 2200))   // tall strip > 2.2x
        assertTrue(VerticalTileSlicer.shouldTile(800, 7200))   // webtoon strip
        assertFalse(VerticalTileSlicer.shouldTile(500, 1200))  // below min height
        assertFalse(VerticalTileSlicer.shouldTile(0, 5000))
    }

    @Test
    fun computeTileRanges_coversFullHeightWithOverlapAndNoSlivers() {
        val tiles = VerticalTileSlicer.computeTileRanges(width = 800, height = 5000)
        assertTrue(tiles.size >= 4)
        assertEquals(0, tiles.first().top)
        assertEquals(5000, tiles.last().bottom)
        for (i in 1 until tiles.size) {
            assertTrue("tiles must overlap to avoid cutting bubbles", tiles[i].top < tiles[i - 1].bottom)
            assertTrue("no tiny trailing sliver", tiles[i].height >= 960)
        }
    }

    @Test
    fun computeTileRanges_returnsSingleTileForNormalPage() {
        val tiles = VerticalTileSlicer.computeTileRanges(width = 1280, height = 1808)
        assertEquals(listOf(VerticalTileRange(0, 1808)), tiles)
    }

    @Test
    fun deduplicateTiledBoxIndices_keepsLargerFullBubbleAcrossSeam() {
        val boxes = listOf(
            SimpleBox(100, 1220, 340, 1300), // half-cut at seam (area=19200)
            SimpleBox(100, 1200, 340, 1380), // full bubble (area=43200)
            SimpleBox(420, 2400, 680, 2560)  // unrelated bubble lower down
        )
        assertEquals(listOf(1, 2), VerticalTileSlicer.deduplicateTiledBoxIndices(boxes))
    }
}
