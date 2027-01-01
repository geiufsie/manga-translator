package com.mangatranslator.browser

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64

class BrowserDownloadHelperTest {

    @Test
    fun sanitizeFilename_stripsTraversalAndInfersExtension() {
        assertEquals("page_01.jpg", BrowserDownloadHelper.sanitizeFilename("../../dir/page:01.jpg"))
        assertEquals("chapter.zip", BrowserDownloadHelper.sanitizeFilename("chapter", fallbackMime = "application/zip"))
        assertEquals("manga.png", BrowserDownloadHelper.sanitizeFilename("manga", fallbackMime = "image/png"))
        assertEquals("fallback.jpg", BrowserDownloadHelper.sanitizeFilename("///", fallbackMime = "image/jpeg", defaultBase = "fallback"))
        val longName = "a".repeat(150) + ".webp"
        val sanitized = BrowserDownloadHelper.sanitizeFilename(longName)
        assertTrue(sanitized.endsWith(".webp"))
        assertTrue(sanitized.length <= 100)
    }

    @Test
    fun extractFilenameFromContentDisposition_handlesUtf8AndPlain() {
        assertEquals(
            "chương 1.zip",
            BrowserDownloadHelper.extractFilenameFromContentDisposition("attachment; filename*=UTF-8''ch%C6%B0%C6%A1ng%201.zip")
        )
        assertEquals(
            "chương 2.pdf",
            BrowserDownloadHelper.extractFilenameFromContentDisposition("attachment; filename*=UTF-8'vi'ch%C6%B0%C6%A1ng%202.pdf")
        )
        assertEquals(
            "page1.png",
            BrowserDownloadHelper.extractFilenameFromContentDisposition("attachment; filename=\"page1.png\"")
        )
        assertNull(BrowserDownloadHelper.extractFilenameFromContentDisposition("inline"))
    }

    @Test
    fun guessImageMimeFromBytes_sniffsCommonFormats() {
        assertEquals("image/jpeg", BrowserDownloadHelper.guessImageMimeFromBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())))
        assertEquals("image/png", BrowserDownloadHelper.guessImageMimeFromBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)))
        assertEquals("image/webp", BrowserDownloadHelper.guessImageMimeFromBytes("RIFF\u0000\u0000\u0000\u0000WEBP".toByteArray(Charsets.ISO_8859_1)))
        assertEquals("image/gif", BrowserDownloadHelper.guessImageMimeFromBytes("GIF89a".toByteArray(Charsets.ISO_8859_1)))
        assertEquals("image/bmp", BrowserDownloadHelper.guessImageMimeFromBytes(byteArrayOf(0x42, 0x4D, 0x00, 0x00)))
        assertEquals("image/png", BrowserDownloadHelper.guessImageMimeFromBytes(byteArrayOf(1, 2, 3), fallbackMime = "image/png; charset=binary"))
        assertEquals("image/jpeg", BrowserDownloadHelper.guessImageMimeFromBytes(byteArrayOf(1, 2, 3), fallbackMime = "application/octet-stream"))
    }

    @Test
    fun parseDataImageUri_validatesMimeSizeAndDecodes() {
        val raw = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0x01)
        val b64 = Base64.getEncoder().encodeToString(raw)
        val parsed = BrowserDownloadHelper.parseDataImageUri("data:image/jpeg;base64,$b64")
        assertNotNull(parsed)
        assertEquals("image/jpeg", parsed!!.first)
        assertArrayEquals(raw, parsed.second)

        assertNull(BrowserDownloadHelper.parseDataImageUri("data:text/html;base64,$b64"))
        assertNull(BrowserDownloadHelper.parseDataImageUri("data:image/jpeg;base64,$b64", maxBase64Len = 2))
        assertNull(BrowserDownloadHelper.parseDataImageUri("https://example.com/a.jpg"))
        assertNull(BrowserDownloadHelper.parseDataImageUri("data:image/png;base64,"))
    }

    @Test
    fun resolvePreferredImageDownload_prefersTranslatedForVirtualAndOriginalUrls() {
        val tmpFile = Files.createTempFile("mt_tr_", ".jpg").toFile().apply {
            writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()))
        }
        try {
            val key = "a".repeat(64)
            val virtualUrl = "https://manga.example/__mt_translated__/$key.jpg"
            val origUrl = "https://cdn.example/page1.webp"

            // 1. Virtual URL resolves directly to translated file + retains original URL fallback
            val fromVirtual = BrowserDownloadHelper.resolvePreferredImageDownload(
                hitUrl = virtualUrl,
                originalUrlProvider = { if (it == virtualUrl) origUrl else null },
                translatedSourceProvider = {
                    if (it == virtualUrl) BrowserDownloadHelper.TranslatedDownloadSource(file = tmpFile) else null
                }
            )
            assertTrue(fromVirtual.isTranslated)
            assertEquals(tmpFile, fromVirtual.translatedSource?.file)
            assertEquals(origUrl, fromVirtual.originalUrl)

            // 2. Original URL resolves to translated copy when cache has it
            val fromOrigWithCache = BrowserDownloadHelper.resolvePreferredImageDownload(
                hitUrl = origUrl,
                translatedSourceProvider = {
                    if (it == origUrl) BrowserDownloadHelper.TranslatedDownloadSource(file = tmpFile) else null
                }
            )
            assertTrue(fromOrigWithCache.isTranslated)
            assertEquals(tmpFile, fromOrigWithCache.translatedSource?.file)
            assertEquals(origUrl, fromOrigWithCache.originalUrl)

            // 3. Original URL falls back cleanly when no translated copy exists
            val fromOrigOnly = BrowserDownloadHelper.resolvePreferredImageDownload(
                hitUrl = origUrl,
                translatedSourceProvider = { null }
            )
            assertFalse(fromOrigOnly.isTranslated)
            assertNull(fromOrigOnly.translatedSource)
            assertEquals(origUrl, fromOrigOnly.originalUrl)

            // 4. Empty/non-HTTP returns empty target
            val empty = BrowserDownloadHelper.resolvePreferredImageDownload("javascript:alert(1)")
            assertFalse(empty.isTranslated)
            assertNull(empty.originalUrl)
            assertNull(empty.dataUrl)

            // 5. Missing/empty file is ignored and falls back to original
            val missing = File(tmpFile.parentFile, "does_not_exist_12345.jpg")
            val missingFallback = BrowserDownloadHelper.resolvePreferredImageDownload(
                hitUrl = origUrl,
                translatedSourceProvider = { BrowserDownloadHelper.TranslatedDownloadSource(file = missing) }
            )
            assertFalse(missingFallback.isTranslated)
            assertNull(missingFallback.translatedSource)
            assertEquals(origUrl, missingFallback.originalUrl)

            // 6. Filename marks translated copies with _vi
            assertEquals(
                "page1_vi.jpg",
                BrowserDownloadHelper.buildImageSaveFilename(origUrl, "image/jpeg", isTranslated = true)
            )
            assertEquals(
                "page1.webp",
                BrowserDownloadHelper.buildImageSaveFilename(origUrl, "image/webp", isTranslated = false)
            )
            assertEquals(
                "chapter.12_vi.jpg",
                BrowserDownloadHelper.buildImageSaveFilename("https://cdn.example/chapter.12", "image/jpeg", isTranslated = true)
            )
            assertEquals(
                "page.01_vi.jpg",
                BrowserDownloadHelper.buildImageSaveFilename("https://cdn.example/page.01.webp", "image/jpeg", isTranslated = true)
            )
        } finally {
            tmpFile.delete()
        }
    }
}
