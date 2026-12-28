package com.mangatranslator.service

import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.mangatranslator.translate.WordReplacementRule
import com.mangatranslator.util.UiStrings

/**
 * In-sheet Quick Panel subpage allowing users to add, edit, delete, toggle, or clear
 * custom post-translation word replacement rules on the fly.
 */
internal fun QuickPanelController.buildWordReplacementManager(onBack: () -> Unit): View {
    val k = kit
    val ctx = service

    val rules = service.translationRouter.wordReplacementRules.toMutableList()
    var editingIndex = -1
    var confirmClearArmed = false

    fun persistAndInvalidateCache() {
        service.translationRouter.setWordReplacementRules(rules)
        service.cachedLayouts = null
        service.cachedFrameHash = 0L
    }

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
        text = UiStrings.s("Từ điển thay thế", "Word Replacements")
        textSize = 13.5f
        setTextColor(k.CARD_FG)
        typeface = Typeface.DEFAULT_BOLD
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
    })
    val countTv = TextView(ctx).apply {
        textSize = 11f
        setTextColor(k.MUTED_FG)
    }
    header.addView(countTv)
    root.addView(header)

    root.addView(View(ctx).apply {
        setBackgroundColor(k.BORDER)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1)
    })

    // Scrollable body
    val scroll = ScrollView(ctx).apply {
        isVerticalScrollBarEnabled = true
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            0,
            1f
        )
    }
    val bodyCol = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(k.dpToPx(14), k.dpToPx(10), k.dpToPx(14), k.dpToPx(16))
    }
    scroll.addView(bodyCol)
    root.addView(scroll)

    // Enable/Disable Toggle Card
    bodyCol.addView(k.section(
        title = UiStrings.s("Trạng thái", "Status")
    ) { card ->
        card.addView(k.toggleRow(
            label = UiStrings.s("Bật thay thế từ sau khi dịch", "Enable word replacement"),
            desc = UiStrings.s(
                "Tự động áp dụng cả chữ thường, Viết hoa đầu câu và VIẾT HOA",
                "Automatically matches lowercase, Capitalized, and UPPERCASE"
            ),
            checked = service.translationRouter.wordReplacementsEnabled
        ) { enabled ->
            service.translationRouter.setWordReplacementsEnabled(enabled)
            service.cachedLayouts = null
            service.cachedFrameHash = 0L
        })
    })

    // Add / Edit Input Card
    val fromInput = EditText(ctx).apply {
        hint = UiStrings.s("Từ gốc cần thay...", "Source word...")
        setHintTextColor(k.MUTED_FG)
        setTextColor(k.CARD_FG)
        textSize = 13f
        inputType = InputType.TYPE_CLASS_TEXT
        isSingleLine = true
        background = k.borderedBg(k.SECONDARY, k.BORDER, 8)
        setPadding(k.dpToPx(10), k.dpToPx(8), k.dpToPx(10), k.dpToPx(8))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = k.dpToPx(8) }
    }
    val toInput = EditText(ctx).apply {
        hint = UiStrings.s("Thay bằng...", "Replace with...")
        setHintTextColor(k.MUTED_FG)
        setTextColor(k.CARD_FG)
        textSize = 13f
        inputType = InputType.TYPE_CLASS_TEXT
        isSingleLine = true
        background = k.borderedBg(k.SECONDARY, k.BORDER, 8)
        setPadding(k.dpToPx(10), k.dpToPx(8), k.dpToPx(10), k.dpToPx(8))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = k.dpToPx(8) }
    }

    val errorTv = TextView(ctx).apply {
        textSize = 11f
        setTextColor(k.DESTRUCTIVE)
        visibility = View.GONE
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = k.dpToPx(6) }
    }

    lateinit var saveBtn: TextView
    lateinit var cancelEditBtn: TextView
    lateinit var listContainer: LinearLayout
    lateinit var clearAllBtn: TextView
    lateinit var rebuildList: () -> Unit

    fun resetForm() {
        editingIndex = -1
        fromInput.setText("")
        toInput.setText("")
        errorTv.visibility = View.GONE
        saveBtn.text = UiStrings.s("Thêm quy tắc", "Add Rule")
        cancelEditBtn.visibility = View.GONE
    }

    val btnRow = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    saveBtn = TextView(ctx).apply {
        text = UiStrings.s("Thêm quy tắc", "Add Rule")
        textSize = 12.5f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(k.PRIMARY_FG)
        gravity = Gravity.CENTER
        background = k.borderedBg(k.PRIMARY, k.PRIMARY, 8)
        setPadding(k.dpToPx(12), k.dpToPx(9), k.dpToPx(12), k.dpToPx(9))
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        setOnClickListener {
            val from = fromInput.text.toString().trim()
            val to = toInput.text.toString().trim()
            if (from.isEmpty()) {
                errorTv.text = UiStrings.s("Vui lòng nhập từ gốc", "Please enter source word")
                errorTv.visibility = View.VISIBLE
                return@setOnClickListener
            }
            errorTv.visibility = View.GONE
            if (editingIndex in rules.indices) {
                rules[editingIndex] = WordReplacementRule(from, to)
            } else {
                val dupIdx = rules.indexOfFirst { it.from.equals(from, ignoreCase = true) }
                if (dupIdx >= 0) {
                    rules[dupIdx] = WordReplacementRule(from, to)
                } else {
                    rules.add(0, WordReplacementRule(from, to))
                }
            }
            persistAndInvalidateCache()
            resetForm()
            rebuildList()
        }
    }
    cancelEditBtn = TextView(ctx).apply {
        text = UiStrings.s("Hủy", "Cancel")
        textSize = 12f
        setTextColor(k.CARD_FG)
        gravity = Gravity.CENTER
        background = k.borderedBg(k.SECONDARY, k.BORDER, 8)
        setPadding(k.dpToPx(12), k.dpToPx(9), k.dpToPx(12), k.dpToPx(9))
        visibility = View.GONE
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = k.dpToPx(8) }
        setOnClickListener { resetForm() }
    }
    btnRow.addView(saveBtn)
    btnRow.addView(cancelEditBtn)

    bodyCol.addView(k.section(
        title = UiStrings.s("Thêm / Sửa quy tắc", "Add / Edit Rule")
    ) { card ->
        card.addView(fromInput)
        card.addView(toInput)
        card.addView(errorTv)
        card.addView(btnRow)
    })

    // Rules List Card
    listContainer = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
    }
    clearAllBtn = TextView(ctx).apply {
        text = UiStrings.s("Xóa tất cả", "Clear All")
        textSize = 12f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(k.DESTRUCTIVE)
        gravity = Gravity.CENTER
        background = k.borderedBg(k.SECONDARY, k.BORDER, 8)
        setPadding(k.dpToPx(12), k.dpToPx(8), k.dpToPx(12), k.dpToPx(8))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = k.dpToPx(10) }
        setOnClickListener {
            if (!confirmClearArmed) {
                confirmClearArmed = true
                text = UiStrings.s("Bấm lại để xác nhận xóa tất cả", "Tap again to confirm clear all")
                postDelayed({
                    if (isAttachedToWindow && confirmClearArmed) {
                        confirmClearArmed = false
                        text = UiStrings.s("Xóa tất cả", "Clear All")
                    }
                }, 3000L)
            } else {
                confirmClearArmed = false
                rules.clear()
                persistAndInvalidateCache()
                resetForm()
                rebuildList()
            }
        }
    }

    bodyCol.addView(k.section(
        title = UiStrings.s("Danh sách hiện tại", "Current Rules")
    ) { card ->
        card.addView(listContainer)
        card.addView(clearAllBtn)
    })

    rebuildList = {
        listContainer.removeAllViews()
        countTv.text = UiStrings.s("${rules.size} mục", "${rules.size} rules")
        clearAllBtn.visibility = if (rules.isNotEmpty()) View.VISIBLE else View.GONE
        if (!confirmClearArmed) {
            clearAllBtn.text = UiStrings.s("Xóa tất cả", "Clear All")
        }

        if (rules.isEmpty()) {
            listContainer.addView(TextView(ctx).apply {
                text = UiStrings.s(
                    "Danh sách đang trống.\nThêm cặp từ ở trên để tự động thay thế sau khi dịch.",
                    "No rules yet.\nAdd a pair above to replace words after translation."
                )
                textSize = 12f
                setTextColor(k.MUTED_FG)
                setPadding(0, k.dpToPx(6), 0, k.dpToPx(6))
            })
        } else {
            rules.forEachIndexed { idx, rule ->
                if (idx > 0) listContainer.addView(k.hairlineDivider())
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, k.dpToPx(7), 0, k.dpToPx(7))
                }
                val toDisplay = if (rule.to.isEmpty()) UiStrings.s("(xóa)", "(remove)") else rule.to
                row.addView(TextView(ctx).apply {
                    text = "${rule.from}  →  $toDisplay"
                    textSize = 12.5f
                    setTextColor(k.CARD_FG)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        .apply { marginEnd = k.dpToPx(6) }
                })
                row.addView(TextView(ctx).apply {
                    text = UiStrings.s("Sửa", "Edit")
                    textSize = 11f
                    setTextColor(k.CARD_FG)
                    background = k.borderedBg(k.SECONDARY, k.BORDER, 6)
                    setPadding(k.dpToPx(8), k.dpToPx(4), k.dpToPx(8), k.dpToPx(4))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = k.dpToPx(6) }
                    setOnClickListener {
                        editingIndex = idx
                        fromInput.setText(rule.from)
                        toInput.setText(rule.to)
                        fromInput.setSelection(fromInput.text.length)
                        errorTv.visibility = View.GONE
                        saveBtn.text = UiStrings.s("Lưu thay đổi", "Save Changes")
                        cancelEditBtn.visibility = View.VISIBLE
                        scroll.smoothScrollTo(0, 0)
                    }
                })
                row.addView(TextView(ctx).apply {
                    text = "✕"
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(k.DESTRUCTIVE)
                    background = k.borderedBg(k.SECONDARY, k.BORDER, 6)
                    setPadding(k.dpToPx(8), k.dpToPx(4), k.dpToPx(8), k.dpToPx(4))
                    setOnClickListener {
                        if (editingIndex == idx) resetForm()
                        else if (editingIndex > idx) editingIndex--
                        rules.removeAt(idx)
                        persistAndInvalidateCache()
                        rebuildList()
                    }
                })
                listContainer.addView(row)
            }
        }
    }

    rebuildList()
    return root
}
