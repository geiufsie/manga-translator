package com.mangatranslator.translate

import android.content.Context
import android.net.Uri
import android.util.Log
import com.mangatranslator.util.UiStrings
import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.SAXParserFactory

/**
 * Quản lý bản dịch fan-made (scanlation) dưới dạng file XLSX.
 *
 * Cấu trúc thư mục lưu trữ (trong filesDir của app, private):
 *   fantranslation/
 *     <SeriesName>/
 *       <chapter>.xlsx     <- ví dụ: Onepiece/001.xlsx
 *
 * Quy ước đặt tên file khi import:
 *   [SeriesName][Chapter].xlsx
 *   Ví dụ: "[Onepiece][001].xlsx" -> series="Onepiece", chapter="001"
 *
 * Cấu trúc XLSX (parse nội bộ qua SAX, không cần Apache POI):
 *   Cột A: raw OCR text (JP / EN / CN)
 *   Cột B: bản dịch đích
 *   Dòng 1: header (tự động bỏ qua nếu cột A là "raw"/"source"/"sentence"/"original")
 */
class FanTranslationManager(private val context: Context) {

    companion object {
        private const val TAG = "FanTranslation"
        private const val ROOT = "fantranslation"
        private const val FUZZY_THRESHOLD = 0.30f
        internal const val MAX_XLSX_FILE_BYTES = 16 * 1024 * 1024
        internal const val MAX_XLSX_ENTRY_BYTES = 16 * 1024 * 1024
        internal const val MAX_ZIP_ENTRIES = 1024
        private val NON_WORD_REGEX = Regex("[^\\p{L}\\p{N}\\s]")
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val SANITIZE_REGEX = Regex("[/\\\\:*?\"<>|]")
        private val SENTENCE_SPLIT_REGEX = Regex("[。！？!?\\n]+")

        /**
         * Parse "[SeriesName][Chapter]" from a filename (with or without extension).
         * Example: "[Onepiece][001].xlsx" -> Pair("Onepiece", "001")
         */
        fun parseFilename(name: String): Pair<String, String>? {
            val cleaned = name.removeSuffix(".xlsx").removeSuffix(".xls")
            val regex = Regex("""\[([^\]]+)\]\[([^\]]+)\]""")
            val match = regex.find(cleaned) ?: return null
            val series  = match.groupValues[1].trim()
            val chapter = match.groupValues[2].trim()
            return if (series.isNotBlank() && chapter.isNotBlank()) series to chapter else null
        }

        /**
         * Unicode-safe normalization: preserves Japanese (Kanji/Hiragana/Katakana),
         * Chinese, Vietnamese, English letters and digits while stripping punctuation.
         */
        internal fun normalizeText(s: String): String =
            s.lowercase()
                .replace(NON_WORD_REGEX, "")
                .replace(WHITESPACE_REGEX, " ")
                .trim()

        internal fun parseXlsxBytes(bytes: ByteArray): List<Pair<String, String>> {
            val shared = readSharedStrings(bytes)
            return readSheet(bytes, shared)
        }

        /**
         * Read xl/sharedStrings.xml: emit one entry per </si>, concatenate multiple <t> runs
         * inside rich-text cells, and skip <rPh> phonetic furigana runs.
         */
        private fun newSafeSaxParser() = SAXParserFactory.newInstance().apply {
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        }.newSAXParser()

        private fun readSharedStrings(zipBytes: ByteArray): List<String> {
            val xml = readEntry(zipBytes, "xl/sharedStrings.xml") ?: return emptyList()
            val list = mutableListOf<String>()
            val sb = StringBuilder()
            var inSi = false
            var inT = false
            var inPhonetic = false

            newSafeSaxParser().parse(xml.inputStream(), object : DefaultHandler() {
                override fun startElement(u: String, l: String, q: String, a: Attributes) {
                    when (q.substringAfterLast(':')) {
                        "si" -> { inSi = true; sb.clear() }
                        "rPh" -> inPhonetic = true
                        "t" -> if (inSi && !inPhonetic) inT = true
                    }
                }
                override fun characters(ch: CharArray, s: Int, len: Int) {
                    if (inT && !inPhonetic) sb.append(ch, s, len)
                }
                override fun endElement(u: String, l: String, q: String) {
                    when (q.substringAfterLast(':')) {
                        "t" -> inT = false
                        "rPh" -> inPhonetic = false
                        "si" -> {
                            list.add(sb.toString())
                            inSi = false
                            inT = false
                            inPhonetic = false
                        }
                    }
                }
            })
            return list
        }

        private fun readSheet(zipBytes: ByteArray, shared: List<String>): List<Pair<String, String>> {
            val xml = readEntry(zipBytes, "xl/worksheets/sheet1.xml")
                ?: readFirstWorksheet(zipBytes)
                ?: return emptyList()
            data class Cell(val col: String, val type: String, val value: String)
            val rows = mutableListOf<List<Cell>>()
            var curRow = mutableListOf<Cell>()
            var curType = ""
            var curRef = ""
            var inValue = false
            var inPhonetic = false
            val sb = StringBuilder()

            newSafeSaxParser().parse(xml.inputStream(), object : DefaultHandler() {
                override fun startElement(u: String, l: String, q: String, a: Attributes) {
                    when (q.substringAfterLast(':')) {
                        "row" -> curRow = mutableListOf()
                        "c"   -> {
                            curRef = a.getValue("r") ?: ""
                            curType = a.getValue("t") ?: ""
                            sb.clear()
                            inValue = false
                            inPhonetic = false
                        }
                        "rPh" -> inPhonetic = true
                        "v", "t" -> if (!inPhonetic) inValue = true
                    }
                }
                override fun characters(ch: CharArray, s: Int, len: Int) {
                    if (inValue && !inPhonetic) sb.append(ch, s, len)
                }
                override fun endElement(u: String, l: String, q: String) {
                    when (q.substringAfterLast(':')) {
                        "v", "t" -> inValue = false
                        "rPh" -> inPhonetic = false
                        "c" -> {
                            val col = curRef.filter { it.isLetter() }.uppercase()
                            val raw = sb.toString()
                            val value = if (curType == "s") {
                                shared.getOrElse(raw.trim().toIntOrNull() ?: -1) { "" }
                            } else {
                                raw
                            }
                            if (col.isNotEmpty() && value.isNotEmpty()) {
                                curRow.add(Cell(col, curType, value))
                            }
                            sb.clear()
                            inValue = false
                            inPhonetic = false
                        }
                        "row" -> rows.add(curRow.toList())
                    }
                }
            })

            val result = mutableListOf<Pair<String, String>>()
            var headerSkipped = false
            for (row in rows) {
                val a = row.firstOrNull { it.col == "A" }?.value?.trim() ?: continue
                val b = row.firstOrNull { it.col == "B" }?.value?.trim() ?: continue
                if (!headerSkipped) {
                    headerSkipped = true
                    if (a.lowercase() in setOf("raw", "sentence", "original", "source", "jp", "text")) continue
                }
                if (a.isNotBlank() && b.isNotBlank()) result.add(a to b)
            }
            return result
        }

        internal fun readStreamLimited(input: InputStream, maxBytes: Int): ByteArray {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) {
                    throw IOException("Dữ liệu vượt quá giới hạn ${maxBytes / (1024 * 1024)} MB")
                }
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }

        private fun copyStreamLimited(input: InputStream, output: OutputStream, maxBytes: Int) {
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) {
                    throw IOException("File XLSX vượt quá giới hạn ${maxBytes / (1024 * 1024)} MB")
                }
                output.write(buf, 0, n)
            }
        }

        private fun readEntry(zipBytes: ByteArray, name: String): ByteArray? {
            ZipInputStream(zipBytes.inputStream()).use { zis ->
                var entryCount = 0
                var e = zis.nextEntry
                while (e != null) {
                    if (++entryCount > MAX_ZIP_ENTRIES) {
                        throw IOException("File XLSX chứa quá nhiều mục ZIP")
                    }
                    if (e.name.equals(name, ignoreCase = true)) {
                        return readStreamLimited(zis, MAX_XLSX_ENTRY_BYTES)
                    }
                    e = zis.nextEntry
                }
            }
            return null
        }

        private fun readFirstWorksheet(zipBytes: ByteArray): ByteArray? {
            ZipInputStream(zipBytes.inputStream()).use { zis ->
                var entryCount = 0
                var e = zis.nextEntry
                while (e != null) {
                    if (++entryCount > MAX_ZIP_ENTRIES) {
                        throw IOException("File XLSX chứa quá nhiều mục ZIP")
                    }
                    val lower = e.name.lowercase()
                    if (lower.startsWith("xl/worksheets/") && lower.endsWith(".xml")) {
                        return readStreamLimited(zis, MAX_XLSX_ENTRY_BYTES)
                    }
                    e = zis.nextEntry
                }
            }
            return null
        }

        internal fun findInEntries(
            entries: List<Pair<String, String>>,
            ocrText: String
        ): String? {
            if (entries.isEmpty()) return null
            val norm = normalizeText(ocrText)
            if (norm.isBlank()) return null

            // Step 1: exact whole-bubble match
            entries.firstOrNull { it.first == norm }?.let { return it.second }

            // Step 2: if multi-sentence bubble, try matching each sentence independently
            // before loose whole-bubble fuzzy match (prevents dropping the 2nd sentence)
            val sentences = ocrText
                .split(SENTENCE_SPLIT_REGEX)
                .map { it.trim() }
                .filter { it.isNotBlank() }

            if (sentences.size > 1) {
                val parts = sentences.map { matchSingleIn(entries, normalizeText(it)) }
                if (parts.all { it != null }) {
                    return parts.joinToString(" ") { it!! }
                }
            }

            // Step 3: whole-bubble fuzzy match (Levenshtein + Jaccard)
            return matchSingleIn(entries, norm)
        }

        private fun matchSingleIn(entries: List<Pair<String, String>>, norm: String): String? {
            if (norm.isBlank()) return null
            entries.firstOrNull { it.first == norm }?.let { return it.second }

            var bestScore = 0f
            var bestResult: String? = null

            for ((rawNorm, translated) in entries) {
                val maxLen = maxOf(norm.length, rawNorm.length)
                if (maxLen == 0) continue

                var score = 0f
                if (kotlin.math.abs(norm.length - rawNorm.length) <= maxLen * FUZZY_THRESHOLD) {
                    val dist = levenshtein(norm, rawNorm)
                    val lev = 1f - dist.toFloat() / maxLen
                    if (lev >= (1f - FUZZY_THRESHOLD)) score = lev
                }

                if (score < (1f - FUZZY_THRESHOLD)) {
                    val aCounts = norm.groupingBy { it }.eachCount()
                    val bCounts = rawNorm.groupingBy { it }.eachCount()
                    val inter = aCounts.entries.sumOf { (ch, cnt) -> minOf(cnt, bCounts[ch] ?: 0) }
                    val union = norm.length + rawNorm.length - inter
                    if (union > 0) {
                        val jac = inter.toFloat() / union
                        if (jac >= (1f - FUZZY_THRESHOLD)) score = maxOf(score, jac)
                    }
                }

                if (score > bestScore) {
                    bestScore = score
                    bestResult = translated
                }
            }
            return bestResult
        }

        private fun levenshtein(a: String, b: String): Int {
            val m = a.length
            val n = b.length
            val dp = IntArray(n + 1) { it }
            for (i in 1..m) {
                var prev = dp[0]
                dp[0] = i
                for (j in 1..n) {
                    val temp = dp[j]
                    dp[j] = if (a[i - 1] == b[j - 1]) prev else 1 + minOf(prev, dp[j], dp[j - 1])
                    prev = temp
                }
            }
            return dp[n]
        }
    }

    private val rootDir: File get() = context.filesDir.resolve(ROOT).also { it.mkdirs() }

    private var activeSeries: String = ""
    private var activeChapter: String = ""
    private var entries: List<Pair<String, String>> = emptyList()

    val isLoaded: Boolean get() = entries.isNotEmpty()
    val entryCount: Int get() = entries.size
    val currentSeries: String get() = activeSeries
    val currentChapter: String get() = activeChapter

    fun getSeries(): List<String> =
        rootDir.listFiles()?.filter { it.isDirectory }?.map { it.name }?.sorted() ?: emptyList()

    fun getChapters(series: String): List<String> =
        rootDir.resolve(sanitize(series)).listFiles()
            ?.filter { it.extension.equals("xlsx", ignoreCase = true) }
            ?.map { it.nameWithoutExtension }
            ?.sorted() ?: emptyList()

    /** Import from a content:// URI directly. */
    fun importFile(uri: Uri, series: String, chapter: String): Result<Int> = runCatching {
        require(series.isNotBlank() && chapter.isNotBlank()) { UiStrings.fanSeriesRequired }
        val safeSeries = sanitize(series)
        val safeChapter = sanitize(chapter)
        val seriesDir = rootDir.resolve(safeSeries).also { it.mkdirs() }
        val dest = seriesDir.resolve("$safeChapter.xlsx")
        val inputStream = context.contentResolver.openInputStream(uri)
            ?: error("Cannot open selected file")
        inputStream.use { input -> dest.outputStream().use { output -> copyStreamLimited(input, output, MAX_XLSX_FILE_BYTES) } }
        if (!loadChapter(safeSeries, safeChapter)) {
            dest.delete()
            error(UiStrings.fanFileInvalid)
        }
        entries.size
    }

    /** Import from a local cached file (staged by FilePickerActivity while URI permission is active). */
    fun importLocalFile(sourceFile: File, series: String, chapter: String): Result<Int> = runCatching {
        require(series.isNotBlank() && chapter.isNotBlank()) { UiStrings.fanSeriesRequired }
        require(sourceFile.exists() && sourceFile.length() > 0L) { UiStrings.fanFileInvalid }
        val safeSeries = sanitize(series)
        val safeChapter = sanitize(chapter)
        val seriesDir = rootDir.resolve(safeSeries).also { it.mkdirs() }
        val dest = seriesDir.resolve("$safeChapter.xlsx")
        sourceFile.inputStream().use { input -> dest.outputStream().use { output -> copyStreamLimited(input, output, MAX_XLSX_FILE_BYTES) } }
        if (!loadChapter(safeSeries, safeChapter)) {
            dest.delete()
            error(UiStrings.fanFileInvalid)
        }
        entries.size
    }

    fun loadChapter(series: String, chapter: String): Boolean {
        val safeSeries = sanitize(series)
        val safeChapter = sanitize(chapter)
        val file = rootDir.resolve(safeSeries).resolve("$safeChapter.xlsx")
        if (!file.exists()) return false
        val pairs = parseXlsx(file.inputStream())
        entries = pairs.mapNotNull { (r, t) ->
            val norm = normalizeText(r)
            if (norm.isNotBlank()) norm to t else null
        }
        if (entries.isEmpty()) {
            activeSeries = ""
            activeChapter = ""
            return false
        }
        activeSeries = safeSeries
        activeChapter = safeChapter
        Log.i(TAG, "Loaded $safeSeries ch.$safeChapter — ${entries.size} entries")
        return true
    }

    fun restoreLastChapter(series: String, chapter: String): Boolean {
        if (series.isBlank() || chapter.isBlank()) return false
        return loadChapter(series, chapter)
    }

    fun deleteChapter(series: String, chapter: String) {
        val safeSeries = sanitize(series)
        val safeChapter = sanitize(chapter)
        rootDir.resolve(safeSeries).resolve("$safeChapter.xlsx").delete()
        val seriesDir = rootDir.resolve(safeSeries)
        if (seriesDir.listFiles().isNullOrEmpty()) seriesDir.delete()
        if (activeSeries == safeSeries && activeChapter == safeChapter) {
            entries = emptyList()
            activeSeries = ""
            activeChapter = ""
        }
    }

    fun findTranslation(ocrText: String): String? = findInEntries(entries, ocrText)

    private fun sanitize(s: String): String {
        val cleaned = s.trim().replace(SANITIZE_REGEX, "_").replace("..", "_")
        return if (cleaned.isEmpty() || cleaned == ".") "_" else cleaned
    }

    private fun parseXlsx(stream: InputStream): List<Pair<String, String>> {
        val bytes = stream.use { readStreamLimited(it, MAX_XLSX_FILE_BYTES) }
        return parseXlsxBytes(bytes)
    }
}
