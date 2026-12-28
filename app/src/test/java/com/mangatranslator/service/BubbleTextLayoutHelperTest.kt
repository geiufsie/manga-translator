package com.mangatranslator.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BubbleTextLayoutHelperTest {

    @Test
    fun `insertBreakableEllipsisSpaces splits long words before ellipsis but keeps short stems glued`() {
        val longWord = BubbleTextLayoutHelper.insertBreakableEllipsisSpaces("CHUYỆN...")
        assertEquals("CHUYỆN ...", longWord.text)
        assertEquals(listOf(6), longWord.thinSpaceIndices)
        assertEquals(' ', longWord.text[longWord.thinSpaceIndices[0]])

        // Short stem <= 3 chars ("CH...", "À...") must NOT split
        val shortStem = BubbleTextLayoutHelper.insertBreakableEllipsisSpaces("CH...")
        assertEquals("CH...", shortStem.text)
        assertTrue(shortStem.thinSpaceIndices.isEmpty())

        // Unicode ellipsis normalized + multiple long words in one bubble
        val multi = BubbleTextLayoutHelper.insertBreakableEllipsisSpaces("CHUYỆN… KHÔNG… CH...")
        assertEquals("CHUYỆN ... KHÔNG ... CH...", multi.text)
        assertEquals(listOf(6, 16), multi.thinSpaceIndices)
        for (idx in multi.thinSpaceIndices) {
            assertEquals(' ', multi.text[idx])
        }
    }

    @Test
    fun `insertBreakableEllipsisSpaces marks 1px space before hyphenated honorifics without touching standalone dashes`() {
        // Existing space before "-SAN" from TranslationRouter gets 1px span
        val spaced = BubbleTextLayoutHelper.insertBreakableEllipsisSpaces("SHIORI -SAN!")
        assertEquals("SHIORI -SAN!", spaced.text)
        assertEquals(listOf(6), spaced.thinSpaceIndices)
        assertEquals(' ', spaced.text[6])

        // Glued "SAKURA-CHAN" also gets 1px breakable space
        val glued = BubbleTextLayoutHelper.insertBreakableEllipsisSpaces("SAKURA-CHAN")
        assertEquals("SAKURA -CHAN", glued.text)
        assertEquals(listOf(6), glued.thinSpaceIndices)
        assertEquals(' ', glued.text[6])

        // Combined honorific + ellipsis
        val both = BubbleTextLayoutHelper.insertBreakableEllipsisSpaces("SHIORI -SAN...")
        assertEquals("SHIORI -SAN...", both.text)
        assertEquals(listOf(6), both.thinSpaceIndices)

        // Standalone dash "TÔI - BẠN" keeps normal spaces
        val standalone = BubbleTextLayoutHelper.insertBreakableEllipsisSpaces("TÔI - BẠN")
        assertEquals("TÔI - BẠN", standalone.text)
        assertTrue(standalone.thinSpaceIndices.isEmpty())
    }

    @Test
    fun `computeBubblePadding keeps text box inscribed inside tall, square, and wide ovals`() {
        fun assertInsideEllipse(w: Int, h: Int, padX: Int, padY: Int) {
            val xNorm = (w - 2 * padX).toFloat() / w
            val yNorm = (h - 2 * padY).toFloat() / h
            val ellipseEq = xNorm * xNorm + yNorm * yNorm
            assertTrue("Corners ($xNorm, $yNorm) exceed ellipse ($ellipseEq > 1.02) for ${w}x${h}", ellipseEq <= 1.02f)
        }

        // Tall narrow oval: 130x380
        val (padX, padY) = BubbleTextLayoutHelper.computeBubblePadding(130, 380, isOval = true, minPadPx = 12)
        assertInsideEllipse(130, 380, padX, padY)

        // Wide horizontal oval: 400x150
        val (wideX, wideY) = BubbleTextLayoutHelper.computeBubblePadding(400, 150, isOval = true, minPadPx = 12)
        assertInsideEllipse(400, 150, wideX, wideY)

        // Square-ish oval: 200x200
        val (sqOvalX, sqOvalY) = BubbleTextLayoutHelper.computeBubblePadding(200, 200, isOval = true, minPadPx = 12)
        assertInsideEllipse(200, 200, sqOvalX, sqOvalY)

        // Non-oval narrative box keeps minimal padding
        val (sqX, sqY) = BubbleTextLayoutHelper.computeBubblePadding(130, 380, isOval = false, minPadPx = 12)
        assertEquals(12, sqX)
        assertEquals(12, sqY)
    }

    @Test
    fun `computeAutoMaxFontSp does not crush short exclamations in compact bubbles`() {
        // Small bubble availH = 82px at 3.0 density (~27.3dp)
        val cap = BubbleTextLayoutHelper.computeAutoMaxFontSp("HẢ?!", availH = 82, scaledDensity = 3.0f)
        // Old 0.52 rule capped at 14sp; new 0.78 rule allows ~21sp so binary search can fit cleanly
        assertTrue("Expected cap >= 20sp, got $cap", cap >= 20f)
    }

    @Test
    fun `computeNarrowBubbleExpandedWidth widens narrow bubble when font is cramped`() {
        // Narrow vertical bubble 120x380, font crushed to 8sp, widest word needs 140px
        val expanded = BubbleTextLayoutHelper.computeNarrowBubbleExpandedWidth(
            baseW = 120,
            bubbleH = 380,
            maxOverlayW = 1200,
            requiredWordW = 140f,
            padX = 12,
            currentFontSp = 8f
        )
        assertTrue("Expected widened width > 120, got $expanded", expanded > 120)
        assertTrue("Should stay modest (<= 178), got $expanded", expanded <= 178)

        // Already comfortable font (>= 11.5sp) does NOT expand
        val unchanged = BubbleTextLayoutHelper.computeNarrowBubbleExpandedWidth(
            baseW = 120,
            bubbleH = 380,
            maxOverlayW = 1200,
            requiredWordW = 140f,
            padX = 12,
            currentFontSp = 12f
        )
        assertEquals(120, unchanged)

        // Wide bubble does NOT expand
        val wideUnchanged = BubbleTextLayoutHelper.computeNarrowBubbleExpandedWidth(
            baseW = 300,
            bubbleH = 200,
            maxOverlayW = 1200,
            requiredWordW = 320f,
            padX = 24,
            currentFontSp = 8f
        )
        assertEquals(300, wideUnchanged)
    }

    @Test
    fun `computeBubblePadding adapts to thin flat chat boxes without crushing available height`() {
        // Phone chat bar 250x28px at 3x density (minPadPx = 18): old code ate 36px > 28px -> availH = 1px!
        val (padX, padY) = BubbleTextLayoutHelper.computeBubblePadding(250, 28, isOval = false, minPadPx = 18)
        assertEquals(18, padX)
        assertTrue("Expected thin bar padY <= 5px, got $padY", padY <= 5)
        assertTrue("Expected availH >= 18px, got ${28 - padY * 2}", 28 - padY * 2 >= 18)
    }

    @Test
    fun `computeHarmonizedFontCap caps outlier short bubbles smoothly`() {
        // Fewer than 3 bubbles -> no cap
        assertEquals(null, BubbleTextLayoutHelper.computeHarmonizedFontCap(listOf(10f, 18f)))

        // Typical page: median = 11f -> cap = max(11 * 1.35, 13) = 14.85f
        val cap = BubbleTextLayoutHelper.computeHarmonizedFontCap(listOf(9f, 10f, 11f, 12f, 22f))
        assertTrue("Expected cap around 14.85sp, got $cap", cap != null && cap in 14.5f..15.2f)

        // Very dense tiny page: median = 8f -> floor cap at 13f so short bubbles stay readable
        val floorCap = BubbleTextLayoutHelper.computeHarmonizedFontCap(listOf(7f, 8f, 9f))
        assertEquals(13f, floorCap!!, 0.01f)
    }

    @Test
    fun `insertBreakableEllipsisSpaces collapses 6 dots and breaks after leading ellipsis`() {
        val r1 = BubbleTextLayoutHelper.insertBreakableEllipsisSpaces("......NHƯNG MÀ")
        assertEquals("... NHƯNG MÀ", r1.text)
        assertEquals(listOf(3), r1.thinSpaceIndices)

        val r2 = BubbleTextLayoutHelper.insertBreakableEllipsisSpaces("……CHẲNG HIỂU SAO")
        assertEquals("... CHẲNG HIỂU SAO", r2.text)
        assertEquals(listOf(3), r2.thinSpaceIndices)
    }

    @Test
    fun `computeWaistPadX reclaims horizontal room in oval waist and preserves corner padding when tall`() {
        // Vertical narrow oval 106x583 with basePadX=13 (~12.5%)
        val waistShort = BubbleTextLayoutHelper.computeWaistPadX(
            w = 106,
            bubbleH = 583,
            textH = 175, // occupies center ~30% of bubble height
            basePadX = 13,
            minMarginPx = 6
        )
        assertTrue("Short centered text should get tighter waist padding < 13, got $waistShort", waistShort < 13)
        assertTrue("Waist padding must respect minMarginPx >= 6, got $waistShort", waistShort >= 6)

        val waistTall = BubbleTextLayoutHelper.computeWaistPadX(
            w = 106,
            bubbleH = 583,
            textH = 420, // fills ~72% height near curved top/bottom ends
            basePadX = 13,
            minMarginPx = 6
        )
        assertEquals("Tall text near ends must keep full basePadX=13", 13, waistTall)
    }

    @Test
    fun `computeNarrowBubbleExpandedWidth softens cramped fixed-mask narrow oval only below 8_5sp`() {
        // Below 8.5sp with room to grow -> modest conservative widening (up to ~1.24x + padX/2)
        val cramped = BubbleTextLayoutHelper.computeNarrowBubbleExpandedWidth(
            baseW = 106,
            bubbleH = 583,
            maxOverlayW = 400,
            requiredWordW = 105f,
            padX = 10,
            currentFontSp = 7.0f,
            isOvalWithFixedMask = true
        )
        assertTrue("Cramped fixed-mask oval (< 8.5sp) should widen modestly > 106, got $cramped", cramped > 106)
        assertTrue("Fixed-mask oval widening must stay conservative (<= 137), got $cramped", cramped <= 137)

        // At or above 8.5sp -> locked strictly at baseW so text never spills outside oval border
        val comfortable = BubbleTextLayoutHelper.computeNarrowBubbleExpandedWidth(
            baseW = 106,
            bubbleH = 583,
            maxOverlayW = 400,
            requiredWordW = 105f,
            padX = 10,
            currentFontSp = 8.5f,
            isOvalWithFixedMask = true
        )
        assertEquals(106, comfortable)
    }
}
