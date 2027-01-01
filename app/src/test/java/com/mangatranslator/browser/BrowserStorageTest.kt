package com.mangatranslator.browser

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserStorageTest {

    private class InMemoryPrefs : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? =
            (data[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = EditorImpl()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        private inner class EditorImpl : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private val removals = mutableSetOf<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values?.toSet() }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removals.add(key) }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) data.clear()
                removals.forEach { data.remove(it) }
                data.putAll(pending)
            }
        }
    }

    @Test
    fun normalizeBookmarkUrl_validatesAndNormalizes() {
        assertEquals("https://mangadex.org/", BrowserStorage.normalizeBookmarkUrl("https://mangadex.org/"))
        assertEquals("http://example.com/ch1", BrowserStorage.normalizeBookmarkUrl("http://example.com/ch1"))
        assertEquals("http://Example.COM/ch1", BrowserStorage.normalizeBookmarkUrl("HTTP://Example.COM/ch1"))
        assertEquals("https://mangadex.org", BrowserStorage.normalizeBookmarkUrl("mangadex.org"))
        assertEquals("https://192.168.1.10:8080/manga", BrowserStorage.normalizeBookmarkUrl("192.168.1.10:8080/manga"))
        assertEquals("https://localhost:3000/read", BrowserStorage.normalizeBookmarkUrl("localhost:3000/read"))
        assertEquals("https://example.com/search?a=1|2", BrowserStorage.normalizeBookmarkUrl("https://example.com/search?a=1|2"))
        assertEquals("https://example.com/truyện/chương-1", BrowserStorage.normalizeBookmarkUrl("https://example.com/truyện/chương-1"))

        assertNull(BrowserStorage.normalizeBookmarkUrl(""))
        assertNull(BrowserStorage.normalizeBookmarkUrl("   "))
        assertNull(BrowserStorage.normalizeBookmarkUrl("not a url"))
        assertNull(BrowserStorage.normalizeBookmarkUrl("https://bad host.com"))
        assertNull(BrowserStorage.normalizeBookmarkUrl("https://"))
        assertNull(BrowserStorage.normalizeBookmarkUrl("..."))
        assertNull(BrowserStorage.normalizeBookmarkUrl(".com"))
        assertNull(BrowserStorage.normalizeBookmarkUrl("a..b"))
        assertNull(BrowserStorage.normalizeBookmarkUrl("example."))
        assertNull(BrowserStorage.normalizeBookmarkUrl("https://-bad.com"))
        assertNull(BrowserStorage.normalizeBookmarkUrl("https://bad-.com"))
        assertNull(BrowserStorage.normalizeBookmarkUrl("https://mangadex.org:99999/"))
        assertNull(BrowserStorage.normalizeBookmarkUrl("https://example.com:0/"))
        assertNull(BrowserStorage.normalizeBookmarkUrl("localhost:99999"))
        assertNull(BrowserStorage.normalizeBookmarkUrl("javascript:alert(1)"))
        assertNull(BrowserStorage.normalizeBookmarkUrl("javascript:foo.bar()"))
        assertNull(BrowserStorage.normalizeBookmarkUrl("data:text/html,<h1>x</h1>"))
        assertNull(BrowserStorage.normalizeBookmarkUrl("file:///etc/passwd"))
        assertNull(BrowserStorage.normalizeBookmarkUrl("intent://scan/#Intent"))
        assertNull(BrowserStorage.normalizeBookmarkUrl("ftp://example.com/file"))
    }

    @Test
    fun canonicalUrlKey_andDisplayHelpers() {
        assertEquals(
            BrowserStorage.canonicalUrlKey("https://MangaDex.org"),
            BrowserStorage.canonicalUrlKey("https://mangadex.org:443/")
        )
        assertEquals(
            BrowserStorage.canonicalUrlKey("http://example.com"),
            BrowserStorage.canonicalUrlKey("http://example.com:80/")
        )
        assertEquals(
            BrowserStorage.canonicalUrlKey("https://example.com/ch/1#page=2"),
            BrowserStorage.canonicalUrlKey("https://EXAMPLE.com/ch/1")
        )
        assertEquals(
            BrowserStorage.canonicalUrlKey("https://EXAMPLE.com/search?a=1|2"),
            BrowserStorage.canonicalUrlKey("https://example.com:443/search?a=1|2#top")
        )
        assertFalse(
            BrowserStorage.canonicalUrlKey("https://mangadex.org/title/1") ==
                BrowserStorage.canonicalUrlKey("https://mangadex.org/title/2")
        )
        assertEquals("webtoons.com", BrowserStorage.displayHost("https://www.webtoons.com/en/"))
        assertEquals("M", BrowserStorage.siteInitial("mangadex", "https://mangadex.org/"))
        assertEquals("W", BrowserStorage.siteInitial("", "https://www.webtoons.com/"))
    }

    @Test
    fun ensureDefaultBookmarks_seedsOnceAndRespectsClear() {
        val prefs = InMemoryPrefs()
        assertTrue(BrowserStorage.loadBookmarks(prefs).isEmpty())

        BrowserStorage.ensureDefaultBookmarks(prefs)
        val defaults = BrowserStorage.loadBookmarks(prefs)
        assertEquals(BrowserStorage.DEFAULT_BOOKMARKS.size, defaults.size)

        // Delete everything and verify defaults are NOT re-added on next launch
        defaults.forEach { BrowserStorage.removeBookmark(prefs, it.url) }
        assertTrue(BrowserStorage.loadBookmarks(prefs).isEmpty())

        BrowserStorage.ensureDefaultBookmarks(prefs)
        assertTrue(BrowserStorage.loadBookmarks(prefs).isEmpty())
    }

    @Test
    fun addEditDeleteBookmark_handlesValidationInPlaceUpdateAndDeduplication() {
        val prefs = InMemoryPrefs()

        // Invalid URL is rejected
        assertFalse(BrowserStorage.addOrUpdateBookmark(prefs, "Bad", "javascript:alert(1)"))
        assertTrue(BrowserStorage.loadBookmarks(prefs).isEmpty())

        // Add bare host with blank title -> falls back to host
        assertTrue(BrowserStorage.addOrUpdateBookmark(prefs, "", "site-a.example"))
        assertTrue(BrowserStorage.addOrUpdateBookmark(prefs, "Site B", "https://site-b.example/"))

        var list = BrowserStorage.loadBookmarks(prefs)
        assertEquals(2, list.size)
        assertEquals("Site B", list[0].title)
        assertEquals("site-a.example", list[1].title)
        assertEquals("https://site-a.example", list[1].url)

        // Canonical match for isBookmarked
        assertTrue(BrowserStorage.isBookmarked(prefs, "https://site-a.example/"))

        // Edit Site B in-place -> stays at index 0
        assertTrue(BrowserStorage.addOrUpdateBookmark(prefs, "Site B Edited", "https://b2.example/path", originalUrl = "https://site-b.example/"))
        list = BrowserStorage.loadBookmarks(prefs)
        assertEquals(2, list.size)
        assertEquals("Site B Edited", list[0].title)
        assertEquals("https://b2.example/path", list[0].url)

        // Edit site-a URL to collide with Site B Edited -> deduplicated
        assertTrue(BrowserStorage.addOrUpdateBookmark(prefs, "Merged", "https://b2.example/path", originalUrl = "https://site-a.example/"))
        list = BrowserStorage.loadBookmarks(prefs)
        assertEquals(1, list.size)
        assertEquals("Merged", list[0].title)

        // Toggle removes it via canonical match
        assertFalse(BrowserStorage.toggleBookmark(prefs, "Merged", "https://B2.EXAMPLE/path"))
        assertTrue(BrowserStorage.loadBookmarks(prefs).isEmpty())

        // Toggle rejects non-HTTP / invalid URLs and never persists them
        assertFalse(BrowserStorage.toggleBookmark(prefs, "Evil", "javascript:alert(1)"))
        assertFalse(BrowserStorage.toggleBookmark(prefs, "Blank", "about:blank"))
        assertFalse(BrowserStorage.toggleBookmark(prefs, "BadHost", "..."))
        assertTrue(BrowserStorage.loadBookmarks(prefs).isEmpty())
    }

    @Test
    fun history_recordsDeduplicatesRemovesAndClears() {
        val prefs = InMemoryPrefs()
        BrowserStorage.recordHistory(prefs, "One", "https://one.example/")
        BrowserStorage.recordHistory(prefs, "Two", "https://two.example/ch1")
        BrowserStorage.recordHistory(prefs, "One Again", "https://one.example")

        val hist = BrowserStorage.loadHistory(prefs)
        assertEquals(2, hist.size)
        assertEquals("One Again", hist[0].title)
        assertEquals("Two", hist[1].title)

        // Ignores non-HTTP URLs
        BrowserStorage.recordHistory(prefs, "Blank", "about:blank")
        assertEquals(2, BrowserStorage.loadHistory(prefs).size)

        BrowserStorage.removeHistoryEntry(prefs, "https://ONE.example/")
        assertEquals(1, BrowserStorage.loadHistory(prefs).size)
        assertEquals("Two", BrowserStorage.loadHistory(prefs)[0].title)

        BrowserStorage.clearHistory(prefs)
        assertTrue(BrowserStorage.loadHistory(prefs).isEmpty())
    }

    @Test
    fun lastUrl_persistsValidHttpAndClearsOnHome() {
        val prefs = InMemoryPrefs()
        assertEquals(null, BrowserStorage.getLastUrl(prefs))

        BrowserStorage.setLastUrl(prefs, "https://nhentai.net/g/710692/11/")
        assertEquals("https://nhentai.net/g/710692/11/", BrowserStorage.getLastUrl(prefs))

        // Ignores non-HTTP schemes
        BrowserStorage.setLastUrl(prefs, "about:blank")
        assertEquals("https://nhentai.net/g/710692/11/", BrowserStorage.getLastUrl(prefs))

        BrowserStorage.setLastUrl(prefs, "javascript:alert(1)")
        assertEquals("https://nhentai.net/g/710692/11/", BrowserStorage.getLastUrl(prefs))

        BrowserStorage.clearLastUrl(prefs)
        assertEquals(null, BrowserStorage.getLastUrl(prefs))
    }
}
