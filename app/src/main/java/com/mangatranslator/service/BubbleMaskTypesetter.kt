package com.mangatranslator.service

import com.mangatranslator.inpaint.InpaintMaskOps
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** One shaped text line positioned relative to its parent `OverlayLayout` top-left `(x, y)`. */
data class ShapedTextLine(
    val text: String,
    val xOffset: Int,
    val yOffset: Int,
    val width: Int
)

/** Compact boolean segmentation mask mapped to screen coordinates [rect]. */
class MaskShapeGrid(
    val rect: IntRect,
    val width: Int,
    val height: Int,
    val mask: BooleanArray
)

/** Pure-Kotlin result of building a bubble's safe interior mask after subtracting neighbor masks. */
internal class FreeMaskResult(
    val originRect: IntRect,
    val width: Int,
    val height: Int,
    val scale: Float,
    val free: BooleanArray,
    val bodyCxGrid: Float,
    val bodyCyGrid: Float,
    val topMinY: Int,
    val botMaxY: Int
)

/** Pure-Kotlin shaped text layout result in screen coordinates. */
internal data class ShapedPackResult(
    val boxX: Int,
    val boxY: Int,
    val boxW: Int,
    val boxH: Int,
    val lines: List<ShapedTextLine>
)

/**
 * Pure-Kotlin mask-based manga typesetting engine (JVM unit-testable, zero Android dependencies).
 *
 * 1. Strips narrow speech-bubble tails before computing body centroid `(bodyCx, bodyCy)`.
 * 2. Builds `free = erodeDisk(ownMask, ownErodePx) \ union(dilateDisk(neighborMask, nbDilatePx))`
 *    so text never spills onto bubble borders or neighboring bubbles' masks.
 * 3. Packs wrapped text lines strictly inside each vertical band's widest contiguous horizontal span
 *    inside `free`, maximizing font size while keeping the block balanced and centered.
 */
internal object BubbleMaskTypesetter {

    private const val MAX_GRID_DIM = 140
    private const val MIN_BODY_ROW_FRAC = 0.32f
    private const val MIN_BODY_COL_FRAC = 0.30f
    private const val MIN_BODY_AREA_KEEP = 0.55f
    private const val MIN_FREE_AREA_KEEP = 0.25f
    private const val DUPLICATE_COVER_SKIP = 0.85f

    /**
     * Tokenizes text into words while tracking `thinGapAfter[i]` (`true` when the space after
     * word `i` should render at 1px — e.g. `"AMI -CHAN"` or `"CHUYỆN ..."`).
     */
    data class TokenizedText(
        val words: List<String>,
        val thinGapAfter: BooleanArray
    )

    fun tokenize(text: String, thinSpaceIndices: List<Int>): TokenizedText {
        val thinSet = thinSpaceIndices.toHashSet()
        val words = ArrayList<String>()
        val gaps = ArrayList<Boolean>()
        var i = 0
        val n = text.length
        while (i < n) {
            while (i < n && text[i].isWhitespace()) i++
            if (i >= n) break
            val start = i
            while (i < n && !text[i].isWhitespace()) i++
            words.add(text.substring(start, i))
            gaps.add(i < n && i in thinSet)
        }
        return TokenizedText(words, gaps.toBooleanArray())
    }

    /** Computes the body centroid `(cx, cy)` in screen coords after stripping thin bubble tails. */
    fun computeBodyCentroid(grid: MaskShapeGrid): Pair<Float, Float> {
        val w = grid.width
        val h = grid.height
        val m = grid.mask
        val rowSum = IntArray(h)
        val colSum = IntArray(w)
        var maxR = 0
        var maxC = 0
        var total = 0
        for (y in 0 until h) {
            val row = y * w
            var rs = 0
            for (x in 0 until w) {
                if (m[row + x]) {
                    rs++
                    colSum[x]++
                }
            }
            rowSum[y] = rs
            if (rs > maxR) maxR = rs
            total += rs
        }
        for (x in 0 until w) {
            if (colSum[x] > maxC) maxC = colSum[x]
        }
        if (total == 0) {
            return grid.rect.centerX.toFloat() to grid.rect.centerY.toFloat()
        }
        val rowThr = maxR * MIN_BODY_ROW_FRAC
        val colThr = maxC * MIN_BODY_COL_FRAC
        var sumX = 0.0
        var sumY = 0.0
        var count = 0
        for (y in 0 until h) {
            if (rowSum[y] < rowThr) continue
            val row = y * w
            for (x in 0 until w) {
                if (colSum[x] >= colThr && m[row + x]) {
                    sumX += x + 0.5
                    sumY += y + 0.5
                    count++
                }
            }
        }
        if (count < total * MIN_BODY_AREA_KEEP) {
            sumX = 0.0
            sumY = 0.0
            count = 0
            for (y in 0 until h) {
                val row = y * w
                for (x in 0 until w) {
                    if (m[row + x]) {
                        sumX += x + 0.5
                        sumY += y + 0.5
                        count++
                    }
                }
            }
        }
        val cx = grid.rect.left + (sumX / count).toFloat() * grid.rect.width.toFloat() / w
        val cy = grid.rect.top + (sumY / count).toFloat() * grid.rect.height.toFloat() / h
        return cx to cy
    }

    /** Builds the compact free-interior grid strictly inside [own] and outside every overlapping neighbor. */
    fun buildFreeMask(
        own: MaskShapeGrid,
        neighbors: List<MaskShapeGrid>,
        ownErodePx: Int,
        nbDilatePx: Int
    ): FreeMaskResult? {
        val ownW = own.rect.width
        val ownH = own.rect.height
        if (ownW < 8 || ownH < 8 || own.width <= 0 || own.height <= 0) return null

        val scale = min(1f, MAX_GRID_DIM.toFloat() / max(ownW, ownH).toFloat())
        val gw = (ownW * scale).roundToInt().coerceAtLeast(1)
        val gh = (ownH * scale).roundToInt().coerceAtLeast(1)
        val size = gw * gh

        val ownLocal = BooleanArray(size)
        for (gy in 0 until gh) {
            val sy = min(own.height - 1, ((gy + 0.5f) * own.height / gh).toInt().coerceAtLeast(0))
            val sRow = sy * own.width
            val dRow = gy * gw
            for (gx in 0 until gw) {
                val sx = min(own.width - 1, ((gx + 0.5f) * own.width / gw).toInt().coerceAtLeast(0))
                ownLocal[dRow + gx] = own.mask[sRow + sx]
            }
        }

        val erodeRad = if (ownErodePx > 0) max(1, (ownErodePx * scale).roundToInt()) else 0
        val eroded = if (erodeRad > 0) InpaintMaskOps.erodeDisk(ownLocal, gw, gh, erodeRad) else ownLocal
        val safeOwn = if (eroded.any { it }) eroded else ownLocal
        var safeCount = 0
        for (v in safeOwn) if (v) safeCount++
        if (safeCount == 0) return null

        val nbDilateRad = if (nbDilatePx > 0) max(1, (nbDilatePx * scale).roundToInt()) else 0
        val nbUnion = BooleanArray(size)
        var hasNbOverlap = false

        for (nb in neighbors) {
            if (nb.width <= 0 || nb.height <= 0) continue
            val ix0 = max(own.rect.left, nb.rect.left)
            val iy0 = max(own.rect.top, nb.rect.top)
            val ix1 = min(own.rect.right, nb.rect.right)
            val iy1 = min(own.rect.bottom, nb.rect.bottom)
            if (ix1 <= ix0 || iy1 <= iy0) continue

            val nbLocal = BooleanArray(size)
            var overlapOwn = 0
            val nbRectW = nb.rect.width.toFloat().coerceAtLeast(1f)
            val nbRectH = nb.rect.height.toFloat().coerceAtLeast(1f)
            for (gy in 0 until gh) {
                val scrY = own.rect.top + (gy + 0.5f) * ownH / gh
                if (scrY < nb.rect.top || scrY >= nb.rect.bottom) continue
                val nby = min(nb.height - 1, (((scrY - nb.rect.top) / nbRectH) * nb.height).toInt().coerceAtLeast(0))
                val sRow = nby * nb.width
                val dRow = gy * gw
                for (gx in 0 until gw) {
                    val scrX = own.rect.left + (gx + 0.5f) * ownW / gw
                    if (scrX < nb.rect.left || scrX >= nb.rect.right) continue
                    val nbx = min(nb.width - 1, (((scrX - nb.rect.left) / nbRectW) * nb.width).toInt().coerceAtLeast(0))
                    if (nb.mask[sRow + nbx]) {
                        nbLocal[dRow + gx] = true
                        if (safeOwn[dRow + gx]) overlapOwn++
                    }
                }
            }
            if (overlapOwn == 0) continue
            // Skip near-identical / enclosing parent masks so a bubble never wipes itself out
            if (overlapOwn > safeCount * DUPLICATE_COVER_SKIP) continue

            val blocked = if (nbDilateRad > 0) InpaintMaskOps.dilateDisk(nbLocal, gw, gh, nbDilateRad) else nbLocal
            for (i in 0 until size) {
                if (blocked[i]) nbUnion[i] = true
            }
            hasNbOverlap = true
        }

        val free = if (hasNbOverlap) {
            val carved = BooleanArray(size) { i -> safeOwn[i] && !nbUnion[i] }
            var freeCount = 0
            for (v in carved) if (v) freeCount++
            if (freeCount >= safeCount * MIN_FREE_AREA_KEEP) carved else safeOwn
        } else {
            safeOwn
        }

        var topMin = gh
        var botMax = 0
        for (y in 0 until gh) {
            val row = y * gw
            var any = false
            for (x in 0 until gw) {
                if (free[row + x]) {
                    any = true
                    break
                }
            }
            if (any) {
                if (y < topMin) topMin = y
                if (y + 1 > botMax) botMax = y + 1
            }
        }
        if (botMax <= topMin) return null

        val (bodyCxScr, bodyCyScr) = computeBodyCentroid(own)
        val bodyCxGrid = (bodyCxScr - own.rect.left) * gw / ownW.toFloat()
        val bodyCyGrid = (bodyCyScr - own.rect.top) * gh / ownH.toFloat()

        return FreeMaskResult(
            originRect = own.rect,
            width = gw,
            height = gh,
            scale = scale,
            free = free,
            bodyCxGrid = bodyCxGrid,
            bodyCyGrid = bodyCyGrid,
            topMinY = topMin,
            botMaxY = botMax
        )
    }

    /** Widest contiguous horizontal `true` run present across every row in `[y0, y1)`. */
    internal fun widestSpanForBand(
        free: BooleanArray,
        gw: Int,
        gh: Int,
        y0: Int,
        y1: Int,
        anchorCxGrid: Float
    ): Pair<Int, Int>? {
        val sy0 = y0.coerceIn(0, gh - 1)
        val sy1 = y1.coerceIn(sy0 + 1, gh)
        var bestScore = Float.NEGATIVE_INFINITY
        var bestStart = -1
        var bestEnd = -1
        var x = 0
        while (x < gw) {
            var ok = true
            for (y in sy0 until sy1) {
                if (!free[y * gw + x]) {
                    ok = false
                    break
                }
            }
            if (!ok) {
                x++
                continue
            }
            val start = x
            x++
            while (x < gw) {
                var colOk = true
                for (y in sy0 until sy1) {
                    if (!free[y * gw + x]) {
                        colOk = false
                        break
                    }
                }
                if (!colOk) break
                x++
            }
            val end = x
            val runCx = (start + end) * 0.5f
            val score = (end - start) - 0.15f * abs(runCx - anchorCxGrid)
            if (score > bestScore) {
                bestScore = score
                bestStart = start
                bestEnd = end
            }
        }
        return if (bestStart >= 0) bestStart to bestEnd else null
    }

    /**
     * Greedily packs [tokens] across row bands inside [fm] at a fixed font size (`lineHeightPx`),
     * sweeping vertical start offsets to choose the most balanced, vertically-centered layout.
     *
     * Returns `null` if the text cannot fit without clipping or entering a neighbor mask.
     */
    fun packTextIntoMask(
        tokens: TokenizedText,
        lineHeightPx: Float,
        spaceWidthPx: Float,
        thinGapPx: Float,
        strokePadPx: Int,
        fm: FreeMaskResult,
        measureWord: (String) -> Float
    ): ShapedPackResult? {
        val words = tokens.words
        if (words.isEmpty() || lineHeightPx <= 0f) return null

        val scale = fm.scale
        val gw = fm.width
        val gh = fm.height
        val lineHGrid = lineHeightPx * scale
        val wordWidths = FloatArray(words.size) { measureWord(words[it]) }
        val maxWordW = wordWidths.maxOrNull() ?: 0f

        val freeH = (fm.botMaxY - fm.topMinY).toFloat()
        if (lineHGrid > freeH) return null

        // Fast reject: ensure at least one single-line band fits the widest word
        var maxBandW = 0f
        var yCheck = fm.topMinY.toFloat()
        while (yCheck + lineHGrid <= fm.botMaxY + 0.01f) {
            val sp = widestSpanForBand(fm.free, gw, gh, yCheck.toInt(), (yCheck + lineHGrid).roundToInt(), fm.bodyCxGrid)
            if (sp != null) {
                val wPx = (sp.second - sp.first) / scale
                if (wPx > maxBandW) maxBandW = wPx
            }
            yCheck += max(1f, lineHGrid * 0.5f)
        }
        if (maxWordW > maxBandW) return null

        // Sweep ~16–24 candidate starting offsets across the usable vertical range
        val maxStartY = (fm.botMaxY - lineHGrid).coerceAtLeast(fm.topMinY.toFloat())
        val stepGrid = max(1f, max((maxStartY - fm.topMinY) / 20f, lineHGrid * 0.35f))

        data class LinePlacement(val text: String, val leftScr: Float, val topScr: Float, val widthScr: Float)

        var bestScore = Float.NEGATIVE_INFINITY
        var bestLines: List<LinePlacement>? = null

        val ownW = fm.originRect.width.toFloat()
        val ownH = fm.originRect.height.toFloat()
        val bodyCxScr = fm.originRect.left + fm.bodyCxGrid * ownW / gw
        val bodyCyScr = fm.originRect.top + fm.bodyCyGrid * ownH / gh

        var yStart = fm.topMinY.toFloat()
        while (yStart <= maxStartY + 0.01f) {
            var wi = 0
            var y = yStart
            val lines = ArrayList<LinePlacement>()
            var lastWordCount = 0
            var failed = false

            while (wi < words.size) {
                val iy0 = y.roundToInt().coerceIn(0, gh - 1)
                val iy1 = (y + lineHGrid).roundToInt().coerceIn(iy0 + 1, gh)
                if (iy1 > fm.botMaxY) {
                    failed = true
                    break
                }
                val sp = widestSpanForBand(fm.free, gw, gh, iy0, iy1, fm.bodyCxGrid)
                if (sp == null) {
                    failed = true
                    break
                }
                val spanLeftScr = fm.originRect.left + sp.first * ownW / gw
                val spanRightScr = fm.originRect.left + sp.second * ownW / gw
                val spanWidthScr = spanRightScr - spanLeftScr
                if (wordWidths[wi] > spanWidthScr) {
                    failed = true
                    break
                }

                val sb = StringBuilder(words[wi])
                var lineW = wordWidths[wi]
                var taken = 1
                while (wi + taken < words.size) {
                    val prevIdx = wi + taken - 1
                    val isThin = tokens.thinGapAfter[prevIdx]
                    val gap = if (isThin) thinGapPx else spaceWidthPx
                    val nextW = wordWidths[wi + taken]
                    if (lineW + gap + nextW <= spanWidthScr) {
                        if (!isThin) sb.append(' ')
                        sb.append(words[wi + taken])
                        lineW += gap + nextW
                        taken++
                    } else {
                        break
                    }
                }

                val spanCx = (spanLeftScr + spanRightScr) * 0.5f
                val minCx = spanLeftScr + lineW * 0.5f
                val maxCx = (spanRightScr - lineW * 0.5f).coerceAtLeast(minCx)
                val targetCx = bodyCxScr.coerceIn(minCx, maxCx)
                val lineCx = (0.60f * targetCx + 0.40f * spanCx).coerceIn(minCx, maxCx)
                val lineTopScr = fm.originRect.top + y * ownH / gh

                lines.add(LinePlacement(sb.toString(), lineCx - lineW * 0.5f, lineTopScr, lineW))
                lastWordCount = taken
                wi += taken
                y += lineHGrid
            }

            if (!failed && lines.isNotEmpty()) {
                val blockTopScr = lines.first().topScr
                val blockBotScr = lines.last().topScr + lineHeightPx
                val blockCy = (blockTopScr + blockBotScr) * 0.5f
                val cyErr = abs(blockCy - bodyCyScr) / max(1f, ownH)
                val minLW = lines.minOf { it.widthScr }
                val maxLW = max(1f, lines.maxOf { it.widthScr })
                val fillBal = if (lines.size > 1) minLW / maxLW else 1f
                val orphanPenalty = if (lines.size >= 2 && lastWordCount == 1 && lines[0].widthScr > max(1f, lines.last().widthScr) * 2.2f) 0.15f else 0f
                val score = -cyErr * 1.8f + fillBal * 0.30f - orphanPenalty
                if (score > bestScore) {
                    bestScore = score
                    bestLines = lines
                }
            }
            if (yStart >= maxStartY) break
            yStart = min(maxStartY, yStart + stepGrid)
        }

        val chosen = bestLines ?: return null
        val minL = chosen.minOf { it.leftScr }.toInt() - strokePadPx
        val maxR = chosen.maxOf { it.leftScr + it.widthScr }.roundToInt() + strokePadPx
        val minT = chosen.first().topScr.toInt() - strokePadPx
        val maxB = (chosen.last().topScr + lineHeightPx).roundToInt() + strokePadPx

        val shapedLines = chosen.map { lp ->
            ShapedTextLine(
                text = lp.text,
                xOffset = (lp.leftScr - minL).roundToInt(),
                yOffset = (lp.topScr - minT).roundToInt(),
                width = lp.widthScr.roundToInt()
            )
        }
        return ShapedPackResult(
            boxX = minL,
            boxY = minT,
            boxW = (maxR - minL).coerceAtLeast(1),
            boxH = (maxB - minT).coerceAtLeast(1),
            lines = shapedLines
        )
    }
}
