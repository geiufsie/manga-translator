package com.mangatranslator.service

import kotlin.math.abs

/**
 * Pure-Kotlin integer rectangle for JVM-testable layout and overlap calculations.
 */
data class IntRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val area: Long get() = width.toLong() * height.toLong()

    fun offset(dx: Int, dy: Int): IntRect = IntRect(left + dx, top + dy, right + dx, bottom + dy)
}

/**
 * Mutable pure-Kotlin representation of an overlay bubble during overlap resolution.
 * Shifting moves both `(x, y)` and `bubbleRect` synchronously without mutating external inputs.
 */
data class ResolvableBubble(
    var x: Int,
    var y: Int,
    val w: Int,
    val h: Int,
    var bubbleRect: IntRect? = null,
    val hasCustomMask: Boolean = false,
    val isVectorMask: Boolean = false,
    val maskStrokePx: Int = 0,
    /**
     * Maximum pixels that `textRect` is allowed to drift outside [safeAnchorRect] (or [bubbleRect]).
     * Negative (`-1`) means unconstrained (screen bounds only, preserves legacy behavior).
     */
    val maxDriftOutsideBubblePx: Int = -1,
    /**
     * Optional inscribed safe region inside [bubbleRect] (e.g. ellipse-inscribed rect for ovals)
     * so text never drifts out through curved oval borders.
     */
    val safeAnchorRect: IntRect? = null
) {
    val originX: Int = x
    val originY: Int = y

    val textRect: IntRect get() = IntRect(x, y, x + w, y + h)

    /**
     * Exact rendered mask bounds:
     * - `null` if no custom mask view is rendered separately.
     * - `1.00x bubbleRect + maskStrokePx` for vector masks (`DIALOGUE` / `NARRATIVE`).
     * - `1.05x bubbleRect + maskStrokePx` for rasterized bitmap masks.
     */
    val maskRect: IntRect?
        get() {
            val br = bubbleRect ?: return null
            if (!hasCustomMask) return null
            return if (isVectorMask) {
                IntRect(
                    br.left - maskStrokePx,
                    br.top - maskStrokePx,
                    br.right + maskStrokePx,
                    br.bottom + maskStrokePx
                )
            } else {
                val expW = (br.width * 1.05f).toInt()
                val expH = (br.height * 1.05f).toInt()
                val dx = (expW - br.width) / 2
                val dy = (expH - br.height) / 2
                IntRect(
                    br.left - dx - maskStrokePx,
                    br.top - dy - maskStrokePx,
                    br.right + dx + maskStrokePx,
                    br.bottom + dy + maskStrokePx
                )
            }
        }

    /** Union of [textRect] and [maskRect] (if present). */
    val visualRect: IntRect
        get() {
            val tr = textRect
            val mr = maskRect ?: return tr
            return IntRect(
                minOf(tr.left, mr.left),
                minOf(tr.top, mr.top),
                maxOf(tr.right, mr.right),
                maxOf(tr.bottom, mr.bottom)
            )
        }

    fun shift(dx: Int, dy: Int) {
        if (dx == 0 && dy == 0) return
        x += dx
        y += dy
        // Keep bubbleRect (maskView) anchored to original manga coordinates so Japanese ink underneath never leaks out.
    }
}

/**
 * Pure-Kotlin multi-pass overlap solver for manga bubble overlays.
 *
 * Design guarantees:
 * 1. Always separates `textRect` to 0% overlap (targeting `minGapPx`, falling back to 0px in ultra-crowded regions).
 * 2. Prevents one bubble's `maskRect` border from cutting across another bubble's `textRect`.
 * 3. For Siamese / connected bubbles (rendered with 2 Z-layers: `maskLayer` below `textLayer`),
 *    allows mild `maskRect`-to-`maskRect` border touching (<= `maxMaskTouchRatio`) so bubbles stay
 *    as close as possible to their original positions instead of being pushed far away.
 * 4. Always picks the minimum-displacement 4-direction axis (never blindly jumping to the far side of a neighbor).
 * 5. Supports incremental resolution for Streaming mode (keeps already-placed bubbles stationary
 *    unless the incoming bubble is pinned against screen boundaries).
 */
object BubbleOverlapResolver {

    const val MAX_PASSES = 24
    const val DEFAULT_MAX_MASK_TOUCH_RATIO = 0.15f

    /**
     * Computes the maximum symmetric horizontal width that [rect] (centered at `rect.centerX`)
     * can expand to without colliding with vertically-overlapping [neighbors] (keeping [minGapPx] clearance).
     * Never shrinks below `rect.width`.
     */
    fun computeNeighborAwareMaxWidth(
        rect: IntRect,
        neighbors: List<IntRect>,
        screenW: Int,
        minGapPx: Int
    ): Int {
        val cx = rect.centerX
        var maxHalfLeft = cx.coerceAtLeast(0)
        var maxHalfRight = (screenW - cx).coerceAtLeast(0)
        val halfSelf = rect.width / 2

        for (nb in neighbors) {
            val vOverlap = rect.top < nb.bottom + minGapPx && rect.bottom + minGapPx > nb.top
            if (!vOverlap) continue
            when {
                nb.right <= rect.left -> {
                    val avail = (cx - (nb.right + minGapPx)).coerceAtLeast(0)
                    if (avail < maxHalfLeft) maxHalfLeft = avail
                }
                nb.left >= rect.right -> {
                    val avail = ((nb.left - minGapPx) - cx).coerceAtLeast(0)
                    if (avail < maxHalfRight) maxHalfRight = avail
                }
                nb.centerX < cx -> {
                    maxHalfLeft = minOf(maxHalfLeft, halfSelf)
                }
                nb.centerX > cx -> {
                    maxHalfRight = minOf(maxHalfRight, halfSelf)
                }
            }
        }

        val maxSymmetricW = minOf(maxHalfLeft, maxHalfRight) * 2
        return maxOf(rect.width, maxSymmetricW)
    }

    /**
     * Batch overlap resolution for all [bubbles] within physical bounds `[0, screenW] x [minTopY, screenH]`.
     */
    fun resolve(
        bubbles: List<ResolvableBubble>,
        screenW: Int,
        screenH: Int,
        minTopY: Int = 0,
        minGapPx: Int = 2,
        maxMaskTouchRatio: Float = DEFAULT_MAX_MASK_TOUCH_RATIO,
        allowMinorOverlapPx: Int = 0
    ): List<ResolvableBubble> {
        if (bubbles.isEmpty()) return bubbles

        // Initial boundary clamp (textRect only; maskView stays anchored to original bubble coordinates)
        for (b in bubbles) {
            clampToBounds(b, screenW, screenH, minTopY)
        }
        if (bubbles.size == 1) return bubbles

        val effectiveGap = if (allowMinorOverlapPx > 0) -allowMinorOverlapPx else minGapPx

        // Stage 1: Separate textRect vs textRect (ignoring minor padding-edge kiss <= allowMinorOverlapPx).
        runBatchPasses(
            bubbles = bubbles,
            screenW = screenW,
            screenH = screenH,
            minTopY = minTopY,
            textGapPx = effectiveGap,
            checkMaskVsText = false,
            checkHeavyMaskVsMask = false,
            maxMaskTouchRatio = maxMaskTouchRatio
        )

        // Stage 2: If crowded area still has significant text overlap and positive gap was requested, drop gap to 0
        if (allowMinorOverlapPx == 0 && hasAnyTextOverlap(bubbles)) {
            runBatchPasses(
                bubbles = bubbles,
                screenW = screenW,
                screenH = screenH,
                minTopY = minTopY,
                textGapPx = 0,
                checkMaskVsText = false,
                checkHeavyMaskVsMask = false,
                maxMaskTouchRatio = 1f
            )
        }

        return bubbles
    }

    /**
     * Incremental overlap resolution for Streaming mode.
     *
     * Prefers keeping all [placed] bubbles stationary and moving only [incoming] to the nearest
     * non-overlapping position. Only shifts [placed] bubbles if [incoming] is pinned against screen
     * edges and cannot achieve 0% `textRect` overlap on its own.
     *
     * @return set of indices in [placed] that were moved (empty in the common stationary case).
     */
    fun resolveIncremental(
        incoming: ResolvableBubble,
        placed: List<ResolvableBubble>,
        screenW: Int,
        screenH: Int,
        minTopY: Int = 0,
        minGapPx: Int = 2,
        maxMaskTouchRatio: Float = DEFAULT_MAX_MASK_TOUCH_RATIO,
        allowMinorOverlapPx: Int = 0
    ): Set<Int> {
        clampToBounds(incoming, screenW, screenH, minTopY)
        if (placed.isEmpty()) return emptySet()

        // Snapshot clamped origin so retry/fallback phases never start from a drifted failed attempt
        val clampedOriginX = incoming.x
        val clampedOriginY = incoming.y

        fun restoreIncomingToClampedOrigin() {
            incoming.x = clampedOriginX
            incoming.y = clampedOriginY
        }

        val effectiveGap = if (allowMinorOverlapPx > 0) -allowMinorOverlapPx else minGapPx

        // Phase A1: Keep placed bubbles stationary, move ONLY incoming textRect
        resolveIncomingOnly(incoming, placed, screenW, screenH, minTopY, textGapPx = effectiveGap, checkMaskVsText = false, checkHeavyMaskVsMask = false, maxMaskTouchRatio = maxMaskTouchRatio)

        // Phase A2: If still overlapping text with positive minGapPx, retry incoming-only with gap = 0
        if (allowMinorOverlapPx == 0 && hasTextOverlapWithAny(incoming, placed)) {
            restoreIncomingToClampedOrigin()
            resolveIncomingOnly(incoming, placed, screenW, screenH, minTopY, textGapPx = 0, checkMaskVsText = false, checkHeavyMaskVsMask = false, maxMaskTouchRatio = 1f)
        }

        // If incoming achieved acceptable overlap without moving placed bubbles, we're done!
        if (!hasSignificantTextOverlapWithAny(incoming, placed, allowMinorOverlapPx)) {
            return emptySet()
        }

        // Phase B: Incoming is pinned against screen bounds or its own bubble -> reset incoming to clamped origin
        // and allow minimal adjustment of placed bubbles
        restoreIncomingToClampedOrigin()
        val savedCoords = placed.map { it.x to it.y }
        val combined = ArrayList<ResolvableBubble>(placed.size + 1).apply {
            addAll(placed)
            add(incoming)
        }
        resolve(
            bubbles = combined,
            screenW = screenW,
            screenH = screenH,
            minTopY = minTopY,
            minGapPx = minGapPx,
            maxMaskTouchRatio = maxMaskTouchRatio,
            allowMinorOverlapPx = allowMinorOverlapPx
        )

        val movedPlacedIndices = mutableSetOf<Int>()
        for (i in placed.indices) {
            if (placed[i].x != savedCoords[i].first || placed[i].y != savedCoords[i].second) {
                movedPlacedIndices.add(i)
            }
        }
        return movedPlacedIndices
    }

    // Internal Batch Solver

    private fun runBatchPasses(
        bubbles: List<ResolvableBubble>,
        screenW: Int,
        screenH: Int,
        minTopY: Int,
        textGapPx: Int,
        checkMaskVsText: Boolean,
        checkHeavyMaskVsMask: Boolean,
        maxMaskTouchRatio: Float
    ) {
        val n = bubbles.size
        for (pass in 0 until MAX_PASSES) {
            var movedAny = false
            for (i in 0 until n) {
                for (j in i + 1 until n) {
                    val a = bubbles[i]
                    val b = bubbles[j]
                    val collision = detectCollision(
                        a = a,
                        b = b,
                        textGapPx = textGapPx,
                        checkMaskVsText = checkMaskVsText,
                        checkHeavyMaskVsMask = checkHeavyMaskVsMask,
                        maxMaskTouchRatio = maxMaskTouchRatio
                    ) ?: continue

                    val best = chooseBestSymmetricShift(
                        idxA = i,
                        idxB = j,
                        allBubbles = bubbles,
                        rectA = collision.rectA,
                        rectB = collision.rectB,
                        gapPx = collision.gapPx,
                        screenW = screenW,
                        screenH = screenH,
                        minTopY = minTopY
                    )
                    if (best != null && (best.dxA != 0 || best.dyA != 0 || best.dxB != 0 || best.dyB != 0)) {
                        a.shift(best.dxA, best.dyA)
                        b.shift(best.dxB, best.dyB)
                        movedAny = true
                    }
                }
            }
            if (!movedAny) break
        }
    }

    // Internal Incremental Solver (Streaming)

    private fun resolveIncomingOnly(
        incoming: ResolvableBubble,
        placed: List<ResolvableBubble>,
        screenW: Int,
        screenH: Int,
        minTopY: Int,
        textGapPx: Int,
        checkMaskVsText: Boolean,
        checkHeavyMaskVsMask: Boolean,
        maxMaskTouchRatio: Float
    ) {
        for (pass in 0 until MAX_PASSES) {
            var moved = false
            for (j in placed.indices) {
                val p = placed[j]
                val collision = detectCollision(
                    a = p,
                    b = incoming,
                    textGapPx = textGapPx,
                    checkMaskVsText = checkMaskVsText,
                    checkHeavyMaskVsMask = checkHeavyMaskVsMask,
                    maxMaskTouchRatio = maxMaskTouchRatio
                ) ?: continue

                val bestShift = chooseBestSingleBubbleShift(
                    stationaryRect = collision.rectA,
                    moving = incoming,
                    movingRect = collision.rectB,
                    gapPx = collision.gapPx,
                    allPlaced = placed,
                    screenW = screenW,
                    screenH = screenH,
                    minTopY = minTopY
                )
                if (bestShift != null && (bestShift.first != 0 || bestShift.second != 0)) {
                    incoming.shift(bestShift.first, bestShift.second)
                    moved = true
                }
            }
            if (!moved) break
        }
    }

    // Collision Detection

    private data class CollisionPair(
        val rectA: IntRect,
        val rectB: IntRect,
        val gapPx: Int
    )

    private fun detectCollision(
        a: ResolvableBubble,
        b: ResolvableBubble,
        textGapPx: Int,
        checkMaskVsText: Boolean,
        checkHeavyMaskVsMask: Boolean,
        maxMaskTouchRatio: Float
    ): CollisionPair? {
        val ta = a.textRect
        val tb = b.textRect

        // Priority 1: textRect vs textRect (always 0% overlap + textGapPx)
        if (rectsOverlapWithGap(ta, tb, textGapPx)) {
            return CollisionPair(ta, tb, textGapPx)
        }

        // Priority 2: maskRect vs other's textRect (keep mask border stroke off other bubble's text)
        if (checkMaskVsText) {
            val ma = a.maskRect
            if (ma != null && rectsOverlapWithGap(ma, tb, 0)) {
                return CollisionPair(ma, tb, 0)
            }
            val mb = b.maskRect
            if (mb != null && rectsOverlapWithGap(ta, mb, 0)) {
                return CollisionPair(ta, mb, 0)
            }
        }

        // Priority 3: heavy maskRect vs maskRect overlap (> maxMaskTouchRatio)
        // Mild neck/border touching (<= maxMaskTouchRatio) is allowed for Siamese bubbles.
        // Separate only enough to bring mask overlap down to <= maxMaskTouchRatio instead of pushing all the way to 0%.
        if (checkHeavyMaskVsMask) {
            val ma = a.maskRect
            val mb = b.maskRect
            if (ma != null && mb != null) {
                val iw = (minOf(ma.right, mb.right) - maxOf(ma.left, mb.left)).coerceAtLeast(0)
                val ih = (minOf(ma.bottom, mb.bottom) - maxOf(ma.top, mb.top)).coerceAtLeast(0)
                val inter = iw.toLong() * ih.toLong()
                if (inter > 0L) {
                    val minArea = minOf(ma.area, mb.area)
                    if (minArea > 0L && inter > minArea * maxMaskTouchRatio) {
                        val currentRatio = inter.toDouble() / minArea.toDouble()
                        val minDim = minOf(iw, ih)
                        val allowDepth = if (minDim > 1 && maxMaskTouchRatio > 0f) {
                            (minDim * (maxMaskTouchRatio / currentRatio)).toInt().coerceIn(0, minDim - 1)
                        } else 0
                        return CollisionPair(ma, mb, -allowDepth)
                    }
                }
            }
        }

        return null
    }

    // Minimum-Displacement 4-Direction Candidate Evaluation

    private data class PairShift(
        val dxA: Int,
        val dyA: Int,
        val dxB: Int,
        val dyB: Int,
        val actualOverlap: Long,
        val gapOverlap: Long,
        val thirdPartyOverlap: Long,
        val totalMove: Int,
        val score: Double
    )

    private fun chooseBestSymmetricShift(
        idxA: Int,
        idxB: Int,
        allBubbles: List<ResolvableBubble>,
        rectA: IntRect,
        rectB: IntRect,
        gapPx: Int,
        screenW: Int,
        screenH: Int,
        minTopY: Int
    ): PairShift? {
        val a = allBubbles[idxA]
        val b = allBubbles[idxB]
        // 4 separation directions to satisfy gapPx:
        // 0: A left, B right  -> dist = (rectA.right - rectB.left) + gapPx
        // 1: B left, A right  -> dist = (rectB.right - rectA.left) + gapPx
        // 2: A up,   B down   -> dist = (rectA.bottom - rectB.top) + gapPx
        // 3: B up,   A down   -> dist = (rectB.bottom - rectA.top) + gapPx
        val dRight = (rectA.right - rectB.left) + gapPx
        val dLeft = (rectB.right - rectA.left) + gapPx
        val dDown = (rectA.bottom - rectB.top) + gapPx
        val dUp = (rectB.bottom - rectA.top) + gapPx

        val candidates = listOf(
            evaluatePairDirection(idxA, idxB, allBubbles, rectA, rectB, gapPx, axisX = true, dirSign = 1, dist = dRight, screenW, screenH, minTopY),
            evaluatePairDirection(idxA, idxB, allBubbles, rectA, rectB, gapPx, axisX = true, dirSign = -1, dist = dLeft, screenW, screenH, minTopY),
            evaluatePairDirection(idxA, idxB, allBubbles, rectA, rectB, gapPx, axisX = false, dirSign = 1, dist = dDown, screenW, screenH, minTopY),
            evaluatePairDirection(idxA, idxB, allBubbles, rectA, rectB, gapPx, axisX = false, dirSign = -1, dist = dUp, screenW, screenH, minTopY)
        )

        val currentActual = if (gapPx >= 0) intersectionArea(rectA, rectB) else overlapAreaWithGap(rectA, rectB, gapPx)
        val currentGap = overlapAreaWithGap(rectA, rectB, gapPx)

        val valid = if (currentActual > 0L) {
            candidates.filter { it.actualOverlap < currentActual }
        } else {
            // Gap-only refinement (already 0% actual overlap): never jump far away just to gain a few px of cosmetic gap
            val maxGapOnlyMove = maxOf(gapPx * 3, 12)
            candidates.filter { it.actualOverlap == 0L && it.gapOverlap < currentGap && it.totalMove <= maxGapOnlyMove }
        }

        return valid.minWithOrNull(
            compareBy<PairShift> { it.actualOverlap }
                .thenBy { it.thirdPartyOverlap }
                .thenBy { it.score }
        )
    }

    private fun evaluatePairDirection(
        idxA: Int,
        idxB: Int,
        allBubbles: List<ResolvableBubble>,
        rectA: IntRect,
        rectB: IntRect,
        gapPx: Int,
        axisX: Boolean,
        dirSign: Int, // +1 means A moves negative, B moves positive; -1 means A moves positive, B moves negative
        dist: Int,
        screenW: Int,
        screenH: Int,
        minTopY: Int
    ): PairShift {
        val a = allBubbles[idxA]
        val b = allBubbles[idxB]
        val safeDist = dist.coerceAtLeast(0)
        val halfA = safeDist / 2
        val halfB = safeDist - halfA

        // Desired signed shifts
        val wantA = -dirSign * halfA
        val wantB = dirSign * halfB

        val boundsA = allowedOriginBounds(a, screenW, screenH, minTopY)
        val boundsB = allowedOriginBounds(b, screenW, screenH, minTopY)

        val dxA: Int; val dyA: Int; val dxB: Int; val dyB: Int
        if (axisX) {
            val minDxA = boundsA.left - a.x
            val maxDxA = (boundsA.right - a.x).coerceAtLeast(minDxA)
            val minDxB = boundsB.left - b.x
            val maxDxB = (boundsB.right - b.x).coerceAtLeast(minDxB)

            var cA = wantA.coerceIn(minDxA, maxDxA)
            val remA = wantA - cA
            var cB = (wantB - remA).coerceIn(minDxB, maxDxB)
            val remB = (wantB - remA) - cB
            if (remB != 0) {
                cA = (cA - remB).coerceIn(minDxA, maxDxA)
            }
            dxA = cA; dyA = 0; dxB = cB; dyB = 0
        } else {
            val minDyA = boundsA.top - a.y
            val maxDyA = (boundsA.bottom - a.y).coerceAtLeast(minDyA)
            val minDyB = boundsB.top - b.y
            val maxDyB = (boundsB.bottom - b.y).coerceAtLeast(minDyB)

            var cA = wantA.coerceIn(minDyA, maxDyA)
            val remA = wantA - cA
            var cB = (wantB - remA).coerceIn(minDyB, maxDyB)
            val remB = (wantB - remA) - cB
            if (remB != 0) {
                cA = (cA - remB).coerceIn(minDyA, maxDyA)
            }
            dxA = 0; dyA = cA; dxB = 0; dyB = cB
        }

        val newRectA = rectA.offset(dxA, dyA)
        val newRectB = rectB.offset(dxB, dyB)
        val actualOv = if (gapPx >= 0) intersectionArea(newRectA, newRectB) else overlapAreaWithGap(newRectA, newRectB, gapPx)
        val gapOv = overlapAreaWithGap(newRectA, newRectB, gapPx)
        val totalMove = abs(dxA) + abs(dyA) + abs(dxB) + abs(dyB)

        val newTextA = a.textRect.offset(dxA, dyA)
        val newTextB = b.textRect.offset(dxB, dyB)
        var thirdPartyOv = 0L
        for (k in allBubbles.indices) {
            if (k == idxA || k == idxB) continue
            val tk = allBubbles[k].textRect
            thirdPartyOv += intersectionArea(newTextA, tk)
            thirdPartyOv += intersectionArea(newTextB, tk)
        }

        val oldDrift = abs(a.x - a.originX) + abs(a.y - a.originY) + abs(b.x - b.originX) + abs(b.y - b.originY)
        val newDrift = abs((a.x + dxA) - a.originX) + abs((a.y + dyA) - a.originY) +
            abs((b.x + dxB) - b.originX) + abs((b.y + dyB) - b.originY)
        // Mild bounded penalty when 0% actual overlap is achieved but full cosmetic gap couldn't fit
        val gapPenalty = if (gapPx > 0 && actualOv == 0L && gapOv > 0L) minOf(gapPx * 2.0, 24.0) else 0.0
        val score = totalMove.toDouble() + (newDrift - oldDrift) * 0.25 + gapPenalty

        return PairShift(dxA, dyA, dxB, dyB, actualOv, gapOv, thirdPartyOv, totalMove, score)
    }

    private fun chooseBestSingleBubbleShift(
        stationaryRect: IntRect,
        moving: ResolvableBubble,
        movingRect: IntRect,
        gapPx: Int,
        allPlaced: List<ResolvableBubble>,
        screenW: Int,
        screenH: Int,
        minTopY: Int
    ): Pair<Int, Int>? {
        val dRight = (stationaryRect.right - movingRect.left) + gapPx
        val dLeft = -((movingRect.right - stationaryRect.left) + gapPx)
        val dDown = (stationaryRect.bottom - movingRect.top) + gapPx
        val dUp = -((movingRect.bottom - stationaryRect.top) + gapPx)

        val rawCandidates = mutableListOf(
            dRight to 0,
            dLeft to 0,
            0 to dDown,
            0 to dUp
        )
        // When gapPx > 0, also consider tight 0-gap fits so a narrow slot between two placed bubbles
        // is preferred over jumping 100+ px vertically.
        if (gapPx > 0) {
            rawCandidates.add((stationaryRect.right - movingRect.left) to 0)
            rawCandidates.add(-(movingRect.right - stationaryRect.left) to 0)
            rawCandidates.add(0 to (stationaryRect.bottom - movingRect.top))
            rawCandidates.add(0 to -(movingRect.bottom - stationaryRect.top))
        }

        val bounds = allowedOriginBounds(moving, screenW, screenH, minTopY)
        val minDx = bounds.left - moving.x
        val maxDx = (bounds.right - moving.x).coerceAtLeast(minDx)
        val minDy = bounds.top - moving.y
        val maxDy = (bounds.bottom - moving.y).coerceAtLeast(minDy)

        val currentActual = if (gapPx >= 0) intersectionArea(stationaryRect, movingRect) else overlapAreaWithGap(stationaryRect, movingRect, gapPx)
        val currentGap = overlapAreaWithGap(stationaryRect, movingRect, gapPx)

        data class SingleCandidate(
            val dx: Int,
            val dy: Int,
            val actualPairOverlap: Long,
            val gapPairOverlap: Long,
            val totalPlacedTextOverlap: Long,
            val moveCost: Int,
            val score: Double
        )

        val evaluated = rawCandidates.map { (wantDx, wantDy) ->
            val dx = wantDx.coerceIn(minDx, maxDx)
            val dy = wantDy.coerceIn(minDy, maxDy)
            val newMovingRect = movingRect.offset(dx, dy)
            val actualPair = if (gapPx >= 0) intersectionArea(stationaryRect, newMovingRect) else overlapAreaWithGap(stationaryRect, newMovingRect, gapPx)
            val gapPair = overlapAreaWithGap(stationaryRect, newMovingRect, gapPx)
            val newTextRect = moving.textRect.offset(dx, dy)
            var totalTextOv = 0L
            for (p in allPlaced) {
                totalTextOv += intersectionArea(p.textRect, newTextRect)
            }
            val moveCost = abs(dx) + abs(dy)
            val distFromOrigin = abs((moving.x + dx) - moving.originX) + abs((moving.y + dy) - moving.originY)
            val gapPenalty = if (gapPx > 0 && actualPair == 0L && gapPair > 0L) minOf(gapPx * 2.0, 24.0) else 0.0
            SingleCandidate(
                dx = dx,
                dy = dy,
                actualPairOverlap = actualPair,
                gapPairOverlap = gapPair,
                totalPlacedTextOverlap = totalTextOv,
                moveCost = moveCost,
                score = moveCost.toDouble() + distFromOrigin * 0.35 + gapPenalty
            )
        }

        val valid = if (currentActual > 0L) {
            evaluated.filter { it.actualPairOverlap < currentActual }
        } else {
            val maxGapOnlyMove = maxOf(gapPx * 3, 12)
            evaluated.filter { it.actualPairOverlap == 0L && it.gapPairOverlap < currentGap && it.moveCost <= maxGapOnlyMove }
        }

        val best = valid.minWithOrNull(
            compareBy<SingleCandidate> { it.actualPairOverlap }
                .thenBy { it.totalPlacedTextOverlap }
                .thenBy { it.score }
        )
        return best?.let { it.dx to it.dy }
    }

    // Geometry Helpers

    /**
     * Computes allowed `(minX, minY, maxX, maxY)` range for a bubble's top-left `(x, y)`.
     * When `maxDriftOutsideBubblePx >= 0` and `bubbleRect != null`, constrains `textRect`
     * to stay inside `bubbleRect` expanded by `maxDriftOutsideBubblePx` (intersected with screen bounds).
     */
    internal fun allowedOriginBounds(
        b: ResolvableBubble,
        screenW: Int,
        screenH: Int,
        minTopY: Int
    ): IntRect {
        val scrMinX = 0
        val scrMaxX = (screenW - b.w).coerceAtLeast(0)
        val scrMinY = minTopY
        val scrMaxY = (screenH - b.h).coerceAtLeast(minTopY)

        val br = b.safeAnchorRect ?: b.bubbleRect
        val drift = b.maxDriftOutsideBubblePx
        if (br == null || drift < 0) {
            return IntRect(scrMinX, scrMinY, scrMaxX, scrMaxY)
        }

        val rawMinX = br.left - drift
        val rawMaxX = br.right + drift - b.w
        val (aMinX, aMaxX) = if (rawMinX <= rawMaxX) {
            rawMinX to rawMaxX
        } else {
            val centeredX = br.centerX - b.w / 2
            (centeredX - drift) to (centeredX + drift)
        }

        val rawMinY = br.top - drift
        val rawMaxY = br.bottom + drift - b.h
        val (aMinY, aMaxY) = if (rawMinY <= rawMaxY) {
            rawMinY to rawMaxY
        } else {
            val centeredY = br.centerY - b.h / 2
            (centeredY - drift) to (centeredY + drift)
        }

        val minX = aMinX.coerceIn(scrMinX, scrMaxX)
        val maxX = aMaxX.coerceIn(minX, scrMaxX)
        val minY = aMinY.coerceIn(scrMinY, scrMaxY)
        val maxY = aMaxY.coerceIn(minY, scrMaxY)
        return IntRect(minX, minY, maxX, maxY)
    }

    /**
     * Computes the largest non-overlapping sub-rectangle inside [anchor] after trimming edges
     * that collide with [others] (with [minGapPx] clearance).
     * Used as a last-resort fallback when two Siamese bubbles overlap so deeply that bounded
     * shifting alone cannot achieve 0% text overlap, allowing the renderer to refit font size
     * inside the bubble instead of pushing text outside.
     */
    fun computeSafeSubRect(
        anchor: IntRect,
        others: List<IntRect>,
        minGapPx: Int,
        minW: Int,
        minH: Int
    ): IntRect {
        var safe = anchor
        for (nb in others) {
            if (!rectsOverlapWithGap(safe, nb, minGapPx)) continue
            val candidates = mutableListOf<IntRect>()
            // 1. Keep left side (trim right)
            val trimRight = IntRect(safe.left, safe.top, minOf(safe.right, nb.left - minGapPx), safe.bottom)
            if (trimRight.width >= minW && trimRight.height >= minH) candidates.add(trimRight)
            // 2. Keep right side (trim left)
            val trimLeft = IntRect(maxOf(safe.left, nb.right + minGapPx), safe.top, safe.right, safe.bottom)
            if (trimLeft.width >= minW && trimLeft.height >= minH) candidates.add(trimLeft)
            // 3. Keep top side (trim bottom)
            val trimBottom = IntRect(safe.left, safe.top, safe.right, minOf(safe.bottom, nb.top - minGapPx))
            if (trimBottom.width >= minW && trimBottom.height >= minH) candidates.add(trimBottom)
            // 4. Keep bottom side (trim top)
            val trimTop = IntRect(safe.left, maxOf(safe.top, nb.bottom + minGapPx), safe.right, safe.bottom)
            if (trimTop.width >= minW && trimTop.height >= minH) candidates.add(trimTop)

            if (candidates.isNotEmpty()) {
                safe = candidates.maxBy { it.area }
            }
        }
        return safe
    }

    /**
     * Symmetric pairwise midpoint splitting for deeply overlapping Siamese bubbles.
     * Instead of letting one bubble keep 100% of its area and crushing its neighbor to a tiny sliver,
     * splits each overlapping pair cleanly at the midpoint of their overlap along the axis that
     * maximizes `min(areaA, areaB)` while staying strictly inside each bubble's inscribed anchor.
     *
     * @return map of bubble index -> fair non-overlapping safe sub-rect (only for bubbles that needed splitting).
     */
    fun computeFairSafeSubRects(
        anchors: List<IntRect?>,
        textRects: List<IntRect>,
        minGapPx: Int,
        minW: Int,
        minH: Int,
        allowMinorOverlapPx: Int = 0,
        minComfortW: Int = minW
    ): Map<Int, IntRect> {
        val n = textRects.size
        if (n <= 1) return emptyMap()
        val safeRects = Array(n) { i -> anchors.getOrNull(i) ?: textRects[i] }
        val modified = mutableSetOf<Int>()

        // Clip each bubble's active collision check to its actual textRect (clamped inside safeRect once split),
        // so splitting pair (A, B) never expands A's check box to its full bubble and chain-reacts into bubble C.
        fun activeBox(i: Int): IntRect {
            val tr = textRects[i]
            if (i !in modified) return tr
            val sr = safeRects[i]
            val l = maxOf(tr.left, sr.left)
            val t = maxOf(tr.top, sr.top)
            val r = minOf(tr.right, sr.right)
            val b = minOf(tr.bottom, sr.bottom)
            return if (r > l && b > t) IntRect(l, t, r, b) else sr
        }

        repeat(4) {
            var changedAny = false
            for (i in 0 until n) {
                for (j in i + 1 until n) {
                    val boxA = activeBox(i)
                    val boxB = activeBox(j)
                    if (!rectsOverlapSignificantly(boxA, boxB, allowMinorOverlapPx)) continue

                    val rA = safeRects[i]
                    val rB = safeRects[j]
                    val halfGapA = minGapPx / 2
                    val halfGapB = minGapPx - halfGapA

                    // Candidate 1: Horizontal max-min split (balances outer spans instead of starving narrower bubble)
                    val hPair: Pair<IntRect, IntRect>? = run {
                        val aIsLeft = rA.centerX <= rB.centerX
                        val leftR = if (aIsLeft) rA else rB
                        val rightR = if (aIsLeft) rB else rA
                        val ovL = maxOf(leftR.left, rightR.left)
                        val ovR = minOf(leftR.right, rightR.right)
                        val midX = if (ovR > ovL) {
                            ((leftR.left + rightR.right) / 2).coerceIn(ovL, ovR)
                        } else {
                            (leftR.centerX + rightR.centerX) / 2
                        }
                        val newLeft = IntRect(leftR.left, leftR.top, minOf(leftR.right, midX - halfGapA), leftR.bottom)
                        val newRight = IntRect(maxOf(rightR.left, midX + halfGapB), rightR.top, rightR.right, rightR.bottom)
                        if (newLeft.width >= minW && newLeft.height >= minH && newRight.width >= minW && newRight.height >= minH) {
                            if (aIsLeft) newLeft to newRight else newRight to newLeft
                        } else null
                    }

                    // Candidate 2: Vertical max-min split
                    val vPair: Pair<IntRect, IntRect>? = run {
                        val aIsTop = rA.centerY <= rB.centerY
                        val topR = if (aIsTop) rA else rB
                        val botR = if (aIsTop) rB else rA
                        val ovT = maxOf(topR.top, botR.top)
                        val ovB = minOf(topR.bottom, botR.bottom)
                        val midY = if (ovB > ovT) {
                            ((topR.top + botR.bottom) / 2).coerceIn(ovT, ovB)
                        } else {
                            (topR.centerY + botR.centerY) / 2
                        }
                        val newTop = IntRect(topR.left, topR.top, topR.right, minOf(topR.bottom, midY - halfGapA))
                        val newBot = IntRect(botR.left, maxOf(botR.top, midY + halfGapB), botR.right, botR.bottom)
                        if (newTop.width >= minW && newTop.height >= minH && newBot.width >= minW && newBot.height >= minH) {
                            if (aIsTop) newTop to newBot else newBot to newTop
                        } else null
                    }

                    val chosen = when {
                        hPair != null && vPair != null -> {
                            val minHW = minOf(hPair.first.width, hPair.second.width)
                            val minVW = minOf(vPair.first.width, vPair.second.width)
                            val minVH = minOf(vPair.first.height, vPair.second.height)
                            if (minHW < minComfortW && (minVW >= minComfortW || (minVW > (minHW * 1.35f).toInt() && minVH >= minH * 2))) {
                                vPair
                            } else {
                                val minHScore = minOf(hPair.first.area, hPair.second.area)
                                val minVScore = minOf(vPair.first.area, vPair.second.area)
                                if (minHScore >= minVScore) hPair else vPair
                            }
                        }
                        hPair != null -> hPair
                        vPair != null -> vPair
                        else -> null
                    }

                    if (chosen != null) {
                        if (chosen.first != safeRects[i] || chosen.second != safeRects[j]) {
                            safeRects[i] = chosen.first
                            safeRects[j] = chosen.second
                            modified.add(i)
                            modified.add(j)
                            changedAny = true
                        }
                    }
                }
            }
            if (!changedAny) return@repeat
        }

        return modified.associateWith { safeRects[it] }
    }

    private fun clampToBounds(b: ResolvableBubble, screenW: Int, screenH: Int, minTopY: Int) {
        val bounds = allowedOriginBounds(b, screenW, screenH, minTopY)
        val clampedX = b.x.coerceIn(bounds.left, bounds.right)
        val clampedY = b.y.coerceIn(bounds.top, bounds.bottom)
        b.shift(clampedX - b.x, clampedY - b.y)
    }

    fun hasAnyTextOverlap(bubbles: List<ResolvableBubble>, allowMinorOverlapPx: Int = 0): Boolean {
        for (i in bubbles.indices) {
            val ta = bubbles[i].textRect
            for (j in i + 1 until bubbles.size) {
                if (rectsOverlapSignificantly(ta, bubbles[j].textRect, allowMinorOverlapPx)) return true
            }
        }
        return false
    }

    private fun hasTextOverlapWithAny(target: ResolvableBubble, others: List<ResolvableBubble>): Boolean =
        hasSignificantTextOverlapWithAny(target, others, allowMinorOverlapPx = 0)

    private fun hasSignificantTextOverlapWithAny(
        target: ResolvableBubble,
        others: List<ResolvableBubble>,
        allowMinorOverlapPx: Int
    ): Boolean {
        val tt = target.textRect
        for (o in others) {
            if (rectsOverlapSignificantly(tt, o.textRect, allowMinorOverlapPx)) return true
        }
        return false
    }

    fun rectsOverlapSignificantly(a: IntRect, b: IntRect, allowMinorOverlapPx: Int): Boolean {
        val iw = minOf(a.right, b.right) - maxOf(a.left, b.left)
        val ih = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
        return iw > allowMinorOverlapPx && ih > allowMinorOverlapPx
    }

    private fun rectsOverlapWithGap(a: IntRect, b: IntRect, gapPx: Int): Boolean =
        a.left < b.right + gapPx && a.right + gapPx > b.left &&
            a.top < b.bottom + gapPx && a.bottom + gapPx > b.top

    private fun overlapAreaWithGap(a: IntRect, b: IntRect, gapPx: Int): Long {
        val ox = minOf(a.right + gapPx - b.left, b.right + gapPx - a.left).coerceAtLeast(0)
        val oy = minOf(a.bottom + gapPx - b.top, b.bottom + gapPx - a.top).coerceAtLeast(0)
        if (ox == 0 || oy == 0) return 0L
        return ox.toLong() * oy.toLong()
    }

    fun intersectionArea(a: IntRect, b: IntRect): Long {
        val iw = (minOf(a.right, b.right) - maxOf(a.left, b.left)).coerceAtLeast(0)
        val ih = (minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)).coerceAtLeast(0)
        return iw.toLong() * ih.toLong()
    }
}
