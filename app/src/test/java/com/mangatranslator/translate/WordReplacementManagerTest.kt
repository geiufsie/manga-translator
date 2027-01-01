package com.mangatranslator.translate

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WordReplacementManagerTest {

    /** Minimal in-memory SharedPreferences fake for JVM unit tests. */
    private class FakePrefs(initial: Map<String, Any?> = emptyMap()) : SharedPreferences {
        private val map = LinkedHashMap<String, Any?>(initial)

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(map)
        override fun getString(key: String?, defValue: String?): String? =
            (map[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (map[key] as? MutableSet<String>) ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (map[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removals = LinkedHashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removals.add(key) }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) map.clear()
                removals.forEach { map.remove(it) }
                map.putAll(pending)
            }
        }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }

    @Test
    fun freshInstall_startsCompletelyEmpty() {
        val prefs = FakePrefs()
        val loaded = WordReplacementManager.loadOrMigrate(prefs)
        assertTrue("Fresh install should start empty", loaded.isEmpty())
        assertTrue(prefs.getBoolean(WordReplacementManager.PREF_INITIALIZED, false))
        assertTrue(WordReplacementManager.isEnabled(prefs))
    }

    @Test
    fun existingUserUpgrade_withNoSavedRules_startsEmpty() {
        val prefs = FakePrefs(mapOf("translation_engine" to "GEMINI", "source_language" to "JP"))
        val upgraded = WordReplacementManager.loadOrMigrate(prefs)
        assertTrue("No hardcoded legacy rules should be seeded", upgraded.isEmpty())
        assertTrue(prefs.getBoolean(WordReplacementManager.PREF_INITIALIZED, false))
    }

    @Test
    fun existingUserUpgrade_preservesSavedRulesVerbatimAndRespectsLaterClear() {
        val existing = listOf(WordReplacementRule("senpai", "tiền bối"))
        val prefs = FakePrefs(
            mapOf(
                "translation_engine" to "GEMINI",
                WordReplacementManager.PREF_RULES_JSON to WordReplacementManager.serializeRules(existing)
            )
        )
        val loaded = WordReplacementManager.loadOrMigrate(prefs)
        assertEquals(existing, loaded)
        assertTrue(prefs.getBoolean(WordReplacementManager.PREF_INITIALIZED, false))

        // Reloading keeps user rules intact
        assertEquals(existing, WordReplacementManager.loadOrMigrate(prefs))

        // User deletes all rules later -> must stay empty on next load (never re-seed)
        WordReplacementManager.saveRules(prefs, emptyList())
        val afterClear = WordReplacementManager.loadOrMigrate(prefs)
        assertTrue("Cleared list must not be re-seeded", afterClear.isEmpty())
    }

    @Test
    fun applyReplacements_collapsesSpacesWhenRemovingWord() {
        val rules = listOf(WordReplacementRule("thừa", ""))
        assertEquals("câu văn sạch", WordReplacementManager.applyReplacements("câu thừa văn sạch", rules, enabled = true))
    }

    @Test
    fun applyReplacements_handlesAllThreeCasingVariantsAndToggle() {
        val rules = listOf(
            WordReplacementRule("hút dương vật", "bú cặc"),
            WordReplacementRule("dương vật", "cặc"),
            WordReplacementRule("ông chủ", "sếp")
        )
        assertEquals("sếp nói đúng", WordReplacementManager.applyReplacements("ông chủ nói đúng", rules, enabled = true))
        assertEquals("Sếp nói đúng", WordReplacementManager.applyReplacements("Ông chủ nói đúng", rules, enabled = true))
        assertEquals("SẾP NÓI ĐÚNG", WordReplacementManager.applyReplacements("ÔNG CHỦ NÓI ĐÚNG", rules, enabled = true))
        assertEquals("bú cặc ngay", WordReplacementManager.applyReplacements("hút dương vật ngay", rules, enabled = true))
        assertEquals("ông chủ nói đúng", WordReplacementManager.applyReplacements("ông chủ nói đúng", rules, enabled = false))
    }

    @Test
    fun serializeAndParseRules_roundTripsAndHandlesBadJson() {
        val rules = listOf(
            WordReplacementRule("  senpai ", " tiền bối "),
            WordReplacementRule(" ", "ignored"),
            WordReplacementRule("xóa từ này", "")
        )
        val json = WordReplacementManager.serializeRules(rules)
        val parsed = WordReplacementManager.parseRules(json)
        assertEquals(2, parsed.size)
        assertEquals(WordReplacementRule("senpai", "tiền bối"), parsed[0])
        assertEquals(WordReplacementRule("xóa từ này", ""), parsed[1])
        assertTrue(WordReplacementManager.parseRules("not-valid-json").isEmpty())
    }

    @Test
    fun setEnabled_persistsFlag() {
        val prefs = FakePrefs()
        assertTrue(WordReplacementManager.isEnabled(prefs))
        WordReplacementManager.setEnabled(prefs, false)
        assertFalse(WordReplacementManager.isEnabled(prefs))
    }
}
