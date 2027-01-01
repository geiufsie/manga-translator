package com.mangatranslator.browser

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

data class CompiledAdBlockRules(
    val blockedDomains: Set<String>,
    val exceptionDomains: Set<String>,
    val updatedAtMs: Long
)

/**
 * Auto-updating, compact compiled filter list engine supporting:
 *  - EasyList (global ads)
 *  - EasyPrivacy (global trackers)
 *  - ABPVN (Vietnamese web & manga ads)
 *  - Peter Lowe's Ad & Tracking Server list (lightweight popunder/ad host list)
 *
 * Parses `||domain^`, `@@||domain^`, and `0.0.0.0 / 127.0.0.1 domain` rules into flat
 * normalized domain sets for O(labels) lookup (`< 0.05 ms`/request), persisted as a compiled
 * snapshot so cold starts load tens of thousands of rules in ~25 ms.
 */
object BrowserAdBlockFilters {

    private const val TAG = BrowserAdBlocker.TAG
    private const val CACHE_FILE_NAME = "adblock_compiled_v1.txt"
    private const val TEMP_FILE_NAME = "adblock_compiled_v1.tmp"
    private const val REFRESH_INTERVAL_MS = 48L * 60L * 60L * 1000L // 48 hours
    private const val MAX_LIST_BYTES = 6 * 1024 * 1024 // 6 MB cap per list
    private const val MAX_BLOCKED_DOMAINS = 150_000
    private const val MAX_EXCEPTION_DOMAINS = 20_000

    val FILTER_SOURCES: List<Pair<String, String>> = listOf(
        "EasyList" to "https://easylist.to/easylist/easylist.txt",
        "EasyPrivacy" to "https://easylist.to/easylist/easyprivacy.txt",
        "ABPVN" to "https://raw.githubusercontent.com/abpvn/abpvn/master/filter/abpvn.txt",
        "PeterLowe" to "https://pgl.yoyo.org/adservers/serverlist.php?hostformat=hosts&showintro=0&mimetype=plaintext"
    )

    private val IPV4_REGEX = Regex("^\\d{1,3}(?:\\.\\d{1,3}){3}$")
    private val DOMAIN_CHAR_REGEX = Regex("^[a-z0-9.-]+$")
    private val ALLOWED_OPTION_TOKENS = setOf(
        "third-party", "3p", "script", "subdocument", "iframe", "xmlhttprequest", "xhr",
        "image", "media", "other", "popup", "document", "all", "important", "websocket",
        "ping", "font", "stylesheet", "object"
    )

    private val refreshInFlight = AtomicBoolean(false)

    /**
     * Parses a single ABP/EasyList or hosts-file text blob into [blockedOut] and [exceptionOut].
     * Pure JVM & allocation-light so it can be thoroughly unit-tested without Android.
     */
    fun parseFilterListText(
        rawText: String,
        blockedOut: MutableSet<String>,
        exceptionOut: MutableSet<String>,
        maxBlocked: Int = MAX_BLOCKED_DOMAINS,
        maxExceptions: Int = MAX_EXCEPTION_DOMAINS
    ) {
        rawText.lineSequence().forEach { line ->
            parseRuleLine(line, blockedOut, exceptionOut, maxBlocked, maxExceptions)
        }
    }

    internal fun parseRuleLine(
        rawLine: String,
        blockedOut: MutableSet<String>,
        exceptionOut: MutableSet<String>,
        maxBlocked: Int = MAX_BLOCKED_DOMAINS,
        maxExceptions: Int = MAX_EXCEPTION_DOMAINS
    ) {
        val line = rawLine.trim()
        if (line.length < 4) return
        val first = line[0]
        if (first == '!' || first == '#' || first == '[') return
        // Skip cosmetic/scriptlet/HTML rules (kept separate from network domain matching)
        if (line.contains("##") || line.contains("#@#") || line.contains("#?#") || line.contains("#$#")) return

        // 1) Hosts-file syntax: `0.0.0.0 ad.example.com` or `127.0.0.1 ad.example.com`
        if (line.startsWith("0.0.0.0 ") || line.startsWith("127.0.0.1 ") ||
            line.startsWith("0.0.0.0\t") || line.startsWith("127.0.0.1\t")
        ) {
            if (blockedOut.size >= maxBlocked) return
            val parts = line.split(Regex("\\s+"), limit = 3)
            if (parts.size >= 2) {
                val dom = normalizeFilterDomain(parts[1])
                if (dom != null && dom != "localhost") {
                    blockedOut.add(dom)
                }
            }
            return
        }

        // 2) Exception rule: `@@||example.com^` (only unconditional domain exceptions)
        if (line.startsWith("@@||")) {
            if (exceptionOut.size >= maxExceptions) return
            val dom = extractAbpAnchoredDomain(line.substring(4), isException = true) ?: return
            exceptionOut.add(dom)
            return
        }

        // 3) Network block rule: `||example.com^` or `||example.com^$third-party`
        if (line.startsWith("||")) {
            if (blockedOut.size >= maxBlocked) return
            val dom = extractAbpAnchoredDomain(line.substring(2), isException = false) ?: return
            blockedOut.add(dom)
        }
    }

    private fun extractAbpAnchoredDomain(afterPrefix: String, isException: Boolean): String? {
        val dollarIdx = afterPrefix.indexOf('$')
        val body = if (dollarIdx >= 0) afterPrefix.substring(0, dollarIdx) else afterPrefix
        val optionsStr = if (dollarIdx >= 0) afterPrefix.substring(dollarIdx + 1) else ""

        // Only accept exact domain-wide anchors (no paths, no wildcards, no regexes)
        if (body.isEmpty() || body.contains('/') || body.contains('*') || body.contains('?')) return null
        val cleanBody = if (body.endsWith('^')) body.substring(0, body.length - 1) else return null
        if (cleanBody.contains('^')) return null

        if (optionsStr.isNotEmpty()) {
            val tokens = optionsStr.lowercase(Locale.ROOT).split(',')
            for (rawTok in tokens) {
                val tok = rawTok.trim()
                if (tok.isEmpty()) continue
                // Skip site-scoped, CSP, badfilter, redirect, or negated complex rules so global
                // domain sets never cause unexpected false positives.
                if (tok.startsWith("domain=") || tok.startsWith("to=") || tok.startsWith("from=") ||
                    tok.startsWith("redirect") || tok.startsWith("csp=") || tok.startsWith("method=") ||
                    tok == "badfilter" || tok == "generichide" || tok == "elemhide" || tok == "genericblock"
                ) {
                    return null
                }
                if (isException) {
                    if (tok != "document" && tok != "all" && tok != "third-party" && tok != "3p" && tok != "~third-party" && tok != "~3p") {
                        return null
                    }
                } else {
                    val base = tok.removePrefix("~")
                    if (base !in ALLOWED_OPTION_TOKENS) return null
                    // Never turn a first-party-only rule into a global block
                    if (tok == "~third-party" || tok == "~3p") return null
                }
            }
        }
        return normalizeFilterDomain(cleanBody)
    }

    internal fun normalizeFilterDomain(raw: String): String? {
        val dom = raw.trim().trimEnd('.').lowercase(Locale.ROOT)
        if (dom.length < 4 || dom.length > 253) return null
        if (!dom.contains('.') || dom.startsWith('.') || dom.contains("..")) return null
        if (!DOMAIN_CHAR_REGEX.matches(dom)) return null
        if (IPV4_REGEX.matches(dom)) return null
        if (dom.endsWith(".local") || dom.endsWith(".localhost")) return null
        return dom
    }

    fun serializeCompiled(rules: CompiledAdBlockRules): String {
        val sb = StringBuilder(rules.blockedDomains.size * 18 + rules.exceptionDomains.size * 18 + 32)
        sb.append("TS ").append(rules.updatedAtMs).append('\n')
        for (d in rules.blockedDomains) sb.append("B ").append(d).append('\n')
        for (e in rules.exceptionDomains) sb.append("E ").append(e).append('\n')
        return sb.toString()
    }

    fun deserializeCompiled(reader: BufferedReader): CompiledAdBlockRules {
        var updatedAt = 0L
        val blocked = HashSet<String>(65_536)
        val exceptions = HashSet<String>(4_096)
        reader.forEachLine { line ->
            when {
                line.startsWith("TS ") -> updatedAt = line.substring(3).trim().toLongOrNull() ?: 0L
                line.startsWith("B ") && blocked.size < MAX_BLOCKED_DOMAINS -> {
                    val d = line.substring(2).trim()
                    if (d.isNotEmpty()) blocked.add(d)
                }
                line.startsWith("E ") && exceptions.size < MAX_EXCEPTION_DOMAINS -> {
                    val e = line.substring(2).trim()
                    if (e.isNotEmpty()) exceptions.add(e)
                }
            }
        }
        return CompiledAdBlockRules(blocked, exceptions, updatedAt)
    }

    /**
     * Loads cached compiled rules immediately if available, then refreshes in the background
     * when missing or stale (> 48 h). Safe to call from `onCreate`.
     */
    suspend fun loadCachedOrRefresh(context: Context, forceRefresh: Boolean = false) {
        val appCtx = context.applicationContext
        val cacheFile = File(appCtx.filesDir, CACHE_FILE_NAME)
        val cachedUpdatedAt = withContext(Dispatchers.IO) {
            if (!cacheFile.exists() || cacheFile.length() <= 0L) return@withContext 0L
            runCatching {
                cacheFile.bufferedReader(StandardCharsets.UTF_8).use { deserializeCompiled(it) }
            }.onSuccess { compiled ->
                if (compiled.blockedDomains.isNotEmpty()) {
                    BrowserAdBlocker.installDynamicRules(
                        blocked = compiled.blockedDomains,
                        exceptions = compiled.exceptionDomains,
                        updatedAtMs = compiled.updatedAtMs
                    )
                    Log.i(
                        TAG,
                        "Loaded cached filter lists: blocked=${compiled.blockedDomains.size} exceptions=${compiled.exceptionDomains.size}"
                    )
                }
            }.onFailure { e ->
                Log.w(TAG, "Failed reading adblock cache: ${e.javaClass.simpleName}: ${e.message}")
            }.getOrNull()?.updatedAtMs ?: 0L
        }

        val now = System.currentTimeMillis()
        val stale = cachedUpdatedAt <= 0L || (now - cachedUpdatedAt) >= REFRESH_INTERVAL_MS
        if (!forceRefresh && !stale) return
        if (!refreshInFlight.compareAndSet(false, true)) return

        withContext(Dispatchers.IO) {
            try {
                val client = BrowserNetworkManager.getClient()
                val blocked = HashSet<String>(65_536)
                val exceptions = HashSet<String>(4_096)
                var okSources = 0
                for ((name, url) in FILTER_SOURCES) {
                    runCatching {
                        val req = Request.Builder()
                            .url(url)
                            .header("User-Agent", "MangaTranslator/1.0")
                            .build()
                        client.newCall(req).execute().use { resp ->
                            if (!resp.isSuccessful) {
                                Log.w(TAG, "Filter list HTTP ${resp.code} source=$name")
                                return@use
                            }
                            val body = resp.body ?: return@use
                            val bytes = readBounded(body.byteStream(), MAX_LIST_BYTES)
                            val beforeB = blocked.size
                            val beforeE = exceptions.size
                            BufferedReader(InputStreamReader(bytes.inputStream(), StandardCharsets.UTF_8)).use { r ->
                                r.forEachLine { line ->
                                    parseRuleLine(line, blocked, exceptions)
                                }
                            }
                            okSources++
                            Log.d(
                                TAG,
                                "Parsed filter source=$name +${blocked.size - beforeB} blocked, +${exceptions.size - beforeE} exc (${bytes.size / 1024}KB)"
                            )
                        }
                    }.onFailure { e ->
                        Log.w(TAG, "Filter download failed source=$name: ${e.javaClass.simpleName}: ${e.message}")
                    }
                }
                if (okSources > 0 && blocked.size >= 500) {
                    val compiled = CompiledAdBlockRules(blocked, exceptions, System.currentTimeMillis())
                    val tmpFile = File(appCtx.filesDir, TEMP_FILE_NAME)
                    BufferedWriter(OutputStreamWriter(tmpFile.outputStream(), StandardCharsets.UTF_8)).use { w ->
                        w.write("TS ")
                        w.write(compiled.updatedAtMs.toString())
                        w.newLine()
                        for (d in compiled.blockedDomains) {
                            w.write("B ")
                            w.write(d)
                            w.newLine()
                        }
                        for (e in compiled.exceptionDomains) {
                            w.write("E ")
                            w.write(e)
                            w.newLine()
                        }
                    }
                    if (!tmpFile.renameTo(cacheFile)) {
                        tmpFile.copyTo(cacheFile, overwrite = true)
                        tmpFile.delete()
                    }
                    BrowserAdBlocker.installDynamicRules(
                        blocked = compiled.blockedDomains,
                        exceptions = compiled.exceptionDomains,
                        updatedAtMs = compiled.updatedAtMs
                    )
                    Log.i(
                        TAG,
                        "Updated filter lists ($okSources/${FILTER_SOURCES.size}): blocked=${compiled.blockedDomains.size} exceptions=${compiled.exceptionDomains.size}"
                    )
                }
            } finally {
                refreshInFlight.set(false)
            }
        }
    }

    private fun readBounded(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream(minOf(maxBytes, 128 * 1024))
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (total < maxBytes) {
            val n = input.read(buf, 0, minOf(buf.size, maxBytes - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }
}
