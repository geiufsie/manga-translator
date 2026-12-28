package com.mangatranslator.inpaint

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.util.Log
import com.mangatranslator.ocr.CpuTopologyDetector
import com.mangatranslator.util.copyAssetToFile
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * On-device pixel-level text stroke segmenter (`inpaint/text_segment_fp16.onnx`, 2.0 MB).
 * Runs on individual bubble crops letterboxed to 384x384 (RGB in 0..1) and returns a boolean
 * mask at the crop's native resolution.
 */
class TextSegmenter(private val context: Context) {

    companion object {
        private const val TAG = "BubbleInpaint"
        private const val ASSET_PATH = "inpaint/text_segment_fp16.onnx"
        private const val INPUT_SIZE = 384
        private const val PAD_GRAY = 114
        private const val PROB_THRESHOLD = 0.5f
    }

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
            Log.i(TAG, "TextSegmenter loaded (${modelFile.length() / 1024}KB, ${threads}T)")
            return created
        }
    }

    /**
     * Segments text strokes in [crop] and returns a `BooleanArray` of size `crop.width * crop.height`.
     */
    fun segment(crop: Bitmap): BooleanArray {
        val w = crop.width
        val h = crop.height
        if (w <= 0 || h <= 0) return BooleanArray(0)

        val ratio = min(INPUT_SIZE.toFloat() / w, INPUT_SIZE.toFloat() / h)
        val nw = max(1, (w * ratio).roundToInt()).coerceAtMost(INPUT_SIZE)
        val nh = max(1, (h * ratio).roundToInt()).coerceAtMost(INPUT_SIZE)
        val dw = (INPUT_SIZE - nw) / 2
        val dh = (INPUT_SIZE - nh) / 2

        val letterboxed = Bitmap.createBitmap(INPUT_SIZE, INPUT_SIZE, Bitmap.Config.ARGB_8888)
        val scaled = if (nw != w || nh != h) Bitmap.createScaledBitmap(crop, nw, nh, true) else crop
        try {
            Canvas(letterboxed).apply {
                drawColor(Color.rgb(PAD_GRAY, PAD_GRAY, PAD_GRAY))
                drawBitmap(scaled, dw.toFloat(), dh.toFloat(), null)
            }
        } finally {
            if (scaled !== crop && !scaled.isRecycled) scaled.recycle()
        }

        val planeSize = INPUT_SIZE * INPUT_SIZE
        val pixels = IntArray(planeSize)
        letterboxed.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
        letterboxed.recycle()

        val inputData = FloatArray(3 * planeSize)
        val inv255 = 1f / 255f
        for (i in 0 until planeSize) {
            val px = pixels[i]
            inputData[i] = ((px ushr 16) and 0xFF) * inv255
            inputData[planeSize + i] = ((px ushr 8) and 0xFF) * inv255
            inputData[2 * planeSize + i] = (px and 0xFF) * inv255
        }

        val prob384 = FloatArray(planeSize)
        val ortSession = getOrCreateSession()
        OnnxTensor.createTensor(
            ortEnv,
            FloatBuffer.wrap(inputData),
            longArrayOf(1, 3, INPUT_SIZE.toLong(), INPUT_SIZE.toLong())
        ).use { inputTensor ->
            ortSession.run(mapOf("input" to inputTensor)).use { result ->
                val outTensor = result[0] as OnnxTensor
                outTensor.floatBuffer.get(prob384, 0, planeSize)
            }
        }

        // Bilinearly un-letterbox valid [dh..dh+nh, dw..dw+nw] region back to (w, h)
        val outMask = BooleanArray(w * h)
        val scaleX = nw.toFloat() / w
        val scaleY = nh.toFloat() / h
        val maxVx = nw - 1
        val maxVy = nh - 1

        for (y in 0 until h) {
            val sy = ((y + 0.5f) * scaleY - 0.5f).coerceIn(0f, maxVy.toFloat())
            val y0 = sy.toInt()
            val y1 = min(y0 + 1, maxVy)
            val wy = sy - y0
            val wy0 = 1f - wy
            val row0 = (dh + y0) * INPUT_SIZE + dw
            val row1 = (dh + y1) * INPUT_SIZE + dw
            val dstRow = y * w
            for (x in 0 until w) {
                val sx = ((x + 0.5f) * scaleX - 0.5f).coerceIn(0f, maxVx.toFloat())
                val x0 = sx.toInt()
                val x1 = min(x0 + 1, maxVx)
                val wx = sx - x0
                val p00 = prob384[row0 + x0]
                val p01 = prob384[row0 + x1]
                val p10 = prob384[row1 + x0]
                val p11 = prob384[row1 + x1]
                val p = (p00 * (1f - wx) + p01 * wx) * wy0 + (p10 * (1f - wx) + p11 * wx) * wy
                outMask[dstRow + x] = p >= PROB_THRESHOLD
            }
        }
        return outMask
    }

    fun close() {
        synchronized(sessionLock) {
            try { session?.close() } catch (_: Exception) {}
            try { sessionOptions?.close() } catch (_: Exception) {}
            session = null
            sessionOptions = null
        }
    }
}
