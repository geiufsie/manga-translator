package com.mangatranslator.translate

import android.content.SharedPreferences
import com.mangatranslator.bubble.BubbleType
import com.mangatranslator.ocr.SourceLanguage
import com.mangatranslator.service.BubbleOverlayRenderer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BubbleDistinctionTest {

    private fun fakePrefs(initial: Map<String, Any?> = emptyMap()): SharedPreferences = object : SharedPreferences {
        private val data = initial.toMutableMap()
        override fun getAll(): MutableMap<String, *> = data
        override fun getString(key: String?, defValue: String?) = data[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?) = defValues
        override fun getInt(key: String?, defValue: Int) = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long) = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float) = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean) = data[key] as? Boolean ?: defValue
        override fun contains(key: String?) = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            override fun putString(k: String?, v: String?) = apply { if (k != null) data[k] = v }
            override fun putStringSet(k: String?, v: MutableSet<String>?) = apply {}
            override fun putInt(k: String?, v: Int) = apply { if (k != null) data[k] = v }
            override fun putLong(k: String?, v: Long) = apply { if (k != null) data[k] = v }
            override fun putFloat(k: String?, v: Float) = apply { if (k != null) data[k] = v }
            override fun putBoolean(k: String?, v: Boolean) = apply { if (k != null) data[k] = v }
            override fun remove(k: String?) = apply { data.remove(k) }
            override fun clear() = apply { data.clear() }
            override fun commit() = true
            override fun apply() {}
        }
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }

    private fun assertNoBubbleLabelTokens(text: String, context: String) {
        assertFalse("$context should not contain [THOẠI: $text", text.contains("[THOẠI"))
        assertFalse("$context should not contain [NỘI TÂM: $text", text.contains("[NỘI TÂM"))
        assertFalse("$context should not contain [NGOÀI: $text", text.contains("[NGOÀI"))
        assertFalse("$context should not contain NHÃN BÓNG THOẠI: $text", text.contains("NHÃN BÓNG THOẠI"))
        assertFalse("$context should not contain BUBBLE LABELS: $text", text.contains("BUBBLE LABELS"))
    }

    // 1. Pipeline bubble labeling (ON vs OFF)

    @Test
    fun formatBubbleLabel_whenEnabled_assignsExpectedLabels() {
        assertEquals("[NGOÀI]", TranslationPrompts.formatBubbleLabel(BubbleType.OUT, "Hello", bubbleDistinction = true))
        assertEquals("[NGOÀI]", TranslationPrompts.formatBubbleLabel(BubbleType.OUT, "Hello", relationship = "dì-cháu", bubbleDistinction = true))
        assertEquals("[NỘI TÂM]", TranslationPrompts.formatBubbleLabel(BubbleType.NARRATIVE, "Hmm", bubbleDistinction = true))
        assertEquals(
            "[NỘI TÂM | XƯNG HÔ: tôi - bà ấy]",
            TranslationPrompts.formatBubbleLabel(BubbleType.NARRATIVE, "Hmm", innerPronouns = "tôi - bà ấy", bubbleDistinction = true)
        )
        assertEquals("[THOẠI]", TranslationPrompts.formatBubbleLabel(BubbleType.DIALOGUE, "Hello", bubbleDistinction = true))
        assertEquals(
            "[THOẠI | XƯNG HÔ: cậu - tớ]",
            TranslationPrompts.formatBubbleLabel(BubbleType.DIALOGUE, "Hello", relationship = "bạn bè", bubbleDistinction = true)
        )
        assertEquals(
            "[NỘI TÂM]",
            TranslationPrompts.formatBubbleLabel(BubbleType.DIALOGUE, "（どうしよう…）", bubbleDistinction = true)
        )
    }

    @Test
    fun formatBubbleLabel_whenDisabled_returnsEmptyForAllTypes() {
        for (type in BubbleType.values()) {
            assertEquals(
                "Type $type should produce empty label when bubble distinction is OFF",
                "",
                TranslationPrompts.formatBubbleLabel(
                    bubbleType = type,
                    text = "（どうしよう…）",
                    relationship = "dì-cháu",
                    innerPronouns = "tôi - bà ấy",
                    bubbleDistinction = false
                )
            )
        }
    }

    // 2. User prompt & line tagging (ON vs OFF)

    @Test
    fun tagInputLine_whenDisabled_omitsTagsAndStripsStaleTags() {
        assertEquals(
            "Hello there",
            TranslationPrompts.tagInputLine(
                "Hello there",
                bubbleType = BubbleType.OUT,
                relationship = "bạn bè",
                innerPronouns = "mình - cậu ấy",
                bubbleDistinction = false
            )
        )
        assertEquals(
            "（どうしよう…）",
            TranslationPrompts.tagInputLine(
                "（どうしよう…）",
                bubbleType = BubbleType.NARRATIVE,
                relationship = "dì-cháu",
                innerPronouns = "tôi - bà ấy",
                bubbleDistinction = false
            )
        )
        assertEquals(
            "Wait for me!",
            TranslationPrompts.tagInputLine(
                "[NGOÀI] Wait for me!",
                bubbleType = BubbleType.OUT,
                bubbleDistinction = false
            )
        )
        assertEquals(
            "なんてことだ…",
            TranslationPrompts.tagInputLine(
                "[NỘI TÂM | XƯNG HÔ: tôi - bà ấy] なんてことだ…",
                bubbleDistinction = false
            )
        )
        assertEquals(
            "Hello",
            TranslationPrompts.tagInputLine(
                "[NGOÀI] [THOẠI] Hello",
                bubbleDistinction = false
            )
        )
    }

    @Test
    fun tagInputLine_whenDisabled_preservesLeadingPunctuationAndNaturalText() {
        assertEquals(
            "— Wait, don't go!",
            TranslationPrompts.tagInputLine("— Wait, don't go!", bubbleType = BubbleType.OUT, bubbleDistinction = false)
        )
        assertEquals(
            "*pant* *pant*",
            TranslationPrompts.tagInputLine("*pant* *pant*", bubbleType = BubbleType.OUT, bubbleDistinction = false)
        )
        assertEquals(
            "- Đừng mà!",
            TranslationPrompts.tagInputLine("- Đừng mà!", bubbleType = BubbleType.DIALOGUE, bubbleDistinction = false)
        )
        assertEquals(
            ":3",
            TranslationPrompts.tagInputLine(":3", bubbleType = BubbleType.OUT, bubbleDistinction = false)
        )
        assertEquals(
            "Thoại này hay quá",
            TranslationPrompts.tagInputLine("Thoại này hay quá", bubbleType = BubbleType.OUT, bubbleDistinction = false)
        )
        assertEquals(
            "Nội tâm anh ấy phức tạp",
            TranslationPrompts.tagInputLine("Nội tâm anh ấy phức tạp", bubbleType = BubbleType.NARRATIVE, bubbleDistinction = false)
        )
    }

    @Test
    fun formatNumberedLines_andBuildUserPrompt_syncWithBubbleDistinction() {
        val lines = listOf("おはよう", "（どうしよう…）", "[NGOÀI] ドキッ")

        val enabledUserPrompt = TranslationPrompts.buildUserPrompt(
            texts = lines,
            target = TargetLanguage.VIETNAMESE,
            relationship = "bạn bè",
            bubbleDistinction = true
        )
        assertTrue(enabledUserPrompt.contains("1. [THOẠI | XƯNG HÔ: cậu - tớ] おはよう"))
        assertTrue(enabledUserPrompt.contains("2. [NỘI TÂM | XƯNG HÔ: mình - cậu ấy / mình - cô ấy] （どうしよう…）"))
        assertTrue(enabledUserPrompt.contains("3. [NGOÀI] ドキッ"))

        val disabledUserPrompt = TranslationPrompts.buildUserPrompt(
            texts = lines,
            target = TargetLanguage.VIETNAMESE,
            relationship = "bạn bè",
            bubbleDistinction = false
        )
        assertTrue(disabledUserPrompt.contains("1. おはよう"))
        assertTrue(disabledUserPrompt.contains("2. （どうしよう…）"))
        assertTrue(disabledUserPrompt.contains("3. ドキッ"))
        assertNoBubbleLabelTokens(disabledUserPrompt, "buildUserPrompt(OFF)")

        val disabledNumbered = TranslationPrompts.formatNumberedLines(
            texts = lines,
            bubbleTypes = listOf(BubbleType.OUT, BubbleType.NARRATIVE, BubbleType.DIALOGUE),
            relationship = "dì-cháu",
            innerPronouns = "tôi - bà ấy",
            bubbleDistinction = false
        )
        assertEquals("1. おはよう\n2. （どうしよう…）\n3. ドキッ", disabledNumbered)
    }

    // 3. System prompt synchronization across all language pairs

    @Test
    fun buildSystemPrompt_allLanguagePairs_syncWhenToggled() {
        val pairs = listOf(
            SourceLanguage.JAPANESE to TargetLanguage.VIETNAMESE,
            SourceLanguage.CHINESE to TargetLanguage.VIETNAMESE,
            SourceLanguage.ENGLISH to TargetLanguage.VIETNAMESE,
            SourceLanguage.JAPANESE to TargetLanguage.ENGLISH,
            SourceLanguage.CHINESE to TargetLanguage.ENGLISH
        )

        for ((src, tgt) in pairs) {
            val enabled = TranslationPrompts.buildSystemPrompt(
                source = src,
                target = tgt,
                relationship = "",
                bubbleDistinction = true
            )
            assertTrue("ON prompt for $src->$tgt should contain [THOẠI]", enabled.contains("[THOẠI]"))
            assertTrue("ON prompt for $src->$tgt should contain [NỘI TÂM]", enabled.contains("[NỘI TÂM]"))
            assertTrue("ON prompt for $src->$tgt should contain [NGOÀI]", enabled.contains("[NGOÀI]"))

            val disabled = TranslationPrompts.buildSystemPrompt(
                source = src,
                target = tgt,
                relationship = "",
                bubbleDistinction = false
            )
            assertNoBubbleLabelTokens(disabled, "buildSystemPrompt(OFF, $src->$tgt)")
            if (tgt == TargetLanguage.ENGLISH) {
                assertTrue("EN OFF prompt should mention CONTEXT-BASED TONE", disabled.contains("CONTEXT-BASED TONE"))
                assertTrue("EN OFF prompt should preserve Rule 1", disabled.contains("1. OUTPUT:"))
            } else {
                assertTrue("VN OFF prompt should mention TỰ PHÂN LOẠI NGỮ CẢNH", disabled.contains("TỰ PHÂN LOẠI NGỮ CẢNH"))
                assertTrue("VN OFF prompt should preserve Rule 1", disabled.contains("\n\n1. "))
            }
        }
    }

    @Test
    fun buildSystemPrompt_withRelationshipsAndInnerPronouns_whenDisabled_hasNoBubbleTags() {
        val simplePrompt = TranslationPrompts.buildSystemPrompt(
            source = SourceLanguage.JAPANESE,
            target = TargetLanguage.VIETNAMESE,
            relationship = "dì-cháu",
            innerPronouns = "mình - cô ấy",
            thinkingMode = true,
            requireJsonObject = true,
            bubbleDistinction = false
        )
        assertNoBubbleLabelTokens(simplePrompt, "simple relationship OFF")
        assertTrue(simplePrompt.contains("QUAN HỆ NHÂN VẬT: dì-cháu"))
        assertTrue(simplePrompt.contains("BẮT BUỘC dùng xưng hô nội tâm: \"mình - cô ấy\""))
        assertFalse(
            "Custom innerPronouns should override default preset suggestion without contradiction",
            simplePrompt.contains("tôi - bà ấy / tôi - thằng bé")
        )
        assertTrue(simplePrompt.contains("think step by step"))
        assertTrue(simplePrompt.contains("valid JSON object"))

        val noRelCustomInner = TranslationPrompts.buildSystemPrompt(
            source = SourceLanguage.JAPANESE,
            target = TargetLanguage.VIETNAMESE,
            relationship = "",
            innerPronouns = "tôi - bà ấy",
            bubbleDistinction = false
        )
        assertNoBubbleLabelTokens(noRelCustomInner, "no rel + custom inner OFF")
        assertTrue(noRelCustomInner.contains("Xưng hô nội tâm (khi suy nghĩ/tự sự): tôi - bà ấy"))

        val charSheet = """
            Nhân vật:
              • A (Kenji) — NAM
              • B (Shiori) — NỮ
            Xưng hô:
              • A là cháu của B: tự xưng "cháu", gọi B là "dì"
        """.trimIndent()
        val sheetPrompt = TranslationPrompts.buildSystemPrompt(
            source = SourceLanguage.ENGLISH,
            target = TargetLanguage.VIETNAMESE,
            relationship = charSheet,
            innerPronouns = "mình - cô ấy",
            bubbleDistinction = false
        )
        assertNoBubbleLabelTokens(sheetPrompt, "character sheet OFF")
        assertTrue(sheetPrompt.contains("CHARACTER SHEET"))
        assertTrue(sheetPrompt.contains("Lời thoại trực tiếp: dùng đúng xưng hô theo character sheet."))
        assertTrue(sheetPrompt.contains("(xưng hô nội tâm: \"mình - cô ấy\")"))
    }

    // 4. LocalGemmaTranslateClient prompt synchronization

    @Test
    fun localGemmaPrompts_syncWithBubbleDistinctionToggle() {
        val client = LocalGemmaTranslateClient()
        client.sourceLanguage = SourceLanguage.JAPANESE
        client.targetLanguage = TargetLanguage.VIETNAMESE
        client.characterRelationship = "dì-cháu"
        client.innerThoughtPronouns = "tôi - bà ấy"

        // ON (default)
        assertTrue(client.bubbleDistinctionEnabled)
        val vnSysOn = client.buildCompactSystemPrompt()
        assertTrue(vnSysOn.contains("[THOẠI"))
        assertTrue(vnSysOn.contains("[NỘI TÂM"))
        val vnUserOn = client.buildCompactUserPrompt(listOf("おはよう", "[NGOÀI] ドキッ"))
        assertTrue(vnUserOn.contains("[1] [THOẠI | XƯNG HÔ: dì - cháu] おはよう"))
        assertTrue(vnUserOn.contains("[2] [NGOÀI] ドキッ"))

        // OFF (VN)
        client.bubbleDistinctionEnabled = false
        val vnSysOff = client.buildCompactSystemPrompt()
        assertNoBubbleLabelTokens(vnSysOff, "LocalGemma VN sys OFF")
        assertTrue(vnSysOff.contains("Quan hệ: dì-cháu"))
        assertTrue(vnSysOff.contains("Nội tâm: tôi - bà ấy"))
        val vnUserOff = client.buildCompactUserPrompt(listOf("おはよう", "[NGOÀI] ドキッ"))
        assertTrue(vnUserOff.contains("[1] おはよう"))
        assertTrue(vnUserOff.contains("[2] ドキッ"))
        assertNoBubbleLabelTokens(vnUserOff, "LocalGemma VN user OFF")

        // OFF (VN, no relationship)
        client.characterRelationship = ""
        client.innerThoughtPronouns = ""
        assertNoBubbleLabelTokens(client.formatCompactRelationship(), "LocalGemma VN empty rel OFF")

        // OFF (EN)
        client.targetLanguage = TargetLanguage.ENGLISH
        val enSysOff = client.buildCompactSystemPrompt()
        assertNoBubbleLabelTokens(enSysOff, "LocalGemma EN sys OFF")
        assertTrue(enSysOff.contains("Bubble labels are OFF"))
    }

    // 5. TranslationRouter persistence & client sync

    @Test
    fun translationRouter_readsPrefAndSyncsAllClientsOnToggle() {
        val prefs = fakePrefs(mapOf("bubble_distinction_enabled" to false))
        val gemini = GeminiTranslateClient(emptyList(), prefs)
        val groq = GroqTranslateClient(emptyList(), prefs)
        val cloudflare = CloudflareTranslateClient(emptyList(), prefs)
        val nvidia = NvidiaNimTranslateClient(emptyList(), prefs)
        val localGemma = LocalGemmaTranslateClient()
        val google = object : GoogleTranslateClient() {
            override suspend fun translateBatch(texts: List<String>) = texts
        }

        val router = TranslationRouter(
            gemini = gemini,
            groq = groq,
            cloudflare = cloudflare,
            nvidiaNim = nvidia,
            google = google,
            prefs = prefs,
            localGemma = localGemma
        )

        // Initial load from prefs = false
        assertFalse(router.bubbleDistinctionEnabled)
        assertFalse(gemini.bubbleDistinctionEnabled)
        assertFalse(groq.bubbleDistinctionEnabled)
        assertFalse(cloudflare.bubbleDistinctionEnabled)
        assertFalse(nvidia.bubbleDistinctionEnabled)
        assertFalse(localGemma.bubbleDistinctionEnabled)

        // Toggle ON -> syncs all clients
        router.setBubbleDistinctionEnabled(true)
        assertTrue(router.bubbleDistinctionEnabled)
        assertTrue(gemini.bubbleDistinctionEnabled)
        assertTrue(groq.bubbleDistinctionEnabled)
        assertTrue(cloudflare.bubbleDistinctionEnabled)
        assertTrue(nvidia.bubbleDistinctionEnabled)
        assertTrue(localGemma.bubbleDistinctionEnabled)

        // Toggle OFF again -> syncs all clients
        router.setBubbleDistinctionEnabled(false)
        assertFalse(router.bubbleDistinctionEnabled)
        assertFalse(gemini.bubbleDistinctionEnabled)
        assertFalse(groq.bubbleDistinctionEnabled)
        assertFalse(cloudflare.bubbleDistinctionEnabled)
        assertFalse(nvidia.bubbleDistinctionEnabled)
        assertFalse(localGemma.bubbleDistinctionEnabled)
    }

    @Test
    fun translationRouter_defaultsToEnabledWhenPrefMissing() {
        val prefs = fakePrefs()
        val gemini = GeminiTranslateClient(emptyList(), prefs)
        val groq = GroqTranslateClient(emptyList(), prefs)
        val cloudflare = CloudflareTranslateClient(emptyList(), prefs)
        val nvidia = NvidiaNimTranslateClient(emptyList(), prefs)
        val localGemma = LocalGemmaTranslateClient()
        val google = object : GoogleTranslateClient() {
            override suspend fun translateBatch(texts: List<String>) = texts
        }

        val router = TranslationRouter(
            gemini = gemini,
            groq = groq,
            cloudflare = cloudflare,
            nvidiaNim = nvidia,
            google = google,
            prefs = prefs,
            localGemma = localGemma
        )

        assertTrue(router.bubbleDistinctionEnabled)
        assertTrue(gemini.bubbleDistinctionEnabled)
        assertTrue(groq.bubbleDistinctionEnabled)
        assertTrue(cloudflare.bubbleDistinctionEnabled)
        assertTrue(nvidia.bubbleDistinctionEnabled)
        assertTrue(localGemma.bubbleDistinctionEnabled)
    }

    @Test
    fun translationRouter_togglingBubbleDistinction_clearsVnHistoryOnlyWhenChanged() = runBlocking {
        val prefs = fakePrefs()
        val gemini = GeminiTranslateClient(emptyList(), prefs)
        val groq = GroqTranslateClient(emptyList(), prefs)
        val cloudflare = CloudflareTranslateClient(emptyList(), prefs)
        val nvidia = NvidiaNimTranslateClient(emptyList(), prefs)
        val localGemma = object : LocalGemmaTranslateClient() {
            override fun hasModel() = true
            override suspend fun translateBatch(
                texts: List<String>,
                mangaHistory: Pair<List<String>, List<String>>?
            ) = texts.map { "Xin chào" }
        }
        val google = object : GoogleTranslateClient() {
            override suspend fun translateBatch(texts: List<String>) = texts
        }
        val router = TranslationRouter(
            gemini = gemini,
            groq = groq,
            cloudflare = cloudflare,
            nvidiaNim = nvidia,
            google = google,
            prefs = prefs,
            localGemma = localGemma
        )
        router.activeEngine = TranslationEngine.LOCAL_GEMMA4
        router.vnModeActive = true

        router.translateBatch(listOf("おはよう"))
        assertEquals(1, router.vnHistorySize())

        // Calling with same value (true) should NOT clear history
        router.setBubbleDistinctionEnabled(true)
        assertEquals(1, router.vnHistorySize())

        // Toggling to false MUST clear history and sync to clients
        router.setBubbleDistinctionEnabled(false)
        assertEquals(0, router.vnHistorySize())
        assertTrue(localGemma.vnHistory.isEmpty())
        assertTrue(gemini.vnHistory.isEmpty())
    }

    // 6. Renderer font/style type resolution

    @Test
    fun bubbleOverlayRenderer_resolveStyleType_mapsOutAndNarrativeToDialogueWhenDisabled() {
        assertEquals(BubbleType.DIALOGUE, BubbleOverlayRenderer.resolveStyleType(BubbleType.DIALOGUE, true))
        assertEquals(BubbleType.NARRATIVE, BubbleOverlayRenderer.resolveStyleType(BubbleType.NARRATIVE, true))
        assertEquals(BubbleType.OUT, BubbleOverlayRenderer.resolveStyleType(BubbleType.OUT, true))

        assertEquals(BubbleType.DIALOGUE, BubbleOverlayRenderer.resolveStyleType(BubbleType.DIALOGUE, false))
        assertEquals(BubbleType.DIALOGUE, BubbleOverlayRenderer.resolveStyleType(BubbleType.NARRATIVE, false))
        assertEquals(BubbleType.DIALOGUE, BubbleOverlayRenderer.resolveStyleType(BubbleType.OUT, false))
    }
}
