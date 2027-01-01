package com.mangatranslator.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import com.mangatranslator.ocr.OcrRouter
import com.mangatranslator.ocr.SourceLanguage
import com.mangatranslator.translate.TranslationRouter
import com.mangatranslator.util.UiStrings
import com.mangatranslator.util.isDark
import com.mangatranslator.util.safeAddView
import com.mangatranslator.util.safeCrop
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Quản lý toàn bộ chế độ Visual Novel (VN mode) cho cả màn hình dọc & ngang:
 *  - Lưu tách biệt vùng thoại Portrait (vn_port_*) và Landscape (vn_land_*)
 *  - Đồng bộ tọa độ vật lý 1:1 với ScreenCaptureService (cutout-safe)
 *  - Vòng lặp Real-time không nháy (so sánh lưới luma xuyên nền bán trong suốt)
 *  - Chạm dịch an toàn (snapshot regions + flush SurfaceFlinger 80ms)
 *  - Thanh công cụ chỉnh vùng Monochrome Dark tự né tay nắm kéo
 */
class VnModeController(
    private val context: Context,
    private val windowManager: WindowManager,
    private var displayMetrics: android.util.DisplayMetrics,
    private val dpToPx: (Int) -> Int,
    private val prefsName: String,
    private val serviceScope: CoroutineScope,
    private val tapHandler: android.os.Handler,
    private val getOverlayTopInset: () -> Int,
    private val getOcrRouter: () -> OcrRouter,
    private val getTranslationRouter: () -> TranslationRouter,
    private val getScreenCaptureService: () -> ScreenCaptureService,
    private val getBubbleRenderer: () -> BubbleOverlayRenderer,
    private val getIsProcessing: () -> Boolean,
    private val setIsProcessing: (Boolean) -> Unit,
    private val getActiveJob: () -> Job?,
    private val setActiveJob: (Job?) -> Unit,
    private val isOcrOnlyMode: () -> Boolean,
    private val getSelectionModeActive: () -> Boolean,
    private val setSelectionModeActive: (Boolean) -> Unit,
    private val getDetectZoneEnabled: () -> Boolean,
    private val setDetectZoneEnabled: (Boolean) -> Unit,
    private val getFloatingButton: () -> View?,
    private val getFloatingButtonParams: () -> WindowManager.LayoutParams?,
    private val onCleanup: () -> Unit,
    private val onRemoveSelectionTouchOverlay: () -> Unit,
    private val onUpdateButtonColor: () -> Unit,
    private val onShowProcessingIndicator: () -> Unit,
    private val onHideProcessingIndicator: () -> Unit,
    private val onRevealProcessingIndicator: (Int, Int) -> Unit = { _, _ -> },
    private val onUpdateProgress: (Int, Int) -> Unit = { _, _ -> },
    private val onDisableDetectZone: () -> Unit,
    private val onShowDetectZoneBorder: () -> Unit,
    private val onShowErrorCode: (String) -> Unit = {}
) {
    // State

    @Volatile var vnMode = false
    @Volatile var vnTranslationActive = false; private set
    var vnCurrentOverlayText = ""; private set
    var vnCurrentOverlayDark = false; private set

    val vnRegions = mutableListOf<Rect>()
    private val backupVnRegions = mutableListOf<Rect>()
    private var vnSetupView: View? = null
    private var activeSetupRegionIdx: Int = -1
    private val vnTouchOverlays = mutableListOf<View>()
    private val vnRegionBorders = mutableListOf<View>()

    var vnTextColor: VnTextColor = VnTextColor.BLACK
    var vnFontSizeOverride: Float = 0f
    var vnTextAlign: Int = Gravity.CENTER_HORIZONTAL
    var vnRealtimeEnabled: Boolean = false
    var vnRealtimeIntervalMs: Long = 1000L
    @Volatile var vnEnFusion: Boolean = true
    var vnAutoRetranslate: Boolean = false
    var vnLastOcrText: String = ""
    private var vnRealtimeJob: Job? = null
    private var detectZoneWasEnabledBeforeVnMode = false

    fun updateDisplayMetrics(metrics: android.util.DisplayMetrics) {
        displayMetrics = metrics
    }

    fun isSetupOpen(): Boolean = vnSetupView != null

    // Screen Geometry & Cutout-Safe Window Helpers

    private fun currentScreenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = windowManager.currentWindowMetrics.bounds
            b.width().coerceAtLeast(1) to b.height().coerceAtLeast(1)
        } else {
            displayMetrics.widthPixels.coerceAtLeast(1) to displayMetrics.heightPixels.coerceAtLeast(1)
        }
    }

    private fun applyCutoutOverlayFlags(lp: WindowManager.LayoutParams) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            lp.fitInsetsTypes = 0
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    private fun systemBarInsets(view: View): FloatArray {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val insets = view.rootWindowInsets?.getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            if (insets != null) {
                return floatArrayOf(
                    insets.left.toFloat(),
                    insets.top.toFloat(),
                    insets.right.toFloat(),
                    insets.bottom.toFloat()
                )
            }
        }
        return floatArrayOf(0f, getOverlayTopInset().toFloat(), 0f, dpToPx(20).toFloat())
    }

    private fun Rect.toVnRect() = VnLayoutHelper.VnRect(left, top, right, bottom)
    private fun VnLayoutHelper.VnRect.toAndroidRect() = Rect(left, top, right, bottom)

    // Orientation-Aware Region Persistence (Portrait vs Landscape)

    private fun orientPrefix(w: Int, h: Int): String = if (w > h) "vn_land" else "vn_port"
    private fun otherOrientPrefix(w: Int, h: Int): String = if (w > h) "vn_port" else "vn_land"

    private fun readRegionSlot(
        prefs: android.content.SharedPreferences,
        prefix: String
    ): Triple<List<VnLayoutHelper.VnRect>, Int, Int> {
        val count = prefs.getInt("${prefix}_count", 0)
        if (count <= 0) return Triple(emptyList(), 0, 0)
        val refW = prefs.getInt("${prefix}_ref_w", 0)
        val refH = prefs.getInt("${prefix}_ref_h", 0)
        val list = ArrayList<VnLayoutHelper.VnRect>(count)
        for (i in 0 until count) {
            val l = prefs.getInt("${prefix}_${i}_l", 0)
            val t = prefs.getInt("${prefix}_${i}_t", 0)
            val r = prefs.getInt("${prefix}_${i}_r", 0)
            val b = prefs.getInt("${prefix}_${i}_b", 0)
            if (r > l && b > t) list.add(VnLayoutHelper.VnRect(l, t, r, b))
        }
        return Triple(list, refW, refH)
    }

    fun loadVnRegions() {
        vnRegions.clear()
        val (curW, curH) = currentScreenSize()
        val minSize = dpToPx(40)
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

        // 1. Prefer saved regions for the current orientation (Portrait or Landscape)
        val (curList, curRefW, curRefH) = readRegionSlot(prefs, orientPrefix(curW, curH))
        if (curList.isNotEmpty()) {
            val mapped = VnLayoutHelper.mapRegionsAcrossOrientation(
                curList,
                if (curRefW > 0) curRefW else curW,
                if (curRefH > 0) curRefH else curH,
                curW, curH, minSize
            )
            vnRegions.addAll(mapped.map { it.toAndroidRect() })
            return
        }

        // 2. Fallback: proportionally adapt from the other orientation if configured
        val (otherList, otherRefW, otherRefH) = readRegionSlot(prefs, otherOrientPrefix(curW, curH))
        if (otherList.isNotEmpty()) {
            val srcW = if (otherRefW > 0) otherRefW else curH
            val srcH = if (otherRefH > 0) otherRefH else curW
            val mapped = VnLayoutHelper.mapRegionsAcrossOrientation(otherList, srcW, srcH, curW, curH, minSize)
            vnRegions.addAll(mapped.map { it.toAndroidRect() })
            return
        }

        // 3. Backward-compatible migration from legacy orientation-less `vn_*` keys
        val legacy = mutableListOf<VnLayoutHelper.VnRect>()
        val count = prefs.getInt("vn_count", 0)
        if (count == 0) {
            if (prefs.contains("vn_l")) {
                val r = VnLayoutHelper.VnRect(
                    prefs.getInt("vn_l", 0), prefs.getInt("vn_t", 0),
                    prefs.getInt("vn_r", 0), prefs.getInt("vn_b", 0)
                )
                if (r.right > r.left && r.bottom > r.top) legacy.add(r)
            }
        } else {
            for (i in 0 until count) {
                val r = VnLayoutHelper.VnRect(
                    prefs.getInt("vn_${i}_l", 0), prefs.getInt("vn_${i}_t", 0),
                    prefs.getInt("vn_${i}_r", 0), prefs.getInt("vn_${i}_b", 0)
                )
                if (r.right > r.left && r.bottom > r.top) legacy.add(r)
            }
        }
        if (legacy.isNotEmpty()) {
            val shortSide = minOf(curW, curH)
            val longSide = maxOf(curW, curH)
            val legacyWasLandscape = legacy.any { it.right > shortSide + 20 }
            val srcW = if (legacyWasLandscape) longSide else shortSide
            val srcH = if (legacyWasLandscape) shortSide else longSide
            val mapped = VnLayoutHelper.mapRegionsAcrossOrientation(legacy, srcW, srcH, curW, curH, minSize)
            vnRegions.addAll(mapped.map { it.toAndroidRect() })
        }
    }

    fun saveVnRegions() {
        val (curW, curH) = currentScreenSize()
        val prefix = orientPrefix(curW, curH)
        val rawPrefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val editor = rawPrefs.edit()

        // Remove stale entries for this orientation slot only (preserve the other orientation!)
        for (k in rawPrefs.all.keys) {
            if (k.startsWith("${prefix}_")) editor.remove(k)
        }
        editor.putInt("${prefix}_count", vnRegions.size)
        editor.putInt("${prefix}_ref_w", curW)
        editor.putInt("${prefix}_ref_h", curH)
        vnRegions.forEachIndexed { i, r ->
            editor.putInt("${prefix}_${i}_l", r.left)
            editor.putInt("${prefix}_${i}_t", r.top)
            editor.putInt("${prefix}_${i}_r", r.right)
            editor.putInt("${prefix}_${i}_b", r.bottom)
        }
        editor.apply()
    }

    /**
     * Called by OverlayService on true screen dimension changes (Portrait <-> Landscape).
     * Reloads the exact saved regions for the new orientation without destructive rescaling.
     */
    fun onScreenSizeChanged(prevW: Int, prevH: Int, newW: Int, newH: Int) {
        if (newW <= 0 || newH <= 0) return
        val orientationSwapped = (prevW > prevH) != (newW > newH)
        if (vnSetupView != null) {
            val reopenIdx = activeSetupRegionIdx
            clearSetupView()
            loadVnRegions()
            val safeIdx = if (reopenIdx in vnRegions.indices) reopenIdx else if (vnRegions.isNotEmpty()) 0 else -1
            showVnRegionSetup(safeIdx, isSubcall = true)
            return
        }
        if (vnMode) {
            stopVnRealtimeLoop()
            getActiveJob()?.cancel(); setActiveJob(null); setIsProcessing(false)
            onCleanup()
            if (orientationSwapped) {
                loadVnRegions()
            } else {
                val minSize = dpToPx(40)
                val clamped = VnLayoutHelper.mapRegionsAcrossOrientation(
                    vnRegions.map { it.toVnRect() }, prevW, prevH, newW, newH, minSize
                )
                vnRegions.clear()
                vnRegions.addAll(clamped.map { it.toAndroidRect() })
            }
            if (vnRegions.isNotEmpty()) {
                activateVnMode()
            } else {
                deactivateVnMode()
            }
        }
    }

    // Start / Stop

    fun startVnMode() {
        if (getSelectionModeActive()) {
            setSelectionModeActive(false)
            onRemoveSelectionTouchOverlay()
        }
        getActiveJob()?.cancel(); setActiveJob(null); setIsProcessing(false)
        onCleanup()
        loadVnRegions()
        if (vnRegions.isEmpty()) {
            showVnRegionSetup(-1)
        } else {
            activateVnMode()
        }
    }

    fun activateVnMode() {
        if (getDetectZoneEnabled()) {
            detectZoneWasEnabledBeforeVnMode = true
            onDisableDetectZone()
        }
        if (vnRegions.isEmpty()) return
        val (screenW, screenH) = currentScreenSize()
        val minSize = dpToPx(40)
        for (i in vnRegions.indices) {
            vnRegions[i] = VnLayoutHelper.clampRectToScreen(vnRegions[i].toVnRect(), screenW, screenH, minSize).toAndroidRect()
        }

        vnMode = true
        getTranslationRouter().vnModeActive = true
        onUpdateButtonColor()

        vnTouchOverlays.forEach { try { windowManager.removeView(it) } catch (_: Exception) {} }
        vnTouchOverlays.clear()
        vnRegionBorders.forEach { try { windowManager.removeView(it) } catch (_: Exception) {} }
        vnRegionBorders.clear()

        val bp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = 0xAA8E8E98.toInt()
            strokeWidth = 3f
            pathEffect = DashPathEffect(floatArrayOf(16f, 8f), 0f)
        }
        val touchFlags = if (vnRealtimeEnabled) {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        }

        for (i in 0 until vnRegions.size) {
            val region = vnRegions[i]
            val border = object : View(context) {
                override fun onDraw(c: Canvas) {
                    c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bp)
                }
            }
            val borderParams = WindowManager.LayoutParams(
                region.width(), region.height(),
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = region.left
                y = region.top
                applyCutoutOverlayFlags(this)
            }
            windowManager.safeAddView(border, borderParams, context)
            vnRegionBorders.add(border)

            val touch = View(context).apply {
                setBackgroundColor(0x00000000)
                var longPressRunnable: Runnable? = null
                var moved = false; var initialX = 0f; var initialY = 0f; var longPressConsumed = false
                setOnTouchListener { _, event ->
                    when (event.action) {
                        MotionEvent.ACTION_DOWN -> {
                            moved = false; longPressConsumed = false
                            initialX = event.rawX; initialY = event.rawY
                            val r2 = Runnable {
                                if (!moved) {
                                    longPressConsumed = true
                                    getActiveJob()?.cancel(); setIsProcessing(false)
                                    onHideProcessingIndicator(); onCleanup(); showVnRegionSetup(i)
                                }
                            }
                            longPressRunnable = r2; tapHandler.postDelayed(r2, 500)
                        }
                        MotionEvent.ACTION_MOVE -> {
                            if (abs(event.rawX - initialX) > dpToPx(10) || abs(event.rawY - initialY) > dpToPx(10)) {
                                moved = true; longPressRunnable?.let { tapHandler.removeCallbacks(it) }
                            }
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            longPressRunnable?.let { tapHandler.removeCallbacks(it) }
                            if (!moved && !longPressConsumed && event.action == MotionEvent.ACTION_UP) {
                                when {
                                    getIsProcessing() -> { getActiveJob()?.cancel(); setIsProcessing(false); onHideProcessingIndicator() }
                                    vnTranslationActive -> {
                                        onCleanup()
                                        if (vnAutoRetranslate) handleVnTap(hadVisibleOverlay = true)
                                    }
                                    else -> handleVnTap(hadVisibleOverlay = false)
                                }
                            }
                        }
                    }
                    true
                }
            }
            val touchParams = WindowManager.LayoutParams(
                region.width(), region.height(),
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                touchFlags,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = region.left
                y = region.top
                applyCutoutOverlayFlags(this)
            }
            windowManager.safeAddView(touch, touchParams, context)
            vnTouchOverlays.add(touch)
        }

        // Keep floating button above VN borders and touch overlays
        getFloatingButton()?.let { btn ->
            val p = getFloatingButtonParams() ?: return@let
            try { windowManager.removeView(btn) } catch (_: Exception) {}
            windowManager.safeAddView(btn, p, context)
        }

        if (vnRealtimeEnabled) {
            startVnRealtimeLoop()
        }
    }

    fun deactivateVnMode() {
        vnMode = false
        getTranslationRouter().vnModeActive = false
        stopVnRealtimeLoop()
        getActiveJob()?.cancel(); setActiveJob(null); setIsProcessing(false)
        vnTouchOverlays.forEach { try { windowManager.removeView(it) } catch (_: Exception) {} }; vnTouchOverlays.clear()
        vnRegionBorders.forEach { try { windowManager.removeView(it) } catch (_: Exception) {} }; vnRegionBorders.clear()
        onUpdateButtonColor(); onCleanup()
        if (detectZoneWasEnabledBeforeVnMode) {
            detectZoneWasEnabledBeforeVnMode = false
            setDetectZoneEnabled(true)
            context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit().putBoolean("detect_zone", true).apply()
            onShowDetectZoneBorder()
        }
    }

    // Zero-Flicker Realtime Loop

    private fun sampleLumaGrid(bitmap: Bitmap, cols: Int = 24, rows: Int = 12): IntArray {
        val tw = minOf(bitmap.width.coerceAtLeast(1), cols)
        val th = minOf(bitmap.height.coerceAtLeast(1), rows)
        val scaled = if (tw != bitmap.width || th != bitmap.height) {
            Bitmap.createScaledBitmap(bitmap, tw, th, true)
        } else bitmap
        val pixels = IntArray(tw * th)
        scaled.getPixels(pixels, 0, tw, 0, 0, tw, th)
        if (scaled !== bitmap && !scaled.isRecycled) scaled.recycle()
        val luma = IntArray(pixels.size)
        for (i in pixels.indices) {
            val p = pixels[i]
            luma[i] = (77 * ((p shr 16) and 0xFF) + 150 * ((p shr 8) and 0xFF) + 29 * (p and 0xFF)) ushr 8
        }
        return luma
    }

    fun startVnRealtimeLoop() {
        vnRealtimeJob?.cancel()
        val vnLastOcrTexts = mutableMapOf<Int, String>()
        val lastTranslated = mutableMapOf<Int, String>()
        val postOverlayLuma = mutableMapOf<Int, IntArray>()
        val lastIsDarks = mutableMapOf<Int, Boolean>()
        var lastRealtimeErrorMs = 0L

        vnRealtimeJob = serviceScope.launch(Dispatchers.Default) {
            while (isActive && vnMode && vnRealtimeEnabled) {
                if (getIsProcessing()) { delay(100); continue }
                val regions = withContext(Dispatchers.Main) { vnRegions.map { Rect(it) } }
                if (regions.isEmpty()) { delay(200); continue }

                val t0 = System.currentTimeMillis()
                setIsProcessing(true)
                try {
                    // 1. Sample live screen WITHOUT hiding the current overlay (zero-flicker!)
                    val probeFull = getScreenCaptureService().captureScreen()
                    val regionsToUpdate = mutableListOf<Int>()
                    try {
                        for (i in regions.indices) {
                            val crop = probeFull.safeCrop(regions[i]) ?: continue
                            val currLuma = try { sampleLumaGrid(crop) } finally { if (!crop.isRecycled) crop.recycle() }
                            if (VnLayoutHelper.hasUnderlyingSceneChanged(postOverlayLuma[i], currLuma)) {
                                regionsToUpdate.add(i)
                            }
                        }
                    } finally {
                        if (!probeFull.isRecycled) probeFull.recycle()
                    }

                    if (regionsToUpdate.isNotEmpty()) {
                        // 2. Underlying text/scene changed: hide old overlay, wait for typewriter animation
                        if (vnTranslationActive) {
                            withContext(Dispatchers.Main) { onCleanup() }
                        }
                        delay(250)
                        if (!isActive || !vnMode || !vnRealtimeEnabled) continue

                        val cleanFull = getScreenCaptureService().captureScreen()
                        val crops = try {
                            regionsToUpdate.mapNotNull { i ->
                                val crop = cleanFull.safeCrop(regions[i]) ?: return@mapNotNull null
                                lastIsDarks[i] = crop.isDark()
                                i to crop
                            }
                        } finally {
                            if (!cleanFull.isRecycled) cleanFull.recycle()
                        }

                        val lang = getOcrRouter().selectedLanguage
                        val ocrResults = coroutineScope {
                            crops.map { (i, crop) ->
                                async {
                                    try {
                                        val raw = stripForeignScript(tryVnPreprocessings(crop).trim())
                                        val norm = VnLayoutHelper.normalizeVnOcrText(raw, lang)
                                        i to norm
                                    } finally {
                                        if (!crop.isRecycled) crop.recycle()
                                    }
                                }
                            }.map { it.await() }
                        }

                        val candidateOcrTexts = vnLastOcrTexts.toMutableMap()
                        var ocrChanged = false
                        var clearedAny = false
                        for ((i, normText) in ocrResults) {
                            if (normText.isNotBlank()) {
                                candidateOcrTexts[i] = normText
                                if (normText != vnLastOcrTexts[i]) {
                                    ocrChanged = true
                                }
                            } else if (candidateOcrTexts.remove(i) != null) {
                                vnLastOcrTexts.remove(i)
                                lastTranslated.remove(i)
                                clearedAny = true
                            }
                        }

                        val activeIndices = regions.indices.filter { !candidateOcrTexts[it].isNullOrBlank() }
                        var failedIndices: Set<Int> = emptySet()
                        if (activeIndices.isNotEmpty() && ocrChanged) {
                            val textsToTranslate = activeIndices.map { candidateOcrTexts[it]!! }
                            val translated = if (isOcrOnlyMode()) {
                                textsToTranslate.map { com.mangatranslator.translate.TranslationPrompts.stripBubbleTags(it) }
                            } else {
                                getTranslationRouter().translateBatch(textsToTranslate)
                            }
                            if (!isActive || !vnMode) continue
                            failedIndices = VnLayoutHelper.commitRealtimeTranslations(
                                activeIndices = activeIndices,
                                candidateOcrTexts = candidateOcrTexts,
                                translated = translated,
                                committedOcrTexts = vnLastOcrTexts,
                                committedTranslations = lastTranslated
                            )
                            if (failedIndices.size == activeIndices.size && !isOcrOnlyMode()) {
                                val now = System.currentTimeMillis()
                                if (now - lastRealtimeErrorMs > 10_000L) {
                                    lastRealtimeErrorMs = now
                                    withContext(Dispatchers.Main) {
                                        onShowErrorCode(
                                            getTranslationRouter().lastFailureCode
                                                ?: com.mangatranslator.model.ErrorCode.TRANSLATION_FAILED.code
                                        )
                                    }
                                }
                            }
                            withContext(Dispatchers.Main) {
                                if (!vnMode) return@withContext
                                onCleanup()
                                for (rIdx in activeIndices) {
                                    val disp = lastTranslated[rIdx]
                                    if (!disp.isNullOrBlank()) {
                                        renderVnTextOverlay(regions[rIdx], disp, lastIsDarks[rIdx] ?: false)
                                    }
                                }
                                if (activeIndices.any { !lastTranslated[it].isNullOrBlank() }) {
                                    getBubbleRenderer().animateOverlaysIn()
                                }
                            }
                        } else if (activeIndices.isNotEmpty() && !ocrChanged && lastTranslated.isNotEmpty()) {
                            // Background changed (e.g. blinking icon / character animation) while dialogue text is unchanged:
                            // immediately restore existing translation so the reader never loses it!
                            withContext(Dispatchers.Main) {
                                if (!vnMode) return@withContext
                                onCleanup()
                                for (rIdx in activeIndices) {
                                    val disp = lastTranslated[rIdx]
                                    if (!disp.isNullOrBlank()) {
                                        renderVnTextOverlay(regions[rIdx], disp, lastIsDarks[rIdx] ?: false)
                                    }
                                }
                            }
                        } else if (clearedAny) {
                            withContext(Dispatchers.Main) { onCleanup() }
                        }

                        // 3. Record post-render composite signature so subsequent static ticks cause 0 flicker.
                        // Invalidate failed regions so the next tick retries translation automatically.
                        delay(110)
                        if (isActive && vnMode && vnRealtimeEnabled) {
                            val postFull = getScreenCaptureService().captureScreen()
                            try {
                                for (i in regions.indices) {
                                    if (i in failedIndices) {
                                        postOverlayLuma.remove(i)
                                        continue
                                    }
                                    val crop = postFull.safeCrop(regions[i]) ?: continue
                                    postOverlayLuma[i] = try { sampleLumaGrid(crop) } finally { if (!crop.isRecycled) crop.recycle() }
                                }
                            } finally {
                                if (!postFull.isRecycled) postFull.recycle()
                            }
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.e("MangaTranslator", "VN realtime tick failed: ${e.message}", e)
                } finally {
                    setIsProcessing(false); setActiveJob(null)
                }
                val remaining = vnRealtimeIntervalMs - (System.currentTimeMillis() - t0)
                if (remaining > 50) delay(remaining)
            }
        }
    }

    fun stopVnRealtimeLoop() { vnRealtimeJob?.cancel(); vnRealtimeJob = null }

    fun getVnTouchOverlays(): MutableList<View> = vnTouchOverlays
    fun getVnRegionBorders(): MutableList<View> = vnRegionBorders

    // Tap Handler

    fun handleVnTap(hadVisibleOverlay: Boolean = false) {
        val regions = vnRegions.map { Rect(it) }
        if (regions.isEmpty()) return
        val needFlushDelay = hadVisibleOverlay || vnTranslationActive
        onCleanup()
        setIsProcessing(true)
        val job = serviceScope.launch(Dispatchers.Default) {
            withContext(Dispatchers.Main) { onShowProcessingIndicator() }
            try {
                if (needFlushDelay) {
                    // Ensure SurfaceFlinger has removed the previous VN overlay before capturing
                    delay(80)
                } else {
                    delay(36)
                }
                val fullBitmap = getScreenCaptureService().captureScreen()
                onRevealProcessingIndicator(8, 12)
                val crops = try {
                    regions.mapIndexedNotNull { i, region ->
                        val crop = fullBitmap.safeCrop(region) ?: return@mapIndexedNotNull null
                        Triple(i, crop, crop.isDark())
                    }
                } finally {
                    if (!fullBitmap.isRecycled) fullBitmap.recycle()
                }

                val lang = getOcrRouter().selectedLanguage
                val totalVnOcr = crops.size.coerceAtLeast(1)
                val doneVnOcr = java.util.concurrent.atomic.AtomicInteger(0)
                val ocrEndPctVn = if (isOcrOnlyMode()) 92 else 52
                onUpdateProgress(12, (ocrEndPctVn - 2).coerceAtLeast(12))
                val ocrResults: List<Triple<Int, String, Boolean>> = coroutineScope {
                    crops.map { triple ->
                        async {
                            try {
                                val raw = stripForeignScript(tryVnPreprocessings(triple.second).trim())
                                val norm = VnLayoutHelper.normalizeVnOcrText(raw, lang)
                                val done = doneVnOcr.incrementAndGet()
                                onUpdateProgress(
                                    PipelineStateController.mapStageProgress(done, totalVnOcr, 12, ocrEndPctVn),
                                    ocrEndPctVn
                                )
                                Triple(triple.first, norm, triple.third)
                            } finally {
                                if (!triple.second.isRecycled) triple.second.recycle()
                            }
                        }
                    }.map { it.await() }
                }
                onUpdateProgress(ocrEndPctVn, ocrEndPctVn)

                val textsToTranslate = ocrResults.filter { it.second.isNotBlank() }.map { it.second }
                if (textsToTranslate.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        onShowErrorCode(com.mangatranslator.model.ErrorCode.OCR_EMPTY.code)
                    }
                    return@launch
                }

                val translated = if (isOcrOnlyMode()) {
                    onUpdateProgress(96, 96)
                    textsToTranslate.map { com.mangatranslator.translate.TranslationPrompts.stripBubbleTags(it) }
                } else {
                    onUpdateProgress(54, 92)
                    getTranslationRouter().translateBatch(textsToTranslate)
                }
                if (!isOcrOnlyMode() && translated.none { it.isNotBlank() }) {
                    withContext(Dispatchers.Main) {
                        onShowErrorCode(getTranslationRouter().lastFailureCode ?: com.mangatranslator.model.ErrorCode.TRANSLATION_FAILED.code)
                    }
                    return@launch
                }

                onUpdateProgress(100, 100)
                withContext(Dispatchers.Main) {
                    if (!vnMode) return@withContext
                    var transIdx = 0
                    for (triple in ocrResults) {
                        val i = triple.first; val text = triple.second; val isDark = triple.third
                        if (text.isNotBlank()) {
                            val disp = translated.getOrNull(transIdx++)
                            if (!disp.isNullOrBlank() && i in regions.indices) {
                                renderVnTextOverlay(regions[i], disp, isDark)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                android.util.Log.e("MangaTranslator", "VN tap failed: ${e.message}", e)
                withContext(Dispatchers.Main) {
                    val errCode = com.mangatranslator.model.ErrorCode.fromThrowable(e).code
                    onShowErrorCode(errCode)
                }
            } finally {
                withContext(NonCancellable + Dispatchers.Main) { onHideProcessingIndicator() }
                setIsProcessing(false); setActiveJob(null)
            }
        }
        setActiveJob(job)
    }

    // VN Text Overlay

    fun renderVnTextOverlay(rect: Rect, text: String, isDark: Boolean) {
        vnTranslationActive = true
        vnCurrentOverlayText = text
        vnCurrentOverlayDark = isDark
        getBubbleRenderer().renderVnTextOverlay(rect, text, isDark, vnTextColor, vnFontSizeOverride, vnTextAlign)
    }

    fun clearOverlayState() {
        vnTranslationActive = false
        vnCurrentOverlayText = ""
    }

    fun clearSetupView() {
        vnSetupView?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }
        vnSetupView = null
        activeSetupRegionIdx = -1
    }

    fun getVnSetupView(): View? = vnSetupView

    /** Silent cleanup used in onDestroy — no Toast, no callbacks. */
    fun forceDestroy() {
        stopVnRealtimeLoop()
        clearSetupView()
        vnTouchOverlays.forEach { try { windowManager.removeView(it) } catch (_: Exception) {} }
        vnTouchOverlays.clear()
        vnRegionBorders.forEach { try { windowManager.removeView(it) } catch (_: Exception) {} }
        vnRegionBorders.clear()
        vnMode = false
    }

    // Monochrome Dark Auto-Dodging Region Setup UI

    @SuppressLint("ClickableViewAccessibility")
    fun showVnRegionSetup(regionIndex: Int = -1, isSubcall: Boolean = false) {
        if (!isSubcall) {
            backupVnRegions.clear()
            for (rect in vnRegions) backupVnRegions.add(Rect(rect))
        }
        activeSetupRegionIdx = regionIndex

        val (physW, physH) = currentScreenSize()
        val minBoxPx = dpToPx(40)
        var l: Int; var t: Int; var r: Int; var b: Int
        if (regionIndex >= 0 && regionIndex < vnRegions.size) {
            val clamped = VnLayoutHelper.clampRectToScreen(vnRegions[regionIndex].toVnRect(), physW, physH, minBoxPx)
            l = clamped.left; t = clamped.top; r = clamped.right; b = clamped.bottom
        } else {
            val offset = vnRegions.size * dpToPx(18)
            val isLandscape = physW > physH
            val defL = if (isLandscape) (physW * 0.08f).toInt() else (physW * 0.04f).toInt()
            val defR = if (isLandscape) (physW * 0.92f).toInt() else (physW * 0.96f).toInt()
            val defT = if (isLandscape) (physH * 0.68f).toInt() else (physH * 0.72f).toInt()
            val defB = if (isLandscape) (physH * 0.94f).toInt() else (physH * 0.92f).toInt()
            val clamped = VnLayoutHelper.clampRectToScreen(
                VnLayoutHelper.VnRect(defL + offset, defT - offset, defR - offset, defB - offset),
                physW, physH, minBoxPx
            )
            l = clamped.left; t = clamped.top; r = clamped.right; b = clamped.bottom
        }

        val dimPaint = Paint().apply { color = 0x99000000.toInt() }
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = 0xFFF4F4F5.toInt()
            strokeWidth = dpToPx(2).toFloat().coerceAtLeast(4f)
            pathEffect = DashPathEffect(floatArrayOf(20f, 10f), 0f)
        }
        val inactivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = 0x998E8E98.toInt()
            strokeWidth = 3f
            pathEffect = DashPathEffect(floatArrayOf(12f, 12f), 0f)
        }
        val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF4F4F5.toInt() }
        val handleRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; color = 0xFF0C0C0E.toInt(); strokeWidth = dpToPx(2).toFloat()
        }
        val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFF4F4F5.toInt()
            textSize = dpToPx(13).toFloat()
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
            setShadowLayer(4f, 0f, 1f, 0xCC000000.toInt())
        }
        val barBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xF016161A.toInt() }
        val barBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; color = 0xFF3F3F46.toInt(); strokeWidth = dpToPx(1).toFloat()
        }
        val primaryBtnPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF4F4F5.toInt() }
        val secondaryBtnPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF222228.toInt() }
        val deleteBtnPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x26E05252.toInt() }
        val primaryTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF0C0C0E.toInt(); textSize = dpToPx(13).toFloat(); textAlign = Paint.Align.CENTER; isFakeBoldText = true
        }
        val secondaryTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFF4F4F5.toInt(); textSize = dpToPx(13).toFloat(); textAlign = Paint.Align.CENTER; isFakeBoldText = true
        }
        val deleteTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFE05252.toInt(); textSize = dpToPx(13).toFloat(); textAlign = Paint.Align.CENTER; isFakeBoldText = true
        }

        val handleR = dpToPx(11).toFloat()
        val loc = IntArray(2)
        val isDelete = regionIndex >= 0
        val btnCount = if (isDelete) 4 else 3

        data class ToolbarRects(
            val barL: Float, val barT: Float, val barR: Float, val barB: Float,
            val btns: List<android.graphics.RectF>,
            val winOffX: Int, val winOffY: Int
        )

        fun computeToolbar(view: View): ToolbarRects {
            view.getLocationOnScreen(loc)
            val offX = loc[0]; val offY = loc[1]
            val sw = view.width.toFloat().coerceAtLeast(1f)
            val sh = view.height.toFloat().coerceAtLeast(1f)
            val ins = systemBarInsets(view)
            val safeL = ins[0]; val safeT = ins[1]; val safeR = ins[2]; val safeB = ins[3]
            val margin = dpToPx(12).toFloat()
            val pad = dpToPx(6).toFloat()
            val gap = dpToPx(6).toFloat()
            val btnH = dpToPx(38).toFloat()
            val barH = btnH + pad * 2

            val availW = (sw - safeL - safeR - margin * 2).coerceAtLeast(dpToPx(220).toFloat())
            val barW = minOf(availW, dpToPx(420).toFloat())
            val barL = safeL + (sw - safeL - safeR - barW) / 2f
            val barR = barL + barW

            val activeTopV = (t - offY).toFloat()
            val activeBotV = (b - offY).toFloat()
            val barT = VnLayoutHelper.computeSetupToolbarY(sh, safeT, safeB, barH, activeTopV, activeBotV, margin)
            val barB = barT + barH

            val eachW = (barW - pad * 2 - gap * (btnCount - 1)) / btnCount
            val btns = List(btnCount) { idx ->
                val x1 = barL + pad + idx * (eachW + gap)
                android.graphics.RectF(x1, barT + pad, x1 + eachW, barT + pad + btnH)
            }
            return ToolbarRects(barL, barT, barR, barB, btns, offX, offY)
        }

        val setupView = object : View(context) {
            override fun onDraw(c: Canvas) {
                val sw = width.toFloat(); val sh = height.toFloat()
                if (sw <= 0f || sh <= 0f) return
                val tb = computeToolbar(this)
                val lv = (l - tb.winOffX).toFloat(); val tv = (t - tb.winOffY).toFloat()
                val rv = (r - tb.winOffX).toFloat(); val bv = (b - tb.winOffY).toFloat()

                // Dim outside active region
                c.drawRect(0f, 0f, sw, tv, dimPaint)
                c.drawRect(0f, bv, sw, sh, dimPaint)
                c.drawRect(0f, tv, lv, bv, dimPaint)
                c.drawRect(rv, tv, sw, bv, dimPaint)
                c.drawRect(lv, tv, rv, bv, borderPaint)

                // Inactive VN regions
                for (j in 0 until vnRegions.size) {
                    if (j != regionIndex) {
                        val o = vnRegions[j]
                        c.drawRect(
                            (o.left - tb.winOffX).toFloat(), (o.top - tb.winOffY).toFloat(),
                            (o.right - tb.winOffX).toFloat(), (o.bottom - tb.winOffY).toFloat(),
                            inactivePaint
                        )
                    }
                }

                // Corner handles
                fun drawHandle(hx: Float, hy: Float) {
                    c.drawCircle(hx, hy, handleR, handlePaint)
                    c.drawCircle(hx, hy, handleR, handleRingPaint)
                }
                drawHandle(lv, tv); drawHandle(rv, tv); drawHandle(lv, bv); drawHandle(rv, bv)

                // Hint text centered in box
                val msg = UiStrings.s("Kéo viền chỉnh cỡ · Kéo giữa di chuyển", "Drag edges to resize · Drag center to move")
                val boxW = (rv - lv).coerceAtLeast(1f)
                hintPaint.textSize = dpToPx(13).toFloat()
                val textW = hintPaint.measureText(msg)
                val padH = dpToPx(10).toFloat()
                if (textW > boxW - padH * 2 && boxW > padH * 2) {
                    hintPaint.textSize = (hintPaint.textSize * (boxW - padH * 2) / textW).coerceAtLeast(dpToPx(9).toFloat())
                }
                val fm = hintPaint.fontMetrics
                val cy = (tv + bv) / 2f - (fm.ascent + fm.descent) / 2f
                c.drawText(msg, (lv + rv) / 2f, cy, hintPaint)

                // Monochrome Dark 1-row toolbar
                val barRad = dpToPx(14).toFloat()
                val btnRad = dpToPx(9).toFloat()
                c.drawRoundRect(tb.barL, tb.barT, tb.barR, tb.barB, barRad, barRad, barBgPaint)
                c.drawRoundRect(tb.barL, tb.barT, tb.barR, tb.barB, barRad, barRad, barBorderPaint)

                val labels = if (isDelete) {
                    listOf(
                        UiStrings.s("Lưu", "Save"),
                        UiStrings.s("Thêm", "Add"),
                        UiStrings.s("Xóa", "Delete"),
                        UiStrings.s("Hủy", "Cancel")
                    )
                } else {
                    listOf(
                        UiStrings.s("Lưu", "Save"),
                        UiStrings.s("Thêm", "Add"),
                        UiStrings.s("Hủy", "Cancel")
                    )
                }
                tb.btns.forEachIndexed { idx, rectF ->
                    val bgP = when {
                        idx == 0 -> primaryBtnPaint
                        isDelete && idx == 2 -> deleteBtnPaint
                        else -> secondaryBtnPaint
                    }
                    val txtP = when {
                        idx == 0 -> primaryTextPaint
                        isDelete && idx == 2 -> deleteTextPaint
                        else -> secondaryTextPaint
                    }
                    c.drawRoundRect(rectF, btnRad, btnRad, bgP)
                    val bfm = txtP.fontMetrics
                    val ty = rectF.centerY() - (bfm.ascent + bfm.descent) / 2f
                    c.drawText(labels[idx], rectF.centerX(), ty, txtP)
                }
            }
        }

        var dragTarget = 0; var dragOffL = 0; var dragOffT = 0; var lastTapTime = 0L
        var physOffX = 0; var physOffY = 0
        setupView.setOnTouchListener { _, event ->
            val tb = computeToolbar(setupView)
            if (event.action == MotionEvent.ACTION_DOWN) {
                physOffX = tb.winOffX; physOffY = tb.winOffY
            }
            val px = (event.x + physOffX).toInt()
            val py = (event.y + physOffY).toInt()
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    val vx = event.x; val vy = event.y
                    // Check Monochrome toolbar buttons first
                    val hitBtnIdx = tb.btns.indexOfFirst { it.contains(vx, vy) }
                    if (hitBtnIdx >= 0) {
                        when {
                            hitBtnIdx == 0 -> { // Save
                                clearSetupView()
                                val newRect = Rect(l, t, r, b)
                                if (regionIndex >= 0 && regionIndex < vnRegions.size) vnRegions[regionIndex] = newRect
                                else vnRegions.add(newRect)
                                saveVnRegions()
                                activateVnMode()
                                return@setOnTouchListener true
                            }
                            hitBtnIdx == 1 -> { // Add region
                                clearSetupView()
                                val newRect = Rect(l, t, r, b)
                                if (regionIndex >= 0 && regionIndex < vnRegions.size) vnRegions[regionIndex] = newRect
                                else vnRegions.add(newRect)
                                val nw = (physW * 0.55f).toInt().coerceAtLeast(minBoxPx)
                                val nh = (physH * 0.18f).toInt().coerceAtLeast(minBoxPx)
                                val nx = (physW - nw) / 2
                                val ny = (physH - nh) / 2
                                vnRegions.add(Rect(nx, ny, nx + nw, ny + nh))
                                showVnRegionSetup(vnRegions.size - 1, true)
                                return@setOnTouchListener true
                            }
                            isDelete && hitBtnIdx == 2 -> { // Delete region
                                clearSetupView()
                                if (regionIndex in vnRegions.indices) vnRegions.removeAt(regionIndex)
                                saveVnRegions()
                                showVnRegionSetup(if (vnRegions.isNotEmpty()) 0 else -1, true)
                                return@setOnTouchListener true
                            }
                            else -> { // Cancel
                                clearSetupView()
                                vnRegions.clear()
                                for (rect in backupVnRegions) vnRegions.add(Rect(rect))
                                if (vnRegions.isEmpty()) deactivateVnMode() else activateVnMode()
                                return@setOnTouchListener true
                            }
                        }
                    }

                    val maxHitX = (r - l) / 3f; val maxHitY = (b - t) / 3f
                    val cHitX = dpToPx(44).toFloat().coerceAtMost(maxHitX)
                    val cHitY = dpToPx(44).toFloat().coerceAtMost(maxHitY)
                    val eHitX = dpToPx(36).toFloat().coerceAtMost(maxHitX)
                    val eHitY = dpToPx(36).toFloat().coerceAtMost(maxHitY)
                    val mhxP = (l + r) / 2; val mhyP = (t + b) / 2
                    dragTarget = when {
                        abs(px - l) < cHitX && abs(py - t) < cHitY -> 1
                        abs(px - r) < cHitX && abs(py - t) < cHitY -> 2
                        abs(px - l) < cHitX && abs(py - b) < cHitY -> 3
                        abs(px - r) < cHitX && abs(py - b) < cHitY -> 4
                        abs(px - mhxP) < (r - l) / 2f && abs(py - t) < eHitY -> 6
                        abs(px - mhxP) < (r - l) / 2f && abs(py - b) < eHitY -> 7
                        abs(px - l) < eHitX && abs(py - mhyP) < (b - t) / 2f -> 8
                        abs(px - r) < eHitX && abs(py - mhyP) < (b - t) / 2f -> 9
                        px in l..r && py in t..b -> 5
                        else -> 0
                    }
                    if (dragTarget == 0) {
                        for (j in 0 until vnRegions.size) {
                            if (j != regionIndex) {
                                val oRect = vnRegions[j]
                                if (px in oRect.left..oRect.right && py in oRect.top..oRect.bottom) {
                                    clearSetupView()
                                    val newRect = Rect(l, t, r, b)
                                    if (regionIndex >= 0 && regionIndex < vnRegions.size) vnRegions[regionIndex] = newRect
                                    else vnRegions.add(newRect)
                                    showVnRegionSetup(j, true)
                                    return@setOnTouchListener true
                                }
                            }
                        }
                    }
                    if (dragTarget == 5) {
                        dragOffL = px - l; dragOffT = py - t
                        val now = System.currentTimeMillis()
                        if (now - lastTapTime < 450L) {
                            l = 0; r = physW; setupView.invalidate(); lastTapTime = 0L; dragTarget = 0
                        } else lastTapTime = now
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val oldL = l; val oldR = r; val oldT = t; val oldB = b
                    val cx = px.coerceIn(0, physW)
                    val cy = py.coerceIn(0, physH)
                    when (dragTarget) {
                        1 -> { l = cx.coerceAtMost(r - minBoxPx); t = cy.coerceAtMost(b - minBoxPx) }
                        2 -> { r = cx.coerceAtLeast(l + minBoxPx); t = cy.coerceAtMost(b - minBoxPx) }
                        3 -> { l = cx.coerceAtMost(r - minBoxPx); b = cy.coerceAtLeast(t + minBoxPx) }
                        4 -> { r = cx.coerceAtLeast(l + minBoxPx); b = cy.coerceAtLeast(t + minBoxPx) }
                        6 -> { t = cy.coerceAtMost(b - minBoxPx) }
                        7 -> { b = cy.coerceAtLeast(t + minBoxPx) }
                        8 -> { l = cx.coerceAtMost(r - minBoxPx) }
                        9 -> { r = cx.coerceAtLeast(l + minBoxPx) }
                        5 -> {
                            val bw = r - l; val bh = b - t
                            l = (px - dragOffL).coerceIn(0, (physW - bw).coerceAtLeast(0))
                            t = (py - dragOffT).coerceIn(0, (physH - bh).coerceAtLeast(0))
                            r = l + bw; b = t + bh
                        }
                    }
                    if (l != oldL || r != oldR || t != oldT || b != oldB) lastTapTime = 0L
                    if (dragTarget != 0) setupView.invalidate()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { dragTarget = 0; true }
                else -> false
            }
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0; y = 0
            applyCutoutOverlayFlags(this)
        }
        vnSetupView?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }
        if (windowManager.safeAddView(setupView, params, context)) vnSetupView = setupView
    }

    // Text Helpers

    private fun stripForeignScript(text: String): String {
        val lang = getOcrRouter().selectedLanguage
        return when (lang) {
            SourceLanguage.ENGLISH,
            SourceLanguage.CHINESE,
            SourceLanguage.KOREAN ->
                com.mangatranslator.ocr.PaddleOcrUtils.filterByLanguage(text, lang)
            SourceLanguage.JAPANESE -> text
                .lines().filter { line ->
                    line.any { c ->
                        c.code in 0x3040..0x9FFF ||
                            c.code in 0xF900..0xFAFF ||
                            c.code in 0xFF65..0xFF9F
                    } || line.isBlank()
                }
                .joinToString("\n").trim()
        }
    }

    private suspend fun tryVnPreprocessings(crop: Bitmap): String {
        return OcrPreprocessorDelegate.tryVnPreprocessings(crop)
    }
}

/** Thin bridge for tryVnPreprocessings — set by OverlayService after OcrPreprocessor is initialized. */
object OcrPreprocessorDelegate {
    var delegate: (suspend (Bitmap) -> String)? = null
    suspend fun tryVnPreprocessings(crop: Bitmap): String = delegate?.invoke(crop) ?: ""
}
