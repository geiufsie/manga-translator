package com.mangatranslator.translate

import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions

/**
 * Offline translation via ML Kit — works without internet after on-demand model download (~30MB/lang).
 * Language packs are scanned locally via [getMissingModels] and downloaded from Google Play Services
 * only when the user explicitly requests them via [downloadModel].
 */
class MlKitTranslateClient {

    private val translators          = mutableMapOf<String, com.google.mlkit.nl.translate.Translator>()
    private val downloadingListeners = mutableMapOf<String, MutableList<(Boolean) -> Unit>>()

    /** Checks which of the required language codes ([from], [to]) are not yet downloaded on disk. */
    fun getMissingModels(from: String, to: String, callback: (missingCodes: List<String>) -> Unit) {
        if (from == to) {
            callback(emptyList())
            return
        }
        val mgr = try {
            RemoteModelManager.getInstance()
        } catch (_: Exception) {
            callback(listOf(from, to))
            return
        }
        val missing = mutableListOf<String>()
        try {
            mgr.isModelDownloaded(TranslateRemoteModel.Builder(from).build())
                .addOnSuccessListener { fromOk ->
                    if (!fromOk) missing.add(from)
                    mgr.isModelDownloaded(TranslateRemoteModel.Builder(to).build())
                        .addOnSuccessListener { toOk ->
                            if (!toOk) missing.add(to)
                            callback(missing)
                        }
                        .addOnFailureListener {
                            missing.add(to)
                            callback(missing)
                        }
                }
                .addOnFailureListener {
                    callback(listOf(from, to))
                }
        } catch (_: Exception) {
            callback(listOf(from, to))
        }
    }

    /** Returns true if both [from] and [to] ML Kit language models are downloaded on disk. */
    fun isModelReady(from: String, to: String, callback: (Boolean) -> Unit) {
        getMissingModels(from, to) { missing -> callback(missing.isEmpty()) }
    }

    fun isDownloading(from: String, to: String): Boolean = synchronized(downloadingListeners) {
        "$from→$to" in downloadingListeners
    }

    /**
     * Attaches [onDone] to an in-flight download for ([from], [to]) without starting a new one.
     * Returns true if a download was active and the listener was registered.
     */
    fun attachDownloadListener(from: String, to: String, onDone: (success: Boolean) -> Unit): Boolean {
        val key = "$from→$to"
        synchronized(downloadingListeners) {
            val listeners = downloadingListeners[key] ?: return false
            listeners.add(onDone)
            return true
        }
    }

    private fun finishDownload(key: String, success: Boolean) {
        val callbacks = synchronized(downloadingListeners) {
            downloadingListeners.remove(key).orEmpty()
        }
        callbacks.forEach { it(success) }
    }

    /** Downloads missing ML Kit language pack(s) from Google Play Services on demand. */
    fun downloadModel(from: String, to: String, onDone: (success: Boolean) -> Unit) {
        val key = "$from→$to"
        synchronized(downloadingListeners) {
            val existing = downloadingListeners[key]
            if (existing != null) {
                existing.add(onDone)
                return
            }
            downloadingListeners[key] = mutableListOf(onDone)
        }
        try {
            getOrCreateTranslator(from, to)
                .downloadModelIfNeeded(DownloadConditions.Builder().build())
                .addOnSuccessListener { finishDownload(key, true) }
                .addOnFailureListener { finishDownload(key, false) }
        } catch (_: Exception) {
            finishDownload(key, false)
        }
    }

    /** Deletes a downloaded ML Kit language model from disk to reclaim storage (~30MB). */
    fun deleteModel(langCode: String, onDone: (success: Boolean) -> Unit) {
        try {
            val model = TranslateRemoteModel.Builder(langCode).build()
            RemoteModelManager.getInstance().deleteDownloadedModel(model)
                .addOnSuccessListener { onDone(true) }
                .addOnFailureListener { onDone(false) }
        } catch (_: Exception) {
            onDone(false)
        }
    }

    /** Blocking offline translate — only succeeds if required packs were previously downloaded. */
    fun translateBlocking(text: String, from: String, to: String): String? {
        if (text.isBlank()) return null
        if (from == to) return text
        return try {
            Tasks.await(getOrCreateTranslator(from, to).translate(text), 8, java.util.concurrent.TimeUnit.SECONDS)
        } catch (_: Exception) { null }
    }

    private fun getOrCreateTranslator(from: String, to: String) =
        synchronized(translators) {
            translators.getOrPut("$from→$to") {
                Translation.getClient(
                    TranslatorOptions.Builder()
                        .setSourceLanguage(from)
                        .setTargetLanguage(to)
                        .build()
                )
            }
        }

    companion object {
        fun langCode(sourceLanguage: com.mangatranslator.ocr.SourceLanguage) =
            when (sourceLanguage) {
                com.mangatranslator.ocr.SourceLanguage.ENGLISH -> TranslateLanguage.ENGLISH
                com.mangatranslator.ocr.SourceLanguage.CHINESE -> TranslateLanguage.CHINESE
                com.mangatranslator.ocr.SourceLanguage.KOREAN  -> TranslateLanguage.KOREAN
                else -> TranslateLanguage.JAPANESE
            }

        fun langCode(targetLanguage: TargetLanguage): String = targetLanguage.mlKitCode
    }
}
