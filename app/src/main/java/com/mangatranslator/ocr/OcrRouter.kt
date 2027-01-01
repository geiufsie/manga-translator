package com.mangatranslator.ocr

import android.graphics.Bitmap

/**
 * Source language for OCR routing.
 */
enum class SourceLanguage {
    JAPANESE,
    ENGLISH,
    CHINESE,
    KOREAN
}

/**
 * OCR execution backend:
 *  - ONNX     : High-accuracy local ONNX models (Hayai OCR v2.7 for JP, PP-OCRv5 Mobile for EN/CN)
 *  - CHARSPOT : Fast & lightweight `manga-ocr-charspot-small` (11M ONNX) for JP, PP-OCRv5 Mobile for EN/CN
 */
enum class OcrBackend {
    ONNX,
    CHARSPOT;

    companion object {
        fun fromPref(value: String?): OcrBackend =
            if (value.equals("CHARSPOT", ignoreCase = true) || value.equals("MLKIT", ignoreCase = true)) {
                CHARSPOT
            } else {
                ONNX
            }
    }
}

/**
 * Routes OCR requests to the appropriate engine based on selected language and backend.
 */
class OcrRouter(
    private val hayaiOcr: HayaiOcrEngine,
    private val paddleOcr: PaddleOcrEngine,
    private val charspotOcr: CharspotOcrEngine,
    initialLanguage: SourceLanguage = SourceLanguage.JAPANESE,
    initialBackend: OcrBackend = OcrBackend.ONNX
) {
    /** Currently selected source language ("source_language" pref). */
    @Volatile
    var selectedLanguage: SourceLanguage = initialLanguage

    /** Currently selected OCR backend ("ocr_backend" pref). */
    @Volatile
    var backend: OcrBackend = initialBackend

    /**
     * Recognize text in the bitmap using the active OCR backend & language.
     *
     * @param bitmap Cropped bubble image. NOT recycled here.
     */
    suspend fun recognize(bitmap: Bitmap): String {
        return when (selectedLanguage) {
            SourceLanguage.JAPANESE -> if (backend == OcrBackend.CHARSPOT) {
                charspotOcr.recognize(bitmap)
            } else {
                hayaiOcr.recognize(bitmap).ifBlank {
                    paddleOcr.recognize(bitmap, isChinese = true).trim()
                }
            }
            SourceLanguage.ENGLISH -> PaddleOcrUtils.filterByLanguage(
                paddleOcr.recognize(bitmap, isChinese = false),
                SourceLanguage.ENGLISH
            )
            SourceLanguage.CHINESE -> PaddleOcrUtils.filterByLanguage(
                paddleOcr.recognize(bitmap, isChinese = true),
                SourceLanguage.CHINESE
            )
            SourceLanguage.KOREAN -> PaddleOcrUtils.filterByLanguage(
                paddleOcr.recognize(bitmap, isChinese = false, isKorean = true),
                SourceLanguage.KOREAN
            )
        }
    }

    /** Batch recognize crops (uses Charspot-small or Hayai ONNX B=8 when Japanese is active). */
    suspend fun recognizeBatch(bitmaps: List<Bitmap>): List<String> {
        if (bitmaps.isEmpty()) return emptyList()
        if (selectedLanguage == SourceLanguage.JAPANESE) {
            return if (backend == OcrBackend.CHARSPOT) {
                charspotOcr.recognizeBatch(bitmaps)
            } else {
                hayaiOcr.recognizeBatch(bitmaps)
            }
        }
        return bitmaps.map { recognize(it) }
    }

    /** Release native sessions that are not needed for the current backend & language. */
    fun releaseInactiveSessions() {
        if (selectedLanguage == SourceLanguage.JAPANESE) {
            paddleOcr.releaseSessions()
            if (backend == OcrBackend.CHARSPOT) {
                hayaiOcr.releaseSessions()
            } else {
                charspotOcr.releaseSession()
            }
        } else {
            hayaiOcr.releaseSessions()
            charspotOcr.releaseSession()
            if (selectedLanguage != SourceLanguage.KOREAN) {
                paddleOcr.releaseKoreanSessions()
            }
        }
    }
}
