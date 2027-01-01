package com.mangatranslator.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InlineWebProtocolTest {

    private val validKey = "a1b2c3d4".repeat(8) // 64 lowercase hex chars

    @Test
    fun isValidCacheKey_strictlyRequires64LowerHex() {
        assertTrue(InlineWebProtocol.isValidCacheKey(validKey))
        assertFalse(InlineWebProtocol.isValidCacheKey(validKey.uppercase()))
        assertFalse(InlineWebProtocol.isValidCacheKey(validKey.dropLast(1)))
        assertFalse(InlineWebProtocol.isValidCacheKey(validKey + "a"))
        assertFalse(InlineWebProtocol.isValidCacheKey("z".repeat(64)))
        assertFalse(InlineWebProtocol.isValidCacheKey("../" + validKey.drop(3)))
    }

    @Test
    fun buildAndExtractVirtualUrl_roundTripsAndRejectsTampering() {
        val url = InlineWebProtocol.buildVirtualUrl("https://manga.example/ch/1?foo=bar", validKey)
        assertEquals("https://manga.example/__mt_translated__/$validKey.jpg", url)
        assertEquals(validKey, InlineWebProtocol.extractCacheKeyFromVirtualUrl(url))

        val withPort = InlineWebProtocol.buildVirtualUrl("http://127.0.0.1:8080/read", validKey)
        assertEquals("http://127.0.0.1:8080/__mt_translated__/$validKey.jpg", withPort)
        assertEquals(validKey, InlineWebProtocol.extractCacheKeyFromVirtualUrl(withPort))

        // Unicode / special chars in page URLs must not crash or return null
        val unicodeUrl = InlineWebProtocol.buildVirtualUrl("https://manga.example/truyện/chương-1?tag=a|b", validKey)
        assertEquals("https://manga.example/__mt_translated__/$validKey.jpg", unicodeUrl)
        assertEquals(validKey, InlineWebProtocol.extractCacheKeyFromVirtualUrl(unicodeUrl))

        val ipv6Url = InlineWebProtocol.buildVirtualUrl("http://[::1]:8080/read", validKey)
        assertEquals("http://[::1]:8080/__mt_translated__/$validKey.jpg", ipv6Url)
        assertEquals(validKey, InlineWebProtocol.extractCacheKeyFromVirtualUrl(ipv6Url))

        assertNull(InlineWebProtocol.buildVirtualUrl("file:///sdcard/a.html", validKey))
        assertNull(InlineWebProtocol.buildVirtualUrl("https://manga.example/ch/1", "bad-key"))

        // Reject query/fragment/traversal/backslash/percent-encoded/wrong prefix/uppercase/extra path segment
        assertNull(InlineWebProtocol.extractCacheKeyFromVirtualUrl("$url?x=1"))
        assertNull(InlineWebProtocol.extractCacheKeyFromVirtualUrl("$url#frag"))
        assertNull(InlineWebProtocol.extractCacheKeyFromVirtualUrl("https://manga.example/__mt_translated__/../$validKey.jpg"))
        assertNull(InlineWebProtocol.extractCacheKeyFromVirtualUrl("https://manga.example/__mt_translated__/\\$validKey.jpg"))
        assertNull(InlineWebProtocol.extractCacheKeyFromVirtualUrl("https://manga.example/__mt_translated__/%61${validKey.drop(1)}.jpg"))
        assertNull(InlineWebProtocol.extractCacheKeyFromVirtualUrl("https://manga.example/__mt_translated__/sub/$validKey.jpg"))
        assertNull(InlineWebProtocol.extractCacheKeyFromVirtualUrl("https://manga.example/__mt_translated__/${validKey.uppercase()}.jpg"))
        assertNull(InlineWebProtocol.extractCacheKeyFromVirtualUrl("https://manga.example/other/$validKey.jpg"))
        assertNull(InlineWebProtocol.extractCacheKeyFromVirtualUrl("https://manga.example/__mt_translated__/$validKey.png"))
        assertNull(InlineWebProtocol.extractCacheKeyFromVirtualUrl("javascript:alert(1)"))
    }

    @Test
    fun originKeyOf_distinguishesSchemeAndPortAndNormalizesDefaults() {
        assertEquals("https://manga.example:443", InlineWebProtocol.originKeyOf("https://MANGA.EXAMPLE/ch/1"))
        assertEquals("https://manga.example:443", InlineWebProtocol.originKeyOf("https://manga.example:443/truyện/1"))
        assertEquals("http://manga.example:80", InlineWebProtocol.originKeyOf("http://manga.example/"))
        assertFalse(
            InlineWebProtocol.originKeyOf("http://manga.example:8080/a") ==
                InlineWebProtocol.originKeyOf("http://manga.example:9090/a")
        )
        assertFalse(
            InlineWebProtocol.originKeyOf("http://manga.example:8080/a") ==
                InlineWebProtocol.originKeyOf("https://manga.example:8080/a")
        )
        assertNull(InlineWebProtocol.originKeyOf("file:///tmp/a.html"))
        assertNull(InlineWebProtocol.originKeyOf("data:image/png;base64,abc"))
    }

    @Test
    fun sharedEngineLifecycle_defersCloseWhileOpInFlight() {
        val lifecycle = SharedEngineLifecycle()
        lifecycle.onAcquire()
        lifecycle.onOpStart()

        // Destroying the activity mid-inference must NOT close the engine immediately
        assertFalse(lifecycle.onRelease(closeWhenIdle = true))
        assertFalse(lifecycle.onCloseIfIdle())

        // Once the in-flight op finishes, pending close triggers immediately
        assertTrue(lifecycle.onOpFinish())

        // Re-acquiring before an in-flight op finishes cancels the pending close
        lifecycle.onAcquire()
        lifecycle.onOpStart()
        assertFalse(lifecycle.onRelease(closeWhenIdle = true))
        lifecycle.onAcquire()
        assertFalse(lifecycle.onOpFinish())
        assertTrue(lifecycle.onRelease(closeWhenIdle = true))
    }

    @Test
    fun resetAndRestoreScripts_clearQueuedAndErrorStates() {
        assertTrue(InlineWebProtocol.RESET_QUEUED_JS.contains("data-mt-state=\"queued\""))
        assertTrue(InlineWebProtocol.RESET_QUEUED_JS.contains("removeAttribute('data-mt-target-url')"))
        assertTrue(InlineWebProtocol.RESTORE_ALL_JS.contains("img[data-mt-state]"))
        assertTrue(InlineWebProtocol.RESTORE_ALL_JS.contains("removeAttribute('data-mt-target-url')"))
    }

    @Test
    fun originHostOf_handlesHttpAndRejectsOtherSchemes() {
        assertEquals("manga.example", InlineWebProtocol.originHostOf("https://MANGA.EXAMPLE:443/ch/1"))
        assertEquals("localhost", InlineWebProtocol.originHostOf("http://localhost:3000/"))
        assertNull(InlineWebProtocol.originHostOf("data:image/png;base64,abc"))
        assertNull(InlineWebProtocol.originHostOf("file:///tmp/a.html"))
        assertNull(InlineWebProtocol.originHostOf(""))
        assertNull(InlineWebProtocol.originHostOf(null))
    }

    @Test
    fun parseCandidatesJson_filtersNoiseAndSortsByViewportPriority() {
        val raw = """
            {
              "viewportH": 800,
              "doneCount": 2,
              "totalCount": 6,
              "candidates": [
                {"mtId": "mt_above", "url": "https://cdn.example/p1.jpg", "width": 800, "height": 1200, "top": -1300, "bottom": -100},
                {"mtId": "mt_tiny", "url": "https://cdn.example/icon.png", "width": 48, "height": 48, "top": 10, "bottom": 58},
                {"mtId": "mt_banner", "url": "https://cdn.example/ad.jpg", "width": 1200, "height": 100, "top": 20, "bottom": 120},
                {"mtId": "mt_virtual", "url": "https://manga.example/__mt_translated__/$validKey.jpg", "width": 800, "height": 1200, "top": 0, "bottom": 800},
                {"mtId": "mt_below_far", "url": "https://cdn.example/p4.jpg", "width": 800, "height": 1200, "top": 2100, "bottom": 3300},
                {"mtId": "mt_visible", "url": "https://cdn.example/p2.jpg", "width": 800, "height": 1200, "top": 100, "bottom": 1300},
                {"mtId": "mt_below_near", "url": "https://cdn.example/p3.jpg", "width": 800, "height": 1200, "top": 950, "bottom": 2150},
                {"mtId": "mt_data", "url": "data:image/png;base64,AAAA", "dataUrl": "data:image/png;base64,AAAA", "width": 600, "height": 900, "top": 400, "bottom": 1300},
                {"mtId": "mt_bad_scheme", "url": "ftp://cdn.example/123", "width": 800, "height": 1200, "top": 200, "bottom": 1400}
              ]
            }
        """.trimIndent()

        val (done, total, sorted) = InlineWebProtocol.parseCandidatesJson(raw)
        assertEquals(2, done)
        assertEquals(6, total)
        assertEquals(listOf("mt_visible", "mt_data", "mt_below_near", "mt_below_far", "mt_above"), sorted.map { it.mtId })
    }

    @Test
    fun parseCandidatesJson_handlesMalformedInputSafely() {
        val (done, total, list) = InlineWebProtocol.parseCandidatesJson("{not-json")
        assertEquals(0, done)
        assertEquals(0, total)
        assertTrue(list.isEmpty())
    }

    @Test
    fun jsBuilders_jsonEscapeSpecialCharacters() {
        val trickyUrl = "https://cdn.example/p'1\".jpg?a=1&b=2\nalert(1)"
        val virtualUrl = "https://manga.example/__mt_translated__/$validKey.jpg"
        val applyJs = InlineWebProtocol.buildApplyImageJs("mt_1", trickyUrl, virtualUrl)
        val markJs = InlineWebProtocol.buildMarkStateJs("mt_1", trickyUrl, "queued")

        assertNotNull(applyJs)
        assertFalse(applyJs.contains("\nalert(1)"))
        assertTrue(applyJs.contains("\\nalert(1)"))
        assertTrue(applyJs.contains(virtualUrl))
        assertFalse(markJs.contains("\nalert(1)"))
        assertTrue(markJs.contains("\\nalert(1)"))
    }

    @Test
    fun parseCandidatesJson_acceptsBlobUrlsAndRejectsUnsafeSchemes() {
        val raw = """
            {
              "viewportH": 800,
              "doneCount": 0,
              "totalCount": 3,
              "candidates": [
                {"mtId": "mt_1", "url": "blob:https://mangadex.org/1234-5678", "dataUrl": "", "width": 1200, "height": 1800, "top": 0, "bottom": 1200},
                {"mtId": "mt_2", "url": "javascript:alert(1)", "dataUrl": "", "width": 1200, "height": 1800, "top": 1200, "bottom": 2400},
                {"mtId": "mt_3", "url": "ftp://example.com/a.jpg", "dataUrl": "", "width": 1200, "height": 1800, "top": 2400, "bottom": 3600}
              ]
            }
        """.trimIndent()
        val (done, total, candidates) = InlineWebProtocol.parseCandidatesJson(raw)
        assertEquals(0, done)
        assertEquals(3, total)
        assertEquals(1, candidates.size)
        assertEquals("blob:https://mangadex.org/1234-5678", candidates[0].url)
    }

    @Test
    fun buildStreamFrameKey_producesDistinctValidHexKeys() {
        val k1 = InlineWebProtocol.buildStreamFrameKey(validKey, 1)
        val k2 = InlineWebProtocol.buildStreamFrameKey(validKey, 2)
        assertTrue(InlineWebProtocol.isValidCacheKey(k1))
        assertTrue(InlineWebProtocol.isValidCacheKey(k2))
        assertFalse(k1 == validKey)
        assertFalse(k1 == k2)
        val url = InlineWebProtocol.buildVirtualUrl("https://manga.example/ch/1", k1)
        assertEquals(k1, InlineWebProtocol.extractCacheKeyFromVirtualUrl(url))
    }

    @Test
    fun buildApplyImageJs_supportsUrlFallbackAndStreamingQueuedState() {
        val expectedUrl = "https://i2.nhentai.net/galleries/1/1.jpg"
        val streamUrl = "https://nhentai.net/__mt_translated__/${InlineWebProtocol.buildStreamFrameKey(validKey, 1)}.jpg"
        val finalUrl = "https://nhentai.net/__mt_translated__/$validKey.jpg"

        val streamJs = InlineWebProtocol.buildApplyImageJs("mt_1", expectedUrl, streamUrl, markDone = false)
        assertTrue(streamJs.contains("data-mt-state\", \"queued\"") || streamJs.contains("'data-mt-state', \"queued\""))
        assertTrue(streamJs.contains("data-mt-orig-src"))
        assertTrue(streamJs.contains("data-original"))
        assertTrue(streamJs.contains("resolveUrl(raw) === "))

        val finalJs = InlineWebProtocol.buildApplyImageJs("mt_1", expectedUrl, finalUrl, markDone = true)
        assertTrue(finalJs.contains("'data-mt-state', \"done\""))
    }

    @Test
    fun hostShape_normalizesNumberedCdnMirrors() {
        assertEquals("i#.nhentai.net", InlineWebProtocol.hostShape("i2.nhentai.net"))
        assertEquals("i#.nhentai.net", InlineWebProtocol.hostShape("i14.NHENTAI.NET."))
        assertEquals("t#.nhentai.net", InlineWebProtocol.hostShape("t2.nhentai.net"))
        assertEquals("uploads.mangadex.org", InlineWebProtocol.hostShape("uploads.mangadex.org"))
    }

    @Test
    fun filterPreloadedPageUrls_keepsSiblingPagesAndRejectsThumbnailsAndNoise() {
        val refs = listOf("https://i2.nhentai.net/galleries/12345/2.jpg")
        val resources = listOf(
            // Already active DOM page -> excluded
            "https://i2.nhentai.net/galleries/12345/2.jpg",
            // Sibling pages across numbered CDN mirrors -> KEPT
            "https://i4.nhentai.net/galleries/12345/3.jpg",
            "https://i1.nhentai.net/galleries/12345/4.webp",
            "https://i3.nhentai.net/galleries/12345/5.png",
            "https://i2.nhentai.net/galleries/12345/cat.jpg",
            // Thumbnail CDN & suffix -> REJECTED
            "https://t2.nhentai.net/galleries/12345/3t.jpg",
            "https://i2.nhentai.net/galleries/12345/3t.jpg",
            "https://i2.nhentai.net/galleries/12345/thumb.jpg",
            // Different gallery/directory or non-page asset -> REJECTED
            "https://i2.nhentai.net/galleries/99999/1.jpg",
            "https://i2.nhentai.net/static/logo.png",
            "https://ads.example.com/galleries/12345/3.jpg",
            "https://nhentai.net/__mt_translated__/$validKey.jpg",
            "https://i2.nhentai.net/galleries/12345/3.js"
        )

        val kept = InlineWebProtocol.filterPreloadedPageUrls(resources, refs)
        assertEquals(
            listOf(
                "https://i4.nhentai.net/galleries/12345/3.jpg",
                "https://i1.nhentai.net/galleries/12345/4.webp",
                "https://i3.nhentai.net/galleries/12345/5.png",
                "https://i2.nhentai.net/galleries/12345/cat.jpg"
            ),
            kept
        )
    }

    @Test
    fun parseScanResultJson_extractsPreloadedUrlsUsingDoneDomReference() {
        val raw = """
            {
              "viewportH": 800,
              "doneCount": 1,
              "totalCount": 1,
              "candidates": [],
              "domRefUrls": ["https://i1.nhentai.net/galleries/555/1.jpg"],
              "resourceUrls": [
                "https://i2.nhentai.net/galleries/555/2.jpg",
                "https://i3.nhentai.net/galleries/555/3.jpg",
                "https://t1.nhentai.net/galleries/555/2t.jpg"
              ]
            }
        """.trimIndent()
        val scan = InlineWebProtocol.parseScanResultJson(raw)
        assertEquals(1, scan.doneCount)
        assertEquals(1, scan.totalCount)
        assertTrue(scan.candidates.isEmpty())
        assertEquals(
            listOf(
                "https://i2.nhentai.net/galleries/555/2.jpg",
                "https://i3.nhentai.net/galleries/555/3.jpg"
            ),
            scan.preloadedUrls
        )
    }

    @Test
    fun filterPreloadedPageUrls_slidesForwardAfterActivePageInSpaBuffer() {
        val buffer = (1..15).map { p -> "https://i${(p % 4) + 1}.nhentai.net/galleries/710692/$p.jpg" }

        // On page 1 -> preloads 2..6
        assertEquals(
            (2..6).map { buffer[it - 1] },
            InlineWebProtocol.filterPreloadedPageUrls(buffer, listOf(buffer[0]))
        )

        // Move to page 2 -> slides forward to 3..7 (skips page 1 behind us!)
        assertEquals(
            (3..7).map { buffer[it - 1] },
            InlineWebProtocol.filterPreloadedPageUrls(buffer, listOf(buffer[1]))
        )

        // Move to page 10 -> slides forward to 11..15 (never stuck on old 1..8!)
        assertEquals(
            (11..15).map { buffer[it - 1] },
            InlineWebProtocol.filterPreloadedPageUrls(buffer, listOf(buffer[9]))
        )

        // Last page (15) -> nothing after it (no stale backward re-counting)
        assertTrue(
            InlineWebProtocol.filterPreloadedPageUrls(buffer, listOf(buffer[14])).isEmpty()
        )
    }

    @Test
    fun alignScript_handlesFlexGridPaddingScrollAndRestoresCleanly() {
        val scanJs = InlineWebProtocol.SCAN_IMAGES_JS
        assertTrue(scanJs.contains("justify-content"))
        assertTrue(scanJs.contains("align-items"))
        assertTrue(scanJs.contains("align-content"))
        assertTrue(scanJs.contains("padding-top"))
        assertTrue(scanJs.contains("margin-top"))
        assertTrue(scanJs.contains("scrollTop = want"))
        assertTrue(scanJs.contains("alignInfo"))

        val restoreJs = InlineWebProtocol.RESTORE_ALL_JS
        assertTrue(restoreJs.contains("data-mt-o-"))
        assertTrue(restoreJs.contains("data-mt-top-aligned"))
    }

    @Test
    fun clampProgress_boundsValuesAndHandlesInvalidFloats() {
        assertEquals(0f, InlineWebProtocol.clampProgress(Float.NaN), 0.0001f)
        assertEquals(0f, InlineWebProtocol.clampProgress(Float.NEGATIVE_INFINITY), 0.0001f)
        assertEquals(0f, InlineWebProtocol.clampProgress(-0.25f), 0.0001f)
        assertEquals(0f, InlineWebProtocol.clampProgress(0f), 0.0001f)
        assertEquals(0.42f, InlineWebProtocol.clampProgress(0.42f), 0.0001f)
        assertEquals(1f, InlineWebProtocol.clampProgress(1f), 0.0001f)
        assertEquals(1f, InlineWebProtocol.clampProgress(1.8f), 0.0001f)
        assertEquals(1f, InlineWebProtocol.clampProgress(Float.POSITIVE_INFINITY), 0.0001f)
    }

    @Test
    fun progressMilestones_areStrictlyMonotonicWithinUnitRange() {
        val stages = listOf(
            0f,
            InlineWebProtocol.PROGRESS_FETCH_START,
            InlineWebProtocol.PROGRESS_DETECT_DONE,
            InlineWebProtocol.PROGRESS_OCR_DONE,
            InlineWebProtocol.PROGRESS_INPAINT_DONE,
            InlineWebProtocol.PROGRESS_TRANSLATE_END,
            InlineWebProtocol.PROGRESS_RENDER_DONE
        )
        assertEquals(0.10f, InlineWebProtocol.PROGRESS_FETCH_START, 0.0001f)
        assertEquals(0.25f, InlineWebProtocol.PROGRESS_DETECT_DONE, 0.0001f)
        assertEquals(0.45f, InlineWebProtocol.PROGRESS_OCR_DONE, 0.0001f)
        assertEquals(0.65f, InlineWebProtocol.PROGRESS_INPAINT_DONE, 0.0001f)
        assertEquals(0.95f, InlineWebProtocol.PROGRESS_TRANSLATE_END, 0.0001f)
        assertEquals(1.0f, InlineWebProtocol.PROGRESS_RENDER_DONE, 0.0001f)
        for (i in 0 until stages.lastIndex) {
            assertTrue("Stage $i (${stages[i]}) must be < stage ${i + 1} (${stages[i + 1]})", stages[i] < stages[i + 1])
        }
    }

    @Test
    fun interpolateStageProgress_handlesBoundariesAndZeroTotal() {
        assertEquals(0.65f, InlineWebProtocol.interpolateStageProgress(-2, 4, 0.65f, 0.95f), 0.0001f)
        assertEquals(0.65f, InlineWebProtocol.interpolateStageProgress(0, 4, 0.65f, 0.95f), 0.0001f)
        assertEquals(0.80f, InlineWebProtocol.interpolateStageProgress(2, 4, 0.65f, 0.95f), 0.0001f)
        assertEquals(0.95f, InlineWebProtocol.interpolateStageProgress(4, 4, 0.65f, 0.95f), 0.0001f)
        assertEquals(0.95f, InlineWebProtocol.interpolateStageProgress(9, 4, 0.65f, 0.95f), 0.0001f)
        assertEquals(0.95f, InlineWebProtocol.interpolateStageProgress(0, 0, 0.65f, 0.95f), 0.0001f)
        assertEquals(0.95f, InlineWebProtocol.interpolateStageProgress(1, -3, 0.65f, 0.95f), 0.0001f)
        // Reversed bounds never step backwards
        assertEquals(0.80f, InlineWebProtocol.interpolateStageProgress(2, 4, 0.80f, 0.20f), 0.0001f)
    }

    @Test
    fun computeItemProgress_interpolatesOcrAndStreamingBubblesAndHandlesEmpty() {
        // Zero / empty bubble count returns stage floor
        assertEquals(0.65f, InlineWebProtocol.computeItemProgress(InlineWebProtocol.PROGRESS_INPAINT_DONE, 0, 0, InlineWebProtocol.PROGRESS_TRANSLATE_END), 0.0001f)
        assertEquals(0.25f, InlineWebProtocol.computeItemProgress(InlineWebProtocol.PROGRESS_DETECT_DONE, 3, -1, InlineWebProtocol.PROGRESS_OCR_DONE), 0.0001f)
        assertEquals(0f, InlineWebProtocol.computeItemProgress(Float.NaN), 0.0001f)

        // OCR progress advances monotonically from 0.25 -> 0.45
        assertEquals(0.30f, InlineWebProtocol.computeItemProgress(InlineWebProtocol.PROGRESS_DETECT_DONE, 1, 4, InlineWebProtocol.PROGRESS_OCR_DONE), 0.0001f)
        assertEquals(0.45f, InlineWebProtocol.computeItemProgress(InlineWebProtocol.PROGRESS_DETECT_DONE, 4, 4, InlineWebProtocol.PROGRESS_OCR_DONE), 0.0001f)

        // Streaming bubbles advance monotonically from 0.65 -> 0.95
        val s1 = InlineWebProtocol.computeItemProgress(InlineWebProtocol.PROGRESS_INPAINT_DONE, 1, 3, InlineWebProtocol.PROGRESS_TRANSLATE_END)
        val s2 = InlineWebProtocol.computeItemProgress(InlineWebProtocol.PROGRESS_INPAINT_DONE, 2, 3, InlineWebProtocol.PROGRESS_TRANSLATE_END)
        val s3 = InlineWebProtocol.computeItemProgress(InlineWebProtocol.PROGRESS_INPAINT_DONE, 3, 3, InlineWebProtocol.PROGRESS_TRANSLATE_END)
        assertEquals(0.75f, s1, 0.0001f)
        assertEquals(0.85f, s2, 0.0001f)
        assertEquals(0.95f, s3, 0.0001f)
        assertTrue(s1 < s2 && s2 < s3)
    }

    @Test
    fun aggregateItemProgress_picksFurthestActiveItemSafely() {
        assertEquals(0f, InlineWebProtocol.aggregateItemProgress(emptyMap()), 0.0001f)
        assertEquals(0f, InlineWebProtocol.aggregateItemProgress(mapOf("a" to Float.NaN, "b" to -0.5f)), 0.0001f)
        assertEquals(
            0.80f,
            InlineWebProtocol.aggregateItemProgress(mapOf("p1" to 0.80f, "p2" to 0.25f, "p3" to Float.NaN)),
            0.0001f
        )
        assertEquals(
            1.0f,
            InlineWebProtocol.aggregateItemProgress(mapOf("p1" to 1.4f, "p2" to 0.45f)),
            0.0001f
        )
    }

    @Test
    fun progressHelpers_handleRollingHandoffAndNanBounds() {
        // NaN bounds degrade cleanly to 0f without propagating NaN
        assertEquals(0f, InlineWebProtocol.interpolateStageProgress(1, 3, Float.NaN, Float.NaN), 0.0001f)
        assertEquals(0.5f, InlineWebProtocol.interpolateStageProgress(1, 2, Float.NaN, 1.0f), 0.0001f)
        assertEquals(0.4f, InlineWebProtocol.interpolateStageProgress(1, 2, 0.4f, Float.NaN), 0.0001f)

        // Rolling handoff: removing a finished item reveals the next in-flight item's real progress
        val active = linkedMapOf("p1" to InlineWebProtocol.PROGRESS_RENDER_DONE, "p2" to InlineWebProtocol.PROGRESS_OCR_DONE)
        assertEquals(1.0f, InlineWebProtocol.aggregateItemProgress(active), 0.0001f)
        active.remove("p1")
        assertEquals(0.45f, InlineWebProtocol.aggregateItemProgress(active), 0.0001f)
        active.remove("p2")
        assertEquals(0f, InlineWebProtocol.aggregateItemProgress(active), 0.0001f)
    }

    @Test
    fun normalizeOriginalImageUrl_stripsFragmentAndRejectsUnsafeOrVirtual() {
        assertEquals(
            "https://i2.nhentai.net/galleries/710692/5.jpg",
            InlineWebProtocol.normalizeOriginalImageUrl("https://i2.nhentai.net/galleries/710692/5.jpg#top")
        )
        assertEquals(
            "http://example.com/p1.png?w=800",
            InlineWebProtocol.normalizeOriginalImageUrl("  http://example.com/p1.png?w=800#frag  ")
        )
        assertNull(InlineWebProtocol.normalizeOriginalImageUrl("https://nhentai.net/__mt_translated__/$validKey.jpg"))
        assertNull(InlineWebProtocol.normalizeOriginalImageUrl("data:image/jpeg;base64,AAAA"))
        assertNull(InlineWebProtocol.normalizeOriginalImageUrl("blob:https://mangadex.org/123"))
        assertNull(InlineWebProtocol.normalizeOriginalImageUrl("javascript:alert(1)"))
        assertNull(InlineWebProtocol.normalizeOriginalImageUrl(""))
        assertNull(InlineWebProtocol.normalizeOriginalImageUrl(null))
    }

    @Test
    fun buildRegisterTranslatedJs_escapesUrlsPrewarmsWithCapAndInstallsObserver() {
        val trickyOrig = "https://cdn.example/p'1\".jpg?x=1\nalert(1)"
        val virtualUrl = "https://manga.example/__mt_translated__/$validKey.jpg"
        val js = InlineWebProtocol.buildRegisterTranslatedJs(trickyOrig, virtualUrl, maxPrewarm = 6)

        assertFalse(js.contains("\nalert(1)"))
        assertTrue(js.contains("\\nalert(1)"))
        assertTrue(js.contains("window.__mtInlineEnabled = true"))
        assertTrue(js.contains("window.__mtTranslatedMap["))
        assertTrue(js.contains("pi.decode()"))
        assertTrue(js.contains("window.__mtPrewarmOrder.length > 6"))
        assertTrue(js.contains("new MutationObserver"))
        assertTrue(js.contains("data-mt-orig-src"))

        // Clamps absurd caps safely
        val clampedLow = InlineWebProtocol.buildRegisterTranslatedJs(trickyOrig, virtualUrl, maxPrewarm = 0)
        assertTrue(clampedLow.contains("window.__mtPrewarmOrder.length > 1"))
        val clampedHigh = InlineWebProtocol.buildRegisterTranslatedJs(trickyOrig, virtualUrl, maxPrewarm = 999)
        assertTrue(clampedHigh.contains("window.__mtPrewarmOrder.length > 24"))
    }

    @Test
    fun restoreAndClearScripts_disconnectObserverAndWipeInstantMaps() {
        for (script in listOf(InlineWebProtocol.RESTORE_ALL_JS, InlineWebProtocol.CLEAR_TRANSLATED_MAP_JS)) {
            assertTrue(script.contains("window.__mtInlineEnabled = false"))
            assertTrue(script.contains("window.__mtObserver.disconnect()"))
            assertTrue(script.contains("window.__mtTranslatedMap = {}"))
            assertTrue(script.contains("window.__mtPrewarmed = {}"))
            assertTrue(script.contains("window.__mtPrewarmOrder = []"))
        }
    }

    @Test
    fun maxPreloadUrls_isFiveAndSlidingWindowCollectsFivePages() {
        assertEquals(5, InlineWebProtocol.MAX_PRELOAD_URLS)
        val buffer = (1..12).map { p -> "https://i${(p % 4) + 1}.nhentai.net/galleries/8888/$p.jpg" }

        val fromPage1 = InlineWebProtocol.filterPreloadedPageUrls(buffer, listOf(buffer[0]))
        assertEquals(5, fromPage1.size)
        assertEquals((2..6).map { buffer[it - 1] }, fromPage1)

        val fromPage5 = InlineWebProtocol.filterPreloadedPageUrls(buffer, listOf(buffer[4]))
        assertEquals(5, fromPage5.size)
        assertEquals((6..10).map { buffer[it - 1] }, fromPage5)

        val fromPage10 = InlineWebProtocol.filterPreloadedPageUrls(buffer, listOf(buffer[9]))
        assertEquals(listOf(buffer[10], buffer[11]), fromPage10)
    }

    @Test
    fun filterPreloadedPageUrls_normalizesAndDeduplicatesFragments() {
        val refs = listOf("https://i2.nhentai.net/galleries/777/2.jpg#active")
        val resources = listOf(
            "https://i2.nhentai.net/galleries/777/2.jpg#preload",
            "https://i3.nhentai.net/galleries/777/3.jpg#a",
            "https://i3.nhentai.net/galleries/777/3.jpg#b",
            "https://i4.nhentai.net/galleries/777/4.jpg#next",
            "https://i1.nhentai.net/galleries/777/5.jpg#excluded"
        )
        val excluded = setOf("https://i1.nhentai.net/galleries/777/5.jpg#other")

        val filtered = InlineWebProtocol.filterPreloadedPageUrls(resources, refs, excluded)
        assertEquals(
            listOf(
                "https://i3.nhentai.net/galleries/777/3.jpg",
                "https://i4.nhentai.net/galleries/777/4.jpg"
            ),
            filtered
        )

        val rawJson = """
            {
              "viewportH": 800,
              "doneCount": 1,
              "totalCount": 1,
              "candidates": [],
              "domRefUrls": ["https://i2.nhentai.net/galleries/777/2.jpg#view"],
              "resourceUrls": [
                "https://i2.nhentai.net/galleries/777/2.jpg",
                "https://i3.nhentai.net/galleries/777/3.jpg#frag1",
                "https://i3.nhentai.net/galleries/777/3.jpg#frag2",
                "https://i4.nhentai.net/galleries/777/4.jpg#frag3"
              ]
            }
        """.trimIndent()
        val scan = InlineWebProtocol.parseScanResultJson(rawJson)
        assertEquals(
            listOf(
                "https://i3.nhentai.net/galleries/777/3.jpg",
                "https://i4.nhentai.net/galleries/777/4.jpg"
            ),
            scan.preloadedUrls
        )
        assertTrue(InlineWebProtocol.SCAN_IMAGES_JS.contains("'xmlhttprequest'"))
        assertTrue(InlineWebProtocol.SCAN_IMAGES_JS.contains("abs.indexOf('#')"))
    }

    @Test
    fun dynamicPreloadQueue_selectsNextAndRetargetsOnSpaPageShift() {
        val desired = listOf(
            "https://cdn.example/p3.jpg",
            "https://cdn.example/p4.jpg",
            "https://cdn.example/p5.jpg",
            "https://cdn.example/p6.jpg",
            "https://cdn.example/p7.jpg"
        )
        // Skips done, failed, and in-flight URLs
        assertEquals(
            "https://cdn.example/p6.jpg",
            InlineWebProtocol.nextPreloadCandidate(
                desiredPreloadUrls = desired,
                doneUrls = setOf("https://cdn.example/p3.jpg"),
                failedUrls = setOf("https://cdn.example/p4.jpg"),
                inFlightUrls = setOf("https://cdn.example/p5.jpg")
            )
        )

        // Disabled auto-pretranslate cancels active job or stays idle
        assertEquals(
            InlineWebProtocol.PreloadRetargetAction.CANCEL_ONLY,
            InlineWebProtocol.evaluatePreloadRetarget(
                autoPretranslateEnabled = false,
                preloadJobActive = true,
                activePreloadUrl = "https://cdn.example/p3.jpg",
                desiredPreloadUrls = desired,
                doneUrls = emptySet(),
                failedUrls = emptySet(),
                inFlightUrls = emptySet()
            )
        )
        assertEquals(
            InlineWebProtocol.PreloadRetargetAction.NONE,
            InlineWebProtocol.evaluatePreloadRetarget(
                autoPretranslateEnabled = false,
                preloadJobActive = false,
                activePreloadUrl = null,
                desiredPreloadUrls = desired,
                doneUrls = emptySet(),
                failedUrls = emptySet(),
                inFlightUrls = emptySet()
            )
        )

        // Active item still inside updated 5-page window -> keep running & pick later items dynamically
        assertEquals(
            InlineWebProtocol.PreloadRetargetAction.KEEP_RUNNING,
            InlineWebProtocol.evaluatePreloadRetarget(
                autoPretranslateEnabled = true,
                preloadJobActive = true,
                activePreloadUrl = "https://cdn.example/p4.jpg",
                desiredPreloadUrls = desired,
                doneUrls = setOf("https://cdn.example/p3.jpg"),
                failedUrls = emptySet(),
                inFlightUrls = emptySet()
            )
        )

        // User jumped far ahead so activePreloadUrl left desiredPreloadUrls -> cancel & restart on new window
        val jumpedWindow = listOf("https://cdn.example/p11.jpg", "https://cdn.example/p12.jpg")
        assertEquals(
            InlineWebProtocol.PreloadRetargetAction.CANCEL_AND_RESTART,
            InlineWebProtocol.evaluatePreloadRetarget(
                autoPretranslateEnabled = true,
                preloadJobActive = true,
                activePreloadUrl = "https://cdn.example/p4.jpg",
                desiredPreloadUrls = jumpedWindow,
                doneUrls = emptySet(),
                failedUrls = emptySet(),
                inFlightUrls = emptySet()
            )
        )

        // User jumped to final page (empty window) while active preload was running -> cancel only
        assertEquals(
            InlineWebProtocol.PreloadRetargetAction.CANCEL_ONLY,
            InlineWebProtocol.evaluatePreloadRetarget(
                autoPretranslateEnabled = true,
                preloadJobActive = true,
                activePreloadUrl = "https://cdn.example/p4.jpg",
                desiredPreloadUrls = emptyList(),
                doneUrls = emptySet(),
                failedUrls = emptySet(),
                inFlightUrls = emptySet()
            )
        )

        // Idle with pending preload and no foreground in-flight -> start new
        assertEquals(
            InlineWebProtocol.PreloadRetargetAction.START_NEW,
            InlineWebProtocol.evaluatePreloadRetarget(
                autoPretranslateEnabled = true,
                preloadJobActive = false,
                activePreloadUrl = null,
                desiredPreloadUrls = desired,
                doneUrls = emptySet(),
                failedUrls = emptySet(),
                inFlightUrls = emptySet()
            )
        )

        // Foreground work in flight -> do not start preload when overlap is disabled (LOCAL_GEMMA4)
        assertEquals(
            InlineWebProtocol.PreloadRetargetAction.NONE,
            InlineWebProtocol.evaluatePreloadRetarget(
                autoPretranslateEnabled = true,
                preloadJobActive = false,
                activePreloadUrl = null,
                desiredPreloadUrls = desired,
                doneUrls = emptySet(),
                failedUrls = emptySet(),
                inFlightUrls = setOf("https://cdn.example/p2.jpg"),
                allowOverlapWithInFlight = false
            )
        )

        // API engine overlap enabled: start preload for page 2 immediately while page 1 is translating
        assertEquals(
            InlineWebProtocol.PreloadRetargetAction.START_NEW,
            InlineWebProtocol.evaluatePreloadRetarget(
                autoPretranslateEnabled = true,
                preloadJobActive = false,
                activePreloadUrl = null,
                desiredPreloadUrls = desired,
                doneUrls = emptySet(),
                failedUrls = emptySet(),
                inFlightUrls = setOf("https://cdn.example/p2.jpg"),
                allowOverlapWithInFlight = true
            )
        )

        // API engine overlap enabled: retarget immediately on SPA jump even while a Stage 2 API call is in flight
        assertEquals(
            InlineWebProtocol.PreloadRetargetAction.CANCEL_AND_RESTART,
            InlineWebProtocol.evaluatePreloadRetarget(
                autoPretranslateEnabled = true,
                preloadJobActive = true,
                activePreloadUrl = "https://cdn.example/p3.jpg",
                desiredPreloadUrls = jumpedWindow,
                doneUrls = emptySet(),
                failedUrls = emptySet(),
                inFlightUrls = setOf("https://cdn.example/p2.jpg"),
                allowOverlapWithInFlight = true
            )
        )

        // API engine overlap enabled: do not start when every desired preload URL is already in flight/done/failed
        assertEquals(
            InlineWebProtocol.PreloadRetargetAction.NONE,
            InlineWebProtocol.evaluatePreloadRetarget(
                autoPretranslateEnabled = true,
                preloadJobActive = false,
                activePreloadUrl = null,
                desiredPreloadUrls = listOf("https://cdn.example/p3.jpg", "https://cdn.example/p4.jpg"),
                doneUrls = setOf("https://cdn.example/p3.jpg"),
                failedUrls = emptySet(),
                inFlightUrls = setOf("https://cdn.example/p4.jpg"),
                allowOverlapWithInFlight = true
            )
        )
    }

    @Test
    fun canonicalPageKey_matchesAcrossNumberedCdnMirrors() {
        val k1 = InlineWebProtocol.canonicalPageKey("https://i3.nhentai.net/galleries/12345/12.webp#frag")
        val k2 = InlineWebProtocol.canonicalPageKey("https://i4.nhentai.net/galleries/12345/12.webp")
        val k3 = InlineWebProtocol.canonicalPageKey("https://i4.nhentai.net/galleries/12345/13.webp")
        assertEquals("https://i#.nhentai.net/galleries/12345/12.webp", k1)
        assertEquals(k1, k2)
        assertFalse(k1 == k3)
        assertNull(InlineWebProtocol.canonicalPageKey("file:///sdcard/12.webp"))
    }

    @Test
    fun mergeUpcomingPageUrls_fillsAll5SlotsAndDeduplicatesMirrors() {
        val refs = listOf("https://i3.nhentai.net/galleries/999/1.webp")
        val resourcePreloads = listOf("https://i4.nhentai.net/galleries/999/2.webp")
        val metaNext = listOf(
            "https://i3.nhentai.net/galleries/999/1.webp", // active page -> excluded
            "https://i3.nhentai.net/galleries/999/2.webp", // mirror dup of resourcePreloads -> excluded
            "https://i3.nhentai.net/galleries/999/3.jpg",
            "https://i3.nhentai.net/galleries/999/4.webp",
            "https://i3.nhentai.net/galleries/999/5.png",
            "https://i3.nhentai.net/galleries/999/6.webp",
            "https://i3.nhentai.net/galleries/999/7.webp",
            "https://t1.nhentai.net/galleries/999/3t.jpg" // thumb -> excluded
        )

        val merged = InlineWebProtocol.mergeUpcomingPageUrls(
            resourcePreloads = resourcePreloads,
            metaNextUrls = metaNext,
            referencePageUrls = refs,
            maxResults = 5
        )
        assertEquals(
            listOf(
                "https://i4.nhentai.net/galleries/999/2.webp",
                "https://i3.nhentai.net/galleries/999/3.jpg",
                "https://i3.nhentai.net/galleries/999/4.webp",
                "https://i3.nhentai.net/galleries/999/5.png",
                "https://i3.nhentai.net/galleries/999/6.webp"
            ),
            merged
        )
    }

    @Test
    fun parseScanResultJson_usesMetaNextUrlsWhenResourceTimingIsEmpty() {
        val raw = """
            {
              "viewportH": 800,
              "doneCount": 0,
              "totalCount": 1,
              "candidates": [
                {"mtId": "mt_1", "url": "https://i2.nhentai.net/galleries/777/1.webp", "width": 1200, "height": 1800, "top": 0, "bottom": 1200}
              ],
              "domRefUrls": ["https://i2.nhentai.net/galleries/777/1.webp"],
              "resourceUrls": [],
              "metaNextUrls": [
                "https://i2.nhentai.net/galleries/777/2.webp",
                "https://i2.nhentai.net/galleries/777/3.webp",
                "https://i2.nhentai.net/galleries/777/4.webp",
                "https://i2.nhentai.net/galleries/777/5.webp",
                "https://i2.nhentai.net/galleries/777/6.webp"
              ]
            }
        """.trimIndent()
        val scan = InlineWebProtocol.parseScanResultJson(raw)
        assertEquals(5, scan.preloadedUrls.size)
        assertEquals("https://i2.nhentai.net/galleries/777/2.webp", scan.preloadedUrls.first())
        assertEquals("https://i2.nhentai.net/galleries/777/6.webp", scan.preloadedUrls.last())
    }

    @Test
    fun buildCenteredStripSlots_placesCurrentPageInMiddleOf5Slots() {
        // Page 1 translating (40%)
        val s1 = InlineWebProtocol.buildCenteredStripSlots(
            prevDoneCount = 0,
            currentReady = false,
            currentProgress = 0.4f,
            upcomingReadyCount = 0,
            upcomingActiveProgress = 0f
        )
        assertEquals(5, s1.size)
        assertFalse(s1[0].filled)
        assertFalse(s1[1].filled)
        assertTrue(s1[2].isCurrent)
        assertFalse(s1[2].filled)
        assertEquals(0.4f, s1[2].progress, 0.001f)
        assertFalse(s1[3].filled)
        assertFalse(s1[4].filled)

        // Page 1 done, preloading page 2 (65%)
        val s2 = InlineWebProtocol.buildCenteredStripSlots(
            prevDoneCount = 0,
            currentReady = true,
            currentProgress = 1f,
            upcomingReadyCount = 0,
            upcomingActiveProgress = 0.65f,
            upcomingActiveIndex = 0
        )
        assertTrue(s2[2].filled)
        assertEquals(1f, s2[2].progress, 0.001f)
        assertFalse(s2[3].filled)
        assertEquals(0.65f, s2[3].progress, 0.001f)
        assertEquals(0f, s2[4].progress, 0.001f)

        // Mid-chapter: 2 prev ready, current ready, 2 next ready (all 5 lit!)
        val s3 = InlineWebProtocol.buildCenteredStripSlots(
            prevDoneCount = 3,
            currentReady = true,
            currentProgress = 1f,
            upcomingReadyCount = 5,
            upcomingActiveProgress = 0f
        )
        assertTrue(s3.all { it.filled })
        assertEquals(listOf(false, false, true, false, false), s3.map { it.isCurrent })
    }

    @Test
    fun mergeUpcomingPageUrls_preservesSequentialMetaOrderOverOutOfOrderResourceTiming() {
        val refs = listOf("https://i2.nhentai.net/galleries/999/1.webp")
        val outOfOrderResource = listOf("https://i4.nhentai.net/galleries/999/9.webp")
        val metaNext = listOf(
            "https://i2.nhentai.net/galleries/999/2.webp",
            "https://i2.nhentai.net/galleries/999/3.webp",
            "https://i2.nhentai.net/galleries/999/4.webp",
            "https://i2.nhentai.net/galleries/999/5.webp",
            "https://i2.nhentai.net/galleries/999/6.webp"
        )
        val merged = InlineWebProtocol.mergeUpcomingPageUrls(
            resourcePreloads = outOfOrderResource,
            metaNextUrls = metaNext,
            referencePageUrls = refs,
            maxResults = 5
        )
        assertEquals(metaNext, merged)
    }

    @Test
    fun buildCenteredStripSlotsExact_neverLightsNext1WhenOnlyNext2IsReady() {
        val slots = InlineWebProtocol.buildCenteredStripSlotsExact(
            prevDoneCount = 1,
            currentReady = true,
            currentProgress = 1f,
            next1Ready = false,
            next1Progress = 0.25f,
            next2Ready = true,
            next2Progress = 1f
        )
        assertFalse(slots[0].filled)
        assertTrue(slots[1].filled)
        assertTrue(slots[2].filled && slots[2].isCurrent)
        assertFalse("next1 must stay unfilled when only next2 is done", slots[3].filled)
        assertEquals(0.25f, slots[3].progress, 0.001f)
        assertTrue("next2 should remain filled independently", slots[4].filled)
    }

    @Test
    fun isThumbnailUrl_rejectsThumbHostsAndAcceptsMangaPages() {
        assertTrue(InlineWebProtocol.isThumbnailUrl("https://t3.nhentai.net/galleries/12345/1t.jpg"))
        assertTrue(InlineWebProtocol.isThumbnailUrl("https://t.nhentai.net/galleries/12345/cover.jpg"))
        assertTrue(InlineWebProtocol.isThumbnailUrl("https://cdn.example/thumb/1.webp"))
        assertFalse(InlineWebProtocol.isThumbnailUrl("https://i3.nhentai.net/galleries/12345/1.webp"))
        assertFalse(InlineWebProtocol.isThumbnailUrl("https://i4.nhentai.net/galleries/12345/12.jpg"))
    }

    @Test
    fun resolveUpcomingStripUrls_fallsBackToDomUpcomingForMultiDomReaders() {
        val cur = "https://a1.gold-usergeneratedcontent.net/page1.avif"
        val prev = "https://a1.gold-usergeneratedcontent.net/page0.avif"
        val next1 = "https://a2.gold-usergeneratedcontent.net/page2.avif"
        val next2 = "https://a1.gold-usergeneratedcontent.net/page3.avif"
        val curCanon = InlineWebProtocol.canonicalPageKey(cur)
        val prevCanon = setOf(InlineWebProtocol.canonicalPageKey(prev)!!)

        // Multi-DOM reader (hitomi.la): desiredPreloadUrls is empty -> uses DOM upcoming siblings
        val resolvedDom = InlineWebProtocol.resolveUpcomingStripUrls(
            desiredPreloadUrls = emptyList(),
            domUpcomingUrls = listOf(prev, cur, next1, next2),
            currentCanonKey = curCanon,
            previousCanonKeys = prevCanon,
            maxCount = 2
        )
        assertEquals(listOf(next1, next2), resolvedDom)

        // Single-DOM reader (nhentai.net): desiredPreloadUrls takes priority & deduplicates mirrors
        val n1 = "https://i2.nhentai.net/galleries/1/2.webp"
        val n1Mirror = "https://i4.nhentai.net/galleries/1/2.webp"
        val n2 = "https://i3.nhentai.net/galleries/1/3.webp"
        val resolvedMeta = InlineWebProtocol.resolveUpcomingStripUrls(
            desiredPreloadUrls = listOf(n1),
            domUpcomingUrls = listOf(n1Mirror, n2),
            currentCanonKey = InlineWebProtocol.canonicalPageKey("https://i2.nhentai.net/galleries/1/1.webp"),
            maxCount = 2
        )
        assertEquals(listOf(n1, n2), resolvedMeta)
    }

    @Test
    fun alignScripts_guardAgainstLargeJumpsAndGalleryPages() {
        for (js in listOf(InlineWebProtocol.ALIGN_SINGLE_PAGE_JS, InlineWebProtocol.SCAN_IMAGES_JS)) {
            assertTrue(js.contains("maxSafeJump"))
            assertTrue(js.contains("thumbLikeCount"))
            assertTrue(js.contains("prevScroll <="))
        }
    }

    @Test
    fun parseScanResultJson_extractsDomUpcomingAndActiveUrl() {
        val raw = """
            {
              "viewportH": 900,
              "doneCount": 2,
              "totalCount": 3,
              "candidates": [],
              "domRefUrls": [
                "https://a1.gold-usergeneratedcontent.net/p1.avif",
                "https://a2.gold-usergeneratedcontent.net/p2.avif",
                "https://a1.gold-usergeneratedcontent.net/p3.avif"
              ],
              "domActiveUrl": "https://a1.gold-usergeneratedcontent.net/p1.avif",
              "domUpcomingUrls": [
                "https://a2.gold-usergeneratedcontent.net/p2.avif",
                "https://a1.gold-usergeneratedcontent.net/p3.avif"
              ],
              "resourceUrls": [],
              "metaNextUrls": []
            }
        """.trimIndent()
        val scan = InlineWebProtocol.parseScanResultJson(raw)
        assertEquals("https://a1.gold-usergeneratedcontent.net/p1.avif", scan.domActiveUrl)
        assertEquals(
            listOf(
                "https://a2.gold-usergeneratedcontent.net/p2.avif",
                "https://a1.gold-usergeneratedcontent.net/p3.avif"
            ),
            scan.domUpcomingUrls
        )
    }

    @Test
    fun shortLogName_handlesNormalUrlsAndCanonicalMirrorKeys() {
        assertEquals("17.webp", InlineWebProtocol.shortLogName("https://i1.nhentai.net/galleries/123/17.webp?x=1"))
        assertEquals("17.webp", InlineWebProtocol.shortLogName("https://i#.nhentai.net/galleries/123/17.webp"))
        assertEquals("?", InlineWebProtocol.shortLogName(null))
        assertEquals("?", InlineWebProtocol.shortLogName(""))
    }
}
