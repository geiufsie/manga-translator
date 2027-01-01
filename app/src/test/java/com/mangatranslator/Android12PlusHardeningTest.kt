package com.mangatranslator

import android.content.SharedPreferences
import com.mangatranslator.browser.BrowserAdBlocker
import com.mangatranslator.browser.BrowserNetworkManager
import com.mangatranslator.browser.InlineWebProtocol
import com.mangatranslator.browser.SharedEngineLifecycle
import com.mangatranslator.translate.GeminiTranslateClient
import com.mangatranslator.translate.GroqTranslateClient
import com.mangatranslator.translate.NvidiaNimTranslateClient
import com.mangatranslator.util.moveTempFileAtomically
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

class Android12PlusHardeningTest {

    private fun fakePrefs(initial: Map<String, Any?> = emptyMap()): SharedPreferences {
        val map: MutableMap<String, Any?> = initial.toMutableMap()
        return object : SharedPreferences {
            override fun getAll(): MutableMap<String, *> = map
            override fun getString(key: String?, defValue: String?): String? = (map[key] as? String) ?: defValue
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
            override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue
            override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue
            override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue
            override fun getBoolean(key: String?, defValue: Boolean): Boolean = (map[key] as? Boolean) ?: defValue
            override fun contains(key: String?): Boolean = map.containsKey(key)
            override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
                val temp = mutableMapOf<String, Any?>()
                val removed = mutableSetOf<String>()
                var clear = false
                override fun putString(key: String?, value: String?) = apply { if (key != null) temp[key] = value }
                override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) temp[key] = values }
                override fun putInt(key: String?, value: Int) = apply { if (key != null) temp[key] = value }
                override fun putLong(key: String?, value: Long) = apply { if (key != null) temp[key] = value }
                override fun putFloat(key: String?, value: Float) = apply { if (key != null) temp[key] = value }
                override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) temp[key] = value }
                override fun remove(key: String?) = apply { if (key != null) removed.add(key) }
                override fun clear() = apply { clear = true }
                override fun commit(): Boolean { apply(); return true }
                override fun apply() {
                    if (clear) map.clear()
                    removed.forEach { map.remove(it) }
                    map.putAll(temp)
                }
            }
            override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
            override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        }
    }

    @Test
    fun geminiReplaceKeys_preservesRotationAndResetsWhenOutOfBounds() {
        val client = GeminiTranslateClient(listOf("key_a", "key_b", "key_c"), fakePrefs())
        client.currentKeyIndex = 2

        // Unchanged list -> no-op, rotation preserved
        assertFalse(client.replaceKeys(listOf("key_a", "key_b", "key_c")))
        assertEquals(2, client.currentKeyIndex)

        // Expanded list with duplicate & blank -> sanitized, rotation still valid at 2
        assertTrue(client.replaceKeys(listOf("key_a", "  ", "key_b", "key_c", "key_c", "key_d")))
        assertEquals(listOf("key_a", "key_b", "key_c", "key_d"), client.getKeys())
        assertEquals(2, client.currentKeyIndex)

        // Shrunk list -> index 2 no longer valid, reset to 0
        assertTrue(client.replaceKeys(listOf("key_x", "key_y")))
        assertEquals(listOf("key_x", "key_y"), client.getKeys())
        assertEquals(0, client.currentKeyIndex)

        // Empty list -> cleared, index 0
        assertTrue(client.replaceKeys(emptyList()))
        assertTrue(client.getKeys().isEmpty())
        assertEquals(0, client.currentKeyIndex)
    }

    @Test
    fun groqAndOpenAiCompatReplaceKeys_atomicNeverExposesEmptyList() {
        val groq = GroqTranslateClient(listOf("gsk_1", "gsk_2"), fakePrefs())
        val nvidia = NvidiaNimTranslateClient(listOf("nvapi-1", "nvapi-2"), fakePrefs())

        groq.currentKeyIndex = 1
        assertTrue(groq.replaceKeys(listOf("gsk_1", "gsk_2", "gsk_3")))
        assertEquals(1, groq.currentKeyIndex)

        nvidia.currentKeyIndex = 1
        assertTrue(nvidia.replaceKeys(listOf("nvapi-1", "nvapi-2", "nvapi-3")))
        assertEquals(1, nvidia.currentKeyIndex)

        val sawEmpty = AtomicBoolean(false)
        val stop = AtomicBoolean(false)
        val started = CountDownLatch(1)
        val reader = Thread {
            started.countDown()
            while (!stop.get()) {
                if (groq.getKeys().isEmpty() || nvidia.getKeys().isEmpty()) {
                    sawEmpty.set(true)
                    break
                }
            }
        }
        reader.start()
        started.await()
        repeat(2000) { i ->
            groq.replaceKeys(listOf("gsk_a_$i", "gsk_b_$i"))
            nvidia.replaceKeys(listOf("nvapi-a-$i", "nvapi-b-$i"))
        }
        stop.set(true)
        reader.join(2000)
        assertFalse("Concurrent reader observed transiently empty key list", sawEmpty.get())
    }

    @Test
    fun computeSafeSampleSize_boundsWidthHeightAndPixelBudget() {
        // Normal manga page fits in 1440x4096 and 6M px
        assertEquals(1, InlineWebProtocol.computeSafeSampleSize(1200, 1800))

        // Invalid / zero dimensions return 1 safely
        assertEquals(1, InlineWebProtocol.computeSafeSampleSize(0, 0))
        assertEquals(1, InlineWebProtocol.computeSafeSampleSize(-100, 500))

        // Wide image bounded by width
        assertEquals(2, InlineWebProtocol.computeSafeSampleSize(2880, 1800))

        // Very tall webtoon strip (width ok, height = 14000 > 4096) bounded by height & pixel budget
        val tallSample = InlineWebProtocol.computeSafeSampleSize(1080, 14000)
        assertTrue("Expected sample >= 4 for 1080x14000, got $tallSample", tallSample >= 4)
        assertTrue((14000 / tallSample) <= InlineWebProtocol.MAX_DECODE_HEIGHT)
        assertTrue((1080 / tallSample).toLong() * (14000 / tallSample).toLong() <= InlineWebProtocol.MAX_DECODE_PIXELS)

        // Pixel budget case: 1440x4096 = 5,898,240 <= 6M (ok), 1500x4096 > 1440 width -> sample 2
        assertEquals(1, InlineWebProtocol.computeSafeSampleSize(1440, 4096))
        assertEquals(2, InlineWebProtocol.computeSafeSampleSize(1500, 4096))

        // Extreme dimensions capped at 64
        assertEquals(64, InlineWebProtocol.computeSafeSampleSize(100_000, 100_000))
    }

    @Test
    fun isBase64WithinLimit_handlesBoundaryValues() {
        assertFalse(InlineWebProtocol.isBase64WithinLimit(0))
        assertFalse(InlineWebProtocol.isBase64WithinLimit(-5))
        assertTrue(InlineWebProtocol.isBase64WithinLimit(1024))
        assertTrue(InlineWebProtocol.isBase64WithinLimit(InlineWebProtocol.MAX_BASE64_LENGTH))
        assertFalse(InlineWebProtocol.isBase64WithinLimit(InlineWebProtocol.MAX_BASE64_LENGTH + 1))
    }

    @Test
    fun readBytesBounded_enforcesSizeCap() {
        val exact = ByteArray(16) { it.toByte() }
        assertArrayEquals(exact, BrowserNetworkManager.readBytesBounded(ByteArrayInputStream(exact), 16, "test"))
        assertArrayEquals(exact, BrowserNetworkManager.readBytesBounded(ByteArrayInputStream(exact), 32, "test"))

        val oversized = ByteArray(17) { 1 }
        try {
            BrowserNetworkManager.readBytesBounded(ByteArrayInputStream(oversized), 16, "test")
            fail("Expected IOException when stream exceeds byte limit")
        } catch (_: IOException) {
            // Expected
        }
    }

    @Test
    fun adBlockerShouldBlockUrl_reusesCachedCurrentPageHostAndHandlesExplicitOverride() {
        try {
            BrowserAdBlocker.onPageStarted("https://doubleclick.net/home")
            // Default pageUrl == currentPageUrl -> uses cached host "doubleclick.net" (same-host allowed)
            assertFalse(BrowserAdBlocker.shouldBlockUrl("https://doubleclick.net/app.js"))
            // Explicit different pageUrl -> cross-origin doubleclick.net blocked
            assertTrue(
                BrowserAdBlocker.shouldBlockUrl(
                    url = "https://doubleclick.net/pixel.js",
                    pageUrl = "https://example-manga.com/ch1"
                )
            )
            // After clearCurrentPage(), doubleclick.net is no longer treated as same-host
            BrowserAdBlocker.clearCurrentPage()
            assertTrue(BrowserAdBlocker.shouldBlockUrl("https://doubleclick.net/pixel.js"))
        } finally {
            BrowserAdBlocker.clearCurrentPage()
        }
    }

    @Test
    fun sharedEngineLifecycle_requestCloseWhenIdleClosesAfterLastStage2Finishes() {
        val lc = SharedEngineLifecycle()
        // Active client running Stage 2
        lc.onAcquire()
        lc.onOpStart()

        // closeIfIdle() does NOT schedule close while client is active
        assertFalse(lc.onCloseIfIdle())
        assertFalse(lc.onOpFinish())
        assertFalse(lc.onRelease(closeWhenIdle = false))

        // Now simulate BrowserActivity.launchOverlayMode()/onStop() while Stage 2 is active
        lc.onAcquire()
        lc.onOpStart()
        assertFalse(lc.onRequestCloseWhenIdle())
        // Stage 2 finishes its op, still holding client ref
        assertFalse(lc.onOpFinish())
        // Stage 2 calls release(closeWhenIdle = false) -> MUST close immediately because pendingClose is true
        assertTrue(lc.onRelease(closeWhenIdle = false))

        // Re-acquiring clears pendingClose
        lc.onAcquire()
        assertFalse(lc.onRequestCloseWhenIdle())
        lc.onAcquire()
        assertFalse(lc.onRelease(closeWhenIdle = false))
        assertFalse(lc.onRelease(closeWhenIdle = false))
    }

    @Test
    @Suppress("DEPRECATION")
    fun shouldTrimMemory_avoidsUiHiddenAndHandlesApi34Boundary() {
        // Routine backgrounding (UI_HIDDEN = 20) must NOT trigger aggressive cache eviction
        assertFalse(App.shouldTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, sdkInt = 33))
        assertFalse(App.shouldTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, sdkInt = 35))

        // API 31-33 honors RUNNING_LOW and RUNNING_CRITICAL
        assertTrue(App.shouldTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW, sdkInt = 33))
        assertTrue(App.shouldTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL, sdkInt = 33))

        // API 34+ relies on BACKGROUND+
        assertFalse(App.shouldTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW, sdkInt = 34))
        assertTrue(App.shouldTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND, sdkInt = 34))
        assertTrue(App.shouldTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE, sdkInt = 35))
    }

    @Test
    fun moveTempFileAtomically_overwritesExistingAndFailsWhenSourceMissing() {
        val dir = java.nio.file.Files.createTempDirectory("mt_atomic_test").toFile()
        try {
            val dest = java.io.File(dir, "model.bin").apply { writeText("corrupt-old") }
            val tmp = java.io.File(dir, "model.bin.tmp").apply { writeText("fresh-new") }

            moveTempFileAtomically(tmp, dest)
            assertEquals("fresh-new", dest.readText())
            assertFalse(tmp.exists())

            // Missing source must throw IOException rather than silently returning existing dest
            try {
                moveTempFileAtomically(java.io.File(dir, "missing.tmp"), dest)
                fail("Expected IOException when source tmp file is missing")
            } catch (_: IOException) {
                // Expected
            }
            assertEquals("fresh-new", dest.readText())
        } finally {
            dir.deleteRecursively()
        }
    }
}
