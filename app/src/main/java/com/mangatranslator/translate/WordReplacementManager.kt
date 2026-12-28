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
 * Behavior:
 * - **Fresh installs** start completely empty (`emptyList()`).
 * - **App updates** always preserve whatever rules are already saved in `word_replacements_json`
 *   (including if the user added, edited, or deleted all entries).
 */
object WordReplacementManager {

    const val PREF_RULES_JSON = "word_replacements_json"
    const val PREF_ENABLED = "word_replacements_enabled"
    const val PREF_INITIALIZED = "word_replacements_initialized"

    private val VI_LOCALE = Locale("vi")
    private val MULTI_SPACE_REGEX = Regex(" {2,}")

    /**
     * Load rules from [prefs]. Preserves any existing saved `word_replacements_json` verbatim;
     * otherwise initializes an empty list.
     */
    fun loadOrMigrate(prefs: SharedPreferences?): List<WordReplacementRule> {
        if (prefs == null) return emptyList()
        val raw = prefs.getString(PREF_RULES_JSON, null)
        if (!prefs.getBoolean(PREF_INITIALIZED, false)) {
            val initial = if (raw != null) parseRules(raw) else emptyList()
            prefs.edit()
                .putString(PREF_RULES_JSON, serializeRules(initial))
                .putBoolean(PREF_INITIALIZED, true)
                .apply()
            return initial
        }
        return if (raw != null) parseRules(raw) else emptyList()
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
        var removedAny = false
        for (rule in rules) {
            val rawFrom = rule.from.trim()
            if (rawFrom.isEmpty()) continue
            val rawTo = rule.to.trim()

            // Exact as-typed replacement first
            if (s.contains(rawFrom)) {
                s = s.replace(rawFrom, rawTo)
                if (rawTo.isEmpty()) removedAny = true
            }
            val lowerFrom = rawFrom.lowercase(VI_LOCALE)
            val lowerTo = rawTo.lowercase(VI_LOCALE)
            if (lowerFrom != rawFrom && s.contains(lowerFrom)) {
                s = s.replace(lowerFrom, lowerTo)
                if (lowerTo.isEmpty()) removedAny = true
            }
            val capFrom = capitalizeFirst(lowerFrom)
            val capTo = capitalizeFirst(lowerTo)
            if (capFrom != rawFrom && capFrom != lowerFrom && s.contains(capFrom)) {
                s = s.replace(capFrom, capTo)
                if (capTo.isEmpty()) removedAny = true
            }
            val upperFrom = rawFrom.uppercase(VI_LOCALE)
            val upperTo = rawTo.uppercase(VI_LOCALE)
            if (upperFrom != rawFrom && upperFrom != capFrom && s.contains(upperFrom)) {
                s = s.replace(upperFrom, upperTo)
                if (upperTo.isEmpty()) removedAny = true
            }
        }
        if (removedAny) {
            s = MULTI_SPACE_REGEX.replace(s, " ").trim()
        }
        return s
    }

    private fun capitalizeFirst(input: String): String {
        if (input.isEmpty()) return input
        val first = input.substring(0, 1).uppercase(VI_LOCALE)
        return first + input.substring(1)
    }
}
