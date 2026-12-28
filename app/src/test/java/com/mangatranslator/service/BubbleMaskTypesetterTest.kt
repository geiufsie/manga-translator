package com.mangatranslator.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BubbleMaskTypesetterTest {

    private fun ovalGrid(rect: IntRect): MaskShapeGrid {
        val w = rect.width
        val h = rect.height
        val mask = BooleanArray(w * h)
        val cx = w * 0.5f
        val cy = h * 0.5f
        val rx = w * 0.5f
        val ry = h * 0.5f
        for (y in 0 until h) {
            val dy = (y + 0.5f - cy) / ry
            for (x in 0 until w) {
                val dx = (x + 0.5f - cx) / rx
                mask[y * w + x] = dx * dx + dy * dy <= 1f
            }
        }
        return MaskShapeGrid(rect, w, h, mask)
    }

    private fun anyLineTouchesMask(
        packed: ShapedPackResult,
        lineH: Float,
        maskGrid: MaskShapeGrid
    ): Boolean {
        val mr = maskGrid.rect
        for (line in packed.lines) {
            val lx0 = packed.boxX + line.xOffset
            val ly0 = packed.boxY + line.yOffset
            val lx1 = lx0 + line.width
            val ly1 = (ly0 + lineH).toInt()
            for (y in ly0.coerceAtLeast(mr.top) until ly1.coerceAtMost(mr.bottom)) {
                val my = (y - mr.top).coerceIn(0, maskGrid.height - 1)
                for (x in lx0.coerceAtLeast(mr.left) until lx1.coerceAtMost(mr.right)) {
                    val mx = (x - mr.left).coerceIn(0, maskGrid.width - 1)
                    if (maskGrid.mask[my * maskGrid.width + mx]) return true
                }
            }
        }
        return false
    }

    @Test
    fun `computeBodyCentroid ignores narrow left speech tail`() {
        // Bubble body occupies x=[20..120], y=[0..100]; thin horizontal tail sticks out at x=[0..20], y=[45..55]
        val w = 120
        val h = 100
        val mask = BooleanArray(w * h)
        for (y in 0 until h) {
            val dy = (y + 0.5f - 50f) / 50f
            for (x in 20 until w) {
                val dx = (x + 0.5f - 70f) / 50f
                if (dx * dx + dy * dy <= 1f) mask[y * w + x] = true
            }
        }
        for (y in 45..55) {
            for (x in 0 until 20) mask[y * w + x] = true
        }
        val grid = MaskShapeGrid(IntRect(100, 200, 220, 300), w, h, mask)
        val (cx, _) = BubbleMaskTypesetter.computeBodyCentroid(grid)
        // Raw bbox center is 160; true body center is ~170 (tail must be stripped!)
        assertTrue("Expected body cx near 170, got $cx", cx in 167f..173f)
    }

    @Test
    fun `corner overlapping neighbor prevents line spill and stays centered in lower belly`() {
        // Main bubble like B5: [700..850, 720..960] (150x240)
        // Corner neighbor like B10 overlapping top-right: [800..880, 660..805]
        val main = ovalGrid(IntRect(700, 720, 850, 960))
        val corner = ovalGrid(IntRect(800, 660, 880, 805))
        val fm = BubbleMaskTypesetter.buildFreeMask(main, listOf(corner), ownErodePx = 3, nbDilatePx = 2)
        assertNotNull(fm)

        val text = "AMI-CHAN MÀ CŨNG GIỐNG NHƯ MẤY ĐỨA ĐÓ THÌ PHẢI LÀM SAO ĐÂY..."
        val brk = BubbleTextLayoutHelper.insertBreakableEllipsisSpaces(text)
        val tokens = BubbleMaskTypesetter.tokenize(brk.text, brk.thinSpaceIndices)
        val fontPx = 15f
        val lineH = fontPx * 1.15f
        val packed = BubbleMaskTypesetter.packTextIntoMask(
            tokens = tokens,
            lineHeightPx = lineH,
            spaceWidthPx = fontPx * 0.30f,
            thinGapPx = 0f,
            strokePadPx = 2,
            fm = fm!!,
            measureWord = { w -> w.length * fontPx * 0.56f }
        )
        assertNotNull("Expected shaped text to fit cleanly inside main bubble", packed)
        assertFalse(
            "No shaped line may spill into neighbor bubble mask",
            anyLineTouchesMask(packed!!, lineH, corner)
        )
        // Overall block center should stay well-centered near main bubble center (775), not pushed far left
        val blockCx = packed.boxX + packed.boxW * 0.5f
        assertTrue("Expected block centered near 775, got $blockCx", blockCx in 758f..792f)
    }

    @Test
    fun `shaped packing fits larger text on tall oval with top-right notch than single rect`() {
        val tall = ovalGrid(IntRect(80, 20, 180, 240)) // 100x220
        val notch = ovalGrid(IntRect(150, 10, 210, 125)) // overlaps top-right corner like B4 x B12
        val fm = BubbleMaskTypesetter.buildFreeMask(tall, listOf(notch), ownErodePx = 2, nbDilatePx = 1)!!

        val text = "CẬU BIẾT LÀ TỚ TỪNG CHƠI BỜI VỚI NHIỀU ĐỨA KHÁC MÀ, ĐÚNG KHÔNG?"
        val brk = BubbleTextLayoutHelper.insertBreakableEllipsisSpaces(text)
        val tokens = BubbleMaskTypesetter.tokenize(brk.text, brk.thinSpaceIndices)

        fun fitsShaped(fpx: Float): Boolean = BubbleMaskTypesetter.packTextIntoMask(
            tokens = tokens,
            lineHeightPx = fpx * 1.15f,
            spaceWidthPx = fpx * 0.30f,
            thinGapPx = 0f,
            strokePadPx = 1,
            fm = fm,
            measureWord = { w -> w.length * fpx * 0.55f }
        ) != null

        var maxShaped = 6
        for (f in 6..24) if (fitsShaped(f.toFloat())) maxShaped = f
        val packed = BubbleMaskTypesetter.packTextIntoMask(
            tokens = tokens,
            lineHeightPx = maxShaped * 1.15f,
            spaceWidthPx = maxShaped * 0.30f,
            thinGapPx = 0f,
            strokePadPx = 1,
            fm = fm,
            measureWord = { w -> w.length * maxShaped * 0.55f }
        )!!
        assertFalse("Zero spill into notch bubble mask", anyLineTouchesMask(packed, maxShaped * 1.15f, notch))

        // Compare against strict single inscribed oval rect (12.5% X, 17% Y padding)
        val rectW = (100 * 0.75f)
        val rectH = (220 * 0.66f)
        var maxRect = 6
        for (f in 6..24) {
            val words = text.split(' ')
            var lines = 1
            var cur = 0f
            var ok = true
            for (w in words) {
                val ww = w.length * f * 0.55f
                if (ww > rectW) { ok = false; break }
                val gap = if (cur > 0f) f * 0.30f else 0f
                if (cur + gap + ww <= rectW) cur += gap + ww
                else { lines++; cur = ww }
            }
            if (ok && lines * f * 1.15f <= rectH) maxRect = f
        }
        assertTrue("Expected shaped ($maxShaped) >= rect ($maxRect)", maxShaped >= maxRect)
    }

    @Test
    fun `tokenize joins thin breakable honorific and ellipsis gaps without inserting wide space`() {
        val brk = BubbleTextLayoutHelper.insertBreakableEllipsisSpaces("AMI-CHAN CHUYỆN... TÔI - BẠN")
        val tokens = BubbleMaskTypesetter.tokenize(brk.text, brk.thinSpaceIndices)
        assertEquals(listOf("AMI", "-CHAN", "CHUYỆN", "...", "TÔI", "-", "BẠN"), tokens.words)
        assertTrue(tokens.thinGapAfter[0])  // AMI | -CHAN
        assertFalse(tokens.thinGapAfter[1]) // -CHAN | CHUYỆN
        assertTrue(tokens.thinGapAfter[2])  // CHUYỆN | ...
        assertFalse(tokens.thinGapAfter[4]) // TÔI | -
        assertFalse(tokens.thinGapAfter[5]) // - | BẠN
    }

    @Test
    fun `buildFreeMask skips near-duplicate enclosing neighbor and rejects oversized single word`() {
        val main = ovalGrid(IntRect(100, 100, 200, 220))
        val dup = ovalGrid(IntRect(98, 98, 202, 222)) // encloses > 85% of main
        val fm = BubbleMaskTypesetter.buildFreeMask(main, listOf(dup), ownErodePx = 2, nbDilatePx = 1)
        assertNotNull("Enclosing duplicate neighbor must not erase own bubble", fm)

        val tooWide = BubbleMaskTypesetter.tokenize("SUPERCALIFRAGILISTICEXPIALIDOCIOUS", emptyList())
        val res = BubbleMaskTypesetter.packTextIntoMask(
            tokens = tooWide,
            lineHeightPx = 18f,
            spaceWidthPx = 5f,
            thinGapPx = 0f,
            strokePadPx = 1,
            fm = fm!!,
            measureWord = { w -> w.length * 10f }
        )
        assertNull("Single word wider than mask must return null for clean fallback", res)
    }
}
