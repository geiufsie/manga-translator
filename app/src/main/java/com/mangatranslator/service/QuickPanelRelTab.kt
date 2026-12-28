package com.mangatranslator.service

import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.mangatranslator.util.UiStrings

/**
 * QuickPanelRelTab: Tab "Quan hệ" (Character Relations) for QuickPanelController.
 * Redesigned with UiKit design system (dark oklch palette, section cards, chips).
 *
 * Sections:
 *   1. Nhân vật (Characters)  — letter badge + name input + gender cycle + remove
 *   2. Cách xưng hô (Pronouns) — subject/relation/target + selfCall/otherCall
 *   3. Preset nhanh (Quick presets) — horizontal scroll chip row
 */
internal fun QuickPanelController.buildRelTab(panelView: FrameLayout): View {

    return with(service) {

        val MP = LinearLayout.LayoutParams.MATCH_PARENT
        val WC = LinearLayout.LayoutParams.WRAP_CONTENT
        fun lp(w: Int, h: Int, wt: Float = 0f) = LinearLayout.LayoutParams(w, h, wt)
        val LETTERS = "ABCDEFGHIJKLMNOP"
        val _prefs = this@buildRelTab.prefs
        fun roundBg(color: Int, radiusDp: Int = 8) = this@buildRelTab.kit.roundBg(color, radiusDp)

        // Design tokens
        val PRIMARY     = kit.PRIMARY
        val PRIMARY_15  = kit.PRIMARY_15
        val PRIMARY_FG  = kit.PRIMARY_FG
        val CARD_FG     = kit.CARD_FG
        val MUTED_FG    = kit.MUTED_FG
        val SECONDARY   = kit.SECONDARY
        val SEC_50      = kit.SEC_50
        val DESTRUCTIVE = kit.DESTRUCTIVE
        val CARD        = kit.CARD
        val BORDER      = kit.BORDER

        // State
        // charViews: Triple<nameInput, genderBtn, rowView>
        val charViews = mutableListOf<Triple<EditText, TextView, LinearLayout>>()
        // relViews: [subBtn, relInput, tgtBtn, selfInput, callInput, cardView] all as View
        val relViews  = mutableListOf<List<View>>()
        var activeRelRow: List<View>? = null

        val charContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val relContainer  = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Keep a reference to the description text so we can update count
        var charDescView: TextView? = null

        // Load existing structured JSON
        val structuredJson = _prefs.getString("character_relationship_structured", "") ?: ""
        val initChars = mutableListOf<Pair<String, String>>()   // (name, gender)
        val initRels  = mutableListOf<List<String>>()            // [subject, rel, target, selfP, callP]
        var initInnerThoughts = if (_prefs.contains("inner_thought_pronouns")) {
            _prefs.getString("inner_thought_pronouns", "") ?: ""
        } else {
            ""
        }
        if (structuredJson.isNotBlank()) {
            runCatching {
                val json = org.json.JSONObject(structuredJson)
                val ca = json.optJSONArray("characters")
                if (ca != null) for (i in 0 until ca.length()) {
                    val c = ca.getJSONObject(i)
                    initChars += Pair(c.optString("name", ""), c.optString("gender", "?"))
                }
                val ra = json.optJSONArray("relations")
                if (ra != null) for (i in 0 until ra.length()) {
                    val r = ra.getJSONObject(i)
                    initRels += listOf(
                        r.optString("subject", "A"), r.optString("rel", ""),
                        r.optString("target", "B"), r.optString("selfPronoun", ""),
                        r.optString("callPronoun", "")
                    )
                }
                if (!_prefs.contains("inner_thought_pronouns")) {
                    initInnerThoughts = json.optString("innerThoughts", "")
                }
            }
        }
        if (initChars.isEmpty()) { initChars += Pair("", "M"); initChars += Pair("", "F") }
        if (initRels.isEmpty()) initRels += listOf("A", "", "B", "", "")

        val innerThoughtInput = EditText(this).apply {
            setText(initInnerThoughts)
            hint = UiStrings.innerThoughtHint
            setHintTextColor(MUTED_FG)
            setTextColor(CARD_FG)
            background = roundBg(CARD, 8)
            textSize = 13f
            isSingleLine = true
            setPadding(dpToPx(10), dpToPx(6), dpToPx(10), dpToPx(6))
            layoutParams = lp(0, WC, 1f)
        }

        var isInitializingData = true

        // Instruction generation (injected into AI prompt)
        fun generateInstruction(): String {
            if (charViews.isEmpty()) return ""
            val sb = StringBuilder()
            val charLines = charViews.mapIndexed { i, (nameInput, genderBtn, _) ->
                val letter = LETTERS[i]
                val name   = nameInput.text.toString().trim()
                val gender = genderBtn.tag as? String ?: "?"
                val nameStr = if (name.isNotBlank()) "$letter ($name)" else "$letter"
                val gStr = when (gender) {
                    "M"  -> UiStrings.maleDesc
                    "F"  -> UiStrings.femaleDesc
                    else -> UiStrings.unknownGenderDesc
                }
                "  • $nameStr — $gStr"
            }
            sb.append("${UiStrings.charsSection}\n").append(charLines.joinToString("\n")).append("\n")
            val relLines = relViews.mapNotNull { rv ->
                val sBtn  = rv[0] as TextView
                val rInp  = rv[1] as EditText
                val tBtn  = rv[2] as TextView
                val sInp  = rv[3] as EditText
                val cInp  = rv[4] as EditText
                val rel   = rInp.text.toString().trim()
                if (rel.isBlank()) return@mapNotNull null
                val sIdx  = (sBtn.tag as? Int ?: 0).coerceIn(0, maxOf(0, charViews.size - 1))
                val tIdx  = (tBtn.tag as? Int ?: 0).coerceIn(0, maxOf(0, charViews.size - 1))
                val sName = charViews.getOrNull(sIdx)?.first?.text?.toString()?.trim() ?: ""
                val tName = charViews.getOrNull(tIdx)?.first?.text?.toString()?.trim() ?: ""
                val sStr  = if (sName.isNotBlank()) "${LETTERS[sIdx]} ($sName)" else LETTERS[sIdx].toString()
                val tStr  = if (tName.isNotBlank()) "${LETTERS[tIdx]} ($tName)" else LETTERS[tIdx].toString()
                val selfP = sInp.text.toString().trim()
                val callP = cInp.text.toString().trim()
                buildString {
                    append("  • ${UiStrings.isRelOf(sStr, rel, tStr)}")
                    if (selfP.isNotBlank()) append(": ${UiStrings.selfPronounLine(selfP)}")
                    if (callP.isNotBlank()) append(", ${UiStrings.callPronounLine(tStr, callP)}")
                }
            }
            if (relLines.isNotEmpty()) sb.append("\n${UiStrings.addrSection}\n").append(relLines.joinToString("\n"))
            val innerP = innerThoughtInput.text.toString().trim()
            if (innerP.isNotBlank()) {
                sb.append("\n${UiStrings.innerThoughtLabel}\n  • $innerP")
            }
            return sb.toString().trim()
        }

        // Save relationships
        fun saveRelationships() {
            if (isInitializingData) return
            val charsJson = org.json.JSONArray()
            charViews.forEachIndexed { i, (nameInput, genderBtn, _) ->
                charsJson.put(org.json.JSONObject().also { j ->
                    j.put("letter", LETTERS[i].toString())
                    j.put("name",   nameInput.text.toString().trim())
                    j.put("gender", genderBtn.tag as? String ?: "?")
                })
            }
            val relsJson = org.json.JSONArray()
            relViews.forEach { rv ->
                val sBtn = rv[0] as TextView
                val rInp = rv[1] as EditText
                val tBtn = rv[2] as TextView
                val sInp = rv[3] as EditText
                val cInp = rv[4] as EditText
                relsJson.put(org.json.JSONObject().also { j ->
                    val sI = (sBtn.tag as? Int ?: 0).coerceIn(0, maxOf(0, charViews.size - 1))
                    val tI = (tBtn.tag as? Int ?: 0).coerceIn(0, maxOf(0, charViews.size - 1))
                    j.put("subject",     LETTERS[sI].toString())
                    j.put("rel",         rInp.text.toString().trim())
                    j.put("target",      LETTERS[tI].toString())
                    j.put("selfPronoun", sInp.text.toString().trim())
                    j.put("callPronoun", cInp.text.toString().trim())
                })
            }
            val innerP = innerThoughtInput.text.toString().trim()
            val structuredStr = org.json.JSONObject().also {
                it.put("characters", charsJson); it.put("relations", relsJson)
                it.put("innerThoughts", innerP)
            }.toString()
            val instrText = generateInstruction()
            _prefs.edit()
                .putString("character_relationship_structured", structuredStr)
                .putString("character_relationship", instrText)
                .putString("inner_thought_pronouns", innerP)
                .apply()
            val relChanged = translationRouter.characterRelationship != instrText
            val innerChanged = translationRouter.innerThoughtPronouns != innerP
            translationRouter.setCharacterRelationship(instrText)
            translationRouter.setInnerThoughtPronouns(innerP)
            if (relChanged || innerChanged) {
                cachedLayouts = null
                cachedFrameHash = 0L
            }
        }

        // Auto-save TextWatcher
        val autoSaveWatcher = object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { saveRelationships() }
        }
        innerThoughtInput.addTextChangedListener(autoSaveWatcher)

        // Update character count description
        fun updateCharDesc() {
            charDescView?.text = "${charViews.size}/16"
        }

        // Gender button: cycles M -> F -> ? (pure monochrome text)
        fun renderGenderLabel(g: String): String = when (g) {
            "M"  -> UiStrings.s("Nam", "M")
            "F"  -> UiStrings.s("Nữ", "F")
            else -> "?"
        }

        fun renderGenderBtn(btn: TextView, g: String) {
            btn.tag = g
            btn.text = renderGenderLabel(g)
            btn.setTextColor(if (g == "?") MUTED_FG else CARD_FG)
            btn.background = if (g == "?") roundBg(SECONDARY, 8)
                else kit.borderedBg(SECONDARY, BORDER, 8)
        }

        fun makeGenderBtn(init: String): TextView {
            val btn = TextView(this)
            renderGenderBtn(btn, init)
            btn.gravity = Gravity.CENTER
            btn.textSize = 11f
            btn.typeface = Typeface.DEFAULT_BOLD
            btn.minWidth = dpToPx(38)
            btn.minHeight = dpToPx(30)
            btn.setPadding(dpToPx(6), dpToPx(4), dpToPx(6), dpToPx(4))
            btn.layoutParams = lp(WC, WC).apply { setMargins(dpToPx(6), 0, 0, 0) }
            btn.setOnClickListener {
                val idx = charViews.indexOfFirst { it.second === btn }
                if (idx >= 0) {
                    val cur = charViews.map { it.second.tag as? String ?: "?" }
                    val updated = QuickPanelLayoutHelper.resolveGenderPairAfterToggle(cur, idx)
                    updated.forEachIndexed { i, g ->
                        charViews.getOrNull(i)?.second?.let { renderGenderBtn(it, g) }
                    }
                } else {
                    val next = when (btn.tag as? String) { "M" -> "F"; "F" -> "?"; else -> "M" }
                    renderGenderBtn(btn, next)
                }
                saveRelationships()
            }
            return btn
        }

        // Letter cycling button (A/B/C...)
        fun makeLetterBtn(initIdx: Int): TextView {
            val btn = TextView(this)
            fun render(idx: Int) {
                val safe = idx.coerceIn(0, maxOf(0, charViews.size - 1))
                btn.tag = safe
                btn.text = LETTERS.getOrElse(safe) { 'A' }.toString()
            }
            render(initIdx.coerceAtLeast(0))
            btn.background = roundBg(PRIMARY, 8)
            btn.setTextColor(PRIMARY_FG)
            btn.gravity = Gravity.CENTER
            btn.textSize = 13f
            btn.typeface = Typeface.DEFAULT_BOLD
            val s = dpToPx(30)
            btn.layoutParams = lp(s, s).apply { setMargins(dpToPx(2), 0, dpToPx(2), 0) }
            btn.setOnClickListener {
                val next = ((btn.tag as? Int ?: 0) + 1) % maxOf(1, charViews.size)
                render(next); saveRelationships()
            }
            return btn
        }

        // "Thêm" action button (for section headers)
        fun addActionBtn(onClick: () -> Unit): View = TextView(this).apply {
            text = UiStrings.s("Thêm", "Add")
            textSize = 11.5f
            setTextColor(CARD_FG)
            typeface = Typeface.DEFAULT_BOLD
            background = kit.borderedBg(SECONDARY, BORDER, 8)
            gravity = Gravity.CENTER
            setPadding(dpToPx(12), dpToPx(5), dpToPx(12), dpToPx(5))
            setOnClickListener { onClick() }
        }

        // Add character row
        fun addCharRow(name: String = "", gender: String = "?") {
            if (charViews.size >= LETTERS.length) return
            val letter = LETTERS[charViews.size]

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundBg(SEC_50, 10)
                setPadding(dpToPx(8), dpToPx(6), dpToPx(8), dpToPx(6))
                layoutParams = lp(MP, WC).apply { bottomMargin = dpToPx(6) }
            }

            // Letter badge
            val badge = TextView(this).apply {
                text = letter.toString()
                textSize = 12.5f
                setTextColor(CARD_FG)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                background = roundBg(SECONDARY, 8)
                val s = dpToPx(28)
                layoutParams = lp(s, s).apply { marginEnd = dpToPx(8) }
            }
            row.addView(badge)

            // Name input
            val nameInput = EditText(this).apply {
                setText(name)
                hint = UiStrings.charNameHint
                setHintTextColor(MUTED_FG)
                setTextColor(CARD_FG)
                background = roundBg(CARD, 8)
                textSize = 13f
                isSingleLine = true
                setPadding(dpToPx(10), dpToPx(6), dpToPx(10), dpToPx(6))
                layoutParams = lp(0, WC, 1f)
                addTextChangedListener(autoSaveWatcher)
            }
            row.addView(nameInput)

            // Gender cycle button
            val genderBtn = makeGenderBtn(gender)
            row.addView(genderBtn)

            // Remove button (pure text)
            row.addView(TextView(this).apply {
                text = UiStrings.s("Xóa", "Del")
                textSize = 11f
                gravity = Gravity.CENTER
                setTextColor(MUTED_FG)
                setPadding(dpToPx(8), dpToPx(6), dpToPx(4), dpToPx(6))
                layoutParams = lp(WC, WC).apply { setMargins(dpToPx(4), 0, 0, 0) }
                setOnClickListener {
                    setTextColor(DESTRUCTIVE)
                    val i = charViews.indexOfFirst { it.first === nameInput }
                    if (i >= 0) {
                        charViews.removeAt(i)
                        charContainer.removeView(row)
                        updateCharDesc()
                        saveRelationships()
                    }
                }
            })

            charViews += Triple(nameInput, genderBtn, row)
            charContainer.addView(row)
            updateCharDesc()
        }

        // Add relationship row
        fun addRelRow(
            subject: String = "A", rel: String = "", target: String = "B",
            selfP: String = "", callP: String = ""
        ) {
            val subIdx = LETTERS.indexOf(subject.firstOrNull() ?: 'A').let { if (it < 0) 0 else it }
            val tgtIdx = LETTERS.indexOf(target.firstOrNull() ?: 'B').let { if (it < 0) 1 else it }

            // Card container
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = roundBg(SEC_50, 10)
                setPadding(dpToPx(10), dpToPx(10), dpToPx(10), dpToPx(10))
                layoutParams = lp(MP, WC).apply { bottomMargin = dpToPx(8) }
            }

            // Row 1: [A] + "là" + relInput + "với" + [B] + Xóa
            val row1 = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = lp(MP, WC).apply { bottomMargin = dpToPx(8) }
            }
            val subBtn = makeLetterBtn(subIdx)
            row1.addView(subBtn)

            row1.addView(TextView(this).apply {
                text = UiStrings.isLabel
                textSize = 12f
                setTextColor(MUTED_FG)
                layoutParams = lp(WC, WC).apply { setMargins(dpToPx(6), 0, dpToPx(6), 0) }
            })

            val relInput = EditText(this).apply {
                setText(rel)
                hint = UiStrings.relHint
                setHintTextColor(MUTED_FG)
                setTextColor(CARD_FG)
                background = roundBg(CARD, 8)
                textSize = 13f
                isSingleLine = true
                setPadding(dpToPx(10), dpToPx(5), dpToPx(10), dpToPx(5))
                layoutParams = lp(0, WC, 1f)
                addTextChangedListener(autoSaveWatcher)
            }
            row1.addView(relInput)

            row1.addView(TextView(this).apply {
                text = UiStrings.withLabel
                textSize = 12f
                setTextColor(MUTED_FG)
                layoutParams = lp(WC, WC).apply { setMargins(dpToPx(6), 0, dpToPx(6), 0) }
            })

            val tgtBtn = makeLetterBtn(tgtIdx)
            row1.addView(tgtBtn)

            row1.addView(TextView(this).apply {
                text = UiStrings.s("Xóa", "Del")
                textSize = 11f
                gravity = Gravity.CENTER
                setTextColor(MUTED_FG)
                setPadding(dpToPx(8), dpToPx(6), dpToPx(2), dpToPx(6))
                layoutParams = lp(WC, WC).apply { setMargins(dpToPx(4), 0, 0, 0) }
                setOnClickListener {
                    setTextColor(DESTRUCTIVE)
                    val i = relViews.indexOfFirst { it[1] === relInput }
                    if (i >= 0) {
                        val deletedRel = relInput.text.toString().trim()
                        if (activeRelRow === relViews[i]) activeRelRow = null
                        relViews.removeAt(i)
                        relContainer.removeView(card)
                        val remainingRels = relViews.map { (it[1] as EditText).text.toString().trim() }
                        if (QuickPanelLayoutHelper.shouldClearInnerThoughts(remainingRels)) {
                            innerThoughtInput.setText("")
                        } else if (deletedRel.isNotBlank()) {
                            val deletedSuggested = com.mangatranslator.translate.TranslationPrompts.getDefaultInnerThoughtPronouns(deletedRel)
                            if (deletedSuggested != null && innerThoughtInput.text.toString().trim() == deletedSuggested) {
                                val nextSuggested = remainingRels.firstNotNullOfOrNull {
                                    com.mangatranslator.translate.TranslationPrompts.getDefaultInnerThoughtPronouns(it)
                                } ?: ""
                                innerThoughtInput.setText(nextSuggested)
                            }
                        }
                        saveRelationships()
                    }
                }
            })
            card.addView(row1)

            // Row 2: "xưng là" + selfInput + "gọi là" + callInput
            val row2 = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            row2.addView(TextView(this).apply {
                text = UiStrings.selfLabel
                textSize = 12f
                setTextColor(MUTED_FG)
                layoutParams = lp(WC, WC).apply { setMargins(dpToPx(2), 0, dpToPx(6), 0) }
            })
            val selfInput = EditText(this).apply {
                setText(selfP)
                hint = UiStrings.pronounHint
                setHintTextColor(MUTED_FG)
                setTextColor(CARD_FG)
                background = roundBg(CARD, 8)
                textSize = 13f
                isSingleLine = true
                setPadding(dpToPx(10), dpToPx(5), dpToPx(10), dpToPx(5))
                layoutParams = lp(0, WC, 1f)
                addTextChangedListener(autoSaveWatcher)
            }
            row2.addView(selfInput)

            row2.addView(TextView(this).apply {
                text = UiStrings.callLabel
                textSize = 12f
                setTextColor(MUTED_FG)
                layoutParams = lp(WC, WC).apply { setMargins(dpToPx(6), 0, dpToPx(6), 0) }
            })
            val callInput = EditText(this).apply {
                setText(callP)
                hint = UiStrings.pronounHint
                setHintTextColor(MUTED_FG)
                setTextColor(CARD_FG)
                background = roundBg(CARD, 8)
                textSize = 13f
                isSingleLine = true
                setPadding(dpToPx(10), dpToPx(5), dpToPx(10), dpToPx(5))
                layoutParams = lp(0, WC, 1f)
                addTextChangedListener(autoSaveWatcher)
            }
            row2.addView(callInput)
            card.addView(row2)

            val rowViews = listOf(subBtn, relInput, tgtBtn, selfInput, callInput, card)
            relViews += rowViews
            relContainer.addView(card)

            // Focus tracking for preset application
            val focusListener = View.OnFocusChangeListener { _, hasFocus ->
                if (hasFocus) activeRelRow = rowViews
            }
            relInput.onFocusChangeListener = focusListener
            selfInput.onFocusChangeListener = focusListener
            callInput.onFocusChangeListener = focusListener
            activeRelRow = rowViews
        }

        // Populate from loaded data
        initChars.forEach { (name, gender) -> addCharRow(name, gender) }
        initRels.forEach { r -> addRelRow(r[0], r[1], r[2], r.getOrElse(3) { "" }, r.getOrElse(4) { "" }) }
        isInitializingData = false

        //  BUILD UI — 3 cohesive cards:
        //    1. Cách xưng hô (Presets chip strip merged at top + pronoun rows)
        //    2. Nhân vật (character names & genders)
        //    3. Xưng hô nội tâm (auto-filled by presets, fine-tune at bottom)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val innerPresets = listOf(
            "tôi - bà ấy / tôi - thằng bé",
            "tôi - ông ấy / tôi - thằng bé",
            "mình - cậu ấy / mình - cô ấy",
            "mình - cô ấy / mình - anh ấy",
            "mình - hắn / tôi - ả",
            "tôi - cô ấy / tôi - anh ấy",
            "ta - ngươi / tôi - ngài"
        )

        // Section 1: Cách xưng hô (Presets + Pronouns/Address)
        col.addView(kit.section(
            title = UiStrings.s("Cách xưng hô", "Pronouns / Address"),
            action = addActionBtn { addRelRow() }
        ) { card ->
            card.tag = QuickPanelController.TAG_NO_TAB_SWIPE
            val presetTemplates = UiStrings.presets
            val presetStrip = kit.hScrollChips { chipRow ->
                presetTemplates.forEach { (label, data) ->
                    val (gA, gB, vals) = data
                    chipRow.addView(kit.chip(
                        label = label,
                        active = false
                    ) {
                        if (relViews.isEmpty()) addRelRow()
                        val targetRow = activeRelRow ?: relViews.lastOrNull()
                        targetRow?.let { rv ->
                            val sIdx = (rv[0] as TextView).tag as? Int ?: 0
                            val tIdx = (rv[2] as TextView).tag as? Int ?: 1
                            charViews.getOrNull(sIdx)?.second?.let { renderGenderBtn(it, gA) }
                            charViews.getOrNull(tIdx)?.second?.let { renderGenderBtn(it, gB) }
                            (rv[1] as EditText).setText(vals[0])
                            (rv[3] as EditText).setText(vals[1])
                            (rv[4] as EditText).setText(vals[2])
                            val currentInner = innerThoughtInput.text.toString().trim()
                            val suggestedInner = com.mangatranslator.translate.TranslationPrompts.getDefaultInnerThoughtPronouns(label)
                            if (suggestedInner != null && (currentInner.isBlank() || currentInner == com.mangatranslator.translate.TranslationPrompts.DEFAULT_INNER_THOUGHT_PRONOUNS || innerPresets.contains(currentInner))) {
                                innerThoughtInput.setText(suggestedInner)
                            }
                            saveRelationships()
                        }
                    })
                }
            }
            (presetStrip.layoutParams as? LinearLayout.LayoutParams)?.bottomMargin = dpToPx(8)
            card.addView(presetStrip)
            card.addView(relContainer)
        })

        // Section 3: Nhân vật (Characters)
        col.addView(kit.section(
            title = UiStrings.s("Nhân vật", "Characters"),
            description = "${charViews.size}/16",
            action = addActionBtn {
                val existing = charViews.map { it.second.tag as? String ?: "?" }
                addCharRow(gender = QuickPanelLayoutHelper.nextDefaultGender(existing))
                updateCharDesc()
                saveRelationships()
            }
        ) { card ->
            runCatching {
                val header = card.getChildAt(0) as? LinearLayout
                val textCol = header?.getChildAt(0) as? LinearLayout
                if (textCol != null && textCol.childCount > 1) {
                    charDescView = textCol.getChildAt(1) as? TextView
                }
            }
            card.addView(charContainer)
        })

        // Section 4: Xưng hô nội tâm (Inner thought)
        col.addView(kit.section(
            title = UiStrings.innerThoughtTitle
        ) { card ->
            card.tag = QuickPanelController.TAG_NO_TAB_SWIPE
            card.addView(kit.hScrollChips { chipRow ->
                innerPresets.forEach { preset ->
                    chipRow.addView(kit.chip(
                        label = preset,
                        active = false
                    ) {
                        innerThoughtInput.setText(preset)
                        saveRelationships()
                    })
                }
            })

            val inputRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundBg(SEC_50, 10)
                setPadding(dpToPx(8), dpToPx(6), dpToPx(8), dpToPx(6))
                layoutParams = lp(MP, WC).apply { topMargin = dpToPx(6) }
            }
            inputRow.addView(innerThoughtInput)

            inputRow.addView(TextView(this).apply {
                text = UiStrings.s("Xóa", "Clear")
                textSize = 11f
                gravity = Gravity.CENTER
                setTextColor(MUTED_FG)
                setPadding(dpToPx(8), dpToPx(6), dpToPx(4), dpToPx(6))
                layoutParams = lp(WC, WC).apply { setMargins(dpToPx(4), 0, 0, 0) }
                setOnClickListener {
                    innerThoughtInput.setText("")
                    saveRelationships()
                }
            })
            card.addView(inputRow)
        })

        col
    }
}
