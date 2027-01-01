package com.mangatranslator.service

import android.content.Context
import com.mangatranslator.model.ErrorCode

import android.graphics.Bitmap

import android.graphics.Rect

import com.mangatranslator.ocr.SourceLanguage

import kotlinx.coroutines.Dispatchers

import kotlinx.coroutines.launch

import com.mangatranslator.bubble.BubbleInfo
import com.mangatranslator.bubble.BubbleType
import com.mangatranslator.bubble.DetectedBubble
import com.mangatranslator.inpaint.BubbleInpaintPipeline
import com.mangatranslator.inpaint.BubbleInpaintResult
import com.mangatranslator.translate.TranslationPrompts
import com.mangatranslator.util.toGrayscale
import kotlinx.coroutines.CoroutineScope

import kotlinx.coroutines.async

import kotlinx.coroutines.withContext

import android.util.Log

import android.view.Gravity

import android.view.WindowManager

import kotlinx.coroutines.awaitAll

import android.widget.Toast
import com.mangatranslator.util.TextValidator
import com.mangatranslator.util.UiStrings
import com.mangatranslator.util.safeAddView
import com.mangatranslator.util.safeCrop
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.withPermit

/**
 * TranslationPipelineController — manages the full OCR+translate pipeline.
 */
internal class TranslationPipelineController(
    internal val service: OverlayService
) {

    private fun runBubbleInpaint(
        src: Bitmap,
        results: List<OcrResult>,
        useHayaiForComplex: Boolean,
        dilatePx: Int
    ): List<com.mangatranslator.inpaint.BubbleInpaintResult> {
        val inputs = results.map { r ->
            com.mangatranslator.inpaint.BubbleInpaintInput(r.rect, r.bubbleType, r.maskBitmap)
        }
        return service.bubbleInpaintPipeline.processBubbles(
            src,
            inputs,
            useHayaiForComplex = useHayaiForComplex,
            dilatePx = dilatePx
        )
    }

    private fun isValidNonBubbleText(text: String, isChinese: Boolean): Boolean {
        val trimmed = text.trim()
        if (!TextValidator.isValid(trimmed)) return false
        return if (isChinese) trimmed.length >= 2 else trimmed.split(Regex("\\s+")).size > 2
    }

    private fun getBubbleLabel(
        type: BubbleType,
        text: String = "",
        bubbleDistinction: Boolean = service.translationRouter.bubbleDistinctionEnabled
    ): String = TranslationPrompts.formatBubbleLabel(
        bubbleType = type,
        text = text,
        relationship = service.translationRouter.characterRelationship,
        innerPronouns = service.translationRouter.innerThoughtPronouns,
        bubbleDistinction = bubbleDistinction
    )

    private fun formatBubbleInput(
        type: BubbleType,
        rawText: String,
        bubbleDistinction: Boolean = service.translationRouter.bubbleDistinctionEnabled
    ): String {
        val cleaned = service.cleanForTranslation(rawText)
        val label = getBubbleLabel(type, rawText, bubbleDistinction)
        return if (label.isNotEmpty()) "$label $cleaned" else cleaned
    }

    private data class ZoneCrop(val top: Int, val bottom: Int, val bitmap: Bitmap)

    private data class PipelineSnapshot(
        val finalSweep: Boolean,
        val bubbleDistinction: Boolean,
        val grayscale: Boolean,
        val inpaint: Boolean,
        val inpaintDilatePx: Int,
        val nightFilterFix: Boolean,
        val ocrOnly: Boolean
    )

    private data class PipelineTimings(
        val startTotalMs: Long,
        var captureMs: Long = 0L,
        var detectMs: Long = 0L,
        var ocrMs: Long = 0L
    )

    private data class DebugOverlayState(
        var panelBoxes: List<Rect> = emptyList(),
        var bubbleBoxes: List<BubbleInfo> = emptyList(),
        var textBoxes: List<Rect> = emptyList()
    )

    private class PipelineResources {
        var fullBitmap: Bitmap? = null
        var zoneBitmap: Bitmap? = null
        var inpaintBitmap: Bitmap? = null
        var inpaintDeferred: Deferred<List<BubbleInpaintResult>>? = null
        var producedPatches: List<Bitmap?>? = null
    }

    fun startPipeline() = with(service) {
        activeJob?.cancel()
        activeJob = null
        isProcessing = true

        activeJob = serviceScope.launch(Dispatchers.Default) {
            val thisJob = coroutineContext[kotlinx.coroutines.Job]
            val snap = PipelineSnapshot(
                finalSweep = service.finalSweepEnabled,
                bubbleDistinction = translationRouter.bubbleDistinctionEnabled,
                grayscale = service.preprocessGrayscale,
                inpaint = service.inpaintEnabled,
                inpaintDilatePx = if (service.inpaintEnabled) service.inpaintDilatePx else BubbleInpaintPipeline.DEFAULT_DILATE_PX,
                nightFilterFix = service.nightFilterFixEnabled,
                ocrOnly = service.ocrOnlyMode
            )

            withContext(Dispatchers.Main) { showProcessingIndicator(deferVisual = true) }
            // Cho SurfaceFlinger kịp xóa nút nổi & overlay cũ trước khi captureScreen()
            kotlinx.coroutines.delay(36)

            val res = PipelineResources()
            try {
                val timings = PipelineTimings(startTotalMs = System.currentTimeMillis())

                val tCapture0 = System.currentTimeMillis()
                val capturedBitmap = screenCaptureService.captureScreen()
                res.fullBitmap = capturedBitmap
                timings.captureMs = System.currentTimeMillis() - tCapture0
                revealProcessingIndicator(5, ceiling = 8)

                val frameHash = calculateAHash(capturedBitmap)
                val cached = cachedLayouts
                if (useCache && cached != null && hammingDistance(frameHash, cachedFrameHash) <= 4) {
                    capturedBitmap.recycle()
                    showCachedOverlays(cached)
                    return@launch
                }

                clearCachedMasks()
                cachedFrameHash = frameHash
                cachedLayouts = null

                val inpaintBitmap = if (snap.nightFilterFix) {
                    val tNf0 = System.currentTimeMillis()
                    val compensated = com.mangatranslator.inpaint.NightFilterCompensator.compensateIfNeeded(capturedBitmap)
                    if (compensated !== capturedBitmap) {
                        Log.d("MangaTranslator", "NightFilter compensated (inpaint only): ${System.currentTimeMillis() - tNf0}ms")
                    }
                    compensated
                } else {
                    capturedBitmap
                }
                res.inpaintBitmap = inpaintBitmap

                val fullBitmap = if (snap.grayscale) {
                    val tGray0 = System.currentTimeMillis()
                    val gray = try {
                        capturedBitmap.toGrayscale()
                    } finally {
                        if (capturedBitmap !== inpaintBitmap && !capturedBitmap.isRecycled) capturedBitmap.recycle()
                    }
                    res.fullBitmap = gray
                    Log.d("MangaTranslator", "Grayscale preprocess: ${System.currentTimeMillis() - tGray0}ms")
                    gray
                } else {
                    res.fullBitmap = capturedBitmap
                    capturedBitmap
                }

                if (ocrRouter.selectedLanguage == SourceLanguage.ENGLISH ||
                    ocrRouter.selectedLanguage == SourceLanguage.CHINESE ||
                    ocrRouter.selectedLanguage == SourceLanguage.KOREAN
                ) {
                    runEnCnPipeline(this@launch, fullBitmap, inpaintBitmap, snap, timings, res)
                } else {
                    runJpPipeline(this@launch, fullBitmap, inpaintBitmap, snap, timings, res)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e("MangaTranslator", "Pipeline failed: ${e.message}", e)
                withContext(Dispatchers.Main) {
                    service.showErrorCode(ErrorCode.fromThrowable(e).code)
                }
            } finally {
                withContext(NonCancellable) {
                    res.inpaintDeferred?.let { def ->
                        if (def.isCompleted && !def.isCancelled && res.producedPatches == null) {
                            res.producedPatches = runCatching { def.await().map { it.patch } }.getOrNull()
                        } else {
                            def.cancelAndJoin()
                        }
                    }
                }
                res.inpaintBitmap?.let { if (it !== res.fullBitmap && !it.isRecycled) it.recycle() }
                res.fullBitmap?.let { if (!it.isRecycled) it.recycle() }
                res.zoneBitmap?.let { if (it !== res.fullBitmap && it !== res.inpaintBitmap && !it.isRecycled) it.recycle() }

                withContext(NonCancellable + Dispatchers.Main) {
                    res.producedPatches?.forEach { p ->
                        if (p != null && !p.isRecycled && !activeMaskBitmaps.contains(p) && !cachedMaskBitmaps.contains(p)) {
                            p.recycle()
                        }
                    }
                    hideProcessingIndicator()
                }
                if (activeJob === thisJob) {
                    isProcessing = false
                    activeJob = null
                }
            }
        }
    }

    private suspend fun showCachedOverlays(cached: List<OverlayLayout>) = with(service) {
        withContext(Dispatchers.Main) {
            hideProcessingIndicator()
            activeOverlays.forEach { try { windowManager.removeView(it) } catch (_: Exception) {} }
            activeOverlays.clear()
            val cacheLayers = bubbleOverlayRenderer.createLayerContainer()
            val cacheLp = bubbleOverlayRenderer.createFullScreenOverlayLayoutParams()
            cached.forEach { renderBubbleOverlayAt(it, containerOffsetY = 0, layerContainer = cacheLayers) }
            windowManager.safeAddView(cacheLayers.root, cacheLp, service)
            activeOverlays.add(cacheLayers.root)
            showDismissLayer()
        }
    }

    private fun cropDetectZone(fullBitmap: Bitmap, label: String): ZoneCrop = with(service) {
        if (!detectZoneEnabled) {
            return ZoneCrop(0, fullBitmap.height, fullBitmap)
        }
        if (fullBitmap.isRecycled || fullBitmap.width <= 0 || fullBitmap.height <= 0) {
            return ZoneCrop(0, 0, fullBitmap)
        }
        val dzPrefs = service.getSharedPreferences(OverlayService.PREFS_NAME, Context.MODE_PRIVATE)
        val (zt, zb) = ScanZoneUtils.computeCropBounds(
            bitmapH = fullBitmap.height,
            topRatio = detectZoneTopRatio,
            botRatio = detectZoneBottomRatio,
            savedTopPx = dzPrefs.getInt("detect_zone_top_px", 0),
            savedBotPx = dzPrefs.getInt("detect_zone_bot_px", fullBitmap.height),
            savedRefH = dzPrefs.getInt("detect_zone_ref_h", 0),
            savedVer = dzPrefs.getInt("detect_zone_ver", 4)
        )
        Log.d("ScanZoneDebug", "$label: bmpH=${fullBitmap.height} => zoneTop=$zt zoneBot=$zb")
        val cropped = fullBitmap.safeCrop(Rect(0, zt, fullBitmap.width, zb)) ?: fullBitmap
        return ZoneCrop(zt, zb, cropped)
    }

    private suspend fun runEnCnPipeline(
        pipelineScope: CoroutineScope,
        fullBitmap: Bitmap,
        inpaintBitmap: Bitmap,
        snap: PipelineSnapshot,
        timings: PipelineTimings,
        res: PipelineResources
    ) = with(service) {
        val isChinese = ocrRouter.selectedLanguage == SourceLanguage.CHINESE
        val isKorean = ocrRouter.selectedLanguage == SourceLanguage.KOREAN
        val zone = cropDetectZone(fullBitmap, "EN/CN")
        val zoneTop = zone.top
        val zoneBot = zone.bottom
        val zoneBitmap = zone.bitmap
        res.zoneBitmap = zoneBitmap

        val tDetect0 = System.currentTimeMillis()
        val detectEndPctEn = if (snap.ocrOnly) 25 else 18
        updatePipelineProgress(8, ceiling = detectEndPctEn)

        val visionResult = mangaVisionDetector.detectBubblesFirst(
            zoneBitmap,
            scope = pipelineScope,
            returnDebugBitmap = snap.ocrOnly,
            enableBubble = service.overlayNotifManager.bubbleEnabled,
            enablePanel = service.overlayNotifManager.panelEnabled
        )
        timings.detectMs = System.currentTimeMillis() - tDetect0
        updatePipelineProgress(detectEndPctEn)

        Log.d("DetectDebug", "=== Bubble-ready: ${timings.detectMs}ms ===")
        Log.d("DetectDebug", "  Bubbles: ${visionResult.bubbleBoxes.size}")
        for (i in visionResult.bubbleBoxes.indices) {
            val b = visionResult.bubbleBoxes[i]
            Log.d("DetectDebug", "    B[$i] ${b.bubbleType} [${b.rect.left},${b.rect.top}-${b.rect.right},${b.rect.bottom}] ${b.rect.width()}x${b.rect.height()}")
        }
        for ((k, v) in visionResult.stats) {
            Log.d("DetectDebug", "  $k: ${v}ms")
        }

        fun Rect.inZone() = !detectZoneEnabled || ScanZoneUtils.isBoxInZone(top, bottom, zoneTop, zoneBot)
        val debug = DebugOverlayState(
            bubbleBoxes = visionResult.bubbleBoxes.mapNotNull { info ->
                val r = if (zoneTop > 0) Rect(info.rect.left, info.rect.top + zoneTop, info.rect.right, info.rect.bottom + zoneTop) else info.rect
                if (r.inZone()) BubbleInfo(r, info.bubbleType, info.maskBitmap) else null
            }
        )

        val screenW = fullBitmap.width
        val bubbles = visionResult.bubbleBoxes.mapNotNull { info ->
            val adjustedRect = if (zoneTop > 0) {
                Rect(info.rect.left, info.rect.top + zoneTop, info.rect.right, info.rect.bottom + zoneTop)
            } else info.rect
            if (!adjustedRect.inZone()) return@mapNotNull null
            val crop = fullBitmap.safeCrop(adjustedRect) ?: return@mapNotNull null
            DetectedBubble(adjustedRect, crop, info.bubbleType, info.maskBitmap)
        }

        val (filteredBubbles, removeIndices) = com.mangatranslator.bubble.NestedBubbleFilter.filterDetectedBubbles(bubbles)
        bubbles.forEachIndexed { idx, b ->
            if (idx in removeIndices) {
                if (!b.croppedBitmap.isRecycled) b.croppedBitmap.recycle()
                b.maskBitmap?.let { if (!it.isRecycled) it.recycle() }
            }
        }
        Log.d("MangaTranslator", "Bubbles: ${bubbles.size} -> ${filteredBubbles.size} after nested filter")

        val borderGroupsEn = com.mangatranslator.bubble.BubbleBorderMergeHelper.fromRects(
            rects = filteredBubbles.map { it.rect },
            types = filteredBubbles.map { it.bubbleType },
            darkFlags = List(filteredBubbles.size) { false },
            bitmap = fullBitmap
        )

        val tOcr0En = System.currentTimeMillis()
        val totalEnOcr = filteredBubbles.size.coerceAtLeast(1)
        val ocrEndPctEn = if (snap.ocrOnly) 92 else if (snap.finalSweep) 46 else 52
        val doneEnOcr = java.util.concurrent.atomic.AtomicInteger(0)
        updatePipelineProgress(detectEndPctEn, ceiling = (ocrEndPctEn - 2).coerceAtLeast(detectEndPctEn))
        val bubbleResults = coroutineScope {
            filteredBubbles.mapIndexed { idx, bubble ->
                async(Dispatchers.Default) {
                    try {
                        val text = tryAllPreprocessings(bubble.croppedBitmap)
                        val done = doneEnOcr.incrementAndGet()
                        updatePipelineProgress(
                            PipelineStateController.mapStageProgress(done, totalEnOcr, detectEndPctEn, ocrEndPctEn),
                            ceiling = (ocrEndPctEn - 1).coerceAtLeast(detectEndPctEn)
                        )
                        OcrResult(
                            bubble.rect,
                            text,
                            bubbleType = bubble.bubbleType,
                            maskBitmap = bubble.maskBitmap,
                            borderGroupId = borderGroupsEn[idx]
                        )
                    } finally {
                        if (!bubble.croppedBitmap.isRecycled) bubble.croppedBitmap.recycle()
                    }
                }
            }.awaitAll()
        }
        updatePipelineProgress(ocrEndPctEn)
        timings.ocrMs = System.currentTimeMillis() - tOcr0En

        val allResultsEn = if (snap.finalSweep && !snap.ocrOnly && !zoneBitmap.isRecycled) {
            updatePipelineProgress(ocrEndPctEn, ceiling = 52)
            val allDetectedRects = bubbleResults.map { Rect(it.rect.left, it.rect.top - zoneTop, it.rect.right, it.rect.bottom - zoneTop) }
            val sweepBlocks = finalSweep(zoneBitmap, allDetectedRects, isJapanese = false)
            val sweepResults = sweepBlocks
                .map { (rect, text) -> Rect(rect.left, rect.top + zoneTop, rect.right, rect.bottom + zoneTop) to text }
                .filter { (rect, _) -> rect.inZone() }
                .filter { (_, text) -> isValidNonBubbleText(text, isChinese) }
                .map { (rect, text) -> OcrResult(rect, text, bubbleType = classifyOutsideRect(rect, screenW)) }
            Log.d("MangaTranslator", "FinalSweep EN: added ${sweepResults.size} extra results")
            bubbleResults + sweepResults
        } else {
            bubbleResults
        }

        if (zoneBitmap !== fullBitmap && zoneBitmap !== inpaintBitmap && !zoneBitmap.isRecycled) zoneBitmap.recycle()
        if (fullBitmap !== inpaintBitmap && !fullBitmap.isRecycled) fullBitmap.recycle()
        visionResult.debugBitmap?.let { if (!it.isRecycled) it.recycle() }

        val tPanelWait0 = System.currentTimeMillis()
        val rawPanelsEn = visionResult.panelsDeferred.await()
        val msPanelWaitEn = System.currentTimeMillis() - tPanelWait0
        debug.panelBoxes = rawPanelsEn.map { p ->
            if (zoneTop > 0) Rect(p.left, p.top + zoneTop, p.right, p.bottom + zoneTop) else p
        }.filter { it.inZone() }
        Log.d("MangaTranslator", "EN Panel-await: ${msPanelWaitEn}ms (panels=${debug.panelBoxes.size})")

        val prefOrderMode = com.mangatranslator.browser.BrowserStorage.getReadingOrderMode(
            service.getSharedPreferences(OverlayService.PREFS_NAME, Context.MODE_PRIVATE)
        )
        val useWebtoonOrder = (prefOrderMode == com.mangatranslator.browser.BrowserStorage.MODE_WEBTOON) ||
            (isKorean && !com.mangatranslator.browser.BrowserStorage.hasExplicitReadingOrderMode(
                service.getSharedPreferences(OverlayService.PREFS_NAME, Context.MODE_PRIVATE)
            ))
        val ocrResults = DetectionSortUtils.sortReadingOrder(
            results = allResultsEn,
            panelBoxes = debug.panelBoxes,
            comicMode = !useWebtoonOrder && (comicMode || prefOrderMode == com.mangatranslator.browser.BrowserStorage.MODE_COMIC),
            webtoonMode = useWebtoonOrder
        )
        if (ocrResults.isEmpty()) {
            withContext(Dispatchers.Main) { service.showErrorCode(ErrorCode.OCR_EMPTY.code) }
            return
        }
        val validResults = ocrResults.filter { TextValidator.isValid(it.text) }
        if (validResults.isEmpty()) {
            withContext(Dispatchers.Main) { service.showErrorCode(ErrorCode.TEXT_INVALID.code) }
            return
        }

        if (snap.ocrOnly) {
            renderOcrTestOverlay(validResults, inpaintBitmap, snap, timings, debug, res, includeCaptureInMsg = true)
            return
        }
        translateAndRenderEnCn(validResults, inpaintBitmap, snap, res)
    }

    private suspend fun runJpPipeline(
        pipelineScope: CoroutineScope,
        fullBitmap: Bitmap,
        inpaintBitmap: Bitmap,
        snap: PipelineSnapshot,
        timings: PipelineTimings,
        res: PipelineResources
    ) = with(service) {
        val zone = cropDetectZone(fullBitmap, "JP")
        val zoneTop = zone.top
        val zoneBot = zone.bottom
        val zoneBitmap = zone.bitmap
        res.zoneBitmap = zoneBitmap

        val tDetect0 = System.currentTimeMillis()
        val detectEndPctJp = if (snap.ocrOnly) 25 else 18
        updatePipelineProgress(8, ceiling = detectEndPctJp)

        val visionResult = mangaVisionDetector.detectBubblesFirst(
            zoneBitmap,
            scope = pipelineScope,
            returnDebugBitmap = snap.ocrOnly,
            enableBubble = service.overlayNotifManager.bubbleEnabled,
            enablePanel = service.overlayNotifManager.panelEnabled
        )
        timings.detectMs = System.currentTimeMillis() - tDetect0
        updatePipelineProgress(detectEndPctJp)

        if (zoneBitmap !== fullBitmap && !snap.finalSweep) zoneBitmap.recycle()
        fun Rect.inZone() = !detectZoneEnabled || ScanZoneUtils.isBoxInZone(top, bottom, zoneTop, zoneBot)
        val screenW = fullBitmap.width

        val rawBubbles = visionResult.bubbleBoxes.mapNotNull { info ->
            val adjustedRect = if (zoneTop > 0) {
                Rect(info.rect.left, info.rect.top + zoneTop, info.rect.right, info.rect.bottom + zoneTop)
            } else info.rect
            if (!adjustedRect.inZone()) return@mapNotNull null
            val crop = fullBitmap.safeCrop(adjustedRect) ?: return@mapNotNull null
            DetectedBubble(adjustedRect, crop, info.bubbleType, info.maskBitmap)
        }

        val (bubbles, removedJpIndices) = com.mangatranslator.bubble.NestedBubbleFilter.filterDetectedBubbles(rawBubbles)
        rawBubbles.forEachIndexed { idx, b ->
            if (idx in removedJpIndices) {
                if (!b.croppedBitmap.isRecycled) b.croppedBitmap.recycle()
                b.maskBitmap?.let { if (!it.isRecycled) it.recycle() }
            }
        }
        Log.d("MangaTranslator", "JP Bubbles: ${rawBubbles.size} -> ${bubbles.size} after nested filter")

        val debug = DebugOverlayState(
            bubbleBoxes = bubbles.map { b -> BubbleInfo(b.rect, b.bubbleType, b.maskBitmap) }
        )

        val tOcr0 = System.currentTimeMillis()
        val allCrops = ArrayList<Bitmap>(bubbles.size)
        bubbles.forEach { allCrops.add(it.croppedBitmap) }

        val ocrEndPctJp = if (snap.ocrOnly) 92 else if (snap.finalSweep) 46 else 52
        updatePipelineProgress(detectEndPctJp, ceiling = (ocrEndPctJp - 2).coerceAtLeast(detectEndPctJp))
        val allTexts = try {
            val onOcrProgress: (Int, Int) -> Unit = { done, total ->
                updatePipelineProgress(
                    PipelineStateController.mapStageProgress(done, total, detectEndPctJp, ocrEndPctJp),
                    ceiling = (ocrEndPctJp - 1).coerceAtLeast(detectEndPctJp)
                )
            }
            if (ocrRouter.backend == com.mangatranslator.ocr.OcrBackend.CHARSPOT) {
                charspotOcrEngine.recognizeBatch(allCrops, onProgress = onOcrProgress)
            } else {
                hayaiOcrEngine.recognizeBatch(allCrops, maxNewTokens = 64, onProgress = onOcrProgress)
            }
        } finally {
            bubbles.forEach { if (!it.croppedBitmap.isRecycled) it.croppedBitmap.recycle() }
        }
        updatePipelineProgress(ocrEndPctJp)

        // Tính nhóm gộp viền trên ảnh gốc (trước khi recycle fullBitmap)
        val borderGroupsJp = com.mangatranslator.bubble.BubbleBorderMergeHelper.fromRects(
            rects = bubbles.map { it.rect },
            types = bubbles.map { it.bubbleType },
            darkFlags = List(bubbles.size) { false },
            bitmap = fullBitmap
        )

        val bubbleResults = bubbles.indices.map { i ->
            val bubble = bubbles[i]
            OcrResult(
                bubble.rect,
                postProcessJpOcr(allTexts.getOrElse(i) { "" }),
                false,
                bubble.bubbleType,
                bubble.maskBitmap,
                borderGroupId = borderGroupsJp[i]
            )
        }
        timings.ocrMs = System.currentTimeMillis() - tOcr0

        if (snap.finalSweep && !snap.ocrOnly) {
            if (zoneBitmap !== fullBitmap && fullBitmap !== inpaintBitmap && !fullBitmap.isRecycled) fullBitmap.recycle()
        } else {
            if (fullBitmap !== inpaintBitmap && !fullBitmap.isRecycled) fullBitmap.recycle()
            if (zoneBitmap !== fullBitmap && zoneBitmap !== inpaintBitmap && !zoneBitmap.isRecycled) zoneBitmap.recycle()
        }

        if (bubbleResults.isEmpty() && !snap.ocrOnly) {
            visionResult.panelsDeferred.cancel()
            if (zoneBitmap !== fullBitmap && !zoneBitmap.isRecycled) zoneBitmap.recycle()
            if (!fullBitmap.isRecycled) fullBitmap.recycle()
            service.showErrorCode(ErrorCode.NO_DETECTION.code)
            return
        }
        if (snap.ocrOnly && bubbleResults.isEmpty()) {
            visionResult.panelsDeferred.cancel()
            showNoDetectionDebugOverlay(visionResult.debugBitmap)
            return
        }

        val allResults = if (snap.finalSweep && !snap.ocrOnly && !zoneBitmap.isRecycled) {
            updatePipelineProgress(ocrEndPctJp, ceiling = 52)
            val allDetectedRects = bubbleResults.map { Rect(it.rect.left, it.rect.top - zoneTop, it.rect.right, it.rect.bottom - zoneTop) }
            val sweepBlocks = finalSweep(zoneBitmap, allDetectedRects, isJapanese = true)
            val sweepResults = sweepBlocks
                .map { (rect, text) -> Rect(rect.left, rect.top + zoneTop, rect.right, rect.bottom + zoneTop) to text }
                .filter { (rect, _) -> rect.inZone() }
                .filter { (_, text) -> TextValidator.isValidForJapanese(text) }
                .map { (rect, text) -> OcrResult(rect, text, bubbleType = classifyOutsideRect(rect, screenW)) }
            Log.d("MangaTranslator", "FinalSweep JP: added ${sweepResults.size} extra results")
            bubbleResults + sweepResults
        } else {
            bubbleResults
        }
        if (zoneBitmap !== fullBitmap && zoneBitmap !== inpaintBitmap && !zoneBitmap.isRecycled) zoneBitmap.recycle()
        if (fullBitmap !== inpaintBitmap && !fullBitmap.isRecycled) fullBitmap.recycle()

        val tPanelWait0 = System.currentTimeMillis()
        val rawPanelsJp = visionResult.panelsDeferred.await()
        val msPanelWaitJp = System.currentTimeMillis() - tPanelWait0
        debug.panelBoxes = rawPanelsJp.map { p ->
            if (zoneTop > 0) Rect(p.left, p.top + zoneTop, p.right, p.bottom + zoneTop) else p
        }.filter { it.inZone() }
        Log.d("MangaTranslator", "JP Panel-await: ${msPanelWaitJp}ms (panels=${debug.panelBoxes.size})")

        val jpOrderPrefs = service.getSharedPreferences(OverlayService.PREFS_NAME, Context.MODE_PRIVATE)
        val jpOrderMode = com.mangatranslator.browser.BrowserStorage.getReadingOrderMode(jpOrderPrefs)
        val jpOcrResults = DetectionSortUtils.sortReadingOrder(
            results = allResults,
            panelBoxes = debug.panelBoxes,
            comicMode = comicMode || jpOrderMode == com.mangatranslator.browser.BrowserStorage.MODE_COMIC,
            webtoonMode = jpOrderMode == com.mangatranslator.browser.BrowserStorage.MODE_WEBTOON
        )
        val jpValid = jpOcrResults.filter { r ->
            val ok = TextValidator.isValidForJapanese(r.text)
            if (!ok) Log.d("MangaTranslator", "JP TextValidator dropped: '${r.text}' rect=${r.rect}")
            ok
        }
        if (jpValid.isEmpty()) {
            if (!snap.ocrOnly) {
                withContext(Dispatchers.Main) {
                    service.showErrorCode(if (jpOcrResults.isEmpty()) ErrorCode.OCR_EMPTY.code else ErrorCode.TEXT_INVALID.code)
                }
                return
            }
            Log.d("MangaTranslator", "ocrOnlyMode: JP empty, will show empty result overlay")
        }

        if (snap.ocrOnly) {
            visionResult.debugBitmap?.let { if (!it.isRecycled) it.recycle() }
            renderOcrTestOverlay(jpValid, inpaintBitmap, snap, timings, debug, res, includeCaptureInMsg = false)
            return
        }
        translateAndRenderJp(jpValid, inpaintBitmap, snap, timings, res)
    }

    private suspend fun showNoDetectionDebugOverlay(debugBitmap: Bitmap?) = with(service) {
        withContext(Dispatchers.Main) {
            debugBitmap?.let { dbg ->
                val iv = android.widget.ImageView(service).apply {
                    setImageBitmap(dbg)
                    scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                    setBackgroundColor(android.graphics.Color.argb(220, 0, 0, 0))
                }
                val lp = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    android.graphics.PixelFormat.TRANSLUCENT
                ).apply { gravity = Gravity.TOP or Gravity.START }
                windowManager.safeAddView(iv, lp, service)
                activeOverlays.add(iv)
            }
            service.showErrorCode(ErrorCode.NO_DETECTION.code)
            showDismissLayer()
        }
    }

    private suspend fun renderOcrTestOverlay(
        validResults: List<OcrResult>,
        inpaintBitmap: Bitmap,
        snap: PipelineSnapshot,
        timings: PipelineTimings,
        debug: DebugOverlayState,
        res: PipelineResources,
        includeCaptureInMsg: Boolean
    ) = with(service) {
        updatePipelineProgress(90, ceiling = 96)
        val tInp0 = System.currentTimeMillis()
        val ocrCleanRes = if (!inpaintBitmap.isRecycled && validResults.isNotEmpty()) {
            runBubbleInpaint(inpaintBitmap, validResults, snap.inpaint, snap.inpaintDilatePx)
        } else null
        val msInpaint = System.currentTimeMillis() - tInp0
        res.producedPatches = ocrCleanRes?.map { it.patch }
        updatePipelineProgress(96)

        val layouts = validResults.flatMapIndexed { i, r ->
            val cr = ocrCleanRes?.getOrNull(i)
            buildLayouts(
                r.rect,
                "[${i + 1}] ${r.text}",
                cr?.isDark ?: r.isDark,
                r.bubbleType,
                r.maskBitmap,
                inpaintedPatch = cr?.patch,
                allowMaskShaping = false
            ).map {
                it.copy(
                    x = r.rect.left,
                    y = r.rect.top,
                    w = r.rect.width(),
                    h = r.rect.height(),
                    bubbleRect = r.rect,
                    isOcrMode = true
                )
            }
        }
        cachedLayouts = layouts
        updatePipelineProgress(100)

        withContext(Dispatchers.Main) {
            activeOverlays.forEach { try { windowManager.removeView(it) } catch (_: Exception) {} }
            activeOverlays.clear()
            activeMaskBitmaps.forEach { if (!it.isRecycled) it.recycle() }
            activeMaskBitmaps.clear()

            val tRender0 = System.currentTimeMillis()
            val ocrLayers = bubbleOverlayRenderer.createLayerContainer()
            val containerLp = bubbleOverlayRenderer.createFullScreenOverlayLayoutParams()
            layouts.forEach { renderBubbleOverlayAt(it, containerOffsetY = 0, layerContainer = ocrLayers) }
            windowManager.safeAddView(ocrLayers.root, containerLp, service)
            activeOverlays.add(ocrLayers.root)

            drawDebugOverlays(debug.panelBoxes, debug.bubbleBoxes, debug.textBoxes, comicMode)
            val msRender = System.currentTimeMillis() - tRender0
            val msTotal = System.currentTimeMillis() - timings.startTotalMs

            val msg = if (includeCaptureInMsg) {
                "⏱ Cap: ${timings.captureMs}ms | Det: ${timings.detectMs}ms | OCR: ${timings.ocrMs}ms | Inp: ${msInpaint}ms | Render: ${msRender}ms | Total: ${msTotal}ms"
            } else {
                "⏱ Detect: ${timings.detectMs}ms | OCR: ${timings.ocrMs}ms | Inp: ${msInpaint}ms | Render: ${msRender}ms | Total: ${msTotal}ms"
            }

            // Show timing as overlay (Toast may be filtered by MIUI)
            val timingView = android.widget.TextView(service).apply {
                text = msg
                setTextColor(0xFFFFFFFF.toInt())
                setBackgroundColor(0xCC000000.toInt())
                setPadding(16, 8, 16, 8)
                textSize = 11f
            }
            val timingLp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                android.graphics.PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; y = 200 }
            windowManager.safeAddView(timingView, timingLp, service)
            activeOverlays.add(timingView)

            Log.d("MangaTranslator", msg)
            showDismissLayer()
        }
    }

    private suspend fun translateAndRenderJp(
        jpValid: List<OcrResult>,
        inpaintBitmap: Bitmap,
        snap: PipelineSnapshot,
        timings: PipelineTimings,
        res: PipelineResources
    ) = with(service) {
        coroutineScope {
            if (!inpaintBitmap.isRecycled) {
                res.inpaintDeferred = async(Dispatchers.Default) {
                    runBubbleInpaint(inpaintBitmap, jpValid, snap.inpaint, snap.inpaintDilatePx)
                }
            }
            if (fanTranslationMode && fanTranslationManager.isLoaded) {
                translateAndRenderJpFan(jpValid, snap, res)
            } else {
                translateAndRenderJpStandard(jpValid, snap, timings, res)
            }
        }
    }

    private suspend fun translateAndRenderJpFan(
        jpValid: List<OcrResult>,
        snap: PipelineSnapshot,
        res: PipelineResources
    ) = with(service) {
        val fanTexts = jpValid.map { r -> formatBubbleInput(r.bubbleType, r.text, snap.bubbleDistinction) }
        updatePipelineProgress(54, ceiling = 88)

        val fanRaw = fanTranslateMixed(jpValid, fanTexts)
        if (res.inpaintDeferred != null) updatePipelineProgress(88, ceiling = 94)
        val fanCleanRes = res.inpaintDeferred?.await()
        res.inpaintDeferred = null
        res.producedPatches = fanCleanRes?.map { it.patch }
        val jpValidFan = if (fanCleanRes != null) {
            jpValid.mapIndexed { idx, r ->
                val cr = fanCleanRes.getOrNull(idx)
                r.copy(inpaintedPatch = cr?.patch, isDark = cr?.isDark ?: r.isDark)
            }
        } else jpValid
        updatePipelineProgress(95, ceiling = 98)

        val fanTranslations = List(jpValidFan.size) { i -> fanRaw.getOrElse(i) { "" } }
        val fanRendered = jpValidFan.zip(fanTranslations).filter { (_, t) -> t.isNotBlank() }
        if (fanRendered.isEmpty()) {
            withContext(Dispatchers.Main) {
                service.showErrorCode(service.translationRouter.lastFailureCode ?: ErrorCode.TRANSLATION_FAILED.code)
            }
            return
        }

        val fanLayouts = computeLayouts(
            fanRendered.map { it.first },
            fanRendered.map { it.second.uppercase() }
        )
        cachedLayouts = fanLayouts
        updatePipelineProgress(100)

        withContext(Dispatchers.Main) {
            activeOverlays.forEach { try { windowManager.removeView(it) } catch (_: Exception) {} }
            activeOverlays.clear()
            val fanLayers = bubbleOverlayRenderer.createLayerContainer()
            val fanLp = bubbleOverlayRenderer.createFullScreenOverlayLayoutParams()
            fanLayouts.forEach { renderBubbleOverlayAt(it, containerOffsetY = 0, layerContainer = fanLayers) }
            windowManager.safeAddView(fanLayers.root, fanLp, service)
            activeOverlays.add(fanLayers.root)
            showDismissLayer()
        }
    }

    private suspend fun translateAndRenderJpStandard(
        jpValid: List<OcrResult>,
        snap: PipelineSnapshot,
        timings: PipelineTimings,
        res: PipelineResources
    ) = with(service) {
        val texts = jpValid.map { r -> formatBubbleInput(r.bubbleType, r.text, snap.bubbleDistinction) }
        val streamLayers = bubbleOverlayRenderer.createLayerContainer()
        val streamLp = bubbleOverlayRenderer.createFullScreenOverlayLayoutParams()
        val streamSbH = 0

        withContext(Dispatchers.Main) {
            activeOverlays.forEach { try { windowManager.removeView(it) } catch (_: Exception) {} }
            activeOverlays.clear()
            windowManager.safeAddView(streamLayers.root, streamLp, service)
            activeOverlays.add(streamLayers.root)
        }

        val tTranslated0 = System.currentTimeMillis()
        val streamedRaw = MutableList(texts.size) { "" }
        var tFirstRender = -1L
        var batchResolvedLayouts: List<OverlayLayout>? = null
        val placedMap = linkedMapOf<Int, MutableList<Pair<OverlayLayout, BubbleOverlayRenderer.RenderedBubbleViews>>>()
        val allJpRects = jpValid.map { it.rect }
        val allJpMasks = jpValid.mapIndexedNotNull { idx, r ->
            val m = r.maskBitmap?.takeIf { !it.isRecycled } ?: return@mapIndexedNotNull null
            Triple(idx, r.rect, m)
        }

        if (streamingTranslation) {
            val streamDoneSet = java.util.Collections.synchronizedSet(HashSet<Int>())
            updatePipelineProgress(54, ceiling = 88)
            translationRouter.translateBatchStreaming(texts) { index, translation ->
                streamedRaw[index] = translation
                streamDoneSet.add(index)
                updatePipelineProgress(
                    PipelineStateController.mapStageProgress(streamDoneSet.size, texts.size, 54, 92),
                    ceiling = 96
                )
                if (translation.isBlank()) return@translateBatchStreaming
                val result = jpValid.getOrNull(index) ?: return@translateBatchStreaming
                val cleanRes = res.inpaintDeferred?.await()?.also { list ->
                    if (res.producedPatches == null) res.producedPatches = list.map { it.patch }
                }?.getOrNull(index)
                val neighborRects = allJpRects.filterIndexed { i, _ -> i != index }
                val neighborMasks = allJpMasks.filter { it.first != index }.map { it.second to it.third }
                val layouts = buildLayouts(
                    result.rect,
                    translation.uppercase(),
                    cleanRes?.isDark ?: result.isDark,
                    result.bubbleType,
                    result.maskBitmap,
                    neighborRects = neighborRects,
                    borderGroupId = result.borderGroupId,
                    inpaintedPatch = cleanRes?.patch,
                    neighborMasks = neighborMasks
                )
                withContext(Dispatchers.Main) {
                    val tNow = System.currentTimeMillis()
                    if (tFirstRender < 0) tFirstRender = tNow
                    // Nếu fallback retry bắn lại cùng index → gỡ view cũ trước khi vẽ lại
                    placedMap.remove(index)?.forEach { (_, oldViews) ->
                        bubbleOverlayRenderer.removeRenderedBubbleViews(oldViews, streamLayers)
                    }
                    val existingEntries = placedMap.values.flatten().toMutableList()
                    val addedForIndex = mutableListOf<Pair<OverlayLayout, BubbleOverlayRenderer.RenderedBubbleViews>>()
                    for (newLayout in layouts) {
                        val movedExisting = bubbleOverlayRenderer.resolveIncremental(
                            newLayout,
                            existingEntries.map { it.first }
                        )
                        for (movedIdx in movedExisting) {
                            val (movedLayout, movedViews) = existingEntries[movedIdx]
                            bubbleOverlayRenderer.updateRenderedBubblePosition(movedViews, movedLayout, streamSbH)
                        }
                        val views = renderBubbleOverlayAt(newLayout, containerOffsetY = streamSbH, layerContainer = streamLayers)
                        val entry = newLayout to views
                        addedForIndex.add(entry)
                        existingEntries.add(entry)
                    }
                    placedMap[index] = addedForIndex
                    Log.d("MangaTranslator", "⚡ bubble[$index] on screen at +${tNow - tTranslated0}ms from stream start")
                }
            }
        } else {
            updatePipelineProgress(54, ceiling = 90)
            val rawTranslations = translationRouter.translateBatch(texts)
            if (res.inpaintDeferred != null) updatePipelineProgress(84, ceiling = 94)
            val batchCleanRes = res.inpaintDeferred?.await()
            res.inpaintDeferred = null
            res.producedPatches = batchCleanRes?.map { it.patch }
            updatePipelineProgress(95, ceiling = 98)
            rawTranslations.forEachIndexed { i, t -> streamedRaw[i] = t }
            val validBatchPairs = rawTranslations.indices.mapNotNull { i ->
                val t = rawTranslations[i]
                val baseResult = jpValid.getOrNull(i)
                val cr = batchCleanRes?.getOrNull(i)
                val result = baseResult?.copy(
                    inpaintedPatch = cr?.patch,
                    isDark = cr?.isDark ?: baseResult.isDark
                )
                if (t.isBlank() || result == null) null else result to t.uppercase()
            }
            val allLayouts = try {
                computeLayouts(validBatchPairs.map { it.first }, validBatchPairs.map { it.second })
            } catch (e: Exception) {
                Log.e("MangaTranslator", "BATCH-LAYOUT-ERROR ${e::class.simpleName}: ${e.message}", e)
                emptyList()
            }
            batchResolvedLayouts = allLayouts
            withContext(Dispatchers.Main) {
                tFirstRender = System.currentTimeMillis()
                allLayouts.forEach { renderBubbleOverlayAt(it, containerOffsetY = streamSbH, layerContainer = streamLayers) }
            }
        }

        val tTranslated = System.currentTimeMillis()
        val msFirst = if (tFirstRender >= 0) tFirstRender - tTranslated0 else -1
        Log.d("MangaTranslator", "⏱ Streaming: first bubble=${msFirst}ms | all done=${tTranslated - tTranslated0}ms | total +${tTranslated - timings.startTotalMs}ms")
        Log.i("MangaTranslator", "⏱ PIPELINE TIMING: Capture=${timings.captureMs}ms | Detect=${timings.detectMs}ms | Translate=${tTranslated - tTranslated0}ms | TOTAL=${tTranslated - timings.startTotalMs}ms")

        val streamRendered = jpValid.zip(streamedRaw.toList()).filter { (_, t) -> t.isNotBlank() }
        if (streamRendered.isEmpty()) {
            withContext(Dispatchers.Main) {
                try { windowManager.removeView(streamLayers.root) } catch (_: Exception) {}
                activeOverlays.remove(streamLayers.root)
                service.showErrorCode(service.translationRouter.lastFailureCode ?: ErrorCode.TRANSLATION_FAILED.code)
            }
            return
        }

        try {
            cachedLayouts = if (streamingTranslation) {
                withContext(Dispatchers.Main) { placedMap.values.flatten().map { it.first } }
            } else {
                batchResolvedLayouts ?: computeLayouts(
                    streamRendered.map { it.first },
                    streamRendered.map { it.second.uppercase() }
                )
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e("MangaTranslator", "cachedLayouts build failed: ${e.message}", e)
        }

        updatePipelineProgress(100)
        withContext(Dispatchers.Main) { showDismissLayer() }
    }

    private suspend fun translateAndRenderEnCn(
        validResults: List<OcrResult>,
        inpaintBitmap: Bitmap,
        snap: PipelineSnapshot,
        res: PipelineResources
    ) = with(service) {
        coroutineScope {
            val texts = validResults.map { result -> formatBubbleInput(result.bubbleType, result.text, snap.bubbleDistinction) }
            if (!inpaintBitmap.isRecycled) {
                res.inpaintDeferred = async(Dispatchers.Default) {
                    runBubbleInpaint(inpaintBitmap, validResults, snap.inpaint, snap.inpaintDilatePx)
                }
            }
            updatePipelineProgress(54, ceiling = 90)

            val rawTranslations = translationRouter.translateBatch(texts)
            if (res.inpaintDeferred != null) updatePipelineProgress(84, ceiling = 94)
            val cleanResEn = res.inpaintDeferred?.await()
            res.inpaintDeferred = null
            res.producedPatches = cleanResEn?.map { it.patch }
            val validResultsEn = if (cleanResEn != null) {
                validResults.mapIndexed { idx, r ->
                    val cr = cleanResEn.getOrNull(idx)
                    r.copy(inpaintedPatch = cr?.patch, isDark = cr?.isDark ?: r.isDark)
                }
            } else validResults
            updatePipelineProgress(95, ceiling = 98)

            val translations = List(validResultsEn.size) { i -> rawTranslations.getOrElse(i) { "" } }
            val rendered = validResultsEn.zip(translations).filter { (_, t) -> t.isNotBlank() }
            if (rendered.isEmpty()) {
                withContext(Dispatchers.Main) {
                    service.showErrorCode(service.translationRouter.lastFailureCode ?: ErrorCode.TRANSLATION_FAILED.code)
                }
                return@coroutineScope
            }

            val layouts = computeLayouts(
                rendered.map { it.first },
                rendered.map { it.second.uppercase() }
            )
            cachedLayouts = layouts
            updatePipelineProgress(100)

            withContext(Dispatchers.Main) {
                activeOverlays.forEach { view -> try { windowManager.removeView(view) } catch (_: Exception) {} }
                activeOverlays.clear()
                val normalLayers = bubbleOverlayRenderer.createLayerContainer()
                val containerLp3 = bubbleOverlayRenderer.createFullScreenOverlayLayoutParams()
                val tR = System.currentTimeMillis()
                layouts.forEach { renderBubbleOverlayAt(it, containerOffsetY = 0, layerContainer = normalLayers) }
                windowManager.safeAddView(normalLayers.root, containerLp3, service)
                activeOverlays.add(normalLayers.root)
                Log.d("MangaTranslator", "NORMAL Render: ${System.currentTimeMillis() - tR}ms | ${layouts.size} bubbles")
                showDismissLayer()
            }
        }
    }

    //  MERGE NEARBY RECTS — pre-OCR merge for non-bubble text boxes

    /**
     * Merge nearby Rects using Union-Find.
     * Two rects merge when:
     *  1. BOTH horizontal gap AND vertical gap < gapPx
     *  2. They belong to the SAME panel (or both are outside any panel)
     */
    private fun mergeNearbyRects(
        rects: List<Rect>,
        gapPx: Int = 50,
        panels: List<Rect> = emptyList(),
        bubbleRects: List<Rect> = emptyList()
    ): List<Rect> {
        if (rects.size <= 1) return rects
        val TAG = "MergeDebug"
        val n = rects.size
        val parent = IntArray(n) { it }
        val compRect = Array(n) { Rect(rects[it]) }
        fun find(i: Int): Int {
            var x = i; while (parent[x] != x) { parent[x] = parent[parent[x]]; x = parent[x] }; return x
        }

        Log.d(TAG, "=== merge: ${n} texts, ${panels.size} panels, gap=$gapPx ===")
        for (p in panels.indices) {
            val r = panels[p]
            Log.d(TAG, "  P[$p] [${r.left},${r.top}-${r.right},${r.bottom}] ${r.width()}x${r.height()}")
        }

        val panelOf = IntArray(n) { idx ->
            val r = rects[idx]
            val cx = r.centerX(); val cy = r.centerY()
            val byCenter = panels.indexOfFirst { it.contains(cx, cy) }
            if (byCenter >= 0) byCenter
            else {
                var bestPanel = -1; var bestArea = 0L
                for (p in panels.indices) {
                    val iw = maxOf(0, minOf(r.right, panels[p].right) - maxOf(r.left, panels[p].left))
                    val ih = maxOf(0, minOf(r.bottom, panels[p].bottom) - maxOf(r.top, panels[p].top))
                    val area = iw.toLong() * ih
                    if (area > bestArea) { bestArea = area; bestPanel = p }
                }
                bestPanel
            }
        }

        for (idx in 0 until n) {
            val r = rects[idx]
            val m = if (panels.any { it.contains(r.centerX(), r.centerY()) }) "c" else "o"
            Log.d(TAG, "  T[$idx] p=${panelOf[idx]}($m) [${r.left},${r.top}-${r.right},${r.bottom}] c=(${r.centerX()},${r.centerY()}) ${r.width()}x${r.height()}")
        }

        for (i in 0 until n) for (j in i + 1 until n) {
            if (panelOf[i] != panelOf[j]) {
                val a = rects[i]; val b = rects[j]
                val d = maxOf(0, maxOf(a.left, b.left) - minOf(a.right, b.right)) + maxOf(0, maxOf(a.top, b.top) - minOf(a.bottom, b.bottom))
                if (d < gapPx) Log.d(TAG, "  X CROSS T[$i](p${panelOf[i]})+T[$j](p${panelOf[j]}) d=$d skip")
                continue
            }

            val a = rects[i]; val b = rects[j]
            val hGap = maxOf(0, maxOf(a.left, b.left) - minOf(a.right, b.right))
            val vGap = maxOf(0, maxOf(a.top, b.top) - minOf(a.bottom, b.bottom))

            val shouldMerge: Boolean
            val reason: String
            if (hGap == 0 && vGap == 0) {
                val ri = find(i); val rj = find(j)
                if (ri != rj && com.mangatranslator.bubble.NestedBubbleFilter.unionCrossesAnyBubble(compRect[ri], compRect[rj], bubbleRects)) {
                    shouldMerge = false
                    reason = "BLOCKED-BUBBLE-BRIDGE"
                } else {
                    // Boxes chồng nhau → luôn merge
                    val interW = minOf(a.right, b.right) - maxOf(a.left, b.left)
                    val interH = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
                    shouldMerge = true
                    reason = "OVERLAP interW=$interW interH=$interH"
                }
            } else {
                shouldMerge = false
                reason = "NO-RULE h=$hGap v=$vGap"
            }

            if (shouldMerge) {
                Log.d(TAG, "  OK MERGE T[$i]+T[$j] p=${panelOf[i]} $reason")
                val ri = find(i); val rj = find(j)
                if (ri != rj) {
                    parent[ri] = rj
                    compRect[rj].union(compRect[ri])
                }
            } else if ((hGap + vGap) < gapPx * 2) {
                Log.d(TAG, "  NO REJECT T[$i]+T[$j] p=${panelOf[i]} $reason")
            }
        }

        val groups = mutableMapOf<Int, MutableList<Int>>()
        for (i in 0 until n) groups.getOrPut(find(i)) { mutableListOf() }.add(i)
        var result = groups.values.map { indices ->
            val m = Rect(indices.minOf { rects[it].left }, indices.minOf { rects[it].top }, indices.maxOf { rects[it].right }, indices.maxOf { rects[it].bottom })
            if (indices.size > 1) Log.d(TAG, "  -> Group ${indices.map { "T[$it]" }} = [${m.left},${m.top}-${m.right},${m.bottom}]")
            m
        }

        Log.d(TAG, "=== Result: $n -> ${result.size} ===")
        return result
    }

    /**
     * Merge hai text bằng suffix-prefix overlap.
     * "abcdef" + "defghijk" → "abcdefghijk"
     * "abcdef" + "cdef" → "abcdef" (substring → giữ dài hơn)
     */
    private fun mergeOverlappingText(a: String, b: String): String {
        if (a.contains(b)) return a
        if (b.contains(a)) return b
        // Tìm suffix dài nhất của a khớp prefix của b
        val maxOvl = minOf(a.length, b.length)
        var overlapAB = 0
        for (len in maxOvl downTo 1) {
            if (a.endsWith(b.substring(0, len))) {
                overlapAB = len
                break
            }
        }
        // Tìm suffix dài nhất của b khớp prefix của a
        var overlapBA = 0
        for (len in maxOvl downTo 1) {
            if (b.endsWith(a.substring(0, len))) {
                overlapBA = len
                break
            }
        }
        return if (overlapAB >= overlapBA && overlapAB > 0) {
            a + b.substring(overlapAB) // abcdef + defghi → abcdefghi
        } else if (overlapBA > 0) {
            b + a.substring(overlapBA) // defghi + abcdef → N/A, nhưng handle
        } else {
            a + b // không overlap → nối thẳng
        }
    }
    //  FINAL SWEEP — OCR-based re-scan on masked image for missed text

    /**
     * After detection pipeline finishes, mask all detected regions and run OCR
     * once on the full masked page to catch text the detector missed.
     *
     * JP: PP-OCRv5 DBNet full-page → bounding boxes, then re-OCR each with Hayai/Charspot OCR
     * EN/CN: PP-OCRv5 Mobile full-page (det + rec)
     */
    private suspend fun finalSweep(
        fullBitmap: Bitmap,
        detectedRects: List<Rect>,
        isJapanese: Boolean,
        zoneTop: Int = 0
    ): List<Pair<Rect, String>> {
        if (detectedRects.isEmpty()) return emptyList()

        // 1. Create masked bitmap — fill detected areas with white
        val masked = fullBitmap.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = android.graphics.Canvas(masked)
        val paint = android.graphics.Paint().apply { color = 0xFFFFFFFF.toInt() }
        for (r in detectedRects) {
            val expand = 5
            canvas.drawRect(
                (r.left - expand).coerceAtLeast(0).toFloat(),
                (r.top - zoneTop - expand).coerceAtLeast(0).toFloat(),
                (r.right + expand).coerceAtMost(masked.width).toFloat(),
                (r.bottom - zoneTop + expand).coerceAtMost(masked.height).toFloat(),
                paint
            )
        }

        Log.d("MangaTranslator", "FinalSweep: masked ${detectedRects.size} rects, running full-page OCR on ${masked.width}x${masked.height}")

        // 2. Single full-page OCR call
        val newBlocks = if (isJapanese) {
            // JP: PP-OCRv5 DBNet for bounding boxes, then active JP OCR engine (Charspot or Hayai) batched
            val detBoxes = service.paddleOcrEngine.detectTextBoxes(masked, minArea = 200)
            val cropEntries = detBoxes.mapNotNull { rect ->
                val crop = masked.safeCrop(rect) ?: return@mapNotNull null
                Rect(rect.left, rect.top + zoneTop, rect.right, rect.bottom + zoneTop) to crop
            }
            val texts = try {
                service.ocrRouter.recognizeBatch(cropEntries.map { it.second })
            } finally {
                cropEntries.forEach { if (!it.second.isRecycled) it.second.recycle() }
            }
            cropEntries.indices.mapNotNull { idx ->
                val text = texts.getOrElse(idx) { "" }.trim()
                if (text.length >= 2) Pair(cropEntries[idx].first, text) else null
            }
        } else {
            // EN / CN / KR: PP-OCRv5 full-page (det + rec) — filtered to selected source language
            val lang = service.ocrRouter.selectedLanguage
            service.paddleOcrEngine.detectFullPage(
                masked,
                minArea = 300,
                isKorean = lang == SourceLanguage.KOREAN
            ).mapNotNull { (rect, text) ->
                val filtered = com.mangatranslator.ocr.PaddleOcrUtils.filterByLanguage(text, lang)
                if (filtered.isBlank()) null
                else Pair(Rect(rect.left, rect.top + zoneTop, rect.right, rect.bottom + zoneTop), filtered)
            }
        }

        masked.recycle()

        // 3. Filter out results that overlap > 40% with existing detections
        val filtered = newBlocks.filter { (newRect, text) ->
            val trimmed = text.trim()
            if (trimmed.length < 2) return@filter false
            detectedRects.none { existing -> service.overlapRatio(newRect, existing) > 0.4f }
        }

        Log.d("MangaTranslator", "FinalSweep: found ${newBlocks.size} raw → ${filtered.size} after dedup")
        val guardRects = if (zoneTop == 0) detectedRects else detectedRects.map { Rect(it.left, it.top + zoneTop, it.right, it.bottom + zoneTop) }
        return service.mergeNearbyBlocks(service.deduplicateBlocks(filtered), bubbleRects = guardRects)
    }

    /**
     * Merge các rect gần nhau (gap < maxGap) thành rect lớn hơn.
     * Dùng Union-Find để gom các rect có khoảng cách < maxGap (chặn bắc cầu qua bubbleRect).
     */
    private fun mergeNearbyRects(rects: List<Rect>, maxGap: Int = 20, bubbleRects: List<Rect> = emptyList()): List<Rect> {
        if (rects.size <= 1) return rects
        val n = rects.size
        val parent = IntArray(n) { it }
        val compRect = Array(n) { Rect(rects[it]) }
        fun find(x: Int): Int {
            var v = x; while (parent[v] != v) { parent[v] = parent[parent[v]]; v = parent[v] }; return v
        }
        fun union(a: Int, b: Int) {
            val ra = find(a); val rb = find(b)
            if (ra != rb && !com.mangatranslator.bubble.NestedBubbleFilter.unionCrossesAnyBubble(compRect[ra], compRect[rb], bubbleRects)) {
                parent[ra] = rb
                compRect[rb].union(compRect[ra])
            }
        }

        for (i in 0 until n) {
            for (j in i + 1 until n) {
                val gapX = maxOf(0, maxOf(rects[i].left, rects[j].left) - minOf(rects[i].right, rects[j].right))
                val gapY = maxOf(0, maxOf(rects[i].top, rects[j].top) - minOf(rects[i].bottom, rects[j].bottom))
                if (gapX <= maxGap && gapY <= maxGap) union(i, j)
            }
        }

        val groups = mutableMapOf<Int, MutableList<Int>>()
        for (i in 0 until n) groups.getOrPut(find(i)) { mutableListOf() }.add(i)

        return groups.values.map { indices ->
            Rect(
                indices.minOf { rects[it].left },
                indices.minOf { rects[it].top },
                indices.maxOf { rects[it].right },
                indices.maxOf { rects[it].bottom }
            )
        }
    }

}

