package com.mangatranslator.ocr

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.nio.FloatBuffer
import java.util.Collections
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Fast, lightweight on-device Japanese manga OCR engine powered by
 * `muscgab/manga-ocr-charspot-small` (11M params, single-pass ONNX — no autoregressive decoder).
 *
 * Pre-optimized `model.onnx` is loaded lazily with `OptLevel.NO_OPT` to avoid ORT 1.20.0 ARM64
 * graph-transformer crashes on nested `If`/`Loop` subgraphs while preserving full accuracy.
 */
class CharspotOcrEngine(private val context: Context) {

    companion object {
        private const val TAG = "CharspotOcrEngine"
        private const val ASSET_DIR = "jp-ocr-fast"
        private const val MODEL_ASSET = "$ASSET_DIR/charspot_small.onnx"
        private const val VOCAB_ASSET = "$ASSET_DIR/charspot_vocab.json"

        internal const val CELL = 16
        internal const val BUDGET = 256
        internal const val N_CLS = 6818

        internal fun detectOptimalThreads(maxThreads: Int = 4): Int =
            CpuTopologyDetector.optimalThreads(minThreads = 2, maxThreads = maxThreads)

        /**
         * Largest scale whose 14-px reference grid fits within [budget] cells,
         * returned as `(pixelScale, gridH, gridW)` where output dims are `(gridH * 16, gridW * 16)`.
         */
        internal fun padGrid(height: Int, width: Int, budget: Int = BUDGET): Triple<Double, Int, Int> {
            val safeH = height.coerceAtLeast(1)
            val safeW = width.coerceAtLeast(1)
            var lo = 1e-4
            var hi = 1000.0
            repeat(60) {
                val mid = (lo + hi) * 0.5
                val cells = ceil(safeH * mid / 14.0).toInt() * ceil(safeW * mid / 14.0).toInt()
                if (cells <= budget) lo = mid else hi = mid
            }
            val scale = lo * CELL / 14.0
            val gh = ceil(safeH * lo / 14.0).toInt().coerceAtLeast(1)
            val gw = ceil(safeW * lo / 14.0).toInt().coerceAtLeast(1)
            return Triple(scale, gh, gw)
        }

        /** Build class-index -> character table matching `core.load_vocab` (`6818 + 12` `!?` combos). */
        internal fun buildVocabTable(characters: List<String>, nCls: Int = N_CLS): List<String> {
            val table = ArrayList<String>(nCls + 12)
            table.addAll(characters)
            while (table.size < nCls) table.add("")
            val punct = charArrayOf('!', '?')
            for (a in punct) for (b in punct) table.add("$a$b")
            for (a in punct) for (b in punct) for (c in punct) table.add("$a$b$c")
            return table
        }

        internal fun medianByte(values: IntArray, count: Int): Float {
            if (count <= 0) return 255f
            val copy = values.copyOf(count)
            copy.sort()
            val mid = count / 2
            return if (count % 2 == 1) copy[mid].toFloat() else ((copy[mid - 1] + copy[mid]) / 2).toFloat()
        }

        internal fun decodeOutput(order: LongArray, ids: LongArray, vocabTable: List<String>): String {
            if (order.isEmpty()) return ""
            val sb = StringBuilder(order.size)
            for (k in order) {
                val pos = k.toInt()
                if (pos in ids.indices) {
                    val clsIdx = ids[pos].toInt()
                    if (clsIdx in vocabTable.indices) {
                        sb.append(vocabTable[clsIdx])
                    }
                }
            }
            return sb.toString()
        }
    }

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val sessionLock = Mutex()

    @Volatile
    private var session: OrtSession? = null

    @Volatile
    private var vocabTable: List<String>? = null

    private fun ensureAssetFile(assetPath: String, outFile: File): File {
        outFile.parentFile?.mkdirs()
        val assetLen = runCatching {
            context.assets.openFd(assetPath).use { it.length }
        }.getOrDefault(-1L)
        if (outFile.exists() && outFile.length() > 0L && (assetLen < 0L || outFile.length() == assetLen)) {
            return outFile
        }
        val tmp = File(outFile.parentFile, "${outFile.name}.tmp")
        context.assets.open(assetPath).use { input ->
            tmp.outputStream().use { output -> input.copyTo(output) }
        }
        if (outFile.exists()) outFile.delete()
        tmp.renameTo(outFile)
        return outFile
    }

    private fun ensureInitializedLocked(): Pair<OrtSession, List<String>> {
        val existingSess = session
        val existingVocab = vocabTable
        if (existingSess != null && existingVocab != null) {
            return existingSess to existingVocab
        }

        val dir = File(context.filesDir, ASSET_DIR)
        File(context.filesDir, "charspot_small").takeIf { it.exists() }?.deleteRecursively()
        val vocabFile = ensureAssetFile(VOCAB_ASSET, File(dir, "charspot_vocab.json"))
        val modelFile = ensureAssetFile(MODEL_ASSET, File(dir, "charspot_small.onnx"))

        val table = existingVocab ?: run {
            val arr = JSONObject(vocabFile.readText(Charsets.UTF_8)).getJSONArray("characters")
            val chars = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) chars.add(arr.getString(i))
            buildVocabTable(chars, N_CLS).also { vocabTable = it }
        }

        val intraThreads = detectOptimalThreads()
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(intraThreads)
            setInterOpNumThreads(1)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setCPUArenaAllocator(true)
            setMemoryPatternOptimization(true)
            addConfigEntry("session.set_denormal_as_zero", "1")
        }
        val created = env.createSession(modelFile.absolutePath, opts)
        session = created
        Log.i(TAG, "Loaded charspot-small ONNX (${modelFile.length() / 1024 / 1024} MB, threads=$intraThreads, ALL_OPT)")
        return created to table
    }

    private fun runSingleLocked(sess: OrtSession, table: List<String>, bmp: Bitmap): String {
        if (bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) return ""
        val w = bmp.width
        val h = bmp.height
        val (scale, gh, gw) = padGrid(h, w)
        val padH = gh * CELL
        val padW = gw * CELL
        val rw = (w * scale).roundToInt().coerceIn(1, padW)
        val rh = (h * scale).roundToInt().coerceIn(1, padH)

        val resized = if (rw == w && rh == h) bmp else Bitmap.createScaledBitmap(bmp, rw, rh, true)
        val pixels = IntArray(rw * rh)
        resized.getPixels(pixels, 0, rw, 0, 0, rw, rh)
        if (resized !== bmp) resized.recycle()

        val borderCount = rw * 2 + rh * 2
        val br = IntArray(borderCount)
        val bg = IntArray(borderCount)
        val bb = IntArray(borderCount)
        var bi = 0
        for (x in 0 until rw) {
            val pTop = pixels[x]
            br[bi] = (pTop ushr 16) and 0xFF; bg[bi] = (pTop ushr 8) and 0xFF; bb[bi] = pTop and 0xFF; bi++
            val pBot = pixels[(rh - 1) * rw + x]
            br[bi] = (pBot ushr 16) and 0xFF; bg[bi] = (pBot ushr 8) and 0xFF; bb[bi] = pBot and 0xFF; bi++
        }
        for (y in 0 until rh) {
            val pLeft = pixels[y * rw]
            br[bi] = (pLeft ushr 16) and 0xFF; bg[bi] = (pLeft ushr 8) and 0xFF; bb[bi] = pLeft and 0xFF; bi++
            val pRight = pixels[y * rw + (rw - 1)]
            br[bi] = (pRight ushr 16) and 0xFF; bg[bi] = (pRight ushr 8) and 0xFF; bb[bi] = pRight and 0xFF; bi++
        }
        val medR = medianByte(br, bi)
        val medG = medianByte(bg, bi)
        val medB = medianByte(bb, bi)

        val planeSize = padH * padW
        val nchw = FloatArray(3 * planeSize)
        nchw.fill(medR, 0, planeSize)
        nchw.fill(medG, planeSize, 2 * planeSize)
        nchw.fill(medB, 2 * planeSize, 3 * planeSize)

        for (y in 0 until rh) {
            val srcRow = y * rw
            val dstRow = y * padW
            for (x in 0 until rw) {
                val px = pixels[srcRow + x]
                val idx = dstRow + x
                nchw[idx] = ((px ushr 16) and 0xFF).toFloat()
                nchw[planeSize + idx] = ((px ushr 8) and 0xFF).toFloat()
                nchw[2 * planeSize + idx] = (px and 0xFF).toFloat()
            }
        }

        val shape = longArrayOf(1L, 3L, padH.toLong(), padW.toLong())
        OnnxTensor.createTensor(env, FloatBuffer.wrap(nchw), shape).use { inputTensor ->
            sess.run(Collections.singletonMap("img", inputTensor)).use { result ->
                val ids = result[2].value as LongArray
                val order = result[3].value as LongArray
                return decodeOutput(order, ids, table)
            }
        }
    }

    suspend fun recognize(bitmap: Bitmap): String = withContext(Dispatchers.Default) {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return@withContext ""
        sessionLock.withLock {
            try {
                val (sess, table) = ensureInitializedLocked()
                runSingleLocked(sess, table, bitmap)
            } catch (e: Exception) {
                Log.e(TAG, "Charspot OCR failed: ${e.message}", e)
                ""
            }
        }
    }

    suspend fun recognizeBatch(
        bitmaps: List<Bitmap>,
        onProgress: ((done: Int, total: Int) -> Unit)? = null
    ): List<String> = withContext(Dispatchers.Default) {
        if (bitmaps.isEmpty()) return@withContext emptyList()
        sessionLock.withLock {
            try {
                val (sess, table) = ensureInitializedLocked()
                val total = bitmaps.size
                bitmaps.mapIndexed { idx, bmp ->
                    try {
                        runSingleLocked(sess, table, bmp)
                    } catch (e: Exception) {
                        Log.e(TAG, "Charspot OCR crop failed: ${e.message}")
                        ""
                    } finally {
                        onProgress?.invoke(idx + 1, total)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Charspot OCR batch init failed: ${e.message}", e)
                List(bitmaps.size) { "" }
            }
        }
    }

    /** Release native ORT session when switching back to Hayai ONNX or EN/CN-only mode. */
    fun releaseSession() {
        val old = session
        session = null
        runCatching { old?.close() }
    }

    fun close() {
        releaseSession()
    }
}
