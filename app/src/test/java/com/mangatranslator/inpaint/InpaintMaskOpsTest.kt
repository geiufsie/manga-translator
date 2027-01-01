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
    fun clusterMaskRois_coalescesSameTallBubbleWithinCapAndKeepsSeparateBubblesDistinct() {
        val w = 1000
        val h = 1000
        val mask = BooleanArray(w * h)
        // One tall bubble (100..220, 100..550) -> 450px tall (> 368px native span, <= 600px cap)
        for (y in 120 until 150) for (x in 130 until 170) mask[y * w + x] = true
        for (y in 510 until 540) for (x in 130 until 170) mask[y * w + x] = true
        // Separate bubble far enough horizontally (500..620, 120..540) -> different owner & > 368px apart
        for (y in 120 until 150) for (x in 530 until 570) mask[y * w + x] = true
        for (y in 510 until 540) for (x in 530 until 570) mask[y * w + x] = true

        // Without sameBubbleBounds: 4 separate clusters (both bubbles split in half)
        val ungrouped = InpaintMaskOps.clusterMaskRois(mask, w, h, cropSize = 512, minContext = 72)
        assertEquals(4, ungrouped.clusters.size)

        // With sameBubbleBounds: each tall bubble merges into 1 cluster -> 2 total (NOT 4!)
        val bounds = listOf(
            InpaintMaskOps.RoiBox(100, 100, 220, 560),
            InpaintMaskOps.RoiBox(500, 100, 620, 560)
        )
        val grouped = InpaintMaskOps.clusterMaskRois(
            mask, w, h, cropSize = 512, minContext = 72,
            sameBubbleBounds = bounds,
            maxSameBubbleSpan = 600
        )
        assertEquals(2, grouped.clusters.size)
        val sorted = grouped.clusters.sortedBy { it.box.x0 }
        assertEquals(2, sorted[0].componentIds.size)
        assertEquals(2, sorted[1].componentIds.size)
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

    @Test
    fun inpaintTeleaInPlace_handlesEmptyAllHoleAndPreservesNonHoleBitExact() {
        val w = 20
        val h = 20
        val original = IntArray(w * h) { i ->
            val r = (i * 7) and 0xFF
            val g = (i * 13) and 0xFF
            val b = (i * 29) and 0xFF
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        // Empty mask: identical
        val copyEmpty = original.copyOf()
        InpaintMaskOps.inpaintTeleaInPlace(copyEmpty, BooleanArray(w * h), w, h)
        for (i in original.indices) assertEquals(original[i], copyEmpty[i])

        // All-hole mask: no crash, unchanged
        val copyAll = original.copyOf()
        InpaintMaskOps.inpaintTeleaInPlace(copyAll, BooleanArray(w * h) { true }, w, h)
        for (i in original.indices) assertEquals(original[i], copyAll[i])

        // Partial hole: every non-hole pixel remains bit-exact untouched
        val hole = BooleanArray(w * h)
        for (y in 6..13) for (x in 7..12) hole[y * w + x] = true
        val copyPartial = original.copyOf()
        InpaintMaskOps.inpaintTeleaInPlace(copyPartial, hole, w, h, radius = 5)
        for (i in original.indices) {
            if (!hole[i]) {
                assertEquals("Non-hole pixel $i mutated", original[i], copyPartial[i])
            } else {
                assertEquals("Inpainted pixel $i must be opaque", 0xFF, (copyPartial[i] ushr 24) and 0xFF)
            }
        }
    }

    @Test
    fun inpaintTeleaInPlace_reconstructsFlatAndSmoothLinearGradientAccurately() {
        val w = 80
        val h = 60
        // Smooth horizontal gradient from 40 to 200 (step ~2.03/px)
        val truth = IntArray(w * h) { idx ->
            val x = idx % w
            val v = (40 + (x * 160) / (w - 1)).coerceIn(0, 255)
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val pixels = truth.copyOf()
        val hole = BooleanArray(w * h)
        for (y in 20..39) {
            for (x in 30..45) {
                hole[y * w + x] = true
                pixels[y * w + x] = 0xFF000000.toInt() // destroyed by text
            }
        }

        InpaintMaskOps.inpaintTeleaInPlace(pixels, hole, w, h, radius = 5)

        var absErrSum = 0L
        var count = 0
        for (i in pixels.indices) {
            if (!hole[i]) continue
            val pr = (pixels[i] ushr 16) and 0xFF
            val pg = (pixels[i] ushr 8) and 0xFF
            val pb = pixels[i] and 0xFF
            // Grayscale must be strictly preserved (R == G == B)
            assertEquals("Expected grayscale R==G at $i", pr, pg)
            assertEquals("Expected grayscale G==B at $i", pg, pb)
            val tr = (truth[i] ushr 16) and 0xFF
            absErrSum += kotlin.math.abs(pr - tr)
            count++
        }
        val mae = absErrSum.toDouble() / count.toDouble()
        assertTrue("Telea gradient MAE should be very low (< 6.0), got $mae", mae < 6.0)
    }

    @Test
    fun inpaintTeleaInPlace_excludeSampleMaskStopsDarkBorderBleedAndFallsBackIfAllExcluded() {
        val w = 40
        val h = 30
        val white = 0xFFFAFAFA.toInt()
        val black = 0xFF000000.toInt()

        // Left side x=0..5 is black exterior/border; interior x=6..39 is off-white
        val pixels = IntArray(w * h) { idx ->
            val x = idx % w
            if (x <= 5) black else white
        }
        val hole = BooleanArray(w * h)
        for (y in 10..19) {
            for (x in 6..12) {
                hole[y * w + x] = true
                pixels[y * w + x] = black
            }
        }
        val exclude = BooleanArray(w * h) { idx -> (idx % w) <= 5 }

        val withoutExcl = pixels.copyOf()
        InpaintMaskOps.inpaintTeleaInPlace(withoutExcl, hole, w, h, radius = 5, excludeSampleMask = null)

        val withExcl = pixels.copyOf()
        InpaintMaskOps.inpaintTeleaInPlace(withExcl, hole, w, h, radius = 5, excludeSampleMask = exclude)

        // At x=6 (right next to black border), excluding the border keeps interior clean white!
        val lumaWithExcl = (withExcl[14 * w + 6] ushr 16) and 0xFF
        val lumaWithoutExcl = (withoutExcl[14 * w + 6] ushr 16) and 0xFF
        assertTrue(
            "excludeSampleMask should prevent dark bleed (with=$lumaWithExcl, without=$lumaWithoutExcl)",
            lumaWithExcl >= 245 && lumaWithExcl > lumaWithoutExcl + 40
        )
        // Border pixels themselves remain untouched
        assertEquals(black, withExcl[14 * w + 4])

        // Emergency fallback: if ALL known pixels are excluded, hole must still be filled (not stay stale)
        val tinyW = 12
        val tinyH = 12
        val tinyPx = IntArray(tinyW * tinyH) { 0xFF646464.toInt() }
        val tinyHole = BooleanArray(tinyW * tinyH)
        tinyHole[6 * tinyW + 6] = true
        tinyPx[6 * tinyW + 6] = 0xFFFF0000.toInt()
        val allExcl = BooleanArray(tinyW * tinyH) { !tinyHole[it] }
        InpaintMaskOps.inpaintTeleaInPlace(tinyPx, tinyHole, tinyW, tinyH, radius = 3, excludeSampleMask = allExcl)
        assertEquals(0xFF646464.toInt(), tinyPx[6 * tinyW + 6])
    }

    @Test
    fun inpaintTeleaInPlace_excludeSampleMaskPreventsCornerBorderBleedAndFillsIsolatedComponent() {
        // Regression test: when a large hole touches a corner of excluded black border (x<=5 || y<=5),
        // Eikonal distance from excluded pixels would give (6,6) dist=0.707 and pop it FIRST,
        // flooding ~48% of the hole black if excluded pixels participated in FMM seeding.
        val w = 40
        val h = 40
        val white = 0xFFFAFAFA.toInt()
        val black = 0xFF000000.toInt()
        val px = IntArray(w * h)
        val hole = BooleanArray(w * h)
        val excl = BooleanArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val idx = y * w + x
                if (x <= 5 || y <= 5) {
                    px[idx] = black
                    excl[idx] = true
                } else {
                    px[idx] = white
                }
                if (x in 6..24 && y in 6..24) {
                    hole[idx] = true
                    px[idx] = 0xFF0A0A0A.toInt()
                }
            }
        }
        InpaintMaskOps.inpaintTeleaInPlace(px, hole, w, h, radius = 5, excludeSampleMask = excl)
        for (i in px.indices) {
            if (!hole[i]) continue
            val r = (px[i] ushr 16) and 0xFF
            assertTrue("Expected zero dark corner bleed at $i, got luma=$r", r >= 245)
        }
        // Border pixels remain bit-exact untouched
        assertEquals(black, px[2 * w + 2])

        // Two components: one walled off inside excluded gray region, one touching valid white interior
        val w2 = 60
        val h2 = 30
        val gray = 0xFF808080.toInt()
        val px2 = IntArray(w2 * h2)
        val hole2 = BooleanArray(w2 * h2)
        val excl2 = BooleanArray(w2 * h2)
        for (y in 0 until h2) {
            for (x in 0 until w2) {
                val idx = y * w2 + x
                if (x < 25) {
                    px2[idx] = gray
                    excl2[idx] = true
                } else if (x == 25) {
                    px2[idx] = black
                    excl2[idx] = true
                } else {
                    px2[idx] = white
                }
            }
        }
        for (y in 10..14) for (x in 8..12) {
            hole2[y * w2 + x] = true
            px2[y * w2 + x] = 0xFFFF0000.toInt()
        }
        for (y in 5..24) for (x in 26..38) {
            hole2[y * w2 + x] = true
            px2[y * w2 + x] = 0xFFFF0000.toInt()
        }
        InpaintMaskOps.inpaintTeleaInPlace(px2, hole2, w2, h2, radius = 5, excludeSampleMask = excl2)
        val isoR = (px2[12 * w2 + 10] ushr 16) and 0xFF
        val mainR = (px2[14 * w2 + 26] ushr 16) and 0xFF
        assertTrue("Isolated component should fall back to gray (~128), got $isoR", isoR in 120..136)
        assertTrue("Main component touching border should stay white (~250), got $mainR", mainR >= 245)
    }

    @Test
    fun inpaintTeleaInPlace_preventsRainbowChromaExplosionOnNearNeutralGradientAndPreservesColorGradient() {
        val w = 160
        val h = 120
        val px = IntArray(w * h)
        val hole = BooleanArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val dx = (x - w * 0.5) / (w * 0.5)
                val dy = (y - h * 0.5) / (h * 0.5)
                val t = kotlin.math.min(1.0, kotlin.math.sqrt(dx * dx + dy * dy))
                val r = (92 - 66 * t).toInt()
                val g = (96 - 68 * t).toInt()
                val b = (106 - 70 * t).toInt()
                val idx = y * w + x
                px[idx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                if (y in 40..75 && x in 40..120) {
                    hole[idx] = true
                    px[idx] = 0xFFFFFFFF.toInt()
                }
                // Simulate 1px colored AA/JPEG fringe right outside hole boundary
                if (y == 76 && x in 55..105 && x % 4 == 0) {
                    val fr = (r + 8).coerceIn(0, 255)
                    val fg = (g - 6).coerceIn(0, 255)
                    val fb = (b + 4).coerceIn(0, 255)
                    px[idx] = (0xFF shl 24) or (fr shl 16) or (fg shl 8) or fb
                }
            }
        }
        InpaintMaskOps.inpaintTeleaInPlace(px, hole, w, h, radius = 5)
        var maxChroma = 0
        var maxAbsRG = 0
        for (i in px.indices) {
            if (!hole[i]) continue
            val r = (px[i] ushr 16) and 0xFF
            val g = (px[i] ushr 8) and 0xFF
            val b = px[i] and 0xFF
            val ch = maxOf(r, g, b) - minOf(r, g, b)
            val absRg = kotlin.math.abs(r - g)
            if (ch > maxChroma) maxChroma = ch
            if (absRg > maxAbsRG) maxAbsRG = absRg
        }
        assertTrue("Expected no rainbow chroma explosion (<= 18), got $maxChroma", maxChroma <= 18)
        assertTrue("Expected neutral R-G preserved (<= 8), got $maxAbsRG", maxAbsRG <= 8)

        // Ensure true 2D color gradient still reconstructs accurately
        val cw = 60
        val chh = 60
        val truth = IntArray(cw * chh)
        val cpx = IntArray(cw * chh)
        val chole = BooleanArray(cw * chh)
        for (y in 0 until chh) {
            for (x in 0 until cw) {
                val r = 40 + (x * 160) / (cw - 1)
                val g = 40 + (y * 160) / (chh - 1)
                val b = 120 + ((x + y) * 60) / (cw + chh - 2)
                val idx = y * cw + x
                truth[idx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                cpx[idx] = truth[idx]
                if (y in 15..44 && x in 15..44) {
                    chole[idx] = true
                    cpx[idx] = 0xFF000000.toInt()
                }
            }
        }
        InpaintMaskOps.inpaintTeleaInPlace(cpx, chole, cw, chh, radius = 5)
        var err = 0L
        var cnt = 0
        for (i in cpx.indices) {
            if (!chole[i]) continue
            err += kotlin.math.abs(((cpx[i] ushr 16) and 0xFF) - ((truth[i] ushr 16) and 0xFF))
            err += kotlin.math.abs(((cpx[i] ushr 8) and 0xFF) - ((truth[i] ushr 8) and 0xFF))
            err += kotlin.math.abs((cpx[i] and 0xFF) - (truth[i] and 0xFF))
            cnt += 3
        }
        val mae = err.toDouble() / cnt.toDouble()
        assertTrue("2D color gradient MAE should stay very low (< 2.5), got $mae", mae < 2.5)
    }

    @Test
    fun inpaintTeleaInPlace_handlesSharpCheckerboardAndMultipleComponentsWithoutArtifacts() {
        val w = 64
        val h = 64
        val white = 0xFFEEEEEE.toInt()
        val dark = 0xFF404040.toInt()
        val pixels = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            if (((x / 4) + (y / 4)) % 2 == 0) white else dark
        }
        val hole = BooleanArray(w * h)
        // Two separate masked text strokes
        for (y in 18..42) for (x in 16..22) {
            hole[y * w + x] = true
            pixels[y * w + x] = 0xFF000000.toInt()
        }
        for (y in 20..44) for (x in 38..44) {
            hole[y * w + x] = true
            pixels[y * w + x] = 0xFFFFFFFF.toInt()
        }
        val startNs = System.nanoTime()
        InpaintMaskOps.inpaintTeleaInPlace(pixels, hole, w, h, radius = 5)
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

        for (i in pixels.indices) {
            if (!hole[i]) continue
            assertEquals(0xFF, (pixels[i] ushr 24) and 0xFF)
            val luma = (pixels[i] ushr 16) and 0xFF
            // Clamped inside source range (no extreme ringing outside 0x40..0xEE)
            assertTrue("Unexpected extreme overshoot $luma at $i", luma in 0x35..0xF5)
        }
        assertTrue("Telea on 64x64 should be fast (< 500ms), got ${elapsedMs}ms", elapsedMs < 500L)
    }

    @Test
    fun classifySmoothBackground_routesSmoothGradientsToTelea() {
        val w = 100
        val h = 80
        val bubbleMask = BooleanArray(w * h) { true }
        val textMask = BooleanArray(w * h)
        for (y in 28..52) for (x in 30..70) textMask[y * w + x] = true

        // 1. Vertical warm-to-cool smooth gradient (#1) + 3px black border outside inner erosion
        val warmGrad = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            if (x < 3 || x >= w - 3 || y < 3 || y >= h - 3 || textMask[idx]) {
                0xFF000000.toInt()
            } else {
                val t = y.toFloat() / (h - 1).toFloat()
                val r = (248 - 40 * t).toInt()
                val g = (228 - 10 * t).toInt()
                val b = (202 + 40 * t).toInt()
                (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        val r1 = InpaintMaskOps.classifySmoothBackground(warmGrad, bubbleMask, textMask, w, h)
        assertTrue("Smooth warm-to-cool gradient (#1) should route to TELEA: $r1", r1.isSmooth)

        // 2. Dark radial gradient (#5)
        val darkGrad = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            if (textMask[idx]) {
                0xFFFFFFFF.toInt()
            } else {
                val dx = (x - w * 0.5) / (w * 0.5)
                val dy = (y - h * 0.5) / (h * 0.5)
                val t = kotlin.math.min(1.0, kotlin.math.sqrt(dx * dx + dy * dy))
                val v = (92 - 66 * t).toInt().coerceIn(0, 255)
                (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
        }
        val r5 = InpaintMaskOps.classifySmoothBackground(darkGrad, bubbleMask, textMask, w, h)
        assertTrue("Dark radial gradient (#5) should route to TELEA: $r5", r5.isSmooth)

        // 3. Corner border-touching smooth gradient (#7)
        val cornerGrad = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            if (x < 4 || y < 4 || textMask[idx]) {
                0xFF000000.toInt()
            } else {
                val r = (250 - (x * 40) / w).coerceIn(0, 255)
                val g = (232 - (y * 25) / h).coerceIn(0, 255)
                val b = (210 + (x * 30) / w).coerceIn(0, 255)
                (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        val r7 = InpaintMaskOps.classifySmoothBackground(cornerGrad, bubbleMask, textMask, w, h)
        assertTrue("Corner border-touching gradient (#7) should route to TELEA: $r7", r7.isSmooth)
    }

    @Test
    fun classifySmoothBackground_routesTexturedRuledAndDetailedArtToHayai() {
        val w = 100
        val h = 80
        val bubbleMask = BooleanArray(w * h) { true }
        val textMask = BooleanArray(w * h)
        for (y in 28..52) for (x in 30..70) textMask[y * w + x] = true

        // #2 Halftone screentone
        val tone = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            if (x % 4 == 0 && y % 4 == 0) 0xFF404040.toInt() else 0xFFEFEFEF.toInt()
        }
        val r2 = InpaintMaskOps.classifySmoothBackground(tone, bubbleMask, textMask, w, h)
        assertFalse("Screentone (#2) must route to HAYAI: $r2", r2.isSmooth)

        // #3 Diagonal action speedlines
        val speedlines = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            if ((x + y) % 6 < 2) 0xFF101010.toInt() else 0xFFF8F8F8.toInt()
        }
        val r3 = InpaintMaskOps.classifySmoothBackground(speedlines, bubbleMask, textMask, w, h)
        assertFalse("Speedlines (#3) must route to HAYAI: $r3", r3.isSmooth)

        // #4 Multi-color sharp horizon (sky -> bright sun -> dark hill)
        val horizon = IntArray(w * h) { idx ->
            val y = idx / w
            when {
                y < 40 -> 0xFF6B8FD6.toInt()
                y < 44 -> 0xFFFDF0B0.toInt()
                else -> 0xFF3E3B52.toInt()
            }
        }
        val r4 = InpaintMaskOps.classifySmoothBackground(horizon, bubbleMask, textMask, w, h)
        assertFalse("Sharp color horizon (#4) must route to HAYAI: $r4", r4.isSmooth)

        // #6 Parchment caption box with horizontal ruled lines
        val ruled = IntArray(w * h) { idx ->
            val y = idx / w
            if (y % 12 == 0) 0xFF9C8B70.toInt() else 0xFFE8DAC0.toInt()
        }
        val r6 = InpaintMaskOps.classifySmoothBackground(ruled, bubbleMask, textMask, w, h)
        assertFalse("Ruled caption box (#6) must route to HAYAI to keep lines crisp: $r6", r6.isSmooth)

        // Floating colored-outline text over detailed manga panel borders & hatching
        // ("The History of Manga" case)
        val mangaArt = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            when {
                x == 18 || x == 19 || x == 78 || x == 79 -> 0xFF151515.toInt() // panel frame
                x in 20..50 && (x * 2 + y) % 5 == 0 -> 0xFF454545.toInt()      // hair/hatching
                textMask[idx] -> 0xFFB8E850.toInt()                             // lime-outlined text
                else -> 0xFFF4F4F4.toInt()
            }
        }
        val rArt = InpaintMaskOps.classifySmoothBackground(mangaArt, bubbleMask, textMask, w, h)
        assertFalse("Floating text over detailed manga art must route to HAYAI: $rArt", rArt.isSmooth)
    }

    @Test
    fun classifySmoothBackground_handlesTinyAndDegenerateInputsSafely() {
        val tiny = IntArray(16) { 0xFFFFFFFF.toInt() }
        val rTiny = InpaintMaskOps.classifySmoothBackground(
            tiny,
            BooleanArray(16) { true },
            BooleanArray(16),
            4,
            4
        )
        assertFalse("Tiny crop must safely fall back to HAYAI", rTiny.isSmooth)

        // Nearly full text mask (too few background samples) -> safely return isSmooth=false
        val w = 40
        val h = 40
        val px = IntArray(w * h) { 0xFFF0F0F0.toInt() }
        val bMask = BooleanArray(w * h) { true }
        val tMask = BooleanArray(w * h) { true }
        tMask[20 * w + 20] = false
        val rNoSample = InpaintMaskOps.classifySmoothBackground(px, bMask, tMask, w, h)
        assertFalse("Insufficient background sample must safely fall back to HAYAI", rNoSample.isSmooth)
    }

    @Test
    fun inpaintTeleaInPlace_gradientSlotReuseAndPass1Fallback() {
        val w = 64
        val h = 64
        val px = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            val r = (40 + x * 2).coerceIn(0, 255)
            val g = (60 + y * 2).coerceIn(0, 255)
            val b = (100 + x + y).coerceIn(0, 255)
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        val orig = px.copyOf()
        val hole = BooleanArray(w * h)
        for (y in 20..44) for (x in 20..44) hole[y * w + x] = true

        InpaintMaskOps.inpaintTeleaInPlace(px, hole, w, h, radius = 5)
        // Pixels outside hole must be bit-exact untouched
        for (i in px.indices) {
            if (!hole[i]) assertEquals("Non-hole pixel altered at $i", orig[i], px[i])
        }
        // Center pixel of smooth linear gradient should be reconstructed accurately
        val center = px[32 * w + 32]
        val origC = orig[32 * w + 32]
        val maxErr = maxOf(
            kotlin.math.abs(((center ushr 16) and 0xFF) - ((origC ushr 16) and 0xFF)),
            kotlin.math.abs(((center ushr 8) and 0xFF) - ((origC ushr 8) and 0xFF)),
            kotlin.math.abs((center and 0xFF) - (origC and 0xFF))
        )
        assertTrue("Expected smooth gradient reconstruction error <= 6, got $maxErr", maxErr <= 6)

        // All non-hole pixels excluded -> pass 1 fallback must still fill the hole cleanly
        val excludeAll = BooleanArray(w * h) { !hole[it] }
        val px2 = orig.copyOf()
        InpaintMaskOps.inpaintTeleaInPlace(px2, hole, w, h, radius = 5, excludeSampleMask = excludeAll)
        val c2 = px2[32 * w + 32]
        assertEquals("Pass-1 fallback should match unexcluded Telea result", center, c2)
    }

    @Test
    fun expandWhiteHalo_respectsExactBfsMaxStepsAndBarrier() {
        val w = 25
        val h = 11
        val white = 0xFFFFFFFF.toInt()
        val px = IntArray(w * h) { white }
        val base = BooleanArray(w * h)
        base[5 * w + 12] = true
        val barrier = BooleanArray(w * h)
        for (y in 0 until h) barrier[y * w + 14] = true

        val out = InpaintMaskOps.expandWhiteHalo(
            baseMask = base,
            argbPixels = px,
            w = w,
            h = h,
            lumaThreshold = 230,
            maxSteps = 3,
            extraMargin = 0,
            barrierMask = barrier
        )
        // Left side expands exactly 3 steps (12 -> 11, 10, 9), NOT 8
        assertTrue(out[5 * w + 9])
        assertFalse(out[5 * w + 8])
        // Right side stops before barrier at x=14
        assertTrue(out[5 * w + 13])
        assertFalse(out[5 * w + 14])
        assertFalse(out[5 * w + 15])
    }
}
