package com.mangatranslator.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import com.mangatranslator.ocr.OcrRouter
import com.mangatranslator.ocr.SourceLanguage
import com.mangatranslator.util.UiStrings
import com.mangatranslator.util.safeAddView
import com.mangatranslator.util.safeUpdateViewLayout

/**
 * Quản lý Floating Button (nút nổi) — entry point của toàn bộ UI:
 * - Tap 1: Dịch toàn trang
 * - Tap 2: Toggle Selection Mode
 * - Tap 3+: Toggle VN Mode
 * - Giữ 400ms: Quick panel
 * - Kéo: Di chuyển nút
 *
 * Owns: floatingButton, floatingButtonParams, floatingMenu
 * Tap state (lastTapTime, pendingSingleTap, doubleTapMs) nằm trong đây.
 */
class FloatingButtonController(
    private val context: Context,
    private val windowManager: WindowManager,
    private var displayMetrics: DisplayMetrics,
    private val dpToPx: (Int) -> Int,
    private val tapHandler: Handler,
    private val prefsName: String,
    private val ocrRouter: () -> OcrRouter?,          // nullable khi chưa khởi tạo
    private val getIsProcessing: () -> Boolean,
    private val getIsInitializing: () -> Boolean,
    private val getVnMode: () -> Boolean,
    private val getSelectionModeActive: () -> Boolean,
    private val onShowQuickPanel: () -> Unit,
    private val onDeactivateVnMode: () -> Unit,
    private val onStartVnMode: () -> Unit,
    private val onToggleSelectionMode: () -> Unit,
    private val onCancelAllModes: () -> Unit,
    private val onStartTranslationPipeline: () -> Unit
) {
    var floatingButton: View? = null
    var floatingButtonParams: WindowManager.LayoutParams? = null
    var floatingMenu: View? = null

    private val doubleTapMs = 300L
    private var lastTapTime = 0L
    private var pendingSingleTap: Runnable? = null

    // Visual State

    private fun getSavedSourceLanguage(): SourceLanguage {
        val pref = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            .getString("source_language", "JP") ?: "JP"
        return when (pref) {
            "EN" -> SourceLanguage.ENGLISH
            "CN" -> SourceLanguage.CHINESE
            "KR" -> SourceLanguage.KOREAN
            else -> SourceLanguage.JAPANESE
        }
    }

    private fun labelForLanguage(lang: SourceLanguage): String = when (lang) {
        SourceLanguage.ENGLISH  -> "A"
        SourceLanguage.CHINESE  -> "中"
        SourceLanguage.KOREAN   -> "한"
        SourceLanguage.JAPANESE -> "あ"
    }

    private fun colorForLanguage(lang: SourceLanguage): Int = when (lang) {
        SourceLanguage.ENGLISH  -> 0xFF00D4CC.toInt() // Cyan
        SourceLanguage.CHINESE  -> 0xFFFFA726.toInt() // Orange
        SourceLanguage.KOREAN   -> 0xFF8B5CF6.toInt() // Violet
        SourceLanguage.JAPANESE -> 0xFFE85040.toInt() // Red
    }

    internal var currentLabel = labelForLanguage(getSavedSourceLanguage())
    internal var currentAccentColor = colorForLanguage(getSavedSourceLanguage())

    /** Sync nút text + màu với ngôn ngữ hiện tại. Thread-safe. */
    fun updateLangButton() {
        val lang = ocrRouter()?.selectedLanguage ?: getSavedSourceLanguage()
        val btn = floatingButton ?: return
        tapHandler.post {
            currentLabel = labelForLanguage(lang)
            currentAccentColor = colorForLanguage(lang)
            btn.invalidate()
        }
    }

    private var errorRevertRunnable: Runnable? = null

    /** Hiển thị mã lỗi trực tiếp trên Floating Button trong 2.5s rồi tự phục hồi. */
    fun showErrorCode(code: String) {
        val btn = floatingButton ?: return
        tapHandler.post {
            errorRevertRunnable?.let { tapHandler.removeCallbacks(it) }
            currentLabel = code
            currentAccentColor = 0xFFE53935.toInt() // Red error color
            btn.invalidate()

            val r = Runnable {
                errorRevertRunnable = null
                updateButtonColor()
            }
            errorRevertRunnable = r
            tapHandler.postDelayed(r, 2500L)
        }
    }

    /** Cập nhật màu nút theo mode hiện tại (selection/vn/lang). */
    fun updateButtonColor() {
        val btn = floatingButton ?: return
        tapHandler.post {
            when {
                getSelectionModeActive() -> {
                    currentLabel = "✂"
                    currentAccentColor = 0xFFFFD600.toInt()  // yellow
                }
                getVnMode() -> {
                    currentLabel = "V"
                    currentAccentColor = 0xFF8E24AA.toInt()  // purple
                }
                else -> { updateLangButton(); return@post }
            }
            btn.invalidate()
        }
    }

    private fun currentScreenSize(): Pair<Int, Int> {
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            val b = windowManager.currentWindowMetrics.bounds
            b.width().coerceAtLeast(1) to b.height().coerceAtLeast(1)
        } else {
            displayMetrics.widthPixels.coerceAtLeast(1) to displayMetrics.heightPixels.coerceAtLeast(1)
        }
    }

    private fun dragBounds(btnSize: Int): Triple<Int, Int, Int> {
        val (w, h) = currentScreenSize()
        val maxX = (w - btnSize).coerceAtLeast(0)
        val minY = dpToPx(24)
        val maxY = (h - btnSize - dpToPx(24)).coerceAtLeast(minY)
        return Triple(maxX, minY, maxY)
    }

    /** Keep floating button smoothly on-screen and draggable across full width on Portrait <-> Landscape rotation. */
    fun onScreenSizeChanged(prevW: Int, prevH: Int, newW: Int, newH: Int, newMetrics: DisplayMetrics) {
        displayMetrics = newMetrics
        val btn = floatingButton ?: return
        val params = floatingButtonParams ?: return
        val btnSize = dpToPx(48)
        val (maxX, minY, maxY) = dragBounds(btnSize)
        if (prevW > 0 && prevH > 0 && (prevW != newW || prevH != newH)) {
            val relX = params.x.toFloat() / (prevW - btnSize).coerceAtLeast(1)
            val relY = params.y.toFloat() / (prevH - btnSize).coerceAtLeast(1)
            params.x = (relX * maxX).toInt().coerceIn(0, maxX)
            params.y = (relY * (maxY - minY) + minY).toInt().coerceIn(minY, maxY)
        } else {
            params.x = params.x.coerceIn(0, maxX)
            params.y = params.y.coerceIn(minY, maxY)
        }
        windowManager.safeUpdateViewLayout(btn, params)
    }

    // Button Setup

    @SuppressLint("ClickableViewAccessibility")
    fun showFloatingButton() {
        val lang = ocrRouter()?.selectedLanguage ?: getSavedSourceLanguage()
        currentLabel = labelForLanguage(lang)
        currentAccentColor = colorForLanguage(lang)

        val btnSize = dpToPx(48)
        val ctrl = this  // reference to controller for onDraw
        val button = object : android.view.View(context) {
            private val ringPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            private val glowPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            private val bgPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            private val textPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            private val darkBg = 0xFF1A1D26.toInt()

            init { setLayerType(LAYER_TYPE_SOFTWARE, null) }

            override fun onDraw(canvas: android.graphics.Canvas) {
                val cx = width / 2f; val cy = height / 2f
                val radius = minOf(cx, cy) - dpToPx(4)
                val color = ctrl.currentAccentColor

                // Glow ring
                glowPaint.style = android.graphics.Paint.Style.STROKE
                glowPaint.strokeWidth = dpToPx(2).toFloat()
                glowPaint.color = color
                glowPaint.setShadowLayer(dpToPx(6).toFloat(), 0f, 0f, color)
                canvas.drawCircle(cx, cy, radius, glowPaint)

                // Dark fill
                bgPaint.style = android.graphics.Paint.Style.FILL
                bgPaint.color = darkBg
                canvas.drawCircle(cx, cy, radius - dpToPx(2), bgPaint)

                // Ring stroke
                ringPaint.style = android.graphics.Paint.Style.STROKE
                ringPaint.strokeWidth = dpToPx(2).toFloat()
                ringPaint.color = color
                canvas.drawCircle(cx, cy, radius, ringPaint)

                // Text
                textPaint.color = color
                textPaint.textSize = when {
                    ctrl.currentLabel.length >= 4 -> dpToPx(12).toFloat()
                    ctrl.currentLabel.length == 3 -> dpToPx(14).toFloat()
                    else -> dpToPx(18).toFloat()
                }
                textPaint.textAlign = android.graphics.Paint.Align.CENTER
                textPaint.typeface = android.graphics.Typeface.DEFAULT_BOLD
                val textY = cy - (textPaint.descent() + textPaint.ascent()) / 2
                canvas.drawText(ctrl.currentLabel, cx, textY, textPaint)
            }
        }.apply {
            alpha = 0.85f
        }

        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val (initW, initH) = currentScreenSize()
        val (initMaxX, initMinY, initMaxY) = dragBounds(btnSize)
        // Default at exact screen center
        val defaultX = ((initW - btnSize) / 2).coerceIn(0, initMaxX)
        val defaultY = ((initH - btnSize) / 2).coerceIn(initMinY, initMaxY)
        val savedX = if (prefs.contains("floating_btn_x")) prefs.getInt("floating_btn_x", defaultX) else defaultX
        val savedY = if (prefs.contains("floating_btn_y")) prefs.getInt("floating_btn_y", defaultY) else defaultY

        val params = WindowManager.LayoutParams(
            btnSize, btnSize,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = savedX.coerceIn(0, initMaxX)
            y = savedY.coerceIn(initMinY, initMaxY)
        }

        var initialX = 0; var initialY = 0
        var initialTouchX = 0f; var initialTouchY = 0f
        var moved = false
        var longPressConsumed = false
        var longPressRunnable: Runnable? = null
        var tapCount = 0

        button.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x; initialY = params.y
                    initialTouchX = event.rawX; initialTouchY = event.rawY
                    moved = false; longPressConsumed = false
                    val r = Runnable {
                        if (!moved) {
                            longPressConsumed = true
                            dismissMiniActionBar()
                            onShowQuickPanel()
                        }
                    }
                    longPressRunnable = r
                    tapHandler.postDelayed(r, 400)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - initialTouchX
                    val dy = event.rawY - initialTouchY
                    if (dx * dx + dy * dy > 100) {
                        moved = true
                        longPressRunnable?.let { tapHandler.removeCallbacks(it) }
                    }
                    val (curMaxX, curMinY, curMaxY) = dragBounds(btnSize)
                    params.x = (initialX + dx.toInt()).coerceIn(0, curMaxX)
                    params.y = (initialY + dy.toInt()).coerceIn(curMinY, curMaxY)
                    windowManager.safeUpdateViewLayout(button, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    longPressRunnable?.let { tapHandler.removeCallbacks(it) }
                    longPressRunnable = null
                    if (moved) {
                        prefs.edit()
                            .putInt("floating_btn_x", params.x)
                            .putInt("floating_btn_y", params.y)
                            .apply()
                    }
                    if (!moved && !longPressConsumed) {
                        val now = System.currentTimeMillis()
                        if (now - lastTapTime < doubleTapMs) tapCount++ else tapCount = 1
                        lastTapTime = now

                        pendingSingleTap?.let { tapHandler.removeCallbacks(it) }
                        pendingSingleTap = null

                        when {
                            tapCount >= 3 -> {
                                tapCount = 0; lastTapTime = 0L
                                dismissMiniActionBar()
                                if (getVnMode()) onDeactivateVnMode() else onStartVnMode()
                            }
                            tapCount == 2 -> {
                                val r = Runnable { pendingSingleTap = null; tapCount = 0; onToggleSelectionMode() }
                                pendingSingleTap = r
                                tapHandler.postDelayed(r, doubleTapMs)
                            }
                            else -> {
                                val r = Runnable {
                                    pendingSingleTap = null; tapCount = 0
                                    val wasProcessing = getIsProcessing()
                                    val wasInMode = getSelectionModeActive() || getVnMode()
                                    onCancelAllModes()
                                    when {
                                        wasProcessing  -> Toast.makeText(context, UiStrings.cancelled, Toast.LENGTH_SHORT).show()
                                        wasInMode      -> { /* exit mode only */ }
                                        getIsInitializing() -> {
                                            val code = com.mangatranslator.model.ErrorCode.MODEL_LOADING.code
                                            showErrorCode(code)
                                            Toast.makeText(context, code, Toast.LENGTH_SHORT).show()
                                        }
                                        else           -> onStartTranslationPipeline()
                                    }
                                }
                                pendingSingleTap = r
                                tapHandler.postDelayed(r, doubleTapMs)
                            }
                        }
                    }
                    true
                }
                else -> false
            }
        }

        if (windowManager.safeAddView(button, params, context)) {
            floatingButton = button
            floatingButtonParams = params
        }
    }

    fun dismissMiniActionBar() {
        floatingMenu?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }
        floatingMenu = null
    }

    fun dismissFloatingMenu() = dismissMiniActionBar()
}
