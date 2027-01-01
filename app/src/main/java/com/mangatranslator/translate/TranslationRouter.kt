package com.mangatranslator.translate

import android.content.SharedPreferences
import android.util.Log
import com.mangatranslator.model.ErrorCode
import com.mangatranslator.ocr.SourceLanguage
import com.mangatranslator.util.rethrowIfCancellation
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

open class TranslationException(message: String, val httpCode: Int = 0) : Exception(message)
class QuotaExceededException(message: String) : TranslationException(message, 456)

enum class TranslationEngine { GEMINI, GROQ, CLOUDFLARE, NVIDIA_NIM, GOOGLE, LOCAL_GEMMA4 }

/** Per-engine request stats tracked in-memory. Kept permanently. */
class EngineStats {
    @Volatile var total         = 0
    @Volatile var ok            = 0
    @Volatile var fail          = 0
    @Volatile var lastError     = 0  // last non-2xx HTTP code; 0 = no error recorded yet
    @Volatile var lastErrorCode = "" // Custom ErrorCode string, e.g. "E429", "E503"
    fun reset() { total = 0; ok = 0; fail = 0; lastError = 0; lastErrorCode = "" }
}

/**
 * Điều phối dịch thuật qua nhiều engine với chuỗi fallback tự động.
 *
 * Các engine được hỗ trợ (6 engine):
 *   GEMINI, GROQ, CLOUDFLARE, NVIDIA_NIM, GOOGLE, LOCAL_GEMMA4
 */
class TranslationRouter(
    private val gemini:     GeminiTranslateClient,
    private val groq:       GroqTranslateClient,
    private val cloudflare: CloudflareTranslateClient,
    private val nvidiaNim:  NvidiaNimTranslateClient,
    private val google:     GoogleTranslateClient,
    private val prefs: SharedPreferences? = null,
    private val localGemma: LocalGemmaTranslateClient? = null
) {
    companion object {
        private val BRACKET_GARBAGE = Regex("""(?:\[[^\]]*]|【[^】]*】|［[^］]*］)""")
        private val HONORIFIC_HYPHEN = Regex(
            """([A-Za-zÀ-ɏ]+)-(chan|kun|san|sama|senpai|sensei|tan|dono|hime|nii|nee)\b""",
            RegexOption.IGNORE_CASE
        )
        private val HONORIFIC_NAKED = Regex(
            """([A-Za-zÀ-ɏ]{3,})(chan|kun|san|sama|senpai|sensei|tan|dono|hime|nii|nee)\b""",
            RegexOption.IGNORE_CASE
        )
        // Stray Japanese/Chinese/Korean characters (e.g. trailing っ, つ, ッ, ー, Kanji, CJK brackets)
        private val CJK_SCRIPT_REGEX = Regex(
            """[\u3000-\u303F\u3040-\u309F\u30A0-\u30FF\u31F0-\u31FF\u3400-\u4DBF\u4E00-\u9FFF\uF900-\uFAFF\uAC00-\uD7AF\u1100-\u11FF\uFF65-\uFF9F\uFF5E]+"""
        )
        private val EMPTY_BRACKETS_REGEX = Regex("""\(\s*\)|\[\s*\]|\{\s*\}""")
        private val SPACE_BEFORE_PUNCT_REGEX = Regex("""\s+([!?.,;:])""")
        private val MULTI_SPACE_REGEX = Regex(""" {2,}""")

        private val CJK_TARGET_LANGUAGES = setOf(
            TargetLanguage.CHINESE,
            TargetLanguage.JAPANESE,
            TargetLanguage.KOREAN
        )
        private val KANA_REGEX = Regex("""[\u3040-\u30FF\u31F0-\u31FF\uFF65-\uFF9F]""")

        /**
         * Remove stray Japanese/Chinese/Korean scripts & CJK punctuation left behind by LLMs
         * (e.g. trailing "っ", "つ", "ッ", "ー", or untranslated parenthetical JP) while keeping
         * Vietnamese letters, numbers, standard punctuation, and character/Latin names intact.
         * Never call this for [CJK_TARGET_LANGUAGES] (ZH/JA/KO).
         */
        internal fun stripNonVietnameseScripts(text: String): String {
            val hadCjk = CJK_SCRIPT_REGEX.containsMatchIn(text)
            var s = text
                .replace('！', '!')
                .replace('？', '?')
                .replace("…", "...")
                .replace('（', '(')
                .replace('）', ')')
                .replace('：', ':')
                .replace('，', ',')
                .replace('、', ',')
            s = CJK_SCRIPT_REGEX.replace(s, "")
            s = EMPTY_BRACKETS_REGEX.replace(s, "")
            s = SPACE_BEFORE_PUNCT_REGEX.replace(s, "$1")
            s = MULTI_SPACE_REGEX.replace(s, " ").trim()
            if (hadCjk && s.none { it.isLetterOrDigit() }) return ""
            return s
        }

        internal fun stripResidualScripts(text: String, target: TargetLanguage): String =
            if (target in CJK_TARGET_LANGUAGES) text else stripNonVietnameseScripts(text)

        internal fun isMajorityJapanese(text: String): Boolean {
            if (text.isEmpty()) return false
            val japCount = text.count { c -> c.code in 0x3040..0x9FFF || c.code in 0xF900..0xFAFF }
            return japCount * 2 > text.length
        }

        internal fun isMajorityKana(text: String): Boolean {
            if (text.isEmpty()) return false
            val kanaCount = text.count { c -> KANA_REGEX.matches(c.toString()) }
            return kanaCount * 2 > text.length
        }

        /**
         * Language-aware untranslated detector covering all [SourceLanguage] x [TargetLanguage] pairs:
         * - Blank output is always untranslated.
         * - From ENGLISH: any non-blank output is accepted (no diacritic check, so proper nouns,
         *   titles, URLs, and all 59 target languages are never falsely retried).
         * - From JAPANESE/CHINESE: allow Hanzi/Kanji when [target] is JAPANESE or CHINESE
         *   (still rejecting kana-heavy output for JP->ZH).
         */
        internal fun isUntranslated(
            text: String,
            source: SourceLanguage,
            target: TargetLanguage
        ): Boolean {
            if (text.isBlank()) return true
            return when (source) {
                SourceLanguage.ENGLISH -> false
                SourceLanguage.JAPANESE -> when (target) {
                    TargetLanguage.JAPANESE -> false
                    TargetLanguage.CHINESE  -> isMajorityKana(text)
                    else                    -> isMajorityJapanese(text)
                }
                SourceLanguage.CHINESE -> when (target) {
                    TargetLanguage.JAPANESE, TargetLanguage.CHINESE -> false
                    else -> isMajorityJapanese(text)
                }
                SourceLanguage.KOREAN -> when (target) {
                    TargetLanguage.KOREAN -> false
                    else -> text.any { c -> c.code in 0xAC00..0xD7A3 }
                }
            }
        }
    }

    var activeEngine: TranslationEngine = TranslationEngine.GEMINI
    var preferLocalGemmaFallback: Boolean = prefs?.getBoolean("offline_prefer_gemma4", true) ?: true
    var onEngineSwitch: ((TranslationEngine) -> Unit)? = null
    var onAiError: ((String) -> Unit)? = null
    @Volatile var lastFailureCode: String? = null
    private var sourceLanguage: SourceLanguage = SourceLanguage.JAPANESE
    private var targetLanguage: TargetLanguage = gemini.targetLanguage
    var characterRelationship: String = ""
        private set
    private var _innerThoughtPronouns: String = prefs?.getString("inner_thought_pronouns", "") ?: ""
    val innerThoughtPronouns: String get() = _innerThoughtPronouns
    private var _bubbleDistinctionEnabled: Boolean = prefs?.getBoolean("bubble_distinction_enabled", true) ?: true
    val bubbleDistinctionEnabled: Boolean get() = _bubbleDistinctionEnabled
    @Volatile private var _wordReplacementsEnabled: Boolean = WordReplacementManager.isEnabled(prefs)
    val wordReplacementsEnabled: Boolean get() = _wordReplacementsEnabled
    @Volatile private var _wordReplacementRules: List<WordReplacementRule> = WordReplacementManager.loadOrMigrate(prefs)
    val wordReplacementRules: List<WordReplacementRule> get() = _wordReplacementRules

    fun setWordReplacementsEnabled(enabled: Boolean) {
        if (_wordReplacementsEnabled == enabled) return
        _wordReplacementsEnabled = enabled
        WordReplacementManager.setEnabled(prefs, enabled)
        translationCache.evictAll()
    }

    fun setWordReplacementRules(rules: List<WordReplacementRule>) {
        val cleaned = rules.mapNotNull { r ->
            val f = r.from.trim()
            if (f.isEmpty()) null else WordReplacementRule(f, r.to.trim())
        }
        _wordReplacementRules = cleaned
        WordReplacementManager.saveRules(prefs, cleaned)
        translationCache.evictAll()
    }

    // Stats (guarded by statsLock so overlapping API calls never race or lose updates)
    private val statsLock = Any()
    private val statsMap = TranslationEngine.values().associateWith { EngineStats() }
    private val consecutiveServerErrors = ConcurrentHashMap<TranslationEngine, Int>()
    private var statsDay = todayEpochDay()
    
    // Cache up to 500 recently translated sentences to save API calls and speed up re-translations
    private class StringLruCache(private val maxSize: Int) {
        private val map = object : LinkedHashMap<String, String>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > maxSize
        }
        @Synchronized fun get(key: String): String? = map[key]
        @Synchronized fun put(key: String, value: String) { map[key] = value }
        @Synchronized fun evictAll() { map.clear() }
    }
    private val translationCache = StringLruCache(500)

    init {
        loadStats()
        gemini.innerThoughtPronouns     = _innerThoughtPronouns
        groq.innerThoughtPronouns       = _innerThoughtPronouns
        cloudflare.innerThoughtPronouns = _innerThoughtPronouns
        nvidiaNim.innerThoughtPronouns  = _innerThoughtPronouns
        localGemma?.innerThoughtPronouns = _innerThoughtPronouns
        gemini.bubbleDistinctionEnabled     = _bubbleDistinctionEnabled
        groq.bubbleDistinctionEnabled       = _bubbleDistinctionEnabled
        cloudflare.bubbleDistinctionEnabled = _bubbleDistinctionEnabled
        nvidiaNim.bubbleDistinctionEnabled  = _bubbleDistinctionEnabled
        localGemma?.bubbleDistinctionEnabled = _bubbleDistinctionEnabled
    }

    private fun todayEpochDay(): Long = java.time.LocalDate.now().toEpochDay()

    private fun checkStatsReset() {
        val today = todayEpochDay()
        synchronized(statsLock) {
            if (statsDay != today) {
                statsDay = today
                statsMap.values.forEach { it.reset() }
                persistStatsLocked()
            }
        }
    }

    private fun persistStats() {
        synchronized(statsLock) { persistStatsLocked() }
    }

    private fun persistStatsLocked() {
        val p = prefs ?: return
        p.edit().apply {
            putLong("stats_day", statsDay)
            for (e in TranslationEngine.values()) {
                val s = statsMap.getValue(e)
                putInt("stats_${e.name}_ok",    s.ok)
                putInt("stats_${e.name}_fail",  s.fail)
                putInt("stats_${e.name}_total", s.total)
                putInt("stats_${e.name}_lerr",  s.lastError)
                putString("stats_${e.name}_lcode", s.lastErrorCode)
            }
            apply()
        }
    }

    private fun loadStats() {
        val p = prefs ?: return
        val today = todayEpochDay()
        val savedDay = p.getLong("stats_day", -1L)
        synchronized(statsLock) {
            if (savedDay != today) {
                statsDay = today
                statsMap.values.forEach { it.reset() }
                persistStatsLocked()
                return
            }
            statsDay = savedDay
            for (e in TranslationEngine.values()) {
                val s = statsMap.getValue(e)
                s.ok            = p.getInt("stats_${e.name}_ok",    0)
                s.fail          = p.getInt("stats_${e.name}_fail",  0)
                s.total         = p.getInt("stats_${e.name}_total", 0)
                s.lastError     = p.getInt("stats_${e.name}_lerr",  0)
                s.lastErrorCode = p.getString("stats_${e.name}_lcode", "") ?: ""
            }
        }
    }

    fun statsFor(engine: TranslationEngine): EngineStats {
        checkStatsReset()
        return statsMap.getValue(engine)
    }

    private val historyLock = Any()

    // VN conversation history — only used when vnModeActive = true
    var vnModeActive: Boolean = false
    private val vnHistory = mutableListOf<Pair<String, String>>()  // (original OCR, translated)
    private val MAX_VN_HISTORY_CHARS = 3000  // trim oldest when total chars exceed this

    private var vnHistoryTotalChars = 0
    fun clearVnHistory() {
        synchronized(historyLock) {
            vnHistory.clear()
            vnHistoryTotalChars = 0
            syncVnHistoryToClientsLocked()
        }
    }
    fun vnHistorySize(): Int = synchronized(historyLock) { vnHistory.size }

    // Manga page history — stores previous page for context (1-page lookback)
    private var mangaHistory: Pair<List<String>, List<String>>? = null  // (originals, translations)
    private var lastMangaTexts: List<String>? = null
    private var lastMangaTranslations: List<String>? = null
    fun clearMangaHistory() {
        synchronized(historyLock) {
            mangaHistory = null
            lastMangaTexts = null
            lastMangaTranslations = null
        }
    }

    private val aiEngines = setOf(
        TranslationEngine.GEMINI, TranslationEngine.GROQ,
        TranslationEngine.CLOUDFLARE, TranslationEngine.NVIDIA_NIM
    )

    private val contextAwareEngines = aiEngines + TranslationEngine.LOCAL_GEMMA4

    fun localGemmaAvailable(): Boolean = localGemma?.hasModel() == true

    fun setCharacterRelationship(rel: String) {
        if (characterRelationship != rel) {
            clearVnHistory()
            clearMangaHistory()
            translationCache.evictAll()
        }
        characterRelationship             = rel
        gemini.characterRelationship      = rel
        groq.characterRelationship        = rel
        cloudflare.characterRelationship  = rel
        nvidiaNim.characterRelationship   = rel
        localGemma?.characterRelationship = rel
    }

    fun setInnerThoughtPronouns(pronouns: String) {
        val trimmed = pronouns.trim()
        if (_innerThoughtPronouns != trimmed) {
            clearVnHistory()
            clearMangaHistory()
            translationCache.evictAll()
        }
        _innerThoughtPronouns              = trimmed
        gemini.innerThoughtPronouns      = trimmed
        groq.innerThoughtPronouns        = trimmed
        cloudflare.innerThoughtPronouns  = trimmed
        nvidiaNim.innerThoughtPronouns   = trimmed
        localGemma?.innerThoughtPronouns = trimmed
    }

    fun setBubbleDistinctionEnabled(enabled: Boolean) {
        if (_bubbleDistinctionEnabled != enabled) {
            clearVnHistory()
            clearMangaHistory()
            translationCache.evictAll()
        }
        _bubbleDistinctionEnabled              = enabled
        gemini.bubbleDistinctionEnabled      = enabled
        groq.bubbleDistinctionEnabled        = enabled
        cloudflare.bubbleDistinctionEnabled  = enabled
        nvidiaNim.bubbleDistinctionEnabled   = enabled
        localGemma?.bubbleDistinctionEnabled = enabled
    }

    private fun syncVnHistoryToClients() {
        synchronized(historyLock) { syncVnHistoryToClientsLocked() }
    }

    private fun syncVnHistoryToClientsLocked() {
        val hist = vnHistory.toList()
        gemini.vnHistory      = hist
        groq.vnHistory        = hist
        cloudflare.vnHistory  = hist
        nvidiaNim.vnHistory   = hist
        localGemma?.vnHistory = hist
    }

    private fun snapshotMangaHistory(enabled: Boolean): Pair<List<String>, List<String>>? =
        if (enabled) synchronized(historyLock) { mangaHistory } else null

    private fun addToVnHistory(original: String, translation: String) {
        synchronized(historyLock) {
            vnHistory.add(Pair(original, translation))
            vnHistoryTotalChars += original.length + translation.length
            while (vnHistoryTotalChars > MAX_VN_HISTORY_CHARS && vnHistory.size > 1) {
                val removed = vnHistory.removeAt(0)
                vnHistoryTotalChars -= removed.first.length + removed.second.length
            }
        }
    }

    private fun promoteMangaHistory(texts: List<String>, translations: List<String>) {
        synchronized(historyLock) {
            if (texts != lastMangaTexts) {
                val prevTexts = lastMangaTexts
                val prevTrans = lastMangaTranslations
                if (prevTexts != null && prevTrans != null) {
                    mangaHistory = Pair(prevTexts, prevTrans)
                }
                lastMangaTexts = texts.toList()
                lastMangaTranslations = translations.toList()
            }
        }
    }

    fun setTargetLanguage(lang: TargetLanguage) {
        if (targetLanguage != lang) {
            clearVnHistory()
            clearMangaHistory()
            translationCache.evictAll()
        }
        targetLanguage             = lang
        gemini.targetLanguage      = lang
        groq.targetLanguage        = lang
        cloudflare.targetLanguage  = lang
        nvidiaNim.targetLanguage   = lang
        google.targetLanguage      = lang
        localGemma?.targetLanguage = lang
    }

    /**
     * Xác định engine thực sự sẽ dùng cho lần dịch này.
     */
    private fun effectiveEngine(): TranslationEngine = activeEngine

    fun setSourceLanguage(lang: SourceLanguage) {
        if (sourceLanguage != lang) {
            clearVnHistory()
            clearMangaHistory()
            translationCache.evictAll()
        }
        sourceLanguage             = lang
        gemini.sourceLanguage      = lang
        groq.sourceLanguage        = lang
        cloudflare.sourceLanguage  = lang
        nvidiaNim.sourceLanguage   = lang
        google.sourceLanguage      = lang
        localGemma?.sourceLanguage = lang
    }

    private fun cacheKey(engine: TranslationEngine, text: String): String =
        "${engine.name}_${sourceLanguage.name}_${targetLanguage.mlKitCode}_$text"

    /**
     * Dịch một batch text theo engine hiện tại, có fallback tự động.
     *
     * Routing logic:
     *   - AI engines: [tryAiParallel] với timeout 45s → [fillAiResult] bù slot trống bằng Google.
     *   - GOOGLE:     gọi trực tiếp, không có inner fallback.
     *
     * Tất cả kết quả đều qua [postProcess] để chuẩn hóa whitespace và honorific suffix.
     */
    var useCache = true

    suspend fun translateBatch(texts: List<String>): List<String> {
        if (texts.isEmpty()) return emptyList()
        checkStatsReset()
        val engine = effectiveEngine()
        
        // Tiền xử lý lỗi gạch nối OCR cho tiếng Anh: "wor-\nking" -> "working"
        val actualTexts = if (sourceLanguage == SourceLanguage.ENGLISH) {
            texts.map { it.replace(Regex("""(\w)-\s*\n\s*(\w)"""), "$1$2") }
        } else {
            texts
        }
        
        // 1. Check cache first
        val resultList = MutableList<String?>(actualTexts.size) { null }
        val missingIndices = mutableListOf<Int>()
        val missingTexts = mutableListOf<String>()
        
        for (i in actualTexts.indices) {
            val cached = translationCache.get(cacheKey(engine, actualTexts[i]))
            if (useCache && cached != null && cached.isNotBlank()) {
                resultList[i] = cached
            } else {
                missingIndices.add(i)
                missingTexts.add(actualTexts[i])
            }
        }
        
        // 2. If everything is cached, return immediately
        if (missingTexts.isEmpty()) return resultList.map { it!! }
        
        // 3. Setup history for VN mode (supports 1 or multi-region e.g. speaker + dialogue) or Manga page context
        val useVnHistory = vnModeActive && missingTexts.isNotEmpty() && engine in contextAwareEngines
        val useMangaHistory = !vnModeActive && texts.size > 1 && engine in contextAwareEngines
        if (useVnHistory) {
            syncVnHistoryToClients()
        } else {
            gemini.vnHistory = emptyList(); groq.vnHistory = emptyList()
            cloudflare.vnHistory = emptyList(); nvidiaNim.vnHistory = emptyList()
            localGemma?.vnHistory = emptyList()
        }
        val historySnapshot = snapshotMangaHistory(useMangaHistory)

        // 4. Translate missing texts
        val raw = when (engine) {
            TranslationEngine.GEMINI -> runAiWithDeferredError(missingTexts, TranslationEngine.GEMINI, historySnapshot) {
                gemini.translateBatch(it, historySnapshot)
            }
            TranslationEngine.GROQ -> runAiWithDeferredError(missingTexts, TranslationEngine.GROQ, historySnapshot) {
                groq.translateBatch(it, historySnapshot)
            }
            TranslationEngine.CLOUDFLARE -> runAiWithDeferredError(missingTexts, TranslationEngine.CLOUDFLARE, historySnapshot) {
                cloudflare.translateBatch(it, historySnapshot)
            }
            TranslationEngine.NVIDIA_NIM -> runAiWithDeferredError(missingTexts, TranslationEngine.NVIDIA_NIM, historySnapshot) {
                nvidiaNim.translateBatch(it, historySnapshot)
            }
            TranslationEngine.GOOGLE -> runDirectEngine(TranslationEngine.GOOGLE, missingTexts) {
                google.translateBatch(it.map { line -> TranslationPrompts.stripBubbleTags(line) })
            }
            TranslationEngine.LOCAL_GEMMA4 -> runDirectLocalGemma(missingTexts) { batch ->
                localGemma!!.translateBatch(batch, historySnapshot)
            }
        }
        persistStats()

        // 5. Post-process, cache, and merge back to resultList
        val processedRaw = raw.map { postProcess(it) }
        for (i in missingIndices.indices) {
            val origIdx = missingIndices[i]
            val t = processedRaw[i]
            resultList[origIdx] = t
            if (t.isNotBlank()) {
                translationCache.put(cacheKey(engine, missingTexts[i]), t)
            }
        }

        val finalResult = resultList.map { it!! }
        if (useVnHistory) {
            for (i in texts.indices) {
                val translation = finalResult.getOrNull(i)?.takeIf { it.isNotBlank() }
                if (translation != null) addToVnHistory(texts[i], translation)
            }
        }
        // 6. Update manga page history (promote current page to history for next page)
        if (!vnModeActive && texts.size > 1 && engine in contextAwareEngines) {
            promoteMangaHistory(texts, finalResult)
        }
        return finalResult
    }

    private suspend fun runDirectLocalGemma(
        missingTexts: List<String>,
        call: suspend (List<String>) -> List<String>
    ): List<String> {
        val lg = localGemma
        if (lg == null || !lg.hasModel()) {
            val s = statsMap.getValue(TranslationEngine.LOCAL_GEMMA4)
            val code = ErrorCode.MODEL_LOADING.code
            synchronized(statsLock) {
                s.total++
                s.fail++
                s.lastErrorCode = code
                lastFailureCode = code
                persistStatsLocked()
            }
            Log.w("TranslationRouter", "LOCAL_GEMMA4 unavailable -> $code")
            onAiError?.invoke(code)
            return missingTexts.map { "" }
        }
        return runDirectEngine(TranslationEngine.LOCAL_GEMMA4, missingTexts, call)
    }

    private suspend fun runDirectEngine(
        engine: TranslationEngine,
        missingTexts: List<String>,
        call: suspend (List<String>) -> List<String>
    ): List<String> {
        val s = statsMap.getValue(engine)
        synchronized(statsLock) { s.total++ }
        return try {
            val r = call(missingTexts)
            if (r.any { it.isNotBlank() }) {
                synchronized(statsLock) {
                    s.ok++
                    s.lastError = 0
                    s.lastErrorCode = ""
                    lastFailureCode = null
                    persistStatsLocked()
                }
            } else {
                val code = ErrorCode.TRANSLATION_FAILED.code
                synchronized(statsLock) {
                    s.fail++
                    s.lastErrorCode = code
                    lastFailureCode = code
                    persistStatsLocked()
                }
                Log.w("TranslationRouter", "$engine returned empty batch -> $code")
            }
            r
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            val errCode = ErrorCode.fromThrowable(e).code
            synchronized(statsLock) {
                s.fail++
                s.lastErrorCode = errCode
                lastFailureCode = errCode
                persistStatsLocked()
            }
            Log.w("TranslationRouter", "$engine failed -> $errCode: ${com.mangatranslator.util.ApiKeySanitizer.redactSecrets(e.message.orEmpty())}")
            onAiError?.invoke(errCode)
            missingTexts.map { "" }
        }
    }

    /**
     * Streaming translation — gọi [onPartialResult](index, text) trên Main thread
     * mỗi khi 1 bản dịch hoàn chỉnh đến từ stream, cho phép render progressive.
     *
     * Chỉ Gemini hỗ trợ streaming thực sự; các engine khác gọi [translateBatch]
     * rồi deliver tất cả kết quả qua callback sau khi xong.
     */
    private suspend fun runAiWithDeferredError(
        texts: List<String>,
        engine: TranslationEngine,
        historySnapshot: Pair<List<String>, List<String>>? = null,
        aiCall: suspend (List<String>) -> List<String>
    ): List<String> {
        val primary = tryAiParallel(texts, engine, aiCall)
        val primaryErrCode = lastFailureCode ?: statsMap.getValue(engine).lastErrorCode
        val filled = fillAiResult(texts, primary, engine, historySnapshot)
        val unresolvedCount = if (filled.size < texts.size) {
            texts.size - filled.size
        } else {
            texts.indices.count { i ->
                val t = filled.getOrElse(i) { "" }
                t.isBlank() || isUntranslated(t)
            }
        }
        if (unresolvedCount == 0) {
            lastFailureCode = null
        } else {
            val notifyCode = (lastFailureCode ?: primaryErrCode).ifBlank { ErrorCode.TRANSLATION_FAILED.code }
            Log.w(
                "TranslationRouter",
                "AI error notify [$engine] -> $notifyCode (primary=$primaryErrCode, unresolved=$unresolvedCount/${texts.size}, src=$sourceLanguage, target=$targetLanguage)"
            )
            onAiError?.invoke(notifyCode)
        }
        return filled
    }

    suspend fun translateBatchStreaming(
        texts: List<String>,
        onPartialResult: suspend (index: Int, translation: String) -> Unit
    ): List<String> {
        if (texts.isEmpty()) return emptyList()
        val engine = effectiveEngine()
        return when (engine) {
            TranslationEngine.LOCAL_GEMMA4 -> translateLocalGemmaStreaming(texts, onPartialResult)
            TranslationEngine.GEMINI -> translateGeminiStreaming(texts, onPartialResult)
            else -> {
                // Engine không hỗ trợ streaming: batch rồi deliver tất cả qua callback
                val results = translateBatch(texts)
                results.forEachIndexed { i, t -> if (t.isNotBlank()) onPartialResult(i, t) }
                results
            }
        }
    }

    private suspend fun translateGeminiStreaming(
        texts: List<String>,
        onPartialResult: suspend (index: Int, translation: String) -> Unit
    ): List<String> {
        checkStatsReset()
        val actualTexts = if (sourceLanguage == SourceLanguage.ENGLISH) {
            texts.map { it.replace(Regex("""(\w)-\s*\n\s*(\w)"""), "$1$2") }
        } else {
            texts
        }

        val resultList = MutableList<String?>(actualTexts.size) { null }
        val missingIndices = mutableListOf<Int>()
        val missingTexts = mutableListOf<String>()

        for (i in actualTexts.indices) {
            val cached = translationCache.get(cacheKey(TranslationEngine.GEMINI, actualTexts[i]))
            if (useCache && cached != null && cached.isNotBlank()) {
                resultList[i] = cached
                onPartialResult(i, cached)
            } else {
                missingIndices.add(i)
                missingTexts.add(actualTexts[i])
            }
        }
        if (missingTexts.isEmpty()) return resultList.map { it!! }

        val useVnHistory = vnModeActive && missingTexts.isNotEmpty()
        val useMangaHistory = !vnModeActive && texts.size > 1
        if (useVnHistory) {
            syncVnHistoryToClients()
        } else {
            gemini.vnHistory = emptyList(); groq.vnHistory = emptyList()
            cloudflare.vnHistory = emptyList(); nvidiaNim.vnHistory = emptyList()
            localGemma?.vnHistory = emptyList()
        }
        val historySnapshot = snapshotMangaHistory(useMangaHistory)

        val s = statsMap.getValue(TranslationEngine.GEMINI)
        synchronized(statsLock) { s.total++ }
        val partialSnapshot = MutableList(missingTexts.size) { "" }
        val resolvedMissing: List<String> = try {
            // Bọc callback để apply postProcess + lưu snapshot phòng khi stream timeout giữa chừng
            val wrappedCallback: suspend (Int, String) -> Unit = { localIdx, raw ->
                val cleaned = postProcess(raw)
                if (localIdx in partialSnapshot.indices && cleaned.isNotBlank()) {
                    partialSnapshot[localIdx] = cleaned
                }
                val origIdx = missingIndices.getOrNull(localIdx)
                if (origIdx != null) {
                    onPartialResult(origIdx, cleaned)
                }
            }
            val streamed = withTimeoutOrNull(35_000L) {
                gemini.translateBatchStreaming(missingTexts, historySnapshot, wrappedCallback).map { postProcess(it) }
            }
            val results = streamed ?: partialSnapshot.toList()
            val timedOut = streamed == null
            val allOk = !timedOut && missingTexts.isNotEmpty() && missingTexts.indices.all { i ->
                val t = results.getOrNull(i)
                !t.isNullOrBlank() && !isUntranslated(t)
            }
            if (allOk) {
                synchronized(statsLock) {
                    s.ok++
                    s.lastError = 0
                    s.lastErrorCode = ""
                    consecutiveServerErrors[TranslationEngine.GEMINI] = 0
                    lastFailureCode = null
                    persistStatsLocked()
                }
                results
            } else {
                val code = if (timedOut) ErrorCode.NETWORK_TIMEOUT.code else ErrorCode.TRANSLATION_FAILED.code
                synchronized(statsLock) {
                    s.fail++
                    s.lastErrorCode = code
                    consecutiveServerErrors[TranslationEngine.GEMINI] = 0
                    lastFailureCode = code
                    persistStatsLocked()
                }
                val badCount = missingTexts.indices.count { i ->
                    val t = results.getOrNull(i)
                    t.isNullOrBlank() || isUntranslated(t)
                }
                Log.w(
                    "TranslationRouter",
                    "GEMINI stream incomplete -> $code (timedOut=$timedOut, bad=$badCount/${missingTexts.size}, src=$sourceLanguage, target=$targetLanguage)"
                )
                val filled = fillAiResult(missingTexts, results, TranslationEngine.GEMINI, historySnapshot).map { postProcess(it) }
                for (i in filled.indices) {
                    val orig = results.getOrNull(i) ?: ""
                    val f = filled[i]
                    if (f.isNotBlank() && f != orig) {
                        val origIdx = missingIndices.getOrNull(i) ?: continue
                        onPartialResult(origIdx, f)
                    }
                }
                val hasUnresolved = missingTexts.indices.any { i ->
                    val t = filled.getOrNull(i)
                    t.isNullOrBlank() || isUntranslated(t)
                }
                if (!hasUnresolved) {
                    lastFailureCode = null
                } else {
                    val notifyCode = lastFailureCode ?: code
                    Log.w("TranslationRouter", "GEMINI stream notify -> $notifyCode")
                    onAiError?.invoke(notifyCode)
                }
                filled
            }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            val errCode = ErrorCode.fromThrowable(e).code
            synchronized(statsLock) {
                s.fail++
                s.lastErrorCode = errCode
                if (e is TranslationException) s.lastError = e.httpCode
                if (errCode == ErrorCode.SERVER_ERROR.code) {
                    consecutiveServerErrors.merge(TranslationEngine.GEMINI, 1, Int::plus)
                } else {
                    consecutiveServerErrors[TranslationEngine.GEMINI] = 0
                }
                lastFailureCode = errCode
                persistStatsLocked()
            }
            // Streaming thất bại → giữ các bóng đã stream và fallback phần còn thiếu
            Log.e("TranslationRouter", "Gemini streaming failed (${e.javaClass.simpleName}): ${com.mangatranslator.util.ApiKeySanitizer.redactSecrets(e.message.orEmpty())}")
            val results = fillAiResult(missingTexts, partialSnapshot, TranslationEngine.GEMINI, historySnapshot).map { postProcess(it) }
            results.forEachIndexed { i, t ->
                val already = partialSnapshot.getOrElse(i) { "" }
                if (t.isNotBlank() && t != already) {
                    val origIdx = missingIndices.getOrNull(i) ?: return@forEachIndexed
                    onPartialResult(origIdx, t)
                }
            }
            val hasUnresolved = missingTexts.indices.any { i ->
                val t = results.getOrNull(i)
                t.isNullOrBlank() || isUntranslated(t)
            }
            if (!hasUnresolved) {
                lastFailureCode = null
            } else {
                val notifyCode = lastFailureCode ?: errCode
                Log.w("TranslationRouter", "GEMINI stream catch notify -> $notifyCode")
                onAiError?.invoke(notifyCode)
            }
            results
        }

        for (i in missingIndices.indices) {
            val origIdx = missingIndices[i]
            val t = resolvedMissing.getOrElse(i) { "" }
            resultList[origIdx] = t
            if (t.isNotBlank()) {
                translationCache.put(cacheKey(TranslationEngine.GEMINI, missingTexts[i]), t)
            }
        }

        val finalResult = resultList.map { it ?: "" }
        if (useVnHistory) {
            for (i in texts.indices) {
                val translation = finalResult.getOrNull(i)?.takeIf { it.isNotBlank() }
                if (translation != null) addToVnHistory(texts[i], translation)
            }
        }
        if (!vnModeActive && texts.size > 1) {
            promoteMangaHistory(texts, finalResult)
        }
        return finalResult
    }

    private suspend fun translateLocalGemmaStreaming(
        texts: List<String>,
        onPartialResult: suspend (index: Int, translation: String) -> Unit
    ): List<String> {
        checkStatsReset()
        val actualTexts = if (sourceLanguage == SourceLanguage.ENGLISH) {
            texts.map { it.replace(Regex("""(\w)-\s*\n\s*(\w)"""), "$1$2") }
        } else {
            texts
        }

        val resultList = MutableList<String?>(actualTexts.size) { null }
        val missingIndices = mutableListOf<Int>()
        val missingTexts = mutableListOf<String>()

        for (i in actualTexts.indices) {
            val cached = translationCache.get(cacheKey(TranslationEngine.LOCAL_GEMMA4, actualTexts[i]))
            if (useCache && cached != null && cached.isNotBlank()) {
                resultList[i] = cached
                onPartialResult(i, cached)
            } else {
                missingIndices.add(i)
                missingTexts.add(actualTexts[i])
            }
        }
        if (missingTexts.isEmpty()) return resultList.map { it!! }

        val useVnHistory = vnModeActive && missingTexts.isNotEmpty()
        val useMangaHistory = !vnModeActive && texts.size > 1
        if (useVnHistory) syncVnHistoryToClients() else localGemma?.vnHistory = emptyList()
        val historySnapshot = snapshotMangaHistory(useMangaHistory)

        val raw = runDirectLocalGemma(missingTexts) { batch ->
            localGemma!!.translateBatchStreaming(batch, historySnapshot) { localIdx, chunkText ->
                val origIdx = missingIndices.getOrNull(localIdx) ?: return@translateBatchStreaming
                val processed = postProcess(chunkText)
                if (processed.isNotBlank()) {
                    onPartialResult(origIdx, processed)
                }
            }
        }
        persistStats()

        for (i in missingIndices.indices) {
            val origIdx = missingIndices[i]
            val t = postProcess(raw.getOrElse(i) { "" })
            resultList[origIdx] = t
            if (t.isNotBlank()) {
                translationCache.put(cacheKey(TranslationEngine.LOCAL_GEMMA4, missingTexts[i]), t)
            }
        }

        val finalResult = resultList.map { it ?: "" }
        if (useVnHistory) {
            for (i in texts.indices) {
                val translation = finalResult.getOrNull(i)?.takeIf { it.isNotBlank() }
                if (translation != null) addToVnHistory(texts[i], translation)
            }
        }
        if (!vnModeActive && texts.size > 1) {
            promoteMangaHistory(texts, finalResult)
        }
        return finalResult
    }

    private fun postProcess(text: String): String {
        var s = text.replace('\r', ' ').replace('\n', ' ')
            .replace(Regex(" {2,}"), " ").trim()
        s = TranslationPrompts.stripBubbleTags(s)
        s = BRACKET_GARBAGE.replace(s, "").replace(Regex(" {2,}"), " ").trim()
        s = stripResidualScripts(s, targetLanguage)
        s = s.replace(Regex("""^\s*[:\-–—*]+\s*"""), "").trim()
        s = HONORIFIC_HYPHEN.replace(s) { "${it.groupValues[1]} -${it.groupValues[2]}" }
        s = HONORIFIC_NAKED.replace(s) { "${it.groupValues[1]} -${it.groupValues[2]}" }
        s = WordReplacementManager.applyReplacements(s, _wordReplacementRules, _wordReplacementsEnabled)
        return s
    }

    private suspend fun tryAiParallel(
        texts: List<String>,
        engine: TranslationEngine,
        aiCall: suspend (List<String>) -> List<String>
    ): List<String> {
        val s = statsMap.getValue(engine)
        synchronized(statsLock) { s.total++ }
        return try {
            withTimeoutOrNull(30_000L) {
                val raw = aiCall(texts)
                val allOk = texts.isNotEmpty() && texts.indices.all { i ->
                    val t = raw.getOrNull(i)
                    !t.isNullOrBlank() && !isUntranslated(t)
                }
                if (allOk) {
                    synchronized(statsLock) {
                        s.ok++
                        s.lastError = 0
                        s.lastErrorCode = ""
                        consecutiveServerErrors[engine] = 0
                        lastFailureCode = null
                        persistStatsLocked()
                    }
                } else {
                    val code = ErrorCode.TRANSLATION_FAILED.code
                    synchronized(statsLock) {
                        s.fail++
                        s.lastErrorCode = code
                        consecutiveServerErrors[engine] = 0
                        lastFailureCode = code
                        persistStatsLocked()
                    }
                    val badCount = texts.indices.count { i ->
                        val t = raw.getOrNull(i)
                        t.isNullOrBlank() || isUntranslated(t)
                    }
                    Log.w(
                        "TranslationRouter",
                        "$engine incomplete/untranslated -> $code (bad=$badCount/${texts.size}, src=$sourceLanguage, target=$targetLanguage)"
                    )
                }
                List(texts.size) { i -> raw.getOrElse(i) { "" } }
            } ?: run {
                val errCode = ErrorCode.NETWORK_TIMEOUT.code
                synchronized(statsLock) {
                    s.fail++
                    s.lastErrorCode = errCode
                    consecutiveServerErrors[engine] = 0
                    lastFailureCode = errCode
                    persistStatsLocked()
                }
                Log.w("TranslationRouter", "$engine timed out -> $errCode")
                texts.map { "" }
            }
        } catch (e: TranslationException) {
            val errCode = ErrorCode.fromHttpCode(e.httpCode, e.message).code
            synchronized(statsLock) {
                s.fail++; s.lastError = e.httpCode
                s.lastErrorCode = errCode
                if (errCode == ErrorCode.SERVER_ERROR.code) {
                    consecutiveServerErrors.merge(engine, 1, Int::plus)
                } else {
                    consecutiveServerErrors[engine] = 0
                }
                lastFailureCode = errCode
                persistStatsLocked()
            }
            Log.e("TranslationRouter", "AI lỗi HTTP ${e.httpCode}: ${com.mangatranslator.util.ApiKeySanitizer.redactSecrets(e.message.orEmpty())}")
            texts.map { "" }
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            val errCode = ErrorCode.fromThrowable(e).code
            synchronized(statsLock) {
                s.fail++
                s.lastErrorCode = errCode
                if (errCode == ErrorCode.SERVER_ERROR.code) {
                    consecutiveServerErrors.merge(engine, 1, Int::plus)
                } else {
                    consecutiveServerErrors[engine] = 0
                }
                lastFailureCode = errCode
                persistStatsLocked()
            }
            Log.e("TranslationRouter", "AI lỗi (${e.javaClass.simpleName}): ${com.mangatranslator.util.ApiKeySanitizer.redactSecrets(e.message.orEmpty())}")
            texts.map { "" }
        }
    }

    private fun isUntranslated(text: String): Boolean =
        isUntranslated(text, sourceLanguage, targetLanguage)



    // Chuỗi AI fallback theo thứ tự ưu tiên, bỏ qua engine vừa thất bại
    private fun aiCallChain(
        skip: TranslationEngine? = null,
        historySnapshot: Pair<List<String>, List<String>>? = null
    ): List<Pair<TranslationEngine, suspend (List<String>) -> List<String>>> {
        val chain = mutableListOf<Pair<TranslationEngine, suspend (List<String>) -> List<String>>>()
        if (groq.hasKey()       && skip != TranslationEngine.GROQ)       chain += TranslationEngine.GROQ to { b -> groq.translateBatch(b, historySnapshot) }
        if (gemini.hasKey()     && skip != TranslationEngine.GEMINI)     chain += TranslationEngine.GEMINI to { b -> gemini.translateBatch(b, historySnapshot) }
        if (cloudflare.hasKey() && skip != TranslationEngine.CLOUDFLARE) chain += TranslationEngine.CLOUDFLARE to { b -> cloudflare.translateBatch(b, historySnapshot) }
        if (nvidiaNim.hasKey()  && skip != TranslationEngine.NVIDIA_NIM) chain += TranslationEngine.NVIDIA_NIM to { b -> nvidiaNim.translateBatch(b, historySnapshot) }
        return chain
    }

    // Bù slot trống sau AI engine: thử lần lượt các AI khác trước, Google chỉ là last resort
    private suspend fun fillAiResult(
        texts: List<String>,
        translations: List<String>,
        skipEngine: TranslationEngine? = null,
        historySnapshot: Pair<List<String>, List<String>>? = null
    ): List<String> {
        val result = MutableList(texts.size) { i -> translations.getOrElse(i) { "" } }
        var missing = result.indices.filter { i ->
            result[i].isBlank() || isUntranslated(result[i])
        }
        if (missing.isEmpty()) return result

        // Limit fallback to max 2 engines to avoid cascading timeouts
        val limitedChain = aiCallChain(skip = skipEngine, historySnapshot = historySnapshot).take(2)
        for ((fbEngine, call) in limitedChain) {
            val batch = missing.map { texts[it] }
            val fallback = try {
                val r = withTimeoutOrNull(12_000L) { call(batch) }
                val fs = statsMap.getValue(fbEngine)
                val fbAllOk = r != null && batch.isNotEmpty() && batch.indices.all { i ->
                    val t = r.getOrNull(i)
                    !t.isNullOrBlank() && !isUntranslated(t)
                }
                synchronized(statsLock) {
                    fs.total++
                    if (fbAllOk) {
                        fs.ok++
                        fs.lastError = 0
                        fs.lastErrorCode = ""
                    } else {
                        fs.fail++
                        val code = if (r == null) ErrorCode.NETWORK_TIMEOUT.code else ErrorCode.TRANSLATION_FAILED.code
                        fs.lastErrorCode = code
                    }
                    persistStatsLocked()
                }
                if (!fbAllOk) {
                    val code = if (r == null) ErrorCode.NETWORK_TIMEOUT.code else ErrorCode.TRANSLATION_FAILED.code
                    Log.w("TranslationRouter", "Fallback $fbEngine failed -> $code (timeout=${r == null}, src=$sourceLanguage, target=$targetLanguage)")
                }
                r
            } catch (e: Exception) {
                e.rethrowIfCancellation()
                val fs = statsMap.getValue(fbEngine)
                val errCode = ErrorCode.fromThrowable(e).code
                synchronized(statsLock) {
                    fs.total++
                    fs.fail++
                    if (e is TranslationException) fs.lastError = e.httpCode
                    fs.lastErrorCode = errCode
                    persistStatsLocked()
                }
                Log.w("TranslationRouter", "Fallback $fbEngine exception -> $errCode: ${com.mangatranslator.util.ApiKeySanitizer.redactSecrets(e.message.orEmpty())}")
                null
            } ?: continue
            missing.forEachIndexed { fi, origIdx ->
                val t = fallback.getOrElse(fi) { "" }
                if (t.isNotBlank() && !isUntranslated(t))
                    result[origIdx] = t
            }
            missing = result.indices.filter { i ->
                result[i].isBlank() || isUntranslated(result[i])
            }
            if (missing.isEmpty()) {
                // Tự động chuyển active engine nếu engine cũ cạn quota/chết key hoặc gặp E503 liên tiếp (>= 2 lần)
                val skipCode = if (skipEngine != null) statsMap[skipEngine]?.lastErrorCode else null
                val shouldSwitch = skipEngine != null && skipEngine == activeEngine && (
                    skipCode in listOf("E429", "E401", "E403") ||
                        (skipCode == ErrorCode.SERVER_ERROR.code && (consecutiveServerErrors[skipEngine] ?: 0) >= 2)
                    )
                if (shouldSwitch) {
                    activeEngine = fbEngine
                    onEngineSwitch?.invoke(fbEngine)
                }
                return result
            }
        }

        // Offline fallback song song: Google Translate (Web/ML Kit) & Gemma 4 Offline
        if (missing.isEmpty()) return result
        val gemmaReady = localGemma?.hasModel() == true
        val offlineOrder = when {
            gemmaReady && preferLocalGemmaFallback -> listOf(TranslationEngine.LOCAL_GEMMA4, TranslationEngine.GOOGLE)
            gemmaReady -> listOf(TranslationEngine.GOOGLE, TranslationEngine.LOCAL_GEMMA4)
            else -> listOf(TranslationEngine.GOOGLE)
        }

        for (fbEngine in offlineOrder) {
            if (missing.isEmpty()) break
            val fb = runDirectEngine(fbEngine, missing.map { texts[it] }) { batch ->
                if (fbEngine == TranslationEngine.LOCAL_GEMMA4) {
                    localGemma!!.translateBatch(batch, historySnapshot)
                } else {
                    withTimeoutOrNull(12_000L) {
                        google.translateBatch(batch.map { TranslationPrompts.stripBubbleTags(it) })
                    } ?: batch.map { "" }
                }
            }
            persistStats()
            missing.forEachIndexed { fi, origIdx ->
                val v = fb.getOrElse(fi) { "" }
                if (v.isNotBlank()) result[origIdx] = v
            }
            missing = result.indices.filter { i ->
                result[i].isBlank() || isUntranslated(result[i])
            }
        }
        return result
    }
}
