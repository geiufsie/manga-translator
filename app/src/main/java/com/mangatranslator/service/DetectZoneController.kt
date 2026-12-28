package com.mangatranslator.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Build
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Toast
import com.mangatranslator.util.safeAddView
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure Kotlin coordinate and hit-test helpers for Scan Zone.
 * All normalized ratios and v5 pixel coordinates are in full physical screen height (0..screenH),
 * matching ScreenCaptureService fullBitmap.height 1:1.
 */
internal object ScanZoneUtils {
    const val ZONE_PREFS_VERSION = 5

    fun computeCropBounds(
        bitmapH: Int,
        topRatio: Float,
        botRatio: Float,
        savedTopPx: Int,
        savedBotPx: Int,
        savedRefH: Int,
        savedVer: Int
    ): Pair<Int, Int> {
        if (bitmapH <= 1) return 0 to bitmapH.coerceAtLeast(0)
        val rawTop = if (savedVer >= ZONE_PREFS_VERSION && savedRefH > 0) {
            (savedTopPx.toFloat() * bitmapH / savedRefH).roundToInt()
        } else {
            (topRatio * bitmapH).roundToInt()
        }
        val rawBot = if (savedVer >= ZONE_PREFS_VERSION && savedRefH > 0) {
            (savedBotPx.toFloat() * bitmapH / savedRefH).roundToInt()
        } else {
            (botRatio * bitmapH).roundToInt()
        }
        val zoneTop = rawTop.coerceIn(0, bitmapH - 1)
        val zoneBot = rawBot.coerceIn(zoneTop + 1, bitmapH)
        return zoneTop to zoneBot
    }

    fun isBoxInZone(rectTop: Int, rectBot: Int, zoneTop: Int, zoneBot: Int): Boolean {
        val h = rectBot - rectTop
        if (h <= 0) return rectTop in zoneTop..zoneBot
        val centerY = (rectTop + rectBot) / 2
        if (centerY in zoneTop..zoneBot) return true
        val overlap = minOf(rectBot, zoneBot) - maxOf(rectTop, zoneTop)
        return overlap * 2 >= h
    }

    fun pickDragTarget(touchY: Float, topY: Float, botY: Float, hitRadiusPx: Float): Int {
        val dyTop = abs(touchY - topY)
        val dyBot = abs(touchY - botY)
        return when {
            dyTop <= hitRadiusPx && dyBot <= hitRadiusPx -> if (dyTop <= dyBot) 1 else 2
            dyTop <= hitRadiusPx -> 1
            dyBot <= hitRadiusPx -> 2
            else -> 0
        }
    }

    fun computeButtonBarTop(
        viewH: Float,
        safeTop: Float,
        safeBot: Float,
        btnH: Float,
        bottomLineViewY: Float,
        marginPx: Float
    ): Float {
        val defaultTop = (viewH - safeBot - btnH - marginPx).coerceAtLeast(safeTop + marginPx)
        return if (bottomLineViewY >= defaultTop - marginPx) {
            (safeTop + marginPx * 2.2f).coerceAtMost(defaultTop)
        } else {
            defaultTop
        }
    }
}

/**
 * Quản lý "Detect Zone" — vùng scan giới hạn cho pipeline dịch:
 * - Hiển thị UI kéo đường giới hạn trên/dưới
 * - Lưu/đọc tỉ lệ vùng vào SharedPrefs theo tọa độ màn hình vật lý (0..screenH)
 * - Hiển thị dashed border trên màn hình
 */
class DetectZoneController(
    private val context: Context,
    private val windowManager: WindowManager,
    private val displayMetrics: DisplayMetrics,
    private val prefsName: String,
    private val dpToPx: (Int) -> Int,
    private val onDeactivateVnMode: () -> Unit,
    private val onZoneChanged: () -> Unit = {}
) {
    var detectZoneEnabled     = false
    var detectZoneTopRatio    = 0f
    var detectZoneBottomRatio = 1f
    var detectZoneBorder: View? = null
    var detectZoneSetupView: View? = null

    private fun fullScreenHeight(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowManager.currentWindowMetrics.bounds.height()
        } else {
            displayMetrics.heightPixels
        }
    }

    private fun createFullOverlayParams(touchable: Boolean): WindowManager.LayoutParams {
        val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        val flags = if (touchable) baseFlags else baseFlags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fitInsetsTypes = 0
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    private fun systemBarInsets(view: View): Pair<Float, Float> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val insets = view.rootWindowInsets?.getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            if (insets != null) return insets.top.toFloat() to insets.bottom.toFloat()
        }
        return dpToPx(36).toFloat() to dpToPx(24).toFloat()
    }

    @SuppressLint("ClickableViewAccessibility")
    fun showDetectZoneSetup() {
        detectZoneSetupView?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }
        detectZoneSetupView = null

        val screenH = fullScreenHeight().coerceAtLeast(120)
        val minGapPx = dpToPx(48).coerceIn(60, screenH / 2)
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val (initTop, initBot) = ScanZoneUtils.computeCropBounds(
            bitmapH = screenH,
            topRatio = detectZoneTopRatio,
            botRatio = detectZoneBottomRatio,
            savedTopPx = prefs.getInt("detect_zone_top_px", 0),
            savedBotPx = prefs.getInt("detect_zone_bot_px", screenH),
            savedRefH = prefs.getInt("detect_zone_ref_h", 0),
            savedVer = prefs.getInt("detect_zone_ver", 4)
        )
        var physTopPx = initTop.coerceIn(0, screenH - minGapPx)
        var physBotPx = initBot.coerceIn(physTopPx + minGapPx, screenH)

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; color = 0xFF00E676.toInt(); strokeWidth = dpToPx(2).toFloat().coerceAtLeast(4f)
        }
        val dimPaint    = Paint().apply { color = 0xAA000000.toInt() }
        val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF00E676.toInt() }
        val textPaint   = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = dpToPx(15).toFloat(); textAlign = Paint.Align.CENTER
            setShadowLayer(4f, 0f, 2f, Color.BLACK)
        }
        val okPaint  = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF00E676.toInt() }
        val offPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE53935.toInt() }
        val okTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK; textSize = dpToPx(15).toFloat(); textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        val offTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = dpToPx(15).toFloat(); textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        val rad = dpToPx(12).toFloat()
        val btnW = dpToPx(120).toFloat()
        val btnH = dpToPx(48).toFloat()
        val btnGap = dpToPx(16).toFloat()
        val btnMargin = dpToPx(16).toFloat()
        val loc = IntArray(2)

        fun computeButtons(view: View): FloatArray {
            view.getLocationOnScreen(loc)
            val winOffsetY = loc[1].toFloat()
            val w = view.width.toFloat()
            val h = view.height.toFloat()
            val (safeTop, safeBot) = systemBarInsets(view)
            val botViewY = physBotPx - winOffsetY
            val btnY = ScanZoneUtils.computeButtonBarTop(h, safeTop, safeBot, btnH, botViewY, btnMargin)
            val totalW = btnW * 2 + btnGap
            val okX = w / 2f - totalW / 2f
            val offX = okX + btnW + btnGap
            return floatArrayOf(okX, offX, btnY, winOffsetY, safeTop)
        }

        val setupView = object : View(context) {
            override fun onDraw(c: Canvas) {
                val w = width.toFloat(); val h = height.toFloat()
                if (w <= 0f || h <= 0f) return
                val layout = computeButtons(this)
                val okX = layout[0]; val offX = layout[1]; val btnY = layout[2]
                val winOffsetY = layout[3]; val safeTop = layout[4]
                val topY = (physTopPx - winOffsetY).coerceIn(0f, h)
                val botY = (physBotPx - winOffsetY).coerceIn(0f, h)

                c.drawRect(0f, 0f, w, topY, dimPaint)
                c.drawRect(0f, botY, w, h, dimPaint)
                val topStrokeY = topY.coerceIn(2f, h - 2f)
                val botStrokeY = botY.coerceIn(2f, h - 2f)
                c.drawLine(0f, topStrokeY, w, topStrokeY, borderPaint)
                c.drawLine(0f, botStrokeY, w, botStrokeY, borderPaint)

                val hx = w - dpToPx(24).toFloat()
                val hw = dpToPx(20).toFloat(); val hh = dpToPx(12).toFloat()
                c.drawRoundRect(hx - hw, topStrokeY - hh, hx + hw, topStrokeY + hh, rad / 2, rad / 2, handlePaint)
                c.drawRoundRect(hx - hw, botStrokeY - hh, hx + hw, botStrokeY + hh, rad / 2, rad / 2, handlePaint)

                val labelY = (safeTop + dpToPx(26)).let { y ->
                    if (abs(y - topStrokeY) < dpToPx(28)) {
                        if (topStrokeY + dpToPx(36) < botStrokeY - dpToPx(16)) topStrokeY + dpToPx(32)
                        else (safeTop + dpToPx(26))
                    } else y
                }
                c.drawText("Kéo để điều chỉnh vùng scan", w / 2f, labelY, textPaint)

                c.drawRoundRect(okX, btnY, okX + btnW, btnY + btnH, rad, rad, okPaint)
                c.drawText("✓  OK", okX + btnW / 2f, btnY + btnH * 0.65f, okTextPaint)
                c.drawRoundRect(offX, btnY, offX + btnW, btnY + btnH, rad, rad, offPaint)
                c.drawText("✕  Tắt", offX + btnW / 2f, btnY + btnH * 0.65f, offTextPaint)
            }
        }

        var dragTarget = 0
        var dragOffsetPx = 0f
        val hitRadiusPx = dpToPx(48).toFloat()
        val edgeSnapPx = dpToPx(8).toFloat()

        setupView.setOnTouchListener { _, event ->
            val layout = computeButtons(setupView)
            val okX = layout[0]; val offX = layout[1]; val btnY = layout[2]
            val winOffsetY = layout[3]
            val touchPhysY = event.y + winOffsetY

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (event.x in okX..(okX + btnW) && event.y in btnY..(btnY + btnH)) {
                        saveAndCloseDetectZone(setupView, physTopPx, physBotPx, screenH)
                        return@setOnTouchListener true
                    }
                    if (event.x in offX..(offX + btnW) && event.y in btnY..(btnY + btnH)) {
                        try { windowManager.removeView(setupView) } catch (_: Exception) {}
                        detectZoneSetupView = null
                        disableDetectZone()
                        return@setOnTouchListener true
                    }
                    dragTarget = ScanZoneUtils.pickDragTarget(
                        touchPhysY, physTopPx.toFloat(), physBotPx.toFloat(), hitRadiusPx
                    )
                    dragOffsetPx = when (dragTarget) {
                        1 -> physTopPx - touchPhysY
                        2 -> physBotPx - touchPhysY
                        else -> 0f
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (dragTarget == 0) return@setOnTouchListener true
                    val viewH = setupView.height.toFloat()
                    val candidate = when {
                        event.y <= edgeSnapPx -> 0
                        viewH > 0f && event.y >= viewH - edgeSnapPx -> screenH
                        else -> (touchPhysY + dragOffsetPx).roundToInt()
                    }
                    when (dragTarget) {
                        1 -> {
                            physTopPx = candidate.coerceIn(0, physBotPx - minGapPx)
                            setupView.invalidate()
                        }
                        2 -> {
                            physBotPx = candidate.coerceIn(physTopPx + minGapPx, screenH)
                            setupView.invalidate()
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragTarget = 0
                    true
                }
                else -> false
            }
        }

        if (windowManager.safeAddView(setupView, createFullOverlayParams(touchable = true), context)) {
            detectZoneSetupView = setupView
        }
    }

    fun saveAndCloseDetectZone(view: View, topPx: Int, bottomPx: Int, refScreenH: Int = fullScreenHeight()) {
        try { windowManager.removeView(view) } catch (_: Exception) {}
        detectZoneSetupView = null
        val refH = refScreenH.coerceAtLeast(1)
        val clampedTop = topPx.coerceIn(0, refH - 1)
        val clampedBot = bottomPx.coerceIn(clampedTop + 1, refH)
        detectZoneTopRatio    = clampedTop.toFloat() / refH
        detectZoneBottomRatio = clampedBot.toFloat() / refH
        onDeactivateVnMode()
        detectZoneEnabled = true
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit()
            .putBoolean("detect_zone", true)
            .putInt("detect_zone_ver", ScanZoneUtils.ZONE_PREFS_VERSION)
            .putFloat("detect_zone_top", detectZoneTopRatio)
            .putFloat("detect_zone_bot", detectZoneBottomRatio)
            .putInt("detect_zone_top_px", clampedTop)
            .putInt("detect_zone_bot_px", clampedBot)
            .putInt("detect_zone_ref_h", refH)
            .apply()
        onZoneChanged()
        showDetectZoneBorder()
    }

    /**
     * Gọi từ onConfigurationChanged: scale tọa độ detect zone sang kích thước màn hình mới.
     */
    fun rescaleOnRotation(prevH: Int, newH: Int) {
        if (!detectZoneEnabled || prevH <= 0 || newH <= 0 || prevH == newH) return
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val (curTop, curBot) = ScanZoneUtils.computeCropBounds(
            bitmapH = prevH,
            topRatio = detectZoneTopRatio,
            botRatio = detectZoneBottomRatio,
            savedTopPx = prefs.getInt("detect_zone_top_px", 0),
            savedBotPx = prefs.getInt("detect_zone_bot_px", prevH),
            savedRefH = prefs.getInt("detect_zone_ref_h", 0),
            savedVer = prefs.getInt("detect_zone_ver", 4)
        )
        val minGapPx = dpToPx(48).coerceIn(60, newH / 2)
        val scale = newH.toFloat() / prevH
        val newTopPx = (curTop * scale).roundToInt().coerceIn(0, newH - minGapPx)
        val newBotPx = (curBot * scale).roundToInt().coerceIn(newTopPx + minGapPx, newH)
        detectZoneTopRatio    = newTopPx.toFloat() / newH
        detectZoneBottomRatio = newBotPx.toFloat() / newH
        prefs.edit()
            .putInt("detect_zone_ver", ScanZoneUtils.ZONE_PREFS_VERSION)
            .putFloat("detect_zone_top", detectZoneTopRatio)
            .putFloat("detect_zone_bot", detectZoneBottomRatio)
            .putInt("detect_zone_top_px", newTopPx)
            .putInt("detect_zone_bot_px", newBotPx)
            .putInt("detect_zone_ref_h", newH)
            .apply()
    }

    fun disableDetectZone() {
        detectZoneEnabled = false
        detectZoneBorder?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }
        detectZoneBorder = null
        detectZoneSetupView?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }
        detectZoneSetupView = null
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit()
            .putBoolean("detect_zone", false).apply()
        onZoneChanged()
    }

    fun showDetectZoneBorder() {
        detectZoneBorder?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }
        detectZoneBorder = null
        val screenH = fullScreenHeight().coerceAtLeast(1)
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val (physTopPx, physBotPx) = ScanZoneUtils.computeCropBounds(
            bitmapH = screenH,
            topRatio = detectZoneTopRatio,
            botRatio = detectZoneBottomRatio,
            savedTopPx = prefs.getInt("detect_zone_top_px", 0),
            savedBotPx = prefs.getInt("detect_zone_bot_px", screenH),
            savedRefH = prefs.getInt("detect_zone_ref_h", 0),
            savedVer = prefs.getInt("detect_zone_ver", 4)
        )
        val dashEff = DashPathEffect(floatArrayOf(20f, 8f), 0f)
        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; color = 0xAA00E676.toInt()
            strokeWidth = 3f; pathEffect = dashEff
        }
        val loc = IntArray(2)
        val border = object : View(context) {
            override fun onDraw(c: Canvas) {
                val h = height.toFloat(); val w = width.toFloat()
                if (h <= 0f || w <= 0f) return
                getLocationOnScreen(loc)
                val winOffsetY = loc[1].toFloat()
                val topY = (physTopPx - winOffsetY).coerceIn(1.5f, h - 1.5f)
                val botY = (physBotPx - winOffsetY).coerceIn(1.5f, h - 1.5f)
                c.drawLine(0f, topY, w, topY, linePaint)
                c.drawLine(0f, botY, w, botY, linePaint)
            }
        }
        if (windowManager.safeAddView(border, createFullOverlayParams(touchable = false), context)) {
            detectZoneBorder = border
        }
    }
}
