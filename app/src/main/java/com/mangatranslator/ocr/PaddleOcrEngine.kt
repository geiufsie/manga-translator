package com.mangatranslator.ocr

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Rect
import android.util.Log
import com.mangatranslator.util.rethrowIfCancellation
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.roundToInt

private const val TAG = "PaddleOCR"

/**
 * Pure Kotlin helpers for PP-OCRv5 DBNet post-processing, line sorting, and CTC decoding.
 * Kept free of Android framework dependencies so it can be unit-tested directly on JVM.
 */
internal object PaddleOcrUtils {

    data class TextBox(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int
    ) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
        val centerX: Int get() = (left + right) / 2
        val centerY: Int get() = (top + bottom) / 2
    }

    /**
     * Extract text line bounding boxes from DBNet probability map using connected components
     * and axis-aligned unclipping (`offset = area * unclipRatio / perimeter`).
     */
    fun extractDbBoxes(
        probMap: FloatArray,
        mapW: Int,
        mapH: Int,
        origW: Int,
        origH: Int,
        thresh: Float = 0.3f,
        boxThresh: Float = 0.5f,
        unclipRatio: Float = 1.5f
    ): List<TextBox> {
        if (mapW <= 0 || mapH <= 0 || origW <= 0 || origH <= 0) return emptyList()
        val total = mapW * mapH
        if (probMap.size < total) return emptyList()

        val visited = BooleanArray(total)
        val queue = IntArray(total)
        val boxes = mutableListOf<TextBox>()

        val scaleX = origW.toFloat() / mapW
        val scaleY = origH.toFloat() / mapH

        for (y in 0 until mapH) {
            val rowOff = y * mapW
            for (x in 0 until mapW) {
                val startIdx = rowOff + x
                if (visited[startIdx] || probMap[startIdx] <= thresh) continue

                var head = 0
                var tail = 0
                queue[tail++] = startIdx
                visited[startIdx] = true

                var minX = x
                var maxX = x
                var minY = y
                var maxY = y
                var probSum = 0f
                var count = 0

                while (head < tail) {
                    val idx = queue[head++]
                    val cx = idx % mapW
                    val cy = idx / mapW
                    probSum += probMap[idx]
                    count++

                    if (cx < minX) minX = cx
                    if (cx > maxX) maxX = cx
                    if (cy < minY) minY = cy
                    if (cy > maxY) maxY = cy

                    if (cx > 0) {
                        val n = idx - 1
                        if (!visited[n] && probMap[n] > thresh) {
                            visited[n] = true
                            queue[tail++] = n
                        }
                    }
                    if (cx + 1 < mapW) {
                        val n = idx + 1
                        if (!visited[n] && probMap[n] > thresh) {
                            visited[n] = true
                            queue[tail++] = n
                        }
                    }
                    if (cy > 0) {
                        val n = idx - mapW
                        if (!visited[n] && probMap[n] > thresh) {
                            visited[n] = true
                            queue[tail++] = n
                        }
                    }
                    if (cy + 1 < mapH) {
                        val n = idx + mapW
                        if (!visited[n] && probMap[n] > thresh) {
                            visited[n] = true
                            queue[tail++] = n
                        }
                    }
                }

                val bw = maxX - minX + 1
                val bh = maxY - minY + 1
                if (count < 12 || bw < 3 || bh < 3) continue
                if (probSum / count < boxThresh) continue

                val area = bw.toFloat() * bh.toFloat()
                val perim = 2f * (bw + bh)
                val offset = (area * unclipRatio) / perim

                val x1 = ((minX - offset) * scaleX).toInt().coerceIn(0, origW)
                val y1 = ((minY - offset) * scaleY).toInt().coerceIn(0, origH)
                val x2 = ((maxX + 1 + offset) * scaleX).toInt().coerceIn(0, origW)
                val y2 = ((maxY + 1 + offset) * scaleY).toInt().coerceIn(0, origH)
                if (x2 - x1 >= 4 && y2 - y1 >= 4) {
                    boxes.add(TextBox(x1, y1, x2, y2))
                }
            }
        }
        return boxes
    }

    /**
     * Sort detected line boxes in reading order:
     * - Vertical CJK columns (`height > width * 1.5`): right-to-left columns, top-to-bottom within column.
     * - Horizontal lines: top-to-bottom rows, left-to-right within same row.
     */
    fun sortLineBoxes(boxes: List<TextBox>, isChinese: Boolean = false): List<TextBox> {
        if (boxes.size <= 1) return boxes

        val verticalCount = boxes.count { it.height > it.width * 1.5f }
        val isVertical = isChinese && verticalCount > boxes.size / 2

        if (isVertical) {
            // Group into right-to-left vertical columns
            val byRight = boxes.sortedByDescending { it.centerX }
            val columns = mutableListOf<MutableList<TextBox>>()
            for (box in byRight) {
                val col = columns.firstOrNull { existing ->
                    val ref = existing[0]
                    val tol = maxOf(10, minOf(ref.width, box.width) * 6 / 10)
                    abs(ref.centerX - box.centerX) <= tol
                }
                if (col != null) col.add(box) else columns.add(mutableListOf(box))
            }
            columns.sortByDescending { col -> col.map { it.centerX }.average() }
            return columns.flatMap { col -> col.sortedBy { it.top } }
        }

        // Horizontal reading order: group into rows by vertical overlap, then left-to-right
        val byTop = boxes.sortedBy { it.top }
        val rows = mutableListOf<MutableList<TextBox>>()
        for (box in byTop) {
            val row = rows.firstOrNull { existing ->
                val ref = existing[0]
                val overlapY = minOf(ref.bottom, box.bottom) - maxOf(ref.top, box.top)
                val minH = minOf(ref.height, box.height).coerceAtLeast(1)
                overlapY > minH * 0.4f
            }
            if (row != null) row.add(box) else rows.add(mutableListOf(box))
        }
        rows.sortBy { row -> row.minOf { it.top } }
        return rows.flatMap { row -> row.sortedBy { it.left } }
    }

    private val RE_CJK_AND_PUNCT = Regex("""[\u3000-\u303F\u3040-\u30FF\u3400-\u4DBF\u4E00-\u9FFF\uF900-\uFAFF\uFE30-\uFE4F\uFF01-\uFF0F\uFF1A-\uFF20\uFF3B-\uFF40\uFF5B-\uFF65]+""")
    private val RE_MULTI_SPACE = Regex("""\s{2,}""")

    /**
     * Filter bilingual OCR output so only lines matching [language] remain:
     * - ENGLISH: strips CJK characters/punctuation and keeps lines with Latin text (dropping pure digits/symbols/CJK).
     * - CHINESE: keeps only lines containing at least one CJK ideograph (Hanzi).
     */
    fun filterByLanguage(text: String, language: SourceLanguage): String {
        if (text.isBlank()) return ""
        return when (language) {
            SourceLanguage.ENGLISH -> {
                text.lines().mapNotNull { rawLine ->
                    val cleaned = rawLine
                        .replace(RE_CJK_AND_PUNCT, " ")
                        .replace(RE_MULTI_SPACE, " ")
                        .trim()
                    if (cleaned.isEmpty()) return@mapNotNull null
                    val nonSpace = cleaned.count { !it.isWhitespace() }
                    if (nonSpace == 0) return@mapNotNull null
                    val latin = cleaned.count { it in 'a'..'z' || it in 'A'..'Z' }
                    val alnum = cleaned.count { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }
                    if (latin >= 1 && alnum.toFloat() / nonSpace >= 0.4f) cleaned else null
                }.joinToString("\n").trim()
            }
            SourceLanguage.CHINESE -> {
                text.lines().mapNotNull { rawLine ->
                    val trimmed = rawLine.trim()
                    if (trimmed.isEmpty()) return@mapNotNull null
                    val hasHanzi = trimmed.any { c ->
                        c.code in 0x4E00..0x9FFF ||
                        c.code in 0x3400..0x4DBF ||
                        c.code in 0xF900..0xFAFF
                    }
                    if (hasHanzi) trimmed else null
                }.joinToString("\n").trim()
            }
            SourceLanguage.KOREAN -> {
                text.lines().mapNotNull { rawLine ->
                    val trimmed = rawLine.trim()
                    if (trimmed.isEmpty()) return@mapNotNull null
                    val hasHangul = trimmed.any { c ->
                        c.code in 0xAC00..0xD7A3 || // Hangul Syllables
                        c.code in 0x3130..0x318F || // Hangul Compatibility Jamo
                        c.code in 0x1100..0x11FF    // Hangul Jamo
                    }
                    val hasLatinWord = trimmed.count { it in 'a'..'z' || it in 'A'..'Z' } >= 2
                    if (hasHangul || hasLatinWord) trimmed else null
                }.joinToString("\n").trim()
            }
            SourceLanguage.JAPANESE -> text.trim()
        }
    }

    /**
     * Greedy CTC decoder for PaddleOCR recognition output `[1, T, vocabSize]`.
     * Index 0 is CTC blank; indices 1..vocab.lastIndex map to characters.
     */
    fun ctcGreedyDecode(
        logits: FloatArray,
        timeSteps: Int,
        vocabSize: Int,
        vocab: List<String>
    ): String {
        if (timeSteps <= 0 || vocabSize <= 0 || logits.size < timeSteps * vocabSize) return ""
        val sb = StringBuilder()
        var prevIdx = -1
        for (t in 0 until timeSteps) {
            val off = t * vocabSize
            var bestIdx = 0
            var bestVal = logits[off]
            for (v in 1 until vocabSize) {
                val score = logits[off + v]
                if (score > bestVal) {
                    bestVal = score
                    bestIdx = v
                }
            }
            if (bestIdx != 0 && bestIdx != prevIdx && bestIdx < vocab.size) {
                sb.append(vocab[bestIdx])
            }
            prevIdx = bestIdx
        }
        return sb.toString().trim()
    }
}

/**
 * PP-OCRv5 Mobile ONNX engine for English and Chinese OCR.
 *
 * Uses `ppocrv5_mobile_det.onnx` (DBNet) + `ppocrv5_mobile_rec.onnx` (SVTR/CTC)
 * with `onnxruntime-android` (CPU EP). Zero OpenCV / NDK dependencies.
 *
 * Thread-safe via a 2-slot session pool with per-slot locks.
 * Sessions open lazily on first call and can be released via [releaseSessions]
 * when switching back to Japanese-only mode.
 */
class PaddleOcrEngine(context: Context) {

    companion object {
        private const val DET_MODEL_ASSET = "en-cn-ocr/ppocrv5_mobile_det.onnx"
        private const val REC_MODEL_ASSET = "en-cn-ocr/ppocrv5_mobile_rec.onnx"
        private const val DICT_ASSET      = "en-cn-ocr/ppocrv5_dict.txt"

        private const val KO_REC_MODEL_ASSET = "ko-ocr/korean_ppocr_rec.onnx"
        private const val KO_DICT_ASSET      = "ko-ocr/korean_dict.txt"

        private const val POOL_SIZE = 2
        private const val INTRA_OP_THREADS = 2

        private const val DET_MAX_SIDE = 960
        private const val DET_MIN_UPSCALE = 320
        private const val DET_THRESH = 0.3f
        private const val DET_BOX_THRESH = 0.5f
        private const val DET_UNCLIP_RATIO = 1.5f

        private const val REC_HEIGHT = 48
        private const val REC_MIN_WIDTH = 32
        private const val REC_MAX_WIDTH = 1920

        private const val INV_255 = 1f / 255f
        private const val INV_127_5 = 1f / 127.5f

        // ImageNet BGR normalization for PP-OCRv5 det
        private const val MEAN_B = 0.485f
        private const val MEAN_G = 0.456f
        private const val MEAN_R = 0.406f
        private const val STD_B = 0.229f
        private const val STD_G = 0.224f
        private const val STD_R = 0.225f
    }

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()

    // Standard ORT CPU EP (avoid XNNPACK on PP-OCRv5 dynamic-shape graphs which trigger SIGSEGV on ARM64)
    private fun createSessionOptions(): OrtSession.SessionOptions =
        OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(INTRA_OP_THREADS)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }

    private val appContext: Context = context.applicationContext
    private val detFile: File = ensureModelFile(context, DET_MODEL_ASSET)
    private val recFile: File = ensureModelFile(context, REC_MODEL_ASSET)

    // Lazy-initialized Korean assets (only copied & opened when SourceLanguage.KOREAN is used)
    private val koRecFile: File by lazy { ensureModelFile(appContext, KO_REC_MODEL_ASSET) }
    private val koreanVocab: List<String> by lazy {
        buildList {
            add("")
            appContext.assets.open(KO_DICT_ASSET).bufferedReader(Charsets.UTF_8).use { reader ->
                reader.forEachLine { line -> add(line) }
            }
            add(" ")
        }
    }

    // PaddleOCR CTCLabelDecode: index 0 = blank, 1..N = character_dict, N+1 = space
    private val vocab: List<String> = buildList {
        add("")
        context.assets.open(DICT_ASSET).bufferedReader(Charsets.UTF_8).use { reader ->
            reader.forEachLine { line -> add(line) }
        }
        add(" ")
    }

    private val sessionLock = Any()
    @Volatile private var detSessions: Array<OrtSession>? = null
    @Volatile private var recSessions: Array<OrtSession>? = null
    @Volatile private var koRecSessions: Array<OrtSession>? = null

    private val poolLocks = Array(POOL_SIZE) { Mutex() }
    private val semaphore = Semaphore(POOL_SIZE)

    private fun ensureDetSessions() {
        if (detSessions != null) return
        synchronized(sessionLock) {
            if (detSessions == null) {
                Log.i(TAG, "Opening PP-OCRv5 det sessions (CPU EP, POOL_SIZE=$POOL_SIZE)")
                detSessions = Array(POOL_SIZE) {
                    createSessionOptions().use { opts -> env.createSession(detFile.absolutePath, opts) }
                }
            }
        }
    }

    private fun ensureSessions() {
        ensureDetSessions()
        if (recSessions != null) return
        synchronized(sessionLock) {
            if (recSessions == null) {
                Log.i(TAG, "Opening PP-OCRv5 rec sessions (CPU EP, POOL_SIZE=$POOL_SIZE, vocab=${vocab.size})")
                recSessions = Array(POOL_SIZE) {
                    createSessionOptions().use { opts -> env.createSession(recFile.absolutePath, opts) }
                }
            }
        }
    }

    private fun ensureKoreanSessions() {
        ensureDetSessions()
        if (koRecSessions != null) return
        synchronized(sessionLock) {
            if (koRecSessions == null) {
                Log.i(TAG, "Opening PP-OCRv5 Korean rec sessions (CPU EP, POOL_SIZE=$POOL_SIZE, vocab=${koreanVocab.size})")
                koRecSessions = Array(POOL_SIZE) {
                    createSessionOptions().use { opts -> env.createSession(koRecFile.absolutePath, opts) }
                }
            }
        }
    }

    /** Release Korean ONNX rec sessions when switching back to JP/EN/CN. */
    fun releaseKoreanSessions() {
        synchronized(sessionLock) {
            koRecSessions?.forEach { runCatching { it.close() } }
            koRecSessions = null
        }
    }

    /** Release ONNX sessions to free ~40 MB RAM when switching to Japanese mode. */
    fun releaseSessions() {
        synchronized(sessionLock) {
            detSessions?.forEach { runCatching { it.close() } }
            recSessions?.forEach { runCatching { it.close() } }
            koRecSessions?.forEach { runCatching { it.close() } }
            detSessions = null
            recSessions = null
            koRecSessions = null
            Log.i(TAG, "PP-OCRv5 sessions released")
        }
    }

    fun close() {
        releaseSessions()
    }

    /**
     * Recognize text inside a cropped bubble or region bitmap.
     * Detects individual lines via DBNet, sorts in reading order, and runs CTC recognition per line.
     */
    suspend fun recognize(bitmap: Bitmap, isChinese: Boolean = false, isKorean: Boolean = false): String {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return ""
        return try {
            semaphore.withPermit {
                if (isKorean) ensureKoreanSessions() else ensureSessions()
                val slot = acquireSlot()
                try {
                    val boxes = detectLinesInSlot(bitmap, slot, allowUpscale = true)
                    if (boxes.isEmpty()) {
                        // Single-line crop fallback: compact crops OR thin wide landscape VN strips
                        val isSingleLineCrop = bitmap.width >= 16 && bitmap.height >= 12 &&
                            (maxOf(bitmap.width, bitmap.height) <= 640 || (bitmap.height <= 96 && bitmap.width <= REC_MAX_WIDTH))
                        if (isSingleLineCrop) {
                            return@withPermit recognizeLineInSlot(bitmap, slot, isKorean = isKorean)
                        }
                        return@withPermit ""
                    }
                    // Korean webtoons always read horizontally top-to-bottom, left-to-right
                    val sorted = PaddleOcrUtils.sortLineBoxes(boxes, isChinese = isChinese && !isKorean)
                    val lines = ArrayList<String>(sorted.size)
                    for (box in sorted) {
                        val l = (box.left - 2).coerceIn(0, bitmap.width - 1)
                        val t = (box.top - 2).coerceIn(0, bitmap.height - 1)
                        val r = (box.right + 2).coerceIn(l + 1, bitmap.width)
                        val b = (box.bottom + 2).coerceIn(t + 1, bitmap.height)
                        val crop = Bitmap.createBitmap(bitmap, l, t, r - l, b - t)
                        try {
                            val txt = recognizeLineInSlot(crop, slot, isKorean = isKorean)
                            if (txt.isNotBlank()) lines.add(txt)
                        } finally {
                            if (!crop.isRecycled) crop.recycle()
                        }
                    }
                    lines.joinToString("\n")
                } finally {
                    poolLocks[slot].unlock()
                }
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Log.w(TAG, "recognize failed: ${e.message}", e)
            ""
        }
    }

    /**
     * Detect line bounding boxes only (without running recognition).
     * Used by Final Sweep in Japanese mode before cropping into Hayai OCR / Charspot OCR.
     */
    suspend fun detectTextBoxes(
        bitmap: Bitmap,
        minArea: Int = 200
    ): List<Rect> {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return emptyList()
        return try {
            semaphore.withPermit {
                ensureDetSessions()
                val slot = acquireSlot()
                try {
                    detectLinesInSlot(bitmap, slot, allowUpscale = false)
                        .filter { it.width * it.height >= minArea }
                        .map { Rect(it.left, it.top, it.right, it.bottom) }
                } finally {
                    poolLocks[slot].unlock()
                }
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Log.w(TAG, "detectTextBoxes failed: ${e.message}", e)
            emptyList()
        }
    }

    /**
     * Full-page detection + recognition (used by Final Sweep to catch missed text).
     */
    suspend fun detectFullPage(
        bitmap: Bitmap,
        minArea: Int = 300,
        isKorean: Boolean = false
    ): List<Pair<Rect, String>> {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return emptyList()
        return try {
            semaphore.withPermit {
                if (isKorean) ensureKoreanSessions() else ensureSessions()
                val slot = acquireSlot()
                try {
                    val boxes = detectLinesInSlot(bitmap, slot, allowUpscale = false)
                    val results = ArrayList<Pair<Rect, String>>(boxes.size)
                    for (box in boxes) {
                        if (box.width * box.height < minArea) continue
                        val l = (box.left - 2).coerceIn(0, bitmap.width - 1)
                        val t = (box.top - 2).coerceIn(0, bitmap.height - 1)
                        val r = (box.right + 2).coerceIn(l + 1, bitmap.width)
                        val b = (box.bottom + 2).coerceIn(t + 1, bitmap.height)
                        val crop = Bitmap.createBitmap(bitmap, l, t, r - l, b - t)
                        val txt = try {
                            recognizeLineInSlot(crop, slot, isKorean = isKorean)
                        } finally {
                            if (!crop.isRecycled) crop.recycle()
                        }
                        if (txt.isNotBlank()) {
                            results.add(Pair(Rect(box.left, box.top, box.right, box.bottom), txt))
                        }
                    }
                    results
                } finally {
                    poolLocks[slot].unlock()
                }
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            Log.w(TAG, "detectFullPage failed: ${e.message}", e)
            emptyList()
        }
    }

    private fun acquireSlot(): Int {
        for (i in poolLocks.indices) {
            if (poolLocks[i].tryLock()) return i
        }
        // Semaphore(POOL_SIZE) guarantees at least one slot is free
        error("No free PaddleOCR pool slot")
    }

    private fun detectLinesInSlot(
        bitmap: Bitmap,
        slot: Int,
        allowUpscale: Boolean
    ): List<PaddleOcrUtils.TextBox> {
        val origW = bitmap.width
        val origH = bitmap.height
        val (rw, rh) = com.mangatranslator.service.VnLayoutHelper.computeDetInputSize(
            origW = origW,
            origH = origH,
            allowUpscale = allowUpscale
        )

        val scaled = if (rw != origW || rh != origH) {
            Bitmap.createScaledBitmap(bitmap, rw, rh, true)
        } else {
            bitmap
        }

        val argb = if (scaled.config == Bitmap.Config.ARGB_8888) {
            scaled
        } else {
            scaled.copy(Bitmap.Config.ARGB_8888, false)
        }

        val pixels = IntArray(rw * rh)
        argb.getPixels(pixels, 0, rw, 0, 0, rw, rh)
        if (argb !== scaled && !argb.isRecycled) argb.recycle()
        if (scaled !== bitmap && !scaled.isRecycled) scaled.recycle()

        val chSize = rw * rh
        val inputData = FloatArray(3 * chSize)
        for (i in 0 until chSize) {
            val px = pixels[i]
            val r = ((px ushr 16) and 0xFF) * INV_255
            val g = ((px ushr 8) and 0xFF) * INV_255
            val b = (px and 0xFF) * INV_255
            // BGR channel order + ImageNet normalization
            inputData[i]              = (b - MEAN_B) / STD_B
            inputData[chSize + i]     = (g - MEAN_G) / STD_G
            inputData[2 * chSize + i] = (r - MEAN_R) / STD_R
        }

        val sess = detSessions?.get(slot) ?: return emptyList()
        val tensor = OnnxTensor.createTensor(
            env,
            FloatBuffer.wrap(inputData),
            longArrayOf(1L, 3L, rh.toLong(), rw.toLong())
        )
        return try {
            sess.run(mapOf("x" to tensor)).use { result ->
                val outTensor = result[0] as OnnxTensor
                val shape = outTensor.info.shape // [1, 1, rh, rw]
                val outH = shape[2].toInt()
                val outW = shape[3].toInt()
                val probMap = FloatArray(outH * outW)
                outTensor.floatBuffer.get(probMap)
                PaddleOcrUtils.extractDbBoxes(
                    probMap = probMap,
                    mapW = outW,
                    mapH = outH,
                    origW = origW,
                    origH = origH,
                    thresh = DET_THRESH,
                    boxThresh = DET_BOX_THRESH,
                    unclipRatio = DET_UNCLIP_RATIO
                )
            }
        } finally {
            tensor.close()
        }
    }

    private fun recognizeLineInSlot(lineBitmap: Bitmap, slot: Int, isKorean: Boolean = false): String {
        if (lineBitmap.isRecycled || lineBitmap.width <= 0 || lineBitmap.height <= 0) return ""

        // Rotate vertical CJK columns 90 degrees CCW (matches PaddleOCR np.rot90); skip for Korean horizontal webtoons
        var rotated: Bitmap? = null
        val target = if (!isKorean && lineBitmap.height > lineBitmap.width * 1.5f) {
            val m = Matrix().apply { postRotate(-90f) }
            rotated = Bitmap.createBitmap(lineBitmap, 0, 0, lineBitmap.width, lineBitmap.height, m, true)
            rotated
        } else {
            lineBitmap
        }

        val rw = (target.width * REC_HEIGHT.toFloat() / target.height)
            .roundToInt()
            .coerceIn(REC_MIN_WIDTH, REC_MAX_WIDTH)

        val scaled = if (target.width != rw || target.height != REC_HEIGHT) {
            Bitmap.createScaledBitmap(target, rw, REC_HEIGHT, true)
        } else {
            target
        }
        val argb = if (scaled.config == Bitmap.Config.ARGB_8888) {
            scaled
        } else {
            scaled.copy(Bitmap.Config.ARGB_8888, false)
        }

        val pixels = IntArray(rw * REC_HEIGHT)
        argb.getPixels(pixels, 0, rw, 0, 0, rw, REC_HEIGHT)
        if (argb !== scaled && !argb.isRecycled) argb.recycle()
        if (scaled !== target && !scaled.isRecycled) scaled.recycle()
        if (rotated != null && !rotated.isRecycled) rotated.recycle()

        val chSize = rw * REC_HEIGHT
        val inputData = FloatArray(3 * chSize)
        for (i in 0 until chSize) {
            val px = pixels[i]
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            // BGR channel order + [-1, 1] normalization
            inputData[i]              = b * INV_127_5 - 1f
            inputData[chSize + i]     = g * INV_127_5 - 1f
            inputData[2 * chSize + i] = r * INV_127_5 - 1f
        }

        val sess = (if (isKorean) koRecSessions else recSessions)?.get(slot) ?: return ""
        val activeVocab = if (isKorean) koreanVocab else vocab
        val tensor = OnnxTensor.createTensor(
            env,
            FloatBuffer.wrap(inputData),
            longArrayOf(1L, 3L, REC_HEIGHT.toLong(), rw.toLong())
        )
        return try {
            sess.run(mapOf("x" to tensor)).use { result ->
                val outTensor = result[0] as OnnxTensor
                val shape = outTensor.info.shape // [1, T, vocabSize]
                val timeSteps = shape[1].toInt()
                val vocabSize = shape[2].toInt()
                val logits = FloatArray(timeSteps * vocabSize)
                outTensor.floatBuffer.get(logits)
                PaddleOcrUtils.ctcGreedyDecode(logits, timeSteps, vocabSize, activeVocab)
            }
        } finally {
            tensor.close()
        }
    }

    private fun ensureModelFile(context: Context, assetName: String): File {
        val dest = File(context.filesDir, assetName)
        dest.parentFile?.mkdirs()
        val assetSize = try { context.assets.openFd(assetName).use { it.length } } catch (_: Exception) { -1L }
        if (dest.exists() && dest.length() > 0 && (assetSize < 0 || dest.length() == assetSize)) {
            Log.i(TAG, "$assetName cached (${dest.length()} bytes)")
            return dest
        }
        Log.i(TAG, "Copying $assetName to ${dest.absolutePath}…")
        context.assets.open(assetName).use { src ->
            dest.outputStream().use { dst -> src.copyTo(dst, bufferSize = 1024 * 1024) }
        }
        Log.i(TAG, "$assetName ready (${dest.length()} bytes)")
        return dest
    }
}
