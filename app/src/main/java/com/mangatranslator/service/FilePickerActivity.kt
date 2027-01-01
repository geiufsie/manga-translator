package com.mangatranslator.service

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import com.mangatranslator.translate.FanTranslationManager
import com.mangatranslator.util.UiStrings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Transparent trampoline: launches system file picker, stages the selected file(s) into app cache
 * on [Dispatchers.IO] while the URI read grant is active (preventing Android 11+ SecurityException
 * and main-thread ANRs), then relays to OverlayService and finishes only after staging completes.
 *
 * Supports:
 * - [MODE_FAN_XLSX] (default): pick an Excel fan-translation file (.xlsx/.xls)
 * - [MODE_IMPORT_FONT]: pick one or more custom font files (.ttf/.otf)
 */
class FilePickerActivity : Activity() {

    companion object {
        const val EXTRA_MODE = "picker_mode"
        const val MODE_FAN_XLSX = "fan_xlsx"
        const val MODE_IMPORT_FONT = "import_font"
        const val EXTRA_FONT_TARGET_TYPE = "font_target_type"

        private const val REQUEST_XLSX = 1
        private const val REQUEST_FONT = 2
    }

    private var fontTargetType: String = ""
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_FAN_XLSX
        if (mode == MODE_IMPORT_FONT) {
            fontTargetType = intent.getStringExtra(EXTRA_FONT_TARGET_TYPE) ?: ""
            val pickIntent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                type = "*/*"
                addCategory(Intent.CATEGORY_OPENABLE)
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                putExtra(
                    Intent.EXTRA_MIME_TYPES,
                    arrayOf("font/ttf", "font/otf", "application/x-font-ttf", "application/x-font-otf", "application/octet-stream", "*/*")
                )
            }
            runCatching {
                startActivityForResult(
                    Intent.createChooser(pickIntent, UiStrings.s("Chọn file font (.ttf / .otf)", "Select font file (.ttf / .otf)")),
                    REQUEST_FONT
                )
            }.onFailure {
                android.widget.Toast.makeText(
                    this,
                    UiStrings.s("Không mở được trình chọn file", "Unable to open file picker"),
                    android.widget.Toast.LENGTH_SHORT
                ).show()
                finish()
            }
            return
        }

        val pickIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "*/*"
            addCategory(Intent.CATEGORY_OPENABLE)
            putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf(
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                    "application/vnd.ms-excel"
                )
            )
        }
        runCatching {
            startActivityForResult(
                Intent.createChooser(pickIntent, "Chọn file bản dịch fan (vd: [Onepiece][001].xlsx)"),
                REQUEST_XLSX
            )
        }.onFailure {
            android.widget.Toast.makeText(
                this,
                UiStrings.s("Không mở được trình chọn file", "Unable to open file picker"),
                android.widget.Toast.LENGTH_SHORT
            ).show()
            finish()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) {
            finish()
            return
        }
        when (requestCode) {
            REQUEST_XLSX -> handleXlsxResult(data)
            REQUEST_FONT -> handleFontResult(data)
            else -> finish()
        }
    }

    private fun handleXlsxResult(data: Intent) {
        val uri = data.data ?: run { finish(); return }
        ioScope.launch {
            val filename = getFilename(uri) ?: ""
            val parsed = FanTranslationManager.parseFilename(filename)
            val stagedPath = stageUriToCache(uri, "fan_import_${System.currentTimeMillis()}.xlsx")
            withContext(Dispatchers.Main) {
                val relayIntent = Intent(this@FilePickerActivity, OverlayService::class.java).apply {
                    action = OverlayService.ACTION_LOAD_FAN_FILE
                    putExtra(OverlayService.EXTRA_FILE_URI, stagedPath ?: uri.toString())
                    putExtra(OverlayService.EXTRA_FAN_SERIES, parsed?.first ?: "")
                    putExtra(OverlayService.EXTRA_FAN_CHAPTER, parsed?.second ?: "")
                }
                try {
                    startService(relayIntent)
                } catch (_: Exception) {
                    if (stagedPath != null) runCatching { File(stagedPath).delete() }
                    showServiceStoppedToast()
                }
                finish()
            }
        }
    }

    private fun handleFontResult(data: Intent) {
        val uris = mutableListOf<Uri>()
        val clip = data.clipData
        if (clip != null && clip.itemCount > 0) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { uris.add(it) }
            }
        } else {
            data.data?.let { uris.add(it) }
        }
        if (uris.isEmpty()) {
            finish()
            return
        }

        ioScope.launch {
            val stagedPaths = ArrayList<String>()
            val names = ArrayList<String>()
            uris.forEachIndexed { idx, uri ->
                val name = getFilename(uri) ?: "custom_font_$idx.ttf"
                val ext = name.substringAfterLast('.', "").lowercase()
                if (ext == "ttf" || ext == "otf") {
                    val staged = stageUriToCache(uri, "font_import_${System.currentTimeMillis()}_$idx.$ext")
                    if (staged != null) {
                        stagedPaths.add(staged)
                        names.add(name)
                    }
                }
            }

            withContext(Dispatchers.Main) {
                if (stagedPaths.isEmpty()) {
                    android.widget.Toast.makeText(
                        this@FilePickerActivity,
                        UiStrings.s("Vui lòng chọn file font .ttf hoặc .otf", "Please select a .ttf or .otf font file"),
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                    finish()
                    return@withContext
                }

                val relayIntent = Intent(this@FilePickerActivity, OverlayService::class.java).apply {
                    action = OverlayService.ACTION_IMPORT_FONT
                    putStringArrayListExtra(OverlayService.EXTRA_FONT_PATHS, stagedPaths)
                    putStringArrayListExtra(OverlayService.EXTRA_FONT_NAMES, names)
                    putExtra(OverlayService.EXTRA_FONT_TARGET_TYPE, fontTargetType)
                }
                try {
                    startService(relayIntent)
                } catch (_: Exception) {
                    stagedPaths.forEach { runCatching { File(it).delete() } }
                    showServiceStoppedToast()
                }
                finish()
            }
        }
    }

    private fun showServiceStoppedToast() {
        android.widget.Toast.makeText(
            this,
            UiStrings.s(
                "Dịch vụ đã tắt, hãy bật lại Manga Translator rồi nhập file.",
                "Service stopped. Restart Manga Translator before importing."
            ),
            android.widget.Toast.LENGTH_LONG
        ).show()
    }

    private fun stageUriToCache(uri: Uri, targetName: String): String? = runCatching {
        val tmpFile = File(cacheDir, targetName)
        contentResolver.openInputStream(uri)?.use { input ->
            tmpFile.outputStream().use { output -> input.copyTo(output) }
        } ?: return null
        if (tmpFile.length() > 0L) tmpFile.absolutePath else {
            tmpFile.delete()
            null
        }
    }.getOrNull()

    private fun getFilename(uri: Uri): String? = runCatching {
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (cursor.moveToFirst() && idx >= 0) return@runCatching cursor.getString(idx)
        }
        null
    }.getOrNull() ?: uri.lastPathSegment

    override fun onDestroy() {
        ioScope.cancel()
        super.onDestroy()
    }
}
