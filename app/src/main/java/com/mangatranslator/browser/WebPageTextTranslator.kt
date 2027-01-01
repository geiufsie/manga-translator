package com.mangatranslator.browser

import android.util.Log
import android.webkit.WebView
import com.mangatranslator.util.executeCancellable
import com.mangatranslator.util.rethrowIfCancellation
import com.mangatranslator.util.sharedHttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.FormBody
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

data class WebTextItem(
    val id: Int,
    val text: String
)

/**
 * Pure-JVM helpers for whole-page Google Translate text extraction, safe batching,
 * JSON-escaped DOM application, and instant original-text restoration.
 */
object WebPageTextProtocol {
    const val DEFAULT_SOURCE_LANG = "auto"
    const val DEFAULT_TARGET_LANG = "vi"
    const val ENDPOINT = "https://translate.googleapis.com/translate_a/single"
    const val MAX_BATCH_CHARS = 1800
    const val MAX_BATCH_ITEMS = 30
    const val MAX_NODES_PER_PASS = 400
    private const val MAX_SINGLE_TEXT_LEN = 2000

    private val NON_TRANSLATABLE_REGEX = Regex("^[\\d\\s\\p{P}\\p{S}]+$")
    private val URL_OR_EMAIL_REGEX = Regex("^(https?://\\S+|\\S+@\\S+\\.\\S+)$", RegexOption.IGNORE_CASE)

    /** Returns true when [raw] contains meaningful human text worth sending to Google Translate. */
    fun isTranslatableText(raw: String): Boolean {
        val t = raw.trim()
        if (t.length < 2) return false
        if (NON_TRANSLATABLE_REGEX.matches(t)) return false
        if (URL_OR_EMAIL_REGEX.matches(t)) return false
        // Must contain at least one letter (Latin, CJK, Hangul, Cyrillic, etc.)
        return t.any { it.isLetter() }
    }

    /** Normalizes internal newlines so newline-delimited batching stays strictly 1:1. */
    fun normalizeForBatch(raw: String): String =
        raw.trim().replace(Regex("[\\r\\n]+"), " ").replace(Regex("\\s{2,}"), " ").take(MAX_SINGLE_TEXT_LEN)

    /** Groups text items into bounded batches for fewer HTTP round-trips. */
    fun chunkItems(
        items: List<WebTextItem>,
        maxChars: Int = MAX_BATCH_CHARS,
        maxItems: Int = MAX_BATCH_ITEMS
    ): List<List<WebTextItem>> {
        if (items.isEmpty()) return emptyList()
        val batches = ArrayList<List<WebTextItem>>()
        var cur = ArrayList<WebTextItem>()
        var curChars = 0
        for (item in items) {
            val len = item.text.length + 1
            if (cur.isNotEmpty() && (cur.size >= maxItems || curChars + len > maxChars)) {
                batches.add(cur)
                cur = ArrayList()
                curChars = 0
            }
            cur.add(item)
            curChars += len
        }
        if (cur.isNotEmpty()) batches.add(cur)
        return batches
    }

    /** Parses Google Translate `translate_a/single` JSON payload into concatenated translated text. */
    fun parseGoogleResponse(rawJson: String): String? {
        if (rawJson.isBlank()) return null
        return runCatching {
            val outer = JSONArray(rawJson)
            val segments = outer.optJSONArray(0) ?: return@runCatching null
            val sb = StringBuilder()
            for (i in 0 until segments.length()) {
                val seg = segments.optJSONArray(i) ?: continue
                if (seg.length() > 0 && !seg.isNull(0)) {
                    sb.append(seg.optString(0, ""))
                }
            }
            sb.toString().takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    /**
     * Parses the JSON payload emitted by [EXTRACT_TEXT_NODES_JS] into validated [WebTextItem] entries.
     * Entry `id = -1` is reserved for `document.title`.
     */
    fun parseExtractedItemsJson(rawJson: String): List<WebTextItem> {
        if (rawJson.isBlank()) return emptyList()
        val arr = runCatching { JSONArray(rawJson) }.getOrNull() ?: return emptyList()
        val out = ArrayList<WebTextItem>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optInt("id", Int.MIN_VALUE)
            if (id < -1) continue
            val text = obj.optString("text", "")
            if (!isTranslatableText(text)) continue
            out.add(WebTextItem(id = id, text = normalizeForBatch(text)))
        }
        return out
    }

    /**
     * Walks visible DOM text nodes and saves originals so whole-page translation can be undone
     * instantaneously without reloading. Skips scripts, styles, form inputs, code blocks, and SVGs.
     */
    val EXTRACT_TEXT_NODES_JS: String = """
        (function() {
            if (!document.body) return '[]';
            window.__mtPageTrNodes = window.__mtPageTrNodes || [];
            window.__mtPageTrOrig = window.__mtPageTrOrig || {};
            window.__mtPageTrDone = window.__mtPageTrDone || new WeakSet();
            window.__mtPageTrNextId = window.__mtPageTrNextId || 0;

            var skipTags = {
                SCRIPT: 1, STYLE: 1, NOSCRIPT: 1, TEXTAREA: 1, INPUT: 1,
                CODE: 1, PRE: 1, SVG: 1, SELECT: 1, OPTION: 1, IFRAME: 1,
                CANVAS: 1, MATH: 1, KBD: 1, SAMP: 1
            };
            var results = [];
            if (!window.__mtPageTrTitleSaved && document.title && document.title.trim().length >= 2) {
                window.__mtPageTrTitleSaved = true;
                window.__mtPageTrOrigTitle = document.title;
                results.push({ id: -1, text: document.title.trim() });
            }

            var walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT, null, false);
            var node;
            while ((node = walker.nextNode()) && results.length < $MAX_NODES_PER_PASS) {
                if (window.__mtPageTrDone.has(node)) continue;
                var val = node.nodeValue || '';
                var trimmed = val.trim();
                if (trimmed.length < 2) continue;
                if (/^[\d\s.,:;!?@#%^&*()_+\-=\[\]{}|\\/<>~`'"]+$/.test(trimmed)) continue;
                var parent = node.parentElement;
                if (!parent) continue;
                if (skipTags[parent.tagName]) continue;
                if (parent.isContentEditable) continue;
                if (parent.closest && parent.closest('[contenteditable="true"], .notranslate, [translate="no"]')) continue;

                // Skip nodes that are clearly hidden (display:none)
                var cs = window.getComputedStyle ? window.getComputedStyle(parent) : null;
                if (cs && (cs.display === 'none' || cs.visibility === 'hidden')) continue;

                var id = window.__mtPageTrNextId++;
                var lead = val.match(/^\s*/);
                var trail = val.match(/\s*$/);
                window.__mtPageTrNodes[id] = node;
                window.__mtPageTrOrig[id] = val;
                node.__mtTrLead = lead ? lead[0] : '';
                node.__mtTrTrail = trail ? trail[0] : '';
                window.__mtPageTrDone.add(node);
                results.push({ id: id, text: trimmed });
            }
            return JSON.stringify(results);
        })();
    """.trimIndent()

    /** Safely applies translated text back to saved DOM nodes via JSON-quoted payloads. */
    fun buildApplyTranslationsJs(translations: List<Pair<Int, String>>): String {
        val arr = JSONArray()
        for ((id, text) in translations) {
            if (text.isBlank()) continue
            arr.put(JSONObject().put("id", id).put("text", text))
        }
        val jsonArg = arr.toString()
        return """
            (function() {
                var items = $jsonArg;
                var nodes = window.__mtPageTrNodes || [];
                var applied = 0;
                for (var i = 0; i < items.length; i++) {
                    var it = items[i];
                    if (it.id === -1) {
                        document.title = it.text;
                        applied++;
                        continue;
                    }
                    var node = nodes[it.id];
                    if (!node) continue;
                    var lead = node.__mtTrLead || '';
                    var trail = node.__mtTrTrail || '';
                    node.nodeValue = lead + it.text + trail;
                    applied++;
                }
                return applied;
            })();
        """.trimIndent()
    }

    /** Restores original webpage text and title instantaneously without reloading. */
    val RESTORE_TEXT_NODES_JS: String = """
        (function() {
            var nodes = window.__mtPageTrNodes || [];
            var orig = window.__mtPageTrOrig || {};
            var restored = 0;
            for (var k in orig) {
                var id = parseInt(k, 10);
                if (!isNaN(id) && nodes[id]) {
                    nodes[id].nodeValue = orig[k];
                    restored++;
                }
            }
            if (window.__mtPageTrTitleSaved && typeof window.__mtPageTrOrigTitle === 'string') {
                document.title = window.__mtPageTrOrigTitle;
            }
            window.__mtPageTrNodes = [];
            window.__mtPageTrOrig = {};
            window.__mtPageTrDone = new WeakSet();
            window.__mtPageTrNextId = 0;
            window.__mtPageTrTitleSaved = false;
            window.__mtPageTrOrigTitle = null;
            return restored;
        })();
    """.trimIndent()
}

/**
 * In-place whole-page Google Translate controller for [BrowserActivity].
 * Defaults to **detected language (`auto`) -> Vietnamese (`vi`)**.
 * Works even on strict CSP `'self'` sites without injecting any third-party scripts or white banners.
 */
class WebPageTextTranslator(
    private val scope: CoroutineScope,
    private val webViewProvider: () -> WebView?,
    private val onStatus: (enabled: Boolean, busy: Boolean, translatedCount: Int) -> Unit = { _, _, _ -> }
) {
    companion object {
        const val TAG = "MTBrowser"
        private const val MAX_CACHE_ENTRIES = 2048
        private const val JS_TIMEOUT_MS = 5000L
        private const val MAX_CONCURRENT_REQUESTS = 4
    }

    private val client = sharedHttpClient
    private val netLimit = Semaphore(MAX_CONCURRENT_REQUESTS)
    private val generation = AtomicInteger(0)
    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, String>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }

    @Volatile var enabled: Boolean = false
        private set
    @Volatile var sourceLang: String = WebPageTextProtocol.DEFAULT_SOURCE_LANG
        private set
    @Volatile var targetLang: String = WebPageTextProtocol.DEFAULT_TARGET_LANG
        private set

    private var translateJob: Job? = null

    fun setLanguages(source: String = WebPageTextProtocol.DEFAULT_SOURCE_LANG, target: String = WebPageTextProtocol.DEFAULT_TARGET_LANG) {
        sourceLang = source.ifBlank { WebPageTextProtocol.DEFAULT_SOURCE_LANG }
        targetLang = target.ifBlank { WebPageTextProtocol.DEFAULT_TARGET_LANG }
    }

    fun setEnabled(enable: Boolean, triggerNow: Boolean = true) {
        if (enabled == enable) {
            if (enable && triggerNow) scheduleTranslate(delayMs = 80L)
            return
        }
        enabled = enable
        generation.incrementAndGet()
        translateJob?.cancel()
        translateJob = null
        if (!enable) {
            restoreOriginalText()
            onStatus(false, false, 0)
            Log.i(TAG, "Whole-page Google Translate turned OFF — restored original text")
        } else {
            Log.i(TAG, "Whole-page Google Translate turned ON ($sourceLang -> $targetLang)")
            onStatus(true, false, 0)
            if (triggerNow) scheduleTranslate(delayMs = 60L)
        }
    }

    fun onPageStarted() {
        generation.incrementAndGet()
        translateJob?.cancel()
        translateJob = null
    }

    fun onPageFinished() {
        if (!enabled) return
        scheduleTranslate(delayMs = 250L)
    }

    fun onSpaNavigation() {
        if (!enabled) return
        scheduleTranslate(delayMs = 350L)
    }

    fun onPause() {
        generation.incrementAndGet()
        translateJob?.cancel()
        translateJob = null
    }

    fun destroy() {
        generation.incrementAndGet()
        translateJob?.cancel()
        translateJob = null
    }

    private fun scheduleTranslate(delayMs: Long) {
        val gen = generation.get()
        translateJob?.cancel()
        translateJob = scope.launch {
            delay(delayMs)
            if (!enabled || gen != generation.get()) return@launch
            translateCurrentPage(gen)
        }
    }

    private suspend fun translateCurrentPage(gen: Int) {
        val wv = webViewProvider() ?: return
        val url = wv.url.orEmpty()
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return

        onStatus(true, true, 0)
        var totalApplied = 0
        try {
            // Up to 2 passes handles pages with >400 visible text nodes cleanly
            repeat(2) {
                if (!enabled || gen != generation.get()) return
                val raw = evaluateJs(wv, WebPageTextProtocol.EXTRACT_TEXT_NODES_JS)
                val items = WebPageTextProtocol.parseExtractedItemsJson(
                    WebPageImageExtractor.unquoteJsResult(raw)
                )
                if (items.isEmpty()) return@repeat

                val sl = sourceLang
                val tl = targetLang
                val results = ArrayList<Pair<Int, String>>(items.size)
                val missing = ArrayList<WebTextItem>()

                for (item in items) {
                    val cached = getCached(sl, tl, item.text)
                    if (cached != null) {
                        results.add(item.id to cached)
                    } else {
                        missing.add(item)
                    }
                }

                // Apply cached UI strings instantaneously before network round-trips
                if (results.isNotEmpty() && enabled && gen == generation.get()) {
                    evaluateJs(wv, WebPageTextProtocol.buildApplyTranslationsJs(results))
                    totalApplied += results.size
                }

                if (missing.isEmpty()) return@repeat

                val batches = WebPageTextProtocol.chunkItems(missing)
                val translatedBatches = withContext(Dispatchers.IO) {
                    batches.map { batch ->
                        async {
                            netLimit.withPermit {
                                translateBatch(batch, sl, tl)
                            }
                        }
                    }.awaitAll()
                }
                if (!enabled || gen != generation.get()) return

                val toApply = ArrayList<Pair<Int, String>>()
                for (batchPairs in translatedBatches) {
                    for ((id, text) in batchPairs) {
                        if (text.isNotBlank()) toApply.add(id to text)
                    }
                }
                if (toApply.isNotEmpty()) {
                    evaluateJs(wv, WebPageTextProtocol.buildApplyTranslationsJs(toApply))
                    totalApplied += toApply.size
                }
            }
            if (totalApplied > 0) {
                Log.i(TAG, "Whole-page Google Translate applied $totalApplied node(s) ($sourceLang -> $targetLang)")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "Whole-page Google Translate failed: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            if (gen == generation.get()) {
                onStatus(enabled, false, totalApplied)
            }
        }
    }

    private suspend fun translateBatch(
        batch: List<WebTextItem>,
        sl: String,
        tl: String
    ): List<Pair<Int, String>> {
        if (batch.isEmpty()) return emptyList()
        if (batch.size == 1) {
            val one = translateSingle(batch[0].text, sl, tl)
            return if (!one.isNullOrBlank()) {
                putCached(sl, tl, batch[0].text, one)
                listOf(batch[0].id to one)
            } else emptyList()
        }

        val joined = batch.joinToString("\n") { it.text }
        val translatedJoined = callGoogleTranslate(joined, sl, tl, usePost = joined.length > 600)
        if (!translatedJoined.isNullOrBlank()) {
            val lines = translatedJoined.split('\n')
            if (lines.size == batch.size) {
                val out = ArrayList<Pair<Int, String>>(batch.size)
                for (i in batch.indices) {
                    val tr = lines[i].trim()
                    if (tr.isNotEmpty()) {
                        putCached(sl, tl, batch[i].text, tr)
                        out.add(batch[i].id to tr)
                    }
                }
                return out
            }
        }

        // Fallback on line-count mismatch: translate items individually so every node maps 1:1
        val out = ArrayList<Pair<Int, String>>(batch.size)
        for (item in batch) {
            val tr = translateSingle(item.text, sl, tl)
            if (!tr.isNullOrBlank()) {
                putCached(sl, tl, item.text, tr)
                out.add(item.id to tr)
            }
        }
        return out
    }

    private suspend fun translateSingle(text: String, sl: String, tl: String): String? =
        callGoogleTranslate(text, sl, tl, usePost = text.length > 600)

    private suspend fun callGoogleTranslate(
        text: String,
        sl: String,
        tl: String,
        usePost: Boolean
    ): String? {
        return try {
            val req = if (usePost) {
                val url = "${WebPageTextProtocol.ENDPOINT}?client=gtx&sl=$sl&tl=$tl&dt=t"
                val form = FormBody.Builder().add("q", text).build()
                Request.Builder().url(url).post(form).build()
            } else {
                val encoded = URLEncoder.encode(text, "UTF-8")
                val url = "${WebPageTextProtocol.ENDPOINT}?client=gtx&sl=$sl&tl=$tl&dt=t&q=$encoded"
                Request.Builder().url(url).get().build()
            }
            client.executeCancellable(req) { response ->
                if (!response.isSuccessful) return@executeCancellable null
                val body = response.body?.string() ?: return@executeCancellable null
                WebPageTextProtocol.parseGoogleResponse(body)
            }
        } catch (e: IOException) {
            e.rethrowIfCancellation()
            null
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            null
        }
    }

    private fun getCached(sl: String, tl: String, text: String): String? =
        synchronized(cacheLock) { cache["$sl|$tl|$text"] }

    private fun putCached(sl: String, tl: String, text: String, translated: String) {
        synchronized(cacheLock) { cache["$sl|$tl|$text"] = translated }
    }

    private fun restoreOriginalText() {
        val wv = webViewProvider() ?: return
        wv.post {
            runCatching { wv.evaluateJavascript(WebPageTextProtocol.RESTORE_TEXT_NODES_JS, null) }
        }
    }

    private suspend fun evaluateJs(webView: WebView, script: String): String =
        withTimeoutOrNull(JS_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                val runnable = Runnable {
                    if (!cont.isActive) return@Runnable
                    runCatching {
                        webView.evaluateJavascript(script) { value ->
                            if (cont.isActive) cont.resume(value ?: "")
                        }
                    }.onFailure {
                        if (cont.isActive) cont.resume("")
                    }
                }
                cont.invokeOnCancellation { webView.removeCallbacks(runnable) }
                if (!webView.post(runnable) && cont.isActive) cont.resume("")
            }
        } ?: ""
}
