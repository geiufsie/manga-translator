package com.mangatranslator.service

import org.junit.Assert.assertEquals
import org.junit.Test

class DetectionSortUtilsTest {

    private fun box(x1: Float, y1: Float, x2: Float, y2: Float) = floatArrayOf(x1, y1, x2, y2)

    @Test
    fun sortPanelIndices_twoRowsTwoCols_respectsMangaRtlAndComicLtr() {
        val panels = listOf(
            box(50f,  50f,  450f, 450f),   // 0: Top-Left
            box(500f, 50f,  950f, 450f),   // 1: Top-Right
            box(50f,  500f, 450f, 950f),   // 2: Bottom-Left
            box(500f, 500f, 950f, 950f)    // 3: Bottom-Right
        )
        // Manga (RTL): Top-Right -> Top-Left -> Bottom-Right -> Bottom-Left
        assertEquals(listOf(1, 0, 3, 2), DetectionSortUtils.sortPanelIndices(panels, comicMode = false))
        // Comic (LTR): Top-Left -> Top-Right -> Bottom-Left -> Bottom-Right
        assertEquals(listOf(0, 1, 2, 3), DetectionSortUtils.sortPanelIndices(panels, comicMode = true))
    }

    @Test
    fun sortPanelIndices_tallRightPanelWithTwoStackedLeftPanels() {
        val panels = listOf(
            box(50f,  50f,  450f, 450f),   // 0: Left-Top
            box(50f,  480f, 450f, 900f),   // 1: Left-Bottom
            box(500f, 50f,  950f, 900f)    // 2: Tall Right
        )
        // Manga (RTL): Tall Right -> Left-Top -> Left-Bottom
        assertEquals(listOf(2, 0, 1), DetectionSortUtils.sortPanelIndices(panels, comicMode = false))
        // Comic (LTR): Left-Top -> Left-Bottom -> Tall Right
        assertEquals(listOf(0, 1, 2), DetectionSortUtils.sortPanelIndices(panels, comicMode = true))
    }

    @Test
    fun sortBubbleIndices_panelLessPage_doesNotJumpFromRow1ToRow2() {
        // Without panels, old dx^2+dy^2 read Row2-Right before Row1-Left!
        val bubbles = listOf(
            box(80f,  100f, 280f, 260f),   // 0: Row 1 Left
            box(900f, 100f, 1100f, 260f),  // 1: Row 1 Right
            box(80f,  900f, 280f, 1060f),  // 2: Row 2 Left
            box(900f, 900f, 1100f, 1060f)  // 3: Row 2 Right
        )
        assertEquals(listOf(1, 0, 3, 2), DetectionSortUtils.sortBubbleIndices(bubbles, comicMode = false))
        assertEquals(listOf(0, 1, 2, 3), DetectionSortUtils.sortBubbleIndices(bubbles, comicMode = true))
    }

    @Test
    fun sortBubbleIndices_widePanel_largeBubbleDoesNotOvertakeUpperSmallBubble() {
        // Manga RTL inside 1 wide panel:
        // Small bubble at top-right (0), big wide bubble right below it (1), left bubble (2)
        val bubbles = listOf(
            box(850f, 20f,  1000f, 120f),  // 0: Top-Right small
            box(700f, 140f, 1050f, 320f),  // 1: Lower-Right wide (right edge even further right than 0!)
            box(100f, 80f,  320f,  260f)   // 2: Left
        )
        // X-cut splits right column [0, 1] vs left [2], then Y-cut orders 0 before 1 -> [0, 1, 2]
        assertEquals(listOf(0, 1, 2), DetectionSortUtils.sortBubbleIndices(bubbles, comicMode = false))
    }

    @Test
    fun sortBubbleIndices_overlappingEdgesInMangaPanel_separatesCleanly() {
        // Mirrors real page 1.png panel 1: B1 top-right, B2 middle-right slightly overlapping B1 left, B3 left
        val bubbles = listOf(
            box(140f, 180f, 340f, 375f),   // 0: Left ("Ah- That's the Voice...")
            box(700f, 100f, 920f, 360f),   // 1: Mid-Right ("IF YOU WANT TO WHINE...")
            box(910f, 5f,   1150f, 290f)   // 2: Top-Right ("THE REASON YOU...")
        )
        assertEquals(listOf(2, 1, 0), DetectionSortUtils.sortBubbleIndices(bubbles, comicMode = false))
        assertEquals(listOf(0, 1, 2), DetectionSortUtils.sortBubbleIndices(bubbles, comicMode = true))
    }

    @Test
    fun sortReadingOrderIndices_ignoresTinyBorderGrazeAndGroupsByPanel() {
        val panels = listOf(
            box(50f,  50f,  950f, 450f),   // 0: Upper panel
            box(50f,  460f, 950f, 900f)    // 1: Lower panel
        )
        val bubbles = listOf(
            box(100f, 500f, 300f, 650f),   // 0: Inside lower panel (left)
            box(700f, 445f, 900f, 620f),   // 1: Mostly inside lower panel (grazes upper panel by 5px = ~3% area!)
            box(100f, 100f, 300f, 250f),   // 2: Inside upper panel (left)
            box(700f, 100f, 900f, 250f)    // 3: Inside upper panel (right)
        )
        // Upper panel: 3 -> 2; Lower panel: 1 -> 0
        assertEquals(
            listOf(3, 2, 1, 0),
            DetectionSortUtils.sortReadingOrderIndices(bubbles, panels, comicMode = false)
        )
        // Comic LTR: Upper panel: 2 -> 3; Lower panel: 0 -> 1
        assertEquals(
            listOf(2, 3, 0, 1),
            DetectionSortUtils.sortReadingOrderIndices(bubbles, panels, comicMode = true)
        )
    }
}
