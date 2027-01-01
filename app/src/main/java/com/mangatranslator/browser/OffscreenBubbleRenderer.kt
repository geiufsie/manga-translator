package com.mangatranslator.browser

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.DisplayMetrics
import android.util.Log
import com.mangatranslator.bubble.BubbleType
import com.mangatranslator.service.BubbleOverlayRenderer
import com.mangatranslator.service.OcrResult
import kotlin.math.roundToInt

/**
 * Offscreen Bitmap renderer for Browser inline translation & Reader Mode.
 *
 * Directly reuses [BubbleOverlayRenderer.computeLayouts] and [BubbleOverlayRenderer.buildStyledBubbleText]
 * so web mode executes the EXACT same typesetting engine as Overlay mode:
 *  - Identical mask-aware contour packing (`BubbleMaskTypesetter`)
 *  - Identical narrow-bubble waist padding & word clamping (`BubbleTextLayoutHelper`)
 *  - Identical page-wide font harmonization & font size overrides
 *  - Identical inscribed-anchor bounded overlap resolution & fair midpoint splitting (`BubbleOverlapResolver`)
 *  - Identical two-pass stroke-then-fill drawing & `ascent` / `lineSpacingMult` baseline math
 */
object OffscreenBubbleRenderer {

    const val TAG = "MTOffscreen"

    data class FontConfig(
        val speechTypeface: Typeface = Typeface.DEFAULT_BOLD,
        val thoughtTypeface: Typeface = Typeface.DEFAULT,
        val outTypeface: Typeface = thoughtTypeface,
        val speechStyle: Int = Typeface.NORMAL,
        val thoughtStyle: Int = Typeface.NORMAL,
        val outStyle: Int = thoughtStyle,
        val bubbleDistinction: Boolean = true,
        val fontSizeOverrides: Map<String, Float> = emptyMap()
    )

    /**
     * Renders [results] + [translations] onto a fresh mutable copy of [srcBitmap].
     * Caller owns the returned Bitmap and is responsible for recycling it.
     */
    fun render(
        context: Context,
        srcBitmap: Bitmap,
        results: List<OcrResult>,
        translations: List<String>,
        fontConfig: FontConfig = FontConfig()
    ): Bitmap {
        val tRender0 = SystemClock.uptimeMillis()
        val out = try {
            srcBitmap.copy(Bitmap.Config.ARGB_8888, true)
                ?: throw IllegalStateException("Failed copying bitmap for offscreen render")
        } catch (oom: OutOfMemoryError) {
            Log.e(TAG, "OOM copying ${srcBitmap.width}x${srcBitmap.height} bitmap for offscreen render")
            throw oom
        }

        var succeeded = false
        try {
            val canvas = Canvas(out)
            val pageW = out.width
            val pageH = out.height

            if (results.isEmpty() || translations.isEmpty()) {
                succeeded = true
                return out
            }

            // Step 1: Match phone's portrait logical dp width so sp sizes feel identical to Overlay mode
            val resDm = context.resources.displayMetrics
            val phoneWidthDp = if (resDm.density > 0f) {
                (minOf(resDm.widthPixels, resDm.heightPixels) / resDm.density).coerceIn(360f, 440f)
            } else {
                412f
            }
            val effectiveDensity = (pageW / phoneWidthDp).coerceIn(1.5f, 4.0f)
            val dpToPx: (Int) -> Int = { v -> (v * effectiveDensity).roundToInt().coerceAtLeast(1) }

            // Build a fresh DisplayMetrics so TypedValue.applyDimension(SP) computes exact sp * effectiveDensity
            @Suppress("DEPRECATION")
            val dm = DisplayMetrics().apply {
                density = effectiveDensity
                scaledDensity = effectiveDensity
                densityDpi = (effectiveDensity * 160f).roundToInt()
                widthPixels = pageW
                heightPixels = pageH
            }

            // Create a fresh BubbleOverlayRenderer instance per render (thread-safe, zero WindowManager/Views)
            val renderer = BubbleOverlayRenderer(
                context = context,
                windowManager = null,
                displayMetrics = dm,
                dpToPx = dpToPx,
                activeOverlays = mutableListOf(),
                activeMaskBitmaps = mutableListOf(),
                getScreenBounds = { pageW to pageH },
                getMinTopY = { 0 }
            )
            renderer.setBubbleDistinctionEnabled(fontConfig.bubbleDistinction)
            renderer.setFont(BubbleType.DIALOGUE, fontConfig.speechTypeface, fontConfig.speechStyle)
            renderer.setFont(BubbleType.NARRATIVE, fontConfig.thoughtTypeface, fontConfig.thoughtStyle)
            renderer.setFont(BubbleType.OUT, fontConfig.outTypeface, fontConfig.outStyle)
            for ((key, sizeSp) in fontConfig.fontSizeOverrides) {
                renderer.setFontSizeOverride(key, sizeSp)
            }

            val tPack0 = SystemClock.uptimeMillis()
            val upperTranslations = translations.map { it.trim().uppercase() }
            val layouts = renderer.computeLayouts(results, upperTranslations)
            val tDraw0 = SystemClock.uptimeMillis()

            // Step 2: Draw inpaint patches ONLY for bubbles that actually have a rendered layout
            // (matches OverlayService: untranslated/blank bubbles keep original text intact).
            val patchPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
            for (l in layouts) {
                val patch = l.inpaintedPatch
                val br = l.bubbleRect
                if (patch != null && !patch.isRecycled && br != null) {
                    canvas.drawBitmap(patch, null, br, patchPaint)
                }
            }

            // Step 3: Draw no-inpaint mask layers grouped by borderGroupId (strokes below fills, matching Overlay)
            val maskStrokeW = effectiveDensity * 1f // 1dp, matches BubbleOverlayRenderer
            val noInpaintMasks = layouts
                .filter {
                    val hasPatch = it.inpaintedPatch != null && !it.inpaintedPatch.isRecycled && it.bubbleRect != null
                    !hasPatch && !it.isOcrMode && it.maskBitmap != null && !it.maskBitmap.isRecycled && it.bubbleRect != null
                }
                .sortedBy { it.borderGroupId }
            if (noInpaintMasks.isNotEmpty()) {
                val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = maskStrokeW * 2f
                }
                val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.FILL
                }
                val grouped = noInpaintMasks.groupBy { it.borderGroupId }
                for (groupLayouts in grouped.values) {
                    // Pass A: borders for this group (OUT has blurred mask matching Overlay renderBubbleOverlayAt)
                    for (l in groupLayouts) {
                        val br = l.bubbleRect ?: continue
                        val bgColor = if (l.isDark) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
                        val borderColor = if (l.isDark) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
                        if (l.bubbleType == BubbleType.OUT) {
                            drawBlurredMask(canvas, l.maskBitmap, br, maskStrokeW, bgColor, borderColor, dpToPx)
                        } else {
                            val rectF = RectF(br.left.toFloat(), br.top.toFloat(), br.right.toFloat(), br.bottom.toFloat())
                            strokePaint.color = borderColor
                            if (l.bubbleType == BubbleType.NARRATIVE) {
                                canvas.drawRect(rectF, strokePaint)
                            } else {
                                canvas.drawOval(rectF, strokePaint)
                            }
                        }
                    }
                    // Pass B: fills for this group (smoothly merges overlapping borders of same-group bubbles)
                    for (l in groupLayouts) {
                        if (l.bubbleType == BubbleType.OUT) continue
                        val br = l.bubbleRect ?: continue
                        val rectF = RectF(br.left.toFloat(), br.top.toFloat(), br.right.toFloat(), br.bottom.toFloat())
                        fillPaint.color = if (l.isDark) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
                        if (l.bubbleType == BubbleType.NARRATIVE) {
                            canvas.drawRect(rectF, fillPaint)
                        } else {
                            canvas.drawOval(rectF, fillPaint)
                        }
                    }
                }
            }

            // Step 3b: Fallback solid background for layouts with neither an inpaint patch nor a custom mask
            // (matches textView.background GradientDrawable in BubbleOverlayRenderer.renderBubbleOverlayAt).
            val fallbackBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
            for (l in layouts) {
                val hasPatch = l.inpaintedPatch != null && !l.inpaintedPatch.isRecycled && l.bubbleRect != null
                val hasCustomMask = !l.isOcrMode && l.maskBitmap != null && !l.maskBitmap.isRecycled && l.bubbleRect != null
                if (hasPatch || hasCustomMask) continue
                fallbackBgPaint.color = if (l.isDark) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
                val rectF = RectF(l.x.toFloat(), l.y.toFloat(), (l.x + l.w).toFloat(), (l.y + l.h).toFloat())
                val ratio = if (l.bubbleH > 0) l.w.toFloat() / l.bubbleH else 1f
                val cornerRadius = when (l.bubbleType) {
                    BubbleType.NARRATIVE -> 0f
                    BubbleType.OUT -> dpToPx(6).toFloat()
                    BubbleType.DIALOGUE -> when {
                        ratio in 0.65f..1.55f -> minOf(l.w, l.bubbleH) * 0.50f
                        ratio < 0.4f || ratio > 2.5f -> minOf(l.w, l.bubbleH) * 0.15f
                        else -> minOf(l.w, l.bubbleH) * 0.32f
                    }
                } * 1.1f
                when {
                    l.h > l.bubbleH -> {
                        val extRadius = (cornerRadius * 0.6f).coerceAtLeast(dpToPx(6).toFloat() * 1.1f)
                        val path = android.graphics.Path().apply {
                            addRoundRect(
                                rectF,
                                floatArrayOf(
                                    cornerRadius, cornerRadius, cornerRadius, cornerRadius,
                                    extRadius, extRadius, extRadius, extRadius
                                ),
                                android.graphics.Path.Direction.CW
                            )
                        }
                        canvas.drawPath(path, fallbackBgPaint)
                    }
                    l.isOval && l.h <= l.bubbleH -> canvas.drawOval(rectF, fallbackBgPaint)
                    cornerRadius > 0f -> canvas.drawRoundRect(rectF, cornerRadius, cornerRadius, fallbackBgPaint)
                    else -> canvas.drawRect(rectF, fallbackBgPaint)
                }
            }

            // Step 4: Draw text using exact BubbleOverlayRenderer.renderBubbleOverlayAt math (two-pass stroke then fill)
            val strokeW = dpToPx(2).toFloat()
            var shapedCount = 0
            for (l in layouts) {
                val textColor = if (l.isDark) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
                val textStrokeColor = if (l.isDark) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
                val styleType = if (fontConfig.bubbleDistinction) l.bubbleType else BubbleType.DIALOGUE
                val tf = renderer.bubbleTypefaceFor(styleType)
                val fontPx = l.fontSize * effectiveDensity

                val drawPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                    density = dm.density
                    typeface = tf
                    textSize = fontPx
                }

                val shapedLines = l.shapedLines?.takeIf { !l.isOcrMode && it.isNotEmpty() }
                if (shapedLines != null) {
                    shapedCount++
                    val ascent = drawPaint.fontMetrics.ascent
                    drawPaint.style = Paint.Style.STROKE
                    drawPaint.strokeWidth = strokeW
                    drawPaint.strokeJoin = Paint.Join.ROUND
                    drawPaint.color = textStrokeColor
                    for (line in shapedLines) {
                        canvas.drawText(line.text, l.x + line.xOffset.toFloat(), l.y + line.yOffset - ascent, drawPaint)
                    }
                    drawPaint.style = Paint.Style.FILL
                    drawPaint.strokeWidth = 0f
                    drawPaint.color = textColor
                    for (line in shapedLines) {
                        canvas.drawText(line.text, l.x + line.xOffset.toFloat(), l.y + line.yOffset - ascent, drawPaint)
                    }
                } else {
                    val styledText = renderer.buildStyledBubbleText(l.text)
                    val layoutW = (l.w - l.padPx * 2).coerceAtLeast(1)
                    val availH = (l.h - l.padYPx * 2).coerceAtLeast(1)
                    val preferTightBreak = layoutW < (l.bubbleH - l.padYPx * 2) * 0.65f

                    val fillPaint = TextPaint(drawPaint).apply {
                        style = Paint.Style.FILL
                        strokeWidth = 0f
                        color = textColor
                    }
                    val strokePaint = TextPaint(drawPaint).apply {
                        style = Paint.Style.STROKE
                        strokeWidth = strokeW
                        strokeJoin = Paint.Join.ROUND
                        color = textStrokeColor
                    }
                    val fillLayout = buildStaticLayout(styledText, fillPaint, layoutW, preferTightBreak)
                    val strokeLayout = buildStaticLayout(styledText, strokePaint, layoutW, preferTightBreak)

                    val tx = (l.x + l.padPx).toFloat()
                    val ty = l.y + l.padYPx + (availH - fillLayout.height) * 0.5f
                    canvas.save()
                    canvas.translate(tx, ty)
                    strokeLayout.draw(canvas)
                    fillLayout.draw(canvas)
                    canvas.restore()
                }
            }

            val tEnd = SystemClock.uptimeMillis()
            Log.d(
                TAG,
                "Rendered ${layouts.size} translated bubbles (shaped=$shapedCount) onto ${pageW}x${pageH} page " +
                    "(density=${"%.2f".format(effectiveDensity)}, phoneDp=${"%.0f".format(phoneWidthDp)}) in ${tEnd - tRender0}ms " +
                    "(layout=${tDraw0 - tPack0}ms draw=${tEnd - tDraw0}ms)"
            )
            succeeded = true
            return out
        } finally {
            if (!succeeded && !out.isRecycled) out.recycle()
        }
    }

    private fun drawBlurredMask(
        canvas: Canvas,
        maskBitmap: Bitmap?,
        bubbleRect: Rect,
        maskStrokeW: Float,
        bgColor: Int,
        borderColor: Int,
        dpToPx: (Int) -> Int
    ) {
        if (maskBitmap == null || maskBitmap.isRecycled) return
        val maskW = bubbleRect.width()
        val maskH = bubbleRect.height()
        if (maskW <= 0 || maskH <= 0) return
        val expandedW = (maskW * 1.05f).toInt().coerceAtLeast(1)
        val expandedH = (maskH * 1.05f).toInt().coerceAtLeast(1)
        val dx = (expandedW - maskW) / 2
        val dy = (expandedH - maskH) / 2
        val maskWWithStroke = (expandedW + maskStrokeW * 2).toInt().coerceAtLeast(1)
        val maskHWithStroke = (expandedH + maskStrokeW * 2).toInt().coerceAtLeast(1)
        val left = (bubbleRect.left - dx) - maskStrokeW
        val top = (bubbleRect.top - dy) - maskStrokeW

        var scaledMask: Bitmap? = null
        var blurredBmp: Bitmap? = null
        var bakedMask: Bitmap? = null
        try {
            scaledMask = Bitmap.createScaledBitmap(maskBitmap, expandedW, expandedH, true)
            val blurRadius = (minOf(expandedW, expandedH) * 0.04f).coerceIn(3f, 18f)
            val blurPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                maskFilter = android.graphics.BlurMaskFilter(blurRadius, android.graphics.BlurMaskFilter.Blur.NORMAL)
                isFilterBitmap = true
            }
            blurredBmp = Bitmap.createBitmap(expandedW, expandedH, Bitmap.Config.ARGB_8888)
            Canvas(blurredBmp).drawBitmap(scaledMask, 0f, 0f, blurPaint)
            scaledMask.recycle()
            scaledMask = null

            val slope = 12.0f
            val addTerm = 127.5f - 128f * slope
            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                colorFilter = android.graphics.ColorMatrixColorFilter(
                    android.graphics.ColorMatrix(
                        floatArrayOf(
                            0f, 0f, 0f, 0f, android.graphics.Color.red(bgColor).toFloat(),
                            0f, 0f, 0f, 0f, android.graphics.Color.green(bgColor).toFloat(),
                            0f, 0f, 0f, 0f, android.graphics.Color.blue(bgColor).toFloat(),
                            0f, 0f, 0f, slope, addTerm
                        )
                    )
                )
                isFilterBitmap = true
            }
            val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                colorFilter = android.graphics.ColorMatrixColorFilter(
                    android.graphics.ColorMatrix(
                        floatArrayOf(
                            0f, 0f, 0f, 0f, android.graphics.Color.red(borderColor).toFloat(),
                            0f, 0f, 0f, 0f, android.graphics.Color.green(borderColor).toFloat(),
                            0f, 0f, 0f, 0f, android.graphics.Color.blue(borderColor).toFloat(),
                            0f, 0f, 0f, slope, addTerm
                        )
                    )
                )
                isFilterBitmap = true
            }
            bakedMask = Bitmap.createBitmap(maskWWithStroke, maskHWithStroke, Bitmap.Config.ARGB_8888)
            val bakeCanvas = Canvas(bakedMask)
            val dxArr = floatArrayOf(0f, 0f, -1f, 1f, -0.707f, 0.707f, -0.707f, 0.707f)
            val dyArr = floatArrayOf(-1f, 1f, 0f, 0f, -0.707f, -0.707f, 0.707f, 0.707f)
            for (i in 0 until 8) {
                bakeCanvas.drawBitmap(blurredBmp, maskStrokeW + dxArr[i] * maskStrokeW, maskStrokeW + dyArr[i] * maskStrokeW, strokePaint)
            }
            bakeCanvas.drawBitmap(blurredBmp, maskStrokeW, maskStrokeW, fillPaint)
            canvas.drawBitmap(bakedMask, left, top, null)
        } catch (oom: OutOfMemoryError) {
            Log.e(TAG, "OOM creating blurred OUT mask bitmap; falling back to rounded rect", oom)
            val r = dpToPx(6).toFloat() * 1.1f
            val rectF = RectF(bubbleRect.left.toFloat(), bubbleRect.top.toFloat(), bubbleRect.right.toFloat(), bubbleRect.bottom.toFloat())
            val fallbackFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bgColor; style = Paint.Style.FILL }
            canvas.drawRoundRect(rectF, r, r, fallbackFill)
        } finally {
            scaledMask?.let { if (!it.isRecycled) it.recycle() }
            blurredBmp?.let { if (!it.isRecycled) it.recycle() }
            bakedMask?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    private fun buildStaticLayout(
        text: CharSequence,
        paint: TextPaint,
        width: Int,
        preferTightBreak: Boolean
    ): StaticLayout {
        val strategy = if (preferTightBreak) {
            android.graphics.text.LineBreaker.BREAK_STRATEGY_HIGH_QUALITY
        } else {
            android.graphics.text.LineBreaker.BREAK_STRATEGY_BALANCED
        }
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, width.coerceAtLeast(1))
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setBreakStrategy(strategy)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            .setLineSpacing(0f, BubbleOverlayRenderer.LINE_SPACING_MULT)
            .setIncludePad(true)
            .build()
    }
}
