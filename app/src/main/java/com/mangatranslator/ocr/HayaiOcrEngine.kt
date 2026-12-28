package com.mangatranslator.ocr

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Japanese Manga/Visual-Novel OCR engine powered by Hayai OCR v2.7 Supernova (INT8 ONNX).
 *
 * Uses the verified CPU MLAS INT8 configuration on-device:
 *  - Single ORT session pinned to big-core intra-op threads (up to 5) with CPU arena + `set_denormal_as_zero=1`
 *  - Edge-density-aware NaFlex Smart Patch selection (`128` / `192` / `256` patches)
 *  - Bucketed batching (`BATCH_SIZE = 8`) sorting crops by area within each patch tier
 *  - Reusable direct `LongBuffer` decode inputs + consecutive 4-gram anti-repeat early cutoff
 */
class HayaiOcrEngine(private val context: Context) {

    companion object {
        private const val TAG = "HayaiOCR"
        private const val ASSET_DIR = "jp-ocr-accurate"
        private const val PREFILL_ASSET = "$ASSET_DIR/hayai_prefill_int8.onnx"
        private const val DECODE_ASSET = "$ASSET_DIR/hayai_decode_int8.onnx"
        private const val CONFIG_ASSET = "$ASSET_DIR/hayai_onnx_config.json"
        private const val TOKENIZER_ASSET = "$ASSET_DIR/tokenizer.json"
        private const val POS_EMBED_ASSET = "$ASSET_DIR/pos_embedding.npy"

        const val DEFAULT_BATCH_SIZE = 8
        private const val DEFAULT_MAX_NEW_TOKENS = 96

        val INTRA_OP_THREADS: Int = detectOptimalThreads()

        private fun detectOptimalThreads(): Int {
            val topo = CpuTopologyDetector.detect()
            val threads = topo.bigCores.coerceIn(2, 5)
            Log.i(TAG, "CPU detected: total=${topo.totalCores}, bigCores=${topo.bigCores} (${topo.source}) -> intraOpThreads=$threads, batchSize=$DEFAULT_BATCH_SIZE")
            return threads
        }

        internal fun selectPatchTier(area: Int, edgeFrac: Double): Int = when {
            area <= 35_000 && edgeFrac < 0.11 -> 128
            area <= 52_000 && edgeFrac < 0.085 -> 128
            area <= 40_000 && edgeFrac >= 0.14 -> 256
            area <= 75_000 && edgeFrac >= 0.17 -> 256
            area <= 75_000 -> 192
            else -> 256
        }

        /**
         * Fast pre-OCR filter for outside-bubble text boxes: rejects razor-thin panel borders
         * (e.g. 13x472, 2x431) that waste a full Hayai OCR batch only to output "...".
         */
        internal fun isPlausibleOutsideTextRect(width: Int, height: Int): Boolean {
            if (width <= 0 || height <= 0) return false
            val minDim = min(width, height)
            val maxDim = max(width, height)
            if (minDim < 18 || maxDim < 22) return false
            return maxDim.toFloat() / minDim.toFloat() <= 14f
        }

        /**
         * Slices a contiguous `[layers, curB, innerStride]` float buffer along axis 1 (batch)
         * keeping only the indices in [keepSlots], returning `[layers, keepSlots.size, innerStride]`.
         */
        internal fun compactAxis1FloatArray(
            src: FloatBuffer,
            layers: Int,
            curB: Int,
            innerStride: Int,
            keepSlots: IntArray
        ): FloatArray {
            val newB = keepSlots.size
            val dst = FloatArray(layers * newB * innerStride)
            val layerStrideSrc = curB * innerStride
            val layerStrideDst = newB * innerStride
            val dup = src.duplicate()
            for (l in 0 until layers) {
                val srcLayerBase = l * layerStrideSrc
                val dstLayerBase = l * layerStrideDst
                for (k in 0 until newB) {
                    val slot = keepSlots[k]
                    dup.position(srcLayerBase + slot * innerStride)
                    dup.get(dst, dstLayerBase + k * innerStride, innerStride)
                }
            }
            return dst
        }

        /** Compute NaFlex target dimensions `(targetH, targetW, nh, nw)` matching `inference_onnx.py`. */
        internal fun naflexTargetSize(
            height: Int,
            width: Int,
            maxPatches: Int,
            patchSize: Int,
            minPatches: Int,
            maxScale: Double
        ): IntArray {
            val h = max(1, height)
            val w = max(1, width)
            var scaleMin = 1e-5
            var scaleMax = maxScale
            while ((scaleMax - scaleMin) >= 1e-5) {
                val scale = 0.5 * (scaleMin + scaleMax)
                val th = max(patchSize, ceil(h * scale / patchSize).toInt() * patchSize)
                val tw = max(patchSize, ceil(w * scale / patchSize).toInt() * patchSize)
                if ((th / patchSize) * (tw / patchSize) <= maxPatches) {
                    scaleMin = scale
                } else {
                    scaleMax = scale
                }
            }
            var th = max(patchSize, ceil(h * scaleMin / patchSize).toInt() * patchSize)
            var tw = max(patchSize, ceil(w * scaleMin / patchSize).toInt() * patchSize)
            var nh = th / patchSize
            var nw = tw / patchSize

            if (nh * nw < minPatches) {
                var sMin = scaleMin
                var sMax = 100.0
                val targetMin = min(minPatches, maxPatches)
                while ((sMax - sMin) >= 1e-5) {
                    val s = 0.5 * (sMin + sMax)
                    th = max(patchSize, ceil(h * s / patchSize).toInt() * patchSize)
                    tw = max(patchSize, ceil(w * s / patchSize).toInt() * patchSize)
                    if ((th / patchSize) * (tw / patchSize) <= targetMin) {
                        sMin = s
                    } else {
                        sMax = s
                    }
                }
                th = max(patchSize, ceil(h * sMin / patchSize).toInt() * patchSize)
                tw = max(patchSize, ceil(w * sMin / patchSize).toInt() * patchSize)
                nh = th / patchSize
                nw = tw / patchSize
            }
            return intArrayOf(th, tw, nh, nw)
        }

        internal fun hasConsecutiveFourGramRepeat(seq: List<Int>): Boolean {
            val len = seq.size
            return len >= 8 &&
                seq[len - 1] == seq[len - 5] &&
                seq[len - 2] == seq[len - 6] &&
                seq[len - 3] == seq[len - 7] &&
                seq[len - 4] == seq[len - 8]
        }

        /** Parse a binary float32 `.npy` buffer `[rows, cols]` into `(data, intArrayOf(rows, cols))`. */
        internal fun parseNpyFloatArray(bytes: ByteArray): Pair<FloatArray, IntArray> {
            require(bytes.size >= 10 && bytes[0] == 0x93.toByte() && bytes[1] == 'N'.code.toByte()) {
                "Invalid .npy header"
            }
            val major = bytes[6].toInt() and 0xFF
            val (headerLen, headerStart) = if (major == 1) {
                val len = ((bytes[9].toInt() and 0xFF) shl 8) or (bytes[8].toInt() and 0xFF)
                len to 10
            } else {
                val len = ByteBuffer.wrap(bytes, 8, 4).order(ByteOrder.LITTLE_ENDIAN).int
                len to 12
            }
            val dataOffset = headerStart + headerLen
            val header = String(bytes, headerStart, headerLen, Charsets.US_ASCII)
            val m = Regex("""'shape':\s*\((\d+),\s*(\d+)""").find(header)
                ?: error("Unsupported .npy shape header: $header")
            val rows = m.groupValues[1].toInt()
            val cols = m.groupValues[2].toInt()
            val floats = FloatArray(rows * cols)
            ByteBuffer.wrap(bytes, dataOffset, floats.size * 4)
                .order(ByteOrder.LITTLE_ENDIAN)
                .asFloatBuffer()
                .get(floats)
            return floats to intArrayOf(rows, cols)
        }

        /** Inverse byte-level BPE unicode mapping used by GPT2/Qwen tokenizers. */
        private fun buildByteLevelReverseMap(): Map<Char, Byte> {
            val bs = ArrayList<Int>(256)
            for (b in 33..126) bs.add(b)
            for (b in 161..172) bs.add(b)
            for (b in 174..255) bs.add(b)
            val cs = ArrayList<Int>(bs)
            var n = 0
            for (b in 0..255) {
                if (b !in bs) {
                    bs.add(b)
                    cs.add(256 + n)
                    n++
                }
            }
            val map = HashMap<Char, Byte>(256)
            for (i in bs.indices) {
                map[cs[i].toChar()] = bs[i].toByte()
            }
            return map
        }
    }

    private data class PreparedCrop(
        val patches: FloatArray,
        val nh: Int,
        val nw: Int
    )

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val sessionLock = Mutex()

    private val bosId: Long
    private val eosId: Long
    private val padId: Long
    private val patchSize: Int
    private val minPatches: Int
    private val maxScale: Double
    private val padMultiple: Int

    private val posSide: Int
    private val posDim: Int
    private val posGrid: FloatArray
    private val posCache = HashMap<Int, FloatArray>()

    private val idToToken: Map<Int, String>
    private val unicodeToByte: Map<Char, Byte>

    private val prefillFile: File
    private val decodeFile: File

    private var prefillSess: OrtSession? = null
    private var decodeSess: OrtSession? = null

    init {
        val t0 = System.nanoTime()
        val cfg = JSONObject(context.assets.open(CONFIG_ASSET).bufferedReader(Charsets.UTF_8).readText())
        bosId = cfg.getLong("bos_token_id")
        eosId = cfg.getLong("eos_token_id")
        padId = cfg.getLong("pad_token_id")
        patchSize = cfg.getInt("patch_size")
        minPatches = cfg.getInt("min_patches")
        maxScale = cfg.getDouble("max_scale")
        padMultiple = cfg.getInt("pad_to_multiple_of")

        val posBytes = context.assets.open(POS_EMBED_ASSET).use { it.readBytes() }
        val (pData, pShape) = parseNpyFloatArray(posBytes)
        posSide = sqrt(pShape[0].toDouble()).roundToInt()
        posDim = pShape[1]
        posGrid = pData

        idToToken = loadTokenizerVocab()
        unicodeToByte = buildByteLevelReverseMap()

        cleanupLegacyMangaOcrFiles()
        prefillFile = ensureModelFile(PREFILL_ASSET)
        decodeFile = ensureModelFile(DECODE_ASSET)
        openSessionsLocked()

        val loadMs = (System.nanoTime() - t0) / 1_000_000.0
        Log.i(TAG, "Loaded Hayai v2.7 INT8 in ${"%.1f".format(loadMs)}ms (threads=$INTRA_OP_THREADS)")
    }

    private fun openSessionsLocked() {
        if (prefillSess != null && decodeSess != null) return
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(INTRA_OP_THREADS)
            setInterOpNumThreads(1)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setCPUArenaAllocator(true)
            setMemoryPatternOptimization(true)
            addConfigEntry("session.set_denormal_as_zero", "1")
        }
        try {
            prefillSess = env.createSession(prefillFile.absolutePath, opts)
            decodeSess = env.createSession(decodeFile.absolutePath, opts)
            prewarmPosCacheLocked()
            Log.i(TAG, "Opened Hayai sessions (threads=$INTRA_OP_THREADS, batch=$DEFAULT_BATCH_SIZE)")
        } finally {
            opts.close()
        }
    }

    private fun prewarmPosCacheLocked() {
        val common = intArrayOf(
            8, 12, 8, 16, 10, 12, 10, 16, 12, 12, 12, 16, 14, 14, 16, 12, 16, 16
        )
        var idx = 0
        while (idx + 1 < common.size) {
            getPosEmbed(common[idx], common[idx + 1])
            idx += 2
        }
    }

    /** Release native ORT sessions when OCR backend switches to Charspot or EN/CN-only mode. */
    fun releaseSessions() {
        runCatching { prefillSess?.close() }
        runCatching { decodeSess?.close() }
        prefillSess = null
        decodeSess = null
        posCache.clear()
        Log.i(TAG, "Hayai sessions released")
    }

    fun close() {
        releaseSessions()
    }

    /** Single-crop convenience OCR (for VN lines, individual bubbles, or fallback calls). */
    suspend fun recognize(bitmap: Bitmap): String {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return ""
        return recognizeBatch(listOf(bitmap)).firstOrNull().orEmpty()
    }

    /**
     * Recognize multiple crops on a page using edge-aware smart patch bucketing (`128/192/256`)
     * and ONNX batching up to [batchSize] (default `8`). Preserves input order.
     */
    suspend fun recognizeBatch(
        bitmaps: List<Bitmap>,
        batchSize: Int = DEFAULT_BATCH_SIZE,
        maxNewTokens: Int = DEFAULT_MAX_NEW_TOKENS,
        onProgress: ((done: Int, total: Int) -> Unit)? = null
    ): List<String> {
        if (bitmaps.isEmpty()) return emptyList()
        return sessionLock.withLock {
            openSessionsLocked()
            val validIndices = bitmaps.indices.filter { idx ->
                val b = bitmaps[idx]
                !b.isRecycled && b.width > 0 && b.height > 0
            }
            if (validIndices.isEmpty()) return@withLock List(bitmaps.size) { "" }

            val buckets = LinkedHashMap<Int, MutableList<Pair<Int, Bitmap>>>()
            for (idx in validIndices) {
                val bmp = bitmaps[idx]
                val mp = selectSmartMaxPatches(bmp)
                buckets.getOrPut(mp) { ArrayList() }.add(idx to bmp)
            }

            val out = Array(bitmaps.size) { "" }
            val totalValid = validIndices.size
            var completed = 0
            for ((mp, items) in buckets) {
                // Sort by area inside bucket to minimize right-padding inside ONNX batch
                items.sortBy { (_, b) -> b.width * b.height }
                var start = 0
                while (start < items.size) {
                    val end = min(start + batchSize.coerceAtLeast(1), items.size)
                    val chunk = items.subList(start, end)
                    val chunkTexts = runBatchLocked(chunk.map { it.second }, mp, maxNewTokens)
                    for (k in chunk.indices) {
                        out[chunk[k].first] = chunkTexts[k]
                    }
                    completed += chunk.size
                    onProgress?.invoke(completed, totalValid)
                    start = end
                }
            }
            out.toList()
        }
    }

    /** Measure fast (<0.1ms) sampled spatial edge density to keep 256p for tiny dense kanji. */
    private fun selectSmartMaxPatches(bmp: Bitmap): Int {
        val width = bmp.width
        val height = bmp.height
        val area = width * height
        var edgeHits = 0
        var samples = 0
        if (height > 4 && width > 4) {
            val rowBuf = IntArray(width)
            val prevBuf = IntArray(width)
            for (y in 2 until (height - 2) step 2) {
                bmp.getPixels(rowBuf, 0, width, 0, y, width, 1)
                if (y > 2) {
                    bmp.getPixels(prevBuf, 0, width, 0, y - 2, width, 1)
                    for (x in 2 until (width - 2) step 2) {
                        val c = rowBuf[x]
                        val cl = rowBuf[x - 2]
                        val cu = prevBuf[x]
                        val lum = ((c ushr 16) and 0xFF) * 77 + ((c ushr 8) and 0xFF) * 150 + (c and 0xFF) * 29
                        val lumL = ((cl ushr 16) and 0xFF) * 77 + ((cl ushr 8) and 0xFF) * 150 + (cl and 0xFF) * 29
                        val lumU = ((cu ushr 16) and 0xFF) * 77 + ((cu ushr 8) and 0xFF) * 150 + (cu and 0xFF) * 29
                        if (abs(lum - lumL) > 9000 || abs(lum - lumU) > 9000) edgeHits++
                        samples++
                    }
                }
            }
        }
        val edgeFrac = if (samples > 0) edgeHits.toDouble() / samples else 0.0
        return selectPatchTier(area, edgeFrac)
    }

    private fun runBatchLocked(
        bitmaps: List<Bitmap>,
        maxPatches: Int,
        maxNewTokens: Int
    ): List<String> {
        val pSess = prefillSess ?: return List(bitmaps.size) { "" }
        val dSess = decodeSess ?: return List(bitmaps.size) { "" }
        val b = bitmaps.size
        val patchDim = patchSize * patchSize * 3
        val inv1275 = 2.0f / 255.0f

        val prepped = ArrayList<PreparedCrop>(b)
        for (bmp in bitmaps) {
            val w = bmp.width
            val h = bmp.height
            val dims = naflexTargetSize(h, w, maxPatches, patchSize, minPatches, maxScale)
            val th = dims[0]; val tw = dims[1]; val nh = dims[2]; val nw = dims[3]
            val resized = if (tw != w || th != h) Bitmap.createScaledBitmap(bmp, tw, th, true) else bmp
            val argb = if (resized.config == Bitmap.Config.ARGB_8888) resized else resized.copy(Bitmap.Config.ARGB_8888, false)
            val pixels = IntArray(tw * th)
            argb.getPixels(pixels, 0, tw, 0, 0, tw, th)
            if (argb !== resized && !argb.isRecycled) argb.recycle()
            if (resized !== bmp && !resized.isRecycled) resized.recycle()

            val numPatches = nh * nw
            val pArr = FloatArray(numPatches * patchDim)
            for (py in 0 until nh) {
                for (px in 0 until nw) {
                    var dst = (py * nw + px) * patchDim
                    val yBase = py * patchSize
                    val xBase = px * patchSize
                    for (dy in 0 until patchSize) {
                        val rowOff = (yBase + dy) * tw + xBase
                        for (dx in 0 until patchSize) {
                            val c = pixels[rowOff + dx]
                            pArr[dst++] = ((c ushr 16) and 0xFF) * inv1275 - 1.0f
                            pArr[dst++] = ((c ushr 8) and 0xFF) * inv1275 - 1.0f
                            pArr[dst++] = (c and 0xFF) * inv1275 - 1.0f
                        }
                    }
                }
            }
            prepped.add(PreparedCrop(pArr, nh, nw))
        }

        val maxValid = prepped.maxOf { it.nh * it.nw }
        val nKeep = max(padMultiple, ((maxValid + padMultiple - 1) / padMultiple) * padMultiple)
        val pv = FloatArray(b * nKeep * patchDim)
        val posEmbeds = FloatArray(b * nKeep * posDim)
        val spatialShapes = LongArray(b * 2)
        var maxVis = 1

        for (j in 0 until b) {
            val p = prepped[j]
            val npj = p.nh * p.nw
            System.arraycopy(p.patches, 0, pv, j * nKeep * patchDim, npj * patchDim)
            System.arraycopy(getPosEmbed(p.nh, p.nw), 0, posEmbeds, j * nKeep * posDim, npj * posDim)
            spatialShapes[j * 2] = p.nh.toLong()
            spatialShapes[j * 2 + 1] = p.nw.toLong()
            val lVisItem = ((p.nh + 1) / 2) * ((p.nw + 1) / 2)
            if (lVisItem > maxVis) maxVis = lVisItem
        }

        val lVisArange = LongArray(maxVis) { it.toLong() }
        val bosIds = LongArray(b) { bosId }

        val pvTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(pv), longArrayOf(b.toLong(), nKeep.toLong(), patchDim.toLong()))
        val posTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(posEmbeds), longArrayOf(b.toLong(), nKeep.toLong(), posDim.toLong()))
        val spTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(spatialShapes), longArrayOf(b.toLong(), 2L))
        val bosTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(bosIds), longArrayOf(b.toLong(), 1L))
        val lvTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(lVisArange), longArrayOf(maxVis.toLong()))

        val sequences = Array(b) { ArrayList<Int>(48) }
        var prefillRes: OrtSession.Result? = null
        var prevResult: OrtSession.Result? = null
        var ownedKCache: OnnxTensor? = null
        var ownedVCache: OnnxTensor? = null

        try {
            prefillRes = pSess.run(
                mapOf(
                    "pixel_values" to pvTensor,
                    "pos_embeds" to posTensor,
                    "spatial_shapes" to spTensor,
                    "bos_ids" to bosTensor,
                    "l_vis_arange" to lvTensor
                )
            )
            prevResult = prefillRes
            val eosInt = eosId.toInt()
            val padInt = padId.toInt()
            val initTokens = argmaxBatchLogits(prefillRes.get("logits").get() as OnnxTensor, b)
            var activeOrigIdx = IntArray(b) { it }
            var curB = b
            val firstKeep = ArrayList<Int>(b)
            for (j in 0 until b) {
                val tok = initTokens[j]
                sequences[j].add(tok)
                if (tok != eosInt && tok != padInt) {
                    firstKeep.add(j)
                }
            }

            if (firstKeep.isNotEmpty()) {
                val visTensor = prefillRes.get("vis_valid").get() as OnnxTensor
                val visBuf = visTensor.longBuffer
                val nVis = visTensor.info.shape[1].toInt()
                var pastSeqLen = nVis + 1
                var pastMaskArr = LongArray(b * pastSeqLen)
                for (j in 0 until b) {
                    val srcBase = j * nVis
                    val dstBase = j * pastSeqLen
                    for (c in 0 until nVis) {
                        pastMaskArr[dstBase + c] = visBuf.get(srcBase + c)
                    }
                    pastMaskArr[dstBase + nVis] = 1L
                }

                var kCacheTensor = prefillRes.get("k_cache").get() as OnnxTensor
                var vCacheTensor = prefillRes.get("v_cache").get() as OnnxTensor
                var curTokens = initTokens

                // Helper: compact batch along axis 1 when one or more items finish early (EOS/4-gram)
                fun compactIfNeeded(keepSlotsList: List<Int>) {
                    val newB = keepSlotsList.size
                    if (newB >= curB || newB <= 0) return
                    val keepSlots = IntArray(newB) { keepSlotsList[it] }
                    val kShape = kCacheTensor.info.shape // [layers, curB, heads, pastSeqLen, headDim]
                    val layers = kShape[0].toInt()
                    val innerStride = (kShape[2] * kShape[3] * kShape[4]).toInt()
                    val newShape = longArrayOf(kShape[0], newB.toLong(), kShape[2], kShape[3], kShape[4])

                    val newKArr = compactAxis1FloatArray(kCacheTensor.floatBuffer, layers, curB, innerStride, keepSlots)
                    val newVArr = compactAxis1FloatArray(vCacheTensor.floatBuffer, layers, curB, innerStride, keepSlots)

                    val newMask = LongArray(newB * pastSeqLen)
                    val newOrigIdx = IntArray(newB)
                    val newToks = IntArray(newB)
                    for (k in 0 until newB) {
                        val slot = keepSlots[k]
                        System.arraycopy(pastMaskArr, slot * pastSeqLen, newMask, k * pastSeqLen, pastSeqLen)
                        newOrigIdx[k] = activeOrigIdx[slot]
                        newToks[k] = curTokens[slot]
                    }

                    // Release previous owned compacted tensors (if any) before assigning new ones
                    ownedKCache?.close()
                    ownedVCache?.close()
                    val newKT = OnnxTensor.createTensor(env, FloatBuffer.wrap(newKArr), newShape)
                    val newVT = OnnxTensor.createTensor(env, FloatBuffer.wrap(newVArr), newShape)
                    ownedKCache = newKT
                    ownedVCache = newVT
                    kCacheTensor = newKT
                    vCacheTensor = newVT
                    pastMaskArr = newMask
                    activeOrigIdx = newOrigIdx
                    curTokens = newToks
                    curB = newB
                }

                // Compact right after prefill if any item already produced EOS
                if (firstKeep.size < curB) {
                    compactIfNeeded(firstKeep)
                }

                var step = 1
                val stepDirect = ByteBuffer.allocateDirect(8).order(ByteOrder.nativeOrder()).asLongBuffer()
                val idsDirect = ByteBuffer.allocateDirect(curB * 8).order(ByteOrder.nativeOrder()).asLongBuffer()
                val maskDirect = ByteBuffer.allocateDirect(curB * (pastSeqLen + maxNewTokens) * 8)
                    .order(ByteOrder.nativeOrder())
                    .asLongBuffer()

                while (step < maxNewTokens && curB > 0) {
                    val curResult = prevResult!!
                    stepDirect.clear()
                    stepDirect.put(0, step.toLong())
                    stepDirect.position(0)
                    stepDirect.limit(1)

                    idsDirect.clear()
                    for (j in 0 until curB) {
                        idsDirect.put(j, curTokens[j].toLong())
                    }
                    idsDirect.position(0)
                    idsDirect.limit(curB)

                    val stepTensor = OnnxTensor.createTensor(env, stepDirect, longArrayOf(1L))
                    val idsTensor = OnnxTensor.createTensor(env, idsDirect, longArrayOf(curB.toLong(), 1L))
                    val maskTensor = if (curB * pastSeqLen <= maskDirect.capacity()) {
                        maskDirect.clear()
                        maskDirect.put(pastMaskArr, 0, curB * pastSeqLen)
                        maskDirect.flip()
                        OnnxTensor.createTensor(env, maskDirect, longArrayOf(curB.toLong(), pastSeqLen.toLong()))
                    } else {
                        OnnxTensor.createTensor(env, LongBuffer.wrap(pastMaskArr), longArrayOf(curB.toLong(), pastSeqLen.toLong()))
                    }

                    val decRes = try {
                        dSess.run(
                            mapOf(
                                "input_ids" to idsTensor,
                                "past_attention_mask" to maskTensor,
                                "position_id" to stepTensor,
                                "k_cache_in" to kCacheTensor,
                                "v_cache_in" to vCacheTensor
                            )
                        )
                    } finally {
                        stepTensor.close()
                        idsTensor.close()
                        maskTensor.close()
                    }
                    // Safe to close previous owned compacted caches and previous result now
                    ownedKCache?.close(); ownedKCache = null
                    ownedVCache?.close(); ownedVCache = null
                    curResult.close()
                    if (curResult === prefillRes) prefillRes = null
                    prevResult = decRes

                    kCacheTensor = decRes.get("k_cache_out").get() as OnnxTensor
                    vCacheTensor = decRes.get("v_cache_out").get() as OnnxTensor

                    val nextPastLen = pastSeqLen + 1
                    val nextMask = LongArray(curB * nextPastLen)
                    for (j in 0 until curB) {
                        System.arraycopy(pastMaskArr, j * pastSeqLen, nextMask, j * nextPastLen, pastSeqLen)
                        nextMask[j * nextPastLen + pastSeqLen] = 1L
                    }
                    pastMaskArr = nextMask
                    pastSeqLen = nextPastLen

                    curTokens = argmaxBatchLogits(decRes.get("logits").get() as OnnxTensor, curB)
                    val keepNext = ArrayList<Int>(curB)
                    for (j in 0 until curB) {
                        val origIdx = activeOrigIdx[j]
                        val tok = curTokens[j]
                        sequences[origIdx].add(tok)
                        if (tok != eosInt && tok != padInt && !hasConsecutiveFourGramRepeat(sequences[origIdx])) {
                            keepNext.add(j)
                        }
                    }
                    if (keepNext.isEmpty()) {
                        curB = 0
                    } else if (keepNext.size < curB) {
                        compactIfNeeded(keepNext)
                    }
                    step++
                }
            }
        } finally {
            runCatching { ownedKCache?.close() }
            runCatching { ownedVCache?.close() }
            runCatching { if (prevResult !== prefillRes) prevResult?.close() }
            runCatching { prefillRes?.close() }
            pvTensor.close()
            posTensor.close()
            spTensor.close()
            bosTensor.close()
            lvTensor.close()
        }

        return (0 until b).map { j -> decodeTokens(sequences[j]) }
    }

    private fun argmaxBatchLogits(tensor: OnnxTensor, batchSize: Int): IntArray {
        val shape = tensor.info.shape
        val vocabSize = shape.last().toInt()
        val buf = tensor.floatBuffer
        val out = IntArray(batchSize)
        for (j in 0 until batchSize) {
            val base = j * vocabSize
            var bestIdx = 0
            var bestVal = buf.get(base)
            for (v in 1 until vocabSize) {
                val value = buf.get(base + v)
                if (value > bestVal) {
                    bestVal = value
                    bestIdx = v
                }
            }
            out[j] = bestIdx
        }
        return out
    }

    private fun aa1d(outSz: Int, inSz: Int): FloatArray {
        val scale = inSz.toFloat() / outSz.toFloat()
        val invScale = if (scale > 1.0f) 1.0f / scale else 1.0f
        val w = FloatArray(outSz * inSz)
        for (i in 0 until outSz) {
            val center = scale * (i + 0.5f)
            var sum = 0f
            val base = i * inSz
            for (j in 0 until inSz) {
                val v = max(0f, 1.0f - abs((j + 0.5f) - center) * invScale)
                w[base + j] = v
                sum += v
            }
            val denom = max(sum, 1e-12f)
            for (j in 0 until inSz) w[base + j] /= denom
        }
        return w
    }

    private fun getPosEmbed(nh: Int, nw: Int): FloatArray {
        val key = (nh shl 16) or nw
        posCache[key]?.let { return it }

        val wh = aa1d(nh, posSide)
        val ww = aa1d(nw, posSide)
        // Two-pass separable 1D anti-aliased interpolation: first height -> temp [nh, posSide, posDim], then width -> [nh, nw, posDim]
        val temp = FloatArray(nh * posSide * posDim)
        for (i in 0 until nh) {
            val whBase = i * posSide
            for (hIdx in 0 until posSide) {
                val weight = wh[whBase + hIdx]
                if (weight == 0f) continue
                for (wIdx in 0 until posSide) {
                    val srcBase = (hIdx * posSide + wIdx) * posDim
                    val dstBase = (i * posSide + wIdx) * posDim
                    for (d in 0 until posDim) {
                        temp[dstBase + d] += weight * posGrid[srcBase + d]
                    }
                }
            }
        }
        val out = FloatArray(nh * nw * posDim)
        for (i in 0 until nh) {
            for (j in 0 until nw) {
                val wwBase = j * posSide
                val dstBase = (i * nw + j) * posDim
                for (wIdx in 0 until posSide) {
                    val weight = ww[wwBase + wIdx]
                    if (weight == 0f) continue
                    val srcBase = (i * posSide + wIdx) * posDim
                    for (d in 0 until posDim) {
                        out[dstBase + d] += weight * temp[srcBase + d]
                    }
                }
            }
        }
        posCache[key] = out
        return out
    }

    private fun loadTokenizerVocab(): Map<Int, String> {
        val root = JSONObject(context.assets.open(TOKENIZER_ASSET).bufferedReader(Charsets.UTF_8).readText())
        val vocab = root.getJSONObject("model").getJSONObject("vocab")
        val map = HashMap<Int, String>(vocab.length() + 16)
        val keys = vocab.keys()
        while (keys.hasNext()) {
            val tok = keys.next()
            map[vocab.getInt(tok)] = tok
        }
        val added = root.optJSONArray("added_tokens")
        if (added != null) {
            for (i in 0 until added.length()) {
                val obj = added.getJSONObject(i)
                map[obj.getInt("id")] = obj.getString("content")
            }
        }
        return map
    }

    private fun decodeTokens(ids: List<Int>): String {
        val bosInt = bosId.toInt()
        val eosInt = eosId.toInt()
        val padInt = padId.toInt()
        val byteBuf = ArrayList<Byte>(ids.size * 2)
        for (id in ids) {
            if (id == bosInt || id == eosInt || id == padInt) continue
            val tok = idToToken[id] ?: continue
            if (tok.startsWith("<|") && tok.endsWith("|>")) continue
            for (ch in tok) {
                val b = unicodeToByte[ch]
                if (b != null) byteBuf.add(b)
            }
        }
        val bytes = ByteArray(byteBuf.size) { byteBuf[it] }
        return String(bytes, Charsets.UTF_8)
            .replace("\u2029", "\n")
            .trim()
    }

    private fun ensureModelFile(assetPath: String): File {
        val dest = File(context.filesDir, assetPath)
        dest.parentFile?.mkdirs()
        val assetSize = try { context.assets.openFd(assetPath).use { it.length } } catch (_: Exception) { -1L }
        if (dest.exists() && dest.length() > 0 && (assetSize < 0L || dest.length() == assetSize)) {
            Log.i(TAG, "$assetPath cached (${dest.length()} bytes)")
            return dest
        }
        Log.i(TAG, "Copying $assetPath to ${dest.absolutePath}...")
        context.assets.open(assetPath).use { src ->
            dest.outputStream().use { dst -> src.copyTo(dst, bufferSize = 1024 * 1024) }
        }
        Log.i(TAG, "$assetPath ready (${dest.length()} bytes)")
        return dest
    }

    private fun cleanupLegacyMangaOcrFiles() {
        for (legacyName in arrayOf("encoder_model_q8.onnx", "decoder_model_q8.onnx")) {
            val legacyFile = File(context.filesDir, legacyName)
            if (legacyFile.exists()) {
                runCatching { legacyFile.delete() }
            }
        }
    }
}
