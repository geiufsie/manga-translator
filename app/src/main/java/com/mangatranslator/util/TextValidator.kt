package com.mangatranslator.util

object TextValidator {

    private val SYMBOLS_ONLY_REGEX = Regex("^[\\p{P}\\p{S}\\s]+$")

    // Credit/watermark patterns thường thấy trong manga scan
    private val CREDIT_REGEX = Regex(
        "翻訳|訳者|scanlat|translat|typeset|redraw|edit|scan|credit|©|\\(c\\)",
        RegexOption.IGNORE_CASE
    )

    fun isValid(text: String): Boolean {
        if (text.isBlank()) return false
        val trimmed = text.trim()
        if (trimmed.length < 2) return false
        if (SYMBOLS_ONLY_REGEX.matches(trimmed)) return false
        return true
    }

    /**
     * Validation bổ sung dành cho chế độ OCR tiếng Nhật.
     * Lọc thêm:
     * - Text không có ký tự Nhật (hiragana/katakana/kanji) và quá dài → rác Latin từ nền ảnh
     * - Text chứa credit/watermark của nhóm scan (翻訳, translator, scanlation...)
     */
    fun isValidForJapanese(text: String): Boolean {
        if (!isValid(text)) return false
        val trimmed = text.trim()

        // Lọc credit/watermark
        if (CREDIT_REGEX.containsMatchIn(trimmed)) return false

        // Nếu không có ký tự Nhật nào → OCR đọc nhầm vùng nền hoặc artifact
        // Ngoại lệ: SFX ngắn bằng Latin (OK, BOOM...) vẫn hợp lệ
        val hasJapanese = trimmed.any { c ->
            c.code in 0x3040..0x9FFF ||   // Hiragana, Katakana, CJK Unified
            c.code in 0xF900..0xFAFF       // CJK Compatibility
        }
        if (!hasJapanese && trimmed.length > 8) return false

        // Garbled detection: long string of pure kanji, zero kana (hiragana/katakana).
        // Normal speech-bubble JP text always has kana particles/verb-endings.
        // Exception: names/titles ≤ 20 chars can be all-kanji → only flag longer strings.
        if (trimmed.length > 20) {
            val kanaCount = trimmed.count { c -> c.code in 0x3040..0x30FF }
            if (kanaCount == 0) return false
        }

        return true
    }
}
