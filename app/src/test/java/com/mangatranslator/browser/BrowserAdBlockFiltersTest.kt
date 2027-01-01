package com.mangatranslator.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.StringReader

class BrowserAdBlockFiltersTest {

    @Test
    fun parseFilterListText_handlesEasyListHostsAndExceptionsSafely() {
        val sample = """
            ! EasyList sample
            [Adblock Plus 2.0]
            # hosts comment
            0.0.0.0 pop-tracker.example
            127.0.0.1 banner-cdn.example
            127.0.0.1 localhost
            ||new-ad-network.biz^
            ||thirdparty-pop.xyz^${'$'}third-party,script
            ||bad-scoped.com^${'$'}domain=onlyhere.com
            ||skip-path.com/ads/^
            ||skip-wildcard-*.com^
            ||skip-first-party.com^${'$'}~third-party
            ||skip-redirect.com^${'$'}redirect=empty
            example.com##.cosmetic-rule
            @@||safe-partner.example^
            @@||scoped-exc.example^${'$'}domain=site.com
        """.trimIndent()

        val blocked = HashSet<String>()
        val exceptions = HashSet<String>()
        BrowserAdBlockFilters.parseFilterListText(sample, blocked, exceptions)

        assertTrue(blocked.contains("pop-tracker.example"))
        assertTrue(blocked.contains("banner-cdn.example"))
        assertTrue(blocked.contains("new-ad-network.biz"))
        assertTrue(blocked.contains("thirdparty-pop.xyz"))

        // Unsafe / overly complex / cosmetic / localhost rules must NOT enter global domain set
        assertFalse(blocked.contains("localhost"))
        assertFalse(blocked.contains("bad-scoped.com"))
        assertFalse(blocked.contains("skip-path.com"))
        assertFalse(blocked.contains("skip-first-party.com"))
        assertFalse(blocked.contains("skip-redirect.com"))

        // Exceptions
        assertTrue(exceptions.contains("safe-partner.example"))
        assertFalse(exceptions.contains("scoped-exc.example"))
    }

    @Test
    fun serializeAndDeserializeCompiled_roundTripsAccurately() {
        val rules = CompiledAdBlockRules(
            blockedDomains = linkedSetOf("ads1.example", "pop2.example"),
            exceptionDomains = linkedSetOf("ok.example"),
            updatedAtMs = 1798791234567L
        )
        val serialized = BrowserAdBlockFilters.serializeCompiled(rules)
        val restored = BrowserAdBlockFilters.deserializeCompiled(BufferedReader(StringReader(serialized)))

        assertEquals(rules.updatedAtMs, restored.updatedAtMs)
        assertEquals(rules.blockedDomains, restored.blockedDomains)
        assertEquals(rules.exceptionDomains, restored.exceptionDomains)
    }

    @Test
    fun normalizeFilterDomain_rejectsIpsAndMalformedEntries() {
        assertEquals("ad.example.com", BrowserAdBlockFilters.normalizeFilterDomain("  AD.Example.COM. "))
        assertEquals(null, BrowserAdBlockFilters.normalizeFilterDomain("127.0.0.1"))
        assertEquals(null, BrowserAdBlockFilters.normalizeFilterDomain("localhost"))
        assertEquals(null, BrowserAdBlockFilters.normalizeFilterDomain("ab"))
        assertEquals(null, BrowserAdBlockFilters.normalizeFilterDomain("foo..bar.com"))
        assertEquals(null, BrowserAdBlockFilters.normalizeFilterDomain("device.local"))
    }
}
