package com.mangatranslator.util

import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException

internal fun copyAssetToFile(
    context: Context,
    assetName: String,
    preserveSubdirs: Boolean = false,
    bufferSize: Int = DEFAULT_BUFFER_SIZE,
    logTag: String? = null
): File {
    val fileName = if (preserveSubdirs) assetName else assetName.replace('/', '_')
    val dest = File(context.filesDir, fileName)
    if (preserveSubdirs) dest.parentFile?.mkdirs()
    val assetSize = try {
        context.assets.openFd(assetName).use { it.length }
    } catch (_: Exception) {
        -1L
    }
    if (dest.exists() && dest.length() > 0 && (assetSize < 0 || dest.length() == assetSize)) {
        if (logTag != null) Log.i(logTag, "$assetName already cached (${dest.length()} B)")
        return dest
    }
    if (logTag != null) Log.i(logTag, "Copying $assetName → ${dest.absolutePath}")
    val tmp = File(dest.parentFile, "${dest.name}.tmp")
    try {
        context.assets.open(assetName).use { src ->
            tmp.outputStream().use { dst ->
                src.copyTo(dst, bufferSize = bufferSize)
                dst.fd.sync()
            }
        }
        moveTempFileAtomically(tmp, dest)
    } catch (e: Throwable) {
        runCatching { tmp.delete() }
        throw e
    }
    if (logTag != null) Log.i(logTag, "$assetName ready (${dest.length()} B)")
    return dest
}

internal fun moveTempFileAtomically(tmp: File, dest: File) {
    if (!tmp.exists()) {
        throw IOException("Temp file does not exist: ${tmp.absolutePath}")
    }
    var moved = tmp.renameTo(dest)
    if (!moved && dest.exists()) {
        dest.delete()
        moved = tmp.renameTo(dest)
    }
    if (!moved) {
        throw IOException("Failed to atomically move ${tmp.absolutePath} -> ${dest.absolutePath}")
    }
}
