package com.mangatranslator.service

import android.graphics.Bitmap
import com.mangatranslator.ocr.HayaiOcrEngine
import com.mangatranslator.ocr.OcrRouter
import com.mangatranslator.ocr.PaddleOcrEngine
import com.mangatranslator.ocr.PaddleOcrUtils
import com.mangatranslator.ocr.SourceLanguage
import com.mangatranslator.util.BertOcrCorrector
import com.mangatranslator.util.otsuAdaptiveBinarize

/**
 * Quản lý toàn bộ pipeline tiền xử lý ảnh trước khi OCR:
 * - Upscale, binarize, otsu, invert
 * - Fuse EN+JP OCR results
 * - Normalize OCR text (cleanForTranslation)
 */
class OcrPreprocessor(
    private val ocrRouter: OcrRouter,
    private val hayaiOcrEngine: HayaiOcrEngine,
    private val paddleOcrEngine: PaddleOcrEngine,
    private val isComicMode: () -> Boolean,
    private val isVnEnFusion: () -> Boolean
) {

    companion object {
        // Pre-compiled Regex — identical to OverlayService companion (shared logic)
        private val RE_HYPHEN_BREAK = Regex("""([A-Za-z])-[ \t]*\n[ \t]*([A-Za-z])""")
        private val RE_MULTI_SPACE  = Regex(""" {2,}""")
        private val RE_0_BETWEEN_UC = Regex("""([A-Z])0([A-Z])""")
        private val RE_0_START_UC   = Regex("""\b0([A-Z][A-Za-z]+)\b""")
        private val RE_0_START_LC   = Regex("""\b0([a-z]{2,})\b""")
        private val RE_0_END        = Regex("""\b([A-Za-z]{2,})0\b""")
        private val RE_D_MID_DIG    = Regex("""(\d)[D](\d)""")
        private val RE_5_START      = Regex("""\b5([a-z]{2,})\b""")
        private val RE_5_END        = Regex("""\b([A-Za-z]{2,})5\b""")
        private val RE_8_START      = Regex("""\b8([a-z]{2,})\b""")
        private val RE_8_END        = Regex("""\b([A-Za-z]{2,})8\b""")
        private val RE_1_START      = Regex("""\b1([a-z]{3,})\b""")
        private val RE_VV_START     = Regex("""\bvv([a-z])""")
        private val RE_JP_1_TO_ICHI = Regex("""(?<=[぀-鿿])1|1(?=[぀-鿿])""")
    }

    // Full EN/JP preprocessing pipeline

    /**
     * Full pipeline:
     * - JP: Hayai OCR / Charspot OCR → PP-OCRv5 fallback
     * - EN / CN: PP-OCRv5 Mobile (det + rec)
     */
    suspend fun tryAllPreprocessings(crop: Bitmap): String {
        if (ocrRouter.backend == com.mangatranslator.ocr.OcrBackend.CHARSPOT &&
            ocrRouter.selectedLanguage == SourceLanguage.JAPANESE
        ) {
            return ocrRouter.recognize(crop)
        }
        return when (ocrRouter.selectedLanguage) {
            SourceLanguage.JAPANESE -> {
                if (VnLayoutHelper.isWideHorizontalBox(crop.width, crop.height)) {
                    hayaiOcrEngine.recognize(crop).trim()
                        .ifBlank { paddleOcrEngine.recognize(crop, isChinese = false).trim() }
                } else {
                    val jpRes = hayaiOcrEngine.recognize(crop).trim()
                    jpRes.ifBlank { paddleOcrEngine.recognize(crop, isChinese = true).trim() }
                }
            }
            SourceLanguage.ENGLISH -> PaddleOcrUtils.filterByLanguage(
                paddleOcrEngine.recognize(crop, isChinese = false),
                SourceLanguage.ENGLISH
            )
            SourceLanguage.CHINESE -> PaddleOcrUtils.filterByLanguage(
                paddleOcrEngine.recognize(crop, isChinese = true),
                SourceLanguage.CHINESE
            )
            SourceLanguage.KOREAN -> PaddleOcrUtils.filterByLanguage(
                paddleOcrEngine.recognize(crop, isChinese = false, isKorean = true),
                SourceLanguage.KOREAN
            )
        }
    }

    // VN fast preprocessing

    /** Fast 2-step OCR for realtime VN mode: raw → Otsu only. */
    suspend fun tryVnPreprocessings(crop: Bitmap): String {
        if (ocrRouter.backend == com.mangatranslator.ocr.OcrBackend.CHARSPOT &&
            ocrRouter.selectedLanguage == SourceLanguage.JAPANESE
        ) {
            suspend fun ocrCharspot(b: Bitmap): String =
                ocrRouter.recognize(b).trim().ifBlank { paddleOcrEngine.recognize(b, isChinese = false).trim() }
            val r0 = ocrCharspot(crop)
            if (r0.isNotBlank()) return r0
            val otsu = crop.otsuAdaptiveBinarize()
            return try { ocrCharspot(otsu) } finally { otsu.recycle() }
        }
        return when (ocrRouter.selectedLanguage) {
            SourceLanguage.ENGLISH -> {
                val filterJp = isVnEnFusion()
                suspend fun ocrEn(b: Bitmap): String {
                    val raw = paddleOcrEngine.recognize(b, isChinese = false).trim()
                    return if (filterJp) PaddleOcrUtils.filterByLanguage(raw, SourceLanguage.ENGLISH) else raw
                }
                val r0 = ocrEn(crop)
                if (r0.isNotBlank()) return r0
                val otsu = crop.otsuAdaptiveBinarize()
                try { ocrEn(otsu) } finally { otsu.recycle() }
            }
            SourceLanguage.CHINESE -> {
                fun filterCn(raw: String) = PaddleOcrUtils.filterByLanguage(raw, SourceLanguage.CHINESE)
                val r0 = filterCn(paddleOcrEngine.recognize(crop, isChinese = true))
                if (r0.isNotBlank()) return r0
                val otsu = crop.otsuAdaptiveBinarize()
                try { filterCn(paddleOcrEngine.recognize(otsu, isChinese = true)) } finally { otsu.recycle() }
            }
            SourceLanguage.KOREAN -> {
                fun filterKr(raw: String) = PaddleOcrUtils.filterByLanguage(raw, SourceLanguage.KOREAN)
                val r0 = filterKr(paddleOcrEngine.recognize(crop, isChinese = false, isKorean = true))
                if (r0.isNotBlank()) return r0
                val otsu = crop.otsuAdaptiveBinarize()
                try { filterKr(paddleOcrEngine.recognize(otsu, isChinese = false, isKorean = true)) } finally { otsu.recycle() }
            }
            SourceLanguage.JAPANESE -> {
                suspend fun ocr(b: Bitmap): String =
                    hayaiOcrEngine.recognize(b).ifBlank { paddleOcrEngine.recognize(b, isChinese = false) }
                val r0 = ocr(crop).trim()
                if (r0.isNotBlank()) return r0
                val otsu = crop.otsuAdaptiveBinarize()
                try { ocr(otsu).trim() } finally { otsu.recycle() }
            }
        }
    }

    // Pure helpers

    /**
     * Fuse EN and JP OCR for mixed-script text.
     * Use JP result to find the true start of Latin content, then return EN result from there.
     */
    fun fuseEnJpOcr(enText: String, jpText: String): String {
        if (enText.isBlank()) return ""
        if (jpText.isBlank()) return enText
        val firstLatinIdx = jpText.indexOfFirst { it.isLetter() && it.code < 0x3040 }
        if (firstLatinIdx < 0) return enText
        val jpLatinPart = jpText.substring(firstLatinIdx).trim()
        if (jpLatinPart.isBlank()) return enText
        val anchor = jpLatinPart.split(Regex("\\s+")).firstOrNull { it.length >= 2 } ?: return enText
        val matchIdx = enText.indexOf(anchor, ignoreCase = true)
        return if (matchIdx >= 0) enText.substring(matchIdx).trim() else jpLatinPart
    }

    /** Arabic "1" adjacent to any Japanese character → kanji "一" */
    fun postProcessJpOcr(text: String): String = RE_JP_1_TO_ICHI.replace(text, "一")

    /** Upscale bubble đến tối thiểu 400px (max dim) để OCR đọc rõ. */
    fun upscaleForOcr(bitmap: Bitmap): Bitmap {
        val maxDim = maxOf(bitmap.width, bitmap.height)
        if (maxDim >= 400) return bitmap
        val scale = (400f / maxDim).coerceAtMost(4f)
        return Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * scale).toInt().coerceAtLeast(1),
            (bitmap.height * scale).toInt().coerceAtLeast(1),
            true
        )
    }

    /**
     * Normalize OCR text before sending to translation.
     * - Mechanical cleanup (safe for all languages): hyphen line-breaks, newlines, multi-space.
     * - English + v2 corrector: preserves original casing & delegates digit/confusable/border/spacing
     *   repairs to the Dual-Head model (no brittle regexes or forced .uppercase()).
     * - English + v1 fallback: keeps legacy regexes + .uppercase() for backward compatibility.
     */
    fun cleanForTranslation(text: String): String {
        val useV2 = ocrRouter.selectedLanguage == SourceLanguage.ENGLISH && BertOcrCorrector.isV2
        var s = text
            .replace(RE_HYPHEN_BREAK, "$1$2")
            .replace('\n', ' ')
            .replace(RE_MULTI_SPACE, " ")
            .let { if (useV2) it else it.replace("|", "") }
            .trim()
        if (ocrRouter.selectedLanguage == SourceLanguage.ENGLISH) {
            if (useV2) {
                s = BertOcrCorrector.correct(s)
            } else {
                s = s.replace(RE_0_BETWEEN_UC, "$1O$2")
                s = s.replace(RE_0_START_UC, "O$1")
                s = s.replace(RE_0_START_LC, "o$1")
                s = s.replace(RE_0_END, "$1d")
                s = s.replace(RE_D_MID_DIG, "$10$2")
                s = s.replace(RE_5_START, "s$1")
                s = s.replace(RE_5_END, "$1s")
                s = s.replace(RE_8_START, "b$1")
                s = s.replace(RE_8_END, "$1b")
                s = s.replace(RE_1_START, "i$1")
                s = s.replace(RE_VV_START, "w$1")
                s = s.uppercase()
                s = BertOcrCorrector.correct(s)
            }
        }
        return s
    }
}
