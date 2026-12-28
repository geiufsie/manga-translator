package com.mangatranslator.service

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.mangatranslator.util.UiStrings
import com.mangatranslator.util.safeAddView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

internal fun OverlayService.showFanImportDialogExt(uriStr: String, prefillSeries: String, prefillChapter: String) {
    val dialogView = FrameLayout(this)
    val dialogParams = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT
    ).apply {
        @Suppress("DEPRECATION")
        softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
    }

    fun cleanupStagedIfAny() {
        val staged = File(uriStr)
        if (staged.exists() && staged.parentFile == cacheDir) {
            staged.delete()
        }
    }

    fun roundBg(fill: Int, radiusDp: Int, border: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dpToPx(radiusDp).toFloat()
            if (border != null) setStroke(dpToPx(1), border)
        }

    val col = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = roundBg(0xFF16161A.toInt(), 14, 0xFF26262C.toInt())
        setPadding(dpToPx(20), dpToPx(18), dpToPx(20), dpToPx(18))
    }

    col.addView(TextView(this).apply {
        text = UiStrings.addFanTitle
        textSize = 15f
        setTypeface(null, Typeface.BOLD)
        setTextColor(0xFFF4F4F5.toInt())
        setPadding(0, 0, 0, dpToPx(14))
    })

    col.addView(TextView(this).apply {
        text = UiStrings.seriesName
        textSize = 11.5f
        setTextColor(0xFF8E8E98.toInt())
        setPadding(0, 0, 0, dpToPx(4))
    })

    val seriesInput = EditText(this).apply {
        setText(prefillSeries)
        hint = "VD: Onepiece"
        setHintTextColor(0xFF6B6B76.toInt())
        setTextColor(0xFFF4F4F5.toInt())
        background = roundBg(0xFF0C0C0E.toInt(), 8, 0xFF26262C.toInt())
        setPadding(dpToPx(12), dpToPx(9), dpToPx(12), dpToPx(9))
        textSize = 13.5f
        isSingleLine = true
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dpToPx(12) }
    }
    col.addView(seriesInput)

    col.addView(TextView(this).apply {
        text = UiStrings.chapterLabel
        textSize = 11.5f
        setTextColor(0xFF8E8E98.toInt())
        setPadding(0, 0, 0, dpToPx(4))
    })

    val chapterInput = EditText(this).apply {
        setText(prefillChapter)
        hint = "VD: 001"
        setHintTextColor(0xFF6B6B76.toInt())
        setTextColor(0xFFF4F4F5.toInt())
        background = roundBg(0xFF0C0C0E.toInt(), 8, 0xFF26262C.toInt())
        setPadding(dpToPx(12), dpToPx(9), dpToPx(12), dpToPx(9))
        textSize = 13.5f
        isSingleLine = true
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dpToPx(16) }
    }
    col.addView(chapterInput)

    val btnRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.END
    }

    btnRow.addView(TextView(this).apply {
        text = UiStrings.cancelBtn
        textSize = 13f
        gravity = Gravity.CENTER
        setTextColor(0xFF8E8E98.toInt())
        background = roundBg(0xFF222228.toInt(), 8)
        setPadding(dpToPx(16), dpToPx(9), dpToPx(16), dpToPx(9))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(0, 0, dpToPx(8), 0) }
        setOnClickListener {
            cleanupStagedIfAny()
            try { windowManager.removeView(dialogView) } catch (_: Exception) {}
        }
    })

    btnRow.addView(TextView(this).apply {
        text = UiStrings.importBtn
        textSize = 13f
        gravity = Gravity.CENTER
        setTypeface(null, Typeface.BOLD)
        setTextColor(0xFF0C0C0E.toInt())
        background = roundBg(0xFFF4F4F5.toInt(), 8)
        setPadding(dpToPx(18), dpToPx(9), dpToPx(18), dpToPx(9))
        setOnClickListener {
            val series  = seriesInput.text.toString().trim()
            val chapter = chapterInput.text.toString().trim()
            if (series.isBlank() || chapter.isBlank()) {
                Toast.makeText(this@showFanImportDialogExt, UiStrings.fillRequired, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            try { windowManager.removeView(dialogView) } catch (_: Exception) {}
            serviceScope.launch(Dispatchers.IO) {
                val stagedFile = File(uriStr)
                val result = try {
                    if (stagedFile.exists() && stagedFile.isFile) {
                        fanTranslationManager.importLocalFile(stagedFile, series, chapter)
                    } else {
                        fanTranslationManager.importFile(android.net.Uri.parse(uriStr), series, chapter)
                    }
                } finally {
                    cleanupStagedIfAny()
                }
                withContext(Dispatchers.Main) {
                    result.fold(
                        onSuccess = { count ->
                            getSharedPreferences(OverlayService.PREFS_NAME, Context.MODE_PRIVATE).edit()
                                .putString("fan_series", fanTranslationManager.currentSeries)
                                .putString("fan_chapter", fanTranslationManager.currentChapter)
                                .apply()
                            cachedLayouts = null
                            cachedFrameHash = 0L
                            if (fanTranslationMode) showFanChapterNavBar()
                            Toast.makeText(
                                this@showFanImportDialogExt,
                                UiStrings.imported(series, chapter, count),
                                Toast.LENGTH_LONG
                            ).show()
                        },
                        onFailure = { e ->
                            Toast.makeText(this@showFanImportDialogExt, UiStrings.error(e.message), Toast.LENGTH_LONG).show()
                        }
                    )
                }
            }
        }
    })

    col.addView(btnRow)

    val container = FrameLayout(this).apply {
        setBackgroundColor(0x99000000.toInt())
        addView(
            col,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            ).apply {
                leftMargin = dpToPx(24)
                rightMargin = dpToPx(24)
            }
        )
        setOnClickListener {
            cleanupStagedIfAny()
            try { windowManager.removeView(dialogView) } catch (_: Exception) {}
        }
    }

    col.setOnClickListener { /* consume */ }
    dialogView.addView(
        container,
        FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
    )
    windowManager.safeAddView(dialogView, dialogParams, this)
}

internal fun OverlayService.hideFanChapterNavBarExt() {
    fanChapterNavBar?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }
    fanChapterNavBar = null
}

internal fun OverlayService.showFanChapterNavBarExt() {
    hideFanChapterNavBar()
    if (!fanTranslationMode || !isFanManagerInitialized || !fanTranslationManager.isLoaded) return

    val series = fanTranslationManager.currentSeries
    val chapter = fanTranslationManager.currentChapter
    val chapters = fanTranslationManager.getChapters(series)
    val idx = chapters.indexOf(chapter)

    val bar = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = GradientDrawable().apply {
            setColor(0xE60C0C0E.toInt())
            cornerRadius = dpToPx(18).toFloat()
            setStroke(dpToPx(1), 0xFF26262C.toInt())
        }
        setPadding(dpToPx(6), dpToPx(2), dpToPx(6), dpToPx(2))
    }

    fun navBtn(text: String, enabled: Boolean, onClick: () -> Unit) =
        TextView(this).apply {
            this.text = text
            textSize = 12f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            setTextColor(if (enabled) 0xFFF4F4F5.toInt() else 0xFF4A4A52.toInt())
            setPadding(dpToPx(12), dpToPx(7), dpToPx(12), dpToPx(7))
            if (enabled) setOnClickListener { onClick() }
        }

    val label = TextView(this).apply {
        text = "$series · Ch.$chapter"
        textSize = 12.5f
        gravity = Gravity.CENTER
        setTextColor(0xFFF4F4F5.toInt())
        setTypeface(null, Typeface.BOLD)
        setPadding(dpToPx(6), dpToPx(7), dpToPx(6), dpToPx(7))
    }

    val hasPrev = idx > 0
    val hasNext = idx >= 0 && idx < chapters.size - 1
    val prefs = getSharedPreferences(OverlayService.PREFS_NAME, Context.MODE_PRIVATE)

    bar.addView(navBtn(UiStrings.s("Trước", "Prev"), hasPrev) {
        val prev = chapters[idx - 1]
        if (fanTranslationManager.loadChapter(series, prev)) {
            prefs.edit().putString("fan_chapter", prev).apply()
            cachedLayouts = null
            cachedFrameHash = 0L
            showFanChapterNavBar()
        }
    })
    bar.addView(label)
    bar.addView(navBtn(UiStrings.s("Sau", "Next"), hasNext) {
        val next = chapters[idx + 1]
        if (fanTranslationManager.loadChapter(series, next)) {
            prefs.edit().putString("fan_chapter", next).apply()
            cachedLayouts = null
            cachedFrameHash = 0L
            showFanChapterNavBar()
        }
    })

    val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        y = overlayBottomInset + dpToPx(8)
    }

    if (!windowManager.safeAddView(bar, params, this)) return
    fanChapterNavBar = bar
}
