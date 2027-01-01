package com.mangatranslator.browser

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.math.abs

data class InlineCandidate(
    val mtId: String,
    val url: String,
    val dataUrl: String? = null,
    val width: Int = 0,
    val height: Int = 0,
    val rectTop: Double = 0.0,
    val rectBottom: Double = 0.0,
    val viewportHeight: Double = 0.0
)

data class InlineStripSlot(
    val filled: Boolean = false,
    val progress: Float = 0f,
    val isCurrent: Boolean = false
)

data class InlineScanResult(
    val doneCount: Int,
    val totalCount: Int,
    val candidates: List<InlineCandidate>,
    val domReferenceUrls: List<String> = emptyList(),
    val preloadedUrls: List<String> = emptyList(),
    val domUpcomingUrls: List<String> = emptyList(),
    val domActiveUrl: String? = null,
    val alignInfo: String = ""
)

/**
 * Pure-JVM helpers for same-origin virtual image URLs, strict SHA-256 key validation,
 * viewport-prioritized scheduling, and safe JSON-quoted DOM scripts.
 * Kept Android-free so it can be thoroughly unit-tested on the JVM.
 */
object InlineWebProtocol {

    const val VIRTUAL_PATH_PREFIX = "/__mt_translated__/"
    const val MIN_DIM_PX = WebPageImageExtractor.MIN_DIM_PX
    const val MIN_WIDTH_PX = WebPageImageExtractor.MIN_WIDTH_PX
    const val MAX_BANNER_ASPECT = WebPageImageExtractor.MAX_BANNER_ASPECT

    private val KEY_REGEX = Regex("^[0-9a-f]{64}$")
    private const val HEX_CHARS = "0123456789abcdef"
    private val DIGITS_REGEX = Regex("\\d+")
    private val IMAGE_EXT_REGEX = Regex("\\.(jpg|jpeg|png|webp|avif)$", RegexOption.IGNORE_CASE)
    private val NON_PAGE_PATH_REGEX = Regex(
        "/(thumb|thumbs|cover|covers|avatar|avatars|emoji|favicon|icon|icons|logo|sprite|banner|ads?|badge|button|preview|placeholder)(/|$|_|-|\\.)",
        RegexOption.IGNORE_CASE
    )
    private val THUMB_HOST_REGEX = Regex("^t\\d*\\.", RegexOption.IGNORE_CASE)
    private val THUMB_SUFFIX_REGEX = Regex("(?:^\\d+t|_thumb|-thumb|_small|-small|_sm|_s)\\.(jpg|jpeg|png|webp|avif)$", RegexOption.IGNORE_CASE)
    const val MAX_PRELOAD_URLS = 5
    const val MAX_PREWARM_IMAGES = 8
    const val MAX_URL_CACHE_MAP = 64
    const val MAX_DECODE_WIDTH = 1440
    const val MAX_DECODE_HEIGHT = 4096
    const val MAX_DECODE_PIXELS = 6_000_000L
    const val MAX_IMAGE_BYTES = 20 * 1024 * 1024
    const val MAX_BASE64_LENGTH = 28 * 1024 * 1024

    /**
     * Normalizes an HTTP/HTTPS original image URL for instant-swap lookup maps (strips `#fragment`,
     * rejects non-HTTP schemes and `/__mt_translated__/` virtual URLs).
     */
    fun normalizeOriginalImageUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        if (url.contains(VIRTUAL_PATH_PREFIX)) return null
        val noFrag = url.substringBefore('#').trim()
        val parsed = noFrag.toHttpUrlOrNull() ?: return null
        val scheme = parsed.scheme.lowercase()
        if (scheme != "http" && scheme != "https") return null
        return parsed.toString()
    }

    // Normalized per-image translation progress milestones (0f..1f)
    const val PROGRESS_FETCH_START = 0.10f
    const val PROGRESS_DETECT_DONE = 0.25f
    const val PROGRESS_OCR_DONE = 0.45f
    const val PROGRESS_INPAINT_DONE = 0.65f
    const val PROGRESS_TRANSLATE_END = 0.95f
    const val PROGRESS_RENDER_DONE = 1.0f

    /** Clamps a raw progress fraction to `[0f, 1f]`, turning NaN or negative values into `0f`. */
    fun clampProgress(progress: Float): Float = when {
        progress.isNaN() -> 0f
        progress <= 0f -> 0f
        progress >= 1f -> 1f
        else -> progress
    }

    /** Linearly interpolates `[start, end]` for `completed` out of `total` steps, clamped to `[0f, 1f]`. */
    fun interpolateStageProgress(completed: Int, total: Int, start: Float, end: Float): Float {
        val s = clampProgress(start)
        val e = clampProgress(end).coerceAtLeast(s)
        if (total <= 0) return e
        val ratio = (completed.toFloat() / total.toFloat()).coerceIn(0f, 1f)
        return clampProgress(s + (e - s) * ratio)
    }

    /**
     * Computes a monotonic per-image progress fraction (`0f..1f`) across OCR or bubble translation.
     * When [totalBubbles] is `<= 0`, returns [stageBase] clamped to `[0f, 1f]`.
     */
    fun computeItemProgress(
        stageBase: Float,
        completedBubbles: Int = 0,
        totalBubbles: Int = 0,
        stageEnd: Float = stageBase
    ): Float {
        if (totalBubbles <= 0) return clampProgress(stageBase)
        return interpolateStageProgress(completedBubbles, totalBubbles, stageBase, stageEnd)
    }

    /**
     * Picks the furthest-along active item's progress (`0f..1f`) so a rolling pipeline
     * always reflects progress toward the next completed image without jumping backwards.
     */
    fun aggregateItemProgress(activeProgressByItem: Map<String, Float>): Float {
        if (activeProgressByItem.isEmpty()) return 0f
        var best = 0f
        for (value in activeProgressByItem.values) {
            val clamped = clampProgress(value)
            if (clamped > best) best = clamped
        }
        return best
    }

    /**
     * Computes a power-of-2 `BitmapFactory.Options.inSampleSize` bounded by width, height,
     * and total pixel budget so tall webtoon strips cannot trigger OOM on 4–6 GB devices.
     */
    fun computeSafeSampleSize(
        width: Int,
        height: Int,
        maxWidth: Int = MAX_DECODE_WIDTH,
        maxHeight: Int = MAX_DECODE_HEIGHT,
        maxPixels: Long = MAX_DECODE_PIXELS
    ): Int {
        if (width <= 0 || height <= 0) return 1
        var sample = 1
        while (sample < 64) {
            val sw = (width / sample).coerceAtLeast(1)
            val sh = (height / sample).coerceAtLeast(1)
            if (sw <= maxWidth && sh <= maxHeight && sw.toLong() * sh.toLong() <= maxPixels) {
                break
            }
            sample *= 2
        }
        return sample
    }

    /** Rejects empty or oversized base64 image payloads before allocating the decoded byte array. */
    fun isBase64WithinLimit(b64Length: Int, maxLen: Int = MAX_BASE64_LENGTH): Boolean =
        b64Length in 1..maxLen

    fun isValidCacheKey(key: String): Boolean = KEY_REGEX.matches(key)

    /** Normalizes numbered CDN mirror subdomains (e.g. `i2.nhentai.net` -> `i#.nhentai.net`). */
    fun hostShape(host: String): String =
        DIGITS_REGEX.replace(host.lowercase().trimEnd('.'), "#")

    /**
     * Mirror-tolerant canonical key for deduplicating sibling pages across numbered CDN shards
     * (e.g. `i3.nhentai.net/galleries/123/12.webp` and `i4.nhentai.net/galleries/123/12.webp`).
     */
    fun canonicalPageKey(url: String?): String? {
        val norm = normalizeOriginalImageUrl(url) ?: return null
        val parsed = norm.toHttpUrlOrNull() ?: return null
        return "${parsed.scheme.lowercase()}://${hostShape(parsed.host)}${parsed.encodedPath}"
    }

    /** Returns a short log-safe filename (no query/cookies) for diagnostics, including canonical `#` keys. */
    fun shortLogName(url: String?): String {
        if (url.isNullOrBlank()) return "?"
        val noQuery = url.substringBefore('?').substringBefore('#')
        val clean = if (url.contains("://") && url.indexOf('#') in (url.indexOf("://") + 3) until url.indexOf('/', url.indexOf("://") + 3)) {
            // Canonical key format like `https://i#.nhentai.net/galleries/123/17.webp`
            url.substringBefore('?')
        } else {
            noQuery
        }
        val slash = clean.lastIndexOf('/')
        if (slash < 0 || slash == clean.lastIndex) return "?"
        val name = clean.substring(slash + 1)
        return name.ifBlank { "?" }
    }

    /** Returns true for obvious gallery/cover thumbnails (e.g. `t3.nhentai.net/.../1t.jpg`). */
    fun isThumbnailUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val parsed = url.toHttpUrlOrNull() ?: return false
        if (THUMB_HOST_REGEX.containsMatchIn(parsed.host)) return true
        val path = parsed.encodedPath
        if (NON_PAGE_PATH_REGEX.containsMatchIn(path)) return true
        val file = path.substringAfterLast('/')
        return THUMB_SUFFIX_REGEX.containsMatchIn(file)
    }

    /**
     * Builds the 5-slot strip centered on the current page: `[prev2, prev1, current, next1, next2]`.
     * Background preloading continues to translate up to [MAX_PRELOAD_URLS] (5) pages ahead.
     */
    fun buildCenteredStripSlots(
        prevDoneCount: Int,
        currentReady: Boolean,
        currentProgress: Float,
        upcomingReadyCount: Int,
        upcomingActiveProgress: Float,
        upcomingActiveIndex: Int = upcomingReadyCount
    ): List<InlineStripSlot> {
        val uCount = upcomingReadyCount.coerceAtLeast(0)
        val n1Ready = uCount >= 1
        val n2Ready = uCount >= 2
        val upP = clampProgress(upcomingActiveProgress)
        return buildCenteredStripSlotsExact(
            prevDoneCount = prevDoneCount,
            currentReady = currentReady,
            currentProgress = currentProgress,
            next1Ready = n1Ready,
            next1Progress = if (n1Ready) 1f else if (upcomingActiveIndex == 0) upP else 0f,
            next2Ready = n2Ready,
            next2Progress = if (n2Ready) 1f else if (upcomingActiveIndex == 1) upP else 0f
        )
    }

    /**
     * Exact slot builder ensuring `next1` (`slot[3]`) is NEVER lit just because `next2` (`slot[4]`)
     * finished out of order.
     */
    fun buildCenteredStripSlotsExact(
        prevDoneCount: Int,
        currentReady: Boolean,
        currentProgress: Float,
        next1Ready: Boolean,
        next1Progress: Float,
        next2Ready: Boolean,
        next2Progress: Float
    ): List<InlineStripSlot> {
        val pCount = prevDoneCount.coerceAtLeast(0)
        val curP = if (currentReady) 1f else clampProgress(currentProgress)
        val n1P = if (next1Ready) 1f else clampProgress(next1Progress)
        val n2P = if (next2Ready) 1f else clampProgress(next2Progress)

        return listOf(
            InlineStripSlot(filled = pCount >= 2, progress = if (pCount >= 2) 1f else 0f, isCurrent = false),
            InlineStripSlot(filled = pCount >= 1, progress = if (pCount >= 1) 1f else 0f, isCurrent = false),
            InlineStripSlot(filled = currentReady, progress = curP, isCurrent = true),
            InlineStripSlot(filled = next1Ready, progress = n1P, isCurrent = false),
            InlineStripSlot(filled = next2Ready, progress = n2P, isCurrent = false)
        )
    }

    /**
     * Resolves the ordered upcoming URLs for the right 2 strip slots (`next1`, `next2`).
     * Prefers [desiredPreloadUrls] (e.g. nhentai sequential metadata queue), then fills any
     * remaining slots from [domUpcomingUrls] (for multi-DOM readers like hitomi.la that mount
     * upcoming pages directly as `<img>` tags in the DOM).
     */
    fun resolveUpcomingStripUrls(
        desiredPreloadUrls: List<String>,
        domUpcomingUrls: List<String>,
        currentCanonKey: String?,
        previousCanonKeys: Set<String> = emptySet(),
        maxCount: Int = 2
    ): List<String> {
        if (maxCount <= 0) return emptyList()
        val out = ArrayList<String>(maxCount)
        val seen = HashSet<String>(maxCount * 2)
        for (u in desiredPreloadUrls) {
            if (out.size >= maxCount) return out
            val norm = normalizeOriginalImageUrl(u) ?: continue
            val canon = canonicalPageKey(norm) ?: norm
            if (currentCanonKey != null && canon == currentCanonKey) continue
            if (seen.add(canon)) out.add(u)
        }
        for (u in domUpcomingUrls) {
            if (out.size >= maxCount) return out
            val norm = normalizeOriginalImageUrl(u) ?: continue
            val canon = canonicalPageKey(norm) ?: norm
            if (currentCanonKey != null && canon == currentCanonKey) continue
            if (canon in previousCanonKeys) continue
            if (seen.add(canon)) out.add(u)
        }
        return out
    }

    /**
     * Merges verified sequential page metadata (`metaNextUrls`) with Resource-Timing URLs
     * (`resourcePreloads`). When `metaNextUrls` provides exact page order (`N+1, N+2, ...`),
     * that order is strictly preserved while substituting any matching Resource-Timing mirror URL
     * (by [canonicalPageKey]) so preload never jumps ahead to `N+4` and leaves `N+1` untranslated.
     */
    fun mergeUpcomingPageUrls(
        resourcePreloads: List<String>,
        metaNextUrls: List<String>,
        referencePageUrls: List<String>,
        maxResults: Int = MAX_PRELOAD_URLS
    ): List<String> {
        if (maxResults <= 0) return emptyList()
        val refKeys = referencePageUrls.mapNotNull { canonicalPageKey(it) }.toHashSet()
        val refShapes = referencePageUrls.mapNotNull { raw ->
            val p = normalizeOriginalImageUrl(raw)?.toHttpUrlOrNull() ?: return@mapNotNull null
            val path = p.encodedPath
            val slash = path.lastIndexOf('/')
            if (slash < 0 || NON_PAGE_PATH_REGEX.containsMatchIn(path)) return@mapNotNull null
            val file = path.substring(slash + 1)
            if (file.isEmpty() || THUMB_SUFFIX_REGEX.containsMatchIn(file)) return@mapNotNull null
            hostShape(p.host) to path.substring(0, slash + 1)
        }.toSet()

        fun isValidSibling(raw: String): String? {
            val norm = normalizeOriginalImageUrl(raw) ?: return null
            if (isThumbnailUrl(norm)) return null
            val p = norm.toHttpUrlOrNull() ?: return null
            val path = p.encodedPath
            val slash = path.lastIndexOf('/')
            if (slash < 0) return null
            val file = path.substring(slash + 1)
            if (!IMAGE_EXT_REGEX.containsMatchIn(file)) return null
            if (refShapes.isNotEmpty() && (hostShape(p.host) to path.substring(0, slash + 1)) !in refShapes) return null
            return norm
        }

        // Index exact Resource-Timing mirror URLs by canonical key so we preserve the browser's shard
        val resourceByCanon = LinkedHashMap<String, String>()
        for (u in resourcePreloads) {
            val norm = isValidSibling(u) ?: continue
            val key = canonicalPageKey(norm) ?: continue
            if (key !in refKeys && key !in resourceByCanon) {
                resourceByCanon[key] = norm
            }
        }

        val result = ArrayList<String>(maxResults)
        val seenKeys = HashSet<String>(maxResults * 2)

        // 1. Prefer verified sequential order from metaNextUrls (substituting exact Resource-Timing shard)
        for (u in metaNextUrls) {
            if (result.size >= maxResults) break
            val norm = isValidSibling(u) ?: continue
            val key = canonicalPageKey(norm) ?: continue
            if (key in refKeys || !seenKeys.add(key)) continue
            result.add(resourceByCanon[key] ?: norm)
        }
        // 2. Fill remaining slots with any additional Resource-Timing sibling URLs (e.g. MangaDex SPAs)
        for ((key, norm) in resourceByCanon) {
            if (result.size >= maxResults) break
            if (!seenKeys.add(key)) continue
            result.add(norm)
        }
        return result
    }

    /**
     * Filters Resource Timing URLs (e.g. pages preloaded via `new Image()` or `<link rel="preload">`
     * that are NOT mounted in the DOM) using a **rolling sliding window** anchored after the active
     * DOM page URL so SPA readers (like nhentai) always pre-translate the *next* [maxResults] pages
     * instead of getting stuck on the first old pages in the Resource Timing buffer.
     *
     * Rejects thumbnails (`t1.nhentai.net`, `1t.jpg`, `thumb.jpg`), covers, icons, ads, non-HTTP
     * URLs, already-mounted DOM URLs, and `/__mt_translated__/` virtual URLs.
     */
    fun filterPreloadedPageUrls(
        rawResourceUrls: List<String>,
        referencePageUrls: List<String>,
        excludedUrls: Set<String> = emptySet(),
        maxResults: Int = MAX_PRELOAD_URLS
    ): List<String> {
        if (rawResourceUrls.isEmpty() || referencePageUrls.isEmpty() || maxResults <= 0) return emptyList()

        data class UrlShape(val hostShape: String, val dirPath: String, val hasThumbSuffix: Boolean)
        fun shapeOf(raw: String): UrlShape? {
            if (raw.contains(VIRTUAL_PATH_PREFIX)) return null
            val parsed = raw.toHttpUrlOrNull() ?: return null
            val scheme = parsed.scheme.lowercase()
            if (scheme != "http" && scheme != "https") return null
            val path = parsed.encodedPath
            if (path.isBlank() || NON_PAGE_PATH_REGEX.containsMatchIn(path)) return null
            val lastSlash = path.lastIndexOf('/')
            if (lastSlash < 0) return null
            val dir = path.substring(0, lastSlash + 1)
            val file = path.substring(lastSlash + 1)
            if (file.isEmpty()) return null
            return UrlShape(
                hostShape = hostShape(parsed.host),
                dirPath = dir,
                hasThumbSuffix = THUMB_SUFFIX_REGEX.containsMatchIn(file)
            )
        }

        val normRefs = referencePageUrls.mapNotNull { normalizeOriginalImageUrl(it) }
        val normResources = rawResourceUrls.mapNotNull { normalizeOriginalImageUrl(it) }
        val normExcluded = excludedUrls.mapNotNull { normalizeOriginalImageUrl(it) }
        if (normResources.isEmpty() || normRefs.isEmpty()) return emptyList()

        val refShapes = normRefs.mapNotNull { url ->
            val s = shapeOf(url) ?: return@mapNotNull null
            if (s.hasThumbSuffix) return@mapNotNull null
            s.hostShape to s.dirPath
        }.toSet()
        if (refShapes.isEmpty()) return emptyList()

        // Preserve first-seen chronological order so page N stays anchored before preloaded N+1..N+5
        val orderedUnique = ArrayList<String>(normResources.size)
        val seen = HashSet<String>(normResources.size)
        for (raw in normResources) {
            if (seen.add(raw)) orderedUnique.add(raw)
        }

        val refSet = normRefs.toHashSet()
        val excludedSet = HashSet<String>(refSet.size + normExcluded.size).apply {
            addAll(refSet)
            addAll(normExcluded)
        }

        fun isValidSibling(raw: String): Boolean {
            if (raw in excludedSet) return false
            val parsed = raw.toHttpUrlOrNull() ?: return false
            val fileName = parsed.encodedPath.substringAfterLast('/')
            if (!IMAGE_EXT_REGEX.containsMatchIn(fileName)) return false
            val shape = shapeOf(raw) ?: return false
            if (shape.hasThumbSuffix) return false
            return (shape.hostShape to shape.dirPath) in refShapes
        }

        // Anchor sliding window after the active DOM page when present in Resource Timing
        var anchorIdx = -1
        for (i in orderedUnique.indices) {
            if (orderedUnique[i] in refSet) anchorIdx = i
        }

        if (anchorIdx >= 0) {
            val afterAnchor = ArrayList<String>(maxResults)
            for (i in (anchorIdx + 1) until orderedUnique.size) {
                val u = orderedUnique[i]
                if (isValidSibling(u)) {
                    afterAnchor.add(u)
                    if (afterAnchor.size >= maxResults) break
                }
            }
            return afterAnchor
        }

        // Fallback when active page isn't in Resource Timing (e.g. direct load before buffer init):
        // take the most recently fetched sibling pages, never the stale oldest ones.
        val recent = ArrayDeque<String>(maxResults)
        for (u in orderedUnique) {
            if (isValidSibling(u)) {
                if (recent.size >= maxResults) recent.removeFirst()
                recent.addLast(u)
            }
        }
        return recent.toList()
    }

    enum class PreloadRetargetAction {
        NONE,
        KEEP_RUNNING,
        CANCEL_AND_RESTART,
        CANCEL_ONLY,
        START_NEW
    }

    /** Picks the first URL in the dynamic [desiredPreloadUrls] sliding window not yet done, failed, or in flight. */
    fun nextPreloadCandidate(
        desiredPreloadUrls: List<String>,
        doneUrls: Set<String>,
        failedUrls: Set<String>,
        inFlightUrls: Set<String>
    ): String? = desiredPreloadUrls.firstOrNull {
        it !in doneUrls && it !in failedUrls && it !in inFlightUrls
    }

    /**
     * Decides how an active or idle preload worker should react when [desiredPreloadUrls] is
     * refreshed by a DOM/Resource-Timing scan (e.g. after an SPA page flip or toggle change).
     */
    fun evaluatePreloadRetarget(
        autoPretranslateEnabled: Boolean,
        preloadJobActive: Boolean,
        activePreloadUrl: String?,
        desiredPreloadUrls: List<String>,
        doneUrls: Set<String>,
        failedUrls: Set<String>,
        inFlightUrls: Set<String>,
        allowOverlapWithInFlight: Boolean = false
    ): PreloadRetargetAction {
        if (!autoPretranslateEnabled) {
            return if (preloadJobActive) PreloadRetargetAction.CANCEL_ONLY else PreloadRetargetAction.NONE
        }
        val hasPending = nextPreloadCandidate(desiredPreloadUrls, doneUrls, failedUrls, inFlightUrls) != null
        val canStartWithInFlight = allowOverlapWithInFlight || inFlightUrls.isEmpty()
        if (preloadJobActive) {
            if (activePreloadUrl != null && activePreloadUrl !in desiredPreloadUrls) {
                return if (hasPending && canStartWithInFlight) {
                    PreloadRetargetAction.CANCEL_AND_RESTART
                } else {
                    PreloadRetargetAction.CANCEL_ONLY
                }
            }
            return PreloadRetargetAction.KEEP_RUNNING
        }
        return if (hasPending && canStartWithInFlight) PreloadRetargetAction.START_NEW else PreloadRetargetAction.NONE
    }

    /**
     * Derives a valid 64-char hex virtual key for an intermediate streaming frame so Chromium
     * always loads the updated frame without colliding with disk cache or weakening URL validation.
     */
    fun buildStreamFrameKey(cacheKey: String, seq: Int): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest("$cacheKey:stream:$seq".toByteArray(Charsets.UTF_8))
        val out = CharArray(64)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }

    fun originHostOf(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val parsed = url.toHttpUrlOrNull() ?: return null
        val scheme = parsed.scheme.lowercase()
        if (scheme != "http" && scheme != "https") return null
        return parsed.host.lowercase().takeIf { it.isNotBlank() }
    }

    /** Normalized `scheme://host:port` origin key (handles default ports, IDN, and IPv6). */
    fun originKeyOf(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val parsed = url.toHttpUrlOrNull() ?: return null
        val scheme = parsed.scheme.lowercase()
        if (scheme != "http" && scheme != "https") return null
        val host = parsed.host.lowercase().takeIf { it.isNotBlank() } ?: return null
        return "$scheme://$host:${parsed.port}"
    }

    /**
     * Builds a same-origin virtual URL matching `img-src 'self'` CSP policies so WebView loads
     * the cached translated JPEG directly from disk via `shouldInterceptRequest` without base64
     * JS heap bloat or leaking traffic to remote servers.
     * Uses OkHttp [toHttpUrlOrNull] so Unicode/non-ASCII page URLs never throw `URISyntaxException`.
     */
    fun buildVirtualUrl(pageUrl: String, cacheKey: String): String? {
        if (!isValidCacheKey(cacheKey)) return null
        val parsed = pageUrl.toHttpUrlOrNull() ?: return null
        val scheme = parsed.scheme.lowercase()
        if (scheme != "http" && scheme != "https") return null
        if (parsed.host.isBlank()) return null
        return parsed.newBuilder()
            .encodedPath("$VIRTUAL_PATH_PREFIX$cacheKey.jpg")
            .query(null)
            .fragment(null)
            .build()
            .toString()
    }

    /**
     * Strictly parses a virtual translated-image URL back into its 64-char hex SHA-256 cache key.
     * Rejects query strings, fragments, path traversal, extra path segments, encoded tricks, and non-hex keys.
     */
    fun extractCacheKeyFromVirtualUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        if (url.contains('?') || url.contains('#') || url.contains('\\')) return null
        val parsed = url.toHttpUrlOrNull() ?: return null
        val scheme = parsed.scheme.lowercase()
        if (scheme != "http" && scheme != "https") return null
        if (parsed.encodedQuery != null || parsed.encodedFragment != null) return null
        val afterScheme = url.substringAfter("://", "")
        val rawPath = "/" + afterScheme.substringAfter('/', "")
        if (rawPath != parsed.encodedPath) return null
        val path = parsed.encodedPath
        if (!path.startsWith(VIRTUAL_PATH_PREFIX) || !path.endsWith(".jpg")) return null
        val key = path.removePrefix(VIRTUAL_PATH_PREFIX).removeSuffix(".jpg")
        return if (isValidCacheKey(key)) key else null
    }

    /** Filters, validates, and sorts candidate DOM images from [SCAN_IMAGES_JS]. */
    fun parseCandidatesJson(rawJson: String): Triple<Int, Int, List<InlineCandidate>> {
        val scan = parseScanResultJson(rawJson)
        return Triple(scan.doneCount, scan.totalCount, scan.candidates)
    }

    /** Full scan result including DOM reference URLs and filtered preloaded background page URLs. */
    fun parseScanResultJson(rawJson: String): InlineScanResult {
        if (rawJson.isBlank()) return InlineScanResult(0, 0, emptyList())
        val obj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return InlineScanResult(0, 0, emptyList())
        val doneCount = obj.optInt("doneCount", 0).coerceAtLeast(0)
        val totalCount = obj.optInt("totalCount", 0).coerceAtLeast(doneCount)
        val vpH = obj.optDouble("viewportH", 800.0).coerceAtLeast(1.0)
        val arr = obj.optJSONArray("candidates") ?: JSONArray()

        val candidates = ArrayList<InlineCandidate>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val mtId = item.optString("mtId", "").trim()
            val url = item.optString("url", "").trim()
            val dataUrl = item.optString("dataUrl", "").trim().takeIf { it.startsWith("data:image/") }
            val w = item.optInt("width", 0)
            val h = item.optInt("height", 0)
            val top = item.optDouble("top", 0.0)
            val bottom = item.optDouble("bottom", 0.0)

            if (mtId.isEmpty() || url.isEmpty()) continue
            if (url.contains(VIRTUAL_PATH_PREFIX)) continue
            if (isThumbnailUrl(url)) continue
            if (w < MIN_WIDTH_PX || h < MIN_DIM_PX) continue
            if (h > 0 && (w.toDouble() / h.toDouble()) > MAX_BANNER_ASPECT) continue
            if (url.endsWith(".svg", ignoreCase = true) || url.endsWith(".gif", ignoreCase = true)) {
                if (w < 400) continue
            }
            val isHttp = url.startsWith("http://", true) || url.startsWith("https://", true)
            val isBlob = url.startsWith("blob:", true)
            if (!isHttp && !isBlob && dataUrl == null) {
                continue
            }

            candidates.add(
                InlineCandidate(
                    mtId = mtId,
                    url = url,
                    dataUrl = dataUrl,
                    width = w,
                    height = h,
                    rectTop = top,
                    rectBottom = bottom,
                    viewportHeight = vpH
                )
            )
        }
        val sortedCandidates = sortByViewportPriority(candidates)

        val refArr = obj.optJSONArray("domRefUrls")
        val domRefUrls = ArrayList<String>((refArr?.length() ?: 0) + sortedCandidates.size)
        if (refArr != null) {
            for (i in 0 until refArr.length()) {
                val u = normalizeOriginalImageUrl(refArr.optString(i, ""))
                if (u != null) domRefUrls.add(u)
            }
        }
        for (c in sortedCandidates) {
            val u = normalizeOriginalImageUrl(c.url)
            if (u != null) domRefUrls.add(u)
        }

        val resArr = obj.optJSONArray("resourceUrls")
        val rawResourceUrls = if (resArr != null) {
            ArrayList<String>(resArr.length()).apply {
                for (i in 0 until resArr.length()) {
                    val u = normalizeOriginalImageUrl(resArr.optString(i, ""))
                    if (u != null) add(u)
                }
            }
        } else emptyList()

        val resourcePreloads = filterPreloadedPageUrls(rawResourceUrls, domRefUrls)

        val metaArr = obj.optJSONArray("metaNextUrls")
        val rawMetaUrls = if (metaArr != null) {
            ArrayList<String>(metaArr.length()).apply {
                for (i in 0 until metaArr.length()) {
                    val u = normalizeOriginalImageUrl(metaArr.optString(i, ""))
                    if (u != null) add(u)
                }
            }
        } else emptyList()

        val preloaded = mergeUpcomingPageUrls(resourcePreloads, rawMetaUrls, domRefUrls, MAX_PRELOAD_URLS)
        val domUpArr = obj.optJSONArray("domUpcomingUrls")
        val domUpcomingUrls = if (domUpArr != null) {
            ArrayList<String>(domUpArr.length()).apply {
                for (i in 0 until domUpArr.length()) {
                    val u = normalizeOriginalImageUrl(domUpArr.optString(i, ""))
                    if (u != null) add(u)
                }
            }
        } else emptyList()
        val domActiveUrl = normalizeOriginalImageUrl(obj.optString("domActiveUrl", ""))
        val alignInfo = obj.optString("alignInfo", "").trim()
        return InlineScanResult(
            doneCount = doneCount,
            totalCount = totalCount,
            candidates = sortedCandidates,
            domReferenceUrls = domRefUrls.distinct(),
            preloadedUrls = preloaded,
            domUpcomingUrls = domUpcomingUrls.distinct(),
            domActiveUrl = domActiveUrl,
            alignInfo = alignInfo
        )
    }

    /**
     * Prioritizes visible images first (top-to-bottom), then upcoming images below the viewport
     * (nearest first), then images already scrolled past above the viewport (nearest first).
     */
    fun sortByViewportPriority(candidates: List<InlineCandidate>): List<InlineCandidate> {
        return candidates.sortedWith(compareBy(
            { c ->
                when {
                    c.rectBottom >= 0.0 && c.rectTop <= c.viewportHeight -> 0 // visible now
                    c.rectTop > c.viewportHeight -> 1 // below fold (upcoming)
                    else -> 2 // above fold
                }
            },
            { c ->
                when {
                    c.rectBottom >= 0.0 && c.rectTop <= c.viewportHeight -> c.rectTop
                    c.rectTop > c.viewportHeight -> c.rectTop - c.viewportHeight
                    else -> abs(c.rectBottom)
                }
            }
        ))
    }

    val SCAN_IMAGES_JS: String = """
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
                try {
                    var abs = new URL(u, window.location.href).href;
                    var hashIdx = abs.indexOf('#');
                    return hashIdx >= 0 ? abs.slice(0, hashIdx) : abs;
                } catch (e) {
                    var h = u.indexOf('#');
                    return h >= 0 ? u.slice(0, h) : u;
                }
            }
            window.__mtNextImgId = window.__mtNextImgId || 1;
            var vpH = window.innerHeight || document.documentElement.clientHeight || 800;
            var doneCount = 0;
            var totalCount = 0;
            var candidates = [];
            var domRefUrls = [];
            var domPages = [];
            var thumbLikeCount = 0;
            var imgs = document.querySelectorAll('img');
            function recordDomPage(u, rect, nodeEl) {
                if (!u || !/^https?:\/\//i.test(u)) return;
                var ov = 0;
                var vis = false;
                try {
                    if (rect && rect.width > 50 && rect.height > 50 && rect.bottom > 40 && rect.top < vpH - 40) {
                        var cs = window.getComputedStyle(nodeEl);
                        if (!cs || (cs.display !== 'none' && cs.visibility !== 'hidden' && cs.opacity !== '0')) {
                            ov = Math.max(0, Math.min(rect.bottom, vpH) - Math.max(rect.top, 0));
                            vis = ov > 0;
                        }
                    }
                } catch (eV) {}
                domPages.push({ u: u, vis: vis, ov: ov });
            }
            for (var i = 0; i < imgs.length; i++) {
                var el = imgs[i];
                var r = el.getBoundingClientRect();
                var w = Math.max(el.naturalWidth || 0, Math.round(r.width || 0));
                var h = Math.max(el.naturalHeight || 0, Math.round(r.height || 0));
                if (w < $MIN_WIDTH_PX || h < $MIN_DIM_PX) {
                    if (w >= 60 && h >= 60) thumbLikeCount++;
                    continue;
                }
                if (h > 0 && (w / h) > $MAX_BANNER_ASPECT) continue;
                var cls = (el.className || '') + ' ' + (el.id || '') + ' ' + (el.alt || '');
                if (/avatar|emoji|favicon|sprite|logo|banner[-_]?ad|adsense/i.test(cls) && w < 500) continue;

                var state = el.getAttribute('data-mt-state') || 'idle';
                var attrSrc = el.getAttribute('src') || '';
                var curSrc = el.currentSrc || attrSrc;
                var virtualUrl = el.getAttribute('data-mt-virtual-url') || '';
                var targetOrig = resolveUrl(el.getAttribute('data-mt-target-url') || el.getAttribute('data-mt-orig-src') || '');
                if (targetOrig && /^https?:\/\//i.test(targetOrig)) domRefUrls.push(targetOrig);
                if (state === 'done' && virtualUrl && (curSrc.indexOf('$VIRTUAL_PATH_PREFIX') !== -1 || attrSrc.indexOf('$VIRTUAL_PATH_PREFIX') !== -1)) {
                    doneCount++;
                    totalCount++;
                    recordDomPage(targetOrig, r, el);
                    continue;
                }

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
                if (!resolved || resolved.indexOf('$VIRTUAL_PATH_PREFIX') !== -1) continue;
                // Skip gallery/cover thumbnails (e.g. t3.nhentai.net/.../1t.jpg) so listing pages never waste AI calls
                if (/^https?:\/\/t\d*\./i.test(resolved) || /\/(thumb|thumbs|cover|covers)\//i.test(resolved) || /\/\d+t\.(jpg|jpeg|png|webp|avif)(\?|$)/i.test(resolved)) {
                    thumbLikeCount++;
                    continue;
                }
                if (/^https?:\/\//i.test(resolved)) domRefUrls.push(resolved);

                var prevTarget = el.getAttribute('data-mt-target-url') || '';
                if (prevTarget === resolved && (state === 'queued' || state === 'error')) {
                    totalCount++;
                    recordDomPage(resolved, r, el);
                    continue;
                }

                // Skip tiny inline placeholder stubs unless a real HTTP lazy-load URL is declared
                var isHttp = /^https?:\/\//i.test(resolved);
                if (!isHttp && (el.naturalWidth < $MIN_WIDTH_PX || el.naturalHeight < $MIN_DIM_PX)) {
                    continue;
                }

                var mtId = el.getAttribute('data-mt-id');
                if (!mtId) {
                    mtId = 'mt_' + (window.__mtNextImgId++);
                    el.setAttribute('data-mt-id', mtId);
                }
                totalCount++;
                recordDomPage(resolved, r, el);
                candidates.push({
                    mtId: mtId,
                    url: resolved,
                    dataUrl: resolved.indexOf('data:image/') === 0 ? resolved : '',
                    width: w,
                    height: h,
                    top: r.top || 0,
                    bottom: r.bottom || 0
                });
            }
            // Pick the active on-screen DOM page and collect upcoming DOM sibling pages (for multi-DOM readers like hitomi.la)
            var domActiveUrl = '';
            var domUpcomingUrls = [];
            if (domPages.length > 0) {
                var activeIdx = 0;
                var bestOv = -1;
                for (var di = 0; di < domPages.length; di++) {
                    if (domPages[di].vis && domPages[di].ov > bestOv) {
                        bestOv = domPages[di].ov;
                        activeIdx = di;
                    }
                }
                domActiveUrl = domPages[activeIdx].u;
                for (var dj = activeIdx + 1; dj < domPages.length; dj++) {
                    if (domPages[dj].u && domPages[dj].u !== domActiveUrl) {
                        domUpcomingUrls.push(domPages[dj].u);
                    }
                }
                if (domUpcomingUrls.length === 0 && domPages.length > 1) {
                    for (var dk = 0; dk < activeIdx; dk++) {
                        if (domPages[dk].u && domPages[dk].u !== domActiveUrl) {
                            domUpcomingUrls.push(domPages[dk].u);
                        }
                    }
                }
            }
            var resourceUrls = [];
            try {
                if (window.performance) {
                    if (window.performance.setResourceTimingBufferSize) {
                        window.performance.setResourceTimingBufferSize(2000);
                    }
                    if (window.performance.getEntriesByType) {
                        var entries = window.performance.getEntriesByType('resource');
                        for (var e = 0; e < entries.length; e++) {
                            var en = entries[e];
                            if (!en || !en.name || en.responseEnd <= 0) continue;
                            var it = en.initiatorType || '';
                            if (it !== 'img' && it !== 'link' && it !== 'fetch' && it !== 'xmlhttprequest' && it !== 'other') continue;
                            var resUrl = resolveUrl(en.name);
                            if (!/^https?:\/\//i.test(resUrl)) continue;
                            if (resUrl.indexOf('$VIRTUAL_PATH_PREFIX') !== -1) continue;
                            resourceUrls.push(resUrl);
                        }
                    }
                }
            } catch (err) {}
            // Proactive upcoming-page discovery from read-only DOM/page metadata so rolling
            // preload can fill all 5 upcoming slots immediately from page 1 even when a site
            // only prefetches 1 image ahead into Resource Timing.
            var metaNextUrls = [];
            try {
                var linkNodes = document.querySelectorAll('link[rel="preload"], link[rel="prefetch"]');
                for (var li = 0; li < linkNodes.length; li++) {
                    var ln = linkNodes[li];
                    var asAttr = (ln.getAttribute('as') || '').toLowerCase();
                    var lHref = resolveUrl(ln.getAttribute('href') || '');
                    if (!lHref || !/^https?:\/\//i.test(lHref) || lHref.indexOf('$VIRTUAL_PATH_PREFIX') !== -1) continue;
                    if (asAttr === 'image' || /\.(jpg|jpeg|png|webp|avif)(\?|$)/i.test(lHref)) {
                        metaNextUrls.push(lHref);
                    }
                }
                if (totalCount === 1 && domRefUrls.length >= 1) {
                    var activeRef = domRefUrls[domRefUrls.length - 1];
                    var seqM = /^(https?:\/\/[^/]+\/.*\/)(\d+)\.(jpg|jpeg|png|webp|avif)(\?.*)?$/i.exec(activeRef);
                    if (seqM) {
                        var basePrefix = seqM[1];
                        var curNum = parseInt(seqM[2], 10);
                        var extMap = { j: 'jpg', p: 'png', w: 'webp', g: 'gif', a: 'avif' };
                        var gObj = window._gallery || window.__gallery || null;
                        if (typeof gObj === 'string') {
                            try { gObj = JSON.parse(gObj); } catch (eG) { gObj = null; }
                        }
                        if (!gObj) {
                            var scripts = document.querySelectorAll('script');
                            for (var sc = 0; sc < scripts.length; sc++) {
                                var txt = scripts[sc].textContent || '';
                                if (!txt || txt.length > 524288) continue;
                                if (txt.indexOf('"pages"') === -1 && txt.indexOf('\\"pages\\"') === -1) continue;
                                var jm = /JSON\.parse\(\s*("(?:\\.|[^"\\])*")\s*\)/.exec(txt);
                                if (jm) {
                                    try {
                                        var unesc = JSON.parse(jm[1]);
                                        var parsedG = JSON.parse(unesc);
                                        if (parsedG && parsedG.images && parsedG.images.pages) {
                                            gObj = parsedG;
                                            break;
                                        }
                                    } catch (eJ) {}
                                }
                                var dm = /"media_id"\s*:\s*"?(\d+)"?/.exec(txt);
                                if (dm && basePrefix.indexOf('/' + dm[1] + '/') !== -1) {
                                    var pm = /"pages"\s*:\s*(\[\s*\{[\s\S]{0,65536}?\}\s*\])/.exec(txt);
                                    if (pm) {
                                        try {
                                            var pArr = JSON.parse(pm[1]);
                                            gObj = { media_id: dm[1], images: { pages: pArr } };
                                            break;
                                        } catch (eP) {}
                                    }
                                }
                            }
                        }
                        if (gObj && gObj.images && Array.isArray(gObj.images.pages)) {
                            var gMid = gObj.media_id ? String(gObj.media_id) : '';
                            if (!gMid || basePrefix.indexOf('/' + gMid + '/') !== -1) {
                                var pagesArr = gObj.images.pages;
                                var endNum = Math.min(pagesArr.length, curNum + $MAX_PRELOAD_URLS);
                                for (var pn = curNum + 1; pn <= endNum; pn++) {
                                    var pInfo = pagesArr[pn - 1];
                                    var ext = pInfo && pInfo.t ? (extMap[pInfo.t] || '') : '';
                                    if (ext) {
                                        metaNextUrls.push(basePrefix + pn + '.' + ext);
                                    }
                                }
                            }
                        }
                        // Also check any DOM data-src/href sibling image URLs with higher page number
                        if (metaNextUrls.length < $MAX_PRELOAD_URLS) {
                            var dirMatch = /^https?:\/\/[^/]+(\/.*\/)/.exec(basePrefix);
                            var targetDir = dirMatch ? dirMatch[1] : '';
                            var baseHostShape = basePrefix.replace(/^https?:\/\//i, '').split('/')[0].toLowerCase().replace(/\d+/g, '#');
                            var sibImgs = document.querySelectorAll('img[data-src], img[src]');
                            var foundSibs = [];
                            for (var bi = 0; bi < sibImgs.length; bi++) {
                                var rawS = sibImgs[bi].getAttribute('data-src') || sibImgs[bi].getAttribute('src') || '';
                                var absS = resolveUrl(rawS);
                                var sm = /^(https?:\/\/([^/]+)(\/.*\/))(\d+)\.(jpg|jpeg|png|webp|avif)(\?.*)?$/i.exec(absS);
                                if (!sm) continue;
                                var sHostShape = sm[2].toLowerCase().replace(/\d+/g, '#');
                                var sNum = parseInt(sm[4], 10);
                                if (sHostShape === baseHostShape && sm[3] === targetDir && sNum > curNum) {
                                    foundSibs.push({ n: sNum, u: absS });
                                }
                            }
                            foundSibs.sort(function(a, b) { return a.n - b.n; });
                            for (var fi = 0; fi < foundSibs.length && metaNextUrls.length < $MAX_PRELOAD_URLS * 2; fi++) {
                                metaNextUrls.push(foundSibs[fi].u);
                            }
                        }
                    }
                }
            } catch (eMeta) {}
            // On single-page readers (e.g. nhentai), push the image flush beneath the URL bar by:
            //  1) Undoing vertical centering on tall ancestors (flex col/row, grid, margin-top/padding-top).
            //  2) Scrolling the true scroll container so the image starts right at top=0 (once per page URL).
            var alignInfo = '';
            if (totalCount === 1 && thumbLikeCount < 4 && domRefUrls.length >= 1) {
                try {
                    var singleImg = null;
                    for (var si = 0; si < imgs.length; si++) {
                        var sr = imgs[si].getBoundingClientRect();
                        var sw = Math.max(imgs[si].naturalWidth || 0, Math.round(sr.width || 0));
                        var sh = Math.max(imgs[si].naturalHeight || 0, Math.round(sr.height || 0));
                        if (sw >= $MIN_WIDTH_PX && sh >= $MIN_DIM_PX && (sh === 0 || (sw / sh) <= $MAX_BANNER_ASPECT)) {
                            singleImg = imgs[si];
                            break;
                        }
                    }
                    if (singleImg) {
                        var pageKey = singleImg.getAttribute('data-mt-target-url')
                            || singleImg.getAttribute('data-mt-orig-src')
                            || domRefUrls[0]
                            || '';
                        var beforeTop = Math.round(singleImg.getBoundingClientRect().top);
                        var fixes = 0;
                        function saveAndSet(el, prop, val) {
                            var attr = 'data-mt-o-' + prop;
                            if (!el.hasAttribute(attr)) {
                                el.setAttribute(attr, el.style.getPropertyValue(prop) || '__empty__');
                            }
                            el.style.setProperty(prop, val, 'important');
                            fixes++;
                        }
                        var node = singleImg.parentElement;
                        for (var d = 0; d < 10 && node && node !== document.documentElement; d++) {
                            var cs = window.getComputedStyle(node);
                            var nr = node.getBoundingClientRect();
                            if (cs) {
                                var disp = cs.display || '';
                                var isTall = nr.height >= vpH * 0.65 || node === document.body;
                                if (isTall && disp.indexOf('flex') !== -1) {
                                    if (cs.flexDirection === 'column' && (cs.justifyContent === 'center' || cs.justifyContent === 'space-around' || cs.justifyContent === 'space-evenly')) {
                                        saveAndSet(node, 'justify-content', 'flex-start');
                                    }
                                    if (cs.flexDirection !== 'column' && cs.alignItems === 'center') {
                                        saveAndSet(node, 'align-items', 'flex-start');
                                    }
                                }
                                if (isTall && disp.indexOf('grid') !== -1) {
                                    if (cs.alignContent === 'center' || cs.alignContent === 'space-evenly') {
                                        saveAndSet(node, 'align-content', 'start');
                                    }
                                    if (cs.alignItems === 'center') {
                                        saveAndSet(node, 'align-items', 'start');
                                    }
                                }
                                var pt = parseFloat(cs.paddingTop) || 0;
                                if (isTall && pt > 40) {
                                    saveAndSet(node, 'padding-top', '0px');
                                }
                                var mt = parseFloat(cs.marginTop) || 0;
                                if (mt > 40) {
                                    saveAndSet(node, 'margin-top', '0px');
                                }
                            }
                            node = node.parentElement;
                        }
                        var midTop = Math.round(singleImg.getBoundingClientRect().top);
                        var scrolledBy = 0;
                        var maxSafeJump = Math.round(vpH * 0.65);
                        if (singleImg.getAttribute('data-mt-top-aligned') !== pageKey && midTop > 24 && midTop <= maxSafeJump) {
                            singleImg.setAttribute('data-mt-top-aligned', pageKey);
                            // Find the actual scrollable ancestor (fallback to document.scrollingElement)
                            var scroller = null;
                            var p = singleImg.parentElement;
                            while (p && p !== document.documentElement) {
                                var pcs = window.getComputedStyle(p);
                                var oy = pcs ? pcs.overflowY : '';
                                if ((oy === 'auto' || oy === 'scroll') && p.scrollHeight > p.clientHeight + 16) {
                                    scroller = p;
                                    break;
                                }
                                p = p.parentElement;
                            }
                            if (!scroller) scroller = document.scrollingElement || document.documentElement;
                            if (scroller) {
                                var prevScroll = scroller.scrollTop || 0;
                                if (prevScroll <= Math.round(vpH * 0.35)) {
                                    var maxScroll = Math.max(0, scroller.scrollHeight - (scroller === document.scrollingElement ? vpH : scroller.clientHeight));
                                    var want = Math.min(maxScroll, Math.max(0, Math.round(prevScroll + midTop)));
                                    if (want > prevScroll + 4 && (want - prevScroll) <= maxSafeJump) {
                                        scroller.scrollTop = want;
                                        if (scroller === document.scrollingElement || scroller === document.documentElement) {
                                            window.scrollTo(0, want);
                                        }
                                        scrolledBy = want - prevScroll;
                                    }
                                }
                            }
                        }
                        var afterTop = Math.round(singleImg.getBoundingClientRect().top);
                        if (fixes > 0 || scrolledBy > 0) {
                            alignInfo = 'top:' + beforeTop + '->' + midTop + '->' + afterTop + ' fix=' + fixes + ' scr=' + scrolledBy;
                        }
                    }
                } catch (eAlign) {}
            }
            return JSON.stringify({
                viewportH: vpH,
                doneCount: doneCount,
                totalCount: totalCount,
                candidates: candidates,
                domRefUrls: domRefUrls,
                resourceUrls: resourceUrls,
                metaNextUrls: metaNextUrls,
                domUpcomingUrls: domUpcomingUrls,
                domActiveUrl: domActiveUrl,
                alignInfo: alignInfo
            });
        })();
    """.trimIndent()

    /**
     * Standalone single-page top-alignment script so manga readers (e.g. nhentai) align cleanly
     * beneath the URL bar even when inline translation is OFF.
     */
    val ALIGN_SINGLE_PAGE_JS: String = """
        (function() {
            try {
                var vpH = window.innerHeight || document.documentElement.clientHeight || 800;
                var imgs = document.querySelectorAll('img');
                var bigImgs = [];
                var thumbLikeCount = 0;
                for (var i = 0; i < imgs.length; i++) {
                    var el = imgs[i];
                    var sr = el.getBoundingClientRect();
                    var sw = Math.max(el.naturalWidth || 0, Math.round(sr.width || 0));
                    var sh = Math.max(el.naturalHeight || 0, Math.round(sr.height || 0));
                    if (sw < $MIN_WIDTH_PX || sh < $MIN_DIM_PX) {
                        if (sw >= 60 && sh >= 60) thumbLikeCount++;
                        continue;
                    }
                    if (sh > 0 && (sw / sh) > $MAX_BANNER_ASPECT) continue;
                    bigImgs.push(el);
                }
                if (bigImgs.length !== 1 || thumbLikeCount >= 4) return '';
                var singleImg = bigImgs[0];
                var pageKey = singleImg.getAttribute('data-mt-target-url')
                    || singleImg.getAttribute('data-mt-orig-src')
                    || singleImg.currentSrc
                    || singleImg.getAttribute('src')
                    || window.location.href;
                var beforeTop = Math.round(singleImg.getBoundingClientRect().top);
                var fixes = 0;
                function saveAndSet(nodeEl, prop, val) {
                    var attr = 'data-mt-o-' + prop;
                    if (!nodeEl.hasAttribute(attr)) {
                        nodeEl.setAttribute(attr, nodeEl.style.getPropertyValue(prop) || '__empty__');
                    }
                    nodeEl.style.setProperty(prop, val, 'important');
                    fixes++;
                }
                var node = singleImg.parentElement;
                for (var d = 0; d < 12 && node && node !== document.documentElement; d++) {
                    var cs = window.getComputedStyle(node);
                    var nr = node.getBoundingClientRect();
                    if (cs) {
                        var disp = cs.display || '';
                        var isTall = nr.height >= vpH * 0.50 || node === document.body;
                        if (isTall && disp.indexOf('flex') !== -1) {
                            if (cs.flexDirection === 'column' && (cs.justifyContent === 'center' || cs.justifyContent === 'space-around' || cs.justifyContent === 'space-evenly')) {
                                saveAndSet(node, 'justify-content', 'flex-start');
                            }
                            if (cs.flexDirection !== 'column' && cs.alignItems === 'center') {
                                saveAndSet(node, 'align-items', 'flex-start');
                            }
                        }
                        if (isTall && disp.indexOf('grid') !== -1) {
                            if (cs.alignContent === 'center' || cs.alignContent === 'space-evenly') {
                                saveAndSet(node, 'align-content', 'start');
                            }
                            if (cs.alignItems === 'center') {
                                saveAndSet(node, 'align-items', 'start');
                            }
                        }
                        var pt = parseFloat(cs.paddingTop) || 0;
                        if (isTall && pt > 24) {
                            saveAndSet(node, 'padding-top', '0px');
                        }
                        var mt = parseFloat(cs.marginTop) || 0;
                        if (mt > 24) {
                            saveAndSet(node, 'margin-top', '0px');
                        }
                    }
                    node = node.parentElement;
                }
                var midTop = Math.round(singleImg.getBoundingClientRect().top);
                var scrolledBy = 0;
                var maxSafeJump = Math.round(vpH * 0.65);
                if (singleImg.getAttribute('data-mt-top-aligned') !== pageKey && midTop > 24 && midTop <= maxSafeJump) {
                    singleImg.setAttribute('data-mt-top-aligned', pageKey);
                    var scroller = null;
                    var p = singleImg.parentElement;
                    while (p && p !== document.documentElement) {
                        var pcs = window.getComputedStyle(p);
                        var oy = pcs ? pcs.overflowY : '';
                        if ((oy === 'auto' || oy === 'scroll') && p.scrollHeight > p.clientHeight + 16) {
                            scroller = p;
                            break;
                        }
                        p = p.parentElement;
                    }
                    if (!scroller) scroller = document.scrollingElement || document.documentElement;
                    if (scroller) {
                        var prevScroll = scroller.scrollTop || 0;
                        if (prevScroll <= Math.round(vpH * 0.35)) {
                            var maxScroll = Math.max(0, scroller.scrollHeight - (scroller === document.scrollingElement ? vpH : scroller.clientHeight));
                            var want = Math.min(maxScroll, Math.max(0, Math.round(prevScroll + midTop)));
                            if (want > prevScroll + 4 && (want - prevScroll) <= maxSafeJump) {
                                scroller.scrollTop = want;
                                if (scroller === document.scrollingElement || scroller === document.documentElement) {
                                    window.scrollTo(0, want);
                                }
                                scrolledBy = want - prevScroll;
                            }
                        }
                    }
                }
                var afterTop = Math.round(singleImg.getBoundingClientRect().top);
                if (fixes > 0 || scrolledBy > 0) {
                    return 'top:' + beforeTop + '->' + midTop + '->' + afterTop + ' fix=' + fixes + ' scr=' + scrolledBy;
                }
                return '';
            } catch (e) { return ''; }
        })();
    """.trimIndent()

    fun buildMarkStateJs(mtId: String, expectedUrl: String, state: String): String {
        val qId = JSONObject.quote(mtId)
        val qUrl = JSONObject.quote(expectedUrl)
        val qState = JSONObject.quote(state)
        return """
            (function() {
                var img = document.querySelector('img[data-mt-id=' + $qId + ']');
                if (!img) return false;
                img.setAttribute('data-mt-target-url', $qUrl);
                img.setAttribute('data-mt-state', $qState);
                return true;
            })();
        """.trimIndent()
    }

    /**
     * Replaces a single `<img>` (and any `<picture><source>` siblings) with [virtualUrl] safely.
     * Falls back to matching by [expectedUrl] if a site re-mounted the `<img>` node and dropped
     * `data-mt-id`. When [markDone] is `false` (streaming partial frame), keeps `data-mt-state`
     * as `queued` so the watcher waits for the final completed render.
     */
    fun buildApplyImageJs(
        mtId: String,
        expectedUrl: String,
        virtualUrl: String,
        markDone: Boolean = true
    ): String {
        val qId = JSONObject.quote(mtId)
        val qExpected = JSONObject.quote(expectedUrl)
        val qVirtual = JSONObject.quote(virtualUrl)
        val qNextState = JSONObject.quote(if (markDone) "done" else "queued")
        return """
            (function() {
                function resolveUrl(u) {
                    if (!u) return '';
                    try {
                        var abs = new URL(u, window.location.href).href;
                        var hashIdx = abs.indexOf('#');
                        return hashIdx >= 0 ? abs.slice(0, hashIdx) : abs;
                    } catch (e) {
                        var h = u.indexOf('#');
                        return h >= 0 ? u.slice(0, h) : u;
                    }
                }
                var img = document.querySelector('img[data-mt-id=' + $qId + ']');
                if (!img) {
                    var all = document.querySelectorAll('img');
                    for (var k = 0; k < all.length; k++) {
                        var cand = all[k];
                        var raw = cand.getAttribute('data-mt-target-url')
                            || cand.getAttribute('data-mt-orig-src')
                            || cand.getAttribute('data-original')
                            || cand.getAttribute('data-src')
                            || cand.getAttribute('data-lazy-src')
                            || cand.getAttribute('data-url')
                            || cand.currentSrc
                            || cand.getAttribute('src')
                            || '';
                        if (resolveUrl(raw) === $qExpected) {
                            img = cand;
                            img.setAttribute('data-mt-id', $qId);
                            break;
                        }
                    }
                }
                if (!img) return 'missing';
                var target = img.getAttribute('data-mt-target-url') || '';
                if (target && target !== $qExpected) return 'stale';

                if (!img.hasAttribute('data-mt-orig-saved')) {
                    img.setAttribute('data-mt-orig-saved', '1');
                    if (img.hasAttribute('src')) img.setAttribute('data-mt-orig-src', img.getAttribute('src') || '');
                    if (img.hasAttribute('srcset')) img.setAttribute('data-mt-orig-srcset', img.getAttribute('srcset') || '');
                    if (img.hasAttribute('sizes')) img.setAttribute('data-mt-orig-sizes', img.getAttribute('sizes') || '');
                }

                // Clear srcset/sizes and parent <picture><source> so Chromium shows our translated src
                img.removeAttribute('srcset');
                img.removeAttribute('sizes');
                var parent = img.parentElement;
                if (parent && parent.tagName === 'PICTURE') {
                    var sources = parent.querySelectorAll('source');
                    for (var i = 0; i < sources.length; i++) {
                        var s = sources[i];
                        if (!s.hasAttribute('data-mt-orig-saved')) {
                            s.setAttribute('data-mt-orig-saved', '1');
                            if (s.hasAttribute('srcset')) s.setAttribute('data-mt-orig-srcset', s.getAttribute('srcset') || '');
                        }
                        s.removeAttribute('srcset');
                    }
                }

                img.setAttribute('data-mt-target-url', $qExpected);
                img.setAttribute('data-mt-virtual-url', $qVirtual);
                img.setAttribute('data-mt-state', $qNextState);
                img.loading = 'eager';

                img.addEventListener('error', function() {
                    if (img.getAttribute('data-mt-virtual-url') !== $qVirtual) return;
                    if (img.hasAttribute('data-mt-orig-src')) img.setAttribute('src', img.getAttribute('data-mt-orig-src'));
                    else img.removeAttribute('src');
                    if (img.hasAttribute('data-mt-orig-srcset')) img.setAttribute('srcset', img.getAttribute('data-mt-orig-srcset'));
                    if (img.hasAttribute('data-mt-orig-sizes')) img.setAttribute('sizes', img.getAttribute('data-mt-orig-sizes'));
                    var p = img.parentElement;
                    if (p && p.tagName === 'PICTURE') {
                        var ss = p.querySelectorAll('source');
                        for (var j = 0; j < ss.length; j++) {
                            if (ss[j].hasAttribute('data-mt-orig-srcset')) {
                                ss[j].setAttribute('srcset', ss[j].getAttribute('data-mt-orig-srcset'));
                            }
                        }
                    }
                    img.removeAttribute('data-mt-virtual-url');
                    img.setAttribute('data-mt-state', 'error');
                }, { once: true });

                img.setAttribute('src', $qVirtual);
                if (${if (markDone) "true" else "false"}) {
                    window.__mtTranslatedMap = window.__mtTranslatedMap || {};
                    window.__mtTranslatedMap[$qExpected] = $qVirtual;
                }
                return 'applied';
            })();
        """.trimIndent()
    }

    /**
     * Registers a pre-translated original->virtual image URL mapping in JS, pre-decodes the
     * virtual JPEG into Chromium's image cache via `Image.decode()`, and installs an idempotent
     * `MutationObserver` that swaps matching `<img>` nodes **synchronously before the next paint**
     * (zero flash of the raw original image when flipping pages on SPA readers).
     */
    fun buildRegisterTranslatedJs(
        origUrl: String,
        virtualUrl: String,
        maxPrewarm: Int = MAX_PREWARM_IMAGES
    ): String {
        val qOrig = JSONObject.quote(origUrl)
        val qVirtual = JSONObject.quote(virtualUrl)
        val safeCap = maxPrewarm.coerceIn(1, 24)
        return """
            (function() {
                window.__mtInlineEnabled = true;
                window.__mtTranslatedMap = window.__mtTranslatedMap || {};
                window.__mtPrewarmed = window.__mtPrewarmed || {};
                window.__mtPrewarmOrder = window.__mtPrewarmOrder || [];
                window.__mtTranslatedMap[$qOrig] = $qVirtual;

                if (!window.__mtPrewarmed[$qVirtual]) {
                    try {
                        var pi = new Image();
                        pi.decoding = 'async';
                        pi.src = $qVirtual;
                        if (pi.decode) { pi.decode().catch(function(){}); }
                        window.__mtPrewarmed[$qVirtual] = pi;
                        window.__mtPrewarmOrder.push($qVirtual);
                        while (window.__mtPrewarmOrder.length > $safeCap) {
                            var oldUrl = window.__mtPrewarmOrder.shift();
                            delete window.__mtPrewarmed[oldUrl];
                        }
                    } catch (ePre) {}
                }

                function resolveUrl(u) {
                    if (!u) return '';
                    try {
                        var abs = new URL(u, window.location.href).href;
                        var hashIdx = abs.indexOf('#');
                        return hashIdx >= 0 ? abs.slice(0, hashIdx) : abs;
                    } catch (e) {
                        var h = u.indexOf('#');
                        return h >= 0 ? u.slice(0, h) : u;
                    }
                }
                function canonKey(u) {
                    if (!u) return '';
                    try {
                        var p = new URL(u, window.location.href);
                        if (p.protocol !== 'http:' && p.protocol !== 'https:') return '';
                        return p.protocol + '//' + p.hostname.toLowerCase().replace(/\d+/g, '#') + p.pathname;
                    } catch (e) {
                        return '';
                    }
                }
                window.__mtTranslatedCanonMap = window.__mtTranslatedCanonMap || {};
                var origCanon = canonKey($qOrig);
                if (origCanon) window.__mtTranslatedCanonMap[origCanon] = $qVirtual;

                function applyInstantIfMapped(img, preferLiveSrc) {
                    if (!window.__mtInlineEnabled || !img || img.tagName !== 'IMG') return;
                    var attrSrc = img.getAttribute('src') || '';
                    if (attrSrc.indexOf('$VIRTUAL_PATH_PREFIX') !== -1) return;
                    var liveRaw = '';
                    if (preferLiveSrc && attrSrc && attrSrc.indexOf('data:') !== 0) {
                        liveRaw = attrSrc;
                    } else {
                        liveRaw = img.getAttribute('data-original')
                            || img.getAttribute('data-src')
                            || img.getAttribute('data-lazy-src')
                            || img.getAttribute('data-url')
                            || (attrSrc && attrSrc.indexOf('data:') !== 0 ? attrSrc : '')
                            || img.currentSrc
                            || '';
                    }
                    var resolved = resolveUrl(liveRaw);
                    if (!resolved || resolved.indexOf('$VIRTUAL_PATH_PREFIX') !== -1) return;
                    var mapped = window.__mtTranslatedMap && window.__mtTranslatedMap[resolved];
                    if (!mapped && window.__mtTranslatedCanonMap) {
                        var rk = canonKey(resolved);
                        if (rk) mapped = window.__mtTranslatedCanonMap[rk];
                    }
                    if (!mapped) {
                        // Site reused the same <img> element for a new untranslated page: clear stale markers
                        var prevTarget = img.getAttribute('data-mt-target-url') || '';
                        if (prevTarget && prevTarget !== resolved && /^https?:|^blob:/i.test(resolved)) {
                            img.setAttribute('data-mt-orig-src', liveRaw);
                            img.removeAttribute('data-mt-orig-srcset');
                            img.removeAttribute('data-mt-orig-sizes');
                            img.removeAttribute('data-mt-target-url');
                            img.removeAttribute('data-mt-virtual-url');
                            img.setAttribute('data-mt-state', 'idle');
                        }
                        return;
                    }

                    var curTarget = img.getAttribute('data-mt-target-url') || '';
                    if (!img.hasAttribute('data-mt-orig-saved') || (curTarget && curTarget !== resolved)) {
                        img.setAttribute('data-mt-orig-saved', '1');
                        if (attrSrc && attrSrc.indexOf('$VIRTUAL_PATH_PREFIX') === -1) {
                            img.setAttribute('data-mt-orig-src', attrSrc);
                        } else {
                            img.setAttribute('data-mt-orig-src', liveRaw);
                        }
                        if (img.hasAttribute('srcset')) img.setAttribute('data-mt-orig-srcset', img.getAttribute('srcset') || '');
                        else img.removeAttribute('data-mt-orig-srcset');
                        if (img.hasAttribute('sizes')) img.setAttribute('data-mt-orig-sizes', img.getAttribute('sizes') || '');
                        else img.removeAttribute('data-mt-orig-sizes');
                    }

                    img.removeAttribute('srcset');
                    img.removeAttribute('sizes');
                    var parent = img.parentElement;
                    if (parent && parent.tagName === 'PICTURE') {
                        var sources = parent.querySelectorAll('source');
                        for (var si = 0; si < sources.length; si++) {
                            var s = sources[si];
                            if (!s.hasAttribute('data-mt-orig-saved')) {
                                s.setAttribute('data-mt-orig-saved', '1');
                                if (s.hasAttribute('srcset')) s.setAttribute('data-mt-orig-srcset', s.getAttribute('srcset') || '');
                            }
                            s.removeAttribute('srcset');
                        }
                    }

                    img.setAttribute('data-mt-target-url', resolved);
                    img.setAttribute('data-mt-virtual-url', mapped);
                    img.setAttribute('data-mt-state', 'done');
                    img.loading = 'eager';

                    img.addEventListener('error', function() {
                        if (img.getAttribute('data-mt-virtual-url') !== mapped) return;
                        if (img.hasAttribute('data-mt-orig-src')) img.setAttribute('src', img.getAttribute('data-mt-orig-src'));
                        else img.removeAttribute('src');
                        if (img.hasAttribute('data-mt-orig-srcset')) img.setAttribute('srcset', img.getAttribute('data-mt-orig-srcset'));
                        if (img.hasAttribute('data-mt-orig-sizes')) img.setAttribute('sizes', img.getAttribute('data-mt-orig-sizes'));
                        var p = img.parentElement;
                        if (p && p.tagName === 'PICTURE') {
                            var ss = p.querySelectorAll('source');
                            for (var j = 0; j < ss.length; j++) {
                                if (ss[j].hasAttribute('data-mt-orig-srcset')) {
                                    ss[j].setAttribute('srcset', ss[j].getAttribute('data-mt-orig-srcset'));
                                }
                            }
                        }
                        img.removeAttribute('data-mt-virtual-url');
                        img.setAttribute('data-mt-state', 'error');
                    }, { once: true });

                    img.setAttribute('src', mapped);
                }

                window.__mtApplyInstant = applyInstantIfMapped;

                if (!window.__mtObserver && window.MutationObserver && document.documentElement) {
                    var obs = new MutationObserver(function(muts) {
                        if (!window.__mtInlineEnabled) return;
                        for (var mi = 0; mi < muts.length; mi++) {
                            var m = muts[mi];
                            if (m.type === 'attributes') {
                                var tgt = m.target;
                                if (tgt && tgt.tagName === 'IMG') {
                                    applyInstantIfMapped(tgt, m.attributeName === 'src');
                                }
                            } else if (m.addedNodes && m.addedNodes.length > 0) {
                                for (var ni = 0; ni < m.addedNodes.length; ni++) {
                                    var nd = m.addedNodes[ni];
                                    if (!nd || nd.nodeType !== 1) continue;
                                    if (nd.tagName === 'IMG') {
                                        applyInstantIfMapped(nd, true);
                                    } else if (nd.querySelectorAll) {
                                        var nested = nd.querySelectorAll('img');
                                        for (var ki = 0; ki < nested.length; ki++) {
                                            applyInstantIfMapped(nested[ki], true);
                                        }
                                    }
                                }
                            }
                        }
                    });
                    obs.observe(document.documentElement, {
                        childList: true,
                        subtree: true,
                        attributes: true,
                        attributeFilter: ['src', 'srcset', 'data-src', 'data-original', 'data-lazy-src']
                    });
                    window.__mtObserver = obs;
                }

                // Swap immediately if this image is already mounted in the DOM
                var imgs = document.querySelectorAll('img');
                for (var ii = 0; ii < imgs.length; ii++) {
                    applyInstantIfMapped(imgs[ii], true);
                }
                return true;
            })();
        """.trimIndent()
    }

    /** Disconnects the instant-swap observer and clears all JS-side translation maps & prewarmed images. */
    val CLEAR_TRANSLATED_MAP_JS: String = """
        (function() {
            window.__mtInlineEnabled = false;
            if (window.__mtObserver) {
                try { window.__mtObserver.disconnect(); } catch (e) {}
                window.__mtObserver = null;
            }
            window.__mtTranslatedMap = {};
            window.__mtTranslatedCanonMap = {};
            window.__mtPrewarmed = {};
            window.__mtPrewarmOrder = [];
            return true;
        })();
    """.trimIndent()

    /** Clears stale `queued` markers left behind if a scan was paused or cancelled mid-flight. */
    val RESET_QUEUED_JS: String = """
        (function() {
            var count = 0;
            var imgs = document.querySelectorAll('img[data-mt-state="queued"]');
            for (var i = 0; i < imgs.length; i++) {
                imgs[i].setAttribute('data-mt-state', 'idle');
                imgs[i].removeAttribute('data-mt-target-url');
                count++;
            }
            return count;
        })();
    """.trimIndent()

    /** Restores all previously replaced `<img>` and `<picture><source>` elements and resets stuck states. */
    val RESTORE_ALL_JS: String = """
        (function() {
            window.__mtInlineEnabled = false;
            if (window.__mtObserver) {
                try { window.__mtObserver.disconnect(); } catch (e) {}
                window.__mtObserver = null;
            }
            window.__mtTranslatedMap = {};
            window.__mtTranslatedCanonMap = {};
            window.__mtPrewarmed = {};
            window.__mtPrewarmOrder = [];
            var count = 0;
            var imgs = document.querySelectorAll('img[data-mt-orig-saved="1"]');
            for (var i = 0; i < imgs.length; i++) {
                var img = imgs[i];
                if (img.hasAttribute('data-mt-orig-src')) img.setAttribute('src', img.getAttribute('data-mt-orig-src'));
                else img.removeAttribute('src');
                if (img.hasAttribute('data-mt-orig-srcset')) img.setAttribute('srcset', img.getAttribute('data-mt-orig-srcset'));
                else img.removeAttribute('srcset');
                if (img.hasAttribute('data-mt-orig-sizes')) img.setAttribute('sizes', img.getAttribute('data-mt-orig-sizes'));
                else img.removeAttribute('sizes');
                img.removeAttribute('data-mt-orig-saved');
                img.removeAttribute('data-mt-orig-src');
                img.removeAttribute('data-mt-orig-srcset');
                img.removeAttribute('data-mt-orig-sizes');
                img.removeAttribute('data-mt-virtual-url');
                img.removeAttribute('data-mt-target-url');
                img.setAttribute('data-mt-state', 'idle');
                count++;
            }
            var flagged = document.querySelectorAll('img[data-mt-state]');
            for (var k = 0; k < flagged.length; k++) {
                flagged[k].setAttribute('data-mt-state', 'idle');
                flagged[k].removeAttribute('data-mt-target-url');
            }
            var sources = document.querySelectorAll('source[data-mt-orig-saved="1"]');
            for (var j = 0; j < sources.length; j++) {
                var s = sources[j];
                if (s.hasAttribute('data-mt-orig-srcset')) s.setAttribute('srcset', s.getAttribute('data-mt-orig-srcset'));
                else s.removeAttribute('srcset');
                s.removeAttribute('data-mt-orig-saved');
                s.removeAttribute('data-mt-orig-srcset');
            }
            var props = ['justify-content', 'align-items', 'align-content', 'padding-top', 'margin-top'];
            for (var pi = 0; pi < props.length; pi++) {
                var pName = props[pi];
                var attr = 'data-mt-o-' + pName;
                var nodes = document.querySelectorAll('[' + attr + ']');
                for (var ni = 0; ni < nodes.length; ni++) {
                    var el = nodes[ni];
                    var prevVal = el.getAttribute(attr);
                    if (prevVal === '__empty__') el.style.removeProperty(pName);
                    else el.style.setProperty(pName, prevVal);
                    el.removeAttribute(attr);
                }
            }
            var aligned = document.querySelectorAll('img[data-mt-top-aligned]');
            for (var a = 0; a < aligned.length; a++) {
                aligned[a].removeAttribute('data-mt-top-aligned');
            }
            return count;
        })();
    """.trimIndent()
}

/**
 * Translates manga `<img>` elements directly inside [BrowserActivity]'s live WebView DOM.
 *  - Reuses the exact same [SharedPageTranslationEngine] and [ReaderTranslationCache] as [ReaderActivity].
 *  - Replaces images with same-origin virtual URLs (`/__mt_translated__/<sha256>.jpg`) served from
 *    disk cache via [interceptVirtualImageRequest] — CSP `'self'` compatible, zero base64 bloat.
 *  - Restores original images cleanly when toggled OFF.
 *  - Does NOT touch or bypass CAPTCHAs, POWBlocks, or any anti-bot verification pages.
 */
class InlineWebTranslator(
    context: Context,
    private val scope: CoroutineScope,
    private val webViewProvider: () -> WebView?,
    private val onProgress: (
        enabled: Boolean,
        done: Int,
        total: Int,
        busy: Boolean,
        itemProgress: Float,
        stripSlots: List<InlineStripSlot>
    ) -> Unit,
    private val cookieManagerProvider: (() -> CookieManager?)? = null
) {
    companion object {
        const val TAG = "MTBrowser"
        private const val JPEG_QUALITY = 88
        private const val STREAM_JPEG_QUALITY = 78
        private const val STREAM_MIN_FRAME_INTERVAL_MS = 180L
        private const val JS_EVAL_TIMEOUT_MS = 5000L
    }

    private data class StreamFrame(val origin: String, val jpeg: ByteArray)

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(BrowserStorage.PREFS_NAME, Context.MODE_PRIVATE)
    private val diskCache = ReaderTranslationCache(File(appContext.cacheDir, "reader_translated"))
    private val cachedFontManager by lazy { com.mangatranslator.service.FontManager(appContext) }
    private val generation = AtomicInteger(0)
    private val streamSeq = AtomicInteger(0)

    /** Maps allowed SHA-256 cacheKey -> normalized `scheme://host:port` origin that generated it. */
    private val allowedKeys = ConcurrentHashMap<String, String>()
    /** Bounded same-origin FIFO map: normalized original image URL -> SHA-256 cacheKey for zero-flash intercept. */
    private val urlToCachedKeyLock = Any()
    private val urlToCachedKey = object : LinkedHashMap<String, String>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > InlineWebProtocol.MAX_URL_CACHE_MAP
    }
    private val canonToCachedKey = object : LinkedHashMap<String, String>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > InlineWebProtocol.MAX_URL_CACHE_MAP
    }
    /** Bounded reverse map: SHA-256 cacheKey -> normalized original image URL for image downloads. */
    private val keyToOriginalUrl = object : LinkedHashMap<String, String>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > InlineWebProtocol.MAX_URL_CACHE_MAP
    }
    /** Tracks whether the current active tab is incognito (never persist its translated images to shared disk). */
    @Volatile private var currentTabIncognito: Boolean = false
    /** Ordered history of visited/translated canonical page keys for the centered 5-slot strip. */
    private val visitedHistoryLock = Any()
    private val visitedHistory = ArrayList<String>(24)
    private val doneCanonKeys = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var currentDomCanonKey: String? = null
    /** Transient in-memory JPEG snapshots for live progressive streaming frames (never persisted to disk). */
    private val streamFrames = ConcurrentHashMap<String, StreamFrame>()
    private val failedUrls = ConcurrentHashMap.newKeySet<String>()
    private val inFlightUrls = ConcurrentHashMap.newKeySet<String>()
    private val inFlightJobs = ConcurrentHashMap.newKeySet<Job>()
    private val preloadInFlightUrls = ConcurrentHashMap.newKeySet<String>()
    private val preloadStage2Jobs = ConcurrentHashMap.newKeySet<Job>()
    private val domStage1Active = AtomicBoolean(false)
    private val perItemProgress = ConcurrentHashMap<String, Float>()
    private val preloadedDoneUrls = ConcurrentHashMap.newKeySet<String>()
    /** Bounds concurrent Stage 2 network translations overlapping with Stage 1 ONNX (rolling pipeline). */
    private val netSemaphore = Semaphore(2)

    @Volatile var enabled: Boolean = false
        private set

    @Volatile private var activePageUrl: String = ""
    @Volatile private var desiredPreloadUrls: List<String> = emptyList()
    @Volatile private var lastDomUpcomingUrls: List<String> = emptyList()
    @Volatile private var doneCount: Int = 0
    @Volatile private var totalCount: Int = 0
    @Volatile private var preloadDoneCount: Int = 0
    @Volatile private var preloadTotalCount: Int = 0
    @Volatile private var busy: Boolean = false
    @Volatile private var activePreloadUrl: String? = null
    @Volatile private var lastLoggedPreloadNames: String = ""

    private var workerJob: Job? = null
    private var delayedScanJob: Job? = null
    private var watchJob: Job? = null
    @Volatile private var watchJobGen: Int = -1
    private var preloadJob: Job? = null

    fun setEnabled(enable: Boolean, triggerScan: Boolean = true) {
        if (enabled == enable) {
            if (enable && triggerScan) scheduleScan(delayMs = 150)
            return
        }
        enabled = enable
        generation.incrementAndGet()
        cancelJobs()
        if (!enable) {
            busy = false
            perItemProgress.clear()
            clearUrlMappings()
            stopWatcher()
            restoreOriginalImages()
            emitProgress()
            Log.i(TAG, "Inline web translate turned OFF — restored original DOM images")
        } else {
            failedUrls.clear()
            perItemProgress.clear()
            emitProgress()
            Log.i(TAG, "Inline web translate turned ON")
            startWatcher()
            if (triggerScan) scheduleScan(delayMs = 150)
        }
    }

    fun onPageStarted(url: String?) {
        val nextUrl = url.orEmpty().substringBefore('#')
        val prevUrl = activePageUrl.substringBefore('#')
        if (nextUrl != prevUrl) {
            resetPageState(url.orEmpty())
        }
    }

    private fun resetPageState(url: String, forceClearCacheMaps: Boolean = false) {
        val nextOrigin = InlineWebProtocol.originKeyOf(url)
        val prevOrigin = InlineWebProtocol.originKeyOf(activePageUrl)
        val originChanged = nextOrigin != null && prevOrigin != null && nextOrigin != prevOrigin
        generation.incrementAndGet()
        stopWatcher()
        cancelJobs()
        activePageUrl = url
        if (forceClearCacheMaps || originChanged) {
            allowedKeys.clear()
            clearUrlMappings()
        }
        clearStreamFrames()
        failedUrls.clear()
        perItemProgress.clear()
        preloadedDoneUrls.clear()
        clearHistory()
        desiredPreloadUrls = emptyList()
        activePreloadUrl = null
        doneCount = 0
        totalCount = 0
        preloadDoneCount = 0
        preloadTotalCount = 0
        busy = false
        emitProgress()
    }

    /** Clears transient in-memory translated frames (including incognito frames). */
    fun clearTransientFrames() {
        clearStreamFrames()
    }

    private fun clearStreamFrames() {
        streamFrames.clear()
        synchronized(incognitoFrameOrder) { incognitoFrameOrder.clear() }
    }

    private fun cookieForUrl(url: String): String? {
        val cm = if (cookieManagerProvider != null) {
            cookieManagerProvider.invoke()
        } else if (!currentTabIncognito) {
            CookieManager.getInstance()
        } else {
            null
        }
        return cm?.let { runCatching { it.getCookie(url) }.getOrNull() }
    }

    /** Switches active tab context cleanly without leaving the previous tab's watcher/preload running. */
    fun onTabSwitched(url: String, isIncognito: Boolean) {
        currentTabIncognito = isIncognito
        resetPageState(url, forceClearCacheMaps = true)
        if (enabled && url.startsWith("http", ignoreCase = true)) {
            startWatcher()
            scheduleScan(delayMs = 200)
        }
    }

    /** Forces a full state reset when explicitly reloading the same URL (e.g. after DoH/Proxy change). */
    fun onReload() {
        resetPageState(activePageUrl, forceClearCacheMaps = true)
    }

    fun onPageFinished(url: String?) {
        if (!url.isNullOrBlank()) {
            activePageUrl = url
        }
        if (!enabled) return
        // Multiple staggered scans + continuous SPA watcher catch lazy-loaded / virtualized images
        startWatcher()
        scheduleDelayedScans()
    }

    fun onScrollChanged() {
        if (!enabled) return
        scheduleScan(delayMs = 250)
    }

    fun onPause() {
        generation.incrementAndGet()
        stopWatcher()
        cancelJobs()
        perItemProgress.clear()
        busy = false
        resetQueuedImages()
        emitProgress()
    }

    fun onResume() {
        if (enabled) {
            startWatcher()
            scheduleScan(delayMs = 200)
        }
    }

    fun onTranslationConfigChanged() {
        generation.incrementAndGet()
        stopWatcher()
        cancelJobs()
        failedUrls.clear()
        allowedKeys.clear()
        clearUrlMappings()
        clearStreamFrames()
        perItemProgress.clear()
        preloadedDoneUrls.clear()
        clearHistory()
        desiredPreloadUrls = emptyList()
        activePreloadUrl = null
        doneCount = 0
        totalCount = 0
        preloadDoneCount = 0
        preloadTotalCount = 0
        busy = false
        if (enabled) {
            restoreOriginalImages {
                if (enabled) {
                    startWatcher()
                    scheduleScan(delayMs = 200)
                }
            }
        } else {
            restoreOriginalImages()
        }
        emitProgress()
    }

    fun onPretranslateChanged(pretranslateEnabled: Boolean) {
        if (!pretranslateEnabled) {
            cancelPreloadJob()
            desiredPreloadUrls = emptyList()
            preloadDoneCount = 0
            preloadTotalCount = 0
            busy = isWorkBusy()
            emitProgress()
        } else if (enabled) {
            scheduleScan(delayMs = 50)
        }
    }

    fun trimMemory() {
        clearStreamFrames()
    }

    fun destroy() {
        generation.incrementAndGet()
        stopWatcher()
        cancelJobs()
        allowedKeys.clear()
        clearUrlMappings()
        clearStreamFrames()
        failedUrls.clear()
        perItemProgress.clear()
        preloadedDoneUrls.clear()
        clearHistory()
        desiredPreloadUrls = emptyList()
        activePreloadUrl = null
    }

    private fun clearHistory() {
        synchronized(visitedHistoryLock) { visitedHistory.clear() }
        doneCanonKeys.clear()
        currentDomCanonKey = null
        lastDomUpcomingUrls = emptyList()
    }

    private fun recordVisitedDomUrls(domReferenceUrls: List<String>, activeDomUrl: String? = null) {
        val raw = activeDomUrl?.takeIf { it.isNotBlank() } ?: domReferenceUrls.firstOrNull() ?: return
        val key = InlineWebProtocol.canonicalPageKey(raw) ?: return
        if (key == currentDomCanonKey) return
        currentDomCanonKey = key
        synchronized(visitedHistoryLock) {
            if (!visitedHistory.contains(key)) {
                visitedHistory.add(key)
                if (visitedHistory.size > 24) visitedHistory.removeAt(0)
            }
        }
    }

    private fun markCanonDone(url: String) {
        InlineWebProtocol.canonicalPageKey(url)?.let { doneCanonKeys.add(it) }
    }

    private fun putUrlMapping(origUrl: String, cacheKey: String) {
        val norm = InlineWebProtocol.normalizeOriginalImageUrl(origUrl) ?: return
        val canon = InlineWebProtocol.canonicalPageKey(norm)
        synchronized(urlToCachedKeyLock) {
            urlToCachedKey[norm] = cacheKey
            if (canon != null) canonToCachedKey[canon] = cacheKey
            keyToOriginalUrl[cacheKey] = norm
        }
    }

    private fun lookupUrlMapping(origUrl: String): String? {
        val norm = InlineWebProtocol.normalizeOriginalImageUrl(origUrl) ?: return null
        val canon = InlineWebProtocol.canonicalPageKey(norm)
        return synchronized(urlToCachedKeyLock) {
            urlToCachedKey[norm] ?: (canon?.let { canonToCachedKey[it] })
        }
    }

    private fun clearUrlMappings() {
        synchronized(urlToCachedKeyLock) {
            urlToCachedKey.clear()
            canonToCachedKey.clear()
            keyToOriginalUrl.clear()
        }
    }

    /** Resolves the original image URL for a swapped virtual `/__mt_translated__/<sha256>.jpg` URL. */
    fun findOriginalUrlForVirtualUrl(virtualUrl: String?): String? {
        val key = InlineWebProtocol.extractCacheKeyFromVirtualUrl(virtualUrl) ?: return null
        return synchronized(urlToCachedKeyLock) {
            keyToOriginalUrl[key]
        }
    }

    /**
     * Resolves a translated image source (disk cache JPEG or active streaming frame) for either
     * a virtual `/__mt_translated__/<sha256>.jpg` URL or an original `http`/`https` image URL.
     * Returns `null` when no translated copy is available.
     */
    fun findTranslatedSourceForImage(rawUrl: String?): BrowserDownloadHelper.TranslatedDownloadSource? {
        if (rawUrl.isNullOrBlank()) return null
        val activeOrigin = InlineWebProtocol.originKeyOf(activePageUrl)

        val virtualKey = InlineWebProtocol.extractCacheKeyFromVirtualUrl(rawUrl)
        if (virtualKey != null) {
            val reqOrigin = InlineWebProtocol.originKeyOf(rawUrl)
            val allowedOrigin = allowedKeys[virtualKey]
            if (reqOrigin != null && allowedOrigin != null && reqOrigin == allowedOrigin) {
                diskCache.getFile(virtualKey)?.let {
                    return BrowserDownloadHelper.TranslatedDownloadSource(file = it)
                }
            }
            val sf = streamFrames[virtualKey]
            if (sf != null && reqOrigin != null && reqOrigin == sf.origin) {
                return BrowserDownloadHelper.TranslatedDownloadSource(bytes = sf.jpeg)
            }
            return null
        }

        // Original URL: check active in-memory mapping first (respecting same-origin guard)
        val mappedKey = lookupUrlMapping(rawUrl)
        if (mappedKey != null) {
            val allowedOrigin = allowedKeys[mappedKey]
            if (activeOrigin != null && allowedOrigin == activeOrigin) {
                diskCache.getFile(mappedKey)?.let {
                    return BrowserDownloadHelper.TranslatedDownloadSource(file = it)
                }
                val sf = streamFrames[mappedKey]
                if (sf != null && sf.origin == activeOrigin) {
                    return BrowserDownloadHelper.TranslatedDownloadSource(bytes = sf.jpeg)
                }
            }
        }

        // Fallback: check disk cache directly using current translation prefs (covers reloaded pages / toggle OFF)
        val normUrl = InlineWebProtocol.normalizeOriginalImageUrl(rawUrl) ?: return null
        val prefKey = buildDiskKeyFromPrefs(normUrl) ?: return null
        diskCache.getFile(prefKey)?.let {
            return BrowserDownloadHelper.TranslatedDownloadSource(file = it)
        }
        return null
    }

    private val incognitoFrameOrder = ArrayDeque<String>()

    private fun storeTranslatedBytes(cacheKey: String, origin: String?, jpegBytes: ByteArray) {
        if (currentTabIncognito) {
            if (origin != null) {
                streamFrames[cacheKey] = StreamFrame(origin, jpegBytes)
                synchronized(incognitoFrameOrder) {
                    incognitoFrameOrder.remove(cacheKey)
                    incognitoFrameOrder.addLast(cacheKey)
                    while (incognitoFrameOrder.size > 8) {
                        val oldest = incognitoFrameOrder.removeFirst()
                        streamFrames.remove(oldest)
                    }
                }
            }
            return
        }
        diskCache.putBytes(cacheKey, jpegBytes)
    }

    private fun buildDiskKeyFromPrefs(imageUrl: String): String? = runCatching {
        val srcLang = when (prefs.getString("source_language", "JP")) {
            "EN" -> com.mangatranslator.ocr.SourceLanguage.ENGLISH.name
            "CN" -> com.mangatranslator.ocr.SourceLanguage.CHINESE.name
            "KR" -> com.mangatranslator.ocr.SourceLanguage.KOREAN.name
            else -> com.mangatranslator.ocr.SourceLanguage.JAPANESE.name
        }
        val tgtLang = com.mangatranslator.translate.TargetLanguage.fromPref(
            prefs.getString("target_language", "VN")
        ).mlKitCode
        val engine = when (prefs.getString("translation_engine", "GEMINI")) {
            "GROQ" -> com.mangatranslator.translate.TranslationEngine.GROQ.name
            "CLOUDFLARE" -> com.mangatranslator.translate.TranslationEngine.CLOUDFLARE.name
            "NVIDIA_NIM" -> com.mangatranslator.translate.TranslationEngine.NVIDIA_NIM.name
            "GOOGLE" -> com.mangatranslator.translate.TranslationEngine.GOOGLE.name
            "LOCAL_GEMMA4" -> com.mangatranslator.translate.TranslationEngine.LOCAL_GEMMA4.name
            else -> com.mangatranslator.translate.TranslationEngine.GEMINI.name
        }
        val inpaintEnabled = (prefs.getString("bubble_clean_mode", "INPAINT") ?: "INPAINT") == "INPAINT"
        val dilatePx = prefs.getInt(
            "inpaint_dilate_px",
            com.mangatranslator.inpaint.BubbleInpaintPipeline.DEFAULT_DILATE_PX
        ).coerceIn(
            com.mangatranslator.inpaint.BubbleInpaintPipeline.MIN_DILATE_PX,
            com.mangatranslator.inpaint.BubbleInpaintPipeline.MAX_DILATE_PX
        )
        val bubbleDistinction = prefs.getBoolean("bubble_distinction_enabled", true)
        val fm = cachedFontManager
        val speechFont = fm.resolveFontKey(
            prefs.getString("bubble_font_dialogue", null) ?: prefs.getString("bubble_font", null)
        )
        val thoughtFont = fm.resolveFontKey(
            prefs.getString("bubble_font_narrative", null) ?: prefs.getString("bubble_font", null)
        )
        ReaderTranslationCache.buildKey(
            imageUrl = imageUrl,
            srcLang = srcLang,
            tgtLang = tgtLang,
            engine = engine,
            inpaintEnabled = inpaintEnabled,
            dilatePx = dilatePx,
            speechFont = speechFont,
            thoughtFont = thoughtFont,
            bubbleDistinction = bubbleDistinction
        )
    }.getOrNull()

    /**
     * Layer 2 zero-flash intercept: when inline translation is ON and a full-page load or
     * non-cached fetch requests an original image URL that is already translated in disk cache,
     * serve the Vietnamese JPEG directly with `Cache-Control: no-store` so WebView never flashes
     * the original image and never poisons Chromium's HTTP cache when toggled OFF.
     */
    fun interceptCachedOriginalImage(request: WebResourceRequest): WebResourceResponse? {
        if (!enabled || request.isForMainFrame) return null
        if (!request.method.equals("GET", ignoreCase = true)) return null
        val urlStr = request.url?.toString() ?: return null
        val key = lookupUrlMapping(urlStr) ?: return null
        val activeOrigin = InlineWebProtocol.originKeyOf(activePageUrl) ?: return null
        val allowedOrigin = allowedKeys[key] ?: return null
        if (allowedOrigin != activeOrigin) return null

        val cached = diskCache.getFile(key) ?: return null
        return runCatching {
            WebResourceResponse(
                "image/jpeg",
                null,
                200,
                "OK",
                mapOf(
                    "Cache-Control" to "no-store",
                    "X-Content-Type-Options" to "nosniff"
                ),
                FileInputStream(cached)
            )
        }.onSuccess {
            Log.d(TAG, "Inline [INSTANT-HTTP] served cached translated image directly key=${key.take(10)}")
        }.getOrNull()
    }

    /**
     * Serves translated images for same-origin virtual URLs (`/__mt_translated__/<sha256>.jpg`)
     * directly from [ReaderTranslationCache]. Must be checked BEFORE network interception so it
     * works identically whether a system VPN or DoH is active.
     */
    fun interceptVirtualImageRequest(request: WebResourceRequest): WebResourceResponse? {
        if (!request.method.equals("GET", ignoreCase = true)) return null
        val urlStr = request.url?.toString() ?: return null
        val key = InlineWebProtocol.extractCacheKeyFromVirtualUrl(urlStr) ?: return null

        val reqOrigin = InlineWebProtocol.originKeyOf(urlStr)
        // Check transient live-streaming frame first (same-origin protected)
        val streamFrame = streamFrames[key]
        if (streamFrame != null) {
            if (reqOrigin == null || reqOrigin != streamFrame.origin) {
                Log.w(TAG, "Blocked unauthorized stream frame request origin=${reqOrigin ?: "?"}")
                return notFoundResponse()
            }
            return WebResourceResponse(
                "image/jpeg",
                null,
                200,
                "OK",
                mapOf(
                    "Cache-Control" to "no-store",
                    "X-Content-Type-Options" to "nosniff"
                ),
                ByteArrayInputStream(streamFrame.jpeg)
            )
        }

        val allowedOrigin = allowedKeys[key]
        if (reqOrigin == null || allowedOrigin == null || reqOrigin != allowedOrigin) {
            Log.w(TAG, "Blocked unauthorized virtual image key request origin=${reqOrigin ?: "?"}")
            return notFoundResponse()
        }

        val cached = diskCache.getFile(key) ?: return notFoundResponse()
        return runCatching {
            WebResourceResponse(
                "image/jpeg",
                null,
                200,
                "OK",
                mapOf(
                    "Cache-Control" to "private, max-age=3600",
                    "X-Content-Type-Options" to "nosniff"
                ),
                FileInputStream(cached)
            )
        }.getOrElse { e ->
            Log.w(TAG, "Failed opening cached inline image key=${key.take(10)}: ${e.message}")
            notFoundResponse()
        }
    }

    private fun notFoundResponse(): WebResourceResponse = WebResourceResponse(
        "text/plain",
        "UTF-8",
        404,
        "Not Found",
        mapOf("Cache-Control" to "no-store"),
        ByteArrayInputStream(ByteArray(0))
    )

    private fun stopWatcher() {
        watchJob?.cancel()
        watchJob = null
        watchJobGen = -1
    }

    /**
     * Lightweight DOM watcher for SPAs (MangaDex, inner-scrolling containers, horizontal page flips,
     * lazy-load libraries) where Android's root `WebView.onScrollChangeListener` does not fire.
     * Only probes when Stage 1 worker is idle (< 1ms JS scan every 1.2s).
     */
    private fun startWatcher() {
        val gen = generation.get()
        if (!enabled) return
        // Restart immediately if the existing watcher belongs to a stale generation
        if (watchJob?.isActive == true && watchJobGen == gen) return
        watchJob?.cancel()
        watchJobGen = gen
        watchJob = scope.launch {
            while (enabled && gen == generation.get()) {
                delay(1200)
                if (!enabled || gen != generation.get()) break
                if (workerJob?.isActive == true) continue
                val wv = webViewProvider() ?: continue
                val url = wv.url ?: continue
                if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) continue
                activePageUrl = url
                val rawJson = evaluateJs(wv, InlineWebProtocol.SCAN_IMAGES_JS)
                if (!enabled || gen != generation.get()) break
                val scan = InlineWebProtocol.parseScanResultJson(
                    WebPageImageExtractor.unquoteJsResult(rawJson)
                )
                if (scan.alignInfo.isNotEmpty()) {
                    Log.d(TAG, "Single-page align: ${scan.alignInfo}")
                }
                doneCount = scan.doneCount
                totalCount = scan.totalCount
                lastDomUpcomingUrls = scan.domUpcomingUrls
                recordVisitedDomUrls(scan.domReferenceUrls, scan.domActiveUrl)
                updatePreloadCounters(scan.preloadedUrls)
                val hasWork = scan.candidates.any { it.url !in failedUrls && it.url !in inFlightUrls }
                if (hasWork && workerJob?.isActive != true) {
                    Log.d(TAG, "DOM watcher detected new page image(s) (${doneCount + preloadDoneCount}/${totalCount + preloadTotalCount}) -> resuming rolling pipeline")
                    startWorkerLoop(gen)
                } else {
                    reconcilePreloadState(gen)
                    busy = isWorkBusy()
                    emitProgress()
                }
            }
        }
    }

    private fun isAutoPretranslate(): Boolean = BrowserStorage.isAutoPretranslate(prefs)

    private fun isLocalGemmaPref(): Boolean =
        prefs.getString("translation_engine", "GEMINI") == "LOCAL_GEMMA4"

    private fun isStreamingTranslationEnabled(): Boolean = prefs.getBoolean("streaming_translation", true)

    private fun isWorkBusy(): Boolean =
        inFlightUrls.isNotEmpty() || preloadInFlightUrls.isNotEmpty() || preloadJob?.isActive == true

    private fun updatePreloadCounters(preloadedUrls: List<String>) {
        if (!isAutoPretranslate()) {
            desiredPreloadUrls = emptyList()
            preloadTotalCount = 0
            preloadDoneCount = 0
            return
        }
        val snapshot = preloadedUrls.toList()
        desiredPreloadUrls = snapshot
        preloadTotalCount = snapshot.size
        preloadDoneCount = snapshot.count { isUrlDone(it) }
        val names = snapshot.joinToString(",") { InlineWebProtocol.shortLogName(it) }
        if (names != lastLoggedPreloadNames) {
            lastLoggedPreloadNames = names
            if (names.isNotEmpty()) {
                Log.d(TAG, "Inline [PRELOAD-QUEUE] cur=${InlineWebProtocol.shortLogName(currentDomCanonKey)} next=[$names]")
            }
        }
    }

    private fun isUrlDone(url: String): Boolean {
        if (url in preloadedDoneUrls) return true
        val canon = InlineWebProtocol.canonicalPageKey(url) ?: return false
        return canon in doneCanonKeys
    }

    private fun reconcilePreloadState(gen: Int) {
        if (!enabled || gen != generation.get()) return
        val allowOverlap = !isLocalGemmaPref()
        val combinedInFlight = if (preloadInFlightUrls.isEmpty()) inFlightUrls else (inFlightUrls + preloadInFlightUrls)
        when (
            InlineWebProtocol.evaluatePreloadRetarget(
                autoPretranslateEnabled = isAutoPretranslate(),
                preloadJobActive = preloadJob?.isActive == true,
                activePreloadUrl = activePreloadUrl,
                desiredPreloadUrls = desiredPreloadUrls,
                doneUrls = preloadedDoneUrls,
                failedUrls = failedUrls,
                inFlightUrls = combinedInFlight,
                allowOverlapWithInFlight = allowOverlap
            )
        ) {
            InlineWebProtocol.PreloadRetargetAction.NONE,
            InlineWebProtocol.PreloadRetargetAction.KEEP_RUNNING -> Unit
            InlineWebProtocol.PreloadRetargetAction.CANCEL_ONLY -> {
                cancelPreloadJob()
            }
            InlineWebProtocol.PreloadRetargetAction.CANCEL_AND_RESTART -> {
                if (domStage1Active.get()) return
                Log.d(TAG, "Retargeting preload queue after SPA page shift")
                cancelPreloadJob()
                startPreloadJob(gen)
            }
            InlineWebProtocol.PreloadRetargetAction.START_NEW -> {
                if (domStage1Active.get()) return
                startPreloadJob(gen)
            }
        }
    }

    private fun cancelPreloadLoopOnly() {
        preloadJob?.cancel()
        preloadJob = null
        activePreloadUrl?.let { clearItemProgress(it) }
        activePreloadUrl = null
    }

    private fun cancelPreloadJob() {
        cancelPreloadLoopOnly()
        preloadStage2Jobs.toList().forEach { it.cancel() }
    }

    private fun cancelJobs() {
        workerJob?.cancel()
        workerJob = null
        delayedScanJob?.cancel()
        delayedScanJob = null
        cancelPreloadJob()
        domStage1Active.set(false)
        inFlightJobs.toList().forEach { it.cancel() }
        inFlightJobs.clear()
        inFlightUrls.clear()
    }

    private fun scheduleDelayedScans() {
        delayedScanJob?.cancel()
        val gen = generation.get()
        delayedScanJob = scope.launch {
            for (waitMs in listOf(300L, 1200L, 3000L)) {
                delay(waitMs)
                if (!enabled || gen != generation.get()) return@launch
                if (workerJob?.isActive != true) {
                    startWorkerLoop(gen)
                }
            }
        }
    }

    private fun scheduleScan(delayMs: Long) {
        if (!enabled) return
        val gen = generation.get()
        if (workerJob?.isActive == true) return
        delayedScanJob?.cancel()
        delayedScanJob = scope.launch {
            delay(delayMs)
            if (!enabled || gen != generation.get()) return@launch
            startWorkerLoop(gen)
        }
    }

    private fun startWorkerLoop(gen: Int) {
        if (!enabled || gen != generation.get()) return
        workerJob?.cancel()
        workerJob = scope.launch {
            try {
                // Clear any stale 'queued' markers left behind by a paused/cancelled scan
                val initialWv = webViewProvider()
                if (initialWv != null && enabled && gen == generation.get()) {
                    evaluateJs(initialWv, InlineWebProtocol.RESET_QUEUED_JS)
                }

                while (enabled && gen == generation.get()) {
                    val webView = webViewProvider() ?: break
                    val pageUrl = webView.url ?: break
                    if (!pageUrl.startsWith("http://", true) && !pageUrl.startsWith("https://", true)) break
                    activePageUrl = pageUrl
                    val pageOrigin = InlineWebProtocol.originKeyOf(pageUrl)
                    if (pageOrigin == null) {
                        Log.w(TAG, "Inline worker aborted: unable to parse origin for page URL")
                        break
                    }
                    val pageHost = InlineWebProtocol.originHostOf(pageUrl) ?: "?"

                    val rawJson = evaluateJs(webView, InlineWebProtocol.SCAN_IMAGES_JS)
                    if (!enabled || gen != generation.get()) break
                    val unquoted = WebPageImageExtractor.unquoteJsResult(rawJson)
                    val scan = InlineWebProtocol.parseScanResultJson(unquoted)
                    if (scan.alignInfo.isNotEmpty()) {
                        Log.d(TAG, "Single-page align: ${scan.alignInfo}")
                    }
                    doneCount = scan.doneCount
                    totalCount = scan.totalCount
                    lastDomUpcomingUrls = scan.domUpcomingUrls
                    recordVisitedDomUrls(scan.domReferenceUrls, scan.domActiveUrl)
                    updatePreloadCounters(scan.preloadedUrls)

                    val next = scan.candidates.firstOrNull { it.url !in failedUrls && it.url !in inFlightUrls }
                    if (next == null) {
                        reconcilePreloadState(gen)
                        busy = isWorkBusy()
                        emitProgress()
                        break
                    }

                    // Check disk cache BEFORE preempting preload so flipping to an already-cached
                    // page applies immediately without killing in-flight work for the next page.
                    if (preloadJob?.isActive == true || preloadInFlightUrls.isNotEmpty()) {
                        val curPreload = activePreloadUrl
                        if (curPreload == next.url || next.url in preloadInFlightUrls) {
                            Log.d(TAG, "Visible page matches active preload -> waiting only for this page")
                            while (enabled && gen == generation.get() &&
                                ((preloadJob?.isActive == true && activePreloadUrl == next.url) || next.url in preloadInFlightUrls)
                            ) {
                                delay(80)
                            }
                            continue
                        }
                        val quickEngine = SharedPageTranslationEngine.acquire(appContext)
                        val quickKey = try {
                            val cfg = quickEngine.currentConfigSignature()
                            ReaderTranslationCache.buildKey(
                                imageUrl = next.url,
                                srcLang = cfg.srcLang,
                                tgtLang = cfg.tgtLang,
                                engine = cfg.engine,
                                inpaintEnabled = cfg.inpaintEnabled,
                                dilatePx = cfg.dilatePx,
                                speechFont = cfg.speechFont,
                                thoughtFont = cfg.thoughtFont,
                                bubbleDistinction = cfg.bubbleDistinction
                            )
                        } finally {
                            SharedPageTranslationEngine.release(closeWhenIdle = false)
                        }
                        val quickHit = withContext(Dispatchers.IO) { diskCache.getFile(quickKey) }
                        if (quickHit != null) {
                            Log.d(TAG, "Inline cache HIT (kept preload alive) ${next.mtId} key=${quickKey.take(10)}")
                            applyTranslatedKey(webView, pageUrl, pageOrigin, pageHost, next, quickKey, gen)
                            continue
                        }
                        Log.d(TAG, "Preempting background preload loop (keeping in-flight Stage 2) to prioritize ${next.mtId} file=${InlineWebProtocol.shortLogName(next.url)}")
                        cancelPreloadLoopOnly()
                    }

                    // Reserve a rolling network slot before preparing the next Bitmap so RAM stays strictly bounded
                    netSemaphore.acquire()
                    var slotTransferred = false
                    inFlightUrls.add(next.url)
                    busy = true
                    updateItemProgress(next.url, InlineWebProtocol.PROGRESS_FETCH_START)

                    try {
                        val ua = webView.settings.userAgentString ?: ""
                        // Scope cookies strictly to the image URL (never leak page cookies to third-party CDNs)
                        val cookie = if (next.url.startsWith("http://", true) || next.url.startsWith("https://", true)) {
                            cookieForUrl(next.url)
                        } else null

                        // Mark queued so concurrent scans don't re-pick this image while active
                        evaluateJs(webView, InlineWebProtocol.buildMarkStateJs(next.mtId, next.url, "queued"))

                        // Resolve same-origin blob: URLs (e.g. MangaDex) directly inside WebView memory
                        val effectiveCandidate = if (next.dataUrl.isNullOrBlank() && next.url.startsWith("blob:", ignoreCase = true)) {
                            val resolvedDataUrl = WebPageImageExtractor.resolveBlobToDataUrl(
                                webView = webView,
                                blobUrl = next.url,
                                mtId = next.mtId
                            )
                            if (resolvedDataUrl == null) {
                                Log.w(TAG, "Inline failed to resolve blob: image ${next.mtId}")
                                failedUrls.add(next.url)
                                inFlightUrls.remove(next.url)
                                clearItemProgress(next.url)
                                evaluateJs(webView, InlineWebProtocol.buildMarkStateJs(next.mtId, next.url, "error"))
                                continue
                            }
                            next.copy(dataUrl = resolvedDataUrl)
                        } else {
                            next
                        }

                        val engine = SharedPageTranslationEngine.acquire(appContext)
                        var engineTransferred = false
                        try {
                            val cfg = engine.currentConfigSignature()
                            val cacheKey = ReaderTranslationCache.buildKey(
                                imageUrl = effectiveCandidate.url,
                                srcLang = cfg.srcLang,
                                tgtLang = cfg.tgtLang,
                                engine = cfg.engine,
                                inpaintEnabled = cfg.inpaintEnabled,
                                dilatePx = cfg.dilatePx,
                                speechFont = cfg.speechFont,
                                thoughtFont = cfg.thoughtFont,
                                bubbleDistinction = cfg.bubbleDistinction
                            )

                            // Fast path: disk cache HIT applies immediately without occupying rolling slots
                            val existing = withContext(Dispatchers.IO) { diskCache.getFile(cacheKey) }
                            if (existing != null) {
                                Log.d(TAG, "Inline cache HIT ${next.mtId} key=${cacheKey.take(10)}")
                                updateItemProgress(next.url, InlineWebProtocol.PROGRESS_RENDER_DONE)
                                clearItemProgress(next.url)
                                inFlightUrls.remove(next.url)
                                applyTranslatedKey(webView, pageUrl, pageOrigin, pageHost, next, cacheKey, gen)
                                continue
                            }

                            if (gen != generation.get() || !enabled) {
                                inFlightUrls.remove(next.url)
                                clearItemProgress(next.url)
                                evaluateJs(webView, InlineWebProtocol.buildMarkStateJs(next.mtId, next.url, "idle"))
                                break
                            }

                            val srcBitmap = try {
                                withContext(Dispatchers.IO) {
                                    downloadOrDecode(effectiveCandidate, pageUrl, ua, cookie)
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (okErr: Throwable) {
                                if (effectiveCandidate.dataUrl.isNullOrBlank() && effectiveCandidate.url.startsWith("http", ignoreCase = true)) {
                                    Log.w(TAG, "OkHttp fetch failed for ${next.mtId}, trying WebView fallback: ${okErr.javaClass.simpleName}")
                                    val fallbackData = WebPageImageExtractor.resolveBlobToDataUrl(
                                        webView = webView,
                                        blobUrl = effectiveCandidate.url,
                                        allowHttpFallback = true,
                                        mtId = next.mtId
                                    ) ?: throw okErr
                                    withContext(Dispatchers.IO) {
                                        downloadOrDecode(effectiveCandidate.copy(dataUrl = fallbackData), pageUrl, ua, cookie)
                                    }
                                } else {
                                    throw okErr
                                }
                            }

                            // Stage 1 (ONNX only): Detect + OCR + Sort + Inpaint
                            domStage1Active.set(true)
                            val prepared = try {
                                SharedPageTranslationEngine.withPermit {
                                    if (!currentCoroutineContext().isActive || gen != generation.get() || !enabled) return@withPermit null
                                    engine.preparePage(srcBitmap, 0) { stageProgress ->
                                        if (gen == generation.get() && enabled) {
                                            updateItemProgress(next.url, stageProgress)
                                        }
                                    }
                                }
                            } catch (t: Throwable) {
                                if (!srcBitmap.isRecycled) srcBitmap.recycle()
                                throw t
                            } finally {
                                domStage1Active.set(false)
                            }

                            if (!currentCoroutineContext().isActive || gen != generation.get() || !enabled) {
                                prepared?.releaseResources()
                                if (!srcBitmap.isRecycled) srcBitmap.recycle()
                                inFlightUrls.remove(next.url)
                                clearItemProgress(next.url)
                                evaluateJs(webView, InlineWebProtocol.buildMarkStateJs(next.mtId, next.url, "idle"))
                                break
                            }

                            if (prepared == null) {
                                // Zero bubbles / zero valid text: cache original bitmap directly & swap immediately
                                try {
                                    withContext(Dispatchers.IO) {
                                        val baos = ByteArrayOutputStream(256 * 1024)
                                        srcBitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, baos)
                                        storeTranslatedBytes(cacheKey, pageOrigin, baos.toByteArray())
                                    }
                                } finally {
                                    if (!srcBitmap.isRecycled) srcBitmap.recycle()
                                }
                                updateItemProgress(next.url, InlineWebProtocol.PROGRESS_RENDER_DONE)
                                clearItemProgress(next.url)
                                inFlightUrls.remove(next.url)
                                applyTranslatedKey(webView, pageUrl, pageOrigin, pageHost, next, cacheKey, gen)
                                continue
                            }

                            // Stage 2 (Rolling background job): network translate + render + apply
                            // Launched on parent scope so cancelling/restarting workerJob never kills an in-flight Stage 2 job.
                            slotTransferred = true
                            engineTransferred = true
                            val stage2Job = scope.launch {
                                val pageStreamKeys = ArrayList<String>()
                                val streamDirty = AtomicBoolean(false)
                                val streamRenderJobRef = AtomicReference<Job?>(null)
                                try {
                                    val tTr0 = android.os.SystemClock.uptimeMillis()
                                    val enableStream = isStreamingTranslationEnabled() &&
                                        engine.supportsTrueStreaming() &&
                                        prepared.promptInputs.size > 1
                                    val partialLock = Any()
                                    val partialSnapshot = MutableList(prepared.promptInputs.size) { "" }
                                    val totalBubbles = prepared.promptInputs.size
                                    val streamRenderRunning = AtomicBoolean(false)
                                    var lastFrameSentMs = 0L

                                    val translations = SharedPageTranslationEngine.withNetworkOp {
                                        if (enableStream) {
                                            engine.translateTextsStreaming(prepared.promptInputs) { idx, text ->
                                                if (gen != generation.get() || !enabled) return@translateTextsStreaming
                                                if (idx !in partialSnapshot.indices || text.isBlank()) return@translateTextsStreaming
                                                val streamedCount: Int
                                                synchronized(partialLock) {
                                                    partialSnapshot[idx] = text
                                                    streamedCount = partialSnapshot.count { it.isNotEmpty() }
                                                }
                                                updateItemProgress(
                                                    next.url,
                                                    InlineWebProtocol.computeItemProgress(
                                                        stageBase = InlineWebProtocol.PROGRESS_INPAINT_DONE,
                                                        completedBubbles = streamedCount,
                                                        totalBubbles = totalBubbles,
                                                        stageEnd = InlineWebProtocol.PROGRESS_TRANSLATE_END
                                                    )
                                                )
                                                // Skip redundant partial render on the final bubble (finishPage renders & caches immediately)
                                                if (streamedCount >= totalBubbles) return@translateTextsStreaming

                                                streamDirty.set(true)
                                                // Coalesce rapid streaming bursts so we never block Gemini or waste O(N^2) CPU
                                                if (streamRenderRunning.compareAndSet(false, true)) {
                                                    val rJob = scope.launch {
                                                        try {
                                                            while (streamDirty.getAndSet(false) && gen == generation.get() && enabled) {
                                                                val now = android.os.SystemClock.uptimeMillis()
                                                                val waitMs = STREAM_MIN_FRAME_INTERVAL_MS - (now - lastFrameSentMs)
                                                                if (lastFrameSentMs > 0L && waitMs > 0L) {
                                                                    delay(waitMs)
                                                                }
                                                                if (gen != generation.get() || !enabled) break
                                                                val snapCopy: List<String>
                                                                val curCount: Int
                                                                synchronized(partialLock) {
                                                                    snapCopy = partialSnapshot.toList()
                                                                    curCount = snapCopy.count { it.isNotEmpty() }
                                                                }
                                                                if (curCount >= totalBubbles) break

                                                                val tFrame0 = android.os.SystemClock.uptimeMillis()
                                                                val partialBmp = withContext(Dispatchers.Default) {
                                                                    engine.renderPartialPage(prepared, snapCopy)
                                                                } ?: continue
                                                                val jpegBytes = try {
                                                                    withContext(Dispatchers.Default) {
                                                                        val baos = ByteArrayOutputStream(256 * 1024)
                                                                        partialBmp.compress(Bitmap.CompressFormat.JPEG, STREAM_JPEG_QUALITY, baos)
                                                                        baos.toByteArray()
                                                                    }
                                                                } finally {
                                                                    if (!partialBmp.isRecycled) partialBmp.recycle()
                                                                }
                                                                val frameMs = android.os.SystemClock.uptimeMillis() - tFrame0
                                                                lastFrameSentMs = android.os.SystemClock.uptimeMillis()

                                                                if (gen != generation.get() || !enabled) break
                                                                val liveWv = webViewProvider() ?: break
                                                                val frameKey = InlineWebProtocol.buildStreamFrameKey(cacheKey, streamSeq.incrementAndGet())
                                                                streamFrames[frameKey] = StreamFrame(pageOrigin, jpegBytes)
                                                                synchronized(pageStreamKeys) { pageStreamKeys.add(frameKey) }
                                                                val frameUrl = InlineWebProtocol.buildVirtualUrl(pageUrl, frameKey)
                                                                if (frameUrl != null) {
                                                                    val res = WebPageImageExtractor.unquoteJsResult(
                                                                        evaluateJs(
                                                                            liveWv,
                                                                            InlineWebProtocol.buildApplyImageJs(next.mtId, next.url, frameUrl, markDone = false)
                                                                        )
                                                                    )
                                                                    synchronized(pageStreamKeys) {
                                                                        while (pageStreamKeys.size > 2) {
                                                                            streamFrames.remove(pageStreamKeys.removeAt(0))
                                                                        }
                                                                    }
                                                                    Log.d(
                                                                        TAG,
                                                                        "Inline [STREAM] ${next.mtId} bubble $curCount/$totalBubbles " +
                                                                            "(${android.os.SystemClock.uptimeMillis() - tTr0}ms frame=${frameMs}ms) res=$res"
                                                                    )
                                                                }
                                                            }
                                                        } catch (e: CancellationException) {
                                                            throw e
                                                        } catch (_: Throwable) {
                                                        } finally {
                                                            streamRenderRunning.set(false)
                                                        }
                                                    }
                                                    streamRenderJobRef.set(rJob)
                                                }
                                            }
                                        } else {
                                            engine.translateTexts(prepared.promptInputs)
                                        }
                                    }
                                    val trMs = android.os.SystemClock.uptimeMillis() - tTr0
                                    // Ensure any in-flight partial frame finishes/cancels BEFORE finishPage or recycling bitmaps
                                    streamDirty.set(false)
                                    streamRenderJobRef.getAndSet(null)?.cancelAndJoin()
                                    if (gen != generation.get() || !enabled) return@launch

                                    val tFin0 = android.os.SystemClock.uptimeMillis()
                                    val rendered = withContext(Dispatchers.Default) {
                                        engine.finishPage(prepared, translations, trMs)
                                    }
                                    val tJpg0 = android.os.SystemClock.uptimeMillis()
                                    val jpegBytes: ByteArray
                                    try {
                                        jpegBytes = withContext(Dispatchers.IO) {
                                            val baos = ByteArrayOutputStream(256 * 1024)
                                            rendered.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, baos)
                                            baos.toByteArray()
                                        }
                                    } finally {
                                        if (!rendered.isRecycled) rendered.recycle()
                                    }
                                    val tPut0 = android.os.SystemClock.uptimeMillis()
                                    withContext(Dispatchers.IO) {
                                        storeTranslatedBytes(cacheKey, pageOrigin, jpegBytes)
                                    }
                                    val tDone = android.os.SystemClock.uptimeMillis()
                                    Log.d(
                                        TAG,
                                        "Inline [TIMING] ${next.mtId} render=${tJpg0 - tFin0}ms jpeg=${tPut0 - tJpg0}ms " +
                                            "cacheWrite=${tDone - tPut0}ms size=${jpegBytes.size / 1024}KB"
                                    )

                                    if (gen != generation.get() || !enabled) return@launch
                                    updateItemProgress(next.url, InlineWebProtocol.PROGRESS_RENDER_DONE)
                                    val liveWv = webViewProvider() ?: return@launch
                                    clearItemProgress(next.url)
                                    applyTranslatedKey(liveWv, pageUrl, pageOrigin, pageHost, next, cacheKey, gen)
                                    // Schedule cleanup on parent scope so netSemaphore releases immediately
                                    val toClean: List<String>
                                    synchronized(pageStreamKeys) {
                                        toClean = pageStreamKeys.toList()
                                        pageStreamKeys.clear()
                                    }
                                    if (toClean.isNotEmpty()) {
                                        scope.launch {
                                            delay(2000)
                                            toClean.forEach { streamFrames.remove(it) }
                                        }
                                    }
                                } catch (e: CancellationException) {
                                    if (gen == generation.get()) {
                                        webViewProvider()?.let { wv ->
                                            val js = InlineWebProtocol.buildMarkStateJs(next.mtId, next.url, "idle")
                                            wv.post { runCatching { wv.evaluateJavascript(js, null) } }
                                        }
                                    }
                                    throw e
                                } catch (e: Throwable) {
                                    Log.w(TAG, "Inline rolling Stage2 failed for ${next.mtId}: ${e.javaClass.simpleName}: ${e.message}")
                                    failedUrls.add(next.url)
                                    webViewProvider()?.let { wv ->
                                        evaluateJs(wv, InlineWebProtocol.buildMarkStateJs(next.mtId, next.url, "error"))
                                    }
                                } finally {
                                    streamDirty.set(false)
                                    streamRenderJobRef.getAndSet(null)?.let { j ->
                                        j.cancel()
                                        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                                            runCatching { j.join() }
                                        }
                                    }
                                    synchronized(pageStreamKeys) {
                                        pageStreamKeys.forEach { streamFrames.remove(it) }
                                        pageStreamKeys.clear()
                                    }
                                    prepared.releaseResources()
                                    if (!srcBitmap.isRecycled) srcBitmap.recycle()
                                    inFlightUrls.remove(next.url)
                                    clearItemProgress(next.url)
                                    SharedPageTranslationEngine.release(closeWhenIdle = false)
                                    netSemaphore.release()
                                    if (gen == generation.get()) {
                                        busy = isWorkBusy()
                                        emitProgress()
                                        if (enabled && inFlightUrls.isEmpty()) {
                                            scheduleScan(delayMs = 50)
                                        }
                                    }
                                }
                            }
                            inFlightJobs.add(stage2Job)
                            stage2Job.invokeOnCompletion { inFlightJobs.remove(stage2Job) }
                            if (engine.isLocalGemma()) {
                                // Keep local Gemma strictly sequential (avoid overlapping Stage 1 ONNX with local LLM inference)
                                stage2Job.join()
                            }
                        } finally {
                            if (!engineTransferred) {
                                SharedPageTranslationEngine.release(closeWhenIdle = false)
                            }
                        }
                    } catch (e: CancellationException) {
                        inFlightUrls.remove(next.url)
                        clearItemProgress(next.url)
                        throw e
                    } catch (e: Throwable) {
                        Log.w(TAG, "Inline rolling Stage1 failed for ${next.mtId}: ${e.javaClass.simpleName}: ${e.message}")
                        failedUrls.add(next.url)
                        inFlightUrls.remove(next.url)
                        clearItemProgress(next.url)
                        evaluateJs(webView, InlineWebProtocol.buildMarkStateJs(next.mtId, next.url, "error"))
                    } finally {
                        if (!slotTransferred) {
                            netSemaphore.release()
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "Inline worker stopped: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                if (gen == generation.get()) {
                    busy = isWorkBusy()
                    emitProgress()
                }
            }
        }
    }

    private suspend fun applyTranslatedKey(
        webView: WebView,
        pageUrl: String,
        pageOrigin: String,
        pageHost: String,
        next: InlineCandidate,
        cacheKey: String,
        gen: Int
    ) {
        if (gen != generation.get() || !enabled) return
        val virtualUrl = InlineWebProtocol.buildVirtualUrl(pageUrl, cacheKey)
        if (virtualUrl == null) {
            failedUrls.add(next.url)
            evaluateJs(webView, InlineWebProtocol.buildMarkStateJs(next.mtId, next.url, "error"))
            return
        }
        allowedKeys[cacheKey] = pageOrigin
        putUrlMapping(next.url, cacheKey)
        val applyRes = WebPageImageExtractor.unquoteJsResult(
            evaluateJs(webView, InlineWebProtocol.buildApplyImageJs(next.mtId, next.url, virtualUrl))
        )
        if (applyRes == "applied") {
            if (doneCount < totalCount) doneCount++
            Log.i(TAG, "Inline [ROLL] replaced ${next.mtId} ($doneCount/$totalCount, inFlight=${inFlightUrls.size}) host=$pageHost file=${InlineWebProtocol.shortLogName(next.url)} key=${cacheKey.take(10)}")
        } else {
            Log.d(TAG, "Inline apply skipped for ${next.mtId}: result=$applyRes")
        }
        registerPreloadedTranslation(webView, pageUrl, pageOrigin, next.url, cacheKey)
        emitProgress()
    }

    /**
     * Publishes a completed/cached translation into both Layer 1 (JS `MutationObserver` map +
     * pre-decoded `Image.decode()`) and Layer 2 (`shouldInterceptRequest` map) so flipping to
     * that page displays Vietnamese immediately on Frame 1 with zero raw-image flash.
     */
    private fun registerPreloadedTranslation(
        webView: WebView,
        pageUrl: String,
        pageOrigin: String,
        origUrl: String,
        cacheKey: String
    ) {
        if (!enabled) return
        val normOrig = InlineWebProtocol.normalizeOriginalImageUrl(origUrl) ?: return
        val virtualUrl = InlineWebProtocol.buildVirtualUrl(pageUrl, cacheKey) ?: return
        allowedKeys[cacheKey] = pageOrigin
        putUrlMapping(normOrig, cacheKey)
        markCanonDone(normOrig)
        val js = InlineWebProtocol.buildRegisterTranslatedJs(normOrig, virtualUrl)
        webView.post {
            if (enabled) {
                runCatching { webView.evaluateJavascript(js, null) }
            }
        }
    }

    private fun downloadOrDecode(
        candidate: InlineCandidate,
        pageUrl: String,
        userAgent: String,
        cookieHeader: String?
    ): Bitmap {
        val bytes = if (!candidate.dataUrl.isNullOrBlank()) {
            val marker = ";base64,"
            val idx = candidate.dataUrl.indexOf(marker, ignoreCase = true)
            if (idx < 0) {
                throw IllegalStateException("Unsupported non-base64 data URL")
            }
            val b64 = candidate.dataUrl.substring(idx + marker.length)
            if (!InlineWebProtocol.isBase64WithinLimit(b64.length)) {
                throw IllegalStateException("Inline base64 image exceeds size limit (${b64.length} chars)")
            }
            Base64.decode(b64, Base64.DEFAULT)
        } else {
            BrowserNetworkManager.fetchBytes(
                url = candidate.url,
                referer = pageUrl,
                userAgent = userAgent,
                cookieHeader = cookieHeader
            )
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw IllegalStateException("Response is not a decodable image")
        }
        var sample = InlineWebProtocol.computeSafeSampleSize(bounds.outWidth, bounds.outHeight)
        var lastOom: OutOfMemoryError? = null
        while (sample <= 64) {
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            try {
                return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                    ?: throw IllegalStateException("Failed decoding inline image")
            } catch (oom: OutOfMemoryError) {
                lastOom = oom
                Log.w(TAG, "OOM decoding inline image (${bounds.outWidth}x${bounds.outHeight}) at sample=$sample, retrying")
                sample *= 2
            }
        }
        throw IllegalStateException("Out of memory decoding inline image", lastOom)
    }

    private fun resetQueuedImages() {
        val webView = webViewProvider() ?: return
        webView.post {
            runCatching {
                webView.evaluateJavascript(InlineWebProtocol.RESET_QUEUED_JS, null)
            }
        }
    }

    private fun restoreOriginalImages(onDone: (() -> Unit)? = null) {
        val webView = webViewProvider() ?: run { onDone?.invoke(); return }
        webView.post {
            runCatching {
                webView.evaluateJavascript(InlineWebProtocol.RESTORE_ALL_JS) { raw ->
                    Log.d(TAG, "Restored ${raw?.trim() ?: "0"} inline image(s) to original")
                    onDone?.invoke()
                }
            }.onFailure {
                onDone?.invoke()
            }
        }
    }

    /**
     * Background pre-translator for Resource-Timing preloaded sibling pages (e.g. nhentai "preload 5 pages")
     * that aren't mounted as `<img>` in the DOM. Saves translated pages straight into [diskCache] so
     * flipping to the next page is an instant cache HIT.
     *
     * For API engines (`!isLocalGemma`), overlaps Stage 1 (Detect/OCR/Inpaint) of page `i+1` directly
     * with Stage 2 (API translation) of page `i` under the shared 2-slot [netSemaphore] bound.
     * For local Gemma (`LOCAL_GEMMA4`), executes strictly sequentially as before.
     */
    private fun startPreloadJob(gen: Int) {
        if (currentTabIncognito) return
        if (!enabled || gen != generation.get() || !isAutoPretranslate() || preloadJob?.isActive == true || domStage1Active.get()) return
        if (isLocalGemmaPref() && inFlightUrls.isNotEmpty()) return
        InlineWebProtocol.nextPreloadCandidate(
            desiredPreloadUrls = desiredPreloadUrls,
            doneUrls = preloadedDoneUrls,
            failedUrls = failedUrls,
            inFlightUrls = inFlightUrls + preloadInFlightUrls
        ) ?: return

        preloadJob = scope.launch {
            val myJob = coroutineContext[Job]
            try {
                while (enabled && gen == generation.get()) {
                    if (!isAutoPretranslate() || domStage1Active.get()) break
                    if (isLocalGemmaPref() && inFlightUrls.isNotEmpty()) break
                    val targetUrl = InlineWebProtocol.nextPreloadCandidate(
                        desiredPreloadUrls = desiredPreloadUrls,
                        doneUrls = preloadedDoneUrls,
                        failedUrls = failedUrls,
                        inFlightUrls = inFlightUrls + preloadInFlightUrls
                    ) ?: break

                    // Deduplicate across numbered CDN mirror shards (e.g. i3 vs i4)
                    if (isUrlDone(targetUrl)) {
                        preloadedDoneUrls.add(targetUrl)
                        preloadDoneCount = desiredPreloadUrls.count { isUrlDone(it) }
                        continue
                    }

                    // Fast cache check BEFORE acquiring a rolling slot so cached pages apply instantaneously
                    val quickEngine = SharedPageTranslationEngine.acquire(appContext)
                    val cacheKey = try {
                        val cfg = quickEngine.currentConfigSignature()
                        ReaderTranslationCache.buildKey(
                            imageUrl = targetUrl,
                            srcLang = cfg.srcLang,
                            tgtLang = cfg.tgtLang,
                            engine = cfg.engine,
                            inpaintEnabled = cfg.inpaintEnabled,
                            dilatePx = cfg.dilatePx,
                            speechFont = cfg.speechFont,
                            thoughtFont = cfg.thoughtFont,
                            bubbleDistinction = cfg.bubbleDistinction
                        )
                    } finally {
                        SharedPageTranslationEngine.release(closeWhenIdle = false)
                    }
                    val existing = withContext(Dispatchers.IO) { diskCache.getFile(cacheKey) }
                    if (existing != null) {
                        preloadedDoneUrls.add(targetUrl)
                        preloadDoneCount = desiredPreloadUrls.count { it in preloadedDoneUrls }
                        clearItemProgress(targetUrl)
                        val liveWvHit = webViewProvider()
                        val livePageUrl = liveWvHit?.url?.takeIf { it.startsWith("http", true) }
                            ?: activePageUrl.takeIf { it.startsWith("http", true) }
                        val preloadOrigin = InlineWebProtocol.originKeyOf(livePageUrl)
                        if (livePageUrl != null && preloadOrigin != null && liveWvHit != null) {
                            registerPreloadedTranslation(liveWvHit, livePageUrl, preloadOrigin, targetUrl, cacheKey)
                        }
                        Log.d(TAG, "Inline [PRELOAD] cache HIT ($preloadDoneCount/$preloadTotalCount) key=${cacheKey.take(10)}")
                        emitProgress()
                        continue
                    }

                    // Reserve a rolling pipeline slot (max 2 bitmaps/pages across DOM + preload combined)
                    netSemaphore.acquire()
                    var slotTransferred = false
                    var engineTransferred = false
                    var bitmapTransferred = false
                    var srcBitmap: Bitmap? = null
                    var engine: PageTranslationEngine? = null
                    var acquired = false

                    try {
                        if (!currentCoroutineContext().isActive || !enabled || gen != generation.get() || !isAutoPretranslate() || domStage1Active.get()) break
                        if (isLocalGemmaPref() && inFlightUrls.isNotEmpty()) break
                        // Re-validate after waiting on netSemaphore so SPA jumps to cached pages never waste API calls
                        if (targetUrl !in desiredPreloadUrls) continue
                        if (targetUrl in preloadedDoneUrls || targetUrl in failedUrls || targetUrl in inFlightUrls || targetUrl in preloadInFlightUrls) {
                            continue
                        }

                        activePreloadUrl = targetUrl
                        preloadInFlightUrls.add(targetUrl)
                        busy = true
                        updateItemProgress(targetUrl, InlineWebProtocol.PROGRESS_FETCH_START)

                        val liveWv = webViewProvider() ?: break
                        val ua = liveWv.settings.userAgentString ?: ""
                        val refererUrl = liveWv.url?.takeIf { it.startsWith("http", true) }
                            ?: activePageUrl.takeIf { it.startsWith("http", true) }
                            ?: ""
                        val cookie = cookieForUrl(targetUrl)
                        val cand = InlineCandidate(mtId = "preload", url = targetUrl)

                        srcBitmap = try {
                            withContext(Dispatchers.IO) {
                                downloadOrDecode(cand, refererUrl, ua, cookie)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (okErr: Throwable) {
                            val fallbackData = WebPageImageExtractor.resolveBlobToDataUrl(
                                webView = liveWv,
                                blobUrl = targetUrl,
                                allowHttpFallback = true,
                                mtId = "preload"
                            ) ?: throw okErr
                            withContext(Dispatchers.IO) {
                                downloadOrDecode(cand.copy(dataUrl = fallbackData), refererUrl, ua, cookie)
                            }
                        }

                        val eng = SharedPageTranslationEngine.acquire(appContext)
                        engine = eng
                        acquired = true
                        val bmp = srcBitmap

                        val prepared = SharedPageTranslationEngine.withPermit {
                            if (!currentCoroutineContext().isActive || gen != generation.get() || !enabled || !isAutoPretranslate()) return@withPermit null
                            eng.preparePage(bmp, 0) { stageProgress ->
                                if (gen == generation.get() && enabled) {
                                    updateItemProgress(targetUrl, stageProgress)
                                }
                            }
                        }
                        if (!currentCoroutineContext().isActive || gen != generation.get() || !enabled || !isAutoPretranslate()) {
                            prepared?.releaseResources()
                            break
                        }

                        if (prepared == null) {
                            withContext(Dispatchers.IO) {
                                val baos = ByteArrayOutputStream(256 * 1024)
                                bmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, baos)
                                val activeOrig = InlineWebProtocol.originKeyOf(activePageUrl)
                                storeTranslatedBytes(cacheKey, activeOrig, baos.toByteArray())
                            }
                            updateItemProgress(targetUrl, InlineWebProtocol.PROGRESS_RENDER_DONE)
                            preloadedDoneUrls.add(targetUrl)
                            preloadDoneCount = desiredPreloadUrls.count { it in preloadedDoneUrls }
                            clearItemProgress(targetUrl)
                            val liveWvDone = webViewProvider()
                            val livePageUrl = liveWvDone?.url?.takeIf { it.startsWith("http", true) }
                                ?: activePageUrl.takeIf { it.startsWith("http", true) }
                            val preloadOrigin = InlineWebProtocol.originKeyOf(livePageUrl)
                            if (livePageUrl != null && preloadOrigin != null && liveWvDone != null) {
                                registerPreloadedTranslation(liveWvDone, livePageUrl, preloadOrigin, targetUrl, cacheKey)
                            }
                            Log.i(
                                TAG,
                                "Inline [PRELOAD] cached (${doneCount + preloadDoneCount}/${totalCount + preloadTotalCount}) " +
                                    "host=${InlineWebProtocol.originHostOf(targetUrl) ?: "?"} key=${cacheKey.take(10)}"
                            )
                            emitProgress()
                            continue
                        }

                        // Reusable Stage 2 block (runs inline for LOCAL_GEMMA4, or overlapping on scope for API engines)
                        suspend fun runPreloadStage2() {
                            try {
                                if (gen != generation.get() || !enabled) return
                                val tTr0 = android.os.SystemClock.uptimeMillis()
                                val totalBubbles = prepared.promptInputs.size
                                val doneBubbles = ConcurrentHashMap.newKeySet<Int>()
                                val translations = SharedPageTranslationEngine.withNetworkOp {
                                    if (isStreamingTranslationEnabled() && eng.supportsTrueStreaming() && totalBubbles > 1) {
                                        eng.translateTextsStreaming(prepared.promptInputs) { idx, text ->
                                            if (gen == generation.get() && enabled && idx in 0 until totalBubbles && text.isNotBlank()) {
                                                if (doneBubbles.add(idx)) {
                                                    updateItemProgress(
                                                        targetUrl,
                                                        InlineWebProtocol.computeItemProgress(
                                                            stageBase = InlineWebProtocol.PROGRESS_INPAINT_DONE,
                                                            completedBubbles = doneBubbles.size,
                                                            totalBubbles = totalBubbles,
                                                            stageEnd = InlineWebProtocol.PROGRESS_TRANSLATE_END
                                                        )
                                                    )
                                                }
                                            }
                                        }
                                    } else {
                                        eng.translateTexts(prepared.promptInputs)
                                    }
                                }
                                val trMs = android.os.SystemClock.uptimeMillis() - tTr0
                                if (gen != generation.get() || !enabled) return

                                val tFin0 = android.os.SystemClock.uptimeMillis()
                                val rendered = withContext(Dispatchers.Default) {
                                    eng.finishPage(prepared, translations, trMs)
                                }
                                val tJpg0 = android.os.SystemClock.uptimeMillis()
                                val jpegBytes: ByteArray
                                try {
                                    jpegBytes = withContext(Dispatchers.IO) {
                                        val baos = ByteArrayOutputStream(256 * 1024)
                                        rendered.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, baos)
                                        baos.toByteArray()
                                    }
                                } finally {
                                    if (!rendered.isRecycled) rendered.recycle()
                                }
                                val tPut0 = android.os.SystemClock.uptimeMillis()
                                withContext(Dispatchers.IO) {
                                    val activeOrig = InlineWebProtocol.originKeyOf(activePageUrl)
                                    storeTranslatedBytes(cacheKey, activeOrig, jpegBytes)
                                }
                                val tDone = android.os.SystemClock.uptimeMillis()
                                Log.d(
                                    TAG,
                                    "Inline [PRELOAD-TIMING] render=${tJpg0 - tFin0}ms jpeg=${tPut0 - tJpg0}ms " +
                                        "cacheWrite=${tDone - tPut0}ms size=${jpegBytes.size / 1024}KB"
                                )

                                updateItemProgress(targetUrl, InlineWebProtocol.PROGRESS_RENDER_DONE)
                                preloadedDoneUrls.add(targetUrl)
                                preloadDoneCount = desiredPreloadUrls.count { it in preloadedDoneUrls }
                                clearItemProgress(targetUrl)
                                val liveWvDone = webViewProvider()
                                val livePageUrl = liveWvDone?.url?.takeIf { it.startsWith("http", true) }
                                    ?: activePageUrl.takeIf { it.startsWith("http", true) }
                                val preloadOrigin = InlineWebProtocol.originKeyOf(livePageUrl)
                                if (livePageUrl != null && preloadOrigin != null && liveWvDone != null) {
                                    registerPreloadedTranslation(liveWvDone, livePageUrl, preloadOrigin, targetUrl, cacheKey)
                                }
                                markCanonDone(targetUrl)
                                preloadDoneCount = desiredPreloadUrls.count { isUrlDone(it) }
                                val shiftedToVisible = targetUrl !in desiredPreloadUrls
                                if (shiftedToVisible) {
                                    // User flipped onto this page while it was preloading: reflect 1/1 immediately instead of flashing 0/5
                                    if (doneCount == 0 && totalCount > 0) doneCount = 1
                                    Log.i(
                                        TAG,
                                        "Inline [PRELOAD] active page ready (${doneCount + preloadDoneCount}/${totalCount + preloadTotalCount}) " +
                                            "host=${InlineWebProtocol.originHostOf(targetUrl) ?: "?"} file=${InlineWebProtocol.shortLogName(targetUrl)} key=${cacheKey.take(10)}"
                                    )
                                } else {
                                    Log.i(
                                        TAG,
                                        "Inline [PRELOAD] cached (${doneCount + preloadDoneCount}/${totalCount + preloadTotalCount}) " +
                                            "host=${InlineWebProtocol.originHostOf(targetUrl) ?: "?"} file=${InlineWebProtocol.shortLogName(targetUrl)} key=${cacheKey.take(10)}"
                                    )
                                }
                                emitProgress()
                                if (shiftedToVisible) scheduleScan(delayMs = 20)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                Log.w(TAG, "Inline [PRELOAD] failed host=${InlineWebProtocol.originHostOf(targetUrl) ?: "?"}: ${e.javaClass.simpleName}: ${e.message}")
                                failedUrls.add(targetUrl)
                            } finally {
                                prepared.releaseResources()
                                if (!bmp.isRecycled) bmp.recycle()
                                preloadInFlightUrls.remove(targetUrl)
                                clearItemProgress(targetUrl)
                                SharedPageTranslationEngine.release(closeWhenIdle = false)
                                netSemaphore.release()
                                if (gen == generation.get()) {
                                    busy = isWorkBusy()
                                    emitProgress()
                                }
                            }
                        }

                        if (eng.isLocalGemma()) {
                            // Local Gemma: stay strictly sequential (wait for LLM + render before next OCR)
                            slotTransferred = true
                            engineTransferred = true
                            bitmapTransferred = true
                            runPreloadStage2()
                        } else {
                            // API engine: hand Stage 2 off so loop immediately starts OCR for the next page
                            slotTransferred = true
                            engineTransferred = true
                            bitmapTransferred = true
                            if (activePreloadUrl == targetUrl) activePreloadUrl = null
                            val stage2Job = scope.launch {
                                var wasCancelled = false
                                try {
                                    runPreloadStage2()
                                } catch (e: CancellationException) {
                                    wasCancelled = true
                                    throw e
                                } finally {
                                    if (!wasCancelled && gen == generation.get() && enabled && isAutoPretranslate()) {
                                        reconcilePreloadState(gen)
                                    }
                                }
                            }
                            preloadStage2Jobs.add(stage2Job)
                            stage2Job.invokeOnCompletion { preloadStage2Jobs.remove(stage2Job) }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        Log.w(TAG, "Inline [PRELOAD] failed host=${InlineWebProtocol.originHostOf(targetUrl) ?: "?"}: ${e.javaClass.simpleName}: ${e.message}")
                        failedUrls.add(targetUrl)
                    } finally {
                        if (!bitmapTransferred) {
                            srcBitmap?.let { if (!it.isRecycled) it.recycle() }
                        }
                        if (!slotTransferred) {
                            preloadInFlightUrls.remove(targetUrl)
                            clearItemProgress(targetUrl)
                        }
                        if (!engineTransferred && acquired && engine != null) {
                            SharedPageTranslationEngine.release(closeWhenIdle = false)
                        }
                        if (!slotTransferred) {
                            netSemaphore.release()
                        }
                        if (preloadJob === myJob && activePreloadUrl == targetUrl) {
                            activePreloadUrl = null
                        }
                    }
                }
            } finally {
                val otherPreload = preloadJob
                val otherPreloadActive = otherPreload != null && otherPreload !== myJob && otherPreload.isActive
                if (otherPreload === myJob) {
                    activePreloadUrl = null
                    preloadJob = null
                }
                if (gen == generation.get()) {
                    busy = inFlightUrls.isNotEmpty() || preloadInFlightUrls.isNotEmpty() || otherPreloadActive
                    emitProgress()
                }
            }
        }
    }

    private fun updateItemProgress(url: String, progress: Float) {
        val clamped = InlineWebProtocol.clampProgress(progress)
        var changed = false
        perItemProgress.compute(url) { _, prev ->
            val next = if (prev == null) clamped else maxOf(prev, clamped)
            if (prev == null || abs(next - prev) >= 0.005f || (next >= 1f && prev < 1f)) {
                changed = true
            }
            next
        }
        if (changed) emitProgress()
    }

    private fun clearItemProgress(url: String) {
        perItemProgress.remove(url)
    }

    private fun emitProgress() {
        val itemProgress = InlineWebProtocol.aggregateItemProgress(perItemProgress)

        // Compute centered 5-slot strip: [prev2, prev1, current, next1, next2]
        val curCanon = currentDomCanonKey
        val previousCanonKeys: Set<String>
        val prevDoneCount = if (curCanon != null) {
            synchronized(visitedHistoryLock) {
                val idx = visitedHistory.indexOf(curCanon)
                if (idx > 0) {
                    val prevSet = HashSet<String>(idx)
                    var cnt = 0
                    for (i in 0 until idx) {
                        val k = visitedHistory[i]
                        prevSet.add(k)
                        if (k in doneCanonKeys) cnt++
                    }
                    previousCanonKeys = prevSet
                    cnt.coerceAtMost(2)
                } else {
                    previousCanonKeys = emptySet()
                    0
                }
            }
        } else {
            previousCanonKeys = emptySet()
            0
        }

        val currentReady = (curCanon != null && curCanon in doneCanonKeys) ||
            (totalCount > 0 && doneCount >= totalCount)
        val currentProgress = if (currentReady) {
            1f
        } else {
            val domInFlightProg = InlineWebProtocol.aggregateItemProgress(
                perItemProgress.filterKeys { it in inFlightUrls }
            )
            if (domInFlightProg > 0f) domInFlightProg else itemProgress
        }

        val upcomingList = InlineWebProtocol.resolveUpcomingStripUrls(
            desiredPreloadUrls = desiredPreloadUrls,
            domUpcomingUrls = lastDomUpcomingUrls,
            currentCanonKey = curCanon,
            previousCanonKeys = previousCanonKeys,
            maxCount = 2
        )
        val u0 = upcomingList.getOrNull(0)
        val u1 = upcomingList.getOrNull(1)
        val next1Ready = u0 != null && isUrlDone(u0)
        val next1Prog = when {
            next1Ready -> 1f
            u0 != null && (perItemProgress[u0] != null || u0 in inFlightUrls || u0 in preloadInFlightUrls || u0 == activePreloadUrl) ->
                perItemProgress[u0] ?: 0f
            else -> 0f
        }
        val next2Ready = u1 != null && isUrlDone(u1)
        val next2Prog = when {
            next2Ready -> 1f
            u1 != null && (perItemProgress[u1] != null || u1 in inFlightUrls || u1 in preloadInFlightUrls || u1 == activePreloadUrl) ->
                perItemProgress[u1] ?: 0f
            else -> 0f
        }
        val stripSlots = InlineWebProtocol.buildCenteredStripSlotsExact(
            prevDoneCount = prevDoneCount,
            currentReady = currentReady,
            currentProgress = currentProgress,
            next1Ready = next1Ready,
            next1Progress = next1Prog,
            next2Ready = next2Ready,
            next2Progress = next2Prog
        )
        onProgress(enabled, doneCount + preloadDoneCount, totalCount + preloadTotalCount, busy, itemProgress, stripSlots)
    }

    private suspend fun evaluateJs(webView: WebView, script: String): String =
        kotlinx.coroutines.withTimeoutOrNull(JS_EVAL_TIMEOUT_MS) {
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
                cont.invokeOnCancellation {
                    webView.removeCallbacks(runnable)
                }
                if (!webView.post(runnable) && cont.isActive) {
                    cont.resume("")
                }
            }
        } ?: ""
}
