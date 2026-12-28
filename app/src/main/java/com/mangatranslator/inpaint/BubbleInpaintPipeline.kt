package com.mangatranslator.inpaint

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import com.mangatranslator.bubble.BubbleType
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CancellationException

/** Input descriptor for a single detected speech bubble to clean. */
data class BubbleInpaintInput(
    val rect: Rect,
    val bubbleType: BubbleType,
    val maskBitmap: Bitmap?
)

/** Per-bubble output: transparent-outside-text ARGB patch (null = classic bordered fill) + dark-bg flag. */
data class BubbleInpaintResult(
    val patch: Bitmap? = null,
    val isDark: Boolean = false
)

/**
 * End-to-end hybrid bubble text removal pipeline:
 *  1. Runs `TextSegmenter` (384x384 FP16) per bubble crop (+12px context margin) and dilates by 4px.
 *  2. Simple uniform/flat bubbles (white, off-white/cream, flat gray/black/color) -> paints only the
 *     text mask with the median background RGB (~0ms), preserving 100% of original bubble borders.
 *  3. Complex bubbles (screentone, hatching, gradients, floating text over art):
 *     - When [useHayaiForComplex] is true (default AI Inpaint mode): expands mask across contiguous
 *       white outline halos and runs `HayaiInpainter` (512x512 FP16) on clustered native ROIs.
 *     - When [useHayaiForComplex] is false (Border Fill mode): skips Hayai and returns `patch = null`
 *       so `BubbleOverlayRenderer` draws its classic bordered mask fill.
 *  4. Detects dark bubble backgrounds (`medianLuma < 100`) so translated text automatically renders
 *     in white with a black outline (`isDark = true`).
 */
class BubbleInpaintPipeline(context: Context) {

    companion object {
        private const val TAG = "BubbleInpaint"
        private const val CROP_MARGIN_PX = 12
        const val DEFAULT_DILATE_PX = 4
        const val MIN_DILATE_PX = 0
        const val MAX_DILATE_PX = 12
        private const val DIALOGUE_BORDER_ERODE_PX = 2
    }

    private val textSegmenter = TextSegmenter(context)
    private val hayaiInpainter = HayaiInpainter(context)

    private class PendingHayaiBubble(
        val index: Int,
        val rect: Rect,
        val textMask: BooleanArray,
        val isDark: Boolean
    )

    private class FlatFillRecord(
        val rect: Rect,
        val textMask: BooleanArray,
        val fillRgb: Int
    )

    fun processBubbles(
        fullBitmap: Bitmap,
        bubbles: List<BubbleInpaintInput>,
        useHayaiForComplex: Boolean = true,
        dilatePx: Int = DEFAULT_DILATE_PX
    ): List<BubbleInpaintResult> {
        if (bubbles.isEmpty() || fullBitmap.isRecycled) return List(bubbles.size) { BubbleInpaintResult() }
        val pageW = fullBitmap.width
        val pageH = fullBitmap.height
        if (pageW <= 0 || pageH <= 0) return List(bubbles.size) { BubbleInpaintResult() }

        val effectiveDilatePx = dilatePx.coerceIn(MIN_DILATE_PX, MAX_DILATE_PX)
        val tTotal0 = SystemClock.uptimeMillis()
        val results = MutableList(bubbles.size) { BubbleInpaintResult() }
        val pendingHayai = ArrayList<PendingHayaiBubble>()
        val flatFills = ArrayList<FlatFillRecord>()
        var segMsTotal = 0L
        var nFlat = 0
        var nComplexBorderFallback = 0
        var nEmpty = 0
        var nDark = 0

        try {
            // Stage 1: Per-bubble text segmentation + flat-background fast path
            for (i in bubbles.indices) {
                val b = bubbles[i]
                // Scope: ONLY YOLO speech bubbles (DIALOGUE + NARRATIVE), never OUT
                if (b.bubbleType == BubbleType.OUT) continue
                val yoloMaskBmp = b.maskBitmap
                if (yoloMaskBmp == null || yoloMaskBmp.isRecycled) continue

                val x1 = b.rect.left.coerceIn(0, pageW)
                val y1 = b.rect.top.coerceIn(0, pageH)
                val x2 = b.rect.right.coerceIn(x1, pageW)
                val y2 = b.rect.bottom.coerceIn(y1, pageH)
                val bw = x2 - x1
                val bh = y2 - y1
                if (bw < 8 || bh < 8) continue

                try {
                    val mx1 = max(0, x1 - CROP_MARGIN_PX)
                    val my1 = max(0, y1 - CROP_MARGIN_PX)
                    val mx2 = min(pageW, x2 + CROP_MARGIN_PX)
                    val my2 = min(pageH, y2 + CROP_MARGIN_PX)
                    val mw = mx2 - mx1
                    val mh = my2 - my1

                    val marginCrop = Bitmap.createBitmap(fullBitmap, mx1, my1, mw, mh)
                    val rawMarginMask: BooleanArray
                    try {
                        val tSeg0 = SystemClock.uptimeMillis()
                        rawMarginMask = textSegmenter.segment(marginCrop)
                        segMsTotal += SystemClock.uptimeMillis() - tSeg0
                    } finally {
                        if (!marginCrop.isRecycled) marginCrop.recycle()
                    }

                    // Slice raw text mask back to exact bubble rect (bw x bh)
                    val rawInRect = BooleanArray(bw * bh)
                    val ox = x1 - mx1
                    val oy = y1 - my1
                    for (ry in 0 until bh) {
                        System.arraycopy(rawMarginMask, (oy + ry) * mw + ox, rawInRect, ry * bw, bw)
                    }

                    // Resize YOLO proto mask to (bw x bh) boolean mask and fetch crop pixels early
                    // so actual contrasting bubble-border ink can be protected before dilation.
                    val bubbleMask = scaleMaskToBool(yoloMaskBmp, bw, bh)
                    val cropPixels = IntArray(bw * bh)
                    fullBitmap.getPixels(cropPixels, 0, bw, x1, y1, bw, bh)

                    val dialogGuard: BooleanArray? = if (b.bubbleType == BubbleType.DIALOGUE) {
                        val eroded = InpaintMaskOps.erodeDisk(bubbleMask, bw, bh, DIALOGUE_BORDER_ERODE_PX)
                        if (eroded.any { it }) eroded else bubbleMask
                    } else null

                    var barrierMask: BooleanArray? = if (dialogGuard != null) {
                        val borderInkMask = InpaintMaskOps.detectBorderInkMask(
                            argbPixels = cropPixels,
                            bubbleMask = bubbleMask,
                            rawTextMask = rawInRect,
                            w = bw,
                            h = bh
                        )
                        BooleanArray(bw * bh) { idx -> !dialogGuard[idx] || borderInkMask[idx] }
                    } else null

                    var textMask = InpaintMaskOps.dilateWithBarrier(
                        seedMask = rawInRect,
                        barrierMask = barrierMask,
                        w = bw,
                        h = bh,
                        radius = effectiveDilatePx
                    )

                    if (!textMask.any { it }) {
                        nEmpty++
                        continue
                    }

                    val flatRes = InpaintMaskOps.classifyFlatBackground(cropPixels, bubbleMask, textMask, bw, bh)
                    val isDark = flatRes.isDarkBackground
                    if (isDark) nDark++

                    if (flatRes.isFlat) {
                        // Flat NARRATIVE boxes (rectangular caption frames) still need border-ink
                        // protection so dilation never eats their sharp outline. Textured/non-flat
                        // NARRATIVE regions (floating white-halo text over art/hatching) skip the
                        // border guard so surrounding art strokes don't trap bright halo pixels.
                        if (b.bubbleType == BubbleType.NARRATIVE) {
                            val borderInkMask = InpaintMaskOps.detectBorderInkMask(
                                argbPixels = cropPixels,
                                bubbleMask = bubbleMask,
                                rawTextMask = rawInRect,
                                w = bw,
                                h = bh
                            )
                            if (borderInkMask.any { it }) {
                                barrierMask = borderInkMask
                                textMask = InpaintMaskOps.dilateWithBarrier(
                                    seedMask = rawInRect,
                                    barrierMask = borderInkMask,
                                    w = bw,
                                    h = bh,
                                    radius = effectiveDilatePx
                                )
                                if (!textMask.any { it }) {
                                    nEmpty++
                                    continue
                                }
                            }
                        }
                        nFlat++
                        val fillSource = IntArray(bw * bh) { flatRes.medianRgb }
                        val patchPixels = InpaintMaskOps.buildTransparentPatchPixels(fillSource, textMask, bw, bh)
                        val patch = Bitmap.createBitmap(patchPixels, bw, bh, Bitmap.Config.ARGB_8888)
                        flatFills.add(FlatFillRecord(Rect(x1, y1, x2, y2), textMask, flatRes.medianRgb))
                        results[i] = BubbleInpaintResult(patch = patch, isDark = isDark)
                    } else if (!useHayaiForComplex) {
                        // Border Fill mode: complex bubbles fall back to classic bordered mask rendering
                        nComplexBorderFallback++
                        results[i] = BubbleInpaintResult(patch = null, isDark = isDark)
                    } else {
                        val expanded = InpaintMaskOps.expandWhiteHalo(
                            baseMask = textMask,
                            argbPixels = cropPixels,
                            w = bw,
                            h = bh,
                            barrierMask = barrierMask
                        )
                        pendingHayai.add(PendingHayaiBubble(i, Rect(x1, y1, x2, y2), expanded, isDark))
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.w(TAG, "Bubble #$i seg/flat failed (fallback): ${t.message}")
                    results[i] = BubbleInpaintResult()
                }
            }

            // Stage 2: Run Hayai Inpaint Nano only on complex bubbles (ROI clustered at native 512x512)
            var hayaiStats = HayaiInpainter.InpaintStats(0, 0L)
            if (useHayaiForComplex && pendingHayai.isNotEmpty()) {
                val pagePixels = IntArray(pageW * pageH)
                fullBitmap.getPixels(pagePixels, 0, pageW, 0, 0, pageW, pageH)
                // Apply flat fills to working canvas first so neighbor bubbles peeking into
                // a Hayai ROI's 72px context border are already clean.
                for (flat in flatFills) {
                    val r = flat.rect
                    val bw = r.width()
                    val bh = r.height()
                    for (ry in 0 until bh) {
                        val dstRow = (r.top + ry) * pageW + r.left
                        val srcRow = ry * bw
                        for (rx in 0 until bw) {
                            if (flat.textMask[srcRow + rx]) {
                                pagePixels[dstRow + rx] = flat.fillRgb
                            }
                        }
                    }
                }
                val pageHoleMask = BooleanArray(pageW * pageH)
                for (item in pendingHayai) {
                    val r = item.rect
                    val bw = r.width()
                    val bh = r.height()
                    for (ry in 0 until bh) {
                        val dstRow = (r.top + ry) * pageW + r.left
                        val srcRow = ry * bw
                        for (rx in 0 until bw) {
                            if (item.textMask[srcRow + rx]) {
                                pageHoleMask[dstRow + rx] = true
                            }
                        }
                    }
                }

                hayaiStats = hayaiInpainter.inpaintRegionsInPlace(pagePixels, pageHoleMask, pageW, pageH)

                for (item in pendingHayai) {
                    val r = item.rect
                    val bw = r.width()
                    val bh = r.height()
                    val cropOut = IntArray(bw * bh)
                    for (ry in 0 until bh) {
                        System.arraycopy(pagePixels, (r.top + ry) * pageW + r.left, cropOut, ry * bw, bw)
                    }
                    val patchPixels = InpaintMaskOps.buildTransparentPatchPixels(cropOut, item.textMask, bw, bh)
                    val patch = Bitmap.createBitmap(patchPixels, bw, bh, Bitmap.Config.ARGB_8888)
                    results[item.index] = BubbleInpaintResult(patch = patch, isDark = item.isDark)
                }
            }

            val totalMs = SystemClock.uptimeMillis() - tTotal0
            val modeTag = if (useHayaiForComplex) "AI" else "BORDER"
            Log.i(
                TAG,
                "Inpaint[$modeTag d=${effectiveDilatePx}px] done: total=${totalMs}ms | seg=${segMsTotal}ms | hayai=${hayaiStats.inferMs}ms (${hayaiStats.roiPasses} ROI) | " +
                    "bubbles=${bubbles.size} (FLAT=$nFlat, HAYAI=${pendingHayai.size}, BORDER=$nComplexBorderFallback, DARK=$nDark, EMPTY=$nEmpty)"
            )
            return results
        } catch (e: CancellationException) {
            recyclePatches(results)
            throw e
        } catch (t: Throwable) {
            Log.e(TAG, "Inpaint pipeline failed (falling back to solid fill): ${t.message}", t)
            recyclePatches(results)
            return List(bubbles.size) { BubbleInpaintResult() }
        }
    }

    private fun recyclePatches(results: List<BubbleInpaintResult>) {
        results.forEach { it.patch?.let { p -> if (!p.isRecycled) p.recycle() } }
    }

    private fun scaleMaskToBool(maskBmp: Bitmap, targetW: Int, targetH: Int): BooleanArray {
        val scaled = if (maskBmp.width != targetW || maskBmp.height != targetH) {
            Bitmap.createScaledBitmap(maskBmp, targetW, targetH, true)
        } else maskBmp
        val pixels = IntArray(targetW * targetH)
        try {
            scaled.getPixels(pixels, 0, targetW, 0, 0, targetW, targetH)
        } finally {
            if (scaled !== maskBmp && !scaled.isRecycled) scaled.recycle()
        }
        return BooleanArray(pixels.size) { idx -> ((pixels[idx] ushr 24) and 0xFF) >= 128 }
    }

    fun close() {
        textSegmenter.close()
        hayaiInpainter.close()
    }
}
