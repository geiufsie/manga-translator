package com.mangatranslator.service

import android.content.Context
import android.graphics.Bitmap
import android.view.Gravity
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.text.StaticLayout
import android.text.TextPaint
import android.util.Log
import android.util.LruCache
import android.util.TypedValue
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import com.mangatranslator.bubble.BubbleType
import com.mangatranslator.service.OcrResult
import com.mangatranslator.util.safeAddView

/**
 * Chịu trách nhiệm toàn bộ việc render overlay lên màn hình:
 *  - Tính toán layout (font size, vị trí, padding)
 *  - Render manga bubble overlay (OVAL/SQUARE/OUT)
 *  - Render VN text overlay
 *  - Quản lý typeface cho từng loại bubble
 *  - Font scale helpers (calcFont, measureTextHeight, ...)
 *
 * Không có state UI riêng — kết quả render được thêm vào activeOverlays/activeMaskBitmaps
 * do OverlayService sở hữu (truyền by reference).
 */
class BubbleOverlayRenderer(
    private val context: Context,
    private val windowManager: WindowManager?,
    private var displayMetrics: android.util.DisplayMetrics,
    private val dpToPx: (Int) -> Int,
    private val activeOverlays: MutableList<View>,
    private val activeMaskBitmaps: MutableList<Bitmap>,
    private val getScreenBounds: () -> Pair<Int, Int> = { displayMetrics.widthPixels to displayMetrics.heightPixels },
    private val getMinTopY: () -> Int = { 0 }
) {
    /**
     * Per-group layered container:
     *  - child 0: `groupsLayer` — chứa các nhóm bóng thoại theo `borderGroupId`.
     *    Mỗi nhóm có 1 cặp `(strokeLayer, fillLayer)` riêng:
     *    • Các bóng CÙNG `borderGroupId` (bóng thoại đôi/ba cùng loại, không có gạch đen chia cách)
     *      dùng chung `(strokeLayer, fillLayer)` → nền đặc xóa mượt viền ở vùng giao nhau.
     *    • Các bóng KHÁC `borderGroupId` (khác loại hoặc có gạch đen chia cách) nằm ở 2 nhóm xếp tầng
     *      riêng biệt → viền ngăn cách giữa chúng được giữ nguyên vẹn.
     *  - child 1: `textLayer` (top) — toàn bộ TextView chữ dịch nằm trên cùng.
     */
    class OverlayLayerContainer(
        val root: android.widget.FrameLayout,
        val groupsLayer: android.widget.FrameLayout,
        val textLayer: android.widget.FrameLayout
    ) {
        private val groupLayers = HashMap<Int, Pair<android.widget.FrameLayout, android.widget.FrameLayout>>()
        private val orderedGroupIds = ArrayList<Int>()
        private var nextStandaloneId = -2

        fun getOrCreateGroupLayers(context: Context, borderGroupId: Int): Pair<android.widget.FrameLayout, android.widget.FrameLayout> {
            val effectiveId = if (borderGroupId >= 0) borderGroupId else nextStandaloneId--
            return groupLayers.getOrPut(effectiveId) {
                fun mp() = android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT
                )
                val groupRoot = android.widget.FrameLayout(context)
                val strokeLayer = android.widget.FrameLayout(context)
                val fillLayer = android.widget.FrameLayout(context)
                groupRoot.addView(strokeLayer, mp())
                groupRoot.addView(fillLayer, mp())
                // Insert sorted ascending by effectiveId so Z-order is deterministic even during streaming:
                // OUT (<= -2) < DIALOGUE (0, 1) < NARRATIVE (2, 3) -> NARRATIVE border always wins on top.
                var insertIdx = orderedGroupIds.indexOfFirst { it > effectiveId }
                if (insertIdx < 0) insertIdx = orderedGroupIds.size
                orderedGroupIds.add(insertIdx, effectiveId)
                groupsLayer.addView(groupRoot, insertIdx, mp())
                strokeLayer to fillLayer
            }
        }
    }

    /** Handles to views added by [renderBubbleOverlayAt] for streaming reposition/removal. */
    data class RenderedBubbleViews(
        val maskStrokeView: View?,
        val maskFillView: View?,
        val textView: View
    )

    fun createFullScreenOverlayLayoutParams(): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            // Cho phép vẽ tràn vào vùng camera notch / cutout và bỏ inset status/nav bar
            // để gốc (0, 0) khớp tuyệt đối với VirtualDisplay ở cả dọc lẫn ngang.
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            fitInsetsTypes = 0
        }

    fun createLayerContainer(): OverlayLayerContainer {
        val root = android.widget.FrameLayout(context)
        val groupsLayer = android.widget.FrameLayout(context)
        val textLayer = android.widget.FrameLayout(context)
        fun mp() = android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT
        )
        root.addView(groupsLayer, mp())
        root.addView(textLayer, mp())
        // Phòng trường hợp ROM OEM (HyperOS/ColorOS) vẫn tự dịch cửa sổ overlay khỏi (0, 0):
        // đo vị trí vật lý thực trên màn hình và bù translation ngược lại cho cả groupsLayer & textLayer.
        val loc = IntArray(2)
        root.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            v.getLocationOnScreen(loc)
            val tx = -loc[0].toFloat()
            val ty = -loc[1].toFloat()
            if (groupsLayer.translationX != tx || groupsLayer.translationY != ty) {
                groupsLayer.translationX = tx; groupsLayer.translationY = ty
                textLayer.translationX = tx; textLayer.translationY = ty
            }
        }
        return OverlayLayerContainer(root, groupsLayer, textLayer)
    }

    fun removeRenderedBubbleViews(views: RenderedBubbleViews, layerContainer: OverlayLayerContainer) {
        views.maskStrokeView?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        views.maskFillView?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        layerContainer.textLayer.removeView(views.textView)
    }

    fun updateRenderedBubblePosition(views: RenderedBubbleViews, l: OverlayLayout, containerOffsetY: Int) {
        (views.textView.layoutParams as? android.widget.FrameLayout.LayoutParams)?.let { flp ->
            flp.leftMargin = l.x
            flp.topMargin = l.y - containerOffsetY
            flp.width = l.w
            flp.height = l.h
            views.textView.layoutParams = flp
        }
        (views.textView as? TextView)?.let { tv ->
            tv.setPadding(l.padPx, l.padYPx, l.padPx, l.padYPx)
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, l.fontSize)
            val preferTightBreak = (l.w - l.padPx * 2) < (l.bubbleH - l.padYPx * 2) * 0.65f
            tv.breakStrategy = if (preferTightBreak) {
                android.graphics.text.LineBreaker.BREAK_STRATEGY_HIGH_QUALITY
            } else {
                android.graphics.text.LineBreaker.BREAK_STRATEGY_BALANCED
            }
            tv.hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE
            tv.requestLayout()
        }
        val br = l.bubbleRect
        if (br != null && (views.maskStrokeView != null || views.maskFillView != null)) {
            if (l.inpaintedPatch != null) {
                (views.maskFillView?.layoutParams as? android.widget.FrameLayout.LayoutParams)?.let { flp ->
                    flp.leftMargin = br.left
                    flp.topMargin = br.top - containerOffsetY
                    views.maskFillView.layoutParams = flp
                }
            } else {
                val maskStrokeW = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 1f, displayMetrics)
                val maskW = br.width(); val maskH = br.height()
                val expandedW = (maskW * 1.05f).toInt(); val expandedH = (maskH * 1.05f).toInt()
                val dx = (expandedW - maskW) / 2; val dy = (expandedH - maskH) / 2
                val leftM = (br.left - dx) - maskStrokeW.toInt()
                val topM = (br.top - dy) - maskStrokeW.toInt() - containerOffsetY
                for (mv in arrayOf(views.maskStrokeView, views.maskFillView)) {
                    (mv?.layoutParams as? android.widget.FrameLayout.LayoutParams)?.let { flp ->
                        flp.leftMargin = leftM
                        flp.topMargin = topM
                        mv.layoutParams = flp
                    }
                }
            }
        }
    }
    fun updateDisplayMetrics(metrics: android.util.DisplayMetrics) {
        displayMetrics = metrics
    }

    // Typeface Management

    private val bubbleFontBases = mutableMapOf(
        BubbleType.DIALOGUE   to Typeface.DEFAULT,
        BubbleType.NARRATIVE to Typeface.DEFAULT,
        BubbleType.OUT    to Typeface.DEFAULT
    )
    private val bubbleFontStyles = mutableMapOf(
        BubbleType.DIALOGUE   to Typeface.NORMAL,
        BubbleType.NARRATIVE to Typeface.NORMAL,
        BubbleType.OUT    to Typeface.NORMAL
    )
    val bubbleFontStylesForSize = intArrayOf(
        Typeface.NORMAL, Typeface.BOLD, Typeface.ITALIC, Typeface.BOLD_ITALIC
    )
    private val bubbleFontSizeOverrides = mutableMapOf<String, Float>()
    private val bubbleTypefaces = mutableMapOf(
        BubbleType.DIALOGUE   to Typeface.DEFAULT,
        BubbleType.NARRATIVE to Typeface.DEFAULT,
        BubbleType.OUT    to Typeface.DEFAULT
    )

    var bubbleDistinctionEnabled: Boolean = true
        private set

    fun setBubbleDistinctionEnabled(enabled: Boolean) {
        if (bubbleDistinctionEnabled != enabled) {
            bubbleDistinctionEnabled = enabled
            fontLayoutCache.evictAll()
        }
    }

    internal fun effectiveStyleType(type: BubbleType): BubbleType =
        resolveStyleType(type, bubbleDistinctionEnabled)

    fun bubbleTypefaceFor(type: BubbleType) = bubbleTypefaces[type] ?: Typeface.DEFAULT
    fun bubbleFontSizePrefsKey(type: BubbleType, style: Int = bubbleFontStyles[type] ?: Typeface.NORMAL) =
        "bubble_font_size_${type.name.lowercase()}_$style"
    private fun legacyBubbleFontSizePrefsKey(type: BubbleType) = "bubble_font_size_${type.name.lowercase()}"
    fun bubbleFontSizeOverrideFor(type: BubbleType) =
        bubbleFontSizeOverrides[bubbleFontSizePrefsKey(type)]
            ?: bubbleFontSizeOverrides[legacyBubbleFontSizePrefsKey(type)]
            ?: 0f

    fun rebuildTypeface(type: BubbleType) {
        val base  = bubbleFontBases[type]  ?: Typeface.DEFAULT
        val style = bubbleFontStyles[type] ?: Typeface.NORMAL
        bubbleTypefaces[type] = Typeface.create(base, style)
    }

    /** Áp dụng font mới cho một loại bubble. */
    fun setFont(type: BubbleType, base: Typeface, style: Int) {
        bubbleFontBases[type]  = base
        bubbleFontStyles[type] = style
        rebuildTypeface(type)
    }

    fun setBubbleFontBase(type: BubbleType, typeface: Typeface) { bubbleFontBases[type] = typeface }
    fun getBubbleFontStyle(type: BubbleType) = bubbleFontStyles[type] ?: Typeface.NORMAL
    fun setBubbleFontStyle(type: BubbleType, style: Int) { bubbleFontStyles[type] = style }

    /** Lưu override font size (0 = auto). */
    fun setFontSizeOverride(key: String, sp: Float) { bubbleFontSizeOverrides[key] = sp }
    fun getFontSizeOverride(key: String): Float = bubbleFontSizeOverrides[key] ?: 0f
    fun clearFontSizeOverride(key: String) { bubbleFontSizeOverrides.remove(key) }

    // Font Scale Helpers

    private val fontLayoutCache = LruCache<String, Pair<Float, Int>>(1000)
    val fontScalePaint = TextPaint()

    fun spToPx(sp: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, displayMetrics)

    fun buildStyledBubbleText(text: String): CharSequence {
        val result = BubbleTextLayoutHelper.insertBreakableEllipsisSpaces(text)
        if (result.thinSpaceIndices.isEmpty()) return result.text
        return android.text.SpannableString(result.text).apply {
            for (idx in result.thinSpaceIndices) {
                setSpan(
                    android.text.style.AbsoluteSizeSpan(1, false),
                    idx,
                    idx + 1,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
    }

    private fun maxWordWidth(paint: TextPaint, text: String, sp: Float): Float {
        paint.textSize = spToPx(sp)
        val processed = BubbleTextLayoutHelper.insertBreakableEllipsisSpaces(text).text
        return processed.split(RE_WHITESPACE).filter { it.isNotBlank() }
            .maxOfOrNull { paint.measureText(it) } ?: 0f
    }

    private fun newMeasurePaint(tf: Typeface): TextPaint =
        TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.SUBPIXEL_TEXT_FLAG).apply {
            density = displayMetrics.density
            typeface = tf
        }

    private fun measureTextMetrics(
        paint: TextPaint,
        text: CharSequence,
        width: Int,
        preferTightBreak: Boolean = false
    ): Pair<Int, Int> {
        val strategy = if (preferTightBreak) {
            android.graphics.text.LineBreaker.BREAK_STRATEGY_HIGH_QUALITY
        } else {
            android.graphics.text.LineBreaker.BREAK_STRATEGY_BALANCED
        }
        val sl = StaticLayout.Builder.obtain(text, 0, text.length, paint, maxOf(1, width))
            .setBreakStrategy(strategy)
            .setHyphenationFrequency(android.text.Layout.HYPHENATION_FREQUENCY_NONE)
            .setLineSpacing(0f, BubbleTextLayoutHelper.LINE_SPACING_MULT)
            .setIncludePad(true)
            .build()
        var maxLineW = 0f
        for (i in 0 until sl.lineCount) {
            maxLineW = maxOf(maxLineW, sl.getLineWidth(i))
        }
        return kotlin.math.ceil(maxLineW).toInt() to sl.height
    }

    private fun measureTextHeight(paint: TextPaint, text: CharSequence, width: Int, preferTightBreak: Boolean = false): Int =
        measureTextMetrics(paint, text, width, preferTightBreak).second

    fun measureTextHeight(text: CharSequence, width: Int, preferTightBreak: Boolean = false): Int =
        measureTextHeight(fontScalePaint, text, width, preferTightBreak)

    private fun autoMaxFontSp(text: String, availH: Int): Float =
        BubbleTextLayoutHelper.computeAutoMaxFontSp(text, availH, spToPx(1f))

    /** Find a balanced auto font size (0.5sp precision) that fits text within availW x availH. */
    fun calcFont(text: String, availW: Int, availH: Int, clampSingleWords: Boolean = true): Pair<Float, Int> =
        calcFont(TextPaint(fontScalePaint), text, availW, availH, clampSingleWords)

    private fun calcFont(
        paint: TextPaint,
        text: String,
        availW: Int,
        availH: Int,
        clampSingleWords: Boolean = true
    ): Pair<Float, Int> {
        if (availW <= 0 || availH <= 0) return Pair(9f, availH)
        val preferTightBreak = availW < availH * 0.65f
        val cacheKey = "${text.hashCode()}_${availW}_${availH}_${clampSingleWords}_${preferTightBreak}_${paint.typeface?.hashCode() ?: 0}"
        fontLayoutCache.get(cacheKey)?.let { return it }

        val styledText = buildStyledBubbleText(text)
        fun measure(sp: Float): Int {
            paint.textSize = spToPx(sp)
            return measureTextHeight(paint, styledText, availW, preferTightBreak)
        }

        // Binary search in 0.5sp steps (integer half-sp units: 8 = 4.0sp)
        val minHalfSp = 8
        val maxHalfSp = (autoMaxFontSp(text, availH) * 2f).toInt().coerceAtLeast(minHalfSp)
        var lo = minHalfSp
        var hi = maxHalfSp
        var bestHalfSp = minHalfSp
        var bestH = -1
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            val h = measure(mid / 2f)
            if (h <= availH) {
                bestHalfSp = mid
                bestH = h
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        val bestSp = bestHalfSp / 2f
        if (bestH < 0) bestH = measure(minHalfSp / 2f)

        val maxWordW = maxWordWidth(paint, text, bestSp)
        val safeAvailW = maxOf(1f, availW.toFloat())
        val minWordClampSp = minOf(bestSp, 7.0f)
        val result = if (clampSingleWords && maxWordW > safeAvailW && bestSp > minWordClampSp) {
            val rawClamped = bestSp * safeAvailW / maxWordW
            val clampedSp = (kotlin.math.floor(rawClamped * 2f) / 2f).coerceAtLeast(minWordClampSp)
            Pair(clampedSp, measure(clampedSp))
        } else {
            Pair(bestSp, bestH)
        }

        fontLayoutCache.put(cacheKey, result)
        return result
    }

    // Mask / Layout Computation

    private fun rectsFromMask(mask: Bitmap, bubbleRect: Rect): List<Rect> {
        val w = mask.width; val h = mask.height
        if (w <= 0 || h <= 0) return listOf(bubbleRect)
        val pixels = IntArray(w * h)
        mask.getPixels(pixels, 0, w, 0, 0, w, h)
        val single = boxForRegion(pixels, w, h, 0, h, 0, w, bubbleRect)
        return listOf(single ?: bubbleRect)
    }

    private fun boxForRegion(pixels: IntArray, w: Int, h: Int, yStart: Int, yEnd: Int, xStart: Int, xEnd: Int, bubbleRect: Rect): Rect? {
        var minX = Int.MAX_VALUE; var maxX = -1; var minY = Int.MAX_VALUE; var maxY = -1
        val regionH = yEnd - yStart; val regionW = xEnd - xStart
        if (regionH <= 0 || regionW <= 0) return null
        for (ry in 0 until regionH) {
            val py = yStart + ry
            for (rx in 0 until regionW) {
                val px = xStart + rx
                if ((pixels[py * w + px] ushr 24) > 0) {
                    if (px < minX) minX = px; if (px > maxX) maxX = px
                    if (py < minY) minY = py; if (py > maxY) maxY = py
                }
            }
        }
        if (maxX < minX || maxY < minY) return null
        val bw = maxX - minX + 1; val bh = maxY - minY + 1
        val cx = minX + bw / 2f; val cy = minY + bh / 2f
        val effW = bw * 0.90f; val effH = bh * 0.90f
        val rx1 = (cx - effW / 2f).toInt(); val ry1 = (cy - effH / 2f).toInt()
        val rx2 = (cx + effW / 2f).toInt(); val ry2 = (cy + effH / 2f).toInt()
        val sx = bubbleRect.width().toFloat() / w; val sy = bubbleRect.height().toFloat() / h
        return Rect(
            (bubbleRect.left + rx1 * sx).toInt(), (bubbleRect.top + ry1 * sy).toInt(),
            (bubbleRect.left + rx2 * sx).toInt().coerceAtMost(bubbleRect.right),
            (bubbleRect.top  + ry2 * sy).toInt().coerceAtMost(bubbleRect.bottom)
        )
    }

    /**
     * Measure text and return a compact rect sized to fit the text, centered in [selectionRect].
     * Used by region-selection mode to avoid the mask covering the entire selection area.
     */
    fun measureCompactRect(selectionRect: Rect, text: String): Rect {
        val pad = dpToPx(6)
        val (screenW, _) = getScreenBounds()
        val maxW = maxOf(1, screenW - dpToPx(8))
        // Use selection width as max, but don't exceed screen
        val targetW = minOf(selectionRect.width(), maxW)
        val availW = maxOf(1, targetW - pad * 2)
        val paint = TextPaint().apply { typeface = bubbleTypefaceFor(BubbleType.DIALOGUE) }
        // Find optimal font size
        val (fontSize, _) = calcFont(paint, text, availW, selectionRect.height() - pad * 2)
        paint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, fontSize, displayMetrics)
        // Measure actual text dimensions at this font size
        val measuredH = measureTextHeight(paint, text, availW)
        // Get max line width
        val sl = android.text.StaticLayout.Builder.obtain(text, 0, text.length, paint, availW)
            .setAlignment(android.text.Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(0f, 1f)
            .setIncludePad(false)
            .build()
        var maxLineW = 0f
        for (i in 0 until sl.lineCount) {
            maxLineW = maxOf(maxLineW, sl.getLineWidth(i))
        }
        val compactW = (maxLineW + pad * 2 + dpToPx(4)).toInt().coerceIn(dpToPx(40), maxW)
        val compactH = measuredH + pad * 2 + dpToPx(4)
        // Center within selection
        val cx = selectionRect.centerX()
        val cy = selectionRect.centerY()
        val left = (cx - compactW / 2).coerceAtLeast(0)
        val top = (cy - compactH / 2).coerceAtLeast(0)
        return Rect(left, top, left + compactW, top + compactH)
    }

    fun buildLayouts(
        rect: Rect,
        text: String,
        isDark: Boolean,
        bubbleType: BubbleType = BubbleType.DIALOGUE,
        maskBitmap: Bitmap? = null,
        neighborRects: List<Rect> = emptyList(),
        borderGroupId: Int = -1,
        inpaintedPatch: Bitmap? = null,
        neighborMasks: List<Pair<Rect, Bitmap>> = emptyList(),
        allowMaskShaping: Boolean = true
    ): List<OverlayLayout> {
        if (maskBitmap == null) return listOf(buildLayout(rect, text, isDark, bubbleType, rect, neighborRects = neighborRects, borderGroupId = borderGroupId, inpaintedPatch = inpaintedPatch))
        if (allowMaskShaping && bubbleType == BubbleType.DIALOGUE && !maskBitmap.isRecycled) {
            buildShapedDialogueLayout(
                bubbleRect = rect,
                text = text,
                isDark = isDark,
                maskBitmap = maskBitmap,
                neighborMasks = neighborMasks,
                borderGroupId = borderGroupId,
                inpaintedPatch = inpaintedPatch
            )?.let { return listOf(it) }
        }
        val rects = rectsFromMask(maskBitmap, rect)
        return listOf(buildLayout(rect, text, isDark, bubbleType, rects[0], maskBitmap, rect, neighborRects = neighborRects, borderGroupId = borderGroupId, inpaintedPatch = inpaintedPatch))
    }

    private fun maskBitmapToShapeGrid(rect: Rect, maskBitmap: Bitmap): MaskShapeGrid? {
        if (maskBitmap.isRecycled) return null
        val mw = maskBitmap.width
        val mh = maskBitmap.height
        if (mw <= 0 || mh <= 0 || rect.width() <= 0 || rect.height() <= 0) return null
        val pixels = IntArray(mw * mh)
        maskBitmap.getPixels(pixels, 0, mw, 0, 0, mw, mh)
        val boolMask = BooleanArray(pixels.size) { idx -> ((pixels[idx] ushr 24) and 0xFF) >= 128 }
        return MaskShapeGrid(
            rect = IntRect(rect.left, rect.top, rect.right, rect.bottom),
            width = mw,
            height = mh,
            mask = boolMask
        )
    }

    private fun buildShapedDialogueLayout(
        bubbleRect: Rect,
        text: String,
        isDark: Boolean,
        maskBitmap: Bitmap,
        neighborMasks: List<Pair<Rect, Bitmap>>,
        borderGroupId: Int,
        inpaintedPatch: Bitmap?,
        maxFontCapSp: Float? = null
    ): OverlayLayout? {
        val bw = bubbleRect.width()
        val bh = bubbleRect.height()
        if (bw < 16 || bh < 16) return null
        val ownGrid = maskBitmapToShapeGrid(bubbleRect, maskBitmap) ?: return null
        val nbGrids = neighborMasks.mapNotNull { (nr, nm) ->
            if (nr.right <= bubbleRect.left || nr.left >= bubbleRect.right ||
                nr.bottom <= bubbleRect.top || nr.top >= bubbleRect.bottom
            ) return@mapNotNull null
            maskBitmapToShapeGrid(nr, nm)
        }
        val ownErodePx = maxOf(dpToPx(2), (minOf(bw, bh) * 0.045f).toInt().coerceAtMost(dpToPx(4)))
        val nbDilatePx = dpToPx(1)
        val freeMask = BubbleMaskTypesetter.buildFreeMask(ownGrid, nbGrids, ownErodePx, nbDilatePx) ?: return null

        val brk = BubbleTextLayoutHelper.insertBreakableEllipsisSpaces(text)
        val tokens = BubbleMaskTypesetter.tokenize(brk.text, brk.thinSpaceIndices)
        if (tokens.words.isEmpty()) return null

        val styleType = effectiveStyleType(BubbleType.DIALOGUE)
        val paint = newMeasurePaint(bubbleTypefaceFor(styleType))
        val strokePadPx = dpToPx(2)

        fun tryPack(sp: Float): ShapedPackResult? {
            paint.textSize = spToPx(sp)
            val fm = paint.fontMetrics
            val lineH = (fm.descent - fm.ascent) * BubbleTextLayoutHelper.LINE_SPACING_MULT
            return BubbleMaskTypesetter.packTextIntoMask(
                tokens = tokens,
                lineHeightPx = lineH,
                spaceWidthPx = paint.measureText(" "),
                thinGapPx = 0f,
                strokePadPx = strokePadPx,
                fm = freeMask,
                measureWord = { w -> paint.measureText(w) }
            )
        }

        val fixedFontSize = bubbleFontSizeOverrideFor(styleType)
        val bestSp: Float
        val packed: ShapedPackResult
        if (fixedFontSize > 0f) {
            packed = tryPack(fixedFontSize) ?: return null
            bestSp = fixedFontSize
        } else {
            val minHalfSp = 8
            val rawMaxSp = autoMaxFontSp(text, bh)
            val effectiveMaxSp = if (maxFontCapSp != null) minOf(rawMaxSp, maxFontCapSp) else rawMaxSp
            val maxHalfSp = (effectiveMaxSp * 2f).toInt().coerceAtLeast(minHalfSp)
            var lo = minHalfSp
            var hi = maxHalfSp
            var foundSp = -1f
            var foundPack: ShapedPackResult? = null
            while (lo <= hi) {
                val mid = (lo + hi) / 2
                val sp = mid / 2f
                val resPack = tryPack(sp)
                if (resPack != null) {
                    foundSp = sp
                    foundPack = resPack
                    lo = mid + 1
                } else {
                    hi = mid - 1
                }
            }
            if (foundPack == null || foundSp <= 0f) return null
            bestSp = foundSp
            packed = foundPack
        }

        val (screenW, screenH) = getScreenBounds()
        val minTopY = getMinTopY()
        val x = packed.boxX.coerceIn(0, maxOf(0, screenW - packed.boxW))
        val y = packed.boxY.coerceIn(minTopY, maxOf(minTopY, screenH - packed.boxH))
        return OverlayLayout(
            x = x,
            y = y,
            w = packed.boxW,
            h = packed.boxH,
            text = text,
            isDark = isDark,
            fontSize = bestSp,
            bubbleH = bh,
            isOval = true,
            bubbleType = BubbleType.DIALOGUE,
            padPx = strokePadPx,
            padYPx = strokePadPx,
            maskBitmap = maskBitmap,
            bubbleRect = Rect(bubbleRect),
            borderGroupId = borderGroupId,
            inpaintedPatch = inpaintedPatch,
            shapedLines = packed.lines
        )
    }

    private fun buildLayout(
        originalRect: Rect,
        text: String,
        isDark: Boolean,
        bubbleType: BubbleType = BubbleType.DIALOGUE,
        tightRect: Rect,
        maskBitmap: Bitmap? = null,
        bubbleRect: Rect? = null,
        neighborRects: List<Rect> = emptyList(),
        borderGroupId: Int = -1,
        inpaintedPatch: Bitmap? = null
    ): OverlayLayout {
        val clonedBubbleRect = bubbleRect?.let { Rect(it) }
        val hasCustomMaskBg = maskBitmap != null && clonedBubbleRect != null
        val isOval = bubbleType == BubbleType.DIALOGUE; val isSquare = bubbleType == BubbleType.NARRATIVE
        val isVectorMask = isOval || isSquare
        val r = if (hasCustomMaskBg) {
            if (isVectorMask) {
                // Vector mask renders at 1.00x bubbleRect — keep text box matched to 1.00x (no 1.05x inflation)
                Rect(clonedBubbleRect ?: originalRect)
            } else {
                val expandedW = (tightRect.width() * 1.05f).toInt(); val expandedH = (tightRect.height() * 1.05f).toInt()
                val dx = (expandedW - tightRect.width()) / 2; val dy = (expandedH - tightRect.height()) / 2
                Rect(tightRect.left - dx, tightRect.top - dy, tightRect.right + dx, tightRect.bottom + dy)
            }
        } else tightRect
        val pad = dpToPx(6); val w = r.width(); val bubbleH = r.height()
        val hasMask = tightRect !== originalRect && !isVectorMask
        val (padX, padY) = BubbleTextLayoutHelper.computeBubblePadding(w, bubbleH, isOval, pad)
        val (screenW, screenH) = getScreenBounds()
        val minTopY = getMinTopY()
        val maxOverlayW = maxOf(1, screenW - dpToPx(8))
        val neighborCapW = if (neighborRects.isNotEmpty()) {
            BubbleOverlapResolver.computeNeighborAwareMaxWidth(
                rect = IntRect(r.left, r.top, r.right, r.bottom),
                neighbors = neighborRects.map { IntRect(it.left, it.top, it.right, it.bottom) },
                screenW = screenW,
                minGapPx = dpToPx(1)
            )
        } else maxOverlayW
        val maxExpandW = minOf(maxOverlayW, neighborCapW).coerceAtLeast(minOf(w, maxOverlayW))
        val minW = if (!hasMask && !isOval) {
            maxOf(w, (bubbleH * 0.35f).toInt()).coerceAtMost(maxExpandW)
        } else w
        val baseW = minOf(minW, maxOverlayW)
        val availW = maxOf(1, baseW - padX * 2); val availH = maxOf(1, bubbleH - padY * 2)
        val styleType = effectiveStyleType(bubbleType)
        val localPaint = newMeasurePaint(bubbleTypefaceFor(styleType))
        val styledText = buildStyledBubbleText(text)
        val fixedFontSize = bubbleFontSizeOverrideFor(styleType)
        var fontSize: Float; var measuredH: Int
        var expandedW = baseW
        var effPadX = padX
        if (fixedFontSize > 0f) {
            localPaint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, fixedFontSize, displayMetrics)
            fontSize = fixedFontSize
            val wordW = maxWordWidth(localPaint, text, fontSize)
            val currentAvailW = maxOf(availW, wordW.toInt() + 1)
            measuredH = measureTextHeight(localPaint, styledText, currentAvailW, currentAvailW < availH * 0.65f)
            expandedW = maxOf(baseW, currentAvailW + effPadX * 2).coerceAtMost(maxExpandW)
        } else {
            val (fs, mh) = calcFont(localPaint, text, availW, availH)
            fontSize = fs
            measuredH = mh

            // Narrow vertical ovals are wider around their central "waist" than at ±34% height.
            // When text sits in the middle waist cleanly, reclaim tighter waist padding before widening.
            if (isOval && baseW < bubbleH * 0.75f && fontSize < 11.5f) {
                val waistPadX = BubbleTextLayoutHelper.computeWaistPadX(
                    w = baseW,
                    bubbleH = bubbleH,
                    textH = measuredH + padY * 2,
                    basePadX = padX,
                    minMarginPx = dpToPx(2)
                )
                if (waistPadX < effPadX) {
                    val waistAvailW = maxOf(1, baseW - waistPadX * 2)
                    val (waistFs, waistMh) = calcFont(localPaint, text, waistAvailW, availH)
                    if ((waistFs > fontSize || (waistFs >= fontSize && waistMh < measuredH)) &&
                        waistMh + padY * 2 <= (bubbleH * 0.75f).toInt()
                    ) {
                        effPadX = waistPadX
                        fontSize = waistFs
                        measuredH = waistMh
                    }
                }
            }

            // For cramped narrow vertical bubbles (< 8.5sp), modestly widen text box so a single long word
            // doesn't crush font size; cap expansion by neighbor clearance so we don't slam into adjacent bubbles.
            val idealComfortSp = minOf(12f, autoMaxFontSp(text, availH))
            val comfortWordW = maxWordWidth(localPaint, text, idealComfortSp)
            val widenedW = BubbleTextLayoutHelper.computeNarrowBubbleExpandedWidth(
                baseW = baseW,
                bubbleH = bubbleH,
                maxOverlayW = maxExpandW,
                requiredWordW = comfortWordW,
                padX = effPadX,
                currentFontSp = fontSize,
                isOvalWithFixedMask = isOval && hasCustomMaskBg
            )
            if (widenedW > expandedW) {
                expandedW = widenedW
                val widerAvailW = maxOf(1, expandedW - effPadX * 2)
                val (newFs, newMh) = calcFont(localPaint, text, widerAvailW, availH)
                if (newFs > fontSize) {
                    fontSize = newFs
                    measuredH = newMh
                } else {
                    expandedW = baseW
                }
            }

            if (!(isOval && hasCustomMaskBg)) {
                val finalWordW = maxWordWidth(localPaint, text, fontSize)
                val finalAvailW = maxOf(1, expandedW - effPadX * 2)
                if (finalWordW > finalAvailW) {
                    val maxAllowedW = minOf(maxExpandW, maxOf(baseW, (r.width() * 1.5f).toInt() + dpToPx(16)))
                    expandedW = minOf(maxAllowedW, (finalWordW + effPadX * 2).toInt() + dpToPx(4))
                    val newAvailW = maxOf(1, expandedW - effPadX * 2)
                    localPaint.textSize = spToPx(fontSize)
                    measuredH = measureTextHeight(localPaint, styledText, newAvailW, newAvailW < availH * 0.65f)
                }
            }
        }
        val finalW: Int
        val finalH: Int
        val outPadX: Int
        val outPadY: Int
        if (hasCustomMaskBg) {
            // Mask layer draws the bubble background separately (`textView.background == null`).
            // Shrink TextView bounds to actual rendered text ink + diacritic-safe vertical padding
            // and stroke safety margin so TextView wraps identically to StaticLayout without clipping accents.
            val tightPadX = dpToPx(2)
            val tightPadY = maxOf(dpToPx(3), (spToPx(fontSize) * 0.14f).toInt())
            val strokeMargin = dpToPx(2)
            val wrapAvailW = maxOf(1, expandedW - effPadX * 2)
            localPaint.textSize = spToPx(fontSize)
            val (actualW, actualH) = measureTextMetrics(localPaint, styledText, wrapAvailW, wrapAvailW < availH * 0.65f)
            val wordFloorW = kotlin.math.ceil(maxWordWidth(localPaint, text, fontSize)).toInt()
            val contentW = maxOf(actualW, wordFloorW)
            val maxSafeW = maxOf(wrapAvailW + tightPadX * 2 + strokeMargin, wordFloorW + tightPadX * 2 + strokeMargin)
                .coerceAtMost(expandedW.coerceAtMost(maxOverlayW))
            val minTextW = minOf(maxSafeW, dpToPx(12))
            finalW = (contentW + tightPadX * 2 + strokeMargin).coerceIn(minTextW, maxOf(minTextW, maxSafeW))
            finalH = (actualH + tightPadY * 2).coerceAtLeast(dpToPx(12))
            outPadX = tightPadX
            outPadY = tightPadY
        } else {
            val expandedH = measuredH + padY * 2
            val extraW = dpToPx(4)
            val rawFinalW = expandedW.coerceAtMost(maxOverlayW) + extraW
            finalW = if (expandedW > w && neighborRects.isNotEmpty()) {
                rawFinalW.coerceAtMost(maxOf(w + extraW, maxExpandW)).coerceAtMost(screenW)
            } else {
                rawFinalW.coerceAtMost(screenW)
            }
            finalH = expandedH + dpToPx(2)
            outPadX = effPadX
            outPadY = padY
        }
        val cx = r.left + r.width() / 2; val cy = r.top + r.height() / 2
        val x = (cx - finalW / 2).coerceIn(0, maxOf(0, screenW - finalW))
        val y = (cy - finalH / 2).coerceIn(minTopY, maxOf(minTopY, screenH - finalH))
        return OverlayLayout(
            x = x,
            y = y,
            w = finalW,
            h = finalH,
            text = text,
            isDark = isDark,
            fontSize = fontSize,
            bubbleH = bubbleH,
            isOval = isOval,
            bubbleType = bubbleType,
            padPx = outPadX,
            padYPx = outPadY,
            maskBitmap = maskBitmap,
            bubbleRect = clonedBubbleRect,
            borderGroupId = borderGroupId,
            inpaintedPatch = inpaintedPatch
        )
    }

    /**
     * Computes the inscribed safe rectangle inside `l.bubbleRect` so oval bubbles never let text
     * drift out through their curved top/bottom/side borders.
     */
    private fun computeInscribedAnchor(l: OverlayLayout): IntRect? {
        val br = l.bubbleRect ?: return null
        val (padX, padY) = BubbleTextLayoutHelper.computeBubblePadding(
            w = br.width(),
            h = br.height(),
            isOval = l.isOval,
            minPadPx = dpToPx(6)
        )
        // Leave a small 2dp breathing room inside the ellipse border while keeping text strictly inscribed
        val tightPad = dpToPx(2)
        val insetX = (padX - tightPad).coerceAtLeast(0)
        val insetY = (padY - tightPad).coerceAtLeast(0)
        val left = br.left + insetX
        val top = br.top + insetY
        val right = (br.right - insetX).coerceAtLeast(left + 1)
        val bottom = (br.bottom - insetY).coerceAtLeast(top + 1)
        return IntRect(left, top, right, bottom)
    }

    private fun toResolvableBubble(l: OverlayLayout, maskStrokePx: Int): ResolvableBubble {
        val hasCustomMask = l.maskBitmap != null && l.bubbleRect != null && !l.isOcrMode
        val isVectorMask = l.bubbleType == BubbleType.DIALOGUE || l.bubbleType == BubbleType.NARRATIVE
        val br = l.bubbleRect?.let { IntRect(it.left, it.top, it.right, it.bottom) }
        val inscribed = if (hasCustomMask) computeInscribedAnchor(l) else null
        return ResolvableBubble(
            x = l.x,
            y = l.y,
            w = l.w,
            h = l.h,
            bubbleRect = br,
            hasCustomMask = hasCustomMask,
            isVectorMask = isVectorMask,
            maskStrokePx = if (hasCustomMask) maskStrokePx else 0,
            maxDriftOutsideBubblePx = if (hasCustomMask) (if (l.isOval) 0 else dpToPx(1)) else -1,
            safeAnchorRect = inscribed
        )
    }

    private fun applyResolvedToLayout(l: OverlayLayout, resolved: ResolvableBubble) {
        l.x = resolved.x
        l.y = resolved.y
        // Keep l.bubbleRect anchored to original YOLO coordinates so maskView always covers original Japanese ink.
    }

    /** Refits [target] to fit cleanly inside [safe] (recomputing font size & tight bounds). */
    private fun refitLayoutIntoSubRect(target: OverlayLayout, safe: IntRect, fixedCapSp: Float? = null): Boolean {
        val minSafeW = dpToPx(16)
        val minSafeH = dpToPx(12)
        if (safe.width < minSafeW || safe.height < minSafeH) return false

        val tightPadX = dpToPx(2)
        val strokeMargin = dpToPx(2)
        val availW = maxOf(1, safe.width - tightPadX * 2 - strokeMargin)
        val estPadY = dpToPx(3)
        val availH = maxOf(1, safe.height - estPadY * 2)
        val styleType = effectiveStyleType(target.bubbleType)
        val localPaint = newMeasurePaint(bubbleTypefaceFor(styleType))
        val styledText = buildStyledBubbleText(target.text)
        val newFs = if (fixedCapSp != null) {
            minOf(target.fontSize, fixedCapSp)
        } else {
            calcFont(localPaint, target.text, availW, availH).first
        }
        val tightPadY = maxOf(dpToPx(3), (spToPx(newFs) * 0.14f).toInt())
        localPaint.textSize = spToPx(newFs)
        val (actualW, actualH) = measureTextMetrics(localPaint, styledText, availW, availW < availH * 0.65f)
        val wordFloorW = kotlin.math.ceil(maxWordWidth(localPaint, target.text, newFs)).toInt()
        val contentW = maxOf(actualW, wordFloorW)

        val newW = (contentW + tightPadX * 2 + strokeMargin).coerceIn(minOf(dpToPx(12), safe.width), safe.width)
        val newH = (actualH + tightPadY * 2).coerceIn(minOf(dpToPx(12), safe.height), safe.height)
        target.fontSize = newFs
        target.w = newW
        target.h = newH
        target.padPx = tightPadX
        target.padYPx = tightPadY
        target.x = (safe.centerX - newW / 2).coerceIn(safe.left, maxOf(safe.left, safe.right - newW))
        target.y = (safe.centerY - newH / 2).coerceIn(safe.top, maxOf(safe.top, safe.bottom - newH))
        return true
    }

    /**
     * Streaming fallback when bounded shifting inside inscribed oval still leaves `textRect` overlap.
     */
    private fun refitLayoutIntoSafeRect(
        target: OverlayLayout,
        otherTextRects: List<IntRect>,
        minGapPx: Int,
        allowMinorOverlapPx: Int = 0
    ): Boolean {
        val anchor = computeInscribedAnchor(target)
            ?: target.bubbleRect?.let { IntRect(it.left, it.top, it.right, it.bottom) }
            ?: return false
        val currentRect = IntRect(target.x, target.y, target.x + target.w, target.y + target.h)
        val colliding = otherTextRects.filter {
            BubbleOverlapResolver.rectsOverlapSignificantly(currentRect, it, allowMinorOverlapPx)
        }
        if (colliding.isEmpty()) return false

        val safe = BubbleOverlapResolver.computeSafeSubRect(anchor, colliding, minGapPx, dpToPx(20), dpToPx(14))
        return refitLayoutIntoSubRect(target, safe)
    }

    /**
     * Softly harmonizes outlier auto-sized short bubbles on a page so 1–2 word bubbles
     * don't appear disproportionately huge next to normal dialogue bubbles.
     */
    private fun harmonizeAutoFontSizes(
        layouts: MutableList<OverlayLayout>,
        neighborMasksByIdx: Map<Int, List<Pair<Rect, Bitmap>>> = emptyMap()
    ) {
        val autoIndices = layouts.indices.filter { idx ->
            val l = layouts[idx]
            !l.isOcrMode && bubbleFontSizeOverrideFor(effectiveStyleType(l.bubbleType)) <= 0f
        }
        val capSp = BubbleTextLayoutHelper.computeHarmonizedFontCap(autoIndices.map { layouts[it].fontSize }) ?: return
        for (idx in autoIndices) {
            val l = layouts[idx]
            if (l.fontSize > capSp + 0.5f && l.bubbleRect != null) {
                if (l.shapedLines != null && l.maskBitmap != null && !l.maskBitmap.isRecycled) {
                    buildShapedDialogueLayout(
                        bubbleRect = l.bubbleRect,
                        text = l.text,
                        isDark = l.isDark,
                        maskBitmap = l.maskBitmap,
                        neighborMasks = neighborMasksByIdx[idx].orEmpty(),
                        borderGroupId = l.borderGroupId,
                        inpaintedPatch = l.inpaintedPatch,
                        maxFontCapSp = capSp
                    )?.let {
                        layouts[idx] = it
                        continue
                    }
                }
                val anchor = computeInscribedAnchor(l) ?: continue
                refitLayoutIntoSubRect(l, anchor, fixedCapSp = capSp)
            }
        }
    }

    /** Tính layout + resolve overlap cho tất cả bubbles. Thread-safe. */
    fun computeLayouts(results: List<OcrResult>, translations: List<String>): List<OverlayLayout> {
        val (screenW, screenH) = getScreenBounds()
        val minTopY = getMinTopY()
        val minGapPx = 0
        val minorTouchPx = dpToPx(3)
        val maskStrokePx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 1f, displayMetrics).toInt()
        val allRects = results.map { it.rect }
        val allMasks = results.mapIndexedNotNull { idx, r ->
            val m = r.maskBitmap?.takeIf { !it.isRecycled } ?: return@mapIndexedNotNull null
            Triple(idx, r.rect, m)
        }

        val neighborMasksByLayoutIdx = HashMap<Int, List<Pair<Rect, Bitmap>>>()
        val layouts = ArrayList<OverlayLayout>(results.size)
        for (i in results.indices) {
            val r = results[i]
            val t = translations.getOrElse(i) { "" }
            if (t.isBlank()) continue
            val neighbors = allRects.filterIndexed { idx, _ -> idx != i }
            val nbMasks = allMasks.filter { it.first != i }.map { it.second to it.third }
            val groupId = com.mangatranslator.bubble.BubbleBorderMergeHelper.groupIdFor(r.bubbleType, r.isDark)
            val built = buildLayouts(
                r.rect, t, r.isDark, r.bubbleType, r.maskBitmap,
                neighborRects = neighbors,
                borderGroupId = groupId,
                inpaintedPatch = r.inpaintedPatch,
                neighborMasks = nbMasks
            )
            for (l in built) {
                neighborMasksByLayoutIdx[layouts.size] = nbMasks
                layouts.add(l)
            }
        }
        if (layouts.size <= 1) return layouts

        // Step 1: Soft page-wide font size harmony for auto-sized outlier short bubbles
        harmonizeAutoFontSizes(layouts, neighborMasksByLayoutIdx)

        // Shaped dialogue bubbles are already packed strictly inside `eroded(ownMask) \ dilated(neighborMasks)`,
        // so exclude them from axis-aligned bbox pushing/splitting that would shove corner-notched bubbles off-center.
        val unshapedIndices = layouts.indices.filter { layouts[it].shapedLines == null }
        if (unshapedIndices.size <= 1) return layouts

        // Step 2: Bounded overlap resolution strictly inside each unshaped bubble's inscribed safe region
        val unshapedLayouts = unshapedIndices.map { layouts[it] }
        val resolvables = unshapedLayouts.map { toResolvableBubble(it, maskStrokePx) }
        BubbleOverlapResolver.resolve(
            bubbles = resolvables,
            screenW = screenW,
            screenH = screenH,
            minTopY = minTopY,
            minGapPx = minGapPx,
            allowMinorOverlapPx = minorTouchPx
        )
        for (i in unshapedLayouts.indices) {
            applyResolvedToLayout(unshapedLayouts[i], resolvables[i])
        }

        // Step 3: Fair symmetric midpoint splitting fallback ONLY for unshaped pairs with real text overlap
        if (BubbleOverlapResolver.hasAnyTextOverlap(resolvables, allowMinorOverlapPx = minorTouchPx)) {
            val anchors = unshapedLayouts.map { computeInscribedAnchor(it) }
            val textRects = unshapedLayouts.map { IntRect(it.x, it.y, it.x + it.w, it.y + it.h) }
            val fairRects = BubbleOverlapResolver.computeFairSafeSubRects(
                anchors = anchors,
                textRects = textRects,
                minGapPx = minGapPx,
                minW = dpToPx(24),
                minH = dpToPx(14),
                allowMinorOverlapPx = minorTouchPx,
                minComfortW = dpToPx(34)
            )
            for ((idx, safeSub) in fairRects) {
                refitLayoutIntoSubRect(unshapedLayouts[idx], safeSub)
            }
        }
        return layouts
    }

    /**
     * Streaming incremental overlap resolution: keeps [placed] stationary whenever possible,
     * shifting only [incoming] (falls back to shifting [placed] only if [incoming] is pinned
     * against screen boundaries or its own bubbleRect). Returns indices of [placed] layouts that moved.
     */
    fun resolveIncremental(incoming: OverlayLayout, placed: List<OverlayLayout>): Set<Int> {
        if (incoming.shapedLines != null) return emptySet()
        val unshapedPlacedIdx = placed.indices.filter { placed[it].shapedLines == null }
        if (unshapedPlacedIdx.isEmpty()) return emptySet()
        val unshapedPlaced = unshapedPlacedIdx.map { placed[it] }
        val (screenW, screenH) = getScreenBounds()
        val minTopY = getMinTopY()
        val minGapPx = 0
        val minorTouchPx = dpToPx(3)
        val maskStrokePx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 1f, displayMetrics).toInt()

        val incomingRes = toResolvableBubble(incoming, maskStrokePx)
        val placedRes = unshapedPlaced.map { toResolvableBubble(it, maskStrokePx) }
        val movedIndices = BubbleOverlapResolver.resolveIncremental(
            incoming = incomingRes,
            placed = placedRes,
            screenW = screenW,
            screenH = screenH,
            minTopY = minTopY,
            minGapPx = minGapPx,
            allowMinorOverlapPx = minorTouchPx
        )
        applyResolvedToLayout(incoming, incomingRes)
        val movedSet = mutableSetOf<Int>()
        for (idx in movedIndices) {
            applyResolvedToLayout(unshapedPlaced[idx], placedRes[idx])
            movedSet.add(unshapedPlacedIdx[idx])
        }
        val incomingRect = IntRect(incoming.x, incoming.y, incoming.x + incoming.w, incoming.y + incoming.h)
        val hasSignificantOverlap = unshapedPlaced.any { p ->
            BubbleOverlapResolver.rectsOverlapSignificantly(
                incomingRect,
                IntRect(p.x, p.y, p.x + p.w, p.y + p.h),
                minorTouchPx
            )
        }
        if (hasSignificantOverlap) {
            val allLayouts = unshapedPlaced + incoming
            val incomingIdx = unshapedPlaced.size
            val textRects = allLayouts.map { IntRect(it.x, it.y, it.x + it.w, it.y + it.h) }
            val minSplitW = dpToPx(24)
            val minSplitH = dpToPx(14)
            val anchors = allLayouts.mapIndexed { idx, layout ->
                val rawAnchor = computeInscribedAnchor(layout) ?: return@mapIndexed null
                if (idx >= incomingIdx) {
                    rawAnchor
                } else {
                    val ownRect = textRects[idx]
                    val nonCollidingPlaced = textRects.take(incomingIdx).filterIndexed { otherIdx, otherRect ->
                        otherIdx != idx && !BubbleOverlapResolver.rectsOverlapSignificantly(ownRect, otherRect, minorTouchPx)
                    }
                    if (nonCollidingPlaced.isEmpty()) {
                        rawAnchor
                    } else {
                        BubbleOverlapResolver.computeSafeSubRect(
                            anchor = rawAnchor,
                            others = nonCollidingPlaced,
                            minGapPx = minGapPx,
                            minW = minSplitW,
                            minH = minSplitH
                        )
                    }
                }
            }
            val fairRects = BubbleOverlapResolver.computeFairSafeSubRects(
                anchors = anchors,
                textRects = textRects,
                minGapPx = minGapPx,
                minW = minSplitW,
                minH = minSplitH,
                allowMinorOverlapPx = minorTouchPx,
                minComfortW = dpToPx(34)
            )
            for ((idx, safeSub) in fairRects) {
                if (refitLayoutIntoSubRect(allLayouts[idx], safeSub) && idx < incomingIdx) {
                    movedSet.add(unshapedPlacedIdx[idx])
                }
            }
            val updatedIncomingRect = IntRect(incoming.x, incoming.y, incoming.x + incoming.w, incoming.y + incoming.h)
            val stillOverlaps = unshapedPlaced.any { p ->
                BubbleOverlapResolver.rectsOverlapSignificantly(
                    updatedIncomingRect,
                    IntRect(p.x, p.y, p.x + p.w, p.y + p.h),
                    minorTouchPx
                )
            }
            if (stillOverlaps) {
                val placedRects = unshapedPlaced.map { IntRect(it.x, it.y, it.x + it.w, it.y + it.h) }
                refitLayoutIntoSafeRect(incoming, placedRects, minGapPx, allowMinorOverlapPx = minorTouchPx)
            }
        }
        return movedSet
    }

    // Rendering

    fun animateOverlaysIn(durationMs: Long = 200) {
        activeOverlays.forEach { it.alpha = 0f; it.animate().alpha(1f).setDuration(durationMs).start() }
    }

    fun renderBubbleOverlay(rect: Rect, translatedText: String, isDark: Boolean = false, bubbleType: BubbleType = BubbleType.DIALOGUE) {
        Log.d("RegionSelect", "renderBubbleOverlay input rect=$rect")
        val layouts = buildLayouts(rect, translatedText, isDark, bubbleType)
        layouts.forEach {
            Log.d("RegionSelect", "render layout x=${it.x} y=${it.y} w=${it.w} h=${it.h} bubbleH=${it.bubbleH}")
            renderBubbleOverlayAt(it)
        }
    }

    fun renderBubbleOverlayAt(
        l: OverlayLayout,
        container: android.widget.FrameLayout? = null,
        containerOffsetY: Int = 0,
        overrideParams: WindowManager.LayoutParams? = null,
        layerContainer: OverlayLayerContainer? = null
    ): RenderedBubbleViews {
        val fontSize = l.fontSize
        val bgColor = if (l.isOcrMode) when (l.bubbleType) {
            BubbleType.DIALOGUE   -> if (l.isDark) 0xFF7B1FA2.toInt() else 0xFFFFEBEE.toInt()
            BubbleType.NARRATIVE -> if (l.isDark) 0xFF1565C0.toInt() else 0xFFE3F2FD.toInt()
            BubbleType.OUT    -> if (l.isDark) 0xFF1565C0.toInt() else 0xFFE3F2FD.toInt()
        } else if (l.isDark) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        val inpaintPatch = l.inpaintedPatch?.takeIf { !it.isRecycled }
        val textColor = if (l.isOcrMode && inpaintPatch == null) 0xFF000000.toInt() else if (l.isDark) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        val ratio = if (l.bubbleH > 0) l.w.toFloat() / l.bubbleH else 1f
        val cornerRadius = when (l.bubbleType) {
            BubbleType.NARRATIVE -> 0f
            BubbleType.OUT    -> dpToPx(6).toFloat()
            BubbleType.DIALOGUE   -> when {
                ratio in 0.65f..1.55f -> minOf(l.w, l.bubbleH) * 0.50f
                ratio < 0.4f || ratio > 2.5f -> minOf(l.w, l.bubbleH) * 0.15f
                else -> minOf(l.w, l.bubbleH) * 0.32f
            }
        } * 1.1f
        val isOval = l.isOval && l.h <= l.bubbleH
        val hasCustomMaskBg = l.maskBitmap != null && l.bubbleRect != null
        val borderColor = if (l.isDark) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        val borderWidth = if (l.maskBitmap == null || l.bubbleType == BubbleType.OUT) 0 else maxOf(2, dpToPx(1))
        val background = if (l.h > l.bubbleH) {
            val extRadius = (cornerRadius * 0.6f).coerceAtLeast(dpToPx(6).toFloat() * 1.1f)
            android.graphics.drawable.GradientDrawable().apply {
                setColor(bgColor); setStroke(borderWidth, borderColor)
                cornerRadii = floatArrayOf(cornerRadius, cornerRadius, cornerRadius, cornerRadius, extRadius, extRadius, extRadius, extRadius)
            }
        } else if (isOval) {
            android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(bgColor); setStroke(borderWidth, borderColor)
            }
        } else {
            android.graphics.drawable.GradientDrawable().apply {
                setColor(bgColor); setStroke(borderWidth, borderColor); this.cornerRadius = cornerRadius
            }
        }
        val textStrokeColor = if (l.isOcrMode && inpaintPatch == null) 0xFFFFFFFF.toInt() else if (l.isDark) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        val strokeW = dpToPx(2).toFloat()
        val shapedLines = l.shapedLines?.takeIf { !l.isOcrMode && it.isNotEmpty() }
        val textView: View = if (shapedLines != null) {
            val drawPaint = newMeasurePaint(bubbleTypefaceFor(effectiveStyleType(l.bubbleType))).apply {
                textSize = spToPx(fontSize)
            }
            val ascent = drawPaint.fontMetrics.ascent
            object : View(context) {
                override fun onDraw(canvas: android.graphics.Canvas) {
                    drawPaint.style = android.graphics.Paint.Style.STROKE
                    drawPaint.strokeWidth = strokeW
                    drawPaint.strokeJoin = android.graphics.Paint.Join.ROUND
                    drawPaint.color = textStrokeColor
                    for (line in shapedLines) {
                        canvas.drawText(line.text, line.xOffset.toFloat(), line.yOffset - ascent, drawPaint)
                    }
                    drawPaint.style = android.graphics.Paint.Style.FILL
                    drawPaint.strokeWidth = 0f
                    drawPaint.color = textColor
                    for (line in shapedLines) {
                        canvas.drawText(line.text, line.xOffset.toFloat(), line.yOffset - ascent, drawPaint)
                    }
                }
            }
        } else {
            object : androidx.appcompat.widget.AppCompatTextView(context) {
                override fun onDraw(canvas: android.graphics.Canvas) {
                    val savedColor = currentTextColor
                    setTextColor(textStrokeColor); paint.style = android.graphics.Paint.Style.STROKE
                    paint.strokeWidth = strokeW; paint.strokeJoin = android.graphics.Paint.Join.ROUND; super.onDraw(canvas)
                    setTextColor(textColor); paint.style = android.graphics.Paint.Style.FILL; paint.strokeWidth = 0f; super.onDraw(canvas)
                    setTextColor(savedColor)
                }
            }.apply {
                text = if (l.isOcrMode) l.text else buildStyledBubbleText(l.text)
                this.background = background; setTextColor(textColor)
                setPadding(l.padPx, l.padYPx, l.padPx, l.padYPx); gravity = Gravity.CENTER; includeFontPadding = true
                setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSize); typeface = bubbleTypefaceFor(effectiveStyleType(l.bubbleType))
                setLineSpacing(0f, BubbleTextLayoutHelper.LINE_SPACING_MULT)
                if (isOval && !hasCustomMaskBg) { clipToOutline = true; outlineProvider = android.view.ViewOutlineProvider.BACKGROUND }
                val preferTightBreak = (l.w - l.padPx * 2) < (l.bubbleH - l.padYPx * 2) * 0.65f
                breakStrategy = if (preferTightBreak) {
                    android.graphics.text.LineBreaker.BREAK_STRATEGY_HIGH_QUALITY
                } else {
                    android.graphics.text.LineBreaker.BREAK_STRATEGY_BALANCED
                }
                hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE
                if (l.isOcrMode) setShadowLayer(dpToPx(1).toFloat(), 0f, 0f, 0xAAFFFFFF.toInt())
            }
        }
        val params = overrideParams ?: WindowManager.LayoutParams(l.w, l.h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START; x = l.x; y = l.y
        }
        if (l.isOcrMode) Log.d("MangaTranslator", "RENDER_OVERLAY text window x=${params.x} y=${params.y} w=${l.w} h=${l.h} | bubbleRect=${l.bubbleRect}")
        Log.d("MangaTranslator", "RENDER_OVERLAY bg=0x${Integer.toHexString(bgColor)} hasMask=$hasCustomMaskBg type=${l.bubbleType} isOval=$isOval bg_null=${textView.background == null} w=${l.w} h=${l.h} bubbleH=${l.bubbleH} text=${l.text.take(15)}")
        var createdMaskStrokeView: View? = null
        var createdMaskFillView: View? = null
        if (inpaintPatch != null && l.bubbleRect != null) {
            // Transparent-outside-text ARGB patch: draw directly at exact 1.00x bubbleRect with no fake stroke
            if (!activeMaskBitmaps.contains(inpaintPatch)) activeMaskBitmaps.add(inpaintPatch)
            val br = l.bubbleRect
            val patchW = br.width()
            val patchH = br.height()
            val patchView = object : View(context) {
                private val dstRect = Rect(0, 0, patchW, patchH)
                override fun onDraw(canvas: android.graphics.Canvas) {
                    if (!inpaintPatch.isRecycled) {
                        canvas.drawBitmap(inpaintPatch, null, dstRect, null)
                    }
                }
            }
            createdMaskFillView = patchView
            if (layerContainer != null) {
                val (_, groupFillLayer) = layerContainer.getOrCreateGroupLayers(context, l.borderGroupId)
                groupFillLayer.addView(
                    patchView,
                    android.widget.FrameLayout.LayoutParams(patchW, patchH).apply {
                        leftMargin = br.left
                        topMargin = br.top - containerOffsetY
                    }
                )
            } else if (container != null) {
                container.addView(
                    patchView,
                    android.widget.FrameLayout.LayoutParams(patchW, patchH).apply {
                        leftMargin = br.left
                        topMargin = br.top - containerOffsetY
                    }
                )
            } else {
                val bgParams = WindowManager.LayoutParams(
                    patchW, patchH, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = br.left; y = br.top
                }
                if (windowManager?.safeAddView(patchView, bgParams, context) == true) activeOverlays.add(patchView)
            }
            textView.background = null
        } else if (hasCustomMaskBg && !l.isOcrMode) {
            val maskW = l.bubbleRect!!.width(); val maskH = l.bubbleRect.height()
            val expandedW = (maskW * 1.05f).toInt(); val expandedH = (maskH * 1.05f).toInt()
            val dx = (expandedW - maskW) / 2; val dy = (expandedH - maskH) / 2
            val isSquareMask = l.bubbleType == BubbleType.NARRATIVE
            val isOvalFallback = l.bubbleType == BubbleType.DIALOGUE
            val isVectorMask = isOvalFallback || isSquareMask
            val maskStrokeW = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 1f, displayMetrics)
            val maskWWithStroke = (expandedW + maskStrokeW * 2).toInt(); val maskHWithStroke = (expandedH + maskStrokeW * 2).toInt()

            if (layerContainer != null) {
                // 3-layer Z-order: stroke on maskStrokeLayer (bottom), fill on maskFillLayer (middle).
                // Where any two bubbles intersect, maskFillLayer seamlessly covers the interior border stroke.
                var bakedStrokeBmp: Bitmap? = null
                var bakedFillBmp: Bitmap? = null
                if (!isVectorMask) {
                    var scaledMask: Bitmap? = null
                    var blurredBmp: Bitmap? = null
                    try {
                        scaledMask = Bitmap.createScaledBitmap(l.maskBitmap!!, expandedW, expandedH, true)
                        val blurRadius = (minOf(expandedW, expandedH) * 0.04f).coerceIn(3f, 18f)
                        val blurPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                            maskFilter = android.graphics.BlurMaskFilter(blurRadius, android.graphics.BlurMaskFilter.Blur.NORMAL); isFilterBitmap = true
                        }
                        blurredBmp = Bitmap.createBitmap(expandedW, expandedH, Bitmap.Config.ARGB_8888)
                        android.graphics.Canvas(blurredBmp).drawBitmap(scaledMask, 0f, 0f, blurPaint); scaledMask.recycle(); scaledMask = null
                        val slope = 12.0f; val addTerm = 127.5f - 128f * slope
                        val rFill = android.graphics.Color.red(bgColor).toFloat(); val gFill = android.graphics.Color.green(bgColor).toFloat(); val bFill = android.graphics.Color.blue(bgColor).toFloat()
                        val fillPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { colorFilter = android.graphics.ColorMatrixColorFilter(android.graphics.ColorMatrix(floatArrayOf(0f, 0f, 0f, 0f, rFill, 0f, 0f, 0f, 0f, gFill, 0f, 0f, 0f, 0f, bFill, 0f, 0f, 0f, slope, addTerm))); isFilterBitmap = true }
                        val rBorder = android.graphics.Color.red(borderColor).toFloat(); val gBorder = android.graphics.Color.green(borderColor).toFloat(); val bBorder = android.graphics.Color.blue(borderColor).toFloat()
                        val strokePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { colorFilter = android.graphics.ColorMatrixColorFilter(android.graphics.ColorMatrix(floatArrayOf(0f, 0f, 0f, 0f, rBorder, 0f, 0f, 0f, 0f, gBorder, 0f, 0f, 0f, 0f, bBorder, 0f, 0f, 0f, slope, addTerm))); isFilterBitmap = true }

                        bakedStrokeBmp = Bitmap.createBitmap(maskWWithStroke, maskHWithStroke, Bitmap.Config.ARGB_8888)
                        val strokeCanvas = android.graphics.Canvas(bakedStrokeBmp)
                        val dxArr = floatArrayOf(0f, 0f, -1f, 1f, -0.707f, 0.707f, -0.707f, 0.707f)
                        val dyArr = floatArrayOf(-1f, 1f, 0f, 0f, -0.707f, -0.707f, 0.707f, 0.707f)
                        for (i in 0 until 8) strokeCanvas.drawBitmap(blurredBmp, maskStrokeW + dxArr[i] * maskStrokeW, maskStrokeW + dyArr[i] * maskStrokeW, strokePaint)

                        bakedFillBmp = Bitmap.createBitmap(maskWWithStroke, maskHWithStroke, Bitmap.Config.ARGB_8888)
                        android.graphics.Canvas(bakedFillBmp).drawBitmap(blurredBmp, maskStrokeW, maskStrokeW, fillPaint)
                        blurredBmp.recycle(); blurredBmp = null
                        activeMaskBitmaps.add(bakedStrokeBmp)
                        activeMaskBitmaps.add(bakedFillBmp)
                    } catch (e: OutOfMemoryError) {
                        scaledMask?.let { if (!it.isRecycled) it.recycle() }
                        blurredBmp?.let { if (!it.isRecycled) it.recycle() }
                        bakedStrokeBmp?.let { if (!it.isRecycled) it.recycle() }
                        bakedFillBmp?.let { if (!it.isRecycled) it.recycle() }
                        bakedStrokeBmp = null; bakedFillBmp = null
                        Log.e("BubbleRenderer", "OOM creating split mask bitmaps", e)
                    }
                }
                val strokeRef = bakedStrokeBmp
                val fillRef = bakedFillBmp
                val strokeView = object : View(context) {
                    val ovalStrokePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = borderColor; style = android.graphics.Paint.Style.STROKE; strokeWidth = maskStrokeW * 2f }
                    override fun onDraw(canvas: android.graphics.Canvas) {
                        val rectF = android.graphics.RectF(maskStrokeW + dx, maskStrokeW + dy, maskStrokeW + dx + maskW, maskStrokeW + dy + maskH)
                        when {
                            strokeRef != null -> canvas.drawBitmap(strokeRef, 0f, 0f, null)
                            isSquareMask -> if (maskStrokeW > 0) canvas.drawRect(rectF, ovalStrokePaint)
                            isOvalFallback -> if (maskStrokeW > 0) canvas.drawOval(rectF, ovalStrokePaint)
                        }
                    }
                }
                val fillView = object : View(context) {
                    val ovalFillPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = bgColor; style = android.graphics.Paint.Style.FILL }
                    override fun onDraw(canvas: android.graphics.Canvas) {
                        val rectF = android.graphics.RectF(maskStrokeW + dx, maskStrokeW + dy, maskStrokeW + dx + maskW, maskStrokeW + dy + maskH)
                        when {
                            fillRef != null -> canvas.drawBitmap(fillRef, 0f, 0f, null)
                            isSquareMask -> canvas.drawRect(rectF, ovalFillPaint)
                            isOvalFallback -> canvas.drawOval(rectF, ovalFillPaint)
                        }
                    }
                }
                val (groupStrokeLayer, groupFillLayer) = layerContainer.getOrCreateGroupLayers(context, l.borderGroupId)
                val leftM = (l.bubbleRect!!.left - dx) - maskStrokeW.toInt()
                val topM = (l.bubbleRect.top - dy) - maskStrokeW.toInt() - containerOffsetY
                groupStrokeLayer.addView(
                    strokeView,
                    android.widget.FrameLayout.LayoutParams(maskWWithStroke, maskHWithStroke).apply {
                        leftMargin = leftM; topMargin = topM
                    }
                )
                groupFillLayer.addView(
                    fillView,
                    android.widget.FrameLayout.LayoutParams(maskWWithStroke, maskHWithStroke).apply {
                        leftMargin = leftM; topMargin = topM
                    }
                )
                createdMaskStrokeView = strokeView
                createdMaskFillView = fillView
            } else {
                // Single-container / standalone window fallback (e.g. region select)
                var finalBakedMask: Bitmap? = null
                if (!isVectorMask) {
                    var scaledMask: Bitmap? = null
                    var blurredBmp: Bitmap? = null
                    try {
                        scaledMask = Bitmap.createScaledBitmap(l.maskBitmap!!, expandedW, expandedH, true)
                        val blurRadius = (minOf(expandedW, expandedH) * 0.04f).coerceIn(3f, 18f)
                        val blurPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                            maskFilter = android.graphics.BlurMaskFilter(blurRadius, android.graphics.BlurMaskFilter.Blur.NORMAL); isFilterBitmap = true
                        }
                        blurredBmp = Bitmap.createBitmap(expandedW, expandedH, Bitmap.Config.ARGB_8888)
                        android.graphics.Canvas(blurredBmp).drawBitmap(scaledMask, 0f, 0f, blurPaint); scaledMask.recycle(); scaledMask = null
                        finalBakedMask = Bitmap.createBitmap(maskWWithStroke, maskHWithStroke, Bitmap.Config.ARGB_8888)
                        val bakeCanvas = android.graphics.Canvas(finalBakedMask)
                        val slope = 12.0f; val addTerm = 127.5f - 128f * slope
                        val rFill = android.graphics.Color.red(bgColor).toFloat(); val gFill = android.graphics.Color.green(bgColor).toFloat(); val bFill = android.graphics.Color.blue(bgColor).toFloat()
                        val fillPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { colorFilter = android.graphics.ColorMatrixColorFilter(android.graphics.ColorMatrix(floatArrayOf(0f, 0f, 0f, 0f, rFill, 0f, 0f, 0f, 0f, gFill, 0f, 0f, 0f, 0f, bFill, 0f, 0f, 0f, slope, addTerm))); isFilterBitmap = true }
                        val rBorder = android.graphics.Color.red(borderColor).toFloat(); val gBorder = android.graphics.Color.green(borderColor).toFloat(); val bBorder = android.graphics.Color.blue(borderColor).toFloat()
                        val strokePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { colorFilter = android.graphics.ColorMatrixColorFilter(android.graphics.ColorMatrix(floatArrayOf(0f, 0f, 0f, 0f, rBorder, 0f, 0f, 0f, 0f, gBorder, 0f, 0f, 0f, 0f, bBorder, 0f, 0f, 0f, slope, addTerm))); isFilterBitmap = true }
                        val dxArr = floatArrayOf(0f, 0f, -1f, 1f, -0.707f, 0.707f, -0.707f, 0.707f)
                        val dyArr = floatArrayOf(-1f, 1f, 0f, 0f, -0.707f, -0.707f, 0.707f, 0.707f)
                        for (i in 0 until 8) bakeCanvas.drawBitmap(blurredBmp, maskStrokeW + dxArr[i] * maskStrokeW, maskStrokeW + dyArr[i] * maskStrokeW, strokePaint)
                        bakeCanvas.drawBitmap(blurredBmp, maskStrokeW, maskStrokeW, fillPaint); blurredBmp.recycle(); blurredBmp = null
                        activeMaskBitmaps.add(finalBakedMask)
                    } catch (e: OutOfMemoryError) {
                        scaledMask?.let { if (!it.isRecycled) it.recycle() }
                        blurredBmp?.let { if (!it.isRecycled) it.recycle() }
                        finalBakedMask?.let { if (!it.isRecycled) it.recycle() }
                        finalBakedMask = null
                        Log.e("BubbleRenderer", "OOM creating mask bitmap", e)
                    }
                }
                val bakedRef = finalBakedMask
                val maskView = object : View(context) {
                    val ovalFillPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = bgColor; style = android.graphics.Paint.Style.FILL }
                    val ovalStrokePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = borderColor; style = android.graphics.Paint.Style.STROKE; strokeWidth = maskStrokeW * 2f }
                    override fun onDraw(canvas: android.graphics.Canvas) {
                        val rectF = android.graphics.RectF(maskStrokeW + dx, maskStrokeW + dy, maskStrokeW + dx + maskW, maskStrokeW + dy + maskH)
                        when {
                            bakedRef != null -> canvas.drawBitmap(bakedRef, 0f, 0f, null)
                            isSquareMask -> { if (maskStrokeW > 0) canvas.drawRect(rectF, ovalStrokePaint); canvas.drawRect(rectF, ovalFillPaint) }
                            isOvalFallback -> { if (maskStrokeW > 0) canvas.drawOval(rectF, ovalStrokePaint); canvas.drawOval(rectF, ovalFillPaint) }
                        }
                    }
                }
                createdMaskFillView = maskView
                val bgParams = WindowManager.LayoutParams(maskWWithStroke, maskHWithStroke, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = (l.bubbleRect!!.left - dx) - maskStrokeW.toInt(); y = (l.bubbleRect!!.top - dy) - maskStrokeW.toInt()
                }
                if (container != null) {
                    val flp = android.widget.FrameLayout.LayoutParams(maskWWithStroke, maskHWithStroke).apply {
                        leftMargin = (l.bubbleRect!!.left - dx) - maskStrokeW.toInt(); topMargin = (l.bubbleRect!!.top - dy) - maskStrokeW.toInt() - containerOffsetY
                    }
                    container.addView(maskView, flp)
                } else { if (windowManager?.safeAddView(maskView, bgParams, context) == true) activeOverlays.add(maskView) }
            }
            textView.background = null
        }
        val textTarget = layerContainer?.textLayer ?: container
        if (textTarget != null) {
            val flp = android.widget.FrameLayout.LayoutParams(l.w, l.h).apply { leftMargin = l.x; topMargin = l.y - containerOffsetY }
            textTarget.addView(textView, flp)
        } else { if (windowManager?.safeAddView(textView, params, context) == true) activeOverlays.add(textView) }
        return RenderedBubbleViews(createdMaskStrokeView, createdMaskFillView, textView)
    }

    /** Render VN text overlay lên một region (sentence case, cutout-safe, auto-fit chống cắt dòng). */
    fun renderVnTextOverlay(rect: Rect, text: String, isDark: Boolean, textColor: VnTextColor, fontSizeOverride: Float, textAlign: Int) {
        // Semi-transparent (~88% alpha) so original text is fully masked visually while
        // still letting ~12% underlying pixel signal pass for zero-flicker real-time change detection.
        val bgColor = if (isDark) 0xE0101014.toInt() else 0xE8FFFFFF.toInt()
        val effectiveColor = when {
            !isDark && (textColor == VnTextColor.WHITE || textColor == VnTextColor.WHITE_OUTLINE) -> VnTextColor.BLACK
            isDark  && (textColor == VnTextColor.BLACK || textColor == VnTextColor.BLACK_OUTLINE) -> VnTextColor.WHITE
            else -> textColor
        }
        val (mainColor, strokeColor) = when (effectiveColor) {
            VnTextColor.WHITE         -> 0xFFF4F4F5.toInt() to 0
            VnTextColor.BLACK         -> 0xFF101014.toInt() to 0
            VnTextColor.WHITE_OUTLINE -> 0xFFF4F4F5.toInt() to 0xFF000000.toInt()
            VnTextColor.BLACK_OUTLINE -> 0xFF101014.toInt() to 0xFFFFFFFF.toInt()
        }
        val pad = dpToPx(6); val w = rect.width().coerceAtLeast(dpToPx(40)); val maxH = rect.height().coerceAtLeast(dpToPx(24))
        val availW = maxOf(1, w - pad * 2)
        val availH = maxOf(1, maxH - pad * 2)
        val displayText = text.trim()
        val styledText = buildStyledBubbleText(displayText)
        val vnTypeface = bubbleTypefaceFor(BubbleType.DIALOGUE)
        val vnPaint = TextPaint().apply { typeface = vnTypeface }

        fun measureVnHeight(sp: Float): Int {
            vnPaint.textSize = spToPx(sp)
            return StaticLayout.Builder.obtain(styledText, 0, styledText.length, vnPaint, availW)
                .setBreakStrategy(android.graphics.text.LineBreaker.BREAK_STRATEGY_HIGH_QUALITY)
                .setHyphenationFrequency(android.text.Layout.HYPHENATION_FREQUENCY_NONE)
                .setIncludePad(false)
                .build().height
        }

        val (fontSize, textH) = if (fontSizeOverride > 0f) {
            var sp = fontSizeOverride
            var lh = measureVnHeight(sp)
            // Step down automatically if manual font size overflows a short landscape VN box
            while (lh > availH && sp > 8f) {
                sp = (sp - 0.5f).coerceAtLeast(8f)
                lh = measureVnHeight(sp)
            }
            Pair(sp, lh)
        } else {
            // Auto-fit binary search with 0.5sp precision inside [8sp, maxAutoSp]
            val maxSp = BubbleTextLayoutHelper.computeAutoMaxFontSp(displayText, availH, spToPx(1f))
                .coerceIn(10f, 22f)
            var lo = 8f; var hi = maxSp; var bestSp = 8f; var bestH = measureVnHeight(8f)
            if (bestH <= availH) {
                repeat(10) {
                    val mid = ((lo + hi) * 0.5f)
                    val h = measureVnHeight(mid)
                    if (h <= availH) {
                        bestSp = mid; bestH = h; lo = mid
                    } else {
                        hi = mid
                    }
                }
            }
            Pair(bestSp, bestH)
        }

        val overlayH = (textH + pad * 2).coerceIn(dpToPx(20), maxH)
        val borderColor = if (isDark) 0xFF3F3F46.toInt() else 0xFFD4D4D8.toInt()
        val background = android.graphics.drawable.GradientDrawable().apply {
            setColor(bgColor); setStroke(maxOf(2, dpToPx(1)), borderColor); cornerRadius = dpToPx(8).toFloat()
        }
        val tv = TextView(context).apply {
            this.text = styledText; this.background = background; setTextColor(mainColor)
            if (strokeColor != 0) setShadowLayer(3f, 0f, 0f, strokeColor)
            setPadding(pad, pad, pad, pad); gravity = textAlign or Gravity.CENTER_VERTICAL; includeFontPadding = false
            typeface = vnTypeface; setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSize)
            breakStrategy = android.graphics.text.LineBreaker.BREAK_STRATEGY_HIGH_QUALITY
            hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE
        }
        val lp = WindowManager.LayoutParams(
            w, overlayH, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START; x = rect.left; y = rect.top
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                fitInsetsTypes = 0
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        if (windowManager?.safeAddView(tv, lp, context) == true) activeOverlays.add(tv)
    }

    companion object {
        private val RE_WHITESPACE = Regex("""\s+""")
        val LINE_SPACING_MULT: Float get() = BubbleTextLayoutHelper.LINE_SPACING_MULT

        internal fun resolveStyleType(type: BubbleType, bubbleDistinctionEnabled: Boolean): BubbleType =
            if (bubbleDistinctionEnabled) type else BubbleType.DIALOGUE
    }
}
