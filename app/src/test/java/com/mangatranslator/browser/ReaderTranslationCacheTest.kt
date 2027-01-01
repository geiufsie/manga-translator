package com.mangatranslator.browser

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class ReaderTranslationCacheTest {

    @Test
    fun buildKey_changesWhenAnyConfigFieldChanges() {
        val base = ReaderTranslationCache.buildKey(
            imageUrl = "https://img.example/1.jpg",
            srcLang = "JAPANESE",
            tgtLang = "vi",
            engine = "GEMINI",
            inpaintEnabled = true,
            dilatePx = 4,
            speechFont = "A.ttf",
            thoughtFont = "B.otf",
            bubbleDistinction = true
        )
        val same = ReaderTranslationCache.buildKey(
            imageUrl = "https://img.example/1.jpg",
            srcLang = "JAPANESE",
            tgtLang = "vi",
            engine = "GEMINI",
            inpaintEnabled = true,
            dilatePx = 4,
            speechFont = "A.ttf",
            thoughtFont = "B.otf",
            bubbleDistinction = true
        )
        val diffLang = ReaderTranslationCache.buildKey(
            imageUrl = "https://img.example/1.jpg",
            srcLang = "JAPANESE",
            tgtLang = "en",
            engine = "GEMINI",
            inpaintEnabled = true,
            dilatePx = 4,
            speechFont = "A.ttf",
            thoughtFont = "B.otf",
            bubbleDistinction = true
        )
        val diffDilate = ReaderTranslationCache.buildKey(
            imageUrl = "https://img.example/1.jpg",
            srcLang = "JAPANESE",
            tgtLang = "vi",
            engine = "GEMINI",
            inpaintEnabled = true,
            dilatePx = 6,
            speechFont = "A.ttf",
            thoughtFont = "B.otf",
            bubbleDistinction = true
        )
        assertEquals(base, same)
        assertEquals(64, base.length)
        assertNotEquals(base, diffLang)
        assertNotEquals(base, diffDilate)
    }

    @Test
    fun putGetEvictAndClear_behavesAsLru() {
        val tempDir = Files.createTempDirectory("reader_cache_test").toFile()
        try {
            val cache = ReaderTranslationCache(tempDir, maxBytes = 25L)
            val f1 = cache.putBytes("k1", ByteArray(10) { 1 })
            Thread.sleep(20)
            val f2 = cache.putBytes("k2", ByteArray(10) { 2 })
            assertTrue(f1.exists() && f2.exists())
            assertArrayEquals(ByteArray(10) { 1 }, cache.getFile("k1")?.readBytes())

            // Touch k1 so k2 becomes the oldest; inserting k3 (10 bytes -> total 30 > 25) must evict k2
            f1.setLastModified(System.currentTimeMillis() + 5000)
            f2.setLastModified(System.currentTimeMillis() - 5000)
            cache.putBytes("k3", ByteArray(10) { 3 })

            assertNotNull("Most-recently-used k1 should stay", cache.getFile("k1"))
            assertNull("Oldest k2 should be evicted", cache.getFile("k2"))
            assertNotNull("Newly inserted k3 should stay", cache.getFile("k3"))

            val deleted = cache.clear()
            assertTrue(deleted >= 2)
            assertEquals(0L, cache.totalBytes())
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
