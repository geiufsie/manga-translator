package com.mangatranslator.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.mangatranslator.bubble.BubbleInfo
import com.mangatranslator.bubble.BubbleType
import com.mangatranslator.util.safeAddView

/**
 * Quản lý debug overlays (OCR test mode):
 * - drawDebugOverlays(): vẽ panel/bubble/text boxes dạng 1 View toàn màn hình
 * - drawDebugBox(): vẽ từng box riêng với border + badge số thứ tự
 *
 * Tất cả views được thêm vào activeOverlays để cleanup cùng với overlays chính.
 */
class DebugOverlayController(
    private val context: Context,
    private val windowManager: WindowManager,
    private val dpToPx: (Int) -> Int,
    private val activeOverlays: MutableList<View>
) {

    fun drawDebugOverlays(
        panelBoxes: List<Rect>,
        bubbleBoxes: List<BubbleInfo>,
        textBoxes: List<Rect>,
        comicMode: Boolean
    ) {
        try {
            // Chuẩn bị dữ liệu sort sẵn (không làm trong onDraw)
            val sortedPanelIdxs: List<Int> = if (panelBoxes.isNotEmpty()) {
                val bboxes = panelBoxes.map { p ->
                    floatArrayOf(p.left.toFloat(), p.top.toFloat(), p.right.toFloat(), p.bottom.toFloat())
                }
                DetectionSortUtils.sortPanelIndices(bboxes, comicMode)
            } else emptyList()

            val sortedBubbles: List<BubbleInfo> =
                if (bubbleBoxes.size <= 1) bubbleBoxes else {
                    val dummies = bubbleBoxes.map { OcrResult(it.rect, "", false, it.bubbleType, null) }
                    DetectionSortUtils.sortReadingOrder(dummies, panelBoxes, comicMode)
                        .map { BubbleInfo(it.rect, it.bubbleType, null) }
                }

            val sortedText: List<Rect> =
                if (textBoxes.size <= 1) textBoxes else {
                    DetectionSortUtils.sortReadingOrder(
                        textBoxes.map { OcrResult(it, "", false, BubbleType.OUT, null) },
                        panelBoxes, comicMode
                    ).map { it.rect }
                }

            val strokePx = { dp: Int -> dpToPx(dp).toFloat() }
            val badgeR   = dpToPx(11).toFloat()
            val screenLoc = IntArray(2)

            val debugView = object : android.view.View(context) {
                override fun onDraw(c: android.graphics.Canvas) {
                    // Đo vị trí vật lý thực của view trên màn hình để bù chính xác ở cả dọc & ngang
                    getLocationOnScreen(screenLoc)
                    val cb = c.clipBounds
                    Log.d("MangaTranslator", "DEBUG_OVERLAY canvas clipBounds=${cb.left},${cb.top},${cb.right},${cb.bottom} viewW=$width viewH=$height loc=${screenLoc[0]},${screenLoc[1]}")
                    sortedBubbles.firstOrNull()?.let {
                        Log.d("MangaTranslator", "DEBUG_OVERLAY B1 rect=${it.rect.left},${it.rect.top},${it.rect.right},${it.rect.bottom}")
                    }
                    c.translate(-screenLoc[0].toFloat(), -screenLoc[1].toFloat())

                    fun drawBox(box: Rect, strokeColor: Int, badgeColor: Int,
                                label: String, strokeDp: Int, badgeRight: Boolean, dashed: Boolean) {
                        val sp   = strokePx(strokeDp)
                        val half = sp / 2f
                        val r    = dpToPx(4).toFloat()

                        val border = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                            style       = android.graphics.Paint.Style.STROKE
                            color       = strokeColor
                            strokeWidth = sp
                            if (dashed) pathEffect = android.graphics.DashPathEffect(
                                floatArrayOf(dpToPx(10).toFloat(), dpToPx(6).toFloat()), 0f)
                        }
                        c.drawRoundRect(
                            box.left  + half, box.top    + half,
                            box.right - half, box.bottom - half,
                            r, r, border)

                        val cx = if (badgeRight) box.right  - badgeR - dpToPx(4)
                                 else            box.left   + badgeR + dpToPx(4)
                        val cy = box.top + badgeR + dpToPx(4)

                        val fill = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                            style = android.graphics.Paint.Style.FILL
                            color = badgeColor or 0xFF000000.toInt()
                        }
                        c.drawCircle(cx, cy, badgeR, fill)

                        val tp = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                            color     = 0xFFFFFFFF.toInt()
                            textSize  = dpToPx(10).toFloat()
                            typeface  = android.graphics.Typeface.DEFAULT_BOLD
                            textAlign = android.graphics.Paint.Align.CENTER
                        }
                        val yOff = (tp.descent() - tp.ascent()) / 2f - tp.descent()
                        c.drawText(label, cx, cy + yOff, tp)
                    }

                    // Panels — đen nét đứt
                    sortedPanelIdxs.forEachIndexed { orderIdx, panelIdx ->
                        val box = panelBoxes.getOrNull(panelIdx) ?: return@forEachIndexed
                        drawBox(box, 0xFF000000L.toInt(), 0xFF212121L.toInt(),
                            "${orderIdx + 1}", 3, !comicMode, true)
                    }

                    // Bubbles — xanh=OVAL / đỏ=SQUARE
                    sortedBubbles.forEachIndexed { i, info ->
                        val sq = info.bubbleType == BubbleType.NARRATIVE
                        drawBox(info.rect,
                            if (sq) 0xFFD32F2FL.toInt() else 0xFF2E7D32L.toInt(),
                            if (sq) 0xFFB71C1CL.toInt() else 0xFF1B5E20L.toInt(),
                            "B${i + 1}", 2, false, false)
                    }

                    // Text boxes — đỏ nét đứt
                    sortedText.forEachIndexed { i, box ->
                        drawBox(box, 0xFFD32F2FL.toInt(), 0xFFB71C1CL.toInt(),
                            "T${i + 1}", 2, false, true)
                    }
                }
            }

            // 1 window duy nhất — MATCH_PARENT, y=0, canvas.translate bù statusBarH offset
            val lp = WindowManager.LayoutParams(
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
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                fitInsetsTypes = 0
            }
            try {
                if (windowManager.safeAddView(debugView, lp, context)) {
                    activeOverlays.add(debugView)
                    // DIAGNOSTIC: vị trí thực của view trên màn hình vật lý
                    debugView.post {
                        val loc = IntArray(2)
                        debugView.getLocationOnScreen(loc)
                        Log.d("MangaTranslator", "DEBUG_OVERLAY physicalLoc=${loc[0]},${loc[1]} viewH=${debugView.height} viewW=${debugView.width}")
                    }
                }
            } catch (_: Exception) {}

        } catch (e: Exception) {
            Log.w("MangaTranslator", "drawDebugOverlays error: ${e.message}")
        }
    }

    /**
     * Vẽ 1 debug box: ImageView kích thước = box, vẽ border + badge bằng Canvas bên trong.
     * Định vị bằng x/y trực tiếp trong LayoutParams — cùng cơ chế với renderMaskOverlays.
     *
     * @param strokeColor màu viền (ARGB fully opaque recommended)
     * @param badgeColor  màu nền badge (thường đậm hơn strokeColor)
     * @param dashed      true = nét đứt, false = nét liền
     */
    fun drawDebugBox(
        box: Rect,
        strokeColor: Int,
        badgeColor: Int = strokeColor,
        label: String,
        strokeDp: Int,
        badgeRight: Boolean,
        dashed: Boolean = false
    ) {
        val w = box.width(); val h = box.height()
        if (w <= 0 || h <= 0) return

        val strokePx = dpToPx(strokeDp).toFloat()
        val badgeR   = dpToPx(11).toFloat()

        val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        val c   = android.graphics.Canvas(bmp)

        // Border
        val borderPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            color = strokeColor
            strokeWidth = strokePx
            if (dashed) {
                val dashLen = dpToPx(10).toFloat()
                val gapLen  = dpToPx(6).toFloat()
                pathEffect = android.graphics.DashPathEffect(floatArrayOf(dashLen, gapLen), 0f)
            }
        }
        val half = strokePx / 2f
        val r    = dpToPx(4).toFloat()
        c.drawRoundRect(half, half, w - half, h - half, r, r, borderPaint)

        // Badge
        val cx = if (badgeRight) w - badgeR - dpToPx(4) else badgeR + dpToPx(4)
        val cy = badgeR + dpToPx(4)
        val fillPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.FILL
            color = badgeColor or 0xFF000000.toInt()
        }
        c.drawCircle(cx, cy, badgeR, fillPaint)

        val textPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color     = 0xFFFFFFFF.toInt()
            textSize  = dpToPx(10).toFloat()
            typeface  = android.graphics.Typeface.DEFAULT_BOLD
            textAlign = android.graphics.Paint.Align.CENTER
        }
        val yOff = (textPaint.descent() - textPaint.ascent()) / 2f - textPaint.descent()
        c.drawText(label, cx, cy + yOff, textPaint)

        // Thêm ImageView tại tọa độ của box
        val imgView = android.widget.ImageView(context).apply {
            setImageBitmap(bmp)
            scaleType = android.widget.ImageView.ScaleType.FIT_XY
        }
        val lp = WindowManager.LayoutParams(
            w, h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = box.left
            y = box.top
        }
        if (windowManager.safeAddView(imgView, lp, context)) {
            activeOverlays.add(imgView)
        } else {
            bmp.recycle()
        }
    }
}
