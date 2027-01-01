package com.mangatranslator.browser

import android.util.Log
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lightweight Brave / Cốc Cốc-style built-in ad & tracker blocker for [BrowserActivity].
 *
 * Layers:
 *  1. Fast O(labels) domain/subdomain blocklist matching in `shouldInterceptRequest` (works with
 *     VPN both ON and OFF, never touches main-frame documents, virtual `/__mt_translated__/` URLs,
 *     same-host assets, or anti-bot/CAPTCHA hosts).
 *  2. Top-level ad/pop-under redirect blocking in `shouldOverrideUrlLoading`.
 *  3. Conservative cosmetic CSS hiding (`COSMETIC_HIDE_CSS_JS`) injected on `onPageFinished`.
 *
 * Logs under tag [TAG] without printing query strings, cookies, or tokens.
 */
object BrowserAdBlocker {

    const val TAG = "MTAdBlock"

    @Volatile private var enabled: Boolean = true
    @Volatile private var currentPageUrl: String = ""
    @Volatile private var currentPageHost: String? = null
    @Volatile private var dynamicBlockedDomains: Set<String> = emptySet()
    @Volatile private var dynamicExceptionDomains: Set<String> = emptySet()
    @Volatile private var dynamicRulesUpdatedAtMs: Long = 0L
    @Volatile private var allowlistedHosts: Set<String> = emptySet()
    private val pageBlockedCount = AtomicInteger(0)
    private val totalBlockedCount = AtomicInteger(0)

    // 1x1 transparent GIF (43 bytes) returned for blocked image requests so no broken icons appear.
    private val TRANSPARENT_GIF: ByteArray = byteArrayOf(
        0x47, 0x49, 0x46, 0x38, 0x39, 0x61, 0x01, 0x00,
        0x01, 0x00, 0x80.toByte(), 0x00, 0x00, 0x00, 0x00, 0x00,
        0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x21, 0xF9.toByte(), 0x04, 0x01, 0x00,
        0x00, 0x00, 0x00, 0x2C, 0x00, 0x00, 0x00, 0x00,
        0x01, 0x00, 0x01, 0x00, 0x00, 0x02, 0x02, 0x44,
        0x01, 0x00, 0x3B
    )

    private val EMPTY_BYTES = ByteArray(0)

    private val RESPONSE_HEADERS = mapOf(
        "Access-Control-Allow-Origin" to "*",
        "Cache-Control" to "max-age=3600"
    )

    /**
     * Domains that must never be blocked (manga platforms, CDNs, shared static hosts,
     * and anti-bot/verification infrastructure).
     */
    val SAFE_HOST_EXCEPTIONS: Set<String> = hashSetOf(
        // Official manga platforms & CDNs
        "mangaplus.shueisha.co.jp",
        "viz.com",
        "webtoons.com",
        "pstatic.net",
        "line-scdn.net",
        "kakao.com",
        "kakaocdn.net",
        "tapas.io",
        "comikey.com",
        "shonenjumpplus.com",
        "comic-action.com",
        "pocketcomics.com",
        "kodansha.us",
        // Popular community/unofficial manga platforms & image CDNs
        "mangadex.org",
        "mangadex.network",
        "nhentai.net",
        "nhentai.to",
        "hitomi.la",
        "gold-usergeneratedcontent.net",
        "comick.io",
        "comick.app",
        "bato.to",
        // Verification, CAPTCHA, and shared static asset CDNs
        "cloudflare.com",
        "challenges.cloudflare.com",
        "hcaptcha.com",
        "recaptcha.net",
        "gstatic.com",
        "googleapis.com",
        "jsdelivr.net",
        "cdnjs.cloudflare.com",
        "unpkg.com",
        "fonts.googleapis.com",
        "fonts.gstatic.com"
    )

    /**
     * Curated ad networks, pop-under/redirect traps, trackers, analytics, and crypto-miners
     * common across global and Vietnamese web/manga sites.
     */
    val BLOCKED_DOMAINS: Set<String> = hashSetOf(
        // Major ad networks & Google ads/analytics
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "googletagservices.com",
        "googletagmanager.com",
        "google-analytics.com",
        "adservice.google.com",
        "adservice.google.com.vn",
        "amazon-adsystem.com",
        "advertising.com",
        "adnxs.com",
        "adform.net",
        "adroll.com",
        "adsrvr.org",
        "adsafeprotected.com",
        "admob.com",
        "adcolony.com",
        "media.net",
        "criteo.com",
        "criteo.net",
        "pubmatic.com",
        "rubiconproject.com",
        "openx.net",
        "casalemedia.com",
        "smartadserver.com",
        "inmobi.com",
        "applovin.com",
        "ironsrc.com",
        "vungle.com",
        "tapjoy.com",
        "fyber.com",
        "unityads.unity3d.com",
        "yieldmo.com",
        "33across.com",
        "sharethrough.com",
        "teads.tv",
        "triplelift.com",
        "indexww.com",
        "zedo.com",
        "rtbhouse.com",
        "servedbyadbutler.com",
        "moatads.com",
        "doubleverify.com",

        // Pop-unders, clickjack & aggressive manga-site ad networks
        "popads.net",
        "popcash.net",
        "popunder.net",
        "propellerads.com",
        "propellerclick.com",
        "adsterra.com",
        "exoclick.com",
        "exosrv.com",
        "realsrv.com",
        "magsrv.com",
        "juicyads.com",
        "trafficjunky.net",
        "trafficjunky.com",
        "trafficfactory.biz",
        "trafficstars.com",
        "tsyndicate.com",
        "tsyndicate.net",
        "clickadu.com",
        "hilltopads.net",
        "hilltopads.com",
        "ad-maven.com",
        "admaven.com",
        "monetag.com",
        "adskeeper.co.uk",
        "adskeeper.com",
        "mgid.com",
        "taboola.com",
        "outbrain.com",
        "revcontent.com",
        "onclickalgo.com",
        "onclickmax.com",
        "onclicksuper.com",
        "onclickprediction.com",
        "onclkds.com",
        "acscdn.com",
        "highperformanceformat.com",
        "highcpmgate.com",
        "highcpmrevenuegate.com",
        "effectivegatecpm.com",
        "profitablegatecpm.com",
        "profitabledisplaynetwork.com",
        "adtng.com",
        "adspyglass.com",
        "adxadserv.com",
        "alwingulla.com",
        "aswpsd.com",
        "a-ads.com",
        "bidvertiser.com",
        "cpx.to",
        "dolohen.com",
        "ero-advertising.com",
        "evadav.com",
        "galaksion.com",
        "kadam.net",
        "mellowads.com",
        "mobicow.com",
        "nativeads.com",
        "notix.io",
        "plugrush.com",
        "pushground.com",
        "pushwoosh.com",
        "richads.com",
        "richpush.co",
        "rollerads.com",
        "runative-syndicate.com",
        "vlitag.com",
        "yllix.com",
        "zeroredirect1.com",
        "yandexadexchange.net",
        // Additional common manga/adult/VN/VN-comic pop-under & banner networks
        "a.magsrv.com",
        "s.magsrv.com",
        "a.pemsrv.com",
        "s.pemsrv.com",
        "pemsrv.com",
        "a.exdynsrv.com",
        "exdynsrv.com",
        "a.orbsrv.com",
        "orbsrv.com",
        "syndication.exdynsrv.com",
        "syndication.exosrv.com",
        "syndication.realsrv.com",
        "go.reebr.com",
        "reebr.com",
        "bvtpk.com",
        "fpyf8.com",
        "nap5k.com",
        "izcle.com",
        "d3iz6lralvg77g.cloudfront.net",
        "chaturbate.com",
        "bongacams.com",
        "stripchat.com",
        "livejasmin.com",
        "camsoda.com",
        "myfreecams.com",
        "adxpansion.com",
        "adscompass.com",
        "adsupply.com",
        "adnium.com",
        "adxp.net",
        "bannertrack.net",
        "bidswitch.net",
        "clickadilla.com",
        "clickaine.com",
        "clksite.com",
        "doubleclick.com",
        "dtscout.com",
        "exmarketplace.com",
        "fastclick.net",
        "juicyads.in",
        "linkshrink.net",
        "maxonclick.com",
        "onclickperformance.com",
        "onclicktop.com",
        "popmyads.com",
        "popunder.ru",
        "propeller-tracking.com",
        "pushance.com",
        "pushengage.com",
        "pushprofit.net",
        "rkdms.com",
        "servebom.com",
        "skimresources.com",
        "smartpop.com",
        "sstatic1.histats.com",
        "trafficbass.com",
        "trafficforce.com",
        "trafficshop.com",
        "ad.twinrdengine.com",
        "twinrdengine.com",
        "twinrdsyn.com",
        "twinrdsrv.com",
        // Observed ad redirect / iframe hosts on hitomi.la
        "ads-6.jp",
        "enrtx.com",
        "jkxxx.com",
        "u-a-l.com",
        "undertone.com",
        "viralize.tv",
        "webpushs.com",
        "whoson.com",
        "wpu.sh",
        "x264.com",
        "zlp6s.com",
        "zone.adsterra.com",
        "syndication.optimizesrv.com",
        "optimizesrv.com",
        "ptauxeg.com",
        "gugik.com",
        "oardn.com",
        "l00.su",
        "adk2x.com",
        "adplxmd.com",
        "ads.betfair.com",
        "ads.yahoo.com",
        "bidgear.com",
        "mgid.vn",
        "ad.doubleclick.net",
        "static.doubleclick.net",
        "pagead2.googlesyndication.com",
        "tpc.googlesyndication.com",
        "partner.googleadservices.com",

        // Ad-shortener traps commonly wrapped on comic links
        "sh.st",
        "shorte.st",
        "adfly.com",
        "adf.ly",
        "ouo.io",
        "ouo.press",
        "linkvertise.com",

        // Vietnamese ad networks
        "admicro.vn",
        "eclick.vn",
        "adnetwork.vn",
        "adtrue.com",
        "ambientdigitalgroup.com",
        "anthill.vn",
        "appier.net",
        "novanet.vn",
        "polyad.net",
        "urekamedia.com",

        // Trackers, analytics & telemetry
        "scorecardresearch.com",
        "quantserve.com",
        "betrad.com",
        "hotjar.com",
        "chartbeat.com",
        "clarity.ms",
        "mixpanel.com",
        "amplitude.com",
        "branch.io",
        "appsflyer.com",
        "adjust.com",
        "bugsnag.com",
        "demdex.net",
        "krxd.net",
        "bluekai.com",
        "agkn.com",
        "rlcdn.com",
        "exelator.com",
        "eyeota.net",
        "tapad.com",
        "bkrtx.com",
        "analytics.tiktok.com",
        "ads-twitter.com",
        "ads.twitter.com",
        "static.ads-twitter.com",
        "an.facebook.com",
        "tr.facebook.com",
        "connect.facebook.net",
        "mc.yandex.ru",
        "an.yandex.ru",
        "awaps.yandex.net",
        "statcounter.com",
        "histats.com",
        "whos.amung.us",
        "flagcounter.com",

        // In-browser crypto miners
        "coin-hive.com",
        "coinhive.com",
        "jsecoin.com",
        "crypto-loot.com",
        "cryptoloot.pro",
        "webminepool.com"
    )

    private val THIRD_PARTY_AD_PATHS = arrayOf(
        "/pagead/",
        "/popunder.js",
        "/pop_under.js",
        "/adserver.js",
        "/adserver/",
        "/pop.js",
        "/popads",
        "/prebid",
        "/gpt/pubads",
        "/adsbygoogle",
        "/vast.xml",
        "/vpaid",
        "/revive/",
        "/adx/",
        "/adsystem/"
    )

    private val IMAGE_EXTENSIONS = arrayOf(".jpg", ".jpeg", ".png", ".webp", ".avif", ".gif", ".bmp")

    /**
     * Builds the early `DOCUMENT_START_SCRIPT` injected via `WebViewCompat.addDocumentStartJavaScript`
     * before any site script runs. Neutralizes popunders (`window.open`), transparent clickjack
     * overlays, `beforeunload` hijack traps, and flashes of ad slots.
     */
    fun buildDocumentStartScript(skipHosts: Set<String> = allowlistedHosts): String {
        val skipJson = if (skipHosts.isEmpty()) {
            "[]"
        } else {
            skipHosts.joinToString(prefix = "[", postfix = "]") { h ->
                "\"" + h.lowercase(Locale.ROOT).replace("\\", "").replace("\"", "") + "\""
            }
        }
        return """
            (function(){
              try {
                if (window.__mtShieldInstalled) return;
                window.__mtShieldInstalled = true;
                var skip = $skipJson;
                var host = (location.hostname || '').toLowerCase();
                for (var si = 0; si < skip.length; si++) {
                  var s = skip[si];
                  if (host === s || (s.length > 0 && host.endsWith('.' + s))) return;
                }
                // 1) Neutralize unsolicited window.open popunders without breaking callers
                var dummyWin = {
                  closed: true,
                  focus: function(){},
                  blur: function(){},
                  close: function(){},
                  postMessage: function(){},
                  location: { href: '', replace: function(){}, assign: function(){} },
                  document: { write: function(){}, writeln: function(){}, open: function(){}, close: function(){} }
                };
                try {
                  Object.defineProperty(window, 'open', {
                    configurable: true,
                    writable: false,
                    value: function(){ return dummyWin; }
                  });
                } catch (eOpen) {
                  window.open = function(){ return dummyWin; };
                }
                // 2) Neutralize transparent full-screen clickjack overlays common on manga/comic sites
                function isClickjackOverlay(el) {
                  if (!el || el.nodeType !== 1 || el === document.body || el === document.documentElement) return false;
                  var tag = (el.tagName || '').toUpperCase();
                  if (tag !== 'DIV' && tag !== 'A' && tag !== 'INS' && tag !== 'SECTION') return false;
                  if (el.hasAttribute('data-mt-shield-safe')) return false;
                  var cs = window.getComputedStyle(el);
                  if (!cs) return false;
                  if (cs.position !== 'fixed' && cs.position !== 'absolute') return false;
                  var z = parseInt(cs.zIndex, 10);
                  if (isNaN(z) || z < 999) return false;
                  var r = el.getBoundingClientRect();
                  var vpW = window.innerWidth || 400;
                  var vpH = window.innerHeight || 800;
                  if (r.width < vpW * 0.60 || r.height < vpH * 0.50) return false;
                  if (el.querySelector('img, canvas, video, input, textarea, select, button, form, iframe')) return false;
                  var txt = (el.textContent || '').trim();
                  if (txt.length > 30) return false;
                  // Must look transparent/empty (not a real reader UI sheet)
                  var bg = (cs.backgroundColor || '').replace(/\s+/g, '');
                  var op = parseFloat(cs.opacity);
                  var transparent = (isNaN(op) || op < 0.15) || bg === 'transparent' || bg === 'rgba(0,0,0,0)';
                  return transparent;
                }
                function killOverlays() {
                  try {
                    var list = document.querySelectorAll('body > div, body > a, body > ins, body > section');
                    for (var i = 0; i < list.length; i++) {
                      var el = list[i];
                      if (isClickjackOverlay(el)) {
                        el.style.setProperty('display', 'none', 'important');
                        el.style.setProperty('pointer-events', 'none', 'important');
                      }
                    }
                  } catch (eOv) {}
                }
                document.addEventListener('click', function(ev) {
                  var t = ev.target;
                  if (isClickjackOverlay(t)) {
                    ev.preventDefault();
                    ev.stopImmediatePropagation();
                    t.style.setProperty('display', 'none', 'important');
                    t.style.setProperty('pointer-events', 'none', 'important');
                  }
                }, true);
                var pending = false;
                function scheduleKill() {
                  if (pending) return;
                  pending = true;
                  setTimeout(function(){ pending = false; killOverlays(); }, 250);
                }
                if (typeof MutationObserver !== 'undefined') {
                  var mo = new MutationObserver(scheduleKill);
                  document.addEventListener('DOMContentLoaded', function() {
                    if (document.body) {
                      mo.observe(document.body, { childList: true, subtree: false });
                    }
                    killOverlays();
                  }, { once: true });
                }
              } catch (e) {}
            })();
        """.trimIndent()
    }

    /**
     * Conservative cosmetic filter injected on `onPageFinished`.
     * Uses only unambiguous ad/tracker selectors so manga reader containers and words like
     * `header`, `read`, `load`, `padded`, or `shadow` are never accidentally hidden.
     */
    const val COSMETIC_HIDE_CSS_JS: String = """
        (function(){
          try {
            var ID = 'mt-adblock-css';
            if (document.getElementById(ID)) return;
            var style = document.createElement('style');
            style.id = ID;
            style.type = 'text/css';
            style.textContent = [
              'ins.adsbygoogle',
              '.adsbygoogle',
              '.adsbygoogle-noablate',
              '[id^="div-gpt-ad"]',
              '[id^="google_ads_iframe"]',
              '[id^="aswift_"]',
              '[data-ad-slot]',
              '[data-ad-client]',
              '[data-ad-unit]',
              '[data-google-query-id]',
              'iframe[src*="doubleclick.net"]',
              'iframe[src*="googlesyndication.com"]',
              'iframe[src*="googleadservices.com"]',
              'iframe[src*="exoclick.com"]',
              'iframe[src*="exosrv.com"]',
              'iframe[src*="exdynsrv.com"]',
              'iframe[src*="pemsrv.com"]',
              'iframe[src*="orbsrv.com"]',
              'iframe[src*="optimizesrv.com"]',
              'iframe[src*="bidgear.com"]',
              'iframe[src*="popads.net"]',
              'iframe[src*="popcash.net"]',
              'iframe[src*="adsterra.com"]',
              'iframe[src*="juicyads.com"]',
              'iframe[src*="trafficjunky"]',
              'iframe[src*="realsrv.com"]',
              'iframe[src*="magsrv.com"]',
              'iframe[src*="tsyndicate.com"]',
              'iframe[src*="highperformanceformat.com"]',
              'iframe[src*="effectivegatecpm.com"]',
              'iframe[src*="profitabledisplaynetwork.com"]',
              'iframe[src*="adskeeper"]',
              'iframe[src*="mgid."]',
              'iframe[src*="taboola.com"]',
              'iframe[src*="outbrain.com"]',
              'iframe[src*="chaturbate.com"]',
              'iframe[src*="stripchat.com"]',
              'iframe[src*="bongacams.com"]',
              'iframe[src*="ads-6.jp"]',
              'iframe[src*="enrtx.com"]',
              'iframe[src*="jkxxx.com"]',
              '.advertisement',
              'section.advertisement',
              '[id^="ad-"]',
              '[class^="ad-"]',
              '.ad-container',
              '.ad-banner',
              '.ad-wrapper',
              '.ads-container',
              '.ads-banner',
              '.ads-wrapper',
              '.ad-box',
              '.ads-box',
              '.ad-slot',
              '.ad_slot',
              '.ad-unit',
              '.ad-top',
              '.reader-ad',
              '.popunder',
              '.popup-ad',
              '.sticky-ad',
              '.floating-ad',
              '.bottom-ad',
              '.top-ad',
              '.interstitial-ad',
              '.banner-ad',
              '.native-ad',
              '.sponsored-ad',
              '[class*="popunder" i]',
              '[id*="popunder" i]',
              '[class*="mgid" i]',
              '[id*="taboola" i]',
              '[id*="outbrain" i]',
              '[class*="adsterra" i]',
              'a[href*="popads.net"]',
              'a[href*="exoclick.com"]',
              'a[href*="exosrv.com"]',
              'a[href*="exdynsrv.com"]',
              'a[href*="pemsrv.com"]',
              'a[href*="orbsrv.com"]',
              'a[href*="magsrv.com"]',
              'a[href*="tsyndicate.com"]',
              'a[href*="adsterra.com"]',
              'a[href*="highperformanceformat.com"]',
              'a[href*="effectivegatecpm.com"]',
              'a[href*="profitabledisplaynetwork.com"]',
              'a[href*="trafficjunky"]',
              'a[href*="juicyads.com"]',
              'a[href*="ads-6.jp"]',
              'a[href*="enrtx.com"]',
              'a[href*="jkxxx.com"]'
            ].join(',') + ' { display:none !important; visibility:hidden !important; height:0 !important; min-height:0 !important; margin:0 !important; padding:0 !important; overflow:hidden !important; }';
            (document.head || document.documentElement).appendChild(style);
            function collapseEmptyAdSlots() {
              try {
                var vpW = window.innerWidth || document.documentElement.clientWidth || 400;
                var vpH = window.innerHeight || document.documentElement.clientHeight || 800;
                var blocks = document.querySelectorAll('div, section, aside');
                for (var i = 0; i < blocks.length; i++) {
                  var el = blocks[i];
                  if (el === document.body || el.hasAttribute('data-mt-ad-collapsed')) continue;
                  var r = el.getBoundingClientRect();
                  if (r.top < -20 || r.top > vpH * 0.55) continue;
                  if (r.width < vpW * 0.50 || r.height < 40 || r.height > 520) continue;
                  if ((el.textContent || '').trim().length > 0) continue;
                  if (el.querySelector('img, button, a, input, select, textarea, svg, canvas, video, picture')) continue;
                  // Collapse only truly empty reserved boxes (or boxes holding solely blocked scripts/iframes/ins)
                  el.setAttribute('data-mt-ad-collapsed', '1');
                  el.style.setProperty('display', 'none', 'important');
                  el.style.setProperty('height', '0px', 'important');
                  el.style.setProperty('min-height', '0px', 'important');
                  el.style.setProperty('margin', '0px', 'important');
                  el.style.setProperty('padding', '0px', 'important');
                }
              } catch (e2) {}
            }
            collapseEmptyAdSlots();
            setTimeout(collapseEmptyAdSlots, 600);
            setTimeout(collapseEmptyAdSlots, 1600);
            setTimeout(collapseEmptyAdSlots, 3000);
          } catch (e) {}
        })();
    """

    fun isEnabled(): Boolean = enabled

    fun setEnabled(value: Boolean) {
        enabled = value
        Log.i(TAG, "AdBlocker enabled=$value rules=${getCompiledRuleCount()}")
    }

    fun installDynamicRules(blocked: Set<String>, exceptions: Set<String>, updatedAtMs: Long) {
        dynamicBlockedDomains = blocked
        dynamicExceptionDomains = exceptions
        dynamicRulesUpdatedAtMs = updatedAtMs
    }

    fun clearDynamicRulesForTest() {
        dynamicBlockedDomains = emptySet()
        dynamicExceptionDomains = emptySet()
        dynamicRulesUpdatedAtMs = 0L
        allowlistedHosts = emptySet()
    }

    fun getCompiledRuleCount(): Int = BLOCKED_DOMAINS.size + dynamicBlockedDomains.size

    fun getDynamicRulesUpdatedAtMs(): Long = dynamicRulesUpdatedAtMs

    fun setAllowlistedHosts(hosts: Set<String>) {
        allowlistedHosts = hosts.mapNotNull { it.trim().trimEnd('.').lowercase(Locale.ROOT).takeIf(String::isNotEmpty) }.toHashSet()
    }

    fun getAllowlistedHosts(): Set<String> = allowlistedHosts

    fun isPausedForHost(host: String?): Boolean {
        if (host.isNullOrBlank() || allowlistedHosts.isEmpty()) return false
        return matchesDomainSet(host.lowercase(Locale.ROOT).trimEnd('.'), allowlistedHosts)
    }

    fun isPausedForCurrentPage(): Boolean = isPausedForHost(currentPageHost)

    fun getPageBlockedCount(): Int = pageBlockedCount.get()

    fun getTotalBlockedCount(): Int = totalBlockedCount.get()

    /** Resets per-page stats and updates the active page host for same-origin protection. */
    fun onPageStarted(url: String?) {
        val prev = pageBlockedCount.getAndSet(0)
        if (prev > 0 && currentPageHost != null) {
            Log.d(TAG, "Page left host=$currentPageHost blocked=$prev")
        }
        currentPageUrl = url.orEmpty()
        currentPageHost = extractHost(url)
    }

    fun clearCurrentPage() {
        currentPageUrl = ""
        currentPageHost = null
        pageBlockedCount.set(0)
    }

    /** Pure-JVM host extractor (strips scheme, userinfo, port, path, trailing dot; lowercases). */
    fun extractHost(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val trimmed = url.trim()
        val schemeIdx = trimmed.indexOf("://")
        if (schemeIdx <= 0) return null
        val scheme = trimmed.substring(0, schemeIdx).lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") return null
        var rest = trimmed.substring(schemeIdx + 3)
        val endIdx = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
        if (endIdx >= 0) rest = rest.substring(0, endIdx)
        val atIdx = rest.lastIndexOf('@')
        if (atIdx >= 0) rest = rest.substring(atIdx + 1)
        val host = if (rest.startsWith('[')) {
            val closeIdx = rest.indexOf(']')
            if (closeIdx <= 1) return null
            rest.substring(1, closeIdx)
        } else {
            val colonIdx = rest.indexOf(':')
            if (colonIdx >= 0) rest.substring(0, colonIdx) else rest
        }
        val normalized = host.trim().trimEnd('.').lowercase(Locale.ROOT)
        return normalized.takeIf { it.isNotEmpty() }
    }

    /** Fast exact or dot-boundary suffix match against [domainSet]. */
    fun matchesDomainSet(host: String, domainSet: Set<String>): Boolean {
        var candidate = host.lowercase(Locale.ROOT).trimEnd('.')
        while (candidate.isNotEmpty()) {
            if (candidate in domainSet) return true
            val dot = candidate.indexOf('.')
            if (dot < 0 || dot == candidate.lastIndex) break
            candidate = candidate.substring(dot + 1)
        }
        return false
    }

    fun isBlockedHost(host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        val normalized = host.lowercase(Locale.ROOT).trimEnd('.')
        if (matchesDomainSet(normalized, SAFE_HOST_EXCEPTIONS)) return false
        if (dynamicExceptionDomains.isNotEmpty() && matchesDomainSet(normalized, dynamicExceptionDomains)) return false
        if (matchesDomainSet(normalized, BLOCKED_DOMAINS)) return true
        return dynamicBlockedDomains.isNotEmpty() && matchesDomainSet(normalized, dynamicBlockedDomains)
    }

    /**
     * Pure-JVM decision method for subresource interception.
     * Never blocks main-frame documents, translated virtual URLs, same-host requests,
     * non-HTTP(S) URLs, or safe manga/verification hosts.
     */
    fun shouldBlockUrl(
        url: String?,
        pageUrl: String? = currentPageUrl,
        isMainFrame: Boolean = false
    ): Boolean {
        if (isMainFrame || url.isNullOrBlank()) return false
        if (url.contains("/__mt_translated__/")) return false
        val host = extractHost(url) ?: return false
        val pageHost = if (pageUrl === currentPageUrl || pageUrl == currentPageUrl) {
            currentPageHost
        } else {
            extractHost(pageUrl)
        }
        if (pageHost != null && host == pageHost) return false
        if (matchesDomainSet(host, SAFE_HOST_EXCEPTIONS)) return false
        if (dynamicExceptionDomains.isNotEmpty() && matchesDomainSet(host, dynamicExceptionDomains)) return false
        if (matchesDomainSet(host, BLOCKED_DOMAINS)) return true
        if (dynamicBlockedDomains.isNotEmpty() && matchesDomainSet(host, dynamicBlockedDomains)) return true
        val lowerPath = extractPathLower(url)
        // Avoid false positives on direct manga page image URLs via generic path heuristics
        if (IMAGE_EXTENSIONS.any { lowerPath.endsWith(it) }) return false
        return THIRD_PARTY_AD_PATHS.any { lowerPath.contains(it) }
    }

    /** Used in `shouldOverrideUrlLoading` to stop clickjack/pop-under redirects to ad networks. */
    fun isAdRedirectUrl(url: String?): Boolean {
        if (!enabled || isPausedForCurrentPage() || url.isNullOrBlank()) return false
        val host = extractHost(url) ?: return false
        return isBlockedHost(host)
    }

    fun recordRedirectBlocked(url: String?) {
        val page = pageBlockedCount.incrementAndGet()
        totalBlockedCount.incrementAndGet()
        Log.d(TAG, "Blocked redirect host=${extractHost(url) ?: "?"} (page=$page)")
    }

    /**
     * Intercepts ad/tracker subresource requests from `WebViewClient.shouldInterceptRequest`.
     * Runs independently of DoH/VPN state so ad blocking works identically with VPN ON or OFF.
     */
    fun interceptRequest(request: WebResourceRequest): WebResourceResponse? {
        if (!enabled || request.isForMainFrame || isPausedForCurrentPage()) return null
        val urlStr = request.url?.toString() ?: return null
        if (!shouldBlockUrl(urlStr, currentPageUrl, isMainFrame = false)) return null

        val pageCount = pageBlockedCount.incrementAndGet()
        totalBlockedCount.incrementAndGet()
        val host = extractHost(urlStr) ?: "?"
        if (pageCount <= 5 || pageCount % 10 == 0) {
            Log.d(TAG, "Blocked #$pageCount host=$host on page=${currentPageHost ?: "?"}")
        }
        val accept = request.requestHeaders?.entries
            ?.firstOrNull { it.key.equals("Accept", ignoreCase = true) }?.value.orEmpty()
        return createBlockedResponse(urlStr, accept)
    }

    private fun extractPathLower(url: String): String {
        val schemeIdx = url.indexOf("://")
        val afterScheme = if (schemeIdx >= 0) schemeIdx + 3 else 0
        val slashIdx = url.indexOf('/', afterScheme)
        if (slashIdx < 0) return ""
        val endIdx = url.indexOfAny(charArrayOf('?', '#'), slashIdx)
        val path = if (endIdx >= 0) url.substring(slashIdx, endIdx) else url.substring(slashIdx)
        return path.lowercase(Locale.ROOT)
    }

    private fun createBlockedResponse(url: String, acceptHeader: String): WebResourceResponse {
        val path = extractPathLower(url)
        val accept = acceptHeader.lowercase(Locale.ROOT)
        return when {
            path.endsWith(".css") || accept.contains("text/css") ->
                WebResourceResponse("text/css", "UTF-8", 200, "OK", RESPONSE_HEADERS, ByteArrayInputStream(EMPTY_BYTES))

            path.endsWith(".js") || path.endsWith(".mjs") || accept.contains("javascript") ->
                WebResourceResponse("application/javascript", "UTF-8", 200, "OK", RESPONSE_HEADERS, ByteArrayInputStream(EMPTY_BYTES))

            accept.startsWith("image/") ||
                path.endsWith(".gif") || path.endsWith(".png") ||
                path.endsWith(".jpg") || path.endsWith(".jpeg") ||
                path.endsWith(".webp") || path.endsWith(".avif") ||
                path.endsWith(".svg") ->
                WebResourceResponse("image/gif", null, 200, "OK", RESPONSE_HEADERS, ByteArrayInputStream(TRANSPARENT_GIF))

            accept.contains("text/html") ->
                WebResourceResponse("text/html", "UTF-8", 200, "OK", RESPONSE_HEADERS, ByteArrayInputStream(EMPTY_BYTES))

            else ->
                WebResourceResponse("text/plain", "UTF-8", 200, "OK", RESPONSE_HEADERS, ByteArrayInputStream(EMPTY_BYTES))
        }
    }
}
