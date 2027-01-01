package com.mangatranslator.util

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.nio.LongBuffer
import kotlin.math.exp

/**
 * Char-level English OCR Corrector supporting both:
 *   - **v2 (preferred)**: Dual-Head Factored Conv1D + Transformer Encoder
 *     (`en-ocr-corrector/ocr_corrector_v2.onnx` + `corrector_v2_config.json`),
 *     dynamic sequence length up to 256, preserves original casing (ALL-CAPS & Mixed-case),
 *     and guards every edit with a calibrated softmax Confidence Guard.
 *   - **v1 (fallback)**: Legacy BERT-Tiny single-head tagger
 *     (`en-ocr-corrector/ocr_corrector.onnx` + `ocr_char_vocab.json` + `ocr_tag_vocab.json`).
 *
 * Called from [com.mangatranslator.service.OcrPreprocessor.cleanForTranslation] when source is ENGLISH.
 */
object BertOcrCorrector {

    private const val TAG = "BertOcrCorrector"

    private const val V2_MODEL_ASSET  = "en-ocr-corrector/ocr_corrector_v2.onnx"
    private const val V2_CONFIG_ASSET = "en-ocr-corrector/corrector_v2_config.json"

    private const val V1_MODEL_ASSET      = "en-ocr-corrector/ocr_corrector.onnx"
    private const val V1_CHAR_VOCAB_ASSET = "en-ocr-corrector/ocr_char_vocab.json"
    private const val V1_TAG_VOCAB_ASSET  = "en-ocr-corrector/ocr_tag_vocab.json"

    private const val DEFAULT_MAX_LEN_V1 = 160
    private const val DEFAULT_MAX_LEN_V2 = 256

    private var session: OrtSession? = null
    private var env:     OrtEnvironment? = null

    private var maxLen: Int  = DEFAULT_MAX_LEN_V1
    private var padId:  Long = 0L
    private var clsId:  Long = 1L
    private var sepId:  Long = 2L
    private var unkId:  Long = 3L

    private var charVocab: Map<String, Long> = emptyMap()
    private val asciiLookup = LongArray(128) { 3L }

    // v1 single-head state
    private var v1NumTags: Int = 0
    private var v1TagArr: Array<String> = emptyArray()
    private var v1InputIds  = LongArray(DEFAULT_MAX_LEN_V1)
    private var v1AttnMask  = LongArray(DEFAULT_MAX_LEN_V1)
    private val v1InputShape = longArrayOf(1L, DEFAULT_MAX_LEN_V1.toLong())
    private var v1OutputBuf = FloatArray(0)

    // v2 dual-head state (dynamic sequence length up to maxLen)
    private var opKeepId: Int = 0
    private var insNoneId: Int = 0
    private var opConfThreshold: Float = 0.75f
    private var insConfThreshold: Float = 0.75f
    private var opTagArr: Array<String> = emptyArray()
    private var insTagArr: Array<String> = emptyArray()
    private var v2InputIds = LongArray(DEFAULT_MAX_LEN_V2)
    private var v2AttnMask = LongArray(DEFAULT_MAX_LEN_V2)
    private var v2OpBuf    = FloatArray(0)
    private var v2InsBuf   = FloatArray(0)

    @Volatile private var initialized = false

    /** True when the Dual-Head v2 model is loaded and active. */
    @Volatile var isV2: Boolean = false
        private set

    // Public API

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            try {
                val e = OrtEnvironment.getEnvironment()
                env = e
                if (hasAsset(context, V2_MODEL_ASSET) && hasAsset(context, V2_CONFIG_ASSET)) {
                    initV2(context, e)
                } else {
                    initV1(context, e)
                }
            } catch (ex: Exception) {
                Log.e(TAG, "Init failed: ${ex.message}", ex)
            }
        }
    }

    /**
     * Correct OCR errors in [text]. Returns [text] unchanged if not initialized.
     * Thread-safety: synchronized on [BertOcrCorrector] to protect shared buffers and ONNX session.
     */
    fun correct(text: String): String {
        if (!initialized || text.isBlank()) return text
        synchronized(this) {
            if (!initialized || session == null) return text
            return if (isV2) correctV2(text) else correctV1(text)
        }
    }

    fun close() {
        synchronized(this) {
            runCatching { session?.close() }
            session = null
            initialized = false
            isV2 = false
        }
    }

    // Initialization

    private fun initV2(context: Context, e: OrtEnvironment) {
        val cfg = JSONObject(context.assets.open(V2_CONFIG_ASSET).bufferedReader().readText())
        maxLen = cfg.optInt("max_len", DEFAULT_MAX_LEN_V2)
        padId  = cfg.optLong("pad_id", 0L)
        clsId  = cfg.optLong("cls_id", 1L)
        sepId  = cfg.optLong("sep_id", 2L)
        unkId  = cfg.optLong("unk_id", 3L)
        opKeepId  = cfg.optInt("op_keep_id", 0)
        insNoneId = cfg.optInt("ins_none_id", 0)
        opConfThreshold  = cfg.optDouble("op_conf_threshold", 0.75).toFloat()
        insConfThreshold = cfg.optDouble("ins_conf_threshold", 0.75).toFloat()

        charVocab = parseStringLongMap(cfg.getJSONObject("char_vocab"))
        rebuildAsciiLookup()
        opTagArr  = parseIdToTagArray(cfg.getJSONObject("op_vocab"), "KEEP")
        insTagArr = parseIdToTagArray(cfg.getJSONObject("ins_vocab"), "NONE")

        v2InputIds = LongArray(maxLen)
        v2AttnMask = LongArray(maxLen)
        v2OpBuf    = FloatArray(maxLen * opTagArr.size)
        v2InsBuf   = FloatArray(maxLen * insTagArr.size)

        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(2)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        val bytes = context.assets.open(V2_MODEL_ASSET).readBytes()
        session = e.createSession(bytes, opts)
        isV2 = true
        initialized = true
        Log.i(
            TAG,
            "Loaded v2 — chars=${charVocab.size} ops=${opTagArr.size} ins=${insTagArr.size} " +
                "maxLen=$maxLen th=(op=$opConfThreshold, ins=$insConfThreshold)"
        )
    }

    private fun initV1(context: Context, e: OrtEnvironment) {
        maxLen = DEFAULT_MAX_LEN_V1
        padId = 0L; clsId = 1L; sepId = 2L; unkId = 3L

        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(1)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            try { addXnnpack(mapOf()) } catch (_: Exception) {}
        }
        val bytes = context.assets.open(V1_MODEL_ASSET).readBytes()
        session = e.createSession(bytes, opts)

        charVocab = parseStringLongMap(
            JSONObject(context.assets.open(V1_CHAR_VOCAB_ASSET).bufferedReader().readText())
        )
        rebuildAsciiLookup()
        v1TagArr = parseIdToTagArray(
            JSONObject(context.assets.open(V1_TAG_VOCAB_ASSET).bufferedReader().readText()),
            "K"
        )
        v1NumTags = v1TagArr.size
        v1InputIds = LongArray(DEFAULT_MAX_LEN_V1)
        v1AttnMask = LongArray(DEFAULT_MAX_LEN_V1)
        v1OutputBuf = FloatArray(DEFAULT_MAX_LEN_V1 * v1NumTags)

        isV2 = false
        initialized = true
        Log.i(TAG, "Loaded v1 (fallback) — charVocab=${charVocab.size} tags=$v1NumTags")
    }

    // v2 Inference (Dynamic Sequence Length + Dual-Head Confidence Guard)

    private fun correctV2(text: String): String {
        val sess = session ?: return text
        val e    = env     ?: return text

        val bodyLimit = (maxLen - 2).coerceAtLeast(1)
        val head = if (text.length > bodyLimit) text.substring(0, bodyLimit) else text
        val tail = if (text.length > bodyLimit) text.substring(bodyLimit) else ""
        val seqLen = head.length + 2

        v2InputIds[0] = clsId
        v2AttnMask[0] = 1L
        for (i in head.indices) {
            val ch = head[i]
            val code = ch.code
            v2InputIds[i + 1] = if (code < 128) asciiLookup[code] else charVocab[ch.toString()] ?: unkId
            v2AttnMask[i + 1] = 1L
        }
        v2InputIds[head.length + 1] = sepId
        v2AttnMask[head.length + 1] = 1L

        val shape = longArrayOf(1L, seqLen.toLong())
        var idsTensor: OnnxTensor? = null
        var maskTensor: OnnxTensor? = null
        var result: OrtSession.Result? = null
        return try {
            idsTensor  = OnnxTensor.createTensor(e, LongBuffer.wrap(v2InputIds, 0, seqLen), shape)
            maskTensor = OnnxTensor.createTensor(e, LongBuffer.wrap(v2AttnMask, 0, seqLen), shape)
            result = sess.run(mapOf("input_ids" to idsTensor, "attention_mask" to maskTensor))

            val numOps = opTagArr.size
            val numIns = insTagArr.size
            val opTensor  = (result["op_logits"].orElse(result[0]) as OnnxTensor)
            val insTensor = (result["ins_logits"].orElse(result[1]) as OnnxTensor)
            opTensor.floatBuffer.get(v2OpBuf, 0, seqLen * numOps)
            insTensor.floatBuffer.get(v2InsBuf, 0, seqLen * numIns)

            val decoded = decodeDualHead(
                noisyHead = head,
                opLogits = v2OpBuf,
                insLogits = v2InsBuf,
                opTags = opTagArr,
                insTags = insTagArr,
                opKeepId = opKeepId,
                insNoneId = insNoneId,
                opConfThreshold = opConfThreshold,
                insConfThreshold = insConfThreshold
            )
            if (tail.isEmpty()) decoded else decoded + tail
        } catch (ex: Exception) {
            Log.e(TAG, "v2 OCR correction failed, falling back to raw text: ${ex.message}", ex)
            text
        } finally {
            runCatching { result?.close() }
            runCatching { idsTensor?.close() }
            runCatching { maskTensor?.close() }
        }
    }

    // v1 Inference (Legacy Fixed-160 Single-Head)

    private fun correctV1(text: String): String {
        val sess = session ?: return text
        val e    = env     ?: return text

        val noisy = text.take(DEFAULT_MAX_LEN_V1 - 2)

        v1InputIds.fill(padId)
        v1AttnMask.fill(0L)
        v1InputIds[0] = clsId; v1AttnMask[0] = 1L
        noisy.forEachIndexed { i, ch ->
            val code = ch.code
            v1InputIds[i + 1] = if (code < 128) asciiLookup[code] else charVocab[ch.toString()] ?: unkId
            v1AttnMask[i + 1] = 1L
        }
        v1InputIds[noisy.length + 1] = sepId
        v1AttnMask[noisy.length + 1] = 1L

        var idsTensor: OnnxTensor? = null
        var maskTensor: OnnxTensor? = null
        var result: OrtSession.Result? = null
        return try {
            idsTensor  = OnnxTensor.createTensor(e, LongBuffer.wrap(v1InputIds), v1InputShape)
            maskTensor = OnnxTensor.createTensor(e, LongBuffer.wrap(v1AttnMask), v1InputShape)
            result = sess.run(mapOf("input_ids" to idsTensor, "attention_mask" to maskTensor))

            (result[0] as OnnxTensor).floatBuffer.get(v1OutputBuf, 0, DEFAULT_MAX_LEN_V1 * v1NumTags)

            val sb = StringBuilder(noisy.length)
            for (i in noisy.indices) {
                val off = (i + 1) * v1NumTags
                var maxIdx = 0
                for (j in 1 until v1NumTags) {
                    if (v1OutputBuf[off + j] > v1OutputBuf[off + maxIdx]) maxIdx = j
                }
                applyV1Tag(sb, noisy[i], v1TagArr[maxIdx])
            }
            sb.toString()
        } catch (ex: Exception) {
            Log.e(TAG, "v1 OCR correction failed, falling back to raw text: ${ex.message}", ex)
            text
        } finally {
            runCatching { result?.close() }
            runCatching { idsTensor?.close() }
            runCatching { maskTensor?.close() }
        }
    }

    // Pure Decoding Helpers (JVM Unit-Testable)

    /**
     * Decode Dual-Head flat logit buffers `[seqLen * numOps]` and `[seqLen * numIns]`
     * (position 0 is `[CLS]`, positions `1..noisyHead.length` correspond to [noisyHead])
     * with calibrated softmax Confidence Guard on both heads.
     */
    internal fun decodeDualHead(
        noisyHead: String,
        opLogits: FloatArray,
        insLogits: FloatArray,
        opTags: Array<String>,
        insTags: Array<String>,
        opKeepId: Int = 0,
        insNoneId: Int = 0,
        opConfThreshold: Float = 0.75f,
        insConfThreshold: Float = 0.75f
    ): String {
        val numOps = opTags.size
        val numIns = insTags.size
        val sb = StringBuilder(noisyHead.length + 8)

        for (i in noisyHead.indices) {
            val pos = i + 1 // skip [CLS]
            val ch = noisyHead[i]

            // Head 1: KEEP / DELETE / R_<c>
            val opOff = pos * numOps
            var opIdx = argmax(opLogits, opOff, numOps)
            if (opIdx != opKeepId) {
                val prob = softmaxProbAt(opLogits, opOff, numOps, opIdx)
                if (prob < opConfThreshold) opIdx = opKeepId
            }
            val opTag = opTags[opIdx]
            when {
                opTag == "KEEP"       -> sb.append(ch)
                opTag == "DELETE"     -> {}
                opTag.startsWith("R_") -> sb.append(opTag, 2, opTag.length)
                else                  -> sb.append(ch)
            }

            // Head 2: NONE / I_<c> (insert immediately after char i)
            val insOff = pos * numIns
            var insIdx = argmax(insLogits, insOff, numIns)
            if (insIdx != insNoneId) {
                val prob = softmaxProbAt(insLogits, insOff, numIns, insIdx)
                if (prob < insConfThreshold) insIdx = insNoneId
            }
            val insTag = insTags[insIdx]
            if (insTag.startsWith("I_")) {
                sb.append(insTag, 2, insTag.length)
            }
        }
        return sb.toString()
    }

    internal fun argmax(buf: FloatArray, offset: Int, count: Int): Int {
        var bestIdx = 0
        var bestVal = buf[offset]
        for (j in 1 until count) {
            val v = buf[offset + j]
            if (v > bestVal) {
                bestVal = v
                bestIdx = j
            }
        }
        return bestIdx
    }

    internal fun softmaxProbAt(buf: FloatArray, offset: Int, count: Int, maxIdx: Int): Float {
        val maxVal = buf[offset + maxIdx].toDouble()
        var denom = 0.0
        for (j in 0 until count) {
            denom += exp(buf[offset + j].toDouble() - maxVal)
        }
        return (1.0 / denom).toFloat()
    }

    internal fun setV2ForTesting(enabled: Boolean) {
        isV2 = enabled
    }

    // Internal Utilities

    private fun applyV1Tag(sb: StringBuilder, ch: Char, tag: String) {
        when {
            tag == "K"           -> sb.append(ch)
            tag == "D"           -> {}
            tag.startsWith("R_") -> sb.append(tag.substring(2))
            tag.startsWith("I_") -> { sb.append(ch); sb.append(tag.substring(2)) }
            else                 -> sb.append(ch)
        }
    }

    private fun hasAsset(context: Context, assetPath: String): Boolean =
        try {
            context.assets.open(assetPath).use { true }
        } catch (_: Exception) {
            false
        }

    private fun rebuildAsciiLookup() {
        asciiLookup.fill(unkId)
        charVocab.forEach { (chStr, id) ->
            if (chStr.length == 1) {
                val code = chStr[0].code
                if (code < asciiLookup.size) asciiLookup[code] = id
            }
        }
    }

    private fun parseStringLongMap(json: JSONObject): Map<String, Long> =
        buildMap(json.length()) {
            json.keys().forEach { key -> put(key, json.getLong(key)) }
        }

    private fun parseIdToTagArray(json: JSONObject, defaultTag: String): Array<String> {
        var maxId = -1
        json.keys().forEach { tag ->
            val id = json.getInt(tag)
            if (id > maxId) maxId = id
        }
        val arr = Array(maxId + 1) { defaultTag }
        json.keys().forEach { tag ->
            arr[json.getInt(tag)] = tag
        }
        return arr
    }
}
