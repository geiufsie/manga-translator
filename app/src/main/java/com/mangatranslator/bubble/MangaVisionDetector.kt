package com.mangatranslator.bubble

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Process
import android.os.SystemClock
import android.util.Log
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.mangatranslator.ocr.CpuTopologyDetector
import com.mangatranslator.util.copyAssetToFile
import java.nio.FloatBuffer
import java.util.Arrays
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async

/** Thông tin một bóng thoại: vị trí, hình dạng, và mask bitmap từ YOLO segmentation. */
data class BubbleInfo(
    val rect: Rect,
    val bubbleType: BubbleType,
    val maskBitmap: android.graphics.Bitmap? = null  // mask trắng kích thước proto, null nếu không có proto
)

/**
 * Kết quả phân tầng: Bubble sẵn sàng ngay để OCR chạy lập tức, còn Panel chạy nền song song với OCR
 * và chỉ cần `await()` ngay trước `sortReadingOrder`.
 */
data class StagedVisionResult(
    val bubbleBoxes: List<BubbleInfo>,
    val panelsDeferred: Deferred<List<Rect>>,
    val stats: Map<String, Long>,
    val debugBitmap: Bitmap? = null
)

/**
 * Pipeline phát hiện 2-model cho manga/comic.
 *
 * Chạy 2 model ONNX trên cùng một bitmap:
 *   1. **Panel Detector** (`panel_detection_yolo26n_seg_int8.onnx`) — phát hiện layout panel (YOLO26n-seg 896×896).
 *   2. **Bubble Detector** (`bubble_detection_yolo26n_seg_v3_int8.onnx`) — phát hiện bóng thoại (`dialog`)
 *      và hộp thoại / chữ ngoài bóng (`narrative`) kèm segmentation mask (YOLO26n-seg 896×896).
 *
 * Sau khi chạy 2 model, pipeline lọc panel rác dựa trên segmentation mask:
 *   - Panel nhỏ bị bao phủ > 40% bởi panel lớn hơn → sub-panel → loại bỏ.
 *   - Panel nằm trong bubble (> 60% bị phủ) → nhận diện nhầm → loại bỏ.
 */
class MangaVisionDetector(private val context: Context) {

    companion object {
        private const val TAG = "MangaVisionDetector"
        private const val TARGET_SIZE = 640
        private const val MODEL_TARGET_SIZE = 896
        private const val PANEL_TARGET_SIZE = MODEL_TARGET_SIZE
        private const val BUBBLE_TARGET_SIZE = MODEL_TARGET_SIZE
        private const val PANEL_CONF_THRESHOLD = 0.25f
        private const val PANEL_IOU_THRESHOLD  = 0.45f
        private const val BUBBLE_CONF_THRESHOLD = 0.25f
        private const val BUBBLE_IOU_THRESHOLD  = 0.45f
        /** Ngưỡng chồng lấp để coi panel là "sub-panel". */
        private const val PANEL_SUBPANEL_OVERLAP = 0.4f
        /** Ngưỡng chồng lấp để coi panel là "nằm trong bubble" (nhận diện nhầm). */
        private const val PANEL_IN_BUBBLE_OVERLAP = 0.6f
        private const val N_MASK_COEFFS  = 32

        internal data class YoloRuntimeConfig(
            val bubbleThreads: Int,
            val panelThreads: Int,
            val panelBackgroundPriority: Boolean
        )

        /**
         * Cấu hình luồng riêng cho Bubble (nằm trên đường găng) và Panel (chạy nền song song với OCR):
         * - Bubble được cấp tối đa nhân lớn (`bigCores`, trần 4) để trả kết quả nhanh nhất cho OCR bắt đầu.
         * - Panel chạy nền với `1` luồng (`2` luồng nếu `bigCores >= 6`) và `allow_spinning = 0` để không
         *   tranh CPU với OCR. Trên máy 2–3 nhân lớn (Helio G95), hạ độ ưu tiên Panel để Linux EAS đẩy
         *   Panel sang nhân nhỏ A55 đang rảnh trong khi OCR chiếm 2 nhân lớn A76.
         */
        internal fun resolveYoloConfig(bigCores: Int): YoloRuntimeConfig {
            val big = bigCores.coerceAtLeast(1)
            return YoloRuntimeConfig(
                bubbleThreads = big.coerceAtMost(4),
                panelThreads = if (big >= 6) 2 else 1,
                panelBackgroundPriority = big <= 3
            )
        }

        /**
         * Chỉ cần chạy Panel detector khi thực sự cần sắp xếp thứ tự đọc giữa ≥ 2 bóng thoại
         * (hoặc đang bật OCR Test mode để vẽ debug overlay).
         */
        internal fun shouldRunPanel(
            enablePanel: Boolean,
            bubbleCount: Int,
            ocrOnlyMode: Boolean
        ): Boolean = enablePanel && (ocrOnlyMode || bubbleCount >= 2)
    }

    private val ortEnv: OrtEnvironment = OrtEnvironment.getEnvironment()

    private val yoloConfig: YoloRuntimeConfig = run {
        val topo = CpuTopologyDetector.detect()
        val cfg = resolveYoloConfig(topo.bigCores)
        Log.i(TAG, "YOLO runtime config: bigCores=${topo.bigCores}/${topo.totalCores} (${topo.source}) " +
            "→ bubbleThreads=${cfg.bubbleThreads}, panelThreads=${cfg.panelThreads}, " +
            "panelBgPrio=${cfg.panelBackgroundPriority}")
        cfg
    }

    private val bubbleSessionOptions = OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(yoloConfig.bubbleThreads)
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        addConfigEntry("session.intra_op.allow_spinning", "0")
    }

    private val panelSessionOptions = OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(yoloConfig.panelThreads)
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        addConfigEntry("session.intra_op.allow_spinning", "0")
    }

    /** Buffer float dùng lại cho input 896×896 chung của Panel & Bubble (tránh cấp phát 9.6 MB mỗi lần dịch). */
    private val sharedInputFloatBuf = FloatArray(3 * MODEL_TARGET_SIZE * MODEL_TARGET_SIZE)
    private val warmedUp = AtomicBoolean(false)

    private val panelSession: OrtSession = run {
        for (oldName in arrayOf("manga_panel_detector_int8.onnx", "text_detection.onnx", "panel_detection_yolo26n_seg_int8.onnx")) {
            java.io.File(context.filesDir, oldName).takeIf { it.exists() }?.delete()
        }
        ortEnv.createSession(copyAssetToFile(context, "yolo-detection/panel_detection_yolo26n_seg_int8.onnx", preserveSubdirs = true, bufferSize = 1024 * 1024, logTag = TAG).absolutePath, panelSessionOptions)
    }
    private val bubbleSession: OrtSession = run {
        for (oldName in arrayOf("bubble_detector.onnx", "bubble_detection_yolov8n_seg_int8_dynamic.onnx", "bubble_detection_yolo26n_seg_int8.onnx", "bubble_detection_yolo26n_seg_v3_int8.onnx")) {
            java.io.File(context.filesDir, oldName).takeIf { it.exists() }?.delete()
        }
        ortEnv.createSession(copyAssetToFile(context, "yolo-detection/bubble_detection_yolo26n_seg_v3_int8.onnx", preserveSubdirs = true, bufferSize = 1024 * 1024, logTag = TAG).absolutePath, bubbleSessionOptions)
    }

    fun close() {
        runCatching { panelSession.close() }
        runCatching { bubbleSession.close() }
    }

    /**
     * Chạy 1 lượt inference giả nền sau khi khởi tạo để JIT/kernel cache nóng sẵn,
     * tránh lần dịch đầu tiên bị cold-start (+200–300 ms trên máy tầm trung).
     */
    fun warmUp() {
        if (!warmedUp.compareAndSet(false, true)) return
        val t0 = SystemClock.uptimeMillis()
        try {
            val dummyTensor = synchronized(sharedInputFloatBuf) {
                Arrays.fill(sharedInputFloatBuf, 114f / 255f)
                OnnxTensor.createTensor(
                    ortEnv,
                    FloatBuffer.wrap(sharedInputFloatBuf),
                    longArrayOf(1L, 3L, MODEL_TARGET_SIZE.toLong(), MODEL_TARGET_SIZE.toLong())
                )
            }
            try {
                bubbleSession.run(mapOf("images" to dummyTensor)).close()
                panelSession.run(mapOf("images" to dummyTensor)).close()
            } finally {
                dummyTensor.close()
            }
            Log.i(TAG, "YOLO warmUp completed in ${SystemClock.uptimeMillis() - t0}ms")
        } catch (e: Throwable) {
            Log.w(TAG, "YOLO warmUp skipped: ${e.message}")
        }
    }

    // Public API

    /**
     * Chạy toàn bộ pipeline 2-model (Panel + Bubble) trên [bitmap].
     *
     * Hàm này là **suspend** — gọi từ coroutine (Dispatchers.Default).
     *
     * @param parallelDetection true = chạy 2 model song song; false = tuần tự (dùng ít memory hơn).
     */
    private data class RawPanelDetection(
        val rect: Rect,
        val protoRect: PanelMaskUtils.ProtoRect,
        val mask: PanelMaskUtils.PanelMask?
    )

    private data class PanelDetectionOutput(
        val panels: List<RawPanelDetection>,
        val ratio: Float,
        val dw: Float,
        val dh: Float,
        val protoW: Int,
        val protoH: Int
    )

    private fun filterPanelsByMask(
        panelOut: PanelDetectionOutput?,
        bubbleRects: List<Rect>
    ): List<Rect> {
        if (panelOut == null || panelOut.panels.isEmpty()) return emptyList()
        val scaleX = if (panelOut.protoW > 0) panelOut.protoW.toFloat() / PANEL_TARGET_SIZE else 0f
        val scaleY = if (panelOut.protoH > 0) panelOut.protoH.toFloat() / PANEL_TARGET_SIZE else 0f
        val bubbleProtoRects = bubbleRects.map { b ->
            if (panelOut.protoW > 0 && panelOut.protoH > 0) {
                val bx1 = ((b.left * panelOut.ratio + panelOut.dw) * scaleX).toInt().coerceIn(0, panelOut.protoW)
                val by1 = ((b.top * panelOut.ratio + panelOut.dh) * scaleY).toInt().coerceIn(0, panelOut.protoH)
                val bx2 = ((b.right * panelOut.ratio + panelOut.dw) * scaleX).toInt().coerceIn(bx1, panelOut.protoW)
                val by2 = ((b.bottom * panelOut.ratio + panelOut.dh) * scaleY).toInt().coerceIn(by1, panelOut.protoH)
                PanelMaskUtils.ProtoRect(bx1, by1, bx2, by2)
            } else {
                PanelMaskUtils.ProtoRect(b.left, b.top, b.right, b.bottom)
            }
        }
        val validIndices = PanelMaskUtils.filterPanelIndicesByMask(
            panels = panelOut.panels.map { it.protoRect to it.mask },
            bubbleProtoRects = bubbleProtoRects,
            subPanelOverlap = PANEL_SUBPANEL_OVERLAP,
            panelInBubbleOverlap = PANEL_IN_BUBBLE_OVERLAP
        )
        return validIndices.map { panelOut.panels[it].rect }
    }

    /**
     * Pipeline phân tầng (ưu tiên tổng thời gian ngắn nhất):
     * 1. Chạy **Bubble** trước với toàn bộ luồng nhân lớn (`bubbleThreads`) và trả ngay cho OCR bắt đầu.
     * 2. Khởi chạy **Panel** nền (`panelsDeferred`) song song với OCR nếu `shouldRunPanel(...) == true`,
     *    dùng chung `OnnxTensor` đã build (không giữ tham chiếu `Bitmap`).
     * 3. Caller chỉ cần `panelsDeferred.await()` ngay trước `sortReadingOrder` (hoặc `cancel()` nếu return sớm).
     */
    suspend fun detectBubblesFirst(
        bitmap: Bitmap,
        scope: CoroutineScope,
        returnDebugBitmap: Boolean = false,
        enableBubble: Boolean = true,
        enablePanel: Boolean = true,
        bubbleConfThreshold: Float = BUBBLE_CONF_THRESHOLD
    ): StagedVisionResult {
        val stats = mutableMapOf<String, Long>()
        val allStart = SystemClock.uptimeMillis()
        val bmpW = bitmap.width
        val bmpH = bitmap.height

        if (!enableBubble && !enablePanel) {
            return StagedVisionResult(emptyList(), CompletableDeferred(emptyList()), stats, null)
        }

        val prepStart = SystemClock.uptimeMillis()
        val sharedInput = buildInputTensor(bitmap, MODEL_TARGET_SIZE, sharedInputFloatBuf)
        stats["Preprocess"] = SystemClock.uptimeMillis() - prepStart

        // 1. Chạy Bubble trên đường găng với ưu tiên cao để EAS đặt lên nhân lớn
        val rawBubbleBoxes: List<BubbleInfo> = if (enableBubble) {
            val prevPrio = runCatching { Process.getThreadPriority(Process.myTid()) }.getOrNull()
            try {
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE) }
                val t0 = SystemClock.uptimeMillis()
                val res = runBubbleDetector(bitmap, sharedInput, bubbleConfThreshold)
                stats["Bubble"] = SystemClock.uptimeMillis() - t0
                res
            } finally {
                if (prevPrio != null) runCatching { Process.setThreadPriority(prevPrio) }
            }
        } else {
            emptyList()
        }

        val dbgStart = SystemClock.uptimeMillis()
        val needDebugBmp = returnDebugBitmap && rawBubbleBoxes.isEmpty()
        val debugBmp = if (needDebugBmp) buildDebugPreviewBitmap(bitmap) else null
        if (needDebugBmp) stats["DebugBmp"] = SystemClock.uptimeMillis() - dbgStart

        stats["Bubble-ready"] = SystemClock.uptimeMillis() - allStart

        // 2. Nếu không cần Panel (tắt Panel hoặc < 2 bóng thoại ở chế độ thường), đóng tensor ngay
        val runPanelBg = shouldRunPanel(enablePanel, rawBubbleBoxes.size, returnDebugBitmap)
        if (!runPanelBg) {
            sharedInput.tensor.close()
            Log.d(TAG, "Staged detect: Bubbles=${rawBubbleBoxes.size} (Panel skipped) | stats=$stats")
            return StagedVisionResult(rawBubbleBoxes, CompletableDeferred(emptyList()), stats, debugBmp)
        }

        val bubbleRects = rawBubbleBoxes.map { it.rect }
        val panelsDeferred = scope.async(Dispatchers.Default) {
            val prevPrio = runCatching { Process.getThreadPriority(Process.myTid()) }.getOrNull()
            try {
                if (yoloConfig.panelBackgroundPriority) {
                    runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
                }
                val t0 = SystemClock.uptimeMillis()
                val panelOut = runPanelDetector(bmpW, bmpH, sharedInput)
                val filtered = filterPanelsByMask(panelOut, bubbleRects)
                val panelTotalMs = SystemClock.uptimeMillis() - t0
                Log.d(TAG, "Panel-bg done: ${filtered.size} panels in ${panelTotalMs}ms " +
                    "(bgPrio=${yoloConfig.panelBackgroundPriority})")
                filtered
            } finally {
                if (prevPrio != null) runCatching { Process.setThreadPriority(prevPrio) }
                runCatching { sharedInput.tensor.close() }
            }
        }
        // Đảm bảo đóng tensor nếu job bị cancel trước khi bắt đầu chạy
        panelsDeferred.invokeOnCompletion { cause ->
            if (cause != null) runCatching { sharedInput.tensor.close() }
        }

        Log.d(TAG, "Staged detect: Bubbles=${rawBubbleBoxes.size} " +
            "(DIALOGUE=${rawBubbleBoxes.count { it.bubbleType == BubbleType.DIALOGUE }}, " +
            "NARRATIVE=${rawBubbleBoxes.count { it.bubbleType == BubbleType.NARRATIVE }}) | stats=$stats")
        return StagedVisionResult(rawBubbleBoxes, panelsDeferred, stats, debugBmp)
    }

    // Model runners

    /**
     * Panel detector (YOLO26n-seg 896×896): output shape [1, 37, 16464] — layout [C, N]
     * (cx, cy, w, h, conf, 32 mask coeffs) + proto [1, 32, 224, 224].
     * Dùng Mask-IoU NMS dựa trên segmentation mask thay vì box IoU.
     */
    private fun runPanelDetector(bitmapWidth: Int, bitmapHeight: Int, input: TensorInfo): PanelDetectionOutput {
        val (tensor, ratio, dw, dh) = input
        val candidates = mutableListOf<PanelMaskUtils.MaskCandidate>()
        var protoData: FloatArray? = null
        var protoH = 0
        var protoW = 0
        val tInfer0 = SystemClock.uptimeMillis()
        val output = panelSession.run(mapOf("images" to tensor))
        val inferMs = SystemClock.uptimeMillis() - tInfer0
        try {
            val detTensor = output[0] as OnnxTensor
            val detShape = detTensor.info.shape // [1, C, N]
            val c = detShape[1].toInt()
            val n = detShape[2].toInt()
            val coeffStart = (c - N_MASK_COEFFS).coerceAtLeast(5)
            val hasMaskCh = c >= coeffStart + N_MASK_COEFFS
            val detBuf = detTensor.floatBuffer

            // Chỉ copy đúng hàng confidence (16,464 floats = 64 KB thay vì 2.4 MB nested arrays)
            val confRow = FloatArray(n)
            detBuf.position(4 * n)
            detBuf.get(confRow, 0, n)

            for (col in 0 until n) {
                val conf = confRow[col]
                if (conf > PANEL_CONF_THRESHOLD) {
                    val cx = detBuf.get(col)
                    val cy = detBuf.get(n + col)
                    val hw = detBuf.get(2 * n + col) * 0.5f
                    val hh = detBuf.get(3 * n + col) * 0.5f
                    val coeffs = if (hasMaskCh) {
                        FloatArray(N_MASK_COEFFS) { k -> detBuf.get((coeffStart + k) * n + col) }
                    } else FloatArray(0)
                    candidates.add(
                        PanelMaskUtils.MaskCandidate(cx - hw, cy - hh, cx + hw, cy + hh, conf, coeffs)
                    )
                }
            }

            // Proto output 1: [1, 32, pH, pW]
            if (output.size() > 1) {
                val protoTensor = output[1] as OnnxTensor
                val ps = protoTensor.info.shape
                if (ps.size == 4) {
                    protoH = ps[2].toInt(); protoW = ps[3].toInt()
                    val total = (ps[0] * ps[1] * protoH * protoW).toInt()
                    val buf = FloatArray(total)
                    protoTensor.floatBuffer.get(buf, 0, total)
                    protoData = buf
                }
            }
        } finally { output.close() }

        val protos = protoData
        val kept = PanelMaskUtils.maskNms(candidates, PANEL_IOU_THRESHOLD) { cand ->
            if (protos != null && cand.coeffs.isNotEmpty()) {
                PanelMaskUtils.buildMask(
                    cand.coeffs, protos, protoH, protoW, PANEL_TARGET_SIZE,
                    cand.x1, cand.y1, cand.x2, cand.y2
                )
            } else null
        }

        val scaleX = if (protoW > 0) protoW.toFloat() / PANEL_TARGET_SIZE else 0f
        val scaleY = if (protoH > 0) protoH.toFloat() / PANEL_TARGET_SIZE else 0f
        val panels = kept.mapNotNull { det ->
            val origX1 = max(((det.x1 - dw) / ratio).toInt(), 0)
            val origY1 = max(((det.y1 - dh) / ratio).toInt(), 0)
            val origX2 = min(((det.x2 - dw) / ratio).toInt(), bitmapWidth)
            val origY2 = min(((det.y2 - dh) / ratio).toInt(), bitmapHeight)
            if (origX2 <= origX1 || origY2 <= origY1) return@mapNotNull null

            val protoRect = if (protoW > 0 && protoH > 0) {
                val px1 = (det.x1 * scaleX).toInt().coerceIn(0, protoW)
                val py1 = (det.y1 * scaleY).toInt().coerceIn(0, protoH)
                val px2 = (det.x2 * scaleX).toInt().coerceIn(px1, protoW)
                val py2 = (det.y2 * scaleY).toInt().coerceIn(py1, protoH)
                PanelMaskUtils.ProtoRect(px1, py1, px2, py2)
            } else {
                PanelMaskUtils.ProtoRect(origX1, origY1, origX2, origY2)
            }
            RawPanelDetection(Rect(origX1, origY1, origX2, origY2), protoRect, det.mask)
        }
        val tPostEnd = SystemClock.uptimeMillis()
        Log.d(TAG, "Panel breakdown: infer=${inferMs}ms, post=${tPostEnd - tInfer0 - inferMs}ms, cand=${candidates.size}, kept=${kept.size}")
        return PanelDetectionOutput(panels, ratio, dw, dh, protoW, protoH)
    }

    /**
     * Bubble detector (YOLO26n-seg 896×896): output shape [1, 38, 16464] — layout [C, N], protos [1, 32, 224, 224].
     */
    private fun runBubbleDetector(
        bitmap: Bitmap,
        input: TensorInfo,
        confThreshold: Float = BUBBLE_CONF_THRESHOLD
    ): List<BubbleInfo> {
        val (tensor, ratio, dw, dh) = input

        data class BubbleCandidate(
            val x1: Float, val y1: Float, val x2: Float, val y2: Float,
            val conf: Float, val coeffs: FloatArray, val type: BubbleType
        )
        val candidates = mutableListOf<BubbleCandidate>()
        var protoData: FloatArray? = null
        var protoH = 0; var protoW = 0

        val tInfer0 = SystemClock.uptimeMillis()
        val output = bubbleSession.run(mapOf("images" to tensor))
        val inferMs = SystemClock.uptimeMillis() - tInfer0
        try {
            // Detection output 0: [1, C, N]
            val detTensor = output[0] as OnnxTensor
            val detShape = detTensor.info.shape
            val c = detShape[1].toInt()
            val n = detShape[2].toInt()
            val coeffStart = (c - N_MASK_COEFFS).coerceAtLeast(5)
            val hasMaskCh  = c >= coeffStart + N_MASK_COEFFS
            val detBuf = detTensor.floatBuffer

            // Chỉ copy 2 hàng điểm class (dialog + narrative) thay vì tạo 38 mảng Java lớn
            val score0Row = FloatArray(n)
            val score1Row = FloatArray(n)
            detBuf.position(4 * n)
            detBuf.get(score0Row, 0, n)
            detBuf.get(score1Row, 0, n)

            for (col in 0 until n) {
                val score0 = score0Row[col]
                val score1 = score1Row[col]
                val conf = if (score0 > score1) score0 else score1
                if (conf > confThreshold) {
                    val type = if (score0 > score1) BubbleType.DIALOGUE else BubbleType.NARRATIVE
                    val cx = detBuf.get(col)
                    val cy = detBuf.get(n + col)
                    val hw = detBuf.get(2 * n + col) * 0.5f
                    val hh = detBuf.get(3 * n + col) * 0.5f
                    val coeffs = if (hasMaskCh)
                        FloatArray(N_MASK_COEFFS) { k -> detBuf.get((coeffStart + k) * n + col) }
                    else FloatArray(0)
                    candidates.add(BubbleCandidate(cx - hw, cy - hh, cx + hw, cy + hh, conf, coeffs, type))
                }
            }

            // Proto output 1: [1, 32, pH, pW]
            if (output.size() > 1) {
                val protoTensor = output[1] as OnnxTensor
                val ps = protoTensor.info.shape
                if (ps.size == 4) {
                    protoH = ps[2].toInt(); protoW = ps[3].toInt()
                    val total = (ps[0] * ps[1] * protoH * protoW).toInt()
                    val buf = FloatArray(total)
                    protoTensor.floatBuffer.get(buf, 0, total)
                    protoData = buf
                }
            }
        } finally { output.close() }

        // NMS + suppress near-duplicate contained bubble boxes → phân loại từng bubble
        val detections = candidates.map { Detection(it.x1, it.y1, it.x2, it.y2, it.conf) }
        val afterNms = nms(detections, BUBBLE_IOU_THRESHOLD)
        val kept = suppressContained(afterNms, containThreshold = 0.80f, minAreaRatio = 0.50f)

        val result = kept.map { det ->
            // Tìm lại candidate gốc để lấy coeffs
            val cand = candidates.firstOrNull {
                kotlin.math.abs(it.x1 - det.x1) < 1f && kotlin.math.abs(it.y1 - det.y1) < 1f
            }
            val rect = Rect(
                max(((det.x1 - dw) / ratio).toInt(), 0),
                max(((det.y1 - dh) / ratio).toInt(), 0),
                min(((det.x2 - dw) / ratio).toInt(), bitmap.width),
                min(((det.y2 - dh) / ratio).toInt(), bitmap.height)
            )
            val (type, maskBmp) = if (cand != null && cand.coeffs.isNotEmpty() && protoData != null)
                generateMaskBitmap(cand.coeffs, protoData, protoH, protoW,
                    det.x1, det.y1, det.x2, det.y2, cand.type)
            else (cand?.type ?: BubbleType.DIALOGUE) to null
            BubbleInfo(rect, type, maskBmp)
        }
        val tPostEnd = SystemClock.uptimeMillis()
        Log.d(TAG, "Bubble breakdown: infer=${inferMs}ms, post=${tPostEnd - tInfer0 - inferMs}ms, cand=${candidates.size}, kept=${kept.size}")
        return result
    }

    /**
     * Tạo mask bitmap trong một lần duyệt pixels.
     * filled pixel: dot(coeffs, protos[:, y, x]) > 0  (sigmoid shortcut)
     * Trả về Pair(BubbleType, maskBitmap) — maskBitmap là white opaque bitmap kích thước proto bbox.
     */
    private fun generateMaskBitmap(
        coeffs: FloatArray, protos: FloatArray,
        protoH: Int, protoW: Int,
        x1: Float, y1: Float, x2: Float, y2: Float,
        detectedType: BubbleType
    ): Pair<BubbleType, android.graphics.Bitmap?> {
        if (protoH <= 0 || protoW <= 0) return detectedType to null
        val scaleX = protoW.toFloat() / BUBBLE_TARGET_SIZE
        val scaleY = protoH.toFloat() / BUBBLE_TARGET_SIZE
        val px1 = (x1 * scaleX).toInt().coerceIn(0, protoW - 1)
        val py1 = (y1 * scaleY).toInt().coerceIn(0, protoH - 1)
        val px2 = (x2 * scaleX).toInt().coerceIn(px1 + 1, protoW)
        val py2 = (y2 * scaleY).toInt().coerceIn(py1 + 1, protoH)
        val mW = px2 - px1; val mH = py2 - py1
        if (mW <= 0 || mH <= 0) return detectedType to null
        val protoSize = protoH * protoW
        val pixels = IntArray(mW * mH)   // 0 = transparent, -1 (0xFFFFFFFF) = filled
        for (my in 0 until mH) {
            val rowBase = (py1 + my) * protoW
            for (mx in 0 until mW) {
                var sum = 0f
                for (k in 0 until N_MASK_COEFFS)
                    sum += coeffs[k] * protos[k * protoSize + rowBase + px1 + mx]
                if (sum > 0f) { pixels[my * mW + mx] = -1 }  // -1 = 0xFFFFFFFF
            }
        }
        val maskBmp = android.graphics.Bitmap.createBitmap(pixels, mW, mH, android.graphics.Bitmap.Config.ARGB_8888)
        return detectedType to maskBmp
    }


    // Preprocessing

    /**
     * Lọc box nhỏ bị box lớn bao phủ hoàn toàn.
     * IoU-NMS bỏ sót trường hợp này vì union bị chi phối bởi box lớn → IoU thấp.
     * Nếu diện tích giao / diện tích box_nhỏ > [containThreshold] → suppress box_nhỏ.
     */
    private fun suppressContained(
        boxes: List<Detection>,
        containThreshold: Float = 0.80f,
        minAreaRatio: Float = 0f
    ): List<Detection> {
        if (boxes.size <= 1) return boxes
        val suppress = BooleanArray(boxes.size)
        for (i in boxes.indices) {
            if (suppress[i]) continue
            val a = boxes[i]
            val areaA = (a.x2 - a.x1) * (a.y2 - a.y1)
            if (areaA <= 0f) { suppress[i] = true; continue }
            for (j in boxes.indices) {
                if (i == j || suppress[j]) continue
                val b = boxes[j]
                val areaB = (b.x2 - b.x1) * (b.y2 - b.y1)
                if (areaB <= 0f) continue
                // Kiểm tra A bị B bao phủ
                val interW = max(0f, min(a.x2, b.x2) - max(a.x1, b.x1))
                val interH = max(0f, min(a.y2, b.y2) - max(a.y1, b.y1))
                val inter = interW * interH
                if (inter / areaA > containThreshold && areaB > areaA && areaA / areaB >= minAreaRatio) {
                    suppress[i] = true
                    break
                }
            }
        }
        return boxes.filterIndexed { i, _ -> !suppress[i] }
    }

    private data class TensorInfo(
        val tensor: OnnxTensor,
        val ratio: Float,
        val padLeft: Float,
        val padTop: Float
    )


    // Debug preview

    /**
     * Tạo bitmap 640×1280 để debug:
     *   - Nửa trên: ảnh letterbox 640×640 bình thường (RGB, xám viền)
     *   - Nửa dưới: ảnh binarized 640×640 (Grayscale → Unsharp → Otsu)
     * Dùng trong OCR test mode để xem model thực sự "thấy" gì.
     */
    fun buildDebugPreviewBitmap(bitmap: Bitmap): Bitmap {
        val s = TARGET_SIZE
        val result = Bitmap.createBitmap(s, s * 2, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(result)
        // Label paint
        val lp = android.graphics.Paint().apply {
            color = android.graphics.Color.YELLOW
            textSize = 28f
            isAntiAlias = true
            setShadowLayer(3f, 1f, 1f, android.graphics.Color.BLACK)
        }

        // Nửa trên: Normal letterbox (RGB)
        val ratio = min(s.toFloat() / bitmap.width, s.toFloat() / bitmap.height)
        val nW = (bitmap.width  * ratio).toInt().coerceAtLeast(1)
        val nH = (bitmap.height * ratio).toInt().coerceAtLeast(1)
        val dw = ((s - nW) / 2f).toInt()
        val dh = ((s - nH) / 2f).toInt()
        val topBmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        android.graphics.Canvas(topBmp).also { c ->
            c.drawColor(android.graphics.Color.rgb(114, 114, 114))
            val scaled = Bitmap.createScaledBitmap(bitmap, nW, nH, true)
            c.drawBitmap(scaled, dw.toFloat(), dh.toFloat(), null)
            if (scaled !== bitmap) scaled.recycle()
        }
        canvas.drawBitmap(topBmp, 0f, 0f, null)
        topBmp.recycle()
        canvas.drawText("Normal (RGB letterbox)", 8f, 32f, lp)

        // Nửa dưới: Binarized (Grayscale → Unsharp → Otsu)
        val scaled2 = Bitmap.createScaledBitmap(bitmap, nW, nH, true)
        val pixels2 = IntArray(nW * nH)
        scaled2.getPixels(pixels2, 0, nW, 0, 0, nW, nH)
        if (scaled2 !== bitmap) scaled2.recycle()
        // Grayscale
        val gray = FloatArray(nW * nH) { i ->
            val px = pixels2[i]
            0.299f * Color.red(px) + 0.587f * Color.green(px) + 0.114f * Color.blue(px)
        }
        // Unsharp mask (radius=2)
        val r = 2
        val tmpH = FloatArray(nW * nH)
        for (row in 0 until nH) {
            var acc = 0f
            for (c in 0 until r) acc += gray[row * nW + c.coerceAtMost(nW - 1)]
            for (c in 0 until nW) {
                acc += gray[row * nW + (c + r).coerceAtMost(nW - 1)] -
                       gray[row * nW + (c - r - 1).coerceAtLeast(0)]
                tmpH[row * nW + c] = acc / (2 * r + 1)
            }
        }
        val blurred = FloatArray(nW * nH)
        for (col in 0 until nW) {
            var acc = 0f
            for (rr in 0 until r) acc += tmpH[rr.coerceAtMost(nH - 1) * nW + col]
            for (row in 0 until nH) {
                acc += tmpH[(row + r).coerceAtMost(nH - 1) * nW + col] -
                       tmpH[(row - r - 1).coerceAtLeast(0) * nW + col]
                blurred[row * nW + col] = acc / (2 * r + 1)
            }
        }
        for (i in gray.indices) gray[i] = (1.5f * gray[i] - 0.5f * blurred[i]).coerceIn(0f, 255f)
        // Otsu
        val hist = IntArray(256)
        for (v in gray) hist[v.toInt().coerceIn(0, 255)]++
        val total = gray.size.toFloat()
        var wB = 0f; var sumB = 0f; var maxBetween = 0f; var thresh = 128f
        val sumAll = (0..255).sumOf { it * hist[it] }.toFloat()
        var sumF = sumAll
        for (t in 0..255) {
            wB += hist[t]; if (wB == 0f) continue
            val wF = total - wB; if (wF == 0f) break
            sumB += t * hist[t]; sumF -= t * hist[t]
            val between = wB * wF * ((sumB / wB) - (sumF / wF)).let { it * it }
            if (between > maxBetween) { maxBetween = between; thresh = t.toFloat() }
        }
        // Build binary bitmap at original (nW×nH) then letterbox into 640×640
        val binBmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val binPixels = IntArray(s * s) { android.graphics.Color.rgb(114, 114, 114) }
        for (row in 0 until nH) {
            for (col in 0 until nW) {
                val v = if (gray[row * nW + col] > thresh) 255 else 0
                binPixels[(row + dh) * s + (col + dw)] = android.graphics.Color.rgb(v, v, v)
            }
        }
        binBmp.setPixels(binPixels, 0, s, 0, 0, s, s)
        canvas.drawBitmap(binBmp, 0f, s.toFloat(), null)
        binBmp.recycle()
        canvas.drawText("Binarized (Otsu+Unsharp)", 8f, s + 32f, lp)
        return result
    }

    /**
     * Letterbox bitmap → 640×640, pack thành ONNX input tensor [1, 3, 640, 640].
     *
     * Letterbox giữ nguyên tỉ lệ khung hình và pad phần còn lại bằng màu xám trung tính
     * (giá trị 114/255 ≈ 0.447), tương tự với cách PyTorch YOLOv8 xử lý khi training.
     *
     * Trả về TensorInfo chứa tensor (cần close sau khi dùng), scale ratio và padding
     * để ánh xạ ngược tọa độ về không gian ảnh gốc.
     */
    private fun buildInputTensor(
        bitmap: Bitmap,
        targetSize: Int = MODEL_TARGET_SIZE,
        reusableBuf: FloatArray? = null
    ): TensorInfo {
        val ratio = min(targetSize.toFloat() / bitmap.width, targetSize.toFloat() / bitmap.height)
        val newW = (bitmap.width * ratio).toInt().coerceAtLeast(1)
        val newH = (bitmap.height * ratio).toInt().coerceAtLeast(1)
        val dw = (targetSize - newW) / 2f
        val dh = (targetSize - newH) / 2f

        val scaled = Bitmap.createScaledBitmap(bitmap, newW, newH, true)
        val pixels = IntArray(newW * newH)
        scaled.getPixels(pixels, 0, newW, 0, 0, newW, newH)
        if (scaled !== bitmap) scaled.recycle()

        val grey = 114f / 255f
        val channelSize = targetSize * targetSize
        val totalSize = 3 * channelSize
        val dhi = dh.toInt(); val dwi = dw.toInt()
        val inv255 = 1f / 255f
        val ch2Offset = 2 * channelSize

        val tensor = if (reusableBuf != null && reusableBuf.size == totalSize) {
            synchronized(reusableBuf) {
                Arrays.fill(reusableBuf, grey)
                for (row in 0 until newH) {
                    val srcBase = row * newW
                    val dstBase = (row + dhi) * targetSize + dwi
                    for (col in 0 until newW) {
                        val px = pixels[srcBase + col]
                        val di = dstBase + col
                        reusableBuf[di]                = ((px ushr 16) and 0xFF) * inv255
                        reusableBuf[channelSize + di]  = ((px ushr 8)  and 0xFF) * inv255
                        reusableBuf[ch2Offset + di]    = (px and 0xFF)           * inv255
                    }
                }
                OnnxTensor.createTensor(
                    ortEnv, FloatBuffer.wrap(reusableBuf),
                    longArrayOf(1L, 3L, targetSize.toLong(), targetSize.toLong())
                )
            }
        } else {
            val floatArr = FloatArray(totalSize) { grey }
            for (row in 0 until newH) {
                val srcBase = row * newW
                val dstBase = (row + dhi) * targetSize + dwi
                for (col in 0 until newW) {
                    val px = pixels[srcBase + col]
                    val di = dstBase + col
                    floatArr[di]                = ((px ushr 16) and 0xFF) * inv255
                    floatArr[channelSize + di]  = ((px ushr 8)  and 0xFF) * inv255
                    floatArr[ch2Offset + di]    = (px and 0xFF)           * inv255
                }
            }
            OnnxTensor.createTensor(
                ortEnv, FloatBuffer.wrap(floatArr),
                longArrayOf(1L, 3L, targetSize.toLong(), targetSize.toLong())
            )
        }
        return TensorInfo(tensor, ratio, dw, dh)
    }

    // NMS

    private data class Detection(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val conf: Float)

    private fun nms(boxes: List<Detection>, iouThreshold: Float): List<Detection> {
        if (boxes.isEmpty()) return emptyList()
        val sorted = boxes.sortedByDescending { it.conf }.toMutableList()
        val keep   = mutableListOf<Detection>()
        while (sorted.isNotEmpty()) {
            val current = sorted.removeAt(0)
            keep.add(current)
            val iter = sorted.iterator()
            while (iter.hasNext()) {
                if (iou(current, iter.next()) > iouThreshold) iter.remove()
            }
        }
        return keep
    }

    private fun iou(a: Detection, b: Detection): Float {
        val xx1 = max(a.x1, b.x1); val yy1 = max(a.y1, b.y1)
        val xx2 = min(a.x2, b.x2); val yy2 = min(a.y2, b.y2)
        val inter = max(0f, xx2 - xx1) * max(0f, yy2 - yy1)
        val areaA = (a.x2 - a.x1) * (a.y2 - a.y1)
        val areaB = (b.x2 - b.x1) * (b.y2 - b.y1)
        return if (areaA + areaB - inter <= 0f) 0f else inter / (areaA + areaB - inter)
    }

}
