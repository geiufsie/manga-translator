package com.mangatranslator.service

import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.mangatranslator.ocr.OcrBackend
import com.mangatranslator.ocr.SourceLanguage
import com.mangatranslator.util.UiStrings
import com.mangatranslator.util.safeUpdateViewLayout

/**
 * Tab 1 — Quét (Scan):
 *   1. Cấu hình quét (Reading direction + JP OCR engine)
 *   2. Vùng quét (Scan Zone toggle + conditional Adjust Zone row)
 *   3. Visual Novel (VN Mode toggle, Setup region, auto-expanding / collapsible VN details)
 *   4. Nâng cao (Collapsible accordion: Grayscale, Final Sweep, OCR Test mode)
 */
internal fun QuickPanelController.buildScanTab(): View {
    return with(service) {
        val k = kit
        val col = LinearLayout(service).apply { orientation = LinearLayout.VERTICAL }

        val fontSizes = QuickPanelLayoutHelper.FONT_SIZES
        fun fontLabel(f: Float) = QuickPanelLayoutHelper.fontLabel(f)

        // Cross-card switch sync references (Scan Zone <-> Visual Novel are mutually exclusive)
        var zoneSwitch: QuickPanelUiKit.ToggleSwitch? = null
        var syncZoneUi: ((Boolean) -> Unit)? = null
        var vnSwitch: QuickPanelUiKit.ToggleSwitch? = null
        var syncVnExpanded: ((Boolean) -> Unit)? = null

        // Card 1: Cấu hình quét
        col.addView(k.section(
            title = UiStrings.s("Cấu hình quét", "Scan Setup")
        ) { body ->
            val curOrderMode = com.mangatranslator.browser.BrowserStorage.getReadingOrderMode(this@buildScanTab.prefs)
            body.addView(k.inlineSegmentRow(
                label = UiStrings.s("Chiều đọc", "Reading Order"),
                options = listOf(
                    com.mangatranslator.browser.BrowserStorage.MODE_MANGA   to "Manga",
                    com.mangatranslator.browser.BrowserStorage.MODE_COMIC   to "Comic",
                    com.mangatranslator.browser.BrowserStorage.MODE_WEBTOON to "Webtoon"
                ),
                selected = curOrderMode
            ) { mode ->
                comicMode = (mode == com.mangatranslator.browser.BrowserStorage.MODE_COMIC)
                com.mangatranslator.browser.BrowserStorage.setReadingOrderMode(this@buildScanTab.prefs, mode)
            })

            if (QuickPanelLayoutHelper.shouldShowOcrBackendSelector(ocrRouter.selectedLanguage)) {
                body.addView(k.hairlineDivider())

                body.addView(k.inlineSegmentRow(
                    label = UiStrings.s("Bộ OCR", "OCR Engine"),
                    options = listOf(
                        OcrBackend.ONNX     to "ONNX",
                        OcrBackend.CHARSPOT to "Charspot"
                    ),
                    selected = ocrRouter.backend
                ) { backend ->
                    ocrRouter.backend = backend
                    this@buildScanTab.prefs.edit().putString("ocr_backend", backend.name).apply()
                    ocrRouter.releaseInactiveSessions()
                    cachedLayouts = null
                    cachedFrameHash = 0L
                })
            }
        })

        // Card 2: Vùng quét
        col.addView(k.section(
            title = UiStrings.s("Vùng quét", "Scan Zone")
        ) { body ->
            val adjustDivider = k.hairlineDivider().apply {
                visibility = if (detectZoneEnabled) View.VISIBLE else View.GONE
            }
            val adjustBtn = k.navButton(
                label = UiStrings.s("Điều chỉnh vùng quét", "Adjust scan zone")
            ) {
                this@buildScanTab.dismissImmediate()
                showDetectZoneSetup()
            }.apply {
                visibility = if (detectZoneEnabled) View.VISIBLE else View.GONE
            }

            syncZoneUi = { on ->
                val vis = if (on) View.VISIBLE else View.GONE
                adjustDivider.visibility = vis
                adjustBtn.visibility = vis
            }

            val zoneRow = k.toggleRow(
                label = UiStrings.s("Giới hạn vùng quét", "Limit Scan Zone"),
                checked = detectZoneEnabled
            ) { isOn ->
                if (isOn) {
                    if (vnMode) {
                        deactivateVnMode()
                        vnSwitch?.setChecked(false)
                        syncVnExpanded?.invoke(false)
                    }
                    detectZoneEnabled = true
                    this@buildScanTab.prefs.edit().putBoolean("detect_zone", true).apply()
                    cachedFrameHash = 0L
                    cachedLayouts = null
                    clearCachedMasks()
                    showDetectZoneBorder()
                } else {
                    disableDetectZone()
                }
                syncZoneUi?.invoke(isOn)
                updateStatusSummary()
            } as LinearLayout
            zoneSwitch = zoneRow.getChildAt(1) as? QuickPanelUiKit.ToggleSwitch

            body.addView(zoneRow)
            body.addView(adjustDivider)
            body.addView(adjustBtn)
        })

        // Card 3: Visual Novel
        var rtOn = vnRealtimeEnabled
        var vnDetailsExpanded = vnMode
        val intervalOpts = listOf(
            500L  to "0.5s",
            1000L to "1s",
            2000L to "2s",
            3000L to "3s"
        )
        var intervalRow: View? = null

        col.addView(k.section(
            title = "Visual Novel"
        ) { card ->
            val vnDetailsBody = LinearLayout(service).apply {
                orientation = LinearLayout.VERTICAL
                visibility = if (vnDetailsExpanded) View.VISIBLE else View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            val vnDetailSummaryTv = TextView(service).apply {
                text = "▾"
                textSize = 12f
                setTextColor(k.MUTED_FG)
                gravity = Gravity.CENTER
                setPadding(dpToPx(8), 0, 0, 0)
            }
            fun refreshVnDetailHeader() {
                vnDetailSummaryTv.rotation = if (vnDetailsExpanded) 180f else 0f
                vnDetailsBody.visibility = if (vnDetailsExpanded) View.VISIBLE else View.GONE
            }
            syncVnExpanded = { expanded ->
                vnDetailsExpanded = expanded
                refreshVnDetailHeader()
            }

            val vnRow = k.toggleRow(
                label = UiStrings.s("Bật chế độ VN", "Enable VN Mode"),
                checked = vnMode
            ) { isOn ->
                if (isOn) {
                    if (detectZoneEnabled) {
                        disableDetectZone()
                        zoneSwitch?.setChecked(false)
                        syncZoneUi?.invoke(false)
                    }
                    loadVnRegions()
                    if (vnRegions.isEmpty()) {
                        this@buildScanTab.dismissImmediate()
                    }
                    vnModeController.startVnMode()
                    syncVnExpanded?.invoke(true)
                } else {
                    deactivateVnMode()
                    syncVnExpanded?.invoke(false)
                }
                updateStatusSummary()
            } as LinearLayout
            vnSwitch = vnRow.getChildAt(1) as? QuickPanelUiKit.ToggleSwitch
            card.addView(vnRow)

            card.addView(k.hairlineDivider())

            card.addView(k.navButton(
                label = UiStrings.s("Thiết lập vùng VN", "Setup VN Region")
            ) {
                this@buildScanTab.dismissImmediate()
                if (!vnMode) {
                    vnMode = true
                    updateButtonColor()
                    loadVnRegions()
                }
                cancelAllModes()
                showVnRegionSetup(if (vnRegions.isNotEmpty()) 0 else -1)
            })

            card.addView(k.hairlineDivider())

            // Compact collapsible toggle row for VN detail settings
            val vnDetailsHeader = LinearLayout(service).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dpToPx(40)
                background = k.rippleBg(null, 8)
                setPadding(0, dpToPx(6), 0, dpToPx(6))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                addView(TextView(service).apply {
                    text = UiStrings.s("Tùy chỉnh VN", "VN Settings")
                    textSize = 12.5f
                    setTextColor(k.MUTED_FG)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                addView(vnDetailSummaryTv)
                setOnClickListener {
                    vnDetailsExpanded = !vnDetailsExpanded
                    refreshVnDetailHeader()
                }
            }
            card.addView(vnDetailsHeader)

            // VN Details Body
            vnDetailsBody.addView(k.hairlineDivider())

            var fontIdx = fontSizes.indexOfFirst { it == vnFontSizeOverride }.coerceAtLeast(0)
            val stepperHandle = k.stepperWithHandle(
                label = UiStrings.s("Cỡ chữ", "Font size"),
                value = fontLabel(vnFontSizeOverride)
            )
            fun applyVnSize(newIdx: Int) {
                fontIdx = newIdx.coerceIn(0, fontSizes.size - 1)
                vnFontSizeOverride = fontSizes[fontIdx]
                this@buildScanTab.prefs.edit().putFloat("vn_font_size", vnFontSizeOverride).apply()
                stepperHandle.valueView.text = fontLabel(vnFontSizeOverride)
                refreshVnDetailHeader()
            }
            stepperHandle.prevButton.setOnClickListener { applyVnSize(fontIdx - 1) }
            stepperHandle.nextButton.setOnClickListener { applyVnSize(fontIdx + 1) }
            vnDetailsBody.addView(stepperHandle.root)

            vnDetailsBody.addView(k.hairlineDivider())

            vnDetailsBody.addView(k.inlineSegmentRow(
                label = UiStrings.s("Căn lề", "Alignment"),
                options = listOf(
                    Gravity.START             to UiStrings.s("Trái", "Left"),
                    Gravity.CENTER_HORIZONTAL to UiStrings.s("Giữa", "Center"),
                    Gravity.END               to UiStrings.s("Phải", "Right")
                ),
                selected = vnTextAlign,
                segmentWeight = 1.45f
            ) { align ->
                vnTextAlign = align
                this@buildScanTab.prefs.edit().putString("vn_text_align", when (align) {
                    Gravity.START -> "LEFT"
                    Gravity.END   -> "RIGHT"
                    else          -> "CENTER"
                }).apply()
            })

            vnDetailsBody.addView(k.hairlineDivider())

            vnDetailsBody.addView(k.toggleRow(
                label = UiStrings.s("Tự động quét (Real-time)", "Auto-scan (Real-time)"),
                checked = rtOn
            ) { isOn ->
                rtOn = isOn
                vnRealtimeEnabled = isOn
                this@buildScanTab.prefs.edit().putBoolean("vn_realtime", isOn).apply()
                intervalRow?.visibility = if (isOn) View.VISIBLE else View.GONE
                refreshVnDetailHeader()
                if (vnMode) {
                    if (isOn) startVnRealtimeLoop() else stopVnRealtimeLoop()
                    vnTouchOverlays.forEach { overlay ->
                        val p = (overlay.layoutParams as? WindowManager.LayoutParams) ?: return@forEach
                        p.flags = if (isOn)
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        else
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        windowManager.safeUpdateViewLayout(overlay, p)
                    }
                }
            })

            val iCtrl = k.segmentedControl(
                options = intervalOpts,
                selected = vnRealtimeIntervalMs,
                compact = true
            ) { ms ->
                vnRealtimeIntervalMs = ms
                this@buildScanTab.prefs.edit().putLong("vn_realtime_interval", ms).apply()
                refreshVnDetailHeader()
            }
            iCtrl.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dpToPx(8) }
            iCtrl.visibility = if (rtOn) View.VISIBLE else View.GONE
            intervalRow = iCtrl
            vnDetailsBody.addView(iCtrl)

            vnDetailsBody.addView(k.hairlineDivider())

            vnDetailsBody.addView(k.toggleRow(
                label = UiStrings.tapContinue,
                checked = vnAutoRetranslate
            ) { isOn ->
                vnAutoRetranslate = isOn
                this@buildScanTab.prefs.edit().putBoolean("vn_auto_retranslate", isOn).apply()
            })

            if (ocrRouter.selectedLanguage == SourceLanguage.ENGLISH) {
                vnDetailsBody.addView(k.hairlineDivider())
                vnDetailsBody.addView(k.toggleRow(
                    label = "EN Dual-OCR",
                    checked = vnEnFusion
                ) { isOn ->
                    vnEnFusion = isOn
                    this@buildScanTab.prefs.edit().putBoolean("vn_en_fusion", isOn).apply()
                })
            }

            refreshVnDetailHeader()
            card.addView(vnDetailsBody)
        })

        // Card 4: Nâng cao (Collapsible)
        col.addView(k.collapsibleSection(
            title = UiStrings.s("Nâng cao", "Advanced"),
            summaryProvider = {
                QuickPanelLayoutHelper.advancedScanSummary(
                    preprocessGrayscale = preprocessGrayscale,
                    finalSweepEnabled = finalSweepEnabled,
                    ocrOnlyMode = ocrOnlyMode,
                    isEnglish = UiStrings.isEnglish
                )
            },
            initiallyExpanded = ocrOnlyMode
        ) { body, refreshSummary ->
            body.addView(k.hairlineDivider())
            body.addView(k.toggleRow(
                label = UiStrings.s("Chuyển ảnh xám", "Grayscale"),
                checked = preprocessGrayscale
            ) { isOn ->
                preprocessGrayscale = isOn
                this@buildScanTab.prefs.edit().putBoolean("preprocess_grayscale", isOn).apply()
                cachedLayouts = null
                cachedFrameHash = 0L
                refreshSummary()
            })

            body.addView(k.hairlineDivider())
            body.addView(k.toggleRow(
                label = "Final Sweep",
                checked = finalSweepEnabled
            ) { isOn ->
                finalSweepEnabled = isOn
                this@buildScanTab.prefs.edit().putBoolean("final_sweep", isOn).apply()
                cachedLayouts = null
                cachedFrameHash = 0L
                refreshSummary()
            })

            body.addView(k.hairlineDivider())
            body.addView(k.toggleRow(
                label = "OCR Test mode",
                checked = ocrOnlyMode
            ) { isOn ->
                ocrOnlyMode = isOn
                clearCachedMasks()
                cachedLayouts = null
                cachedFrameHash = 0L
                refreshSummary()
                updateStatusSummary()
            })
        })

        col
    }
}
