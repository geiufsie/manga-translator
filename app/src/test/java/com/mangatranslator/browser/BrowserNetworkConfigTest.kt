package com.mangatranslator.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserNetworkConfigTest {

    @Test
    fun isValidDohUrl_acceptsOnlyHttpsWithHost() {
        assertTrue(BrowserNetworkConfig.isValidDohUrl("https://cloudflare-dns.com/dns-query"))
        assertTrue(BrowserNetworkConfig.isValidDohUrl("https://dns.google/dns-query"))
        assertFalse(BrowserNetworkConfig.isValidDohUrl("http://dns.google/dns-query"))
        assertFalse(BrowserNetworkConfig.isValidDohUrl("https://"))
        assertFalse(BrowserNetworkConfig.isValidDohUrl("https://bad host/dns-query"))
        assertFalse(BrowserNetworkConfig.isValidDohUrl(""))
    }

    @Test
    fun resolveDohUrl_respectsProviderAndCustomValidation() {
        assertNull(BrowserNetworkConfig.resolveDohUrl(NetworkSettings(dohProvider = DohProvider.OFF)))
        assertEquals(
            DohProvider.CLOUDFLARE.url,
            BrowserNetworkConfig.resolveDohUrl(NetworkSettings(dohProvider = DohProvider.CLOUDFLARE))
        )
        assertNull(
            BrowserNetworkConfig.resolveDohUrl(
                NetworkSettings(dohProvider = DohProvider.CUSTOM, customDohUrl = "http://insecure")
            )
        )
        assertEquals(
            "https://my.doh/dns-query",
            BrowserNetworkConfig.resolveDohUrl(
                NetworkSettings(dohProvider = DohProvider.CUSTOM, customDohUrl = "https://my.doh/dns-query")
            )
        )
    }

    @Test
    fun proxyValidation_andRuleGeneration() {
        assertFalse(BrowserNetworkConfig.isValidProxy(ProxyConfig(true, ProxyScheme.HTTP, "", 8080)))
        assertFalse(BrowserNetworkConfig.isValidProxy(ProxyConfig(true, ProxyScheme.HTTP, "127.0.0.1", 0)))
        assertFalse(BrowserNetworkConfig.isValidProxy(ProxyConfig(true, ProxyScheme.HTTP, "127.0.0.1", 70000)))
        assertFalse(BrowserNetworkConfig.isValidProxy(ProxyConfig(true, ProxyScheme.HTTP, "bad host!", 8080)))

        val socks = ProxyConfig(true, ProxyScheme.SOCKS5, "127.0.0.1", 1080)
        assertTrue(BrowserNetworkConfig.isValidProxy(socks))
        assertEquals("socks5://127.0.0.1:1080", BrowserNetworkConfig.buildProxyRule(socks))
        assertNull(BrowserNetworkConfig.buildProxyRule(socks.copy(enabled = false)))
    }

    @Test
    fun normalizeInputToUrl_handlesUrlsHostsAndQueries() {
        assertEquals("https://mangadex.org/", BrowserNetworkConfig.normalizeInputToUrl("https://mangadex.org/"))
        assertEquals("http://example.com", BrowserNetworkConfig.normalizeInputToUrl("http://example.com"))
        assertEquals("https://mangadex.org", BrowserNetworkConfig.normalizeInputToUrl("mangadex.org"))
        assertTrue(BrowserNetworkConfig.normalizeInputToUrl("one piece chapter 1").startsWith("https://www.google.com/search?q="))
        assertEquals("about:blank", BrowserNetworkConfig.normalizeInputToUrl("   "))
    }

    @Test
    fun shouldInterceptWithDoh_bypassesWhenSystemVpnActive() {
        val cf = NetworkSettings(dohProvider = DohProvider.CLOUDFLARE)
        val off = NetworkSettings(dohProvider = DohProvider.OFF)

        assertTrue(BrowserNetworkConfig.shouldInterceptWithDoh(cf, isSystemVpnActive = false))
        assertFalse(BrowserNetworkConfig.shouldInterceptWithDoh(cf, isSystemVpnActive = true))
        assertFalse(BrowserNetworkConfig.shouldInterceptWithDoh(off, isSystemVpnActive = false))
        assertFalse(BrowserNetworkConfig.shouldInterceptWithDoh(off, isSystemVpnActive = true))
    }

    @Test
    fun summary_reportsVpnBypassClearly() {
        val cf = NetworkSettings(dohProvider = DohProvider.CLOUDFLARE)
        val sVpn = BrowserNetworkConfig.summary(cf, isSystemVpnActive = true)
        assertTrue(sVpn.contains("DoH=BYPASSED(VPN)"))
        assertTrue(sVpn.contains("VPN=ON"))

        val sNoVpn = BrowserNetworkConfig.summary(cf, isSystemVpnActive = false)
        assertTrue(sNoVpn.contains("DoH=CLOUDFLARE"))
        assertFalse(sNoVpn.contains("VPN=ON"))
    }
}
