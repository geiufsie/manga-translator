package com.mangatranslator.service

import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.mangatranslator.util.UiStrings

/**
 * Tab 2 — Ngữ cảnh (Context):
 *   - Overlay mode (`isBrowserMode == false`):
 *       2-way segmented switcher between Quan hệ and Bản dịch Fan (or Fan directly when target != VI).
 *   - Browser mode (`isBrowserMode == true`):
 *       Hides Bản dịch Fan and the sub-tab bar; renders Quan hệ directly when target == VI,
 *       otherwise shows a dark info card explaining pronoun context applies to Vietnamese output.
 */
fun buildContextTab(host: QuickPanelTabHost, panelView: FrameLayout): View {
    val showRelationships = QuickPanelLayoutHelper.shouldShowRelationships(host.targetLanguage)

    if (!QuickPanelLayoutHelper.shouldShowFanTab(host.isBrowserMode)) {
        if (showRelationships) {
            return buildRelTab(host, panelView)
        }
        val k = host.kit
        val col = LinearLayout(host.context).apply { orientation = LinearLayout.VERTICAL }
        col.addView(k.section(
            title = UiStrings.s("Quan hệ nhân vật", "Character Relationships")
        ) { card ->
            card.addView(TextView(host.context).apply {
                text = UiStrings.s(
                    "Thiết lập quan hệ và cách xưng hô (anh/em, tôi/cậu...) chỉ áp dụng khi ngôn ngữ đích là Tiếng Việt.",
                    "Character relationships and pronoun settings apply only when the target language is Vietnamese."
                )
                textSize = 12.5f
                setTextColor(k.MUTED_FG)
                setPadding(0, host.dpToPx(4), 0, host.dpToPx(6))
            })
        })
        return col
    }

    if (!showRelationships) {
        return host.buildFanTabView() ?: View(host.context)
    }

    val k = host.kit
    val root = LinearLayout(host.context).apply {
        orientation = LinearLayout.VERTICAL
    }

    var activeSubTab = host.prefs.getInt(QuickPanelController.PREF_CONTEXT_SUBTAB, 0).coerceIn(0, 1)

    val subContent = LinearLayout(host.context).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
    }

    fun renderSubTab(idx: Int) {
        activeSubTab = idx.coerceIn(0, 1)
        host.prefs.edit().putInt(QuickPanelController.PREF_CONTEXT_SUBTAB, activeSubTab).apply()
        subContent.removeAllViews()
        val view = if (activeSubTab == 0) {
            buildRelTab(host, panelView)
        } else {
            host.buildFanTabView() ?: View(host.context)
        }
        subContent.addView(view)
    }

    val seg = k.segmentedControl(
        options = listOf(
            0 to UiStrings.s("Quan hệ", "Relations"),
            1 to UiStrings.s("Bản dịch Fan", "Fan Translation")
        ),
        selected = activeSubTab
    ) { selected ->
        renderSubTab(selected)
    }
    seg.layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { bottomMargin = host.dpToPx(12) }

    root.addView(seg)
    root.addView(subContent)
    renderSubTab(activeSubTab)

    return root
}
