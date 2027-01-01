package com.mangatranslator.browser

import android.content.Context
import android.graphics.Matrix
import android.graphics.drawable.Drawable
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView

/**
 * Lightweight pinch-zoom & double-tap ImageView for Reader Mode.
 * Cooperates cleanly with parent `RecyclerView` / `ViewPager2`: at 1x scale it yields swipe/scroll
 * gestures; when zoomed in (> 1.02x) it claims drag gestures to pan smoothly inside image bounds.
 */
class ZoomableImageView(context: Context) : AppCompatImageView(context) {

    var onSingleTap: (() -> Unit)? = null
    var onLongTap: (() -> Unit)? = null

    private val matrixValues = FloatArray(9)
    private val imgMatrix = Matrix()
    private var currentScale = 1f
    private var minScale = 1f
    private var maxScale = 3.2f
    private var lastX = 0f
    private var lastY = 0f
    private var dragging = false
    private var baseInitialized = false

    init {
        scaleType = ScaleType.MATRIX
    }

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val factor = detector.scaleFactor
                val target = (currentScale * factor).coerceIn(minScale, maxScale)
                val applied = target / currentScale
                currentScale = target
                imgMatrix.postScale(applied, applied, detector.focusX, detector.focusY)
                clampMatrix()
                imageMatrix = imgMatrix
                parent?.requestDisallowInterceptTouchEvent(currentScale > 1.02f)
                return true
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                onSingleTap?.invoke()
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                onLongTap?.invoke()
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val target = if (currentScale > 1.1f) 1f else 2.2f
                val applied = target / currentScale
                currentScale = target
                imgMatrix.postScale(applied, applied, e.x, e.y)
                if (target <= 1.01f) {
                    fitToView()
                } else {
                    clampMatrix()
                    imageMatrix = imgMatrix
                }
                parent?.requestDisallowInterceptTouchEvent(currentScale > 1.02f)
                return true
            }
        }
    )

    override fun setImageDrawable(drawable: Drawable?) {
        val hadSize = width > 0 && height > 0
        val sameRatio = if (drawable != null && this.drawable != null) {
            drawable.intrinsicWidth == this.drawable.intrinsicWidth &&
                drawable.intrinsicHeight == this.drawable.intrinsicHeight
        } else false
        super.setImageDrawable(drawable)
        if (!sameRatio || !baseInitialized) {
            baseInitialized = false
            if (hadSize) fitToView() else post { fitToView() }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0 && (w != oldw || h != oldh)) {
            fitToView()
        }
    }

    fun resetZoom() {
        fitToView()
    }

    private fun fitToView() {
        val d = drawable ?: return
        val vw = width.toFloat()
        val vh = height.toFloat()
        val dw = d.intrinsicWidth.toFloat()
        val dh = d.intrinsicHeight.toFloat()
        if (vw <= 0f || vh <= 0f || dw <= 0f || dh <= 0f) return

        val scale = minOf(vw / dw, vh / dh)
        val dx = (vw - dw * scale) * 0.5f
        val dy = (vh - dh * scale) * 0.5f
        imgMatrix.reset()
        imgMatrix.postScale(scale, scale)
        imgMatrix.postTranslate(dx, dy)
        imageMatrix = imgMatrix
        currentScale = 1f
        minScale = 1f
        baseInitialized = true
    }

    private fun clampMatrix() {
        val d = drawable ?: return
        val vw = width.toFloat()
        val vh = height.toFloat()
        imgMatrix.getValues(matrixValues)
        val scaleX = matrixValues[Matrix.MSCALE_X]
        val scaleY = matrixValues[Matrix.MSCALE_Y]
        val tx = matrixValues[Matrix.MTRANS_X]
        val ty = matrixValues[Matrix.MTRANS_Y]
        val contentW = d.intrinsicWidth * scaleX
        val contentH = d.intrinsicHeight * scaleY

        val newTx = if (contentW <= vw) {
            (vw - contentW) * 0.5f
        } else {
            tx.coerceIn(vw - contentW, 0f)
        }
        val newTy = if (contentH <= vh) {
            (vh - contentH) * 0.5f
        } else {
            ty.coerceIn(vh - contentH, 0f)
        }
        imgMatrix.postTranslate(newTx - tx, newTy - ty)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = event.x
                lastY = event.y
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(currentScale > 1.02f)
            }
            MotionEvent.ACTION_MOVE -> {
                if (currentScale > 1.02f && !scaleDetector.isInProgress) {
                    val dx = event.x - lastX
                    val dy = event.y - lastY
                    imgMatrix.postTranslate(dx, dy)
                    clampMatrix()
                    imageMatrix = imgMatrix
                    dragging = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                lastX = event.x
                lastY = event.y
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                if (currentScale <= 1.02f) {
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
        }
        return true
    }
}
