package com.mangatranslator.service

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.mangatranslator.ocr.SourceLanguage
import com.mangatranslator.translate.CloudflareTranslateClient
import com.mangatranslator.translate.GroqTranslateClient
import com.mangatranslator.translate.LocalGemmaModelDownloader
import com.mangatranslator.translate.MlKitTranslateClient
import com.mangatranslator.translate.NvidiaNimTranslateClient
import com.mangatranslator.translate.TargetLanguage
import com.mangatranslator.translate.TranslationEngine
import com.mangatranslator.util.UiStrings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Tab 0 — Dịch (Translate):
 *   1. Compact 1-row Source/Target language bar
 *   2. Translation Engine selector + conditional API Key Manager / Gemma 4 Offline downloader
 *   3. Context-aware Translation Options (only shows options applicable to active engine)
 */
internal fun QuickPanelController.buildEngineTab(panelView: FrameLayout): View {
    return with(service) {
        val k = kit
        val col = LinearLayout(service).apply { orientation = LinearLayout.VERTICAL }

        // 1. Compact 1-row Language bar: [ JP | EN | CN ] → [ Target ▾ ]
        var onLanguagePairChanged: (() -> Unit)? = null
        val langCard = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = k.borderedBg(k.CARD, k.BORDER, 12)
            setPadding(dpToPx(10), dpToPx(8), dpToPx(10), dpToPx(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dpToPx(10) }
        }

        val srcCtrl = k.segmentedControl(
            options = listOf(
                SourceLanguage.JAPANESE to "JP",
                SourceLanguage.ENGLISH  to "EN",
                SourceLanguage.CHINESE  to "CN"
            ),
            selected = ocrRouter.selectedLanguage,
            compact = true
        ) { lang ->
            ocrRouter.selectedLanguage = lang
            translationRouter.setSourceLanguage(lang)
            val code = when (lang) {
                SourceLanguage.JAPANESE -> "JP"
                SourceLanguage.ENGLISH  -> "EN"
                SourceLanguage.CHINESE  -> "CN"
            }
            this@buildEngineTab.prefs.edit().putString("source_language", code).apply()
            ocrRouter.releaseInactiveSessions()
            cachedLayouts = null
            cachedFrameHash = 0L
            updateLangButton()
            updateStatusSummary()
            onLanguagePairChanged?.invoke()
        }
        srcCtrl.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.05f)
        langCard.addView(srcCtrl)

        langCard.addView(TextView(service).apply {
            text = "→"
            textSize = 12f
            setTextColor(k.MUTED_FG)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dpToPx(6)
                marginEnd = dpToPx(6)
            }
        })

        // Target language trigger button (dedicated label + rotating chevron prevents BiDi reordering)
        val tgtLabelTv = TextView(service).apply {
            text = currentTargetLanguage.displayName
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(k.CARD_FG)
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tgtChevronTv = TextView(service).apply {
            text = "▾"
            textSize = 12f
            setTextColor(k.MUTED_FG)
            gravity = Gravity.CENTER
            setPadding(dpToPx(6), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val tgtTrigger = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            background = k.rippleBg(k.borderedBg(k.SEC_50, k.BORDER, 9), 9)
            setPadding(dpToPx(10), dpToPx(8), dpToPx(10), dpToPx(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.45f)
            addView(tgtLabelTv)
            addView(tgtChevronTv)
        }
        val langDropdown = LanguageDropdownMenu(
            context = service,
            kit = k,
            hostRoot = panelView,
            anchorView = tgtTrigger,
            chevronView = tgtChevronTv,
            dpToPx = ::dpToPx,
            getSelected = { currentTargetLanguage },
            onSelect = { lang ->
                currentTargetLanguage = lang
                translationRouter.setTargetLanguage(lang)
                this@buildEngineTab.prefs.edit().putString("target_language", lang.prefCode).apply()
                cachedLayouts = null
                cachedFrameHash = 0L
                tgtLabelTv.text = lang.displayName
                updateStatusSummary()
                onLanguagePairChanged?.invoke()
            }
        )
        this@buildEngineTab.dismissPopupAction = {
            if (langDropdown.isShowing) {
                langDropdown.dismiss()
                true
            } else {
                false
            }
        }
        tgtTrigger.setOnClickListener { langDropdown.toggle() }

        langCard.addView(tgtTrigger)
        col.addView(langCard)

        // 2. Công cụ dịch & API Keys / Gemma 4 Offline
        fun keysForEngine(engine: TranslationEngine): List<String> = when (engine) {
            TranslationEngine.GEMINI       -> if (isGeminiClientInitialized) geminiClient.getKeys() else emptyList()
            TranslationEngine.GROQ         -> if (isGroqInitialized) groqClient.getKeys() else emptyList()
            TranslationEngine.CLOUDFLARE   -> if (isCloudflareInitialized) cloudflareClient.getKeys() else emptyList()
            TranslationEngine.NVIDIA_NIM   -> if (isNvidiaNimInitialized) nvidiaNimClient.getKeys() else emptyList()
            TranslationEngine.GOOGLE       -> emptyList()
            TranslationEngine.LOCAL_GEMMA4 -> emptyList()
        }

        val engineDropdownContainer = FrameLayout(service).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val apiRowContainer = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val engineModelOptionsContainer = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val optionsContainer = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val aiTuningContainer = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        lateinit var rebuildEngineDropdown: () -> Unit
        lateinit var rebuildOptions: (TranslationEngine) -> Unit
        var gemmaObserverJob: Job? = null
        apiRowContainer.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) {
                gemmaObserverJob?.cancel()
                gemmaObserverJob = null
            }
        })

        var mlKitScanSeq = 0
        fun rebuildApiRow(engine: TranslationEngine) {
            gemmaObserverJob?.cancel()
            gemmaObserverJob = null
            apiRowContainer.removeAllViews()
            when (engine) {
                TranslationEngine.GOOGLE -> {
                    apiRowContainer.visibility = View.GONE
                }
                TranslationEngine.LOCAL_GEMMA4 -> {
                    apiRowContainer.visibility = View.VISIBLE
                    val box = LinearLayout(service).apply {
                        orientation = LinearLayout.VERTICAL
                        background = k.borderedBg(k.SEC_50, k.BORDER, 10)
                        setPadding(dpToPx(12), dpToPx(10), dpToPx(12), dpToPx(10))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = dpToPx(8) }
                    }
                    val statusTv = TextView(service).apply {
                        textSize = 12f
                        setTextColor(k.CARD_FG)
                    }
                    val progressTv = TextView(service).apply {
                        textSize = 11f
                        setTextColor(k.MUTED_FG)
                        setPadding(0, dpToPx(4), 0, dpToPx(4))
                        visibility = View.GONE
                    }
                    val progressBar = ProgressBar(
                        service,
                        null,
                        android.R.attr.progressBarStyleHorizontal
                    ).apply {
                        max = 100
                        progressTintList = ColorStateList.valueOf(k.PRIMARY)
                        progressBackgroundTintList = ColorStateList.valueOf(k.SECONDARY)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            dpToPx(6)
                        ).apply { bottomMargin = dpToPx(8) }
                        visibility = View.GONE
                    }
                    val savedUrl = this@buildEngineTab.prefs.getString(
                        LocalGemmaModelDownloader.PREF_MODEL_URL,
                        LocalGemmaModelDownloader.DEFAULT_MODEL_URL
                    ) ?: LocalGemmaModelDownloader.DEFAULT_MODEL_URL
                    val urlInput = EditText(service).apply {
                        setText(savedUrl)
                        hint = "Hugging Face /resolve/... URL"
                        setHintTextColor(k.MUTED_FG)
                        setTextColor(k.CARD_FG)
                        textSize = 11f
                        isSingleLine = true
                        ellipsize = TextUtils.TruncateAt.END
                        background = k.borderedBg(k.BG, k.BORDER, 8)
                        setPadding(dpToPx(10), dpToPx(8), dpToPx(10), dpToPx(8))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply {
                            topMargin = dpToPx(8)
                            bottomMargin = dpToPx(8)
                        }
                    }

                    val btnRow = LinearLayout(service).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    val primaryBtn = TextView(service).apply {
                        textSize = 12f
                        setTextColor(k.PRIMARY_FG)
                        typeface = Typeface.DEFAULT_BOLD
                        gravity = Gravity.CENTER
                        background = k.roundBg(k.PRIMARY, 8)
                        setPadding(dpToPx(14), dpToPx(9), dpToPx(14), dpToPx(9))
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    var armedDelete = false
                    val dangerBtn = TextView(service).apply {
                        textSize = 12f
                        setTextColor(k.DESTRUCTIVE)
                        typeface = Typeface.DEFAULT_BOLD
                        gravity = Gravity.CENTER
                        background = k.borderedBg(k.DESTR_15, k.BORDER, 8)
                        setPadding(dpToPx(14), dpToPx(9), dpToPx(14), dpToPx(9))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { marginStart = dpToPx(8) }
                    }

                    fun renderGemmaState(dlState: LocalGemmaModelDownloader.DownloadState) {
                        val summary = if (isLocalGemmaInitialized) localGemmaClient.modelSummary() else null
                        val currentUrl = urlInput.text.toString().ifBlank { LocalGemmaModelDownloader.DEFAULT_MODEL_URL }
                        val partBytes = if (isLocalGemmaInitialized) localGemmaDownloader.partialFileSize(currentUrl) else 0L

                        fun bindGemmaDownloadActions(idleLabel: String) {
                            urlInput.visibility = View.VISIBLE
                            primaryBtn.visibility = View.VISIBLE
                            primaryBtn.text = if (partBytes > 0L) {
                                val mb = LocalGemmaModelDownloader.formatMb(partBytes)
                                UiStrings.s("Tải tiếp (${mb} MB)", "Resume (${mb} MB)")
                            } else {
                                idleLabel
                            }
                            primaryBtn.setOnClickListener {
                                val raw = urlInput.text.toString()
                                val validUrl = runCatching { LocalGemmaModelDownloader.requireHttpsDownloadUrl(raw) }.getOrNull()
                                if (validUrl != null) {
                                    urlInput.setText(validUrl)
                                    this@buildEngineTab.prefs.edit().putString(LocalGemmaModelDownloader.PREF_MODEL_URL, validUrl).apply()
                                }
                                localGemmaDownloader.startOrResumeDownload(validUrl ?: raw) {
                                    serviceScope.launch(Dispatchers.Main) { rebuildEngineDropdown() }
                                }
                            }
                            dangerBtn.visibility = if (partBytes > 0L) View.VISIBLE else View.GONE
                            dangerBtn.text = UiStrings.s("Xóa tạm", "Clear")
                            dangerBtn.setTextColor(k.DESTRUCTIVE)
                            dangerBtn.background = k.borderedBg(k.DESTR_15, k.BORDER, 8)
                            dangerBtn.layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply { marginStart = dpToPx(8) }
                            dangerBtn.setOnClickListener {
                                localGemmaDownloader.deleteInstalledModels()
                                renderGemmaState(LocalGemmaModelDownloader.DownloadState.Idle)
                            }
                        }

                        when (dlState) {
                            is LocalGemmaModelDownloader.DownloadState.Downloading -> {
                                armedDelete = false
                                statusTv.text = UiStrings.s("Đang tải model Gemma 4", "Downloading Gemma 4 model")
                                statusTv.setTextColor(k.CARD_FG)
                                val speedMb = dlState.speedBytesPerSec / (1024.0 * 1024.0)
                                val speedStr = if (speedMb >= 0.1) " · ${"%.1f".format(speedMb)} MB/s" else ""
                                progressTv.text = LocalGemmaModelDownloader.formatProgressText(
                                    dlState.downloadedBytes,
                                    dlState.totalBytes
                                ) + speedStr
                                progressTv.visibility = View.VISIBLE
                                progressBar.visibility = View.VISIBLE
                                if (dlState.totalBytes > 0L) {
                                    progressBar.isIndeterminate = false
                                    progressBar.progress = ((dlState.downloadedBytes * 100L) / dlState.totalBytes)
                                        .toInt().coerceIn(0, 100)
                                } else {
                                    progressBar.isIndeterminate = true
                                }
                                urlInput.visibility = View.GONE
                                primaryBtn.visibility = View.GONE
                                dangerBtn.visibility = View.VISIBLE
                                dangerBtn.text = UiStrings.s("Hủy", "Cancel")
                                dangerBtn.setTextColor(k.CARD_FG)
                                dangerBtn.background = k.borderedBg(k.SECONDARY, k.BORDER, 8)
                                dangerBtn.layoutParams = LinearLayout.LayoutParams(
                                    LinearLayout.LayoutParams.MATCH_PARENT,
                                    LinearLayout.LayoutParams.WRAP_CONTENT
                                )
                                dangerBtn.setOnClickListener {
                                    localGemmaDownloader.cancelDownload()
                                }
                            }
                            is LocalGemmaModelDownloader.DownloadState.Installing -> {
                                armedDelete = false
                                statusTv.text = UiStrings.s("Đang cài đặt model...", "Installing model...")
                                statusTv.setTextColor(k.CARD_FG)
                                progressTv.visibility = View.GONE
                                progressBar.visibility = View.VISIBLE
                                progressBar.isIndeterminate = true
                                urlInput.visibility = View.GONE
                                primaryBtn.visibility = View.GONE
                                dangerBtn.visibility = View.GONE
                            }
                            is LocalGemmaModelDownloader.DownloadState.Error -> {
                                armedDelete = false
                                statusTv.text = UiStrings.s("Lỗi tải: ${dlState.message}", "Error: ${dlState.message}")
                                statusTv.setTextColor(k.DESTRUCTIVE)
                                progressTv.visibility = View.GONE
                                progressBar.visibility = View.GONE
                                bindGemmaDownloadActions(UiStrings.s("Thử lại", "Retry"))
                            }
                            LocalGemmaModelDownloader.DownloadState.Idle -> {
                                progressTv.visibility = View.GONE
                                progressBar.visibility = View.GONE
                                if (summary != null) {
                                    statusTv.text = UiStrings.s("Sẵn sàng: $summary", "Ready: $summary")
                                    statusTv.setTextColor(k.CARD_FG)
                                    urlInput.visibility = View.GONE
                                    primaryBtn.visibility = View.GONE
                                    dangerBtn.visibility = View.VISIBLE
                                    dangerBtn.text = if (armedDelete) {
                                        UiStrings.s("Xác nhận xóa model?", "Confirm delete?")
                                    } else {
                                        UiStrings.s("Xóa model", "Delete model")
                                    }
                                    dangerBtn.setTextColor(k.DESTRUCTIVE)
                                    dangerBtn.background = k.borderedBg(k.DESTR_15, k.BORDER, 8)
                                    dangerBtn.layoutParams = LinearLayout.LayoutParams(
                                        LinearLayout.LayoutParams.MATCH_PARENT,
                                        LinearLayout.LayoutParams.WRAP_CONTENT
                                    ).apply { topMargin = dpToPx(8) }
                                    dangerBtn.setOnClickListener {
                                        if (!armedDelete) {
                                            armedDelete = true
                                            dangerBtn.text = UiStrings.s("Xác nhận xóa model?", "Confirm delete?")
                                            dangerBtn.postDelayed({
                                                if (armedDelete) {
                                                    armedDelete = false
                                                    if (dangerBtn.isAttachedToWindow) {
                                                        dangerBtn.text = UiStrings.s("Xóa model", "Delete model")
                                                    }
                                                }
                                            }, 2500L)
                                        } else {
                                            armedDelete = false
                                            localGemmaDownloader.deleteInstalledModels()
                                            rebuildEngineDropdown()
                                            renderGemmaState(LocalGemmaModelDownloader.DownloadState.Idle)
                                        }
                                    }
                                } else {
                                    armedDelete = false
                                    statusTv.text = UiStrings.s(
                                        "Chưa cài model Gemma 4 (~2.67 GB)",
                                        "Gemma 4 model not installed (~2.67 GB)"
                                    )
                                    statusTv.setTextColor(k.MUTED_FG)
                                    bindGemmaDownloadActions(UiStrings.s("Tải model", "Download model"))
                                }
                            }
                        }
                    }

                    btnRow.addView(primaryBtn)
                    btnRow.addView(dangerBtn)
                    box.addView(statusTv)
                    box.addView(progressTv)
                    box.addView(progressBar)
                    box.addView(urlInput)
                    box.addView(btnRow)
                    apiRowContainer.addView(box)

                    if (isLocalGemmaInitialized) {
                        gemmaObserverJob = serviceScope.launch {
                            localGemmaDownloader.state.collect { st ->
                                withContext(Dispatchers.Main) {
                                    if (apiRowContainer.isAttachedToWindow) {
                                        renderGemmaState(st)
                                    }
                                }
                            }
                        }
                    } else {
                        renderGemmaState(LocalGemmaModelDownloader.DownloadState.Idle)
                    }
                }
                else -> {
                    apiRowContainer.visibility = View.VISIBLE
                    val divider = k.hairlineDivider().apply {
                        (layoutParams as LinearLayout.LayoutParams).topMargin = dpToPx(8)
                    }
                    apiRowContainer.addView(divider)
                    val count = keysForEngine(engine).size
                    val countLabel = if (count == 0) {
                        UiStrings.s("Chưa có", "None")
                    } else {
                        "$count key"
                    }
                    apiRowContainer.addView(k.navButton(
                        label = UiStrings.manageApiKeys,
                        valueText = countLabel
                    ) {
                        openApiManager {
                            rebuildEngineDropdown()
                            rebuildApiRow(translationRouter.activeEngine)
                        }
                    })
                }
            }
        }

        rebuildOptions = { engine ->
            engineModelOptionsContainer.removeAllViews()
            optionsContainer.removeAllViews()
            aiTuningContainer.removeAllViews()
            val vis = QuickPanelLayoutHelper.optionsForEngine(engine)

            // Model-specific toggles live directly inside Card 2 (Công cụ dịch)
            if (vis.showHeavyModel) {
                engineModelOptionsContainer.addView(k.hairlineDivider())
                val qualityInit = this@buildEngineTab.prefs.getBoolean("prefer_quality_model", false)
                engineModelOptionsContainer.addView(k.toggleRow(
                    label = UiStrings.s("Mô hình nặng", "Heavy Model"),
                    checked = qualityInit
                ) { qualityOn ->
                    this@buildEngineTab.prefs.edit().putBoolean("prefer_quality_model", qualityOn).apply()
                    if (isGroqInitialized) {
                        groqClient.setModel(if (qualityOn) GroqTranslateClient.MODEL_70B else GroqTranslateClient.MODEL_8B)
                    }
                    if (isCloudflareInitialized) {
                        cloudflareClient.setModel(if (qualityOn) CloudflareTranslateClient.MODEL_QUALITY else CloudflareTranslateClient.MODEL_SPEED)
                    }
                    if (isNvidiaNimInitialized) {
                        nvidiaNimClient.setModel(if (qualityOn) NvidiaNimTranslateClient.MODEL_QUALITY else NvidiaNimTranslateClient.MODEL_SPEED)
                    }
                    if (isGeminiClientInitialized) {
                        geminiClient.resetModelIndex()
                    }
                    rebuildEngineDropdown()
                })
            }

            if (vis.showThinkingMode) {
                engineModelOptionsContainer.addView(k.hairlineDivider())
                val thinkInit = this@buildEngineTab.prefs.getBoolean("thinking_mode", false)
                engineModelOptionsContainer.addView(k.toggleRow(
                    label = "Thinking Mode",
                    checked = thinkInit
                ) { thinkOn ->
                    this@buildEngineTab.prefs.edit().putBoolean("thinking_mode", thinkOn).apply()
                })
            }
            engineModelOptionsContainer.visibility =
                if (engineModelOptionsContainer.childCount > 0) View.VISIBLE else View.GONE

            // Daily translation options live in Card 3 (Tùy chọn dịch)
            fun addRow(view: View) {
                if (optionsContainer.childCount > 0) {
                    optionsContainer.addView(k.hairlineDivider())
                }
                optionsContainer.addView(view)
            }

            addRow(k.toggleRow(
                label = UiStrings.s("Phân biệt bóng thoại", "Bubble Type Distinction"),
                checked = translationRouter.bubbleDistinctionEnabled
            ) { enabled ->
                translationRouter.setBubbleDistinctionEnabled(enabled)
                bubbleOverlayRenderer.setBubbleDistinctionEnabled(enabled)
                this@buildEngineTab.prefs.edit().putBoolean("bubble_distinction_enabled", enabled).apply()
                cachedLayouts = null
                cachedFrameHash = 0L
            })

            val ruleCount = translationRouter.wordReplacementRules.size
            val repValueText = if (!translationRouter.wordReplacementsEnabled) {
                UiStrings.s("Tắt", "Off")
            } else if (ruleCount == 0) {
                UiStrings.s("Trống", "Empty")
            } else {
                UiStrings.s("$ruleCount mục", "$ruleCount rules")
            }
            addRow(k.navButton(
                label = UiStrings.s("Từ điển thay thế", "Word Replacements"),
                valueText = repValueText
            ) {
                openWordReplacementManager {
                    rebuildOptions(translationRouter.activeEngine)
                }
            })

            addRow(k.toggleRow(
                label = "Streaming",
                checked = streamingTranslation
            ) { streamOn ->
                streamingTranslation = streamOn
                this@buildEngineTab.prefs.edit().putBoolean("streaming_translation", streamOn).apply()
            })

            addRow(k.toggleRow(
                label = UiStrings.s("Bộ nhớ đệm", "Cache"),
                checked = useCache
            ) { cacheOn ->
                useCache = cacheOn
                translationRouter.useCache = cacheOn
                this@buildEngineTab.prefs.edit().putBoolean("use_cache", cacheOn).apply()
                if (!cacheOn) {
                    cachedLayouts = null
                    cachedFrameHash = 0L
                    translationRouter.clearVnHistory()
                    translationRouter.clearMangaHistory()
                }
            })

            if (vis.showClearContext) {
                lateinit var clearBtn: TextView
                clearBtn = k.actionButton(
                    label = UiStrings.s("Xóa lịch sử ngữ cảnh", "Clear Context History"),
                    color = k.CARD_FG,
                    bgColor = k.SECONDARY,
                    borderColor = k.BORDER
                ) {
                    translationRouter.clearVnHistory()
                    translationRouter.clearMangaHistory()
                    clearBtn.text = UiStrings.s("Đã xóa ngữ cảnh", "Context cleared")
                    clearBtn.setTextColor(k.MUTED_FG)
                    clearBtn.postDelayed({
                        if (clearBtn.isAttachedToWindow) {
                            clearBtn.text = UiStrings.s("Xóa lịch sử ngữ cảnh", "Clear Context History")
                            clearBtn.setTextColor(k.CARD_FG)
                        }
                    }, 1200L)
                } as TextView
                (clearBtn.layoutParams as? LinearLayout.LayoutParams)?.apply {
                    topMargin = dpToPx(8)
                    bottomMargin = dpToPx(2)
                }
                optionsContainer.addView(clearBtn)
            }

            // Card 4 (Collapsible): AI Tuning (Temperature) — only for LLM/Gemma engines
            if (vis.showTemperature) {
                aiTuningContainer.visibility = View.VISIBLE
                aiTuningContainer.addView(k.collapsibleSection(
                    title = UiStrings.s("Tinh chỉnh AI", "AI Tuning"),
                    summaryProvider = {
                        QuickPanelLayoutHelper.aiTuningSummary(
                            this@buildEngineTab.prefs.getFloat("translate_temperature", 0.3f)
                        )
                    },
                    initiallyExpanded = false
                ) { body, refreshSummary ->
                    body.addView(k.hairlineDivider())
                    body.addView(k.sliderRow(
                        label = "Temperature",
                        value = (this@buildEngineTab.prefs.getFloat("translate_temperature", 0.3f) * 100).toInt(),
                        min = 0,
                        max = 100,
                        step = 5,
                        format = { v -> "%.2f".format(v / 100f) }
                    ) { value ->
                        this@buildEngineTab.prefs.edit().putFloat("translate_temperature", value / 100f).apply()
                        refreshSummary()
                    })
                })
            } else {
                aiTuningContainer.visibility = View.GONE
            }
        }

        rebuildEngineDropdown = {
            engineDropdownContainer.removeAllViews()
            val localStatus = if (isLocalGemmaInitialized && localGemmaClient.hasModel()) {
                UiStrings.s("Sẵn sàng", "Ready")
            } else {
                UiStrings.s("Chưa có file", "No model")
            }
            val engines = listOf(
                TranslationEngine.GEMINI       to "Gemini (${if (isGeminiClientInitialized) geminiClient.activeModel else "..."})",
                TranslationEngine.GROQ         to "Groq (${if (isGroqInitialized) groqClient.activeModel else "..."})",
                TranslationEngine.CLOUDFLARE   to "Cloudflare (${if (isCloudflareInitialized) cloudflareClient.activeModel.substringAfterLast('/') else "..."})",
                TranslationEngine.NVIDIA_NIM   to "NVIDIA NIM (${if (isNvidiaNimInitialized) nvidiaNimClient.activeModel.substringAfterLast('/') else "..."})",
                TranslationEngine.GOOGLE       to "Google Translate",
                TranslationEngine.LOCAL_GEMMA4 to "Gemma 4 Offline ($localStatus)"
            )

            val isGoogleActive = translationRouter.activeEngine == TranslationEngine.GOOGLE
            val srcCode = MlKitTranslateClient.langCode(ocrRouter.selectedLanguage)
            val tgtLang = currentTargetLanguage
            val tgtCode = MlKitTranslateClient.langCode(tgtLang)
            val showInlineMlKit = isGoogleActive && srcCode != tgtCode

            val inlineMlKitBtn: TextView? = if (showInlineMlKit) {
                TextView(service).apply {
                    textSize = 11f
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    setPadding(dpToPx(9), dpToPx(5), dpToPx(9), dpToPx(5))
                    visibility = View.GONE
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = dpToPx(8) }
                }
            } else null

            val engineDropdownHandle = k.dropdownSelectWithHandle(
                options = engines,
                selectedKey = translationRouter.activeEngine,
                sublabels = UiStrings.engineSubs,
                badges = engines.map { (engine, _) ->
                    if (engine == TranslationEngine.GOOGLE && showInlineMlKit) return@map null
                    val s = translationRouter.statsFor(engine)
                    if (s.total > 0) {
                        val sb = android.text.SpannableStringBuilder()
                        val okStr = s.ok.toString()
                        sb.append(okStr)
                        sb.setSpan(
                            android.text.style.ForegroundColorSpan(0xFF4ADE80.toInt()),
                            0,
                            okStr.length,
                            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                        if (s.fail > 0) {
                            val sepStart = sb.length
                            sb.append(" / ")
                            sb.setSpan(
                                android.text.style.ForegroundColorSpan(k.MUTED_FG),
                                sepStart,
                                sb.length,
                                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                            )
                            val failStart = sb.length
                            sb.append(s.fail.toString())
                            sb.setSpan(
                                android.text.style.ForegroundColorSpan(k.DESTRUCTIVE),
                                failStart,
                                sb.length,
                                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                            )
                        }
                        TextView(service).apply {
                            text = sb
                            textSize = 11f
                            typeface = Typeface.DEFAULT_BOLD
                            gravity = Gravity.END
                        }
                    } else null
                },
                triggerAction = inlineMlKitBtn
            ) { engine ->
                translationRouter.activeEngine = engine
                this@buildEngineTab.prefs.edit().putString("translation_engine", engine.name).apply()
                rebuildEngineDropdown()
                rebuildApiRow(engine)
                rebuildOptions(engine)
                updateStatusSummary()
            }
            engineDropdownContainer.addView(engineDropdownHandle.root)

            if (inlineMlKitBtn != null) {
                val triggerSub = engineDropdownHandle.triggerSub
                val pairLabel = "${srcCode.uppercase()}→${tgtLang.shortCode}"

                fun bindMlKitInline() {
                    val seq = ++mlKitScanSeq
                    lateinit var onDownloadFinished: (Boolean) -> Unit
                    fun bindDownloadButton(label: String) {
                        inlineMlKitBtn.visibility = View.VISIBLE
                        inlineMlKitBtn.isEnabled = true
                        inlineMlKitBtn.text = label
                        inlineMlKitBtn.setTextColor(k.PRIMARY_FG)
                        inlineMlKitBtn.background = k.roundBg(k.PRIMARY, 7)
                        inlineMlKitBtn.setOnClickListener {
                            inlineMlKitBtn.isEnabled = false
                            inlineMlKitBtn.text = UiStrings.s("Đang tải...", "Loading...")
                            inlineMlKitBtn.setTextColor(k.MUTED_FG)
                            inlineMlKitBtn.background = k.borderedBg(k.SECONDARY, k.BORDER, 7)
                            triggerSub.text = UiStrings.s(
                                "miễn phí · đang tải gói $pairLabel...",
                                "free · downloading $pairLabel..."
                            )
                            triggerSub.setTextColor(k.CARD_FG)
                            googleClient.downloadOfflineModel(onDownloadFinished)
                        }
                    }

                    onDownloadFinished = { ok: Boolean ->
                        inlineMlKitBtn.post {
                            if (seq != mlKitScanSeq) return@post
                            if (ok) {
                                bindMlKitInline()
                            } else {
                                triggerSub.text = UiStrings.s(
                                    "miễn phí · lỗi tải gói $pairLabel",
                                    "free · download failed ($pairLabel)"
                                )
                                triggerSub.setTextColor(k.DESTRUCTIVE)
                                bindDownloadButton(UiStrings.s("Thử lại", "Retry"))
                            }
                        }
                    }

                    if (googleClient.isDownloadingOfflineModel()) {
                        triggerSub.text = UiStrings.s("miễn phí · đang tải gói $pairLabel...", "free · downloading $pairLabel...")
                        triggerSub.setTextColor(k.CARD_FG)
                        inlineMlKitBtn.visibility = View.VISIBLE
                        inlineMlKitBtn.isEnabled = false
                        inlineMlKitBtn.text = UiStrings.s("Đang tải...", "Loading...")
                        inlineMlKitBtn.setTextColor(k.MUTED_FG)
                        inlineMlKitBtn.background = k.borderedBg(k.SECONDARY, k.BORDER, 7)
                        if (googleClient.attachOfflineDownloadListener(onDownloadFinished)) {
                            return
                        }
                    }

                    triggerSub.text = UiStrings.s("miễn phí · kiểm tra gói offline...", "free · checking offline pack...")
                    triggerSub.setTextColor(k.MUTED_FG)
                    inlineMlKitBtn.visibility = View.GONE

                    googleClient.checkMissingOfflineModels { missing ->
                        inlineMlKitBtn.post {
                            if (seq != mlKitScanSeq) return@post
                            if (missing.isEmpty()) {
                                triggerSub.text = UiStrings.s("miễn phí · offline sẵn sàng ($pairLabel)", "free · offline ready ($pairLabel)")
                                triggerSub.setTextColor(k.MUTED_FG)
                                if (tgtLang != TargetLanguage.ENGLISH) {
                                    inlineMlKitBtn.visibility = View.VISIBLE
                                    inlineMlKitBtn.isEnabled = true
                                    inlineMlKitBtn.text = UiStrings.s("Xóa", "Delete")
                                    inlineMlKitBtn.setTextColor(k.DESTRUCTIVE)
                                    inlineMlKitBtn.background = k.borderedBg(k.DESTR_15, k.BORDER, 7)
                                    inlineMlKitBtn.setOnClickListener {
                                        inlineMlKitBtn.isEnabled = false
                                        googleClient.deleteOfflineTargetModel {
                                            inlineMlKitBtn.post { bindMlKitInline() }
                                        }
                                    }
                                } else {
                                    inlineMlKitBtn.visibility = View.GONE
                                }
                            } else {
                                val missingStr = missing.joinToString("+") { it.uppercase() }
                                triggerSub.text = UiStrings.s(
                                    "miễn phí · chưa tải gói $missingStr",
                                    "free · missing $missingStr pack"
                                )
                                triggerSub.setTextColor(k.CARD_FG)
                                bindDownloadButton(UiStrings.s("Tải gói", "Download"))
                            }
                        }
                    }
                }
                bindMlKitInline()
            }
        }

        onLanguagePairChanged = {
            if (translationRouter.activeEngine == TranslationEngine.GOOGLE) {
                rebuildEngineDropdown()
            }
        }

        rebuildEngineDropdown()
        rebuildApiRow(translationRouter.activeEngine)
        rebuildOptions(translationRouter.activeEngine)

        col.addView(k.section(
            title = UiStrings.s("Công cụ dịch", "Translation Engine")
        ) { body ->
            body.addView(engineDropdownContainer)
            body.addView(apiRowContainer)
            body.addView(engineModelOptionsContainer)
        })

        // 3. Tùy chọn dịch (Streamlined daily controls)
        col.addView(k.section(
            title = UiStrings.s("Tùy chọn dịch", "Options")
        ) { body ->
            body.addView(optionsContainer)
        })

        // 4. Tinh chỉnh AI (Collapsible Temperature, AI/Gemma only)
        col.addView(aiTuningContainer)

        col
    }
}
