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

    private val KNOWN_SECRET_PATTERN = Regex(
        "(?:AIza[0-9A-Za-z_-]{10,}|gsk_[0-9A-Za-z_-]{10,}|nvapi-[0-9A-Za-z_-]{10,}|sk-[0-9A-Za-z_-]{10,}|hf_[0-9A-Za-z]{10,}|AQ\\.[0-9A-Za-z_-]{10,})"
    )
    private val BEARER_VALUE_PATTERN = Regex("(?i)(bearer\\s+)[^\\s\"',;)]+")
    private val HEADER_KEY_VALUE_PATTERN = Regex("(?i)(x-(?:goog-)?api-key[\"']?\\s*[:=]\\s*[\"']?)[^\\s\"',;)]+")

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

    /**
     * Redacts exact known API keys (including the token portion of `accountId:token` entries)
     * and common secret/authorization header patterns before error text is logged, thrown, or shown in UI.
     */
    fun redactSecrets(
        text: String,
        knownKeys: Iterable<String> = emptyList(),
        maxLength: Int = 0
    ): String {
        if (text.isEmpty()) return text
        var out = text
        for (rawKey in knownKeys) {
            if (rawKey.length >= 6) {
                out = out.replace(rawKey, "[REDACTED]")
            }
            val sep = rawKey.indexOf(':')
            if (sep > 0 && sep < rawKey.length - 1) {
                val tokenPart = rawKey.substring(sep + 1).trim()
                if (tokenPart.length >= 6) {
                    out = out.replace(tokenPart, "[REDACTED]")
                }
            }
        }
        out = KNOWN_SECRET_PATTERN.replace(out, "[REDACTED]")
        out = BEARER_VALUE_PATTERN.replace(out, "$1[REDACTED]")
        out = HEADER_KEY_VALUE_PATTERN.replace(out, "$1[REDACTED]")
        if (maxLength > 0 && out.length > maxLength) {
            out = out.take(maxLength) + "…"
        }
        return out
    }
}
