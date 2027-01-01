package com.mangatranslator.service

import com.mangatranslator.ocr.SourceLanguage
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure JVM-testable geometry, OCR sizing, and change-detection helpers for Visual Novel mode
 * across both Portrait and Landscape orientations.
 */
internal object VnLayoutHelper {

    data class VnRect(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int
    ) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
    }

    const val WIDE_BOX_RATIO = 2.2f
    const val DET_MAX_SIDE = 960
    const val DET_MIN_UPSCALE = 320
    const val DET_WIDE_MIN_HEIGHT = 160
    const val DET_WIDE_MAX_WIDTH = 1600

    private val RE_HYPHEN_BREAK = Regex("""([A-Za-z])-[ \t]*\n[ \t]*([A-Za-z])""")
    private val RE_MULTI_SPACE = Regex("""\s+""")

    /** True for wide horizontal VN dialogue boxes where square-input JP OCR squashes text. */
    fun isWideHorizontalBox(width: Int, height: Int): Boolean =
        width > 0 && height > 0 && width > height * WIDE_BOX_RATIO

    /**
     * Compute PP-OCRv5 DBNet input dimensions `(rw, rh)` rounded to multiples of 32.
     * Preserves vertical text resolution (`rh >= 160`) on wide landscape VN crops so thin
     * text lines don't collapse below DBNet's `bh >= 3` connected-component threshold.
     */
    fun computeDetInputSize(
        origW: Int,
        origH: Int,
        allowUpscale: Boolean
    ): Pair<Int, Int> {
        if (origW <= 0 || origH <= 0) return 32 to 32
        val maxDim = maxOf(origW, origH)
        var scale = if (maxDim > DET_MAX_SIDE) DET_MAX_SIDE.toFloat() / maxDim else 1f
        if (allowUpscale && maxDim < DET_MIN_UPSCALE) {
            scale = minOf(3f, DET_MIN_UPSCALE.toFloat() / maxDim)
        }
        // Protect wide horizontal VN crops (e.g. 2400x160) from vertical crushing
        if (origW > origH * 2.5f && origH * scale < DET_WIDE_MIN_HEIGHT) {
            val neededScale = DET_WIDE_MIN_HEIGHT.toFloat() / origH
            val cappedScale = DET_WIDE_MAX_WIDTH.toFloat() / origW
            scale = maxOf(scale, minOf(neededScale, cappedScale))
        }
        val rw = ((origW * scale / 32f).roundToInt() * 32).coerceAtLeast(32)
        val rh = ((origH * scale / 32f).roundToInt() * 32).coerceAtLeast(32)
        return rw to rh
    }

    /** Clamp a VN region safely inside `[0..screenW, 0..screenH]` with at least `minSizePx`. */
    fun clampRectToScreen(
        rect: VnRect,
        screenW: Int,
        screenH: Int,
        minSizePx: Int
    ): VnRect {
        if (screenW <= 0 || screenH <= 0) return rect
        val minW = minSizePx.coerceIn(1, screenW)
        val minH = minSizePx.coerceIn(1, screenH)
        val rawW = (rect.right - rect.left).coerceIn(minW, screenW)
        val rawH = (rect.bottom - rect.top).coerceIn(minH, screenH)
        val l = rect.left.coerceIn(0, (screenW - rawW).coerceAtLeast(0))
        val t = rect.top.coerceIn(0, (screenH - rawH).coerceAtLeast(0))
        return VnRect(l, t, (l + rawW).coerceAtMost(screenW), (t + rawH).coerceAtMost(screenH))
    }

    /**
     * Proportionally map VN regions from `(srcW, srcH)` to `(dstW, dstH)`.
     * When dimensions match (e.g. 180-degree Landscape Left <-> Landscape Right flip),
     * coordinates are preserved unchanged instead of erroneously rescaled.
     */
    fun mapRegionsAcrossOrientation(
        regions: List<VnRect>,
        srcW: Int,
        srcH: Int,
        dstW: Int,
        dstH: Int,
        minSizePx: Int
    ): List<VnRect> {
        if (regions.isEmpty() || dstW <= 0 || dstH <= 0) return regions
        if (srcW <= 0 || srcH <= 0 || (srcW == dstW && srcH == dstH)) {
            return regions.map { clampRectToScreen(it, dstW, dstH, minSizePx) }
        }
        val scaleX = dstW.toFloat() / srcW
        val scaleY = dstH.toFloat() / srcH
        return regions.map { r ->
            val mapped = VnRect(
                left = (r.left * scaleX).roundToInt(),
                top = (r.top * scaleY).roundToInt(),
                right = (r.right * scaleX).roundToInt(),
                bottom = (r.bottom * scaleY).roundToInt()
            )
            clampRectToScreen(mapped, dstW, dstH, minSizePx)
        }
    }

    /**
     * Place the VN setup toolbar at the bottom by default, or automatically flip it to the top
     * whenever the active VN region sits near the bottom (standard VN dialogue box position),
     * ensuring buttons never overlap drag handles in Portrait or Landscape.
     */
    fun computeSetupToolbarY(
        viewH: Float,
        safeTop: Float,
        safeBot: Float,
        toolbarH: Float,
        activeTop: Float,
        activeBot: Float,
        marginPx: Float
    ): Float {
        val topPos = (safeTop + marginPx).coerceAtLeast(marginPx)
        val bottomPos = (viewH - safeBot - toolbarH - marginPx).coerceAtLeast(topPos)
        // If active box is near the bottom toolbar, place toolbar at top unless top also overlaps worse
        val overlapsBottom = activeBot >= bottomPos - marginPx
        val overlapsTop = activeTop <= topPos + toolbarH + marginPx
        return when {
            !overlapsBottom -> bottomPos
            !overlapsTop -> topPos
            else -> {
                // Both edges tight (very tall box): pick whichever side has more clearance from box center
                val boxCenterY = (activeTop + activeBot) / 2f
                if (boxCenterY > viewH / 2f) topPos else bottomPos
            }
        }
    }

    /**
     * Compare two downscaled luma grids (`0..255` per cell) sampled through a semi-transparent
     * (~88% alpha) VN overlay to detect genuine underlying dialogue changes without flickering.
     */
    fun hasUnderlyingSceneChanged(
        prevLuma: IntArray?,
        currLuma: IntArray,
        cellDiffThreshold: Int = 5,
        changedRatioThreshold: Float = 0.04f
    ): Boolean {
        if (currLuma.isEmpty()) return false
        if (prevLuma == null || prevLuma.size != currLuma.size) return true
        var changed = 0
        for (i in currLuma.indices) {
            if (abs(currLuma[i] - prevLuma[i]) >= cellDiffThreshold) {
                changed++
            }
        }
        return changed.toFloat() / currLuma.size >= changedRatioThreshold
    }

    /**
     * Collapse wrapped physical OCR lines inside a single VN dialogue box into one continuous line
     * and prefix with `[THOẠI]` so AI translators preserve single-item JSON parity and apply
     * dialogue pronoun rules consistently.
     */
    fun normalizeVnOcrText(rawText: String, language: SourceLanguage): String {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return ""
        val joined = when (language) {
            SourceLanguage.ENGLISH,
            SourceLanguage.KOREAN -> trimmed
                .replace(RE_HYPHEN_BREAK, "$1$2")
                .lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .joinToString(" ")
                .replace(RE_MULTI_SPACE, " ")
                .trim()
            SourceLanguage.JAPANESE,
            SourceLanguage.CHINESE -> trimmed
                .lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .joinToString("")
                .trim()
        }
        if (joined.isEmpty()) return ""
        return if (joined.startsWith("[")) joined else "[THOẠI] $joined"
    }

    /**
     * Reconcile VN realtime OCR results with translation outputs so failed translations never
     * poison `lastOcrTexts` (allowing automatic retry on the next tick).
     *
     * @return set of region indices whose translation failed and should have their luma cache invalidated.
     */
    fun commitRealtimeTranslations(
        activeIndices: List<Int>,
        candidateOcrTexts: Map<Int, String>,
        translated: List<String>,
        committedOcrTexts: MutableMap<Int, String>,
        committedTranslations: MutableMap<Int, String>
    ): Set<Int> {
        val failedIndices = mutableSetOf<Int>()
        activeIndices.forEachIndexed { tIdx, rIdx ->
            val disp = translated.getOrNull(tIdx)?.trim()
            if (!disp.isNullOrBlank()) {
                candidateOcrTexts[rIdx]?.let { committedOcrTexts[rIdx] = it }
                committedTranslations[rIdx] = disp
            } else {
                failedIndices.add(rIdx)
            }
        }
        return failedIndices
    }
}
