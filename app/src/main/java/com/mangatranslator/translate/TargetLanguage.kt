package com.mangatranslator.translate

/**
 * All 59 languages supported by ML Kit On-Device Translation (`com.google.mlkit.nl.translate.TranslateLanguage`),
 * ordered strictly alphabetically (A -> Z) by [displayName].
 *
 * - [mlKitCode]: exact BCP-47 code expected by ML Kit `TranslateLanguage`.
 * - [promptName]: English language name injected into AI system/user prompts.
 * - [displayName]: alphabetical label shown in the language picker (English name + native script).
 * - [shortCode]: compact uppercase badge shown in the status bar & language bar.
 * - [googleCode]: target language code for Google Translate web API (`tl` query param).
 * - [prefCode]: SharedPreferences persistence key (`"VN"` for Vietnamese for backward compatibility).
 */
enum class TargetLanguage(
    val mlKitCode: String,
    val promptName: String,
    val displayName: String,
    val shortCode: String = mlKitCode.uppercase(),
    val googleCode: String = mlKitCode,
    val prefCode: String = mlKitCode.uppercase()
) {
    AFRIKAANS("af", "Afrikaans", "Afrikaans"),
    ALBANIAN("sq", "Albanian", "Albanian (Shqip)"),
    ARABIC("ar", "Arabic", "Arabic (العربية)"),
    BELARUSIAN("be", "Belarusian", "Belarusian (Беларуская)"),
    BENGALI("bn", "Bengali", "Bengali (বাংলা)"),
    BULGARIAN("bg", "Bulgarian", "Bulgarian (Български)"),
    CATALAN("ca", "Catalan", "Catalan (Català)"),
    CHINESE("zh", "Chinese (Simplified)", "Chinese (中文)", "ZH", "zh-CN", "ZH"),
    CROATIAN("hr", "Croatian", "Croatian (Hrvatski)"),
    CZECH("cs", "Czech", "Czech (Čeština)"),
    DANISH("da", "Danish", "Danish (Dansk)"),
    DUTCH("nl", "Dutch", "Dutch (Nederlands)"),
    ENGLISH("en", "English", "English", "EN", "en", "EN"),
    ESPERANTO("eo", "Esperanto", "Esperanto"),
    ESTONIAN("et", "Estonian", "Estonian (Eesti)"),
    FINNISH("fi", "Finnish", "Finnish (Suomi)"),
    FRENCH("fr", "French", "French (Français)"),
    GALICIAN("gl", "Galician", "Galician (Galego)"),
    GEORGIAN("ka", "Georgian", "Georgian (ქართული)"),
    GERMAN("de", "German", "German (Deutsch)"),
    GREEK("el", "Greek", "Greek (Ελληνικά)"),
    GUJARATI("gu", "Gujarati", "Gujarati (ગુજરાતી)"),
    HAITIAN_CREOLE("ht", "Haitian Creole", "Haitian Creole (Kreyòl)"),
    HEBREW("he", "Hebrew", "Hebrew (עברית)"),
    HINDI("hi", "Hindi", "Hindi (हिन्दी)"),
    HUNGARIAN("hu", "Hungarian", "Hungarian (Magyar)"),
    ICELANDIC("is", "Icelandic", "Icelandic (Íslenska)"),
    INDONESIAN("id", "Indonesian", "Indonesian (Bahasa Indonesia)"),
    IRISH("ga", "Irish", "Irish (Gaeilge)"),
    ITALIAN("it", "Italian", "Italian (Italiano)"),
    JAPANESE("ja", "Japanese", "Japanese (日本語)"),
    KANNADA("kn", "Kannada", "Kannada (ಕನ್ನಡ)"),
    KOREAN("ko", "Korean", "Korean (한국어)"),
    LATVIAN("lv", "Latvian", "Latvian (Latviešu)"),
    LITHUANIAN("lt", "Lithuanian", "Lithuanian (Lietuvių)"),
    MACEDONIAN("mk", "Macedonian", "Macedonian (Македонски)"),
    MALAY("ms", "Malay", "Malay (Bahasa Melayu)"),
    MALTESE("mt", "Maltese", "Maltese (Malti)"),
    MARATHI("mr", "Marathi", "Marathi (मराठी)"),
    NORWEGIAN("no", "Norwegian", "Norwegian (Norsk)"),
    PERSIAN("fa", "Persian", "Persian (فارسی)"),
    POLISH("pl", "Polish", "Polish (Polski)"),
    PORTUGUESE("pt", "Portuguese", "Portuguese (Português)"),
    ROMANIAN("ro", "Romanian", "Romanian (Română)"),
    RUSSIAN("ru", "Russian", "Russian (Русский)"),
    SLOVAK("sk", "Slovak", "Slovak (Slovenčina)"),
    SLOVENIAN("sl", "Slovenian", "Slovenian (Slovenščina)"),
    SPANISH("es", "Spanish", "Spanish (Español)"),
    SWAHILI("sw", "Swahili", "Swahili (Kiswahili)"),
    SWEDISH("sv", "Swedish", "Swedish (Svenska)"),
    TAGALOG("tl", "Tagalog", "Tagalog (Filipino)"),
    TAMIL("ta", "Tamil", "Tamil (தமிழ்)"),
    TELUGU("te", "Telugu", "Telugu (తెలుగు)"),
    THAI("th", "Thai", "Thai (ไทย)"),
    TURKISH("tr", "Turkish", "Turkish (Türkçe)"),
    UKRAINIAN("uk", "Ukrainian", "Ukrainian (Українська)"),
    URDU("ur", "Urdu", "Urdu (اردو)"),
    VIETNAMESE("vi", "Vietnamese", "Vietnamese (Tiếng Việt)", "VI", "vi", "VN"),
    WELSH("cy", "Welsh", "Welsh (Cymraeg)");

    fun matchesQuery(rawQuery: String): Boolean {
        val q = rawQuery.trim().lowercase()
        if (q.isEmpty()) return true
        return displayName.lowercase().contains(q) ||
            promptName.lowercase().contains(q) ||
            mlKitCode.equals(q, ignoreCase = true) ||
            shortCode.equals(q, ignoreCase = true)
    }

    companion object {
        fun fromPref(raw: String?): TargetLanguage {
            val key = raw?.trim()?.uppercase() ?: return VIETNAMESE
            if (key == "VN" || key == "VI") return VIETNAMESE
            return entries.firstOrNull {
                it.prefCode.equals(key, ignoreCase = true) ||
                    it.mlKitCode.equals(key, ignoreCase = true) ||
                    it.name.equals(key, ignoreCase = true)
            } ?: VIETNAMESE
        }
    }
}
