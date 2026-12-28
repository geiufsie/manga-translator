package com.mangatranslator.ocr

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class HayaiOcrEngineTest {

    @Test
    fun selectPatchTier_respectsEdgeDensityAndArea() {
        // Short clean / colorful SFX sparse crops drop safely to 128
        assertEquals(128, HayaiOcrEngine.selectPatchTier(area = 25_752, edgeFrac = 0.04))
        assertEquals(128, HayaiOcrEngine.selectPatchTier(area = 22_176, edgeFrac = 0.035))

        // Tiny dense kanji inside compact crop preserves 256 instead of starving strokes
        assertEquals(256, HayaiOcrEngine.selectPatchTier(area = 23_896, edgeFrac = 0.173))

        // Standard dense multi-line dialogue stays at 192
        assertEquals(192, HayaiOcrEngine.selectPatchTier(area = 62_244, edgeFrac = 0.115))

        // Heavy halftone / noisy background uses 256
        assertEquals(256, HayaiOcrEngine.selectPatchTier(area = 62_244, edgeFrac = 0.198))

        // Very large crops cap at 256
        assertEquals(256, HayaiOcrEngine.selectPatchTier(area = 120_000, edgeFrac = 0.05))
    }

    @Test
    fun naflexTargetSize_boundsPatchesAndAlignsPatchMultiple() {
        val patchSize = 16
        val minPatches = 128
        val maxPatches = 192
        val dims = HayaiOcrEngine.naflexTargetSize(
            height = 342,
            width = 182,
            maxPatches = maxPatches,
            patchSize = patchSize,
            minPatches = minPatches,
            maxScale = 4.0
        )
        val th = dims[0]
        val tw = dims[1]
        val nh = dims[2]
        val nw = dims[3]

        assertEquals(0, th % patchSize)
        assertEquals(0, tw % patchSize)
        assertEquals(th, nh * patchSize)
        assertEquals(tw, nw * patchSize)
        assertTrue(nh * nw in 1..maxPatches)
        assertTrue(nh * nw >= 160)
    }

    @Test
    fun hasConsecutiveFourGramRepeat_detectsLoopOnlyWhenRepeated() {
        assertFalse(HayaiOcrEngine.hasConsecutiveFourGramRepeat(listOf(10, 20, 30, 40, 10, 20, 30)))
        assertTrue(HayaiOcrEngine.hasConsecutiveFourGramRepeat(listOf(5, 10, 20, 30, 40, 10, 20, 30, 40)))
        assertFalse(HayaiOcrEngine.hasConsecutiveFourGramRepeat(listOf(10, 20, 30, 40, 10, 20, 30, 99)))
    }

    @Test
    fun parseNpyFloatArray_readsLittleEndianFloat32Matrix() {
        val headerStr = "{'descr': '<f4', 'fortran_order': False, 'shape': (2, 2), }          \n"
        val headerBytes = headerStr.toByteArray(Charsets.US_ASCII)
        val payload = ByteBuffer.allocate(10 + headerBytes.size + 16).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(0x93.toByte())
            put('N'.code.toByte())
            put('U'.code.toByte())
            put('M'.code.toByte())
            put('P'.code.toByte())
            put('Y'.code.toByte())
            put(1.toByte()) // major
            put(0.toByte()) // minor
            putShort(headerBytes.size.toShort())
            put(headerBytes)
            putFloat(1.25f)
            putFloat(-2.5f)
            putFloat(3.75f)
            putFloat(4.0f)
        }.array()

        val (floats, shape) = HayaiOcrEngine.parseNpyFloatArray(payload)
        assertArrayEquals(intArrayOf(2, 2), shape)
        assertArrayEquals(floatArrayOf(1.25f, -2.5f, 3.75f, 4.0f), floats, 1e-6f)
    }

    @Test
    fun isPlausibleOutsideTextRect_filtersPanelBordersKeepsRealText() {
        // Real panel-border garbage observed in logcat
        assertFalse(HayaiOcrEngine.isPlausibleOutsideTextRect(13, 472))
        assertFalse(HayaiOcrEngine.isPlausibleOutsideTextRect(11, 338))
        assertFalse(HayaiOcrEngine.isPlausibleOutsideTextRect(10, 420))
        assertFalse(HayaiOcrEngine.isPlausibleOutsideTextRect(2, 431))
        assertFalse(HayaiOcrEngine.isPlausibleOutsideTextRect(18, 350)) // aspect > 14

        // Real outside-bubble manga text crops
        assertTrue(HayaiOcrEngine.isPlausibleOutsideTextRect(28, 120))
        assertTrue(HayaiOcrEngine.isPlausibleOutsideTextRect(80, 40))
        assertTrue(HayaiOcrEngine.isPlausibleOutsideTextRect(45, 180))
    }

    @Test
    fun compactAxis1FloatArray_slicesBatchDimensionAccurately() {
        // Shape [layers=2, curB=3, inner=2]
        val src = floatArrayOf(
            // layer 0: batch 0, 1, 2
            1f, 2f,   3f, 4f,   5f, 6f,
            // layer 1: batch 0, 1, 2
            10f, 20f, 30f, 40f, 50f, 60f
        )
        val compacted = HayaiOcrEngine.compactAxis1FloatArray(
            src = java.nio.FloatBuffer.wrap(src),
            layers = 2,
            curB = 3,
            innerStride = 2,
            keepSlots = intArrayOf(0, 2)
        )
        val expected = floatArrayOf(
            1f, 2f,   5f, 6f,
            10f, 20f, 50f, 60f
        )
        assertArrayEquals(expected, compacted, 1e-6f)
    }

    @Test
    fun selectPatchTier_mediumCleanBubbleUses128() {
        assertEquals(128, HayaiOcrEngine.selectPatchTier(area = 45_000, edgeFrac = 0.06))
        assertEquals(192, HayaiOcrEngine.selectPatchTier(area = 45_000, edgeFrac = 0.12))
    }

    @Test
    fun defaultBatchSize_matchesOptimalEight() {
        assertEquals(8, HayaiOcrEngine.DEFAULT_BATCH_SIZE)
    }
}
