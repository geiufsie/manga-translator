package com.mangatranslator.service

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect

/**
 * Các hàm thuần túy (pure functions) cho:
 * - Sắp xếp thứ tự đọc manga/comic (topological sort)
 * - Gộp/lọc text block
 * - Average Hash (aHash) cho frame dedup
 * - Các helper geometry
 *
 * Không có state, không cần Context.
 */
object DetectionSortUtils {

    // Frame Dedup

    /**
     * Average Hash (aHash) — mã băm 64-bit đại diện cho bố cục trang.
     * Thu nhỏ ảnh về 8×8, chuyển grayscale, so với trung bình → mã nhị phân.
     * Khoảng cách Hamming ≤ 4 = cùng trang (dù cuộn nhẹ).
     */
    fun calculateAHash(bitmap: Bitmap): Long {
        val small = Bitmap.createScaledBitmap(bitmap, 8, 8, true)
        val pixels = IntArray(64)
        small.getPixels(pixels, 0, 8, 0, 0, 8, 8)
        if (small !== bitmap) small.recycle()
        val grays = IntArray(64) { i ->
            val p = pixels[i]
            (Color.red(p) * 77 + Color.green(p) * 150 + Color.blue(p) * 29) shr 8
        }
        val avg = grays.sum() / 64
        var hash = 0L
        for (i in 0 until 64) if (grays[i] >= avg) hash = hash or (1L shl i)
        return hash
    }

    fun hammingDistance(a: Long, b: Long): Int = java.lang.Long.bitCount(a xor b)

    // Geometry Helpers

    fun rectsIntersectF(a: FloatArray, b: FloatArray): Boolean =
        a[0] < b[2] && a[2] > b[0] && a[1] < b[3] && a[3] > b[1]

    /** Erode a [x1,y1,x2,y2] rect by factor (shorter axis eroded proportionally). */
    fun erodeRectF(rect: FloatArray, factor: Float = 0.05f): FloatArray {
        val w = rect[2] - rect[0]; val h = rect[3] - rect[1]
        if (w <= 0f || h <= 0f) return rect.copyOf()
        val cx = rect[0] + w / 2f;  val cy = rect[1] + h / 2f
        val ew: Float; val eh: Float
        if (w < h) { val ar = w / h; ew = factor * ar; eh = factor }
        else       { val ar = h / w; ew = factor;       eh = factor * ar }
        val nw = w * (1f - ew); val nh = h * (1f - eh)
        return floatArrayOf(cx - nw / 2f, cy - nh / 2f, cx + nw / 2f, cy + nh / 2f)
    }

    fun mergeRangesF(ranges: List<Pair<Float, Float>>): List<Pair<Float, Float>> {
        if (ranges.isEmpty()) return emptyList()
        val sorted = ranges.sortedBy { it.first }
        val merged = mutableListOf<Pair<Float, Float>>()
        var (cur1, cur2) = sorted[0]
        for (i in 1 until sorted.size) {
            val (x1, x2) = sorted[i]
            if (x1 > cur2) { merged.add(cur1 to cur2); cur1 = x1; cur2 = x2 }
            else cur2 = maxOf(cur2, x2)
        }
        merged.add(cur1 to cur2)
        return merged
    }

    /** Tỉ lệ diện tích giao nhau / diện tích rect nhỏ hơn. */
    fun overlapRatio(a: Rect, b: Rect): Float {
        val left   = maxOf(a.left, b.left)
        val top    = maxOf(a.top, b.top)
        val right  = minOf(a.right, b.right)
        val bottom = minOf(a.bottom, b.bottom)
        if (right <= left || bottom <= top) return 0f
        val inter = ((right - left) * (bottom - top)).toFloat()
        val aArea = (a.width() * a.height()).toFloat()
        val bArea = (b.width() * b.height()).toFloat()
        val minArea = minOf(aArea, bArea)
        return if (minArea == 0f) 0f else inter / minArea
    }

    /** Split a sorted list into groups separated by gaps larger than minGap. */
    fun <T> splitByGaps(
        sorted: List<T>,
        getStart: (T) -> Int,
        getEnd: (T) -> Int,
        minGap: Int
    ): List<List<T>> {
        if (sorted.isEmpty()) return emptyList()
        val groups = mutableListOf<MutableList<T>>()
        var current = mutableListOf(sorted[0])
        for (i in 1 until sorted.size) {
            val gap = getStart(sorted[i]) - current.maxOf { getEnd(it) }
            if (gap > minGap) { groups.add(current); current = mutableListOf() }
            current.add(sorted[i])
        }
        groups.add(current)
        return groups
    }

    // Reading Order Sort (Recursive XY-Cut)

    private const val MIN_PANEL_OVERLAP_RATIO = 0.20f
    private val PANEL_EROSION_STEPS  = floatArrayOf(0.03f, 0.08f, 0.15f, 0.25f, 0.35f)
    private val BUBBLE_EROSION_STEPS = floatArrayOf(0.00f, 0.08f, 0.16f, 0.25f, 0.35f)

    /**
     * Sắp xếp thứ tự đọc:
     *   1. Gán bubble vào panel chứa nhiều diện tích bubble nhất (tối thiểu 20% diện tích bubble)
     *   2. Sắp thứ tự panel (và bubble ngoài khung) bằng XY-Cut đệ quy (hỗ trợ cả Manga RTL và Comic LTR)
     *   3. Trong mỗi panel: sắp bubble bằng XY-Cut theo trục đọc + centerX/centerY
     */
    fun sortReadingOrder(
        results: List<OcrResult>,
        panelBoxes: List<Rect>,
        comicMode: Boolean = false,
        webtoonMode: Boolean = false
    ): List<OcrResult> {
        if (results.size <= 1) return results
        val bubbleBBoxes = results.map { r ->
            floatArrayOf(r.rect.left.toFloat(), r.rect.top.toFloat(), r.rect.right.toFloat(), r.rect.bottom.toFloat())
        }
        val panelBBoxes = panelBoxes.map { p ->
            floatArrayOf(p.left.toFloat(), p.top.toFloat(), p.right.toFloat(), p.bottom.toFloat())
        }
        val order = if (webtoonMode) {
            sortWebtoonIndices(bubbleBBoxes)
        } else {
            sortReadingOrderIndices(bubbleBBoxes, panelBBoxes, comicMode)
        }
        return order.map { results[it] }
    }

    /**
     * Vertical top-to-bottom Webtoon reading order: strictly groups bubbles into horizontal bands
     * from top to bottom and orders left-to-right within each band. Ideal for vertical-scroll Korean
     * webtoons/manhwa where speech bubbles stagger down the strip.
     */
    fun sortWebtoonIndices(bubbleBoxes: List<FloatArray>): List<Int> {
        val n = bubbleBoxes.size
        if (n <= 1) return List(n) { it }
        val byTop = (0 until n).sortedWith(compareBy({ bubbleBoxes[it][1] }, { bubbleBoxes[it][0] }))
        val bands = ArrayList<MutableList<Int>>()
        for (idx in byTop) {
            val r = bubbleBoxes[idx]
            val cy = (r[1] + r[3]) * 0.5f
            val h = (r[3] - r[1]).coerceAtLeast(1f)
            val targetBand = bands.lastOrNull()?.takeIf { band ->
                val ref = bubbleBoxes[band[0]]
                val refCy = (ref[1] + ref[3]) * 0.5f
                val refH = (ref[3] - ref[1]).coerceAtLeast(1f)
                val overlapY = minOf(ref[3], r[3]) - maxOf(ref[1], r[1])
                overlapY > minOf(refH, h) * 0.35f || kotlin.math.abs(cy - refCy) <= minOf(refH, h) * 0.45f
            }
            if (targetBand != null) {
                targetBand.add(idx)
            } else {
                bands.add(mutableListOf(idx))
            }
        }
        return bands.flatMap { band -> band.sortedBy { bubbleBoxes[it][0] } }
    }

    /**
     * Pure FloatArray version of [sortReadingOrder] so reading-order logic can be unit-tested on JVM.
     */
    fun sortReadingOrderIndices(
        bubbleBoxes: List<FloatArray>,
        panelBoxes: List<FloatArray>,
        comicMode: Boolean = false
    ): List<Int> {
        val n = bubbleBoxes.size
        if (n <= 1) return List(n) { it }
        if (panelBoxes.isEmpty()) return sortBubbleIndices(bubbleBoxes, comicMode)

        val allPanels = panelBoxes.toMutableList()
        val panelIdx = IntArray(n) { -1 }

        for (ri in 0 until n) {
            val r = bubbleBoxes[ri]
            val rW = (r[2] - r[0]).coerceAtLeast(0f)
            val rH = (r[3] - r[1]).coerceAtLeast(0f)
            val rArea = rW * rH
            if (rArea <= 0f) continue
            var bestPanel = -1
            var bestOverlap = 0f
            for (pi in panelBoxes.indices) {
                val p = panelBoxes[pi]
                val iW = maxOf(0f, minOf(r[2], p[2]) - maxOf(r[0], p[0]))
                val iH = maxOf(0f, minOf(r[3], p[3]) - maxOf(r[1], p[1]))
                val overlap = iW * iH
                if (overlap > bestOverlap) {
                    bestOverlap = overlap
                    bestPanel = pi
                }
            }
            if (bestPanel >= 0 && bestOverlap >= rArea * MIN_PANEL_OVERLAP_RATIO) {
                panelIdx[ri] = bestPanel
            }
        }

        // Treat orphan bubbles (outside all panels) as virtual panels
        val realPanelCount = panelBoxes.size
        for (ri in 0 until n) {
            if (panelIdx[ri] == -1) {
                allPanels.add(bubbleBoxes[ri])
                panelIdx[ri] = allPanels.size - 1
            }
        }

        val sortedPanelOrder = sortPanelIndices(allPanels, comicMode)
        val output = ArrayList<Int>(n)
        for (pi in sortedPanelOrder) {
            val inPanelIndices = (0 until n).filter { panelIdx[it] == pi }
            if (inPanelIndices.isEmpty()) continue
            if (pi < realPanelCount && inPanelIndices.size > 1) {
                val localBoxes = inPanelIndices.map { bubbleBoxes[it] }
                val localOrder = sortBubbleIndices(localBoxes, comicMode)
                for (li in localOrder) output.add(inPanelIndices[li])
            } else {
                output.addAll(inPanelIndices)
            }
        }
        return output
    }

    /**
     * Sort bubbles within a single panel (or panel-less page) using recursive XY-Cut.
     * Splits horizontal bands top→bottom first, then vertical columns RTL (Manga) or LTR (Comic).
     */
    fun sortBubblesInPanel(bubbles: List<OcrResult>, comicMode: Boolean = false): List<OcrResult> {
        if (bubbles.size <= 1) return bubbles
        val bboxes = bubbles.map { b ->
            floatArrayOf(b.rect.left.toFloat(), b.rect.top.toFloat(), b.rect.right.toFloat(), b.rect.bottom.toFloat())
        }
        return sortBubbleIndices(bboxes, comicMode).map { bubbles[it] }
    }

    fun sortBubbleIndices(bboxes: List<FloatArray>, comicMode: Boolean = false): List<Int> =
        xyCutIndices(bboxes, comicMode, BUBBLE_EROSION_STEPS)

    /**
     * Sort panel indices via recursive XY-Cut (cycle-free, supports both Manga RTL and Comic LTR).
     */
    fun sortPanelIndices(bboxes: List<FloatArray>, comicMode: Boolean = false): List<Int> =
        xyCutIndices(bboxes, comicMode, PANEL_EROSION_STEPS)

    private fun xyCutIndices(
        bboxes: List<FloatArray>,
        comicMode: Boolean,
        erosionSteps: FloatArray
    ): List<Int> {
        val n = bboxes.size
        if (n <= 1) return List(n) { it }

        fun partition(indices: List<Int>): List<Int> {
            if (indices.size <= 1) return indices

            for (erode in erosionSteps) {
                val cur = if (erode > 0f) {
                    indices.associateWith { erodeRectF(bboxes[it], erode) }
                } else {
                    indices.associateWith { bboxes[it] }
                }

                // 1. Horizontal cut (Y-Cut): top -> bottom bands
                val yRanges = mergeRangesF(indices.map { idx ->
                    val r = cur.getValue(idx); r[1] to r[3]
                })
                if (yRanges.size > 1) {
                    val groups = Array(yRanges.size) { mutableListOf<Int>() }
                    for (idx in indices) {
                        val r = cur.getValue(idx)
                        val cy = (r[1] + r[3]) * 0.5f
                        val band = yRanges.indexOfFirst { (y1, y2) -> cy in y1..y2 }
                            .let { found ->
                                if (found >= 0) found else yRanges.indices.minBy { bi ->
                                    val (y1, y2) = yRanges[bi]
                                    kotlin.math.abs(cy - (y1 + y2) * 0.5f)
                                }
                            }
                        groups[band].add(idx)
                    }
                    val nonEmpty = groups.filter { it.isNotEmpty() }
                    if (nonEmpty.size > 1) {
                        return nonEmpty.flatMap { partition(it) }
                    }
                }

                // 2. Vertical cut (X-Cut): Right -> Left (Manga) or Left -> Right (Comic)
                val rawXRanges = mergeRangesF(indices.map { idx ->
                    val r = cur.getValue(idx); r[0] to r[2]
                })
                if (rawXRanges.size > 1) {
                    val xRanges = if (comicMode) rawXRanges else rawXRanges.reversed()
                    val groups = Array(xRanges.size) { mutableListOf<Int>() }
                    for (idx in indices) {
                        val r = cur.getValue(idx)
                        val cx = (r[0] + r[2]) * 0.5f
                        val col = xRanges.indexOfFirst { (x1, x2) -> cx in x1..x2 }
                            .let { found ->
                                if (found >= 0) found else xRanges.indices.minBy { ci ->
                                    val (x1, x2) = xRanges[ci]
                                    kotlin.math.abs(cx - (x1 + x2) * 0.5f)
                                }
                            }
                        groups[col].add(idx)
                    }
                    val nonEmpty = groups.filter { it.isNotEmpty() }
                    if (nonEmpty.size > 1) {
                        return nonEmpty.flatMap { partition(it) }
                    }
                }
            }

            // Fallback for pinwheel / deeply overlapping layouts: band by centerY, then sort RTL/LTR by centerX
            val heights = indices.map { (bboxes[it][3] - bboxes[it][1]).coerceAtLeast(1f) }.sorted()
            val bandTol = (heights[heights.size / 2] * 0.5f).coerceAtLeast(1f)
            val byCy = indices.sortedBy { (bboxes[it][1] + bboxes[it][3]) * 0.5f }
            val bands = mutableListOf<MutableList<Int>>()
            for (idx in byCy) {
                val cy = (bboxes[idx][1] + bboxes[idx][3]) * 0.5f
                val band = bands.lastOrNull()?.takeIf { existing ->
                    val ref = bboxes[existing[0]]
                    val refCy = (ref[1] + ref[3]) * 0.5f
                    kotlin.math.abs(cy - refCy) <= bandTol
                }
                if (band != null) band.add(idx) else bands.add(mutableListOf(idx))
            }
            return bands.flatMap { band ->
                band.sortedBy { idx ->
                    val cx = (bboxes[idx][0] + bboxes[idx][2]) * 0.5f
                    if (comicMode) cx else -cx
                }
            }
        }

        return partition(List(n) { it })
    }

    // Text Block Dedup/Merge

    /**
     * Gộp các text block gần nhau thành 1.
     * Union-Find: block nào cách nhau < gapPx pixel đều được gộp chung.
     */
    fun deduplicateBlocks(blocks: List<Pair<Rect, String>>): List<Pair<Rect, String>> {
        val keep = mutableListOf<Pair<Rect, String>>()
        for (b in blocks) {
            val duplicate = keep.find { overlapRatio(b.first, it.first) > 0.5f }
            if (duplicate == null) {
                keep.add(b)
            } else {
                if (b.second.length > duplicate.second.length) {
                    keep.remove(duplicate)
                    keep.add(b)
                }
            }
        }
        return keep
    }

    fun mergeNearbyBlocks(
        blocks: List<Pair<Rect, String>>,
        gapPx: Int = 25
    ): List<Pair<Rect, String>> {
        if (blocks.size <= 1) return blocks
        val n = blocks.size
        val parent = IntArray(n) { it }
        fun find(i: Int): Int {
            var x = i
            while (parent[x] != x) { parent[x] = parent[parent[x]]; x = parent[x] }
            return x
        }
        for (i in 0 until n) {
            for (j in i + 1 until n) {
                val a = blocks[i].first; val b = blocks[j].first
                val hGap = maxOf(0, maxOf(a.left, b.left) - minOf(a.right, b.right))
                val vGap = maxOf(0, maxOf(a.top, b.top) - minOf(a.bottom, b.bottom))
                if (hGap < gapPx && vGap < gapPx) parent[find(i)] = find(j)
            }
        }
        val groups = mutableMapOf<Int, MutableList<Int>>()
        for (i in 0 until n) groups.getOrPut(find(i)) { mutableListOf() }.add(i)
        return groups.values.map { indices ->
            val sorted = indices.sortedWith(
                compareByDescending<Int> { blocks[it].first.left }
                    .thenBy { blocks[it].first.top }
            )
            val merged = Rect(
                indices.minOf { blocks[it].first.left },
                indices.minOf { blocks[it].first.top },
                indices.maxOf { blocks[it].first.right },
                indices.maxOf { blocks[it].first.bottom }
            )
            val uniqueParts = sorted.map { blocks[it].second.trim() }.filter { it.isNotBlank() }.distinct()
            val joined = uniqueParts.fold("") { acc, part ->
                if (acc.endsWith("-")) acc.dropLast(1) + part.trimStart()
                else acc + part
            }
            Pair(merged, joined)
        }
    }
}
