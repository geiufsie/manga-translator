package com.mangatranslator.inpaint

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure-Kotlin mask morphology, flat-white background classification, white-halo expansion,
 * feathering, and 512x512 ROI clustering. Kept free of Android framework types for JVM unit tests.
 */
object InpaintMaskOps {

    /** Toggles dispatch to C++ NDK (`libinpaint_native.so`). Defaults to true when loaded. */
    @Volatile
    var useNative: Boolean = true

    data class FlatBackgroundResult(
        val isFlat: Boolean,
        val medianRgb: Int,
        val medianLuma: Float,
        val flatFrac: Float,
        val ringFlatFrac: Float,
        val hasBackgroundSample: Boolean = true
    ) {
        val isDarkBackground: Boolean get() = hasBackgroundSample && medianLuma < 100f
    }

    data class SmoothBackgroundResult(
        val isSmooth: Boolean,
        val edgeFrac: Float,
        val strongEdgeFrac: Float,
        val highFreqFrac: Float,
        val sampleCount: Int
    )

    /**
     * Conservative smoothness classifier for the 3-tier hybrid inpainting router (`FLAT -> TELEA -> HAYAI`).
     *
     * Measures **per-channel** `max(|ΔR|, |ΔG|, |ΔB|)` strictly on clean non-text interior pixels
     * (excluding [textMask] and outer bubble border via adaptive erosion) so:
     *  - Smooth continuous gradients and dark vignette/glow bubbles (#1, #5, #7) -> **TELEA**
     *    (~20ms, matches Hayai quality).
     *  - Screentones, speedlines/hatching, sharp color art boundaries, ruled/textured caption boxes,
     *    and floating text over panel art (#2, #3, #4, #6, and detailed manga title art) -> **HAYAI**
     *    (AI synthesis preserves strokes, ruled lines, and textures).
     */
    fun classifySmoothBackground(
        argbPixels: IntArray,
        bubbleMask: BooleanArray,
        textMask: BooleanArray,
        w: Int,
        h: Int,
        edgeThreshold: Int = 20,
        strongEdgeThreshold: Int = 45,
        highFreqThreshold: Int = 10,
        maxEdgeFrac: Float = 0.02f,
        maxStrongEdgeFrac: Float = 0.004f,
        maxHighFreqFrac: Float = 0.025f
    ): SmoothBackgroundResult {
        val size = w * h
        if (w < 6 || h < 6 || argbPixels.size < size || bubbleMask.size < size || textMask.size < size) {
            return SmoothBackgroundResult(false, 1f, 1f, 1f, 0)
        }

        // Erode inward to avoid the bubble border outline, matching classifyFlatBackground
        var innerMask = bubbleMask
        for (rad in 5 downTo 1) {
            val eroded = erodeDisk(bubbleMask, w, h, rad)
            var count = 0
            for (i in 0 until size) {
                if (eroded[i] && !textMask[i]) count++
            }
            if (count >= 30) {
                innerMask = eroded
                break
            }
        }

        var sampleCount = 0
        var edgePairs = 0
        var edgeHits = 0
        var strongEdgeHits = 0
        var hfCount = 0
        var hfHits = 0

        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val idx = row + x
                if (!innerMask[idx] || textMask[idx]) continue
                sampleCount++

                val p = argbPixels[idx]
                val pr = (p ushr 16) and 0xFF
                val pg = (p ushr 8) and 0xFF
                val pb = p and 0xFF

                // Check horizontal neighbor (x+1, y)
                val ri = idx + 1
                if (innerMask[ri] && !textMask[ri]) {
                    val q = argbPixels[ri]
                    val dr = abs(pr - ((q ushr 16) and 0xFF))
                    val dg = abs(pg - ((q ushr 8) and 0xFF))
                    val db = abs(pb - (q and 0xFF))
                    val dMax = max(dr, max(dg, db))
                    edgePairs++
                    if (dMax > edgeThreshold) edgeHits++
                    if (dMax > strongEdgeThreshold) strongEdgeHits++
                }

                // Check vertical neighbor (x, y+1)
                val di = idx + w
                if (innerMask[di] && !textMask[di]) {
                    val q = argbPixels[di]
                    val dr = abs(pr - ((q ushr 16) and 0xFF))
                    val dg = abs(pg - ((q ushr 8) and 0xFF))
                    val db = abs(pb - (q and 0xFF))
                    val dMax = max(dr, max(dg, db))
                    edgePairs++
                    if (dMax > edgeThreshold) edgeHits++
                    if (dMax > strongEdgeThreshold) strongEdgeHits++
                }

                // 4-neighbor Laplacian / deviation from local average (catches halftone dots & fine hatching)
                val li = idx - 1
                val ui = idx - w
                if (innerMask[li] && !textMask[li] &&
                    innerMask[ri] && !textMask[ri] &&
                    innerMask[ui] && !textMask[ui] &&
                    innerMask[di] && !textMask[di]
                ) {
                    val ql = argbPixels[li]
                    val qr = argbPixels[ri]
                    val qu = argbPixels[ui]
                    val qd = argbPixels[di]
                    val avgR = (((ql ushr 16) and 0xFF) + ((qr ushr 16) and 0xFF) + ((qu ushr 16) and 0xFF) + ((qd ushr 16) and 0xFF)) ushr 2
                    val avgG = (((ql ushr 8) and 0xFF) + ((qr ushr 8) and 0xFF) + ((qu ushr 8) and 0xFF) + ((qd ushr 8) and 0xFF)) ushr 2
                    val avgB = ((ql and 0xFF) + (qr and 0xFF) + (qu and 0xFF) + (qd and 0xFF)) ushr 2
                    val dev = max(abs(pr - avgR), max(abs(pg - avgG), abs(pb - avgB)))
                    hfCount++
                    if (dev > highFreqThreshold) hfHits++
                }
            }
        }

        if (sampleCount < 30 || edgePairs < 20) {
            return SmoothBackgroundResult(false, 1f, 1f, 1f, sampleCount)
        }
        val edgeFrac = edgeHits.toFloat() / edgePairs.toFloat()
        val strongEdgeFrac = strongEdgeHits.toFloat() / edgePairs.toFloat()
        val highFreqFrac = if (hfCount >= 20) hfHits.toFloat() / hfCount.toFloat() else 0f
        val isSmooth = edgeFrac <= maxEdgeFrac &&
            strongEdgeFrac <= maxStrongEdgeFrac &&
            highFreqFrac <= maxHighFreqFrac

        return SmoothBackgroundResult(isSmooth, edgeFrac, strongEdgeFrac, highFreqFrac, sampleCount)
    }

    data class RoiBox(
        val x0: Int,
        val y0: Int,
        val x1: Int,
        val y1: Int
    ) {
        val width: Int get() = (x1 - x0).coerceAtLeast(0)
        val height: Int get() = (y1 - y0).coerceAtLeast(0)
    }

    data class RoiCluster(
        val box: RoiBox,
        val componentIds: IntArray
    )

    data class RoiClusteringResult(
        val labels: IntArray,
        val clusters: List<RoiCluster>
    )

    /**
     * Separable square (Chebyshev) dilation expanding every true pixel by [radius] px in all directions.
     * Runs in O(w * h) regardless of radius using sliding counts.
     */
    fun dilateSquare(mask: BooleanArray, w: Int, h: Int, radius: Int): BooleanArray {
        if (radius <= 0 || w <= 0 || h <= 0) return mask.copyOf()
        if (useNative && InpaintNative.isAvailable && mask.size >= w * h) {
            return InpaintNative.nativeDilateSquare(mask, w, h, radius)
        }
        return dilateSquareKotlin(mask, w, h, radius)
    }

    internal fun dilateSquareKotlin(mask: BooleanArray, w: Int, h: Int, radius: Int): BooleanArray {
        if (radius <= 0 || w <= 0 || h <= 0) return mask.copyOf()
        val tmp = BooleanArray(w * h)
        // Horizontal sliding count
        for (y in 0 until h) {
            val row = y * w
            var count = 0
            val initEnd = min(w - 1, radius)
            for (x in 0..initEnd) {
                if (mask[row + x]) count++
            }
            for (x in 0 until w) {
                tmp[row + x] = count > 0
                val addX = x + radius + 1
                if (addX < w && mask[row + addX]) count++
                val remX = x - radius
                if (remX >= 0 && mask[row + remX]) count--
            }
        }
        val out = BooleanArray(w * h)
        // Vertical sliding count
        for (x in 0 until w) {
            var count = 0
            val initEnd = min(h - 1, radius)
            for (y in 0..initEnd) {
                if (tmp[y * w + x]) count++
            }
            for (y in 0 until h) {
                out[y * w + x] = count > 0
                val addY = y + radius + 1
                if (addY < h && tmp[addY * w + x]) count++
                val remY = y - radius
                if (remY >= 0 && tmp[remY * w + x]) count--
            }
        }
        return out
    }

    /**
     * Separable square (Chebyshev) erosion shrinking every true region by [radius] px in all directions
     * (pixels outside image bounds are treated as false). Runs in O(w * h) regardless of radius.
     */
    fun erodeSquare(mask: BooleanArray, w: Int, h: Int, radius: Int): BooleanArray {
        if (radius <= 0 || w <= 0 || h <= 0) return mask.copyOf()
        if (useNative && InpaintNative.isAvailable && mask.size >= w * h) {
            return InpaintNative.nativeErodeSquare(mask, w, h, radius)
        }
        return erodeSquareKotlin(mask, w, h, radius)
    }

    internal fun erodeSquareKotlin(mask: BooleanArray, w: Int, h: Int, radius: Int): BooleanArray {
        if (radius <= 0 || w <= 0 || h <= 0) return mask.copyOf()
        val fullSpan = 2 * radius + 1
        if (w < fullSpan || h < fullSpan) return BooleanArray(w * h)
        val tmp = BooleanArray(w * h)
        // Horizontal sliding count of true pixels; pixel survives iff entire [x-r .. x+r] is in-bounds and true
        for (y in 0 until h) {
            val row = y * w
            var count = 0
            for (x in 0 until fullSpan) {
                if (mask[row + x]) count++
            }
            for (x in radius until w - radius) {
                tmp[row + x] = (count == fullSpan)
                val addX = x + radius + 1
                if (addX < w) {
                    if (mask[row + addX]) count++
                    if (mask[row + x - radius]) count--
                }
            }
        }
        val out = BooleanArray(w * h)
        // Vertical sliding count
        for (x in radius until w - radius) {
            var count = 0
            for (y in 0 until fullSpan) {
                if (tmp[y * w + x]) count++
            }
            for (y in radius until h - radius) {
                out[y * w + x] = (count == fullSpan)
                val addY = y + radius + 1
                if (addY < h) {
                    if (tmp[addY * w + x]) count++
                    if (tmp[(y - radius) * w + x]) count--
                }
            }
        }
        return out
    }

    /**
     * Geodesic (barrier-aware) 8-connected dilation expanding [seedMask] outward by up to [radius] px
     * without entering or crossing any pixel where [barrierMask] is true.
     */
    fun dilateWithBarrier(
        seedMask: BooleanArray,
        barrierMask: BooleanArray?,
        w: Int,
        h: Int,
        radius: Int
    ): BooleanArray {
        val size = w * h
        if (size <= 0) return BooleanArray(0)
        if (useNative && InpaintNative.isAvailable && seedMask.size >= size &&
            (barrierMask == null || barrierMask.size >= size)
        ) {
            return InpaintNative.nativeDilateWithBarrier(seedMask, barrierMask, w, h, radius)
        }
        return dilateWithBarrierKotlin(seedMask, barrierMask, w, h, radius)
    }

    internal fun dilateWithBarrierKotlin(
        seedMask: BooleanArray,
        barrierMask: BooleanArray?,
        w: Int,
        h: Int,
        radius: Int
    ): BooleanArray {
        val size = w * h
        if (size <= 0) return BooleanArray(0)
        if (barrierMask == null) return dilateSquare(seedMask, w, h, radius)
        if (radius <= 0) {
            return BooleanArray(size) { i -> seedMask[i] && !barrierMask[i] }
        }
        val dist = IntArray(size) { -1 }
        val queue = IntArray(size)
        var head = 0
        var tail = 0
        for (i in 0 until size) {
            if (seedMask[i] && !barrierMask[i]) {
                dist[i] = 0
                queue[tail++] = i
            }
        }
        while (head < tail) {
            val cur = queue[head++]
            val d = dist[cur]
            if (d >= radius) continue
            val nd = d + 1
            val cy = cur / w
            val cx = cur - cy * w
            val yLo = max(0, cy - 1)
            val yHi = min(h - 1, cy + 1)
            val xLo = max(0, cx - 1)
            val xHi = min(w - 1, cx + 1)
            for (ny in yLo..yHi) {
                val nRow = ny * w
                for (nx in xLo..xHi) {
                    val nIdx = nRow + nx
                    if (dist[nIdx] == -1 && !barrierMask[nIdx]) {
                        dist[nIdx] = nd
                        queue[tail++] = nIdx
                    }
                }
            }
        }
        return BooleanArray(size) { i -> dist[i] >= 0 }
    }

    /**
     * Detects actual bubble-border ink and exterior contrasting art lying inside the outer boundary
     * band of [bubbleMask] (or along the crop perimeter) so dilation and white-halo expansion stop
     * cleanly at the real bubble outline instead of eating into it or bleeding outside.
     *
     * Three-stage design:
     *  1. Connected components of contrasting non-text pixels (`isInk && borderBand && !rawTextMask`):
     *     excluding [rawTextMask] guarantees an interior character touching the border never merges
     *     into the border component and stays erasable.
     *  2. Outer-rim sealing: flood-fills from confirmed border components through `isInk && outerRim`
     *     (narrow 3–6px rim around `!bubbleMask`/crop edge) to bridge occasional TextSegmenter false
     *     positives sitting directly on the outline without stepping inward onto interior text.
     *  3. 1px soft anti-aliased fringe around confirmed border where [rawTextMask] is false.
     */
    fun detectBorderInkMask(
        argbPixels: IntArray,
        bubbleMask: BooleanArray,
        rawTextMask: BooleanArray,
        w: Int,
        h: Int
    ): BooleanArray {
        val size = w * h
        if (w < 8 || h < 8 || argbPixels.size < size || bubbleMask.size < size || rawTextMask.size < size) {
            return BooleanArray(size)
        }

        // Estimate interior background luma from non-text pixels inside bubbleMask
        val luma = IntArray(size) { i -> pixelLuma(argbPixels[i]) }
        val innerSample = erodeSquare(bubbleMask, w, h, 3)
        val hist = IntArray(256)
        var sampleCount = 0
        for (i in 0 until size) {
            if (innerSample[i] && !rawTextMask[i]) {
                hist[luma[i]]++
                sampleCount++
            }
        }
        if (sampleCount < 20) {
            hist.fill(0)
            sampleCount = 0
            for (i in 0 until size) {
                if (bubbleMask[i] && !rawTextMask[i]) {
                    hist[luma[i]]++
                    sampleCount++
                }
            }
        }
        if (sampleCount < 10) return BooleanArray(size)

        val bgLuma = histogramMedian(hist, sampleCount)
        val isDarkBg = bgLuma < 100
        val delta = if (!isDarkBg) {
            (bgLuma * 0.22f).roundToInt().coerceIn(28, 48)
        } else {
            ((255 - bgLuma) * 0.22f).roundToInt().coerceIn(28, 48)
        }
        val fringeDelta = max(14, delta / 2)

        val isInk = BooleanArray(size)
        val isSoftInk = BooleanArray(size)
        if (!isDarkBg) {
            val inkThresh = (bgLuma - delta).coerceAtLeast(0)
            val softThresh = (bgLuma - fringeDelta).coerceAtLeast(0)
            for (i in 0 until size) {
                val lv = luma[i]
                if (lv <= softThresh) {
                    isSoftInk[i] = true
                    if (lv <= inkThresh) isInk[i] = true
                }
            }
        } else {
            val inkThresh = (bgLuma + delta).coerceAtMost(255)
            val softThresh = (bgLuma + fringeDelta).coerceAtMost(255)
            for (i in 0 until size) {
                val lv = luma[i]
                if (lv >= softThresh) {
                    isSoftInk[i] = true
                    if (lv >= inkThresh) isInk[i] = true
                }
            }
        }

        // Outer boundary band around !bubbleMask and crop edges (adapts to bubble size, O(w * h))
        val minDim = min(w, h)
        val bandDepth = (minDim * 0.16f).roundToInt().coerceIn(5, 16)
        var safeCore = erodeSquare(bubbleMask, w, h, bandDepth)
        if (!safeCore.any { it }) {
            safeCore = erodeSquare(bubbleMask, w, h, max(2, bandDepth / 2))
        }

        // Stage 1: Connected components of contrasting non-text ink in the boundary band
        val cand = BooleanArray(size) { i -> isInk[i] && !safeCore[i] && !rawTextMask[i] }
        val visited = BooleanArray(size)
        val borderMask = BooleanArray(size)
        val queue = IntArray(size)
        val compBuf = IntArray(size)
        val minSpanThr = max(14, (minDim * 0.30f).roundToInt())

        for (start in 0 until size) {
            if (!cand[start] || visited[start]) continue
            var head = 0
            var tail = 0
            var compLen = 0
            queue[tail++] = start
            visited[start] = true

            var minX = start % w
            var maxX = minX
            var minY = start / w
            var maxY = minY
            var touchesExt = false

            while (head < tail) {
                val cur = queue[head++]
                compBuf[compLen++] = cur
                val cy = cur / w
                val cx = cur - cy * w
                if (cx < minX) minX = cx
                if (cx > maxX) maxX = cx
                if (cy < minY) minY = cy
                if (cy > maxY) maxY = cy
                if (!bubbleMask[cur] || cx == 0 || cx == w - 1 || cy == 0 || cy == h - 1) {
                    touchesExt = true
                }
                val yLo = max(0, cy - 1)
                val yHi = min(h - 1, cy + 1)
                val xLo = max(0, cx - 1)
                val xHi = min(w - 1, cx + 1)
                for (ny in yLo..yHi) {
                    val nRow = ny * w
                    for (nx in xLo..xHi) {
                        val nIdx = nRow + nx
                        if (cand[nIdx] && !visited[nIdx]) {
                            visited[nIdx] = true
                            queue[tail++] = nIdx
                        }
                    }
                }
            }

            if (compLen < 6) continue
            val maxSpan = max(maxX - minX + 1, maxY - minY + 1)
            if (touchesExt || maxSpan >= minSpanThr) {
                for (k in 0 until compLen) {
                    borderMask[compBuf[k]] = true
                }
            }
        }

        // Stage 2: Seal TextSegmenter false-positive gaps directly on the outer rim of the border
        val rimDepth = (minDim * 0.08f).roundToInt().coerceIn(3, 6)
        val innerFromRim = erodeSquare(bubbleMask, w, h, rimDepth)
        var head = 0
        var tail = 0
        for (i in 0 until size) {
            if (borderMask[i]) queue[tail++] = i
        }
        if (tail == 0) return borderMask

        while (head < tail) {
            val cur = queue[head++]
            val cy = cur / w
            val cx = cur - cy * w
            val yLo = max(0, cy - 1)
            val yHi = min(h - 1, cy + 1)
            val xLo = max(0, cx - 1)
            val xHi = min(w - 1, cx + 1)
            for (ny in yLo..yHi) {
                val nRow = ny * w
                for (nx in xLo..xHi) {
                    val nIdx = nRow + nx
                    if (!borderMask[nIdx] && isInk[nIdx] && !innerFromRim[nIdx]) {
                        borderMask[nIdx] = true
                        queue[tail++] = nIdx
                    }
                }
            }
        }

        // Stage 3: Protect 1px anti-aliased fringe clinging to the confirmed border where rawTextMask is false
        val dilated1 = dilateSquare(borderMask, w, h, 1)
        for (i in 0 until size) {
            if (!borderMask[i] && dilated1[i] && !rawTextMask[i] && isSoftInk[i]) {
                borderMask[i] = true
            }
        }
        return borderMask
    }

    private val FEATHER_LUT = FloatArray(10) { sum -> min(1f, (sum / 9f) * 1.5f) }
    private val DISK_OFFSET_CACHE = Array<IntArray?>(17) { null }

    /** Disk erosion with radius [radius] (pixels outside image bounds are treated as false). */
    fun erodeDisk(mask: BooleanArray, w: Int, h: Int, radius: Int): BooleanArray {
        if (radius <= 0 || w <= 0 || h <= 0) return mask.copyOf()
        val offsets = diskOffsets(radius)
        val out = BooleanArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            val interiorY = y >= radius && y < h - radius
            for (x in 0 until w) {
                if (!mask[row + x]) continue
                var keep = true
                if (interiorY && x >= radius && x < w - radius) {
                    var i = 0
                    while (i < offsets.size) {
                        val ny = y + offsets[i]
                        val nx = x + offsets[i + 1]
                        if (!mask[ny * w + nx]) {
                            keep = false
                            break
                        }
                        i += 2
                    }
                } else {
                    var i = 0
                    while (i < offsets.size) {
                        val ny = y + offsets[i]
                        val nx = x + offsets[i + 1]
                        if (ny < 0 || ny >= h || nx < 0 || nx >= w || !mask[ny * w + nx]) {
                            keep = false
                            break
                        }
                        i += 2
                    }
                }
                out[row + x] = keep
            }
        }
        return out
    }

    /** Disk dilation with radius [radius]. */
    fun dilateDisk(mask: BooleanArray, w: Int, h: Int, radius: Int): BooleanArray {
        if (radius <= 0 || w <= 0 || h <= 0) return mask.copyOf()
        val offsets = diskOffsets(radius)
        val out = BooleanArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            val interiorY = y >= radius && y < h - radius
            for (x in 0 until w) {
                if (!mask[row + x]) continue
                if (interiorY && x >= radius && x < w - radius) {
                    var i = 0
                    while (i < offsets.size) {
                        out[(y + offsets[i]) * w + (x + offsets[i + 1])] = true
                        i += 2
                    }
                } else {
                    var i = 0
                    while (i < offsets.size) {
                        val ny = y + offsets[i]
                        val nx = x + offsets[i + 1]
                        if (ny in 0 until h && nx in 0 until w) {
                            out[ny * w + nx] = true
                        }
                        i += 2
                    }
                }
            }
        }
        return out
    }

    private fun diskOffsets(radius: Int): IntArray {
        if (radius in 1 until DISK_OFFSET_CACHE.size) {
            DISK_OFFSET_CACHE[radius]?.let { return it }
        }
        val r2 = radius * radius
        var count = 0
        for (dy in -radius..radius) {
            for (dx in -radius..radius) {
                if (dx * dx + dy * dy <= r2) count += 2
            }
        }
        val arr = IntArray(count)
        var pos = 0
        for (dy in -radius..radius) {
            for (dx in -radius..radius) {
                if (dx * dx + dy * dy <= r2) {
                    arr[pos++] = dy
                    arr[pos++] = dx
                }
            }
        }
        if (radius in 1 until DISK_OFFSET_CACHE.size) {
            DISK_OFFSET_CACHE[radius] = arr
        }
        return arr
    }

    /**
     * White-halo-aware mask expansion for complex (`HAYAI`) bubbles:
     * starting from [baseMask], iteratively absorbs contiguous bright white outline pixels
     * (`luma >= lumaThreshold`) up to [maxSteps] pixels outward, then adds [extraMargin] px dilation.
     * When [barrierMask] is provided, neither the halo growth nor [extraMargin] can enter or cross it.
     *
     * Implemented as a single bounded 8-connected BFS frontier (O(mask + halo) with zero per-step
     * full-image scans or intermediate BooleanArray allocations).
     */
    fun expandWhiteHalo(
        baseMask: BooleanArray,
        argbPixels: IntArray,
        w: Int,
        h: Int,
        lumaThreshold: Int = 230,
        maxSteps: Int = 6,
        extraMargin: Int = 2,
        barrierMask: BooleanArray? = null
    ): BooleanArray {
        val size = w * h
        if (size <= 0) return BooleanArray(0)
        if (useNative && InpaintNative.isAvailable && baseMask.size >= size && argbPixels.size >= size &&
            (barrierMask == null || barrierMask.size >= size)
        ) {
            return InpaintNative.nativeExpandWhiteHalo(
                baseMask, argbPixels, w, h, lumaThreshold, maxSteps, extraMargin, barrierMask
            )
        }
        return expandWhiteHaloKotlin(baseMask, argbPixels, w, h, lumaThreshold, maxSteps, extraMargin, barrierMask)
    }

    internal fun expandWhiteHaloKotlin(
        baseMask: BooleanArray,
        argbPixels: IntArray,
        w: Int,
        h: Int,
        lumaThreshold: Int = 230,
        maxSteps: Int = 6,
        extraMargin: Int = 2,
        barrierMask: BooleanArray? = null
    ): BooleanArray {
        val size = w * h
        if (size <= 0) return BooleanArray(0)
        val cur = BooleanArray(size)
        val steps = if (maxSteps > 0) maxSteps else 0
        val queue = if (steps > 0) IntArray(size) else null
        var head = 0
        var tail = 0

        for (i in 0 until size) {
            if (baseMask[i] && (barrierMask == null || !barrierMask[i])) {
                cur[i] = true
                if (queue != null) {
                    queue[tail++] = i
                }
            }
        }

        if (queue != null && tail > 0) {
            val lumaScaledThreshold = lumaThreshold shl 8
            var step = 0
            while (step < steps && head < tail) {
                val levelEnd = tail
                val recordNext = step + 1 < steps
                while (head < levelEnd) {
                    val pIdx = queue[head++]
                    val cy = pIdx / w
                    val cx = pIdx - cy * w
                    val yLo = if (cy > 0) cy - 1 else 0
                    val yHi = if (cy < h - 1) cy + 1 else h - 1
                    val xLo = if (cx > 0) cx - 1 else 0
                    val xHi = if (cx < w - 1) cx + 1 else w - 1
                    for (ny in yLo..yHi) {
                        val nRow = ny * w
                        for (nx in xLo..xHi) {
                            val nIdx = nRow + nx
                            if (cur[nIdx]) continue
                            if (barrierMask != null && barrierMask[nIdx]) continue
                            val px = argbPixels[nIdx]
                            val luma256 = 77 * ((px ushr 16) and 0xFF) +
                                150 * ((px ushr 8) and 0xFF) +
                                29 * (px and 0xFF)
                            if (luma256 >= lumaScaledThreshold) {
                                cur[nIdx] = true
                                if (recordNext) {
                                    queue[tail++] = nIdx
                                }
                            }
                        }
                    }
                }
                step++
            }
        }

        return if (extraMargin > 0) {
            dilateWithBarrier(cur, barrierMask, w, h, extraMargin)
        } else {
            cur
        }
    }

    /**
     * Classifies whether the non-text interior of a bubble has a uniform flat solid background
     * (pure white, off-white/cream, solid light gray, solid black, or flat colored bubble).
     * Uses adaptive border erosion, an inner-clipped 6px outer ring around [textMask], and
     * 32-bin luma Shannon entropy (reusing the histogram) so narrow bubbles and slightly spilled
     * YOLO masks stay FLAT while screentones, hatching, gradients, and floating text over art
     * stay complex.
     */
    fun classifyFlatBackground(
        argbPixels: IntArray,
        bubbleMask: BooleanArray,
        textMask: BooleanArray,
        w: Int,
        h: Int,
        channelTolerance: Int = 20,
        flatFracThreshold: Float = 0.90f,
        maxEntropy32: Float = 1.5f
    ): FlatBackgroundResult {
        val size = w * h
        var innerMask = bubbleMask
        for (rad in 5 downTo 1) {
            val eroded = erodeDisk(bubbleMask, w, h, rad)
            var count = 0
            for (i in 0 until size) {
                if (eroded[i] && !textMask[i]) count++
            }
            if (count >= 30) {
                innerMask = eroded
                break
            }
        }

        val lumaHist = IntArray(256)
        val rHist = IntArray(256)
        val gHist = IntArray(256)
        val bHist = IntArray(256)
        var bgCount = 0

        for (i in 0 until size) {
            if (innerMask[i] && !textMask[i]) {
                val px = argbPixels[i]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                val luma = ((77 * r + 150 * g + 29 * b) ushr 8).coerceIn(0, 255)
                lumaHist[luma]++
                rHist[r]++
                gHist[g]++
                bHist[b]++
                bgCount++
            }
        }

        if (bgCount < 20) {
            return FlatBackgroundResult(
                isFlat = false,
                medianRgb = 0xFFFFFFFF.toInt(),
                medianLuma = 255f,
                flatFrac = 0f,
                ringFlatFrac = 0f,
                hasBackgroundSample = false
            )
        }

        val medLuma = histogramMedian(lumaHist, bgCount).toFloat()
        val medR = histogramMedian(rHist, bgCount)
        val medG = histogramMedian(gHist, bgCount)
        val medB = histogramMedian(bHist, bgCount)
        val medRgb = (0xFF shl 24) or (medR shl 16) or (medG shl 8) or medB

        // 32-bin Shannon entropy from the already-computed luma histogram (immune to minor JPEG noise)
        val invBg = 1.0 / bgCount.toDouble()
        val invLn2 = 1.0 / kotlin.math.ln(2.0)
        var entropy32 = 0.0
        for (bin in 0 until 32) {
            var binSum = 0
            val base = bin shl 3
            for (k in 0 until 8) binSum += lumaHist[base + k]
            if (binSum > 0) {
                val p = binSum * invBg
                entropy32 -= p * kotlin.math.ln(p) * invLn2
            }
        }

        var flatCount = 0
        for (i in 0 until size) {
            if (innerMask[i] && !textMask[i]) {
                val px = argbPixels[i]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                if (abs(r - medR) <= channelTolerance &&
                    abs(g - medG) <= channelTolerance &&
                    abs(b - medB) <= channelTolerance
                ) {
                    flatCount++
                }
            }
        }
        val flatFrac = flatCount.toFloat() / bgCount.toFloat()

        // Immediate 6px ring outside textMask, clipped to innerMask to avoid the bubble border
        val dilated6 = dilateDisk(textMask, w, h, 6)
        val strictTol = 14
        var ringCount = 0
        var ringFlatCount = 0
        var ringStrictCount = 0
        for (i in 0 until size) {
            if (dilated6[i] && !textMask[i] && innerMask[i]) {
                val px = argbPixels[i]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                val dr = abs(r - medR)
                val dg = abs(g - medG)
                val db = abs(b - medB)
                ringCount++
                if (dr <= channelTolerance && dg <= channelTolerance && db <= channelTolerance) {
                    ringFlatCount++
                }
                if (dr <= strictTol && dg <= strictTol && db <= strictTol) {
                    ringStrictCount++
                }
            }
        }
        val ringFlatFrac = if (ringCount >= 20) ringFlatCount.toFloat() / ringCount.toFloat() else 1f
        val ringStrictFrac = if (ringCount >= 20) ringStrictCount.toFloat() / ringCount.toFloat() else 1f
        val lowEntropy = entropy32 <= maxEntropy32
        val isFlat = lowEntropy && (
            (flatFrac >= flatFracThreshold && ringFlatFrac >= flatFracThreshold) ||
                (ringStrictFrac >= 0.97f && flatFrac >= 0.85f)
            )

        return FlatBackgroundResult(
            isFlat = isFlat,
            medianRgb = medRgb,
            medianLuma = medLuma,
            flatFrac = flatFrac,
            ringFlatFrac = ringFlatFrac
        )
    }

    /**
     * Groups 8-connected components of [mask] into greedy clusters whose union fits inside
     * a native `[cropSize] x [cropSize]` ROI with at least `[minContext]` px context on all sides.
     *
     * When [sameBubbleBounds] is provided, components lying inside the same speech bubble are
     * first coalesced up to [maxSameBubbleSpan] px so a single tall bubble (e.g. 400-560px) runs
     * in 1 slightly-scaled 512x512 Hayai pass instead of 2-3 separate CPU passes (~500ms each).
     */
    fun clusterMaskRois(
        mask: BooleanArray,
        w: Int,
        h: Int,
        cropSize: Int = 512,
        minContext: Int = 72,
        sameBubbleBounds: List<RoiBox> = emptyList(),
        maxSameBubbleSpan: Int = 600
    ): RoiClusteringResult {
        val size = w * h
        val labels = IntArray(size)
        if (size <= 0) return RoiClusteringResult(labels, emptyList())

        val queue = IntArray(size)
        val boxes = ArrayList<IntArray>()
        val compLists = ArrayList<MutableList<Int>>()
        val bubbleOwners = ArrayList<Int>()
        var nextLabel = 0

        fun findBubbleOwner(x0: Int, y0: Int, x1: Int, y1: Int): Int {
            if (sameBubbleBounds.isEmpty()) return -1
            val cx = (x0 + x1) / 2
            val cy = (y0 + y1) / 2
            for (bi in sameBubbleBounds.indices) {
                val b = sameBubbleBounds[bi]
                if (cx in b.x0 until b.x1 && cy in b.y0 until b.y1) return bi
            }
            return -1
        }

        for (start in 0 until size) {
            if (!mask[start] || labels[start] != 0) continue
            val cid = ++nextLabel
            var head = 0
            var tail = 0
            queue[tail++] = start
            labels[start] = cid

            var minX = start % w
            var maxX = minX
            var minY = start / w
            var maxY = minY
            var area = 0

            while (head < tail) {
                val cur = queue[head++]
                val cy = cur / w
                val cx = cur - cy * w
                area++
                if (cx < minX) minX = cx
                if (cx > maxX) maxX = cx
                if (cy < minY) minY = cy
                if (cy > maxY) maxY = cy

                val yLo = max(0, cy - 1)
                val yHi = min(h - 1, cy + 1)
                val xLo = max(0, cx - 1)
                val xHi = min(w - 1, cx + 1)
                for (ny in yLo..yHi) {
                    val nRow = ny * w
                    for (nx in xLo..xHi) {
                        val nIdx = nRow + nx
                        if (mask[nIdx] && labels[nIdx] == 0) {
                            labels[nIdx] = cid
                            queue[tail++] = nIdx
                        }
                    }
                }
            }
            if (area >= 4) {
                boxes.add(intArrayOf(minX, minY, maxX + 1, maxY + 1))
                compLists.add(mutableListOf(cid))
                bubbleOwners.add(findBubbleOwner(minX, minY, maxX + 1, maxY + 1))
            }
        }

        val maxSpan = cropSize - 2 * minContext
        // Pass 1: Coalesce fragmented strokes belonging to the same speech bubble (prevents 2-3x Hayai passes per bubble)
        if (sameBubbleBounds.isNotEmpty() && maxSameBubbleSpan > maxSpan) {
            var mergedSame = true
            while (mergedSame) {
                mergedSame = false
                var i = 0
                while (i < boxes.size) {
                    val ownerI = bubbleOwners[i]
                    if (ownerI >= 0) {
                        var j = i + 1
                        while (j < boxes.size) {
                            if (bubbleOwners[j] == ownerI) {
                                val ux0 = min(boxes[i][0], boxes[j][0])
                                val uy0 = min(boxes[i][1], boxes[j][1])
                                val ux1 = max(boxes[i][2], boxes[j][2])
                                val uy1 = max(boxes[i][3], boxes[j][3])
                                if ((ux1 - ux0) <= maxSameBubbleSpan && (uy1 - uy0) <= maxSameBubbleSpan) {
                                    boxes[i][0] = ux0
                                    boxes[i][1] = uy0
                                    boxes[i][2] = ux1
                                    boxes[i][3] = uy1
                                    compLists[i].addAll(compLists[j])
                                    boxes.removeAt(j)
                                    compLists.removeAt(j)
                                    bubbleOwners.removeAt(j)
                                    mergedSame = true
                                    continue
                                }
                            }
                            j++
                        }
                    }
                    i++
                }
            }
        }

        // Pass 2: Standard greedy merge across nearby clusters within native 512x512 ROI span
        var merged = true
        while (merged) {
            merged = false
            var i = 0
            while (i < boxes.size) {
                var j = i + 1
                while (j < boxes.size) {
                    val ux0 = min(boxes[i][0], boxes[j][0])
                    val uy0 = min(boxes[i][1], boxes[j][1])
                    val ux1 = max(boxes[i][2], boxes[j][2])
                    val uy1 = max(boxes[i][3], boxes[j][3])
                    if ((ux1 - ux0) <= maxSpan && (uy1 - uy0) <= maxSpan) {
                        boxes[i][0] = ux0
                        boxes[i][1] = uy0
                        boxes[i][2] = ux1
                        boxes[i][3] = uy1
                        compLists[i].addAll(compLists[j])
                        boxes.removeAt(j)
                        compLists.removeAt(j)
                        bubbleOwners.removeAt(j)
                        merged = true
                    } else {
                        j++
                    }
                }
                i++
            }
        }

        val clusters = ArrayList<RoiCluster>(boxes.size)
        for (i in boxes.indices) {
            val b = boxes[i]
            clusters.add(RoiCluster(RoiBox(b[0], b[1], b[2], b[3]), compLists[i].toIntArray()))
        }
        return RoiClusteringResult(labels, clusters)
    }

    /**
     * Computes 1px inner feather alpha strictly inside [ownMask]:
     * 0 outside [ownMask], `clamp(boxBlur3x3(ownMask) * 1.5, 0, 1)` inside [ownMask].
     */
    fun computeInnerFeatherAlpha(ownMask: BooleanArray, w: Int, h: Int): FloatArray {
        if (w <= 0 || h <= 0) return FloatArray(0)
        if (useNative && InpaintNative.isAvailable && ownMask.size >= w * h) {
            return InpaintNative.nativeComputeInnerFeatherAlpha(ownMask, w, h)
        }
        return computeInnerFeatherAlphaKotlin(ownMask, w, h)
    }

    internal fun computeInnerFeatherAlphaKotlin(ownMask: BooleanArray, w: Int, h: Int): FloatArray {
        val alpha = FloatArray(w * h)
        if (w <= 0 || h <= 0) return alpha
        val lut = FEATHER_LUT
        for (y in 0 until h) {
            val row = y * w
            if (y > 0 && y < h - 1) {
                val upRow = row - w
                val dnRow = row + w
                // Left edge (x = 0)
                if (ownMask[row]) {
                    var sum = 1
                    if (ownMask[upRow]) sum++
                    if (ownMask[dnRow]) sum++
                    if (w > 1) {
                        if (ownMask[upRow + 1]) sum++
                        if (ownMask[row + 1]) sum++
                        if (ownMask[dnRow + 1]) sum++
                    }
                    alpha[row] = lut[sum]
                }
                // Interior (1 .. w-2) — zero bounds checks
                for (x in 1 until w - 1) {
                    val idx = row + x
                    if (!ownMask[idx]) continue
                    var sum = 1
                    if (ownMask[upRow + x - 1]) sum++
                    if (ownMask[upRow + x]) sum++
                    if (ownMask[upRow + x + 1]) sum++
                    if (ownMask[idx - 1]) sum++
                    if (ownMask[idx + 1]) sum++
                    if (ownMask[dnRow + x - 1]) sum++
                    if (ownMask[dnRow + x]) sum++
                    if (ownMask[dnRow + x + 1]) sum++
                    alpha[idx] = lut[sum]
                }
                // Right edge (x = w - 1)
                if (w > 1) {
                    val idx = row + w - 1
                    if (ownMask[idx]) {
                        var sum = 1
                        if (ownMask[upRow + w - 2]) sum++
                        if (ownMask[upRow + w - 1]) sum++
                        if (ownMask[idx - 1]) sum++
                        if (ownMask[dnRow + w - 2]) sum++
                        if (ownMask[dnRow + w - 1]) sum++
                        alpha[idx] = lut[sum]
                    }
                }
            } else {
                val y0 = if (y > 0) y - 1 else 0
                val y2 = if (y < h - 1) y + 1 else h - 1
                for (x in 0 until w) {
                    val idx = row + x
                    if (!ownMask[idx]) continue
                    val x0 = if (x > 0) x - 1 else 0
                    val x2 = if (x < w - 1) x + 1 else w - 1
                    var sum = 0
                    for (ny in y0..y2) {
                        val nRow = ny * w
                        for (nx in x0..x2) {
                            if (ownMask[nRow + nx]) sum++
                        }
                    }
                    alpha[idx] = lut[sum]
                }
            }
        }
        return alpha
    }

    /**
     * Checks whether an ARGB pixel buffer is effectively grayscale (`max(|R - B|) <= 5`).
     * Strided sampling avoids scanning millions of pixels on high-res pages.
     */
    fun isGrayscalePage(argbPixels: IntArray, stride: Int = 4): Boolean {
        val step = max(1, stride)
        var i = 0
        while (i < argbPixels.size) {
            val px = argbPixels[i]
            val r = (px ushr 16) and 0xFF
            val b = px and 0xFF
            if (abs(r - b) > 5) return false
            i += step
        }
        return true
    }

    /** Blends [srcRgb] into [dstArgb] in-place strictly inside [ownMask] with 1px inner feather. */
    fun compositeInnerFeathered(
        dstArgb: IntArray,
        srcRgb: IntArray,
        ownMask: BooleanArray,
        w: Int,
        h: Int
    ) {
        val size = w * h
        if (size <= 0) return
        if (useNative && InpaintNative.isAvailable && dstArgb.size >= size && srcRgb.size >= size && ownMask.size >= size) {
            InpaintNative.nativeCompositeInnerFeathered(dstArgb, srcRgb, ownMask, w, h)
            return
        }
        compositeInnerFeatheredKotlin(dstArgb, srcRgb, ownMask, w, h)
    }

    internal fun compositeInnerFeatheredKotlin(
        dstArgb: IntArray,
        srcRgb: IntArray,
        ownMask: BooleanArray,
        w: Int,
        h: Int
    ) {
        val alpha = computeInnerFeatherAlpha(ownMask, w, h)
        for (i in 0 until w * h) {
            val a = alpha[i]
            if (a <= 0f) continue
            if (a >= 0.999f) {
                dstArgb[i] = (0xFF shl 24) or (srcRgb[i] and 0x00FFFFFF)
            } else {
                val inv = 1f - a
                val s = srcRgb[i]
                val d = dstArgb[i]
                val r = (((s ushr 16) and 0xFF) * a + ((d ushr 16) and 0xFF) * inv).roundToInt().coerceIn(0, 255)
                val g = (((s ushr 8) and 0xFF) * a + ((d ushr 8) and 0xFF) * inv).roundToInt().coerceIn(0, 255)
                val b = ((s and 0xFF) * a + (d and 0xFF) * inv).roundToInt().coerceIn(0, 255)
                dstArgb[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    /**
     * Builds an ARGB_8888 patch pixel array where pixels outside [textMask] are fully transparent
     * (`alpha = 0`) and pixels inside [textMask] take their RGB from [sourceArgb] with 1px inner feather.
     */
    fun buildTransparentPatchPixels(
        sourceArgb: IntArray,
        textMask: BooleanArray,
        w: Int,
        h: Int
    ): IntArray {
        val size = w * h
        if (size <= 0) return IntArray(0)
        if (useNative && InpaintNative.isAvailable && sourceArgb.size >= size && textMask.size >= size) {
            return InpaintNative.nativeBuildTransparentPatchPixels(sourceArgb, textMask, w, h)
        }
        return buildTransparentPatchPixelsKotlin(sourceArgb, textMask, w, h)
    }

    internal fun buildTransparentPatchPixelsKotlin(
        sourceArgb: IntArray,
        textMask: BooleanArray,
        w: Int,
        h: Int
    ): IntArray {
        val alpha = computeInnerFeatherAlpha(textMask, w, h)
        val out = IntArray(w * h)
        for (i in 0 until w * h) {
            val a = alpha[i]
            if (a <= 0f) continue
            val aByte = (a * 255f).roundToInt().coerceIn(0, 255)
            out[i] = (aByte shl 24) or (sourceArgb[i] and 0x00FFFFFF)
        }
        return out
    }

    const val TELEA_DEFAULT_RADIUS = 5

    /**
     * Pure-Kotlin Alexandru Telea (2004) Fast Marching Method (FMM) image inpainting.
     * Inpaints every `true` pixel in [holeMask] directly inside [argbPixels] (`w x h`).
     * Pixels outside [holeMask] remain bit-exact untouched.
     *
     * Optimized for Android ART CPU:
     *  - Zero Kotlin closure captures (`Ref$IntRef` heap boxing eliminated).
     *  - Flat row-stride disk offsets + bounds-check-free interior sampling loop.
     *  - Lazy per-KNOWN-pixel cached & invalidated scaled gradients (cuts ~85% of inner-loop ops
     *    while keeping identical math as recomputing every visit).
     *
     * Optional [excludeSampleMask] (`w x h`) prevents specific `KNOWN` pixels (such as
     * bubble-border ink or pixels outside a speech bubble) from bleeding color into interior
     * holes during weighted sampling, while leaving those pixels untouched in [argbPixels].
     * If a hole pixel has zero non-excluded known samples within [radius], it falls back to
     * sampling all `KNOWN` pixels within [radius] so no hole is left unfilled.
     */
    fun inpaintTeleaInPlace(
        argbPixels: IntArray,
        holeMask: BooleanArray,
        w: Int,
        h: Int,
        radius: Int = TELEA_DEFAULT_RADIUS,
        excludeSampleMask: BooleanArray? = null
    ) {
        val size = w * h
        if (w <= 0 || h <= 0 || argbPixels.size < size || holeMask.size < size) return
        if (useNative && InpaintNative.isAvailable) {
            val validExcl = if (excludeSampleMask != null && excludeSampleMask.size >= size) excludeSampleMask else null
            InpaintNative.nativeInpaintTeleaInPlace(argbPixels, holeMask, w, h, radius, validExcl)
            return
        }
        inpaintTeleaInPlaceKotlin(argbPixels, holeMask, w, h, radius, excludeSampleMask)
    }

    internal fun inpaintTeleaInPlaceKotlin(
        argbPixels: IntArray,
        holeMask: BooleanArray,
        w: Int,
        h: Int,
        radius: Int = TELEA_DEFAULT_RADIUS,
        excludeSampleMask: BooleanArray? = null
    ) {
        val size = w * h
        if (w <= 0 || h <= 0 || argbPixels.size < size || holeMask.size < size) return

        var holeCount = 0
        for (i in 0 until size) {
            if (holeMask[i]) holeCount++
        }
        if (holeCount == 0 || holeCount == size) return

        val r = radius.coerceIn(1, 20)
        val hasExclude = excludeSampleMask != null && excludeSampleMask.size >= size

        val known: Byte = 0
        val band: Byte = 1
        val inside: Byte = 2
        val excludedKnown: Byte = 3
        val inf = 1e6f

        val flags = ByteArray(size)
        val dist = FloatArray(size)
        var excludedCount = 0
        for (i in 0 until size) {
            if (holeMask[i]) {
                flags[i] = inside
                dist[i] = inf
            } else if (hasExclude && excludeSampleMask!![i]) {
                flags[i] = excludedKnown
                dist[i] = inf
                excludedCount++
            } else {
                flags[i] = known
                dist[i] = 0f
            }
        }

        // Precompute flat circular disk offsets, vector components (-dx, -dy), and weights 1 / d^3
        val maxOffsets = (2 * r + 1) * (2 * r + 1)
        val offDx = IntArray(maxOffsets)
        val offDy = IntArray(maxOffsets)
        val offDelta = IntArray(maxOffsets)
        val offRx = FloatArray(maxOffsets)
        val offRy = FloatArray(maxOffsets)
        val offGeo = FloatArray(maxOffsets)
        val r2 = r * r
        var offCount = 0
        for (dy in -r..r) {
            val dyStride = dy * w
            for (dx in -r..r) {
                val d2 = dx * dx + dy * dy
                if (d2 in 1..r2) {
                    val d = sqrt(d2.toFloat())
                    offDx[offCount] = dx
                    offDy[offCount] = dy
                    offDelta[offCount] = dyStride + dx
                    offRx[offCount] = (-dx).toFloat()
                    offRy[offCount] = (-dy).toFloat()
                    offGeo[offCount] = 1f / (d2.toFloat() * d)
                    offCount++
                }
            }
        }

        // Indexed binary min-heap over pixel indices ordered by dist[]
        val heapIdx = IntArray(holeCount)
        val heapPos = IntArray(size) { -1 }

        // Compact lazy per-KNOWN-pixel gradient cache with in-place slot reuse:
        //  0 = uncomputed/no slot, 1 = valid zero/gated gradient,
        //  >= 2 = valid cached slot (index = val - 2),
        //  < 0  = invalidated, reusable slot (index = (-val) - 2)
        // Guarantees gradLen <= size even under repeated ±1/±2 neighbor invalidations.
        val gradSlot = IntArray(size)
        var gradCap = min(size, max(256, holeCount * 2))
        var gradLen = 0
        var gRxArr = FloatArray(gradCap)
        var gGxArr = FloatArray(gradCap)
        var gBxArr = FloatArray(gradCap)
        var gRyArr = FloatArray(gradCap)
        var gGyArr = FloatArray(gradCap)
        var gByArr = FloatArray(gradCap)

        val w2 = w * 2
        val wMinus1 = w - 1
        val wMinus2 = w - 2
        val hMinus1 = h - 1
        val hMinus2 = h - 2
        val wMinusR = w - r
        val hMinusR = h - r
        val maxPass = if (excludedCount > 0) 2 else 1
        var paintedCount = 0

        for (pass in 0 until maxPass) {
            if (pass == 1) {
                if (paintedCount >= holeCount) break
                for (i in 0 until size) {
                    if (flags[i] == excludedKnown) {
                        flags[i] = known
                        dist[i] = 0f
                    }
                }
                gradSlot.fill(0)
                gradLen = 0
            }

            var heapSize = 0

            // Seed initial narrow band around KNOWN pixels
            for (y in 0 until h) {
                val row = y * w
                for (x in 0 until w) {
                    val idx = row + x
                    if (flags[idx] != inside) continue
                    val adjKnown =
                        (x > 0 && flags[idx - 1] == known) ||
                            (x < wMinus1 && flags[idx + 1] == known) ||
                            (y > 0 && flags[idx - w] == known) ||
                            (y < hMinus1 && flags[idx + w] == known)
                    if (adjKnown) {
                        flags[idx] = band
                        val tSolved = teleaSolveEikonal(flags, dist, w, h, idx, x, y, known, inf)
                        dist[idx] = tSolved
                        var pos = heapPos[idx]
                        if (pos == -1) {
                            pos = heapSize++
                            heapIdx[pos] = idx
                            heapPos[idx] = pos
                        }
                        while (pos > 0) {
                            val parent = (pos - 1) ushr 1
                            val pVal = heapIdx[parent]
                            if (dist[pVal] <= tSolved) break
                            heapIdx[pos] = pVal
                            heapPos[pVal] = pos
                            heapIdx[parent] = idx
                            heapPos[idx] = parent
                            pos = parent
                        }
                    }
                }
            }

            // Fast marching loop
            while (heapSize > 0) {
                // Pop minimum from binary heap
                val pIdx = heapIdx[0]
                heapPos[pIdx] = -1
                heapSize--
                if (heapSize > 0) {
                    val last = heapIdx[heapSize]
                    val lastKey = dist[last]
                    var pos = 0
                    val half = heapSize ushr 1
                    while (pos < half) {
                        val left = (pos shl 1) + 1
                        val right = left + 1
                        var child = left
                        var childIdx = heapIdx[left]
                        var childKey = dist[childIdx]
                        if (right < heapSize) {
                            val rIdx = heapIdx[right]
                            val rKey = dist[rIdx]
                            if (rKey < childKey) {
                                child = right
                                childIdx = rIdx
                                childKey = rKey
                            }
                        }
                        if (childKey >= lastKey) break
                        heapIdx[pos] = childIdx
                        heapPos[childIdx] = pos
                        pos = child
                    }
                    heapIdx[pos] = last
                    heapPos[last] = pos
                }

                if (flags[pIdx] == known) continue
                val py = pIdx / w
                val px = pIdx - py * w
                val tp = dist[pIdx]

                // Compute normalized distance gradient grad(T) at p
                var gTx = 0f
                var gTy = 0f
                val hasL = px > 0 && flags[pIdx - 1] < inside
                val hasR = px < wMinus1 && flags[pIdx + 1] < inside
                if (hasL && hasR) gTx = (dist[pIdx + 1] - dist[pIdx - 1]) * 0.5f
                else if (hasR) gTx = dist[pIdx + 1] - tp
                else if (hasL) gTx = tp - dist[pIdx - 1]

                val hasU = py > 0 && flags[pIdx - w] < inside
                val hasD = py < hMinus1 && flags[pIdx + w] < inside
                if (hasU && hasD) gTy = (dist[pIdx + w] - dist[pIdx - w]) * 0.5f
                else if (hasD) gTy = dist[pIdx + w] - tp
                else if (hasU) gTy = tp - dist[pIdx - w]

                val gNorm = sqrt(gTx * gTx + gTy * gTy)
                val hasGradT = gNorm > 1e-6f
                val nTx: Float
                val nTy: Float
                if (hasGradT) {
                    val invGradT = 1f / gNorm
                    nTx = gTx * invGradT
                    nTy = gTy * invGradT
                } else {
                    nTx = 0f
                    nTy = 0f
                }

                var sumR = 0f
                var sumG = 0f
                var sumB = 0f
                var sumW = 0f
                val isInterior = px >= r && px < wMinusR && py >= r && py < hMinusR

                for (k in 0 until offCount) {
                    val qIdx: Int
                    val qx: Int
                    val qy: Int
                    if (isInterior) {
                        qIdx = pIdx + offDelta[k]
                        if (flags[qIdx] != known) continue
                        qx = px + offDx[k]
                        qy = py + offDy[k]
                    } else {
                        qx = px + offDx[k]
                        qy = py + offDy[k]
                        if (qx < 0 || qx >= w || qy < 0 || qy >= h) continue
                        qIdx = pIdx + offDelta[k]
                        if (flags[qIdx] != known) continue
                    }

                    val rx = offRx[k]
                    val ry = offRy[k]
                    val dir = if (hasGradT) {
                        val dot = abs(rx * nTx + ry * nTy)
                        if (dot > 1e-4f) dot else 1e-4f
                    } else {
                        1f
                    }
                    val lev = 1f / (1f + abs(tp - dist[qIdx]))
                    val wt = dir * offGeo[k] * lev

                    val qCol = argbPixels[qIdx]
                    val baseR = ((qCol ushr 16) and 0xFF).toFloat()
                    val baseG = ((qCol ushr 8) and 0xFF).toFloat()
                    val baseB = (qCol and 0xFF).toFloat()

                    var slotCode = gradSlot[qIdx]
                    if (slotCode <= 0) {
                        val reusableSlot = if (slotCode < 0) (-slotCode) - 2 else -1
                        // Compute validated, scaled first-order gradient ONCE per known pixel state
                        val hasL1 = qx > 0 && flags[qIdx - 1] == known
                        val hasR1 = qx < wMinus1 && flags[qIdx + 1] == known
                        val hasU1 = qy > 0 && flags[qIdx - w] == known
                        val hasD1 = qy < hMinus1 && flags[qIdx + w] == known
                        val hasCx = hasL1 && hasR1
                        val hasCy = hasU1 && hasD1
                        val hasBx = !hasCx && hasL1 && qx > 1 && flags[qIdx - 2] == known
                        val hasFx = !hasCx && hasR1 && qx < wMinus2 && flags[qIdx + 2] == known
                        val hasBy = !hasCy && hasU1 && qy > 1 && flags[qIdx - w2] == known
                        val hasFy = !hasCy && hasD1 && qy < hMinus2 && flags[qIdx + w2] == known

                        if (hasCx || hasBx || hasFx || hasCy || hasBy || hasFy) {
                            var gRx = 0f; var gGx = 0f; var gBx = 0f
                            var lapMax = 0f
                            if (hasCx) {
                                val qL = argbPixels[qIdx - 1]
                                val qR = argbPixels[qIdx + 1]
                                val lR = ((qL ushr 16) and 0xFF).toFloat()
                                val lG = ((qL ushr 8) and 0xFF).toFloat()
                                val lB = (qL and 0xFF).toFloat()
                                val rR = ((qR ushr 16) and 0xFF).toFloat()
                                val rG = ((qR ushr 8) and 0xFF).toFloat()
                                val rB = (qR and 0xFF).toFloat()
                                gRx = (rR - lR) * 0.5f
                                gGx = (rG - lG) * 0.5f
                                gBx = (rB - lB) * 0.5f
                                lapMax = max(
                                    abs(2f * baseR - lR - rR),
                                    max(abs(2f * baseG - lG - rG), abs(2f * baseB - lB - rB))
                                )
                            } else if (hasBx) {
                                val qL = argbPixels[qIdx - 1]
                                val qL2 = argbPixels[qIdx - 2]
                                val lR = ((qL ushr 16) and 0xFF).toFloat()
                                val lG = ((qL ushr 8) and 0xFF).toFloat()
                                val lB = (qL and 0xFF).toFloat()
                                val l2R = ((qL2 ushr 16) and 0xFF).toFloat()
                                val l2G = ((qL2 ushr 8) and 0xFF).toFloat()
                                val l2B = (qL2 and 0xFF).toFloat()
                                gRx = baseR - lR
                                gGx = baseG - lG
                                gBx = baseB - lB
                                lapMax = max(
                                    abs(baseR - 2f * lR + l2R),
                                    max(abs(baseG - 2f * lG + l2G), abs(baseB - 2f * lB + l2B))
                                )
                            } else if (hasFx) {
                                val qR = argbPixels[qIdx + 1]
                                val qR2 = argbPixels[qIdx + 2]
                                val rR = ((qR ushr 16) and 0xFF).toFloat()
                                val rG = ((qR ushr 8) and 0xFF).toFloat()
                                val rB = (qR and 0xFF).toFloat()
                                val r2R = ((qR2 ushr 16) and 0xFF).toFloat()
                                val r2G = ((qR2 ushr 8) and 0xFF).toFloat()
                                val r2B = (qR2 and 0xFF).toFloat()
                                gRx = rR - baseR
                                gGx = rG - baseG
                                gBx = rB - baseB
                                lapMax = max(
                                    abs(r2R - 2f * rR + baseR),
                                    max(abs(r2G - 2f * rG + baseG), abs(r2B - 2f * rB + baseB))
                                )
                            }

                            var gRy = 0f; var gGy = 0f; var gBy = 0f
                            if (hasCy) {
                                val qU = argbPixels[qIdx - w]
                                val qD = argbPixels[qIdx + w]
                                val uR = ((qU ushr 16) and 0xFF).toFloat()
                                val uG = ((qU ushr 8) and 0xFF).toFloat()
                                val uB = (qU and 0xFF).toFloat()
                                val dR = ((qD ushr 16) and 0xFF).toFloat()
                                val dG = ((qD ushr 8) and 0xFF).toFloat()
                                val dB = (qD and 0xFF).toFloat()
                                gRy = (dR - uR) * 0.5f
                                gGy = (dG - uG) * 0.5f
                                gBy = (dB - uB) * 0.5f
                                lapMax = max(
                                    lapMax,
                                    max(
                                        abs(2f * baseR - uR - dR),
                                        max(abs(2f * baseG - uG - dG), abs(2f * baseB - uB - dB))
                                    )
                                )
                            } else if (hasBy) {
                                val qU = argbPixels[qIdx - w]
                                val qU2 = argbPixels[qIdx - w2]
                                val uR = ((qU ushr 16) and 0xFF).toFloat()
                                val uG = ((qU ushr 8) and 0xFF).toFloat()
                                val uB = (qU and 0xFF).toFloat()
                                val u2R = ((qU2 ushr 16) and 0xFF).toFloat()
                                val u2G = ((qU2 ushr 8) and 0xFF).toFloat()
                                val u2B = (qU2 and 0xFF).toFloat()
                                gRy = baseR - uR
                                gGy = baseG - uG
                                gBy = baseB - uB
                                lapMax = max(
                                    lapMax,
                                    max(
                                        abs(baseR - 2f * uR + u2R),
                                        max(abs(baseG - 2f * uG + u2G), abs(baseB - 2f * uB + u2B))
                                    )
                                )
                            } else if (hasFy) {
                                val qD = argbPixels[qIdx + w]
                                val qD2 = argbPixels[qIdx + w2]
                                val dR = ((qD ushr 16) and 0xFF).toFloat()
                                val dG = ((qD ushr 8) and 0xFF).toFloat()
                                val dB = (qD and 0xFF).toFloat()
                                val d2R = ((qD2 ushr 16) and 0xFF).toFloat()
                                val d2G = ((qD2 ushr 8) and 0xFF).toFloat()
                                val d2B = (qD2 and 0xFF).toFloat()
                                gRy = dR - baseR
                                gGy = dG - baseG
                                gBy = dB - baseB
                                lapMax = max(
                                    lapMax,
                                    max(
                                        abs(d2R - 2f * dR + baseR),
                                        max(abs(d2G - 2f * dG + baseG), abs(d2B - 2f * dB + baseB))
                                    )
                                )
                            }

                            val maxG = max(
                                max(abs(gRx), abs(gRy)),
                                max(max(abs(gGx), abs(gGy)), max(abs(gBx), abs(gBy)))
                            )
                            if (maxG < 14f && lapMax < 8f) {
                                val gScale = if (maxG <= 6f) 1f else (14f - maxG) / 8f
                                val lScale = if (lapMax <= 3f) 1f else (8f - lapMax) / 5f
                                val gradScale = gScale * lScale
                                val qChroma = max(baseR, max(baseG, baseB)) - min(baseR, min(baseG, baseB))
                                if (qChroma <= 20f) {
                                    val spreadX = max(abs(gRx - gGx), max(abs(gGx - gBx), abs(gRx - gBx)))
                                    val spreadY = max(abs(gRy - gGy), max(abs(gGy - gBy), abs(gRy - gBy)))
                                    if (spreadX <= 2f) {
                                        val glx = (77f * gRx + 150f * gGx + 29f * gBx) / 256f
                                        gRx = glx; gGx = glx; gBx = glx
                                    }
                                    if (spreadY <= 2f) {
                                        val gly = (77f * gRy + 150f * gGy + 29f * gBy) / 256f
                                        gRy = gly; gGy = gly; gBy = gly
                                    }
                                }
                                if (gRx == 0f && gGx == 0f && gBx == 0f && gRy == 0f && gGy == 0f && gBy == 0f) {
                                    slotCode = if (reusableSlot >= 0) {
                                        gRxArr[reusableSlot] = 0f
                                        gGxArr[reusableSlot] = 0f
                                        gBxArr[reusableSlot] = 0f
                                        gRyArr[reusableSlot] = 0f
                                        gGyArr[reusableSlot] = 0f
                                        gByArr[reusableSlot] = 0f
                                        reusableSlot + 2
                                    } else 1
                                } else {
                                    val sIdx = if (reusableSlot >= 0) {
                                        reusableSlot
                                    } else {
                                        if (gradLen == gradCap) {
                                            val newCap = min(size, max(gradCap + 1, gradCap shl 1))
                                            gRxArr = gRxArr.copyOf(newCap)
                                            gGxArr = gGxArr.copyOf(newCap)
                                            gBxArr = gBxArr.copyOf(newCap)
                                            gRyArr = gRyArr.copyOf(newCap)
                                            gGyArr = gGyArr.copyOf(newCap)
                                            gByArr = gByArr.copyOf(newCap)
                                            gradCap = newCap
                                        }
                                        gradLen++
                                    }
                                    gRxArr[sIdx] = gRx * gradScale
                                    gGxArr[sIdx] = gGx * gradScale
                                    gBxArr[sIdx] = gBx * gradScale
                                    gRyArr[sIdx] = gRy * gradScale
                                    gGyArr[sIdx] = gGy * gradScale
                                    gByArr[sIdx] = gBy * gradScale
                                    slotCode = sIdx + 2
                                }
                            } else {
                                slotCode = if (reusableSlot >= 0) {
                                    gRxArr[reusableSlot] = 0f
                                    gGxArr[reusableSlot] = 0f
                                    gBxArr[reusableSlot] = 0f
                                    gRyArr[reusableSlot] = 0f
                                    gGyArr[reusableSlot] = 0f
                                    gByArr[reusableSlot] = 0f
                                    reusableSlot + 2
                                } else 1
                            }
                        } else {
                            slotCode = if (reusableSlot >= 0) {
                                gRxArr[reusableSlot] = 0f
                                gGxArr[reusableSlot] = 0f
                                gBxArr[reusableSlot] = 0f
                                gRyArr[reusableSlot] = 0f
                                gGyArr[reusableSlot] = 0f
                                gByArr[reusableSlot] = 0f
                                reusableSlot + 2
                            } else 1
                        }
                        gradSlot[qIdx] = slotCode
                    }

                    if (slotCode >= 2) {
                        val slot = slotCode - 2
                        var qr = baseR + gRxArr[slot] * rx + gRyArr[slot] * ry
                        var qg = baseG + gGxArr[slot] * rx + gGyArr[slot] * ry
                        var qb = baseB + gBxArr[slot] * rx + gByArr[slot] * ry
                        if (qr < 0f) qr = 0f else if (qr > 255f) qr = 255f
                        if (qg < 0f) qg = 0f else if (qg > 255f) qg = 255f
                        if (qb < 0f) qb = 0f else if (qb > 255f) qb = 255f
                        sumR += wt * qr
                        sumG += wt * qg
                        sumB += wt * qb
                    } else {
                        sumR += wt * baseR
                        sumG += wt * baseG
                        sumB += wt * baseB
                    }
                    sumW += wt
                }

                if (sumW > 1e-8f) {
                    val invW = 1f / sumW
                    val outR = (sumR * invW).roundToInt().coerceIn(0, 255)
                    val outG = (sumG * invW).roundToInt().coerceIn(0, 255)
                    val outB = (sumB * invW).roundToInt().coerceIn(0, 255)
                    argbPixels[pIdx] = (0xFF shl 24) or (outR shl 16) or (outG shl 8) or outB
                } else {
                    if (px > 0 && flags[pIdx - 1] == known) argbPixels[pIdx] = argbPixels[pIdx - 1]
                    else if (px < wMinus1 && flags[pIdx + 1] == known) argbPixels[pIdx] = argbPixels[pIdx + 1]
                    else if (py > 0 && flags[pIdx - w] == known) argbPixels[pIdx] = argbPixels[pIdx - w]
                    else if (py < hMinus1 && flags[pIdx + w] == known) argbPixels[pIdx] = argbPixels[pIdx + w]
                }

                flags[pIdx] = known
                paintedCount++

                // Invalidate cached gradients for pixels whose ±1/±2 KNOWN stencil includes pIdx
                // while preserving any previously allocated slot for reuse.
                var invS = gradSlot[pIdx]
                if (invS > 1) gradSlot[pIdx] = -invS else if (invS == 1) gradSlot[pIdx] = 0
                if (px > 0) {
                    val ni = pIdx - 1; invS = gradSlot[ni]
                    if (invS > 1) gradSlot[ni] = -invS else if (invS == 1) gradSlot[ni] = 0
                }
                if (px > 1) {
                    val ni = pIdx - 2; invS = gradSlot[ni]
                    if (invS > 1) gradSlot[ni] = -invS else if (invS == 1) gradSlot[ni] = 0
                }
                if (px < wMinus1) {
                    val ni = pIdx + 1; invS = gradSlot[ni]
                    if (invS > 1) gradSlot[ni] = -invS else if (invS == 1) gradSlot[ni] = 0
                }
                if (px < wMinus2) {
                    val ni = pIdx + 2; invS = gradSlot[ni]
                    if (invS > 1) gradSlot[ni] = -invS else if (invS == 1) gradSlot[ni] = 0
                }
                if (py > 0) {
                    val ni = pIdx - w; invS = gradSlot[ni]
                    if (invS > 1) gradSlot[ni] = -invS else if (invS == 1) gradSlot[ni] = 0
                }
                if (py > 1) {
                    val ni = pIdx - w2; invS = gradSlot[ni]
                    if (invS > 1) gradSlot[ni] = -invS else if (invS == 1) gradSlot[ni] = 0
                }
                if (py < hMinus1) {
                    val ni = pIdx + w; invS = gradSlot[ni]
                    if (invS > 1) gradSlot[ni] = -invS else if (invS == 1) gradSlot[ni] = 0
                }
                if (py < hMinus2) {
                    val ni = pIdx + w2; invS = gradSlot[ni]
                    if (invS > 1) gradSlot[ni] = -invS else if (invS == 1) gradSlot[ni] = 0
                }

                // Update 4-neighbors in narrow band
                if (px > 0) {
                    val n = pIdx - 1
                    val fn = flags[n]
                    if (fn == inside || fn == band) {
                        if (fn == inside) flags[n] = band
                        val tNew = teleaSolveEikonal(flags, dist, w, h, n, px - 1, py, known, inf)
                        val oldPos = heapPos[n]
                        if (tNew < dist[n] || oldPos == -1) {
                            if (tNew < dist[n]) dist[n] = tNew
                            val key = dist[n]
                            var pos = if (oldPos == -1) {
                                val p = heapSize++
                                heapIdx[p] = n
                                heapPos[n] = p
                                p
                            } else oldPos
                            while (pos > 0) {
                                val parent = (pos - 1) ushr 1
                                val pv = heapIdx[parent]
                                if (dist[pv] <= key) break
                                heapIdx[pos] = pv
                                heapPos[pv] = pos
                                heapIdx[parent] = n
                                heapPos[n] = parent
                                pos = parent
                            }
                        }
                    }
                }
                if (px < wMinus1) {
                    val n = pIdx + 1
                    val fn = flags[n]
                    if (fn == inside || fn == band) {
                        if (fn == inside) flags[n] = band
                        val tNew = teleaSolveEikonal(flags, dist, w, h, n, px + 1, py, known, inf)
                        val oldPos = heapPos[n]
                        if (tNew < dist[n] || oldPos == -1) {
                            if (tNew < dist[n]) dist[n] = tNew
                            val key = dist[n]
                            var pos = if (oldPos == -1) {
                                val p = heapSize++
                                heapIdx[p] = n
                                heapPos[n] = p
                                p
                            } else oldPos
                            while (pos > 0) {
                                val parent = (pos - 1) ushr 1
                                val pv = heapIdx[parent]
                                if (dist[pv] <= key) break
                                heapIdx[pos] = pv
                                heapPos[pv] = pos
                                heapIdx[parent] = n
                                heapPos[n] = parent
                                pos = parent
                            }
                        }
                    }
                }
                if (py > 0) {
                    val n = pIdx - w
                    val fn = flags[n]
                    if (fn == inside || fn == band) {
                        if (fn == inside) flags[n] = band
                        val tNew = teleaSolveEikonal(flags, dist, w, h, n, px, py - 1, known, inf)
                        val oldPos = heapPos[n]
                        if (tNew < dist[n] || oldPos == -1) {
                            if (tNew < dist[n]) dist[n] = tNew
                            val key = dist[n]
                            var pos = if (oldPos == -1) {
                                val p = heapSize++
                                heapIdx[p] = n
                                heapPos[n] = p
                                p
                            } else oldPos
                            while (pos > 0) {
                                val parent = (pos - 1) ushr 1
                                val pv = heapIdx[parent]
                                if (dist[pv] <= key) break
                                heapIdx[pos] = pv
                                heapPos[pv] = pos
                                heapIdx[parent] = n
                                heapPos[n] = parent
                                pos = parent
                            }
                        }
                    }
                }
                if (py < hMinus1) {
                    val n = pIdx + w
                    val fn = flags[n]
                    if (fn == inside || fn == band) {
                        if (fn == inside) flags[n] = band
                        val tNew = teleaSolveEikonal(flags, dist, w, h, n, px, py + 1, known, inf)
                        val oldPos = heapPos[n]
                        if (tNew < dist[n] || oldPos == -1) {
                            if (tNew < dist[n]) dist[n] = tNew
                            val key = dist[n]
                            var pos = if (oldPos == -1) {
                                val p = heapSize++
                                heapIdx[p] = n
                                heapPos[n] = p
                                p
                            } else oldPos
                            while (pos > 0) {
                                val parent = (pos - 1) ushr 1
                                val pv = heapIdx[parent]
                                if (dist[pv] <= key) break
                                heapIdx[pos] = pv
                                heapPos[pv] = pos
                                heapIdx[parent] = n
                                heapPos[n] = parent
                                pos = parent
                            }
                        }
                    }
                }
            }
        }
    }

    private fun teleaSolveQuad(
        flags: ByteArray,
        dist: FloatArray,
        i1: Int,
        valid1: Boolean,
        i2: Int,
        valid2: Boolean,
        known: Byte,
        inf: Float
    ): Float {
        val k1 = valid1 && flags[i1] == known
        val k2 = valid2 && flags[i2] == known
        return if (k1 && k2) {
            val t1 = dist[i1]
            val t2 = dist[i2]
            val diff = t1 - t2
            val disc = 2f - diff * diff
            if (disc >= 0f) {
                val s = (t1 + t2 + sqrt(disc)) * 0.5f
                if (s >= t1 && s >= t2) s else min(t1, t2) + 1f
            } else {
                min(t1, t2) + 1f
            }
        } else if (k1) {
            dist[i1] + 1f
        } else if (k2) {
            dist[i2] + 1f
        } else {
            inf
        }
    }

    private fun teleaSolveEikonal(
        flags: ByteArray,
        dist: FloatArray,
        w: Int,
        h: Int,
        idx: Int,
        px: Int,
        py: Int,
        known: Byte,
        inf: Float
    ): Float {
        val hasL = px > 0
        val hasR = px < w - 1
        val hasU = py > 0
        val hasD = py < h - 1
        val lIdx = if (hasL) idx - 1 else 0
        val rIdx = if (hasR) idx + 1 else 0
        val uIdx = if (hasU) idx - w else 0
        val dIdx = if (hasD) idx + w else 0
        val t0 = teleaSolveQuad(flags, dist, lIdx, hasL, uIdx, hasU, known, inf)
        val t1 = teleaSolveQuad(flags, dist, rIdx, hasR, uIdx, hasU, known, inf)
        val t2 = teleaSolveQuad(flags, dist, lIdx, hasL, dIdx, hasD, known, inf)
        val t3 = teleaSolveQuad(flags, dist, rIdx, hasR, dIdx, hasD, known, inf)
        return min(min(t0, t1), min(t2, t3))
    }

    internal fun pixelLuma(argb: Int): Int {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return (77 * r + 150 * g + 29 * b) ushr 8
    }

    private fun histogramMedian(hist: IntArray, total: Int): Int {
        val target = total / 2
        var acc = 0
        for (v in 0..255) {
            acc += hist[v]
            if (acc > target) return v
        }
        return 255
    }
}
