package com.mangatranslator.service

import kotlin.math.roundToInt

/**
 * Pure, JVM-testable helpers for bubble text preprocessing and font-size layout fitting.
 */
internal object BubbleTextLayoutHelper {

    /**
     * Match a word of >= 4 letters/digits immediately followed by 2+ dots (e.g. "CHUYỆN...").
     * Short stems like "CH..." or "À..." (<= 3 chars) stay glued so they never split awkwardly.
     */
    private val LONG_WORD_ELLIPSIS_REGEX = Regex("""([\p{L}\p{N}]{4,})(\.{2,})""")
    /**
     * Match leading ellipsis glued directly before a word (e.g. "...NHƯNG", "......CHẲNG").
     * Allows wrapping between "..." and the word in narrow vertical bubbles instead of crushing font size.
     */
    private val LEADING_ELLIPSIS_WORD_REGEX = Regex("""(\.{2,})([\p{L}\p{N}]{2,})""")
    private val EXCESS_DOTS_REGEX = Regex("""\.{4,}""")
    /**
     * Match a hyphenated word/honorific with or without an existing space before "-"
     * (e.g. "SHIORI -SAN", "SHIORI-SAN", "ANH -EM"). Does NOT match standalone dashes "A - B".
     */
    private val WORD_HYPHEN_WORD_REGEX = Regex("""([\p{L}\p{N}]+)( ?)(-[\p{L}\p{N}]+)""")
    private const val MIN_COMFORT_FONT_SP = 11.5f
    /** Slight extra vertical line spacing so stacked Vietnamese uppercase diacritics + 2dp white stroke never collide. */
    const val LINE_SPACING_MULT = 1.05f

    data class EllipsisBreakResult(
        val text: String,
        val thinSpaceIndices: List<Int>
    )

    /**
     * Normalize Unicode ellipsis '…' to "...", insert/mark a 1px breakable ASCII space:
     *  1. Before "..." when preceded by a word of >= 4 chars ("CHUYỆN..." -> "CHUYỆN ...")
     *  2. Before "-word" on hyphenated words / honorifics ("SHIORI -SAN" or "SHIORI-SAN" -> "SHIORI -SAN" with 1px space)
     *
     * Standalone dashes with spaces on both sides ("TÔI - BẠN") are left untouched.
     */
    fun insertBreakableEllipsisSpaces(raw: String): EllipsisBreakResult {
        if (raw.isEmpty()) return EllipsisBreakResult(raw, emptyList())
        val sentinel = '\uE000'
        val normalized = EXCESS_DOTS_REGEX.replace(raw.replace("…", "..."), "...")

        // Step 1: insert 1px breakable space before trailing "..." on words >= 4 chars
        val step1 = LONG_WORD_ELLIPSIS_REGEX.replace(normalized) { m ->
            "${m.groupValues[1]}$sentinel${m.groupValues[2]}"
        }

        // Step 1b: insert 1px breakable space after leading "..." glued to a word ("...NHƯNG" -> "... NHƯNG")
        val step1b = LEADING_ELLIPSIS_WORD_REGEX.replace(step1) { m ->
            "${m.groupValues[1]}$sentinel${m.groupValues[2]}"
        }

        // Step 2: ensure a 1px breakable space before "-word" on hyphenated words ("SHIORI-SAN" / "SHIORI -SAN")
        val step2 = WORD_HYPHEN_WORD_REGEX.replace(step1b) { m ->
            "${m.groupValues[1]}$sentinel${m.groupValues[3]}"
        }

        // Step 3: replace sentinel with ASCII space and collect exact 1px space indices
        val thinIndices = ArrayList<Int>()
        val sb = StringBuilder(step2.length)
        for (i in step2.indices) {
            val ch = step2[i]
            if (ch == sentinel) {
                thinIndices.add(i)
                sb.append(' ')
            } else {
                sb.append(ch)
            }
        }
        return EllipsisBreakResult(sb.toString(), thinIndices)
    }

    /**
     * Compute separate horizontal (padX) and vertical (padY) bubble padding.
     * For ovals, keeps the text rectangle strictly inscribed inside the ellipse
     * (x_norm^2 + y_norm^2 <= 1.0) using w for padX and h for padY so corners never
     * poke outside tall OR wide oval borders.
     */
    fun computeBubblePadding(
        w: Int,
        h: Int,
        isOval: Boolean,
        minPadPx: Int
    ): Pair<Int, Int> {
        val safeW = w.coerceAtLeast(1)
        val safeH = h.coerceAtLeast(1)
        if (!isOval) {
            val padX = minOf(minPadPx, (safeW * 0.16f).roundToInt().coerceAtLeast(1))
            val padY = minOf(minPadPx, (safeH * 0.16f).roundToInt().coerceAtLeast(1))
            return padX to padY
        }
        val aspect = safeW.toFloat() / safeH.toFloat()
        val (xFrac, yFrac) = when {
            aspect < 0.70f -> 0.125f to 0.17f  // (1-0.25)^2 + (1-0.34)^2 = 0.75^2 + 0.66^2 = 0.998 <= 1
            aspect > 1.40f -> 0.16f  to 0.14f  // 0.68^2 + 0.72^2 = 0.981 <= 1
            else           -> 0.15f  to 0.15f  // 0.70^2 + 0.70^2 = 0.980 <= 1
        }
        val effMinX = minOf(minPadPx, (safeW / 6).coerceAtLeast(1))
        val effMinY = minOf(minPadPx, (safeH / 6).coerceAtLeast(1))
        val padX = maxOf(effMinX, (safeW * xFrac).roundToInt())
        val padY = maxOf(effMinY, (safeH * yFrac).roundToInt())
        return padX to padY
    }

    /**
     * For vertically elongated oval bubbles whose text only occupies the central portion of [bubbleH],
     * compute a tighter horizontal padding aligned with the ellipse chord at the text's top/bottom edges.
     * Ensures text gets more horizontal room at the wider waist without spilling outside the oval contour.
     */
    fun computeWaistPadX(
        w: Int,
        bubbleH: Int,
        textH: Int,
        basePadX: Int,
        minMarginPx: Int = 4
    ): Int {
        if (w <= 0 || bubbleH <= 0 || basePadX <= 1) return basePadX
        val yNorm = (textH.toFloat() / bubbleH.toFloat()).coerceIn(0.30f, 0.72f)
        val maxXNorm = kotlin.math.sqrt((1f - yNorm * yNorm).coerceAtLeast(0.0f))
        // Add a 1.5% safety inset from the theoretical ellipse chord plus at least 4.5% of width
        val padFrac = maxOf(0.045f, (1f - maxXNorm) * 0.5f + 0.015f)
        val waistPad = (w * padFrac).roundToInt()
        val floorPad = minOf(basePadX, minMarginPx.coerceAtLeast(1))
        return waistPad.coerceIn(floorPad, basePadX)
    }

    /**
     * Compute a soft page-level upper font cap (sp) from all auto-sized bubbles on a page
     * so short 1–2 word bubbles do not look disproportionately giant next to normal dialogue.
     * Returns `null` when fewer than 3 auto-sized bubbles exist.
     */
    fun computeHarmonizedFontCap(autoFontSizes: List<Float>): Float? {
        if (autoFontSizes.size < 3) return null
        val sorted = autoFontSizes.sorted()
        val mid = sorted.size / 2
        val median = if (sorted.size % 2 == 1) {
            sorted[mid]
        } else {
            (sorted[mid - 1] + sorted[mid]) * 0.5f
        }
        return maxOf(median * 1.35f, 13f)
    }

    /**
     * Compute upper-bound font size (sp) for binary search.
     * Avoids the overly restrictive 0.52 height factor on short exclamations ("HẢ?!", "GÌ CƠ?!").
     */
    fun computeAutoMaxFontSp(
        text: String,
        availH: Int,
        scaledDensity: Float
    ): Float {
        val safeDensity = scaledDensity.coerceAtLeast(0.5f)
        val compactLen = text.count { !it.isWhitespace() }
        val heightFactor = if (compactLen <= 6) 0.78f else 0.86f
        val heightCap = (availH / safeDensity) * heightFactor
        val textCap = when {
            compactLen <= 4  -> 28f
            compactLen <= 12 -> 30f
            compactLen <= 28 -> 33f
            else             -> 36f
        }
        return minOf(textCap, heightCap).coerceIn(8f, 36f)
    }

    /**
     * Decide whether a tall narrow bubble should expand its text box horizontally so a single
     * long Vietnamese word does not crush the entire bubble font below readable size.
     */
    fun computeNarrowBubbleExpandedWidth(
        baseW: Int,
        bubbleH: Int,
        maxOverlayW: Int,
        requiredWordW: Float,
        padX: Int,
        currentFontSp: Float,
        isOvalWithFixedMask: Boolean = false
    ): Int {
        if (maxOverlayW <= baseW) return baseW
        val isNarrow = baseW < bubbleH * 0.75f
        if (!isNarrow) return baseW
        if (isOvalWithFixedMask) {
            // Only loosen a fixed oval mask width when tight horizontal space crushes fonts below 8.5sp;
            // keep expansion conservative (+24%) so text stays well centered inside the oval contour.
            if (currentFontSp >= 8.5f) return baseW
            val maxOvalExpandW = minOf(maxOverlayW, (baseW * 1.24f).roundToInt() + padX / 2)
            val targetW = (requiredWordW + padX * 2 + 4).roundToInt()
            return maxOf(baseW, minOf(maxOvalExpandW, targetW)).coerceAtMost(maxOverlayW)
        }
        if (currentFontSp >= MIN_COMFORT_FONT_SP) return baseW
        val maxExpandW = minOf(maxOverlayW, (baseW * 1.38f).roundToInt() + padX)
        val targetW = (requiredWordW + padX * 2 + 4).roundToInt()
        return maxOf(baseW, minOf(maxExpandW, targetW)).coerceAtMost(maxOverlayW)
    }
}
