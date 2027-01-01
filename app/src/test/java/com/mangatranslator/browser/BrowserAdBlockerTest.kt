package com.mangatranslator.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserAdBlockerTest {

    @Test
    fun extractHost_normalizesSchemePortUserinfoAndIpv6() {
        assertEquals("sub.doubleclick.net", BrowserAdBlocker.extractHost("https://Sub.DoubleClick.NET:443/pagead/js?x=1"))
        assertEquals("example.com", BrowserAdBlocker.extractHost("http://user:pass@example.com:8080/a/b"))
        assertEquals("::1", BrowserAdBlocker.extractHost("http://[::1]:8080/test"))
        assertNull(BrowserAdBlocker.extractHost("javascript:alert(1)"))
        assertNull(BrowserAdBlocker.extractHost("blob:https://mangadex.org/1234"))
        assertNull(BrowserAdBlocker.extractHost(""))
    }

    @Test
    fun shouldBlockUrl_blocksExactAndSubdomainAdNetworks() {
        assertTrue(BrowserAdBlocker.shouldBlockUrl("https://doubleclick.net/pixel", "https://example-manga.com/ch1"))
        assertTrue(BrowserAdBlocker.shouldBlockUrl("https://googleads.g.doubleclick.net/pagead/ads", "https://example-manga.com/ch1"))
        assertTrue(BrowserAdBlocker.shouldBlockUrl("https://srv.popads.net/pop.js", "https://example-manga.com/ch1"))
        assertTrue(BrowserAdBlocker.shouldBlockUrl("https://www.highperformanceformat.com/abc/invoke.js", "https://example-manga.com/ch1"))
        assertTrue(BrowserAdBlocker.shouldBlockUrl("https://cdn.admicro.vn/js/banner.js", "https://example-manga.com/ch1"))
        assertTrue(BrowserAdBlocker.shouldBlockUrl("https://mc.yandex.ru/metrika/tag.js", "https://example-manga.com/ch1"))
    }

    @Test
    fun shouldBlockUrl_preventsFalsePositivesAndSubstringCollisions() {
        // Substring trick: my-doubleclick.net is NOT a subdomain of doubleclick.net
        assertFalse(BrowserAdBlocker.shouldBlockUrl("https://my-doubleclick.net/img.jpg", "https://example-manga.com/ch1"))
        assertFalse(BrowserAdBlocker.shouldBlockUrl("https://notpopads.net/page.jpg", "https://example-manga.com/ch1"))

        // Manga platforms, CDNs, and anti-bot/CAPTCHA resources must never be blocked
        assertFalse(BrowserAdBlocker.shouldBlockUrl("https://mangadex.org/chapter/1", "https://example.com/"))
        assertFalse(BrowserAdBlocker.shouldBlockUrl("https://uploads.mangadex.org/data/abc/1.png", "https://mangadex.org/chapter/1"))
        assertFalse(BrowserAdBlocker.shouldBlockUrl("https://abc.mangadex.network/data/1.jpg", "https://mangadex.org/chapter/1"))
        assertFalse(BrowserAdBlocker.shouldBlockUrl("https://i.nhentai.net/galleries/1/1.jpg", "https://nhentai.net/g/1/1/"))
        assertFalse(BrowserAdBlocker.shouldBlockUrl("https://webtoon-phinf.pstatic.net/img.jpg", "https://www.webtoons.com/"))
        assertFalse(BrowserAdBlocker.shouldBlockUrl("https://challenges.cloudflare.com/turnstile/v0/api.js", "https://mangadex.org/"))
        assertFalse(BrowserAdBlocker.shouldBlockUrl("https://js.hcaptcha.com/1/api.js", "https://example-manga.com/"))
    }

    @Test
    fun shouldBlockUrl_protectsMainFrameSameHostAndVirtualTranslatedUrls() {
        assertFalse(
            BrowserAdBlocker.shouldBlockUrl(
                url = "https://doubleclick.net/",
                pageUrl = "https://doubleclick.net/",
                isMainFrame = true
            )
        )
        assertFalse(
            BrowserAdBlocker.shouldBlockUrl(
                url = "https://doubleclick.net/assets/app.js",
                pageUrl = "https://doubleclick.net/home",
                isMainFrame = false
            )
        )
        assertFalse(
            BrowserAdBlocker.shouldBlockUrl(
                url = "https://example-manga.com/__mt_translated__/abcdef1234.jpg",
                pageUrl = "https://example-manga.com/ch1",
                isMainFrame = false
            )
        )
        assertFalse(
            BrowserAdBlocker.shouldBlockUrl(
                url = "https://example-manga.com/images/pagead/01.jpg",
                pageUrl = "https://example-manga.com/ch1",
                isMainFrame = false
            )
        )
    }

    @Test
    fun shouldBlockUrl_catchesThirdPartyAdScriptPathsOnlyCrossOrigin() {
        assertTrue(
            BrowserAdBlocker.shouldBlockUrl(
                url = "https://unknown-tracker.xyz/pagead/show_ads.js",
                pageUrl = "https://example-manga.com/ch1"
            )
        )
        assertTrue(
            BrowserAdBlocker.shouldBlockUrl(
                url = "https://unknown-tracker.xyz/assets/popunder.js",
                pageUrl = "https://example-manga.com/ch1"
            )
        )
        assertFalse(
            BrowserAdBlocker.shouldBlockUrl(
                url = "https://example-manga.com/assets/popunder.js",
                pageUrl = "https://example-manga.com/ch1"
            )
        )
    }

    @Test
    fun isAdRedirectUrl_respectsEnabledStateAndSafeExceptions() {
        val prev = BrowserAdBlocker.isEnabled()
        try {
            BrowserAdBlocker.setEnabled(true)
            assertTrue(BrowserAdBlocker.isAdRedirectUrl("https://www.popads.net/click?x=1"))
            assertTrue(BrowserAdBlocker.isAdRedirectUrl("https://effectivegatecpm.com/go"))
            assertFalse(BrowserAdBlocker.isAdRedirectUrl("https://mangadex.org/title/123"))

            BrowserAdBlocker.setEnabled(false)
            assertFalse(BrowserAdBlocker.isAdRedirectUrl("https://www.popads.net/click?x=1"))
        } finally {
            BrowserAdBlocker.setEnabled(prev)
        }
    }

    @Test
    fun cosmeticHideJs_containsNoOverlyBroadAdSubstringSelectors() {
        val js = BrowserAdBlocker.COSMETIC_HIDE_CSS_JS
        assertFalse(js.contains("[class*=\"ad\"]"))
        assertFalse(js.contains("[id*=\"ad\"]"))
        assertFalse(js.contains("[class*=\"ads\"]"))
        assertTrue(js.contains("mt-adblock-css"))
        assertTrue(js.contains(".adsbygoogle"))
    }

    @Test
    fun blocksHitomiObservedAdRedirectsAndIframesWhileAllowingCdn() {
        assertTrue(BrowserAdBlocker.shouldBlockUrl("https://ac.ads-6.jp/click?id=1", "https://hitomi.la/reader/123.html"))
        assertTrue(BrowserAdBlocker.shouldBlockUrl("https://enrtx.com/ad.html", "https://hitomi.la/reader/123.html"))
        assertTrue(BrowserAdBlocker.shouldBlockUrl("https://dash.jkxxx.com/banner", "https://hitomi.la/reader/123.html"))
        assertTrue(BrowserAdBlocker.shouldBlockUrl("https://ad.twinrdengine.com/ad", "https://hitomi.la/reader/123.html"))
        assertTrue(BrowserAdBlocker.isAdRedirectUrl("https://ac.ads-6.jp/redirect?to=dlsite"))

        // Manga reader & image CDN must stay completely untouched
        assertFalse(BrowserAdBlocker.shouldBlockUrl("https://hitomi.la/reader/123.html", "https://hitomi.la/"))
        assertFalse(BrowserAdBlocker.shouldBlockUrl("https://a1.gold-usergeneratedcontent.net/abc.avif", "https://hitomi.la/reader/123.html"))
        assertFalse(BrowserAdBlocker.shouldBlockUrl("https://ltn.gold-usergeneratedcontent.net/galleries/123.js", "https://hitomi.la/reader/123.html"))
    }

    @Test
    fun dynamicRulesAndAllowlist_workWithSafeHostPrecedence() {
        val prevEnabled = BrowserAdBlocker.isEnabled()
        try {
            BrowserAdBlocker.setEnabled(true)
            BrowserAdBlocker.installDynamicRules(
                blocked = setOf("unknown-pop-2027.xyz", "mangaplus.shueisha.co.jp", "exc-partner.net"),
                exceptions = setOf("exc-partner.net"),
                updatedAtMs = 123L
            )
            assertTrue(BrowserAdBlocker.shouldBlockUrl("https://sub.unknown-pop-2027.xyz/p.js", "https://hitomi.la/"))
            assertTrue(BrowserAdBlocker.isAdRedirectUrl("https://unknown-pop-2027.xyz/click"))
            // EasyList exception overrides dynamic block
            assertFalse(BrowserAdBlocker.shouldBlockUrl("https://exc-partner.net/sdk.js", "https://example.com/"))
            // Official manga platform safe host always overrides even a mistaken dynamic rule
            assertFalse(BrowserAdBlocker.shouldBlockUrl("https://mangaplus.shueisha.co.jp/api/img", "https://example.com/"))

            // Generic third-party path heuristic skips direct manga image files
            assertTrue(BrowserAdBlocker.shouldBlockUrl("https://random-cdn.xyz/prebid/loader.js", "https://example.com/"))
            assertFalse(BrowserAdBlocker.shouldBlockUrl("https://random-cdn.xyz/revive/01.webp", "https://example.com/"))

            // Per-site allowlist pause
            BrowserAdBlocker.setAllowlistedHosts(setOf("safe-site.example"))
            assertTrue(BrowserAdBlocker.isPausedForHost("www.safe-site.example"))
            assertFalse(BrowserAdBlocker.isPausedForHost("other-site.example"))

            // DOCUMENT_START_SCRIPT embeds skip list & popunder/overlay shields
            val dsJs = BrowserAdBlocker.buildDocumentStartScript(setOf("safe-site.example"))
            assertTrue(dsJs.contains("safe-site.example"))
            assertTrue(dsJs.contains("isClickjackOverlay"))
            assertTrue(dsJs.contains("dummyWin"))
        } finally {
            BrowserAdBlocker.clearDynamicRulesForTest()
            BrowserAdBlocker.setEnabled(prevEnabled)
        }
    }
}
