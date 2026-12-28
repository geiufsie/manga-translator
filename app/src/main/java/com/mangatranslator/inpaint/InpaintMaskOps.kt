package com.mangatranslator.inpaint

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure-Kotlin mask morphology, flat-white background classification, white-halo expansion,
 * feathering, and 512x512 ROI clustering. Kept free of Android framework types for JVM unit tests.
 */
object InpaintMaskOps {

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

    /** Disk erosion with radius [radius] (pixels outside image bounds are treated as false). */
    fun erodeDisk(mask: BooleanArray, w: Int, h: Int, radius: Int): BooleanArray {
        if (radius <= 0 || w <= 0 || h <= 0) return mask.copyOf()
        val offsets = diskOffsets(radius)
        val out = BooleanArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                if (!mask[row + x]) continue
                var keep = true
                for (i in offsets.indices step 2) {
                    val ny = y + offsets[i]
                    val nx = x + offsets[i + 1]
                    if (ny < 0 || ny >= h || nx < 0 || nx >= w || !mask[ny * w + nx]) {
                        keep = false
                        break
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
            for (x in 0 until w) {
                if (!mask[row + x]) continue
                for (i in offsets.indices step 2) {
                    val ny = y + offsets[i]
                    val nx = x + offsets[i + 1]
                    if (ny in 0 until h && nx in 0 until w) {
                        out[ny * w + nx] = true
                    }
                }
            }
        }
        return out
    }

    private fun diskOffsets(radius: Int): IntArray {
        val r2 = radius * radius
        val list = ArrayList<Int>((2 * radius + 1) * (2 * radius + 1) * 2)
        for (dy in -radius..radius) {
            for (dx in -radius..radius) {
                if (dx * dx + dy * dy <= r2) {
                    list.add(dy)
                    list.add(dx)
                }
            }
        }
        return IntArray(list.size) { list[it] }
    }

    /**
     * White-halo-aware mask expansion for complex (`HAYAI`) bubbles:
     * starting from [baseMask], iteratively absorbs contiguous bright white outline pixels
     * (`luma >= lumaThreshold`) up to [maxSteps] pixels outward, then adds [extraMargin] px dilation.
     * When [barrierMask] is provided, neither the halo growth nor [extraMargin] can enter or cross it.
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
        val isBright = BooleanArray(size) { idx ->
            (barrierMask == null || !barrierMask[idx]) && pixelLuma(argbPixels[idx]) >= lumaThreshold
        }
        var cur = if (barrierMask != null) {
            BooleanArray(size) { idx -> baseMask[idx] && !barrierMask[idx] }
        } else {
            baseMask.copyOf()
        }
        repeat(maxSteps) {
            val grown = dilateSquare(cur, w, h, 1)
            var changed = false
            for (i in 0 until size) {
                if (!cur[i] && grown[i] && isBright[i]) {
                    cur[i] = true
                    changed = true
                }
            }
            if (!changed) return@repeat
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
     */
    fun clusterMaskRois(
        mask: BooleanArray,
        w: Int,
        h: Int,
        cropSize: Int = 512,
        minContext: Int = 72
    ): RoiClusteringResult {
        val size = w * h
        val labels = IntArray(size)
        if (size <= 0) return RoiClusteringResult(labels, emptyList())

        val queue = IntArray(size)
        val boxes = ArrayList<IntArray>()
        val compLists = ArrayList<MutableList<Int>>()
        var nextLabel = 0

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
            }
        }

        val maxSpan = cropSize - 2 * minContext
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
        val alpha = FloatArray(w * h)
        if (w <= 0 || h <= 0) return alpha
        for (y in 0 until h) {
            val y0 = max(0, y - 1)
            val y2 = min(h - 1, y + 1)
            val row = y * w
            for (x in 0 until w) {
                val idx = row + x
                if (!ownMask[idx]) continue
                val x0 = max(0, x - 1)
                val x2 = min(w - 1, x + 1)
                var sum = 0
                if (ownMask[y0 * w + x0]) sum++
                if (ownMask[y0 * w + x]) sum++
                if (ownMask[y0 * w + x2]) sum++
                if (ownMask[row + x0]) sum++
                sum++ // ownMask[idx] is true
                if (ownMask[row + x2]) sum++
                if (ownMask[y2 * w + x0]) sum++
                if (ownMask[y2 * w + x]) sum++
                if (ownMask[y2 * w + x2]) sum++
                alpha[idx] = min(1f, (sum / 9f) * 1.5f)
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
