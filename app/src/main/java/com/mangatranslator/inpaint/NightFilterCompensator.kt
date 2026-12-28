package com.mangatranslator.inpaint

import android.graphics.Bitmap
import android.util.Log

/**
 * Detects and inverts global translucent night-mode / blue-light-filter / screen-dimmer overlays
 * captured by MediaProjection (`p_captured = K + (W - K) * p_orig / 255`).
 *
 * Without compensation, inpaint patches sample already-filtered RGB values and get filtered a
 * second time by the night-mode overlay, leaving dark blotches over bubbles and art.
 */
internal object NightFilterCompensator {
    private const val TAG = "BubbleInpaint"
    private const val SAMPLE_W = 96
    private const val SAMPLE_H = 192
    private const val MIN_CHANNEL_RANGE = 40

    data class FilterParams(
        val kr: Int,
        val kg: Int,
        val kb: Int,
        val wr: Int,
        val wg: Int,
        val wb: Int
    ) {
        fun buildLuts(): Triple<IntArray, IntArray, IntArray> = Triple(
            buildChannelLut(kr, wr),
            buildChannelLut(kg, wg),
            buildChannelLut(kb, wb)
        )

        private fun buildChannelLut(k: Int, w: Int): IntArray {
            val range = (w - k).coerceAtLeast(1)
            return IntArray(256) { c ->
                (((c - k) * 255 + (range ushr 1)) / range).coerceIn(0, 255)
            }
        }
    }

    /** Pure-Kotlin estimator (JVM unit-testable). Returns null when no screen filter is detected. */
    fun estimateFromPixels(argbPixels: IntArray): FilterParams? {
        val n = argbPixels.size
        if (n < 64) return null

        val rHist = IntArray(256)
        val gHist = IntArray(256)
        val bHist = IntArray(256)
        for (px in argbPixels) {
            rHist[(px ushr 16) and 0xFF]++
            gHist[(px ushr 8) and 0xFF]++
            bHist[px and 0xFF]++
        }

        val lowIdx = (n / 100).coerceAtLeast(0)
        val highIdx = (n - 1 - (n / 100)).coerceIn(0, n - 1)

        val kr = histogramRank(rHist, lowIdx)
        val kg = histogramRank(gHist, lowIdx)
        val kb = histogramRank(bHist, lowIdx)
        val wr = histogramRank(rHist, highIdx)
        val wg = histogramRank(gHist, highIdx)
        val wb = histogramRank(bHist, highIdx)

        val minRange = minOf(wr - kr, wg - kg, wb - kb)
        if (minRange < MIN_CHANNEL_RANGE) return null

        val maxK = maxOf(kr, kg, kb)
        val maxW = maxOf(wr, wg, wb)
        val minW = minOf(wr, wg, wb)

        val dimmed = maxW <= 220
        val liftedBlackAndDimmedWhite = maxK >= 20 && maxW <= 245
        val tintedWhite = (maxW - minW) >= 25 && minW <= 220

        return if (dimmed || liftedBlackAndDimmedWhite || tintedWhite) {
            FilterParams(kr, kg, kb, wr, wg, wb)
        } else {
            null
        }
    }

    /** Applies the inverse affine LUT in-place onto [argbPixels]. */
    fun applyLutsInPlace(argbPixels: IntArray, luts: Triple<IntArray, IntArray, IntArray>) {
        val (lutR, lutG, lutB) = luts
        for (i in argbPixels.indices) {
            val px = argbPixels[i]
            val a = px and 0xFF000000.toInt()
            val r = lutR[(px ushr 16) and 0xFF]
            val g = lutG[(px ushr 8) and 0xFF]
            val b = lutB[px and 0xFF]
            argbPixels[i] = a or (r shl 16) or (g shl 8) or b
        }
    }

    /**
     * Returns [src] untouched when no global night/dim filter is detected; otherwise returns a
     * newly allocated compensated `ARGB_8888` copy (caller retains ownership and must recycle).
     */
    fun compensateIfNeeded(src: Bitmap): Bitmap {
        if (src.isRecycled || src.width <= 0 || src.height <= 0) return src
        val sw = minOf(src.width, SAMPLE_W)
        val sh = minOf(src.height, SAMPLE_H)
        val sample = if (sw < src.width || sh < src.height) {
            Bitmap.createScaledBitmap(src, sw, sh, false)
        } else {
            src
        }
        val samplePixels = IntArray(sw * sh)
        try {
            sample.getPixels(samplePixels, 0, sw, 0, 0, sw, sh)
        } finally {
            if (sample !== src && !sample.isRecycled) sample.recycle()
        }

        val params = estimateFromPixels(samplePixels) ?: return src
        val luts = params.buildLuts()
        val w = src.width
        val h = src.height
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val row = IntArray(w)
        for (y in 0 until h) {
            src.getPixels(row, 0, w, 0, y, w, 1)
            applyLutsInPlace(row, luts)
            out.setPixels(row, 0, w, 0, y, w, 1)
        }
        Log.i(
            TAG,
            "NightFilter compensated: K=(${params.kr},${params.kg},${params.kb}) W=(${params.wr},${params.wg},${params.wb})"
        )
        return out
    }

    private fun histogramRank(hist: IntArray, targetIndex: Int): Int {
        var acc = 0
        for (v in 0..255) {
            acc += hist[v]
            if (acc > targetIndex) return v
        }
        return 255
    }
}
