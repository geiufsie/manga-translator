package com.mangatranslator.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class FanTranslationManagerTest {

    private fun buildXlsxZip(sharedStringsXml: String?, sheetXml: String, sheetPath: String = "xl/worksheets/sheet1.xml"): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            if (sharedStringsXml != null) {
                zos.putNextEntry(ZipEntry("xl/sharedStrings.xml"))
                zos.write(sharedStringsXml.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
            zos.putNextEntry(ZipEntry(sheetPath))
            zos.write(sheetXml.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        return baos.toByteArray()
    }

    @Test
    fun `normalizeText preserves Japanese Chinese Vietnamese and strips punctuation`() {
        assertEquals("おはようございます", FanTranslationManager.normalizeText("おはようございます！"))
        assertEquals("何をしているんだ", FanTranslationManager.normalizeText("「何をしているんだ！？」"))
        assertEquals("你好世界", FanTranslationManager.normalizeText("你好，世界！"))
        assertEquals("hello world 123", FanTranslationManager.normalizeText("Hello, World! 123..."))
        assertEquals("xin chào bạn", FanTranslationManager.normalizeText("Xin chào, bạn!"))
    }

    @Test
    fun `findInEntries matches Japanese exact, fuzzy OCR typo, and multi-sentence bubbles`() {
        val rawEntries = listOf(
            "おはようございます" to "Chào buổi sáng",
            "何をしているんだ" to "Cậu đang làm gì vậy?",
            "こっちに来て" to "Lại đây đi"
        ).map { (r, t) -> FanTranslationManager.normalizeText(r) to t }

        // Exact match with Japanese punctuation
        assertEquals("Chào buổi sáng", FanTranslationManager.findInEntries(rawEntries, "おはようございます！"))

        // Fuzzy match with 1-char OCR error
        assertEquals("Chào buổi sáng", FanTranslationManager.findInEntries(rawEntries, "おはようございまし"))

        // Multi-sentence split & join
        assertEquals(
            "Chào buổi sáng Lại đây đi",
            FanTranslationManager.findInEntries(rawEntries, "おはようございます！こっちに来て。")
        )

        // Unrelated text falls back to null (for AI)
        assertNull(FanTranslationManager.findInEntries(rawEntries, "全く別の文章です"))
    }

    @Test
    fun `parseXlsxBytes handles rich-text sharedStrings with furigana rPh without index shift`() {
        val sharedXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <si><t>raw</t></si>
              <si><t>translation</t></si>
              <si>
                <r><t>おはよう</t></r>
                <r><t>ございます</t></r>
                <rPh sb="0" eb="2"><t>オハヨウ</t></rPh>
              </si>
              <si><t>Chào buổi sáng</t></si>
              <si><t>ありがとう</t></si>
              <si><t>Cảm ơn</t></si>
            </sst>
        """.trimIndent()

        val sheetXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1"><c r="A1" t="s"><v>0</v></c><c r="B1" t="s"><v>1</v></c></row>
                <row r="2"><c r="A2" t="s"><v>2</v></c><c r="B2" t="s"><v>3</v></c></row>
                <row r="3"><c r="A3" t="s"><v>4</v></c><c r="B3" t="s"><v>5</v></c></row>
                <row r="4"><c r="A4" t="s"><v>4</v></c><c r="B4"/></row>
              </sheetData>
            </worksheet>
        """.trimIndent()

        val pairs = FanTranslationManager.parseXlsxBytes(buildXlsxZip(sharedXml, sheetXml))
        // Header skipped, empty B4 skipped (must NOT inherit A4), rich-text + rPh merged cleanly
        assertEquals(2, pairs.size)
        assertEquals("おはようございます" to "Chào buổi sáng", pairs[0])
        assertEquals("ありがとう" to "Cảm ơn", pairs[1])
    }

    @Test
    fun `parseXlsxBytes supports inlineStr cells and non-standard worksheet filename`() {
        val sheetXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1">
                  <c r="A1" t="inlineStr"><is><r><t>待って</t></r><r><t>くれ</t></r></is></c>
                  <c r="B1" t="inlineStr"><is><t>Đợi tôi với</t></is></c>
                </row>
              </sheetData>
            </worksheet>
        """.trimIndent()

        val pairs = FanTranslationManager.parseXlsxBytes(
            buildXlsxZip(null, sheetXml, sheetPath = "xl/worksheets/Sheet1.xml")
        )
        assertEquals(1, pairs.size)
        assertEquals("待ってくれ" to "Đợi tôi với", pairs[0])
    }

    @Test
    fun `parseFilename extracts series and chapter from bracketed names`() {
        val parsed = FanTranslationManager.parseFilename("[One Piece][001].xlsx")
        assertNotNull(parsed)
        assertEquals("One Piece" to "001", parsed)
        assertNull(FanTranslationManager.parseFilename("random_file.xlsx"))
    }
}
