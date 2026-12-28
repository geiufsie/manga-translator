package com.mangatranslator.service

import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.mangatranslator.util.UiStrings

/**
 * Tab 2 — Ngữ cảnh (Context):
 * Clean 2-way segmented switcher between:
 *   0 — Quan hệ (Character Relationships & Pronouns)
 *   1 — Bản dịch Fan (Fan Translation Sources)
 */
internal fun QuickPanelController.buildContextTab(panelView: FrameLayout): View {
    if (!QuickPanelLayoutHelper.shouldShowRelationships(service.currentTargetLanguage)) {
        return buildFanTab()
    }

    val k = kit
    val root = LinearLayout(service).apply {
        orientation = LinearLayout.VERTICAL
    }

    var activeSubTab = prefs.getInt(QuickPanelController.PREF_CONTEXT_SUBTAB, 0).coerceIn(0, 1)

    val subContent = LinearLayout(service).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
    }

    fun renderSubTab(idx: Int) {
        activeSubTab = idx.coerceIn(0, 1)
        prefs.edit().putInt(QuickPanelController.PREF_CONTEXT_SUBTAB, activeSubTab).apply()
        subContent.removeAllViews()
        val view = if (activeSubTab == 0) {
            buildRelTab(panelView)
        } else {
            buildFanTab()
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
    ).apply { bottomMargin = dpToPx(12) }

    root.addView(seg)
    root.addView(subContent)
    renderSubTab(activeSubTab)

    return root
}
