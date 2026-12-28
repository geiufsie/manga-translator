package com.mangatranslator.translate

import android.content.SharedPreferences
import com.mangatranslator.bubble.BubbleType
import com.mangatranslator.util.UiStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InnerThoughtPronounsTest {

    private fun createMockSharedPreferences(initial: Map<String, Any?> = emptyMap()): SharedPreferences {
        val map = initial.toMutableMap()
        return object : SharedPreferences {
            override fun getAll(): MutableMap<String, *> = map
            override fun getString(key: String?, defValue: String?): String? = (map[key] as? String) ?: defValue
            override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
                (map[key] as? Set<*>)?.filterIsInstance<String>()?.toMutableSet() ?: defValues
            override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue
            override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue
            override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue
            override fun getBoolean(key: String?, defValue: Boolean): Boolean = (map[key] as? Boolean) ?: defValue
            override fun contains(key: String?): Boolean = map.containsKey(key)
            override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
                val temp = mutableMapOf<String, Any?>()
                val toRemove = mutableSetOf<String>()
                var clear = false
                override fun putString(key: String?, value: String?): SharedPreferences.Editor { if (key != null) temp[key] = value; return this }
                override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor { if (key != null) temp[key] = values; return this }
                override fun putInt(key: String?, value: Int): SharedPreferences.Editor { if (key != null) temp[key] = value; return this }
                override fun putLong(key: String?, value: Long): SharedPreferences.Editor { if (key != null) temp[key] = value; return this }
                override fun putFloat(key: String?, value: Float): SharedPreferences.Editor { if (key != null) temp[key] = value; return this }
                override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor { if (key != null) temp[key] = value; return this }
                override fun remove(key: String?): SharedPreferences.Editor { if (key != null) toRemove.add(key); return this }
                override fun clear(): SharedPreferences.Editor { clear = true; return this }
                override fun commit(): Boolean { apply(); return true }
                override fun apply() {
                    if (clear) map.clear()
                    for (r in toRemove) map.remove(r)
                    map.putAll(temp)
                }
            }
            override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
            override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        }
    }

    @Test
    fun testBuildDialogueTag_Default() {
        val expected = "[THOẠI]"
        assertEquals(expected, TranslationPrompts.buildDialogueTag(null))
        assertEquals(expected, TranslationPrompts.buildDialogueTag(""))
        assertEquals(expected, TranslationPrompts.buildDialogueTag("   "))
        assertEquals(expected, TranslationPrompts.buildDialogueTag("[THOẠI]"))
        assertEquals(expected, TranslationPrompts.buildDialogueTag("THOẠI"))
        assertEquals(expected, TranslationPrompts.buildDialogueTag("**[THOẠI]**"))
        assertEquals(expected, TranslationPrompts.buildDialogueTag("[THOẠI]:"))
        assertEquals(expected, TranslationPrompts.buildDialogueTag("[THOẠI | XƯNG HÔ:]"))
        assertEquals(expected, TranslationPrompts.buildDialogueTag("【THOẠI】"))
    }

    @Test
    fun testBuildDialogueTag_Custom() {
        assertEquals("[THOẠI | XƯNG HÔ: cậu - tớ]", TranslationPrompts.buildDialogueTag("cậu - tớ"))
        assertEquals("[THOẠI | XƯNG HÔ: cậu-tớ]", TranslationPrompts.buildDialogueTag("cậu-tớ"))
        assertEquals("[THOẠI | XƯNG HÔ: Tôi - Cô]", TranslationPrompts.buildDialogueTag("Tôi - Cô"))
        assertEquals("[THOẠI | XƯNG HÔ: anh - em]", TranslationPrompts.buildDialogueTag("anh - em"))
        assertEquals("[THOẠI | XƯNG HÔ: chị - em]", TranslationPrompts.buildDialogueTag("chị - em"))
        assertEquals("[THOẠI | XƯNG HÔ: mày - tao]", TranslationPrompts.buildDialogueTag("mày - tao"))

        // With prefix
        assertEquals("[THOẠI | XƯNG HÔ: cậu - tớ]", TranslationPrompts.buildDialogueTag("XƯNG HÔ: cậu - tớ"))
        assertEquals("[THOẠI | XƯNG HÔ: cậu - tớ]", TranslationPrompts.buildDialogueTag("THOẠI | XƯNG HÔ: cậu - tớ"))
        assertEquals("[THOẠI | XƯNG HÔ: cậu - tớ]", TranslationPrompts.buildDialogueTag("THOẠI: cậu - tớ"))
        assertEquals("[THOẠI | XƯNG HÔ: cậu - tớ]", TranslationPrompts.buildDialogueTag("THOẠI - cậu - tớ"))

        // Wrapped in brackets & unicode
        assertEquals("[THOẠI | XƯNG HÔ: cậu - tớ]", TranslationPrompts.buildDialogueTag("[cậu - tớ]"))
        assertEquals("[THOẠI | XƯNG HÔ: cậu - tớ]", TranslationPrompts.buildDialogueTag("【cậu - tớ】"))
        assertEquals("[THOẠI | XƯNG HÔ: cậu - tớ]", TranslationPrompts.buildDialogueTag("［cậu - tớ］"))
        assertEquals("[THOẠI | XƯNG HÔ: cậu - tớ]", TranslationPrompts.buildDialogueTag("(cậu - tớ)"))
        assertEquals("[THOẠI | XƯNG HÔ: cậu - tớ]", TranslationPrompts.buildDialogueTag("（cậu - tớ）"))
        assertEquals("[THOẠI | XƯNG HÔ: cậu - tớ]", TranslationPrompts.buildDialogueTag("[THOẠI | XƯNG HÔ: cậu - tớ]"))
        assertEquals("[THOẠI | XƯNG HÔ: cậu - tớ]", TranslationPrompts.buildDialogueTag("【THOẠI | XƯNG HÔ: cậu - tớ】"))

        // Trailing punctuation / colon (previously caused nested tags)
        assertEquals("[THOẠI | XƯNG HÔ: cậu - tớ]", TranslationPrompts.buildDialogueTag("[cậu - tớ]:"))
        assertEquals("[THOẠI | XƯNG HÔ: cậu - tớ]", TranslationPrompts.buildDialogueTag("[THOẠI | XƯNG HÔ: cậu - tớ]:"))
        assertEquals("[THOẠI | XƯNG HÔ: cậu - tớ]", TranslationPrompts.buildDialogueTag("[THOẠI | XƯNG HÔ: cậu - tớ] -"))
        assertEquals("[THOẠI | XƯNG HÔ: cậu - tớ]", TranslationPrompts.buildDialogueTag("**[THOẠI | XƯNG HÔ: cậu - tớ]**:"))
        assertEquals("[THOẠI | XƯNG HÔ: cậu - tớ]", TranslationPrompts.buildDialogueTag("**cậu - tớ**"))

        // Structured JSON
        val jsonRel = """{"relations":[{"selfPronoun":"cậu","callPronoun":"tớ"}]}"""
        assertEquals("[THOẠI | XƯNG HÔ: cậu - tớ]", TranslationPrompts.buildDialogueTag(jsonRel))

        val multiJsonRel = """{"relations":[{"selfPronoun":"anh","callPronoun":"em"},{"selfPronoun":"chị","callPronoun":"em"}]}"""
        assertEquals("[THOẠI | XƯNG HÔ: anh - em / chị - em]", TranslationPrompts.buildDialogueTag(multiJsonRel))

        // Multi-line instruction with extracted pronouns (Vietnamese UI)
        val multiLineRel = "Nhân vật:\n  • A — NAM\n  • B — NỮ\nCách xưng hô:\n  • A là bạn của B: xưng \"cậu\", gọi B là \"tớ\""
        assertEquals("[THOẠI | XƯNG HÔ: cậu - tớ]", TranslationPrompts.buildDialogueTag(multiLineRel))

        // Multi-line instruction with extracted pronouns (English UI)
        val englishMultiLineRel = "Characters:\n  • A — MALE\n  • B — FEMALE\nPronouns/address:\n  • A is friend of B: self-address \"cậu\", calls B \"tớ\""
        assertEquals("[THOẠI | XƯNG HÔ: cậu - tớ]", TranslationPrompts.buildDialogueTag(englishMultiLineRel))

        // Output from buildRelationshipInstruction with pronoun extraction and deduplication
        val buildRelInstrOutput = "⚠️ QUAN HỆ NHÂN VẬT: dì-cháu\nXưng hô BẮT BUỘC:\n  • Vai [dì]: tự xưng \"dì\", gọi đối phương \"cháu\"\n  • Vai [cháu]: tự xưng \"cháu\", gọi đối phương \"dì\""
        assertEquals("[THOẠI | XƯNG HÔ: dì - cháu]", TranslationPrompts.buildDialogueTag(buildRelInstrOutput))

        // Multi-line without pronouns falls back to default [THOẠI]
        val noPronounMultiLine = "Nhân vật:\n  • A — NAM\n  • B — NỮ"
        assertEquals("[THOẠI]", TranslationPrompts.buildDialogueTag(noPronounMultiLine))
    }

    @Test
    fun testBuildInnerThoughtTag_Default() {
        val expected = "[NỘI TÂM | XƯNG HÔ: tôi-bà ấy/tôi-thằng bé/mình-hắn]"
        assertEquals(expected, TranslationPrompts.buildInnerThoughtTag(null))
        assertEquals(expected, TranslationPrompts.buildInnerThoughtTag(""))
        assertEquals(expected, TranslationPrompts.buildInnerThoughtTag("   "))
    }

    @Test
    fun testBuildInnerThoughtTag_Custom() {
        val custom1 = "tôi-bà ấy / tôi-thằng bé"
        assertEquals("[NỘI TÂM | XƯNG HÔ: tôi-bà ấy / tôi-thằng bé]", TranslationPrompts.buildInnerThoughtTag(custom1))

        val custom2 = "mình - cô ấy / mình - cậu ta"
        assertEquals("[NỘI TÂM | XƯNG HÔ: mình - cô ấy / mình - cậu ta]", TranslationPrompts.buildInnerThoughtTag(custom2))

        val withPrefix = "XƯNG HÔ: tôi-bà ấy / tôi-thằng bé"
        assertEquals("[NỘI TÂM | XƯNG HÔ: tôi-bà ấy / tôi-thằng bé]", TranslationPrompts.buildInnerThoughtTag(withPrefix))

        val fullTag = "[NỘI TÂM | XƯNG HÔ: tôi-bà ấy/tôi/thằng bé]"
        assertEquals(fullTag, TranslationPrompts.buildInnerThoughtTag(fullTag))

        // Outer brackets around pronouns
        val bracketWrapped = "[tôi - bà ấy / tôi - thằng bé]"
        assertEquals("[NỘI TÂM | XƯNG HÔ: tôi - bà ấy / tôi - thằng bé]", TranslationPrompts.buildInnerThoughtTag(bracketWrapped))

        // Fullwidth unicode brackets around pronouns
        val unicodeBracketed = "【tôi - bà ấy / tôi - thằng bé】"
        assertEquals("[NỘI TÂM | XƯNG HÔ: tôi - bà ấy / tôi - thằng bé]", TranslationPrompts.buildInnerThoughtTag(unicodeBracketed))

        // Prefix without outer brackets
        val prefixOnly = "NỘI TÂM | XƯNG HÔ: tôi-bà ấy / tôi-thằng bé"
        assertEquals("[NỘI TÂM | XƯNG HÔ: tôi-bà ấy / tôi-thằng bé]", TranslationPrompts.buildInnerThoughtTag(prefixOnly))

        val colonPrefix = "NỘI TÂM: tôi-bà ấy / tôi-thằng bé"
        assertEquals("[NỘI TÂM | XƯNG HÔ: tôi-bà ấy / tôi-thằng bé]", TranslationPrompts.buildInnerThoughtTag(colonPrefix))

        // Empty tag falling back to default
        val defaultExpected = "[NỘI TÂM | XƯNG HÔ: tôi-bà ấy/tôi-thằng bé/mình-hắn]"
        assertEquals(defaultExpected, TranslationPrompts.buildInnerThoughtTag("[NỘI TÂM]"))
        assertEquals(defaultExpected, TranslationPrompts.buildInnerThoughtTag("NỘI TÂM"))
    }

    @Test
    fun testStripBubbleTags() {
        // Tag with pronouns
        assertEquals(
            "Người phụ nữ này thật đẹp.",
            TranslationPrompts.stripBubbleTags("[NỘI TÂM | XƯNG HÔ: tôi-bà ấy / tôi-thằng bé] Người phụ nữ này thật đẹp.")
        )
        // Tag with colon after closing bracket
        assertEquals(
            "Thằng bé đang làm gì?",
            TranslationPrompts.stripBubbleTags("[NỘI TÂM | XƯNG HÔ: tôi-bà ấy/tôi/thằng bé]: Thằng bé đang làm gì?")
        )
        // Tag with dash after closing bracket
        assertEquals(
            "Thằng bé đang làm gì?",
            TranslationPrompts.stripBubbleTags("[NỘI TÂM | XƯNG HÔ: tôi-bà ấy/tôi/thằng bé] - Thằng bé đang làm gì?")
        )
        // Markdown bold wrapping bracketed tag
        assertEquals(
            "Bà ấy nhìn tôi.",
            TranslationPrompts.stripBubbleTags("**[NỘI TÂM | XƯNG HÔ: tôi-bà ấy]**: Bà ấy nhìn tôi.")
        )
        assertEquals(
            "Chào anh.",
            TranslationPrompts.stripBubbleTags("**[THOẠI]**: Chào anh.")
        )
        assertEquals(
            "Chào anh.",
            TranslationPrompts.stripBubbleTags("*[THOẠI]* Chào anh.")
        )
        // Fullwidth Asian unicode brackets
        assertEquals(
            "Bà ấy nhìn tôi.",
            TranslationPrompts.stripBubbleTags("【NỘI TÂM | XƯNG HÔ: tôi-bà ấy】: Bà ấy nhìn tôi.")
        )
        assertEquals(
            "Chào em.",
            TranslationPrompts.stripBubbleTags("［THOẠI］ Chào em.")
        )
        // Standard NỘI TÂM tag
        assertEquals(
            "Mình không thể dừng lại.",
            TranslationPrompts.stripBubbleTags("[NỘI TÂM] Mình không thể dừng lại.")
        )
        // Standard THOẠI tag
        assertEquals(
            "Em yêu anh.",
            TranslationPrompts.stripBubbleTags("[THOẠI] Em yêu anh.")
        )
        assertEquals(
            "Anh yêu em.",
            TranslationPrompts.stripBubbleTags("[THOẠI]: Anh yêu em.")
        )
        // Standard NGOÀI tag
        assertEquals(
            "Tiếng chuông reo.",
            TranslationPrompts.stripBubbleTags("[NGOÀI] Tiếng chuông reo.")
        )
        assertEquals(
            "Tiếng bước chân dồn dập.",
            TranslationPrompts.stripBubbleTags("[NGOÀI]: Tiếng bước chân dồn dập.")
        )
        // Unbracketed forms leaked by LLM with colon
        assertEquals(
            "Bà ấy nhìn tôi.",
            TranslationPrompts.stripBubbleTags("NỘI TÂM | XƯNG HÔ: tôi-bà ấy: Bà ấy nhìn tôi.")
        )
        // Unbracketed forms leaked by LLM with dash
        assertEquals(
            "Bà ấy nhìn tôi.",
            TranslationPrompts.stripBubbleTags("NỘI TÂM | XƯNG HÔ: tôi-bà ấy - Bà ấy nhìn tôi.")
        )
        assertEquals(
            "Xin chào.",
            TranslationPrompts.stripBubbleTags("THOẠI: Xin chào.")
        )
        assertEquals(
            "Rầm!",
            TranslationPrompts.stripBubbleTags("NGOÀI: Rầm!")
        )
        // [THOẠI | XƯNG HÔ: ...] tag stripping
        assertEquals(
            "Cậu đang làm gì thế?",
            TranslationPrompts.stripBubbleTags("[THOẠI | XƯNG HÔ: cậu - tớ] Cậu đang làm gì thế?")
        )
        assertEquals(
            "Cậu đang làm gì thế?",
            TranslationPrompts.stripBubbleTags("[THOẠI | XƯNG HÔ: cậu - tớ]: Cậu đang làm gì thế?")
        )
        assertEquals(
            "Cậu đang làm gì thế?",
            TranslationPrompts.stripBubbleTags("[THOẠI | XƯNG HÔ: cậu - tớ] - Cậu đang làm gì thế?")
        )
        assertEquals(
            "Cậu đang làm gì thế?",
            TranslationPrompts.stripBubbleTags("**[THOẠI | XƯNG HÔ: cậu - tớ]**: Cậu đang làm gì thế?")
        )
        assertEquals(
            "Cậu đang làm gì thế?",
            TranslationPrompts.stripBubbleTags("*[THOẠI | XƯNG HÔ: cậu - tớ]* Cậu đang làm gì thế?")
        )
        assertEquals(
            "Cậu đang làm gì thế?",
            TranslationPrompts.stripBubbleTags("【THOẠI | XƯNG HÔ: cậu - tớ】: Cậu đang làm gì thế?")
        )
        assertEquals(
            "Cậu đang làm gì thế?",
            TranslationPrompts.stripBubbleTags("［THOẠI | XƯNG HÔ: cậu - tớ］ Cậu đang làm gì thế?")
        )
        assertEquals(
            "Cậu đang làm gì thế?",
            TranslationPrompts.stripBubbleTags("(THOẠI | XƯNG HÔ: cậu - tớ): Cậu đang làm gì thế?")
        )
        assertEquals(
            "Cậu đang làm gì thế?",
            TranslationPrompts.stripBubbleTags("THOẠI | XƯNG HÔ: cậu - tớ: Cậu đang làm gì thế?")
        )
        assertEquals(
            "Cậu đang làm gì thế?",
            TranslationPrompts.stripBubbleTags("THOẠI | XƯNG HÔ: cậu - tớ - Cậu đang làm gì thế?")
        )
        // Dialogue containing hyphens must NOT have dialogue truncated
        assertEquals(
            "Cậu có biết không - tớ thích cậu lâu rồi!",
            TranslationPrompts.stripBubbleTags("THOẠI | XƯNG HÔ: cậu - tớ - Cậu có biết không - tớ thích cậu lâu rồi!")
        )
        // Additional unbracketed separators and prefixes
        assertEquals(
            "Cậu đang làm gì thế?",
            TranslationPrompts.stripBubbleTags("THOẠI: XƯNG HÔ: cậu - tớ: Cậu đang làm gì thế?")
        )
        assertEquals(
            "Cậu đang làm gì thế?",
            TranslationPrompts.stripBubbleTags("THOẠI - XƯNG HÔ: cậu - tớ: Cậu đang làm gì thế?")
        )
        assertEquals(
            "Cậu đang làm gì thế?",
            TranslationPrompts.stripBubbleTags("XƯNG HÔ: cậu - tớ: Cậu đang làm gì thế?")
        )
        assertEquals(
            "Cậu đang làm gì thế?",
            TranslationPrompts.stripBubbleTags("**THOẠI | XƯNG HÔ: cậu - tớ**: Cậu đang làm gì thế?")
        )
        assertEquals(
            "Chào bạn.",
            TranslationPrompts.stripBubbleTags("THOẠI - Chào bạn.")
        )
        // Bracket variants: colons, hyphens, slashes inside brackets
        assertEquals(
            "Cậu đang làm gì thế?",
            TranslationPrompts.stripBubbleTags("[THOẠI: cậu - tớ]: Cậu đang làm gì thế?")
        )
        assertEquals(
            "Cậu đang làm gì thế?",
            TranslationPrompts.stripBubbleTags("[THOẠI - cậu - tớ]: Cậu đang làm gì thế?")
        )
        assertEquals(
            "Cậu đang làm gì thế?",
            TranslationPrompts.stripBubbleTags("[THOẠI / XƯNG HÔ: cậu - tớ]: Cậu đang làm gì thế?")
        )
        assertEquals(
            "Bà ấy nhìn tôi.",
            TranslationPrompts.stripBubbleTags("[NỘI TÂM: tôi-bà ấy]: Bà ấy nhìn tôi.")
        )
        assertEquals(
            "Cậu đang làm gì thế?",
            TranslationPrompts.stripBubbleTags("（THOẠI | XƯNG HÔ: cậu - tớ）: Cậu đang làm gì thế?")
        )
        assertEquals(
            "Cậu đang làm gì thế?",
            TranslationPrompts.stripBubbleTags("***[THOẠI | XƯNG HÔ: cậu - tớ]***: Cậu đang làm gì thế?")
        )
        assertEquals(
            "Cậu đang làm gì thế?",
            TranslationPrompts.stripBubbleTags("**[THOẠI | XƯNG HÔ: cậu - tớ]:** Cậu đang làm gì thế?")
        )
        // Multiple chained tags
        assertEquals(
            "Cậu đang làm gì thế?",
            TranslationPrompts.stripBubbleTags("[THOẠI | XƯNG HÔ: cậu - tớ] THOẠI: Cậu đang làm gì thế?")
        )
        // Text without tags
        assertEquals(
            "Không có nhãn nào cả.",
            TranslationPrompts.stripBubbleTags("Không có nhãn nào cả.")
        )
    }

    @Test
    fun testParseNumberedLines_StripsTags() {
        val llmOutput = """
            1. [NỘI TÂM | XƯNG HÔ: tôi-bà ấy/tôi-thằng bé] Bà ấy quyến rũ quá.
            2. [THOẠI | XƯNG HÔ: cậu - tớ]: Chào cậu.
            3. [NGOÀI] Tiếng gió thổi nhẹ.
        """.trimIndent()

        val parsed = TranslationPrompts.parseNumberedLines(llmOutput, 3)
        assertEquals(3, parsed.size)
        assertEquals("Bà ấy quyến rũ quá.", parsed[0])
        assertEquals("Chào cậu.", parsed[1])
        assertEquals("Tiếng gió thổi nhẹ.", parsed[2])
    }

    @Test
    fun testSystemPromptsContainInnerThoughtInstructions() {
        assertTrue(
            "SYSTEM_PROMPT must mention [NỘI TÂM | XƯNG HÔ: in Rule 0",
            TranslationPrompts.SYSTEM_PROMPT.contains("[NỘI TÂM | XƯNG HÔ:")
        )
        assertTrue(
            "SYSTEM_PROMPT must mention XƯNG HÔ NỘI TÂM in Rule 3",
            TranslationPrompts.SYSTEM_PROMPT.contains("XƯNG HÔ NỘI TÂM")
        )

        assertTrue(
            "SYSTEM_PROMPT_EN must mention [NỘI TÂM | XƯNG HÔ: in Rule 0",
            TranslationPrompts.SYSTEM_PROMPT_EN.contains("[NỘI TÂM | XƯNG HÔ:")
        )
        assertTrue(
            "SYSTEM_PROMPT_EN must mention XƯNG HÔ NỘI TÂM in Rule 3",
            TranslationPrompts.SYSTEM_PROMPT_EN.contains("XƯNG HÔ NỘI TÂM")
        )

        assertTrue(
            "SYSTEM_PROMPT_CN must mention [NỘI TÂM | XƯNG HÔ: in Rule 0",
            TranslationPrompts.SYSTEM_PROMPT_CN.contains("[NỘI TÂM | XƯNG HÔ:")
        )
        assertTrue(
            "SYSTEM_PROMPT_CN must mention XƯNG HÔ NỘI TÂM in Rule 3",
            TranslationPrompts.SYSTEM_PROMPT_CN.contains("XƯNG HÔ NỘI TÂM")
        )

        assertTrue(
            "SYSTEM_PROMPT_JP_EN must mention [NỘI TÂM] in Rule 0",
            TranslationPrompts.SYSTEM_PROMPT_JP_EN.contains("[NỘI TÂM]")
        )
        assertFalse(
            "SYSTEM_PROMPT_JP_EN must not mention Vietnamese XƯNG HÔ tags",
            TranslationPrompts.SYSTEM_PROMPT_JP_EN.contains("XƯNG HÔ:")
        )

        // Multi-pair separator / instructions
        assertTrue(
            "SYSTEM_PROMPT must explain choosing between pairs separated by /",
            TranslationPrompts.SYSTEM_PROMPT.contains("Nếu có nhiều cặp phân tách bởi dấu \"/\"")
        )
        assertTrue(
            "SYSTEM_PROMPT_EN must explain choosing between pairs separated by /",
            TranslationPrompts.SYSTEM_PROMPT_EN.contains("Nếu có nhiều cặp phân tách bởi dấu \"/\"")
        )
        assertTrue(
            "SYSTEM_PROMPT_CN must explain choosing between pairs separated by /",
            TranslationPrompts.SYSTEM_PROMPT_CN.contains("Nếu có nhiều cặp phân tách bởi dấu \"/\"")
        )
        assertTrue(
            "SYSTEM_PROMPT_CN Rule 0 must include older/younger distinctions",
            TranslationPrompts.SYSTEM_PROMPT_CN.contains("ông ấy/bà ấy/dì ấy")
        )
    }

    @Test
    fun testSystemPromptsContainDialogueInstructions() {
        assertTrue(
            "SYSTEM_PROMPT must mention [THOẠI | XƯNG HÔ: in Rule 0",
            TranslationPrompts.SYSTEM_PROMPT.contains("[THOẠI | XƯNG HÔ:")
        )
        assertTrue(
            "SYSTEM_PROMPT must mention XƯNG HÔ ĐỐI THOẠI in Rule 3",
            TranslationPrompts.SYSTEM_PROMPT.contains("XƯNG HÔ ĐỐI THOẠI")
        )

        assertTrue(
            "SYSTEM_PROMPT_EN must mention [THOẠI | XƯNG HÔ: in Rule 0",
            TranslationPrompts.SYSTEM_PROMPT_EN.contains("[THOẠI | XƯNG HÔ:")
        )
        assertTrue(
            "SYSTEM_PROMPT_EN must mention XƯNG HÔ ĐỐI THOẠI in Rule 3",
            TranslationPrompts.SYSTEM_PROMPT_EN.contains("XƯNG HÔ ĐỐI THOẠI")
        )

        assertTrue(
            "SYSTEM_PROMPT_CN must mention [THOẠI | XƯNG HÔ: in Rule 0",
            TranslationPrompts.SYSTEM_PROMPT_CN.contains("[THOẠI | XƯNG HÔ:")
        )
        assertTrue(
            "SYSTEM_PROMPT_CN must mention XƯNG HÔ ĐỐI THOẠI in Rule 3",
            TranslationPrompts.SYSTEM_PROMPT_CN.contains("XƯNG HÔ ĐỐI THOẠI")
        )

        assertTrue(
            "SYSTEM_PROMPT_JP_EN must mention [THOẠI] in Rule 0",
            TranslationPrompts.SYSTEM_PROMPT_JP_EN.contains("[THOẠI]")
        )
    }

    @Test
    fun testBuildRelationshipInstruction_ContainsInnerThoughtRule() {
        val simpleRel = TranslationPrompts.buildRelationshipInstruction("dì-cháu")
        assertTrue(simpleRel.contains("[NỘI TÂM | XƯNG HÔ: ...]"))

        val characterSheet = """
            Nhân vật:
              • A (Kenji) — NAM
              • B (Yuki) — NỮ
            Cách xưng hô:
              • A là anh của B: xưng "anh", gọi B là "em"
        """.trimIndent()
        val sheetRel = TranslationPrompts.buildRelationshipInstruction(characterSheet)
        assertTrue(sheetRel.contains("[NỘI TÂM | XƯNG HÔ: ...]"))
    }

    @Test
    fun testTranslationRouterInnerThoughtPronouns() {
        val prefs = createMockSharedPreferences(mapOf(
            "inner_thought_pronouns" to "tôi - bà ấy / tôi - thằng bé"
        ))
        // Verify default load from prefs
        val initialPronouns = prefs.getString("inner_thought_pronouns", "") ?: ""
        assertEquals("tôi - bà ấy / tôi - thằng bé", initialPronouns)

        val tag = TranslationPrompts.buildInnerThoughtTag(initialPronouns)
        assertEquals("[NỘI TÂM | XƯNG HÔ: tôi - bà ấy / tôi - thằng bé]", tag)
    }

    @Test
    fun testPreferenceClearingDoesNotResurrectOldJson() {
        // User had saved inner thoughts in json, but then cleared in prefs (empty string)
        val prefs = createMockSharedPreferences(mapOf(
            "character_relationship_structured" to """{"innerThoughts":"tôi-bà ấy","characters":[],"relations":[]}""",
            "inner_thought_pronouns" to ""
        ))
        var initInnerThoughts = if (prefs.contains("inner_thought_pronouns")) {
            prefs.getString("inner_thought_pronouns", "") ?: ""
        } else {
            ""
        }
        val structuredJson = prefs.getString("character_relationship_structured", "") ?: ""
        if (structuredJson.isNotBlank() && !prefs.contains("inner_thought_pronouns")) {
            val json = org.json.JSONObject(structuredJson)
            initInnerThoughts = json.optString("innerThoughts", "")
        }
        assertEquals("", initInnerThoughts)
    }

    @Test
    fun testPromptsDoNotContainBLOrDamMy() {
        val allPrompts = listOf(
            TranslationPrompts.SYSTEM_PROMPT,
            TranslationPrompts.SYSTEM_PROMPT_EN,
            TranslationPrompts.SYSTEM_PROMPT_CN,
            TranslationPrompts.SYSTEM_PROMPT_JP_EN,
            TranslationPrompts.SYSTEM_PROMPT_CN_EN
        )
        val forbiddenTerms = listOf("BL", "seme", "uke", "đam mỹ", "bách hợp", "yuri", "yaoi", "GL")
        for (prompt in allPrompts) {
            for (term in forbiddenTerms) {
                val hasMatch = if (term == "BL" || term == "GL") {
                    Regex("""\b$term\b""").containsMatchIn(prompt)
                } else {
                    prompt.contains(term, ignoreCase = true)
                }
                assertFalse("System prompt should not contain '$term'", hasMatch)
            }
        }
    }

    @Test
    fun testAllPresetRelationshipsHaveDefaultDialoguePronouns() {
        for ((label, data) in UiStrings.presets) {
            val (gA, gB, vals) = data
            assertEquals(3, vals.size)
            val rel = vals[0]
            val selfP = vals[1]
            val callP = vals[2]
            assertTrue("Preset '$label' must have non-blank rel", rel.isNotBlank())
            assertTrue("Preset '$label' must have non-blank selfP", selfP.isNotBlank())
            assertTrue("Preset '$label' must have non-blank callP", callP.isNotBlank())

            val defaultDialogue = TranslationPrompts.getDefaultDialoguePronouns(label)
            assertNotNull("Default dialogue pronouns must exist for preset '$label'", defaultDialogue)
            assertTrue("Default dialogue pronouns must be non-blank for preset '$label'", defaultDialogue!!.isNotBlank())
        }
    }

    @Test
    fun testAllPresetRelationshipsHaveDefaultInnerThoughtPronouns() {
        // Specific checks for required mappings
        assertEquals("tôi - bà ấy / tôi - thằng bé", TranslationPrompts.getDefaultInnerThoughtPronouns("mẹ-con"))
        assertEquals("tôi - bà ấy / tôi - thằng bé", TranslationPrompts.getDefaultInnerThoughtPronouns("dì-cháu"))
        assertEquals("tôi - bà ấy / tôi - thằng bé", TranslationPrompts.getDefaultInnerThoughtPronouns("cô-cháu"))
        assertEquals("tôi - bà ấy / tôi - thằng bé", TranslationPrompts.getDefaultInnerThoughtPronouns("bà-cháu"))
        assertEquals("tôi - bà ấy / tôi - thằng bé", TranslationPrompts.getDefaultInnerThoughtPronouns("cô-trò"))

        assertEquals("tôi - ông ấy / tôi - thằng bé", TranslationPrompts.getDefaultInnerThoughtPronouns("bố-con"))
        assertEquals("tôi - ông ấy / tôi - thằng bé", TranslationPrompts.getDefaultInnerThoughtPronouns("chú-cháu"))
        assertEquals("tôi - ông ấy / tôi - thằng bé", TranslationPrompts.getDefaultInnerThoughtPronouns("bác-cháu"))
        assertEquals("tôi - ông ấy / tôi - thằng bé", TranslationPrompts.getDefaultInnerThoughtPronouns("ông-cháu"))
        assertEquals("tôi - ông ấy / tôi - thằng bé", TranslationPrompts.getDefaultInnerThoughtPronouns("thầy-trò"))

        assertEquals("mình - cậu ấy / mình - cô ấy", TranslationPrompts.getDefaultInnerThoughtPronouns("bạn bè"))
        assertEquals("mình - cậu ấy / mình - cô ấy", TranslationPrompts.getDefaultInnerThoughtPronouns("bạn"))
        assertEquals("mình - cậu ấy / mình - cô ấy", TranslationPrompts.getDefaultInnerThoughtPronouns("friends"))

        assertEquals("mình - cô ấy / mình - anh ấy", TranslationPrompts.getDefaultInnerThoughtPronouns("vợ-chồng"))
        assertEquals("mình - cô ấy / mình - anh ấy", TranslationPrompts.getDefaultInnerThoughtPronouns("chồng-vợ"))
        assertEquals("mình - cô ấy / mình - anh ấy", TranslationPrompts.getDefaultInnerThoughtPronouns("người yêu"))
        assertEquals("mình - cô ấy / mình - anh ấy", TranslationPrompts.getDefaultInnerThoughtPronouns("người yêu (nam)"))
        assertEquals("mình - cô ấy / mình - anh ấy", TranslationPrompts.getDefaultInnerThoughtPronouns("người yêu (nữ)"))

        assertEquals("mình - hắn / tôi - ả", TranslationPrompts.getDefaultInnerThoughtPronouns("kẻ thù"))
        assertEquals("mình - hắn / tôi - ả", TranslationPrompts.getDefaultInnerThoughtPronouns("enemies"))

        assertEquals("tôi - cô ấy / tôi - anh ấy", TranslationPrompts.getDefaultInnerThoughtPronouns("người lạ"))
        assertEquals("tôi - cô ấy / tôi - anh ấy", TranslationPrompts.getDefaultInnerThoughtPronouns("stranger"))

        assertEquals("ta - ngươi / tôi - ngài", TranslationPrompts.getDefaultInnerThoughtPronouns("chủ-tớ"))
        assertEquals("ta - ngươi / tôi - ngài", TranslationPrompts.getDefaultInnerThoughtPronouns("master-servant"))

        assertEquals("mình - cô ấy / mình - anh ấy", TranslationPrompts.getDefaultInnerThoughtPronouns("anh-em"))
        assertEquals("mình - cô ấy / mình - anh ấy", TranslationPrompts.getDefaultInnerThoughtPronouns("chị-em"))

        // Check EVERY preset in UiStrings.presets has a default inner thought pronoun
        for ((label, _) in UiStrings.presets) {
            val inner = TranslationPrompts.getDefaultInnerThoughtPronouns(label)
            assertNotNull("Default inner thought pronoun must exist for preset '$label'", inner)
            assertTrue("Default inner thought pronoun must not be blank for preset '$label'", inner!!.isNotBlank())
        }
    }

    @Test
    fun testBuildDialogueTag_HandlesPresets() {
        assertEquals("[THOẠI | XƯNG HÔ: cậu - tớ]", TranslationPrompts.buildDialogueTag("bạn bè"))
        assertEquals("[THOẠI | XƯNG HÔ: mày - tao]", TranslationPrompts.buildDialogueTag("kẻ thù"))
        assertEquals("[THOẠI | XƯNG HÔ: tôi - bạn]", TranslationPrompts.buildDialogueTag("người lạ"))
        assertEquals("[THOẠI | XƯNG HÔ: ta - ngươi / tôi - ngài]", TranslationPrompts.buildDialogueTag("chủ-tớ"))
        assertEquals("[THOẠI | XƯNG HÔ: thầy - em]", TranslationPrompts.buildDialogueTag("thầy-trò"))
        assertEquals("[THOẠI | XƯNG HÔ: cô - em]", TranslationPrompts.buildDialogueTag("cô-trò"))
        assertEquals("[THOẠI | XƯNG HÔ: anh - em]", TranslationPrompts.buildDialogueTag("vợ-chồng"))
        assertEquals("[THOẠI | XƯNG HÔ: anh - em]", TranslationPrompts.buildDialogueTag("chồng-vợ"))
        assertEquals("[THOẠI | XƯNG HÔ: anh - em]", TranslationPrompts.buildDialogueTag("người yêu"))
        assertEquals("[THOẠI | XƯNG HÔ: mẹ - con]", TranslationPrompts.buildDialogueTag("mẹ-con"))
        assertEquals("[THOẠI | XƯNG HÔ: bố - con]", TranslationPrompts.buildDialogueTag("bố-con"))
        assertEquals("[THOẠI | XƯNG HÔ: bà - cháu]", TranslationPrompts.buildDialogueTag("bà-cháu"))
        assertEquals("[THOẠI | XƯNG HÔ: ông - cháu]", TranslationPrompts.buildDialogueTag("ông-cháu"))
        assertEquals("[THOẠI | XƯNG HÔ: dì - cháu]", TranslationPrompts.buildDialogueTag("dì-cháu"))
        assertEquals("[THOẠI | XƯNG HÔ: cô - cháu]", TranslationPrompts.buildDialogueTag("cô-cháu"))
        assertEquals("[THOẠI | XƯNG HÔ: chú - cháu]", TranslationPrompts.buildDialogueTag("chú-cháu"))
        assertEquals("[THOẠI | XƯNG HÔ: bác - cháu]", TranslationPrompts.buildDialogueTag("bác-cháu"))
        assertEquals("[THOẠI | XƯNG HÔ: anh - em]", TranslationPrompts.buildDialogueTag("anh-em"))
        assertEquals("[THOẠI | XƯNG HÔ: chị - em]", TranslationPrompts.buildDialogueTag("chị-em"))
    }

    @Test
    fun testBuildRelationshipInstruction_HandlesPresetsWithoutHyphen() {
        val friendsInstr = TranslationPrompts.buildRelationshipInstruction("bạn bè")
        assertTrue(friendsInstr.contains("⚠️ QUAN HỆ NHÂN VẬT: bạn bè"))
        assertFalse(friendsInstr.contains("CHARACTER SHEET"))
        assertTrue(friendsInstr.contains("cậu"))
        assertTrue(friendsInstr.contains("mình - cậu ấy / mình - cô ấy"))

        val enemyInstr = TranslationPrompts.buildRelationshipInstruction("kẻ thù")
        assertTrue(enemyInstr.contains("⚠️ QUAN HỆ NHÂN VẬT: kẻ thù"))
        assertFalse(enemyInstr.contains("CHARACTER SHEET"))
        assertTrue(enemyInstr.contains("mày"))
        assertTrue(enemyInstr.contains("mình - hắn / tôi - ả"))

        val strangerInstr = TranslationPrompts.buildRelationshipInstruction("người lạ")
        assertTrue(strangerInstr.contains("⚠️ QUAN HỆ NHÂN VẬT: người lạ"))
        assertFalse(strangerInstr.contains("CHARACTER SHEET"))
        assertTrue(strangerInstr.contains("tôi - cô ấy / tôi - anh ấy"))

        val voChongInstr = TranslationPrompts.buildRelationshipInstruction("vợ chồng")
        assertTrue(voChongInstr.contains("⚠️ QUAN HỆ NHÂN VẬT: vợ chồng"))
        assertFalse(voChongInstr.contains("cậu/mày/tao"))
        assertTrue(voChongInstr.contains("Vai [vợ]"))
        assertTrue(voChongInstr.contains("Vai [chồng]"))

        val thayTroInstr = TranslationPrompts.buildRelationshipInstruction("thầy trò")
        assertTrue(thayTroInstr.contains("⚠️ QUAN HỆ NHÂN VẬT: thầy trò"))
        assertFalse(thayTroInstr.contains("cậu/mày/tao"))
        assertTrue(thayTroInstr.contains("Vai [thầy]"))
        assertTrue(thayTroInstr.contains("Vai [trò]"))

        val chuToInstr = TranslationPrompts.buildRelationshipInstruction("chủ tớ")
        assertTrue(chuToInstr.contains("⚠️ QUAN HỆ NHÂN VẬT: chủ tớ"))
        assertTrue(chuToInstr.contains("Vai [chủ]"))
        assertTrue(chuToInstr.contains("Vai [tớ]"))

        val motherChildInstr = TranslationPrompts.buildRelationshipInstruction("mother-child")
        assertTrue(motherChildInstr.contains("⚠️ QUAN HỆ NHÂN VẬT: mother-child"))
        assertTrue(motherChildInstr.contains("Vai [mẹ]"))
        assertTrue(motherChildInstr.contains("Vai [con]"))

        val uncleAuntInstr = TranslationPrompts.buildRelationshipInstruction("uncle/aunt-nephew/niece")
        assertTrue(uncleAuntInstr.contains("Vai [bác]"))
        assertTrue(uncleAuntInstr.contains("Vai [cháu]"))
    }

    @Test
    fun testAllPresetRelationshipsInEnglishMode() {
        val origEnglish = UiStrings.isEnglish
        try {
            UiStrings.isEnglish = true
            for ((label, data) in UiStrings.presets) {
                val (gA, gB, vals) = data
                val rel = vals[0]
                val selfP = vals[1]
                val callP = vals[2]
                assertTrue("Preset '$label' must have non-blank rel", rel.isNotBlank())
                assertTrue("Preset '$label' must have non-blank selfP", selfP.isNotBlank())
                assertTrue("Preset '$label' must have non-blank callP", callP.isNotBlank())

                val defaultDialogue = TranslationPrompts.getDefaultDialoguePronouns(label)
                assertNotNull("Default dialogue pronouns must exist for English preset '$label'", defaultDialogue)
                assertTrue("Default dialogue pronouns must be non-blank for English preset '$label'", defaultDialogue!!.isNotBlank())

                val defaultInner = TranslationPrompts.getDefaultInnerThoughtPronouns(label)
                assertNotNull("Default inner thought pronoun must exist for English preset '$label'", defaultInner)
                assertTrue("Default inner thought pronoun must not be blank for English preset '$label'", defaultInner!!.isNotBlank())
            }

            assertEquals("tôi - bà ấy / tôi - thằng bé", TranslationPrompts.getDefaultInnerThoughtPronouns("teacher(f)-student"))
            assertEquals("tôi - ông ấy / tôi - thằng bé", TranslationPrompts.getDefaultInnerThoughtPronouns("teacher(m)-student"))
            assertEquals("tôi - ông ấy / tôi - thằng bé", TranslationPrompts.getDefaultInnerThoughtPronouns("uncle/aunt-nephew/niece"))
            assertEquals("bác - cháu", TranslationPrompts.getDefaultDialoguePronouns("uncle/aunt-nephew/niece"))
            assertEquals("cô - em", TranslationPrompts.getDefaultDialoguePronouns("teacher(f)-student"))
        } finally {
            UiStrings.isEnglish = origEnglish
        }
    }

    @Test
    fun testBuildDialogueTag_HandlesUnhyphenatedAndEnglishPresets() {
        assertEquals("[THOẠI | XƯNG HÔ: anh - em]", TranslationPrompts.buildDialogueTag("vợ chồng"))
        assertEquals("[THOẠI | XƯNG HÔ: thầy - em]", TranslationPrompts.buildDialogueTag("thầy trò"))
        assertEquals("[THOẠI | XƯNG HÔ: cô - em]", TranslationPrompts.buildDialogueTag("cô trò"))
        assertEquals("[THOẠI | XƯNG HÔ: ta - ngươi / tôi - ngài]", TranslationPrompts.buildDialogueTag("chủ tớ"))
        assertEquals("[THOẠI | XƯNG HÔ: mẹ - con]", TranslationPrompts.buildDialogueTag("mẹ con"))
        assertEquals("[THOẠI | XƯNG HÔ: bố - con]", TranslationPrompts.buildDialogueTag("bố con"))
        assertEquals("[THOẠI | XƯNG HÔ: bác - cháu]", TranslationPrompts.buildDialogueTag("bác cháu"))
        assertEquals("[THOẠI | XƯNG HÔ: bác - cháu]", TranslationPrompts.buildDialogueTag("uncle/aunt-nephew/niece"))
        assertEquals("[THOẠI | XƯNG HÔ: mẹ - con]", TranslationPrompts.buildDialogueTag("mother-child"))
        assertEquals("[THOẠI | XƯNG HÔ: cô - em]", TranslationPrompts.buildDialogueTag("teacher(f)-student"))
    }

    @Test
    fun testBuildInnerThoughtTag_WithFallbackRelationship() {
        assertEquals("[NỘI TÂM | XƯNG HÔ: tôi - bà ấy / tôi - thằng bé]", TranslationPrompts.buildInnerThoughtTag(null, "mẹ-con"))
        assertEquals("[NỘI TÂM | XƯNG HÔ: tôi - ông ấy / tôi - thằng bé]", TranslationPrompts.buildInnerThoughtTag("", "bố-con"))
        assertEquals("[NỘI TÂM | XƯNG HÔ: mình - cô ấy / mình - anh ấy]", TranslationPrompts.buildInnerThoughtTag("   ", "vợ-chồng"))
        assertEquals("[NỘI TÂM | XƯNG HÔ: ta - ngươi / tôi - ngài]", TranslationPrompts.buildInnerThoughtTag("", "chủ-tớ"))
        assertEquals("[NỘI TÂM | XƯNG HÔ: mình - cậu ấy / mình - cô ấy]", TranslationPrompts.buildInnerThoughtTag("", "bạn bè"))
        assertEquals("[NỘI TÂM | XƯNG HÔ: mình - hắn / tôi - ả]", TranslationPrompts.buildInnerThoughtTag("", "kẻ thù"))
        assertEquals("[NỘI TÂM | XƯNG HÔ: tôi - cô ấy / tôi - anh ấy]", TranslationPrompts.buildInnerThoughtTag("", "người lạ"))
        // Custom inner thought is preserved over fallback relationship
        assertEquals("[NỘI TÂM | XƯNG HÔ: mình - hắn]", TranslationPrompts.buildInnerThoughtTag("mình - hắn", "mẹ-con"))
    }

    @Test
    fun testIsInnerMonologue_TenLineExample() {
        // Line 1: [NỘI TÂM]
        assertTrue(TranslationPrompts.isInnerMonologue("なんてことだ…あいつが来るなんて…"))
        // Line 2: [THOẠI]
        assertFalse(TranslationPrompts.isInnerMonologue("ねえ、待ってよ！"))
        // Line 3: [NỘI TÂM]
        assertTrue(TranslationPrompts.isInnerMonologue("ここで逃げたら終わりだ…"))
        // Line 4: [THOẠI]
        assertFalse(TranslationPrompts.isInnerMonologue("どこ行くの？"))
        // Line 5: [THOẠI]
        assertFalse(TranslationPrompts.isInnerMonologue("一緒に行こうよ。"))
        // Line 6: [NỘI TÂM]
        assertTrue(TranslationPrompts.isInnerMonologue("息が苦しい…"))
        // Line 7: [THOẠI]
        assertFalse(TranslationPrompts.isInnerMonologue("返事してよ！"))
        // Line 8: [NỘI TÂM]
        assertTrue(TranslationPrompts.isInnerMonologue("落ち着け、冷静になるんだ…"))
        // Line 9: [THOẠI]
        assertFalse(TranslationPrompts.isInnerMonologue("もう逃がさないから。"))
        // Line 10: [NỘI TÂM]
        assertTrue(TranslationPrompts.isInnerMonologue("どうすればいいんだ…"))
    }

    @Test
    fun testDefaultInputLineTagging_TenLineExample() {
        val rawLines = listOf(
            "なんてことだ…あいつが来るなんて…",
            "ねえ、待ってよ！",
            "ここで逃げたら終わりだ…",
            "どこ行くの？",
            "一緒に行こうよ。",
            "息が苦しい…",
            "返事してよ！",
            "落ち着け、冷静になるんだ…",
            "もう逃がさないから。",
            "どうすればいいんだ…"
        )

        val expectedTaggedLines = listOf(
            "[NỘI TÂM] なんてことだ…あいつが来るなんて…",
            "[THOẠI] ねえ、待ってよ！",
            "[NỘI TÂM] ここで逃げたら終わりだ…",
            "[THOẠI] どこ行くの？",
            "[THOẠI] 一緒に行こうよ。",
            "[NỘI TÂM] 息が苦しい…",
            "[THOẠI] 返事してよ！",
            "[NỘI TÂM] 落ち着け、冷静になるんだ…",
            "[THOẠI] もう逃がさないから。",
            "[NỘI TÂM] どうすればいいんだ…"
        )

        rawLines.forEachIndexed { index, line ->
            val tagged = TranslationPrompts.tagInputLine(line, relationship = null, innerPronouns = null)
            assertEquals("Line ${index + 1} mismatch", expectedTaggedLines[index], tagged)
        }
    }

    @Test
    fun testFormatNumberedLines_TenLineExample() {
        val rawLines = listOf(
            "なんてことだ…あいつが来るなんて…",
            "ねえ、待ってよ！",
            "ここで逃げたら終わりだ…",
            "どこ行くの？",
            "一緒に行こうよ。",
            "息が苦しい…",
            "返事してよ！",
            "落ち着け、冷静になるんだ…",
            "もう逃がさないから。",
            "どうすればいいんだ…"
        )

        val formatted = TranslationPrompts.formatNumberedLines(rawLines)
        val expected = """
            1. [NỘI TÂM] なんてことだ…あいつが来るなんて…
            2. [THOẠI] ねえ、待ってよ！
            3. [NỘI TÂM] ここで逃げたら終わりだ…
            4. [THOẠI] どこ行くの？
            5. [THOẠI] 一緒に行こうよ。
            6. [NỘI TÂM] 息が苦しい…
            7. [THOẠI] 返事してよ！
            8. [NỘI TÂM] 落ち着け、冷静になるんだ…
            9. [THOẠI] もう逃がさないから。
            10. [NỘI TÂM] どうすればいいんだ…
        """.trimIndent()

        assertEquals(expected, formatted)
    }

    @Test
    fun testStripBubbleTags_TenLineExample() {
        val translationsWithTags = listOf(
            "[NỘI TÂM] Chuyện quái gì thế này... Tên đó lại đến ư..." to "Chuyện quái gì thế này... Tên đó lại đến ư...",
            "[THOẠI] Này, đợi đã!" to "Này, đợi đã!",
            "[NỘI TÂM] Chạy bây giờ là xong đời..." to "Chạy bây giờ là xong đời...",
            "[THOẠI] Đi đâu thế?" to "Đi đâu thế?",
            "[THOẠI] Cùng đi nào." to "Cùng đi nào.",
            "[NỘI TÂM] Khó thở quá..." to "Khó thở quá...",
            "[THOẠI] Trả lời đi chứ!" to "Trả lời đi chứ!",
            "[NỘI TÂM] Bình tĩnh lại, phải giữ bình tĩnh..." to "Bình tĩnh lại, phải giữ bình tĩnh...",
            "[THOẠI] Không để chạy thoát nữa đâu." to "Không để chạy thoát nữa đâu.",
            "[NỘI TÂM] Giờ phải làm sao đây..." to "Giờ phải làm sao đây..."
        )

        for ((input, expected) in translationsWithTags) {
            assertEquals(expected, TranslationPrompts.stripBubbleTags(input))
        }

        // Test variations: with colons, markdown, brackets
        assertEquals("Chuyện quái gì thế này...", TranslationPrompts.stripBubbleTags("[NỘI TÂM]: Chuyện quái gì thế này..."))
        assertEquals("Này, đợi đã!", TranslationPrompts.stripBubbleTags("[THOẠI]: Này, đợi đã!"))
        assertEquals("Khó thở quá...", TranslationPrompts.stripBubbleTags("**[NỘI TÂM]**: Khó thở quá..."))
        assertEquals("Bình tĩnh lại...", TranslationPrompts.stripBubbleTags("[NOI TAM] Bình tĩnh lại..."))
        assertEquals("Cùng đi nào.", TranslationPrompts.stripBubbleTags("[THOAI] Cùng đi nào."))
        assertEquals("Giờ phải làm sao...", TranslationPrompts.stripBubbleTags("NỘI TÂM: Giờ phải làm sao..."))
        assertEquals("Đi đâu thế?", TranslationPrompts.stripBubbleTags("THOẠI: Đi đâu thế?"))
    }

    @Test
    fun testNoRelationshipInstructionContent() {
        val instr = TranslationPrompts.NO_RELATIONSHIP_INSTRUCTION
        assertTrue("NO_RELATIONSHIP_INSTRUCTION must mention [NỘI TÂM]", instr.contains("[NỘI TÂM]"))
        assertTrue("NO_RELATIONSHIP_INSTRUCTION must mention [THOẠI]", instr.contains("[THOẠI]"))
        assertTrue("NO_RELATIONSHIP_INSTRUCTION must forbid 'anh - em' for thoughts", instr.contains("TUYỆT ĐỐI KHÔNG dùng đại từ đối thoại \"anh - em\""))
        assertTrue("NO_RELATIONSHIP_INSTRUCTION must specify internal monologue pronouns", instr.contains("mình / tôi / ..."))

        // Prompts must include inner monologue rules when no relationship is set
        assertTrue("SYSTEM_PROMPT Rule 0 must instruct self-directed inner monologue", TranslationPrompts.SYSTEM_PROMPT.contains("độc thoại nội tâm tự sự"))
        assertTrue("SYSTEM_PROMPT Rule 0 must forbid 'anh - em' in inner thoughts", TranslationPrompts.SYSTEM_PROMPT.contains("TUYỆT ĐỐI KHÔNG dùng cách xưng hô đối thoại \"anh - em\" cho suy nghĩ nội tâm"))
        assertTrue("SYSTEM_PROMPT Rule 0 must instruct natural dialogue without forcing anh-em", TranslationPrompts.SYSTEM_PROMPT.contains("TUYỆT ĐỐI KHÔNG máy móc ép \"anh - em\" lên mọi bóng thoại"))

        assertTrue("SYSTEM_PROMPT_EN Rule 0 must instruct self-directed inner monologue", TranslationPrompts.SYSTEM_PROMPT_EN.contains("độc thoại nội tâm tự sự"))
        assertTrue("SYSTEM_PROMPT_CN Rule 0 must instruct self-directed inner monologue", TranslationPrompts.SYSTEM_PROMPT_CN.contains("độc thoại nội tâm tự sự"))
    }

    @Test
    fun testIsThoughtBubble_WithBubbleType() {
        assertTrue(TranslationPrompts.isThoughtBubble(BubbleType.NARRATIVE, "Bất kỳ câu nào"))
        assertTrue(TranslationPrompts.isThoughtBubble(BubbleType.DIALOGUE, "息が苦しい…"))
        assertFalse(TranslationPrompts.isThoughtBubble(BubbleType.DIALOGUE, "ねえ、待ってよ！"))
        assertFalse(TranslationPrompts.isThoughtBubble(BubbleType.OUT, "ねえ、待ってよ！"))
    }

    @Test
    fun testTagInputLine_AlreadyTagged_NotDuplicated() {
        val line1 = "[THOẠI] ねえ、待ってよ！"
        assertEquals(line1, TranslationPrompts.tagInputLine(line1))

        val line2 = "[NỘI TÂM] 息が苦しい…"
        assertEquals(line2, TranslationPrompts.tagInputLine(line2))

        val line3 = "[NGOÀI] Tiếng bước chân"
        assertEquals(line3, TranslationPrompts.tagInputLine(line3))

        val line4 = "[THOẠI | XƯNG HÔ: cậu - tớ] Cậu khỏe không?"
        assertEquals(line4, TranslationPrompts.tagInputLine(line4))

        val line5 = "1. [NỘI TÂM] なんてことだ…あいつが来るなんて…"
        assertEquals(line5, TranslationPrompts.tagInputLine(line5))

        val line6 = "**1.** [THOẠI] ねえ、待ってよ！"
        assertEquals(line6, TranslationPrompts.tagInputLine(line6))
    }

    @Test
    fun testStripBubbleTags_UnbracketedVariationsWithoutColon() {
        // Unbracketed without colon/dash: should be stripped cleanly
        assertEquals("Chuyện quái gì thế này...", TranslationPrompts.stripBubbleTags("NỘI TÂM Chuyện quái gì thế này..."))
        assertEquals("Này đợi đã!", TranslationPrompts.stripBubbleTags("THOẠI Này đợi đã!"))
        assertEquals("Chuyện quái gì thế này...", TranslationPrompts.stripBubbleTags("NOI TAM Chuyện quái gì thế này..."))
        assertEquals("Này đợi đã!", TranslationPrompts.stripBubbleTags("THOAI Này đợi đã!"))

        // Unbracketed with period
        assertEquals("Chuyện quái gì thế này...", TranslationPrompts.stripBubbleTags("NỘI TÂM. Chuyện quái gì thế này..."))
        assertEquals("Này đợi đã!", TranslationPrompts.stripBubbleTags("THOẠI. Này đợi đã!"))

        // NGOÀI with colon should be stripped, but bare "Ngoài " in real Vietnamese sentence preserved
        assertEquals("Tiếng bước chân", TranslationPrompts.stripBubbleTags("NGOÀI: Tiếng bước chân"))
        assertEquals("Ngoài trời đang mưa.", TranslationPrompts.stripBubbleTags("Ngoài trời đang mưa."))
        assertEquals("Ngoài ra tôi còn biết.", TranslationPrompts.stripBubbleTags("Ngoài ra tôi còn biết."))

        // English & Vietnamese synonym tags
        assertEquals("What is happening...", TranslationPrompts.stripBubbleTags("[THOUGHT] What is happening..."))
        assertEquals("Hey, wait!", TranslationPrompts.stripBubbleTags("[DIALOGUE] Hey, wait!"))
        assertEquals("Hey, wait!", TranslationPrompts.stripBubbleTags("[SPEECH] Hey, wait!"))
        assertEquals("Khó thở quá...", TranslationPrompts.stripBubbleTags("[SUY NGHĨ] Khó thở quá..."))
        assertEquals("Chạy đi...", TranslationPrompts.stripBubbleTags("[ĐỘC THOẠI] Chạy đi..."))
    }

    @Test
    fun testIsInnerMonologue_ExpandedPatterns() {
        // Damaged / impossible / panic
        assertTrue(TranslationPrompts.isInnerMonologue("ダメだ…もう限界だ…"))
        assertTrue(TranslationPrompts.isInnerMonologue("だめだ…"))
        assertTrue(TranslationPrompts.isInnerMonologue("無理だ…"))
        assertTrue(TranslationPrompts.isInnerMonologue("もう無理だ…"))

        // Curse / shock / disbelief
        assertTrue(TranslationPrompts.isInnerMonologue("くそっ…あいつが来るなんて…"))
        assertTrue(TranslationPrompts.isInnerMonologue("そんなバカな…"))
        assertTrue(TranslationPrompts.isInnerMonologue("どうすれば…"))

        // Parentheses manga thoughts
        assertTrue(TranslationPrompts.isInnerMonologue("（待って…息が苦しい…）"))
        assertTrue(TranslationPrompts.isInnerMonologue("（あいつが来るなんて…）！"))
        assertTrue(TranslationPrompts.isInnerMonologue("（落ち着け…）"))

        // English & Chinese comics
        assertTrue(TranslationPrompts.isInnerMonologue("I can't breathe..."))
        assertTrue(TranslationPrompts.isInnerMonologue("What should I do..."))
        assertTrue(TranslationPrompts.isInnerMonologue("呼吸困难…"))
        assertTrue(TranslationPrompts.isInnerMonologue("怎么办…"))

        // Spoken dialogue with speech quotes should be dialogue, not monologue
        assertFalse(TranslationPrompts.isInnerMonologue("「落ち着け！」"))
        assertFalse(TranslationPrompts.isInnerMonologue("ねえ、落ち着けよ！"))
    }

    @Test
    fun testParseNumberedLines_WithPrefixTagAndBoldNumbers() {
        val output1 = """
            [NỘI TÂM] 1. Chuyện quái gì thế này... Tên đó lại đến ư...
            [THOẠI] 2. Này, đợi đã!
        """.trimIndent()
        val parsed1 = TranslationPrompts.parseNumberedLines(output1, 2)
        assertEquals("Chuyện quái gì thế này... Tên đó lại đến ư...", parsed1[0])
        assertEquals("Này, đợi đã!", parsed1[1])

        val output2 = """
            **1.** [NỘI TÂM] Chạy bây giờ là xong đời...
            **2.** [THOẠI] Đi đâu thế?
        """.trimIndent()
        val parsed2 = TranslationPrompts.parseNumberedLines(output2, 2)
        assertEquals("Chạy bây giờ là xong đời...", parsed2[0])
        assertEquals("Đi đâu thế?", parsed2[1])
    }

    @Test
    fun testFormatNumberedLines_WithBubbleTypes() {
        val texts = listOf("Câu thứ nhất", "Câu thứ hai")
        val types = listOf(BubbleType.NARRATIVE, BubbleType.DIALOGUE)
        val formatted = TranslationPrompts.formatNumberedLines(texts, bubbleTypes = types)
        val expected = """
            1. [NỘI TÂM] Câu thứ nhất
            2. [THOẠI] Câu thứ hai
        """.trimIndent()
        assertEquals(expected, formatted)
    }

    @Test
    fun testSelectPrompt_TargetEnglishPrioritizedOverSource() {
        assertEquals(
            TranslationPrompts.SYSTEM_PROMPT_JP_EN,
            TranslationPrompts.selectPrompt(com.mangatranslator.ocr.SourceLanguage.JAPANESE, TargetLanguage.ENGLISH)
        )
        assertEquals(
            TranslationPrompts.SYSTEM_PROMPT_CN_EN,
            TranslationPrompts.selectPrompt(com.mangatranslator.ocr.SourceLanguage.CHINESE, TargetLanguage.ENGLISH)
        )
    }

    @Test
    fun testBuildSystemPrompt_EnglishTargetUsesEnglishInstructions() {
        val noRelEn = TranslationPrompts.buildSystemPrompt(
            source = com.mangatranslator.ocr.SourceLanguage.JAPANESE,
            target = TargetLanguage.ENGLISH,
            relationship = "",
            thinkingMode = false,
            requireJsonObject = true
        )
        assertTrue(noRelEn.contains("DIALOGUE & MONOLOGUE RULES"))
        assertFalse(noRelEn.contains("QUY TẮC BẮT BUỘC KHI CHƯA CÀI ĐẶT"))
        assertTrue(noRelEn.contains("You must output a valid JSON object."))

        val withRelEn = TranslationPrompts.buildSystemPrompt(
            source = com.mangatranslator.ocr.SourceLanguage.CHINESE,
            target = TargetLanguage.ENGLISH,
            relationship = "older sister - younger brother",
            thinkingMode = false,
            requireJsonObject = false
        )
        assertTrue(withRelEn.contains("DIALOGUE & MONOLOGUE RULES"))
        assertFalse(withRelEn.contains("CHARACTER RELATIONSHIP / PRONOUNS"))
        assertFalse(withRelEn.contains("older sister - younger brother"))
        assertFalse(withRelEn.contains("bà ấy"))
    }

    @Test
    fun testBuildUserPrompt_JsonObjectVsArrayConsistency() {
        val objPrompt = TranslationPrompts.buildUserPrompt(
            texts = listOf("ねえ、待ってよ！"),
            target = TargetLanguage.VIETNAMESE,
            jsonObjectWrapper = true
        )
        assertTrue(objPrompt.contains("JSON object {\"t\":"))
        assertFalse(objPrompt.contains("JSON array"))

        val arrPrompt = TranslationPrompts.buildUserPrompt(
            texts = listOf("ねえ、待ってよ！"),
            target = TargetLanguage.VIETNAMESE,
            jsonObjectWrapper = false
        )
        assertTrue(arrPrompt.contains("JSON array"))
        assertFalse(arrPrompt.contains("{\"t\":"))
    }

    @Test
    fun testBuildRelationshipInstruction_LongHyphenatedDescriptionNotSplitAsPronoun() {
        val desc = "sếp nữ nghiêm khắc - nhân viên mới, nói chuyện lịch sự"
        val instr = TranslationPrompts.buildRelationshipInstruction(desc)
        assertFalse(instr.contains("tự xưng \"sếp nữ nghiêm khắc\""))
        assertTrue(instr.contains("Xưng hô theo quan hệ \"$desc\""))
    }

    @Test
    fun testAnatomyNotes_AvoidBannedMedicalTerms() {
        val instr = TranslationPrompts.buildRelationshipInstruction("mẹ-con")
        assertFalse(instr.contains("dương vật"))
        assertFalse(instr.contains("âm đạo"))
        assertTrue(UiStrings.maleDesc.contains("cặc"))
        assertFalse(UiStrings.maleDesc.contains("dương vật"))
        assertFalse(UiStrings.femaleDesc.contains("âm đạo"))
    }

    @Test
    fun testParseJsonResponse_StripsThinkTagsAndBubbleTags() {
        val raw = "<think>reasoning step 1\nstep 2</think>\n```json\n{\"t\": [\"[THOẠI] Chào cậu\", \"[NỘI TÂM] Mình phải chạy\"]}\n```"
        val parsed = TranslationPrompts.parseJsonResponse(raw, 2)
        assertEquals(listOf("Chào cậu", "Mình phải chạy"), parsed)

        val unclosedThink = "<think>unfinished reasoning"
        assertEquals("", TranslationPrompts.stripThinkingTags(unclosedThink))
    }

    @Test
    fun testBasePrompts_NoDuplicateTyposOrUnconditionalDefaults() {
        assertFalse(TranslationPrompts.SYSTEM_PROMPT_JP_EN.contains("Squelch/Squelch"))
        assertFalse(TranslationPrompts.SYSTEM_PROMPT_EN.contains("you (lịch sự/chưa rõ): anh/chị"))
        assertTrue(TranslationPrompts.SYSTEM_PROMPT_JP_EN.contains("return \"\""))
        assertTrue(TranslationPrompts.SYSTEM_PROMPT_CN_EN.contains("return \"\""))
        assertTrue(TranslationPrompts.SYSTEM_PROMPT.contains("trả \"\""))
        assertTrue(TranslationPrompts.SYSTEM_PROMPT_CN.contains("trả \"\""))
    }
}
