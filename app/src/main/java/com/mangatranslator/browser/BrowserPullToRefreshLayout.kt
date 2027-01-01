package com.mangatranslator.browser

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import com.mangatranslator.service.QuickPanelUiKit
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

/**
 * Lightweight zero-dependency pull-to-refresh wrapper for [android.webkit.WebView]
 * styled in the app's monochrome dark palette ([QuickPanelUiKit]).
 *
 * - Activates only when single-finger dragging downward from the very top (`canChildScrollUp() == false`).
 * - Immediately yields to scrolling, horizontal page flips, and multi-touch pinch-zoom.
 * - Auto-dismisses after [MAX_REFRESH_DURATION_MS] if a page never finishes loading.
 */
internal class BrowserPullToRefreshLayout(
    context: Context,
    private val kit: QuickPanelUiKit,
    private val canPull: () -> Boolean,
    private val canChildScrollUp: () -> Boolean,
    private val onRefresh: () -> Unit
) : FrameLayout(context) {

    companion object {
        private const val DRAG_RATE = 0.55f
        private const val MAX_REFRESH_DURATION_MS = 6_000L
        private const val INDICATOR_SIZE_DP = 38
        private const val TRIGGER_OFFSET_DP = 64
        private const val MAX_OFFSET_DP = 96
        private const val RESTING_OFFSET_DP = 52
    }

    private val dp = kit.dpToPx
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val indicatorSizePx = dp(INDICATOR_SIZE_DP).toFloat()
    private val triggerOffsetPx = dp(TRIGGER_OFFSET_DP).toFloat()
    private val maxOffsetPx = dp(MAX_OFFSET_DP).toFloat()
    private val restingOffsetPx = dp(RESTING_OFFSET_DP).toFloat()

    private val indicatorView = RefreshIndicatorView(context, kit)
    private var indicatorInitialized = false

    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var downX = 0f
    private var downY = 0f
    private var isDragging = false
    private var gestureIgnored = false
    private var pullOffset = 0f
    private var refreshing = false

    private var offsetAnimator: ValueAnimator? = null
    private val timeoutRunnable = Runnable {
        if (refreshing) setRefreshing(false)
    }

    init {
        val sz = indicatorSizePx.toInt()
        val lp = LayoutParams(sz, sz, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        indicatorView.apply {
            visibility = View.INVISIBLE
            alpha = 0f
            translationY = -indicatorSizePx
            elevation = dp(6).toFloat()
            translationZ = dp(6).toFloat()
        }
        addView(indicatorView, lp)
        indicatorInitialized = true
    }

    override fun onViewAdded(child: View?) {
        super.onViewAdded(child)
        if (indicatorInitialized && child !== indicatorView) {
            indicatorView.bringToFront()
        }
    }

    fun isRefreshing(): Boolean = refreshing

    fun setRefreshing(active: Boolean) {
        if (active) {
            if (refreshing) return
            startRefreshing(invokeCallback = false)
            return
        }
        removeCallbacks(timeoutRunnable)
        if (!refreshing && pullOffset <= 0f) {
            indicatorView.stopSpinner()
            indicatorView.visibility = View.INVISIBLE
            return
        }
        refreshing = false
        indicatorView.stopSpinner()
        animateOffsetTo(0f, hideOnEnd = true)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (!isEnabled || !canPull()) {
            cancelDragImmediate()
            return false
        }
        if (refreshing) return false

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                offsetAnimator?.cancel()
                activePointerId = ev.getPointerId(0)
                downX = ev.x
                downY = ev.y
                isDragging = false
                gestureIgnored = canChildScrollUp()
                return false
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                cancelDragImmediate()
                gestureIgnored = true
                return false
            }

            MotionEvent.ACTION_MOVE -> {
                if (gestureIgnored || ev.pointerCount > 1) return false
                val idx = ev.findPointerIndex(activePointerId)
                if (idx < 0) return false
                if (canChildScrollUp()) {
                    gestureIgnored = true
                    return false
                }
                val dx = abs(ev.getX(idx) - downX)
                val dy = ev.getY(idx) - downY

                if (dy <= -touchSlop) {
                    gestureIgnored = true
                    return false
                }
                if (dx > touchSlop && dx > dy * 0.75f) {
                    gestureIgnored = true
                    return false
                }
                if (dy > touchSlop && dy > dx * 1.35f) {
                    isDragging = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                return false
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                resetTouchState()
                return false
            }
        }
        return false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!isEnabled || !canPull()) {
            if (isDragging) {
                cancelDragImmediate()
                resetTouchState()
            }
            return false
        }
        if (refreshing) return false

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = ev.getPointerId(0)
                downX = ev.x
                downY = ev.y
                isDragging = false
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                if (isDragging) {
                    isDragging = false
                    animateOffsetTo(0f, hideOnEnd = true)
                }
                gestureIgnored = true
                resetTouchState()
                return false
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (isDragging) {
                    isDragging = false
                    animateOffsetTo(0f, hideOnEnd = true)
                }
                gestureIgnored = true
                resetTouchState()
                return false
            }

            MotionEvent.ACTION_MOVE -> {
                if (!isDragging || ev.pointerCount > 1) return false
                val idx = ev.findPointerIndex(activePointerId)
                if (idx < 0) return false
                val rawDy = (ev.getY(idx) - downY) - touchSlop
                if (rawDy <= 0f) {
                    updatePullVisual(0f)
                } else {
                    val linear = rawDy * DRAG_RATE
                    val damped = if (linear <= triggerOffsetPx) {
                        linear
                    } else {
                        val extra = linear - triggerOffsetPx
                        triggerOffsetPx + (maxOffsetPx - triggerOffsetPx) * (1f - exp(-extra / (triggerOffsetPx * 0.8f)))
                    }
                    updatePullVisual(damped.coerceIn(0f, maxOffsetPx))
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                val wasDragging = isDragging
                val triggered = wasDragging && pullOffset >= triggerOffsetPx
                resetTouchState()
                if (triggered) {
                    startRefreshing(invokeCallback = true)
                } else if (wasDragging) {
                    animateOffsetTo(0f, hideOnEnd = true)
                }
                return wasDragging
            }

            MotionEvent.ACTION_CANCEL -> {
                val wasDragging = isDragging
                resetTouchState()
                if (wasDragging) {
                    animateOffsetTo(0f, hideOnEnd = true)
                }
                return wasDragging
            }
        }
        return false
    }

    private fun startRefreshing(invokeCallback: Boolean) {
        refreshing = true
        removeCallbacks(timeoutRunnable)
        postDelayed(timeoutRunnable, MAX_REFRESH_DURATION_MS)
        indicatorView.visibility = View.VISIBLE
        indicatorView.startSpinner()
        animateOffsetTo(restingOffsetPx, hideOnEnd = false)
        if (invokeCallback) {
            onRefresh()
        }
    }

    private fun updatePullVisual(offset: Float) {
        pullOffset = offset
        val progress = (offset / triggerOffsetPx).coerceIn(0f, 1f)
        if (offset <= 0.5f && !refreshing) {
            indicatorView.visibility = View.INVISIBLE
            indicatorView.alpha = 0f
            indicatorView.translationY = -indicatorSizePx
            return
        }
        indicatorView.visibility = View.VISIBLE
        indicatorView.translationY = -indicatorSizePx + offset
        indicatorView.alpha = if (refreshing) 1f else (progress * 1.15f).coerceIn(0f, 1f)
        val scale = if (refreshing) 1f else 0.82f + 0.18f * progress
        indicatorView.scaleX = scale
        indicatorView.scaleY = scale
        if (!refreshing) {
            indicatorView.setPullProgress(progress)
        }
    }

    private fun animateOffsetTo(target: Float, hideOnEnd: Boolean) {
        offsetAnimator?.cancel()
        val start = pullOffset
        if (abs(target - start) < 0.5f) {
            pullOffset = target
            if (hideOnEnd) {
                indicatorView.visibility = View.INVISIBLE
                indicatorView.alpha = 0f
                indicatorView.translationY = -indicatorSizePx
            } else {
                updatePullVisual(target)
            }
            return
        }
        offsetAnimator = ValueAnimator.ofFloat(start, target).apply {
            duration = if (hideOnEnd) 180L else 150L
            interpolator = DecelerateInterpolator()
            var cancelled = false
            addUpdateListener { anim ->
                val v = anim.animatedValue as Float
                pullOffset = v
                if (hideOnEnd) {
                    val ratio = if (start > 0f) (v / start).coerceIn(0f, 1f) else 0f
                    indicatorView.translationY = -indicatorSizePx + v
                    indicatorView.alpha = ratio
                    val s = 0.78f + 0.22f * ratio
                    indicatorView.scaleX = s
                    indicatorView.scaleY = s
                    if (v <= 0.5f) {
                        indicatorView.visibility = View.INVISIBLE
                    }
                } else {
                    updatePullVisual(v)
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }
                override fun onAnimationEnd(animation: Animator) {
                    if (hideOnEnd && !cancelled) {
                        pullOffset = 0f
                        indicatorView.visibility = View.INVISIBLE
                        indicatorView.alpha = 0f
                        indicatorView.translationY = -indicatorSizePx
                        indicatorView.scaleX = 1f
                        indicatorView.scaleY = 1f
                    }
                }
            })
            start()
        }
    }

    private fun cancelDragImmediate() {
        if (isDragging) {
            isDragging = false
            animateOffsetTo(0f, hideOnEnd = true)
        }
    }

    private fun resetTouchState() {
        isDragging = false
        activePointerId = MotionEvent.INVALID_POINTER_ID
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(timeoutRunnable)
        offsetAnimator?.cancel()
        offsetAnimator = null
        indicatorView.stopSpinner()
        super.onDetachedFromWindow()
    }

    /** Monochrome circular badge containing either a pull-progress arrow arc or a rotating spinner. */
    private class RefreshIndicatorView(
        context: Context,
        private val kit: QuickPanelUiKit
    ) : View(context) {

        private val dp = kit.dpToPx
        private val arcRect = RectF()
        private val arrowPath = Path()
        private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = dp(2).toFloat().coerceAtLeast(2f)
            color = kit.PRIMARY
        }
        private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = kit.PRIMARY
        }

        private var pullProgress = 0f
        private var spinning = false
        private var spinAngle = 0f
        private var spinAnimator: ValueAnimator? = null

        init {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(kit.CARD)
                setStroke(dp(1).coerceAtLeast(1), kit.BORDER)
            }
        }

        fun setPullProgress(progress: Float) {
            pullProgress = progress.coerceIn(0f, 1f)
            invalidate()
        }

        fun startSpinner() {
            if (spinning) return
            spinning = true
            spinAnimator?.cancel()
            spinAnimator = ValueAnimator.ofFloat(0f, 360f).apply {
                duration = 750L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener {
                    spinAngle = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
            invalidate()
        }

        fun stopSpinner() {
            spinning = false
            spinAnimator?.cancel()
            spinAnimator = null
            invalidate()
        }

        override fun onDetachedFromWindow() {
            stopSpinner()
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val r = minOf(width, height) * 0.24f
            arcRect.set(cx - r, cy - r, cx + r, cy + r)

            if (spinning) {
                arcPaint.alpha = 255
                canvas.drawArc(arcRect, spinAngle - 90f, 240f, false, arcPaint)
                return
            }

            val sweep = 35f + 235f * pullProgress
            val startAngle = -90f + pullProgress * 200f
            val alpha = if (pullProgress >= 1f) 255 else (140 + (115 * pullProgress).toInt()).coerceIn(0, 255)
            arcPaint.alpha = alpha
            arrowPaint.alpha = alpha
            canvas.drawArc(arcRect, startAngle, sweep, false, arcPaint)

            // Draw crisp arrowhead at the leading end of the arc
            val endRad = Math.toRadians((startAngle + sweep).toDouble())
            val tipX = cx + (r * cos(endRad)).toFloat()
            val tipY = cy + (r * sin(endRad)).toFloat()
            val tanX = (-sin(endRad)).toFloat()
            val tanY = (cos(endRad)).toFloat()
            val radX = (cos(endRad)).toFloat()
            val radY = (sin(endRad)).toFloat()
            val headLen = dp(5).toFloat()
            val headHalfW = dp(3).toFloat()

            arrowPath.reset()
            arrowPath.moveTo(tipX + tanX * headLen * 0.55f, tipY + tanY * headLen * 0.55f)
            arrowPath.lineTo(tipX - tanX * headLen * 0.45f + radX * headHalfW, tipY - tanY * headLen * 0.45f + radY * headHalfW)
            arrowPath.lineTo(tipX - tanX * headLen * 0.45f - radX * headHalfW, tipY - tanY * headLen * 0.45f - radY * headHalfW)
            arrowPath.close()
            canvas.drawPath(arrowPath, arrowPaint)
        }
    }
}
