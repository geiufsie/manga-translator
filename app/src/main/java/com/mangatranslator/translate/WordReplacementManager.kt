package com.mangatranslator.translate

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Single user-configurable post-processing text replacement rule (`from` -> `to`).
 */
data class WordReplacementRule(
    val from: String,
    val to: String
)

/**
 * Manages user-configurable word replacement rules applied during translation post-processing.
 *
 * Migration behavior:
 * - **Upgrading users** (existing app `SharedPreferences` already contain saved settings before this
 *   feature existed): seeded once with [LEGACY_UPGRADE_RULES] so existing behavior is preserved.
 * - **Fresh installs** (`SharedPreferences` are empty): starts completely empty (`emptyList()`).
 * - After initialization (`word_replacements_initialized = true`), the user's own list is always
 *   preserved as-is (including if they remove all entries).
 */
object WordReplacementManager {

    const val PREF_RULES_JSON = "word_replacements_json"
    const val PREF_ENABLED = "word_replacements_enabled"
    const val PREF_INITIALIZED = "word_replacements_initialized"

    private val VI_LOCALE = Locale("vi")

    /**
     * Exact legacy replacement rules preserved ONLY when migrating existing users who upgrade
     * from an older version of the app. Fresh installs start empty.
     */
    internal val LEGACY_UPGRADE_RULES: List<WordReplacementRule> = listOf(
        WordReplacementRule("hút dương vật", "bú cặc"),
        WordReplacementRule("dương vật", "cặc"),
        WordReplacementRule("cái cặc", "con cặc"),
        WordReplacementRule("âm đạo", "lồn"),
        WordReplacementRule("âm vật", "hột le"),
        WordReplacementRule("tới rồi", "ra rồi"),
        WordReplacementRule("cắm", "đút"),
        WordReplacementRule("mới lên", "mới ra"),
        WordReplacementRule("xâm nhập kép", "đụ cả hai lỗ cùng lúc"),
        WordReplacementRule("lên rồi", "ra rồi"),
        WordReplacementRule("tuyệt lắm", "sướng lắm"),
        WordReplacementRule("giao cấu", "đụ"),
        WordReplacementRule("giao phối", "đụ"),
        WordReplacementRule("xuất tinh", "bắn tinh"),
        WordReplacementRule("cực khoái", "lên đỉnh"),
        WordReplacementRule("sự cương cứng", "cứng lên"),
        WordReplacementRule("phát tình", "nứng"),
        WordReplacementRule("dịch tiết", "dâm thủy"),
        WordReplacementRule("dịch nhờn", "nước nứng"),
        WordReplacementRule("tinh hoàn", "hòn dái"),
        WordReplacementRule("cổ họng sâu", "bú lút cán"),
        WordReplacementRule("công việc thổi", "thổi kèn"),
        WordReplacementRule("dùng ngón tay", "móc cua"),
        WordReplacementRule("cảm thấy rất tốt", "sướng quá"),
        WordReplacementRule("ôi chúa ơi", "á"),
        WordReplacementRule("phun nước", "lên đỉnh"),
        WordReplacementRule("xịt nước", "lên đỉnh"),
        WordReplacementRule("bị kích thích", "nứng"),
        WordReplacementRule("trinh hậu môn", "trinh đít"),
        WordReplacementRule("khoang miệng", "miệng"),
        WordReplacementRule("núm vú", "đầu ti"),
        WordReplacementRule("thọc vào", "đút vào"),
        WordReplacementRule("quan hệ tình dục", "làm tình"),
        WordReplacementRule("thâm nhập", "đút vào"),
        WordReplacementRule("hậu môn", "lỗ đít"),
        WordReplacementRule("tinh dịch", "tinh"),
        WordReplacementRule("cơ quan sinh dục", "chỗ đó"),
        WordReplacementRule("khoái cảm", "sướng")
    )

    /**
     * Load rules from [prefs], running one-time upgrade vs fresh-install migration if needed.
     */
    fun loadOrMigrate(prefs: SharedPreferences?): List<WordReplacementRule> {
        if (prefs == null) return emptyList()
        if (!prefs.getBoolean(PREF_INITIALIZED, false)) {
            val existingKeys = prefs.all.keys.filterNot {
                it == PREF_INITIALIZED || it == PREF_RULES_JSON || it == PREF_ENABLED
            }
            val initial = if (existingKeys.isNotEmpty()) LEGACY_UPGRADE_RULES else emptyList()
            prefs.edit()
                .putString(PREF_RULES_JSON, serializeRules(initial))
                .putBoolean(PREF_INITIALIZED, true)
                .apply()
            return initial
        }
        val raw = prefs.getString(PREF_RULES_JSON, null) ?: return emptyList()
        return parseRules(raw)
    }

    fun isEnabled(prefs: SharedPreferences?): Boolean =
        prefs?.getBoolean(PREF_ENABLED, true) ?: true

    fun saveRules(prefs: SharedPreferences?, rules: List<WordReplacementRule>) {
        if (prefs == null) return
        prefs.edit()
            .putString(PREF_RULES_JSON, serializeRules(rules))
            .putBoolean(PREF_INITIALIZED, true)
            .apply()
    }

    fun setEnabled(prefs: SharedPreferences?, enabled: Boolean) {
        if (prefs == null) return
        prefs.edit()
            .putBoolean(PREF_ENABLED, enabled)
            .putBoolean(PREF_INITIALIZED, true)
            .apply()
    }

    fun serializeRules(rules: List<WordReplacementRule>): String {
        val arr = JSONArray()
        for (rule in rules) {
            val from = rule.from.trim()
            if (from.isEmpty()) continue
            val obj = JSONObject()
            obj.put("from", from)
            obj.put("to", rule.to.trim())
            arr.put(obj)
        }
        return arr.toString()
    }

    fun parseRules(rawJson: String): List<WordReplacementRule> {
        if (rawJson.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(rawJson)
            val out = ArrayList<WordReplacementRule>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val from = obj.optString("from", "").trim()
                val to = obj.optString("to", "").trim()
                if (from.isNotEmpty()) {
                    out.add(WordReplacementRule(from, to))
                }
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Apply replacement [rules] sequentially, preserving 3 casing forms for each rule:
     * 1. Lowercase / as-typed (`from` -> `to`)
     * 2. Sentence-case (`Capitalized` -> `Capitalized`)
     * 3. ALL CAPS (`UPPERCASE` -> `UPPERCASE`)
     */
    fun applyReplacements(
        text: String,
        rules: List<WordReplacementRule>,
        enabled: Boolean = true
    ): String {
        if (!enabled || text.isEmpty() || rules.isEmpty()) return text
        var s = text
        for (rule in rules) {
            val rawFrom = rule.from.trim()
            if (rawFrom.isEmpty()) continue
            val rawTo = rule.to.trim()

            // Exact as-typed replacement first
            if (s.contains(rawFrom)) {
                s = s.replace(rawFrom, rawTo)
            }
            val lowerFrom = rawFrom.lowercase(VI_LOCALE)
            val lowerTo = rawTo.lowercase(VI_LOCALE)
            if (lowerFrom != rawFrom && s.contains(lowerFrom)) {
                s = s.replace(lowerFrom, lowerTo)
            }
            val capFrom = capitalizeFirst(lowerFrom)
            val capTo = capitalizeFirst(lowerTo)
            if (capFrom != rawFrom && capFrom != lowerFrom && s.contains(capFrom)) {
                s = s.replace(capFrom, capTo)
            }
            val upperFrom = rawFrom.uppercase(VI_LOCALE)
            val upperTo = rawTo.uppercase(VI_LOCALE)
            if (upperFrom != rawFrom && upperFrom != capFrom && s.contains(upperFrom)) {
                s = s.replace(upperFrom, upperTo)
            }
        }
        return s
    }

    private fun capitalizeFirst(input: String): String {
        if (input.isEmpty()) return input
        val first = input.substring(0, 1).uppercase(VI_LOCALE)
        return first + input.substring(1)
    }
}
