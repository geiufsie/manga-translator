package com.mangatranslator.service

import android.content.Context
import android.graphics.Typeface

/**
 * Quản lý việc load và cache Typeface.
 * Chỉ liệt kê font thật (external storage + bundled assets/fonts), bỏ các font hệ thống
 * mặc định (Default / Bold / Serif / Monospace).
 */
class FontManager(private val context: Context) {

    companion object {
        private val SYSTEM_LEGACY_KEYS = setOf("DEFAULT", "BOLD", "SERIF", "MONO")
        private val FONT_EXTENSIONS = setOf("ttf", "otf")
    }

    private val typefaceCache = mutableMapOf<String, Typeface>()

    private fun externalFontsDir(): java.io.File =
        java.io.File(context.getExternalFilesDir(null), "fonts").also { it.mkdirs() }

    private fun String.isFontFile(): Boolean =
        substringAfterLast('.', "").lowercase() in FONT_EXTENSIONS

    /** Returns the first available bundled/external font key, or null if none exist. */
    fun defaultFontKey(): String? = listAvailableFonts().firstOrNull()?.first

    /** Normalize legacy system keys (DEFAULT/BOLD/SERIF/MONO) to the first real font when available. */
    fun resolveFontKey(savedKey: String?): String {
        val available = listAvailableFonts()
        if (savedKey != null && savedKey !in SYSTEM_LEGACY_KEYS && available.any { it.first == savedKey }) {
            return savedKey
        }
        return available.firstOrNull()?.first ?: "DEFAULT"
    }

    fun typefaceFromName(name: String): Typeface {
        val effectiveName = if (name in SYSTEM_LEGACY_KEYS) defaultFontKey() ?: name else name
        typefaceCache[effectiveName]?.let { return it }

        // 1. External storage: Android/data/com.mangatranslator/files/fonts/<name>
        try {
            val f = java.io.File(externalFontsDir(), effectiveName)
            if (f.exists()) {
                val tf = Typeface.createFromFile(f)
                typefaceCache[effectiveName] = tf
                return tf
            }
        } catch (_: Exception) {}

        // 2. Bundled in assets/fonts/<name>
        try {
            val tf = Typeface.createFromAsset(context.assets, "fonts/$effectiveName")
            typefaceCache[effectiveName] = tf
            return tf
        } catch (_: Exception) {}

        // 3. Final safety fallback
        val tf = Typeface.DEFAULT
        typefaceCache[effectiveName] = tf
        return tf
    }

    fun importFontFile(stagedFile: java.io.File, originalName: String): String? {
        val rawName = originalName.substringAfterLast('/').substringAfterLast('\\').trim()
        val safeName = rawName.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { stagedFile.name }
        if (!safeName.isFontFile()) return null
        return try {
            // Verify the file is a valid readable TTF/OTF before installing
            Typeface.createFromFile(stagedFile)
            val dest = java.io.File(externalFontsDir(), safeName)
            stagedFile.inputStream().use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
            typefaceCache.remove(safeName)
            safeName
        } catch (_: Exception) {
            null
        }
    }

    fun listAvailableFonts(): List<Pair<String, String>> {
        val result = mutableListOf<Pair<String, String>>()
        // From external storage (user-added fonts)
        externalFontsDir().listFiles()
            ?.filter { it.isFile && it.name.isFontFile() }
            ?.forEach { result.add(it.name to it.nameWithoutExtension) }
        // From assets/fonts (bundled fonts)
        try {
            context.assets.list("fonts")
                ?.filter { it.isFontFile() }
                ?.forEach { fileName ->
                    if (result.none { it.first == fileName }) {
                        result.add(fileName to fileName.substringBeforeLast("."))
                    }
                }
        } catch (_: Exception) {}
        result.sortBy { it.second.lowercase() }
        return result
    }
}
