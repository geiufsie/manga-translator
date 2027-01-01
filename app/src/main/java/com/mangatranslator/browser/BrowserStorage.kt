package com.mangatranslator.browser

import android.content.SharedPreferences
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

data class BrowserEntry(
    val title: String,
    val url: String,
    val timestamp: Long
)

/**
 * Lightweight SharedPreferences storage for browser bookmarks, recent history, and preferences.
 */
object BrowserStorage {
    const val PREFS_NAME = "manga_translator_prefs"
    const val PREF_BOOKMARKS = "browser_bookmarks_json"
    const val PREF_BOOKMARKS_INITIALIZED = "browser_bookmarks_initialized"
    const val PREF_HISTORY = "browser_history_json"
    const val PREF_LAST_URL = "browser_last_url"
    const val PREF_AUTO_PRETRANSLATE = "reader_auto_pretranslate"
    const val PREF_READER_MODE = "reader_layout_mode"
    const val PREF_READING_ORDER_MODE = "reading_order_mode"
    const val PREF_INLINE_AUTO_TRANSLATE = "browser_inline_auto_translate"
    const val PREF_ADBLOCK_ENABLED = "browser_adblock_enabled"
    const val PREF_ADBLOCK_ALLOWLIST = "browser_adblock_allowlist"
    const val PREF_BROWSER_SETTINGS_TAB = "browser_settings_last_tab"
    const val PREF_WEB_TRANSLATE_ENABLED = "browser_web_translate_enabled"
    const val PREF_WEB_TRANSLATE_SRC = "browser_web_translate_src"
    const val PREF_WEB_TRANSLATE_TGT = "browser_web_translate_tgt"

    const val MODE_WEBTOON = "WEBTOON"
    const val MODE_MANGA = "MANGA"
    const val MODE_COMIC = "COMIC"

    private const val MAX_HISTORY = 30
    private const val MAX_BOOKMARKS = 100

    private val SCHEME_PREFIX_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")
    private val HOST_PORT_REGEX = Regex("^[a-zA-Z0-9.-]+:\\d+(/.*)?$")
    private val HOST_LABEL_REGEX = Regex("^[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?$")

    val DEFAULT_BOOKMARKS: List<Pair<String, String>> = emptyList()

    private fun isValidHost(host: String): Boolean {
        if (host.isBlank() || host.length > 253 || host.any { it.isWhitespace() }) return false
        // IPv6 literals validated by OkHttp
        if (host.contains(':')) return true
        if (host.startsWith('.') || host.endsWith('.') || host.contains("..")) return false
        val labels = host.split('.')
        return labels.all { HOST_LABEL_REGEX.matches(it) }
    }

    /**
     * Strictly normalizes and validates a user-entered bookmark URL.
     * Accepts `http://` and `https://` URLs (including Unicode/special query characters) as well as
     * bare hosts (`mangadex.org`, `127.0.0.1:8080/x`).
     * Rejects empty values, whitespace, invalid hosts/ports, and non-HTTP schemes
     * (`javascript:`, `file:`, `data:`, `intent:`, `ftp:`).
     */
    fun normalizeBookmarkUrl(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return null
        val candidate = when {
            trimmed.startsWith("http://", ignoreCase = true) ->
                "http://" + trimmed.substring("http://".length)
            trimmed.startsWith("https://", ignoreCase = true) ->
                "https://" + trimmed.substring("https://".length)
            trimmed.contains("://") -> return null
            HOST_PORT_REGEX.matches(trimmed) -> "https://$trimmed"
            SCHEME_PREFIX_REGEX.containsMatchIn(trimmed) -> return null
            trimmed.contains('.') -> "https://$trimmed"
            else -> return null
        }
        val parsed = candidate.toHttpUrlOrNull() ?: return null
        val scheme = parsed.scheme.lowercase()
        if (scheme != "http" && scheme != "https") return null
        if (parsed.port !in 1..65535) return null
        if (!isValidHost(parsed.host)) return null
        return candidate
    }

    /** Canonical comparison key so `https://MangaDex.org` and `https://mangadex.org:443/` match cleanly. */
    fun canonicalUrlKey(url: String): String {
        val trimmed = url.trim()
        val parsed = trimmed.toHttpUrlOrNull() ?: return trimmed
        val scheme = parsed.scheme.lowercase()
        val host = parsed.host.lowercase()
        val defaultPort = (scheme == "http" && parsed.port == 80) || (scheme == "https" && parsed.port == 443)
        val portPart = if (!defaultPort) ":${parsed.port}" else ""
        val pathPart = parsed.encodedPath.ifEmpty { "/" }
        val queryPart = parsed.encodedQuery?.let { "?$it" }.orEmpty()
        return "$scheme://$host$portPart$pathPart$queryPart"
    }

    fun displayHost(url: String): String =
        url.trim().toHttpUrlOrNull()?.host?.removePrefix("www.")?.takeIf { it.isNotBlank() }
            ?: url.trim()

    fun siteInitial(title: String, url: String): String {
        val source = title.trim().ifEmpty { displayHost(url) }
        val ch = source.firstOrNull { it.isLetterOrDigit() } ?: '?'
        return ch.uppercaseChar().toString()
    }

    /** Seeds [DEFAULT_BOOKMARKS] once on first run; never re-adds them if the user clears everything. */
    fun ensureDefaultBookmarks(prefs: SharedPreferences) {
        if (prefs.getBoolean(PREF_BOOKMARKS_INITIALIZED, false) || prefs.contains(PREF_BOOKMARKS)) {
            return
        }
        val now = System.currentTimeMillis()
        val seeded = DEFAULT_BOOKMARKS.mapIndexed { idx, (title, url) ->
            BrowserEntry(title = title, url = url, timestamp = now - idx)
        }
        prefs.edit()
            .putString(PREF_BOOKMARKS, serializeEntries(seeded))
            .putBoolean(PREF_BOOKMARKS_INITIALIZED, true)
            .apply()
    }

    fun loadBookmarks(prefs: SharedPreferences): List<BrowserEntry> =
        parseEntries(prefs.getString(PREF_BOOKMARKS, null))

    fun isBookmarked(prefs: SharedPreferences, url: String): Boolean {
        val target = canonicalUrlKey(url)
        return loadBookmarks(prefs).any { canonicalUrlKey(it.url) == target }
    }

    /**
     * Adds a new saved site or updates an existing one in-place when [originalUrl] is provided.
     * Returns `false` if [rawUrl] is invalid.
     */
    fun addOrUpdateBookmark(
        prefs: SharedPreferences,
        title: String,
        rawUrl: String,
        originalUrl: String? = null
    ): Boolean {
        val normalized = normalizeBookmarkUrl(rawUrl) ?: return false
        val finalTitle = title.trim().ifEmpty { displayHost(normalized) }
        val current = loadBookmarks(prefs).toMutableList()
        val newKey = canonicalUrlKey(normalized)
        val now = System.currentTimeMillis()

        if (originalUrl != null) {
            val origKey = canonicalUrlKey(originalUrl)
            val origIdx = current.indexOfFirst { canonicalUrlKey(it.url) == origKey }
            val updated = BrowserEntry(finalTitle, normalized, now)
            if (origIdx >= 0) {
                current[origIdx] = updated
                // Drop any other duplicate matching the new URL
                for (i in current.lastIndex downTo 0) {
                    if (i != origIdx && canonicalUrlKey(current[i].url) == newKey) {
                        current.removeAt(i)
                    }
                }
            } else {
                current.removeAll { canonicalUrlKey(it.url) == newKey }
                current.add(0, updated)
            }
        } else {
            val existingIdx = current.indexOfFirst { canonicalUrlKey(it.url) == newKey }
            if (existingIdx >= 0) {
                current.removeAt(existingIdx)
            }
            current.add(0, BrowserEntry(finalTitle, normalized, now))
        }

        if (current.size > MAX_BOOKMARKS) current.subList(MAX_BOOKMARKS, current.size).clear()
        prefs.edit()
            .putString(PREF_BOOKMARKS, serializeEntries(current))
            .putBoolean(PREF_BOOKMARKS_INITIALIZED, true)
            .apply()
        return true
    }

    fun toggleBookmark(prefs: SharedPreferences, title: String, url: String): Boolean {
        val rawKey = canonicalUrlKey(url)
        val current = loadBookmarks(prefs).toMutableList()
        val existingIdx = current.indexOfFirst { canonicalUrlKey(it.url) == rawKey }
        val added = if (existingIdx >= 0) {
            current.removeAt(existingIdx)
            false
        } else {
            val normalized = normalizeBookmarkUrl(url) ?: return false
            val finalTitle = title.trim().ifEmpty { displayHost(normalized) }
            current.add(0, BrowserEntry(finalTitle, normalized, System.currentTimeMillis()))
            if (current.size > MAX_BOOKMARKS) current.subList(MAX_BOOKMARKS, current.size).clear()
            true
        }
        prefs.edit()
            .putString(PREF_BOOKMARKS, serializeEntries(current))
            .putBoolean(PREF_BOOKMARKS_INITIALIZED, true)
            .apply()
        return added
    }

    fun removeBookmark(prefs: SharedPreferences, url: String) {
        val key = canonicalUrlKey(url)
        val filtered = loadBookmarks(prefs).filterNot { canonicalUrlKey(it.url) == key }
        prefs.edit()
            .putString(PREF_BOOKMARKS, serializeEntries(filtered))
            .putBoolean(PREF_BOOKMARKS_INITIALIZED, true)
            .apply()
    }

    fun loadHistory(prefs: SharedPreferences): List<BrowserEntry> =
        parseEntries(prefs.getString(PREF_HISTORY, null))

    fun recordHistory(prefs: SharedPreferences, title: String, url: String) {
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return
        val key = canonicalUrlKey(url)
        val current = loadHistory(prefs).filterNot { canonicalUrlKey(it.url) == key }.toMutableList()
        current.add(0, BrowserEntry(title.ifBlank { displayHost(url) }, url, System.currentTimeMillis()))
        if (current.size > MAX_HISTORY) current.subList(MAX_HISTORY, current.size).clear()
        prefs.edit()
            .putString(PREF_HISTORY, serializeEntries(current))
            .putString(PREF_LAST_URL, url)
            .apply()
    }

    fun removeHistoryEntry(prefs: SharedPreferences, url: String) {
        val key = canonicalUrlKey(url)
        val filtered = loadHistory(prefs).filterNot { canonicalUrlKey(it.url) == key }
        prefs.edit().putString(PREF_HISTORY, serializeEntries(filtered)).apply()
    }

    fun clearHistory(prefs: SharedPreferences) {
        prefs.edit().remove(PREF_HISTORY).apply()
    }

    fun getLastUrl(prefs: SharedPreferences): String? =
        prefs.getString(PREF_LAST_URL, null)?.takeIf { it.startsWith("http", true) }

    fun setLastUrl(prefs: SharedPreferences, url: String) {
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return
        prefs.edit().putString(PREF_LAST_URL, url).apply()
    }

    fun clearLastUrl(prefs: SharedPreferences) {
        prefs.edit().remove(PREF_LAST_URL).apply()
    }

    fun isAutoPretranslate(prefs: SharedPreferences): Boolean =
        prefs.getBoolean(PREF_AUTO_PRETRANSLATE, true)

    fun setAutoPretranslate(prefs: SharedPreferences, enabled: Boolean) {
        prefs.edit().putBoolean(PREF_AUTO_PRETRANSLATE, enabled).apply()
    }

    fun getReaderMode(prefs: SharedPreferences): String =
        prefs.getString(PREF_READER_MODE, MODE_WEBTOON) ?: MODE_WEBTOON

    fun setReaderMode(prefs: SharedPreferences, mode: String) {
        prefs.edit().putString(PREF_READER_MODE, mode).apply()
    }

    fun hasExplicitReadingOrderMode(prefs: SharedPreferences): Boolean =
        prefs.contains(PREF_READING_ORDER_MODE)

    /**
     * Unified 3-way reading order mode shared between Browser & Overlay:
     *  - `MODE_MANGA`: tap-to-turn or vertical scroll, top→bottom & RTL within row.
     *  - `MODE_COMIC`: tap-to-turn or vertical scroll, top→bottom & LTR within row.
     *  - `MODE_WEBTOON`: ultra-tall vertical strips (auto tile slicing), strict top→bottom & LTR.
     */
    fun getReadingOrderMode(prefs: SharedPreferences): String {
        val raw = prefs.getString(PREF_READING_ORDER_MODE, null)
        if (raw == MODE_MANGA || raw == MODE_COMIC || raw == MODE_WEBTOON) return raw
        return if (prefs.getBoolean("comic_mode", false)) MODE_COMIC else MODE_MANGA
    }

    fun setReadingOrderMode(prefs: SharedPreferences, mode: String) {
        val clean = when (mode) {
            MODE_COMIC, MODE_WEBTOON -> mode
            else -> MODE_MANGA
        }
        prefs.edit()
            .putString(PREF_READING_ORDER_MODE, clean)
            .putString(PREF_READER_MODE, clean)
            .putBoolean("comic_mode", clean == MODE_COMIC)
            .apply()
    }

    fun isInlineAutoTranslate(prefs: SharedPreferences): Boolean =
        prefs.getBoolean(PREF_INLINE_AUTO_TRANSLATE, false)

    fun setInlineAutoTranslate(prefs: SharedPreferences, enabled: Boolean) {
        prefs.edit().putBoolean(PREF_INLINE_AUTO_TRANSLATE, enabled).apply()
    }

    fun isAdBlockEnabled(prefs: SharedPreferences): Boolean =
        prefs.getBoolean(PREF_ADBLOCK_ENABLED, true)

    fun setAdBlockEnabled(prefs: SharedPreferences, enabled: Boolean) {
        prefs.edit().putBoolean(PREF_ADBLOCK_ENABLED, enabled).apply()
    }

    fun getAdBlockAllowlist(prefs: SharedPreferences): Set<String> =
        prefs.getStringSet(PREF_ADBLOCK_ALLOWLIST, emptySet())
            ?.mapNotNull { it.trim().lowercase().takeIf(String::isNotEmpty) }
            ?.toSet()
            ?: emptySet()

    fun isSiteAdBlockAllowed(prefs: SharedPreferences, host: String?): Boolean {
        val norm = host?.trim()?.trimEnd('.')?.lowercase()?.takeIf { it.isNotEmpty() } ?: return false
        return BrowserAdBlocker.matchesDomainSet(norm, getAdBlockAllowlist(prefs))
    }

    /** Toggles per-site ad-block pause and returns `true` if ads are now ALLOWED (shield paused). */
    fun toggleSiteAdBlockAllowed(prefs: SharedPreferences, host: String?): Boolean {
        val norm = host?.trim()?.trimEnd('.')?.lowercase()?.takeIf { it.isNotEmpty() } ?: return false
        val current = getAdBlockAllowlist(prefs).toMutableSet()
        val nowAllowed = if (norm in current) {
            current.remove(norm)
            false
        } else {
            current.add(norm)
            true
        }
        prefs.edit().putStringSet(PREF_ADBLOCK_ALLOWLIST, current).apply()
        return nowAllowed
    }

    fun getBrowserSettingsTab(prefs: SharedPreferences): Int =
        prefs.getInt(PREF_BROWSER_SETTINGS_TAB, 0)

    fun setBrowserSettingsTab(prefs: SharedPreferences, tabIndex: Int) {
        prefs.edit().putInt(PREF_BROWSER_SETTINGS_TAB, tabIndex).apply()
    }

    fun isWebTranslateEnabled(prefs: SharedPreferences): Boolean =
        prefs.getBoolean(PREF_WEB_TRANSLATE_ENABLED, false)

    fun setWebTranslateEnabled(prefs: SharedPreferences, enabled: Boolean) {
        prefs.edit().putBoolean(PREF_WEB_TRANSLATE_ENABLED, enabled).apply()
    }

    fun getWebTranslateSource(prefs: SharedPreferences): String =
        prefs.getString(PREF_WEB_TRANSLATE_SRC, WebPageTextProtocol.DEFAULT_SOURCE_LANG)
            ?.takeIf { it.isNotBlank() } ?: WebPageTextProtocol.DEFAULT_SOURCE_LANG

    fun getWebTranslateTarget(prefs: SharedPreferences): String =
        prefs.getString(PREF_WEB_TRANSLATE_TGT, WebPageTextProtocol.DEFAULT_TARGET_LANG)
            ?.takeIf { it.isNotBlank() } ?: WebPageTextProtocol.DEFAULT_TARGET_LANG

    private fun parseEntries(raw: String?): List<BrowserEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val url = obj.optString("url", "").trim()
                    if (url.isNotEmpty()) {
                        add(
                            BrowserEntry(
                                title = obj.optString("title", url),
                                url = url,
                                timestamp = obj.optLong("ts", 0L)
                            )
                        )
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun serializeEntries(items: List<BrowserEntry>): String {
        val arr = JSONArray()
        for (item in items) {
            arr.put(
                JSONObject()
                    .put("title", item.title)
                    .put("url", item.url)
                    .put("ts", item.timestamp)
            )
        }
        return arr.toString()
    }
}
