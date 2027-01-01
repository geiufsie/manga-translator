package com.mangatranslator.translate

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.SpeculativeDecodingConfig
import com.google.ai.edge.litertlm.SpeculativeDecodingMode
import com.google.ai.edge.litertlm.ThinkingConfig
import com.mangatranslator.ocr.SourceLanguage
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * On-device offline translation engine powered by LiteRT-LM (Gemma 4 E2B GPU).
 *
 * Uses compact [1]..[N] streaming prompt + [Conversation.clone] caching verified on Snapdragon 8s Gen 3
 * for ~19 tok/s decode and ~1s time-to-first-bubble without network or API keys.
 */
@OptIn(ExperimentalApi::class)
open class LocalGemmaTranslateClient(
    private val context: Context? = null,
    private val prefs: SharedPreferences? = null,
    private val modelDirOverride: File? = null
) {
    companion object {
        private const val TAG = "LocalGemmaTranslate"
        private const val MAX_CONTEXT_TOKENS = 2048
        private const val MAX_CACHED_CONVS = 3
        private const val INFERENCE_TIMEOUT_SEC = 90L
        private val BRACKET_TAG_REGEX = Regex("""\[(\d+)]\s*""")
        private val ROLE_PREFIX_REGEX = Regex("""^(?:Dì|Cháu|Tôi|Mình|Anh|Em|Chị|Cô|Chú|Bà|Ông)\s*:\s*""")

        internal fun formatBenchmarkLog(
            bubbleCount: Int,
            prefillTokens: Int,
            prefillTokPerSec: Double,
            decodeTokens: Int,
            decodeTokPerSec: Double,
            sdkTtftMs: Long?,
            wallTtftMs: Long,
            totalMs: Long,
            usedClone: Boolean
        ): String {
            val ttftDisplay = sdkTtftMs ?: wallTtftMs
            val prefillStr = if (prefillTokPerSec > 0.0) {
                "${prefillTokens}tok @ ${String.format(java.util.Locale.US, "%.1f", prefillTokPerSec)} tok/s"
            } else {
                "n/a"
            }
            val decodeStr = if (decodeTokPerSec > 0.0) {
                "${decodeTokens}tok @ ${String.format(java.util.Locale.US, "%.1f", decodeTokPerSec)} tok/s"
            } else if (decodeTokens > 0 && totalMs > 0L) {
                val approx = decodeTokens * 1000.0 / (totalMs - wallTtftMs.coerceAtLeast(0L)).coerceAtLeast(1L)
                "${decodeTokens}tok @ ~${String.format(java.util.Locale.US, "%.1f", approx)} tok/s"
            } else {
                "n/a"
            }
            return "⚡ LocalGemma bench | bubbles=$bubbleCount | prefill=$prefillStr | decode=$decodeStr | " +
                "TTFT=${ttftDisplay}ms (wall=${wallTtftMs}ms) | total=${totalMs}ms | clone=$usedClone"
        }
    }

    var targetLanguage: TargetLanguage = TargetLanguage.VIETNAMESE
    var sourceLanguage: SourceLanguage = SourceLanguage.JAPANESE
    var characterRelationship: String = ""
    var innerThoughtPronouns: String = ""
    var bubbleDistinctionEnabled: Boolean = true
    var vnHistory: List<Pair<String, String>> = emptyList()

    internal var streamCallbackDispatcher: CoroutineDispatcher = Dispatchers.Main

    private val inferenceMutex = Mutex()
    private var engine: Engine? = null
    private var loadedModelPath: String? = null
    private val convCache = LinkedHashMap<String, Conversation>(4, 0.75f, true)

    open fun recommendedModelDir(): String {
        val dir = modelDirOverride
            ?: context?.getExternalFilesDir(null)
            ?: File("/sdcard/Android/data/com.mangatranslator/files")
        return dir.absolutePath
    }

    open fun resolveModelFile(): File? {
        val customPath = prefs?.getString("local_gemma_model_path", null)?.trim()
        if (!customPath.isNullOrEmpty()) {
            val f = File(customPath)
            if (f.isFile && f.canRead() && f.length() > 0L) return f
        }

        val dirs = linkedSetOf<File>().apply {
            modelDirOverride?.let { add(it); add(File(it, "models")) }
            context?.getExternalFilesDir(null)?.let { add(it); add(File(it, "models")) }
            context?.filesDir?.let { add(it); add(File(it, "models")) }
            add(File("/sdcard/Android/data/com.mangatranslator/files"))
            add(File("/sdcard/Android/data/com.mangatranslator/files/models"))
        }

        val candidates = dirs
            .filter { it.isDirectory }
            .flatMap { dir ->
                dir.listFiles()?.filter { f ->
                    f.isFile && f.canRead() && f.length() > 0L && f.name.endsWith(".litertlm", ignoreCase = true)
                }.orEmpty()
            }
            .distinctBy { it.absolutePath }

        if (candidates.isEmpty()) return null

        // Prefer GPU text-4bit builds over NPU binaries (Backend.GPU rejects Qualcomm NPU precompiled sections)
        return candidates.sortedWith(
            compareByDescending<File> {
                val n = it.name.lowercase()
                !n.contains("qualcomm") && !n.contains("sm86") && !n.contains("npu")
            }.thenByDescending {
                val n = it.name.lowercase()
                n.contains("gpu") || n.contains("octav")
            }.thenByDescending { it.lastModified() }
        ).firstOrNull()
    }

    open fun hasModel(): Boolean = resolveModelFile() != null

    open fun isLoaded(): Boolean = engine != null

    open fun modelSummary(): String? {
        val f = resolveModelFile() ?: return null
        val gb = f.length() / (1024.0 * 1024.0 * 1024.0)
        return "${f.name} (${"%.2f".format(gb)} GiB)"
    }

    suspend fun warmup(): Boolean = withContext(Dispatchers.IO) {
        val modelFile = resolveModelFile() ?: return@withContext false
        inferenceMutex.withLock {
            ensureEngine(modelFile)
            true
        }
    }

    open suspend fun translateBatch(
        texts: List<String>,
        mangaHistory: Pair<List<String>, List<String>>? = null
    ): List<String> =
        translateBatchStreaming(texts, mangaHistory = mangaHistory) { _, _ -> }

    open suspend fun translateBatchStreaming(
        texts: List<String>,
        mangaHistory: Pair<List<String>, List<String>>? = null,
        onPartialResult: suspend (index: Int, translation: String) -> Unit
    ): List<String> = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext emptyList()
        val modelFile = resolveModelFile()
            ?: throw IllegalStateException("Chưa tìm thấy file .litertlm tại ${recommendedModelDir()}")

        val sysPrompt = buildCompactSystemPrompt()
        val userPrompt = buildCompactUserPrompt(texts, mangaHistory)
        val maxOutputTokens = (texts.size * 48).coerceIn(384, 1024)

        val rawOutput = inferenceMutex.withLock {
            val eng = ensureEngine(modelFile)
            val baseConv = getOrCreateBaseConversation(eng, sysPrompt)
            val specOff = SpeculativeDecodingConfig(SpeculativeDecodingMode.OFF)
            var usedClone = true
            val pageConv = try {
                baseConv.clone()
            } catch (_: Throwable) {
                usedClone = false
                eng.createConversation(
                    ConversationConfig(
                        Contents.of(sysPrompt),
                        emptyList(),
                        emptyList(),
                        SamplerConfig(1, 1.0, 0.0, 42),
                        false,
                        emptyList(),
                        emptyMap(),
                        null,
                        true,
                        maxOutputTokens,
                        ThinkingConfig(false, 0),
                        false,
                        false,
                        null,
                        specOff
                    )
                )
            }

            pageConv.use { conv ->
                val sb = StringBuilder()
                val latch = CountDownLatch(1)
                val streamErrorRef = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
                var emittedUpTo = 0
                val expectedCount = texts.size
                val tInfer0 = System.currentTimeMillis()
                val firstTokenMs = java.util.concurrent.atomic.AtomicLong(-1L)

                val cb = object : MessageCallback {
                    override fun onMessage(message: Message) {
                        val delta = extractDeltaText(message)
                        if (delta.isEmpty()) return
                        firstTokenMs.compareAndSet(-1L, System.currentTimeMillis())
                        val cur: String
                        synchronized(sb) {
                            sb.append(delta)
                            cur = sb.toString()
                        }
                        while (emittedUpTo < expectedCount - 1) {
                            val nextTag = "[${emittedUpTo + 2}]"
                            if (!cur.contains(nextTag)) break
                            val curTag = "[${emittedUpTo + 1}]"
                            val startIdx = cur.indexOf(curTag)
                            val endIdx = cur.indexOf(nextTag)
                            if (startIdx in 0 until endIdx) {
                                val segment = cleanTranslatedBubble(
                                    cur.substring(startIdx + curTag.length, endIdx)
                                )
                                if (segment.isNotBlank()) {
                                    val idxToEmit = emittedUpTo
                                    // Post callback asynchronously via blocking/main dispatcher outside lock?
                                    // We collect emissions sequentially on the streaming thread below using runBlocking or post after chunk?
                                    // Keeping callback dispatch lightweight via pending list:
                                    synchronized(pendingEmissions) {
                                        pendingEmissions.add(idxToEmit to segment)
                                    }
                                }
                            }
                            emittedUpTo++
                        }
                    }

                    val pendingEmissions = mutableListOf<Pair<Int, String>>()

                    override fun onDone() {
                        latch.countDown()
                    }

                    override fun onError(throwable: Throwable) {
                        streamErrorRef.set(throwable)
                        latch.countDown()
                    }
                }

                conv.sendMessageAsync(
                    userPrompt,
                    cb,
                    emptyMap(),
                    null,
                    null,
                    null,
                    maxOutputTokens,
                    ThinkingConfig(false, 0)
                )

                // Poll tiny intervals so partial bubbles hit UI immediately during streaming
                val deadlineMs = System.currentTimeMillis() + INFERENCE_TIMEOUT_SEC * 1000L
                val alreadyDispatched = BooleanArray(expectedCount)
                while (latch.count > 0 && System.currentTimeMillis() < deadlineMs) {
                    val toEmit: List<Pair<Int, String>>
                    synchronized(cb.pendingEmissions) {
                        toEmit = cb.pendingEmissions.toList()
                        cb.pendingEmissions.clear()
                    }
                    for ((idx, text) in toEmit) {
                        if (idx in 0 until expectedCount && !alreadyDispatched[idx]) {
                            alreadyDispatched[idx] = true
                            withContext(streamCallbackDispatcher) {
                                onPartialResult(idx, text)
                            }
                        }
                    }
                    latch.await(40, TimeUnit.MILLISECONDS)
                }

                // Flush any remaining buffered partial emissions
                val tailEmit: List<Pair<Int, String>>
                synchronized(cb.pendingEmissions) {
                    tailEmit = cb.pendingEmissions.toList()
                    cb.pendingEmissions.clear()
                }
                for ((idx, text) in tailEmit) {
                    if (idx in 0 until expectedCount && !alreadyDispatched[idx]) {
                        alreadyDispatched[idx] = true
                        withContext(streamCallbackDispatcher) {
                            onPartialResult(idx, text)
                        }
                    }
                }

                streamErrorRef.get()?.let { throw it }
                if (latch.count > 0) {
                    runCatching {
                        conv.javaClass.getMethod("cancelProcess").invoke(conv)
                    }
                    throw IllegalStateException("Local Gemma 4 timeout after ${INFERENCE_TIMEOUT_SEC}s")
                }

                val totalMs = System.currentTimeMillis() - tInfer0
                val ftMs = firstTokenMs.get()
                val wallTtftMs = if (ftMs >= 0L) ftMs - tInfer0 else -1L
                val bench = runCatching { conv.getBenchmarkInfo() }.getOrNull()
                val sdkTtftMs = bench?.timeToFirstTokenInSecond
                    ?.takeIf { it > 0.0 }
                    ?.let { (it * 1000.0).toLong() }
                Log.i(
                    TAG,
                    formatBenchmarkLog(
                        bubbleCount = expectedCount,
                        prefillTokens = bench?.lastPrefillTokenCount ?: -1,
                        prefillTokPerSec = bench?.lastPrefillTokensPerSecond ?: -1.0,
                        decodeTokens = bench?.lastDecodeTokenCount ?: -1,
                        decodeTokPerSec = bench?.lastDecodeTokensPerSecond ?: -1.0,
                        sdkTtftMs = sdkTtftMs,
                        wallTtftMs = wallTtftMs,
                        totalMs = totalMs,
                        usedClone = usedClone
                    )
                )

                val finalRaw = synchronized(sb) { sb.toString().trim() }
                Pair(finalRaw, alreadyDispatched)
            }
        }

        val parsed = parseBracketedLines(rawOutput.first, texts.size)
        val dispatched = rawOutput.second
        for (i in parsed.indices) {
            val t = parsed[i]
            if (t.isNotBlank() && !dispatched[i]) {
                withContext(streamCallbackDispatcher) {
                    onPartialResult(i, t)
                }
            }
        }
        parsed
    }

    private fun ensureEngine(modelFile: File): Engine {
        engine?.let { existing ->
            if (loadedModelPath == modelFile.absolutePath) return existing
            closeUnlocked()
        }

        ExperimentalFlags.enableBenchmark = true
        val cacheRoot = context?.cacheDir ?: context?.filesDir ?: modelFile.parentFile
        val cacheDir = File(cacheRoot, "litert_cache").apply { mkdirs() }
        val specOff = SpeculativeDecodingConfig(SpeculativeDecodingMode.OFF)
        val cfg = EngineConfig(
            modelFile.absolutePath,
            Backend.GPU(),
            null,
            null,
            MAX_CONTEXT_TOKENS,
            null,
            cacheDir.absolutePath,
            null,
            specOff
        )
        val tInit0 = System.currentTimeMillis()
        val created = try {
            val gpuEngine = Engine(cfg)
            try {
                gpuEngine.initialize()
                Log.i(TAG, "Loaded GPU model: ${modelFile.name} in ${System.currentTimeMillis() - tInit0}ms")
                gpuEngine
            } catch (gpuErr: Throwable) {
                runCatching { gpuEngine.close() }
                throw gpuErr
            }
        } catch (gpuErr: Throwable) {
            Log.w(TAG, "GPU init failed for ${modelFile.name}, falling back to CPU: ${gpuErr.javaClass.simpleName}: ${gpuErr.message}")
            val cpuCfg = EngineConfig(
                modelFile.absolutePath,
                Backend.CPU(),
                null,
                null,
                MAX_CONTEXT_TOKENS,
                null,
                cacheDir.absolutePath,
                null,
                specOff
            )
            val cpuEngine = Engine(cpuCfg)
            try {
                cpuEngine.initialize()
                Log.i(TAG, "Loaded CPU fallback model: ${modelFile.name} in ${System.currentTimeMillis() - tInit0}ms")
                cpuEngine
            } catch (cpuErr: Throwable) {
                runCatching { cpuEngine.close() }
                throw cpuErr
            }
        }
        engine = created
        loadedModelPath = modelFile.absolutePath
        return created
    }

    private fun getOrCreateBaseConversation(eng: Engine, sysPrompt: String): Conversation {
        convCache[sysPrompt]?.let { return it }
        val specOff = SpeculativeDecodingConfig(SpeculativeDecodingMode.OFF)
        val conv = eng.createConversation(
            ConversationConfig(
                Contents.of(sysPrompt),
                emptyList(),
                emptyList(),
                SamplerConfig(1, 1.0, 0.0, 42),
                false,
                emptyList(),
                emptyMap(),
                null,
                true,
                512,
                ThinkingConfig(false, 0),
                false,
                false,
                null,
                specOff
            )
        )
        while (convCache.size >= MAX_CACHED_CONVS) {
            val oldestKey = convCache.keys.firstOrNull() ?: break
            runCatching { convCache.remove(oldestKey)?.close() }
        }
        convCache[sysPrompt] = conv
        return conv
    }

    internal fun buildCompactSystemPrompt(): String {
        val relLine = formatCompactRelationship()
        if (targetLanguage != TargetLanguage.VIETNAMESE) {
            val srcName = when (sourceLanguage) {
                SourceLanguage.CHINESE -> "Chinese"
                SourceLanguage.ENGLISH -> "English"
                else -> "Japanese"
            }
            val tgtName = targetLanguage.promptName
            return buildString {
                append("Translate $srcName manga/doujinshi 18+ to natural $tgtName.\n")
                append("Rules:\n")
                if (bubbleDistinctionEnabled) {
                    append("- Strip labels [THOẠI...], [NỘI TÂM...], [NGOÀI]; use them for tone/pronouns ([NỘI TÂM]/[NGOÀI] = first-person \"I/me\").\n")
                } else {
                    append("- Bubble labels are OFF: infer from context whether each line is direct dialogue (\"I/you\"), internal monologue (\"I/me\"), or narration/SFX. Do not assume floating text is narration.\n")
                }
                append("- Output EXACTLY lines `[1] ...` to `[N] ...` in $tgtName only, no JSON, no notes.\n")
                append("- Natural uncensored 18+ words (pussy, cock, blowjob, cum inside, I'm cumming). ALWAYS keep JP suffixes (-san, -chan, -kun, -sama, -senpai, -sensei...) attached to names with space-hyphen (\"Shiori -san\", \"Komi -chan\").\n")
                if (relLine.isNotEmpty()) append(relLine)
            }.trimEnd()
        }

        val srcHint = when (sourceLanguage) {
            SourceLanguage.ENGLISH -> "manga/comic tiếng Anh"
            SourceLanguage.CHINESE -> "manhua/doujinshi tiếng Trung"
            else -> "manga/doujinshi tiếng Nhật"
        }
        return buildString {
            append("Dịch giả $srcHint 18+ sang tiếng Việt tự nhiên.\n")
            append("Quy tắc:\n")
            if (bubbleDistinctionEnabled) {
                append("- Bỏ hoàn toàn nhãn [THOẠI...], [NỘI TÂM...], [NGOÀI] khỏi kết quả; chỉ dùng để chọn xưng hô:\n")
                append("  + [THOẠI | XƯNG HÔ: a - b]: thoại trực tiếp dùng đúng cặp a-b; [THOẠI] thường thì tự nhiên theo ngữ cảnh (cậu-tớ, tôi-cậu, anh-em).\n")
                append("  + [NỘI TÂM | XƯNG HÔ: ...] / [NGOÀI]: độc thoại tự sự (\"tôi/mình\" + \"bà ấy/thằng bé...\"), KHÔNG dùng \"anh-em\" đối thoại.\n")
            } else {
                append("- Không có nhãn phân biệt bóng thoại: tự suy luận theo ngữ cảnh câu nào là thoại trực tiếp (dùng xưng hô theo quan hệ hoặc tự nhiên: cậu-tớ, tôi-cậu, anh-em), câu nào là suy nghĩ nội tâm/tự sự (\"tôi/mình\" + \"bà ấy/thằng bé...\", KHÔNG dùng \"anh-em\" đối thoại). Không mặc định text ngoài bóng là dẫn truyện.\n")
            }
            append("- Xuất ĐÚNG từng dòng `[1] ...` đến `[N] ...`, KHÔNG JSON, KHÔNG giải thích, KHÔNG chừa chữ gốc.\n")
            append("- 18+ thô/tự nhiên (không Hán Việt): おまんこ/小穴/pussy→lồn/chỗ kia, チンポ/肉棒/cock→cặc, フェラ/blowjob→bú/mút, 中出し/creampie→bắn vào trong, イく→ra rồi/tới rồi, ビクッ→rùng mình, ズブッ→Slup.\n")
            append("- Hậu tố Nhật đi kèm tên riêng (-san, -chan, -kun, -sama, -senpai, -sensei, -dono...): BẮT BUỘC giữ nguyên hậu tố (không dịch/không bỏ), có cách + gạch ngang (\"Shiori -san\", \"Komi -chan\").\n")
            if (relLine.isNotEmpty()) append(relLine)
        }.trimEnd()
    }

    internal fun formatCompactRelationship(): String {
        if (targetLanguage != TargetLanguage.VIETNAMESE) {
            val tgtName = targetLanguage.promptName
            return if (bubbleDistinctionEnabled) {
                "Style: natural $tgtName (I/you for [THOẠI], I/me for [NỘI TÂM])."
            } else {
                "Style: natural $tgtName (infer I/you for dialogue, I/me for inner thought from context)."
            }
        }
        val rel = characterRelationship.trim()
        val inner = innerThoughtPronouns.trim()
        if (rel.isEmpty() && inner.isEmpty()) {
            return if (bubbleDistinctionEnabled) {
                "Quan hệ: chưa cài đặt ([NỘI TÂM] xưng tôi/mình)."
            } else {
                "Quan hệ: chưa cài đặt (tự phân biệt thoại & nội tâm theo ngữ cảnh; nội tâm xưng tôi/mình)."
            }
        }
        val sb = StringBuilder()
        if (rel.isNotEmpty()) {
            // Condense verbose anatomy explanations from Character Sheet while keeping all characters, genders, and pronouns
            val lines = rel.lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map { line ->
                    line.replace(Regex("""\s*—\s*(?:có|has)\s+[^;\n]+"""), "")
                        .replace(Regex("""\s*;\s*(?:có thể|CAN|KHÔNG thể|CANNOT)\b[^\n]*"""), "")
                        .replace(Regex("""^\s*[•*-]\s*"""), "")
                        .trim()
                }
                .filter { it.isNotEmpty() }
            val compactRel = lines.joinToString("; ").take(450)
            if (targetLanguage == TargetLanguage.ENGLISH) {
                sb.append("Relation: $compactRel")
            } else {
                sb.append("Quan hệ: $compactRel")
            }
        }
        if (inner.isNotEmpty()) {
            val cleanInner = inner.lines().joinToString(" / ") { it.trim() }.trim()
            if (sb.isNotEmpty()) sb.append(" | ")
            sb.append(if (targetLanguage == TargetLanguage.ENGLISH) "Inner: $cleanInner" else "Nội tâm: $cleanInner")
        }
        return sb.toString()
    }

    internal fun buildCompactUserPrompt(
        texts: List<String>,
        mangaHistory: Pair<List<String>, List<String>>? = null
    ): String {
        val sb = StringBuilder()

        // Keep history concise on 2B to avoid hurting TTFT/prefill budget
        val isNonVn = targetLanguage != TargetLanguage.VIETNAMESE
        if (vnHistory.isNotEmpty()) {
            sb.append(if (isNonVn) "Context:\n" else "Ngữ cảnh:\n")
            vnHistory.takeLast(2).forEach { (orig, trans) ->
                val o = TranslationPrompts.stripBubbleTags(orig).take(60)
                val t = trans.take(60)
                sb.append("- $o => $t\n")
            }
        } else if (texts.size > 1 && mangaHistory != null) {
            val (prevOrig, prevTrans) = mangaHistory
            if (prevOrig.isNotEmpty() && prevTrans.isNotEmpty()) {
                sb.append(if (isNonVn) "Prev page:\n" else "Trang trước:\n")
                prevOrig.indices.take(3).forEach { i ->
                    val o = TranslationPrompts.stripBubbleTags(prevOrig[i]).take(45)
                    val t = prevTrans.getOrElse(i) { "" }.take(45)
                    if (t.isNotBlank()) sb.append("- $o => $t\n")
                }
            }
        }

        val n = texts.size
        if (isNonVn) {
            sb.append("Translate $n lines to ${targetLanguage.promptName} ([1]..[$n]):\n")
        } else {
            sb.append("Dịch $n dòng sang tiếng Việt ([1]..[$n]):\n")
        }
        val effRel = if (isNonVn) "" else characterRelationship
        val effInner = if (isNonVn) "" else innerThoughtPronouns
        texts.forEachIndexed { i, text ->
            val tagged = TranslationPrompts.tagInputLine(
                text,
                relationship = effRel,
                innerPronouns = effInner,
                bubbleDistinction = bubbleDistinctionEnabled
            )
            sb.append("[${i + 1}] $tagged\n")
        }
        return sb.toString().trimEnd()
    }

    internal fun parseBracketedLines(response: String, count: Int): List<String> {
        val cleaned = TranslationPrompts.stripThinkingTags(response)
        val results = Array(count) { "" }
        val matches = BRACKET_TAG_REGEX.findAll(cleaned).toList()

        if (matches.isNotEmpty()) {
            for (mIdx in matches.indices) {
                val m = matches[mIdx]
                val num = m.groupValues[1].toIntOrNull() ?: continue
                val targetIdx = num - 1
                if (targetIdx !in 0 until count) continue
                val bodyStart = m.range.last + 1
                val bodyEnd = if (mIdx + 1 < matches.size) matches[mIdx + 1].range.first else cleaned.length
                if (bodyEnd > bodyStart) {
                    val text = cleanTranslatedBubble(cleaned.substring(bodyStart, bodyEnd))
                    if (text.isNotEmpty() && results[targetIdx].isEmpty()) {
                        results[targetIdx] = text
                    }
                }
            }
        }

        if (results.all { it.isEmpty() }) {
            return TranslationPrompts.parseNumberedLines(cleaned, count)
                .map { cleanTranslatedBubble(it) }
        }
        return results.toList()
    }

    private fun cleanTranslatedBubble(raw: String): String {
        var s = TranslationPrompts.stripBubbleTags(raw)
            .replace('\r', ' ')
            .replace('\n', ' ')
            .replace(Regex("""\s{2,}"""), " ")
            .trim()
        s = ROLE_PREFIX_REGEX.replace(s, "").trim()
        return s
    }

    private fun extractDeltaText(msg: Message): String {
        val parts = msg.contents.contents
        if (parts.isEmpty()) return msg.contents.toString()
        val sb = StringBuilder()
        for (c in parts) {
            if (c is com.google.ai.edge.litertlm.Content.Text) sb.append(c.text)
            else sb.append(c.toString())
        }
        return sb.toString()
    }

    private fun closeUnlocked() {
        convCache.values.forEach { runCatching { it.close() } }
        convCache.clear()
        runCatching { engine?.close() }
        engine = null
        loadedModelPath = null
    }

    open fun close() {
        closeUnlocked()
    }
}
