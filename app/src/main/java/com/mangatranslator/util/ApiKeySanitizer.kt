package com.mangatranslator.util

/**
 * Normalizes API keys pasted from chat/web apps (stripping invisible Unicode noise,
 * non-breaking spaces, control chars, surrounding quotes, and optional "Bearer " prefix)
 * and validates that the resulting key contains only printable non-whitespace ASCII.
 */
object ApiKeySanitizer {
    // Strip invisible/format/control chars, line breaks/tabs, and NBSP (Char.isWhitespace returns false for \u00A0).
    // Regular interior ASCII spaces (' ') are intentionally kept so isValidAsciiKey rejects multi-token strings.
    private val INVISIBLE_OR_CONTROL = Regex("[\\p{Cf}\\p{Cc}\\u00A0\\u2007\\u202F\\uFEFF\\u180E\\r\\n\\t]")
    private val BOUNDARY_NOISE = Regex("^[\\p{Cf}\\p{Cc}\\s\\u00A0\\u2007\\u202F\\uFEFF\\u180E\"'“”‘’]+|[\\p{Cf}\\p{Cc}\\s\\u00A0\\u2007\\u202F\\uFEFF\\u180E\"'“”‘’]+$")
    private val BEARER_PREFIX = Regex("^(?i)bearer(?:[\\s\\u00A0\\u2007\\u202F\\p{Cf}\\p{Cc}\\uFEFF\\u180E]+|$)")

    fun sanitize(raw: String): String {
        var s = BOUNDARY_NOISE.replace(raw, "")
        s = BEARER_PREFIX.replaceFirst(s, "")
        s = BOUNDARY_NOISE.replace(s, "")
        return INVISIBLE_OR_CONTROL.replace(s, "")
    }

    /** OkHttp Headers.checkValue only accepts '\t' and 0x20..0x7E; API keys must be printable non-space ASCII. */
    fun isValidAsciiKey(cleaned: String): Boolean =
        cleaned.isNotEmpty() && cleaned.all { ch -> ch in '\u0021'..'\u007E' }

    fun sanitizeOrNull(raw: String): String? =
        sanitize(raw).takeIf(::isValidAsciiKey)
}
