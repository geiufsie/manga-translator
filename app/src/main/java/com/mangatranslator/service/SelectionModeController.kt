package com.mangatranslator.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import com.mangatranslator.util.UiStrings
import com.mangatranslator.util.safeAddView

/**
 * Quản lý "Selection Mode" — chế độ kéo vùng để dịch thủ công:
 * - Hiển thị touch overlay có thể vẽ hình chữ nhật
 * - Khi thả tay, gửi rect về cho pipeline dịch
 * - Double-tap để thoát mode
 *
 * State: selectionModeActive, selectionTouchOverlay được expose
 * để OverlayService đọc qua delegated properties.
 */
class SelectionModeController(
    private val context: Context,
    private val windowManager: WindowManager,
    private val dpToPx: (Int) -> Int,
    private val onProcessRegion: (Rect) -> Unit,
    private val onUpdateButtonColor: () -> Unit,
    private val onDeactivateVnMode: () -> Unit,
    private val onCancelPipeline: () -> Unit,
    private val onCleanup: () -> Unit,
    private val isVnMode: () -> Boolean
) {
    @Volatile var selectionModeActive = false
    var selectionTouchOverlay: View? = null

    fun toggle() {
        if (selectionModeActive) deactivate() else activate()
    }

    fun activate() {
        if (isVnMode()) onDeactivateVnMode()
        onCancelPipeline()
        selectionModeActive = true
        onUpdateButtonColor()
        showTouchOverlay()
    }

    fun deactivate() {
        selectionModeActive = false
        removeTouchOverlay()
        onUpdateButtonColor()
        onCleanup()
    }

    @SuppressLint("ClickableViewAccessibility")
    fun showTouchOverlay() {
        removeTouchOverlay()

        val overlay = object : View(context) {
            private val fillPaint = Paint().apply {
                color = 0x5500BFFF.toInt()
                style = Paint.Style.FILL
            }
            private val borderPaint = Paint().apply {
                color = 0xFF00BFFF.toInt()
                style = Paint.Style.STROKE
                strokeWidth = 3f
            }
            var startX = 0f; var startY = 0f
            var currentX = 0f; var currentY = 0f
            var isDragging = false

            override fun onDraw(c: Canvas) {
                if (isDragging) {
                    val l = kotlin.math.min(startX, currentX)
                    val t = kotlin.math.min(startY, currentY)
                    val r = kotlin.math.max(startX, currentX)
                    val b = kotlin.math.max(startY, currentY)
                    c.drawRect(l, t, r, b, fillPaint)
                    c.drawRect(l, t, r, b, borderPaint)
                }
            }
        }

        var lastLocalTap = 0L
        overlay.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    val now = System.currentTimeMillis()
                    if (now - lastLocalTap < 300) { deactivate(); return@setOnTouchListener true }
                    lastLocalTap = now
                    overlay.startX = event.x; overlay.startY = event.y
                    overlay.currentX = event.x; overlay.currentY = event.y
                    overlay.isDragging = true; overlay.invalidate()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    overlay.currentX = event.x; overlay.currentY = event.y
                    overlay.invalidate(); true
                }
                MotionEvent.ACTION_UP -> {
                    overlay.isDragging = false; overlay.invalidate()
                    val l = kotlin.math.min(overlay.startX, overlay.currentX).toInt()
                    val t = kotlin.math.min(overlay.startY, overlay.currentY).toInt()
                    val r = kotlin.math.max(overlay.startX, overlay.currentX).toInt()
                    val b = kotlin.math.max(overlay.startY, overlay.currentY).toInt()
                    if (r - l > dpToPx(10) && b - t > dpToPx(10)) onProcessRegion(Rect(l, t, r, b))
                    true
                }
                else -> false
            }
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        if (windowManager.safeAddView(overlay, params, context)) {
            selectionTouchOverlay = overlay
        }
    }

    fun removeTouchOverlay() {
        selectionTouchOverlay?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }
        selectionTouchOverlay = null
    }
}
