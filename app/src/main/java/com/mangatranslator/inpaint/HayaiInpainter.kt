package com.mangatranslator.inpaint

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.mangatranslator.ocr.CpuTopologyDetector
import com.mangatranslator.util.copyAssetToFile
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * On-device Hayai Inpaint Nano FP16 engine (`inpaint/text_inpaint_fp16.onnx`, 5.0 MB).
 * Runs native-resolution 512x512 ROI crops over clustered text masks with neighbor-context
 * masking, optional B&W chroma snap, and 1px inner feathering.
 */
class HayaiInpainter(private val context: Context) {

    companion object {
        private const val TAG = "BubbleInpaint"
        private const val ASSET_PATH = "inpaint/text_inpaint_fp16.onnx"
        const val CROP_SIZE = 512
        const val MIN_CONTEXT = 72
    }

    data class InpaintStats(
        val roiPasses: Int,
        val inferMs: Long,
        val oversizedPasses: Int = 0,
        val maxRoiSide: Int = 0
    )

    private val ortEnv: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val sessionLock = Any()
    @Volatile private var session: OrtSession? = null
    @Volatile private var sessionOptions: OrtSession.SessionOptions? = null

    private fun getOrCreateSession(): OrtSession {
        session?.let { return it }
        synchronized(sessionLock) {
            session?.let { return it }
            val threads = CpuTopologyDetector.detect().bigCores.coerceIn(1, 4)
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(threads)
                setInterOpNumThreads(1)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            val modelFile = copyAssetToFile(context, ASSET_PATH)
            val created = ortEnv.createSession(modelFile.absolutePath, opts)
            sessionOptions = opts
            session = created
            Log.i(TAG, "HayaiInpainter loaded (${modelFile.length() / 1024}KB, ${threads}T)")
            return created
        }
    }

    /**
     * Inpaints all `true` pixels in [holeMask] directly into [canvasArgb] (width [w], height [h]).
     * Pixels outside [holeMask] remain bit-exact untouched.
     */
    fun inpaintRegionsInPlace(
        canvasArgb: IntArray,
        holeMask: BooleanArray,
        w: Int,
        h: Int,
        bwSnap: Boolean = true,
        bubbleBounds: List<InpaintMaskOps.RoiBox> = emptyList()
    ): InpaintStats {
        var anyHole = false
        for (m in holeMask) {
            if (m) {
                anyHole = true
                break
            }
        }
        if (!anyHole || w <= 0 || h <= 0) return InpaintStats(0, 0L)

        val isBwPage = bwSnap && InpaintMaskOps.isGrayscalePage(canvasArgb)

        // Reflect-pad tiny pages (< 512) so native 512x512 crops always exist cleanly
        val cw = max(w, CROP_SIZE)
        val ch = max(h, CROP_SIZE)
        val paddedCanvas: IntArray
        val remaining: BooleanArray
        if (cw != w || ch != h) {
            paddedCanvas = IntArray(cw * ch)
            remaining = BooleanArray(cw * ch)
            for (y in 0 until ch) {
                val sy = reflectIndex(y, h)
                val srcRow = sy * w
                val dstRow = y * cw
                for (x in 0 until cw) {
                    val sx = reflectIndex(x, w)
                    paddedCanvas[dstRow + x] = canvasArgb[srcRow + sx]
                    if (y < h && x < w) {
                        remaining[dstRow + x] = holeMask[srcRow + sx]
                    }
                }
            }
        } else {
            paddedCanvas = canvasArgb
            remaining = holeMask.copyOf()
        }

        val clustering = InpaintMaskOps.clusterMaskRois(
            remaining,
            cw,
            ch,
            CROP_SIZE,
            MIN_CONTEXT,
            sameBubbleBounds = bubbleBounds
        )
        val labels = clustering.labels
        val clusters = clustering.clusters
        if (clusters.isEmpty()) return InpaintStats(0, 0L)

        val maxNativeSpan = CROP_SIZE - 2 * MIN_CONTEXT
        var inferMsTotal = 0L
        var oversizedPasses = 0
        var maxRoiSide = 0

        for (cluster in clusters) {
            val box = cluster.box
            val bw = box.width
            val bh = box.height
            val cx = (box.x0 + box.x1) / 2
            val cy = (box.y0 + box.y1) / 2
            val ownIdSet = cluster.componentIds

            val x0: Int
            val y0: Int
            val rw: Int
            val rh: Int
            val isNative = bw <= maxNativeSpan && bh <= maxNativeSpan
            if (isNative) {
                x0 = (cx - CROP_SIZE / 2).coerceIn(0, cw - CROP_SIZE)
                y0 = (cy - CROP_SIZE / 2).coerceIn(0, ch - CROP_SIZE)
                rw = CROP_SIZE
                rh = CROP_SIZE
            } else {
                val side = min(max(bw, bh) + 2 * MIN_CONTEXT, max(cw, ch))
                x0 = (cx - side / 2).coerceIn(0, max(0, cw - side))
                y0 = (cy - side / 2).coerceIn(0, max(0, ch - side))
                rw = min(cw - x0, side)
                rh = min(ch - y0, side)
            }

            val roiLen = rw * rh
            val cropPixels = IntArray(roiLen)
            val cropCtxMask = BooleanArray(roiLen)
            val cropOwnMask = BooleanArray(roiLen)

            for (ry in 0 until rh) {
                val srcRow = (y0 + ry) * cw + x0
                val dstRow = ry * rw
                for (rx in 0 until rw) {
                    val sIdx = srcRow + rx
                    val dIdx = dstRow + rx
                    cropPixels[dIdx] = paddedCanvas[sIdx]
                    cropCtxMask[dIdx] = remaining[sIdx]
                    val lbl = labels[sIdx]
                    if (lbl != 0 && containsId(ownIdSet, lbl)) {
                        cropOwnMask[dIdx] = true
                    }
                }
            }

            val predPixels: IntArray
            if (isNative) {
                if (CROP_SIZE > maxRoiSide) maxRoiSide = CROP_SIZE
                val (pred, ms) = infer512(cropPixels, cropCtxMask)
                inferMsTotal += ms
                predPixels = pred
            } else {
                oversizedPasses++
                val roiMax = max(rw, rh)
                if (roiMax > maxRoiSide) maxRoiSide = roiMax
                // Oversized cluster (> 368px): resize to 512, infer, resize back
                val srcBmp = Bitmap.createBitmap(cropPixels, rw, rh, Bitmap.Config.ARGB_8888)
                val sqBmp = Bitmap.createScaledBitmap(srcBmp, CROP_SIZE, CROP_SIZE, true)
                srcBmp.recycle()
                val sqPixels = IntArray(CROP_SIZE * CROP_SIZE)
                sqBmp.getPixels(sqPixels, 0, CROP_SIZE, 0, 0, CROP_SIZE, CROP_SIZE)
                sqBmp.recycle()

                val sqMask = resizeMaskNearest(cropCtxMask, rw, rh, CROP_SIZE, CROP_SIZE)
                val (predSq, ms) = infer512(sqPixels, sqMask)
                inferMsTotal += ms

                val predSqBmp = Bitmap.createBitmap(predSq, CROP_SIZE, CROP_SIZE, Bitmap.Config.ARGB_8888)
                val predBackBmp = Bitmap.createScaledBitmap(predSqBmp, rw, rh, true)
                predSqBmp.recycle()
                predPixels = IntArray(roiLen)
                predBackBmp.getPixels(predPixels, 0, rw, 0, 0, rw, rh)
                predBackBmp.recycle()
            }

            if (isBwPage) {
                for (i in predPixels.indices) {
                    val gray = InpaintMaskOps.pixelLuma(predPixels[i]).coerceIn(0, 255)
                    predPixels[i] = (0xFF shl 24) or (gray shl 16) or (gray shl 8) or gray
                }
            }

            InpaintMaskOps.compositeInnerFeathered(cropPixels, predPixels, cropOwnMask, rw, rh)

            // Commit updated pixels back to canvas and clear committed mask from remaining
            for (ry in 0 until rh) {
                val dstRow = (y0 + ry) * cw + x0
                val srcRow = ry * rw
                for (rx in 0 until rw) {
                    val dIdx = dstRow + rx
                    val sIdx = srcRow + rx
                    if (cropOwnMask[sIdx]) {
                        paddedCanvas[dIdx] = cropPixels[sIdx]
                        remaining[dIdx] = false
                    }
                }
            }
        }

        if (paddedCanvas !== canvasArgb) {
            for (y in 0 until h) {
                System.arraycopy(paddedCanvas, y * cw, canvasArgb, y * w, w)
            }
        }
        return InpaintStats(clusters.size, inferMsTotal, oversizedPasses, maxRoiSide)
    }

    private fun infer512(rgbArgb512: IntArray, mask512: BooleanArray): Pair<IntArray, Long> {
        val planeSize = CROP_SIZE * CROP_SIZE
        val imgData = FloatArray(3 * planeSize)
        val maskData = FloatArray(planeSize)
        val inv255 = 1f / 255f

        for (i in 0 until planeSize) {
            val px = rgbArgb512[i]
            imgData[i] = ((px ushr 16) and 0xFF) * inv255
            imgData[planeSize + i] = ((px ushr 8) and 0xFF) * inv255
            imgData[2 * planeSize + i] = (px and 0xFF) * inv255
            maskData[i] = if (mask512[i]) 1f else 0f
        }

        val outFloat = FloatArray(3 * planeSize)
        val ortSession = getOrCreateSession()
        val t0 = SystemClock.uptimeMillis()
        OnnxTensor.createTensor(
            ortEnv,
            FloatBuffer.wrap(imgData),
            longArrayOf(1, 3, CROP_SIZE.toLong(), CROP_SIZE.toLong())
        ).use { imgTensor ->
            OnnxTensor.createTensor(
                ortEnv,
                FloatBuffer.wrap(maskData),
                longArrayOf(1, 1, CROP_SIZE.toLong(), CROP_SIZE.toLong())
            ).use { maskTensor ->
                ortSession.run(mapOf("img" to imgTensor, "hole_mask" to maskTensor)).use { result ->
                    val outTensor = result[0] as OnnxTensor
                    outTensor.floatBuffer.get(outFloat, 0, 3 * planeSize)
                }
            }
        }
        val elapsedMs = SystemClock.uptimeMillis() - t0

        val outArgb = IntArray(planeSize)
        for (i in 0 until planeSize) {
            val r = (outFloat[i] * 255f).roundToInt().coerceIn(0, 255)
            val g = (outFloat[planeSize + i] * 255f).roundToInt().coerceIn(0, 255)
            val b = (outFloat[2 * planeSize + i] * 255f).roundToInt().coerceIn(0, 255)
            outArgb[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return outArgb to elapsedMs
    }

    fun close() {
        synchronized(sessionLock) {
            try { session?.close() } catch (_: Exception) {}
            try { sessionOptions?.close() } catch (_: Exception) {}
            session = null
            sessionOptions = null
        }
    }

    private fun containsId(ids: IntArray, target: Int): Boolean {
        for (id in ids) if (id == target) return true
        return false
    }

    private fun reflectIndex(idx: Int, limit: Int): Int {
        if (limit <= 1) return 0
        var i = idx
        while (i < 0 || i >= limit) {
            if (i < 0) i = -i
            if (i >= limit) i = 2 * limit - 2 - i
        }
        return i
    }

    private fun resizeMaskNearest(src: BooleanArray, sw: Int, sh: Int, dw: Int, dh: Int): BooleanArray {
        val dst = BooleanArray(dw * dh)
        val scaleX = sw.toFloat() / dw
        val scaleY = sh.toFloat() / dh
        for (y in 0 until dh) {
            val sy = (y * scaleY).toInt().coerceIn(0, sh - 1)
            val sRow = sy * sw
            val dRow = y * dw
            for (x in 0 until dw) {
                val sx = (x * scaleX).toInt().coerceIn(0, sw - 1)
                dst[dRow + x] = src[sRow + sx]
            }
        }
        return dst
    }
}
