package com.mangatranslator.translate

import com.mangatranslator.ocr.SourceLanguage
import com.mangatranslator.util.executeCancellable
import com.mangatranslator.util.rethrowIfCancellation
import com.mangatranslator.util.sharedHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import java.io.IOException
import java.net.URLEncoder

/**
 * Fallback translation engine using the free unofficial Google Translate web API.
 * No API key required.
 *
 * Translates each text concurrently (max 3 in-flight) — no batch endpoint available.
 * On error, returns empty strings — this is the last-resort fallback,
 * so it should never throw.
 */
open class GoogleTranslateClient {

    companion object {
        private const val ENDPOINT = "https://translate.googleapis.com/translate_a/single"
        private val concurrencyLimit = Semaphore(6)
        private val mlKit = MlKitTranslateClient()
        @Volatile private var lastWebSuccess = true  // assume online initially
    }

    var targetLanguage: TargetLanguage = TargetLanguage.VIETNAMESE
    var sourceLanguage: SourceLanguage = SourceLanguage.JAPANESE
    var forceOffline: Boolean = false

    fun checkModelReady(callback: (Boolean) -> Unit) =
        mlKit.isModelReady(MlKitTranslateClient.langCode(sourceLanguage), MlKitTranslateClient.langCode(targetLanguage), callback)

    fun checkMissingOfflineModels(callback: (List<String>) -> Unit) =
        mlKit.getMissingModels(MlKitTranslateClient.langCode(sourceLanguage), MlKitTranslateClient.langCode(targetLanguage), callback)

    fun isDownloadingOfflineModel(): Boolean =
        mlKit.isDownloading(MlKitTranslateClient.langCode(sourceLanguage), MlKitTranslateClient.langCode(targetLanguage))

    fun attachOfflineDownloadListener(onDone: (Boolean) -> Unit): Boolean =
        mlKit.attachDownloadListener(MlKitTranslateClient.langCode(sourceLanguage), MlKitTranslateClient.langCode(targetLanguage), onDone)

    fun downloadOfflineModel(onDone: (Boolean) -> Unit) =
        mlKit.downloadModel(MlKitTranslateClient.langCode(sourceLanguage), MlKitTranslateClient.langCode(targetLanguage), onDone)

    fun deleteOfflineTargetModel(onDone: (Boolean) -> Unit) =
        mlKit.deleteModel(MlKitTranslateClient.langCode(targetLanguage), onDone)

    private val targetCode get() = targetLanguage.googleCode
    private val client = sharedHttpClient

    /**
     * Translate a batch of texts to Vietnamese.
     *
     * @param texts List of source texts.
     * @return List of translated texts. Empty string for any that fail.
     */
    open suspend fun translateBatch(texts: List<String>): List<String> = withContext(Dispatchers.IO) {
        texts.map { text ->
            async { concurrencyLimit.withPermit { translateSingle(text) } }
        }.awaitAll()
    }

    /**
     * Translate a single text using Google Translate free API.
     *
     * @return Translated text, or empty string on failure.
     */
    private suspend fun translateSingle(text: String): String {
        val from = MlKitTranslateClient.langCode(sourceLanguage)
        val to   = MlKitTranslateClient.langCode(targetLanguage)

        // Chế độ offline bắt buộc — bỏ qua web API
        if (forceOffline) return mlKit.translateBlocking(text, from, to) ?: ""

        // Thử web API trước
        try {
            val encodedText = URLEncoder.encode(text, "UTF-8")
            val url = "$ENDPOINT?client=gtx&sl=auto&tl=$targetCode&dt=t&q=$encodedText"
            val req = Request.Builder().url(url).get().build()
            val web = client.executeCancellable(req) { response ->
                val body = response.body?.string() ?: return@executeCancellable null
                val segments = JSONArray(body).getJSONArray(0)
                val result = StringBuilder()
                for (i in 0 until segments.length()) {
                    val seg = segments.optJSONArray(i)
                    if (seg != null && seg.length() > 0) result.append(seg.optString(0, ""))
                }
                result.toString()
            }
            if (!web.isNullOrBlank()) {
                lastWebSuccess = true
                return web
            }
        } catch (e: IOException) {
            e.rethrowIfCancellation()
            lastWebSuccess = false
            // Không có mạng — thử ML Kit offline
        } catch (e: Exception) {
            e.rethrowIfCancellation()
            // Lỗi khác (JSON parse, HTTP error...) — thử ML Kit offline
        }

        // Fallback offline: ML Kit (chỉ hoạt động nếu đã từng có mạng và model đã tải)
        return mlKit.translateBlocking(text, from, to) ?: ""
    }
}
