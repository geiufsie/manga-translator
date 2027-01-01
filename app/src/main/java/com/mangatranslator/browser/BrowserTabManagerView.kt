package com.mangatranslator.browser

import android.app.Activity
import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.Window
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.mangatranslator.service.QuickPanelUiKit

/**
 * Chrome-style full-screen 2-column Grid Tab Manager with Tab Groups, live search pill,
 * 2x2 group thumbnail collages, Undo close snackbar, and `[N] | Incognito | Groups` bottom bar.
 */
object BrowserTabManagerView {

    private const val INCOGNITO_ACCENT = 0xFFC4B5FD.toInt()
    private const val INCOGNITO_BG = 0xFF1A1625.toInt()

    interface Callbacks {
        fun getThumbnail(tabId: Int): Bitmap?
        fun onSelectTab(tabId: Int)
        fun onNewTab(isIncognito: Boolean, groupId: Int?)
        fun onCloseTab(tabId: Int): ClosedTabRecord?
        fun onUndoClose(record: ClosedTabRecord)
        fun onCloseGroup(groupId: Int)
        fun onCloseAllInMode(isIncognito: Boolean)
        fun onCreateGroup(name: String, colorArgb: Int, isIncognito: Boolean, initialTabIds: List<Int>): BrowserTabGroup
        fun onRenameGroup(groupId: Int, name: String)
        fun onRecolorGroup(groupId: Int, colorArgb: Int)
        fun onMoveTabToGroup(tabId: Int, groupId: Int?)
        fun onUngroup(groupId: Int)
    }

    fun show(
        activity: Activity,
        kit: QuickPanelUiKit,
        tabManager: BrowserTabManager,
        callbacks: Callbacks
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val dp = kit.dpToPx

        val dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(ColorDrawable(kit.BG))
        }

        var showingIncognito = tabManager.activeTab.isIncognito
        var showingGroupsOnly = false
        var openedGroupId: Int? = null
        var searchQuery = ""
        var lastClosed: ClosedTabRecord? = null
        var snackbarDismissRunnable: Runnable? = null

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(kit.BG)
        }

        // --- TOP SEARCH PILL / GROUP HEADER ---
        val topArea = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(8))
        }

        val searchPill = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = kit.borderedBg(kit.CARD, kit.BORDER, 24, 1)
            setPadding(dp(16), dp(2), dp(8), dp(2))
        }
        val searchInput = EditText(activity).apply {
            hint = "Tìm thẻ của bạn"
            setHintTextColor(kit.MUTED_FG)
            setTextColor(kit.CARD_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            background = null
            isSingleLine = true
        }
        searchPill.addView(searchInput, LinearLayout.LayoutParams(0, dp(42), 1f))
        searchPill.addView(
            BrowserUi.iconView(
                activity, kit, BrowserUi.Icon.SEARCH, "Tìm",
                tint = kit.MUTED_FG, sizeDp = 34, iconPaddingDp = 7
            )
        )
        topArea.addView(searchPill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // Inner group header (visible only when inside a group)
        val groupHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        val groupBackBtn = BrowserUi.iconView(
            activity, kit, BrowserUi.Icon.BACK, "Quay lại",
            tint = kit.CARD_FG, sizeDp = 36, iconPaddingDp = 8
        )
        val groupHeaderDot = View(activity)
        val groupHeaderTitle = TextView(activity).apply {
            setTextColor(kit.CARD_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        val groupHeaderMore = BrowserUi.iconView(
            activity, kit, BrowserUi.Icon.MORE, "Tùy chọn nhóm",
            tint = kit.CARD_FG, sizeDp = 36, iconPaddingDp = 8
        )
        groupHeader.addView(groupBackBtn)
        groupHeader.addView(groupHeaderDot, LinearLayout.LayoutParams(dp(12), dp(12)).apply {
            marginStart = dp(4); marginEnd = dp(8)
        })
        groupHeader.addView(groupHeaderTitle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        groupHeader.addView(groupHeaderMore)
        topArea.addView(groupHeader, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(topArea)

        // --- SCROLLABLE 2-COLUMN GRID ---
        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }
        val gridContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(4), dp(10), dp(18))
        }
        scroll.addView(gridContainer)

        val contentStack = FrameLayout(activity)
        contentStack.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // --- UNDO SNACKBAR ---
        val snackbar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = kit.borderedBg(0xFF27272A.toInt(), kit.BORDER, 12, 1)
            setPadding(dp(14), dp(10), dp(10), dp(10))
            elevation = dp(6).toFloat()
            visibility = View.GONE
        }
        val snackText = TextView(activity).apply {
            setTextColor(kit.CARD_FG)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val snackUndoBtn = TextView(activity).apply {
            text = "Hoàn tác"
            setTextColor(0xFF56B870.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            background = kit.rippleBg(null, 8)
            setPadding(dp(12), dp(6), dp(8), dp(6))
        }
        snackbar.addView(snackText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        snackbar.addView(snackUndoBtn)
        contentStack.addView(snackbar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM
            marginStart = dp(12); marginEnd = dp(12); bottomMargin = dp(8)
        })
        root.addView(contentStack, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // --- BOTTOM BAR: [+]   [ [N] | Incognito | Groups ]   [⋮] ---
        val bottomBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(12))
        }
        val addBtn = FrameLayout(activity).apply {
            contentDescription = "Thẻ mới"
            isClickable = true
            isFocusable = true
            addView(BrowserUi.iconView(activity, kit, BrowserUi.Icon.PLUS, "Thẻ mới", tint = 0xFF0A0A0A.toInt(), sizeDp = 24, iconPaddingDp = 2).apply {
                layoutParams = FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER)
            })
        }
        val modePill = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = kit.borderedBg(kit.CARD, kit.BORDER, 18, 1)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        val normalModeBtn = FrameLayout(activity).apply {
            contentDescription = "Thẻ thường"
            isClickable = true; isFocusable = true
        }
        val normalBadge = TextView(activity).apply {
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER)
        }
        normalModeBtn.addView(normalBadge)

        val incModeBtn = FrameLayout(activity).apply {
            contentDescription = "Ẩn danh"
            isClickable = true; isFocusable = true
        }
        val incIcon = BrowserUi.iconView(activity, kit, BrowserUi.Icon.INCOGNITO, "Ẩn danh", tint = kit.MUTED_FG, sizeDp = 22, iconPaddingDp = 1).apply {
            layoutParams = FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER)
        }
        incModeBtn.addView(incIcon)

        val groupsModeBtn = FrameLayout(activity).apply {
            contentDescription = "Nhóm thẻ"
            isClickable = true; isFocusable = true
        }
        val groupsIcon = BrowserUi.iconView(activity, kit, BrowserUi.Icon.LAYERS, "Nhóm thẻ", tint = kit.MUTED_FG, sizeDp = 22, iconPaddingDp = 2).apply {
            layoutParams = FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER)
        }
        groupsModeBtn.addView(groupsIcon)

        modePill.addView(normalModeBtn, LinearLayout.LayoutParams(dp(46), dp(36)))
        modePill.addView(incModeBtn, LinearLayout.LayoutParams(dp(46), dp(36)))
        modePill.addView(groupsModeBtn, LinearLayout.LayoutParams(dp(46), dp(36)))

        val bottomMoreBtn = BrowserUi.iconView(activity, kit, BrowserUi.Icon.MORE, "Menu", tint = kit.CARD_FG, sizeDp = 40, iconPaddingDp = 9)

        bottomBar.addView(addBtn, LinearLayout.LayoutParams(dp(42), dp(42)))
        bottomBar.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
        bottomBar.addView(modePill)
        bottomBar.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
        bottomBar.addView(bottomMoreBtn, LinearLayout.LayoutParams(dp(42), dp(42)))
        root.addView(bottomBar)

        lateinit var render: () -> Unit

        fun showUndo(record: ClosedTabRecord) {
            lastClosed = record
            val name = record.tab.title.ifBlank {
                if (record.tab.url.isNotBlank()) BrowserStorage.displayHost(record.tab.url) else "Thẻ mới"
            }
            snackText.text = "Đã đóng $name"
            snackbar.visibility = View.VISIBLE
            snackbarDismissRunnable?.let { snackbar.removeCallbacks(it) }
            val r = Runnable {
                snackbar.visibility = View.GONE
                lastClosed = null
            }
            snackbarDismissRunnable = r
            snackbar.postDelayed(r, 4000L)
        }

        fun showGroupDialog(existing: BrowserTabGroup?, attachTabId: Int? = null) {
            val isEdit = existing != null
            var chosenColor = existing?.colorArgb
                ?: BrowserTabGroup.PALETTE[tabManager.groups.size % BrowserTabGroup.PALETTE.size]
            val input = EditText(activity).apply {
                hint = "Tên nhóm (tùy chọn)"
                setText(existing?.name.orEmpty())
                setHintTextColor(kit.MUTED_FG)
                setTextColor(kit.CARD_FG)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                background = kit.borderedBg(kit.SEC_50, kit.BORDER, 10, 1)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                isSingleLine = true
            }
            val colorRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(0, dp(14), 0, dp(6))
            }
            val dotViews = ArrayList<View>()
            fun refreshDots() {
                dotViews.forEachIndexed { idx, v ->
                    val c = BrowserTabGroup.PALETTE[idx]
                    val selected = (c == chosenColor)
                    v.background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(c)
                        if (selected) setStroke(dp(3), Color.WHITE)
                    }
                }
            }
            for (c in BrowserTabGroup.PALETTE) {
                val dot = View(activity).apply {
                    setOnClickListener { chosenColor = c; refreshDots() }
                }
                dotViews.add(dot)
                colorRow.addView(dot, LinearLayout.LayoutParams(dp(28), dp(28)).apply {
                    marginStart = dp(4); marginEnd = dp(4)
                })
            }
            refreshDots()

            val body = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = kit.borderedBg(kit.CARD, kit.BORDER, 16, 1)
                setPadding(dp(18), dp(18), dp(18), dp(14))
            }
            body.addView(TextView(activity).apply {
                text = if (isEdit) "Chỉnh sửa nhóm" else "Tạo nhóm thẻ"
                setTextColor(kit.CARD_FG)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                typeface = Typeface.DEFAULT_BOLD
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            })
            body.addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            body.addView(colorRow)

            val dlg = Dialog(activity).apply {
                requestWindowFeature(Window.FEATURE_NO_TITLE)
                window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                window?.setDimAmount(0.6f)
            }
            val btnRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                setPadding(0, dp(10), 0, 0)
            }
            btnRow.addView(TextView(activity).apply {
                text = "Hủy"
                setTextColor(kit.MUTED_FG)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                background = kit.rippleBg(null, 8)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                setOnClickListener { dlg.dismiss() }
            })
            btnRow.addView(TextView(activity).apply {
                text = if (isEdit) "Lưu" else "Tạo"
                setTextColor(kit.PRIMARY_FG)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
                background = kit.rippleBg(kit.roundBg(kit.PRIMARY, 8), 8, 0x33000000)
                setPadding(dp(16), dp(8), dp(16), dp(8))
                setOnClickListener {
                    val name = input.text?.toString().orEmpty().trim()
                    if (existing != null) {
                        callbacks.onRenameGroup(existing.id, name)
                        callbacks.onRecolorGroup(existing.id, chosenColor)
                    } else {
                        val initIds = if (attachTabId != null) listOf(attachTabId) else emptyList()
                        val created = callbacks.onCreateGroup(name, chosenColor, showingIncognito, initIds)
                        if (attachTabId == null) {
                            callbacks.onNewTab(showingIncognito, created.id)
                            dialog.dismiss()
                        }
                    }
                    dlg.dismiss()
                    render()
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            })
            body.addView(btnRow)
            dlg.setContentView(body)
            dlg.window?.setLayout((activity.resources.displayMetrics.widthPixels * 0.88f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
            dlg.show()
        }

        fun showGroupMenu(group: BrowserTabGroup) {
            BrowserUi.showActionSheet(
                activity = activity,
                kit = kit,
                title = group.name.ifBlank { "${tabManager.getTabsInGroup(group.id).size} thẻ" },
                items = listOf(
                    BrowserUi.SheetItem("Mở nhóm") {
                        openedGroupId = group.id
                        render()
                    },
                    BrowserUi.SheetItem("Thêm thẻ mới vào nhóm") {
                        dialog.dismiss()
                        callbacks.onNewTab(group.isIncognito, group.id)
                    },
                    BrowserUi.SheetItem("Đổi tên & màu nhóm") {
                        showGroupDialog(existing = group)
                    },
                    BrowserUi.SheetItem("Tách nhóm") {
                        callbacks.onUngroup(group.id)
                        if (openedGroupId == group.id) openedGroupId = null
                        render()
                    },
                    BrowserUi.SheetItem("Đóng nhóm", destructive = true) {
                        callbacks.onCloseGroup(group.id)
                        if (openedGroupId == group.id) openedGroupId = null
                        render()
                    }
                )
            )
        }

        fun showTabOptions(tab: BrowserTabInfo) {
            val items = mutableListOf<BrowserUi.SheetItem>()
            if (tab.groupId != null) {
                items.add(BrowserUi.SheetItem("Đưa ra khỏi nhóm") {
                    callbacks.onMoveTabToGroup(tab.id, null)
                    render()
                })
            }
            items.add(BrowserUi.SheetItem("Tạo nhóm mới với thẻ này") {
                showGroupDialog(existing = null, attachTabId = tab.id)
            })
            val availableGroups = tabManager.getGroups(tab.isIncognito).filter { it.id != tab.groupId }
            for (g in availableGroups) {
                val gName = g.name.ifBlank { "${tabManager.getTabsInGroup(g.id).size} thẻ" }
                items.add(BrowserUi.SheetItem("Chuyển vào nhóm: $gName") {
                    callbacks.onMoveTabToGroup(tab.id, g.id)
                    render()
                })
            }
            items.add(BrowserUi.SheetItem("Đóng thẻ", destructive = true) {
                val rec = callbacks.onCloseTab(tab.id)
                if (rec != null) showUndo(rec)
                render()
            })
            BrowserUi.showActionSheet(
                activity = activity,
                kit = kit,
                title = tab.title.ifBlank { BrowserStorage.displayHost(tab.url).ifBlank { "Thẻ mới" } },
                items = items
            )
        }

        fun buildMiniPreview(tab: BrowserTabInfo, cornerDp: Int): View {
            val container = FrameLayout(activity).apply {
                background = kit.roundBg(0xFF18181B.toInt(), cornerDp)
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, dp(cornerDp).toFloat())
                    }
                }
            }
            val thumb = callbacks.getThumbnail(tab.id)
            if (thumb != null && !thumb.isRecycled) {
                container.addView(ImageView(activity).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    setImageBitmap(thumb)
                }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            } else {
                // Clean subtle skeleton placeholder matching the monochrome dark theme
                val badge = TextView(activity).apply {
                    text = if (tab.isStartPage) "M" else BrowserStorage.siteInitial(tab.title, tab.url)
                    setTextColor(if (tab.isIncognito) INCOGNITO_ACCENT else kit.MUTED_FG)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    background = kit.roundBg(0xFF27272A.toInt(), 8)
                }
                container.addView(badge, FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER))
            }
            return container
        }

        fun buildSingleTabCard(tab: BrowserTabInfo, cardHeightDp: Int): View {
            val isActive = (tab.id == tabManager.activeTabId)
            val borderColor = when {
                isActive && tab.isIncognito -> INCOGNITO_ACCENT
                isActive -> 0xFFE4E4E7.toInt()
                tab.isIncognito -> 0xFF3F3356.toInt()
                else -> kit.BORDER
            }
            val borderWidth = if (isActive) 2 else 1
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = kit.rippleBg(kit.borderedBg(kit.CARD, borderColor, 16, borderWidth), 16)
                setPadding(dp(6), dp(4), dp(6), dp(6))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    dialog.dismiss()
                    callbacks.onSelectTab(tab.id)
                }
                setOnLongClickListener {
                    showTabOptions(tab)
                    true
                }
            }

            // Header: initial + title + close X
            val hdr = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(2), 0, dp(4))
            }
            val initBadge = TextView(activity).apply {
                text = if (tab.isStartPage) "M" else BrowserStorage.siteInitial(tab.title, tab.url)
                setTextColor(if (tab.isIncognito) INCOGNITO_ACCENT else kit.CARD_FG)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                background = kit.roundBg(if (tab.isIncognito) INCOGNITO_BG else kit.SECONDARY, 5)
            }
            hdr.addView(initBadge, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(6) })
            val displayTitle = when {
                tab.isStartPage -> if (tab.isIncognito) "Ẩn danh" else "Trang chủ"
                tab.title.isNotBlank() -> tab.title
                tab.url.isNotBlank() -> BrowserStorage.displayHost(tab.url)
                else -> "Thẻ mới"
            }
            hdr.addView(TextView(activity).apply {
                text = displayTitle
                setTextColor(kit.CARD_FG)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.DEFAULT_BOLD
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            hdr.addView(
                BrowserUi.iconView(activity, kit, BrowserUi.Icon.CLOSE, "Đóng", tint = kit.MUTED_FG, sizeDp = 28, iconPaddingDp = 7) {
                    val rec = callbacks.onCloseTab(tab.id)
                    if (rec != null) showUndo(rec)
                    render()
                }
            )
            card.addView(hdr, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            card.addView(
                buildMiniPreview(tab, 11),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(cardHeightDp - 42))
            )
            return card
        }

        fun buildGroupCard(group: BrowserTabGroup, members: List<BrowserTabInfo>, cardHeightDp: Int): View {
            val isActiveGroup = members.any { it.id == tabManager.activeTabId }
            val tintBg = Color.argb(
                0x36,
                Color.red(group.colorArgb),
                Color.green(group.colorArgb),
                Color.blue(group.colorArgb)
            )
            val cardBg = if (isActiveGroup) {
                kit.borderedBg(tintBg, group.colorArgb, 16, 2)
            } else {
                kit.borderedBg(tintBg, Color.argb(0x66, Color.red(group.colorArgb), Color.green(group.colorArgb), Color.blue(group.colorArgb)), 16, 1)
            }
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = kit.rippleBg(cardBg, 16)
                setPadding(dp(6), dp(4), dp(6), dp(6))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    openedGroupId = group.id
                    render()
                }
                setOnLongClickListener {
                    showGroupMenu(group)
                    true
                }
            }

            val hdr = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(2), 0, dp(4))
            }
            hdr.addView(View(activity).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(group.colorArgb)
                }
            }, LinearLayout.LayoutParams(dp(12), dp(12)).apply { marginEnd = dp(6) })
            hdr.addView(TextView(activity).apply {
                text = group.name.ifBlank { "${members.size} thẻ" }
                setTextColor(kit.CARD_FG)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.DEFAULT_BOLD
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            hdr.addView(
                BrowserUi.iconView(activity, kit, BrowserUi.Icon.MORE, "Nhóm", tint = kit.CARD_FG, sizeDp = 28, iconPaddingDp = 6) {
                    showGroupMenu(group)
                }
            )
            card.addView(hdr, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            // 2x2 mini-thumbnail collage inside the group card
            val collageH = dp(cardHeightDp - 42)
            val rowH = ((collageH - dp(4)) / 2).coerceAtLeast(dp(40))
            val collage = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            for (r in 0..1) {
                val rLayout = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                for (c in 0..1) {
                    val mIdx = r * 2 + c
                    val cell: View = if (mIdx < members.size) {
                        buildMiniPreview(members[mIdx], 8)
                    } else {
                        View(activity).apply { background = kit.roundBg(0x28000000, 8) }
                    }
                    rLayout.addView(cell, LinearLayout.LayoutParams(0, rowH, 1f).apply {
                        if (c == 0) marginEnd = dp(4)
                    })
                }
                collage.addView(rLayout, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (r == 0) bottomMargin = dp(4)
                })
            }
            card.addView(collage)
            return card
        }

        render = {
            val activeGrp = openedGroupId?.let { tabManager.getGroup(it) }
            if (openedGroupId != null && activeGrp == null) openedGroupId = null

            // Header mode
            if (activeGrp != null) {
                searchPill.visibility = View.GONE
                groupHeader.visibility = View.VISIBLE
                groupHeaderDot.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(activeGrp.colorArgb)
                }
                val cnt = tabManager.getTabsInGroup(activeGrp.id).size
                groupHeaderTitle.text = activeGrp.name.ifBlank { "$cnt thẻ" }
                groupHeaderMore.setOnClickListener { showGroupMenu(activeGrp) }
            } else {
                searchPill.visibility = View.VISIBLE
                groupHeader.visibility = View.GONE
            }

            // Bottom bar styling
            val incAccent = showingIncognito
            addBtn.background = kit.rippleBg(
                kit.roundBg(if (incAccent) INCOGNITO_ACCENT else 0xFF56B870.toInt(), 12), 12, 0x33000000
            )
            normalBadge.text = tabManager.normalCount.toString()
            val selNormal = !showingIncognito && !showingGroupsOnly
            normalModeBtn.background = if (selNormal) kit.roundBg(0xFF3F3F46.toInt(), 14) else null
            normalBadge.setTextColor(if (selNormal) Color.WHITE else kit.MUTED_FG)
            normalBadge.background = kit.borderedBg(Color.TRANSPARENT, if (selNormal) Color.WHITE else kit.MUTED_FG, 6, 1)

            val selInc = showingIncognito && !showingGroupsOnly
            incModeBtn.background = if (selInc) kit.roundBg(INCOGNITO_BG, 14) else null
            incIcon.setColorFilter(if (selInc) INCOGNITO_ACCENT else kit.MUTED_FG)

            groupsModeBtn.background = if (showingGroupsOnly) kit.roundBg(0xFF3F3F46.toInt(), 14) else null
            groupsIcon.setColorFilter(if (showingGroupsOnly) Color.WHITE else kit.MUTED_FG)

            // Populate 2-column grid
            gridContainer.removeAllViews()
            val cardHeightDp = 212
            val gridCards: List<View> = if (activeGrp != null) {
                tabManager.getTabsInGroup(activeGrp.id).map { buildSingleTabCard(it, cardHeightDp) }
            } else {
                tabManager.buildGridEntries(showingIncognito, searchQuery, groupsOnly = showingGroupsOnly).map { entry ->
                    when (entry) {
                        is TabGridEntry.SingleTab -> buildSingleTabCard(entry.tab, cardHeightDp)
                        is TabGridEntry.GroupCard -> buildGroupCard(entry.group, entry.members, cardHeightDp)
                    }
                }
            }

            if (gridCards.isEmpty()) {
                gridContainer.addView(TextView(activity).apply {
                    text = when {
                        showingGroupsOnly -> "Chưa có nhóm thẻ nào"
                        searchQuery.isNotBlank() -> "Không tìm thấy thẻ phù hợp"
                        showingIncognito -> "Chưa có thẻ ẩn danh"
                        else -> "Chưa có thẻ nào"
                    }
                    setTextColor(kit.MUTED_FG)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    gravity = Gravity.CENTER
                    setPadding(dp(16), dp(56), dp(16), dp(56))
                })
            } else {
                var i = 0
                while (i < gridCards.size) {
                    val row = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                    }
                    row.addView(gridCards[i], LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(8)
                    })
                    if (i + 1 < gridCards.size) {
                        row.addView(gridCards[i + 1], LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    } else {
                        row.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
                    }
                    gridContainer.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(10)
                    })
                    i += 2
                }
            }
        }

        // Listeners
        groupBackBtn.setOnClickListener {
            openedGroupId = null
            render()
        }
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString().orEmpty()
                render()
            }
        })
        snackUndoBtn.setOnClickListener {
            val rec = lastClosed ?: return@setOnClickListener
            snackbarDismissRunnable?.let { snackbar.removeCallbacks(it) }
            snackbar.visibility = View.GONE
            lastClosed = null
            callbacks.onUndoClose(rec)
            render()
        }
        addBtn.setOnClickListener {
            val gId = openedGroupId
            val inc = if (gId != null) tabManager.getGroup(gId)?.isIncognito ?: showingIncognito else showingIncognito
            dialog.dismiss()
            callbacks.onNewTab(inc, gId)
        }
        normalModeBtn.setOnClickListener {
            showingIncognito = false
            showingGroupsOnly = false
            openedGroupId = null
            render()
        }
        incModeBtn.setOnClickListener {
            showingIncognito = true
            showingGroupsOnly = false
            openedGroupId = null
            render()
        }
        groupsModeBtn.setOnClickListener {
            showingGroupsOnly = !showingGroupsOnly
            openedGroupId = null
            render()
        }
        bottomMoreBtn.setOnClickListener {
            val labelAll = if (showingIncognito) "Đóng tất cả thẻ ẩn danh" else "Đóng tất cả thẻ"
            BrowserUi.showActionSheet(
                activity = activity,
                kit = kit,
                title = "Thẻ",
                items = listOf(
                    BrowserUi.SheetItem("Tạo nhóm thẻ mới") {
                        showGroupDialog(existing = null)
                    },
                    BrowserUi.SheetItem(labelAll, destructive = true) {
                        callbacks.onCloseAllInMode(showingIncognito)
                        openedGroupId = null
                        render()
                    }
                )
            )
        }

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        render()
        dialog.setContentView(root)
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        dialog.show()
    }
}
