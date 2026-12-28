package com.mangatranslator.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import com.mangatranslator.util.safeAddView
import com.mangatranslator.util.safeUpdateViewLayout
import kotlinx.coroutines.Job

/**
 * Quản lý trạng thái pipeline overlay UI:
 * - Processing indicator (vòng tròn tiến độ kèm % mượt mà tại vị trí nút nổi)
 * - Cancel touch overlay (tap để huỷ pipeline)
 * - Dismiss layer (tap bubble overlay để đóng)
 * - Cleanup overlays sau khi pipeline kết thúc
 *
 * Owns: processingIndicator, cancelTouchOverlay, dismissLayer views.
 */
class PipelineStateController(
    private val context: Context,
    private val windowManager: WindowManager,
    private val dpToPx: (Int) -> Int,
    private val getFloatingButton: () -> View?,
    private val getFloatingButtonParams: () -> WindowManager.LayoutParams?,
    private val getAccentColor: () -> Int = { 0xFF00D4CC.toInt() },
    private val getActiveJob: () -> Job?,
    private val setIsProcessing: (Boolean) -> Unit,
    val activeOverlays: MutableList<View>,
    val activeMaskBitmaps: MutableList<Bitmap>,
    val cachedMaskBitmaps: MutableList<Bitmap>,
    private val getFanTranslationMode: () -> Boolean,
    private val onHideFanChapterNavBar: () -> Unit,
    private val onShowFanChapterNavBar: () -> Unit,
    private val onVnClearOverlay: () -> Unit  // vnModeController.clearOverlayState()
) {
    companion object {
        /** Clamp monotonic percentage progression in [0, 100] (never jumps backwards). */
        internal fun clampMonotonicPercent(current: Int, next: Int): Int =
            maxOf(current, next).coerceIn(0, 100)

        /** Map completed OCR item count into [startPct, endPct]. */
        internal fun mapStageProgress(done: Int, total: Int, startPct: Int, endPct: Int): Int {
            if (total <= 0) return endPct.coerceIn(0, 100)
            val ratio = done.coerceIn(0, total).toFloat() / total.toFloat()
            return (startPct + ((endPct - startPct) * ratio).toInt()).coerceIn(startPct, endPct)
        }

        /**
         * Asymptotically eases [targetPct] toward [ceilingPct] so long LLM / ONNX stages
         * visibly progress instead of hitting the ceiling in ~2.5s and freezing.
         */
        internal fun computeNextCreepTarget(
            targetPct: Float,
            ceilingPct: Float,
            dtSec: Float,
            ratePerSec: Float = 0.30f
        ): Float {
            if (targetPct >= ceilingPct || dtSec <= 0f) return targetPct
            val gap = ceilingPct - targetPct
            if (gap <= 0.05f) return ceilingPct
            val factor = 1f - kotlin.math.exp((-ratePerSec * dtSec).toDouble()).toFloat()
            return minOf(ceilingPct, targetPct + gap * factor)
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    var processingIndicator: View? = null
    private var progressBadge: ProcessingProgressView? = null
    var cancelTouchOverlay: View? = null
    var dismissLayer: View? = null

    /** Circular dark badge with animated arc, spinning highlight, and centered % text. */
    private inner class ProcessingProgressView(
        ctx: Context,
        private val strokePx: Float,
        private val textSizePx: Float
    ) : View(ctx) {
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xE61A1D26.toInt()
        }
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokePx
            color = 0x33FFFFFF
        }
        private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokePx
            strokeCap = Paint.Cap.ROUND
        }
        private val spinPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokePx * 0.85f
            strokeCap = Paint.Cap.ROUND
            color = 0x66FFFFFF
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFF4F4F5.toInt()
            textSize = textSizePx
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }
        private val arcBounds = RectF()
        private val progressLock = Any()

        @Volatile var stopped = false
        private var targetPct = 0f
        private var ceilingPct = 0f
        private var displayedPct = 0f
        private var spinAngle = -90f
        private var lastTickMs = SystemClock.uptimeMillis()

        fun setProgress(percent: Int, ceiling: Int = percent) {
            val clampedTarget = percent.coerceIn(0, 100).toFloat()
            val clampedCeiling = maxOf(percent, ceiling).coerceIn(0, 100).toFloat()
            synchronized(progressLock) {
                if (clampedTarget > targetPct) targetPct = clampedTarget
                if (clampedCeiling > ceilingPct) ceilingPct = clampedCeiling
            }
            postInvalidate()
        }

        override fun onDraw(canvas: Canvas) {
            if (stopped) return
            val now = SystemClock.uptimeMillis()
            val dtSec = ((now - lastTickMs).coerceIn(1L, 80L)) / 1000f
            lastTickMs = now

            val currentTarget = synchronized(progressLock) {
                // Asymptotically creep target toward ceiling during long network/ONNX calls
                targetPct = computeNextCreepTarget(targetPct, ceilingPct, dtSec)
                targetPct
            }
            // Smooth visual interpolation toward targetPct
            val diff = currentTarget - displayedPct
            displayedPct = if (kotlin.math.abs(diff) < 0.25f) {
                currentTarget
            } else {
                displayedPct + diff * minOf(1f, dtSec * 12f)
            }
            spinAngle = (spinAngle + 280f * dtSec) % 360f

            val cx = width / 2f
            val cy = height / 2f
            val pad = strokePx + 2f
            val radius = minOf(cx, cy) - pad
            if (radius <= 0f) return

            arcBounds.set(cx - radius, cy - radius, cx + radius, cy + radius)

            val accent = getAccentColor()
            canvas.drawCircle(cx, cy, radius, bgPaint)
            canvas.drawArc(arcBounds, 0f, 360f, false, trackPaint)

            // Determinate progress sweep
            val sweep = (displayedPct / 100f) * 360f
            if (sweep > 0.5f) {
                arcPaint.color = accent
                canvas.drawArc(arcBounds, -90f, sweep, false, arcPaint)
            }

            // Subtle rotating highlight arc so long steps visibly stay alive
            canvas.drawArc(arcBounds, spinAngle, 55f, false, spinPaint)

            val label = "${kotlin.math.round(displayedPct).toInt().coerceIn(0, 100)}%"
            val textY = cy - (textPaint.descent() + textPaint.ascent()) / 2f
            canvas.drawText(label, cx, textY, textPaint)

            if (!stopped && visibility == VISIBLE) {
                postInvalidateOnAnimation()
            }
        }
    }

    // Processing Indicator

    fun showProcessingIndicator(deferVisual: Boolean = false, initialPercent: Int = 0) {
        onHideFanChapterNavBar()
        getFloatingButton()?.visibility = View.INVISIBLE
        val bp = getFloatingButtonParams() ?: return

        // Replace any previous indicator cleanly
        processingIndicator?.let {
            progressBadge?.stopped = true
            try { windowManager.removeView(it) } catch (_: Exception) {}
        }
        processingIndicator = null
        progressBadge = null

        val sizePx = dpToPx(48)
        val badge = ProcessingProgressView(
            ctx = context,
            strokePx = dpToPx(3).toFloat(),
            textSizePx = dpToPx(12).toFloat()
        ).apply {
            visibility = if (deferVisual) View.INVISIBLE else View.VISIBLE
            setProgress(initialPercent, initialPercent)
        }
        val params = WindowManager.LayoutParams(
            sizePx, sizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = bp.x
            y = bp.y
        }
        if (windowManager.safeAddView(badge, params, context)) {
            processingIndicator = badge
            progressBadge = badge
            showCancelTouchOverlay()
        }
    }

    /** Reveal the percentage ring (after screen capture completes) and set initial progress. */
    fun revealProcessingIndicator(percent: Int = 10, ceiling: Int = percent) {
        mainHandler.post {
            val badge = progressBadge ?: return@post
            if (badge.stopped) return@post
            badge.setProgress(percent, ceiling)
            if (badge.visibility != View.VISIBLE) {
                badge.visibility = View.VISIBLE
                badge.postInvalidateOnAnimation()
            }
        }
    }

    /** Thread-safe progress update (`0..100`) with optional slow-creep [ceiling]. */
    fun updateProgress(percent: Int, ceiling: Int = percent) {
        val badge = progressBadge ?: return
        if (badge.stopped) return
        badge.setProgress(percent, ceiling)
    }

    fun hideProcessingIndicator() {
        hideCancelTouchOverlay()
        progressBadge?.stopped = true
        progressBadge = null
        processingIndicator?.let {
            try { windowManager.removeView(it) } catch (_: Exception) {}
        }
        processingIndicator = null
        if (activeOverlays.isEmpty()) {
            getFloatingButton()?.visibility = View.VISIBLE
        }
        if (getFanTranslationMode() && activeOverlays.isEmpty()) onShowFanChapterNavBar()
    }

    // Cancel Touch Overlay

    @SuppressLint("ClickableViewAccessibility")
    fun showCancelTouchOverlay() {
        if (cancelTouchOverlay != null) return
        val overlay = View(context).apply {
            setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_DOWN) {
                    getActiveJob()?.cancel()
                    setIsProcessing(false)
                    hideProcessingIndicator()
                    cleanup()
                    true
                } else false
            }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }
        if (windowManager.safeAddView(overlay, params, context)) cancelTouchOverlay = overlay
    }

    fun hideCancelTouchOverlay() {
        cancelTouchOverlay?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }
        cancelTouchOverlay = null
    }

    // Dismiss Layer

    fun showDismissLayer() {
        if (activeOverlays.isNotEmpty()) {
            getFloatingButton()?.visibility = View.INVISIBLE
        }
        activeOverlays.forEach { view ->
            try {
                val lp = view.layoutParams as? WindowManager.LayoutParams
                if (lp != null) {
                    lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                    windowManager.safeUpdateViewLayout(view, lp)
                }
                view.setOnTouchListener { _, event ->
                    if (event.action == MotionEvent.ACTION_DOWN) {
                        cleanup()
                        true
                    } else true
                }
            } catch (_: Exception) {}
        }
    }

    // Cleanup

    fun cleanup() {
        onVnClearOverlay()
        activeOverlays.forEach { view ->
            try { windowManager.removeView(view) } catch (_: Exception) {}
        }
        activeOverlays.clear()

        // Recycle old cached masks trước khi thêm mới — tránh tích tụ gây OOM
        clearCachedMasks()
        cachedMaskBitmaps.addAll(activeMaskBitmaps)
        activeMaskBitmaps.clear()

        dismissLayer?.let {
            try { windowManager.removeView(it) } catch (_: Exception) {}
        }
        dismissLayer = null

        getFloatingButton()?.visibility = View.VISIBLE
        if (getFanTranslationMode()) onShowFanChapterNavBar()
    }

    private fun clearCachedMasks() {
        cachedMaskBitmaps.forEach { if (!it.isRecycled) it.recycle() }
        cachedMaskBitmaps.clear()
    }

    fun forceDestroy() {
        hideProcessingIndicator()
        cleanup()
    }
}
