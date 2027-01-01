package com.mangatranslator.service

import android.content.Intent
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.mangatranslator.util.UiStrings

/**
 * QuickPanelFanTab: "Bản dịch Fan" sub-view inside Tab 2 (Context).
 * Consolidated into 2 clean cards:
 *   1. Fan Translation toggle + live status
 *   2. Translation Source (Add file action in header, Series dropdown, horizontal chapter chips, 2-tap delete)
 */
internal fun QuickPanelController.buildFanTab(): View {
    return with(service) {
        val k = kit
        val col = LinearLayout(service).apply { orientation = LinearLayout.VERTICAL }
        var fanOn = fanTranslationMode

        fun currentStatusText(): String = if (fanTranslationManager.isLoaded)
            "${fanTranslationManager.currentSeries} · ch.${fanTranslationManager.currentChapter} · ${UiStrings.entryCount(fanTranslationManager.entryCount)}"
        else UiStrings.notLoaded

        lateinit var statusTv: TextView
        lateinit var switchView: QuickPanelUiKit.ToggleSwitch

        // Card 1: Chế độ bản dịch Fan
        col.addView(k.section(
            title = UiStrings.s("Bản dịch Fan", "Fan Translation")
        ) { body ->
            val row = LinearLayout(service).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dpToPx(42)
                setPadding(0, dpToPx(6), 0, dpToPx(6))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            statusTv = TextView(service).apply {
                text = currentStatusText()
                textSize = 11f
                setTextColor(k.MUTED_FG)
                setPadding(0, dpToPx(2), 0, 0)
            }
            val textCol = LinearLayout(service).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dpToPx(10)
                }
                addView(TextView(service).apply {
                    text = UiStrings.s("Bật bản dịch Fan", "Enable Fan Translation")
                    textSize = 13f
                    setTextColor(k.CARD_FG)
                })
                addView(statusTv)
            }
            switchView = k.toggleSwitch(fanOn) { isOn ->
                if (isOn && !fanTranslationManager.isLoaded) {
                    switchView.setChecked(false)
                    Toast.makeText(service, UiStrings.selectFirst, Toast.LENGTH_SHORT).show()
                    return@toggleSwitch
                }
                fanOn = isOn
                fanTranslationMode = isOn
                this@buildFanTab.prefs.edit().putBoolean("fan_translation_mode", isOn).apply()
                cachedLayouts = null
                cachedFrameHash = 0L
                if (isOn) showFanChapterNavBar() else hideFanChapterNavBar()
                updateStatusSummary()
            }
            row.addView(textCol)
            row.addView(switchView)
            row.setOnClickListener { switchView.performClick() }
            body.addView(row)
        })

        // Card 2: Nguồn bản dịch (Series dropdown + Chapter chips + Delete)
        val sourceBody = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val addFileBtn = TextView(service).apply {
            text = UiStrings.s("Thêm file", "Add file")
            textSize = 11.5f
            setTextColor(k.PRIMARY_FG)
            typeface = Typeface.DEFAULT_BOLD
            background = k.roundBg(k.PRIMARY, 8)
            gravity = Gravity.CENTER
            setPadding(dpToPx(12), dpToPx(5), dpToPx(12), dpToPx(5))
            setOnClickListener {
                this@buildFanTab.dismissImmediate()
                runCatching {
                    startActivity(Intent(service, FilePickerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }.onFailure { e ->
                    android.util.Log.w("QuickPanel", "Unable to launch fan file picker: ${e.message}")
                    Toast.makeText(
                        service,
                        UiStrings.s("Không mở được trình chọn file", "Cannot open file picker"),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        var selectedSeries = if (isFanManagerInitialized) {
            fanTranslationManager.currentSeries.takeIf { it.isNotBlank() }
                ?: fanTranslationManager.getSeries().firstOrNull() ?: ""
        } else ""

        lateinit var rebuildSourceBody: () -> Unit
        rebuildSourceBody = {
            sourceBody.removeAllViews()
            val seriesList = if (isFanManagerInitialized) fanTranslationManager.getSeries() else emptyList()
            if (seriesList.isEmpty()) {
                selectedSeries = ""
                sourceBody.addView(TextView(service).apply {
                    text = UiStrings.noTranslations
                    textSize = 12f
                    setTextColor(k.MUTED_FG)
                    gravity = Gravity.CENTER
                    setPadding(0, dpToPx(12), 0, dpToPx(12))
                })
            } else {
                if (selectedSeries !in seriesList) {
                    selectedSeries = seriesList.first()
                }
                val seriesDropdown = k.dropdownSelect(
                    options = seriesList.map { s ->
                        val cnt = fanTranslationManager.getChapters(s).size
                        s to "$s ($cnt ch.)"
                    },
                    selectedKey = selectedSeries
                ) { chosen ->
                    selectedSeries = chosen
                    rebuildSourceBody()
                }
                sourceBody.addView(seriesDropdown)

                val chapters = fanTranslationManager.getChapters(selectedSeries)
                val chapterArea = LinearLayout(service).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dpToPx(10) }
                }

                if (chapters.isEmpty()) {
                    chapterArea.addView(TextView(service).apply {
                        text = UiStrings.noChapters
                        textSize = 12f
                        setTextColor(k.MUTED_FG)
                    })
                } else {
                    val chipsRow = LinearLayout(service).apply { orientation = LinearLayout.HORIZONTAL }
                    val chipsScroll = HorizontalScrollView(service).apply {
                        isHorizontalScrollBarEnabled = false
                        addView(chipsRow)
                    }
                    val chBtns = mutableListOf<TextView>()
                    var deleteRow: View? = null
                    var resetArmedDeleteCallback: (() -> Unit)? = null

                    fun activeChapterForSeries(): String? =
                        if (fanTranslationManager.isLoaded && fanTranslationManager.currentSeries == selectedSeries)
                            fanTranslationManager.currentChapter
                        else null

                    fun refreshCh() {
                        resetArmedDeleteCallback?.invoke()
                        val activeCh = activeChapterForSeries()
                        chBtns.forEach { btn ->
                            val active = btn.tag == activeCh
                            btn.background = if (active) k.borderedBg(k.PRIMARY, k.PRIMARY, 8)
                                             else k.borderedBg(k.SEC_50, k.BORDER, 8)
                            btn.setTextColor(if (active) k.PRIMARY_FG else k.MUTED_FG)
                            btn.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
                        }
                        deleteRow?.visibility = if (activeCh != null) View.VISIBLE else View.GONE
                    }

                    chapters.forEach { ch ->
                        val btn = TextView(service).apply {
                            text = ch
                            tag = ch
                            textSize = 12f
                            gravity = Gravity.CENTER
                            setPadding(dpToPx(14), dpToPx(8), dpToPx(14), dpToPx(8))
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply { marginEnd = dpToPx(6) }
                            setOnClickListener {
                                if (fanTranslationManager.loadChapter(selectedSeries, ch)) {
                                    this@buildFanTab.prefs.edit()
                                        .putString("fan_series", selectedSeries)
                                        .putString("fan_chapter", ch)
                                        .apply()
                                    cachedLayouts = null
                                    cachedFrameHash = 0L
                                    refreshCh()
                                    statusTv.text = currentStatusText()
                                    if (fanTranslationMode) showFanChapterNavBar()
                                }
                            }
                        }
                        chBtns.add(btn)
                        chipsRow.addView(btn)
                    }
                    chapterArea.addView(chipsScroll)

                    // 2-tap delete chapter action (only visible when a chapter in this series is loaded)
                    var armedDelete = false
                    var armedChapter: String? = null
                    var delBtnRef: TextView? = null
                    var resetDeleteRunnable: Runnable? = null

                    fun resetArmedDelete() {
                        armedDelete = false
                        armedChapter = null
                        resetDeleteRunnable?.let { delBtnRef?.removeCallbacks(it) }
                        resetDeleteRunnable = null
                        delBtnRef?.text = UiStrings.s("Xóa chương đang chọn", "Delete active chapter")
                    }
                    resetArmedDeleteCallback = ::resetArmedDelete

                    val delBtn = TextView(service).apply {
                        text = UiStrings.s("Xóa chương đang chọn", "Delete active chapter")
                        textSize = 11.5f
                        setTextColor(k.DESTRUCTIVE)
                        gravity = Gravity.CENTER
                        background = k.borderedBg(k.DESTR_15, k.BORDER, 8)
                        setPadding(dpToPx(12), dpToPx(8), dpToPx(12), dpToPx(8))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = dpToPx(10) }
                        setOnClickListener {
                            val chToDelete = activeChapterForSeries() ?: return@setOnClickListener
                            if (!armedDelete || armedChapter != chToDelete) {
                                resetArmedDelete()
                                armedDelete = true
                                armedChapter = chToDelete
                                text = UiStrings.s("Nhấn lần nữa để xóa ch.$chToDelete", "Tap again to delete ch.$chToDelete")
                                val runnable = Runnable {
                                    if (armedDelete && armedChapter == chToDelete) {
                                        armedDelete = false
                                        armedChapter = null
                                        resetDeleteRunnable = null
                                        if (isAttachedToWindow) {
                                            text = UiStrings.s("Xóa chương đang chọn", "Delete active chapter")
                                        }
                                    }
                                }
                                resetDeleteRunnable = runnable
                                postDelayed(runnable, 2500L)
                            } else {
                                resetArmedDelete()
                                fanTranslationManager.deleteChapter(selectedSeries, chToDelete)
                                if (!fanTranslationManager.isLoaded && fanTranslationMode) {
                                    fanOn = false
                                    fanTranslationMode = false
                                    switchView.setChecked(false)
                                    this@buildFanTab.prefs.edit().putBoolean("fan_translation_mode", false).apply()
                                    hideFanChapterNavBar()
                                    updateStatusSummary()
                                }
                                cachedLayouts = null
                                cachedFrameHash = 0L
                                statusTv.text = currentStatusText()
                                rebuildSourceBody()
                            }
                        }
                    }
                    delBtnRef = delBtn
                    deleteRow = delBtn
                    chapterArea.addView(delBtn)
                    refreshCh()
                }
                sourceBody.addView(chapterArea)
            }
        }

        rebuildSourceBody()

        col.addView(k.section(
            title = UiStrings.s("Nguồn bản dịch", "Translation Source"),
            action = addFileBtn
        ) { body ->
            body.addView(sourceBody)
        })

        col
    }
}
