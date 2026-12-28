package com.mangatranslator.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalGemmaModelDownloaderTest {

    @Test
    fun `normalizeDownloadUrl converts Hugging Face blob URLs to resolve URLs`() {
        assertEquals(
            LocalGemmaModelDownloader.DEFAULT_MODEL_URL,
            LocalGemmaModelDownloader.normalizeDownloadUrl("")
        )
        assertEquals(
            "https://huggingface.co/trungnguyensun/gemma4-e2b-litertlm/resolve/main/gemma-4-E2B-it-text-4bit-octav-gpu.litertlm",
            LocalGemmaModelDownloader.normalizeDownloadUrl(
                " https://huggingface.co/trungnguyensun/gemma4-e2b-litertlm/blob/main/gemma-4-E2B-it-text-4bit-octav-gpu.litertlm "
            )
        )
    }

    @Test
    fun `extractFileNameFromUrl extracts litertlm name or falls back to default`() {
        assertEquals(
            "gemma-4-E2B-it-text-4bit-octav-gpu.litertlm",
            LocalGemmaModelDownloader.extractFileNameFromUrl(
                "https://huggingface.co/trungnguyensun/gemma4-e2b-litertlm/resolve/main/gemma-4-E2B-it-text-4bit-octav-gpu.litertlm?download=true"
            )
        )
        assertEquals(
            LocalGemmaModelDownloader.DEFAULT_MODEL_FILENAME,
            LocalGemmaModelDownloader.extractFileNameFromUrl("https://example.com/unknown")
        )
    }

    @Test
    fun `parseTotalBytesFromHeaders handles 200 and 206 Content-Range`() {
        assertEquals(
            2864824320L,
            LocalGemmaModelDownloader.parseTotalBytesFromHeaders(
                statusCode = 200,
                contentLength = 2864824320L,
                contentRangeHeader = null,
                existingBytes = 0L
            )
        )
        assertEquals(
            2864824320L,
            LocalGemmaModelDownloader.parseTotalBytesFromHeaders(
                statusCode = 206,
                contentLength = 1864824320L,
                contentRangeHeader = "bytes 1000000000-2864824319/2864824320",
                existingBytes = 1000000000L
            )
        )
        assertEquals(
            2864824320L,
            LocalGemmaModelDownloader.parseTotalBytesFromHeaders(
                statusCode = 206,
                contentLength = 1864824320L,
                contentRangeHeader = null,
                existingBytes = 1000000000L
            )
        )
    }

    @Test
    fun `formatProgressText and looksLikeHtmlError work accurately`() {
        assertEquals(
            "50% · 500 / 1000 MB",
            LocalGemmaModelDownloader.formatProgressText(500L * 1024L * 1024L, 1000L * 1024L * 1024L)
        )
        val html = "  <!DOCTYPE html><html>login</html>".toByteArray()
        assertTrue(LocalGemmaModelDownloader.looksLikeHtmlError(html, html.size))
        val bin = byteArrayOf(0x4C, 0x54, 0x4C, 0x4D)
        assertFalse(LocalGemmaModelDownloader.looksLikeHtmlError(bin, bin.size))
    }
}
