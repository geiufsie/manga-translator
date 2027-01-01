package com.mangatranslator.service

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.*
import com.mangatranslator.translate.CloudflareTranslateClient
import com.mangatranslator.translate.GroqTranslateClient
import com.mangatranslator.translate.NvidiaNimTranslateClient
import com.mangatranslator.translate.TranslationEngine
import com.mangatranslator.util.ApiKeySanitizer
import com.mangatranslator.util.ApiKeyUsageTracker
import com.mangatranslator.util.UiStrings
import com.mangatranslator.util.maskApiKey
import com.mangatranslator.util.saveCloudflareKeys
import com.mangatranslator.util.saveGeminiKeys
import com.mangatranslator.util.saveGroqKeys
import com.mangatranslator.util.saveNvidiaKeys
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * QuickPanelApiManager — Compact API key manager overlay.
 */
internal fun QuickPanelController.buildApiManager(onBack: () -> Unit): View {
    val k = kit
    val ctx = service

    data class ProviderSpec(
        val engine: TranslationEngine,
        val shortName: String,
        val fullName: String,
        val keyIdxPref: String,
        val getKeys: () -> List<String>,
        val getCurrentIdx: () -> Int,
        val setCurrentIdx: (Int) -> Unit,
        val addKey: (String) -> Unit,
        val removeKey: (Int) -> Unit,
        val saveKeys: () -> Unit,
        val testKey: suspend (String) -> Result<String>
    )

    val providers = with(service) {
        listOf(
            ProviderSpec(
                engine = TranslationEngine.GEMINI,
                shortName = "Gemini",
                fullName = "Gemini",
                keyIdxPref = "keyIdx_gemini",
                getKeys = { geminiClient.getKeys() },
                getCurrentIdx = { geminiClient.currentKeyIndex },
                setCurrentIdx = { geminiClient.currentKeyIndex = it },
                addKey = { geminiClient.addKey(it) },
                removeKey = { geminiClient.removeKey(it) },
                saveKeys = { saveGeminiKeys(prefs, geminiClient.getKeys()) },
                testKey = { geminiClient.testKey(it) }
            ),
            ProviderSpec(
                engine = TranslationEngine.CLOUDFLARE,
                shortName = "Cloudflare",
                fullName = "Cloudflare",
                keyIdxPref = "keyIdx_cloudflare",
                getKeys = { cloudflareClient.getKeys() },
                getCurrentIdx = { cloudflareClient.currentKeyIndex },
                setCurrentIdx = { cloudflareClient.currentKeyIndex = it },
                addKey = { cloudflareClient.addKey(it) },
                removeKey = { cloudflareClient.removeKey(it) },
                saveKeys = { saveCloudflareKeys(prefs, cloudflareClient.getKeys()) },
                testKey = { cloudflareClient.testKey(it) }
            ),
            ProviderSpec(
                engine = TranslationEngine.NVIDIA_NIM,
                shortName = "NVIDIA",
                fullName = "NVIDIA NIM",
                keyIdxPref = "keyIdx_nvidia",
                getKeys = { nvidiaNimClient.getKeys() },
                getCurrentIdx = { nvidiaNimClient.currentKeyIndex },
                setCurrentIdx = { nvidiaNimClient.currentKeyIndex = it },
                addKey = { nvidiaNimClient.addKey(it) },
                removeKey = { nvidiaNimClient.removeKey(it) },
                saveKeys = { saveNvidiaKeys(prefs, nvidiaNimClient.getKeys()) },
                testKey = { nvidiaNimClient.testKey(it) }
            ),
            ProviderSpec(
                engine = TranslationEngine.GROQ,
                shortName = "Groq",
                fullName = "Groq",
                keyIdxPref = "keyIdx_groq",
                getKeys = { groqClient.getKeys() },
                getCurrentIdx = { groqClient.currentKeyIndex },
                setCurrentIdx = { groqClient.currentKeyIndex = it },
                addKey = { groqClient.addKey(it) },
                removeKey = { groqClient.removeKey(it) },
                saveKeys = { saveGroqKeys(prefs, groqClient.getKeys()) },
                testKey = { groqClient.testKey(it) }
            )
        )
    }

    var selectedProviderIdx = providers.indexOfFirst {
        it.engine == service.translationRouter.activeEngine
    }.let { if (it >= 0) it else 0 }

    val testedStatuses = mutableMapOf<String, Boolean?>()
    val testedErrors = mutableMapOf<String, String>()
    val drawerOpenState = mutableMapOf<TranslationEngine, Boolean>()

    // Root
    val root = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(k.BG)
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        )
    }

    // Header
    val header = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(k.BG)
        setPadding(k.dpToPx(14), k.dpToPx(6), k.dpToPx(14), k.dpToPx(10))
    }
    header.addView(TextView(ctx).apply {
        text = UiStrings.s("Quay lại", "Back")
        textSize = 12f
        setTextColor(k.CARD_FG)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = k.dpToPx(10) }
        background = k.borderedBg(k.SECONDARY, k.BORDER, 8)
        setPadding(k.dpToPx(12), k.dpToPx(6), k.dpToPx(12), k.dpToPx(6))
        setOnClickListener { onBack() }
    })
    header.addView(TextView(ctx).apply {
        text = UiStrings.s("Quản lý API Keys", "API Keys")
        textSize = 13.5f; setTextColor(k.CARD_FG); typeface = Typeface.DEFAULT_BOLD
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
    })
    val totalCountView = TextView(ctx).apply {
        textSize = 11f; setTextColor(k.MUTED_FG)
    }
    header.addView(totalCountView)
    root.addView(header)

    // Provider Tabs
    val tabScroll = HorizontalScrollView(ctx).apply {
        isHorizontalScrollBarEnabled = false
        setBackgroundColor(k.BG)
        setPadding(k.dpToPx(12), 0, k.dpToPx(12), k.dpToPx(10))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
    }
    val tabRow = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    tabScroll.addView(tabRow)
    root.addView(tabScroll)

    root.addView(View(ctx).apply {
        setBackgroundColor(k.BORDER)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1)
    })

    // Scrollable Body
    val scroll = ScrollView(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        )
        isVerticalScrollBarEnabled = true
    }
    val content = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(k.dpToPx(12), k.dpToPx(12), k.dpToPx(12), k.dpToPx(12))
    }
    scroll.addView(content)
    root.addView(scroll)

    fun updateHeaderCount() {
        val total = providers.sumOf { it.getKeys().size }
        totalCountView.text = "$total key"
    }

    lateinit var renderAll: () -> Unit

    fun renderTabs() {
        tabRow.removeAllViews()
        providers.forEachIndexed { idx, p ->
            val isSelected = idx == selectedProviderIdx
            val count = p.getKeys().size
            val pill = TextView(ctx).apply {
                text = "${p.shortName} ($count)"
                textSize = 11.5f
                setTextColor(if (isSelected) k.PRIMARY else k.MUTED_FG)
                typeface = if (isSelected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                background = if (isSelected) {
                    k.borderedBg(k.PRIMARY_15, k.PRIMARY, 8)
                } else {
                    k.borderedBg(k.CARD, k.BORDER, 8)
                }
                setPadding(k.dpToPx(10), k.dpToPx(6), k.dpToPx(10), k.dpToPx(6))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = k.dpToPx(6) }
                setOnClickListener {
                    if (selectedProviderIdx != idx) {
                        selectedProviderIdx = idx
                        scroll.scrollTo(0, 0)
                        renderAll()
                    }
                }
            }
            tabRow.addView(pill)
        }
    }

    fun buildProviderConfigSection(spec: ProviderSpec): View? = with(service) {
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = k.dpToPx(10) }
        }

        when (spec.engine) {
            TranslationEngine.GEMINI -> {
                var qualityOn = prefs.getBoolean("prefer_quality_model", false)
                val segRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                lateinit var speedBtn: TextView
                lateinit var qualityBtn: TextView
                val modelLabel = TextView(ctx).apply {
                    textSize = 10f; setTextColor(k.MUTED_FG); typeface = Typeface.MONOSPACE
                    setPadding(0, k.dpToPx(5), 0, 0)
                }
                fun styleSeg() {
                    speedBtn.background = if (!qualityOn) k.borderedBg(k.PRIMARY_15, k.PRIMARY, 8) else k.roundBg(k.SECONDARY, 8)
                    speedBtn.setTextColor(if (!qualityOn) k.PRIMARY else k.MUTED_FG)
                    speedBtn.typeface = if (!qualityOn) Typeface.DEFAULT_BOLD else Typeface.DEFAULT

                    qualityBtn.background = if (qualityOn) k.borderedBg(k.PRIMARY_15, k.PRIMARY, 8) else k.roundBg(k.SECONDARY, 8)
                    qualityBtn.setTextColor(if (qualityOn) k.PRIMARY else k.MUTED_FG)
                    qualityBtn.typeface = if (qualityOn) Typeface.DEFAULT_BOLD else Typeface.DEFAULT

                    modelLabel.text = geminiClient.activeModel
                }
                speedBtn = TextView(ctx).apply {
                    text = UiStrings.s("Tốc độ", "Speed")
                    textSize = 11.5f; gravity = Gravity.CENTER
                    setPadding(k.dpToPx(8), k.dpToPx(7), k.dpToPx(8), k.dpToPx(7))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = k.dpToPx(6)
                    }
                    setOnClickListener {
                        if (qualityOn) {
                            qualityOn = false
                            prefs.edit().putBoolean("prefer_quality_model", false).apply()
                            geminiClient.resetModelIndex()
                            styleSeg()
                        }
                    }
                }
                qualityBtn = TextView(ctx).apply {
                    text = UiStrings.s("Chất lượng", "Quality")
                    textSize = 11.5f; gravity = Gravity.CENTER
                    setPadding(k.dpToPx(8), k.dpToPx(7), k.dpToPx(8), k.dpToPx(7))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    setOnClickListener {
                        if (!qualityOn) {
                            qualityOn = true
                            prefs.edit().putBoolean("prefer_quality_model", true).apply()
                            geminiClient.resetModelIndex()
                            styleSeg()
                        }
                    }
                }
                styleSeg()
                segRow.addView(speedBtn)
                segRow.addView(qualityBtn)
                box.addView(segRow)
                box.addView(modelLabel)
                box
            }
            TranslationEngine.CLOUDFLARE -> {
                val acctRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, 0, 0, k.dpToPx(8))
                }
                val acctInput = EditText(ctx).apply {
                    setText(cloudflareClient.accountId)
                    hint = "Account ID"
                    setHintTextColor(k.MUTED_FG); setTextColor(k.CARD_FG); textSize = 11.5f
                    isSingleLine = true
                    background = k.roundBg(k.SEC_50, 8)
                    setPadding(k.dpToPx(10), k.dpToPx(8), k.dpToPx(10), k.dpToPx(8))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = k.dpToPx(6)
                    }
                }
                acctRow.addView(acctInput)
                acctRow.addView(TextView(ctx).apply {
                    text = UiStrings.saveBtn
                    textSize = 11f; setTextColor(k.PRIMARY_FG); typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    background = k.roundBg(k.PRIMARY, 8)
                    setPadding(k.dpToPx(12), k.dpToPx(8), k.dpToPx(12), k.dpToPx(8))
                    setOnClickListener { btn ->
                        cloudflareClient.accountId = acctInput.text.toString().trim()
                        val tv = btn as TextView
                        tv.text = "OK"
                        tv.postDelayed({ tv.text = UiStrings.saveBtn }, 1000L)
                    }
                })
                box.addView(acctRow)

                val cfModelOptions = CloudflareTranslateClient.SUGGESTED_MODELS.map { model ->
                    val label = when (model) {
                        CloudflareTranslateClient.MODEL_GEMMA4  -> "Gemma 4 26B A4B"
                        CloudflareTranslateClient.MODEL_QWEN3   -> "Qwen 3 30B A3B"
                        CloudflareTranslateClient.MODEL_LLAMA33 -> "Llama 3.3 70B FP8"
                        CloudflareTranslateClient.MODEL_MISTRAL -> "Mistral Small 3.1 24B"
                        CloudflareTranslateClient.MODEL_LLAMA4  -> "Llama 4 Scout 17B"
                        else -> model
                    }
                    model to label
                }
                box.addView(k.dropdownSelect(cfModelOptions, cloudflareClient.activeModel) { selected ->
                    cloudflareClient.setModel(selected)
                })
                box
            }
            TranslationEngine.NVIDIA_NIM -> {
                val nvModelOptions = NvidiaNimTranslateClient.SUGGESTED_MODELS.map { model ->
                    val label = when (model) {
                        NvidiaNimTranslateClient.MODEL_GEMMA4     -> "Gemma 4 31B IT"
                        NvidiaNimTranslateClient.MODEL_QWEN35     -> "Qwen 3.5 122B MoE"
                        NvidiaNimTranslateClient.MODEL_DEEPSEEK   -> "DeepSeek V3.2"
                        NvidiaNimTranslateClient.MODEL_LLAMA33    -> "Llama 3.3 70B"
                        NvidiaNimTranslateClient.MODEL_QWEN35_MAX -> "Qwen 3.5 397B MoE"
                        else -> model
                    }
                    model to label
                }
                box.addView(k.dropdownSelect(nvModelOptions, nvidiaNimClient.activeModel) { selected ->
                    nvidiaNimClient.setModel(selected)
                })
                box
            }
            TranslationEngine.GROQ -> {
                val groqModelOptions = GroqTranslateClient.SUGGESTED_MODELS.map { model ->
                    val label = when (model) {
                        "llama-3.3-70b-versatile"       -> "Llama 3.3 70B"
                        "llama-3.1-8b-instant"          -> "Llama 3.1 8B"
                        "deepseek-r1-distill-llama-70b" -> "DeepSeek R1 70B"
                        "openai/gpt-oss-120b"           -> "GPT-OSS 120B"
                        "openai/gpt-oss-20b"            -> "GPT-OSS 20B"
                        else                            -> model
                    }
                    model to label
                }
                box.addView(k.dropdownSelect(groqModelOptions, groqClient.activeModel) { selected ->
                    groqClient.setModel(selected)
                })
                box
            }
            else -> null
        }
    }

    fun renderSelectedProvider() {
        content.removeAllViews()
        val spec = providers[selectedProviderIdx]

        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = k.borderedBg(k.CARD, k.BORDER, 12)
            setPadding(k.dpToPx(12), k.dpToPx(12), k.dpToPx(12), k.dpToPx(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        // Card Header: Provider name + Active/Use button
        val headerRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, k.dpToPx(10))
        }
        headerRow.addView(TextView(ctx).apply {
            text = spec.fullName; textSize = 14f; setTextColor(k.CARD_FG)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })

        val isActiveEngine = service.translationRouter.activeEngine == spec.engine
        headerRow.addView(TextView(ctx).apply {
            text = if (isActiveEngine) {
                UiStrings.s("Đang dùng", "Active")
            } else {
                UiStrings.s("Chọn dùng", "Use")
            }
            textSize = 11f
            setTextColor(if (isActiveEngine) k.GREEN else k.PRIMARY)
            typeface = Typeface.DEFAULT_BOLD
            background = if (isActiveEngine) k.roundBg(k.GREEN_BG, 8) else k.borderedBg(k.PRIMARY_15, k.PRIMARY, 8)
            setPadding(k.dpToPx(10), k.dpToPx(5), k.dpToPx(10), k.dpToPx(5))
            if (!isActiveEngine) {
                setOnClickListener {
                    service.translationRouter.activeEngine = spec.engine
                    prefs.edit().putString("translation_engine", spec.engine.name).apply()
                    renderAll()
                }
            }
        })
        card.addView(headerRow)

        // Model / Account config
        buildProviderConfigSection(spec)?.let { card.addView(it) }

        // Status line (shown only after batch test / add)
        val statusLine = TextView(ctx).apply {
            visibility = View.GONE
            textSize = 11f
            setPadding(k.dpToPx(10), k.dpToPx(6), k.dpToPx(10), k.dpToPx(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = k.dpToPx(8) }
        }
        fun showStatus(msg: String, textColor: Int, bgColor: Int) {
            statusLine.text = msg
            statusLine.setTextColor(textColor)
            statusLine.background = k.roundBg(bgColor, 8)
            statusLine.visibility = View.VISIBLE
        }

        // Action Row
        val keysNow = spec.getKeys()
        var isDrawerOpen = drawerOpenState[spec.engine] ?: keysNow.isEmpty()

        val actionBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, k.dpToPx(8))
        }
        val testAllBtn = TextView(ctx).apply {
            text = UiStrings.s("Test tất cả", "Test all")
            textSize = 11f; setTextColor(k.CARD_FG); typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = k.roundBg(k.SECONDARY, 8)
            setPadding(k.dpToPx(10), k.dpToPx(7), k.dpToPx(10), k.dpToPx(7))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = k.dpToPx(6)
            }
        }
        val clearErrBtn = TextView(ctx).apply {
            text = UiStrings.s("Xóa lỗi", "Reset")
            textSize = 11f; setTextColor(k.MUTED_FG); typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = k.roundBg(k.SECONDARY, 8)
            setPadding(k.dpToPx(10), k.dpToPx(7), k.dpToPx(10), k.dpToPx(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = k.dpToPx(6) }
        }
        val toggleAddBtn = TextView(ctx).apply {
            text = if (isDrawerOpen) UiStrings.s("Đóng", "Close") else UiStrings.s("Thêm key", "Add")
            textSize = 11f
            setTextColor(if (isDrawerOpen) k.CARD_FG else k.PRIMARY_FG)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = k.roundBg(if (isDrawerOpen) k.SECONDARY else k.PRIMARY, 8)
            setPadding(k.dpToPx(12), k.dpToPx(7), k.dpToPx(12), k.dpToPx(7))
        }
        actionBar.addView(testAllBtn)
        actionBar.addView(clearErrBtn)
        actionBar.addView(toggleAddBtn)
        card.addView(actionBar)
        card.addView(statusLine)

        // Add-Key Drawer
        val addDrawer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = k.borderedBg(k.SEC_50, k.BORDER, 10)
            setPadding(k.dpToPx(10), k.dpToPx(10), k.dpToPx(10), k.dpToPx(10))
            visibility = if (isDrawerOpen) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = k.dpToPx(10) }
        }
        val textarea = EditText(ctx).apply {
            hint = UiStrings.s("Dán key (mỗi dòng 1 key)", "Paste keys (one per line)")
            setHintTextColor(k.MUTED_FG); setTextColor(k.CARD_FG); textSize = 11f
            typeface = Typeface.MONOSPACE
            background = k.roundBg(k.CARD, 8)
            setPadding(k.dpToPx(10), k.dpToPx(8), k.dpToPx(10), k.dpToPx(8))
            minLines = 2; maxLines = 5
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = k.dpToPx(8) }
        }
        addDrawer.addView(textarea)

        val drawerBtnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val pasteBtn = TextView(ctx).apply {
            text = UiStrings.s("Dán", "Paste")
            textSize = 11.5f; setTextColor(k.CARD_FG); typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = k.roundBg(k.SECONDARY, 8)
            setPadding(k.dpToPx(14), k.dpToPx(8), k.dpToPx(14), k.dpToPx(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = k.dpToPx(8) }
            setOnClickListener {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                val clip = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString()
                if (!clip.isNullOrBlank()) {
                    val existingText = textarea.text.toString()
                    val combined = if (existingText.isBlank()) clip.trim() else "$existingText\n${clip.trim()}"
                    textarea.setText(combined)
                    textarea.setSelection(combined.length)
                }
            }
        }
        val saveAddBtn = TextView(ctx).apply {
            text = UiStrings.s("Lưu", "Save")
            textSize = 11.5f; setTextColor(k.PRIMARY_FG); typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = k.roundBg(k.PRIMARY, 8)
            setPadding(k.dpToPx(12), k.dpToPx(8), k.dpToPx(12), k.dpToPx(8))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        drawerBtnRow.addView(pasteBtn)
        drawerBtnRow.addView(saveAddBtn)
        addDrawer.addView(drawerBtnRow)
        card.addView(addDrawer)

        toggleAddBtn.setOnClickListener {
            isDrawerOpen = !isDrawerOpen
            drawerOpenState[spec.engine] = isDrawerOpen
            addDrawer.visibility = if (isDrawerOpen) View.VISIBLE else View.GONE
            toggleAddBtn.text = if (isDrawerOpen) UiStrings.s("Đóng", "Close") else UiStrings.s("Thêm key", "Add")
            toggleAddBtn.setTextColor(if (isDrawerOpen) k.CARD_FG else k.PRIMARY_FG)
            toggleAddBtn.background = k.roundBg(if (isDrawerOpen) k.SECONDARY else k.PRIMARY, 8)
        }

        // Key List
        val keysContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }
        card.addView(keysContainer)

        fun refreshKeys() {
            keysContainer.removeAllViews()
            val keys = spec.getKeys()
            val activeIdx = if (keys.isNotEmpty()) spec.getCurrentIdx().coerceIn(0, keys.size - 1) else 0
            testAllBtn.isEnabled = keys.isNotEmpty()
            testAllBtn.alpha = if (keys.isNotEmpty()) 1f else 0.45f
            clearErrBtn.isEnabled = keys.isNotEmpty()
            clearErrBtn.alpha = if (keys.isNotEmpty()) 1f else 0.45f

            if (keys.isEmpty()) {
                keysContainer.addView(TextView(ctx).apply {
                    text = UiStrings.s("Chưa có key", "No keys")
                    textSize = 11f; setTextColor(k.MUTED_FG); gravity = Gravity.CENTER
                    background = k.roundBg(k.SEC_50, 8)
                    setPadding(k.dpToPx(12), k.dpToPx(14), k.dpToPx(12), k.dpToPx(14))
                })
                return
            }

            keys.forEachIndexed { index, key ->
                val isNext = (index == activeIdx)
                val inCooldown = ApiKeyUsageTracker.isKeyInCooldown(key)
                val cooldownSec = if (inCooldown) {
                    ((ApiKeyUsageTracker.getCooldownExpiry(key) - System.currentTimeMillis()) / 1000L).coerceAtLeast(1L)
                } else 0L
                val isInvalid = ApiKeyUsageTracker.isKeyInvalid(key)
                val tested = testedStatuses[key]
                val stats = ApiKeyUsageTracker.getStats(prefs, key)

                val itemBorderColor = when {
                    isInvalid || tested == false -> k.DESTRUCTIVE
                    inCooldown -> k.WARN
                    isNext -> k.PRIMARY
                    else -> k.BORDER
                }
                val item = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    background = k.borderedBg(k.SEC_50, itemBorderColor, 10)
                    setPadding(k.dpToPx(10), k.dpToPx(8), k.dpToPx(10), k.dpToPx(8))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = k.dpToPx(6) }
                }

                // Row 1: index + masked key + Test + Delete
                val row1 = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val keyLeftTap = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = k.dpToPx(6)
                    }
                    setOnClickListener {
                        if (keys.size > 1 && index != activeIdx) {
                            spec.setCurrentIdx(index)
                            prefs.edit().putInt(spec.keyIdxPref, index).apply()
                            refreshKeys()
                        }
                    }
                }
                keyLeftTap.addView(TextView(ctx).apply {
                    text = "${index + 1}"
                    textSize = 10f
                    setTextColor(if (isNext) k.PRIMARY_FG else k.MUTED_FG)
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    val sz = k.dpToPx(22)
                    layoutParams = LinearLayout.LayoutParams(sz, sz).apply { marginEnd = k.dpToPx(7) }
                    background = k.roundBg(if (isNext) k.PRIMARY else k.SECONDARY, 6)
                })
                keyLeftTap.addView(TextView(ctx).apply {
                    text = maskApiKey(key)
                    textSize = 11.5f; setTextColor(k.CARD_FG)
                    typeface = Typeface.MONOSPACE
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                row1.addView(keyLeftTap)

                val testBtn = TextView(ctx).apply {
                    text = when (tested) {
                        true -> "OK"
                        false -> UiStrings.s("Lỗi", "Err")
                        else -> "Test"
                    }
                    textSize = 10f
                    setTextColor(when (tested) {
                        true -> k.GREEN
                        false -> k.DESTRUCTIVE
                        else -> k.CARD_FG
                    })
                    typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
                    background = when (tested) {
                        true -> k.roundBg(k.GREEN_BG, 7)
                        false -> k.roundBg(k.DESTR_15, 7)
                        else -> k.roundBg(k.SECONDARY, 7)
                    }
                    setPadding(k.dpToPx(9), k.dpToPx(5), k.dpToPx(9), k.dpToPx(5))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = k.dpToPx(5) }
                }
                testBtn.setOnClickListener {
                    testBtn.isEnabled = false
                    testBtn.text = "…"
                    service.serviceScope.launch {
                        val result = spec.testKey(key)
                        withContext(Dispatchers.Main) {
                            val ok = result.isSuccess
                            testedStatuses[key] = ok
                            if (ok) {
                                testedErrors.remove(key)
                                ApiKeyUsageTracker.clearKeyStatus(key)
                                ApiKeyUsageTracker.clearErrors(prefs, key)
                            } else {
                                testedErrors[key] = result.exceptionOrNull()?.message ?: "Error"
                            }
                            refreshKeys()
                        }
                    }
                }
                row1.addView(testBtn)

                var armedDelete = false
                val delBtn = TextView(ctx).apply {
                    text = UiStrings.s("Xóa", "Del")
                    textSize = 10f
                    gravity = Gravity.CENTER
                    setTextColor(k.MUTED_FG)
                    minHeight = k.dpToPx(28)
                    setPadding(k.dpToPx(9), k.dpToPx(5), k.dpToPx(9), k.dpToPx(5))
                    background = k.roundBg(k.SECONDARY, 7)
                }
                delBtn.setOnClickListener {
                    if (!armedDelete) {
                        armedDelete = true
                        delBtn.text = UiStrings.s("Xóa?", "Del?")
                        delBtn.setTextColor(k.DESTRUCTIVE)
                        delBtn.background = k.roundBg(k.DESTR_15, 7)
                        delBtn.postDelayed({
                            if (armedDelete) {
                                armedDelete = false
                                delBtn.text = UiStrings.s("Xóa", "Del")
                                delBtn.setTextColor(k.MUTED_FG)
                                delBtn.background = k.roundBg(k.SECONDARY, 7)
                            }
                        }, 2500L)
                    } else {
                        armedDelete = false
                        val prevKeys = spec.getKeys()
                        spec.removeKey(index)
                        val saveErr = runCatching { spec.saveKeys() }.exceptionOrNull()
                        if (saveErr != null) {
                            for (i in spec.getKeys().lastIndex downTo 0) spec.removeKey(i)
                            prevKeys.forEach { spec.addKey(it) }
                            showStatus(
                                UiStrings.s("Không lưu được thay đổi (lỗi Keystore)", "Could not save changes (Keystore error)"),
                                k.DESTRUCTIVE,
                                k.DESTR_15
                            )
                            refreshKeys()
                            return@setOnClickListener
                        }
                        testedStatuses.remove(key)
                        testedErrors.remove(key)
                        ApiKeyUsageTracker.removeStats(prefs, key)
                        updateHeaderCount()
                        renderTabs()
                        refreshKeys()
                    }
                }
                row1.addView(delBtn)
                item.addView(row1)

                // Row 2: Compact counts + codes/cooldown
                val metaRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(k.dpToPx(29), k.dpToPx(4), 0, 0)
                }
                metaRow.addView(TextView(ctx).apply {
                    text = "${stats.successes} OK"
                    textSize = 10f; setTextColor(k.GREEN)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = k.dpToPx(10) }
                })
                metaRow.addView(TextView(ctx).apply {
                    text = "${stats.failures} ${UiStrings.s("lỗi", "fail")}"
                    textSize = 10f; setTextColor(if (stats.failures > 0) k.DESTRUCTIVE else k.MUTED_FG)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = k.dpToPx(8) }
                })
                if (isInvalid) {
                    metaRow.addView(TextView(ctx).apply {
                        text = UiStrings.s("Hỏng", "Invalid")
                        textSize = 9.5f; setTextColor(k.DESTRUCTIVE); typeface = Typeface.DEFAULT_BOLD
                        background = k.roundBg(k.DESTR_15, 5)
                        setPadding(k.dpToPx(5), k.dpToPx(1), k.dpToPx(5), k.dpToPx(1))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { marginEnd = k.dpToPx(6) }
                    })
                } else if (inCooldown) {
                    metaRow.addView(TextView(ctx).apply {
                        text = "${cooldownSec}s"
                        textSize = 9.5f; setTextColor(k.WARN); typeface = Typeface.DEFAULT_BOLD
                        background = k.roundBg(k.WARN_BG, 5)
                        setPadding(k.dpToPx(5), k.dpToPx(1), k.dpToPx(5), k.dpToPx(1))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { marginEnd = k.dpToPx(6) }
                    })
                }
                val distinctErrors = stats.errors.distinct()
                if (distinctErrors.isNotEmpty()) {
                    metaRow.addView(TextView(ctx).apply {
                        text = distinctErrors.joinToString(", ")
                        textSize = 10f; setTextColor(k.WARN)
                        maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                    })
                }
                item.addView(metaRow)

                val errDetail = testedErrors[key]
                if (!errDetail.isNullOrBlank()) {
                    item.addView(TextView(ctx).apply {
                        text = errDetail
                        textSize = 10f; setTextColor(k.DESTRUCTIVE); maxLines = 2
                        setPadding(k.dpToPx(29), k.dpToPx(2), 0, 0)
                    })
                }

                keysContainer.addView(item)
            }
        }

        // Wire actions
        saveAddBtn.setOnClickListener {
            val existing = spec.getKeys().toSet()
            val rawLines = textarea.text.toString().lines().map { it.trim() }.filter { it.isNotBlank() }
            var dupes = 0
            var invalidCount = 0
            val newKeys = mutableListOf<String>()
            for (line in rawLines) {
                val safe = ApiKeySanitizer.sanitizeOrNull(line)
                when {
                    safe == null -> invalidCount++
                    safe in existing || safe in newKeys -> dupes++
                    else -> newKeys.add(safe)
                }
            }
            if (newKeys.isEmpty()) {
                val errMsg = if (invalidCount > 0) {
                    UiStrings.s("Key không hợp lệ", "Invalid key")
                } else {
                    UiStrings.s("Không có key mới", "No new keys")
                }
                showStatus(errMsg, k.WARN, k.WARN_BG)
                return@setOnClickListener
            }
            val prevKeys = spec.getKeys()
            newKeys.forEach { spec.addKey(it) }
            val saveErr = runCatching { spec.saveKeys() }.exceptionOrNull()
            if (saveErr != null) {
                for (i in spec.getKeys().lastIndex downTo 0) spec.removeKey(i)
                prevKeys.forEach { spec.addKey(it) }
                showStatus(
                    UiStrings.s("Không lưu được key (lỗi Keystore)", "Could not save keys (Keystore error)"),
                    k.DESTRUCTIVE,
                    k.DESTR_15
                )
                refreshKeys()
                return@setOnClickListener
            }
            textarea.setText("")
            isDrawerOpen = false
            drawerOpenState[spec.engine] = false
            addDrawer.visibility = View.GONE
            toggleAddBtn.text = UiStrings.s("Thêm key", "Add")
            toggleAddBtn.setTextColor(k.PRIMARY_FG)
            toggleAddBtn.background = k.roundBg(k.PRIMARY, 8)
            val msg = buildString {
                append(UiStrings.s("Đã thêm ${newKeys.size} key", "Added ${newKeys.size}"))
                if (dupes > 0) append(", ${UiStrings.s("bỏ $dupes trùng", "$dupes dup")}")
                if (invalidCount > 0) append(", ${UiStrings.s("$invalidCount lỗi", "$invalidCount invalid")}")
            }
            showStatus(msg, k.GREEN, k.GREEN_BG)
            updateHeaderCount()
            renderTabs()
            refreshKeys()
        }

        clearErrBtn.setOnClickListener {
            val keys = spec.getKeys()
            keys.forEach { key ->
                ApiKeyUsageTracker.clearKeyStatus(key)
                ApiKeyUsageTracker.clearErrors(prefs, key)
                testedStatuses.remove(key)
                testedErrors.remove(key)
            }
            statusLine.visibility = View.GONE
            refreshKeys()
        }

        testAllBtn.setOnClickListener {
            val keys = spec.getKeys()
            if (keys.isEmpty()) return@setOnClickListener
            testAllBtn.isEnabled = false
            service.serviceScope.launch {
                var okCount = 0
                var failCount = 0
                keys.forEachIndexed { idx, key ->
                    withContext(Dispatchers.Main) {
                        testAllBtn.text = "${idx + 1}/${keys.size}…"
                    }
                    val res = spec.testKey(key)
                    val ok = res.isSuccess
                    if (ok) {
                        okCount++
                        testedErrors.remove(key)
                        ApiKeyUsageTracker.clearKeyStatus(key)
                        ApiKeyUsageTracker.clearErrors(prefs, key)
                    } else {
                        failCount++
                        testedErrors[key] = res.exceptionOrNull()?.message ?: "Error"
                    }
                    testedStatuses[key] = ok
                    withContext(Dispatchers.Main) { refreshKeys() }
                }
                withContext(Dispatchers.Main) {
                    testAllBtn.isEnabled = true
                    testAllBtn.text = UiStrings.s("Test tất cả", "Test all")
                    showStatus(
                        "$okCount OK · $failCount ${UiStrings.s("lỗi", "fail")}",
                        if (failCount == 0) k.GREEN else k.WARN,
                        if (failCount == 0) k.GREEN_BG else k.WARN_BG
                    )
                }
            }
        }

        refreshKeys()
        content.addView(card)
    }

    renderAll = {
        updateHeaderCount()
        renderTabs()
        renderSelectedProvider()
    }
    renderAll()

    return root
}
