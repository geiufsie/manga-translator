package com.mangatranslator.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LanguageDropdownPlacementTest {

    @Test
    fun compute_alignsBothEdgesWithWideTriggerAndOpensDownward() {
        val p = LanguageDropdownPlacement.compute(
            anchorLeft = 480,
            anchorTop = 620,
            anchorRight = 1010,
            anchorBottom = 730,
            rootWidth = 1080,
            rootHeight = 2400,
            safeTop = 100,
            safeBottom = 2300,
            minWidthPx = 500,
            maxWidthPx = 680,
            preferredHeightPx = 850,
            minHeightPx = 400,
            gapPx = 18,
            screenMarginPx = 30
        )

        assertFalse(p.openUpward)
        assertEquals(530, p.width) // matches trigger width (1010 - 480)
        assertEquals(480, p.left)  // left & right aligned cleanly to trigger
        assertEquals(1010, p.left + p.width)
        assertEquals(748, p.top)   // anchorBottom + gapPx
        assertEquals(850, p.height)
    }

    @Test
    fun compute_flipsUpwardWhenSpaceBelowIsTightForIme() {
        val p = LanguageDropdownPlacement.compute(
            anchorLeft = 500,
            anchorTop = 1200,
            anchorRight = 1010,
            anchorBottom = 1310,
            rootWidth = 1080,
            rootHeight = 2400,
            safeTop = 100,
            safeBottom = 1480, // IME raised to y=1480 -> only ~122px below
            minWidthPx = 500,
            maxWidthPx = 680,
            preferredHeightPx = 800,
            minHeightPx = 380,
            gapPx = 18,
            screenMarginPx = 30
        )

        assertTrue("Should flip upward when IME leaves little room below", p.openUpward)
        assertEquals(800, p.height)
        assertEquals(1200 - 18 - 800, p.top)
        assertEquals(1010, p.left + p.width)
    }

    @Test
    fun compute_clampsHorizontallyInsideNarrowScreen() {
        val p = LanguageDropdownPlacement.compute(
            anchorLeft = 40,
            anchorTop = 300,
            anchorRight = 200,
            anchorBottom = 380,
            rootWidth = 400,
            rootHeight = 800,
            safeTop = 0,
            safeBottom = 800,
            minWidthPx = 300,
            maxWidthPx = 360,
            preferredHeightPx = 400,
            minHeightPx = 180,
            gapPx = 10,
            screenMarginPx = 20
        )

        assertEquals(300, p.width)
        assertEquals(20, p.left) // clamped to screenMarginPx instead of going negative
        assertTrue(p.left + p.width <= 400 - 20)
        assertTrue(p.height <= 800 - 380 - 10 - 20)
    }
}
