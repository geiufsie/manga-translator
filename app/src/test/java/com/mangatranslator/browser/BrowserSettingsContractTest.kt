package com.mangatranslator.browser

import android.content.SharedPreferences
import com.mangatranslator.service.QuickPanelController
import com.mangatranslator.service.QuickPanelLayoutHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserSettingsContractTest {

    private class InMemoryPrefs : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? =
            (data[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = EditorImpl()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        private inner class EditorImpl : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private val removals = mutableSetOf<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values?.toSet() }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removals.add(key) }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) data.clear()
                removals.forEach { data.remove(it) }
                data.putAll(pending)
            }
        }
    }

    @Test
    fun browserTabCountAndLabelsMatchFiveTabContract() {
        assertEquals(5, QuickPanelLayoutHelper.BROWSER_TAB_COUNT)
        assertEquals(
            listOf("Dịch", "Ngữ cảnh", "Hiển thị", "Mạng", "Trình duyệt"),
            BrowserSettingsSheet.TAB_LABELS
        )
        assertEquals(0, BrowserSettingsSheet.TAB_TRANSLATE)
        assertEquals(1, BrowserSettingsSheet.TAB_CONTEXT)
        assertEquals(2, BrowserSettingsSheet.TAB_DISPLAY)
        assertEquals(3, BrowserSettingsSheet.TAB_NETWORK)
        assertEquals(4, BrowserSettingsSheet.TAB_BROWSER)

        for (i in 0 until QuickPanelLayoutHelper.BROWSER_TAB_COUNT) {
            assertEquals(i, QuickPanelLayoutHelper.clampTabIndex(i, QuickPanelLayoutHelper.BROWSER_TAB_COUNT))
        }
        assertEquals(0, QuickPanelLayoutHelper.clampTabIndex(-1, QuickPanelLayoutHelper.BROWSER_TAB_COUNT))
        assertEquals(0, QuickPanelLayoutHelper.clampTabIndex(5, QuickPanelLayoutHelper.BROWSER_TAB_COUNT))
    }

    @Test
    fun browserSettingsLastTabUsesDedicatedPreferenceKey() {
        val prefs = InMemoryPrefs()
        assertEquals("browser_settings_last_tab", BrowserStorage.PREF_BROWSER_SETTINGS_TAB)
        assertEquals(0, BrowserStorage.getBrowserSettingsTab(prefs))

        prefs.edit().putInt(QuickPanelController.PREF_LAST_TAB, 2).apply()
        BrowserStorage.setBrowserSettingsTab(prefs, BrowserSettingsSheet.TAB_BROWSER)

        assertEquals(4, BrowserStorage.getBrowserSettingsTab(prefs))
        assertEquals(2, prefs.getInt(QuickPanelController.PREF_LAST_TAB, 0))
    }

    @Test
    fun browserPreferenceKeysAndDefaultsMatchSpec() {
        val prefs = InMemoryPrefs()

        assertEquals("reader_auto_pretranslate", BrowserStorage.PREF_AUTO_PRETRANSLATE)
        assertTrue(BrowserStorage.isAutoPretranslate(prefs))
        BrowserStorage.setAutoPretranslate(prefs, false)
        assertFalse(BrowserStorage.isAutoPretranslate(prefs))

        assertEquals("browser_inline_auto_translate", BrowserStorage.PREF_INLINE_AUTO_TRANSLATE)
        assertFalse(BrowserStorage.isInlineAutoTranslate(prefs))
        BrowserStorage.setInlineAutoTranslate(prefs, true)
        assertTrue(BrowserStorage.isInlineAutoTranslate(prefs))

        assertFalse(prefs.getBoolean("comic_mode", false))

        assertEquals("browser_adblock_enabled", BrowserStorage.PREF_ADBLOCK_ENABLED)
        assertTrue(BrowserStorage.isAdBlockEnabled(prefs))
        BrowserStorage.setAdBlockEnabled(prefs, false)
        assertFalse(BrowserStorage.isAdBlockEnabled(prefs))

        assertEquals("browser_doh_provider", BrowserNetworkConfig.PREF_DOH_PROVIDER)
        assertEquals("browser_proxy_enabled", BrowserNetworkConfig.PREF_PROXY_ENABLED)
        val net = BrowserNetworkConfig.load(prefs)
        assertEquals(DohProvider.CLOUDFLARE, net.dohProvider)
        assertFalse(net.proxy.enabled)
    }

    @Test
    fun browserModeHidesOverlayOnlyFeaturesWhileKeepingFivePagePreloadContract() {
        assertFalse(QuickPanelLayoutHelper.shouldShowFanTab(isBrowserMode = true))
        assertFalse(QuickPanelLayoutHelper.shouldShowFontSizeStepper(isBrowserMode = true))
        assertFalse(QuickPanelLayoutHelper.shouldShowFontImportAction(isBrowserMode = true))
        assertFalse(QuickPanelLayoutHelper.shouldShowNightFilterFix(isBrowserMode = true))

        assertTrue(QuickPanelLayoutHelper.shouldShowFanTab(isBrowserMode = false))
        assertTrue(QuickPanelLayoutHelper.shouldShowFontSizeStepper(isBrowserMode = false))
        assertTrue(QuickPanelLayoutHelper.shouldShowFontImportAction(isBrowserMode = false))
        assertTrue(QuickPanelLayoutHelper.shouldShowNightFilterFix(isBrowserMode = false))

        assertEquals("Dịch trước 5 trang", BrowserSettingsSheet.PRETRANSLATE_LABEL)
        assertEquals(5, InlineWebProtocol.MAX_PRELOAD_URLS)
    }
}
