package com.mangatranslator.bubble

import android.graphics.Rect

/**
 * Pure-Kotlin bounding box with optional mask hit-test sampler.
 * Used for JVM-testable nested bubble filtering and outside-text merge guards.
 */
data class BubbleBox(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val maskSampler: ((px: Int, py: Int) -> Boolean)? = null
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val area: Long get() = width.toLong() * height.toLong()
}

/**
 * Shared nested bubble filter for both JP and EN/CN pipelines.
 * Pure Kotlin core so all rules are directly testable on JVM without Android framework stubs.
 */
object NestedBubbleFilter {

    private const val GRID_POINTS_REQUIRED = 5 // Strict majority of 3x3 = 9 points (5/9 >= 55.6%)
    private const val SMALLS_COVERAGE_THRESHOLD = 0.50
    private const val DEFAULT_BRIDGE_OVERLAP_RATIO = 0.15f

    /**
     * Returns the set of indices in [boxes] that should be removed due to nested containment.
     *
     * Rules:
     * 1. Containment requires `small.area < big.area` and >= 5/9 grid points of `small` inside `big`
     *    (sampled via `big.maskSampler` when available, else `big`'s bounding rect).
     * 2. If `big` contains exactly 1 small bubble -> remove the small bubble, keep `big`.
     * 3. If `big` contains >= 2 small bubbles:
     *    - Never keep BOTH `big` and any contained small bubble.
     *    - Build a maximal non-overlapping subset of the contained smalls (greedy by descending area).
     *    - If that disjoint subset has >= 2 bubbles AND covers > 50% of `big.area` ->
     *      remove `big` (and any small bubbles not in the disjoint subset), keep the disjoint smalls.
     *    - Otherwise -> keep `big` and remove ALL contained small bubbles.
     */
    fun findIndicesToRemove(boxes: List<BubbleBox>): Set<Int> {
        if (boxes.size <= 1) return emptySet()

        val removeIndices = mutableSetOf<Int>()
        // Evaluate larger boxes first so outer bubbles decide containment before inner ones
        val orderByAreaDesc = boxes.indices.sortedByDescending { boxes[it].area }

        for (i in orderByAreaDesc) {
            if (i in removeIndices) continue
            val big = boxes[i]
            if (big.area <= 0L) {
                removeIndices.add(i)
                continue
            }

            val containedIndices = mutableListOf<Int>()
            for (j in boxes.indices) {
                if (i == j || j in removeIndices) continue
                val small = boxes[j]
                if (small.area <= 0L) {
                    removeIndices.add(j)
                    continue
                }
                // Strictly require smaller area so equal-area overlapping bubbles never mutually eliminate
                if (small.area >= big.area) continue

                if (countGridPointsInside(small, big) >= GRID_POINTS_REQUIRED) {
                    containedIndices.add(j)
                }
            }

            if (containedIndices.size == 1) {
                // Rule 1: 1 small bubble inside 1 big bubble -> remove small, keep big
                removeIndices.add(containedIndices[0])
            } else if (containedIndices.size >= 2) {
                // Rule 2: 2+ small bubbles inside 1 big bubble -> never keep both big and smalls
                val disjointSmalls = selectMaximalDisjointSubset(containedIndices, boxes)
                val disjointArea = disjointSmalls.sumOf { boxes[it].area }
                if (disjointSmalls.size >= 2 && disjointArea > big.area * SMALLS_COVERAGE_THRESHOLD) {
                    // Keep the non-overlapping smalls; remove big and any overlapping/excluded smalls
                    removeIndices.add(i)
                    val keptSet = disjointSmalls.toSet()
                    for (j in containedIndices) {
                        if (j !in keptSet) removeIndices.add(j)
                    }
                } else {
                    // Smalls overlap heavily or cover <= 50% of big -> keep big, remove all smalls
                    removeIndices.addAll(containedIndices)
                }
            }
        }

        return removeIndices
    }

    /**
     * Checks whether merging outside-text rects [a] and [b] into their bounding union
     * would overlap more than [maxOverlapRatio] (default 15%) of any bubble in [bubbleBoxes].
     */
    fun unionCrossesAnyBubble(
        a: BubbleBox,
        b: BubbleBox,
        bubbleBoxes: List<BubbleBox>,
        maxOverlapRatio: Float = DEFAULT_BRIDGE_OVERLAP_RATIO
    ): Boolean {
        if (bubbleBoxes.isEmpty()) return false
        val uLeft = minOf(a.left, b.left)
        val uTop = minOf(a.top, b.top)
        val uRight = maxOf(a.right, b.right)
        val uBottom = maxOf(a.bottom, b.bottom)
        for (bubble in bubbleBoxes) {
            val bArea = bubble.area
            if (bArea <= 0L) continue
            val iw = (minOf(uRight, bubble.right) - maxOf(uLeft, bubble.left)).coerceAtLeast(0)
            val ih = (minOf(uBottom, bubble.bottom) - maxOf(uTop, bubble.top)).coerceAtLeast(0)
            val interArea = iw.toLong() * ih.toLong()
            if (interArea > bArea * maxOverlapRatio) return true
        }
        return false
    }

    /** Android [Rect] overload of [unionCrossesAnyBubble]. */
    fun unionCrossesAnyBubble(
        a: Rect,
        b: Rect,
        bubbleRects: List<Rect>,
        maxOverlapRatio: Float = DEFAULT_BRIDGE_OVERLAP_RATIO
    ): Boolean {
        if (bubbleRects.isEmpty()) return false
        val uLeft = minOf(a.left, b.left)
        val uTop = minOf(a.top, b.top)
        val uRight = maxOf(a.right, b.right)
        val uBottom = maxOf(a.bottom, b.bottom)
        for (bubble in bubbleRects) {
            val bw = (bubble.right - bubble.left).coerceAtLeast(0)
            val bh = (bubble.bottom - bubble.top).coerceAtLeast(0)
            val bArea = bw.toLong() * bh.toLong()
            if (bArea <= 0L) continue
            val iw = (minOf(uRight, bubble.right) - maxOf(uLeft, bubble.left)).coerceAtLeast(0)
            val ih = (minOf(uBottom, bubble.bottom) - maxOf(uTop, bubble.top)).coerceAtLeast(0)
            val interArea = iw.toLong() * ih.toLong()
            if (interArea > bArea * maxOverlapRatio) return true
        }
        return false
    }

    /**
     * Android [DetectedBubble] adapter: filters nested bubbles using mask alpha sampling
     * (falling back to bounding rect when mask is null/recycled) and returns
     * `Pair(filteredBubbles, removedIndices)`.
     */
    fun filterDetectedBubbles(bubbles: List<DetectedBubble>): Pair<List<DetectedBubble>, Set<Int>> {
        if (bubbles.size <= 1) return bubbles to emptySet()
        val boxes = bubbles.map { b ->
            val r = b.rect
            val mask = b.maskBitmap
            val sampler: ((Int, Int) -> Boolean)? =
                if (mask != null && !mask.isRecycled && r.width() > 0 && r.height() > 0 && mask.width > 0 && mask.height > 0) {
                    { px, py ->
                        val mx = ((px - r.left).toFloat() / r.width() * mask.width).toInt()
                        val my = ((py - r.top).toFloat() / r.height() * mask.height).toInt()
                        mx in 0 until mask.width && my in 0 until mask.height &&
                            (mask.getPixel(mx, my) ushr 24) > 128
                    }
                } else null
            BubbleBox(r.left, r.top, r.right, r.bottom, sampler)
        }
        val removeIndices = findIndicesToRemove(boxes)
        val filtered = bubbles.filterIndexed { idx, _ -> idx !in removeIndices }
        return filtered to removeIndices
    }

    private fun countGridPointsInside(small: BubbleBox, big: BubbleBox): Int {
        var insideCount = 0
        val sampler = big.maskSampler
        for (gy in 0..2) {
            val py = small.top + small.height * (gy + 1) / 4
            for (gx in 0..2) {
                val px = small.left + small.width * (gx + 1) / 4
                val isInside = if (sampler != null) {
                    sampler(px, py)
                } else {
                    px >= big.left && px < big.right && py >= big.top && py < big.bottom
                }
                if (isInside) insideCount++
            }
        }
        return insideCount
    }

    private fun selectMaximalDisjointSubset(indices: List<Int>, boxes: List<BubbleBox>): List<Int> {
        val sorted = indices.sortedByDescending { boxes[it].area }
        val selected = mutableListOf<Int>()
        for (idx in sorted) {
            val candidate = boxes[idx]
            val overlapsSelected = selected.any { keptIdx -> rectsIntersect(candidate, boxes[keptIdx]) }
            if (!overlapsSelected) {
                selected.add(idx)
            }
        }
        return selected
    }

    private fun rectsIntersect(a: BubbleBox, b: BubbleBox): Boolean =
        a.left < b.right && a.right > b.left && a.top < b.bottom && a.bottom > b.top
}
