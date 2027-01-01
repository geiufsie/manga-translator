package com.mangatranslator.browser

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.UUID
import kotlin.coroutines.resume
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

data class ExtractedPage(
    val index: Int,
    val url: String,
    val dataUrl: String? = null,
    val width: Int = 0,
    val height: Int = 0,
    val orderY: Double = 0.0
)

data class ChapterSession(
    val pageUrl: String,
    val title: String,
    val userAgent: String,
    val cookieHeader: String?,
    val pages: List<ExtractedPage>
)

/** In-memory mailbox avoiding Intent TransactionTooLargeException when passing extracted chapters. */
object ReaderSessionStore {
    @Volatile var current: ChapterSession? = null
}

/**
 * Generic JavaScript DOM image extractor for manga/comic/webtoon pages.
 * Works across arbitrary sites without site-specific scrapers:
 *  - Reads `currentSrc`, `src`, lazy-load attributes (`data-src`, `data-original`, `data-lazy-src`, `data-url`),
 *    and the highest-resolution entry in `srcset`.
 *  - Filters out tiny icons/avatars and ultra-wide ad banners.
 *  - Deduplicates normalized URLs while preserving vertical DOM reading order.
 *  - Falls back to `<canvas>.toDataURL('image/png')` for large canvases when `<img>` results are sparse.
 */
object WebPageImageExtractor {

    const val TAG = "MTExtractor"

    const val MIN_DIM_PX = 250
    const val MIN_WIDTH_PX = 240
    const val MAX_BANNER_ASPECT = 4.0
    const val MAX_CANVAS_DIM = 4096
    const val MAX_CANVAS_PIXELS = 6_000_000
    private const val JS_EVAL_TIMEOUT_MS = 5000L
    private const val EXTRACT_TIMEOUT_MS = 20_000L

    /** JS snippet returning a JSON string `{ count: N }` for lightweight pill badge probing. */
    val PROBE_COUNT_JS: String = """
        (function() {
            var seen = {};
            var count = 0;
            var imgs = document.querySelectorAll('img');
            for (var i = 0; i < imgs.length; i++) {
                var el = imgs[i];
                var r = el.getBoundingClientRect();
                var w = Math.max(el.naturalWidth || 0, Math.round(r.width || 0));
                var h = Math.max(el.naturalHeight || 0, Math.round(r.height || 0));
                if (w < $MIN_WIDTH_PX || h < $MIN_DIM_PX) continue;
                if (h > 0 && (w / h) > $MAX_BANNER_ASPECT) continue;
                var u = el.currentSrc || el.getAttribute('data-src') || el.getAttribute('data-original') || el.getAttribute('data-lazy-src') || el.src || '';
                if (!u || seen[u]) continue;
                seen[u] = true;
                count++;
            }
            return count;
        })();
    """.trimIndent()

    /** JS snippet returning JSON array of candidate manga page images sorted by vertical DOM position. */
    val EXTRACT_IMAGES_JS: String = """
        (function() {
            function bestFromSrcset(ss) {
                if (!ss) return '';
                var parts = ss.split(',');
                var bestUrl = '';
                var bestScore = -1;
                for (var i = 0; i < parts.length; i++) {
                    var seg = parts[i].trim().split(/\s+/);
                    if (!seg[0]) continue;
                    var score = 0;
                    if (seg[1]) {
                        var num = parseFloat(seg[1]);
                        if (!isNaN(num)) score = num;
                    }
                    if (score >= bestScore) {
                        bestScore = score;
                        bestUrl = seg[0];
                    }
                }
                return bestUrl;
            }
            function resolveUrl(u) {
                if (!u) return '';
                try { return new URL(u, window.location.href).href; } catch (e) { return u; }
            }
            var out = [];
            var imgs = document.querySelectorAll('img');
            for (var i = 0; i < imgs.length; i++) {
                var el = imgs[i];
                var r = el.getBoundingClientRect();
                var w = Math.max(el.naturalWidth || 0, Math.round(r.width || 0));
                var h = Math.max(el.naturalHeight || 0, Math.round(r.height || 0));
                if (w < 200 || h < 200) continue;
                var raw = el.getAttribute('data-original')
                    || el.getAttribute('data-src')
                    || el.getAttribute('data-lazy-src')
                    || el.getAttribute('data-url')
                    || el.getAttribute('data-echo')
                    || el.getAttribute('data-cfsrc')
                    || el.getAttribute('data-pagespeed-lazy-src')
                    || el.getAttribute('data-actualsrc')
                    || el.getAttribute('data-hi-res-src')
                    || bestFromSrcset(el.getAttribute('srcset') || el.getAttribute('data-srcset'))
                    || el.currentSrc
                    || el.getAttribute('src')
                    || '';
                var resolved = resolveUrl(raw);
                if (!resolved) continue;
                var cls = (el.className || '') + ' ' + (el.id || '') + ' ' + (el.alt || '');
                if (/avatar|emoji|favicon|sprite|logo|banner[-_]?ad|adsense/i.test(cls) && w < 500) continue;
                out.push({
                    url: resolved,
                    dataUrl: resolved.indexOf('data:image/') === 0 ? resolved : '',
                    width: w,
                    height: h,
                    orderY: Math.round((r.top || 0) + (window.scrollY || 0))
                });
            }
            // Fallback: large <canvas> elements when fewer than 2 <img> pages were found
            if (out.length < 2) {
                var canvases = document.querySelectorAll('canvas');
                for (var c = 0; c < canvases.length; c++) {
                    var cv = canvases[c];
                    var cr = cv.getBoundingClientRect();
                    var cw = Math.max(cv.width || 0, Math.round(cr.width || 0));
                    var ch = Math.max(cv.height || 0, Math.round(cr.height || 0));
                    if (cw < $MIN_WIDTH_PX || ch < $MIN_DIM_PX) continue;
                    try {
                        var data = '';
                        if (cw > $MAX_CANVAS_DIM || ch > $MAX_CANVAS_DIM || (cw * ch) > $MAX_CANVAS_PIXELS) {
                            var scale = Math.min(1, Math.min($MAX_CANVAS_DIM / cw, $MAX_CANVAS_DIM / ch));
                            scale = Math.min(scale, Math.sqrt($MAX_CANVAS_PIXELS / (cw * ch)));
                            var sc = document.createElement('canvas');
                            sc.width = Math.max(1, Math.round(cw * scale));
                            sc.height = Math.max(1, Math.round(ch * scale));
                            sc.getContext('2d').drawImage(cv, 0, 0, sc.width, sc.height);
                            data = sc.toDataURL('image/jpeg', 0.90);
                        } else {
                            data = cv.toDataURL('image/png');
                        }
                        out.push({
                            url: 'canvas://' + c + '_' + cw + 'x' + ch,
                            dataUrl: data,
                            width: cw,
                            height: ch,
                            orderY: Math.round((cr.top || 0) + (window.scrollY || 0))
                        });
                    } catch (err) {
                        // Tainted cross-origin canvas: skip safely
                    }
                }
            }
            return JSON.stringify(out);
        })();
    """.trimIndent()

    /**
     * Pure-JVM filter, URL normalizer, deduplicator, and vertical sorter for extracted JSON candidates.
     * Kept separate from WebView so it can be unit-tested on the JVM.
     */
    fun parseAndFilterCandidates(rawJson: String): List<ExtractedPage> {
        if (rawJson.isBlank()) return emptyList()
        val arr = runCatching { JSONArray(rawJson) }.getOrNull() ?: return emptyList()
        val seen = LinkedHashSet<String>()
        val filtered = ArrayList<ExtractedPage>()

        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val rawUrl = obj.optString("url", "").trim()
            val dataUrl = obj.optString("dataUrl", "").trim().takeIf { it.startsWith("data:image/") }
            val w = obj.optInt("width", 0)
            val h = obj.optInt("height", 0)
            val orderY = obj.optDouble("orderY", i.toDouble())

            if (rawUrl.isEmpty()) continue
            if (w < MIN_WIDTH_PX || h < MIN_DIM_PX) continue
            if (h > 0 && (w.toDouble() / h.toDouble()) > MAX_BANNER_ASPECT) continue
            if (rawUrl.endsWith(".svg", ignoreCase = true) || rawUrl.endsWith(".gif", ignoreCase = true)) {
                if (w < 400) continue
            }

            val normKey = normalizeUrlForDedup(rawUrl)
            if (!seen.add(normKey)) continue

            filtered.add(
                ExtractedPage(
                    index = 0,
                    url = rawUrl,
                    dataUrl = dataUrl,
                    width = w,
                    height = h,
                    orderY = orderY
                )
            )
        }

        return filtered
            .sortedBy { it.orderY }
            .mapIndexed { idx, p -> p.copy(index = idx) }
    }

    /** Strips URL fragment and common cache-busting query noise for stable deduplication. */
    fun normalizeUrlForDedup(url: String): String {
        if (url.startsWith("data:") || url.startsWith("canvas://")) return url
        return try {
            val u = URI(url)
            val scheme = u.scheme?.lowercase() ?: ""
            val host = u.host?.lowercase() ?: ""
            val port = if (u.port > 0) ":${u.port}" else ""
            val path = u.rawPath ?: ""
            val query = u.rawQuery?.let { "?$it" } ?: ""
            "$scheme://$host$port$path$query"
        } catch (_: Exception) {
            url.substringBefore('#')
        }
    }

    /** Unwraps the double-quoted JSON string returned by Android `WebView.evaluateJavascript`. */
    internal fun unquoteJsResult(raw: String?): String {
        if (raw.isNullOrBlank() || raw == "null") return ""
        return runCatching {
            JSONObject("{\"v\":$raw}").getString("v")
        }.getOrElse {
            raw.trim().removeSurrounding("\"")
        }
    }

    /** Lightweight probe returning candidate manga-page image count currently in the DOM. */
    suspend fun probePageCount(webView: WebView): Int =
        withTimeoutOrNull(JS_EVAL_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                val runnable = Runnable {
                    if (!cont.isActive) return@Runnable
                    runCatching {
                        webView.evaluateJavascript(PROBE_COUNT_JS) { value ->
                            val count = value?.trim()?.toIntOrNull() ?: 0
                            if (cont.isActive) cont.resume(count)
                        }
                    }.onFailure {
                        if (cont.isActive) cont.resume(0)
                    }
                }
                cont.invokeOnCancellation { webView.removeCallbacks(runnable) }
                if (!webView.post(runnable) && cont.isActive) cont.resume(0)
            }
        } ?: 0

    /**
     * Converts a `blob:` URL (MangaDex, etc.) OR an already-loaded `http`/`https` `<img>`
     * (anti-hotlink / TLS-fingerprint fallback) into a `data:image/...;base64,...` string
     * directly inside [webView] memory:
     *  1. Tries `fetch(url, { credentials: 'include' }).then(r => r.blob())` + `FileReader.readAsDataURL` (original bytes).
     *  2. Falls back to drawing the decoded `<img>` onto an offscreen `<canvas>`.
     * Cleans up the temporary JS slot immediately after reading.
     */
    suspend fun resolveBlobToDataUrl(
        webView: WebView,
        blobUrl: String,
        timeoutMs: Long = 10_000L,
        allowHttpFallback: Boolean = false,
        mtId: String? = null
    ): String? {
        val isBlob = blobUrl.startsWith("blob:", ignoreCase = true)
        val isHttp = blobUrl.startsWith("http://", ignoreCase = true) || blobUrl.startsWith("https://", ignoreCase = true)
        if (!isBlob && !(allowHttpFallback && isHttp)) return null
        val token = UUID.randomUUID().toString().replace("-", "")
        val qToken = JSONObject.quote(token)
        val qUrl = JSONObject.quote(blobUrl)
        val qMtId = JSONObject.quote(mtId ?: "")
        val startJs = """
            (function() {
                window.__mtBlobRes = window.__mtBlobRes || {};
                var tok = $qToken;
                var url = $qUrl;
                var mtId = $qMtId;
                window.__mtBlobRes[tok] = { done: false, data: '', err: '' };
                function finish(data, err) {
                    if (window.__mtBlobRes && window.__mtBlobRes[tok]) {
                        window.__mtBlobRes[tok] = { done: true, data: data || '', err: err || '' };
                    }
                }
                function canvasFallback() {
                    try {
                        var target = null;
                        if (mtId) {
                            target = document.querySelector('img[data-mt-id=' + JSON.stringify(mtId) + ']');
                        }
                        if (!target) {
                            var imgs = document.querySelectorAll('img');
                            for (var i = 0; i < imgs.length; i++) {
                                var cs = imgs[i].currentSrc || imgs[i].getAttribute('src') || '';
                                var ds = imgs[i].getAttribute('data-original') || imgs[i].getAttribute('data-src') || '';
                                if (cs === url || imgs[i].src === url || ds === url) { target = imgs[i]; break; }
                            }
                        }
                        if (!target || !target.naturalWidth || !target.naturalHeight) {
                            finish('', 'img_not_found_or_not_loaded');
                            return;
                        }
                        var nw = target.naturalWidth;
                        var nh = target.naturalHeight;
                        var scale = Math.min(1, Math.min($MAX_CANVAS_DIM / nw, $MAX_CANVAS_DIM / nh));
                        if (nw * nh > $MAX_CANVAS_PIXELS) {
                            scale = Math.min(scale, Math.sqrt($MAX_CANVAS_PIXELS / (nw * nh)));
                        }
                        var c = document.createElement('canvas');
                        c.width = Math.max(1, Math.round(nw * scale));
                        c.height = Math.max(1, Math.round(nh * scale));
                        var ctx = c.getContext('2d');
                        ctx.drawImage(target, 0, 0, c.width, c.height);
                        finish(c.toDataURL('image/jpeg', 0.94), '');
                    } catch (e) {
                        finish('', 'canvas_err:' + (e && e.message ? e.message : e));
                    }
                }
                try {
                    fetch(url, { credentials: 'include' }).then(function(r) {
                        if (!r.ok) throw new Error('status_' + r.status);
                        return r.blob();
                    }).then(function(b) {
                        if (b && b.size > ${InlineWebProtocol.MAX_IMAGE_BYTES}) {
                            canvasFallback();
                            return;
                        }
                        var fr = new FileReader();
                        fr.onloadend = function() {
                            var res = typeof fr.result === 'string' ? fr.result : '';
                            if (res.indexOf('data:image/') === 0 && res.indexOf(';base64,') !== -1) {
                                finish(res, '');
                            } else {
                                canvasFallback();
                            }
                        };
                        fr.onerror = function() { canvasFallback(); };
                        fr.readAsDataURL(b);
                    }).catch(function() {
                        canvasFallback();
                    });
                } catch (e) {
                    canvasFallback();
                }
                return 'started';
            })();
        """.trimIndent()

        val pollJs = """
            (function() {
                var r = window.__mtBlobRes && window.__mtBlobRes[$qToken];
                if (!r) return JSON.stringify({ done: true, data: '', err: 'missing_slot' });
                if (!r.done) return JSON.stringify({ done: false });
                delete window.__mtBlobRes[$qToken];
                return JSON.stringify(r);
            })();
        """.trimIndent()

        val cleanupJs = "if (window.__mtBlobRes) delete window.__mtBlobRes[$qToken];"

        evalJsSuspend(webView, startJs)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            delay(45)
            val raw = evalJsSuspend(webView, pollJs)
            val json = runCatching { JSONObject(unquoteJsResult(raw)) }.getOrNull() ?: continue
            if (!json.optBoolean("done", false)) continue
            val data = json.optString("data", "")
            val err = json.optString("err", "")
            if (data.startsWith("data:image/") && data.contains(";base64,", ignoreCase = true)) {
                Log.d(TAG, "Resolved blob: image to dataUrl (len=${data.length})")
                return data
            }
            Log.w(TAG, "Failed to resolve blob: image (err=$err)")
            return null
        }
        evalJsSuspend(webView, cleanupJs)
        Log.w(TAG, "Timed out resolving blob: image after ${timeoutMs}ms")
        return null
    }

    private suspend fun evalJsSuspend(webView: WebView, script: String): String =
        withTimeoutOrNull(JS_EVAL_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                val main = Handler(Looper.getMainLooper())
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
                cont.invokeOnCancellation { main.removeCallbacks(runnable) }
                if (!main.post(runnable) && cont.isActive) cont.resume("")
            }
        } ?: ""

    /** Runs [EXTRACT_IMAGES_JS] inside [webView] and builds a ready-to-read [ChapterSession]. */
    suspend fun extractChapter(webView: WebView): ChapterSession =
        withTimeoutOrNull(EXTRACT_TIMEOUT_MS) {
            val meta: Triple<String, String, String> = withTimeoutOrNull(JS_EVAL_TIMEOUT_MS) {
                suspendCancellableCoroutine { cont ->
                    val runnable = Runnable {
                        if (!cont.isActive) return@Runnable
                        val pageUrl = runCatching { webView.url }.getOrNull() ?: ""
                        val title = runCatching { webView.title }.getOrNull() ?: ""
                        val ua = runCatching { webView.settings.userAgentString }.getOrNull() ?: ""
                        if (cont.isActive) cont.resume(Triple(pageUrl, title, ua))
                    }
                    cont.invokeOnCancellation { webView.removeCallbacks(runnable) }
                    if (!webView.post(runnable) && cont.isActive) cont.resume(Triple("", "", ""))
                }
            } ?: Triple("", "", "")
            val (pageUrl, title, ua) = meta
            val cookie = runCatching { CookieManager.getInstance().getCookie(pageUrl) }.getOrNull()
            val raw = evalJsSuspend(webView, EXTRACT_IMAGES_JS)
            val jsonStr = unquoteJsResult(raw)
            val parsed = parseAndFilterCandidates(jsonStr)

            // Convert any same-origin blob: URLs (e.g. MangaDex) to base64 dataUrls right inside WebView
            val resolvedPages = ArrayList<ExtractedPage>(parsed.size)
            for (p in parsed) {
                if (p.dataUrl == null && p.url.startsWith("blob:", ignoreCase = true)) {
                    val dataUrl = resolveBlobToDataUrl(webView, p.url)
                    if (dataUrl != null) {
                        resolvedPages.add(p.copy(dataUrl = dataUrl))
                    } else {
                        Log.w(TAG, "Skipping unresolved blob: page[${p.index}]")
                    }
                } else {
                    resolvedPages.add(p)
                }
            }
            val finalPages = resolvedPages.mapIndexed { idx, p -> p.copy(index = idx) }
            Log.i(TAG, "Extracted ${finalPages.size}/${parsed.size} candidate pages from host=${runCatching { URI(pageUrl).host }.getOrNull() ?: "?"} (rawLen=${jsonStr.length})")
            if (finalPages.isNotEmpty()) {
                val first = finalPages.first()
                Log.d(TAG, "Sample first page: ${first.width}x${first.height} dataUrl=${first.dataUrl != null} scheme=${first.url.substringBefore(':')}")
            }
            ChapterSession(
                pageUrl = pageUrl,
                title = title,
                userAgent = ua,
                cookieHeader = cookie,
                pages = finalPages
            )
        } ?: ChapterSession(pageUrl = "", title = "", userAgent = "", cookieHeader = null, pages = emptyList())
}
