package com.mangatranslator.inpaint

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class NightFilterCompensatorTest {

    private fun packRgb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)

    private fun buildTwoTonePage(dark: Int, light: Int, mid: Int, count: Int = 1000): IntArray =
        IntArray(count) { i ->
            when {
                i < count / 5 -> dark
                i < (count * 3) / 5 -> mid
                else -> light
            }
        }

    @Test
    fun `detects and accurately inverts warm amber alpha-blend night filter`() {
        // Exact observed night-filter mapping from real user screenshots:
        // black (0,0,0) -> (63,32,3), white (255,255,255) -> (141,109,81)
        val filteredBlack = packRgb(63, 32, 3)
        val filteredWhite = packRgb(141, 109, 81)
        val filteredMid = packRgb(102, 70, 42)
        val pixels = buildTwoTonePage(filteredBlack, filteredWhite, filteredMid)

        val params = NightFilterCompensator.estimateFromPixels(pixels)
        assertNotNull("Warm night filter must be detected", params)
        params!!
        assertEquals(63, params.kr)
        assertEquals(32, params.kg)
        assertEquals(3, params.kb)
        assertEquals(141, params.wr)
        assertEquals(109, params.wg)
        assertEquals(81, params.wb)

        val luts = params.buildLuts()
        NightFilterCompensator.applyLutsInPlace(pixels, luts)

        val restoredBlack = pixels[0]
        assertEquals(0, (restoredBlack ushr 16) and 0xFF)
        assertEquals(0, (restoredBlack ushr 8) and 0xFF)
        assertEquals(0, restoredBlack and 0xFF)

        val restoredWhite = pixels[pixels.lastIndex]
        assertEquals(255, (restoredWhite ushr 16) and 0xFF)
        assertEquals(255, (restoredWhite ushr 8) and 0xFF)
        assertEquals(255, restoredWhite and 0xFF)

        val restoredMid = pixels[pixels.size / 2]
        assertTrue(abs(((restoredMid ushr 16) and 0xFF) - 128) <= 3)
        assertTrue(abs(((restoredMid ushr 8) and 0xFF) - 126) <= 3)
        assertTrue(abs((restoredMid and 0xFF) - 128) <= 3)
    }

    @Test
    fun `detects pure black dimmer and pure multiplicative blue-light tint`() {
        val dimmed = buildTwoTonePage(
            dark = packRgb(0, 0, 0),
            mid = packRgb(90, 90, 90),
            light = packRgb(180, 180, 180)
        )
        assertNotNull("Pure black dimmer must be detected", NightFilterCompensator.estimateFromPixels(dimmed))

        val blueCut = buildTwoTonePage(
            dark = packRgb(0, 0, 0),
            mid = packRgb(128, 108, 80),
            light = packRgb(255, 215, 160)
        )
        assertNotNull("Multiplicative blue-light filter must be detected", NightFilterCompensator.estimateFromPixels(blueCut))
    }

    @Test
    fun `ignores normal unfiltered manga pages, dark UI pages, and flat solid screens`() {
        val normalBw = buildTwoTonePage(
            dark = packRgb(0, 0, 0),
            mid = packRgb(128, 128, 128),
            light = packRgb(255, 255, 255)
        )
        assertNull("Normal B&W manga must not trigger", NightFilterCompensator.estimateFromPixels(normalBw))

        val darkUiWithWhiteBubble = buildTwoTonePage(
            dark = packRgb(24, 24, 28),
            mid = packRgb(120, 120, 120),
            light = packRgb(252, 252, 252)
        )
        assertNull("Unfiltered dark UI with bright white bubble must not trigger", NightFilterCompensator.estimateFromPixels(darkUiWithWhiteBubble))

        val solidScreen = IntArray(500) { packRgb(120, 90, 60) }
        assertNull("Solid flat screen must not trigger", NightFilterCompensator.estimateFromPixels(solidScreen))
    }
}
