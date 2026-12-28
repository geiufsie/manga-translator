package com.mangatranslator.bubble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PanelMaskUtilsTest {

    private fun makeMask(
        x1: Int,
        y1: Int,
        w: Int,
        h: Int,
        predicate: (x: Int, y: Int) -> Boolean
    ): PanelMaskUtils.PanelMask {
        val bits = BooleanArray(w * h)
        var area = 0
        for (my in 0 until h) {
            for (mx in 0 until w) {
                if (predicate(x1 + mx, y1 + my)) {
                    bits[my * w + mx] = true
                    area++
                }
            }
        }
        return PanelMaskUtils.PanelMask(x1, y1, w, h, bits, area)
    }

    @Test
    fun maskNms_keepsDiagonalPanelsWithIdenticalBoundingBoxes() {
        // Two triangular diagonal panels sharing the EXACT same [0..100, 0..100] bbox
        // Box IoU = 1.0 (box NMS would drop the second panel!), but Mask IoU = 0.0.
        val upperLeft = makeMask(0, 0, 100, 100) { x, y -> x + y < 100 }
        val lowerRight = makeMask(0, 0, 100, 100) { x, y -> x + y > 100 }

        assertEquals(0f, PanelMaskUtils.maskIoU(upperLeft, lowerRight), 1e-5f)

        val c1 = PanelMaskUtils.MaskCandidate(0f, 0f, 400f, 400f, 0.92f, floatArrayOf(), upperLeft)
        val c2 = PanelMaskUtils.MaskCandidate(0f, 0f, 400f, 400f, 0.85f, floatArrayOf(), lowerRight)

        val kept = PanelMaskUtils.maskNms(listOf(c1, c2), iouThreshold = 0.45f) { it.mask }
        assertEquals(2, kept.size)
    }

    @Test
    fun maskNms_suppressesDuplicateMasksAboveThreshold() {
        val m1 = makeMask(10, 10, 80, 80) { _, _ -> true }
        val m2 = makeMask(14, 14, 80, 80) { _, _ -> true } // shifted slightly, high mask IoU

        assertTrue(PanelMaskUtils.maskIoU(m1, m2) > 0.7f)

        val c1 = PanelMaskUtils.MaskCandidate(40f, 40f, 360f, 360f, 0.90f, floatArrayOf(), m1)
        val c2 = PanelMaskUtils.MaskCandidate(56f, 56f, 376f, 376f, 0.75f, floatArrayOf(), m2)

        val kept = PanelMaskUtils.maskNms(listOf(c1, c2), iouThreshold = 0.45f) { it.mask }
        assertEquals(1, kept.size)
        assertEquals(0.90f, kept[0].conf, 1e-5f)
    }

    @Test
    fun filterPanelIndicesByMask_keepsSmallPanelInEmptyCornerOfLShapedPanel() {
        // Large L-shaped panel in [0..100, 0..100]: top strip y<30 or left strip x<30
        val lPanel = makeMask(0, 0, 100, 100) { x, y -> x < 30 || y < 30 }
        // Small panel in bottom-right empty corner [40..90, 40..90]
        // Its bbox is 100% inside L-panel's bbox, but mask overlap is 0%!
        val cornerPanel = makeMask(40, 40, 50, 50) { _, _ -> true }

        val panels = listOf(
            PanelMaskUtils.ProtoRect(0, 0, 100, 100) to lPanel,
            PanelMaskUtils.ProtoRect(40, 40, 90, 90) to cornerPanel
        )

        val kept = PanelMaskUtils.filterPanelIndicesByMask(
            panels = panels,
            bubbleProtoRects = emptyList(),
            subPanelOverlap = 0.40f,
            panelInBubbleOverlap = 0.60f
        )
        assertEquals(listOf(0, 1), kept)
    }

    @Test
    fun filterPanelIndicesByMask_removesTrueSubPanelInsideLargerPanelMask() {
        val bigPanel = makeMask(0, 0, 100, 100) { _, _ -> true }
        val subPanel = makeMask(20, 20, 40, 40) { _, _ -> true }

        val panels = listOf(
            PanelMaskUtils.ProtoRect(0, 0, 100, 100) to bigPanel,
            PanelMaskUtils.ProtoRect(20, 20, 60, 60) to subPanel
        )

        val kept = PanelMaskUtils.filterPanelIndicesByMask(
            panels = panels,
            bubbleProtoRects = emptyList(),
            subPanelOverlap = 0.40f,
            panelInBubbleOverlap = 0.60f
        )
        assertEquals(listOf(0), kept)
    }

    @Test
    fun filterPanelIndicesByMask_usesMaskForPanelInBubbleCheck() {
        // Diagonal panel filling top-left triangle (x + y < 100) in [0..100, 0..100]
        val diagPanel = makeMask(0, 0, 100, 100) { x, y -> x + y < 100 }
        // A bubble covering bottom-right [30..100, 30..100] overlaps bbox heavily,
        // but overlaps only a tiny fraction of diagPanel's actual mask pixels.
        val cornerBubble = PanelMaskUtils.ProtoRect(30, 30, 100, 100)

        // Another false panel fully covered by the bubble's rect
        val fakePanelInBubble = makeMask(40, 40, 30, 30) { _, _ -> true }

        val panels = listOf(
            PanelMaskUtils.ProtoRect(0, 0, 100, 100) to diagPanel,
            PanelMaskUtils.ProtoRect(40, 40, 70, 70) to fakePanelInBubble
        )

        val kept = PanelMaskUtils.filterPanelIndicesByMask(
            panels = panels,
            bubbleProtoRects = listOf(cornerBubble),
            subPanelOverlap = 0.40f,
            panelInBubbleOverlap = 0.60f
        )
        assertEquals(listOf(0), kept)
    }

    @Test
    fun buildMask_computesDotProductThresholdCorrectly() {
        // 2 proto channels on a 4x4 grid, inputSize = 16 (scale = 0.25)
        val protoW = 4
        val protoH = 4
        val protos = FloatArray(2 * protoW * protoH)
        // Channel 0 positive on left half (x < 2), negative on right half
        for (y in 0 until protoH) {
            for (x in 0 until protoW) {
                protos[0 * 16 + y * protoW + x] = if (x < 2) 1f else -1f
                protos[1 * 16 + y * protoW + x] = 0f
            }
        }
        val mask = PanelMaskUtils.buildMask(
            coeffs = floatArrayOf(1f, 0f),
            protos = protos,
            protoH = protoH,
            protoW = protoW,
            inputSize = 16,
            x1 = 0f,
            y1 = 0f,
            x2 = 16f,
            y2 = 16f
        )
        assertNotNull(mask)
        assertEquals(8, mask!!.area) // 2 columns * 4 rows
    }
}
