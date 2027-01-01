package com.mangatranslator.service

import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.mangatranslator.bubble.BubbleType
import com.mangatranslator.inpaint.BubbleInpaintPipeline
import com.mangatranslator.util.UiStrings

/**
 * Tab 3 — Hiển thị (Display):
 *   1. Font thoại (Bubble Font — segmented Thoại/Suy nghĩ, scrollable dropdown, B/I; plus Size & Import in Overlay mode)
 *   2. Xoá chữ bóng thoại (Inpaint AI / Vẽ viền + conditional Mask expand px stepper; plus Night Filter Fix in Overlay mode)
 */
fun buildSettingsTab(host: QuickPanelTabHost, panelView: FrameLayout): View {
    val ctx = host.context
    val k = host.kit
    val dpToPx = host::dpToPx
    val fontManager = host.getFontManager()
    val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

    val fontSizes = QuickPanelLayoutHelper.FONT_SIZES
    fun fontLabel(f: Float) = QuickPanelLayoutHelper.fontLabel(f)

    val showFontImport = QuickPanelLayoutHelper.shouldShowFontImportAction(host.isBrowserMode)
    val showFontSizeStepper = QuickPanelLayoutHelper.shouldShowFontSizeStepper(host.isBrowserMode)
    val showNightFilterFix = QuickPanelLayoutHelper.shouldShowNightFilterFix(host.isBrowserMode)

    // Card 1: Font thoại (Bubble Font)
    var editType = BubbleType.DIALOGUE
    // "Suy nghĩ" (NARRATIVE) và "Ngoài" (OUT) dùng chung một cấu hình font/style/size
    val bubbleTypeOpts = listOf(
        BubbleType.DIALOGUE  to UiStrings.s("Thoại", "Speech"),
        BubbleType.NARRATIVE to UiStrings.s("Suy nghĩ", "Thought")
    )
    fun syncedTypesFor(type: BubbleType): List<BubbleType> =
        if (type == BubbleType.NARRATIVE) listOf(BubbleType.NARRATIVE, BubbleType.OUT)
        else listOf(type)

    val fontLabelTv = TextView(ctx).apply {
        textSize = 13f
        setTextColor(k.CARD_FG)
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
    }
    val fontChevronTv = TextView(ctx).apply {
        text = "▾"
        textSize = 12f
        setTextColor(k.MUTED_FG)
        gravity = Gravity.CENTER
        setPadding(dpToPx(8), 0, 0, 0)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
    }
    val fontTrigger = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isClickable = true
        isFocusable = true
        minimumHeight = dpToPx(42)
        background = k.rippleBg(k.borderedBg(k.SEC_50, k.BORDER, 9), 9)
        setPadding(dpToPx(12), dpToPx(8), dpToPx(12), dpToPx(8))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dpToPx(8) }
        addView(fontLabelTv)
        addView(fontChevronTv)
    }

    fun currentSavedFontKey(): String {
        val rawSavedKey = host.prefs.getString("bubble_font_${editType.name.lowercase()}", null)
            ?: host.prefs.getString("bubble_font", null)
        return fontManager.resolveFontKey(rawSavedKey)
    }

    var boldBtn: TextView? = null
    var italicBtn: TextView? = null
    var bubbleSizeDisplay: TextView? = null

    fun refreshFontTrigger() {
        val fontOptions = fontManager.listAvailableFonts()
        if (fontOptions.isEmpty()) {
            if (showFontImport) {
                fontLabelTv.text = UiStrings.s("+ Thêm font (.ttf / .otf)", "+ Add font (.ttf / .otf)")
                fontLabelTv.setTextColor(k.PRIMARY)
                fontLabelTv.setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            } else {
                fontLabelTv.text = UiStrings.s("Chưa có font", "No fonts")
                fontLabelTv.setTextColor(k.MUTED_FG)
                fontLabelTv.setTypeface(Typeface.DEFAULT, Typeface.NORMAL)
            }
            fontChevronTv.visibility = View.GONE
            return
        }
        val savedKey = currentSavedFontKey()
        val selected = fontOptions.firstOrNull { it.first == savedKey } ?: fontOptions.first()
        val tf = try { fontManager.typefaceFromName(selected.first) } catch (_: Exception) { Typeface.DEFAULT }
        fontLabelTv.text = selected.second
        fontLabelTv.setTextColor(k.CARD_FG)
        fontLabelTv.setTypeface(tf, Typeface.BOLD)
        fontChevronTv.visibility = View.VISIBLE
    }

    val fontDropdown = FontDropdownMenu(
        context = ctx,
        kit = k,
        hostRoot = panelView,
        anchorView = fontTrigger,
        chevronView = fontChevronTv,
        dpToPx = dpToPx,
        getOptions = { fontManager.listAvailableFonts() },
        getSelectedKey = { currentSavedFontKey() },
        resolveTypeface = { key -> fontManager.typefaceFromName(key) },
        onSelect = { key ->
            val tf = fontManager.typefaceFromName(key)
            val editor = host.prefs.edit()
            syncedTypesFor(editType).forEach { target ->
                editor.putString("bubble_font_${target.name.lowercase()}", key)
                host.setBubbleFont(target, key, tf)
            }
            editor.apply()
            refreshFontTrigger()
            host.onDisplayOrTranslationChanged(coalesce = false)
        },
        footerAction = if (showFontImport) {
            UiStrings.s("+ Thêm font (.ttf / .otf)", "+ Add font (.ttf / .otf)") to {
                host.launchFontPicker(editType)
            }
        } else null
    )
    host.setDismissPopupAction {
        if (fontDropdown.isShowing) {
            fontDropdown.dismiss()
            true
        } else {
            false
        }
    }
    fontTrigger.setOnClickListener {
        if (fontManager.listAvailableFonts().isEmpty()) {
            if (showFontImport) {
                host.launchFontPicker(editType)
            }
        } else {
            fontDropdown.toggle()
        }
    }

    fun refreshFonts() {
        if (fontDropdown.isShowing) fontDropdown.dismissImmediate()
        refreshFontTrigger()
    }

    fun styleBtnBg(active: Boolean) = k.rippleBg(
        if (active) k.roundBg(k.PRIMARY, 8) else k.borderedBg(k.SECONDARY, k.BORDER, 8),
        8
    )
    fun styleBtnColor(active: Boolean) =
        if (active) k.PRIMARY_FG else k.CARD_FG

    fun refreshStyleBtns() {
        val s = host.getBubbleFontStyle(editType)
        val isBold   = s == Typeface.BOLD || s == Typeface.BOLD_ITALIC
        val isItalic = s == Typeface.ITALIC || s == Typeface.BOLD_ITALIC
        boldBtn?.background   = styleBtnBg(isBold)
        boldBtn?.setTextColor(styleBtnColor(isBold))
        italicBtn?.background = styleBtnBg(isItalic)
        italicBtn?.setTextColor(styleBtnColor(isItalic))
    }

    fun refreshBubbleSize() {
        bubbleSizeDisplay?.text = fontLabel(host.getBubbleFontSizeOverride(editType))
    }

    fun refreshAllFontControls() {
        refreshFonts()
        refreshStyleBtns()
        refreshBubbleSize()
    }
    if (showFontImport) {
        host.registerFontsChangedListener {
            if (fontTrigger.isAttachedToWindow) refreshAllFontControls()
        }
    }

    col.addView(k.section(
        title = UiStrings.s("Font thoại", "Bubble Font")
    ) { card ->
        val typeSeg = k.segmentedControl(
            options = bubbleTypeOpts,
            selected = editType,
            compact = true
        ) { type ->
            editType = type
            refreshAllFontControls()
        }
        typeSeg.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        card.addView(typeSeg)
        card.addView(fontTrigger)

        val styleAndSizeRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dpToPx(10); bottomMargin = dpToPx(2) }
        }

        val s34 = dpToPx(34)
        val bBtn = TextView(ctx).apply {
            text = "B"
            textSize = 14f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(s34, s34).apply { marginEnd = dpToPx(6) }
            setOnClickListener {
                val st = host.getBubbleFontStyle(editType)
                val isB = st == Typeface.BOLD || st == Typeface.BOLD_ITALIC
                val isI = st == Typeface.ITALIC || st == Typeface.BOLD_ITALIC
                val newStyle = when {
                    !isB && isI  -> Typeface.BOLD_ITALIC
                    !isB && !isI -> Typeface.BOLD
                    isB  && isI  -> Typeface.ITALIC
                    else         -> Typeface.NORMAL
                }
                val editor = host.prefs.edit()
                syncedTypesFor(editType).forEach { target ->
                    host.setBubbleFontStyle(target, newStyle)
                    editor.putInt("bubble_font_style_${target.name.lowercase()}", newStyle)
                }
                editor.apply()
                refreshStyleBtns()
                host.onDisplayOrTranslationChanged(coalesce = false)
            }
        }
        boldBtn = bBtn
        styleAndSizeRow.addView(bBtn)

        val iBtn = TextView(ctx).apply {
            text = "I"
            textSize = 14f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.ITALIC)
            layoutParams = LinearLayout.LayoutParams(s34, s34).apply { marginEnd = dpToPx(12) }
            setOnClickListener {
                val st = host.getBubbleFontStyle(editType)
                val isB = st == Typeface.BOLD || st == Typeface.BOLD_ITALIC
                val isI = st == Typeface.ITALIC || st == Typeface.BOLD_ITALIC
                val newStyle = when {
                    isB  && !isI -> Typeface.BOLD_ITALIC
                    !isB && !isI -> Typeface.ITALIC
                    isB  && isI  -> Typeface.BOLD
                    else         -> Typeface.NORMAL
                }
                val editor = host.prefs.edit()
                syncedTypesFor(editType).forEach { target ->
                    host.setBubbleFontStyle(target, newStyle)
                    editor.putInt("bubble_font_style_${target.name.lowercase()}", newStyle)
                }
                editor.apply()
                refreshStyleBtns()
                host.onDisplayOrTranslationChanged(coalesce = false)
            }
        }
        italicBtn = iBtn
        styleAndSizeRow.addView(iBtn)

        if (showFontSizeStepper) {
            styleAndSizeRow.addView(View(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
            })

            styleAndSizeRow.addView(TextView(ctx).apply {
                text = UiStrings.s("Cỡ", "Size")
                textSize = 12f
                setTextColor(k.MUTED_FG)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dpToPx(8) }
            })

            val btnSz = dpToPx(30)
            styleAndSizeRow.addView(TextView(ctx).apply {
                text = "-"
                textSize = 15f
                gravity = Gravity.CENTER
                setTextColor(k.CARD_FG)
                background = k.rippleBg(k.borderedBg(k.SECONDARY, k.BORDER, 7), 7)
                layoutParams = LinearLayout.LayoutParams(btnSz, btnSz)
                setOnClickListener {
                    val currentSize = host.getBubbleFontSizeOverride(editType)
                    val currentIdx = fontSizes.indexOfFirst { it == currentSize }.coerceAtLeast(0)
                    val nextSize = fontSizes[(currentIdx - 1).coerceIn(0, fontSizes.size - 1)]
                    syncedTypesFor(editType).forEach { target ->
                        host.setBubbleFontSizeOverride(target, nextSize)
                    }
                    refreshBubbleSize()
                    host.onDisplayOrTranslationChanged(coalesce = false)
                }
            })

            val sizeDisp = TextView(ctx).apply {
                text = fontLabel(host.getBubbleFontSizeOverride(editType))
                textSize = 12.5f
                gravity = Gravity.CENTER
                setTextColor(k.PRIMARY)
                setTypeface(null, Typeface.BOLD)
                minWidth = dpToPx(50)
            }
            bubbleSizeDisplay = sizeDisp
            styleAndSizeRow.addView(sizeDisp)

            styleAndSizeRow.addView(TextView(ctx).apply {
                text = "+"
                textSize = 15f
                gravity = Gravity.CENTER
                setTextColor(k.CARD_FG)
                background = k.rippleBg(k.borderedBg(k.SECONDARY, k.BORDER, 7), 7)
                layoutParams = LinearLayout.LayoutParams(btnSz, btnSz)
                setOnClickListener {
                    val currentSize = host.getBubbleFontSizeOverride(editType)
                    val currentIdx = fontSizes.indexOfFirst { it == currentSize }.coerceAtLeast(0)
                    val nextSize = fontSizes[(currentIdx + 1).coerceIn(0, fontSizes.size - 1)]
                    syncedTypesFor(editType).forEach { target ->
                        host.setBubbleFontSizeOverride(target, nextSize)
                    }
                    refreshBubbleSize()
                    host.onDisplayOrTranslationChanged(coalesce = false)
                }
            })
        }

        card.addView(styleAndSizeRow)
    })
    refreshAllFontControls()

    // Card 2: Xoá chữ bóng thoại (Inpaint AI / Vẽ viền + Mở rộng mask)
    col.addView(k.section(
        title = UiStrings.s("Xoá chữ bóng thoại", "Bubble Text Removal")
    ) { card ->
        val dilateDivider = k.hairlineDivider()
        val dilateHandle = k.stepperWithHandle(
            label = UiStrings.s("Mở rộng mask", "Mask expand"),
            value = "${host.inpaintDilatePx}px"
        )
        val dilateStepper = dilateHandle.root
        fun applyDilatePx(nextPx: Int) {
            val clamped = nextPx.coerceIn(
                BubbleInpaintPipeline.MIN_DILATE_PX,
                BubbleInpaintPipeline.MAX_DILATE_PX
            )
            host.inpaintDilatePx = clamped
            host.prefs.edit().putInt("inpaint_dilate_px", clamped).apply()
            dilateHandle.valueView.text = "${clamped}px"
            host.onDisplayOrTranslationChanged(coalesce = false)
        }
        dilateHandle.prevButton.setOnClickListener { applyDilatePx(host.inpaintDilatePx - 1) }
        dilateHandle.nextButton.setOnClickListener { applyDilatePx(host.inpaintDilatePx + 1) }

        fun syncDilateVisibility(show: Boolean) {
            val vis = if (show) View.VISIBLE else View.GONE
            dilateDivider.visibility = vis
            dilateStepper.visibility = vis
        }

        card.addView(k.inlineSegmentRow(
            label = UiStrings.s("Nền phức tạp", "Complex bg"),
            options = listOf(
                true  to UiStrings.s("Inpaint AI", "AI Inpaint"),
                false to UiStrings.s("Telea", "Telea")
            ),
            selected = host.inpaintEnabled,
            segmentWeight = 1.35f
        ) { useAi ->
            host.inpaintEnabled = useAi
            host.prefs.edit()
                .putString("bubble_clean_mode", if (useAi) "INPAINT" else "BORDER")
                .apply()
            syncDilateVisibility(useAi)
            host.onDisplayOrTranslationChanged(coalesce = false)
        })

        syncDilateVisibility(host.inpaintEnabled)
        card.addView(dilateDivider)
        card.addView(dilateStepper)

        if (showNightFilterFix) {
            card.addView(k.hairlineDivider())
            card.addView(k.toggleRow(
                label = UiStrings.s("Khử lọc ban đêm", "Night filter fix"),
                checked = host.nightFilterFixEnabled
            ) { isOn ->
                host.nightFilterFixEnabled = isOn
                host.prefs.edit().putBoolean("night_filter_fix", isOn).apply()
                host.onDisplayOrTranslationChanged(coalesce = false)
            })
        }
    })

    return col
}
