package com.mangatranslator.service

import com.mangatranslator.ocr.SourceLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VnLayoutHelperTest {

    @Test
    fun `isWideHorizontalBox identifies landscape VN banners vs square or vertical manga bubbles`() {
        // Landscape VN dialogue box: 2200x200 (11:1)
        assertTrue(VnLayoutHelper.isWideHorizontalBox(2200, 200))
        // Portrait VN dialogue box: 1100x260 (4.2:1)
        assertTrue(VnLayoutHelper.isWideHorizontalBox(1100, 260))
        // Typical vertical/oval manga bubble: 180x320 or 300x250
        assertFalse(VnLayoutHelper.isWideHorizontalBox(180, 320))
        assertFalse(VnLayoutHelper.isWideHorizontalBox(300, 250))
        assertFalse(VnLayoutHelper.isWideHorizontalBox(0, 100))
    }

    @Test
    fun `computeDetInputSize preserves vertical resolution on wide landscape VN boxes`() {
        // 2400x160 (15:1) previously crushed to 960x64 (lines < 3px -> OCR_EMPTY).
        // Now rh is protected while keeping rw <= 1600 and multiples of 32.
        val (rw, rh) = VnLayoutHelper.computeDetInputSize(2400, 160, allowUpscale = true)
        assertTrue("Expected rw <= 1600, got $rw", rw <= 1600)
        assertTrue("Expected rh >= 96 to prevent DBNet bh<3 drop, got $rh", rh >= 96)
        assertEquals(0, rw % 32)
        assertEquals(0, rh % 32)

        // 1800x200 (9:1) keeps full rh >= 160
        val (rw2, rh2) = VnLayoutHelper.computeDetInputSize(1800, 200, allowUpscale = true)
        assertTrue("Expected rh2 >= 160, got $rh2", rh2 >= 160)
        assertTrue("Expected rw2 <= 1600, got $rw2", rw2 <= 1600)

        // Standard square bubble keeps existing behavior
        val (sw, sh) = VnLayoutHelper.computeDetInputSize(400, 400, allowUpscale = true)
        assertEquals(416, sw)
        assertEquals(416, sh)
    }

    @Test
    fun `mapRegionsAcrossOrientation maps Portrait to Landscape and preserves 180-degree flips`() {
        // Portrait 1220x2712 -> Landscape 2712x1220
        val portBox = listOf(VnLayoutHelper.VnRect(61, 1952, 1159, 2522))
        val landMapped = VnLayoutHelper.mapRegionsAcrossOrientation(portBox, 1220, 2712, 2712, 1220, minSizePx = 100)
        assertEquals(1, landMapped.size)
        val lr = landMapped[0]
        assertTrue(lr.left in 0 until 2712)
        assertTrue(lr.right in (lr.left + 100)..2712)
        assertTrue(lr.top in 0 until 1220)
        assertTrue(lr.bottom in (lr.top + 100)..1220)

        // 180-degree Landscape Left <-> Landscape Right (same dimensions 2712x1220) MUST NOT rescale!
        val landBox = listOf(VnLayoutHelper.VnRect(200, 820, 2500, 1140))
        val flipped = VnLayoutHelper.mapRegionsAcrossOrientation(landBox, 2712, 1220, 2712, 1220, minSizePx = 100)
        assertEquals(landBox, flipped)
    }

    @Test
    fun `clampRectToScreen keeps legacy out-of-bounds landscape rects safe in portrait`() {
        val offscreen = VnLayoutHelper.VnRect(200, 850, 2500, 1150)
        val clamped = VnLayoutHelper.clampRectToScreen(offscreen, screenW = 1220, screenH = 2712, minSizePx = 100)
        assertEquals(0, clamped.left)
        assertEquals(1220, clamped.right)
        assertTrue(clamped.height >= 100)
    }

    @Test
    fun `computeSetupToolbarY dodges active VN region in short landscape screen`() {
        // Landscape height = 1220, toolbarH = 120, safeTop = 40, safeBot = 40, margin = 30
        // Bottom VN box (typical dialogue box): toolbar must move to top
        val yWhenBoxAtBottom = VnLayoutHelper.computeSetupToolbarY(
            viewH = 1220f, safeTop = 40f, safeBot = 40f, toolbarH = 120f,
            activeTop = 820f, activeBot = 1140f, marginPx = 30f
        )
        assertEquals(70f, yWhenBoxAtBottom, 1f)

        // Top VN box (speaker / narration at top): toolbar must stay at bottom
        val yWhenBoxAtTop = VnLayoutHelper.computeSetupToolbarY(
            viewH = 1220f, safeTop = 40f, safeBot = 40f, toolbarH = 120f,
            activeTop = 60f, activeBot = 300f, marginPx = 30f
        )
        assertEquals(1030f, yWhenBoxAtTop, 1f)
    }

    @Test
    fun `hasUnderlyingSceneChanged ignores static noise and triggers on dialogue change`() {
        val base = IntArray(288) { 28 }
        // Tiny 1-level jitter (e.g. GPU compression) must NOT trigger flicker
        val staticJitter = IntArray(288) { idx -> if (idx % 3 == 0) 29 else 28 }
        assertFalse(VnLayoutHelper.hasUnderlyingSceneChanged(base, staticJitter))

        // New text appearing underneath ~88% alpha shifts 10% of cells by >= 6 luma levels
        val nextDialogue = base.copyOf()
        for (i in 0 until 30) nextDialogue[i] = 36
        assertTrue(VnLayoutHelper.hasUnderlyingSceneChanged(base, nextDialogue))

        // First frame (null previous) always triggers
        assertTrue(VnLayoutHelper.hasUnderlyingSceneChanged(null, base))
    }

    @Test
    fun `normalizeVnOcrText joins multiline OCR cleanly and adds THOAI tag`() {
        assertEquals(
            "[THOẠI] 待って、まだ心の準備ができてない…",
            VnLayoutHelper.normalizeVnOcrText("待って、まだ心の\n準備ができてない…", SourceLanguage.JAPANESE)
        )
        assertEquals(
            "[THOẠI] Wait, I'm not ready for something like that!",
            VnLayoutHelper.normalizeVnOcrText("Wait, I'm not ready for some-\nthing like that!", SourceLanguage.ENGLISH)
        )
        assertEquals(
            "[THOẠI] 别这样，我还没准备好",
            VnLayoutHelper.normalizeVnOcrText("别这样，\n我还没准备好", SourceLanguage.CHINESE)
        )
        assertEquals("", VnLayoutHelper.normalizeVnOcrText("   \n  ", SourceLanguage.JAPANESE))
    }

    @Test
    fun `commitRealtimeTranslations preserves previous OCR on failure so next tick retries`() {
        val committedOcr = mutableMapOf(0 to "[THOẠI] 古いセリフ")
        val committedTrans = mutableMapOf(0 to "Lời thoại cũ")
        val candidates = mapOf(0 to "[THOẠI] 新しいセリフ", 1 to "[THOẠI] 優子")

        // Region 0 fails to translate (blank), region 1 succeeds
        val failed = VnLayoutHelper.commitRealtimeTranslations(
            activeIndices = listOf(0, 1),
            candidateOcrTexts = candidates,
            translated = listOf("", "Yuko"),
            committedOcrTexts = committedOcr,
            committedTranslations = committedTrans
        )

        assertEquals(setOf(0), failed)
        assertEquals("[THOẠI] 古いセリフ", committedOcr[0])
        assertEquals("Lời thoại cũ", committedTrans[0])
        assertEquals("[THOẠI] 優子", committedOcr[1])
        assertEquals("Yuko", committedTrans[1])

        // Next tick retries region 0 and succeeds
        val failedRetry = VnLayoutHelper.commitRealtimeTranslations(
            activeIndices = listOf(0, 1),
            candidateOcrTexts = candidates,
            translated = listOf("Lời thoại mới", "Yuko"),
            committedOcrTexts = committedOcr,
            committedTranslations = committedTrans
        )
        assertTrue(failedRetry.isEmpty())
        assertEquals("[THOẠI] 新しいセリフ", committedOcr[0])
        assertEquals("Lời thoại mới", committedTrans[0])
    }
}
