package com.mangatranslator.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanZoneUtilsTest {

    @Test
    fun computeCropBounds_v5_roundTripsWithoutDrift() {
        val screenH = 2712
        val topPx = 420
        val botPx = 2650
        val bounds = ScanZoneUtils.computeCropBounds(
            bitmapH = screenH,
            topRatio = topPx.toFloat() / screenH,
            botRatio = botPx.toFloat() / screenH,
            savedTopPx = topPx,
            savedBotPx = botPx,
            savedRefH = screenH,
            savedVer = ScanZoneUtils.ZONE_PREFS_VERSION
        )
        assertEquals(topPx, bounds.first)
        assertEquals(botPx, bounds.second)
    }

    @Test
    fun computeCropBounds_legacyVer4_usesNormalizedRatios() {
        val bitmapH = 2712
        val bounds = ScanZoneUtils.computeCropBounds(
            bitmapH = bitmapH,
            topRatio = 0.25f,
            botRatio = 0.75f,
            savedTopPx = 500,
            savedBotPx = 1800,
            savedRefH = 2400,
            savedVer = 4
        )
        assertEquals(678, bounds.first)
        assertEquals(2034, bounds.second)
    }

    @Test
    fun isBoxInZone_allowsEdgeGrazingAndRejectsOutside() {
        val zoneTop = 500
        val zoneBot = 2000

        // Bubble border grazes top line by 10px, center (550) is inside zone
        assertTrue(ScanZoneUtils.isBoxInZone(490, 610, zoneTop, zoneBot))
        // Bubble border grazes bottom line by 15px, center (1995) is inside zone
        assertTrue(ScanZoneUtils.isBoxInZone(1940, 2050, zoneTop, zoneBot))
        // Bubble clearly outside top/bottom
        assertFalse(ScanZoneUtils.isBoxInZone(100, 350, zoneTop, zoneBot))
        assertFalse(ScanZoneUtils.isBoxInZone(2100, 2300, zoneTop, zoneBot))
    }

    @Test
    fun pickDragTarget_selectsCloserHandleWithinRadius() {
        val hit = 144f
        assertEquals(1, ScanZoneUtils.pickDragTarget(510f, 500f, 700f, hit))
        assertEquals(2, ScanZoneUtils.pickDragTarget(680f, 500f, 700f, hit))
        // When both are within hit radius, midpoint leans cleanly to closer bar
        assertEquals(1, ScanZoneUtils.pickDragTarget(560f, 500f, 644f, hit))
        assertEquals(2, ScanZoneUtils.pickDragTarget(590f, 500f, 644f, hit))
        // Outside hit radius
        assertEquals(0, ScanZoneUtils.pickDragTarget(1500f, 500f, 700f, hit))
    }

    @Test
    fun computeButtonBarTop_movesToTopWhenBottomLineEntersButtonArea() {
        val viewH = 2712f
        val safeTop = 100f
        val safeBot = 80f
        val btnH = 144f
        val margin = 48f

        val normalY = ScanZoneUtils.computeButtonBarTop(
            viewH, safeTop, safeBot, btnH, bottomLineViewY = 1800f, marginPx = margin
        )
        assertEquals(viewH - safeBot - btnH - margin, normalY, 0.5f)

        val shiftedY = ScanZoneUtils.computeButtonBarTop(
            viewH, safeTop, safeBot, btnH, bottomLineViewY = 2600f, marginPx = margin
        )
        assertTrue(shiftedY < 300f)
    }
}
