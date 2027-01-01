package com.mangatranslator.browser

import android.app.Activity
import android.app.Dialog
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.mangatranslator.service.QuickPanelUiKit
import com.mangatranslator.translate.CloudflareTranslateClient
import com.mangatranslator.translate.GeminiTranslateClient
import com.mangatranslator.translate.GroqTranslateClient
import com.mangatranslator.translate.NvidiaNimTranslateClient
import com.mangatranslator.translate.TranslationEngine
import com.mangatranslator.util.ApiKeySanitizer
import com.mangatranslator.util.ApiKeyUsageTracker
import com.mangatranslator.util.loadCloudflareKeys
import com.mangatranslator.util.loadGeminiKeys
import com.mangatranslator.util.loadGroqKeys
import com.mangatranslator.util.loadNvidiaKeys
import com.mangatranslator.util.maskApiKey
import com.mangatranslator.util.saveCloudflareKeys
import com.mangatranslator.util.saveGeminiKeys
import com.mangatranslator.util.saveGroqKeys
import com.mangatranslator.util.saveNvidiaKeys
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Full-featured monochrome dark API Key Manager for [BrowserActivity] / [ReaderActivity].
 * Mirrors `QuickPanelApiManager` directly inside Browser settings without duplicating or modifying
 * any `QuickPanel*` files:
 *  - Provider tabs (`Gemini`, `Cloudflare`, `NVIDIA`, `Groq`) + active engine toggle
 *  - Model selector & Cloudflare Account ID editor
 *  - Multi-line bulk key import + Clipboard Paste
 *  - Single-key & batch `Test tất cả` using real provider clients
 *  - Per-key daily OK/fail stats, cooldown/invalid badges, active key selection, 2-tap delete
 */
object BrowserApiKeySheet {

    fun show(
        activity: Activity,
        scope: CoroutineScope,
        prefs: SharedPreferences,
        onChanged: () -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val density = activity.resources.displayMetrics.density
        val dp = { v: Int -> (v * density).toInt() }
        val kit = QuickPanelUiKit(activity, dp)

        val geminiClient = GeminiTranslateClient(loadGeminiKeys(prefs).toMutableList(), prefs)
        val cloudflareClient = CloudflareTranslateClient(loadCloudflareKeys(prefs).toMutableList(), prefs)
        val nvidiaClient = NvidiaNimTranslateClient(loadNvidiaKeys(prefs).toMutableList(), prefs)
        val groqClient = GroqTranslateClient(loadGroqKeys(prefs).toMutableList(), prefs)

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

        val providers = listOf(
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
                getKeys = { nvidiaClient.getKeys() },
                getCurrentIdx = { nvidiaClient.currentKeyIndex },
                setCurrentIdx = { nvidiaClient.currentKeyIndex = it },
                addKey = { nvidiaClient.addKey(it) },
                removeKey = { nvidiaClient.removeKey(it) },
                saveKeys = { saveNvidiaKeys(prefs, nvidiaClient.getKeys()) },
                testKey = { nvidiaClient.testKey(it) }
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

        val currentEnginePref = prefs.getString("translation_engine", "GEMINI") ?: "GEMINI"
        var selectedIdx = providers.indexOfFirst { it.engine.name == currentEnginePref }.let { if (it >= 0) it else 0 }
        val testedStatuses = mutableMapOf<String, Boolean?>()
        val testedErrors = mutableMapOf<String, String>()
        val drawerOpenState = mutableMapOf<TranslationEngine, Boolean>()

        val dialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window?.setDimAmount(0.65f)
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = kit.topRoundBg(kit.BG, 18)
            setPadding(dp(16), dp(10), dp(16), dp(18))
        }

        // Top handle
        root.addView(View(activity).apply {
            background = kit.roundBg(kit.HANDLE, 2)
        }, LinearLayout.LayoutParams(dp(36), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(10)
        })

        // Header
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, dp(2), dp(10))
        }
        header.addView(TextView(activity).apply {
            text = "Quản lý API Keys"
            setTextColor(kit.CARD_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val totalCountView = TextView(activity).apply {
            textSize = 12f
            setTextColor(kit.MUTED_FG)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(10)
            }
        }
        header.addView(totalCountView)
        header.addView(TextView(activity).apply {
            text = "Đóng"
            setTextColor(kit.MUTED_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            background = kit.rippleBg(null, 8)
            setPadding(dp(10), dp(6), dp(2), dp(6))
            setOnClickListener { dialog.dismiss() }
        })
        root.addView(header)

        // Tabs row
        val tabsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tabScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, 0, 0, dp(10))
            addView(tabsRow)
        }
        root.addView(tabScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val maxScrollH = BrowserUi.maxSheetHeight(activity, 0.72f)
        val scroll = object : ScrollView(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxScrollH, MeasureSpec.AT_MOST))
            }
        }.apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(content)
        }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        lateinit var renderAll: () -> Unit

        fun updateHeaderCount() {
            val total = providers.sumOf { it.getKeys().size }
            totalCountView.text = if (total == 0) "0 key" else "$total key"
        }

        fun renderTabs() {
            tabsRow.removeAllViews()
            val activeEngineName = prefs.getString("translation_engine", "GEMINI") ?: "GEMINI"
            providers.forEachIndexed { idx, spec ->
                val isSelected = idx == selectedIdx
                val count = spec.getKeys().size
                val isActive = spec.engine.name == activeEngineName
                val chip = TextView(activity).apply {
                    text = if (count > 0) "${spec.shortName} ($count)" else spec.shortName
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(
                        when {
                            isSelected -> kit.PRIMARY_FG
                            isActive -> kit.GREEN
                            else -> kit.MUTED_FG
                        }
                    )
                    background = when {
                        isSelected -> kit.roundBg(kit.PRIMARY, 10)
                        isActive -> kit.borderedBg(kit.GREEN_BG, kit.GREEN, 10)
                        else -> kit.borderedBg(kit.SECONDARY, kit.BORDER, 10)
                    }
                    setPadding(dp(12), dp(7), dp(12), dp(7))
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginEnd = dp(8)
                    }
                    setOnClickListener {
                        if (selectedIdx != idx) {
                            selectedIdx = idx
                            renderAll()
                        }
                    }
                }
                tabsRow.addView(chip)
            }
        }

        fun buildProviderConfigSection(spec: ProviderSpec): View? {
            if (spec.engine == TranslationEngine.GEMINI) return null
            val box = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
            }
            when (spec.engine) {
                TranslationEngine.CLOUDFLARE -> {
                    val acctRow = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = dp(8)
                        }
                    }
                    val acctInput = BrowserUi.styledInput(
                        context = activity,
                        kit = kit,
                        hint = "Cloudflare Account ID",
                        initialText = cloudflareClient.accountId
                    ).apply {
                        textSize = 12f
                    }
                    acctRow.addView(acctInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(6)
                    })
                    acctRow.addView(TextView(activity).apply {
                        text = "Lưu"
                        textSize = 11.5f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(kit.PRIMARY_FG)
                        background = kit.roundBg(kit.PRIMARY, 8)
                        setPadding(dp(12), dp(8), dp(12), dp(8))
                        setOnClickListener { btn ->
                            cloudflareClient.accountId = acctInput.text.toString().trim()
                            onChanged()
                            val tv = btn as TextView
                            tv.text = "OK"
                            tv.postDelayed({ tv.text = "Lưu" }, 1000L)
                        }
                    })
                    box.addView(acctRow)

                    val modelOptions = CloudflareTranslateClient.SUGGESTED_MODELS.map { model ->
                        val label = when (model) {
                            CloudflareTranslateClient.MODEL_GEMMA4 -> "Gemma 4 26B A4B"
                            CloudflareTranslateClient.MODEL_QWEN3 -> "Qwen 3 30B A3B"
                            CloudflareTranslateClient.MODEL_LLAMA33 -> "Llama 3.3 70B FP8"
                            CloudflareTranslateClient.MODEL_MISTRAL -> "Mistral Small 3.1 24B"
                            CloudflareTranslateClient.MODEL_LLAMA4 -> "Llama 4 Scout 17B"
                            else -> model
                        }
                        model to label
                    }
                    lateinit var modelBadge: TextView
                    val row = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = kit.borderedBg(kit.SEC_50, kit.BORDER, 8)
                        setPadding(dp(10), dp(8), dp(10), dp(8))
                        setOnClickListener {
                            BrowserUi.showActionSheet(
                                activity = activity,
                                kit = kit,
                                title = "Model Cloudflare",
                                items = modelOptions.map { (m, label) ->
                                    BrowserUi.SheetItem(label = label, selected = m == cloudflareClient.activeModel) {
                                        cloudflareClient.setModel(m)
                                        modelBadge.text = label
                                        onChanged()
                                    }
                                }
                            )
                        }
                    }
                    row.addView(TextView(activity).apply {
                        text = "Model"
                        textSize = 12f
                        setTextColor(kit.MUTED_FG)
                    }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    modelBadge = TextView(activity).apply {
                        text = modelOptions.firstOrNull { it.first == cloudflareClient.activeModel }?.second ?: cloudflareClient.activeModel
                        textSize = 12f
                        setTextColor(kit.CARD_FG)
                        typeface = Typeface.DEFAULT_BOLD
                    }
                    row.addView(modelBadge)
                    box.addView(row)
                }

                TranslationEngine.NVIDIA_NIM -> {
                    val modelOptions = NvidiaNimTranslateClient.SUGGESTED_MODELS.map { model ->
                        val label = when (model) {
                            NvidiaNimTranslateClient.MODEL_GEMMA4 -> "Gemma 4 31B IT"
                            NvidiaNimTranslateClient.MODEL_QWEN35 -> "Qwen 3.5 122B MoE"
                            NvidiaNimTranslateClient.MODEL_DEEPSEEK -> "DeepSeek V3.2"
                            NvidiaNimTranslateClient.MODEL_LLAMA33 -> "Llama 3.3 70B"
                            NvidiaNimTranslateClient.MODEL_QWEN35_MAX -> "Qwen 3.5 397B MoE"
                            else -> model
                        }
                        model to label
                    }
                    lateinit var modelBadge: TextView
                    val row = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = kit.borderedBg(kit.SEC_50, kit.BORDER, 8)
                        setPadding(dp(10), dp(8), dp(10), dp(8))
                        setOnClickListener {
                            BrowserUi.showActionSheet(
                                activity = activity,
                                kit = kit,
                                title = "Model NVIDIA NIM",
                                items = modelOptions.map { (m, label) ->
                                    BrowserUi.SheetItem(label = label, selected = m == nvidiaClient.activeModel) {
                                        nvidiaClient.setModel(m)
                                        modelBadge.text = label
                                        onChanged()
                                    }
                                }
                            )
                        }
                    }
                    row.addView(TextView(activity).apply {
                        text = "Model"
                        textSize = 12f
                        setTextColor(kit.MUTED_FG)
                    }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    modelBadge = TextView(activity).apply {
                        text = modelOptions.firstOrNull { it.first == nvidiaClient.activeModel }?.second ?: nvidiaClient.activeModel
                        textSize = 12f
                        setTextColor(kit.CARD_FG)
                        typeface = Typeface.DEFAULT_BOLD
                    }
                    row.addView(modelBadge)
                    box.addView(row)
                }

                TranslationEngine.GROQ -> {
                    val modelOptions = GroqTranslateClient.SUGGESTED_MODELS.map { model ->
                        val label = when (model) {
                            "llama-3.3-70b-versatile" -> "Llama 3.3 70B"
                            "llama-3.1-8b-instant" -> "Llama 3.1 8B"
                            "deepseek-r1-distill-llama-70b" -> "DeepSeek R1 70B"
                            "openai/gpt-oss-120b" -> "GPT-OSS 120B"
                            "openai/gpt-oss-20b" -> "GPT-OSS 20B"
                            else -> model
                        }
                        model to label
                    }
                    lateinit var modelBadge: TextView
                    val row = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = kit.borderedBg(kit.SEC_50, kit.BORDER, 8)
                        setPadding(dp(10), dp(8), dp(10), dp(8))
                        setOnClickListener {
                            BrowserUi.showActionSheet(
                                activity = activity,
                                kit = kit,
                                title = "Model Groq",
                                items = modelOptions.map { (m, label) ->
                                    BrowserUi.SheetItem(label = label, selected = m == groqClient.activeModel) {
                                        groqClient.setModel(m)
                                        modelBadge.text = label
                                        onChanged()
                                    }
                                }
                            )
                        }
                    }
                    row.addView(TextView(activity).apply {
                        text = "Model"
                        textSize = 12f
                        setTextColor(kit.MUTED_FG)
                    }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    modelBadge = TextView(activity).apply {
                        text = modelOptions.firstOrNull { it.first == groqClient.activeModel }?.second ?: groqClient.activeModel
                        textSize = 12f
                        setTextColor(kit.CARD_FG)
                        typeface = Typeface.DEFAULT_BOLD
                    }
                    row.addView(modelBadge)
                    box.addView(row)
                }

                else -> return null
            }
            return box
        }

        fun renderSelectedProvider() {
            content.removeAllViews()
            val spec = providers[selectedIdx]

            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = kit.borderedBg(kit.CARD, kit.BORDER, 12)
                setPadding(dp(12), dp(12), dp(12), dp(12))
            }

            // Provider Header
            val headerRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, dp(10))
            }
            headerRow.addView(TextView(activity).apply {
                text = spec.fullName
                textSize = 14f
                setTextColor(kit.CARD_FG)
                typeface = Typeface.DEFAULT_BOLD
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            val isActiveEngine = (prefs.getString("translation_engine", "GEMINI") ?: "GEMINI") == spec.engine.name
            headerRow.addView(TextView(activity).apply {
                text = if (isActiveEngine) "Đang dùng" else "Chọn dùng"
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (isActiveEngine) kit.GREEN else kit.PRIMARY)
                background = if (isActiveEngine) kit.roundBg(kit.GREEN_BG, 8) else kit.borderedBg(kit.PRIMARY_15, kit.PRIMARY, 8)
                setPadding(dp(10), dp(5), dp(10), dp(5))
                if (!isActiveEngine) {
                    setOnClickListener {
                        prefs.edit().putString("translation_engine", spec.engine.name).apply()
                        onChanged()
                        renderAll()
                    }
                }
            })
            card.addView(headerRow)

            buildProviderConfigSection(spec)?.let { card.addView(it) }

            val statusLine = TextView(activity).apply {
                visibility = View.GONE
                textSize = 11.5f
                setPadding(dp(10), dp(6), dp(10), dp(6))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
            }
            fun showStatus(msg: String, textColor: Int, bgColor: Int) {
                statusLine.text = msg
                statusLine.setTextColor(textColor)
                statusLine.background = kit.roundBg(bgColor, 8)
                statusLine.visibility = View.VISIBLE
            }

            val keysNow = spec.getKeys()
            var isDrawerOpen = drawerOpenState[spec.engine] ?: keysNow.isEmpty()

            // Action row
            val actionBar = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, dp(8))
            }
            val testAllBtn = TextView(activity).apply {
                text = "Test tất cả"
                textSize = 11.5f
                setTextColor(kit.CARD_FG)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                background = kit.roundBg(kit.SECONDARY, 8)
                setPadding(dp(10), dp(7), dp(10), dp(7))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(6)
                }
            }
            val clearErrBtn = TextView(activity).apply {
                text = "Xóa lỗi"
                textSize = 11.5f
                setTextColor(kit.MUTED_FG)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                background = kit.roundBg(kit.SECONDARY, 8)
                setPadding(dp(10), dp(7), dp(10), dp(7))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(6)
                }
            }
            val toggleAddBtn = TextView(activity).apply {
                text = if (isDrawerOpen) "Đóng" else "Thêm key"
                textSize = 11.5f
                setTextColor(if (isDrawerOpen) kit.CARD_FG else kit.PRIMARY_FG)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                background = kit.roundBg(if (isDrawerOpen) kit.SECONDARY else kit.PRIMARY, 8)
                setPadding(dp(12), dp(7), dp(12), dp(7))
            }
            actionBar.addView(testAllBtn)
            actionBar.addView(clearErrBtn)
            actionBar.addView(toggleAddBtn)
            card.addView(actionBar)
            card.addView(statusLine)

            // Add-key drawer
            val addDrawer = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = kit.borderedBg(kit.SEC_50, kit.BORDER, 10)
                setPadding(dp(10), dp(10), dp(10), dp(10))
                visibility = if (isDrawerOpen) View.VISIBLE else View.GONE
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(10)
                }
            }
            val textarea = EditText(activity).apply {
                hint = "Dán key (mỗi dòng 1 key)"
                setHintTextColor(kit.MUTED_FG)
                setTextColor(kit.CARD_FG)
                textSize = 11.5f
                typeface = Typeface.MONOSPACE
                background = kit.roundBg(kit.CARD, 8)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                minLines = 2
                maxLines = 5
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
            }
            addDrawer.addView(textarea)

            val drawerBtns = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            drawerBtns.addView(TextView(activity).apply {
                text = "Dán"
                textSize = 11.5f
                setTextColor(kit.CARD_FG)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                background = kit.roundBg(kit.SECONDARY, 8)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(8)
                }
                setOnClickListener {
                    val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    val clip = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(activity)?.toString()
                    if (!clip.isNullOrBlank()) {
                        val existing = textarea.text.toString()
                        val combined = if (existing.isBlank()) clip.trim() else "$existing\n${clip.trim()}"
                        textarea.setText(combined)
                        textarea.setSelection(combined.length)
                    } else {
                        Toast.makeText(activity, "Clipboard trống", Toast.LENGTH_SHORT).show()
                    }
                }
            })
            val saveAddBtn = TextView(activity).apply {
                text = "Lưu"
                textSize = 11.5f
                setTextColor(kit.PRIMARY_FG)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                background = kit.roundBg(kit.PRIMARY, 8)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            drawerBtns.addView(saveAddBtn)
            addDrawer.addView(drawerBtns)
            card.addView(addDrawer)

            toggleAddBtn.setOnClickListener {
                isDrawerOpen = !isDrawerOpen
                drawerOpenState[spec.engine] = isDrawerOpen
                addDrawer.visibility = if (isDrawerOpen) View.VISIBLE else View.GONE
                toggleAddBtn.text = if (isDrawerOpen) "Đóng" else "Thêm key"
                toggleAddBtn.setTextColor(if (isDrawerOpen) kit.CARD_FG else kit.PRIMARY_FG)
                toggleAddBtn.background = kit.roundBg(if (isDrawerOpen) kit.SECONDARY else kit.PRIMARY, 8)
            }

            // Keys list
            val keysContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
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
                    keysContainer.addView(TextView(activity).apply {
                        text = "Chưa có key"
                        textSize = 12f
                        setTextColor(kit.MUTED_FG)
                        gravity = Gravity.CENTER
                        background = kit.roundBg(kit.SEC_50, 8)
                        setPadding(dp(12), dp(14), dp(12), dp(14))
                    })
                    return
                }

                keys.forEachIndexed { index, key ->
                    val isNext = index == activeIdx
                    val inCooldown = ApiKeyUsageTracker.isKeyInCooldown(key)
                    val cooldownSec = if (inCooldown) {
                        ((ApiKeyUsageTracker.getCooldownExpiry(key) - System.currentTimeMillis()) / 1000L).coerceAtLeast(1L)
                    } else 0L
                    val isInvalid = ApiKeyUsageTracker.isKeyInvalid(key)
                    val tested = testedStatuses[key]
                    val stats = ApiKeyUsageTracker.getStats(prefs, key)

                    val borderColor = when {
                        isInvalid || tested == false -> kit.DESTRUCTIVE
                        inCooldown -> kit.WARN
                        isNext -> kit.PRIMARY
                        else -> kit.BORDER
                    }
                    val item = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        background = kit.borderedBg(kit.SEC_50, borderColor, 10)
                        setPadding(dp(10), dp(8), dp(10), dp(8))
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = dp(6)
                        }
                    }

                    val row1 = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    val keyTap = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = dp(6)
                        }
                        setOnClickListener {
                            if (keys.size > 1 && index != activeIdx) {
                                spec.setCurrentIdx(index)
                                prefs.edit().putInt(spec.keyIdxPref, index).apply()
                                onChanged()
                                refreshKeys()
                            }
                        }
                    }
                    keyTap.addView(TextView(activity).apply {
                        text = "${index + 1}"
                        textSize = 10.5f
                        setTextColor(if (isNext) kit.PRIMARY_FG else kit.MUTED_FG)
                        typeface = Typeface.DEFAULT_BOLD
                        gravity = Gravity.CENTER
                        val sz = dp(22)
                        layoutParams = LinearLayout.LayoutParams(sz, sz).apply { marginEnd = dp(7) }
                        background = kit.roundBg(if (isNext) kit.PRIMARY else kit.SECONDARY, 6)
                    })
                    keyTap.addView(TextView(activity).apply {
                        text = maskApiKey(key)
                        textSize = 11.5f
                        setTextColor(kit.CARD_FG)
                        typeface = Typeface.MONOSPACE
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.MIDDLE
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    row1.addView(keyTap)

                    val testBtn = TextView(activity).apply {
                        text = when (tested) {
                            true -> "OK"
                            false -> "Lỗi"
                            else -> "Test"
                        }
                        textSize = 10.5f
                        setTextColor(
                            when (tested) {
                                true -> kit.GREEN
                                false -> kit.DESTRUCTIVE
                                else -> kit.CARD_FG
                            }
                        )
                        typeface = Typeface.DEFAULT_BOLD
                        gravity = Gravity.CENTER
                        background = when (tested) {
                            true -> kit.roundBg(kit.GREEN_BG, 7)
                            false -> kit.roundBg(kit.DESTR_15, 7)
                            else -> kit.roundBg(kit.SECONDARY, 7)
                        }
                        setPadding(dp(9), dp(5), dp(9), dp(5))
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            marginEnd = dp(5)
                        }
                    }
                    testBtn.setOnClickListener {
                        testBtn.isEnabled = false
                        testBtn.text = "…"
                        scope.launch {
                            val res = spec.testKey(key)
                            withContext(Dispatchers.Main) {
                                val ok = res.isSuccess
                                testedStatuses[key] = ok
                                if (ok) {
                                    testedErrors.remove(key)
                                    ApiKeyUsageTracker.clearKeyStatus(key)
                                    ApiKeyUsageTracker.clearErrors(prefs, key)
                                } else {
                                    testedErrors[key] = res.exceptionOrNull()?.message ?: "Error"
                                }
                                refreshKeys()
                            }
                        }
                    }
                    row1.addView(testBtn)

                    var armedDelete = false
                    val delBtn = TextView(activity).apply {
                        text = "Xóa"
                        textSize = 10.5f
                        gravity = Gravity.CENTER
                        setTextColor(kit.MUTED_FG)
                        setPadding(dp(9), dp(5), dp(9), dp(5))
                        background = kit.roundBg(kit.SECONDARY, 7)
                    }
                    delBtn.setOnClickListener {
                        if (!armedDelete) {
                            armedDelete = true
                            delBtn.text = "Xóa?"
                            delBtn.setTextColor(kit.DESTRUCTIVE)
                            delBtn.background = kit.roundBg(kit.DESTR_15, 7)
                            delBtn.postDelayed({
                                if (armedDelete) {
                                    armedDelete = false
                                    delBtn.text = "Xóa"
                                    delBtn.setTextColor(kit.MUTED_FG)
                                    delBtn.background = kit.roundBg(kit.SECONDARY, 7)
                                }
                            }, 2500L)
                        } else {
                            armedDelete = false
                            val prevKeys = spec.getKeys().toList()
                            spec.removeKey(index)
                            try {
                                spec.saveKeys()
                            } catch (e: Exception) {
                                // Restore previous keys cleanly if Keystore fails to persist
                                spec.getKeys().indices.reversed().forEach { spec.removeKey(it) }
                                prevKeys.forEach { spec.addKey(it) }
                                showStatus("Không thể lưu key (lỗi Keystore)", kit.DESTRUCTIVE, kit.DESTR_15)
                                Toast.makeText(activity, "Lỗi mã hóa Keystore — chưa xóa key", Toast.LENGTH_LONG).show()
                                return@setOnClickListener
                            }
                            testedStatuses.remove(key)
                            testedErrors.remove(key)
                            ApiKeyUsageTracker.removeStats(prefs, key)
                            onChanged()
                            updateHeaderCount()
                            renderTabs()
                            refreshKeys()
                        }
                    }
                    row1.addView(delBtn)
                    item.addView(row1)

                    // Meta stats row
                    val meta = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(29), dp(4), 0, 0)
                    }
                    meta.addView(TextView(activity).apply {
                        text = "${stats.successes} OK"
                        textSize = 10.5f
                        setTextColor(kit.GREEN)
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            marginEnd = dp(10)
                        }
                    })
                    meta.addView(TextView(activity).apply {
                        text = "${stats.failures} lỗi"
                        textSize = 10.5f
                        setTextColor(if (stats.failures > 0) kit.DESTRUCTIVE else kit.MUTED_FG)
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            marginEnd = dp(8)
                        }
                    })
                    if (isInvalid) {
                        meta.addView(TextView(activity).apply {
                            text = "Hỏng"
                            textSize = 9.5f
                            setTextColor(kit.DESTRUCTIVE)
                            typeface = Typeface.DEFAULT_BOLD
                            background = kit.roundBg(kit.DESTR_15, 5)
                            setPadding(dp(5), dp(1), dp(5), dp(1))
                        })
                    } else if (inCooldown) {
                        meta.addView(TextView(activity).apply {
                            text = "${cooldownSec}s"
                            textSize = 9.5f
                            setTextColor(kit.WARN)
                            typeface = Typeface.DEFAULT_BOLD
                            background = kit.roundBg(kit.WARN_BG, 5)
                            setPadding(dp(5), dp(1), dp(5), dp(1))
                        })
                    }
                    item.addView(meta)

                    val errDetail = testedErrors[key]
                    if (!errDetail.isNullOrBlank()) {
                        item.addView(TextView(activity).apply {
                            text = errDetail
                            textSize = 10f
                            setTextColor(kit.DESTRUCTIVE)
                            maxLines = 2
                            setPadding(dp(29), dp(2), 0, 0)
                        })
                    }
                    keysContainer.addView(item)
                }
            }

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
                    showStatus(
                        if (invalidCount > 0) "Key không hợp lệ" else "Không có key mới",
                        kit.WARN,
                        kit.WARN_BG
                    )
                    return@setOnClickListener
                }
                val prevKeys = spec.getKeys().toList()
                newKeys.forEach { spec.addKey(it) }
                try {
                    spec.saveKeys()
                } catch (e: Exception) {
                    spec.getKeys().indices.reversed().forEach { spec.removeKey(it) }
                    prevKeys.forEach { spec.addKey(it) }
                    showStatus("Không thể lưu key (lỗi Keystore)", kit.DESTRUCTIVE, kit.DESTR_15)
                    Toast.makeText(activity, "Lỗi mã hóa Keystore — chưa lưu key", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                onChanged()
                textarea.setText("")
                isDrawerOpen = false
                drawerOpenState[spec.engine] = false
                addDrawer.visibility = View.GONE
                toggleAddBtn.text = "Thêm key"
                toggleAddBtn.setTextColor(kit.PRIMARY_FG)
                toggleAddBtn.background = kit.roundBg(kit.PRIMARY, 8)
                val msg = buildString {
                    append("Đã thêm ${newKeys.size} key")
                    if (dupes > 0) append(", bỏ $dupes trùng")
                    if (invalidCount > 0) append(", $invalidCount lỗi")
                }
                showStatus(msg, kit.GREEN, kit.GREEN_BG)
                updateHeaderCount()
                renderTabs()
                refreshKeys()
            }

            clearErrBtn.setOnClickListener {
                spec.getKeys().forEach { key ->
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
                scope.launch {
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
                        testAllBtn.text = "Test tất cả"
                        showStatus(
                            "$okCount OK · $failCount lỗi",
                            if (failCount == 0) kit.GREEN else kit.WARN,
                            if (failCount == 0) kit.GREEN_BG else kit.WARN_BG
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

        dialog.setContentView(root)
        dialog.window?.apply {
            WindowCompat.setDecorFitsSystemWindows(this, false)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(dp(16) + bars.left, dp(10), dp(16) + bars.right, dp(18) + maxOf(bars.bottom, ime.bottom))
            insets
        }
        BrowserUi.trackDialog(activity, dialog)
        dialog.show()
    }
}
