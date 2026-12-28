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
 *   1. Font thoại (Bubble Font — segmented Thoại/Suy nghĩ, scrollable dropdown, B/I + Size)
 *   2. Xoá chữ bóng thoại (Inpaint AI / Vẽ viền + conditional Mask expand px stepper)
 * (Visual Novel moved to Tab 1 Quét where capture/scan modes live.)
 */
internal fun QuickPanelController.buildSettingsTab(panelView: FrameLayout): View {
    return with(service) {
        val k = kit
        val col = LinearLayout(service).apply { orientation = LinearLayout.VERTICAL }

        val fontSizes = QuickPanelLayoutHelper.FONT_SIZES
        fun fontLabel(f: Float) = QuickPanelLayoutHelper.fontLabel(f)

        //  Card 1: Font thoại (Bubble Font)

        var editType = BubbleType.DIALOGUE
        // "Suy nghĩ" (NARRATIVE) và "Ngoài" (OUT) dùng chung một cấu hình font/style/size
        val bubbleTypeOpts = listOf(
            BubbleType.DIALOGUE  to UiStrings.s("Thoại", "Speech"),
            BubbleType.NARRATIVE to UiStrings.s("Suy nghĩ", "Thought")
        )
        fun syncedTypesFor(type: BubbleType): List<BubbleType> =
            if (type == BubbleType.NARRATIVE) listOf(BubbleType.NARRATIVE, BubbleType.OUT)
            else listOf(type)

        fun launchFontPicker() {
            val pickIntent = android.content.Intent(service, FilePickerActivity::class.java).apply {
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(FilePickerActivity.EXTRA_MODE, FilePickerActivity.MODE_IMPORT_FONT)
                putExtra(FilePickerActivity.EXTRA_FONT_TARGET_TYPE, editType.name)
            }
            service.startActivity(pickIntent)
        }

        val fontLabelTv = TextView(service).apply {
            textSize = 13f
            setTextColor(k.CARD_FG)
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val fontChevronTv = TextView(service).apply {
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
        val fontTrigger = LinearLayout(service).apply {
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
            val rawSavedKey = this@buildSettingsTab.prefs.getString("bubble_font_${editType.name.lowercase()}", null)
                ?: this@buildSettingsTab.prefs.getString("bubble_font", null)
            return fontManager.resolveFontKey(rawSavedKey)
        }

        var boldBtn: TextView? = null
        var italicBtn: TextView? = null
        var bubbleSizeDisplay: TextView? = null

        fun refreshFontTrigger() {
            val fontOptions = listAvailableFonts()
            if (fontOptions.isEmpty()) {
                fontLabelTv.text = UiStrings.s("+ Thêm font (.ttf / .otf)", "+ Add font (.ttf / .otf)")
                fontLabelTv.setTextColor(k.PRIMARY)
                fontLabelTv.setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                fontChevronTv.visibility = View.GONE
                return
            }
            val savedKey = currentSavedFontKey()
            val selected = fontOptions.firstOrNull { it.first == savedKey } ?: fontOptions.first()
            val tf = try { typefaceFromName(selected.first) } catch (_: Exception) { Typeface.DEFAULT }
            fontLabelTv.text = selected.second
            fontLabelTv.setTextColor(k.CARD_FG)
            fontLabelTv.setTypeface(tf, Typeface.BOLD)
            fontChevronTv.visibility = View.VISIBLE
        }

        val fontDropdown = FontDropdownMenu(
            context = service,
            kit = k,
            hostRoot = panelView,
            anchorView = fontTrigger,
            chevronView = fontChevronTv,
            dpToPx = ::dpToPx,
            getOptions = { listAvailableFonts() },
            getSelectedKey = { currentSavedFontKey() },
            resolveTypeface = { key -> typefaceFromName(key) },
            onSelect = { key ->
                val tf = typefaceFromName(key)
                val editor = this@buildSettingsTab.prefs.edit()
                syncedTypesFor(editType).forEach { target ->
                    editor.putString("bubble_font_${target.name.lowercase()}", key)
                    bubbleOverlayRenderer.setBubbleFontBase(target, tf)
                    rebuildTypeface(target)
                }
                editor.apply()
                refreshFontTrigger()
            },
            footerAction = UiStrings.s("+ Thêm font (.ttf / .otf)", "+ Add font (.ttf / .otf)") to {
                launchFontPicker()
            }
        )
        this@buildSettingsTab.dismissPopupAction = {
            if (fontDropdown.isShowing) {
                fontDropdown.dismiss()
                true
            } else {
                false
            }
        }
        fontTrigger.setOnClickListener {
            if (listAvailableFonts().isEmpty()) {
                launchFontPicker()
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
            val s = bubbleOverlayRenderer.getBubbleFontStyle(editType) ?: Typeface.NORMAL
            val isBold   = s == Typeface.BOLD || s == Typeface.BOLD_ITALIC
            val isItalic = s == Typeface.ITALIC || s == Typeface.BOLD_ITALIC
            boldBtn?.background   = styleBtnBg(isBold)
            boldBtn?.setTextColor(styleBtnColor(isBold))
            italicBtn?.background = styleBtnBg(isItalic)
            italicBtn?.setTextColor(styleBtnColor(isItalic))
        }

        fun refreshBubbleSize() {
            bubbleSizeDisplay?.text = fontLabel(bubbleFontSizeOverrideFor(editType))
        }

        fun refreshAllFontControls() {
            refreshFonts()
            refreshStyleBtns()
            refreshBubbleSize()
        }
        onFontsChanged = {
            if (fontTrigger.isAttachedToWindow) refreshAllFontControls()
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

            val styleAndSizeRow = LinearLayout(service).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dpToPx(10); bottomMargin = dpToPx(2) }
            }

            val s34 = dpToPx(34)
            val bBtn = TextView(service).apply {
                text = "B"
                textSize = 14f
                gravity = Gravity.CENTER
                setTypeface(null, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(s34, s34).apply { marginEnd = dpToPx(6) }
                setOnClickListener {
                    val st = bubbleOverlayRenderer.getBubbleFontStyle(editType) ?: Typeface.NORMAL
                    val isB = st == Typeface.BOLD || st == Typeface.BOLD_ITALIC
                    val isI = st == Typeface.ITALIC || st == Typeface.BOLD_ITALIC
                    val newStyle = when {
                        !isB && isI  -> Typeface.BOLD_ITALIC
                        !isB && !isI -> Typeface.BOLD
                        isB  && isI  -> Typeface.ITALIC
                        else         -> Typeface.NORMAL
                    }
                    val editor = this@buildSettingsTab.prefs.edit()
                    syncedTypesFor(editType).forEach { target ->
                        bubbleOverlayRenderer.setBubbleFontStyle(target, newStyle)
                        rebuildTypeface(target)
                        editor.putInt("bubble_font_style_${target.name.lowercase()}", newStyle)
                    }
                    editor.apply()
                    refreshStyleBtns()
                }
            }
            boldBtn = bBtn
            styleAndSizeRow.addView(bBtn)

            val iBtn = TextView(service).apply {
                text = "I"
                textSize = 14f
                gravity = Gravity.CENTER
                setTypeface(null, Typeface.ITALIC)
                layoutParams = LinearLayout.LayoutParams(s34, s34).apply { marginEnd = dpToPx(12) }
                setOnClickListener {
                    val st = bubbleOverlayRenderer.getBubbleFontStyle(editType) ?: Typeface.NORMAL
                    val isB = st == Typeface.BOLD || st == Typeface.BOLD_ITALIC
                    val isI = st == Typeface.ITALIC || st == Typeface.BOLD_ITALIC
                    val newStyle = when {
                        isB  && !isI -> Typeface.BOLD_ITALIC
                        !isB && !isI -> Typeface.ITALIC
                        isB  && isI  -> Typeface.BOLD
                        else         -> Typeface.NORMAL
                    }
                    val editor = this@buildSettingsTab.prefs.edit()
                    syncedTypesFor(editType).forEach { target ->
                        bubbleOverlayRenderer.setBubbleFontStyle(target, newStyle)
                        rebuildTypeface(target)
                        editor.putInt("bubble_font_style_${target.name.lowercase()}", newStyle)
                    }
                    editor.apply()
                    refreshStyleBtns()
                }
            }
            italicBtn = iBtn
            styleAndSizeRow.addView(iBtn)

            styleAndSizeRow.addView(View(service).apply {
                layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
            })

            styleAndSizeRow.addView(TextView(service).apply {
                text = UiStrings.s("Cỡ", "Size")
                textSize = 12f
                setTextColor(k.MUTED_FG)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dpToPx(8) }
            })

            val btnSz = dpToPx(30)
            styleAndSizeRow.addView(TextView(service).apply {
                text = "-"
                textSize = 15f
                gravity = Gravity.CENTER
                setTextColor(k.CARD_FG)
                background = k.rippleBg(k.borderedBg(k.SECONDARY, k.BORDER, 7), 7)
                layoutParams = LinearLayout.LayoutParams(btnSz, btnSz)
                setOnClickListener {
                    val currentSize = bubbleFontSizeOverrideFor(editType)
                    val currentIdx = fontSizes.indexOfFirst { it == currentSize }.coerceAtLeast(0)
                    val nextSize = fontSizes[(currentIdx - 1).coerceIn(0, fontSizes.size - 1)]
                    val editor = this@buildSettingsTab.prefs.edit()
                    syncedTypesFor(editType).forEach { target ->
                        val sizeKey = bubbleFontSizePrefsKey(target)
                        bubbleOverlayRenderer.setFontSizeOverride(sizeKey, nextSize)
                        editor.putFloat(sizeKey, nextSize)
                    }
                    editor.apply()
                    refreshBubbleSize()
                }
            })

            val sizeDisp = TextView(service).apply {
                text = fontLabel(bubbleFontSizeOverrideFor(editType))
                textSize = 12.5f
                gravity = Gravity.CENTER
                setTextColor(k.PRIMARY)
                setTypeface(null, Typeface.BOLD)
                minWidth = dpToPx(50)
            }
            bubbleSizeDisplay = sizeDisp
            styleAndSizeRow.addView(sizeDisp)

            styleAndSizeRow.addView(TextView(service).apply {
                text = "+"
                textSize = 15f
                gravity = Gravity.CENTER
                setTextColor(k.CARD_FG)
                background = k.rippleBg(k.borderedBg(k.SECONDARY, k.BORDER, 7), 7)
                layoutParams = LinearLayout.LayoutParams(btnSz, btnSz)
                setOnClickListener {
                    val currentSize = bubbleFontSizeOverrideFor(editType)
                    val currentIdx = fontSizes.indexOfFirst { it == currentSize }.coerceAtLeast(0)
                    val nextSize = fontSizes[(currentIdx + 1).coerceIn(0, fontSizes.size - 1)]
                    val editor = this@buildSettingsTab.prefs.edit()
                    syncedTypesFor(editType).forEach { target ->
                        val sizeKey = bubbleFontSizePrefsKey(target)
                        bubbleOverlayRenderer.setFontSizeOverride(sizeKey, nextSize)
                        editor.putFloat(sizeKey, nextSize)
                    }
                    editor.apply()
                    refreshBubbleSize()
                }
            })

            card.addView(styleAndSizeRow)
        })
        refreshAllFontControls()

        //  Card 2: Xoá chữ bóng thoại (Inpaint AI / Vẽ viền + Mở rộng mask)

        col.addView(k.section(
            title = UiStrings.s("Xoá chữ bóng thoại", "Bubble Text Removal")
        ) { card ->
            val dilateDivider = k.hairlineDivider()
            val dilateHandle = k.stepperWithHandle(
                label = UiStrings.s("Mở rộng mask", "Mask expand"),
                value = "${inpaintDilatePx}px"
            )
            val dilateStepper = dilateHandle.root
            fun applyDilatePx(nextPx: Int) {
                inpaintDilatePx = nextPx.coerceIn(
                    BubbleInpaintPipeline.MIN_DILATE_PX,
                    BubbleInpaintPipeline.MAX_DILATE_PX
                )
                this@buildSettingsTab.prefs.edit().putInt("inpaint_dilate_px", inpaintDilatePx).apply()
                dilateHandle.valueView.text = "${inpaintDilatePx}px"
                cachedLayouts = null
                clearCachedMasks()
            }
            dilateHandle.prevButton.setOnClickListener { applyDilatePx(inpaintDilatePx - 1) }
            dilateHandle.nextButton.setOnClickListener { applyDilatePx(inpaintDilatePx + 1) }

            fun syncDilateVisibility(show: Boolean) {
                val vis = if (show) View.VISIBLE else View.GONE
                dilateDivider.visibility = vis
                dilateStepper.visibility = vis
            }

            card.addView(k.inlineSegmentRow(
                label = UiStrings.s("Nền phức tạp", "Complex bg"),
                options = listOf(
                    true  to UiStrings.s("Inpaint AI", "AI Inpaint"),
                    false to UiStrings.s("Vẽ viền", "Border Fill")
                ),
                selected = inpaintEnabled,
                segmentWeight = 1.35f
            ) { useAi ->
                inpaintEnabled = useAi
                this@buildSettingsTab.prefs.edit()
                    .putString("bubble_clean_mode", if (useAi) "INPAINT" else "BORDER")
                    .apply()
                syncDilateVisibility(useAi)
                cachedLayouts = null
                clearCachedMasks()
            })

            syncDilateVisibility(inpaintEnabled)
            card.addView(dilateDivider)
            card.addView(dilateStepper)
            card.addView(k.hairlineDivider())
            card.addView(k.toggleRow(
                label = UiStrings.s("Khử lọc ban đêm", "Night filter fix"),
                checked = nightFilterFixEnabled
            ) { isOn ->
                nightFilterFixEnabled = isOn
                this@buildSettingsTab.prefs.edit().putBoolean("night_filter_fix", isOn).apply()
                cachedLayouts = null
                clearCachedMasks()
            })
        })

        col
    }
}
