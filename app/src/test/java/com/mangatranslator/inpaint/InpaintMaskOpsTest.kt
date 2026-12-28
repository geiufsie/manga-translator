package com.mangatranslator.inpaint

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InpaintMaskOpsTest {

    @Test
    fun dilateSquare_expandsFourPixelsInAllDirections() {
        val w = 21
        val h = 21
        val mask = BooleanArray(w * h)
        mask[10 * w + 10] = true

        val dilated = InpaintMaskOps.dilateSquare(mask, w, h, radius = 4)
        var count = 0
        for (y in 0 until h) {
            for (x in 0 until w) {
                val expected = (x in 6..14) && (y in 6..14)
                assertEquals("Mismatch at ($x,$y)", expected, dilated[y * w + x])
                if (dilated[y * w + x]) count++
            }
        }
        assertEquals(9 * 9, count)
    }

    @Test
    fun erodeDisk_shrinksBorderAndProtectsOuterPixels() {
        val w = 20
        val h = 20
        val mask = BooleanArray(w * h) { true }
        val eroded = InpaintMaskOps.erodeDisk(mask, w, h, radius = 2)

        assertFalse(eroded[0])
        assertFalse(eroded[1 * w + 10])
        assertTrue(eroded[2 * w + 10])
        assertTrue(eroded[10 * w + 10])
        assertFalse(eroded[19 * w + 10])
    }

    @Test
    fun expandWhiteHalo_absorbsContiguousWhiteStrokeAndStopsAtDarkArt() {
        val w = 30
        val h = 15
        val darkGray = 0xFF606060.toInt()
        val white = 0xFFFFFFFF.toInt()
        val black = 0xFF000000.toInt()

        // Background is dark gray, with a white halo band around center text at x=12..17
        val pixels = IntArray(w * h) { darkGray }
        for (y in 3..11) {
            for (x in 9..20) pixels[y * w + x] = white
            for (x in 13..16) pixels[y * w + x] = black
        }

        val baseMask = BooleanArray(w * h)
        for (y in 5..9) {
            for (x in 13..16) baseMask[y * w + x] = true
        }

        val expanded = InpaintMaskOps.expandWhiteHalo(
            baseMask = baseMask,
            argbPixels = pixels,
            w = w,
            h = h,
            lumaThreshold = 230,
            maxSteps = 6,
            extraMargin = 1
        )

        // All white halo pixels (x=9..20, y=3..11) must be absorbed
        assertTrue(expanded[7 * w + 9])
        assertTrue(expanded[7 * w + 20])
        // Extra 1px margin reaches x=8 and x=21, but stops well before far dark art (x=4, x=26)
        assertTrue(expanded[7 * w + 8])
        assertFalse(expanded[7 * w + 4])
        assertFalse(expanded[7 * w + 26])
    }

    @Test
    fun classifyFlatBackground_detectsWhiteCreamColoredAndDarkSolidBubbles() {
        val w = 60
        val h = 60
        val white = 0xFFFFFFFF.toInt()
        val black = 0xFF000000.toInt()
        val bubbleMask = BooleanArray(w * h) { true }
        val textMask = BooleanArray(w * h)
        for (y in 20..40) {
            for (x in 20..40) textMask[y * w + x] = true
        }

        // 1. Pure white with 2px black border -> flat & light
        val whitePixels = IntArray(w * h) { white }
        for (y in 0 until h) {
            for (x in 0 until w) {
                if (x < 2 || x >= w - 2 || y < 2 || y >= h - 2 || textMask[y * w + x]) {
                    whitePixels[y * w + x] = black
                }
            }
        }
        val whiteRes = InpaintMaskOps.classifyFlatBackground(whitePixels, bubbleMask, textMask, w, h)
        assertTrue("Pure white bubble with 2px black border should be flat", whiteRes.isFlat)
        assertFalse(whiteRes.isDarkBackground)
        assertEquals(white, whiteRes.medianRgb)

        // 2. Warm cream / off-white scan -> flat & light
        val cream = 0xFFF2E8D5.toInt()
        val creamPixels = IntArray(w * h) { idx -> if (textMask[idx]) black else cream }
        val creamRes = InpaintMaskOps.classifyFlatBackground(creamPixels, bubbleMask, textMask, w, h)
        assertTrue("Off-white/cream bubble should be flat", creamRes.isFlat)
        assertFalse(creamRes.isDarkBackground)
        assertEquals(cream, creamRes.medianRgb)

        // 3. Flat pastel colored bubble -> flat & light
        val pink = 0xFFFFD0D8.toInt()
        val pinkPixels = IntArray(w * h) { idx -> if (textMask[idx]) black else pink }
        val pinkRes = InpaintMaskOps.classifyFlatBackground(pinkPixels, bubbleMask, textMask, w, h)
        assertTrue("Flat pastel bubble should be flat", pinkRes.isFlat)
        assertFalse(pinkRes.isDarkBackground)
        assertEquals(pink, pinkRes.medianRgb)

        // 4. Flat dark/black bubble with white text -> flat & dark (isDarkBackground = true)
        val darkBg = 0xFF141414.toInt()
        val darkPixels = IntArray(w * h) { idx -> if (textMask[idx]) white else darkBg }
        val darkRes = InpaintMaskOps.classifyFlatBackground(darkPixels, bubbleMask, textMask, w, h)
        assertTrue("Flat black bubble should be flat", darkRes.isFlat)
        assertTrue("Flat black bubble must flag isDarkBackground", darkRes.isDarkBackground)
        assertEquals(darkBg, darkRes.medianRgb)
    }

    @Test
    fun classifyFlatBackground_rejectsScreentoneAndStrongGradients() {
        val w = 60
        val h = 60
        val white = 0xFFFFFFFF.toInt()
        val darkDot = 0xFF505050.toInt()
        val bubbleMask = BooleanArray(w * h) { true }
        val textMask = BooleanArray(w * h)
        for (y in 22..38) for (x in 22..38) textMask[y * w + x] = true

        // Checkerboard screentone (50% white, 50% dark gray)
        val tonePixels = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            if (((x + y) and 1) == 0) white else darkDot
        }
        val toneRes = InpaintMaskOps.classifyFlatBackground(tonePixels, bubbleMask, textMask, w, h)
        assertFalse("Screentone bubble must be classified as complex", toneRes.isFlat)

        // Strong vertical gradient (0..255)
        val gradPixels = IntArray(w * h) { idx ->
            val y = idx / w
            val v = (y * 255) / (h - 1)
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val gradRes = InpaintMaskOps.classifyFlatBackground(gradPixels, bubbleMask, textMask, w, h)
        assertFalse("Strong gradient bubble must be classified as complex", gradRes.isFlat)
    }

    @Test
    fun classifyFlatBackground_handlesNarrowBubbleAndSpilledBorder() {
        val white = 0xFFFFFFFF.toInt()
        val black = 0xFF000000.toInt()

        // 1. Narrow bubble with 3px black border where a 6px ring around text would hit the outline
        val nw = 34
        val nh = 80
        val nBubble = BooleanArray(nw * nh) { true }
        val nText = BooleanArray(nw * nh)
        for (y in 20..60) for (x in 11..23) nText[y * nw + x] = true
        val nPixels = IntArray(nw * nh) { idx ->
            val x = idx % nw
            val y = idx / nw
            if (x < 3 || x >= nw - 3 || y < 3 || y >= nh - 3 || nText[idx]) black else white
        }
        val narrowRes = InpaintMaskOps.classifyFlatBackground(nPixels, nBubble, nText, nw, nh)
        assertTrue("Narrow white bubble must stay FLAT with inner-clipped ring", narrowRes.isFlat)

        // 2. White interior with spilled border (~11% dark pixels inside inner mask, pure white ring around text)
        val sw = 80
        val sh = 120
        val sBubble = BooleanArray(sw * sh) { true }
        val sText = BooleanArray(sw * sh)
        for (y in 35..85) for (x in 25..55) sText[y * sw + x] = true
        val sPixels = IntArray(sw * sh) { idx ->
            val y = idx / sw
            if (sText[idx]) black
            else if (y < 10 || y >= sh - 10) black
            else white
        }
        val spillRes = InpaintMaskOps.classifyFlatBackground(sPixels, sBubble, sText, sw, sh)
        assertTrue("Bubble with pure-white inner ring and slight border spill must stay FLAT", spillRes.isFlat)
    }

    @Test
    fun clusterMaskRois_mergesNearbyAndSeparatesDistantComponents() {
        val w = 1000
        val h = 1000
        val mask = BooleanArray(w * h)

        // Component A at (100..130, 100..130)
        for (y in 100 until 130) for (x in 100 until 130) mask[y * w + x] = true
        // Component B nearby at (200..230, 150..180) -> union is 130x80 <= 368 -> should merge with A
        for (y in 150 until 180) for (x in 200 until 230) mask[y * w + x] = true
        // Component C far away at (800..840, 800..840) -> separate cluster
        for (y in 800 until 840) for (x in 800 until 840) mask[y * w + x] = true
        // Tiny 2-pixel noise -> ignored (< 4px)
        mask[500 * w + 500] = true
        mask[500 * w + 501] = true

        val res = InpaintMaskOps.clusterMaskRois(mask, w, h, cropSize = 512, minContext = 72)
        assertEquals(2, res.clusters.size)
        val sorted = res.clusters.sortedBy { it.box.x0 }
        assertEquals(InpaintMaskOps.RoiBox(100, 100, 230, 180), sorted[0].box)
        assertEquals(2, sorted[0].componentIds.size)
        assertEquals(InpaintMaskOps.RoiBox(800, 800, 840, 840), sorted[1].box)
        assertEquals(1, sorted[1].componentIds.size)
    }

    @Test
    fun buildTransparentPatchPixels_zeroAlphaOutsideAndFullAlphaInside() {
        val w = 10
        val h = 10
        val src = IntArray(w * h) { 0xFF112233.toInt() }
        val mask = BooleanArray(w * h)
        for (y in 3..6) for (x in 3..6) mask[y * w + x] = true

        val patch = InpaintMaskOps.buildTransparentPatchPixels(src, mask, w, h)
        // Outside mask: fully transparent
        assertEquals(0, (patch[0] ushr 24) and 0xFF)
        assertEquals(0, (patch[2 * w + 5] ushr 24) and 0xFF)
        // Deep interior: fully opaque with exact RGB
        assertEquals(0xFF112233.toInt(), patch[4 * w + 4])
        // Corner of mask (3,3) has 4/9 true neighbors -> 4/9 * 1.5 = 0.667 -> soft alpha in (0, 255)
        val cornerAlpha = (patch[3 * w + 3] ushr 24) and 0xFF
        assertTrue("Corner should be softly feathered, got $cornerAlpha", cornerAlpha in 100..220)
    }

    @Test
    fun isGrayscalePage_distinguishesBwAndColor() {
        val bw = IntArray(100) { 0xFF808080.toInt() }
        assertTrue(InpaintMaskOps.isGrayscalePage(bw))

        val color = bw.copyOf()
        color[40] = 0xFFFF2020.toInt()
        assertFalse(InpaintMaskOps.isGrayscalePage(color))
    }

    @Test
    fun erodeSquare_shrinksByExactRadiusAndTreatsBoundsAsFalse() {
        val w = 20
        val h = 20
        val full = BooleanArray(w * h) { true }
        val eroded = InpaintMaskOps.erodeSquare(full, w, h, radius = 3)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val expected = (x in 3..16) && (y in 3..16)
                assertEquals("Mismatch at ($x,$y)", expected, eroded[y * w + x])
            }
        }
    }

    @Test
    fun dilateWithBarrier_stopsAtWallAndNeverLeaksAcross() {
        val w = 30
        val h = 15
        val seed = BooleanArray(w * h)
        val barrier = BooleanArray(w * h)
        // Seed text at x=12..14, y=5..9; 2px vertical barrier wall at x=9..10
        for (y in 5..9) for (x in 12..14) seed[y * w + x] = true
        for (y in 0 until h) {
            barrier[y * w + 9] = true
            barrier[y * w + 10] = true
        }

        // Even with a large dilation radius of 8px, dilation cannot enter x=9..10 or leak to x<=8
        val dilated = InpaintMaskOps.dilateWithBarrier(seed, barrier, w, h, radius = 8)
        assertTrue("Gap pixel x=11 right inside wall should be dilated", dilated[7 * w + 11])
        assertFalse("Wall pixel x=10 must stay protected", dilated[7 * w + 10])
        assertFalse("Wall pixel x=9 must stay protected", dilated[7 * w + 9])
        assertFalse("Outside art pixel x=8 must NEVER be leaked onto", dilated[7 * w + 8])
        assertFalse("Outside art pixel x=6 must NEVER be leaked onto", dilated[7 * w + 6])
        // Right side (unblocked) still dilates normally by 8px (14 + 8 = 22)
        assertTrue("Unblocked side should dilate full 8px", dilated[7 * w + 22])
    }

    @Test
    fun detectBorderInkMask_protectsOvershotBubbleBorderAndKeepsTouchingTextErasable() {
        val w = 80
        val h = 100
        val white = 0xFFFFFFFF.toInt()
        val black = 0xFF000000.toInt()
        val pixels = IntArray(w * h) { white }
        // YOLO mask overshoots: covers entire rect including outside white strip
        val bubbleMask = BooleanArray(w * h) { true }

        // Real 3px black rectangular bubble border sits 4px INSIDE the overshot YOLO mask (x=4..6, 73..75; y=4..6, 93..95)
        for (y in 4..95) {
            for (x in 4..75) {
                val onBorder = (x in 4..6 || x in 73..75 || y in 4..6 || y in 93..95)
                if (onBorder) pixels[y * w + x] = black
            }
        }

        // Character inside bubble whose left stroke physically touches the border at x=7..16, y=30..45
        val rawText = BooleanArray(w * h)
        for (y in 30..45) {
            for (x in 7..16) {
                pixels[y * w + x] = black
                rawText[y * w + x] = true
            }
        }

        val borderInk = InpaintMaskOps.detectBorderInkMask(pixels, bubbleMask, rawText, w, h)
        val dilated = InpaintMaskOps.dilateWithBarrier(rawText, borderInk, w, h, radius = 8)

        // All 4 sides of the real border must be protected despite YOLO overshoot & 8px dilation
        assertTrue("Left border should be detected", borderInk[35 * w + 5])
        assertTrue("Right border should be detected", borderInk[50 * w + 74])
        assertTrue("Top border should be detected", borderInk[5 * w + 40])
        assertTrue("Bottom border should be detected", borderInk[94 * w + 40])
        assertFalse("Left border must NOT be eaten by 8px dilation", dilated[35 * w + 5])
        assertFalse("Outside white strip must NOT be leaked onto", dilated[35 * w + 2])

        // Interior character touching the border must STILL be fully erasable
        assertFalse("Touching character core must NOT be marked as border", borderInk[37 * w + 11])
        assertTrue("Touching character core must remain in dilated textMask", dilated[37 * w + 11])
    }

    @Test
    fun detectBorderInkMask_sealsOuterRimFalsePositiveWithoutBlockingInteriorText() {
        val w = 60
        val h = 100
        val white = 0xFFFFFFFF.toInt()
        val black = 0xFF000000.toInt()
        val pixels = IntArray(w * h) { white }
        val bubbleMask = BooleanArray(w * h) { true }

        // 3px black border along the very edge of the rect (x=0..2, x=57..59, y=0..2, y=97..99)
        for (y in 0 until h) {
            for (x in 0 until w) {
                if (x < 3 || x >= w - 3 || y < 3 || y >= h - 3) pixels[y * w + x] = black
            }
        }

        val rawText = BooleanArray(w * h)
        // Real text in center
        for (y in 35..65) for (x in 20..40) {
            pixels[y * w + x] = black
            rawText[y * w + x] = true
        }
        // Simulate TextSegmenter false-positive smudge directly on the left outer border (x=0..2, y=45..52)
        for (y in 45..52) for (x in 0..2) rawText[y * w + x] = true

        val borderInk = InpaintMaskOps.detectBorderInkMask(pixels, bubbleMask, rawText, w, h)
        val dilated = InpaintMaskOps.dilateWithBarrier(rawText, borderInk, w, h, radius = 6)

        // Stage 2 outer-rim sealing must recover the border pixels where TextSegmenter false-positived
        assertTrue("False-positive gap on outer border must be sealed", borderInk[48 * w + 1])
        assertFalse("Sealed outer border must NOT be erased", dilated[48 * w + 1])
        // Center text remains untouched by border protection
        assertTrue("Center text must remain erasable", dilated[50 * w + 30])
    }

    @Test
    fun detectBorderInkMask_borderlessFloatingTextLeavesNothingBlocked() {
        val w = 70
        val h = 70
        val white = 0xFFFFFFFF.toInt()
        val black = 0xFF000000.toInt()
        val pixels = IntArray(w * h) { white }
        val bubbleMask = BooleanArray(w * h) { true }
        val rawText = BooleanArray(w * h)
        for (y in 20..50) for (x in 20..50) {
            pixels[y * w + x] = black
            rawText[y * w + x] = true
        }

        val borderInk = InpaintMaskOps.detectBorderInkMask(pixels, bubbleMask, rawText, w, h)
        assertFalse("Borderless white bubble should produce empty borderInkMask", borderInk.any { it })
    }

    @Test
    fun expandWhiteHalo_respectsBarrierMaskDuringExtraMargin() {
        val w = 30
        val h = 15
        val white = 0xFFFFFFFF.toInt()
        val black = 0xFF000000.toInt()
        val gray = 0xFF808080.toInt()

        val pixels = IntArray(w * h) { gray }
        // White halo at x=10..19, black border wall right at x=9 and x=20
        for (y in 2..12) {
            for (x in 10..19) pixels[y * w + x] = white
            pixels[y * w + 9] = black
            pixels[y * w + 20] = black
        }
        val baseMask = BooleanArray(w * h)
        for (y in 5..9) for (x in 13..16) baseMask[y * w + x] = true

        val barrier = BooleanArray(w * h)
        for (y in 0 until h) {
            barrier[y * w + 9] = true
            barrier[y * w + 20] = true
        }

        val expanded = InpaintMaskOps.expandWhiteHalo(
            baseMask = baseMask,
            argbPixels = pixels,
            w = w,
            h = h,
            lumaThreshold = 230,
            maxSteps = 6,
            extraMargin = 2,
            barrierMask = barrier
        )

        // White halo up to x=10 and x=19 is fully absorbed
        assertTrue(expanded[7 * w + 10])
        assertTrue(expanded[7 * w + 19])
        // Black border walls at x=9 and x=20 (and outside x=8, x=21) must NOT be eaten by extraMargin=2
        assertFalse("Left border wall must be blocked", expanded[7 * w + 9])
        assertFalse("Right border wall must be blocked", expanded[7 * w + 20])
        assertFalse("Outside left must not leak", expanded[7 * w + 8])
        assertFalse("Outside right must not leak", expanded[7 * w + 21])
    }
}
