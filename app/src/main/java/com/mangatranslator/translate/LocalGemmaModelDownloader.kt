package com.mangatranslator.translate

import android.os.StatFs
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/**
 * Resumable HTTP downloader & installer for the on-device Gemma 4 `.litertlm` model.
 * Supports HTTP Range resume via `.part` temp file, Hugging Face `/blob/` -> `/resolve/`
 * URL normalization, disk space validation, and background execution across Quick Panel closes.
 */
class LocalGemmaModelDownloader(
    private val localGemmaClient: LocalGemmaTranslateClient,
    private val scope: CoroutineScope
) {
    sealed class DownloadState {
        data object Idle : DownloadState()
        data class Downloading(
            val downloadedBytes: Long,
            val totalBytes: Long,
            val speedBytesPerSec: Long
        ) : DownloadState()
        data object Installing : DownloadState()
        data class Error(val message: String) : DownloadState()
    }

    companion object {
        private const val TAG = "GemmaDownloader"
        const val DEFAULT_MODEL_FILENAME = "gemma-4-E2B-it-text-4bit-octav-gpu.litertlm"
        const val DEFAULT_MODEL_URL =
            "https://huggingface.co/trungnguyensun/gemma4-e2b-litertlm/resolve/main/$DEFAULT_MODEL_FILENAME"
        const val PREF_MODEL_URL = "local_gemma_model_url"
        private const val BUFFER_SIZE = 64 * 1024
        private const val FREE_SPACE_MARGIN_BYTES = 100L * 1024L * 1024L

        private val client: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(false)
                .build()
        }

        /** Convert Hugging Face `/blob/` URLs to direct `/resolve/` download URLs. */
        internal fun normalizeDownloadUrl(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return DEFAULT_MODEL_URL
            return if (trimmed.contains("huggingface.co/") && trimmed.contains("/blob/")) {
                trimmed.replaceFirst("/blob/", "/resolve/")
            } else {
                trimmed
            }
        }

        /** Reject non-HTTPS or malformed URLs so model downloads cannot be downgraded to cleartext HTTP. */
        internal fun requireHttpsDownloadUrl(rawUrl: String): String {
            val normalized = normalizeDownloadUrl(rawUrl)
            val parsed = normalized.toHttpUrlOrNull()
                ?: throw IllegalArgumentException("URL không hợp lệ")
            require(parsed.isHttps && parsed.host.isNotBlank()) {
                "Chỉ hỗ trợ URL tải model qua HTTPS"
            }
            return parsed.toString()
        }

        /** Extract `.litertlm` filename from URL, falling back to [DEFAULT_MODEL_FILENAME]. */
        internal fun extractFileNameFromUrl(url: String): String {
            val clean = url.substringBefore('?').substringBefore('#').trimEnd('/')
            val lastSeg = clean.substringAfterLast('/')
            return if (lastSeg.endsWith(".litertlm", ignoreCase = true) && lastSeg.length > 9) {
                lastSeg.replace(Regex("""[/\\:*?"<>|]"""), "_")
            } else {
                DEFAULT_MODEL_FILENAME
            }
        }

        /** Resolve total file size from HTTP 200 Content-Length or HTTP 206 Content-Range. */
        internal fun parseTotalBytesFromHeaders(
            statusCode: Int,
            contentLength: Long,
            contentRangeHeader: String?,
            existingBytes: Long
        ): Long {
            if (statusCode == 206 && !contentRangeHeader.isNullOrBlank()) {
                // Format: "bytes 1024-9999/10000" or "bytes */10000"
                val slashIdx = contentRangeHeader.lastIndexOf('/')
                if (slashIdx >= 0) {
                    val total = contentRangeHeader.substring(slashIdx + 1).trim().toLongOrNull()
                    if (total != null && total > 0L) return total
                }
            }
            if (contentLength > 0L) {
                return if (statusCode == 206) existingBytes + contentLength else contentLength
            }
            return -1L
        }

        internal fun formatMb(bytes: Long): Long = (bytes / (1024L * 1024L)).coerceAtLeast(0L)

        internal fun formatProgressText(downloadedBytes: Long, totalBytes: Long): String {
            val dlMb = formatMb(downloadedBytes)
            return if (totalBytes > 0L) {
                val pct = ((downloadedBytes * 100L) / totalBytes).coerceIn(0L, 100L)
                val totMb = formatMb(totalBytes)
                "$pct% · $dlMb / $totMb MB"
            } else {
                "$dlMb MB"
            }
        }

        internal fun looksLikeHtmlError(headerBytes: ByteArray, length: Int): Boolean {
            if (length <= 0) return false
            val prefix = String(headerBytes, 0, minOf(length, 64), Charsets.UTF_8)
                .trimStart()
                .lowercase()
            return prefix.startsWith("<!doctype") || prefix.startsWith("<html")
        }
    }

    private val _state = MutableStateFlow<DownloadState>(DownloadState.Idle)
    val state: StateFlow<DownloadState> = _state.asStateFlow()

    @Volatile
    private var downloadJob: Job? = null

    fun isDownloading(): Boolean =
        _state.value is DownloadState.Downloading || _state.value is DownloadState.Installing

    fun partialFileSize(rawUrl: String = DEFAULT_MODEL_URL): Long {
        val url = runCatching { requireHttpsDownloadUrl(rawUrl) }.getOrNull() ?: return 0L
        val fileName = extractFileNameFromUrl(url)
        val partFile = File(localGemmaClient.recommendedModelDir(), "$fileName.part")
        return if (partFile.exists()) partFile.length() else 0L
    }

    fun startOrResumeDownload(
        rawUrl: String = DEFAULT_MODEL_URL,
        onComplete: () -> Unit = {}
    ) {
        if (isDownloading()) return
        val url = try {
            requireHttpsDownloadUrl(rawUrl)
        } catch (e: IllegalArgumentException) {
            _state.value = DownloadState.Error(e.message ?: "Chỉ hỗ trợ URL HTTPS")
            return
        }
        val fileName = extractFileNameFromUrl(url)
        val targetDir = File(localGemmaClient.recommendedModelDir()).apply { mkdirs() }
        val partFile = File(targetDir, "$fileName.part")
        val finalFile = File(targetDir, fileName)

        downloadJob = scope.launch(Dispatchers.IO) {
            try {
                var existingBytes = if (partFile.exists()) partFile.length() else 0L
                _state.value = DownloadState.Downloading(existingBytes, -1L, 0L)

                val reqBuilder = Request.Builder()
                    .url(url)
                    .header("User-Agent", "MangaTranslator/1.0")
                if (existingBytes > 0L) {
                    reqBuilder.header("Range", "bytes=$existingBytes-")
                }

                client.newCall(reqBuilder.build()).execute().use { resp ->
                    val code = resp.code
                    if (code == 416) {
                        val contentRange = resp.header("Content-Range")
                        val rangeTotal = parseTotalBytesFromHeaders(206, -1L, contentRange, existingBytes)
                        if (rangeTotal > 0L && existingBytes >= rangeTotal) {
                            finalizeModelFile(partFile, finalFile, onComplete)
                            return@launch
                        }
                        partFile.delete()
                        throw IllegalStateException("Range mismatch ($code), please retry")
                    }
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("HTTP $code")
                    }

                    val body = resp.body ?: throw IllegalStateException("Empty response")
                    val append = (code == 206 && existingBytes > 0L)
                    if (!append && existingBytes > 0L) {
                        existingBytes = 0L
                    }

                    val totalBytes = parseTotalBytesFromHeaders(
                        code,
                        body.contentLength(),
                        resp.header("Content-Range"),
                        existingBytes
                    )

                    if (totalBytes > 0L) {
                        val needed = (totalBytes - existingBytes).coerceAtLeast(0L) + FREE_SPACE_MARGIN_BYTES
                        val freeBytes = runCatching {
                            val stat = StatFs(targetDir.absolutePath)
                            stat.availableBytes
                        }.getOrDefault(Long.MAX_VALUE)
                        if (freeBytes < needed) {
                            val needMb = formatMb(needed)
                            val freeMb = formatMb(freeBytes)
                            throw IllegalStateException("Thiếu dung lượng (cần ${needMb}MB, còn ${freeMb}MB)")
                        }
                    }

                    var downloaded = existingBytes
                    var firstChunkChecked = append
                    var lastReportMs = System.currentTimeMillis()
                    var bytesSinceReport = 0L
                    val buf = ByteArray(BUFFER_SIZE)

                    body.byteStream().use { input ->
                        FileOutputStream(partFile, append).use { output ->
                            while (isActive) {
                                val read = input.read(buf)
                                if (read == -1) break
                                if (!firstChunkChecked) {
                                    firstChunkChecked = true
                                    if (looksLikeHtmlError(buf, read)) {
                                        throw IllegalStateException("Link trả về trang HTML, không phải file model")
                                    }
                                }
                                output.write(buf, 0, read)
                                downloaded += read
                                bytesSinceReport += read

                                val now = System.currentTimeMillis()
                                val dt = now - lastReportMs
                                if (dt >= 250L) {
                                    val speed = (bytesSinceReport * 1000L) / dt.coerceAtLeast(1L)
                                    _state.value = DownloadState.Downloading(downloaded, totalBytes, speed)
                                    lastReportMs = now
                                    bytesSinceReport = 0L
                                }
                            }
                        }
                    }

                    if (!isActive) {
                        _state.value = DownloadState.Idle
                        return@launch
                    }

                    if (totalBytes > 0L && downloaded < totalBytes) {
                        throw IllegalStateException("Tải bị gián đoạn (${formatMb(downloaded)}/${formatMb(totalBytes)} MB)")
                    }

                    finalizeModelFile(partFile, finalFile, onComplete)
                }
            } catch (e: CancellationException) {
                _state.value = DownloadState.Idle
            } catch (e: Exception) {
                Log.e(TAG, "Download failed: ${e.message}", e)
                _state.value = DownloadState.Error(e.message ?: "Download error")
            }
        }
    }

    private suspend fun finalizeModelFile(
        partFile: File,
        finalFile: File,
        onComplete: () -> Unit
    ) {
        _state.value = DownloadState.Installing
        if (finalFile.exists()) finalFile.delete()
        if (!partFile.renameTo(finalFile)) {
            partFile.copyTo(finalFile, overwrite = true)
            partFile.delete()
        }
        runCatching { localGemmaClient.close() }
        runCatching { localGemmaClient.warmup() }
        _state.value = DownloadState.Idle
        onComplete()
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        _state.value = DownloadState.Idle
    }

    fun deleteInstalledModels() {
        cancelDownload()
        runCatching { localGemmaClient.close() }
        val dir = File(localGemmaClient.recommendedModelDir())
        dir.listFiles()?.forEach { f ->
            if (f.isFile && (f.name.endsWith(".litertlm", ignoreCase = true) || f.name.endsWith(".litertlm.part", ignoreCase = true))) {
                f.delete()
            }
        }
        _state.value = DownloadState.Idle
    }
}
