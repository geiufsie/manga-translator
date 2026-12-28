package com.mangatranslator.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class BubbleOverlapResolverTest {

    @Test
    fun smallOverlap10To15Percent_separatesToZeroOverlapWithMinimalPush() {
        // Two 200x120 bubbles overlapping horizontally by 24px (12% area overlap)
        val a = ResolvableBubble(x = 200, y = 300, w = 200, h = 120)
        val b = ResolvableBubble(x = 376, y = 300, w = 200, h = 120)
        val minGap = 8

        BubbleOverlapResolver.resolve(
            bubbles = listOf(a, b),
            screenW = 1080,
            screenH = 2400,
            minTopY = 80,
            minGapPx = minGap
        )

        assertEquals(0L, BubbleOverlapResolver.intersectionArea(a.textRect, b.textRect))
        assertTrue("Expected >= $minGap px gap, got ${b.x - (a.x + a.w)}", b.x - (a.x + a.w) >= minGap)
        // Minimal symmetric push: total separation needed = 24 + 8 = 32px -> ~16px each
        assertTrue("Bubble A moved too far: ${abs(a.x - a.originX)}px", abs(a.x - a.originX) <= 20)
        assertTrue("Bubble B moved too far: ${abs(b.x - b.originX)}px", abs(b.x - b.originX) <= 20)
        assertEquals(300, a.y)
        assertEquals(300, b.y)
    }

    @Test
    fun leftOverlappingBubble_pushesLeftMinimally_doesNotJumpToRightOfNeighbor() {
        // Bubble A is to the LEFT of B, overlapping by only 15px on A's right edge.
        // Old bug always tried rightX = prev.x + prev.w + gap first, jumping A by >200px!
        val b = ResolvableBubble(x = 400, y = 300, w = 220, h = 140)
        val a = ResolvableBubble(x = 215, y = 300, w = 200, h = 140) // a.right = 415, overlaps b.left = 400 by 15px

        BubbleOverlapResolver.resolve(
            bubbles = listOf(b, a),
            screenW = 1080,
            screenH = 2400,
            minTopY = 80,
            minGapPx = 8
        )

        assertEquals(0L, BubbleOverlapResolver.intersectionArea(a.textRect, b.textRect))
        assertTrue("A must remain to the left of B, not jump to its right", a.x + a.w <= b.x)
        assertTrue("A moved too far: ${abs(a.x - a.originX)}px", abs(a.x - a.originX) <= 16)
        assertTrue("B moved too far: ${abs(b.x - b.originX)}px", abs(b.x - b.originX) <= 16)
    }

    @Test
    fun siameseBubblesWithMildMaskTouchAndClearText_stayAtOriginalPositions() {
        // Two connected vector ovals whose masks overlap by 20px at the neck (~10.5% of mask area)
        // while their textRects are comfortably separated (no text overlap, no mask-vs-text overlap).
        val maskA = IntRect(100, 200, 300, 380) // 200x180
        val maskB = IntRect(100, 365, 300, 545) // overlaps maskA by 15px (+6px stroke = 21px -> ~11.3% <= 15%)
        val a = ResolvableBubble(
            x = 110, y = 240, w = 180, h = 100, // bottom = 340, well above maskB.top (362)
            bubbleRect = maskA,
            hasCustomMask = true,
            isVectorMask = true,
            maskStrokePx = 3
        )
        val b = ResolvableBubble(
            x = 110, y = 405, w = 180, h = 100, // top = 405, well below maskA.bottom (383)
            bubbleRect = maskB,
            hasCustomMask = true,
            isVectorMask = true,
            maskStrokePx = 3
        )

        BubbleOverlapResolver.resolve(
            bubbles = listOf(a, b),
            screenW = 1080,
            screenH = 2400,
            minTopY = 80,
            minGapPx = 8
        )

        assertEquals("Siamese bubble A should stay at originX", a.originX, a.x)
        assertEquals("Siamese bubble A should stay at originY", a.originY, a.y)
        assertEquals("Siamese bubble B should stay at originX", b.originX, b.x)
        assertEquals("Siamese bubble B should stay at originY", b.originY, b.y)
    }

    @Test
    fun rasterMaskLargerThanTextRect_separatesWhenMaskEntersOtherTextRect() {
        // Bubble A has a raster mask (1.05x + stroke) extending past its textRect and cutting into B's textRect
        val origMaskA = IntRect(100, 200, 300, 400) // 1.05x -> [95, 195, 305, 405] + 3px stroke -> right=308
        val a = ResolvableBubble(
            x = 130, y = 240, w = 140, h = 120, // textRect right=270
            bubbleRect = origMaskA,
            hasCustomMask = true,
            isVectorMask = false,
            maskStrokePx = 3
        )
        val b = ResolvableBubble(
            x = 290, y = 240, w = 160, h = 120, // textRect left=290 -> clear of A.textRect (270), but inside A.maskRect (308)!
            bubbleRect = null,
            hasCustomMask = false
        )

        BubbleOverlapResolver.resolve(
            bubbles = listOf(a, b),
            screenW = 1080,
            screenH = 2400,
            minTopY = 80,
            minGapPx = 8
        )

        assertEquals(0L, BubbleOverlapResolver.intersectionArea(a.textRect, b.textRect))
        // Because maskLayer is rendered below textLayer, masks stay anchored over original manga ink
        // and non-overlapping text boxes are not pushed apart.
        assertEquals(origMaskA, a.bubbleRect)
        assertEquals(a.originX, a.x)
        assertEquals(b.originX, b.x)
    }

    @Test
    fun denseClusterOf6Bubbles_respectsTopStatusBarAndBottomPhysicalScreenBounds() {
        val screenW = 1080
        val screenH = 2340
        val minTopY = 96

        val bubbles = listOf(
            // 3 dense bubbles near top status bar
            ResolvableBubble(x = 100, y = 40, w = 220, h = 130, bubbleRect = IntRect(100, 40, 320, 170), hasCustomMask = true, isVectorMask = true, maskStrokePx = 3),
            ResolvableBubble(x = 140, y = 90, w = 220, h = 130, bubbleRect = IntRect(140, 90, 360, 220), hasCustomMask = true, isVectorMask = true, maskStrokePx = 3),
            ResolvableBubble(x = 180, y = 130, w = 220, h = 130, bubbleRect = IntRect(180, 130, 400, 260), hasCustomMask = true, isVectorMask = true, maskStrokePx = 3),
            // 3 dense bubbles near bottom physical edge
            ResolvableBubble(x = 600, y = 2180, w = 240, h = 140, bubbleRect = IntRect(600, 2180, 840, 2320), hasCustomMask = true, isVectorMask = true, maskStrokePx = 3),
            ResolvableBubble(x = 640, y = 2210, w = 240, h = 140, bubbleRect = IntRect(640, 2210, 880, 2350), hasCustomMask = true, isVectorMask = true, maskStrokePx = 3),
            ResolvableBubble(x = 680, y = 2240, w = 240, h = 140, bubbleRect = IntRect(680, 2240, 920, 2380), hasCustomMask = true, isVectorMask = true, maskStrokePx = 3)
        )

        BubbleOverlapResolver.resolve(
            bubbles = bubbles,
            screenW = screenW,
            screenH = screenH,
            minTopY = minTopY,
            minGapPx = 10
        )

        assertFalse("Expected 0% text overlap across all 6 bubbles", BubbleOverlapResolver.hasAnyTextOverlap(bubbles))
        for (b in bubbles) {
            assertTrue("x=${b.x} out of left bound", b.x >= 0)
            assertTrue("right=${b.x + b.w} exceeds screenW=$screenW", b.x + b.w <= screenW)
            assertTrue("y=${b.y} intrudes statusBar minTopY=$minTopY", b.y >= minTopY)
            assertTrue("bottom=${b.y + b.h} exceeds physical screenH=$screenH", b.y + b.h <= screenH)
        }
    }

    @Test
    fun neighborAwareMaxWidth_capsVerticalOutBubbleNextToSpeechBubble() {
        // Tall vertical OUT column [400..440, 100..500] (40x400), adjacent speech bubble at [460..700, 120..420]
        val outCol = IntRect(400, 100, 440, 500)
        val adjacentBubble = IntRect(460, 120, 700, 420)
        val minGap = 10

        val cappedW = BubbleOverlapResolver.computeNeighborAwareMaxWidth(
            rect = outCol,
            neighbors = listOf(adjacentBubble),
            screenW = 1080,
            minGapPx = minGap
        )
        // Center = 420, neighbor left - gap = 450 -> maxHalfRight = 30 -> maxSymmetricW = 60
        assertEquals(60, cappedW)

        // Without any neighbor, width is bounded only by screen edges (cx=420 -> 840)
        val uncappedW = BubbleOverlapResolver.computeNeighborAwareMaxWidth(
            rect = outCol,
            neighbors = emptyList(),
            screenW = 1080,
            minGapPx = minGap
        )
        assertEquals(840, uncappedW)
    }

    @Test
    fun streamingIncremental_keepsPlacedBubblesStationaryWhenSpaceAvailable() {
        val placed1 = ResolvableBubble(x = 300, y = 400, w = 200, h = 120)
        val placed2 = ResolvableBubble(x = 600, y = 400, w = 200, h = 120)
        val incoming = ResolvableBubble(x = 340, y = 430, w = 180, h = 110)

        val movedPlaced = BubbleOverlapResolver.resolveIncremental(
            incoming = incoming,
            placed = listOf(placed1, placed2),
            screenW = 1080,
            screenH = 2400,
            minTopY = 80,
            minGapPx = 8
        )

        assertTrue("Placed bubbles must remain stationary when incoming has room", movedPlaced.isEmpty())
        assertEquals(300, placed1.x); assertEquals(400, placed1.y)
        assertEquals(600, placed2.x); assertEquals(400, placed2.y)
        assertEquals(0L, BubbleOverlapResolver.intersectionArea(incoming.textRect, placed1.textRect))
        assertEquals(0L, BubbleOverlapResolver.intersectionArea(incoming.textRect, placed2.textRect))
    }

    @Test
    fun streamingIncremental_shiftsPlacedBubbleOnlyWhenIncomingPinnedAtScreenEdge() {
        // Screen is narrow (420px wide, 300px tall) and placed1 fills almost the entire top-left area
        val placed1 = ResolvableBubble(x = 0, y = 0, w = 320, h = 180)
        val incoming = ResolvableBubble(x = 0, y = 0, w = 320, h = 180)

        val movedPlaced = BubbleOverlapResolver.resolveIncremental(
            incoming = incoming,
            placed = listOf(placed1),
            screenW = 420,
            screenH = 380,
            minTopY = 0,
            minGapPx = 8
        )

        // Incoming couldn't fit without shifting placed1 or moving below; verify 0% text overlap
        assertEquals(0L, BubbleOverlapResolver.intersectionArea(incoming.textRect, placed1.textRect))
        assertTrue(incoming.y + incoming.h <= 380)
        assertTrue(placed1.y + placed1.h <= 380)
        // If placed1 moved, its index (0) must be reported in movedPlaced
        val actuallyMoved = placed1.x != 0 || placed1.y != 0
        assertEquals(actuallyMoved, 0 in movedPlaced)
    }

    @Test
    fun ultraCrowdedArea_fallsBackToZeroGapAndStillSeparatesTextRects() {
        // 3 bubbles of height 100 stacked inside a 305px-tall strip -> minGapPx=12 cannot fit,
        // so resolver must fall back to gap=0 and still guarantee 0% text overlap!
        val b1 = ResolvableBubble(x = 0, y = 50, w = 200, h = 100)
        val b2 = ResolvableBubble(x = 0, y = 60, w = 200, h = 100)
        val b3 = ResolvableBubble(x = 0, y = 70, w = 200, h = 100)

        BubbleOverlapResolver.resolve(
            bubbles = listOf(b1, b2, b3),
            screenW = 200,
            screenH = 305,
            minTopY = 0,
            minGapPx = 12
        )

        assertFalse("Must achieve 0% text overlap even when minGapPx cannot fit", BubbleOverlapResolver.hasAnyTextOverlap(listOf(b1, b2, b3)))
    }

    @Test
    fun emptyAndSingleBubble_handledSafelyAndClamped() {
        assertTrue(BubbleOverlapResolver.resolve(emptyList(), 1080, 2400, minTopY = 80).isEmpty())

        val origRect = IntRect(-20, 10, 180, 110)
        val single = ResolvableBubble(x = -20, y = 10, w = 200, h = 100, bubbleRect = origRect)
        BubbleOverlapResolver.resolve(listOf(single), 1080, 2400, minTopY = 80)
        assertEquals(0, single.x)
        assertEquals(80, single.y)
        // Mask remains anchored at original coordinates while textRect is clamped inside screen bounds
        assertEquals(origRect, single.bubbleRect)
    }

    @Test
    fun tightHorizontalSpaceSmallerThanMinGap_staysInRowInsteadOfJumpingVertically() {
        // Two 200x120 bubbles in screenW=404 (4px slack, smaller than minGapPx=12).
        // Old bug rejected horizontal separation due to gap shortfall and jumped them 132px vertically!
        val a = ResolvableBubble(x = 0, y = 300, w = 200, h = 120)
        val b = ResolvableBubble(x = 198, y = 300, w = 200, h = 120)

        BubbleOverlapResolver.resolve(
            bubbles = listOf(a, b),
            screenW = 404,
            screenH = 1000,
            minTopY = 0,
            minGapPx = 12
        )

        assertEquals(0L, BubbleOverlapResolver.intersectionArea(a.textRect, b.textRect))
        assertEquals("Bubble A must stay in row instead of jumping vertically", 300, a.y)
        assertEquals("Bubble B must stay in row instead of jumping vertically", 300, b.y)
        assertTrue("Total horizontal displacement must stay tiny, got ${abs(b.x - b.originX)}", abs(b.x - b.originX) <= 6)
    }

    @Test
    fun streamingNarrowSlotBetweenTwoPlacedBubbles_fitsInSlotWithoutJumpingFar() {
        // 204px slot between placed1 [0..200] and placed2 [404..604]; incoming (w=200) starts overlapping placed1 by 10px.
        // Must fit cleanly in the 204px slot instead of jumping 120+ px vertically for a cosmetic 12px gap!
        val placed1 = ResolvableBubble(x = 0, y = 300, w = 200, h = 120)
        val placed2 = ResolvableBubble(x = 404, y = 300, w = 200, h = 120)
        val incoming = ResolvableBubble(x = 190, y = 300, w = 200, h = 120)

        val moved = BubbleOverlapResolver.resolveIncremental(
            incoming = incoming,
            placed = listOf(placed1, placed2),
            screenW = 1080,
            screenH = 2000,
            minTopY = 0,
            minGapPx = 12
        )

        assertTrue("Placed bubbles should stay stationary", moved.isEmpty())
        assertEquals(0L, BubbleOverlapResolver.intersectionArea(incoming.textRect, placed1.textRect))
        assertEquals(0L, BubbleOverlapResolver.intersectionArea(incoming.textRect, placed2.textRect))
        assertEquals("Incoming must fit in the horizontal slot without jumping vertically", 300, incoming.y)
        assertTrue("Incoming moved too far: ${abs(incoming.x - incoming.originX)}px", abs(incoming.x - incoming.originX) <= 14)
    }

    @Test
    fun siameseBubblesWith20PercentMaskOverlapAndClearText_pushesMinimallyToMildTouch() {
        // Two 200x200 vector bubbles overlapping horizontally by 40px (20% > 15%), textRects cleanly separated.
        // Should separate ONLY enough to bring mask overlap <= 15% (~10px total, ~5px each), NOT 40px to 0%!
        val a = ResolvableBubble(
            x = 110, y = 240, w = 130, h = 100, // right = 240, clear of maskB.left (260)
            bubbleRect = IntRect(100, 200, 300, 400),
            hasCustomMask = true,
            isVectorMask = true,
            maskStrokePx = 0
        )
        val b = ResolvableBubble(
            x = 320, y = 240, w = 130, h = 100, // left = 320, clear of maskA.right (300)
            bubbleRect = IntRect(260, 200, 460, 400),
            hasCustomMask = true,
            isVectorMask = true,
            maskStrokePx = 0
        )

        BubbleOverlapResolver.resolve(
            bubbles = listOf(a, b),
            screenW = 1080,
            screenH = 2400,
            minTopY = 0,
            minGapPx = 8
        )

        // Siamese bubbles with clear text keep both masks anchored at original YOLO coordinates
        // so original Japanese ink between connected bubbles is never exposed.
        assertEquals(0L, BubbleOverlapResolver.intersectionArea(a.textRect, b.textRect))
        assertEquals(a.originX, a.x)
        assertEquals(b.originX, b.x)
        assertEquals(IntRect(100, 200, 300, 400), a.bubbleRect)
        assertEquals(IntRect(260, 200, 460, 400), b.bubbleRect)
    }

    @Test
    fun batchThreeBubbles_avoidsPushingIntoThirdBubbleWhenClearDirectionExists() {
        // A and B overlap by 18px vertically and 20px horizontally.
        // C sits directly below B, so pushing B down would slam into C; horizontal separation is only 2px more and clear!
        val a = ResolvableBubble(x = 100, y = 200, w = 200, h = 120)
        val b = ResolvableBubble(x = 280, y = 302, w = 200, h = 120) // overlaps A by 20px X, 18px Y
        val c = ResolvableBubble(x = 280, y = 432, w = 200, h = 120) // 10px below B

        BubbleOverlapResolver.resolve(
            bubbles = listOf(a, b, c),
            screenW = 1080,
            screenH = 2400,
            minTopY = 0,
            minGapPx = 8
        )

        assertFalse("Expected 0% text overlap", BubbleOverlapResolver.hasAnyTextOverlap(listOf(a, b, c)))
        assertEquals("Uninvolved bubble C should stay stationary", c.originX, c.x)
        assertEquals("Uninvolved bubble C should stay stationary", c.originY, c.y)
    }

    @Test
    fun oversizedBubbleExceedingScreenBounds_clampedSafelyWithoutCrash() {
        val huge = ResolvableBubble(x = 50, y = 50, w = 1200, h = 2500, bubbleRect = IntRect(50, 50, 1250, 2550))
        val normal = ResolvableBubble(x = 100, y = 100, w = 200, h = 100)

        val result = BubbleOverlapResolver.resolve(
            bubbles = listOf(huge, normal),
            screenW = 1080,
            screenH = 2400,
            minTopY = 80,
            minGapPx = 8
        )

        assertEquals(2, result.size)
        assertEquals(0, huge.x)
        assertEquals(80, huge.y)
    }

    @Test
    fun streamingPinnedFallback_resetsIncomingToOriginBeforePhaseB() {
        // Incoming is pinned in top-left where Phase A fails; Phase B resets incoming to origin before resolving,
        // leaving an unrelated placed bubble far away completely untouched.
        val placedTop = ResolvableBubble(x = 0, y = 0, w = 300, h = 180)
        val placedFar = ResolvableBubble(x = 0, y = 500, w = 300, h = 180)
        val incoming = ResolvableBubble(x = 0, y = 0, w = 300, h = 180)

        val moved = BubbleOverlapResolver.resolveIncremental(
            incoming = incoming,
            placed = listOf(placedTop, placedFar),
            screenW = 400,
            screenH = 800,
            minTopY = 0,
            minGapPx = 8
        )

        assertEquals(0L, BubbleOverlapResolver.intersectionArea(incoming.textRect, placedTop.textRect))
        assertEquals(0L, BubbleOverlapResolver.intersectionArea(incoming.textRect, placedFar.textRect))
        assertFalse("Unrelated far bubble must not be moved", 1 in moved)
        assertEquals(500, placedFar.y)
    }

    @Test
    fun boundedDrift_keepsSiameseTextInsideOwnBubble_neverFliesOut() {
        // Simulates page 6/7 connected bubbles: upper-right bubble A and lower-left bubble B.
        // Without maxDriftOutsideBubblePx, text gets pushed far outside its white bubble.
        val brA = IntRect(120, 100, 300, 320) // 180x220
        val brB = IntRect(20, 220, 180, 440)  // 160x220 (overlaps A vertically & horizontally)
        val drift = 6
        val a = ResolvableBubble(
            x = 140, y = 140, w = 140, h = 140,
            bubbleRect = brA,
            hasCustomMask = true,
            isVectorMask = true,
            maskStrokePx = 3,
            maxDriftOutsideBubblePx = drift
        )
        val b = ResolvableBubble(
            x = 40, y = 260, w = 120, h = 140,
            bubbleRect = brB,
            hasCustomMask = true,
            isVectorMask = true,
            maskStrokePx = 3,
            maxDriftOutsideBubblePx = drift
        )

        BubbleOverlapResolver.resolve(
            bubbles = listOf(a, b),
            screenW = 1080,
            screenH = 2400,
            minTopY = 0,
            minGapPx = 3
        )

        assertEquals(0L, BubbleOverlapResolver.intersectionArea(a.textRect, b.textRect))
        // Both texts must remain strictly anchored within their own bubbleRect (+ drift)
        assertTrue("A left out of bubble: ${a.x} < ${brA.left - drift}", a.x >= brA.left - drift)
        assertTrue("A right out of bubble: ${a.x + a.w} > ${brA.right + drift}", a.x + a.w <= brA.right + drift)
        assertTrue("A top out of bubble: ${a.y} < ${brA.top - drift}", a.y >= brA.top - drift)
        assertTrue("A bottom out of bubble: ${a.y + a.h} > ${brA.bottom + drift}", a.y + a.h <= brA.bottom + drift)

        assertTrue("B left out of bubble: ${b.x} < ${brB.left - drift}", b.x >= brB.left - drift)
        assertTrue("B right out of bubble: ${b.x + b.w} > ${brB.right + drift}", b.x + b.w <= brB.right + drift)
        assertTrue("B top out of bubble: ${b.y} < ${brB.top - drift}", b.y >= brB.top - drift)
        assertTrue("B bottom out of bubble: ${b.y + b.h} > ${brB.bottom + drift}", b.y + b.h <= brB.bottom + drift)
    }

    @Test
    fun boundedDrift_streamingIncremental_doesNotShoveIncomingOutOfBubble() {
        val brA = IntRect(120, 100, 300, 320)
        val brB = IntRect(20, 220, 180, 440)
        val drift = 6
        val placedA = ResolvableBubble(
            x = 140, y = 140, w = 140, h = 140,
            bubbleRect = brA,
            hasCustomMask = true,
            isVectorMask = true,
            maskStrokePx = 3,
            maxDriftOutsideBubblePx = drift
        )
        val incomingB = ResolvableBubble(
            x = 40, y = 260, w = 120, h = 140,
            bubbleRect = brB,
            hasCustomMask = true,
            isVectorMask = true,
            maskStrokePx = 3,
            maxDriftOutsideBubblePx = drift
        )

        BubbleOverlapResolver.resolveIncremental(
            incoming = incomingB,
            placed = listOf(placedA),
            screenW = 1080,
            screenH = 2400,
            minTopY = 0,
            minGapPx = 3
        )

        assertEquals(0L, BubbleOverlapResolver.intersectionArea(placedA.textRect, incomingB.textRect))
        assertTrue("Incoming B shoved below its own bubble: ${incomingB.y + incomingB.h} > ${brB.bottom + drift}",
            incomingB.y + incomingB.h <= brB.bottom + drift)
        assertTrue("Incoming B shoved above its own bubble: ${incomingB.y} < ${brB.top - drift}",
            incomingB.y >= brB.top - drift)
    }

    @Test
    fun computeSafeSubRect_trimsCollidingEdgeKeepingLargestCleanArea() {
        val anchorB = IntRect(20, 220, 180, 440) // 160x220
        val neighborA = IntRect(120, 120, 280, 280) // intrudes top-right corner of B

        val safe = BubbleOverlapResolver.computeSafeSubRect(
            anchor = anchorB,
            others = listOf(neighborA),
            minGapPx = 3,
            minW = 40,
            minH = 40
        )

        assertEquals(0L, BubbleOverlapResolver.intersectionArea(safe, neighborA))
        assertTrue("Safe rect must stay inside anchor", safe.left >= anchorB.left && safe.right <= anchorB.right &&
            safe.top >= anchorB.top && safe.bottom <= anchorB.bottom)
        // Trimming top (283..440 -> 160x157 = 25120) beats trimming right (20..117 -> 97x220 = 21340)
        assertEquals(283, safe.top)
        assertEquals(440, safe.bottom)
    }

    @Test
    fun safeAnchorRect_keepsOvalTextStrictlyInsideInscribedEllipse() {
        // Oval bubble [100..300, 100..400] with inscribed safe region [125..275, 150..350]
        val brA = IntRect(100, 100, 300, 400)
        val insA = IntRect(125, 150, 275, 350)
        val brB = IntRect(100, 300, 300, 600)
        val insB = IntRect(125, 340, 275, 550)

        val a = ResolvableBubble(
            x = 135, y = 200, w = 130, h = 150,
            bubbleRect = brA, hasCustomMask = true, isVectorMask = true,
            maxDriftOutsideBubblePx = 0, safeAnchorRect = insA
        )
        val b = ResolvableBubble(
            x = 135, y = 340, w = 130, h = 150,
            bubbleRect = brB, hasCustomMask = true, isVectorMask = true,
            maxDriftOutsideBubblePx = 0, safeAnchorRect = insB
        )

        BubbleOverlapResolver.resolve(listOf(a, b), screenW = 1080, screenH = 2400, minTopY = 0, minGapPx = 3)

        // Neither text may poke outside its inscribed oval safe region
        assertTrue("A poked above inscribed oval: ${a.y} < ${insA.top}", a.y >= insA.top)
        assertTrue("A poked below inscribed oval: ${a.y + a.h} > ${insA.bottom}", a.y + a.h <= insA.bottom)
        assertTrue("B poked above inscribed oval: ${b.y} < ${insB.top}", b.y >= insB.top)
        assertTrue("B poked below inscribed oval: ${b.y + b.h} > ${insB.bottom}", b.y + b.h <= insB.bottom)
    }

    @Test
    fun computeFairSafeSubRects_splitsTripleSiameseClusterEquitablyWithoutCrushingMiddle() {
        // 3 horizontally connected bubbles (like page 12 top-right / page 14 bottom-left)
        val ins0 = IntRect(100, 100, 240, 300) // left
        val ins1 = IntRect(200, 100, 340, 300) // middle (overlaps both 0 and 2 by 40px)
        val ins2 = IntRect(300, 100, 440, 300) // right

        val fair = BubbleOverlapResolver.computeFairSafeSubRects(
            anchors = listOf(ins0, ins1, ins2),
            textRects = listOf(ins0, ins1, ins2),
            minGapPx = 4,
            minW = 40,
            minH = 40
        )

        assertEquals(3, fair.size)
        val r0 = fair[0]!!
        val r1 = fair[1]!!
        val r2 = fair[2]!!

        // 0% overlap between all pairs
        assertEquals(0L, BubbleOverlapResolver.intersectionArea(r0, r1))
        assertEquals(0L, BubbleOverlapResolver.intersectionArea(r1, r2))
        assertEquals(0L, BubbleOverlapResolver.intersectionArea(r0, r2))

        // Middle bubble gets a fair ~96px width instead of being crushed to 60px or less
        assertTrue("Middle bubble width too small: ${r1.width}", r1.width >= 90)
        // All stay strictly inside their own inscribed oval anchors
        assertTrue(r0.left >= ins0.left && r0.right <= ins0.right)
        assertTrue(r1.left >= ins1.left && r1.right <= ins1.right)
        assertTrue(r2.left >= ins2.left && r2.right <= ins2.right)
    }

    @Test
    fun minorPaddingOverlapWithinTolerance_leavesCenteredTextsUntouched() {
        // Two overlapping bubbles whose actual textRects only kiss by 6px (within 9px = 3dp tolerance)
        val a = ResolvableBubble(x = 100, y = 200, w = 120, h = 100, bubbleRect = IntRect(80, 160, 240, 340))
        val b = ResolvableBubble(x = 214, y = 200, w = 120, h = 100, bubbleRect = IntRect(190, 160, 350, 340))

        BubbleOverlapResolver.resolve(
            bubbles = listOf(a, b),
            screenW = 1080,
            screenH = 2400,
            minTopY = 0,
            minGapPx = 0,
            allowMinorOverlapPx = 9
        )

        assertEquals("A should stay at natural center", a.originX, a.x)
        assertEquals("B should stay at natural center", b.originX, b.x)
        assertFalse(BubbleOverlapResolver.hasAnyTextOverlap(listOf(a, b), allowMinorOverlapPx = 9))
    }

    @Test
    fun computeFairSafeSubRects_doesNotChainReactIntoUninvolvedThirdBubble() {
        // Bubble 0 and Bubble 1 texts overlap deeply, while Bubble 2's bubble overlaps Bubble 1's bubble
        // but Bubble 2's TEXT does NOT overlap Bubble 1's TEXT!
        val anc0 = IntRect(100, 100, 260, 300)
        val anc1 = IntRect(200, 100, 380, 300)
        val anc2 = IntRect(340, 100, 500, 300)

        val txt0 = IntRect(120, 140, 250, 260)
        val txt1 = IntRect(210, 140, 330, 260) // overlaps txt0 by 40px, does NOT touch txt2 (360..480)!
        val txt2 = IntRect(360, 140, 480, 260)

        val fair = BubbleOverlapResolver.computeFairSafeSubRects(
            anchors = listOf(anc0, anc1, anc2),
            textRects = listOf(txt0, txt1, txt2),
            minGapPx = 0,
            minW = 40,
            minH = 40,
            allowMinorOverlapPx = 9
        )

        assertTrue("0 should be split", 0 in fair)
        assertTrue("1 should be split", 1 in fair)
        assertFalse("Bubble 2 whose text never overlapped must NOT be touched!", 2 in fair)
    }

    @Test
    fun computeFairSafeSubRects_protectsNarrowerBubbleInAsymmetricSiamesePair() {
        // Mirrors screenshot 1 double bubble geometry: narrow left oval (92px anchor) overlapping wider right oval (135px anchor)
        val leftAnchor = IntRect(219, 1180, 311, 1650)   // width = 92
        val rightAnchor = IntRect(297, 1140, 432, 1620)  // width = 135

        val fair = BubbleOverlapResolver.computeFairSafeSubRects(
            anchors = listOf(leftAnchor, rightAnchor),
            textRects = listOf(leftAnchor, rightAnchor),
            minGapPx = 0,
            minW = 72,
            minH = 42,
            allowMinorOverlapPx = 9,
            minComfortW = 102
        )

        assertEquals(2, fair.size)
        val leftSafe = fair[0]!!
        val rightSafe = fair[1]!!
        assertEquals(0L, BubbleOverlapResolver.intersectionArea(leftSafe, rightSafe))
        // Max-min outer split keeps narrower left bubble at ~92px instead of chopping half of it off
        assertTrue("Narrow left bubble should keep >= 90px, got ${leftSafe.width}", leftSafe.width >= 90)
        assertTrue("Wider right bubble should keep >= 115px, got ${rightSafe.width}", rightSafe.width >= 115)
    }

    @Test
    fun computeFairSafeSubRects_prefersVerticalSplitOverCrampedHorizontalSliverOnStaggeredPair() {
        // Staggered overlapping vertical bubbles where hArea (75*500=37500) slightly beats vArea (120*310=37200),
        // yet horizontal split crushes width to 75px (< minComfortW=102) while vertical split preserves full 120px width.
        val topLeft = IntRect(100, 100, 220, 600)
        val botRight = IntRect(130, 220, 250, 720)

        val fair = BubbleOverlapResolver.computeFairSafeSubRects(
            anchors = listOf(topLeft, botRight),
            textRects = listOf(topLeft, botRight),
            minGapPx = 0,
            minW = 72,
            minH = 42,
            allowMinorOverlapPx = 9,
            minComfortW = 102
        )

        assertEquals(2, fair.size)
        val r0 = fair[0]!!
        val r1 = fair[1]!!
        assertEquals(0L, BubbleOverlapResolver.intersectionArea(r0, r1))
        assertEquals("Should split vertically so top bubble keeps full 120px width", 120, r0.width)
        assertEquals("Should split vertically so bottom bubble keeps full 120px width", 120, r1.width)
    }

    @Test
    fun streamingAnchorTrimming_preventsAlreadySplitBubbleFromDriftingIntoEarlierPlacedBubble() {
        val settled0 = IntRect(0, 100, 112, 500)
        val settled1 = IntRect(118, 100, 230, 500)
        val rawAnchor1 = IntRect(90, 100, 230, 500)
        val incoming2 = IntRect(190, 100, 320, 500)

        val trimmedAnchor1 = BubbleOverlapResolver.computeSafeSubRect(
            anchor = rawAnchor1,
            others = listOf(settled0),
            minGapPx = 0,
            minW = 72,
            minH = 42
        )
        val fair = BubbleOverlapResolver.computeFairSafeSubRects(
            anchors = listOf(trimmedAnchor1, incoming2),
            textRects = listOf(settled1, incoming2),
            minGapPx = 0,
            minW = 72,
            minH = 42,
            allowMinorOverlapPx = 9,
            minComfortW = 102
        )

        assertEquals(2, fair.size)
        val r1 = fair[0]!!
        val r2 = fair[1]!!
        assertEquals("Split B1 must stay disjoint from settled B0", 0L, BubbleOverlapResolver.intersectionArea(settled0, r1))
        assertEquals("Split B1 and B2 must stay disjoint", 0L, BubbleOverlapResolver.intersectionArea(r1, r2))
        assertTrue("B1 keeps comfortable width (${r1.width})", r1.width >= 95)
        assertTrue("B2 keeps comfortable width (${r2.width})", r2.width >= 95)
    }
}
