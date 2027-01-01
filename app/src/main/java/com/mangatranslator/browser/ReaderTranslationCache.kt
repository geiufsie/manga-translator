package com.mangatranslator.browser

import android.util.Log
import java.io.File
import java.security.MessageDigest

/**
 * Disk-backed LRU cache for translated & rendered manga pages in Reader Mode.
 * Pure-JVM implementation so eviction and key hashing are unit-testable with a temp folder.
 */
class ReaderTranslationCache(
    private val cacheDir: File,
    private val maxBytes: Long = DEFAULT_MAX_BYTES
) {
    companion object {
        const val TAG = "MTCache"
        const val DEFAULT_MAX_BYTES = 150L * 1024L * 1024L // 150 MB

        /** Builds a deterministic SHA-256 key combining image URL and active translation/render settings. */
        fun buildKey(
            imageUrl: String,
            srcLang: String,
            tgtLang: String,
            engine: String,
            inpaintEnabled: Boolean,
            dilatePx: Int,
            speechFont: String,
            thoughtFont: String,
            bubbleDistinction: Boolean
        ): String {
            val raw = "$imageUrl|$srcLang|$tgtLang|$engine|$inpaintEnabled|$dilatePx|$speechFont|$thoughtFont|$bubbleDistinction"
            val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                val v = b.toInt() and 0xFF
                sb.append(HEX[v ushr 4])
                sb.append(HEX[v and 0x0F])
            }
            return sb.toString()
        }

        private val HEX = charArrayOf('0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f')
    }

    init {
        if (!cacheDir.exists()) {
            cacheDir.mkdirs()
        }
    }

    private fun fileForKey(key: String): File = File(cacheDir, "$key.jpg")

    @Synchronized
    fun getFile(key: String): File? {
        val f = fileForKey(key)
        if (!f.exists() || f.length() <= 0L) return null
        // Touch mtime to reflect LRU access
        f.setLastModified(System.currentTimeMillis())
        return f
    }

    @Synchronized
    fun putBytes(key: String, bytes: ByteArray): File {
        if (!cacheDir.exists()) cacheDir.mkdirs()
        val target = fileForKey(key)
        val tmp = File(cacheDir, "$key.tmp")
        tmp.writeBytes(bytes)
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            target.writeBytes(bytes)
            tmp.delete()
        }
        target.setLastModified(System.currentTimeMillis())
        evictIfNeeded()
        return target
    }

    @Synchronized
    fun totalBytes(): Long {
        val files = cacheDir.listFiles() ?: return 0L
        return files.filter { it.isFile }.sumOf { it.length() }
    }

    @Synchronized
    fun clear(): Int {
        val files = cacheDir.listFiles() ?: return 0
        var deleted = 0
        for (f in files) {
            if (f.isFile && f.delete()) deleted++
        }
        Log.i(TAG, "Cleared reader cache: deleted=$deleted files")
        return deleted
    }

    @Synchronized
    fun evictIfNeeded() {
        val files = cacheDir.listFiles()?.filter { it.isFile && it.name.endsWith(".jpg") } ?: return
        var currentSize = files.sumOf { it.length() }
        if (currentSize <= maxBytes) return

        val sortedOldestFirst = files.sortedBy { it.lastModified() }
        var evicted = 0
        for (f in sortedOldestFirst) {
            if (currentSize <= maxBytes) break
            val len = f.length()
            if (f.delete()) {
                currentSize -= len
                evicted++
            }
        }
        if (evicted > 0) {
            Log.d(TAG, "LRU evicted $evicted files; remaining=${currentSize / 1024}KB")
        }
    }
}
