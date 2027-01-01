package com.mangatranslator.browser

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.util.Base64
import java.util.Locale

/**
 * Pure-JVM helpers for safe filenames, MIME sniffing, data-URI parsing, and preferring
 * translated images when saving/downloading manga pages.
 */
object BrowserDownloadHelper {

    const val MAX_FILE_DOWNLOAD_BYTES = 100L * 1024L * 1024L // 100 MB safety cap

    private val ILLEGAL_NAME_CHARS = Regex("[\\\\/:*?\"<>|\\p{Cntrl}]")
    private val MULTI_UNDERSCORE = Regex("_+")
    private val CONTENT_DISPOSITION_FILENAME_STAR =
        Regex("filename\\*\\s*=\\s*(?:[A-Za-z0-9_-]+'[A-Za-z0-9_-]*')?\"?([^;\"]+)", RegexOption.IGNORE_CASE)
    private val KNOWN_STRIP_EXTENSIONS = setOf(
        "jpg", "jpeg", "png", "webp", "gif", "avif", "bmp", "jfif", "svg", "ico",
        "php", "asp", "aspx", "jsp", "cgi"
    )
    private val CONTENT_DISPOSITION_FILENAME =
        Regex("filename\\s*=\\s*\"?([^;\"]+)", RegexOption.IGNORE_CASE)

    data class TranslatedDownloadSource(
        val file: File? = null,
        val bytes: ByteArray? = null
    ) {
        val hasData: Boolean
            get() = (file != null && file.exists() && file.length() > 0L) ||
                (bytes != null && bytes.isNotEmpty())
    }

    data class PreferredImageTarget(
        val originalUrl: String?,
        val dataUrl: String?,
        val translatedSource: TranslatedDownloadSource?,
        val isTranslated: Boolean
    )

    fun isHttpOrHttps(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val parsed = url.trim().toHttpUrlOrNull() ?: return false
        val s = parsed.scheme.lowercase(Locale.ROOT)
        return s == "http" || s == "https"
    }

    /**
     * Resolves what to download when a user saves an image.
     * Priority:
     *  1. If a translated version exists for [hitUrl] (either directly via `/__mt_translated__/`
     *     or via the original URL's active mapping / `ReaderTranslationCache`), return it with
     *     `isTranslated = true`.
     *  2. Otherwise fall back to the original image URL or `data:` URI with `isTranslated = false`.
     */
    fun resolvePreferredImageDownload(
        hitUrl: String?,
        originalUrlProvider: (String) -> String? = { null },
        translatedSourceProvider: (String) -> TranslatedDownloadSource? = { null }
    ): PreferredImageTarget {
        val trimmed = hitUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            return PreferredImageTarget(null, null, null, isTranslated = false)
        }

        if (trimmed.startsWith("data:image/", ignoreCase = true)) {
            return PreferredImageTarget(null, trimmed, null, isTranslated = false)
        }

        val isVirtual = InlineWebProtocol.extractCacheKeyFromVirtualUrl(trimmed) != null
        val origUrl = if (isVirtual) {
            originalUrlProvider(trimmed)?.takeIf { isHttpOrHttps(it) }
        } else {
            trimmed.takeIf { isHttpOrHttps(it) }
        }

        val trSource = translatedSourceProvider(trimmed)?.takeIf { it.hasData }
            ?: origUrl?.let { translatedSourceProvider(it)?.takeIf { s -> s.hasData } }

        if (trSource != null) {
            return PreferredImageTarget(
                originalUrl = origUrl,
                dataUrl = null,
                translatedSource = trSource,
                isTranslated = true
            )
        }

        return PreferredImageTarget(
            originalUrl = origUrl,
            dataUrl = null,
            translatedSource = null,
            isTranslated = false
        )
    }

    fun extractFilenameFromContentDisposition(contentDisposition: String?): String? {
        if (contentDisposition.isNullOrBlank()) return null
        val star = CONTENT_DISPOSITION_FILENAME_STAR.find(contentDisposition)?.groupValues?.getOrNull(1)
        if (!star.isNullOrBlank()) {
            val decoded = runCatching {
                java.net.URLDecoder.decode(star.trim(), "UTF-8")
            }.getOrDefault(star.trim())
            if (decoded.isNotBlank()) return decoded
        }
        val plain = CONTENT_DISPOSITION_FILENAME.find(contentDisposition)?.groupValues?.getOrNull(1)
        return plain?.trim()?.takeIf { it.isNotBlank() }
    }

    fun extractFilenameFromUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val parsed = url.trim().toHttpUrlOrNull() ?: return null
        val lastSeg = parsed.pathSegments.lastOrNull { it.isNotBlank() } ?: return null
        val decoded = runCatching {
            java.net.URLDecoder.decode(lastSeg, "UTF-8")
        }.getOrDefault(lastSeg)
        return decoded.takeIf { it.isNotBlank() }
    }

    fun extensionFromMime(mimeType: String?): String {
        val clean = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return when (clean) {
            "image/jpeg", "image/jpg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            "image/avif" -> "avif"
            "image/bmp" -> "bmp"
            "application/pdf" -> "pdf"
            "application/zip", "application/x-zip-compressed" -> "zip"
            "application/x-cbz" -> "cbz"
            "application/x-cbr" -> "cbr"
            "application/epub+zip" -> "epub"
            "text/plain" -> "txt"
            "text/html" -> "html"
            "application/json" -> "json"
            "video/mp4" -> "mp4"
            "audio/mpeg" -> "mp3"
            else -> ""
        }
    }

    fun mimeFromExtension(ext: String?): String = when (ext?.lowercase(Locale.ROOT)?.trimStart('.')) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "avif" -> "image/avif"
        "bmp" -> "image/bmp"
        "pdf" -> "application/pdf"
        "zip" -> "application/zip"
        "txt" -> "text/plain"
        "mp4" -> "video/mp4"
        "mp3" -> "audio/mpeg"
        else -> "application/octet-stream"
    }

    fun guessImageMimeFromBytes(bytes: ByteArray, fallbackMime: String? = null): String {
        if (bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte()
        ) return "image/jpeg"
        if (bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte()
        ) return "image/png"
        if (bytes.size >= 12 &&
            bytes[0] == 0x52.toByte() && bytes[1] == 0x49.toByte() &&
            bytes[2] == 0x46.toByte() && bytes[3] == 0x46.toByte() &&
            bytes[8] == 0x57.toByte() && bytes[9] == 0x45.toByte() &&
            bytes[10] == 0x42.toByte() && bytes[11] == 0x50.toByte()
        ) return "image/webp"
        if (bytes.size >= 6 &&
            bytes[0] == 0x47.toByte() && bytes[1] == 0x49.toByte() && bytes[2] == 0x46.toByte()
        ) return "image/gif"
        if (bytes.size >= 12 &&
            bytes[4] == 'f'.code.toByte() && bytes[5] == 't'.code.toByte() &&
            bytes[6] == 'y'.code.toByte() && bytes[7] == 'p'.code.toByte() &&
            bytes[8] == 'a'.code.toByte() && bytes[9] == 'v'.code.toByte() &&
            bytes[10] == 'i'.code.toByte() && bytes[11] == 'f'.code.toByte()
        ) return "image/avif"
        if (bytes.size >= 2 &&
            bytes[0] == 0x42.toByte() && bytes[1] == 0x4D.toByte()
        ) return "image/bmp"
        val fb = fallbackMime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
        if (fb != null && fb.startsWith("image/")) return fb
        return "image/jpeg"
    }

    /**
     * Sanitizes a filename (strips path traversal, illegal chars, trailing dots/spaces),
     * appends a missing extension inferred from [fallbackMime], and caps total length at 100 chars.
     */
    fun sanitizeFilename(
        rawName: String?,
        fallbackMime: String? = null,
        defaultBase: String = "manga_page"
    ): String {
        val baseCandidate = rawName
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.replace(ILLEGAL_NAME_CHARS, "_")
            ?.replace(MULTI_UNDERSCORE, "_")
            ?.trim(' ', '.', '_')
            .orEmpty()

        val inferredExt = extensionFromMime(fallbackMime)
        val rawBase = if (baseCandidate.isEmpty() || baseCandidate == "." || baseCandidate == "..") {
            defaultBase
        } else {
            baseCandidate
        }

        val dotIdx = rawBase.lastIndexOf('.')
        val hasValidExt = dotIdx in 1 until rawBase.lastIndex &&
            (rawBase.length - dotIdx - 1) in 1..6 &&
            rawBase.substring(dotIdx + 1).all { it.isLetterOrDigit() }

        val stem: String
        val ext: String
        if (hasValidExt) {
            stem = rawBase.substring(0, dotIdx).trim(' ', '.', '_').ifEmpty { defaultBase }
            ext = rawBase.substring(dotIdx + 1).lowercase(Locale.ROOT)
        } else {
            stem = rawBase
            ext = inferredExt
        }

        val maxStem = if (ext.isNotEmpty()) (100 - ext.length - 1).coerceAtLeast(8) else 100
        val safeStem = stem.take(maxStem).trimEnd(' ', '.', '_').ifEmpty { defaultBase }
        return if (ext.isNotEmpty()) "$safeStem.$ext" else safeStem
    }

    /**
     * Parses a `data:image/<type>;base64,<payload>` URI safely with a strict base64 size cap.
     * Uses `java.util.Base64` so it runs on both JVM unit tests and Android API 31+.
     */
    fun parseDataImageUri(
        dataUrl: String?,
        maxBase64Len: Int = InlineWebProtocol.MAX_BASE64_LENGTH
    ): Pair<String, ByteArray>? {
        if (dataUrl.isNullOrBlank()) return null
        if (!dataUrl.startsWith("data:image/", ignoreCase = true)) return null
        val commaIdx = dataUrl.indexOf(',')
        if (commaIdx <= 5) return null
        val header = dataUrl.substring(5, commaIdx)
        if (!header.contains(";base64", ignoreCase = true)) return null
        val mime = header.substringBefore(';').trim().lowercase(Locale.ROOT)
            .takeIf { it.startsWith("image/") } ?: return null
        val b64 = dataUrl.substring(commaIdx + 1).trim()
        if (!InlineWebProtocol.isBase64WithinLimit(b64.length, maxBase64Len)) return null
        val decoded = runCatching {
            Base64.getMimeDecoder().decode(b64)
        }.getOrNull() ?: return null
        if (decoded.isEmpty()) return null
        return mime to decoded
    }

    /** Builds a clean download filename for a saved image, marking translated copies with `_vi`. */
    fun buildImageSaveFilename(
        originalUrl: String?,
        mimeType: String?,
        isTranslated: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): String {
        val ext = extensionFromMime(mimeType).ifEmpty { "jpg" }
        val fromUrl = extractFilenameFromUrl(originalUrl)
        val rawStem = if (!fromUrl.isNullOrBlank()) {
            val dotIdx = fromUrl.lastIndexOf('.')
            if (dotIdx > 0 && fromUrl.substring(dotIdx + 1).lowercase(Locale.ROOT) in KNOWN_STRIP_EXTENSIONS) {
                fromUrl.substring(0, dotIdx)
            } else {
                fromUrl
            }
        } else {
            "manga_$nowMs"
        }
        val suffix = if (isTranslated && !rawStem.endsWith("_vi", ignoreCase = true)) "_vi" else ""
        return sanitizeFilename("$rawStem$suffix.$ext", fallbackMime = mimeType, defaultBase = "manga_$nowMs")
    }

    fun formatBytes(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> "${"%.1f".format(Locale.US, bytes / 1024.0)} KB"
        else -> "${"%.1f".format(Locale.US, bytes / (1024.0 * 1024.0))} MB"
    }
}
